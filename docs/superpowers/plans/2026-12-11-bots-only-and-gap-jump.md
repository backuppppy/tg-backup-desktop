# משימה של בוטים בלבד + קפיצה על חורים + סעיף 26 — תוכנית ביצוע

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** משימה שרצה עם בוטים בלבד; חלון ריק של מספרי הודעות לא נקרא שוב ושוב אלא קופצים להודעה הקיימת הבאה; תיקון "אישור בוט" בייצוא HTML — בתוכנה (0.3.3) ובאפליקציה (2.2.39).

**Architecture:** פונקציות טהורות חדשות ב-`IdWindow.kt` (סריקה קדימה בחלונות מתרחבים, חיפוש ההודעה האחרונה) שנבדקות ביחידה עם קורא מזויף. `AccountClient` עוטף אותן לבוט, ולחשבון רגיל משתמש בבקשת היסטוריה אחת. `JobRunner` משתמש בהן אחרי חלון ריק ולפני סבב מהיר, ומוציא בוטים שלא מוצאים את המקור/היעד. `botRule` אוסר בוטים בלבד רק ב"בלי הורדה". קודם בתוכנה, אחר כך העברה לאפליקציה.

**Tech Stack:** Kotlin/JVM 17, TDLib (`tdl-coroutines 15.0.0`), kotlin.test, Playwright (מסכי התוכנה), Jetpack Compose (אפליקציה).

**Spec:** `docs/superpowers/specs/2026-12-11-bots-only-and-gap-jump-design.md` (ב-tg-backup-desktop). לקרוא אותו לפני כל משימה.

## Global Constraints

- כל טקסט למשתמש (לוג, כרטיס, דיאלוג) בעברית. אנגלית רק בקוד.
- `JobRunner` ו-`TakeoutJobRunner` לא נוגעים זה בזה. `TakeoutJobRunner` לא משתנה בסבב הזה.
- משימה עם חשבון רגיל מתנהגת כמו היום, חוץ מהקפיצה ומבדיקת הפתיחה של בוטים.
- בוט אף פעם לא מדלג על מספר שלא נקרא בפועל (אסור לקפוץ בדילוגים בבוט).
- קצב בוט: `BOT_PER_MINUTE = 20` לא משתנה.
- גרסאות: תוכנה `tgbVersion=0.3.3`; אפליקציה `appVersionName = "2.2.39"`, `appVersionCode = 2_000_022_039`. Pre-release בשניהם.
- `LiveRotationTest.kt` מוחרג מ-git — לעולם לא לעשות לו commit.
- git: רק push מוסיף ל-`main` (בלי force). commit messages באנגלית, מסתיימים ב-`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- בדיקות תוכנה: `cd /root/tg-backup-desktop && ./gradlew :engine:test --offline -q` (וכן `:export-core:test`, `:desktop:test`). Playwright: רק spec שהשתנה.
- בדיקות אפליקציה: `cd /root/tg-backup-apk && ~/.gradle/wrapper/dists/gradle-8.14.3-bin/*/gradle-8.14.3/bin/gradle :app:testDebugUnitTest :export-core:test --offline -q`.
- אסור `pkill -f` עם תבנית שמופיעה בשורת הפקודה עצמה.

## Review Focus

1. **מקור שמתחיל במספר גבוה (177506) ומשימה בלי התקדמות** — מסודר ומהיר צריכים להגיע להודעה הראשונה בבקשה אחת (חשבון רגיל) או בכ-180 סיבובים (בוט), ולהעתיק אותה. בדיקה: Task 1 (`scanForwardFindsFirstAfterBigGap`) + Task 6 חי.
2. **חור באמצע ערוץ שבוט סורק, עם הודעה בודדת בתוך חלון רחב** — הבוט חייב למצוא אותה ולא לדלג. בדיקה: Task 1 (`scanForwardNeverSkipsALoneMessage`).
3. **בוט שלא חבר במקור במשימה מעורבת** — יוצא עם אזהרה, המשימה ממשיכה עם השאר; בבוטים בלבד שאף אחד לא רואה → "⛔ נעצרה". בדיקה: Task 3 (`dropBotsThatCannotSee`).
4. **"מתוך" לבוט כשההודעות האחרונות במקור נמחקו (חור למעלה)** — הערכה בחסר תתוקן מעדכון חי/בדיקה חוזרת; לא קריסה ולא לולאה. בדיקה: Task 1 (`probeLatestStopsAtTopGapAndReturnsHighestSeen`).
5. **קריאה שנכשלת באמצע סריקה** (רשת/FLOOD) — חוזרים להתנהגות של היום (ממשיכים לחלון הבא), בלי לסמן מספרים שלא נקראו כנקראו. בדיקה: Task 1 (`scanForwardFailureIsFailed`).

---

### Task 1: פונקציות סריקה טהורות (`IdWindow.kt`)

**Files:**
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/IdWindow.kt`
- Test: `engine/src/test/kotlin/org/tgbackup/app/engine/IdWindowTest.kt`

**Interfaces:**
- Produces:
  - `sealed interface ScanResult { data class Found(val id: Long); data object NoneUpTo; data object Failed }` (NoneUpTo = אין הודעה עד `latest` כולל).
  - `suspend fun scanForward(after: Long, latest: Long, read: suspend (LongRange) -> List<Long>?, firstWidth: Int = 100, maxWidth: Int = 1000): ScanResult` — קורא `(after+1)..` בחלונות צמודים ברוחב 100, 200, 400, 800, 1000, 1000… (לא עובר את `latest`), מחזיר את המספר הקטן ביותר שקיים. `read` מחזיר את המספרים הקיימים בטווח, או null בכישלון → `Failed`.
  - `suspend fun probeLatest(floor: Long, read: suspend (LongRange) -> List<Long>?, step: Int = 100, maxId: Long = Int.MAX_VALUE.toLong()): Long?` — חלונות של `step` שנגמרים ב-`floor + step*2^k`; ממשיך להכפיל כל עוד חלון לא ריק, או כל עוד לא נמצא עדיין אף מספר; כשחלון ריק אחרי חלון מלא — חיפוש בינארי (בחלונות של `step`) בין הנקודה המלאה האחרונה לריקה. מחזיר את המספר הגבוה ביותר שנראה, `floor` אם לא נמצא כלום מעליו ו-`floor > 0`, אחרת null. כישלון `read` → מחזיר את הגבוה שנראה עד אז (או floor/null).

- [ ] **Step 1: בדיקות שנכשלות** — ב-`IdWindowTest`, עם קורא מזויף מעל קבוצת מספרים `existing: Set<Long>` שסופר בקשות:
  - `scanForwardFindsFirstAfterBigGap`: existing = {177506, 177507}, `scanForward(0, 268421, read)` → `Found(177506)`; מספר הבקשות ≤ 200.
  - `scanForwardNeverSkipsALoneMessage`: existing = {5000 + 1234} (בודד בתוך טווח שנקרא בחלון 1000) → `Found(6234)`; ובנוסף כל מספר בין 1 ל-6234 הופיע באחד הטווחים שנקראו (אין חורים בין החלונות).
  - `scanForwardNoneUpToLatest`: existing = {900}, `scanForward(0, 500, read)` → `NoneUpTo`; אף טווח לא עובר 500.
  - `scanForwardFailureIsFailed`: קורא שמחזיר null בבקשה השלישית → `Failed`.
  - `probeLatestFindsTop`: existing = (758273..1008287 כל המספרים), `probeLatest(0, read)` → 1008287.
  - `probeLatestStopsAtTopGapAndReturnsHighestSeen`: existing = (1..1000) ∪ (1150..1160), `probeLatest(0, read)` → ערך ≥ 1000 וכזה שקיים ב-existing (לא קריסה, לא לולאה, ≤ 60 בקשות).
  - `probeLatestNothingAboveFloor`: existing = {}, `probeLatest(500, read, maxId = 100_000)` → 500; `probeLatest(0, read, maxId = 100_000)` → null.
- [ ] **Step 2:** `./gradlew :engine:test --offline -q --tests '*IdWindowTest*'` → נכשל (לא מוגדר).
- [ ] **Step 3:** מימוש ב-`IdWindow.kt` לפי ה-Interfaces.
- [ ] **Step 4:** אותה פקודה → עובר.
- [ ] **Step 5:** commit: `engine: scanForward and probeLatest find the next and the newest existing message ids by reading id windows`.

### Task 2: `AccountClient` — הודעה קיימת הבאה, "מתוך" לבוט, קריאה במקביל

**Files:**
- Modify: `engine/src/main/kotlin/org/tgbackup/app/tg/AccountClient.kt`

**Interfaces:**
- Consumes: `scanForward`, `probeLatest`, `ScanResult` (Task 1).
- Produces:
  - `suspend fun nextServerIdAfter(chatId: Long, after: Long, latest: Long): ScanResult` — חשבון רגיל: `client.getChatHistory(chatId, fromMessageId = (after + 1) shl 20, offset = -10, limit = 11, onlyLocal = false)`; לוקח את ה-serverId הקטן ביותר שגדול מ-`after` ו-≤ `latest` → `Found`; אם אין אף אחד גדול מ-`after` → `NoneUpTo`; כישלון → `Failed`. TDLib מחזיר לפעמים פחות הודעות בקריאה הראשונה: אם התשובה ריקה, לנסות פעם שנייה. בוט: `scanForward(after, latest, read = { r -> messagesByIds(chatId, r).getOrNull()?.map { it.id.serverId() } })`.
  - `suspend fun latestServerId(chatId: Long, floor: Long = 0): Long?` — חשבון רגיל: כמו היום (`floor` לא בשימוש). בוט: `maxOf(probeLatest(floor, read) ?: 0, maxSeen[chatId] ?: 0).takeIf { it > 0 }`.
  - `maxSeen`: `ConcurrentHashMap<Long, Long>` שמתעדכן במאזין הקיים ב-`start()` על `UpdateNewMessage` (serverId של `update.message.id` כשההודעה לא נשלחת מאיתנו, `sendingState == null`).
  - `messagesByIds`: החלקים של 100 נקראים במקביל (`coroutineScope { chunks.map { async { … } } }`), כישלון של אחד → `Result.failure` כמו היום. התוצאה: אותו סדר ואותו `distinctBy`.

- [ ] **Step 1:** מימוש לפי ה-Interfaces (אין כאן בדיקת יחידה — `TdlClient` אמיתי; הבדיקה החיה ב-Task 6).
- [ ] **Step 2:** `./gradlew :engine:test --offline -q` → הכל עובר (כולל קומפילציה של כל הקוראים ל-`latestServerId`).
- [ ] **Step 3:** commit: `tg: next existing message id after a gap (one history read for an account, widening id windows for a bot); a bot's newest id by probing ids and live updates; id chunks read in parallel`.

### Task 3: `JobRunner` + `JobManager` + `botRule`

**Files:**
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/SenderRotation.kt` (`botRule`, הודעות)
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/CannotPost.kt` (חריגה חדשה)
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/JobRunner.kt`
- Modify: `engine/src/main/kotlin/org/tgbackup/app/engine/JobManager.kt`
- Test: `engine/src/test/kotlin/org/tgbackup/app/engine/SenderRotationTest.kt`, `engine/src/test/kotlin/org/tgbackup/app/engine/JobManagerTest.kt`, `engine/src/test/kotlin/org/tgbackup/app/engine/CannotPostTest.kt`

**Interfaces:**
- Consumes: `nextServerIdAfter`, `latestServerId(chatId, floor)` (Task 2).
- Produces:
  - `const val MSG_BOTS_ONLY_TAKEOUT = "במשימה \"בלי הורדה\" חובה חשבון רגיל — סשן הייצוא עובד רק עם חשבון רגיל"`; `MSG_BOT_NEEDS_REGULAR` נמחק.
  - `fun botRule(accounts: List<Account>, viaTakeout: Boolean): String?` — `MSG_BOTS_ONLY_TAKEOUT` רק כש-`viaTakeout && accounts.isNotEmpty() && accounts.all { it.isBot }`; אחרת null.
  - `class NoSenderSeesSource : Exception("אף בוט לא מוצא את המקור או את היעד")` ב-`CannotPost.kt`, עם `val reason: String` כמו `SenderCannotPost`.
  - `internal fun dropBotsThatCannotSee(found: List<Boolean>, isBot: List<Boolean>): List<Int>` (טהורה, ב-`SenderRotation.kt`) — האינדקסים שנשארים: כל חשבון רגיל (גם אם לא נמצא — שם `getOrThrow` נשאר כמו היום), ובוט רק אם נמצא. רשימה ריקה = אף אחד.
  - `internal fun afterEmptyWindow(windowEnd: Long, latest: Long, next: ScanResult): Long` (טהורה, ב-`IdWindow.kt`) — `Found(id)` עם `id > windowEnd` → `id - 1`; `NoneUpTo` → `latest`; אחרת `windowEnd`.

- [ ] **Step 1: בדיקות שנכשלות:**
  - `SenderRotationTest.botsOnlyAllowedExceptTakeout`: `botRule([bot, bot], false)` == null; `botRule([bot], true)` == `MSG_BOTS_ONLY_TAKEOUT`; `botRule([bot, regular], true)` == null.
  - `SenderRotationTest.dropBotsThatCannotSee`: found=[true,false,true], isBot=[false,true,true] → [0,2]; found=[false,false], isBot=[true,true] → [].
  - `IdWindowTest.afterEmptyWindowJumps`: `afterEmptyWindow(2950, 268421, Found(177506))` == 177505; `afterEmptyWindow(2950, 268421, NoneUpTo)` == 268421; `afterEmptyWindow(2950, 268421, Failed)` == 2950; `afterEmptyWindow(2950, 268421, Found(2940))` == 2950.
  - `JobManagerTest`: משימה עם בוט בלבד ו-`viaTakeout=false` — `start()` לא מחזיר את הודעת הכלל (בדפוס של הבדיקות הקיימות ל-`botRule` ב-`JobManagerTest`, להתאים את הבדיקה הקיימת שציפתה לסירוב); עם `viaTakeout=true` — מחזיר `MSG_BOTS_ONLY_TAKEOUT`.
  - `CannotPostTest.noSenderSeesSourceReason`: `NoSenderSeesSource().reason` == "אף בוט לא מוצא את המקור או את היעד".
- [ ] **Step 2:** `./gradlew :engine:test --offline -q` → הבדיקות החדשות נכשלות.
- [ ] **Step 3: מימוש:**
  - `JobRunner`: פרמטר הבנאי `accounts` נשאר; בתוך המחלקה `private var accounts` (או שם פנימי אחר) שמתעדכן אחרי בדיקת הפתיחה. ב-`run()`: לכל בוט `resolveChat` של מקור ויעד בתוך `runCatching` + `withTimeoutOrNull(60_000)`; חשבון רגיל כמו היום. בוט שנכשל → `log.warn("[$tag · ${ac.tag}] הבוט לא מוצא את המקור או את היעד — יוצא מהמשימה")` והוצאה לפי `dropBotsThatCannotSee`. רשימה ריקה → `throw NoSenderSeesSource()`.
  - `runOrdered`: `batch.isEmpty()` → `val next = withTimeoutOrNull(READ_STUCK_MS) { sender.nextServerIdAfter(src, ids.last, latest) } ?: ScanResult.Failed`; `last = afterEmptyWindow(ids.last, latest, next)`; אם קפץ (last > ids.last) — `log.info("[$tag] מספרים ${ids.first}–${last} לא קיימים במקור — קופץ להודעה ${last + 1}")`. שמירה ודיווח כמו היום.
  - `runOrdered`/`runFast`: `latestServerId(src, floor = last)` (ב-`runFast`: `p.lastId`).
  - `runFast`, לפני פתיחת סבב חדש: `nextServerIdAfter(src, p.lastId, latest)`; `Found(id)` עם `id > p.lastId + 1` → `saveProgress(lastId = id - 1)`, אותה שורת לוג, ו-`ws`/`we` מחושבים ממנו. `NoneUpTo` → `lastId = latest` וממשיכים ל"מעודכן".
  - `rangeWorker`: שני התנאים `ac.account.isBot` (קריאה נכשלה / חזר ריק) מעבירים חלק רק כשיש במשימה חשבון רגיל (`accounts.any { !it.account.isBot }`); בבוטים בלבד: קריאה נכשלה → כמו חשבון רגיל (`delay(15_000)` ונסיון חוזר), ריק → מספרים שנמחקו (כמו חשבון רגיל).
  - `JobManager`: `catch (e: NoSenderSeesSource)` ליד `catch (e: SenderCannotPost)` → `stopFor(jobId, label, e.reason)`; `refreshLatest`: `ac.latestServerId(chat.id, floor = store.progress(jobId).let { maxOf(it.lastId, it.latestId) })`; ההערה "Regular accounts first… a bot cannot" מעודכנת (קורא = הראשון; בוטים בלבד = בוט).
- [ ] **Step 4:** `./gradlew :engine:test --offline -q` → הכל עובר.
- [ ] **Step 5:** commit: `engine: a job may run with bots only (not בלי הורדה); a bot that cannot find the source or target leaves the job; an empty id window jumps to the next existing message`.

### Task 4: מסכי התוכנה

**Files:**
- Modify: `desktop/src/main/resources/web/screens/jobs.js:498-504`, `desktop/src/main/resources/web/screens/accounts.js:235,371`
- Modify: ה-spec של Playwright שבודק את הערת הבוט (`grep -rln "חובה לצרף גם חשבון רגיל" web-tests/`)

**Interfaces:**
- Consumes: `MSG_BOTS_ONLY_TAKEOUT` (הטקסט זהה ב-JS).

- [ ] **Step 1:** עדכון ה-spec של Playwright: בוטים בלבד בלי "בלי הורדה" — אין הערה; בוטים בלבד עם "בלי הורדה" — `במשימה "בלי הורדה" חובה חשבון רגיל — סשן הייצוא עובד רק עם חשבון רגיל`.
- [ ] **Step 2:** הרצת ה-spec בלבד → נכשל.
- [ ] **Step 3:** `jobs.js`: `botNote` לפי הכלל החדש (תלוי גם ב-`takeout.input.checked`). `accounts.js:235` → `'ℹ️ בוט צריך להיות חבר במקור וביעד (מנהל ביעד)'`; `accounts.js:371` → `'בוט יכול לעבוד לבד או לעזור לחשבונות רגילים. הוא חייב להיות חבר בערוץ המקור ומנהל עם הרשאת פרסום ביעד. במשימה "בלי הורדה" חובה גם חשבון רגיל.'`
- [ ] **Step 4:** ה-spec עובר; `./gradlew :desktop:test --offline -q` עובר.
- [ ] **Step 5:** commit: `web: bots may run a job alone; the bot notes say what a bot needs`.

### Task 5: סעיף 26 — "אישור בוט" בייצוא HTML

**Files:**
- Modify: `export-core/src/main/kotlin/org/tgbackup/export/output/HtmlWriter.kt:353-358`
- Test: `export-core/src/test/kotlin/org/tgbackup/export/ServiceMessageExportTest.kt` (או קובץ בדיקה חדש `BotAllowedHtmlTest.kt` באותה תיקייה, בדפוס של `WriterSmokeTest`)

- [ ] **Step 1: בדיקה שנכשלת** `botAllowedTextLikeTelegramDesktop`: `ActionBotAllowed` עם `appId = 5, app = "Game"` → ה-HTML מכיל `when you opened Game`; עם `appId = 0, domain = "example.com"` → `when you logged in on example.com`.
- [ ] **Step 2:** `./gradlew :export-core:test --offline -q` → נכשל.
- [ ] **Step 3:** התנאי `data.appId != 0L ->` במקום `data.app.isEmpty() ->` (הסדר של שני הענפים לפי `export_output_html.cpp`: appId → "opened" + app, אחרת "logged in on" + domain).
- [ ] **Step 4:** עובר.
- [ ] **Step 5:** commit: `export: bot-allowed service line tests appId like Telegram Desktop (future change 26)`.

### Task 6: בדיקה חיה (כלי הבדיקה המקומי, לא ב-git)

**Files:**
- Modify (local only): `engine/src/test/kotlin/org/tgbackup/app/engine/LiveRotationTest.kt` — מצב `gapprobe` חדש: לכל לקוח (רגיל ובוט) `nextServerIdAfter(chat, after = TGB_START, latest)` ו-`latestServerId(chat, floor = 0)`, מדפיס תוצאה, מספר בקשות וזמן.

- [ ] **Step 1:** `gapprobe` על "ינעל העולם" (`-1001396743784`) עם `TGB_START=5000`: צפוי `Found(758273)` גם לחשבון וגם לבוט; `latestServerId` של הבוט ≈ 1008287 (± הודעות חדשות). ריצה: `set -a; . /root/tg-live/env; . /root/tg-live/bot.env; set +a; TGB_PHONES=+972587968689 TGB_WITH_BOT=1 TGB_LIVE=gapprobe TGB_PROBE_CHAN=-1001396743784 TGB_START=5000 ./gradlew :engine:test --offline -q --rerun --tests '*LiveRotationTest*'`.
- [ ] **Step 2:** משימה בוטים בלבד: `TGB_PHONES= TGB_WITH_BOT=1 TGB_LIVE=run TGB_SOURCE=-1003538126752 TGB_TARGET=-1001396743784 TGB_JOBMODE=ORDERED TGB_MINUTES=3` — צפוי: הודעות מועתקות, "מתוך" > 0, בלי "⛔". ואותו דבר עם `TGB_JOBMODE=FAST`. (מצב `run` צריך לעבוד גם בלי טלפונים — לתקן בכלי אם לא.)
- [ ] **Step 3:** קפיצה בחשבון רגיל בריצה אמיתית: `TGB_LIVE=run TGB_SOURCE=-1001396743784 TGB_TARGET=<יעד הבדיקה המוסכם> TGB_START=5000 TGB_MINUTES=2` — צפוי בלוג "קופץ להודעה 758273" תוך שניות. אם אין יעד בדיקה מתאים חוץ מהמקור עצמו — להסתפק ב-Step 1 ולרשום זאת.
- [ ] **Step 4:** לרשום תוצאות ב-ledger (`.superpowers/sdd/2026-12-11-bots-only/progress.md`).

### Task 7: העברה לאפליקציה, גרסאות, שחרור

**Files (tg-backup-apk):**
- Copy as is from desktop: `engine/IdWindow.kt`, `engine/SenderRotation.kt`, `engine/CannotPost.kt`, `engine/JobManager.kt` — רק אם לפני השינוי הם היו זהים בייט-לבייט (`git diff --no-index` מול גרסת ה-HEAD הקודמת); אחרת patch.
- Patch: `app/src/main/java/org/tgbackup/app/engine/JobRunner.kt`, `app/src/main/java/org/tgbackup/app/tg/AccountClient.kt`, `export-core/src/main/kotlin/org/tgbackup/export/output/HtmlWriter.kt`
- Modify: `app/src/main/java/org/tgbackup/app/ui/AccountsScreen.kt:74,149,315` (אותם טקסטים כמו Task 4), `JobsScreen.kt` (משתמש ב-`botRule` — לבדוק שההערה תלויה ב-viaTakeout)
- Tests: אותן בדיקות יחידה (IdWindowTest, SenderRotationTest, CannotPostTest, בדיקת HTML) מועתקות ל-`app/src/test/...` ו-`export-core/src/test/...`
- Version: `app/build.gradle.kts` → `2.2.39` / `2_000_022_039`; desktop `gradle.properties` → `tgbVersion=0.3.3`
- Docs: `docs/future-changes.md` — סעיף 26 ✅ (תוכנה 0.3.3, אפליקציה 2.2.39), סעיף 27 "משימה של בוטים בלבד" ✅, סעיף 28 "קפיצה על מספרים שלא קיימים" ✅, סעיף 10 מעודכן מבדיקת Sentry (14 יום: `remote-watchdog`, `ktor`, איתור >20 ש', קוד 16; `GET https://de.sentry.io/api/0/organizations/bubababa/issues/?query=&statsPeriod=14d`).

- [ ] **Step 1:** patch + העתקות; בדיקות היחידה של האפליקציה עוברות; `:app:assembleDebug` עובר.
- [ ] **Step 2:** commit + push באפליקציה (`v2.2.39: …`), ו-`gh release create v2.2.39 --prerelease` רק אם ה-CI לא מפרסם לבד (מ-f87f1ea ה-CI מפרסם `v<ver>-build.<run>` — לא ליצור כפול).
- [ ] **Step 3:** commit + push בתוכנה (`desktop: version 0.3.3` + docs).
- [ ] **Step 4:** לחכות ל-CI הירוק בשניהם (`gh run watch`), לקחת את תגיות ה-Release, להעתיק מתקין ל-`/sdcard/Download/` ו-APK ל-`/storage/emulated/0/Download/TG Backup/`.
- [ ] **Step 5:** לשלוח למשתמש את שני קישורי ה-Release.
