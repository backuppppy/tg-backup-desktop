// Settings → מטמון: the limit each account may keep (media and message db together, in MB or GB), the most all
// accounts may keep, the cache on disk now (media, which can go without losing any app data, and the message db),
// and "נקה מטמון עכשיו". The login (td.binlog) is never counted and never touched.
import { api } from '../lib/api.js';
import { h, toast, formDialog, confirmDialog } from '../lib/ui.js';
import { bytesText, limitMb, accountText } from '../lib/cacheFormat.js';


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

  const media = st.accounts.reduce((s, a) => s + a.media, 0);
  const db = st.accounts.reduce((s, a) => s + a.db, 0);
  const backups = st.accounts.reduce((s, a) => s + a.backups, 0);
  const clean = h('button', {
    type: 'button',
    class: 'outlined',
    onclick: async () => {
      const ok = await confirmDialog({
        title: 'ניקוי מטמון',
        text: `יימחקו קבצי המדיה של כל החשבונות (עד ${bytesText(media)}). המשימות ממשיכות לרוץ, וקבצים שנגעו בהם בשעתיים האחרונות נשארים. מסד ההודעות וההתחברות לא נמחקים.`,
      });
      if (!ok) return;
      try {
        await api('POST', '/api/cache/clean');
        toast('הניקוי התחיל — בלוג ייכתב כמה נמחק');
      } catch (e) {
        toast(e.message);
      }
    },
  }, 'נקה מטמון עכשיו');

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

  await formDialog({
    title: 'מטמון',
    okText: 'שמור',
    cancelText: 'סגור',
    okClass: '',
    onOk: save,
    content: [
      h('p', { class: 'cache-summary' }, `התוכנה תופסת עכשיו בדיסק: ${bytesText(st.disk)}`),
      h('p', {}, `מתוך זה החשבונות: ${bytesText(media + db + backups)} — מדיה שאפשר למחוק בלי לאבד נתונים ${bytesText(media)} · מסדי הודעות ${bytesText(db)}${backups > 0 ? ` · גיבויי איפוס (נמחקים לבד אחרי 24 שעות) ${bytesText(backups)}` : ''}`),
      h('h3', {}, 'כמה כל חשבון תופס עכשיו'),
      list,
      h('div', { class: 'row' }, clean),
      h('h3', {}, 'מגבלה'),
      h('label', { class: 'field' },
        h('span', { class: 'field-label' }, 'כמה כל חשבון יכול לשמור (מדיה ומסד הודעות יחד)'),
        h('div', { class: 'row cache-limit' }, value, unit),
      ),
      h('p', { class: 'text' }, 'כשחשבון עובר את המגבלה נמחקת קודם המדיה הישנה. אם מסד ההודעות לבד עובר אותה, הוא מתאפס ברענון הבא (לכל היותר פעם ביום לכל חשבון, עם גיבוי ל-24 שעות). ההתחברות לא נמחקת לעולם.'),
      error,
    ],
  }).result;
}
