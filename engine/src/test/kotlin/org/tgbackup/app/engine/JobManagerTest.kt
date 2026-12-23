package org.tgbackup.app.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.tgbackup.app.data.Job
import org.tgbackup.app.data.Progress
import org.tgbackup.app.data.Store
import org.tgbackup.app.tg.AccountManager
import org.tgbackup.app.tg.RefreshResult
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobManagerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun dataDir(): File =
        Files.createTempDirectory("jobs").resolve("תיקייה עם רווח").toFile().apply { mkdirs() }

    private fun manager(
        store: Store,
        dir: File,
        latestTick: Long = 3_600_000,
        latestRetry: Long = 20_000,
        passRefreshGap: Long = 60_000,
        refreshDelay: Long = 60_000,
        log: LogBus = LogBus(dir),
        accounts: AccountManager = AccountManager(dir, log),
    ): JobManager {
        // No account is configured, so no job reaches the runner and exports is never invoked.
        // A slow CI machine can miss a 50 ms tick, so these real-time tests do not cap a segment at two ticks
        // (that cap is tested with a hand-moved clock).
        return JobManager(store, accounts, log, scope, runTick = 50, latestTick = latestTick, latestRetry = latestRetry, passRefreshGap = passRefreshGap, maxSegment = 60_000, refreshDelay = refreshDelay) { error("unused") }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(20)
        }
    }

    /**
     * A job that runs without a configured account: the runner never starts, the job stays in its
     * "restart in 15 s" loop, which is enough for the run clock.
     */
    private fun storeWithIdleJob(dir: File, progress: Progress = Progress()): Store {
        val store = Store(dir)
        store.updateConfig { it.copy(jobs = listOf(Job(id = "j1", source = "src", target = "dst", accountIds = listOf("a")))) }
        store.saveProgress("j1") { progress }
        return store
    }

    private fun JobManager.status(id: String = "j1") = statuses.value.getValue(id)

    @Test
    fun startRejectsAJobWithoutAccounts() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig { it.copy(jobs = listOf(Job(id = "j1", source = "src", target = "dst"))) }
        val jobs = manager(store, dir)

        assertEquals("לא נבחרו חשבונות למשימה", jobs.start("j1"))
        assertTrue(store.config.value.autoResume.isEmpty())
        assertFalse(jobs.isRunning("j1"))
    }

    @Test
    fun startAcceptsAJobWithBotsOnly() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig {
            it.copy(
                accounts = listOf(org.tgbackup.app.data.Account(id = "b", botToken = "1:x")),
                jobs = listOf(Job(id = "j1", source = "src", target = "dst", accountIds = listOf("b"))),
            )
        }
        val jobs = manager(store, dir)

        assertNull(jobs.start("j1"))
        assertTrue(jobs.isRunning("j1"))
        jobs.stop("j1")
    }

    @Test
    fun startRejectsABotsOnlyJobWithoutDownload() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig {
            it.copy(
                accounts = listOf(org.tgbackup.app.data.Account(id = "b", botToken = "1:x")),
                jobs = listOf(Job(id = "j1", source = "src", target = "dst", accountIds = listOf("b"), viaTakeout = true)),
            )
        }
        val jobs = manager(store, dir)

        assertEquals(MSG_BOTS_ONLY_TAKEOUT, jobs.start("j1"))
        assertTrue(store.config.value.autoResume.isEmpty())
        assertFalse(jobs.isRunning("j1"))
    }

    @Test
    fun startRejectsMissingSourceOrTarget() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig {
            it.copy(
                jobs = listOf(
                    Job(id = "nosrc", target = "dst", accountIds = listOf("a")),
                    Job(id = "nodst", source = "src", accountIds = listOf("a")),
                ),
            )
        }
        val jobs = manager(store, dir)

        assertEquals("חסר מקור או יעד", jobs.start("nosrc"))
        assertEquals("חסר מקור או יעד", jobs.start("nodst"))
        assertTrue(store.config.value.autoResume.isEmpty())
    }

    @Test
    fun restoreIgnoresDeletedJobs() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig { it.copy(autoResume = setOf("gone")) }
        val jobs = manager(store, dir)

        jobs.restore()

        assertFalse(jobs.isRunning("gone"))
    }

    @Test
    fun stopRemovesAutoResume() {
        val dir = dataDir()
        val store = Store(dir)
        store.updateConfig { it.copy(autoResume = setOf("j1"), jobs = listOf(Job(id = "j1"))) }
        val jobs = manager(store, dir)

        jobs.stop("j1")

        assertTrue(store.config.value.autoResume.isEmpty())
    }

    @Test
    fun latestLinkPointsAtTheSourcesLatestMessage() {
        assertEquals("https://t.me/c/1234567890/50", JobStatus(sourceChatId = -1001234567890, latestId = 50).latestLink)
        assertNull(JobStatus(sourceChatId = -1001234567890, latestId = 0).latestLink)
    }

    @Test
    fun idleJobShowsTheSavedTotals() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(lastId = 40, copiedTotal = 7, runMillis = 1_000, latestId = 50))
        val s = manager(store, dir).status()

        assertEquals(40L, s.lastId)
        assertEquals(7L, s.copiedTotal)
        assertEquals(1_000L, s.runMillis)
        assertEquals(50L, s.latestId)
        assertEquals(0L, s.runningSince)
    }

    @Test
    fun stopAndStartAgainKeepCopiedTotalAndRunTime() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(copiedTotal = 7, runMillis = 1_000, latestId = 50))
        val jobs = manager(store, dir)

        val before = System.currentTimeMillis()
        assertNull(jobs.start("j1"))
        assertTrue(jobs.status().running)
        assertTrue(jobs.status().runningSince >= before, "runningSince ${jobs.status().runningSince}")
        assertEquals(7L, jobs.status().copiedTotal)
        // The clock is written while the job runs, not only when it stops.
        waitUntil("run time saved while running") { store.progress("j1").runMillis > 1_000 }
        Thread.sleep(300)
        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }

        val first = store.progress("j1")
        assertTrue(first.runMillis >= 1_300, "runMillis ${first.runMillis}")
        assertEquals(7L, first.copiedTotal)
        assertEquals(50L, first.latestId)
        assertEquals(first.runMillis, jobs.status().runMillis)
        assertEquals(0L, jobs.status().runningSince)
        assertEquals(7L, jobs.status().copiedTotal)

        // Started again, the clock goes on from the same total.
        assertNull(jobs.start("j1"))
        assertEquals(first.runMillis, jobs.status().runMillis)
        assertEquals(7L, jobs.status().copiedTotal)
        Thread.sleep(200)
        jobs.stop("j1")
        waitUntil("job stopped again") { !jobs.status().running }
        val second = store.progress("j1")
        assertTrue(second.runMillis >= first.runMillis + 200, "runMillis ${second.runMillis} after ${first.runMillis}")
        assertEquals(7L, second.copiedTotal)
    }

    @Test
    fun pausedTimeIsNotCounted() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir)

        assertNull(jobs.start("j1"))
        Thread.sleep(100)
        jobs.pause("j1")
        assertEquals(0L, jobs.status().runningSince)
        val atPause = store.progress("j1").runMillis
        assertTrue(atPause >= 100, "runMillis $atPause")
        assertEquals(atPause, jobs.status().runMillis)
        // Paused far longer than it runs after the resume, so a slow machine stays under the bound below.
        Thread.sleep(2_000)
        assertEquals(atPause, store.progress("j1").runMillis)

        val beforeResume = System.currentTimeMillis()
        jobs.resume("j1")
        assertTrue(jobs.status().runningSince >= beforeResume)
        Thread.sleep(100)
        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }
        val total = store.progress("j1").runMillis
        // Counted, the 2 s paused would put it at atPause + 2100 or more.
        assertTrue(total >= atPause + 100 && total < atPause + 1_500, "runMillis $total after $atPause")
    }

    /** A manager whose coroutines all run on one thread that the test can hold. */
    private class OneThread {
        val exec = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
        private var gate: CountDownLatch? = null

        /** Waits until everything queued on the thread so far has run. */
        fun drain() = exec.submit {}.get()
        fun hold() { gate = CountDownLatch(1).also { g -> exec.submit { g.await() } } }
        fun release() { gate?.countDown(); drain() }
        fun close() { scope.cancel(); exec.shutdownNow() }
    }

    @Test
    fun aStopAndAQuickStartKeepTheNewRun() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val t = OneThread()
        try {
            val log = LogBus(dir)
            val jobs = JobManager(store, AccountManager(dir, log), log, t.scope, runTick = 50) { error("unused") }
            assertNull(jobs.start("j1"))
            t.drain() // the run waits for its accounts
            // The old run's finally runs only after the new run started, as when it is slow.
            t.hold()
            jobs.stop("j1")
            assertNull(jobs.start("j1"))
            t.release()
            t.drain()

            assertTrue(jobs.isRunning("j1"), "the new run is still known")
            assertTrue(jobs.status().running)
            assertTrue(jobs.status().runningSince > 0, "the new run's clock goes on")
            val r0 = store.progress("j1").runMillis
            waitUntil("the new run's clock counts") { store.progress("j1").runMillis > r0 }

            jobs.stop("j1")
            waitUntil("the new run stopped") { !jobs.isRunning("j1") && !jobs.status().running }
            assertEquals(0L, jobs.status().runningSince)
        } finally {
            t.close()
        }
    }

    @Test
    fun aRegisteredRunNotYetStartedCountsAsRunning() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        store.updateConfig { it.copy(jobs = it.jobs + Job(id = "j2", source = "src2", target = "dst2", accountIds = listOf("a"))) }
        val t = OneThread()
        try {
            val log = LogBus(dir)
            val jobs = JobManager(store, AccountManager(dir, log), log, t.scope, runTick = 50) { error("unused") }
            t.drain()
            // The run is registered but its body has not run yet.
            t.hold()
            assertNull(jobs.start("j1"))
            assertTrue(jobs.isRunning("j1"))
            assertEquals("המשימה כבר פועלת", jobs.start("j1"))
            val busy = jobs.start("j2")
            assertTrue(busy?.startsWith("החשבון ") == true, "j2: $busy")
            t.release()
            assertTrue(jobs.isRunning("j1"))
            assertFalse(jobs.isRunning("j2"))
        } finally {
            t.close()
        }
    }

    @Test
    fun aCancellingRunIsAwaited() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val t = OneThread()
        try {
            val log = LogBus(dir)
            val jobs = JobManager(store, AccountManager(dir, log), log, t.scope, runTick = 50) { error("unused") }
            assertNull(jobs.start("j1"))
            t.drain() // the run waits for its accounts
            // The stopped run's finally waits behind the hold, as when it is slow.
            t.hold()
            jobs.stop("j1")
            assertFalse(jobs.isRunning("j1"), "a cancelling run does not block a new start")
            assertFalse(runBlocking { jobs.awaitStopped("j1", timeoutMs = 100) }, "times out while it cancels")
            val waiter = CompletableFuture.supplyAsync { runBlocking { jobs.awaitStopped("j1") } }
            Thread.sleep(200)
            assertFalse(waiter.isDone, "not done before the run's finally ran")
            t.release()
            assertTrue(waiter.get(5, TimeUnit.SECONDS))
            assertTrue(runBlocking { jobs.awaitStopped("j1", timeoutMs = 100) })
        } finally {
            t.close()
        }
    }

    @Test
    fun aSleepingComputerDoesNotCountTheSleep() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val log = LogBus(dir)
        // A slow tick (none in this test) and a hand-moved wall clock: the PC sleeps between two reads.
        var now = 1_000_000L
        val jobs = JobManager(store, AccountManager(dir, log), log, scope, runTick = 60_000, wallClock = { now }) { error("unused") }
        assertNull(jobs.start("j1"))
        now += 30_000 // half a tick: counted as is
        jobs.pause("j1")
        assertEquals(30_000L, store.progress("j1").runMillis)
        jobs.resume("j1")
        now += 3_600_000 // an hour asleep: at most two ticks of it are counted
        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }
        assertEquals(30_000L + 120_000L, store.progress("j1").runMillis)
    }

    @Test
    fun aFailingCompletionStillShowsStopped() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val log = LogBus(dir)
        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // A slow clock: only the run's end writes the run time.
        val jobs = JobManager(store, AccountManager(dir, log), log, runScope, runTick = 60_000) { error("unused") }
        assertNull(jobs.start("j1"))
        assertTrue(jobs.status().runningSince > 0)
        // The progress cannot be written: its temp file's path is taken by a directory.
        val blocker = File(dir, "progress/j1.json.tmp").apply { mkdirs() }
        try {
            // The run ends without a stop (no flush before it), so its completion flushes the clock and fails.
            runScope.cancel()
            waitUntil("the run shown stopped") { !jobs.status().running }
            assertEquals("עצור", jobs.status().phase)
            assertEquals(0L, jobs.status().runningSince)
        } finally {
            blocker.delete()
        }
    }

    @Test
    fun aRunCancelledBeforeItWasDispatchedLeavesNoClock() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val t = OneThread()
        try {
            val log = LogBus(dir)
            val jobs = JobManager(store, AccountManager(dir, log), log, t.scope, runTick = 50) { error("unused") }
            t.drain()
            t.hold()
            assertNull(jobs.start("j1"))
            jobs.stop("j1")
            t.release()
            t.drain()

            waitUntil("the cancelled run is shown stopped") { !jobs.status().running }
            assertFalse(jobs.isRunning("j1"))
            assertEquals(0L, jobs.status().runningSince)
            val saved = store.progress("j1").runMillis
            Thread.sleep(200)
            assertEquals(saved, store.progress("j1").runMillis, "no clock writes the run time on")
        } finally {
            t.close()
        }
    }

    @Test
    fun reporterCountsCopiesAndSavesTheLatestId() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(copiedTotal = 7))
        val jobs = manager(store, dir)

        val r = jobs.reporter("j1")
        r.copied()
        r.copied()
        r.latest(500)

        assertEquals(2, jobs.status().copied)
        assertEquals(9L, jobs.status().copiedTotal)
        assertEquals(500L, jobs.status().latestId)
        assertEquals(500L, store.progress("j1").latestId)
        // Saved, so a stopped job and the next launch show it too.
        assertEquals(500L, manager(store, dir).status().latestId)
    }

    @Test
    fun aPositionPastTheLatestIdReadsTheSourceOnce() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 100))
        val jobs = manager(store, dir)
        val reads = AtomicInteger()
        jobs.periodicRefresh = { id -> reads.incrementAndGet(); jobs.saveRefreshed(id, "src", 500) }

        jobs.reporter("j1").position(150)

        waitUntil("the source was read") { reads.get() == 1 && jobs.status().latestId == 500L }
        Thread.sleep(200)
        assertEquals(1, reads.get())
        assertEquals(500L, store.progress("j1").latestId)
    }

    @Test
    fun aPositionPastTheLatestIdReadsAtMostOncePerGap() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 100))
        val jobs = manager(store, dir, passRefreshGap = 60_000)
        val reads = AtomicInteger()
        // The read fails: the position stays the fallback.
        jobs.periodicRefresh = { reads.incrementAndGet(); null }

        val r = jobs.reporter("j1")
        r.position(150)
        r.position(160)
        r.position(170)

        waitUntil("the source was read") { reads.get() == 1 }
        Thread.sleep(200)
        assertEquals(1, reads.get())
        assertEquals(170L, jobs.status().latestId)
    }

    @Test
    fun aPositionReadsAgainOnceTheGapPassed() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 100))
        var now = 1_000_000L
        val log = LogBus(dir)
        val jobs = JobManager(store, AccountManager(dir, log), log, scope, runTick = 50, wallClock = { now }, passRefreshGap = 60_000) { error("unused") }
        val reads = AtomicInteger()
        jobs.periodicRefresh = { reads.incrementAndGet(); null }

        val r = jobs.reporter("j1")
        r.position(150)
        waitUntil("first read") { reads.get() == 1 }
        now += 59_000
        r.position(160)
        Thread.sleep(200)
        assertEquals(1, reads.get(), "inside the gap")
        now += 2_000
        r.position(170)
        waitUntil("second read after the gap") { reads.get() == 2 }
    }

    @Test
    fun anAccountWhoseExportSessionLogsInIsInUse() = runBlocking {
        val dir = dataDir()
        val log = LogBus(dir)
        val accounts = AccountManager(dir, log)
        val exports = org.tgbackup.app.export.ExportManager(dir, accounts, log)
        val jobs = JobManager(Store(dir), accounts, log, scope) { exports }
        assertFalse(jobs.accountInUse("a1"))
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val login = async(Dispatchers.Default) { exports.trackLogin("a1") { inside.complete(Unit); release.await() } }
        inside.await()
        assertTrue(jobs.accountInUse("a1"), "the daily refresh must not close its TDLib during the login")
        assertFalse(jobs.accountInUse("a2"))
        release.complete(Unit)
        login.await()
        assertFalse(jobs.accountInUse("a1"))
    }

    @Test
    fun theLatestIdIsReadEveryTenMinutesByDefault() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = JobManager(Store(dir), AccountManager(dir, log), log, scope) { error("unused") }
        assertEquals(600_000L, jobs.latestTickMs)
    }

    @Test
    fun aPositionPastTheLatestIdRaisesIt() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 100))
        val jobs = manager(store, dir)

        val r = jobs.reporter("j1")
        r.position(90)
        assertEquals(100L, jobs.status().latestId)
        // The ordered loops read the latest id only once they caught up; a copied message past it is newer.
        r.position(120)
        assertEquals(120L, jobs.status().latestId)
        assertEquals(120L, store.progress("j1").latestId)
        r.position(110)
        assertEquals(120L, jobs.status().latestId)
    }

    @Test
    fun latestIsNeverBelowThePosition() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir)
        val file = File(dir, "progress/j1.json")

        val r = jobs.reporter("j1")
        r.position(120)
        assertEquals(120L, store.progress("j1").latestId)
        // A source whose newest messages were deleted reads below the position: no swap, no second write.
        file.setLastModified(1_000_000_000_000)
        r.latest(100)
        assertEquals(120L, jobs.status().latestId)
        assertEquals(120L, store.progress("j1").latestId)
        assertEquals(1_000_000_000_000, file.lastModified(), "latest wrote the progress again")
        r.position(120)
        assertEquals(1_000_000_000_000, file.lastModified(), "position wrote the progress again")
        r.latest(200)
        assertEquals(200L, jobs.status().latestId)
        assertEquals(200L, store.progress("j1").latestId)
    }

    @Test
    fun aDeletedJobsLatestIdIsNotSaved() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 50))
        val jobs = manager(store, dir)
        val r = jobs.reporter("j1")

        // As the desktop deletes a job: the config first, then forget.
        store.updateConfig { it.copy(jobs = emptyList()) }
        jobs.forget("j1")
        // A refreshLatest that read the source before the delete saves its result after it.
        r.latest(500)

        assertEquals(Progress(), store.progress("j1"), "no orphan progress")
        assertFalse("j1" in jobs.statuses.value, "no status for the deleted job")
    }

    @Test
    fun aRefreshKeepsTheHigherIdAndSavesOnlyForTheSourceItRead() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 100))
        val jobs = manager(store, dir)

        // A refresh that read an older value than the one a run reported since keeps the newer one.
        assertEquals(100L, jobs.saveRefreshed("j1", "src", 50))
        assertEquals(100L, store.progress("j1").latestId)
        assertEquals(150L, jobs.saveRefreshed("j1", "src", 150))
        assertEquals(150L, store.progress("j1").latestId)
        assertEquals(150L, jobs.status().latestId)

        // The job's source changed while the refresh read the old one: its result is not this source's.
        store.updateConfig { c -> c.copy(jobs = c.jobs.map { it.copy(source = "other") }) }
        assertNull(jobs.saveRefreshed("j1", "src", 900))
        assertEquals(150L, store.progress("j1").latestId)
        assertEquals(150L, jobs.status().latestId)
    }

    @Test
    fun aStoppedJobKnowsItsSourceChatForTheLinksAndAResetForgetsIt() {
        val dir = dataDir()
        // After a restart: the saved progress names the source's chat.
        val store = storeWithIdleJob(dir, Progress(lastId = 7, sourceId = -100123))
        val jobs = manager(store, dir)
        assertEquals(-100123L, jobs.status().sourceChatId)

        // A refresh finds the chat (and its title) too.
        jobs.saveRefreshed("j1", "src", 50, chatId = -100777, chatTitle = "מקור")
        assertEquals(-100777L, jobs.status().sourceChatId)
        assertEquals("מקור", jobs.status().sourceTitle)

        // A reset (a new source) leaves no link into the old chats.
        jobs.resetProgress("j1")
        assertEquals(0L, jobs.status().sourceChatId)
        assertEquals(0L, jobs.status().targetChatId)
    }

    @Test
    fun onlyARunningJobRefreshesItsLatestIdPeriodically() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir, latestTick = 50)
        val refreshes = AtomicInteger()
        jobs.periodicRefresh = { id -> assertEquals("j1", id); refreshes.incrementAndGet().toLong() }

        Thread.sleep(300)
        assertEquals(0, refreshes.get(), "a stopped job is not refreshed")

        assertNull(jobs.start("j1"))
        waitUntil("the running job is refreshed again and again") { refreshes.get() >= 2 }

        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }
        val atStop = refreshes.get()
        Thread.sleep(300)
        assertEquals(atStop, refreshes.get(), "the refresh ends with the run")
    }

    @Test
    fun everyRunReadsItsLatestIdAtItsStartEvenWhenOneIsSaved() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(lastId = 40, latestId = 40))
        val jobs = manager(store, dir)
        val refreshes = AtomicInteger()
        jobs.periodicRefresh = { refreshes.incrementAndGet().toLong() }

        assertNull(jobs.start("j1"))
        waitUntil("the run read the latest id at its start, not an hour later") { refreshes.get() == 1 }
        Thread.sleep(300)
        assertEquals(1, refreshes.get(), "one successful read at the start is enough")
        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }
    }

    @Test
    fun aFailedReadAtTheStartIsTriedAgainAFewTimes() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir, latestRetry = 50)
        val refreshes = AtomicInteger()
        // No account ready yet twice, then the read succeeds.
        jobs.periodicRefresh = { if (refreshes.incrementAndGet() < 3) null else 99L }

        assertNull(jobs.start("j1"))
        waitUntil("tried until the read succeeded") { refreshes.get() == 3 }
        Thread.sleep(300)
        assertEquals(3, refreshes.get(), "no more tries after a successful read")
        jobs.stop("j1")
        waitUntil("job stopped") { !jobs.status().running }
    }

    @Test
    fun resetProgressClearsTheRunTotals() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(lastId = 40, copiedTotal = 7, runMillis = 1_000, latestId = 50))
        val jobs = manager(store, dir)

        jobs.resetProgress("j1")

        val p = store.progress("j1")
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(p.lastId, p.copiedTotal, p.runMillis, p.latestId))
        val s = jobs.status()
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(s.lastId, s.copiedTotal, s.runMillis, s.latestId))
    }

    @Test
    fun refreshLatestWithoutALoggedInAccountDoesNothing() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir, Progress(latestId = 50))
        store.updateConfig { it.copy(jobs = it.jobs + Job(id = "noacc", source = "src", target = "dst")) }
        val jobs = manager(store, dir)

        runBlocking {
            assertNull(jobs.refreshLatest("j1"))
            assertNull(jobs.refreshLatest("noacc"))
            assertNull(jobs.refreshLatest("missing"))
        }

        assertEquals(50L, store.progress("j1").latestId)
        assertEquals(50L, jobs.status().latestId)
        assertFalse(jobs.isRunning("j1"))
    }

    @Test
    fun refreshLatestIsCoalescedPerJob() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        store.updateConfig { it.copy(jobs = it.jobs + Job(id = "j2", source = "src", target = "dst", accountIds = listOf("a"))) }
        val jobs = manager(store, dir)
        // Without a logged-in account the real read returns null at once, so the read itself is replaced.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        jobs.readLatest = { id ->
            reads.incrementAndGet()
            if (id == "j1") {
                entered.complete(Unit)
                release.await()
            }
            77L
        }
        runBlocking {
            val first = scope.async { jobs.refreshLatest("j1") }
            entered.await()
            // The same job while its read runs: not read again.
            assertNull(jobs.refreshLatest("j1"))
            // Another job is not held back.
            assertEquals(77L, jobs.refreshLatest("j2"))
            release.complete(Unit)
            assertEquals(77L, first.await())
            // Once the first read ended, the job is read again.
            assertEquals(77L, jobs.refreshLatest("j1"))
        }
        assertEquals(3, reads.get())
    }

    private val botReason = "⛔ נעצרה: הבוט X לא יכול לכתוב ביעד"

    @Test
    fun aSavedStopReasonIsShownAfterARestart() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        store.updateConfig { it.copy(stopReasons = mapOf("j1" to botReason, "gone" to botReason)) }

        val jobs = manager(store, dir)

        assertEquals(botReason, jobs.status().phase)
        assertFalse(jobs.isRunning("j1"))
        // A reason of a job that is not in the config gets no status.
        assertFalse("gone" in jobs.statuses.value)
    }

    @Test
    fun aRunThatStoppedByItselfKeepsItsReasonUntilTheUserStartsItAgain() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir)
        assertNull(jobs.start("j1"))

        jobs.stopFor("j1", "j1", "הבוט X לא יכול לכתוב ביעד")
        assertEquals(mapOf("j1" to botReason), store.config.value.stopReasons)
        assertFalse("j1" in store.config.value.autoResume)
        jobs.stop("j1")
        assertTrue(runBlocking { jobs.awaitStopped("j1") })
        assertEquals(botReason, jobs.status().phase)
        // Saved: a new manager (an app restart) shows it too.
        assertEquals(botReason, manager(store, dir).status().phase)

        assertNull(jobs.start("j1"))
        assertTrue(store.config.value.stopReasons.isEmpty())
        jobs.stop("j1")
        assertTrue(runBlocking { jobs.awaitStopped("j1") })
        assertEquals("עצור", jobs.status().phase)
    }

    @Test
    fun forgettingAJobDropsItsStopReason() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        store.updateConfig { it.copy(stopReasons = mapOf("j1" to botReason)) }
        val jobs = manager(store, dir)

        jobs.forget("j1")

        assertTrue(store.config.value.stopReasons.isEmpty())
    }

    // I1: while a job runs, its bot reports the latest id itself; the card refresh does not probe with it as well
    // (two probes at once are what got 429s).
    @Test
    fun theRefreshDoesNotProbeWithABotWhileTheJobRuns() {
        assertFalse(refreshMayRead(jobRunning = true, isBot = true))
        assertTrue(refreshMayRead(jobRunning = false, isBot = true))
        assertTrue(refreshMayRead(jobRunning = true, isBot = false))
        assertTrue(refreshMayRead(jobRunning = false, isBot = false))
    }

    // ── Refresh after a stop (refresh stage 2) ──

    private fun storeWithTwoJobsOnOneAccount(dir: File): Store {
        val store = Store(dir)
        store.updateConfig {
            it.copy(
                jobs = listOf(
                    Job(id = "j1", source = "src", target = "dst", accountIds = listOf("a")),
                    Job(id = "j2", source = "src2", target = "dst2", accountIds = listOf("a")),
                ),
            )
        }
        return store
    }

    /** Replaces the manager's refresh with a recorder; every account given is begun. */
    private fun JobManager.recordRefreshes(): MutableList<Pair<List<String>, String>> {
        val calls = Collections.synchronizedList(mutableListOf<Pair<List<String>, String>>())
        beginAccounts = { it }
        refreshAccounts = { ids, reason -> calls.add(ids to reason) }
        return calls
    }

    @Test
    fun stopSchedulesOneRefreshOfTheJobsAccounts() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir, refreshDelay = 100)
        val calls = jobs.recordRefreshes()

        assertNull(jobs.start("j1"))
        jobs.stop("j1")

        waitUntil("the refresh after the stop ran", timeoutMs = 3_000) { calls.size == 1 }
        assertEquals(listOf("a") to "עצירת משימה", calls.single())
        Thread.sleep(500)
        assertEquals(1, calls.size)
    }

    @Test
    fun startDuringDelayCancelsRefreshOfThatAccount() {
        val dir = dataDir()
        val store = storeWithTwoJobsOnOneAccount(dir)
        // A longer wait than the other tests: j2 must start inside it also on a slow machine.
        val jobs = manager(store, dir, refreshDelay = 500)
        val calls = jobs.recordRefreshes()

        assertNull(jobs.start("j1"))
        jobs.stop("j1")
        assertTrue(runBlocking { jobs.awaitStopped("j1") })
        assertNull(jobs.start("j2"))

        Thread.sleep(1_500)
        assertTrue(calls.none { "a" in it.first }, "no refresh of an account a running job uses: $calls")
        jobs.stop("j2")
    }

    @Test
    fun stopThenForgetSchedulesOneRefresh() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir, refreshDelay = 100)
        val calls = jobs.recordRefreshes()

        assertNull(jobs.start("j1"))
        jobs.stop("j1")
        store.updateConfig { it.copy(jobs = emptyList()) }
        jobs.forget("j1")

        waitUntil("the refresh after the stop ran", timeoutMs = 3_000) { calls.size == 1 }
        Thread.sleep(500)
        assertEquals(listOf(listOf("a") to "עצירת משימה"), calls.toList())
    }

    @Test
    fun runWaitsForRefreshBeforeTakingClients() {
        val dir = dataDir()
        val store = storeWithTwoJobsOnOneAccount(dir)
        val log = LogBus(dir)
        val am = AccountManager(dir, log)
        val jobs = manager(store, dir, refreshDelay = 100, log = log, accounts = am)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        jobs.beginAccounts = { ids -> ids.filter { am.gate.begin(it) != null } }
        jobs.refreshAccounts = { ids, _ ->
            started.complete(Unit)
            release.await()
            ids.forEach { am.gate.finish(it, RefreshResult.Done) }
        }

        assertNull(jobs.start("j1"))
        jobs.stop("j1")
        waitUntil("the refresh began", timeoutMs = 3_000) { started.isCompleted }
        assertNull(jobs.start("j2"))

        // Without clients the run first waits up to 10 s for one to appear.
        waitUntil("the run waits for the refresh", timeoutMs = 20_000) {
            jobs.status("j2").phase == "🔄 ממתין לרענון החשבונות…"
        }
        Thread.sleep(300)
        assertEquals("🔄 ממתין לרענון החשבונות…", jobs.status("j2").phase)

        release.complete(Unit)
        waitUntil("the run goes on once the refresh finished", timeoutMs = 5_000) {
            jobs.status("j2").phase != "🔄 ממתין לרענון החשבונות…"
        }
        jobs.stop("j2")
    }

    @Test
    fun aCancellingRunOfAnotherJobKeepsItsAccountsBusy() {
        val dir = dataDir()
        val store = storeWithTwoJobsOnOneAccount(dir)
        val jobs = manager(store, dir, refreshDelay = 100)
        val calls = jobs.recordRefreshes()
        // j2 was started and stopped during j1's wait, and its run is still cancelling.
        val cancelling = kotlinx.coroutines.Job()
        jobs.addLiveRunForTest(cancelling, "j2")

        assertNull(jobs.start("j1"))
        jobs.stop("j1")

        Thread.sleep(1_000)
        assertTrue(calls.none { "a" in it.first }, "no refresh of an account a cancelling run still uses: $calls")
        cancelling.cancel()
    }

    @Test
    fun stopTwiceSchedulesOneRefresh() {
        val dir = dataDir()
        val store = storeWithIdleJob(dir)
        val jobs = manager(store, dir, refreshDelay = 100)
        val calls = jobs.recordRefreshes()

        assertNull(jobs.start("j1"))
        jobs.stop("j1")
        jobs.stop("j1")

        waitUntil("the refresh after the stop ran", timeoutMs = 3_000) { calls.size == 1 }
        Thread.sleep(500)
        assertEquals(listOf(listOf("a") to "עצירת משימה"), calls.toList())
    }

    // ── Periodic refresh at a safe point (refresh stage 4) ──

    private fun storeWithTwoAccountJob(dir: File): Store {
        val store = Store(dir)
        store.updateConfig { it.copy(jobs = listOf(Job(id = "j1", source = "src", target = "dst", accountIds = listOf("a", "b")))) }
        return store
    }

    /** Replaces the periodic refresh with a recorder; every account given is begun. */
    private fun JobManager.recordPeriodic(block: suspend () -> Unit = {}): MutableList<Pair<List<String>, String>> {
        val calls = Collections.synchronizedList(mutableListOf<Pair<List<String>, String>>())
        beginAccounts = { it }
        refreshPeriodic = { _, ids, reason ->
            calls.add(ids to reason)
            block()
            ids.associateWith { RefreshResult.Done }
        }
        return calls
    }

    private fun busyUsage(createdAt: Long = 0) = org.tgbackup.app.tg.AccountUsage(createdAt).apply {
        addWork(43_200_000)
        addHandled(1_000)
    }

    private fun handledUsage(n: Int) = org.tgbackup.app.tg.AccountUsage(0).apply { addHandled(n) }

    @Test
    fun caughtUpFlagsWithItsReason() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        val t = 100_000_000L
        jobs.reporter("j1").phase("מעודכן — ממתין להודעות חדשות")

        assertFalse(jobs.periodicTick("j1", "j1", listOf(handledUsage(4_999)), listOf("A"), t))
        assertTrue(jobs.periodicTick("j1", "j1", listOf(handledUsage(5_000)), listOf("A"), t))
        assertTrue("j1" in jobs.refreshWanted)
        assertEquals("מעודכן אחרי 5,000 הודעות", jobs.refreshReason["j1"])
        assertTrue(log.entries.value.any { it.msg.contains("סיבה: מעודכן אחרי 5,000 הודעות") })
    }

    @Test
    fun caughtUpNeedsTheCaughtUpPhase() {
        val dir = dataDir()
        val jobs = manager(storeWithTwoAccountJob(dir), dir)
        jobs.reporter("j1").phase("קורא הודעות 1–50")
        assertFalse(jobs.periodicTick("j1", "j1", listOf(handledUsage(9_000)), listOf("A"), 100_000_000L))
    }

    @Test
    fun periodicReasonStillTwelveHours() = runBlocking {
        val dir = dataDir()
        val jobs = manager(storeWithTwoAccountJob(dir), dir)
        val calls = jobs.recordPeriodic()
        jobs.reporter("j1").phase("מעודכן — ממתין להודעות חדשות")
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), 100_000_000L))
        assertEquals("12 שעות עבודה", jobs.refreshReason["j1"])
        jobs.refreshAtSafePoint("j1", "j1", listOf("a"))
        assertEquals(listOf(listOf("a") to "12 שעות עבודה"), calls.toList())
        assertNull(jobs.refreshReason["j1"])
    }

    @Test
    fun caughtUpReasonReachesTheRefresh() = runBlocking {
        val dir = dataDir()
        val jobs = manager(storeWithTwoAccountJob(dir), dir)
        val calls = jobs.recordPeriodic()
        jobs.reporter("j1").phase("מעודכן — ממתין להודעות חדשות")
        assertTrue(jobs.periodicTick("j1", "j1", listOf(handledUsage(5_000)), listOf("A"), 100_000_000L))
        jobs.refreshAtSafePoint("j1", "j1", listOf("a"))
        assertEquals("מעודכן אחרי 5,000 הודעות", calls.single().second)
        assertNull(jobs.refreshReason["j1"])
    }

    @Test
    fun periodicFlagWaitsAfterAnAttempt() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        val t = 100_000_000L

        assertFalse(jobs.periodicTick("j1", "j1", listOf(org.tgbackup.app.tg.AccountUsage(0)), listOf("A"), t), "no work yet")
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A", "B"), t))
        assertTrue("j1" in jobs.refreshWanted)
        assertTrue(log.entries.value.any { it.msg == "[j1] 🔄 רענון נדרש — סיבה: 12 שעות עבודה | חשבונות: A, B" })

        // An attempt was made: the same job is not flagged again for 30 minutes.
        jobs.refreshWanted.remove("j1")
        jobs.periodicAttemptAt["j1"] = t
        assertFalse(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 1_799_999))
        assertFalse("j1" in jobs.refreshWanted)
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 1_800_000))
        assertTrue("j1" in jobs.refreshWanted)
    }

    @Test
    fun theGiveUpLineTellsWhatBlockedTheLastSafePoint() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        var t = 100_000_000L
        val memory = RunMemory { t }
        jobs.runMemories["j1"] = memory

        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t))
        jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 1) // the flag's start is noted here
        t += 7_140_000 // a safe point an hour and 59 minutes later, blocked by an abandoned send
        memory.noteSafePoint(safePointBlock(false, listOfNotNull(org.tgbackup.app.tg.notQuietText("A", 0, 1)), 0))
        jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), 100_000_001L + 7_200_000)

        assertFalse("j1" in jobs.refreshWanted)
        assertTrue(
            log.entries.value.any {
                it.msg == "[j1] 🔄 רענון בוטל — לא נמצאה נקודה בטוחה תוך שעתיים; ינסה שוב בעוד 30 דק' — " +
                    "בנקודה הבטוחה האחרונה (לפני 1 דק'): A: 1 שליחות שפג זמנן (3 שעות) בלי תשובה מטלגרם"
            },
            log.entries.value.joinToString("\n") { it.msg },
        )
    }

    @Test
    fun aFlagThatFindsNoSafePointInTwoHoursIsDropped() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        val t = 100_000_000L

        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t))
        jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 7_199_999)
        assertTrue("j1" in jobs.refreshWanted)

        jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 7_200_000)
        assertFalse("j1" in jobs.refreshWanted)
        assertEquals(t + 7_200_000, jobs.periodicAttemptAt["j1"])
        // No run noted a safe point here: the line says the run never reached one.
        assertTrue(
            log.entries.value.any {
                it.msg == "[j1] 🔄 רענון בוטל — לא נמצאה נקודה בטוחה תוך שעתיים; ינסה שוב בעוד 30 דק' — " +
                    "הריצה לא הגיעה לנקודה בטוחה מאז הדרישה (נתקעה בקריאה, בשליחה או בהמתנה)"
            },
        )
        // Not flagged again right away.
        jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 7_200_001)
        assertFalse("j1" in jobs.refreshWanted)
    }

    @Test
    fun refreshAtSafePointRefreshesAllJobAccountsOnce() {
        val dir = dataDir()
        val log = LogBus(dir)
        val store = storeWithTwoAccountJob(dir)
        val jobs = manager(store, dir, log = log)
        val calls = jobs.recordPeriodic()
        jobs.refreshWanted.add("j1")
        val memory = RunMemory().apply { lastBotProbeAt = 12_345 }

        runBlocking { jobs.refreshAtSafePoint("j1", "j1", listOf("a", "b"), memory) }

        assertEquals(listOf(listOf("a", "b") to "12 שעות עבודה"), calls.toList())
        assertFalse("j1" in jobs.refreshWanted)
        assertTrue(jobs.periodicAttemptAt["j1"] != null)
        assertEquals("🔄 רענון: ממשיך…", jobs.status().phase)
        assertEquals(0L, memory.lastBotProbeAt, "a caught-up bot probes in full again after the refresh")
        assertTrue(log.entries.value.any { it.msg.startsWith("[j1] 🔄 רענון הושלם ב-") && it.msg.endsWith(" — ממשיך מהודעה 0") })
    }

    @Test
    fun phaseSuffixWhileWanted() {
        val dir = dataDir()
        val jobs = manager(storeWithTwoAccountJob(dir), dir)

        jobs.reporter("j1").phase("קורא הודעות 1–50")
        assertEquals("קורא הודעות 1–50", jobs.status().phase)

        jobs.refreshWanted.add("j1")
        jobs.reporter("j1").phase("קורא הודעות 1–50")
        assertEquals("קורא הודעות 1–50 · 🔄 רענון ממתין לנקודה בטוחה", jobs.status().phase)
    }

    @Test
    fun resumeLineOncePerRefresh() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        jobs.recordPeriodic()

        jobs.reporter("j1").copied()
        assertTrue(log.entries.value.none { "🔄 חזרה לפעילות" in it.msg }, "no line without a refresh")

        runBlocking { jobs.refreshAtSafePoint("j1", "j1", listOf("a", "b")) }
        jobs.reporter("j1").copied()
        jobs.reporter("j1").copied()

        val lines = log.entries.value.filter { "🔄 חזרה לפעילות" in it.msg }
        assertEquals(1, lines.size)
        assertTrue(lines.single().msg.startsWith("[j1] 🔄 חזרה לפעילות — הועתקה הודעה ראשונה אחרי "))
        assertEquals(3, jobs.status().copied)
    }

    @Test
    fun aRunGoesOnAfterAPeriodicRefreshWithItsCountersAndClock() {
        val dir = dataDir()
        val store = storeWithTwoAccountJob(dir)
        store.saveProgress("j1") { Progress(lastId = 77, copiedTotal = 500, runMillis = 1_000) }
        val jobs = manager(store, dir)
        val proceed = CompletableDeferred<Unit>()
        val calls = jobs.recordPeriodic { proceed.await() }
        val atSafePoint = AtomicInteger()
        // Stands for a runner: it leaves at its safe point while a refresh is wanted.
        jobs.beforeRunner = { id ->
            atSafePoint.incrementAndGet()
            if (id in jobs.refreshWanted) throw RefreshPoint()
        }

        jobs.refreshWanted.add("j1")
        assertNull(jobs.start("j1"))
        jobs.reporter("j1").copied()
        jobs.reporter("j1").failed()
        val before = jobs.status()
        proceed.complete(Unit)

        waitUntil("the run refreshed and went on", timeoutMs = 10_000) { calls.size == 1 && atSafePoint.get() >= 2 }
        assertTrue(jobs.isRunning("j1"))
        assertTrue("j1" in store.config.value.autoResume)
        assertTrue(store.config.value.stopReasons.isEmpty())
        val after = jobs.status()
        assertEquals(1, after.copied)
        assertEquals(1, after.failed)
        assertEquals(before.copiedTotal, after.copiedTotal)
        assertEquals(77L, store.progress("j1").lastId)
        assertTrue(store.progress("j1").runMillis >= 1_000)
        assertTrue(after.runningSince > 0, "the clock keeps running")
        assertFalse("j1" in jobs.refreshWanted)
        jobs.stop("j1")
    }

    @Test
    fun stopDuringPeriodicRefreshDoesNotResume() {
        val dir = dataDir()
        val store = storeWithTwoAccountJob(dir)
        val jobs = manager(store, dir, refreshDelay = 3_600_000)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = jobs.recordPeriodic {
            started.complete(Unit)
            // As runRefresh: the refresh itself is not cancelled by the stop.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
        }
        val atSafePoint = AtomicInteger()
        jobs.beforeRunner = { id ->
            atSafePoint.incrementAndGet()
            if (id in jobs.refreshWanted) throw RefreshPoint()
        }

        // Raised before the start: the run's first round must find it. Raised after, a slow machine's first round may
        // pass first, and the next one comes only after the 10 s wait for clients and the 15 s restart.
        jobs.refreshWanted.add("j1")
        assertNull(jobs.start("j1"))
        runBlocking { kotlinx.coroutines.withTimeout(30_000) { started.await() } }
        val reached = atSafePoint.get()
        assertEquals(1, reached, "the first round left for the refresh")
        jobs.stop("j1")
        release.complete(Unit)

        // Once the run completed, no round can come after it: no sleep needed for "no runner after the stop".
        assertTrue(runBlocking { jobs.awaitStopped("j1", timeoutMs = 30_000) })
        assertFalse(jobs.isRunning("j1"))
        assertFalse("j1" in store.config.value.autoResume)
        assertEquals(reached, atSafePoint.get(), "no runner after the stop")
        assertEquals(1, calls.size)
        assertEquals("עצור", jobs.status().phase)
        assertFalse("j1" in jobs.refreshWanted)
    }

    @Test
    fun aStuckAccountDoesNotReachTheRunner() {
        val dir = dataDir()
        val log = LogBus(dir)
        val am = AccountManager(dir, log)
        am.gate.begin("a")
        am.gate.finish("a", RefreshResult.Stuck)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log, accounts = am)

        val warned = HashSet<String>()
        assertEquals(listOf("b"), jobs.skipStuck("j1", listOf("a", "b"), warned))
        assertEquals(listOf("b"), jobs.skipStuck("j1", listOf("a", "b"), warned))
        val line = "[j1] 🔄 החשבון a תקוע מאז רענון — המשימה ממשיכה בלעדיו עד הפעלה מחדש של התוכנה"
        assertEquals(1, log.entries.value.count { it.msg == line }, "once per run")

        // A run takes it out as well: with no other account left, it waits quietly (no "מפעיל מחדש בעוד 15 שנ'" loop).
        val store2Dir = dataDir()
        val log2 = LogBus(store2Dir)
        val am2 = AccountManager(store2Dir, log2)
        am2.gate.begin("a")
        am2.gate.finish("a", RefreshResult.Stuck)
        val store2 = Store(store2Dir)
        store2.updateConfig { it.copy(jobs = listOf(Job(id = "j1", source = "src", target = "dst", accountIds = listOf("a")))) }
        val jobs2 = manager(store2, store2Dir, log = log2, accounts = am2)
        // The configured account as a round sees it (its stuck client stays in the map in the app; no TDLib here).
        jobs2.roundAccounts = { ids -> ids.map { org.tgbackup.app.data.Account(id = it) } }
        val runnerReached = AtomicInteger()
        jobs2.beforeRunner = { runnerReached.incrementAndGet() }
        assertNull(jobs2.start("j1"))
        waitUntil("the run left the stuck account out and waits", timeoutMs = 20_000) {
            log2.entries.value.any { it.msg == line } && jobs2.status().phase == ALL_STUCK_PHASE
        }
        Thread.sleep(300)
        val waitLine = "[j1] ⏸ כל החשבונות של המשימה תקועים מאז רענון — ממתין; יחזור אחרי הפעלה מחדש של התוכנה"
        assertEquals(1, log2.entries.value.count { it.msg == waitLine })
        assertEquals("⏸ כל החשבונות תקועים — יחזור אחרי הפעלה מחדש של התוכנה", jobs2.status().phase)
        assertTrue(log2.entries.value.none { "מפעיל מחדש בעוד 15 שנ'" in it.msg }, "no error loop")
        assertEquals(1, runnerReached.get(), "one round, then a 10-minute wait")
        assertTrue(jobs2.isRunning("j1"))
        assertTrue("j1" in store2.config.value.autoResume, "never stopped")
        assertTrue(store2.config.value.stopReasons.isEmpty())
        jobs2.stop("j1")
    }

    @Test
    fun noPeriodicFlagWhileAnAccountOfTheJobIsInARefresh() {
        val dir = dataDir()
        val log = LogBus(dir)
        val am = AccountManager(dir, log)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log, accounts = am)
        val t = 100_000_000L
        assertEquals(listOf("b"), am.beginRefresh(listOf("b")))
        assertFalse(jobs.periodicTick("j1", "j1", listOf(busyUsage(), busyUsage()), listOf("A", "B"), t, listOf("a", "b")))
        assertFalse("j1" in jobs.refreshWanted)
        am.gate.finish("b", RefreshResult.Done)
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage(), busyUsage()), listOf("A", "B"), t, listOf("a", "b")))
    }

    @Test
    fun aFailedPeriodicRefreshDoesNotEndTheRun() {
        val dir = dataDir()
        val log = LogBus(dir)
        val store = storeWithTwoAccountJob(dir)
        val jobs = manager(store, dir, log = log)
        jobs.beginAccounts = { it }
        jobs.refreshPeriodic = { _, _, _ -> error("boom") }
        val atSafePoint = AtomicInteger()
        jobs.beforeRunner = { id ->
            atSafePoint.incrementAndGet()
            if (id in jobs.refreshWanted) throw RefreshPoint()
        }

        jobs.refreshWanted.add("j1")
        assertNull(jobs.start("j1"))

        waitUntil("the run went on after the failed refresh", timeoutMs = 10_000) { atSafePoint.get() >= 2 }
        assertTrue(jobs.isRunning("j1"))
        assertTrue("j1" in store.config.value.autoResume)
        assertFalse("j1" in jobs.refreshWanted)
        assertTrue(jobs.periodicAttemptAt["j1"] != null, "the back-off applies")
        assertTrue(log.entries.value.any { it.msg == "[j1] 🔄 רענון נכשל: boom — ממשיך" })
        jobs.stop("j1")
    }

    @Test
    fun noAccountRefreshedSaysSoAndLogsNoResume() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        val calls = jobs.recordPeriodic()
        jobs.beginAccounts = { emptyList() }

        runBlocking { jobs.refreshAtSafePoint("j1", "j1", listOf("a", "b")) }
        assertTrue(calls.isEmpty())
        assertTrue(log.entries.value.any { it.msg == "[j1] 🔄 אין חשבון שהתרענן — ממשיך" })
        assertTrue(log.entries.value.none { "רענון הושלם" in it.msg })
        assertTrue(jobs.periodicAttemptAt["j1"] != null)

        // Begun, but none Done (skipped, failed or stuck).
        jobs.beginAccounts = { it }
        jobs.refreshPeriodic = { _, ids, _ -> ids.associateWith { RefreshResult.Skipped } }
        runBlocking { jobs.refreshAtSafePoint("j1", "j1", listOf("a", "b")) }
        assertEquals(2, log.entries.value.count { it.msg == "[j1] 🔄 אין חשבון שהתרענן — ממשיך" })

        jobs.reporter("j1").copied()
        assertTrue(log.entries.value.none { "🔄 חזרה לפעילות" in it.msg })
    }

    @Test
    fun aLongRefreshIsNotGivenUpAsAStaleFlag() {
        val dir = dataDir()
        val log = LogBus(dir)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log)
        val t = 100_000_000L
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t))
        val inRefresh = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        jobs.recordPeriodic {
            inRefresh.complete(Unit)
            release.await()
        }
        val refresh = scope.async { jobs.refreshAtSafePoint("j1", "j1", listOf("a")) }
        waitUntil("the refresh runs") { inRefresh.isCompleted }
        // Ticks more than two hours after the flag, while the refresh still runs: no give-up line, no new flag.
        assertFalse(jobs.periodicTick("j1", "j1", listOf(busyUsage()), listOf("A"), t + 7_300_000))
        assertFalse("j1" in jobs.refreshWanted)
        release.complete(Unit)
        runBlocking { refresh.await() }
        assertTrue(log.entries.value.none { "רענון בוטל" in it.msg })
    }

    @Test
    fun aStuckAccountNeverFlagsAPeriodicRefresh() {
        val dir = dataDir()
        val log = LogBus(dir)
        val am = AccountManager(dir, log)
        am.gate.begin("a")
        am.gate.finish("a", RefreshResult.Stuck)
        val jobs = manager(storeWithTwoAccountJob(dir), dir, log = log, accounts = am)
        val t = 100_000_000L

        // Only the stuck account did 12 hours: no flag.
        assertFalse(jobs.periodicTick("j1", "j1", listOf(busyUsage(), org.tgbackup.app.tg.AccountUsage(0)), listOf("A", "B"), t, listOf("a", "b")))
        assertFalse("j1" in jobs.refreshWanted)
        // The other account did: flagged.
        assertTrue(jobs.periodicTick("j1", "j1", listOf(busyUsage(), busyUsage()), listOf("A", "B"), t, listOf("a", "b")))
    }

    @Test
    fun aStuckAccountNeverStopsAJobForARule() {
        val regular = org.tgbackup.app.data.Account(id = "a")
        val bot = org.tgbackup.app.data.Account(id = "b", botToken = "1:x")

        // "בלי הורדה" with its regular account stuck: the round waits quietly, it is not stopped (and is no error).
        assertEquals(RoundDecision(allStuck = true), roundDecision(listOf(regular, bot), usable = setOf("b"), viaTakeout = true))
        // Every account stuck: the same.
        assertEquals(RoundDecision(allStuck = true), roundDecision(listOf(regular, bot), usable = emptySet(), viaTakeout = false))
        // Only bots left outside "בלי הורדה": they go on.
        assertEquals(RoundDecision(), roundDecision(listOf(regular, bot), usable = setOf("b"), viaTakeout = false))
        // Nothing stuck: goes on; a job configured with bots only in "בלי הורדה" is still stopped by the rule.
        assertEquals(RoundDecision(), roundDecision(listOf(regular, bot), usable = setOf("a", "b"), viaTakeout = true))
        assertEquals(MSG_BOTS_ONLY_TAKEOUT, roundDecision(listOf(bot), usable = setOf("b"), viaTakeout = true).stop)
        // A regular account still free with bots in "בלי הורדה": goes on.
        assertEquals(RoundDecision(), roundDecision(listOf(regular, bot), usable = setOf("a"), viaTakeout = true))
        // No client at all: the old error.
        assertEquals("אף אחד מהחשבונות של המשימה לא מוגדר עם API ID", roundDecision(emptyList(), emptySet(), false).error)
    }
}
