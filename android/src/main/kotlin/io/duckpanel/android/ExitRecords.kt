package io.duckpanel.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import io.duckpanel.DuckpanelInternal
import io.duckpanel.ExitRecord
import java.io.ByteArrayOutputStream
import android.app.ApplicationExitInfo as Info

@OptIn(DuckpanelInternal::class)
internal class ExitRecords(
    private val context: Context,
    private val sdk: Int = Build.VERSION.SDK_INT,
) {
    fun read(
        pid: Int,
        start: Long,
    ): ExitRecord? {
        if (Build.VERSION.SDK_INT < 30 || sdk < 30) return null
        return runCatching {
            val process = Application.getProcessName()
            context
                .getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 16)
                .filter { it.pid == pid && it.processName == process && it.timestamp >= start }
                .maxByOrNull { it.timestamp }
                ?.record()
        }.getOrNull()
    }

    // The time and tombstone of the newest native crash of `pid` at or after `start` (API 31+); null when missing or over 8 MiB.
    fun nativeTrace(
        pid: Int,
        start: Long = Long.MIN_VALUE,
    ): Pair<Long, ByteArray>? {
        if (Build.VERSION.SDK_INT < 31 || sdk < 31) return null
        return runCatching {
            val process = Application.getProcessName()
            val info =
                context
                    .getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(null, 0, 16)
                    .filter { it.pid == pid && it.processName == process && it.reason == Info.REASON_CRASH_NATIVE && it.timestamp >= start }
                    .maxByOrNull { it.timestamp } ?: return null
            info.traceInputStream?.use { stream ->
                val limit = 8 * 1024 * 1024
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (out.size() <= limit) {
                    val count = stream.read(chunk, 0, minOf(chunk.size, limit + 1 - out.size()))
                    if (count < 0) break
                    out.write(chunk, 0, count)
                }
                out.takeIf { it.size() <= limit }?.let { info.timestamp to it.toByteArray() }
            }
        }.getOrNull()
    }

    @RequiresApi(30)
    private fun Info.record(): ExitRecord? {
        val name =
            when (reason) {
                Info.REASON_ANR -> "ANR"
                Info.REASON_LOW_MEMORY -> "LOW_MEMORY"
                Info.REASON_CRASH -> "CRASH"
                Info.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                Info.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                Info.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
                else -> return null
            }
        val message = description.orEmpty().ifEmpty { name }
        return when (reason) {
            Info.REASON_ANR -> ExitRecord("anr", name, message, timestamp, stack = mainStack())
            Info.REASON_LOW_MEMORY -> {
                if (importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) return null
                ExitRecord("oom", "OutOfMemory", message, timestamp)
            }
            else -> ExitRecord("exit", name, message, timestamp)
        }
    }

    @RequiresApi(30)
    private fun Info.mainStack(): List<StackTraceElement> =
        runCatching {
            val bytes = ByteArray(512 * 1024)
            var size = 0
            traceInputStream?.use { stream ->
                while (size < bytes.size) {
                    val count = stream.read(bytes, size, bytes.size - size)
                    if (count <= 0) break
                    size += count
                }
            }
            bytes
                .decodeToString(0, size)
                .lineSequence()
                .dropWhile { !it.startsWith("\"main\"") }
                .drop(1)
                .takeWhile { it.isNotBlank() }
                .map { it.trim() }
                .filter { it.startsWith("at ") }
                .take(100)
                .map(::frame)
                .toList()
        }.getOrDefault(emptyList())

    private fun frame(line: String): StackTraceElement {
        val call = line.removePrefix("at ").substringBefore('(')
        require('.' in call && '(' in line && line.endsWith(')'))
        val owner = call.substringBeforeLast('.')
        val method = call.substringAfterLast('.')
        val source = line.substringAfter('(').dropLast(1)
        return when (source) {
            "Native Method" -> StackTraceElement(owner, method, null, -2)
            "Unknown Source" -> StackTraceElement(owner, method, null, -1)
            else -> StackTraceElement(owner, method, source.substringBeforeLast(':'), source.substringAfterLast(':').toInt())
        }
    }
}
