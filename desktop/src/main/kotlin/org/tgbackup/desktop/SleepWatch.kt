package org.tgbackup.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.ptr.LongByReference

/**
 * Notices that the program did not run for a while during work: DesktopApp calls [check] every [tickMs] while busy. A
 * wall-clock step longer than the tick by at least [gapMs] is a stall. With [awakeClock] (time that stops while the PC
 * sleeps) the stall is told apart: the PC slept, or it was awake and the program was frozen (on 17/12/2026 a program
 * that ran out of memory froze while Windows paged, and that was reported as a sleep).
 */
class SleepWatch(
    private val clock: () -> Long,
    private val awakeClock: (() -> Long)? = null,
    val tickMs: Long = 30_000,
    private val gapMs: Long = 120_000,
) {
    /** A stall of [gapMs] beyond one tick: [sleptMs] of it the PC slept, null when that is unknown (no awake clock). */
    data class Stall(val gapMs: Long, val sleptMs: Long?) {
        /** The PC slept (or nothing tells otherwise); false = the PC was awake and the program did not run. */
        val isSleep: Boolean get() = sleptMs == null || sleptMs * 2 >= gapMs
    }

    private var last: Long? = null
    private var lastAwake: Long? = null

    /** Starts measuring from now (work started). */
    @Synchronized
    fun reset() {
        last = clock()
        lastAwake = awakeClock?.invoke()
    }

    /** The stall since the previous [check] or [reset]; null when there was none (and the first time). */
    @Synchronized
    fun check(): Stall? {
        val now = clock()
        val awake = awakeClock?.invoke()
        val prev = last
        val prevAwake = lastAwake
        last = now
        lastAwake = awake
        if (prev == null) return null
        val beyond = gap(prev, now).takeIf { it > 0 } ?: return null
        val slept = if (awake != null && prevAwake != null) {
            ((now - prev) - (awake - prevAwake)).coerceIn(0, beyond)
        } else {
            null
        }
        return Stall(beyond, slept)
    }

    /** The ms between two wall-clock reads beyond one [tickMs]; 0 when under [gapMs]. */
    fun gap(prevWall: Long, nowWall: Long): Long {
        val beyond = nowWall - prevWall - tickMs
        return if (beyond < gapMs) 0 else beyond
    }
}

private interface UnbiasedTime : Library {
    fun QueryUnbiasedInterruptTime(time: LongByReference): Boolean
}

/**
 * Milliseconds that do not count the PC's sleep (Windows' unbiased interrupt time), or null off Windows or when the
 * call is missing.
 */
fun awakeClockForCurrentOs(): (() -> Long)? {
    if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return null
    val lib = runCatching { Native.load("kernel32", UnbiasedTime::class.java) }.getOrNull() ?: return null
    val read = {
        val r = LongByReference()
        if (lib.QueryUnbiasedInterruptTime(r)) r.value / 10_000 else -1L
    }
    return if (runCatching { read() }.getOrDefault(-1L) < 0) null else read
}
