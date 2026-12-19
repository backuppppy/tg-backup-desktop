# רענון מופעי TDLib — שלבים 3–4 (זיכרון הריצה + רענון כל 12 שעות בנקודה בטוחה) — תוכנית מימוש

> **לסוכנים מבצעים:** סקיל חובה: superpowers:subagent-driven-development. הצעדים מסומנים בתיבות (`- [ ]`).

**מטרה:** משימה שרצה ברציפות תרענן את מופעי TDLib של החשבונות שלה פעם ב-12 שעות עבודה: עצירה פנימית אחת בנקודה בטוחה, רענון של כל החשבונות יחד, והמשך אוטומטי מאותו מקום. מגבלות השליחה, ה-FloodWait והחשבונות ה"חמים" לא מתאפסים בזמן הרענון.

**ארכיטקטורה:** `runJob` כבר בונה מריץ חדש בכל סבב של הלולאה, עם לקוחות שנשלפים מחדש והתקדמות שנקראת מהדיסק. המריץ בודק דגל `refreshWanted` רק בראש הלולאות שלו (שם כל העבודה האסינכרונית הסתיימה וההתקדמות שמורה). כשהדגל דולק וכל החשבונות שקטים, הוא זורק `RefreshPoint`. `runJob` תופס, מרענן דרך `AccountManager.runRefresh` הקיים, ובונה מריץ חדש. מצב המגבלות שהיה בתוך המריץ עובר למחזיק `RunMemory`, שנוצר פעם אחת לכל `runJob`.

**טכנולוגיות:** Kotlin/JVM 17, kotlinx.coroutines, tdl-coroutines 15.0.0, kotlin.test.

**מסמך העיצוב:** הדוחות שאושרו בשיחה עם המשתמש (18–19/12/2026), ו-`docs/future-changes.md` סעיף 34. שלבים 1–2 כבר ב-main (0.3.5 / 2.2.42).

## אילוצים גלובליים

- המאגרים: `/root/tg-backup-desktop` (main; `tgbVersion` 0.3.5 → **0.3.6**) ו-`/root/tg-backup-apk` (main; `appVersionName` 2.2.42 → **2.2.43**, `appVersionCode` → **2_000_022_043**).
- קבצי המנוע זהים בשני המאגרים ומועתקים קובץ לקובץ. ב-`AccountClient.kt` ההבדל היחיד הוא `DeviceInfo` מול `android.os.Build`. נתיבים: מחשב `engine/src/main/kotlin/org/tgbackup/app/`, Android `app/src/main/java/org/tgbackup/app/`.
- **שינויים מותרים ב-`JobRunner.kt`/`TakeoutJobRunner.kt`:** רק (א) מגבלות/FloodWait/חום/תקיעה/בדיקת בוט נקראים ונכתבים דרך `RunMemory`, ו-(ב) קריאה ל-`safePoint()` בראש ארבע הלולאות. אין שינוי בחלוקת ההודעות, בבחירת השולח, בהעתקת המדיה או בסדר.
- **ספים (מאושרים):**
  - רענון תקופתי: חשבון כלשהו במשימה עם `workMs ≥ 43_200_000` (12 שעות) **וגם** `handled ≥ 1_000`.
  - בזמן הרענון מרעננים את כל חשבונות המשימה שנוצרו לפני `600_000` מ"ש לפחות.
  - אחרי ניסיון רענון תקופתי, אותה משימה לא מסומנת שוב במשך `1_800_000` מ"ש.
  - המתנה לסיום הורדות ה-prefetch שנזרקו: עד `120_000` מ"ש. אחרת לא בטוח, וממשיכים כרגיל עד הנקודה הבאה.
- זמן הרענון נספר בשעון המשימה (אושר). אסור לגעת ב-`Progress`, ב-`runMillis`, ב-`copiedTotal`, בהגדרות המשימה, ב-`autoResume` או ב-`stopReasons`. אסור לקרוא ל-`start()`. המונים `copied`/`failed` בכרטיס לא מתאפסים.
- אסור logOut, אסור למחוק, ואסור שני מופעים על אותה תיקייה (נשען על `runRefresh` הקיים).
- טקסטים (מילה במילה):
  - סיבה: `"12 שעות עבודה"`.
  - סיומת לפאזה כל עוד הדגל דולק: `" · 🔄 רענון ממתין לנקודה בטוחה"`.
  - שלבי הכרטיס בזמן הרענון: `"🔄 רענון: סוגר את X (k/n)"`, `"🔄 רענון: ממתין לסגירת X"`, `"🔄 רענון: פותח מחדש את X"`, `"🔄 רענון: ממתין לחיבור X"`, `"🔄 רענון: ממשיך…"`.
  - לוג: `"[label] 🔄 רענון נדרש — סיבה: 12 שעות עבודה | חשבונות: a, b"`, `"[label] 🔄 נקודה בטוחה — עוצר זמנית התחלת פעולות חדשות"`, `"[label] 🔄 רענון הושלם ב-X שנ' — ממשיך מהודעה N"`, `"[label] 🔄 חזרה לפעילות — הועתקה הודעה ראשונה אחרי X שנ'"`.
- git: commits מקומיים בלבד, push רק ע"י הבקר בסוף. כל commit מסתיים ב-`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## מוקדי סקירה

1. **חשבון עם שליחה פתוחה בנקודה הבטוחה** — לא יוצאים. ממשיכים כרגיל וממתינים לנקודה הבאה. (Task 3: `notSafeWhileAnAccountIsBusy`.)
2. **הרענון לא מצליח לרענן חשבון (לא שקט / לא Ready)** — אין לולאה של יציאות חוזרות. השהיה של 30 דקות לפני סימון נוסף. (Task 4: `periodicFlagWaitsAfterAnAttempt`.)
3. **סדר החשבונות משתנה בין מריצים** (בוט שנפל ב-`dropBotsThatCannotSee`) — המצב נשמר לפי `account.id`, לא לפי מיקום ברשימה. (Task 1: `rotationStateFollowsAccountIdNotIndex`.)
4. **עצירה או השהיה בזמן רענון תקופתי** — הריצה מתבטלת כרגיל, בלי להמשיך. השהיה נשמרת דרך `pauseFlags` והמריץ החדש מחכה. (Task 4: `stopDuringPeriodicRefreshDoesNotResume`.)
5. **הודעת "חזרה לפעילות" נכתבת פעם אחת בלבד** אחרי כל רענון. (Task 4: `resumeLineOncePerRefresh`.)

---

### Task 1: ‏`RunMemory` — מגבלות ו-FloodWait שורדים החלפת מריץ (שלב 3)

**קבצים:**
- צור: `engine/src/main/kotlin/org/tgbackup/app/engine/RunMemory.kt`
- שנה: `engine/.../engine/SenderRotation.kt` (שתי פונקציות בלבד)
- שנה: `engine/.../engine/JobRunner.kt`, `engine/.../engine/TakeoutJobRunner.kt`, `engine/.../engine/JobManager.kt` (`runJob` בלבד)
- בדיקות: `engine/src/test/kotlin/org/tgbackup/app/engine/RunMemoryTest.kt`, הרחבת `SenderRotationTest.kt`

**ממשקים:**
- מייצר:
  - ב-`SenderRotation`:
    - `@Synchronized fun stateOf(index: Int): Pair<Long, Long>` — מחזיר `busyUntil` ו-`hotUntil`.
    - `@Synchronized fun restore(index: Int, busyUntil: Long, hotUntil: Long)` — מציב את הערכים (המקסימום בין הקיים לחדש).
  - `class RunMemory` עם:
    - `fun limiter(accountId: String, perMinute: Int): RateLimiter` — `getOrPut("$accountId|$perMinute")`.
    - `fun saveRotation(r: SenderRotation, ids: List<String>)` ו-`fun loadRotation(r: SenderRotation, ids: List<String>)` — לפי id. רק ערכים עתידיים נשמרים ונטענים.
    - `val stuckUntil: ConcurrentHashMap<String, Long>` (FAST, לפי id).
    - `@Volatile var lastBotProbeAt: Long = 0`.
  - `JobRunner(..., memory: RunMemory = RunMemory())` ו-`TakeoutJobRunner(..., memory: RunMemory = RunMemory())` — פרמטר אחרון, עם ברירת מחדל.

- [ ] **צעד 1: בדיקות שנכשלות**
  - `SenderRotationTest.restoreKeepsBusyAndHot` — `restore(0, now+5000, now+60000)` → `pick()` מחזיר `Wait`, ו-`isHot(0)` אמת.
  - `RunMemoryTest.sameLimiterForSameAccountAndLimit` — `limiter("a",25) === limiter("a",25)`, ו-`limiter("a",30)` הוא אובייקט אחר.
  - `RunMemoryTest.rotationStateFollowsAccountIdNotIndex` — `r1` עם ids `[a,b]`, ‏`r1.busy(1, now+10_000)`, ‏`saveRotation(r1,[a,b])`. ‏`r2` עם ids `[b,a]`, ‏`loadRotation(r2,[b,a])` → `r2.stateOf(0).first ≥ now+10_000`, ו-`r2.stateOf(1).first == 0`.
  - `RunMemoryTest.pastValuesAreNotCarried` — busy בעבר לא נטען.
- [ ] **צעד 2:** `./gradlew :engine:test --tests '*RunMemoryTest*' --tests '*SenderRotationTest*'` → FAIL.
- [ ] **צעד 3: מימוש** `RunMemory` והפונקציות ב-`SenderRotation`.
- [ ] **צעד 4: חיבור:**
  - `JobRunner`:
    - `limiters` נבנה מ-`memory.limiter(id, senderLimit(...))`.
    - אחרי `accounts = stay.map {...}` ב-`run()`: `memory.loadRotation(fastHot, ids)`, ואת `stuckUntil` (מפתח int) ממלאים מ-`memory.stuckUntil` לפי id.
    - ב-`runOrdered`, אחרי יצירת `rotation`: `memory.loadRotation(rotation, ids)`, וב-`finally` של `runOrdered`: `memory.saveRotation(rotation, ids)`.
    - ב-`finally` של `run()`: `memory.saveRotation(fastHot, ids)`, וכל `stuckUntil` עתידי נכתב ל-`memory.stuckUntil` לפי id.
    - `lastBotProbeAt` הופך לקריאה/כתיבה של `memory.lastBotProbeAt`.
  - `TakeoutJobRunner`: `limiters` מ-`memory.limiter(...)`.
  - `JobManager.runJob`: `val memory = RunMemory()` לפני ה-`try` החיצוני, ומועבר לשני המריצים.
- [ ] **צעד 5:** `./gradlew :engine:test` → PASS (כולל הבדיקות הקיימות של `JobRunner`/`LiveRotation`, בלי שינוי).
- [ ] **צעד 6: commit** — `engine: RunMemory keeps send limits, FloodWaits and hot accounts across runner restarts (refresh stage 3)`.

### Task 2: מדיניות תקופתית ופרמטרים ל-`runRefresh`

**קבצים:** שנה `engine/.../tg/Refresh.kt`, `engine/.../tg/AccountManager.kt`; בדיקות `RefreshTest.kt`, `AccountManagerRefreshTest.kt`.

**ממשקים:**
- צורך: `AccountUsage`, `RefreshPolicy`, `AccountManager.runRefresh(ids, reason, isBusy)` הקיימים.
- מייצר:
  - `RefreshPolicy.PERIODIC_WORK_MS = 43_200_000L`, `PERIODIC_HANDLED = 1_000L`, `PERIODIC_BACKOFF_MS = 1_800_000L`.
  - `fun RefreshPolicy.periodicDue(usages: List<AccountUsage>, now: Long, lastAttemptAt: Long): Boolean` — אמת כש-`now - lastAttemptAt ≥ PERIODIC_BACKOFF_MS` (או `lastAttemptAt == 0`) וגם יש usage עם `workMs ≥ PERIODIC_WORK_MS && handled ≥ PERIODIC_HANDLED`.
  - `fun RefreshPolicy.notFresh(u: AccountUsage, now: Long): Boolean = now - u.createdAt >= MIN_AGE_MS`.
  - `runRefresh(ids, reason, isBusy = { false }, wants: (AccountUsage, Long) -> Boolean = RefreshPolicy::wantsAfterStop, onStep: (String) -> Unit = {}): Map<String, RefreshResult>`. ההחזרה החדשה היא התוצאה לכל id. `wants` מחליף את הקריאה הישירה ל-`wantsAfterStop`. `onStep` נקרא עם שלבי הכרטיס (בדיוק כמו באילוצים): `"🔄 רענון: סוגר את ${tag} (k/n)"` לפני הסגירה, `"🔄 רענון: ממתין לסגירת ${tag}"` כשעוברות 30 שנ' בלי סגירה, `"🔄 רענון: פותח מחדש את ${tag}"`, `"🔄 רענון: ממתין לחיבור ${tag}"`. הקוראים הקיימים (`JobManager` אחרי עצירה) לא משתנים, חוץ מהתעלמות מההחזרה.
  - `fun AccountManager.memorySample(): String = memory()`.

- [ ] **צעד 1: בדיקות שנכשלות:**
  - `periodicDueNeedsBothWorkAndMessages` — 12 שעות ו-999 הודעות → false; 11:59 שעות ו-5,000 הודעות → false; 12 שעות ו-1,000 הודעות → true.
  - `periodicDueWaitsBackoff` — `lastAttemptAt = now - 1_799_999` → false.
  - `notFreshAfterTenMinutes` — בגבול: 599_999 → false, 600_000 → true.
  - `runRefreshReturnsResultPerId` — `runRefresh(listOf("zz"), "x")` (אחרי `beginRefresh`) מחזיר `mapOf("zz" to Skipped)`.
- [ ] **צעד 2:** FAIL. **צעד 3:** מימוש. **צעד 4:** `./gradlew :engine:test` → PASS.
- [ ] **צעד 5: commit** — `engine: periodic refresh policy; runRefresh takes a policy and reports steps`.

### Task 3: נקודות בטוחות במריצים (שלב 4א)

**קבצים:**
- צור: `engine/.../engine/SafePoint.kt`
- שנה: `JobRunner.kt`, `TakeoutJobRunner.kt`
- בדיקה: `engine/src/test/kotlin/org/tgbackup/app/engine/SafePointTest.kt`

**ממשקים:**
- מייצר:
  - `class RefreshPoint : RuntimeException("refresh point")`.
  - `internal fun exitForRefresh(wanted: Boolean, allQuiet: Boolean, cleanupIdle: Boolean): Boolean = wanted && allQuiet && cleanupIdle`.
  - פרמטר חדש לשני המריצים (אחרי `memory`): `refreshWanted: () -> Boolean = { false }`.
  - ב-`JobRunner`: `private suspend fun safePoint()`:
    1. אם `!refreshWanted()` → return.
    2. ממתין עד `120_000` לכל הילדים של `cleanup` (`cleanup.coroutineContext[Job]!!.children`).
    3. אם `exitForRefresh(true, accounts.all { it.isQuiet() }, idle)` → `log.info("[$tag] 🔄 נקודה בטוחה — עוצר זמנית התחלת פעולות חדשות")` ו-`throw RefreshPoint()`.
  - ב-`TakeoutJobRunner`: אותו דבר, בלי `cleanup`. החשבונות הם `regular + bots`.
- [ ] **צעד 1: בדיקות:** `exitsOnlyWhenWantedQuietAndIdle` (כל שמונה הצירופים), `notSafeWhileAnAccountIsBusy` (`exitForRefresh(true,false,true) == false`).
- [ ] **צעד 2:** FAIL. **צעד 3:** מימוש.
- [ ] **צעד 4: קריאות ל-`safePoint()`** — אחרי `awaitNotPaused()` בראש ה-`while (true)` של: `JobRunner.runOrdered`, `JobRunner.runFast`, `TakeoutJobRunner.loop`, `TakeoutJobRunner.runFast`. בשום מקום אחר. בכל ארבעת המקומות האלה אין async פתוח, וההתקדמות כבר נשמרה. ודא זאת ותעד בהערה קצרה אחת ליד כל קריאה.
- [ ] **צעד 5:** `./gradlew :engine:test` → PASS.
- [ ] **צעד 6: commit** — `engine: runners leave at a safe point when a refresh is wanted (refresh stage 4)`.

### Task 4: ‏`JobManager` — סימון כל 12 שעות, רענון ב-`runJob` והמשך

**קבצים:** שנה `engine/.../engine/JobManager.kt`; בדיקות `JobManagerTest.kt`.

**ממשקים:**
- צורך:
  - `RunMemory`, `RefreshPoint`, ו-`refreshWanted` בבנאי המריצים.
  - `RefreshPolicy.periodicDue`, `RefreshPolicy.notFresh`.
  - `accounts.beginRefresh`, `accounts.runRefresh(ids, reason, isBusy, wants, onStep)`, `accounts.memorySample()`.
- מייצר:
  - `private val refreshWanted = ConcurrentHashMap.newKeySet<String>()`, `private val periodicAttemptAt = ConcurrentHashMap<String, Long>()`, `private val resumeSince = ConcurrentHashMap<String, Long>()`.
  - `internal suspend fun refreshAtSafePoint(jobId: String, label: String, accountIds: List<String>)` — כדי שבדיקה תוכל לקרוא לה ישירות.

- [ ] **צעד 1: בדיקות שנכשלות:**
  - `periodicFlagWaitsAfterAnAttempt` — בודק `RefreshPolicy.periodicDue` עם `lastAttemptAt` מ-`periodicAttemptAt` (אפשר דרך גישת `internal`).
  - `refreshAtSafePointRefreshesAllJobAccountsOnce` — `refreshAccounts`/`beginAccounts` מוחלפים (כמו בבדיקות הקיימות), ו-`refreshWanted` מכיל את `j1`. `refreshAtSafePoint("j1","j1",["a","b"])` → קריאה אחת עם `(["a","b"], "12 שעות עבודה")`. אחר כך `refreshWanted` כבר לא מכיל את `j1`, `periodicAttemptAt["j1"]` הוצב, ו-`status.phase == "🔄 רענון: ממשיך…"`.
  - `phaseSuffixWhileWanted` — `refreshWanted.add("j1")`, ‏`reporter("j1").phase("קורא הודעות 1–50")` → `"קורא הודעות 1–50 · 🔄 רענון ממתין לנקודה בטוחה"`. בלי דגל, הטקסט לא משתנה.
  - `resumeLineOncePerRefresh` — אחרי `refreshAtSafePoint`, שתי קריאות ל-`reporter.copied()` מייצרות שורת לוג אחת שמכילה `"🔄 חזרה לפעילות"`.
  - `stopDuringPeriodicRefreshDoesNotResume` — `refreshAccounts` חוסם עד שחרור. מפעילים את `refreshAtSafePoint` בתוך ריצה, ו-`stop` → אחרי השחרור המשימה לא רצה (`isRunning == false`) ו-`autoResume` לא מכיל אותה.
- [ ] **צעד 2:** FAIL.
- [ ] **צעד 3: מימוש:**
  - **סימון:** ב-`flushRunTime`, אחרי `addWork`, אם `goOn` והמשימה לא ב-`refreshWanted`: `usages = accountIds.mapNotNull { accounts[it]?.usage }`. אם `RefreshPolicy.periodicDue(usages, now, periodicAttemptAt[jobId] ?: 0)` → `refreshWanted.add(jobId)` ו-`log.info("[$label] 🔄 רענון נדרש — סיבה: 12 שעות עבודה | חשבונות: ...")`. השם לפי `job.name.ifBlank { id }`, והחשבונות לפי `tag`.
  - **מריצים:** `refreshWanted = { jobId in refreshWanted }`, ו-`memory` (מ-Task 1).
  - **ב-`runJob`:** `catch (e: RefreshPoint)` לפני `catch (e: Throwable)` → `refreshAtSafePoint(jobId, label, current.accountIds)`, והלולאה ממשיכה (בלי `delay`).
  - **`refreshAtSafePoint`:**
    1. `t0 = wallClock()`, ‏`before = accounts.memorySample()`.
    2. `synchronized(clockLock) { beginAccounts(accountIds) }`.
    3. `refreshAccounts`, כשברירת המחדל שלו לתקופתי היא `accounts.runRefresh(begun, "12 שעות עבודה", isBusy = { false }, wants = RefreshPolicy::notFresh, onStep = { setStatus(jobId) { s -> s.copy(phase = it) } })`. מכניסים פרמטר נוסף ל-`refreshAccounts` או `internal var` נפרד (`refreshPeriodic`) — לפי מה שנשאר הכי פשוט לבדיקות.
    4. `periodicAttemptAt[jobId] = wallClock()`, ‏`refreshWanted.remove(jobId)`, ו-`setStatus` לפאזה `"🔄 רענון: ממשיך…"`.
    5. לוג `"[label] 🔄 רענון הושלם ב-X שנ' — ממשיך מהודעה N"` (N = `store.progress(jobId).lastId`), ולוג זיכרון לפני/אחרי (האחרי נדגם 60 שנ' אחר כך ב-`scope.launch`).
    6. `resumeSince[jobId] = wallClock()`.
    - `isBusy = { false }`: המשימה עצמה מחזיקה את החשבונות, ו-`start()` של משימה אחרת נדחה עליהם ("כבר עובד במשימה אחרת").
  - **`reporter.phase`:** מוסיף את הסיומת כש-`jobId in refreshWanted`.
  - **`reporter.copied`:** אם `resumeSince.remove(jobId)` מחזיר ערך → שורת "חזרה לפעילות" עם השניות.
  - **ניקוי:** `stop`/`forget`/`finishRun` מסירים את המשימה מ-`refreshWanted` ומ-`resumeSince`. `periodicAttemptAt` נשאר (בזיכרון בלבד).
- [ ] **צעד 4:** `./gradlew :engine:test` → PASS.
- [ ] **צעד 5: commit** — `engine: refresh a running job's accounts every 12 work hours at a safe point, then go on (refresh stage 4)`.

### Task 5: העתקה ל-Android, גרסאות ותיעוד

- העתק קובץ לקובץ: `engine/RunMemory.kt`, `engine/SafePoint.kt`, `engine/SenderRotation.kt`, `engine/JobRunner.kt`, `engine/TakeoutJobRunner.kt`, `engine/JobManager.kt`, `tg/Refresh.kt`, `tg/AccountManager.kt`. לפני ההעתקה ודא שכל אחד מהם ב-Android זהה למחשב ב-HEAD של תחילת הסבב. אם יש הבדל — החל diff ודווח. העתק את הבדיקות `RunMemoryTest`, `SafePointTest`, `RefreshTest`, `AccountManagerRefreshTest`, ואת ההרחבה של `SenderRotationTest` (קיים ב-Android).
- גרסאות: `gradle.properties` `tgbVersion=0.3.6`; ‏Android `2.2.43` / `2_000_022_043`.
- `docs/future-changes.md`: סעיף `## 35. רענון חשבונות כל 12 שעות במשימה שרצה (שניהם) — ✅ בוצע (תוכנה 0.3.6, אפליקציה 2.2.43)` — מה נבנה, הספים, ומה נשאר (שלבים 6–9: רענון במצב "מעודכן", תחזוקה יומית ו-optimizeStorage, מחיקת db.sqlite). עדכן בסעיף 34 את שורת "מה עוד לא נבנה", כך ששלבים 3–5 יסומנו כבוצעו בסעיף 35 (גם השלבים בכרטיס נכנסו כאן).
- [ ] בדיקות: Android `:app:testDebugUnitTest :app:assembleDebug` (עם ה-gradlew של המחשב: `/root/tg-backup-desktop/gradlew -p /root/tg-backup-apk`), ומחשב `:engine:test :desktop:test`. `diff` בין קבצי המנוע.
- [ ] commits: מחשב `desktop 0.3.6: refresh every 12 work hours at a safe point (stages 3-4), future change 35`; ‏Android `v2.2.43: refresh every 12 work hours (as desktop 0.3.6)`. **בלי push.**
