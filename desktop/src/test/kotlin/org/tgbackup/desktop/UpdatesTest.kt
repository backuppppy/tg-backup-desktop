package org.tgbackup.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.tgbackup.app.engine.LogBus
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HOUR = 3_600_000L

/** A `releases/latest` answer as GitHub gives it (trimmed to the fields read, plus a few that are not). */
private fun latestJson(
    build: Int,
    version: String = "1.0.0",
    size: Long = 5,
    digest: String? = null,
    assetName: String = "TGBackup-Setup-$version-build.$build.exe",
) = """
    {
      "tag_name": "v$version-build.$build",
      "name": "TG Backup $version",
      "prerelease": false,
      "body": "מה חדש\n- דבר אחד",
      "assets": [
        {"name": "checksums.txt", "size": 10, "browser_download_url": "https://example.invalid/checksums.txt"},
        {
          "name": "$assetName",
          "size": $size,
          ${digest?.let { "\"digest\": \"$it\"," } ?: ""}
          "browser_download_url": "https://example.invalid/download/v$version-build.$build/$assetName"
        }
      ]
    }
""".trimIndent()

private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class UpdatesTest {
    private val root: Path = Files.createTempDirectory("updates-test").resolve("תיקייה עם רווח")
    private val dataDir: File = root.toFile().apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = LogBus(dataDir)
    private val prefs = DesktopPrefs(dataDir)
    private var clock = 1_000_000L
    private var answer: String? = null
    private val fetched = mutableListOf<String>()
    private var payload = "12345".toByteArray()

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun updates(current: Int = 178, p: DesktopPrefs = prefs) = Updates(
        p, log, fetch = { url -> fetched += url; answer }, now = { clock }, scope = scope,
        dir = root.resolve("updates"), currentBuild = current, open = { ByteArrayInputStream(payload) },
    )

    @Test
    fun parsesTheLatestRelease() {
        val hex = "ab".repeat(32)
        val r = assertNotNull(parseLatest(latestJson(200, digest = "sha256:$hex", size = 1234)))
        assertEquals("v1.0.0-build.200", r.tag)
        assertEquals(200, r.build)
        assertEquals("1.0.0", r.version)
        assertEquals("מה חדש\n- דבר אחד", r.notes)
        assertEquals("https://example.invalid/download/v1.0.0-build.200/TGBackup-Setup-1.0.0-build.200.exe", r.assetUrl)
        assertEquals(1234, r.size)
        assertEquals(hex, r.sha256)
        // No digest: null (only the size is checked then).
        assertNull(assertNotNull(parseLatest(latestJson(200))).sha256)
    }

    @Test
    fun withoutTheInstallerOrAGoodTagThereIsNothing() {
        assertNull(parseLatest(latestJson(200, assetName = "TGBackup-1.0.0.msi")))
        assertNull(parseLatest(latestJson(200).replace("v1.0.0-build.200", "v1.0.0")))
        assertNull(parseLatest("{not json"))
        assertNull(parseLatest("""{"message":"Not Found"}"""))
    }

    @Test
    fun onlyAHigherBuildIsNewerAndNeverForALocalBuild() {
        val r = assertNotNull(parseLatest(latestJson(200)))
        assertTrue(isNewer(178, r))
        assertFalse(isNewer(200, r))
        assertFalse(isNewer(201, r))
        assertFalse(isNewer(0, r))
    }

    @Test
    fun offlineShowsNothing() = runBlocking {
        val u = updates()
        answer = null
        u.checkNow()
        assertNull(u.state.value)
        assertEquals(listOf(LATEST_RELEASE_URL), fetched)
        // One log line for the failed check (offline / GitHub error / 404).
        assertEquals(1, log.entries.value.count { it.msg.startsWith("בדיקת עדכון:") })
    }

    @Test
    fun aMalformedDigestIsLoggedOnceAndOnlyTheSizeIsChecked() = runBlocking {
        answer = latestJson(200, size = 5, digest = "md5:abc")
        val u = updates()
        u.checkNow()
        u.checkNow()
        assertEquals(1, log.entries.value.count { it.msg.contains("digest לא תקין") })
        assertTrue(u.download().exists())
    }

    @Test
    fun aDownloadWithNoNewBytesIsGivenUpAsStalled() = runBlocking {
        answer = latestJson(200, size = 5)
        val release = java.util.concurrent.CountDownLatch(1)
        // Sends 2 bytes, then blocks (the connection stays open) until closed.
        val stuck = object : java.io.InputStream() {
            var sent = false
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) { sent = true; b[off] = 1; b[off + 1] = 2; return 2 }
                release.await()
                throw java.io.IOException("closed")
            }
            override fun close() = release.countDown()
        }
        val u = Updates(
            prefs, log, fetch = { answer }, now = { clock }, scope = scope, dir = root.resolve("updates"),
            currentBuild = 178, open = { stuck }, stallMs = 200,
        )
        u.checkNow()
        assertFailsWith<UpdateFailed> { u.download() }
        assertEquals("error", u.state.value?.phase)
        assertEquals("ההורדה נתקעה. אפשר לנסות שוב.", u.state.value?.error)
    }

    @Test
    fun aNewerReleaseIsOffered() = runBlocking {
        val u = updates()
        answer = latestJson(200, size = 5)
        u.checkNow()
        val s = assertNotNull(u.state.value)
        assertEquals("1.0.0", s.version)
        assertEquals(200, s.build)
        assertEquals(5, s.sizeBytes)
        assertEquals("available", s.phase)
        assertEquals("מה חדש\n- דבר אחד", s.notes)
    }

    @Test
    fun theSameOrAnOlderBuildIsNotOffered() = runBlocking {
        answer = latestJson(200)
        updates(current = 200).apply { checkNow() }.let { assertNull(it.state.value) }
        updates(current = 0).apply { checkNow() }.let { assertNull(it.state.value) }
    }

    @Test
    fun laterHidesThatTagFor24HoursEvenAfterARestart() = runBlocking {
        answer = latestJson(200)
        val u = updates()
        u.checkNow()
        u.snooze()
        assertNull(u.state.value)
        assertEquals("v1.0.0-build.200", prefs.value.value.updateSnoozed?.tag)
        // A new launch reads the saved choice.
        val again = updates(p = DesktopPrefs(dataDir))
        clock += 23 * HOUR
        again.checkNow()
        assertNull(again.state.value)
        clock += 2 * HOUR
        again.checkNow()
        assertEquals("available", again.state.value?.phase)
    }

    @Test
    fun aHigherBuildShowsAtOnceAfterLater() = runBlocking {
        answer = latestJson(200)
        val u = updates()
        u.checkNow()
        u.snooze()
        answer = latestJson(205, version = "1.0.1")
        u.checkNow()
        assertEquals(205, u.state.value?.build)
    }

    @Test
    fun aDownloadThatMatchesIsReady() = runBlocking {
        payload = "12345".toByteArray()
        answer = latestJson(200, size = 5, digest = "sha256:${sha256(payload)}")
        val u = updates()
        u.checkNow()
        val file = u.download()
        assertEquals("TGBackup-Setup-1.0.0-build.200.exe", file.fileName.toString())
        assertTrue(payload.contentEquals(file.readBytes()))
        assertEquals("ready", u.state.value?.phase)
        assertEquals(100, u.state.value?.progress)
        // Only the installer stays (no partial file).
        assertEquals(listOf(file), root.resolve("updates").listDirectoryEntries())
    }

    @Test
    fun aWrongSha256IsAnErrorAndTheFileIsDeleted() = runBlocking {
        payload = "12345".toByteArray()
        answer = latestJson(200, size = 5, digest = "sha256:${"00".repeat(32)}")
        val u = updates()
        u.checkNow()
        assertFailsWith<UpdateFailed> { u.download() }
        val s = assertNotNull(u.state.value)
        assertEquals("error", s.phase)
        assertEquals("הקובץ שהורד פגום. אפשר לנסות שוב.", s.error)
        assertTrue(root.resolve("updates").let { !it.exists() || it.listDirectoryEntries().isEmpty() })
    }

    @Test
    fun aWrongSizeIsAnErrorToo() = runBlocking {
        payload = "1234".toByteArray()
        answer = latestJson(200, size = 5)
        val u = updates()
        u.checkNow()
        assertFailsWith<UpdateFailed> { u.download() }
        assertEquals("error", u.state.value?.phase)
        assertTrue(root.resolve("updates").let { !it.exists() || it.listDirectoryEntries().isEmpty() })
    }

    @Test
    fun aBrokenConnectionIsAnError() = runBlocking {
        answer = latestJson(200, size = 5)
        val u = Updates(
            prefs, log, fetch = { answer }, now = { clock }, scope = scope, dir = root.resolve("updates"),
            currentBuild = 178, open = { throw java.io.IOException("reset") },
        )
        u.checkNow()
        assertFailsWith<UpdateFailed> { u.download() }
        assertEquals("הורדת העדכון נכשלה. אפשר לנסות שוב.", u.state.value?.error)
    }

    @Test
    fun installLaunchesTheDownloadedInstaller() = runBlocking {
        payload = "12345".toByteArray()
        answer = latestJson(200, size = 5)
        val u = updates()
        u.checkNow()
        val launched = kotlinx.coroutines.CompletableDeferred<Path>()
        u.install { launched.complete(it); true }.join()
        assertEquals("TGBackup-Setup-1.0.0-build.200.exe", launched.await().fileName.toString())
        assertEquals("ready", u.state.value?.phase)
    }

    @Test
    fun anInstallerThatDoesNotStartIsAnError() = runBlocking {
        answer = latestJson(200, size = 5)
        val u = updates()
        u.checkNow()
        u.install { false }.join()
        assertEquals("error", u.state.value?.phase)
        assertEquals("ההתקנה לא הופעלה. אפשר לנסות שוב.", u.state.value?.error)
    }

    @Test
    fun startRemovesAnInstallerLeftFromAnEarlierUpdate() = runBlocking {
        val old = Files.createDirectories(root.resolve("updates")).resolve("TGBackup-Setup-0.9.0-build.150.exe")
        Files.writeString(old, "old")
        updates().start()
        kotlinx.coroutines.withTimeout(5_000) { while (old.exists() || fetched.isEmpty()) kotlinx.coroutines.delay(20) }
        assertFalse(old.exists())
    }
}
