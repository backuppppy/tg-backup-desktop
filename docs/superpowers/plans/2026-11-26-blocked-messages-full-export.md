# Blocked messages through the export session, full chat export, and finishing round 0.3.1 — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** (a) A bot may help a "בלי הורדה" (takeout) job: it sends the ordinary messages in turns, and every message Telegram blocked for copyright goes to the regular account's export session. (b) The chat export reads the whole chat, also in protected groups. (c) Finish the open future changes 16–20 in both products (plan `2026-11-25-latest-build-update.md`, Tasks 3–5) and ship desktop 0.3.1 + app 2.2.37 as Pre-releases.

**Architecture:** All engine work stays inside `TakeoutJobRunner` (the hard rule: `JobRunner` and `TakeoutJobRunner` never touch each other). A bot gets only "copy message N" from the takeout runner and copies it with its own TDLib client (`Copier.copyContent` + `sendAndWait`); it never sees the export session. The takeout read already knows a message is blocked (`MTPDmessage.vrestriction_reason`), and the bot double-checks with TDLib's `Message.restrictionInfo` and hands the message back. `TakeoutJobRunner.kt`, `SenderRotation.kt`, `ApiWrap.kt` and `TakeoutCopier.kt` are byte-identical in both repos today: change them in the desktop repo, copy them to the app (`cmp` must say identical).

**Tech Stack:** Kotlin/JVM 17, TDLib (`dev.g000sha256.tdl` 15.0.0), own MTProto (`export-core`), Ktor + vanilla JS (desktop), Compose (app), GitHub Actions.

**Spec:** this conversation's decisions (2026-11-26), recorded as sections 21–22 of `docs/future-changes.md` by Task 1; sections 16–20 of the same file; plan `docs/superpowers/plans/2026-11-25-latest-build-update.md` (its Global Constraints still apply, except where this plan's constraints differ).

## Global Constraints

- Verified live 2026-11-26 (memory `tg-backup-takeout-rules`): TDLib, for regular accounts **and bots**, returns a copyright-blocked message with `restrictionInfo != null` and content `MessageText("This message couldn't be displayed on your device due to copyright infringement.")`. Takeout `channels.getMessages` / `messages.search` return the full original with `vrestriction_reason = [all/copyright]`. `TakeoutCopier.send` of such a message succeeds, and the copy is **not** blocked.
- A message is "blocked" when `vrestriction_reason` is non-empty (takeout) or `restrictionInfo != null` (TDLib). Every reason counts, not only `copyright`.
- A regular job (no "בלי הורדה") does not change at all: bots copy every message as today.
- A takeout job needs at least one regular account; bots only → the existing refusal `MSG_BOT_NEEDS_REGULAR`. The second `botRule` branch (bot + בלי הורדה refused) is removed everywhere (engine, desktop `jobs.js`, app `JobsScreen` uses `botRule` directly).
- Bots never get the export session, and never read the source's history.
- Source protected from forwarding (`CopyPeer.isNoForwards`) → bots stay idle in that job (one `log.info` line), all messages go through the takeout accounts as today.
- Versions: desktop `tgbVersion=0.3.1` (already set; this is the first published 0.3.1). App `2.2.37`, `appVersionCode = 2_000_022_037`. Every build of both is a **Pre-release**; never edit or retag existing releases (v2.2.36 stays as it is).
- App CI (approved by the user 2026-11-26) creates its own pre-release per green `main` build, tag `v<appVersionName>-build.<run_number>`, title `גרסת בדיקה <version> · בנייה <run>`, asset `tgbackup-<version>-build.<run>.apk`. This replaces the "attach to matching release" step and the manual `gh release create` of the old plan's Task 6.
- UI text Hebrew; code comments English in the existing style. Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Only `main`, push fast-forward only, never force. Pushing workflow files needs the PAT (memory `github_token.md`); github.com may need `-c http.curloptResolve=github.com:443:140.82.112.3`.
- Live tests: harness `engine/src/test/kotlin/org/tgbackup/app/engine/LiveRotationTest.kt` (git-excluded, never commit). Sending is always allowed. Test channel: "ינעל העולם" `-1001396743784` (source and target); blocked ids 282082, 282083 (text), 282809 (video); normal 282084. Never use "גיבוי ינעל העולם" `-1004468012381`.

## Review Focus

- **A bot not in the source or target chat** (its `resolveChat` fails): the job must start without that bot (warning in the log), not fail.
- **A bot gets FloodWait** (bots ≈ 20 msgs/min per chat): a wait over 60 s hands that message to a takeout account at once and rests the bot until the wait ends; order in ORDERED mode is kept.
- **TDLib says blocked but takeout did not** (or the bot's `getMessage` returns null): the message is sent by a takeout account, never skipped.
- **Export of a protected group with `onlyMyMessages`** (user chose "only my messages"): unchanged, still `from_id = self` search.
- **Remote (phone) viewer of the desktop / local build without a run number**: as in the old plan (no install button remotely; "בנייה מקומית", no update offer).

---

### Task 1: Docs — sections 21 and 22 in `docs/future-changes.md` (desktop repo)

**Files:** Modify `docs/future-changes.md` (append after section 20).

- [ ] **Step 1:** Add `## 21. הודעות שטלגרם חסם: בוט עוזר במשימה "בלי הורדה" (שניהם)` — what the user asked (bot leaves blocked messages to the account with the export session; regular jobs unchanged; hard rule kept) and the live evidence from Global Constraints. Add `## 22. ייצוא צ'אט: כל הצ'אט גם בקבוצה מוגנת (שניהם)` — takeout getHistory in "כתיבה מהלב" returned 3 own messages, empty search 165,332; unprotected group identical (999,997).
- [ ] **Step 2:** Commit `docs: future changes 21 (bots in takeout jobs, blocked messages via the export session) and 22 (full chat export in protected chats) [skip ci]`.

### Task 2: Engine — bots in a takeout job (desktop repo)

**Files:**
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/SenderRotation.kt:111-123` (`botRule`), `engine/src/main/kotlin/org/tgbackup/app/engine/TakeoutJobRunner.kt`, `engine/src/main/kotlin/org/tgbackup/app/engine/JobManager.kt:269-271` (comment only), `desktop/src/main/resources/web/screens/jobs.js:496-503`
- Create: `engine/src/main/kotlin/org/tgbackup/app/engine/TakeoutTurns.kt`
- Test: `engine/src/test/kotlin/org/tgbackup/app/engine/SenderRotationTest.kt:143-149`, new `engine/src/test/kotlin/org/tgbackup/app/engine/TakeoutTurnsTest.kt`, `web-tests/` jobs spec that covers `botNote`

**Interfaces:**
- Produces (in `TakeoutTurns.kt`, pure, no Telegram types):
  - `fun isBlocked(reasons: List<*>?): Boolean` — true when non-null and non-empty.
  - `class TakeoutTurns(bots: Int, perTurn: Int, now: () -> Long = System::currentTimeMillis)` — the sender order of one takeout worker: `0` = the takeout account, `1..bots` = bot k−1. `fun next(blocked: Boolean): Int` returns who sends the next message: blocked → always `0` and the turn does not advance; otherwise the current sender, advancing to the next one (skipping resting bots) after `perTurn` messages (`perTurn <= 0` → 1). `fun rest(bot: Int, untilMs: Long)` takes bot `bot` (1-based sender index) out of turns until `untilMs`. With `bots = 0` `next` always returns 0.
  - `botRule(accounts, viaTakeout)` keeps its signature; returns `MSG_BOT_NEEDS_REGULAR` only when all accounts are bots, else null.
- Consumes: `Copier.copyContent(msg, strip, captionOverride)`, `AccountClient.sendAndWait(chatId, content, stuckAfterMs)`, `AccountClient.resolveChat(raw)`, `senderLimit(perMinuteLimit, isBot)`, `SendOutcome`.

- [ ] **Step 1: Failing tests.** `SenderRotationTest.botRules`: change line 148 to `assertNull(botRule(listOf(user, bot), viaTakeout = true))`; keep `assertNotNull(botRule(listOf(bot), viaTakeout = true))` added. `TakeoutTurnsTest`:
  - `turnsRotateAfterPerTurnMessages` — `TakeoutTurns(bots = 2, perTurn = 2)`: `next(false)` ×6 → `[0,0,1,1,2,2]`.
  - `blockedMessagesAlwaysGoToTheTakeoutAccountAndKeepTheTurn` — perTurn 2: `next(false)=0, next(true)=0, next(false)=0, next(false)=1, next(true)=0, next(false)=1`.
  - `aRestingBotIsSkippedUntilItsTime` — clock var; bots 2, perTurn 1; `rest(1, 1000)`; `next(false)` ×3 → `[0,2,0]`; set clock 1000; → `[1,…]` returns to normal order.
  - `noBotsMeansTheTakeoutAccountSendsEverything` — bots 0: always 0.
  - `isBlockedOnlyForANonEmptyList` — null false, empty false, `listOf(Any())` true.
- [ ] **Step 2:** `./gradlew :engine:test --tests '*TakeoutTurnsTest*' --tests '*SenderRotationTest*'` → FAIL (missing class / assertion).
- [ ] **Step 3: Implement `TakeoutTurns.kt` and the `botRule` change** (drop the `viaTakeout && any bot` branch; keep the parameter for callers).
- [ ] **Step 4: Wire into `TakeoutJobRunner`:**
  - Split `accounts` into `regular = accounts.filter { !it.account.isBot }` and `bots = accounts.filter { it.account.isBot }`. Workers (export sessions), `resolveChat`, `openChat`, `latestId` use `regular` only; `fast = job.mode == FAST && regular.size > 1`; the start log says `N חשבונות + M בוטים`.
  - Per bot: `resolveChat(job.source)` and `resolveChat(job.target)`; a failure → `log.warn("[$tag] הבוט ${bot.tag} לא רואה את המקור או היעד — ממשיך בלעדיו")` and the bot is dropped. If `workers[0].src.isNoForwards` → all bots dropped with `log.info("[$tag] המקור מוגן מהעברה — הבוטים לא משתתפים, הכל עובר בסשן הייצוא")`. Bot `limiters` use `senderLimit(job.perMinuteLimit, true)`.
  - Each takeout loop owns one `TakeoutTurns(bots.size, job.messagesPerTurn)`: `loop(w)` one; in `runFast` one per worker (bots are shared; their limiter throttles them).
  - Where `deliver(w, m)` is called today (ordered loop and `rangeWorker`), call `send(w, turns, m)`: `val who = turns.next(isBlocked(m.vrestriction_reason))`; `0` → `deliver(w, m)`; else `botDeliver(bots[who-1], m.vid)` and on `BotResult.HandBack` → `deliver(w, m)`; on `BotResult.Rest(untilMs)` → `turns.rest(who, untilMs)` then `deliver(w, m)`.
  - `private suspend fun botDeliver(bot: AccountClient, id: Int): BotResult` (`sealed interface BotResult { Sent; HandBack(why: String); Rest(untilMs: Long) }`): `getMessage(sourceChatId, id.toLong() shl 20)`; null or `restrictionInfo != null` → `HandBack` (log `"[$tag·${bot.tag}] הודעה $id חסומה בטלגרם — עוברת לחשבון עם סשן הייצוא"` when blocked). `Copier.copyContent(msg, job.stripLinks)` null → `Sent`-equivalent skip (log as `deliver` does for empty). Acquire the bot limiter, `sendAndWait(targetChatId, content, SEND_STUCK_MS)`; `Sent` → `report.copied()`, `report.delivered(...)`, `log.success("[$tag·${bot.tag}] הועתקה הודעה $id")`, random pause 1 400–3 800 ms; `Failed` with `retryAfterSec in 1..60` → wait and retry once; `retryAfterSec > 60` or `SEND_STUCK` → `Rest(now + retryAfterSec*1000)`; any other failure (caption too long, refused copy, disconnected) → `HandBack(r.message)`.
- [ ] **Step 5: UI.** `jobs.js` `botNote`: keep only the bots-only text. Update the existing web test that asserts the takeout+bot note (search `web-tests/` for `בלי הורדה לא עובדת עם בוטים`) to assert no note appears for bot + regular + בלי הורדה. App `JobsScreen` needs no change (it calls `botRule`).
- [ ] **Step 6:** `./gradlew :engine:test` and `cd web-tests && npx playwright test jobs --trace off` → PASS.
- [ ] **Step 7: Live check** (harness, `TGB_LIVE=run TGB_TAKEOUT=1 TGB_WITH_BOT=1 TGB_JOBMODE=ORDERED TGB_SOURCE=-1001396743784 TGB_TARGET=-1001396743784 TGB_START=282800 TGB_TURN=2 TGB_MINUTES=4`, env from `/root/tg-live/env` + `bot.env`, `TGB_2FA` from the user's message): `out.txt` shows bot lines "הועתקה הודעה", and 282809 sent by the takeout account with the hand-off line or by turn rule; no `FAILED`. Record the result in the report.
- [ ] **Step 8:** Commit `engine: a bot helps a בלי הורדה job — ordinary messages in turns, messages Telegram blocked go through the export session`.

### Task 3: Export — read the whole chat with an empty search (desktop repo)

**Files:** Modify `export-core/src/main/kotlin/org/tgbackup/export/ApiWrap.kt:524-565` (`requestChatMessages`).

**Interfaces:** none new.

- [ ] **Step 1:** In `requestChatMessages`, when `!process.info.onlyMyMessages`, send `MTPmessages_Search(vpeer = realPeerInput, vq = "", vfrom_id = null, vfilter = MTPDinputMessagesFilterEmpty, vmin_date = 0, vmax_date = 0, voffset_id = offsetId, vadd_offset = addOffset, vlimit = limit, vmax_id = 0, vmin_id = 0, vhash = 0)` through `splitRequest` instead of `MTPmessages_GetHistory`; keep the `CHANNEL_PRIVATE` fallback around it unchanged. Comment the reason: in a chat protected from forwarding, getHistory inside takeout returns only the account's own messages; the empty search returns all (verified 2026-11-26).
- [ ] **Step 2:** `./gradlew :export-core:test` → PASS (WriterSmokeTest etc.).
- [ ] **Step 3: Live check:** a harness mode `export` (local only) that runs one chat export of `-1002461168600` ("כתיבה מהלב", protected) through `ExportManager.start(...)` with `till` limited to the newest ~300 messages (or stops after 300 messages), then counts messages in the written `result.json` / HTML with `from` ≠ the account. Expected: messages of other people > 0. Record counts in the report. If driving `ExportManager` from the harness is not practical, call `ApiWrap.requestChatMessages`'s new request directly through the harness's takeout session and compare page sizes to the probe numbers (165,332 total); state which was done.
- [ ] **Step 4:** Commit `export: read chats with an empty search — getHistory in an export session returns only your own messages in protected chats`.

### Task 4: Desktop — finish the in-app update (old plan Task 3)

Old plan `2026-11-25-latest-build-update.md` Task 3, unchanged. Work already in the tree (uncommitted: `Updates.kt`, `UpdateRoutes.kt`, `update.js`, `UpdatesTest.kt`, `update.spec.mjs`, `web-tests/unit/update.test.mjs`, edits to `DesktopApp.kt`, `DesktopPrefs.kt`, `ApiServer.kt`, `Dto.kt`, `Events.kt`, `app.js`, `app.css`, `index.html`, `store.js`, `AppWindow.kt`, `Main.kt`, `WindowLoop.kt`, `TGBackup.iss`, tests). The implementer first runs `./gradlew :desktop:test` and the web tests to see what is left, completes the task's steps, and does not rewrite working parts. Brief: `.superpowers/sdd/2026-11-25-latest-build-update/task-3-brief.md`. Commit as in that task.

### Task 5: App — port everything (app repo)

**Files:**
- Copy byte-identical from desktop: `engine/.../engine/JobManager.kt`, `TakeoutJobRunner.kt`, `SenderRotation.kt`, new `TakeoutTurns.kt` → `app/src/main/java/org/tgbackup/app/engine/`; `export-core/src/main/kotlin/org/tgbackup/export/ApiWrap.kt` → app `export-core/...` same path. Copy the tests `TakeoutTurnsTest.kt` if the app has an engine unit-test source set, else skip.
- Then old plan Task 4 (version 2.2.37, `BUILD_NUMBER` from `GITHUB_RUN_NUMBER`, "גרסה 2.2.37 · בנייה N" / "בנייה מקומית") and old plan Task 5 (in-app update), with these changes to Task 5: `parseAppLatest` accepts tags `v<x.y.z>` and `v<x.y.z>-build.<n>`; `data class AppRelease(val version: String, val build: Int /* 0 when the tag has none */, …)`; "newer" = `isNewerVersion(current, candidate.version)`, or equal version and `candidate.build > BuildConfig.BUILD_NUMBER` when the local build number is not 0. Asset: first name ending `.apk`.
- Modify `.github/workflows/build.yml`: replace the step "Attach APK to the matching GitHub release" with "Publish the pre-release" (only `main` push): `tag="v${VERSION}-build.${GITHUB_RUN_NUMBER}"`, copy APK to `out/tgbackup-${VERSION}-build.${GITHUB_RUN_NUMBER}.apk`, `gh release create "$tag" <apk> --target "$GITHUB_SHA" --prerelease --title "גרסת בדיקה ${VERSION} · בנייה ${GITHUB_RUN_NUMBER}" --notes "בנייה אוטומטית מ-${GITHUB_SHA::7}"`. Pass `GITHUB_RUN_NUMBER` through to Gradle (it is in the environment already).

- [ ] **Step 1:** Copy the files; `cmp` each pair → identical. `gradle --no-daemon :app:compileDebugKotlin` (local Gradle: `~/.gradle/wrapper/dists/gradle-8.14.3-bin/*/gradle-8.14.3/bin/gradle`) → success.
- [ ] **Step 2:** Old plan Task 4 steps. Commit `v2.2.37 (part): engine from the desktop (latest-id reads, bots in בלי הורדה jobs), full chat export, build number`.
- [ ] **Step 3:** Old plan Task 5 steps with the changes above (tests `UpdateCheckTest` add: tag `v2.2.37-build.120` parses build 120; same version, build 121 vs local 120 → newer; local build 0 → only a higher version is newer). Commit.
- [ ] **Step 4:** CI workflow change. Commit `ci: every green main build publishes its own pre-release with the APK`.
- [ ] **Step 5:** Local build: `gradle --no-daemon :app:assembleRelease -x lintVitalRelease -x lintVitalReportRelease -x lintVitalAnalyzeRelease` → APK built.

### Task 6: Ship (both repos)

- [ ] In desktop `docs/future-changes.md` mark 18, 20, 21, 22 `✅ בוצע (תוכנה 0.3.1, אפליקציה 2.2.37)`. Commit `[skip ci]` is NOT used on the last desktop commit (CI must build).
- [ ] Desktop: push `HEAD:main`; wait for CI green; pre-release `v0.3.1-build.<n>` exists; copy the installer to `/sdcard/Download/`.
- [ ] App: push `HEAD:main` (with PAT for the workflow file); wait for CI green; pre-release `v2.2.37-build.<n>` with the APK; copy the APK to `/storage/emulated/0/Download/TG Backup/`.
- [ ] Verify `gh api repos/backuppppy/tg-backup-apk/releases/latest -q .tag_name` is still `v2.2.36` and the desktop's `releases/latest` is still 404.
- [ ] Update memories (`project_tg_backup_desktop.md`, `project_tg_backup_takeout_rules.md`) with versions, commits, links.
