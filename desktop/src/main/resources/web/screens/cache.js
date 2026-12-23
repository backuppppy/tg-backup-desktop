// Settings → מטמון: the limit each account may keep (media and message db together, in MB or GB), the most all
// accounts may keep, the cache on disk now (media, which can go without losing any app data, and the message db),
// and "נקה מטמון עכשיו". The login (td.binlog) is never counted and never touched.
import { api } from '../lib/api.js';
import { h, toast, formDialog, confirmDialog } from '../lib/ui.js';
import { bytesText, limitMb, accountText, cleanText, cleanAccountText, cleanable } from '../lib/cacheFormat.js';


function accountLine(a, mb) {
  return h('li', {}, h('b', {}, a.tag), ` — ${accountText(a, mb)}`);
}

/** Opens the cache screen; resolves once it is closed. */
export async function openCacheDialog() {
  let st;
  try {
    st = await api('GET', '/api/cache');
  } catch (e) {
    toast(e.message);
    return;
  }
  const gb = st.perAccountMb % 1024 === 0;
  const value = h('input', { type: 'text', inputmode: 'decimal', dir: 'ltr', value: String(gb ? st.perAccountMb / 1024 : st.perAccountMb) });
  const unit = h('select', {}, h('option', { value: 'MB' }, 'MB'), h('option', { value: 'GB' }, 'GB'));
  unit.value = gb ? 'GB' : 'MB';
  const list = h('ul', { class: 'cache-accounts' });
  const error = h('p', { class: 'error-text', hidden: true });
  // The lines follow the field: each account against the limit being typed.
  const update = () => {
    const mb = limitMb(value.value, unit.value);
    list.replaceChildren(...st.accounts.map((a) => accountLine(a, Number.isFinite(mb) ? mb : st.perAccountMb)));
  };
  value.addEventListener('input', update);
  unit.addEventListener('change', update);
  update();

  const summary = h('p', { class: 'cache-summary' });
  const breakdown = h('p', {});
  let media = 0;
  let running = false;
  const nothing = h('span', { class: 'text', hidden: true }, 'אין מה למחוק — אין קבצי מדיה באף חשבון');
  // The button is for media to delete: with none, it is off and says so.
  const canClean = () => {
    const none = cleanable(st.accounts).length === 0;
    clean.disabled = running || none;
    nothing.hidden = running || !none;
  };
  // The totals at the top, from the last measure.
  const totals = () => {
    media = st.accounts.reduce((s, a) => s + a.media, 0);
    const db = st.accounts.reduce((s, a) => s + a.db, 0);
    const backups = st.accounts.reduce((s, a) => s + a.backups, 0);
    summary.textContent = `התוכנה תופסת עכשיו בדיסק: ${bytesText(st.disk)}`;
    breakdown.textContent = `מתוך זה החשבונות: ${bytesText(media + db + backups)} — מדיה שאפשר למחוק בלי לאבד נתונים ${bytesText(media)} · מסדי הודעות ${bytesText(db)}${backups > 0 ? ` · גיבויי איפוס (נמחקים לבד אחרי 24 שעות) ${bytesText(backups)}` : ''}`;
  };
  totals();

  // "נקה מטמון עכשיו" as it goes: TDLib deletes an account's files in one call, so the numbers move after each account.
  const progress = h('p', { class: 'cache-progress', hidden: true });
  const freed = h('ul', { class: 'cache-accounts', hidden: true });
  let open = true;
  const showClean = (c) => {
    const text = cleanText(c);
    progress.textContent = text;
    progress.hidden = !text;
    freed.replaceChildren(...c.accounts.map((a) => h('li', {}, cleanAccountText(a))));
    freed.hidden = c.accounts.length === 0;
  };
  const follow = async () => {
    running = true;
    canClean();
    try {
      for (;;) {
        const c = await api('GET', '/api/cache/clean');
        if (!open) return;
        showClean(c);
        if (!c.running) break;
        await new Promise((r) => setTimeout(r, 1000));
      }
      // Done: measure again, so the lines and the totals show what is left.
      st = await api('GET', '/api/cache');
      if (!open) return;
      totals();
      update();
    } catch (e) {
      toast(e.message);
    } finally {
      running = false;
      canClean();
    }
  };
  const clean = h('button', {
    type: 'button',
    class: 'outlined',
    onclick: async () => {
      const n = cleanable(st.accounts).length;
      if (n === 0) return canClean();
      const ok = await confirmDialog({
        title: 'ניקוי מטמון',
        text: `יימחקו קבצי המדיה של ${n} חשבונות שיש בהם מדיה (עד ${bytesText(media)}). המשימות ממשיכות לרוץ, וקבצים שנגעו בהם בשעתיים האחרונות נשארים. מסד ההודעות וההתחברות לא נמחקים.`,
      });
      if (!ok) return;
      try {
        await api('POST', '/api/cache/clean');
      } catch (e) {
        toast(e.message);
        return;
      }
      progress.textContent = 'הניקוי התחיל…';
      progress.hidden = false;
      follow();
    },
  }, 'נקה מטמון עכשיו');
  canClean();

  const save = async () => {
    const mb = limitMb(value.value, unit.value);
    if (!Number.isFinite(mb)) return fail('צריך מספר חיובי');
    if (mb < st.minMb) return fail(`לפחות ${st.minMb}MB`);
    if (mb > st.maxMb) return fail(`לכל היותר ${st.maxMb / 1024}GB`);
    try {
      await api('PUT', '/api/cache', { perAccountMb: mb });
      toast('נשמר');
      return true;
    } catch (e) {
      return fail(e.message);
    }
  };
  const fail = (msg) => {
    error.textContent = msg;
    error.hidden = false;
    return false;
  };

  // A clean that is already running (started before this screen opened) is followed too.
  api('GET', '/api/cache/clean').then((c) => { if (c.running) follow(); else showClean(c); }).catch(() => {});

  await formDialog({
    title: 'מטמון',
    okText: 'שמור',
    cancelText: 'סגור',
    okClass: '',
    onOk: save,
    content: [
      summary,
      breakdown,
      h('h3', {}, 'כמה כל חשבון תופס עכשיו'),
      list,
      h('div', { class: 'row' }, clean, nothing),
      progress,
      freed,
      h('h3', {}, 'מגבלה'),
      h('label', { class: 'field' },
        h('span', { class: 'field-label' }, 'כמה כל חשבון יכול לשמור (מדיה ומסד הודעות יחד)'),
        h('div', { class: 'row cache-limit' }, value, unit),
      ),
      h('p', { class: 'text' }, 'כשחשבון עובר את המגבלה נמחקת קודם המדיה הישנה. אם מסד ההודעות לבד עובר אותה, הוא מתאפס ברענון הבא (לכל היותר פעם ביום לכל חשבון, עם גיבוי ל-24 שעות). ההתחברות לא נמחקת לעולם.'),
      error,
    ],
  }).result;
  open = false;
}
