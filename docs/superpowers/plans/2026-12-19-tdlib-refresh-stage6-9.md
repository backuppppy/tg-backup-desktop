# רענון מופעי TDLib — שלבים 6–9 בבנייה אחת (מצב "מעודכן", תחזוקה יומית, optimizeStorage, איפוס db.sqlite, דיווחי Sentry) — תוכנית מימוש

> **לסוכנים מבצעים:** סקיל חובה: superpowers:subagent-driven-development. הצעדים מסומנים בתיבות (`- [ ]`).

**מטרה:** שלושה דברים:
1. סוגרים את בעיית הזיכרון והדיסק בבנייה אחת: רענון גם במשימה שמחכה להודעות חדשות, תחזוקה יומית לחשבונות פנויים, ניקוי קבצי מדיה ישנים, ואיפוס מסד ההודעות כשהוא עובר 1GB.
2. כל רענון נשלח ל-Sentry.
3. המשתמש בודק אחר כך מה קרה דרך Sentry והלוג. החלטת המשתמש: בלי ניסוי מקדים על חשבון אחד.

**ארכיטקטורה:** שלושה רכיבים:
- **קוד טהור לבדיקה** (`tg/Maintenance.kt`): ההחלטה אם לאפס, פעולות הקבצים (גיבוי בשינוי שם, שחזור, ריקון `files/`, מחיקת גיבויים ישנים), וחותמת "איפוס אחרון" בקובץ.
- **`AccountManager.refreshLocked`:** מקבל שני שלבים חדשים. איפוס db בין Closed לפתיחה, ו-`optimizeStorage` אחרי Ready. בנוסף, לולאת תחזוקה כל 10 דקות לחשבונות פנויים.
- **`JobManager`:** מוסיף סיבת רענון שנייה ("מעודכן"), ומחבר את התחזוקה לבדיקת "החשבון בשימוש".

**טכנולוגיות:** Kotlin/JVM 17, kotlinx.coroutines, tdl-coroutines 15.0.0. החתימה: `optimizeStorage(size: Long, ttl: Int, count: Int, immunityDelay: Int, fileTypes: Array<FileType>, chatIds: LongArray, excludeChatIds: LongArray, returnDeletedFileStatistics: Boolean, chatLimit: Int): TdlResult<StorageStatistics>`. ל-`StorageStatistics` יש `size: Long` ו-`count: Int`. Sentry: `io.sentry.Sentry`, כבר בשימוש ב-`engine/SentryOnce.kt`.

**מסמך העיצוב:** הדוחות שאושרו בשיחה (18–19/12), `docs/future-changes.md` סעיפים 34–35, והחלטות המשתמש:
- ttl של יום ו-immunity של שעתיים.
- `files/` מתרוקן ברגע האיפוס.
- סף 1GB לחשבון.
- לכל היותר חשבון אחד כל 8 שעות.
- חשבון פנוי מתרענן אחרי 24 שעות.
- רענון במצב "מעודכן" אחרי 5,000 הודעות.
- בלי ניסוי על חשבון אחד: האיפוס פעיל לכל חשבונות המשתמש.

## אילוצים גלובליים

- **מאגרים:**
  - `/root/tg-backup-desktop` (main). ‏`tgbVersion` עולה מ-0.3.6 ל-**0.3.7**.
  - `/root/tg-backup-apk` (main). ‏`appVersionName` עולה מ-2.2.43 ל-**2.2.44**, ו-`appVersionCode` ל-**2_000_022_044**.
  - קבצי המנוע זהים בשני המאגרים. ב-`AccountClient.kt` ההבדל היחיד הוא `DeviceInfo` מול `android.os.Build`.
- **`optimizeStorage`, ערכים מילה במילה:**
  - `size = Long.MAX_VALUE`
  - `ttl = 86_400`
  - `count = Int.MAX_VALUE`
  - `immunityDelay = 7_200`
  - `fileTypes = emptyArray()`
  - `chatIds = LongArray(0)`
  - `excludeChatIds = LongArray(0)`
  - `returnDeletedFileStatistics = true`
  - `chatLimit = 0`
  - רץ רק כשהחשבון שקט (`isQuiet`), ולעולם לא באמצע שליחה או הורדה של משימה.
- **איפוס db:**
  - רק בחשבון משתמש, לא בבוט.
  - רק כש-`db/db.sqlite` גדול או שווה ל-`1_073_741_824` בתים.
  - לכל היותר אחד בכל `28_800_000` מ"ש, בכל התוכנה. החותמת נשמרת ב-`<rootDir>/tdlib/db-reset-last.txt`, מספר epoch ms.
  - רק אחרי Closed אמיתי ולפני יצירת המופע החדש.
  - `td.binlog` לא נוגעים בו לעולם.
  - הגיבוי: `db.sqlite`, `db.sqlite-wal` ו-`db.sqlite-shm` עוברים ב-rename אל `<accountDir>/db-reset-<ts>/`. אם rename אחד נכשל, מחזירים את כל מה שכבר הועבר ולא מאפסים.
  - `files/` מתרוקן, רק התוכן שלו.
  - גיבוי בן יותר מ-`86_400_000` מ"ש נמחק בלולאת התחזוקה.
  - אם המופע החדש לא הגיע ל-Ready תוך `300_000` מ"ש אחרי איפוס: סוגרים עם `closeForRefresh`. אם נסגר, מחזירים את הקבצים מהגיבוי ופותחים שוב. אם לא נסגר, מסמנים Stuck.
- **תחזוקה:**
  - הלולאה רצה כל `600_000` מ"ש. הסיבוב הראשון מתחיל `3_600_000` מ"ש אחרי ההפעלה.
  - חשבון פנוי: Ready, לא בשימוש (`isBusy` מ-JobManager כולל ייצוא פעיל), לא `gate.inProgress` ולא `gate.isStuck`.
  - רענון חשבון פנוי כש-`now - createdAt ≥ 86_400_000`. הסיבה: `"חשבון פנוי 24 שעות"`. המדיניות: `notFresh`.
  - אחרת, `optimizeStorage` לחשבון פנוי שהניקוי האחרון שלו היה לפני `86_400_000` מ"ש או יותר. הזמן נשמר בזיכרון לפי id, וכל רענון מעדכן אותו.
- **מצב "מעודכן":** כשהפאזה של המשימה מתחילה ב-`"מעודכן"`, וחשבון כלשהו במשימה עם `handled ≥ 5_000`, מסמנים רענון עם הסיבה `"מעודכן אחרי 5,000 הודעות"`. ה-backoff של 30 דק' חל, והסינון של חשבונות תקועים או בתהליך רענון חל.
- **Sentry, אירוע לכל רענון חשבון:**
  - `Sentry.captureMessage("tdlib-refresh: <result>", level)`.
  - level: INFO כשהתוצאה Done, WARNING כשהיא Stuck או Failed. Skipped לא נשלח.
  - tags: `refresh_reason`, `refresh_result`, `db_reset` (true/false/rolled_back), `account_kind` (user/bot).
  - extras: `duration_s`, `work_hours`, `handled`, `memory_before`, `memory_after_open`, `db_size_mb_before`, `optimize_deleted_files`, `optimize_deleted_mb`.
  - בנוסף, אירוע אחד לכל איפוס db: `"tdlib-db-reset: <ok|rolled_back|skipped_rename_failed>"`.
  - אסור לשלוח טלפון, טוקן או שם משתמש. מותר `account_id` הפנימי.
- **אסור:** logOut, מחיקה של `td.binlog`, מחיקת תיקיית חשבון, שני מופעים על אותה תיקייה, ונגיעה ב-`Progress`, `runMillis`, מונים, הגדרות, `autoResume` או `stopReasons`. אין שינוי ממשק, מלבד טקסטים של שלבים: `"🔄 רענון: מאפס את מסד ההודעות של X"` ו-`"🔄 רענון: מנקה אחסון (X)"`.
- **commits:** מקומיים בלבד. push רק ע"י הבקר. כל commit מסתיים ב-`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## מוקדי סקירה

1. rename שנכשל באמצע: אף קובץ לא נשאר בחוץ, ולא נשאר WAL בלי המסד. (Task 1: `failedRenameRestoresEverything`.)
2. איפוס שני בתוך 8 שעות, גם אחרי הפעלה מחדש: לא קורה, כי החותמת נשמרת בקובץ. (Task 1: `oneResetPerEightHoursSurvivesRestart`.)
3. בוט או מסד קטן מ-1GB: אין איפוס. (Task 1: `noResetForBotOrSmallDb`.)
4. `optimizeStorage` על חשבון שמשתתף במשימה רצה: לא רץ מהתחזוקה. (Task 2: `maintenanceSkipsBusyAccounts`.)
5. מצב "מעודכן" עם מעט הודעות: אין סימון. (Task 3: `caughtUpNeedsFiveThousand`.)

---

### Task 1: ‏`tg/Maintenance.kt` — החלטות ופעולות קבצים (טהור)

**קבצים:** צור `engine/.../tg/Maintenance.kt`. בדיקה: `engine/src/test/kotlin/org/tgbackup/app/tg/MaintenanceTest.kt`.

**ממשקים, מייצר:**
- `object DbReset`:
  - `const val THRESHOLD_BYTES = 1_073_741_824L`
  - `const val MIN_GAP_MS = 28_800_000L`
  - `const val BACKUP_KEEP_MS = 86_400_000L`
  - `fun shouldReset(isBot: Boolean, dbBytes: Long, lastResetAt: Long, now: Long): Boolean`
  - `fun readLast(rootDir: File): Long` — מחזיר 0 כשאין קובץ או כשהקובץ פגום.
  - `fun writeLast(rootDir: File, at: Long)`
  - `fun backup(accountDir: File, now: Long): File?` — מחזיר את תיקיית הגיבוי, או null כשמשהו נכשל. במקרה כזה הכול מוחזר.
  - `fun restore(accountDir: File, backupDir: File): Boolean`
  - `fun emptyFiles(accountDir: File)`
  - `fun purgeOldBackups(accountDir: File, now: Long): Int`
- `object StorageClean { const val TTL_S = 86_400; const val IMMUNITY_S = 7_200; const val GAP_MS = 86_400_000L }`
- `object IdleRefresh { const val AGE_MS = 86_400_000L; const val TICK_MS = 600_000L; const val FIRST_MS = 3_600_000L }`

- [ ] **צעד 1: בדיקות** (על תיקיות זמניות):
  - `noResetForBotOrSmallDb`
  - `resetAtThreshold` (בדיוק בגבול)
  - `oneResetPerEightHoursSurvivesRestart` (‏`writeLast` ואחריו `readLast` מחזירים את אותו ערך, ו-`shouldReset` false עד `MIN_GAP_MS`)
  - `backupMovesOnlyTheSqliteFiles` (‏`td.binlog` נשאר במקום, השלושה עוברים)
  - `failedRenameRestoresEverything` (מדמים כשל, למשל `-wal` בתיקייה בלי הרשאה, או פונקציית rename מוזרקת → הכול חוזר, והתוצאה null)
  - `restorePutsFilesBack`
  - `emptyFilesKeepsTheFolder`
  - `purgeDeletesOnlyOldBackups`
  - `readLastToleratesGarbage`
- [ ] **צעד 2:** ‏FAIL. **צעד 3:** מימוש. כדי לבדוק כשל, `backup` מקבל פרמטר פנימי `rename: (File, File) -> Boolean = { a, b -> a.renameTo(b) }`. **צעד 4:** ‏`./gradlew :engine:test` עובר.
- [ ] **צעד 5: commit** — `engine: db reset and storage maintenance helpers (refresh stage 9)`.

### Task 2: ‏`AccountManager` — איפוס, ניקוי, Sentry ולולאת תחזוקה

**קבצים:** שנה `engine/.../tg/AccountClient.kt` (פונקציה אחת) ו-`engine/.../tg/AccountManager.kt`. צור `engine/.../tg/RefreshReport.kt`. בדיקות: `AccountManagerRefreshTest.kt`, ו-`RefreshReportTest.kt` חדש.

**ממשקים, מייצר:**
- `suspend fun AccountClient.optimizeStorage(): Result<StorageStatistics>` עם הערכים מהאילוצים.
- `object RefreshReport { fun fields(...): Pair<Map<String,String>, Map<String,String>>; fun send(result: RefreshResult, reason: String, ...) }`:
  - `fields` טהור: מחזיר tags ו-extras לבדיקה.
  - `send` עוטף `Sentry.captureMessage` ב-`runCatching`.
- `AccountManager`:
  - ב-`refreshLocked`, אחרי Closed: אם `shuttingDown`, עוצרים כמו היום. אחרת, אם `DbReset.shouldReset(...)`: `onStep("🔄 רענון: מאפס את מסד ההודעות של ${tag}")`, ‏`backup`, ‏`emptyFiles`, ‏`writeLast(now)`, ושורת לוג `"[tag] 🔄 מסד ההודעות אופס (X MB) — גיבוי ב-<dir>, יימחק אחרי 24 שעות"`. ‏`writeLast` נכתב רק כשהגיבוי הצליח.
  - אחרי Ready, אם המופע שקט: `onStep("🔄 רענון: מנקה אחסון (${tag})")`, ‏`optimizeStorage()`. לוג: `"[tag] 🧹 ניקוי אחסון — נמחקו N קבצים (X MB)"`. מעדכנים את `lastOptimizeAt[id]`.
  - כשהאיפוס התבצע ולא הגיע Ready תוך 5 דק': סגירה ושחזור לפי האילוצים, ופתיחה מחדש. ‏`db_reset=rolled_back`.
  - בסוף כל רענון חשבון שהתוצאה שלו אינה Skipped: `RefreshReport.send(...)`.
  - `fun startMaintenance(scope: CoroutineScope, isBusy: (String) -> Boolean, now: () -> Long = System::currentTimeMillis)`, לולאה לפי האילוצים:
    - רענון פנוי: `beginRefresh` ואז `runRefresh(listOf(id), "חשבון פנוי 24 שעות", isBusy, RefreshPolicy::notFresh)`.
    - ניקוי פנוי: תחת ה-mutex, ‏`isQuiet`, ו-`!isBusy(id)` נבדק שוב.
    - `purgeOldBackups` לכל תיקיית חשבון.
    - כל שגיאה נרשמת בלוג, ולעולם לא מפילה את הלולאה.
  - `internal suspend fun maintenanceTick(isBusy: (String) -> Boolean, now: Long)` — סיבוב אחד, לבדיקות.
- [ ] **צעד 1: בדיקות:**
  - `reportFieldsHaveNoPhoneOrToken` (‏`fields` לא מכיל טלפון או טוקן, ומכיל את ה-tags מהאילוצים)
  - `skippedIsNotReported`
  - `maintenanceSkipsBusyAccounts` (‏`maintenanceTick` עם id לא קיים או עם `isBusy={true}` לא קורא ל-`beginRefresh`. בדיקה דרך מונה מוזרק או `gate`.)
  - `maintenanceSurvivesAnError` (‏`isBusy` שזורק → הסיבוב מסתיים בלי חריגה)
- [ ] **צעד 2:** ‏FAIL. **צעד 3:** מימוש. **צעד 4:** ‏`./gradlew :engine:test` עובר.
- [ ] **צעד 5: commit** — `engine: refresh resets a big message db, cleans storage, reports to Sentry; daily maintenance for idle accounts (stages 7-9)`.

### Task 3: ‏`JobManager` — רענון במצב "מעודכן" וחיבור התחזוקה

**קבצים:** שנה `engine/.../tg/Refresh.kt`, `engine/.../engine/JobManager.kt`, `desktop/.../DesktopApp.kt`. בדיקות: `RefreshTest.kt`, `JobManagerTest.kt`.

**ממשקים, מייצר:**
- `RefreshPolicy.CAUGHT_UP_HANDLED = 5_000L` ו-`fun RefreshPolicy.caughtUpDue(usages: List<AccountUsage>, now: Long, lastAttemptAt: Long): Boolean`. אותו backoff, ו-`handled ≥ CAUGHT_UP_HANDLED`.
- `periodicTick`: אם `periodicDue` לא מתקיים, והפאזה הנוכחית של המשימה (`_statuses.value[jobId]?.phase`, בלי הסיומת) מתחילה ב-`"מעודכן"`, ו-`caughtUpDue` מתקיים → מסמנים עם הסיבה `"מעודכן אחרי 5,000 הודעות"`. הסיבה נשמרת לפי משימה, ו-`refreshAtSafePoint` משתמש בה ב-`runRefresh` ובלוג במקום הקבוע `"12 שעות עבודה"`.
- `fun JobManager.accountInUse(id: String): Boolean` ציבורי. עוטף את `isAccountBusy` ומוסיף בדיקה ש-`exports().running.value?.accountId == id`.
- `DesktopApp`: אחרי יצירת `jobs`, קורא `accounts.startMaintenance(scope) { jobs.accountInUse(it) }`.
- [ ] **צעד 1: בדיקות:**
  - `caughtUpNeedsFiveThousand` (4,999 → false, ‏5,000 → true, ו-backoff)
  - `caughtUpFlagsWithItsReason` (דרך `periodicTick` עם usage ידני ופאזה "מעודכן — ממתין להודעות חדשות" → `refreshWanted` מכיל את המשימה, והסיבה נשמרה)
  - `periodicReasonStillTwelveHours`
- [ ] **צעד 2:** ‏FAIL. **צעד 3:** מימוש. **צעד 4:** ‏`./gradlew :engine:test :desktop:test` עובר.
- [ ] **צעד 5: commit** — `engine: refresh a caught-up job after 5,000 messages; desktop starts the daily maintenance (stage 6)`.

### Task 4: ‏Android, גרסאות ותיעוד

- העתק את קבצי המנוע ששונו (`tg/Maintenance.kt`, `tg/RefreshReport.kt`, `tg/Refresh.kt`, `tg/AccountManager.kt`, `engine/JobManager.kt`) ואת הבדיקות. לפני ההעתקה ודא זהות לגרסת המחשב בתחילת הסבב. ב-`AccountClient.kt` החל את ה-diff ושמור על `Build`.
- `App.kt`: ‏`accounts.startMaintenance(appScope) { jobs.accountInUse(it) }`, באותו מקום שבו נוצרים `jobs` ו-`accounts`. ה-scope הוא זה שמשמש את שאר הלולאות ב-`App`.
- גרסאות: 0.3.7, ‏2.2.44, ‏2_000_022_044.
- `docs/future-changes.md`:
  - סעיף `## 36. רענון במצב "מעודכן", תחזוקה יומית, ניקוי אחסון ואיפוס מסד ההודעות (שניהם) — ✅ בוצע (תוכנה 0.3.7, אפליקציה 2.2.44)`. בעברית פשוטה: מה נבנה, הספים, ושאין ניסוי מקדים לפי החלטת המשתמש (בודקים ב-Sentry ובלוג). כולל איך משחזרים ידנית מגיבוי תוך 24 שעות.
  - עדכן את סעיפים 34–35, כך שכל השלבים יסומנו כבוצעו.
- [ ] בדיקות: מחשב `:engine:test :desktop:test`. ‏Android `/root/tg-backup-desktop/gradlew -p /root/tg-backup-apk :app:testDebugUnitTest :app:assembleDebug`. ‏diff של קבצי המנוע.
- [ ] commits: מחשב `desktop 0.3.7: refresh in caught-up jobs, daily maintenance, storage cleanup, message-db reset, Sentry reports (stages 6-9), future change 36`. ‏Android `v2.2.44: refresh stages 6-9 (as desktop 0.3.7)`. **בלי push.**
