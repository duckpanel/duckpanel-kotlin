package io.duckpanel.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TombstoneTest {
    private val app = "/data/app/~~4sytRLcyMdy6phsHDBlbag==/demo.duckpanel-8fDBWG4ct6sTnzz8qXS3LQ=="
    private val abortApp = "/data/app/~~U6-3PotggWpgc3QBJhZQmQ==/demo.duckpanel-tIAsaM67IfjsFgLNsM5Sjw=="

    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readBytes()

    private fun JsonArray.field(key: String) = map { it.jsonObject[key]?.jsonPrimitive?.content }

    private fun strings(element: JsonElement): List<String> =
        when (element) {
            is JsonObject -> element.values.flatMap(::strings)
            is JsonArray -> element.flatMap(::strings)
            is JsonPrimitive -> if (element.isString) listOf(element.content) else emptyList()
        }

    @Test fun realSegfault() {
        val tombstone = Tombstone.read(fixture("tombstone-arm64.pb"), "$app/base.apk", "$app/lib/arm64")!!
        assertEquals(listOf(6182, 6182, 11, 1), listOf(tombstone.pid, tombstone.tid, tombstone.signal, tombstone.code))
        assertNull(tombstone.abortMessage)
        assertEquals(28, tombstone.frames.size)
        assertEquals(
            listOf(
                "libdemo.so",
                "libart.so",
                "base.vdex",
                "boot-framework.oat",
                "boot.oat",
                "libandroid_runtime.so",
                "app_process64",
                "libc.so",
            ),
            tombstone.modules.field("name"),
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"name":"libdemo.so","base":"0x71cee30000","arch":"arm64","debug_id":"3bceb05c275096e34107589fc02e6498cceae603"}""",
            ),
            tombstone.modules[0],
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"name":"libart.so","base":"0x7209c00000","arch":"arm64","debug_id":"e65c6c7e332651ccb61659e8a99bbbd5"}""",
            ),
            tombstone.modules[1],
        )
        assertEquals(Json.parseToJsonElement("""{"name":"base.vdex","base":"0x74be806000"}"""), tombstone.modules[2])
        assertEquals(
            Json.parseToJsonElement(
                """[{"kind":"native","addr":"0x71cee3071c","module":0,"in_app":true,"function":"crash_c"},
                    {"kind":"native","addr":"0x71cee30734","module":0,"in_app":true,"function":"crash_b"},
                    {"kind":"native","addr":"0x71cee3074c","module":0,"in_app":true,"function":"crash_a"},
                    {"kind":"native","addr":"0x7209eb03a4","module":1,"in_app":false,"function":"art_quick_generic_jni_trampoline"}]""",
            ),
            JsonArray(tombstone.frames.take(4)),
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"kind":"native","addr":"0x74c4105958","module":7,"in_app":false,"function":"__libc_init"}""",
            ),
            tombstone.frames[27],
        )
        assertEquals(
            "demo.duckpanel.MainActivity.act\$lambda\$0",
            tombstone.frames[5]
                .jsonObject["function"]!!
                .jsonPrimitive.content,
        )
        assertEquals(List(28) { it < 3 }, tombstone.frames.map { it.jsonObject["in_app"]!!.jsonPrimitive.boolean })
        assertTrue(strings(tombstone.frames).isNotEmpty())
        assertTrue(strings(JsonArray(tombstone.frames + tombstone.modules)).none { '/' in it })

        val other = Tombstone.read(fixture("tombstone-arm64.pb"), "/data/app/other/base.apk", "/data/app/other/lib/arm64")!!
        assertTrue(other.frames.none { it.jsonObject["in_app"]!!.jsonPrimitive.boolean })
    }

    @Test fun realAbort() {
        val tombstone = Tombstone.read(fixture("tombstone-arm64-abort.pb"), "$abortApp/base.apk", "")!!
        assertEquals(listOf(7422, 7422, 6, -1), listOf(tombstone.pid, tombstone.tid, tombstone.signal, tombstone.code))
        assertEquals("demo abort: invariant broken", tombstone.abortMessage)
        assertEquals(27, tombstone.frames.size)
        assertEquals(
            Json.parseToJsonElement(
                """[{"kind":"native","addr":"0x74c4112940","module":0,"in_app":false,"function":"abort"},
                    {"kind":"native","addr":"0x71cee24888","module":1,"in_app":true,"function":"Java_demo_duckpanel_Native_abortWithMessage"}]""",
            ),
            JsonArray(tombstone.frames.take(2)),
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"name":"libdemo.so","base":"0x71cee24000","arch":"arm64","debug_id":"93ab7a16ec9009ce1f74ace364e13301f916a1ca"}""",
            ),
            tombstone.modules[1],
        )
    }

    // A small protobuf writer for constructed tombstones.
    private class Proto {
        private val out = ByteArrayOutputStream()

        fun varint(value: Long) =
            apply {
                var v = value
                while (v and 0x7fL.inv() != 0L) {
                    out.write(((v and 0x7f) or 0x80).toInt())
                    v = v ushr 7
                }
                out.write(v.toInt())
            }

        fun int(
            field: Int,
            value: Long,
        ) = varint(field.toLong() shl 3).varint(value)

        fun bytes(
            field: Int,
            value: ByteArray,
        ) = apply {
            varint((field.toLong() shl 3) or 2).varint(value.size.toLong())
            out.write(value)
        }

        fun text(
            field: Int,
            value: String,
        ) = bytes(field, value.toByteArray())

        fun message(
            field: Int,
            value: Proto,
        ) = bytes(field, value.build())

        fun fixed64(field: Int) = apply { varint((field.toLong() shl 3) or 1).raw(ByteArray(8) { 0x7f }) }

        fun fixed32(field: Int) = apply { varint((field.toLong() shl 3) or 5).raw(ByteArray(4) { 0x7f }) }

        fun unknown() =
            int(99, -1)
                .fixed64(98)
                .fixed32(97)
                .text(96, "/ignored")
                .message(95, Proto().int(1, 1))

        fun raw(value: ByteArray) = apply { out.write(value) }

        fun build(): ByteArray = out.toByteArray()
    }

    private data class Frame(
        val pc: Long,
        val relPc: Long = pc - 0x1000,
        val file: String = "/app/lib/libone.so",
        val function: String = "",
        val buildId: String = "",
    )

    private fun tombstone(
        frames: List<Frame>,
        arch: Long = 1,
        tid: Long = 43,
        key: Long = 43,
        threadId: Long = tid,
        mappings: List<Pair<Long, Long>> = listOf(0x1000L to 0x100000L),
        unknown: Boolean = false,
        abort: String? = null,
    ): ByteArray {
        val thread = Proto().int(1, threadId)
        if (unknown) thread.unknown()
        for (frame in frames) {
            val proto = Proto().int(1, frame.relPc).int(2, frame.pc)
            if (unknown) proto.unknown()
            if (frame.function.isNotEmpty()) proto.text(4, frame.function)
            proto.text(6, frame.file)
            if (frame.buildId.isNotEmpty()) proto.text(8, frame.buildId)
            thread.message(4, proto)
        }
        val signal = Proto().int(1, 11)
        if (unknown) signal.unknown()
        signal.int(3, 1)
        val out = Proto()
        if (unknown) out.unknown()
        out
            .int(1, arch)
            .int(5, 42)
            .int(6, tid)
            .message(10, signal)
        abort?.let { out.text(14, it) }
        out.message(16, Proto().int(1, 7).message(2, Proto().int(1, 7).message(4, Proto().int(1, 0).int(2, 0x2000).text(6, "/other.so"))))
        out.message(16, Proto().int(1, key).message(2, thread))
        for ((begin, end) in mappings) out.message(17, Proto().int(1, begin).int(2, end))
        if (unknown) out.unknown()
        return out.build()
    }

    private fun read(
        bytes: ByteArray,
        sourceDir: String = "/app/base.apk",
        nativeLibraryDir: String = "/app/lib",
    ) = Tombstone.read(bytes, sourceDir, nativeLibraryDir)

    @Test fun constructedWithUnknownFields() {
        val frames = listOf(Frame(0x2010, function = "one", buildId = "abcd"), Frame(0x2020))
        for (unknown in listOf(false, true)) {
            val tombstone = read(tombstone(frames, unknown = unknown, abort = "boom"))!!
            assertEquals(listOf(42, 43, 11, 1), listOf(tombstone.pid, tombstone.tid, tombstone.signal, tombstone.code))
            assertEquals("boom", tombstone.abortMessage)
            assertEquals(
                Json.parseToJsonElement(
                    """[{"kind":"native","addr":"0x2010","module":0,"in_app":true,"function":"one"},
                        {"kind":"native","addr":"0x2024","module":0,"in_app":true}]""",
                ),
                tombstone.frames,
            )
            assertEquals(
                Json.parseToJsonElement("""[{"name":"libone.so","base":"0x1000","arch":"arm64","debug_id":"abcd"}]"""),
                tombstone.modules,
            )
        }
    }

    @Test fun negativeCodeAndThreadFoundById() {
        val signal = Proto().int(1, 6).int(3, -1)
        val thread = Proto().int(1, 43).message(4, Proto().int(1, 0x10).int(2, 0x2010).text(6, "/app/lib/libone.so"))
        val bytes =
            Proto()
                .int(1, 1)
                .int(6, 43)
                .message(10, signal)
                .message(16, Proto().int(1, 0).message(2, thread))
                .build()
        val tombstone = read(bytes + Proto().message(17, Proto().int(1, 0x1000).int(2, 0x3000)).build())!!
        assertEquals(listOf(6, -1), listOf(tombstone.signal, tombstone.code))
    }

    @Test fun dropsUnusableFrames() {
        val frames =
            listOf(
                Frame(0x200000),
                Frame(0x2000, relPc = 0x2001),
                Frame(0x3000, file = "[anon:dalvik-jit]"),
                Frame(0x3010, file = "/memfd:jit-cache (deleted)"),
                Frame(0x3020, file = ""),
                Frame(0x4000, function = "kept"),
                Frame(0x4010, relPc = 0x3000),
                Frame(0x4020),
            )
        val tombstone = read(tombstone(frames))!!
        assertEquals(listOf("0x4000", "0x4024"), tombstone.frames.field("addr"))
        assertEquals(listOf("kept", null), tombstone.frames.field("function"))
        assertEquals(listOf("0x1000"), tombstone.modules.field("base"))
        assertNull(read(tombstone(frames.take(5))))
        assertNull(read(tombstone(listOf(Frame(0x2000)), mappings = emptyList())))
        assertNotNull(read(tombstone(listOf(Frame(0x2000)), mappings = listOf(0x2000L to 0x2001L))))
        assertNull(read(tombstone(listOf(Frame(0x2001)), mappings = listOf(0x2000L to 0x2001L))))
    }

    @Test fun highAddressesCompareUnsigned() {
        val pc = -0x1000L
        val tombstone = read(tombstone(listOf(Frame(pc, relPc = 0x10)), mappings = listOf(-0x2000L to -0x10L)))!!
        assertEquals(listOf("0xfffffffffffff000"), tombstone.frames.field("addr"))
        assertEquals(listOf("0xffffffffffffeff0"), tombstone.modules.field("base"))
        assertNull(read(tombstone(listOf(Frame(0x2000, relPc = pc)))))
    }

    @Test fun modulesAndInApp() {
        val frames =
            listOf(
                Frame(0x2000, file = "/app/base.apk!libone.so", buildId = "0a0b"),
                Frame(0x2100, relPc = 0x1000, file = "/app/base.apk!libone.so"),
                Frame(0x3000, file = "/app/lib/libtwo.so", buildId = "ABCD"),
                Frame(0x4000, file = "/system/lib64/libc.so", buildId = "abc"),
                Frame(0x5000, file = "/app/oat/arm64/base.odex", buildId = "abcx"),
                Frame(0x6000, file = "/app/lib/libduckpanel.so"),
                Frame(0x7000, file = "/applications/libthree.so"),
                Frame(0x8000, file = "/app/base.apk!lib/arm64-v8a/libfour.so"),
            )
        val tombstone = read(tombstone(frames))!!
        assertEquals(
            Json.parseToJsonElement(
                """[{"name":"libone.so","base":"0x1000","arch":"arm64","debug_id":"0a0b"},
                    {"name":"libtwo.so","base":"0x1000"},
                    {"name":"libc.so","base":"0x1000"},
                    {"name":"base.odex","base":"0x1000"},
                    {"name":"libduckpanel.so","base":"0x1000"},
                    {"name":"libthree.so","base":"0x1000"},
                    {"name":"libfour.so","base":"0x1000"}]""",
            ),
            tombstone.modules,
        )
        assertEquals(listOf("0", "1", "2", "3", "4", "5", "6"), tombstone.frames.field("module"))
        assertEquals(
            listOf(true, true, false, false, false, false, true),
            tombstone.frames.map { it.jsonObject["in_app"]!!.jsonPrimitive.boolean },
        )
        val outside = read(tombstone(frames), "/elsewhere/base.apk", "")!!
        assertTrue(outside.frames.none { it.jsonObject["in_app"]!!.jsonPrimitive.boolean })
        val blank = read(tombstone(frames), "", "/app/lib/")!!
        assertEquals(
            listOf(false, true, false, false, false, false, false),
            blank.frames.map { it.jsonObject["in_app"]!!.jsonPrimitive.boolean },
        )
    }

    @Test fun architectures() {
        val frames = listOf(Frame(0x2000, buildId = "ab"), Frame(0x2010), Frame(0x2020))
        val cases = mapOf(0L to ("arm" to 2), 1L to ("arm64" to 4), 2L to ("x86" to 1), 3L to ("x86_64" to 1), 9L to (null to 0))
        for ((arch, expected) in cases) {
            val tombstone = read(tombstone(frames, arch = arch))!!
            val (name, step) = expected
            assertEquals(
                name,
                tombstone.modules[0]
                    .jsonObject["arch"]
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals(listOf(0x2000L, 0x2010L + step, 0x2020L + step).map { "0x${it.toString(16)}" }, tombstone.frames.field("addr"))
        }
    }

    @Test fun keepsFirstHundredFrames() {
        val tombstone = read(tombstone(List(150) { Frame(0x2000L + it * 0x10) }))!!
        assertEquals(100, tombstone.frames.size)
        assertEquals(
            "0x${(0x2000 + 99 * 0x10 + 4).toString(16)}",
            tombstone.frames
                .last()
                .jsonObject["addr"]!!
                .jsonPrimitive.content,
        )
    }

    @Test fun crashedThread() {
        val frames = listOf(Frame(0x2000))
        assertNull(read(tombstone(frames, key = 44, threadId = 45)))
        assertNotNull(read(tombstone(frames, key = 44)))
        assertNotNull(read(tombstone(frames, threadId = 45)))
    }

    @Test fun unreadable() {
        val good = fixture("tombstone-arm64.pb")
        assertNull(read(good.copyOf(good.size / 2)))
        assertNull(read(good.copyOf(good.size - 1)))
        assertNull(read(byteArrayOf()))
        assertNull(read(byteArrayOf(0x08, 0x80.toByte())))
        assertNull(read(byteArrayOf(0x0a, 0x05, 0x01)))
        assertNull(read(good + byteArrayOf(0x0b)))
        assertNull(read(good + byteArrayOf(0x0c)))
        assertNull(read(good + byteArrayOf(0x0e)))
        assertNull(read(good + byteArrayOf(0x08) + ByteArray(10) { 0x80.toByte() } + byteArrayOf(0)))
        assertNotNull(read(good + byteArrayOf(0x08) + ByteArray(9) { 0x80.toByte() } + byteArrayOf(1)))
    }

    @Test fun sizeCap() {
        val good = fixture("tombstone-arm64.pb")
        val cap = 8 * 1024 * 1024

        fun padded(total: Int): ByteArray {
            val length = total - good.size - 2 - 4
            return Proto()
                .raw(good)
                .bytes(50, ByteArray(length))
                .build()
                .also { check(it.size == total) }
        }
        assertNotNull(read(padded(cap)))
        assertNull(read(padded(cap + 1)))
    }
}
