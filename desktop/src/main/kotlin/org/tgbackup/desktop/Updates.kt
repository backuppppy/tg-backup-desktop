package org.tgbackup.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.tgbackup.app.engine.LogBus
import org.tgbackup.desktop.server.UpdateDto
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.outputStream

/** The program's newest official release (GitHub's "latest" never returns a Pre-release; 404 while there is none). */
const val LATEST_RELEASE_URL = "https://api.github.com/repos/backuppppy/tg-backup-desktop/releases/latest"

/** How often a running program looks for a new official release (and once at start). */
const val UPDATE_CHECK_EVERY_MS = 24 * 3_600_000L

/** How long a download may get no bytes before it is given up. */
const val DOWNLOAD_STALL_MS = 60_000L

/** How long "אחר כך" hides the banner for the same release. */
const val UPDATE_SNOOZE_MS = 24 * 3_600_000L

private const val MSG_DOWNLOAD_FAILED = "הורדת העדכון נכשלה. אפשר לנסות שוב."
private const val MSG_BAD_FILE = "הקובץ שהורד פגום. אפשר לנסות שוב."
private const val MSG_STALLED = "ההורדה נתקעה. אפשר לנסות שוב."
private const val MSG_NOT_LAUNCHED = "ההתקנה לא הופעלה. אפשר לנסות שוב."

/** An official release: tag `v<version>-build.<build>` with its installer (`TGBackup-Setup-*.exe`). */
data class OfficialRelease(
    val tag: String,
    val build: Int,
    val version: String,
    val notes: String,
    val assetUrl: String,
    val size: Long,
    /** The asset's `digest` (`sha256:<hex>`) as hex; null when GitHub gave none (then only the size is checked). */
    val sha256: String?,
    /** GitHub gave a `digest` that is not `sha256:<64 hex>`: only the size is checked (logged once). */
    val digestInvalid: Boolean = false,
)

private val TAG = Regex("""^v(\d+(?:\.\d+)*)-build\.(\d+)$""")
private val INSTALLER = Regex("""^TGBackup-Setup-.*\.exe$""")
private val SHA256 = Regex("""^sha256:([0-9a-fA-F]{64})$""")
private val json = Json { ignoreUnknownKeys = true }

/** A `releases/latest` answer, or null when it is not one we can offer (another tag form, no installer, not JSON). */
fun parseLatest(text: String): OfficialRelease? = runCatching {
    val o = json.parseToJsonElement(text).jsonObject
    val tag = o.string("tag_name") ?: return null
    val m = TAG.matchEntire(tag) ?: return null
    val build = m.groupValues[2].toIntOrNull() ?: return null
    val asset = o["assets"]?.jsonArray?.map { it.jsonObject }?.firstOrNull { INSTALLER.matches(it.string("name") ?: "") }
        ?: return null
    OfficialRelease(
        tag = tag,
        build = build,
        version = m.groupValues[1],
        notes = o.string("body") ?: "",
        assetUrl = asset.string("browser_download_url") ?: return null,
        size = asset["size"]?.jsonPrimitive?.longOrNull ?: return null,
        sha256 = asset.string("digest")?.let { SHA256.matchEntire(it)?.groupValues?.get(1)?.lowercase() },
        digestInvalid = asset.string("digest")?.let { !SHA256.matches(it) } ?: false,
    )
}.getOrNull()

private fun JsonObject.string(key: String): String? = runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

/** Whether [release] is newer than this build's run number [current]. A local build (0) is never offered one. */
fun isNewer(current: Int, release: OfficialRelease): Boolean = current > 0 && release.build > current

/** A download that did not end with a checked installer; its Hebrew [message] is in the state too. */
class UpdateFailed(override val message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The update from inside the program, official releases only. [start] checks [LATEST_RELEASE_URL] now and every
 * 24 h; a failed check (offline, a GitHub error, 404 while there is no official release) changes nothing and is
 * never reported. [state] is what the banner shows: null when there is nothing newer than [currentBuild] or the
 * user put that release off ([snooze], saved in [prefs] for 24 h). [download] fetches the installer into [dir]
 * (under the data dir: never a Temp path with Hebrew in it) and checks its size and SHA-256; [install] then hands it
 * to the caller's launcher.
 */
class Updates(
    private val prefs: DesktopPrefs,
    private val log: LogBus,
    private val fetch: suspend (String) -> String?,
    private val now: () -> Long,
    private val scope: CoroutineScope,
    private val dir: Path,
    private val currentBuild: Int = DesktopBuildConfig.BUILD_NUMBER,
    /** Opens the installer's bytes (GitHub redirects the asset URL); throws when it cannot. */
    private val open: suspend (String) -> InputStream = ::openDownload,
    /** A download with no new bytes for this long is given up (the stream is closed); "נסה שוב" then shows. */
    private val stallMs: Long = DOWNLOAD_STALL_MS,
) {
    private data class Offer(val release: OfficialRelease, val phase: String = "available", val progress: Int = 0, val error: String? = null)

    private val offer = MutableStateFlow<Offer?>(null)
    private val shown = MutableStateFlow<UpdateDto?>(null)
    val state: StateFlow<UpdateDto?> = shown.asStateFlow()

    private val downloading = Mutex()
    private val installing = AtomicBoolean(false)
    private var wakeUp: Job? = null
    private var warnedDigest: String? = null

    /** When the running download last got bytes (System.nanoTime), for the stall watchdog. */
    private val lastBytesAt = AtomicLong(0)

    /** Checks now and then every 24 h, until [scope] ends. An installer left from an earlier update goes first. */
    fun start() {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { dir.toFile().listFiles()?.forEach { it.delete() } }
            }
            while (true) {
                checkNow()
                delay(UPDATE_CHECK_EVERY_MS)
            }
        }
    }

    /** One check: a release newer than this build is offered (a newer one replaces an older offer). */
    suspend fun checkNow() {
        val text = runCatching { fetch(LATEST_RELEASE_URL) }.getOrNull()
        // One line per check (at start and daily), no Sentry: offline, a GitHub error and 404 (no official release) look alike.
        if (text == null) log.info("בדיקת עדכון: אין גרסה רשמית או שהבדיקה נכשלה (אין רשת / שגיאה מ-GitHub / HTTP 404)")
        val release = text?.let(::parseLatest)
        if (text != null) {
            val wanted = release?.takeIf { isNewer(currentBuild, it) }
            if (wanted != null && wanted.digestInvalid && warnedDigest != wanted.tag) {
                warnedDigest = wanted.tag
                log.info("עדכון ${wanted.version}: digest לא תקין — בודק רק גודל")
            }
            setOffer { current ->
                when {
                    wanted == null -> current?.takeIf { it.phase == "downloading" }
                    current?.release?.tag == wanted.tag -> current
                    // Never change the release under a running download.
                    current?.phase == "downloading" -> current
                    else -> Offer(wanted)
                }
            }
        }
        publish()
    }

    /** "אחר כך": this release is not shown again for 24 h (a newer one is). */
    fun snooze() {
        val tag = offer.value?.release?.tag ?: return
        prefs.update { it.copy(updateSnoozed = UpdateSnooze(tag, now() + UPDATE_SNOOZE_MS)) }
        publish()
    }

    /** Downloads the offered installer (once: a checked file is reused) and returns it; [state] follows the bytes. */
    suspend fun download(): Path = downloading.withLock {
        val release = offer.value?.release ?: throw UpdateFailed(MSG_DOWNLOAD_FAILED)
        val target = dir.resolve(fileNameOf(release))
        if (offer.value?.phase == "ready" && target.exists() && target.fileSize() == release.size) return target
        setOffer { it?.copy(phase = "downloading", progress = 0, error = null) }
        val part = dir.resolve("${target.fileName}.part")
        var stalled = false
        var watchdog: Job? = null
        try {
            val input = open(release.assetUrl)
            lastBytesAt.set(System.nanoTime())
            // A read that blocks with the connection still open: closing the stream ends it.
            watchdog = scope.launch {
                while (true) {
                    delay((stallMs / 4).coerceAtLeast(10))
                    if ((System.nanoTime() - lastBytesAt.get()) / 1_000_000 >= stallMs) {
                        stalled = true
                        runCatching { input.close() }
                        return@launch
                    }
                }
            }
            withContext(Dispatchers.IO) { input.use { copyChecked(it, release, part) } }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Throwable) {
            runCatching { part.deleteIfExists() }
            runCatching { target.deleteIfExists() }
            if (e is CancellationException) throw e
            val message = if (stalled) MSG_STALLED else (e as? UpdateFailed)?.message ?: MSG_DOWNLOAD_FAILED
            fail(message)
            log.warn("$message (${e::class.java.simpleName}: ${e.message})")
            throw (e as? UpdateFailed)?.takeUnless { stalled } ?: UpdateFailed(message, e)
        } finally {
            watchdog?.cancel()
        }
        setOffer { it?.copy(phase = "ready", progress = 100) }
        target
    }

    /**
     * "עדכן עכשיו": downloads when needed, then [launch]es the installer (true when it started; the caller then ends
     * the program). A second call while one runs does nothing.
     */
    fun install(launch: (Path) -> Boolean): Job = scope.launch {
        if (!installing.compareAndSet(false, true)) return@launch
        try {
            val file = runCatching { download() }.getOrElse { if (it is CancellationException) throw it else return@launch }
            val started = runCatching { launch(file) }
                .onFailure { log.warn("$MSG_NOT_LAUNCHED (${it::class.java.simpleName}: ${it.message})") }
                .getOrDefault(false)
            if (started) log.info("ההתקנה של גרסה ${offer.value?.release?.version} הופעלה") else fail(MSG_NOT_LAUNCHED)
        } finally {
            installing.set(false)
        }
    }

    /** [input] into [part], with the progress; throws [UpdateFailed] unless its size and SHA-256 are the release's. */
    private fun copyChecked(input: InputStream, release: OfficialRelease, part: Path) {
        Files.createDirectories(dir)
        val digest = MessageDigest.getInstance("SHA-256")
        var read = 0L
        var lastPercent = 0
        part.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                read += n
                lastBytesAt.set(System.nanoTime())
                // More than GitHub said: not the file it described.
                if (read > release.size) throw UpdateFailed(MSG_BAD_FILE)
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
                val percent = if (release.size > 0) (read * 100 / release.size).toInt() else 0
                if (percent != lastPercent) {
                    lastPercent = percent
                    setOffer { it?.copy(progress = percent) }
                }
            }
        }
        if (read != release.size) throw UpdateFailed(MSG_BAD_FILE)
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (release.sha256 != null && hex != release.sha256) throw UpdateFailed(MSG_BAD_FILE)
    }

    private fun fail(message: String): Unit = setOffer { it?.copy(phase = "error", progress = 0, error = message) }

    private fun setOffer(f: (Offer?) -> Offer?) {
        synchronized(this) { offer.value = f(offer.value) }
        publish()
    }

    /** The banner's value now; while the offer is put off, wakes itself when the 24 h end. */
    private fun publish(): Unit = synchronized(this) {
        val o = offer.value
        val snoozed = prefs.value.value.updateSnoozed
        // A download the user started is never hidden.
        val hiddenFor = snoozed?.takeIf { o != null && it.tag == o.release.tag && o.phase != "downloading" }
            ?.let { it.until - now() }?.takeIf { it > 0 }
        shown.value = if (o == null || hiddenFor != null) null else o.toDto()
        wakeUp?.cancel()
        wakeUp = hiddenFor?.let { ms -> scope.launch { delay(ms); publish() } }
    }

    private fun Offer.toDto() = UpdateDto(release.version, release.build, release.size, release.notes, phase, progress, error)
}

/** The installer's file name: the asset's own when it is a plain one, else a fixed one. */
private fun fileNameOf(release: OfficialRelease): String {
    val name = release.assetUrl.substringAfterLast('/')
    return if (INSTALLER.matches(name) && name.all { it.isLetterOrDigit() && it.code < 128 || it in "._-" }) name
    else "TGBackup-Setup-${release.version}-build.${release.build}.exe"
}

private val http: HttpClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build()
}

/** GitHub's `releases/latest` body, or null for anything but a 200 (404 while there is no official release) or a failure. */
suspend fun fetchLatestRelease(url: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        val request = HttpRequest.newBuilder(URI(url))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TGBackup")
            .timeout(Duration.ofSeconds(30))
            .GET().build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (r.statusCode() == 200) r.body() else null
    }.getOrNull()
}

/** The installer's bytes (GitHub answers the asset URL with a redirect); an answer other than 200 throws. */
private suspend fun openDownload(url: String): InputStream = withContext(Dispatchers.IO) {
    val request = HttpRequest.newBuilder(URI(url)).header("User-Agent", "TGBackup").timeout(Duration.ofSeconds(30)).GET().build()
    val r = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
    if (r.statusCode() != 200) {
        r.body().close()
        throw IOException("HTTP ${r.statusCode()}")
    }
    r.body()
}
