package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

internal const val SUMMARY_WINDOW_MS = 60_000L
internal val FRAME_LADDER = intArrayOf(4, 8, 12, 17, 25, 33, 50, 75, 100, 150, 250, 400, 700, 1000, 2000)
internal val CALL_LADDER = intArrayOf(10, 25, 50, 100, 150, 250, 400, 600, 1000, 1500, 2500, 4000, 6000, 10000, 30000)

internal fun bucket(
    ladder: IntArray,
    ms: Long,
): Int {
    for (i in ladder.indices) if (ms <= ladder[i]) return i
    return ladder.size
}

internal class Histogram {
    private val counts = LongArray(16)
    var failed = 0L

    fun add(index: Int) {
        counts[index]++
    }

    fun buckets() = JsonArray(counts.map { JsonPrimitive(it) })
}

internal class Summaries(
    val start: Double,
) {
    val frames = mutableMapOf<String, Histogram>()
    val calls = mutableMapOf<Pair<String, String>, Histogram>()

    fun frame(
        scene: String,
        ms: Long,
    ) {
        val key = if (frames.size < 10 || scene in frames) scene else "other"
        frames.getOrPut(key) { Histogram() }.add(bucket(FRAME_LADDER, ms))
    }

    fun call(
        endpoint: String,
        method: String,
        ms: Long,
        failed: Boolean,
    ) {
        val pair = endpoint to method.uppercase()
        val key = if (calls.size < 50 || pair in calls) pair else "other" to "OTHER"
        val histogram = calls.getOrPut(key) { Histogram() }
        histogram.add(bucket(CALL_LADDER, ms))
        if (failed) histogram.failed++
    }
}
