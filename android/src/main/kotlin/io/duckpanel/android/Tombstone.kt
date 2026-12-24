package io.duckpanel.android

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

// Android's own record of a native crash (API 31+), AOSP debuggerd's tombstone.proto. Only the fields used here are read.
internal class Tombstone(
    val pid: Int,
    val tid: Int,
    val signal: Int,
    val code: Int,
    val abortMessage: String?,
    val frames: JsonArray,
    val modules: JsonArray,
) {
    // D2: an abort's own message says more than "Abort".
    fun message(fallback: String) = abortMessage?.takeIf { signal == 6 && it.isNotBlank() } ?: fallback

    private class Frame(
        val relPc: Long,
        val pc: Long,
        val function: String,
        val file: String,
        val buildId: String,
    )

    companion object {
        private const val MAX_SIZE = 8 * 1024 * 1024
        private val hex = Regex("([0-9a-f]{2})+")

        fun read(
            bytes: ByteArray,
            sourceDir: String,
            nativeLibraryDir: String,
        ): Tombstone? =
            runCatching {
                if (bytes.size > MAX_SIZE) return null
                var arch = -1L
                var pid = 0
                var tid = 0
                var signal = 0
                var code = 0
                var abortMessage: String? = null
                val threads = mutableListOf<Pair<Long, Wire>>()
                val mappings = mutableListOf<Pair<ULong, ULong>>()
                Wire(bytes, 0, bytes.size).fields { number, value, body ->
                    when (number) {
                        1 -> value?.let { arch = it }
                        5 -> value?.let { pid = it.toInt() }
                        6 -> value?.let { tid = it.toInt() }
                        10 ->
                            body?.fields { field, scalar, _ ->
                                if (field == 1) scalar?.let { signal = it.toInt() }
                                if (field == 3) scalar?.let { code = it.toInt() }
                            }
                        14 -> body?.let { abortMessage = it.text() }
                        16 -> {
                            var key = 0L
                            var thread: Wire? = null
                            body?.fields { field, scalar, message ->
                                if (field == 1) scalar?.let { key = it }
                                if (field == 2) message?.let { thread = it }
                            }
                            thread?.let { threads.add(key to it) }
                        }
                        17 -> {
                            var begin = 0L
                            var end = 0L
                            body?.fields { field, scalar, _ ->
                                if (field == 1) scalar?.let { begin = it }
                                if (field == 2) scalar?.let { end = it }
                            }
                            if (body != null) mappings.add(begin.toULong() to end.toULong())
                        }
                    }
                }
                val raw = mutableListOf<Frame>()
                for ((key, thread) in threads) {
                    var id = 0L
                    val list = mutableListOf<Frame>()
                    thread.fields { number, value, body ->
                        if (number == 1) value?.let { id = it }
                        if (number == 4 && body != null) list.add(frame(body))
                    }
                    if (key.toInt() == tid || id.toInt() == tid) {
                        raw.clear()
                        raw.addAll(list)
                    }
                }
                val (architecture, step) =
                    when (arch) {
                        0L -> "arm" to 2
                        1L -> "arm64" to 4
                        2L -> "x86" to 1
                        3L -> "x86_64" to 1
                        else -> null to 0
                    }
                val roots = listOfNotNull(File(sourceDir).parent, nativeLibraryDir).filter { it.isNotBlank() }
                val bases = mutableMapOf<String, Pair<Int, Long>>()
                val apps = mutableListOf<Boolean>()
                val modules = mutableListOf<JsonObject>()
                val frames = mutableListOf<JsonObject>()
                for (frame in raw) {
                    if (frames.size == 100) break
                    val pc = frame.pc.toULong()
                    if (!frame.file.startsWith("/") || frame.file.startsWith("/memfd:") || frame.relPc.toULong() > pc) continue
                    if (mappings.none { (begin, end) -> pc >= begin && pc < end }) continue
                    val base = frame.pc - frame.relPc
                    val (index, moduleBase) =
                        bases.getOrPut(frame.file) {
                            val name = frame.file.substringAfterLast('!').substringAfterLast('/')
                            val path = frame.file.substringBefore('!')
                            apps.add(
                                roots.any { path.startsWith(it.trimEnd('/') + "/") } &&
                                    name.endsWith(".so") &&
                                    name !in runtimeLibraries,
                            )
                            modules.add(
                                buildJsonObject {
                                    put("name", name)
                                    put("base", "0x${base.toULong().toString(16)}")
                                    if (frame.buildId.matches(hex)) {
                                        architecture?.let { put("arch", it) }
                                        put("debug_id", frame.buildId)
                                    }
                                },
                            )
                            modules.lastIndex to base
                        }
                    if (moduleBase != base) continue
                    val addr = if (frames.isEmpty()) pc else pc + step.toULong()
                    frames.add(
                        buildJsonObject {
                            put("kind", "native")
                            put("addr", "0x${addr.toString(16)}")
                            put("module", index)
                            put("in_app", apps[index])
                            if (frame.function.isNotEmpty()) put("function", frame.function)
                        },
                    )
                }
                if (frames.isEmpty()) return null
                Tombstone(pid, tid, signal, code, abortMessage, JsonArray(frames), JsonArray(modules))
            }.getOrNull()

        private fun frame(body: Wire): Frame {
            var relPc = 0L
            var pc = 0L
            var function = ""
            var file = ""
            var buildId = ""
            body.fields { number, value, message ->
                when (number) {
                    1 -> value?.let { relPc = it }
                    2 -> value?.let { pc = it }
                    4 -> message?.let { function = it.text() }
                    6 -> message?.let { file = it.text() }
                    8 -> message?.let { buildId = it.text() }
                }
            }
            return Frame(relPc, pc, function, file, buildId)
        }
    }
}

// Protobuf wire format over data[at, end): a field is a varint (value) or length-delimited (body); fixed sizes are skipped.
private class Wire(
    private val data: ByteArray,
    private var at: Int,
    private val end: Int,
) {
    private fun varint(): Long {
        var value = 0L
        for (shift in 0 until 70 step 7) {
            require(at < end)
            val byte = data[at++].toInt()
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return value
        }
        error("varint over 10 bytes")
    }

    private fun skip(count: Long): Int {
        require(count in 0..(end - at).toLong())
        return at.also { at += count.toInt() }
    }

    fun text() = data.decodeToString(at, end)

    fun fields(each: (number: Int, value: Long?, body: Wire?) -> Unit) {
        while (at < end) {
            val key = varint()
            val number = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> each(number, varint(), null)
                1 -> skip(8)
                2 -> {
                    val length = varint()
                    val start = skip(length)
                    each(number, null, Wire(data, start, at))
                }
                5 -> skip(4)
                else -> error("unsupported wire type")
            }
        }
    }
}
