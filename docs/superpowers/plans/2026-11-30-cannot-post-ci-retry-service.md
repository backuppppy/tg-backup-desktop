# Senders that cannot post stop the run, CI retries on registry errors, service messages in export — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** future changes 23, 24, 25 in `docs/future-changes.md`, in both products; ship desktop 0.3.2 and app 2.2.38 as Pre-releases (not official).

**Spec:** `docs/future-changes.md` sections 23–25 (user decisions 2026-11-30).

## Global Constraints

- Hard rule: `JobRunner` and `TakeoutJobRunner` never touch each other. Shared pure helpers go in their own file (like `TakeoutTurns.kt`).
- `JobManager.kt`, `TakeoutJobRunner.kt`, `SenderRotation.kt`, `TakeoutTurns.kt`, `ApiWrap.kt` are byte-identical in both repos: change them in the desktop repo, copy them to the app (`cmp` must say identical). `JobRunner.kt` may differ between repos: port changes with a patch, then `cmp` or explain.
- Versions: desktop `tgbVersion=0.3.2`; app `appVersionName = "2.2.38"`, `appVersionCode = 2_000_022_038`. Pre-release only; never edit existing releases.
- UI text Hebrew; code comments English in the existing style. Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Only `main`, no push until Task 5, never force.
- Live tests: harness `engine/src/test/kotlin/org/tgbackup/app/engine/LiveRotationTest.kt` (git-excluded, never commit). 2FA only via env var `TGB_2FA`, run by the controller. Test channel "ינעל העולם" `-1001396743784`. Never use "גיבוי ינעל העולם" `-1004468012381`.

---

### Task 1: Engine — a sender that cannot post in the target stops the run (desktop repo; future change 23)

**Behaviour:** when any sender of a job — a bot **or a regular account**, in the regular path (`JobRunner`) **and** in the takeout path (`TakeoutJobRunner`, both the export-session send and the bot send) — gets a send failure that means "no right to write in the target", the run stops at once:
- log: `log.error("[<job label>] נעצרה: הבוט <name> לא יכול לכתוב ביעד")` (or `החשבון <name>`), once;
- the job card phase: `⛔ נעצרה: הבוט <name> לא יכול לכתוב ביעד` (or `החשבון <name>`), through the existing `stopReasons` in `JobManager` (the same path the bots-only rule uses);
- the job is removed from `autoResume` and does **not** restart by itself (same as the bots-only rule: `break` out of the restart loop).
- The message being sent is not counted as failed and its position is not advanced past it (a later manual start resumes from it).

**Files:**
- Create: `engine/src/main/kotlin/org/tgbackup/app/engine/CannotPost.kt` — pure:
  - `fun isNoWriteRight(error: String): Boolean` — true when the text contains (case-insensitive) any of: `CHAT_WRITE_FORBIDDEN`, `CHAT_ADMIN_REQUIRED`, `CHAT_SEND_` + `_FORBIDDEN` (any `CHAT_SEND_*_FORBIDDEN`), `USER_BANNED_IN_CHANNEL`, `CHANNEL_PUBLIC_GROUP_NA`, `Have no rights to send`, `Not enough rights`, `need administrator rights`. Check the real TDLib and MTProto texts in the code (`SendOutcome.Failed.message`, `RpcError` message in `TakeoutCopier`/`TakeoutJobRunner`) and the TDLib error strings for sending to a channel without rights; add what is missing, and keep `FLOOD_WAIT`, `SLOWMODE_WAIT`, network and caption errors out.
  - `class SenderCannotPost(val senderName: String, val isBot: Boolean) : Exception()` with `val reason: String` = `"הבוט $senderName לא יכול לכתוב ביעד"` / `"החשבון $senderName לא יכול לכתוב ביעד"`.
- Modify: `JobRunner.kt` (`SendOutcome.Failed` branch, and the caption-rest / album / any other send path that can fail on rights), `TakeoutJobRunner.kt` (`deliver`'s send-failure path before `fail(...)`, and `botDeliver` — replaces the old `HandBack` for a rights error), `JobManager.kt` (catch `SenderCannotPost` around the runner call: `log.error`, `stopReasons[jobId] = "⛔ נעצרה: ${e.reason}"`, remove from `autoResume`, `break`). Use the sender's display name the same way existing log lines do (`account.name`).
- Tests: `engine/src/test/kotlin/org/tgbackup/app/engine/CannotPostTest.kt` (true for each listed code inside realistic texts like `"400: CHAT_WRITE_FORBIDDEN"`, `"403: Have no rights to send a message"`; false for `FLOOD_WAIT_30`, `SLOWMODE_WAIT_10`, `MEDIA_CAPTION_TOO_LONG`, a network error). `JobManagerTest`: if its fakes allow a runner that throws, add a test that `SenderCannotPost` sets the phase `⛔ נעצרה: …`, drops autoResume and does not restart; if not practical, say why in the report.

- [ ] Step 1: failing tests → Step 2: run, see FAIL → Step 3: implement → Step 4: `./gradlew :engine:test --offline` PASS → Step 5: web: if the card shows phase text with special handling for `⛔`, nothing to change; check `desktop/src/main/resources/web/screens/jobs.js` renders it (no change expected).
- [ ] Step 6 (controller, live): a bot or account without post rights in a target — the controller sets it up. The implementer writes in the report the exact harness command and what to look for.
- [ ] Step 7: commit `engine: a sender that cannot write in the target stops the run with the reason on the card and in the log`.

### Task 2: CI — retry the build on registry/network errors (both repos; future change 24)

**Behaviour:** a Gradle step that fails because a dependency server answered 429/5xx or the network failed is retried up to 3 times (waits 30 s, then 90 s). A failure for any other reason (compile error, failing test) fails at once without retry. Gradle caches stay on (desktop: check `actions/setup-java` `cache: gradle` or `gradle/actions/setup-gradle`; app: `setup-gradle` already).

**Files:** `.github/workflows/build.yml` in both repos. Every step that runs Gradle and may resolve dependencies (desktop: lines with `./gradlew` / `./gradlew.bat`, incl. PowerShell steps; app: the `gradle --no-daemon ... :app:assembleRelease` step).
- Implementation: a small retry wrapper per shell — bash: loop that tees output to a log and retries only when the log matches `Received status code (429|5[0-9][0-9])|Could not GET|Could not HEAD|Connection reset|Read timed out|connect timed out|Could not resolve all .*(dependencies|artifacts)` **and** does not match `Compilation error|e: file:|There were failing tests|Test.*FAILED`; PowerShell: the same logic with `Select-String`. Keep each step's existing outputs/parsing (several PowerShell steps read `$out` for markers like `ENGINE_OK` — they must keep working on the final attempt's output).
- Verify locally what can be verified: `bash -n` on extracted bash, `actionlint` if available (else YAML parse with `python3 -c 'import yaml,sys; yaml.safe_load(open(...))'`). Real runs happen at Task 5.
- [ ] Commit in each repo: `ci: retry a build step when a dependency server is busy (429/5xx) or the network fails; real build failures fail at once`.

### Task 3: Export — service messages exactly like Telegram Desktop (desktop repo; future change 25)

**Evidence (controller, live, 2026-11-30):** in "ינעל העולם" (unprotected), the newest 3,000 messages read through the export session with `getHistory` and with the empty `messages.search` were identical: 3,000 each, 5 service messages (`PinMessage`) in both, no id only in one of them. The protected-group result is recorded in the ledger by the controller before this task is dispatched.

**Work:**
- Check that the export writer (`export-core` `org.tgbackup.export` — the HTML/JSON writers ported from tdesktop) handles `MTPDmessageService` from the search answer exactly as tdesktop does (the same as from `getHistory`): parsing in `ApiWrap`/`Data` keeps service messages, and the writers output them. Read tdesktop's `export_data.cpp`/`export_output_html.cpp` behaviour as ported (the port is in this repo; compare the service-action cases list against `MTPMessageAction` subclasses in `GenTypes*.kt` and report any action type the port drops or prints as unknown).
- Add a unit test in `export-core` that feeds a `messages.channelMessages` answer containing one `MTPDmessage` and one `MTPDmessageService` (`MTPDmessageActionPinMessage`) through the same parsing the export uses after `requestChatMessages`, and asserts the service message reaches the output model (and, if the writer is testable as in `WriterSmokeTest`, the HTML/JSON contains the service line text tdesktop writes, e.g. "pinned").
- If the protected-group probe shows service messages missing from the search, the controller records a ruling in the ledger with the fix to make; follow it.
- [ ] `./gradlew :export-core:test --offline` PASS; commit `export: service messages from the empty search reach the export like in Telegram Desktop (test)`.

### Task 4: Versions and app port (both repos)

- Desktop: `tgbVersion=0.3.2` in `gradle.properties`.
- App: copy `JobManager.kt`, `TakeoutJobRunner.kt`, `SenderRotation.kt`, `TakeoutTurns.kt`, new `CannotPost.kt` (and its test into the app's unit-test set) from desktop; `ApiWrap.kt` and any changed export-core files too; port `JobRunner.kt` changes as a patch (`cmp` result in the report). App version 2.2.38 / `2_000_022_038`.
- `gradle --no-daemon --offline :app:testDebugUnitTest` and `:app:assembleRelease -x lintVitalRelease -x lintVitalReportRelease -x lintVitalAnalyzeRelease` (local Gradle `~/.gradle/wrapper/dists/gradle-8.14.3-bin/*/gradle-8.14.3/bin/gradle`) PASS.
- [ ] Commits: desktop `desktop: version 0.3.2`; app `v2.2.38: a sender that cannot write in the target stops the run with the reason; CI retries on busy dependency servers`.

### Task 5: Ship (controller)

- Mark 23, 24, 25 `✅ בוצע (תוכנה 0.3.2, אפליקציה 2.2.38)` in `docs/future-changes.md` (last desktop commit without `[skip ci]`).
- Push both `HEAD:main` (PAT); wait for CI green; pre-releases `v0.3.2-build.<n>` and `v2.2.38-build.<n>` exist; `releases/latest` unchanged (app `v2.2.36`, desktop 404). Copy installer to `/sdcard/Download/`, APK to `/storage/emulated/0/Download/TG Backup/`. Update memory.
