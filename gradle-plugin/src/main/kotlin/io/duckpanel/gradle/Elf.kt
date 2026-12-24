package io.duckpanel.gradle

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun File.skipReason(): String? =
    RandomAccessFile(this, "r").use { input ->
        if (input.length() < 4 || input.readInt() != 0x7f454c46) return "not ELF"
        val wide =
            when (input.read()) {
                1 -> false
                2 -> true
                else -> return "invalid ELF"
            }
        val order =
            when (input.read()) {
                1 -> ByteOrder.LITTLE_ENDIAN
                2 -> ByteOrder.BIG_ENDIAN
                else -> return "invalid ELF"
            }

        fun read(
            offset: Long,
            size: Int,
        ): ByteBuffer {
            input.seek(offset)
            return ByteBuffer.wrap(ByteArray(size).also(input::readFully)).order(order)
        }

        fun offset(pos: Long): Long = if (wide) read(pos, 8).long else read(pos, 4).int.toLong() and 0xffffffffL
        val table = offset(if (wide) 40 else 32)
        val header = read(if (wide) 58 else 46, 6)
        val stride = header.short.toInt() and 65535
        val count = header.short.toInt() and 65535
        val names = header.short.toInt() and 65535
        if (table <= 0 ||
            names !in 1 until count ||
            stride < (if (wide) 64 else 40) ||
            table > length() - stride.toLong() * count
        ) {
            return "stripped ELF"
        }
        val section = table + stride.toLong() * names
        val strings = offset(section + if (wide) 24 else 16)
        val size = offset(section + if (wide) 32 else 20)
        if (strings < 0 || size < 0 || strings > length() - size) return "invalid ELF"
        for (i in 1 until count) {
            val index = read(table + i.toLong() * stride, 4).int
            if (index <= 0 || index >= size) continue
            val name = read(strings + index, minOf(14L, size - index).toInt()).array().decodeToString()
            if (name.startsWith(".symtab\u0000") ||
                name.startsWith(".debug_info\u0000") ||
                name.startsWith(".zdebug_info\u0000")
            ) {
                return null
            }
        }
        "stripped ELF"
    }
