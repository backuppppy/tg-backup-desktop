package org.tgbackup.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.tgbackup.app.data.Store
import org.tgbackup.app.engine.JobManager
import org.tgbackup.app.engine.LogBus
import org.tgbackup.app.engine.SentryOnce
import io.sentry.SentryLevel
import org.tgbackup.app.export.ExportManager
import kotlinx.coroutines.flow.first
import org.tgbackup.app.tg.AccountClient
import org.tgbackup.app.tg.AccountManager
import org.tgbackup.app.tg.AuthUi
import org.tgbackup.desktop.remote.ProcessTailscale
import org.tgbackup.desktop.remote.RemoteAccessController
import org.tgbackup.desktop.remote.RemoteAuth
import org.tgbackup.desktop.remote.TailscaleCli
import org.tgbackup.desktop.remote.findTailscale
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Hosts the engine on the desktop: the replacement for the Android `App` and `BackupService`.
 *
 * [close] behaves like Android process death, not like "stop all": it never calls `jobs.stopAll()`
 * (that clears `autoResume`), so interrupted jobs come back on the next [start].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopApp(
    dataDir: Path,
    power: PowerRequests? = null,
    private val autostart: Autostart = Autostart.forCurrentOs(),
    /** The temporary "sleep after: never" while work runs (off under `--smoke`). Used only when [power] is null. */
    sleepOverride: Boolean = true,
    /** The phone access's Tailscale (a fake in tests and in the DevServer). */
    tailscale: TailscaleCli = ProcessTailscale(findTailscale()),
    /**
     * Starts the phone's server ([org.tgbackup.desktop.server.RemoteServer]) for the given tailnet names; Main.kt
     * builds it, as it needs the window server's locks. Called only while the phone access is on.
     */
    startRemoteServer: (names: () -> Set<String>) -> AutoCloseable = { error("the phone's server is not set up") },
    /**
     * Reads GitHub's latest official release ([Updates]). Only the program (Main.kt) passes [fetchLatestRelease]:
     * tests, the DevServer and the smokes never reach GitHub.
     */
    updateFetch: suspend (String) -> String? = { null },
    /** Starts a downloaded installer and ends the program (Main.kt); true when the installer started. */
    private val installUpdate: (installer: Path) -> Boolean = { false },
) : AutoCloseable {

    private val dir = Files.createDirectories(dataDir).toFile()
    private val closed = AtomicBoolean(false)

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val log = LogBus(dir)

    private val power: PowerRequests =
        power ?: PowerRequests.forCurrentOs(dir, sleepOverride, log = { log.info(it) }, warn = { log.warn(it) })
    private val sleepGuard = SleepGuard(this.power)
    private val sleepWatch = SleepWatch(System::currentTimeMillis, awakeClockForCurrentOs())

    /** The last power failure logged, so a call retried every tick logs (and reports) it once. */
    private var lastPowerError: String? = null
    val store = Store(dir)
    val accounts = AccountManager(dir, log) { runCatching { ProcessMemory.sample().describe() }.getOrDefault("") }
    val exports = ExportManager(dir, accounts, log)
    val jobs = JobManager(store, accounts, log, scope) { exports }
    /** Start with Windows, keep awake and the phone access (Settings). */
    val prefs = DesktopPrefs(dir)

    /** The phone's password and sessions. */
    val remoteAuth = RemoteAuth(dir)

    /** The update banner: official releases newer than this build, checked from [start]. */
    val updates = Updates(prefs, log, updateFetch, System::currentTimeMillis, scope, dataDir.resolve("updates"))

    /** "עדכן עכשיו": downloads the installer when needed, starts it and ends the program ([installUpdate]). */
    fun installUpdate() {
        updates.install(installUpdate)
    }

    /** The phone access: follows the Settings switch from [start]. */
    val remote = RemoteAccessController(
        prefs, remoteAuth, tailscale, startRemoteServer, log, scope,
        watchdogEveryMs = 30_000,
        onOutOfPorts = { failure ->
            // Off the watchdog: netstat may be slow with tens of thousands of connections.
            scope.launch(Dispatchers.IO) {
                val timeWait = runCatching { countTimeWait() }.getOrNull()
                SentryOnce.message("out-of-ports|$VERSION", "Windows ran out of local ports ($failure)", SentryLevel.WARNING) { s ->
                    timeWait?.let { s.setExtra("time_wait", it.toString()) }
                }
            }
        },
        onWatchdogRestart = { failure ->
            SentryOnce.message("remote-watchdog|$VERSION|$failure", "The phone server stopped answering ($failure) and was restarted", SentryLevel.WARNING)
        },
    )

    init {
        // Ktor's own WARN and ERROR lines (through SLF4J): into our log, and errors to Sentry once per message.
        KtorLogSink.sink = sink@{ level, logger, message, error ->
            if (!logger.startsWith("io.ktor")) return@sink
            log.warn("[שרת] $message" + (error?.let { " (${it::class.java.simpleName}: ${it.message})" } ?: ""))
            if (level == org.slf4j.event.Level.ERROR && error != null) {
                SentryOnce.exception("ktor|$VERSION|$logger|${error::class.java.name}", error) { s -> s.setTag("logger", logger) }
            }
        }
    }

    /**
     * An export is active until its job completes: `exports.running` keeps a finished export until it is dismissed, so this follows the
     * export job's completion (activeWhileRunning).
     */
    private val exportActive: Flow<Boolean> = exports.running.flatMapLatest { running ->
        if (running == null) {
            flowOf(false)
        } else {
            activeWhileRunning(running.job)
        }
    }

    /** A job or an export runs: the sleep guard's signal (without the Settings switch). */
    private val busy: StateFlow<Boolean> = busySignal(jobs.anyRunning, exportActive).stateIn(scope, SharingStarted.Eagerly, false)

    fun isBusy(): Boolean = busy.value

    /** Mirrors `App.onCreate()` (without Sentry and the foreground service) plus the `jobs.restore()` call. */
    fun start() {
        // First: a run that died with "sleep after: never" set puts the user's values back (it logs the line).
        runCatching { power.recover() }.onFailure { powerFailed(it) }

        if (store.migratedFromLegacy) {
            log.info("ההגדרות יובאו מהגרסה הקודמת. יש להתחבר מחדש לכל חשבון (פעם אחת).")
        }

        // The daily maintenance (idle refresh and storage cleanup); a job or an export keeps its account out of it.
        accounts.startMaintenance(scope, isBusy = { jobs.accountInUse(it) })

        // Keep one TDLib client per configured account.
        scope.launch {
            store.config.map { it.accounts }.distinctUntilChanged().collect { accounts.sync(it) }
        }
        // Settings → מטמון: the limit each account may keep.
        scope.launch {
            store.config.map { it.cache.perAccountMb }.distinctUntilChanged().collect { accounts.cacheLimitMb = it }
        }

        // Keep the PC awake while work runs ([busy]), unless switched off in Settings. Power calls can block (up to 5 s) or throw: they run
        // on IO and never break the collector.
        scope.launch(Dispatchers.IO) {
            sleepSignal(busy, prefs.value.map { it.keepAwake })
                .collect { active -> updateSleepGuard { sleepGuard.update(active) } }
        }

        // Every tick: notice a sleep that happened while work ran anyway, and retry a power call that failed.
        scope.launch(Dispatchers.IO) {
            var watching = false
            while (true) {
                if (busy.value && !watching) sleepWatch.reset()
                watching = busy.value
                delay(sleepWatch.tickMs)
                if (watching && busy.value) sleepWatch.check()?.let(::reportStall)
                // The guard's own last wanted state, read under its lock: never an older value than the collector's.
                updateSleepGuard { sleepGuard.retry() }
            }
        }

        // The program's memory, every minute: the log, Sentry on a step up, and the file a crash leaves behind.
        reportUncleanExit()
        scope.launch(Dispatchers.IO) { watchMemory() }

        // Dims the panel when nobody uses the PC while it is kept awake (the display stays on: see WindowsPowerRequests).
        scope.launch(Dispatchers.IO) {
            while (true) {
                // Dimmed: input is checked 8 times a second, so a touch brings the screen back at once.
                delay(if (power.isDimmed) 250 else 2_000)
                runCatching { power.idleTick(sleepGuard.state == true) }.onFailure { brightnessFailed(it) }
            }
        }

        // The Run value follows the switch, now and on every change (a moved exe is rewritten at launch).
        scope.launch(Dispatchers.IO) {
            prefs.value.map { it.autostart }.distinctUntilChanged().collect { on ->
                runCatching { autostart.apply(on) }
                    .onFailure { log.warn("עדכון ההפעלה עם Windows נכשל: ${it.message}") }
            }
        }

        // The source's latest id of every job, read without running it: once per client instance, when it first logs
        // in (which is also how a saved session comes back after launch, and a refreshed one after its refresh), and
        // right away for the jobs that have none. A map change (another account's refresh) does not read again for
        // instances already handled.
        val readyHandled = Collections.newSetFromMap(WeakHashMap<AccountClient, Boolean>())
        scope.launch {
            accounts.clients.collectLatest { clients ->
                coroutineScope {
                    clients.forEach { (id, client) ->
                        if (synchronized(readyHandled) { client in readyHandled }) return@forEach
                        launch {
                            client.auth.first { it is AuthUi.Ready }
                            if (!synchronized(readyHandled) { readyHandled.add(client) }) return@launch
                            // In the app scope: the next map change must not cancel it. After the account's refresh,
                            // whose gate is still open when the new instance becomes ready.
                            scope.launch {
                                accounts.awaitIdle(listOf(id))
                                store.config.value.jobs.filter { id in it.accountIds }.forEach { j ->
                                    launch { jobs.refreshLatest(j.id) }
                                }
                            }
                        }
                    }
                }
            }
        }
        store.config.value.jobs.filter { store.progress(it.id).latestId == 0L }.forEach { j ->
            scope.launch { jobs.refreshLatest(j.id) }
        }

        // What MainActivity and BackupService did on launch: bring interrupted jobs back.
        jobs.restore()

        // The phone access follows its switch (Tailscale calls run on IO).
        remote.start()

        // Official releases: now and every 24 h.
        updates.start()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // First: a refresh that already closed an account's instance does not open a new one now.
        accounts.beginShutdown()
        runCatching { exports.stop() }.onFailure { log.warn("עצירת הייצוא נכשלה: ${it.message}") }
        runBlocking {
            // Process-death equivalent: progress and autoResume stay on disk; nothing writes after this.
            if (withTimeoutOrNull(10.seconds) { scope.coroutineContext.job.cancelAndJoin() } == null) {
                log.warn("חלק מהמשימות לא נעצרו תוך 10 שניות")
            }
            // The phone access's loop is stopped with the scope: its server stops now; Tailscale's serve entry stays for the next launch.
            remote.close()
            // The jobs are stopped: Windows' sleep setting comes back now, not after the slow export and account closes.
            updateSleepGuard { sleepGuard.update(false) }
            exports.running.value?.job?.let { export ->
                // join() would start a still-lazy export: cancel one that has not started, then wait.
                if (!export.isActive && !export.isCompleted) export.cancel()
                withTimeoutOrNull(5.seconds) { export.join() }
            }
            val clients = accounts.clients.value.values
            val done = withTimeoutOrNull(15.seconds) {
                clients.map { c ->
                    async(Dispatchers.IO) {
                        runCatching { c.close() }.onFailure { log.warn("סגירת חשבון נכשלה: ${it.message}") }
                    }
                }.awaitAll()
            }
            if (done == null) log.warn("סגירת החשבונות לא הסתיימה תוך 15 שניות")
        }
        // A normal close (the memory loop stopped with the scope): the next start does not report a crash.
        runCatching { lastMemoryFile.delete() }
    }

    /** Runs one guard call; logs the change it made, or the failure. */
    private fun updateSleepGuard(call: () -> Boolean) {
        // Under the guard's lock (its methods lock the same object): the state read is the one this call set.
        runCatching { synchronized(sleepGuard) { call().takeIf { it }?.let { sleepGuard.state } } }
            .onSuccess { on ->
                synchronized(this) { lastPowerError = null }
                if (on != null) log.info(if (on) "מניעת שינה פעילה" else "מניעת שינה שוחררה")
            }
            .onFailure { powerFailed(it) }
    }

    @Volatile private var lastBrightnessError: String? = null

    /** A brightness call failed: logged once per distinct error (the dimmer itself waits a minute before retrying). */
    private fun brightnessFailed(e: Throwable) {
        val msg = e.message ?: e::class.java.simpleName
        if (msg == lastBrightnessError) return
        lastBrightnessError = msg
        log.warn("שינוי בהירות המסך נכשל: $msg")
    }

    private fun powerFailed(e: Throwable) {
        val msg = e.message ?: e::class.java.simpleName
        val first = synchronized(this) { (msg != lastPowerError).also { lastPowerError = msg } }
        if (!first) return
        log.warn("בקשת מניעת שינה נכשלה: $msg")
        SentryOnce.exception("power-request|$VERSION|${e::class.java.name}|$msg", e)
    }

    /**
     * The program did not run for a while during work: the PC slept, or it was awake and the program froze (short of
     * memory, Windows pages). The log, and Sentry once per version, kind and length, with the memory at that moment.
     */
    private fun reportStall(stall: SleepWatch.Stall) {
        val minutes = (stall.gapMs + 30_000) / 60_000
        val bucket = when {
            minutes < 10 -> "2-9"
            minutes < 60 -> "10-59"
            minutes < 240 -> "60-239"
            else -> "240+"
        }
        val mem = runCatching { ProcessMemory.sample() }.getOrNull()
        val kind = if (stall.isSleep) "pc-slept" else "pc-froze"
        if (stall.isSleep) {
            log.warn("המחשב היה במצב שינה $minutes דקות בזמן שמשימה רצה")
        } else {
            log.warn("התוכנה לא רצה $minutes דקות למרות שהמחשב היה ער" + (mem?.let { " — זיכרון: ${it.describe()}" } ?: ""))
        }
        val keepAwake = prefs.value.value.keepAwake
        val text = if (stall.isSleep) "The PC slept while work ran ($bucket min)" else "The program froze while the PC was awake ($bucket min)"
        SentryOnce.message("$kind|$VERSION|$bucket", text, SentryLevel.WARNING) { s ->
            s.setExtra("minutes", minutes.toString())
            stall.sleptMs?.let { s.setExtra("slept_minutes", ((it + 30_000) / 60_000).toString()) }
            s.setExtra("keepAwake", keepAwake.toString())
            mem?.let { memoryExtras(s, it) }
        }
    }

    private val memoryAlarm by lazy { ProcessMemory.sample().totalRam?.let { MemoryAlarm(it) } }
    private val copiedCounter = CopiedCounter()
    private val lastMemoryFile = File(dir, "last-memory.txt")
    private val startedAt = System.currentTimeMillis()

    /** The size of all accounts' TDLib databases (tdlib/<id>/db): with the message database on, it grows ~2 KB per message read or sent. */
    private fun tdlibDbBytes(): Long = runCatching {
        File(dir, "tdlib").listFiles().orEmpty().sumOf { acc ->
            File(acc, "db").listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
        }
    }.getOrDefault(0L)

    /** The memory numbers on a Sentry event (MB), with the copies since the program started. */
    private fun memoryExtras(s: io.sentry.IScope, m: MemSample) {
        m.privateBytes?.let { s.setExtra("process_mb", (it / MemSample.MB).toString()) }
        m.nativeBytes?.let { s.setExtra("outside_java_mb", (it / MemSample.MB).toString()) }
        m.workingSet?.let { s.setExtra("in_ram_mb", (it / MemSample.MB).toString()) }
        s.setExtra("java_used_mb", (m.heapUsed / MemSample.MB).toString())
        s.setExtra("java_committed_mb", (m.heapCommitted / MemSample.MB).toString())
        s.setExtra("java_max_mb", (m.heapMax / MemSample.MB).toString())
        m.totalRam?.let { s.setExtra("pc_ram_mb", (it / MemSample.MB).toString()) }
        s.setExtra("copied_since_start", copiedCounter.sinceStart.toString())
        s.setExtra("tdlib_db_mb", (tdlibDbBytes() / MemSample.MB).toString())
        s.setExtra("accounts", accounts.clients.value.size.toString())
        s.setExtra("running_jobs", jobs.statuses.value.values.count { it.running }.toString())
        s.setExtra("uptime_hours", ((System.currentTimeMillis() - startedAt) / 3_600_000).toString())
    }

    /**
     * Every minute: the memory and the copies since the start. Every 30 minutes a log line; a step of the PC's RAM
     * passed → a warning and Sentry (once per version and step); 20,000 and 200,000 copies → Sentry with the growth per
     * message, so a fix that works shows as near 0 KB. The latest reading is kept in [lastMemoryFile] for
     * [reportUncleanExit].
     */
    private suspend fun watchMemory() {
        val first = ProcessMemory.sample()
        copiedCounter.update(jobs.statuses.value.mapValues { it.value.copiedTotal })
        var minute = 0
        val milestones = mutableListOf(20_000L, 200_000L)
        while (true) {
            delay(60_000)
            minute++
            val m = runCatching { ProcessMemory.sample() }.getOrNull() ?: continue
            val copied = copiedCounter.update(jobs.statuses.value.mapValues { it.value.copiedTotal })
            val growth = (m.privateBytes ?: 0) - (first.privateBytes ?: 0)
            val perMsg = kbPerMessage(growth, copied)
            val line = "זיכרון: ${m.describe()} | הועתקו מאז ההפעלה ${"%,d".format(copied)}" +
                (perMsg?.let { " | גידול ~$it KB להודעה" } ?: "")
            runCatching {
                lastMemoryFile.writeText("${java.time.Instant.now()}\n${m.privateBytes ?: 0}\n$copied\n${m.totalRam ?: 0}\n")
            }
            if (minute % 30 == 0) {
                log.info("$line | מסדי TDLib ${"%,d".format(tdlibDbBytes() / MemSample.MB)}MB")
                accounts.usageLine().takeIf { it.isNotEmpty() }?.let { log.info(it) }
            }
            m.privateBytes?.let { priv ->
                memoryAlarm?.check(priv)?.let { pct ->
                    log.warn("התוכנה תופסת יותר מ-$pct% מהזיכרון של המחשב — $line")
                    SentryOnce.message("memory-high|$VERSION|$pct", "The program passed $pct% of the PC's RAM", SentryLevel.WARNING) { s ->
                        memoryExtras(s, m)
                        perMsg?.let { s.setExtra("kb_per_copied_message", it.toString()) }
                    }
                }
            }
            if (milestones.isNotEmpty() && copied >= milestones[0]) {
                val at = milestones.removeAt(0)
                SentryOnce.message("memory-per-message|$VERSION|$at", "Memory after $at copies: ${perMsg ?: "?"} KB per message", SentryLevel.INFO) { s ->
                    memoryExtras(s, m)
                    s.setExtra("growth_mb", (growth / MemSample.MB).toString())
                    perMsg?.let { s.setExtra("kb_per_copied_message", it.toString()) }
                }
            }
        }
    }

    /**
     * The previous run ended without closing (killed, out of memory, power cut) when its last reading is still on
     * disk: the log, and Sentry once per version with that reading. [close] deletes the file.
     */
    private fun reportUncleanExit() {
        val lines = runCatching { lastMemoryFile.readLines() }.getOrNull() ?: return
        runCatching { lastMemoryFile.delete() }
        val at = lines.getOrNull(0).orEmpty()
        val priv = lines.getOrNull(1)?.toLongOrNull() ?: 0
        val copied = lines.getOrNull(2)?.toLongOrNull() ?: 0
        val ram = lines.getOrNull(3)?.toLongOrNull() ?: 0
        log.warn("ההפעלה הקודמת הסתיימה בלי סגירה רגילה (מדידה אחרונה $at: תהליך ${"%,d".format(priv / MemSample.MB)}MB, הועתקו ${"%,d".format(copied)})")
        val big = ram > 0 && priv * 2 >= ram
        SentryOnce.message(
            "unclean-exit|$VERSION|${if (big) "big-memory" else "normal-memory"}",
            "The previous run ended without closing" + if (big) " (memory over half the RAM)" else "",
            SentryLevel.WARNING,
        ) { s ->
            s.setExtra("last_reading", at)
            s.setExtra("process_mb", (priv / MemSample.MB).toString())
            s.setExtra("copied_since_start", copied.toString())
            s.setExtra("pc_ram_mb", (ram / MemSample.MB).toString())
        }
    }
}

/** Whether to keep the PC awake: work runs ([busy], the one shared busy signal), and the Settings switch is on. */
internal fun sleepSignal(busy: Flow<Boolean>, keepAwake: Flow<Boolean>): Flow<Boolean> =
    combine(busy, keepAwake) { b, k -> b && k }.distinctUntilChanged()

/** [sleepSignal] straight from a job flag and an export flag. */
internal fun sleepSignal(jobs: Flow<Boolean>, export: Flow<Boolean>, keepAwake: Flow<Boolean>): Flow<Boolean> =
    sleepSignal(busySignal(jobs, export), keepAwake)

/** Work runs: a job or an export. */
internal fun busySignal(jobs: Flow<Boolean>, export: Flow<Boolean>): Flow<Boolean> =
    combine(jobs, export) { r, e -> r || e }.distinctUntilChanged()

/**
 * `true` until [job] completes, then `false`. A lazy job that has not started yet counts as active (ExportManager
 * publishes the export before `job.start()`). Completion is observed through [Job.invokeOnCompletion], never
 * through `join()`, so collecting never starts a lazy job: only ExportManager starts it.
 */
internal fun activeWhileRunning(job: Job): Flow<Boolean> = callbackFlow {
    trySend(!job.isCompleted)
    val handle = job.invokeOnCompletion {
        trySend(false)
        channel.close()
    }
    awaitClose { handle.dispose() }
}

/** The number of TCP connections in TIME_WAIT (netstat), for the out-of-ports report; null when it cannot be read. */
internal fun countTimeWait(): Int? {
    val p = ProcessBuilder("netstat", "-an", "-p", "tcp").redirectErrorStream(true).start()
    // The output is read on its own thread, so the 20 s limit holds even while netstat still writes.
    val count = java.util.concurrent.CompletableFuture.supplyAsync {
        p.inputStream.bufferedReader().useLines { lines -> lines.count { it.contains("TIME_WAIT") } }
    }
    return try {
        count.get(20, java.util.concurrent.TimeUnit.SECONDS)
    } catch (e: Exception) {
        null
    } finally {
        if (p.isAlive) p.destroyForcibly()
    }
}
