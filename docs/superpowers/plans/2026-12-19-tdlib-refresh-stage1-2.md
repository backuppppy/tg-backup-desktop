# רענון מופעי TDLib — שלבים 1–2 (מדידה + רענון אחרי עצירה) — תוכנית מימוש

> **לסוכנים מבצעים:** סקיל חובה: superpowers:subagent-driven-development (מומלץ) או superpowers:executing-plans. הצעדים מסומנים בתיבות (`- [ ]`).

**מטרה:** לכל חשבון יהיו מוני פעילות בזיכרון (שלב 1), וכשמשתמש עוצר או מוחק משימה, החשבונות שהתפנו ועבדו מספיק יתרעננו ברקע: סגירה מסודרת של מופע TDLib, המתנה ל-Closed אמיתי, ויצירת מופע חדש על אותה תיקייה (שלב 2).

**ארכיטקטורה:** המונים יושבים בתוך `AccountClient` (מופע חדש = מונים מאופסים, בלי שמירה בדיסק). ההחלטה "למי מגיע רענון" היא פונקציה טהורה (`RefreshPolicy`). איחוד בקשות וחסימת ניסיון חוזר אחרי תקיעה נמצאים במחלקה גנרית שניתנת לבדיקה (`RefreshGate`). `AccountManager.refresh` מחבר את הכול ללקוחות האמיתיים. `JobManager` מתזמן רענון אחרי `stop`/`forget`, ו-`runJob` ממתין שהחשבונות יסיימו רענון לפני שהוא שולף אותם.

**טכנולוגיות:** Kotlin/JVM 17, kotlinx.coroutines, tdl-coroutines 15.0.0 (TDLib 1.8.67), kotlin.test. ממשק המחשב: Ktor + HTML/JS (SSE); ממשק Android: Compose.

**מסמך העיצוב:** הדוחות שאושרו בשיחה עם המשתמש ב-18–19/12/2026 (רענון שקט, תוספת הדיסק, עדכון אחרי התשובות). ההחלטות הרלוונטיות לשלבים 1–2 מועתקות למטה.

## אילוצים גלובליים

- המאגרים: `/root/tg-backup-desktop` (ענף `main`, גרסה `tgbVersion` 0.3.4 → **0.3.5**) ו-`/root/tg-backup-apk` (`appVersionName` 2.2.41 → **2.2.42**, `appVersionCode` 2_000_022_041 → **2_000_022_042**).
- קבצי המנוע זהים בשני המאגרים ומועתקים קובץ לקובץ: `JobManager.kt`, `AccountManager.kt`, וקבצים חדשים תחת `engine/`/`tg/`. ב-`AccountClient.kt` ההבדל היחיד: `DeviceInfo` (מחשב) מול `android.os.Build` (Android) — לשמור עליו.
- נתיב המנוע במחשב: `engine/src/main/kotlin/org/tgbackup/app/`; ב-Android: `app/src/main/java/org/tgbackup/app/`. בדיקות במחשב: `engine/src/test/kotlin/org/tgbackup/app/`; ב-Android: `app/src/test/java/org/tgbackup/app/`.
- **לא לשנות:** קריאות TDLib קיימות, טעינת הודעות, חלוקת הודעות, העתקת מדיה, בחירת שולח, FAST/ORDERED, `JobRunner.kt`, `TakeoutJobRunner.kt`.
- **אסור:** `logOut`, מחיקת תיקיות/מסדים, שני מופעים על אותה תיקייה, פתיחת מופע חדש בלי `AuthorizationStateClosed` אמיתי, ניסיון חוזר אחרי רענון שנתקע (עד הפעלה מחדש של התוכנה), שמירת מצב הרענון בדיסק, נגיעה ב-`Progress`/`runMillis`/`copiedTotal`/`autoResume`/`stopReasons`.
- **ספים (מאושרים):** רענון אחרי עצירה — `workMs ≥ 3_600_000` **או** `handled ≥ 2_000`; המתנה לפני רענון `60_000` מ"ש; חשבון שנוצר לפני פחות מ-`600_000` מ"ש לא מתרענן; המתנה ל-Closed עד `600_000` מ"ש עם לוג כל `30_000`; המתנה ל-Ready עד `300_000`.
- טקסטים לממשק/לוג בעברית, בדיוק כמו שמופיעים בתוכנית. התווית בזמן רענון: `🔄 מתרענן — <שלב>`, השלבים: `סוגר`, `ממתין לסגירה`, `פותח מחדש`, `ממתין לחיבור`.
- git: רק push מוסיף (commit חדש / fast-forward), אף פעם force. כל בנייה היא Pre-release.
- הודעות commit מסתיימות ב-`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## מוקדי סקירה

1. **שליחה פתוחה בזמן רענון** — חשבון עם `pendingSends` לא ריק או שליחה נטושה (`SEND_TIMEOUT`) לא נסגר; מדלגים עליו עם שורת לוג. (בדיקה: Task 1, `isQuietFalseWhileAbandonedSendIsUnanswered`; Task 3 — דילוג בפועל נבדק חי.)
2. **משימה שמתחילה בזמן ההמתנה של 60 שניות או בזמן הרענון** — חשבון שמשימה רצה משתמשת בו לא מתרענן; משימה שהתחילה אחרי שהרענון כבר התחיל ממתינה לו ומקבלת את הלקוח החדש. (Task 4: `startDuringDelayCancelsRefreshOfThatAccount`, `runWaitsForRefreshBeforeTakingClients`.)
3. **עצירה ואחריה מחיקה** — רענון אחד בלבד. (Task 4: `stopThenForgetSchedulesOneRefresh`.)
4. **סגירה שלא מגיעה** — לא נפתח מופע חדש, החשבון מסומן "נתקע" ולא מנסים שוב. (Task 2: `stuckKeyIsNeverRetried`.)
5. **בקשות חופפות לאותו חשבון** — מתאחדות לרענון אחד. (Task 2: `concurrentRequestsForOneKeyRunOnce`.)

---

### Task 1: מוני פעילות לכל מופע (שלב 1)

**קבצים:**
- צור: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountUsage.kt`
- שנה: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountClient.kt`
- שנה: `engine/src/main/kotlin/org/tgbackup/app/engine/JobManager.kt` (`flushRunTime`)
- שנה: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountManager.kt` (`usageLine`)
- בדיקה: `engine/src/test/kotlin/org/tgbackup/app/tg/AccountUsageTest.kt`

**ממשקים:**
- מייצר:
  - `class AccountUsage(val createdAt: Long)` עם `fun addWork(ms: Long)`, `fun addHandled(n: Int)`, `val workMs: Long`, `val handled: Long` (שדות `AtomicLong`), `fun describe(now: Long): String`.
  - ב-`AccountClient`: `val usage: AccountUsage` (נוצר בבנאי עם `System.currentTimeMillis()`), `fun isQuiet(): Boolean`.
  - ב-`AccountManager`: `fun usageLine(now: Long = System.currentTimeMillis()): String`.

- [ ] **צעד 1: בדיקות שנכשלות** ב-`AccountUsageTest`:
  - `countersStartAtZero` — `AccountUsage(1000)` → `workMs == 0`, `handled == 0`.
  - `addWorkAndHandledAccumulate` — `addWork(500)`, `addWork(250)`, `addHandled(3)`, `addHandled(2)` → `workMs == 750`, `handled == 5`.
  - `negativeValuesAreIgnored` — `addWork(-5)`, `addHandled(-1)` → נשאר 0.
  - `describeShowsHoursAndCount` — `AccountUsage(0)` עם `addWork(5_400_000)` ו-`addHandled(48210)`, `describe(now = 7_200_000)` מכיל `"1:30 שעות עבודה"`, `"48,210 הודעות"`, `"פעיל 2:00 שעות"`.
- [ ] **צעד 2:** `./gradlew :engine:test --tests '*AccountUsageTest*'` → FAIL (המחלקה לא קיימת).
- [ ] **צעד 3: מימוש `AccountUsage`.** הפורמט של `describe`: `"פעיל H:MM שעות, H:MM שעות עבודה, N הודעות"` (N עם מפריד אלפים `%,d`).
- [ ] **צעד 4: חיבור ב-`AccountClient`:**
  - `usage.addHandled(1)` ב-`sendAndWait` בכל מקום שמוחזר `SendOutcome.Sent`.
  - `usage.addHandled(msgs.size)` ב-`historyAfter` (כשמוחזר success), ב-`range` (`out.size`), וב-`messagesByIds` (`out.size`).
  - שליחות נטושות: `private val abandonedSends = ConcurrentHashMap.newKeySet<Long>()`. במסלול ה-`SEND_TIMEOUT` של 3 שעות (לפני ה-`pendingSends.remove(tmp.id)`) מוסיפים את `tmp.id`. ב-`completeSend` מוחקים את `oldId` מ-`abandonedSends` (תמיד, לפני הבדיקה של `pendingSends`).
  - `fun isQuiet(): Boolean = pendingSends.isEmpty() && abandonedSends.isEmpty()`.
- [ ] **צעד 5: בדיקה ל-`isQuiet`** — `AccountClient` יוצר `TdlClient` אמיתי, ולכן אין בדיקת יחידה. במקום זה מוציאים את הלוגיקה לפונקציה טהורה ב-`AccountUsage.kt`: `internal fun quiet(pending: Int, abandoned: Int): Boolean = pending == 0 && abandoned == 0`, ו-`isQuiet()` קורא לה. בדיקות: `isQuietTrueWhenNothingOpen` (`quiet(0,0)`), `isQuietFalseWhilePending` (`quiet(1,0)` false), `isQuietFalseWhileAbandonedSendIsUnanswered` (`quiet(0,1)` false).
- [ ] **צעד 6: זמן עבודה מ-`JobManager`.** ב-`flushRunTime`, אחרי חישוב `counted`: `store.config.value.jobs.firstOrNull { it.id == jobId }?.accountIds?.forEach { accounts[it]?.usage?.addWork(counted) }`. אין שינוי בשום דבר אחר בפונקציה.
- [ ] **צעד 7: `AccountManager.usageLine`** — `"פעילות חשבונות: " + clients.values.joinToString(" | ") { "${it.tag}: ${it.usage.describe(now)}" }`, ומחרוזת ריקה כשאין לקוחות.
- [ ] **צעד 8:** `./gradlew :engine:test` → כל הבדיקות עוברות, כולל `JobManagerTest` הקיים (בלי שינוי בו).
- [ ] **צעד 9: commit** — `engine: per-instance account usage counters (refresh stage 1)`.

### Task 2: מדיניות רענון ושער איחוד (טהורים)

**קבצים:**
- צור: `engine/src/main/kotlin/org/tgbackup/app/tg/Refresh.kt`
- בדיקה: `engine/src/test/kotlin/org/tgbackup/app/tg/RefreshTest.kt`

**ממשקים:**
- צורך: `AccountUsage` (Task 1).
- מייצר:
  - `object RefreshPolicy { const val AFTER_STOP_WORK_MS = 3_600_000L; const val AFTER_STOP_HANDLED = 2_000L; const val MIN_AGE_MS = 600_000L; fun wantsAfterStop(u: AccountUsage, now: Long): Boolean }` — אמת כאשר `now - u.createdAt >= MIN_AGE_MS && (u.workMs >= AFTER_STOP_WORK_MS || u.handled >= AFTER_STOP_HANDLED)`.
  - `enum class RefreshResult { Done, Skipped, Stuck, Failed }`.
  - `class RefreshGate<K>` עם:
    - `fun begin(key: K): CompletableDeferred<RefreshResult>?` — מחזיר `null` כשהמפתח כבר בתהליך או מסומן `stuck`; אחרת רושם deferred חדש ומחזיר אותו (סינכרוני, thread-safe).
    - `fun finish(key: K, result: RefreshResult)` — משלים את ה-deferred ומוחק אותו; ב-`Stuck` מוסיף את המפתח ל-`stuck`.
    - `suspend fun awaitIdle(keys: Collection<K>)` — ממתין לכל ה-deferred הפתוחים של המפתחות האלה.
    - `fun isStuck(key: K): Boolean`, `fun inProgress(key: K): Boolean`.

- [ ] **צעד 1: בדיקות שנכשלות:**
  - `freshAccountIsNotRefreshed` — שימוש גבוה (`addWork(10h)`), אבל `now - createdAt = 599_999` → false.
  - `hourOfWorkIsEnough` — `addWork(3_600_000)`, גיל 700_000 → true.
  - `twoThousandMessagesAreEnough` — `addHandled(2000)`, בלי זמן עבודה → true.
  - `littleActivityIsNotEnough` — `addWork(3_599_999)` ו-`addHandled(1999)` → false.
  - `concurrentRequestsForOneKeyRunOnce` — `begin("a")` מחזיר deferred, ו-`begin("a")` שני מחזיר null; אחרי `finish("a", Done)`, `begin("a")` מחזיר deferred חדש.
  - `stuckKeyIsNeverRetried` — `begin("a")`, `finish("a", Stuck)` → `begin("a") == null`, `isStuck("a")`.
  - `awaitIdleWaitsForOpenRefresh` — `begin("a")`; `awaitIdle(listOf("a","b"))` ב-`async` לא מסתיים תוך 100 מ"ש; אחרי `finish("a", Done)` הוא מסתיים תוך שנייה.
  - `awaitIdleReturnsAtOnceWhenNothingOpen` — `withTimeout(100) { awaitIdle(listOf("x")) }` לא זורק.
- [ ] **צעד 2:** `./gradlew :engine:test --tests '*RefreshTest*'` → FAIL.
- [ ] **צעד 3: מימוש ב-`Refresh.kt`** (`ConcurrentHashMap` ל-deferreds ו-`ConcurrentHashMap.newKeySet` ל-stuck; `begin` עם `synchronized`).
- [ ] **צעד 4:** אותה פקודה → PASS.
- [ ] **צעד 5: commit** — `engine: refresh policy and gate (refresh stage 2)`.

### Task 3: סגירה לרענון ו-`AccountManager.refresh`

**קבצים:**
- שנה: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountClient.kt`
- שנה: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountManager.kt`
- בדיקה: `engine/src/test/kotlin/org/tgbackup/app/tg/AccountManagerRefreshTest.kt`

**ממשקים:**
- צורך: `RefreshPolicy`, `RefreshGate`, `RefreshResult` (Task 2), `AccountClient.usage`, `isQuiet()` (Task 1).
- מייצר:
  - ב-`AccountClient`:
    - `val refreshStep: StateFlow<String?>`, ו-`internal fun setRefreshStep(step: String?)`.
    - `suspend fun closeForRefresh(maxWaitMs: Long = 600_000, logEveryMs: Long = 30_000): Boolean`.
    - בנאי עם פרמטר חדש אחרון: `inheritedChats: Map<String, Chat> = emptyMap()` (נטען ל-`chatCache`), ו-`fun chatCacheSnapshot(): Map<String, Chat>`.
  - ב-`AccountManager`:
    - בנאי: `AccountManager(rootDir: File, log: LogBus, memory: () -> String = { "" })`.
    - `val gate = RefreshGate<String>()`.
    - `fun beginRefresh(ids: Collection<String>): List<String>` — סינכרוני: מחזיר את ה-ids שקיבלו `gate.begin`.
    - `suspend fun runRefresh(ids: List<String>, reason: String)` — מבצע רענון ל-ids שכבר עברו `beginRefresh`, ותמיד קורא ל-`gate.finish` לכל אחד (גם בחריגה).
    - `suspend fun awaitIdle(ids: Collection<String>) = gate.awaitIdle(ids)`.

- [ ] **צעד 1: בדיקות שנכשלות** (`AccountManager` אמיתי על תיקייה זמנית, בלי חשבונות מוגדרים):
  - `runRefreshOfUnknownAccountFinishesSkipped` — `beginRefresh(listOf("zz"))` מחזיר `["zz"]`; `runRefresh(listOf("zz"), "בדיקה")` מסתיים; `gate.inProgress("zz") == false`, `gate.isStuck("zz") == false`.
  - `awaitIdleWithoutRefreshReturnsAtOnce` — `withTimeout(200) { awaitIdle(listOf("a")) }`.
  - `secondBeginWhileOpenIsRefused` — `beginRefresh(listOf("a"))` ואז `beginRefresh(listOf("a","b"))` → `["b"]`.
- [ ] **צעד 2:** `./gradlew :engine:test --tests '*AccountManagerRefreshTest*'` → FAIL.
- [ ] **צעד 3: `AccountClient`:**
  - `private val closedSignal = CompletableDeferred<Unit>()`; ב-`onAuthState`, במקרה `AuthorizationStateClosed`: `closedSignal.complete(Unit)` לפני הצבת `_auth`.
  - `closeForRefresh`: `client.close()`; לולאה של `withTimeoutOrNull(logEveryMs) { closedSignal.await() }`, ובכל סבב שלא הסתיים: `log.warn("[$tag] 🔄 עדיין ממתין לסגירה (${m}:${ss} דק')")`. אחרי `maxWaitMs` מחזיר false **בלי** `scope.cancel()`. כשהסגירה הגיעה: `scope.cancel()` ומחזיר true. את `close()` ו-`dispose()` הקיימים לא משנים.
- [ ] **צעד 4: `AccountManager.runRefresh`** — לכל `id`, בנפרד, בתוך `withContext(NonCancellable)` ותחת `mutex.withLock`:
  1. `old = _clients.value[id]`. אם `old == null` או `!old.isReady` → `Skipped`. אם `!old.isQuiet()` → `log.info("[${old.tag}] 🔄 דילוג על רענון — יש שליחה פתוחה")` ו-`Skipped`. אם `!RefreshPolicy.wantsAfterStop(old.usage, now)` → `Skipped`, בלי לוג.
  2. שורת לוג: `log.info("[${old.tag}] 🔄 רענון — סיבה: $reason | ${old.usage.describe(now)} | זיכרון לפני: ${memory()}")`.
  3. `old.setRefreshStep("סוגר")`, ואז `ok = old.closeForRefresh()`. אם `!ok`: `old.setRefreshStep("נתקע — לא נסגר")`, `log.error("[${old.tag}] 🔄 החשבון לא נסגר תוך 10 דק' — לא נפתח מופע חדש; לא ינסה שוב עד הפעלה מחדש")`, `SentryOnce.message("refresh-stuck|$id", "refresh stuck: account did not close", SentryLevel.WARNING)`, תוצאה `Stuck`. הלקוח הישן נשאר במפה.
  4. `fresh = AccountClient(old.account, dirFor(id), log, old.chatCacheSnapshot())`, ואז `fresh.setRefreshStep("פותח מחדש")`, `fresh.start()`, `_clients.value = _clients.value + (id to fresh)`. שורת לוג: `"[tag] 🔄 נסגר אחרי X שנ', נפתח מחדש"`.
  5. `fresh.setRefreshStep("ממתין לחיבור")`; `withTimeoutOrNull(300_000) { fresh.awaitReady() }`. אם הצליח: `log.success("[tag] 🔄 רענון הושלם ב-X שנ' (Ready)")`, תוצאה `Done`. אחרת: `log.warn("[tag] 🔄 לא חזר ל-Ready תוך 5 דק'")`, תוצאה `Failed`. בשני המקרים `fresh.setRefreshStep(null)`.
  6. `finally { gate.finish(id, result) }`. חריגה שאינה ביטול → `log.error` ו-`Failed`.
  - אחרי הלולאה, אם היה לפחות `Done` אחד: `scope.launch { delay(60_000); log.info("🔄 זיכרון אחרי רענון: ${memory()}") }`. לשם כך `AccountManager` מקבל `private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)`.
- [ ] **צעד 5:** `./gradlew :engine:test` → PASS.
- [ ] **צעד 6: commit** — `engine: AccountManager.refresh closes on a real Closed, reopens the same dir (refresh stage 2)`.

### Task 4: תזמון רענון אחרי עצירה/מחיקה ב-`JobManager`

**קבצים:**
- שנה: `engine/src/main/kotlin/org/tgbackup/app/engine/JobManager.kt`
- בדיקה: `engine/src/test/kotlin/org/tgbackup/app/engine/JobManagerTest.kt` (הוספת בדיקות בלבד)

**ממשקים:**
- צורך: `AccountManager.beginRefresh`, `runRefresh`, `awaitIdle` (Task 3).
- מייצר:
  - פרמטר בנאי חדש (לפני `exports`): `private val refreshDelay: Long = 60_000`.
  - `internal var refreshAccounts: suspend (List<String>, String) -> Unit = { ids, reason -> accounts.runRefresh(ids, reason) }` — בדיקה מחליפה אותו.
  - `internal var beginAccounts: (List<String>) -> List<String> = { accounts.beginRefresh(it) }`.

- [ ] **צעד 1: בדיקות שנכשלות** (בעזרת `manager(...)` הקיים עם `refreshDelay = 100`; `refreshAccounts` מוחלף ברשימת קריאות; `beginAccounts` מוחלף ב-`{ it }`):
  - `stopSchedulesOneRefreshOfTheJobsAccounts` — משימה `j1` עם `accountIds = ["a"]`; `start`, `stop` → תוך 3 שניות בדיוק קריאה אחת `(["a"], "עצירת משימה")`, ואחרי 500 מ"ש נוספים עדיין אחת.
  - `startDuringDelayCancelsRefreshOfThatAccount` — `j1` ו-`j2`, שתיהן עם `["a"]`; `start(j1)`, `stop(j1)`, ומיד `awaitStopped(j1)` ו-`start(j2)` → אחרי 1 שנייה אין קריאה שמכילה את `"a"`.
  - `stopThenForgetSchedulesOneRefresh` — `start`, `stop`, ואז הסרת המשימה מהקונפיג ו-`forget` → בדיוק קריאה אחת.
  - `runWaitsForRefreshBeforeTakingClients` — `beginAccounts` מוחלף בגרסה שקוראת ל-`accounts.gate.begin("a")` אמיתי; `refreshAccounts` מוחלף בגרסה שלא מסיימת עד `CompletableDeferred` שהבדיקה משחררת, ואז קוראת ל-`accounts.gate.finish("a", Done)`. אחרי `stop(j1)` ואחרי שהרענון התחיל, `start(j2)` → `status("j2").phase == "🔄 ממתין לרענון החשבונות…"`. אחרי השחרור הפאזה משתנה (המשימה ממשיכה ללולאת "מפעיל מחדש" הרגילה, כי אין לקוחות).
- [ ] **צעד 2:** `./gradlew :engine:test --tests '*JobManagerTest*'` → הבדיקות החדשות FAIL, הקיימות PASS.
- [ ] **צעד 3: מימוש:**
  - `private val refreshPending = ConcurrentHashMap.newKeySet<String>()` — job ids שיש להם רענון מתוזמן.
  - `private fun scheduleRefreshAfterStop(jobId: String, accountIds: List<String>)`: אם `!refreshPending.add(jobId)` → return. אחרת `scope.launch`: `awaitStopped(jobId, timeoutMs = 600_000)`, `delay(refreshDelay)`, ואז `synchronized(clockLock)` מחשבים `busy` = כל ה-`accountIds` של משימות ש-`isRunning`, `free = accountIds - busy`, ו-`begun = beginAccounts(free)`. אחר כך `refreshPending.remove(jobId)`, ואם `begun` לא ריק → `refreshAccounts(begun, "עצירת משימה")`. חריגה שאינה ביטול → `log.warn("🔄 רענון אחרי עצירה נכשל: ...")`. (הבדיקה תחת `clockLock`, כי `start()` רושם את `running[jobId]` תחת אותה נעילה, ולכן אין חלון שבו משימה כבר רצה אבל עוד לא נראית.)
  - ב-`stop(jobId)`: לוקחים את `accountIds` מהקונפיג **לפני** כל דבר אחר, ומפעילים `scheduleRefreshAfterStop` רק אם `running[jobId] != null` או שיש ריצה חיה ב-`live` לאותה משימה (כלומר באמת נעצרה ריצה).
  - `forget` קורא ל-`stop`, ולכן לא צריך שינוי נוסף. ה-`refreshPending` מונע תזמון כפול. אם `forget` מגיע אחרי שהקונפיג כבר לא כולל את המשימה, `accountIds` ריק → אין תזמון.
  - ב-`runJob`, בתוך הלולאה, מיד אחרי ה-`withTimeoutOrNull(10_000) { accounts.clients.first ... }` ולפני `val clients = ...`: אם `current.accountIds.any { accounts.gate.inProgress(it) }` → `setStatus(jobId) { it.copy(phase = "🔄 ממתין לרענון החשבונות…") }` ו-`log.info("[$label] 🔄 ממתין לסיום רענון החשבונות")`. אחר כך תמיד `accounts.awaitIdle(current.accountIds)`.
- [ ] **צעד 4:** `./gradlew :engine:test` → הכול PASS.
- [ ] **צעד 5: commit** — `engine: refresh freed accounts 60 s after a stop; runs wait for an account's refresh (refresh stage 2)`.

### Task 5: תווית החשבון, שורת הפעילות וזיכרון — חיבור באפליקציות

**קבצים:**
- שנה: `desktop/src/main/kotlin/org/tgbackup/desktop/server/Dto.kt` (`accountState`)
- שנה: `desktop/src/main/kotlin/org/tgbackup/desktop/server/Events.kt` (`accountStates`)
- שנה: `desktop/src/main/kotlin/org/tgbackup/desktop/DesktopApp.kt` (`AccountManager(dir, log, memory = …)`, שורת הפעילות)
- בדיקה: בדיקת Dto קיימת תחת `desktop/src/test/...`, אם יש (לחפש `accountState` בבדיקות). אם אין — בדיקה חדשה `desktop/src/test/kotlin/org/tgbackup/desktop/server/AccountStateRefreshTest.kt`.

**ממשקים:**
- צורך: `AccountClient.refreshStep` (Task 3), `AccountManager.usageLine()` (Task 1).
- מייצר: `fun accountState(id: String, auth: AuthUi, lastError: String?, refreshStep: String? = null): AccountStateDto`.

- [ ] **צעד 1: בדיקה שנכשלת** — `refreshStepReplacesLabel`: `accountState("a", AuthUi.Closed, null, "סוגר").auth.label == "🔄 מתרענן — סוגר"`, ו-`.auth.type == "Closed"`. בנוסף `noStepKeepsLabel`: בלי שלב → `"נסגר"`.
- [ ] **צעד 2:** `./gradlew :desktop:test --tests '*AccountStateRefreshTest*'` → FAIL.
- [ ] **צעד 3: מימוש:**
  - ב-`accountState`: אם `refreshStep != null`, ה-`AuthDto` מקבל `label = "🔄 מתרענן — $refreshStep"` (ה-type נשאר).
  - ה-overload עם `client`: מעביר את `client.refreshStep.value`.
  - ב-`Events.kt`: `combine(client.auth, client.lastError, client.refreshStep) { auth, err, step -> accountState(acc.id, auth, err, step) }`.
  - ב-`app.js` אין שינוי: `screens/accounts.js` כבר מציג את `auth.label` כשהחשבון לא Ready. בזמן רענון החשבון אף פעם לא Ready, כי הלקוח החדש עובר דרך Starting.
  - ב-`DesktopApp`: `AccountManager(dir, log) { runCatching { ProcessMemory.sample().describe() }.getOrDefault("") }`. בלולאת הזיכרון הקיימת (`watchMemory`), באותו מקום שבו נכתבת שורת "זיכרון: …" כל 30 דקות, כותבים גם `accounts.usageLine().takeIf { it.isNotEmpty() }?.let { log.info(it) }`.
- [ ] **צעד 4:** `./gradlew :desktop:test` → PASS. אחר כך `./gradlew build` → BUILD SUCCESSFUL.
- [ ] **צעד 5: commit** — `desktop: account label shows the refresh step; usage line every 30 min`.

### Task 6: העתקה ל-Android, גרסאות, תיעוד, בנייה ופרסום

**קבצים:**
- העתקה מהמחשב לאנדרואיד (קובץ לקובץ): `tg/AccountUsage.kt`, `tg/Refresh.kt`, `tg/AccountManager.kt`, `engine/JobManager.kt`, והבדיקות `AccountUsageTest.kt`, `RefreshTest.kt`, `AccountManagerRefreshTest.kt` (ל-`app/src/test/java/org/tgbackup/app/tg/` ול-`.../engine/`; ב-Android אין `JobManagerTest`, ולכן בדיקות Task 4 נשארות רק במחשב).
- `tg/AccountClient.kt` ב-Android: להחיל את אותם שינויים של Task 1 ו-Task 3, ולשמור על `android.os.Build`. אחרי השינוי, `diff` מול המחשב מראה רק את ההבדל הזה.
- Android: `App.kt` (`AccountManager(filesDir, log) { "native ${Debug.getNativeHeapAllocatedSize() / 1048576}MB" }`, ושורת `usageLine()` בלולאה של `memory/MemoryWatch.kt` באותו מקום שבו נכתבת שורת הזיכרון של 30 דקות), ו-`ui/AccountsScreen.kt` (שורה 122: לאסוף גם `client?.refreshStep`; כשהוא לא null, להציג `"🔄 מתרענן — $step"` במקום `auth.label` בשורה 161).
- גרסאות: `gradle.properties` (`tgbVersion=0.3.5`); `app/build.gradle.kts` (`2.2.42`, `2_000_022_042`).
- תיעוד: `docs/future-changes.md` במחשב — סעיף חדש `## 34. רענון שקט של חשבונות TDLib — שלבים 1–2 (שניהם) — ✅ בוצע (תוכנה 0.3.5, אפליקציה 2.2.42)`: מה נבנה, הספים, מה עדיין לא נבנה (שלבים 3–9 לפי התוכנית: RunMemory, נקודות בטוחות ו-12 שעות, מצב בכרטיס, "מעודכן", תחזוקה יומית ו-optimizeStorage, מחיקת db.sqlite בסף 1GB ובחשבון אחד כל 8 שעות).

- [ ] **צעד 1:** העתקה והחלה. `./gradlew :app:testDebugUnitTest` ב-Android → PASS; `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL.
- [ ] **צעד 2:** `diff` בין קבצי המנוע בשני המאגרים → זהים (חוץ מ-`AccountClient`: רק `Build`/`DeviceInfo`).
- [ ] **צעד 3: commits** — במחשב: `desktop 0.3.5: TDLib refresh stages 1-2 (usage counters, refresh after stop), future change 34`. ב-Android: `v2.2.42: TDLib refresh stages 1-2 (as desktop 0.3.5)`.
- [ ] **צעד 4: push** (מוסיף בלבד, אחרי בדיקה עם `git merge-base --is-ancestor origin/main HEAD`): במחשב `git push origin main` (כולל את הקומיט המקומי `532d61c`). ה-CI מפרסם Pre-release `v0.3.5-build.<n>`. להמתין ל-CI ירוק ולשלוח את קישור ה-release. ב-Android: `git push origin main`, להמתין ל-CI, `gh release create v2.2.42 --prerelease` (אם ה-CI לא יצר אותו בעצמו — לבדוק לפי הנוהל הקיים), ולהעתיק את ה-APK ל-`/sdcard/Download/TG Backup/`. גם את ה-exe של המחשב להעתיק ל-`/sdcard/Download/`.
- [ ] **צעד 5:** לעדכן זיכרון פרויקט (`project_tg_backup_desktop.md`) בשורה קצרה על הסבב.

---

## בדיקה חיה (אחרי Task 6, על המחשב של המשתמש — לא חלק מהמימוש כאן)

1. להפעיל משימה עם חשבון אחד עד 2,000 העתקות, ולעצור. אחרי כדקה בלוג: סיבה, "נסגר אחרי X שנ'", "רענון הושלם", זיכרון לפני, ואחרי דקה זיכרון אחרי. תווית החשבון עוברת "🔄 מתרענן — …" וחוזרת ל"מחובר".
2. לעצור ולמחוק מיד → רענון אחד בלבד.
3. לעצור ולהפעיל משימה אחרת עם אותו חשבון בתוך 60 שניות → אין רענון.
4. לעצור משימה של חמישה חשבונות → כל אחד מתרענן פעם אחת, ואחר כך הפעלה מחדש של המשימה ממשיכה מאותו מקום, בלי חורים ובלי כפילויות.
5. שורת "פעילות חשבונות" כל 30 דקות, עם מספרים שגדלים ומתאפסים אחרי רענון.
