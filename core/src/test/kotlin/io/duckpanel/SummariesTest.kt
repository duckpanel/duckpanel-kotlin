package io.duckpanel

import kotlin.test.Test
import kotlin.test.assertEquals

class SummariesTest {
    @Test fun inclusiveBoundsAndOverflow() {
        val frames = IntArray(16)
        for (ms in listOf(3L, 4, 5, 16, 17, 18, 700, 701, 2001)) frames[bucket(FRAME_LADDER, ms)]++
        assertEquals(listOf(2, 1, 0, 2, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1), frames.toList())
        val calls = IntArray(16)
        for (ms in listOf(10L, 11, 30001)) calls[bucket(CALL_LADDER, ms)]++
        assertEquals(listOf(1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), calls.toList())
        assertEquals(0, bucket(CALL_LADDER, 5))
    }
}
