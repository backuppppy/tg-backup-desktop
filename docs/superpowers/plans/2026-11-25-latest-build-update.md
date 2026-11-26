# "מתוך" מהמקור, מספר בנייה ועדכון מתוך התוכנה והאפליקציה — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build future changes 16–20 (`docs/future-changes.md`) in the desktop program (`/root/tg-backup-desktop`) and in the Android app (`/root/tg-backup-apk`).

**Architecture:** The engine (`JobManager.kt`) is identical in both repos: change and test it in the desktop repo (`engine/`), then copy the file byte for byte into the app. Each product gets its own small update checker that asks GitHub `releases/latest` (official releases only) at start and once a day, and shows a banner; the desktop downloads and runs the installer, the app downloads the APK and opens Android's installer.

**Tech Stack:** Kotlin/JVM 17, Ktor 3.6.1, kotlinx.serialization, vanilla JS screens + Playwright (`web-tests/`), Android Compose (app), GitHub Actions.

**Spec:** `docs/future-changes.md` sections 16–20, plus the user's decisions of 2026-11-25 below.

## Global Constraints

- Program version becomes **0.3.1** (`gradle.properties` `tgbVersion=0.3.1`). It stays 0.3.x until the user names a build official; only then 1.0.0. Rewrite section 19 of `docs/future-changes.md` to say this.
- App version becomes **2.2.37**, `appVersionCode = 2_000_022_037`.
- This build is **not official**: desktop CI keeps publishing a Pre-release; the app release is created by hand with `gh release create v2.2.37 --prerelease`.
- **Never edit existing releases** (v2.2.36 stays a normal Release as it is).
- All UI text in Hebrew. Code comments in English, in the projects' existing style.
- Update check: at start, then every 24 h while running; offline / GitHub error / 404 (no official release) → show nothing, log nothing to the user beyond one `log.info`/debug line, no Sentry.
- "אחר כך" hides the banner for that same version for 24 h (saved, survives restart). A newer official version shows again at once.
- Engine numbers: `latestTick = 600_000` (10 min); a refresh triggered by the position passing "מתוך" happens at most once per **60 s** per job, and only one at a time.
- Never use `--force`, never delete branches or rewrite history. Push only fast-forward. Pushing workflow files needs the PAT from memory `github_token.md`.

## Review Focus

- **Position passes latest while refreshes keep failing** (account not connected): position must still become the shown latest as a fallback, and no more than one read per 60 s is attempted.
- **Release with no matching asset / no `digest`**: banner must not offer a download that will fail; missing digest → check size only.
- **Local build (no CI run number)**: shows "בנייה מקומית" and never offers an update (cannot compare).
- **Download interrupted or sha256 mismatch**: delete the partial file, show an error line in the banner, the program/app keeps running untouched.
- **Remote (phone) viewer of the desktop**: sees the banner text but no install button (installing is a PC action).

---

### Task 1: Engine — read latest when the position passes it, and every 10 minutes (desktop repo)

**Files:**
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/JobManager.kt` (constructor ~line 71, `reporter()` ~line 305)
- Test: `engine/src/test/kotlin/org/tgbackup/app/engine/JobManagerTest.kt`

**Interfaces:**
- Produces: constructor param `latestTick: Long = 600_000`; new param `passRefreshGap: Long = 60_000` (min gap between position-triggered reads). Reuses `periodicRefresh: suspend (String) -> Long?`.

- [ ] **Step 1: Failing tests** in `JobManagerTest`:
  - `position past latest reads the source once` — set `periodicRefresh` to a counter returning 500; status latestId 100; call `reporter(id).position(150)`; await; assert counter == 1 and latestId == 500.
  - `position past latest reads at most once per gap` — `passRefreshGap = 60_000`, refresh returns null (fails); call `position(150)`, `position(160)`, `position(170)` quickly; assert counter == 1 and latestId == 170 (fallback copies the position).
  - `default latest tick is ten minutes` — assert a manager built with defaults reads every 600 000 ms (use the existing test clock pattern with `latestTick` default; or assert the constant via a test with injected virtual time).
- [ ] **Step 2:** `./gradlew :engine:test --tests '*JobManagerTest*'` → the new tests FAIL.
- [ ] **Step 3: Implement** in `position(lastId)`: keep `setStatus(lastId)`; when `lastId > latestId`: save `lastId` as latest immediately (fallback, as today), and if no position-read is in flight for this job and ≥ `passRefreshGap` since the last one, launch `scope.launch { periodicRefresh(jobId) }` (catch non-cancellation errors with the same `log.warn` line as the start read). Track per job in a `ConcurrentHashMap<String, Long>` (last attempt time from `wallClock`) + `AtomicBoolean`/set for in-flight. `saveRefreshed` already keeps the max, so a read below the position does not lower it.
- [ ] **Step 4:** Change `latestTick` default to `600_000` and its KDoc. Run the whole engine suite: `./gradlew :engine:test` → PASS.
- [ ] **Step 5:** Mark sections 16 and 17 ✅ in `docs/future-changes.md` (`— ✅ בוצע (תוכנה 0.3.1, אפליקציה 2.2.37)`). Commit: `engine: read the source's latest id when the position passes it (once a minute at most) and every 10 minutes`.

### Task 2: Desktop — version 0.3.1 and the CI run number next to it

**Files:**
- Modify: `gradle.properties` (`tgbVersion=0.3.1`), `desktop/build.gradle.kts` (`generateDesktopBuildConfig`), `.github/workflows/build.yml` (every gradle invocation that builds the shipped app gets `-PtgbBuild=${{ github.run_number }}`; at least the `windows-package` job), `desktop/src/main/kotlin/org/tgbackup/desktop/server/Dto.kt` + `Events.kt` (snapshot), `desktop/src/main/resources/web/screens/settings.js`, `docs/future-changes.md` (sections 18 ✅, 19 rewritten).
- Test: `web-tests/settings.spec.mjs`, a server test under `desktop/src/test/kotlin/org/tgbackup/desktop/server/`.

**Interfaces:**
- Produces: `DesktopBuildConfig.BUILD_NUMBER: Int` (0 = local build) from Gradle property `tgbBuild` (default 0); `SnapshotDto.build: Int = 0`.

- [ ] **Step 1: Failing tests:** web test — snapshot with `version: '0.3.1', build: 178` shows text `גרסה 0.3.1 · בנייה 178 · TDLib …`; with `build: 0` shows `גרסה 0.3.1 · בנייה מקומית · TDLib …`. Server test — `/api/state` JSON contains `"build"`.
- [ ] **Step 2:** Run `cd web-tests && npx playwright test settings --trace off` and the server test → FAIL.
- [ ] **Step 3: Implement.** Installer file name / tag stay `v<version>-build.<run>` (unchanged in `release-build`), so the number shown equals the tag's.
- [ ] **Step 4:** Tests PASS; `./gradlew :desktop:test` PASS.
- [ ] **Step 5:** Section 19 text: "הגרסה נשארת 0.3.x (עכשיו 0.3.1) עד שהמשתמש אומר שבנייה רשמית; רק אז 1.0.0." Commit.

### Task 3: Desktop — update from inside the program (official releases only)

**Files:**
- Create: `desktop/src/main/kotlin/org/tgbackup/desktop/Updates.kt` (checker + downloader), `desktop/src/main/kotlin/org/tgbackup/desktop/server/UpdateRoutes.kt`, test `desktop/src/test/kotlin/org/tgbackup/desktop/UpdatesTest.kt`, `web-tests/update.spec.mjs`
- Modify: `DesktopApp.kt` (own an `Updates`, start it), `DesktopPrefs.kt` (saved `updateSnoozed: {tag, until}`), `ApiServer.kt` `appRoutes` (register), `Dto.kt`/`Events.kt` (`SnapshotDto.update: UpdateDto? = null`), `web/app.js` + `web/app.css` (banner above the screens), `desktop/installer/TGBackup.iss` (`[Run]` second entry: `Filename: "{app}\TGBackup.exe"; Flags: nowait; Check: WizardSilent`).

**Interfaces:**
- Produces:
  - `data class OfficialRelease(val tag: String, val build: Int, val version: String, val notes: String, val assetUrl: String, val size: Long, val sha256: String?)`
  - `fun parseLatest(json: String): OfficialRelease?` — tag must match `v<ver>-build.<n>`; asset = first name matching `TGBackup-Setup-*.exe`; `digest` `"sha256:<hex>"` → hex or null; no asset → null.
  - `fun isNewer(current: Int, release: OfficialRelease): Boolean` — false when `current == 0` (local build).
  - `class Updates(prefs, log, fetch: suspend (String) -> String?, now: () -> Long, scope)` with `state: StateFlow<UpdateDto?>`, `suspend fun checkNow()`, `fun snooze()`, `suspend fun download(): Path` (progress into state), `fun start()` (check now + every 24 h).
  - `@Serializable data class UpdateDto(val version: String, val build: Int, val sizeBytes: Long, val notes: String, val phase: String /* "available" | "downloading" | "ready" | "error" */, val progress: Int = 0, val error: String? = null)` — null when nothing to offer or snoozed.
  - Routes: `POST /api/update/snooze`, `POST /api/update/install` (local viewer only; 403 for remote).
- URL: `https://api.github.com/repos/backuppppy/tg-backup-desktop/releases/latest`, header `Accept: application/vnd.github+json`, User-Agent `TGBackup`.

- [ ] **Step 1: Failing unit tests** (`UpdatesTest`): parse a sample JSON (tag `v1.0.0-build.200`, asset `TGBackup-Setup-1.0.0-build.200.exe`, digest) → fields; no matching asset → null; `isNewer(178, build 200)` true, `isNewer(200, 200)` false, `isNewer(0, 200)` false; fetch returns null (offline) → state null; snooze → state null and same tag stays hidden until +24 h, a higher build shows at once; download with wrong sha256 → phase "error", file deleted.
- [ ] **Step 2:** `./gradlew :desktop:test --tests '*UpdatesTest*'` → FAIL.
- [ ] **Step 3: Implement** `Updates.kt` (`java.net.http.HttpClient`, download to `AppDirs` temp dir, verify size + sha256).
- [ ] **Step 4: Routes + install:** `install` downloads if needed; when any job/export runs, the page asks first (`confirm` dialog: "יש משימות שרצות. הן ימשיכו אחרי ההתקנה. להתקין עכשיו?"); then the program starts `TGBackup-Setup-….exe /SILENT` (ProcessBuilder, detached) and quits through the normal quit path (`WindowLoop.quit()` / same as the tray "יציאה"). Jobs come back via the existing `jobs.restore()`.
- [ ] **Step 5: Banner** (web): `עדכון חדש ל-TG Backup: גרסה X · בנייה N (Y MB)` + buttons `עדכן עכשיו`, `מה חדש` (dialog with `notes`), `אחר כך`; downloading → `מוריד… 42%`; error → the error line + `נסה שוב`. Remote viewer: text only. Web test in `update.spec.mjs` with a mocked state for each phase.
- [ ] **Step 6:** All desktop tests + web tests PASS. Mark section 20 desktop part done (section ✅ after Task 5). Commit.

### Task 4: App — engine copy, version 2.2.37 and the run number (app repo)

**Files:**
- Copy: desktop `engine/.../engine/JobManager.kt` → app `app/src/main/java/org/tgbackup/app/engine/JobManager.kt` (must be byte-identical; check with `cmp`).
- Modify: `app/build.gradle.kts` (version 2.2.37 / code `2_000_022_037`; `buildConfigField("int", "BUILD_NUMBER", System.getenv("GITHUB_RUN_NUMBER") ?: "0")`), `app/src/main/java/org/tgbackup/app/ui/LogScreen.kt:121` and the top bar in `MainActivity.kt` (`"גרסה 2.2.37 · בנייה 95"`; 0 → `בנייה מקומית`).

- [ ] **Step 1:** Copy the file, `cmp` against the desktop one → identical.
- [ ] **Step 2:** Implement version + BUILD_NUMBER + text; a helper `fun versionLabel(name: String, build: Int): String` in `ui/JobsFormat.kt` (or a new `ui/VersionLabel.kt`).
- [ ] **Step 3:** Build: `gradle --no-daemon :app:assembleDebug` (or rely on CI if the local SDK cannot build) → success.
- [ ] **Step 4:** Commit `v2.2.37 (part): engine latest-id reads, build number`. Do not push yet.

### Task 5: App — update from inside the app (official releases only)

**Files:**
- Create: `app/src/main/java/org/tgbackup/app/update/UpdateCheck.kt` (pure: parse + compare), `app/src/main/java/org/tgbackup/app/update/AppUpdater.kt` (network, prefs, download, install intent), `app/src/main/java/org/tgbackup/app/ui/UpdateBanner.kt`, test `app/src/test/java/org/tgbackup/app/update/UpdateCheckTest.kt`
- Modify: `app/build.gradle.kts` (`testImplementation("junit:junit:4.13.2")` + `org.json:json` for JVM tests if `org.json` is used), `AndroidManifest.xml` (`REQUEST_INSTALL_PACKAGES`), `res/xml/file_paths.xml` (`<cache-path name="updates" path="updates/" />`), `MainActivity.kt` (banner above the tab content; check on start).

**Interfaces:**
- `data class AppRelease(val version: String, val notes: String, val apkUrl: String, val size: Long, val sha256: String?)`
- `fun parseAppLatest(json: String): AppRelease?` — tag `v<x.y.z>`; asset name ending `.apk`; else null.
- `fun isNewerVersion(current: String, candidate: String): Boolean` — numeric per part (`2.2.37` vs `2.2.36` false, vs `2.2.40` true, `2.10.0` > `2.9.9`).
- `AppUpdater.state: StateFlow<AppUpdateState?>` with the same phases as desktop; `checkNow()`, `snooze()` (SharedPreferences `update_snooze_tag` + `update_snooze_until`), `downloadAndInstall(activity)`.
- URL: `https://api.github.com/repos/backuppppy/tg-backup-apk/releases/latest`.

- [ ] **Step 1: Failing tests** (`UpdateCheckTest`): parse sample JSON for tag `v2.2.40` with `tgbackup-2.2.40.apk` + digest; no apk asset → null; the `isNewerVersion` cases above.
- [ ] **Step 2:** `gradle --no-daemon :app:testDebugUnitTest` → FAIL.
- [ ] **Step 3: Implement** the pure functions, then `AppUpdater` (`HttpURLConnection`, on `Dispatchers.IO`; check at app start and then every 24 h while the process lives; download into `cacheDir/updates/`, verify size + sha256, then `Intent(ACTION_VIEW)` with `FileProvider` URI, type `application/vnd.android.package-archive`, `FLAG_GRANT_READ_URI_PERMISSION`). On API 26+ when `!packageManager.canRequestPackageInstalls()` open `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` for the package with a toast "צריך לאשר התקנה מהאפליקציה, ואז ללחוץ שוב על עדכן".
- [ ] **Step 4: Banner** (Compose card, RTL): same texts as desktop (`עדכון חדש ל-TG Backup: גרסה X (Y MB)`, `עדכן עכשיו`, `מה חדש`, `אחר כך`, `מוריד… N%`, error + `נסה שוב`).
- [ ] **Step 5:** Unit tests PASS; `:app:assembleRelease` builds (CI). Commit.

### Task 6: Ship (both repos, Pre-release only)

- [ ] Mark sections 18 and 20 ✅ in the desktop `docs/future-changes.md` (`תוכנה 0.3.1, אפליקציה 2.2.37`).
- [ ] Desktop: push `main` (fast-forward); wait for CI green; note the pre-release URL `v0.3.1-build.<n>`; copy the installer to `/sdcard/Download/`.
- [ ] App: push `main`; create `gh release create v2.2.37 --prerelease --title "גרסת בדיקה 2.2.37" --notes "<Hebrew summary>"` **before** CI's attach step runs (or re-run the attach job); wait for CI green and the APK attached; copy the APK to `/sdcard/Download/TG Backup/`.
- [ ] Verify `gh api repos/backuppppy/tg-backup-apk/releases/latest -q .tag_name` is still `v2.2.36` and the desktop one is still 404.
