// The cache screen's texts (Settings → מטמון), kept apart from the DOM so they can be tested.

export const MB = 1048576;

/** Under a MB (shown as 0MB) an account has nothing to clean; as the engine's CacheClean.MIN_BYTES. */
export function worthCleaning(mediaBytes) {
  return mediaBytes >= MB;
}

/** The accounts "נקה מטמון עכשיו" would clean: those with media to delete. */
export function cleanable(accounts) {
  return accounts.filter((a) => worthCleaning(a.media));
}

/** "1.5GB" / "320MB". */
export function bytesText(bytes) {
  const mb = Math.max(0, bytes) / MB;
  return mb >= 1024 ? `${(mb / 1024).toFixed(1)}GB` : `${Math.floor(mb)}MB`;
}

/** The field's MB from a number and a unit; NaN when it is not a positive number. */
export function limitMb(value, unit) {
  const n = Number(String(value).trim().replace(',', '.'));
  if (!Number.isFinite(n) || n <= 0) return NaN;
  return Math.round(unit === 'GB' ? n * 1024 : n);
}

/** One account's line: what it takes now, of its limit, and of what. */
export function accountText(a, limitMb) {
  const total = a.media + a.db + a.backups;
  const parts = [`מדיה ${bytesText(a.media)}`, `מסד הודעות ${bytesText(a.db)}`];
  if (a.backups > 0) parts.push(`גיבוי איפוס ${bytesText(a.backups)}`);
  // The limit is for media and db together; a reset backup goes by itself after 24 hours.
  const over = Number.isFinite(limitMb) && a.media + a.db > limitMb * MB ? ' ⚠️ מעל המגבלה' : '';
  return `${bytesText(total)} מתוך ${bytesText(limitMb * MB)}${over} (${parts.join(' · ')})`;
}

/** "נקה מטמון עכשיו" as it goes and at its end; '' before any clean. Matches the engine's cleanProgressText. */
export function cleanText(s) {
  if (s.running) {
    const at = s.current ? ` את ${s.current}` : '';
    return `מנקה${at} (${Math.min(s.done + 1, s.total)}/${s.total}) — נמחקו עד עכשיו ${bytesText(s.freedBytes)} (${s.files} קבצים)`;
  }
  if (s.finishedAt > 0 && s.total === 0) return 'אין מה למחוק — אין קבצי מדיה באף חשבון';
  if (s.finishedAt > 0) {
    const n = s.accounts.filter((a) => a.freedBytes > 0).length;
    return `הניקוי הסתיים — נמחקו ${bytesText(s.freedBytes)} (${s.files} קבצים) מ-${n} חשבונות`;
  }
  return '';
}

/** One account's line in the clean: what it freed, or why it was left. */
export function cleanAccountText(a) {
  return a.skipped ? `${a.tag} — לא נוקה (לא מחובר, באמצע רענון או שגיאה)` : `${a.tag} — נמחקו ${bytesText(a.freedBytes)}`;
}
