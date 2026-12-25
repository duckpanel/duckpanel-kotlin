@file:OptIn(DuckpanelInternal::class)

package io.duckpanel.android

import io.duckpanel.DuckpanelInternal
import io.duckpanel.NativeCrash
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun readBytes(
    path: String,
    offset: Long,
    limit: Int,
): ByteArray =
    RandomAccessFile(path, "r").use {
        it.seek(offset)
        ByteArray((it.length() - offset).coerceIn(0, limit.toLong()).toInt()).also(it::readFully)
    }

internal class NativeRecord(
    sourceDir: String,
    nativeLibraryDir: String,
    private val inode: (String) -> Long?,
    private val bytes: (String, Long, Int) -> ByteArray = ::readBytes,
) {
    private val roots = listOfNotNull(File(sourceDir).parent, nativeLibraryDir).filter { it.isNotBlank() }

    fun read(
        file: File,
        previousPid: Int,
    ): Result? =
        runCatching {
            val length = file.length()
            if (length == 0L) return null
            val data = readBytes(file.path, 0, (4 * 1024 + 33) * 1024)
            val input = data.inputStream()

            fun line(): String? {
                val start = data.size - input.available()
                while (true) {
                    when (input.read()) {
                        -1 -> return null
                        10 -> return data.decodeToString(start, data.size - input.available() - 1)
                    }
                }
            }
            if (line() != "duckpanel-native 1") {
                file.delete()
                return null
            }
            require(length == data.size.toLong())

            fun field(key: String): String = line()!!.also { require(it.startsWith("$key ")) }.substringAfter(' ')
            require(field("pid").toInt() == previousPid)
            val tid = field("tid").toInt()
            require(tid > 0)
            val signal = field("signal").toInt()
            val code = field("code").toInt()
            require(field("fault").matches(Regex("0x[0-9a-f]{1,16}")))
            val time = field("time").toLong()
            val (type, message) = signalError(signal, code) ?: return null
            val size = field("context").toInt()
            require(size in 0..12288)
            val json = ByteArray(size)
            if (size > 0) require(input.read(json) == size)
            val context =
                runCatching { Json.parseToJsonElement(json.decodeToString(throwOnInvalidSequence = true)).jsonObject }
                    .getOrDefault(JsonObject(emptyMap()))
            val frames = mutableListOf<JsonObject>()
            val modules = mutableListOf<JsonObject>()
            val record = Result(NativeCrash(type, message, time, JsonArray(frames), JsonArray(modules), context), tid, signal)
            if (line() != "") return record
            val addresses = mutableListOf<Long>()
            while (true) {
                val row = line() ?: return record
                if (row == "frames-end") break
                if (!row.startsWith("frame 0x") || addresses.size == 100) return record
                addresses.add(row.substring(8).toLongOrNull(16) ?: return record)
            }
            if (line() != "maps") return record
            val mappings = generateSequence(::line).takeWhile { !it.endsWith("maps-end") }.mapNotNull(::mapping).toList()
            val indices = mutableMapOf<Mapping, Pair<Int, Boolean>>()
            val headers = mutableMapOf<Mapping, Boolean>()
            for ((i, address) in addresses.withIndex()) {
                val hit = mappings.indexOfFirst { address >= it.start && address < it.end }
                if (hit < 0) continue
                val target = mappings[hit]
                val candidates =
                    mappings
                        .subList(0, hit + 1)
                        .asReversed()
                        .asSequence()
                        .filter { it.path == target.path && it.inode == target.inode }
                val base =
                    candidates.firstOrNull {
                        headers.getOrPut(it) {
                            runCatching { bytes(it.path, it.offset, 4).contentEquals(elfMagic) }.getOrDefault(false)
                        }
                    } ?: candidates.firstOrNull { it.offset == 0L } ?: target
                val (index, app) =
                    indices.getOrPut(base) {
                        val elf =
                            if (headers[base] == true) {
                                runCatching { Elf(elfMagic + bytes(base.path, base.offset + 4, 65536 - 4)) }.getOrNull()
                            } else {
                                null
                            }
                        val name = (elf?.soname ?: base.path).substringAfterLast('/').substringAfterLast('\\')
                        modules.add(
                            buildJsonObject {
                                put("name", name)
                                put("base", "0x${base.start.toString(16)}")
                                elf?.arch?.let { put("arch", it) }
                                elf?.id?.let {
                                    if (runCatching { inode(base.path) }.getOrNull() == base.inode) put("debug_id", it)
                                }
                            },
                        )
                        modules.lastIndex to inApp(base.path, name, roots)
                    }
                // A return address into Thumb code has bit 0 set; the server subtracts 1 from every frame after
                // the first, so clear it to land in the call. ARM-mode addresses are 4-aligned; the pc never carries it.
                val arm = i > 0 && (modules[index]["arch"] as? JsonPrimitive)?.content == "arm"
                frames.add(
                    buildJsonObject {
                        put("kind", "native")
                        put("addr", "0x${(if (arm) address and 1L.inv() else address).toString(16)}")
                        put("module", index)
                        put("in_app", app)
                    },
                )
            }
            record
        }.getOrNull()

    class Result(
        val crash: NativeCrash,
        val tid: Int,
        val signal: Int,
    )
}

// The error type and message of a fatal signal; null for a signal that is not reported as a native crash.
internal fun signalError(
    signal: Int,
    code: Int,
): Pair<String, String>? =
    when (signal) {
        11 -> "SIGSEGV" to if (code == 2) "Permission denied" else "Invalid memory access"
        7 -> "SIGBUS" to "Bus error"
        8 -> "SIGFPE" to "Arithmetic exception"
        4 -> "SIGILL" to "Illegal instruction"
        6 -> "SIGABRT" to "Abort"
        5 -> "SIGTRAP" to "Trace or breakpoint trap"
        31 -> "SIGSYS" to "Bad system call"
        else -> null
    }

// Only the app's own native libraries are in-app, not its compiled Java code or bundled runtime libraries.
internal fun inApp(
    path: String,
    name: String,
    roots: List<String>,
) = roots.any { path.startsWith(it.trimEnd('/') + "/") } && name.endsWith(".so") && name !in runtimeLibraries

internal val runtimeLibraries = setOf("libduckpanel.so", "libc.so", "libart.so", "libandroid_runtime.so", "libc++_shared.so")
private val elfMagic = byteArrayOf(127, 69, 76, 70)
private val spaces = Regex("\\s+")

private data class Mapping(
    val start: Long,
    val end: Long,
    val offset: Long,
    val inode: Long,
    val path: String,
)

private fun mapping(line: String): Mapping? {
    val parts = line.split(spaces, limit = 6)
    if (parts.size != 6 || !parts[5].startsWith('/') || parts[5].startsWith("/memfd:")) return null
    val inode = parts[4].toLongOrNull() ?: return null
    if (inode == 0L) return null
    return Mapping(
        parts[0].substringBefore('-').toLongOrNull(16) ?: return null,
        parts[0].substringAfter('-').toLongOrNull(16) ?: return null,
        parts[2].toLongOrNull(16) ?: return null,
        inode,
        parts[5],
    )
}

// Android ELF files are little-endian. Only program headers are needed, even for stripped libraries.
private class Elf(
    private val data: ByteArray,
) {
    private val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private val wide = data[4].toInt() == 2
    private val word = if (wide) 8 else 4

    private fun short(at: Int) = buffer.getShort(at).toInt() and 65535

    private fun number(at: Int) = if (wide) buffer.getLong(at) else buffer.getInt(at).toLong() and 0xffffffffL

    private data class Segment(
        val type: Int,
        val offset: Long,
        val address: Long,
        val size: Long,
    )

    private val segments =
        run {
            require(data[5].toInt() == 1 && (wide || data[4].toInt() == 1))
            val start = number(if (wide) 32 else 28)
            val stride = short(if (wide) 54 else 42)
            val count = short(if (wide) 56 else 44)
            require(stride >= 6 * word && start in 0..data.size.toLong() && count <= (data.size - start) / stride)
            List(count) {
                val p = start.toInt() + it * stride
                Segment(buffer.getInt(p), number(p + word), number(p + 2 * word), number(p + 4 * word))
            }
        }

    val arch =
        when (short(18)) {
            183 -> "arm64"
            40 -> "arm"
            62 -> "x86_64"
            3 -> "x86"
            else -> null
        }

    val id = segments.filter { it.type == 4 }.firstNotNullOfOrNull { note(it) }
    val soname = segments.firstOrNull { it.type == 2 }?.let { dynamic(it) }

    private fun note(segment: Segment): String? {
        var p = segment.offset
        val end = minOf(data.size.toLong(), p + segment.size)
        while (p in 0..(end - 12)) {
            val at = p.toInt()
            val names = buffer.getInt(at)
            val size = buffer.getInt(at + 4)
            if (names < 0 || size < 0) return null
            val desc = p + 12 + ((names + 3L) and -4L)
            if (desc + size > end) return null
            if (names == 4 && size > 0 && buffer.getInt(at + 8) == 3 && buffer.getInt(at + 12) == 0x00554e47) {
                return data.copyOfRange(desc.toInt(), desc.toInt() + size).toHexString()
            }
            p = desc + ((size + 3L) and -4L)
        }
        return null
    }

    private fun dynamic(segment: Segment): String? {
        var table: Long? = null
        var name: Long? = null
        var p = segment.offset
        val end = minOf(data.size.toLong(), p + segment.size)
        while (p in 0..(end - 2 * word)) {
            val at = p.toInt()
            when (number(at)) {
                0L -> break
                5L -> table = number(at + word)
                14L -> name = number(at + word)
            }
            p += 2 * word
        }
        val address = table ?: return null
        val load = segments.firstOrNull { it.type == 1 && address >= it.address && address - it.address < it.size } ?: return null
        val start = load.offset + (address - load.address) + (name ?: return null)
        if (start !in 0L until data.size.toLong()) return null
        val zero = (start.toInt() until data.size).firstOrNull { data[it].toInt() == 0 } ?: return null
        return data.decodeToString(start.toInt(), zero).takeIf { it.isNotBlank() }
    }
}
