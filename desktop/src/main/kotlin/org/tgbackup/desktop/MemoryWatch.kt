package org.tgbackup.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Structure
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT
import java.io.File
import java.lang.management.ManagementFactory

/**
 * One reading of the program's memory. [privateBytes] is the whole process's commit (Java + TDLib + everything else;
 * what ran out on 17/12/2026 at 44.5 GB), [workingSet] the part in RAM; null when the OS gives no number.
 */
data class MemSample(
    val privateBytes: Long?,
    val workingSet: Long?,
    val heapUsed: Long,
    val heapCommitted: Long,
    val heapMax: Long,
    val totalRam: Long?,
) {
    /** The memory outside the Java heap (TDLib's, mostly), when the process total is known. */
    val nativeBytes: Long? get() = privateBytes?.let { (it - heapCommitted).coerceAtLeast(0) }

    /** The log's short form: "תהליך 1,080MB (מחוץ ל-Java 920MB), Java 48/160MB". */
    fun describe(): String {
        val mb = { b: Long -> "%,dMB".format(b / MB) }
        val proc = privateBytes?.let { "תהליך ${mb(it)} (מחוץ ל-Java ${mb(nativeBytes!!)}), " }.orEmpty()
        return "${proc}Java ${heapUsed / MB}/${mb(heapCommitted)}"
    }

    companion object {
        const val MB = 1024L * 1024
    }
}

/** PROCESS_MEMORY_COUNTERS_EX (64-bit Windows: SIZE_T = 8 bytes). jna-platform 5.19 has no binding for it. */
@Structure.FieldOrder(
    "cb", "PageFaultCount", "PeakWorkingSetSize", "WorkingSetSize", "QuotaPeakPagedPoolUsage", "QuotaPagedPoolUsage",
    "QuotaPeakNonPagedPoolUsage", "QuotaNonPagedPoolUsage", "PagefileUsage", "PeakPagefileUsage", "PrivateUsage",
)
class MemoryCounters : Structure() {
    @JvmField var cb: Int = 0
    @JvmField var PageFaultCount: Int = 0
    @JvmField var PeakWorkingSetSize: Long = 0
    @JvmField var WorkingSetSize: Long = 0
    @JvmField var QuotaPeakPagedPoolUsage: Long = 0
    @JvmField var QuotaPagedPoolUsage: Long = 0
    @JvmField var QuotaPeakNonPagedPoolUsage: Long = 0
    @JvmField var QuotaNonPagedPoolUsage: Long = 0
    @JvmField var PagefileUsage: Long = 0
    @JvmField var PeakPagefileUsage: Long = 0
    @JvmField var PrivateUsage: Long = 0
}

private interface ProcessCounters : Library {
    fun K32GetProcessMemoryInfo(process: WinNT.HANDLE, counters: MemoryCounters, cb: Int): Boolean
}

/** Reads [MemSample]s: Windows' process counters, /proc elsewhere. */
object ProcessMemory {
    private val psapi by lazy { Native.load("kernel32", ProcessCounters::class.java) }

    fun sample(): MemSample {
        val rt = Runtime.getRuntime()
        val (priv, ws) = runCatching { processCounters() }.getOrDefault(null to null)
        val total = runCatching {
            (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize
        }.getOrNull()?.takeIf { it > 0 }
        return MemSample(priv, ws, rt.totalMemory() - rt.freeMemory(), rt.totalMemory(), rt.maxMemory(), total)
    }

    private fun processCounters(): Pair<Long?, Long?> {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            val c = MemoryCounters()
            c.cb = c.size()
            if (!psapi.K32GetProcessMemoryInfo(Kernel32.INSTANCE.GetCurrentProcess(), c, c.size())) return null to null
            // PrivateUsage = the process's private commit (Task Manager's "Commit size"; what ran out on 17/12).
            return c.PrivateUsage to c.WorkingSetSize
        }
        val status = File("/proc/self/status").takeIf { it.exists() }?.readLines() ?: return null to null
        fun kb(key: String) = status.firstOrNull { it.startsWith(key) }?.filter { it.isDigit() }?.toLongOrNull()?.times(1024)
        return kb("VmRSS:") to kb("VmRSS:")
    }
}

/**
 * The step of memory use the program reached: [check] answers each step of [steps] (percent of the PC's RAM) once,
 * the first time the process passes it, and the highest one when several are passed at once.
 */
class MemoryAlarm(private val totalRam: Long, private val steps: List<Int> = listOf(25, 50, 75, 100, 150)) {
    private var reached = 0

    @Synchronized
    fun check(privateBytes: Long): Int? {
        if (totalRam <= 0) return null
        val pct = privateBytes * 100 / totalRam
        val top = steps.filter { it > reached && pct >= it }.maxOrNull() ?: return null
        reached = top
        return top
    }
}

/**
 * Counts the messages copied since the program started, from the jobs' cumulative totals: a job's growth is added,
 * a total that went down (a reset job) or a new job starts from its current number.
 */
class CopiedCounter {
    private val seen = HashMap<String, Long>()
    var sinceStart = 0L
        private set

    @Synchronized
    fun update(totals: Map<String, Long>): Long {
        for ((id, total) in totals) {
            val prev = seen[id]
            if (prev != null && total > prev) sinceStart += total - prev
            seen[id] = total
        }
        return sinceStart
    }
}

/** Kilobytes the process grew per message copied, or null before [minCopies] (too few to tell). */
fun kbPerMessage(growthBytes: Long, copied: Long, minCopies: Long = 1_000): Long? =
    if (copied < minCopies) null else growthBytes / copied / 1024
