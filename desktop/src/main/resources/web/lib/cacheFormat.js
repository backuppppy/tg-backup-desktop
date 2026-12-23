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

/** "1GB × 19 חשבונות = עד 19.0GB בסך הכול". */
export function summaryText(mb, accounts) {
  if (!Number.isFinite(mb)) return '';
  return `${bytesText(mb * MB)} × ${accounts} חשבונות = עד ${bytesText(mb * MB * accounts)} בסך הכול`;
}
