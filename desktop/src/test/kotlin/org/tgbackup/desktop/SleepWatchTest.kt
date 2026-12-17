package org.tgbackup.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SleepWatchTest {
    @Test
    fun gapUnderTwoMinutesIsZero() {
        val w = SleepWatch({ 0L })
        assertEquals(0L, w.gap(0, 30_000))
        assertEquals(0L, w.gap(0, 30_000 + 119_999))
    }

    @Test
    fun aTenMinuteGapIsReported() {
        val w = SleepWatch({ 0L })
        assertEquals(600_000L, w.gap(1_000, 1_000 + 30_000 + 600_000))
    }

    @Test
    fun checkMeasuresFromTheLastCheck() {
        var now = 0L
        val w = SleepWatch({ now })
        w.reset()
        now = 30_000
        assertNull(w.check())
        now += 30_000 + 600_000
        assertEquals(SleepWatch.Stall(600_000, null), w.check())
        now += 30_000
        assertNull(w.check())
    }

    @Test
    fun withoutAnAwakeClockAStallCountsAsSleep() {
        assertTrue(SleepWatch.Stall(600_000, null).isSleep)
    }

    @Test
    fun theAwakeClockStoppingMeansThePcSlept() {
        var wall = 0L
        var awake = 0L
        val w = SleepWatch({ wall }, { awake })
        w.reset()
        wall += 30_000 + 600_000
        awake += 30_000 // the awake clock stood still for the 10 minutes
        val s = w.check()!!
        assertEquals(600_000L, s.sleptMs)
        assertTrue(s.isSleep)
    }

    @Test
    fun theAwakeClockRunningMeansTheProgramFroze() {
        var wall = 0L
        var awake = 0L
        val w = SleepWatch({ wall }, { awake })
        w.reset()
        wall += 30_000 + 600_000
        awake += 30_000 + 600_000 // the PC was awake the whole time
        val s = w.check()!!
        assertEquals(0L, s.sleptMs)
        assertFalse(s.isSleep)
    }
}
