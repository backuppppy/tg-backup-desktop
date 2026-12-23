// The cache screen's texts (Settings → מטמון), kept apart from the DOM so they can be tested.

export const MB = 1048576;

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
