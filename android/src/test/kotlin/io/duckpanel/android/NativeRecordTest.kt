@file:OptIn(DuckpanelInternal::class)

package io.duckpanel.android

import io.duckpanel.DuckpanelInternal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NativeRecordTest {
    @get:Rule val folder = TemporaryFolder()
    private val file by lazy { folder.newFile("42.crash") }
    private val maps =
        "1000-2000 r--p 00000000 08:01 9 /libs/one.so\n" +
            "2000-3000 r-xp 00001000 08:01 9 /libs/one.so\n" +
            "3000-4000 r-xp 00000000 08:01 9 /system/libc.so\n" +
            "4000-5000 rw-p 00000000 00:00 0 [heap]\n"

    private fun record(
        signal: Int = 11,
        code: Int = 1,
        context: String = """{"screen":"é"}""",
        frames: List<Long> = listOf(0x201a, 0x3000, 0x4000),
        maps: String = this.maps,
    ) = "duckpanel-native 1\npid 42\ntid 43\nsignal $signal\ncode $code\nfault 0xab\ntime 1234\n" +
        "context ${context.toByteArray().size}\n$context\n${frames.joinToString("") { "frame 0x${it.toString(16)}\n" }}" +
        "frames-end\nmaps\n${maps}maps-end\n"

    private fun read(
        text: String,
        inode: Long = 9,
        bytes: (String, Long, Int) -> ByteArray = { _, _, _ -> byteArrayOf() },
    ) = NativeRecord("/app/base.apk", "/libs", { inode }, bytes).read(file.apply { writeText(text) }, 42)?.crash

    @Test fun modulesAndFrames() {
        val crash =
            read(record()) { path, offset, limit ->
                check(limit <= 65536)
                when {
                    offset > 4L -> byteArrayOf()
                    path == "/libs/one.so" -> elf(true, 183, "libapp.so").drop(offset.toInt()).take(limit).toByteArray()
                    else -> elf(false, 40, "libc.so").drop(offset.toInt()).take(limit).toByteArray()
                }
            }!!
        assertTrue(file.exists())
        assertEquals(1234L, crash.time)
        assertEquals(Json.parseToJsonElement("""{"screen":"é"}"""), crash.context)
        assertEquals(
            Json.parseToJsonElement(
                """[{"name":"libapp.so","base":"0x1000","arch":"arm64","debug_id":"00afff"},
                    {"name":"libc.so","base":"0x3000","arch":"arm","debug_id":"00afff"}]""",
            ),
            crash.modules,
        )
        assertEquals(
            Json.parseToJsonElement(
                """[{"kind":"native","addr":"0x201a","module":0,"in_app":true},
                    {"kind":"native","addr":"0x3000","module":1,"in_app":false}]""",
            ),
            crash.frames,
        )
    }

    @Test fun thumbBitClearedFromArmReturnAddresses() {
        val maps =
            "1000-2000 r-xp 00000000 08:01 9 /libs/arm.so\n" +
                "2000-3000 r-xp 00000000 08:01 9 /libs/arm64.so\n" +
                "3000-4000 r-xp 00000000 08:01 9 /libs/x86.so\n"
        val machines = mapOf("/libs/arm.so" to 40, "/libs/arm64.so" to 183, "/libs/x86.so" to 3)
        val crash =
            read(record(frames = listOf(0x1235, 0x1347, 0x1400, 0x2235, 0x3235), maps = maps)) { path, offset, limit ->
                elf(machines[path] == 183, machines.getValue(path), path).drop(offset.toInt()).take(limit).toByteArray()
            }!!
        assertEquals(listOf("arm", "arm64", "x86"), crash.modules.map { it.jsonObject["arch"]!!.jsonPrimitive.content })
        assertEquals(
            listOf("0x1235", "0x1346", "0x1400", "0x2235", "0x3235"),
            crash.frames.map { it.jsonObject["addr"]!!.jsonPrimitive.content },
        )
    }

    @Test fun apkAndReplacedFile() {
        val text =
            record().substringBefore(maps) +
                "1000-2000 r--p 00008000 08:01 9 /app/base.apk\n2000-3000 r-xp 00009000 08:01 9 /app/base.apk\n3000-4000 r-xp 0 08:01 9 /partial"
        val apk = folder.newFile("base.apk")
        val reader = NativeRecord(apk.path, "/libs", { 10L })
        file.writeText(text.replace("/app/base.apk", apk.path))
        for (name in listOf("libapp.so", "libduckpanel.so")) {
            apk.writeBytes(ByteArray(0x8000) + elf(true, 62, "/internal/$name"))
            val crash = reader.read(file, 42)!!.crash
            assertEquals(Json.parseToJsonElement("""[{"name":"$name","base":"0x1000","arch":"x86_64"}]"""), crash.modules)
            assertEquals(name == "libapp.so", crash.frames.toString().contains("\"in_app\":true"))
        }
    }

    @Test fun onlyAppNativeLibrariesAreInApp() {
        val app = "/data/app/x"
        val text =
            record().substringBefore("frame 0x201a") +
                (1..5).joinToString("") { "frame 0x${it}010\n" } + "frames-end\nmaps\n" +
                "1000-2000 r-xp 00000000 08:01 9 $app/oat/arm64/base.odex\n" +
                "2000-3000 r--p 00000000 08:01 9 $app/oat/arm64/base.vdex\n" +
                "3000-4000 r--p 00000000 08:01 9 $app/base.apk\n" +
                "4000-5000 r-xp 00008000 08:01 9 $app/base.apk\n" +
                "5000-6000 r-xp 00000000 08:01 9 $app/lib/arm64/libapp.so\nmaps-end\n"
        val crash =
            NativeRecord("$app/base.apk", "$app/lib/arm64", { 9L }) { path, offset, limit ->
                val (start, name) =
                    when {
                        path.endsWith("base.apk") && offset >= 0x8000 -> 0x8000L to "libembedded.so"
                        path.endsWith("libapp.so") -> 0L to "libapp.so"
                        else -> return@NativeRecord byteArrayOf()
                    }
                elf(true, 183, name).drop((offset - start).toInt()).take(limit).toByteArray()
            }.read(file.apply { writeText(text) }, 42)!!.crash
        assertEquals(
            listOf("base.odex", "base.vdex", "base.apk", "libembedded.so", "libapp.so"),
            crash.modules.map { it.jsonObject["name"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf(false, false, false, true, true),
            crash.frames.map { it.jsonObject["in_app"]!!.jsonPrimitive.boolean },
        )
    }

    @Test fun unavailableAndPartial() {
        val crash = read(record(context = "{").substringBefore("maps-end"))!!
        assertTrue(crash.context.isEmpty())
        assertEquals(Json.parseToJsonElement("""[{"name":"one.so","base":"0x1000"},{"name":"libc.so","base":"0x3000"}]"""), crash.modules)
        val partial = read(record().substringBefore("frames-end"))!!
        assertTrue(partial.frames.isEmpty() && partial.modules.isEmpty())
        assertEquals("SIGSEGV", partial.type)
        assertEquals("Invalid memory access", partial.message)
    }

    @Test fun rejectsBadHeaders() {
        for (magic in listOf("", "other 1\n", "duckpanel-native 0\n", "duckpanel-native 2\n")) {
            assertNull(read(magic + record().substringAfter('\n')))
            assertFalse(file.exists())
        }
        assertNull(read(""))
        assertNull(read(record().replace("pid 42\n", "")))
        assertNull(read(record().replace("signal 11\n", "")))
        assertNull(read(record(99)))
    }

    @Test fun signals() {
        val cases =
            mapOf(
                11 to "SIGSEGV Invalid memory access",
                7 to "SIGBUS Bus error",
                8 to "SIGFPE Arithmetic exception",
                4 to "SIGILL Illegal instruction",
                6 to "SIGABRT Abort",
                5 to "SIGTRAP Trace or breakpoint trap",
                31 to "SIGSYS Bad system call",
            )
        for ((signal, expected) in cases) {
            val crash = read(record(signal))!!
            assertEquals(expected, "${crash.type} ${crash.message}")
        }
        assertEquals("Permission denied", read(record(code = 2))!!.message)
    }

    private fun elf(
        wide: Boolean,
        machine: Int,
        name: String,
    ): ByteArray {
        val b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        val header = if (wide) 64 else 52
        val stride = if (wide) 56 else 32
        b
            .putInt(0x464c457f)
            .put(if (wide) 2 else 1)
            .put(1)
            .put(1)
        b.putShort(18, machine.toShort()).putInt(if (wide) 32 else 28, header)
        b.position(if (wide) 52 else 40)
        b.putShort(header.toShort()).putShort(stride.toShort()).putShort(3)

        fun segment(
            index: Int,
            type: Int,
            offset: Int,
            size: Int,
        ) {
            val p = header + index * stride
            b.putInt(p, type).putInt(p + (if (wide) 8 else 4), offset)
            b.putInt(p + (if (wide) 16 else 8), 4096 + offset)
            b.putInt(p + (if (wide) 32 else 16), size)
        }
        segment(0, 1, 0, 512)
        segment(1, 4, 256, 20)
        segment(2, 2, 320, 48)
        b.position(256)
        b
            .putInt(4)
            .putInt(3)
            .putInt(3)
            .putInt(0x554e47)
            .putInt(0xffaf00)
        b.position(320)
        for (value in listOf(5, 4096 + 400, 14, 1, 0, 0)) {
            if (wide) b.putLong(value.toLong()) else b.putInt(value)
        }
        b.position(401)
        b.put(name.toByteArray())
        return b.array()
    }
}
