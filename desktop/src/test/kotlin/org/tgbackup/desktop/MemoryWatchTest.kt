package org.tgbackup.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MemoryWatchTest {
    private val gb = 1024L * 1024 * 1024

    @Test
    fun eachStepIsAnsweredOnce() {
        val a = MemoryAlarm(16 * gb)
        assertNull(a.check(3 * gb))
        assertEquals(25, a.check(4 * gb))
        assertNull(a.check(5 * gb))
        assertEquals(50, a.check(8 * gb))
        assertNull(a.check(8 * gb))
    }

    @Test
    fun aJumpPastSeveralStepsAnswersTheHighest() {
        val a = MemoryAlarm(16 * gb)
        assertEquals(100, a.check(17 * gb))
        assertNull(a.check(20 * gb))
        assertEquals(150, a.check(24 * gb))
    }

    @Test
    fun copiedCountsOnlyGrowthSinceStart() {
        val c = CopiedCounter()
        assertEquals(0, c.update(mapOf("a" to 1000L, "b" to 50L)))
        assertEquals(15, c.update(mapOf("a" to 1010L, "b" to 55L)))
        // b was reset, c is new: neither adds what it had before.
        assertEquals(15, c.update(mapOf("a" to 1010L, "b" to 0L, "c" to 400L)))
        assertEquals(22, c.update(mapOf("a" to 1012L, "b" to 2L, "c" to 403L)))
    }

    @Test
    fun perMessageNeedsEnoughCopies() {
        assertNull(kbPerMessage(10L * 1024 * 1024, 999))
        assertEquals(27, kbPerMessage(27L * 1024 * 1000, 1000))
    }

    @Test
    fun aSampleIsReadHere() {
        val s = ProcessMemory.sample()
        assertNotNull(s.heapMax)
        // On Linux CI the /proc numbers exist.
        if (System.getProperty("os.name").orEmpty().startsWith("Linux")) assertNotNull(s.privateBytes)
    }
}
