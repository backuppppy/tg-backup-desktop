package org.tgbackup.desktop.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.tgbackup.app.tg.CacheLimit
import org.tgbackup.desktop.DesktopApp

/** One account's line on the cache screen, in bytes. */
@Serializable
data class CacheAccountDto(val tag: String, val isBot: Boolean, val media: Long, val db: Long, val backups: Long)

/** The cache screen: the limit (MB) and its range, each account's cache (largest first), and the data folder on disk now. */
@Serializable
data class CacheDto(
    val perAccountMb: Long,
    val minMb: Long,
    val maxMb: Long,
    val accounts: List<CacheAccountDto>,
    val disk: Long,
)

@Serializable
data class CacheInput(val perAccountMb: Long)

/** One account in "נקה מטמון עכשיו": how much its clean freed; skipped when it was not ready or busy. */
@Serializable
data class CacheCleanAccountDto(val tag: String, val freedBytes: Long, val skipped: Boolean)

/** "נקה מטמון עכשיו" as it goes: running, accounts done of total, the one in hand, and what was freed so far. */
@Serializable
data class CacheCleanDto(
    val running: Boolean,
    val done: Int,
    val total: Int,
    val current: String?,
    val files: Int,
    val freedBytes: Long,
    val accounts: List<CacheCleanAccountDto>,
    val startedAt: Long,
    val finishedAt: Long,
)

/**
 * Settings → מטמון: `GET /api/cache` (the sizes now, measured on disk), `PUT /api/cache` (the limit per account, in
 * MB), `POST /api/cache/clean` ("נקה מטמון עכשיו": deletes the media in the background) and `GET /api/cache/clean`
 * (how far that clean is and how much it freed, after each account).
 */
fun Route.cacheRoutes(app: DesktopApp) {
    get("/api/cache") {
        val r = withContext(Dispatchers.IO) { app.accounts.cacheReport() }
        call.respond(
            CacheDto(
                perAccountMb = app.store.config.value.cache.perAccountMb,
                minMb = CacheLimit.MIN_MB,
                maxMb = CacheLimit.MAX_MB,
                accounts = r.accounts.map { CacheAccountDto(it.tag, it.isBot, it.mediaBytes, it.dbBytes, it.backupBytes) },
                disk = r.diskBytes,
            ),
        )
    }

    put("/api/cache") {
        command {
            val mb = call.receive<CacheInput>().perAccountMb
            if (mb < CacheLimit.MIN_MB || mb > CacheLimit.MAX_MB) {
                throw Refusal(HttpStatusCode.BadRequest, "המגבלה צריכה להיות בין ${CacheLimit.MIN_MB}MB ל-${CacheLimit.MAX_MB / 1024}GB")
            }
            app.store.updateConfig { it.copy(cache = it.cache.copy(perAccountMb = mb)) }
        }
    }

    get("/api/cache/clean") {
        val s = app.accounts.cacheClean.value
        call.respond(
            CacheCleanDto(
                running = s.running,
                done = s.done,
                total = s.total,
                current = s.current,
                files = s.files,
                freedBytes = s.freedBytes,
                accounts = s.accounts.map { CacheCleanAccountDto(it.tag, it.freedBytes, it.skipped) },
                startedAt = s.startedAt,
                finishedAt = s.finishedAt,
            ),
        )
    }

    post("/api/cache/clean") {
        command {
            if (!app.accounts.cacheClean.value.running) app.scope.launch { app.accounts.cleanCacheNow() }
        }
    }
}
