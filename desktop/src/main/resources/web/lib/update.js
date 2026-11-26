// The update banner's texts (future change 20). Pure: unit-tested under node.

/** "עדכון חדש ל-TG Backup: גרסה X · בנייה N (Y MB)", with Y in MB to one decimal (85 MB, 1.5 MB). */
export function updateLine(update) {
  const mb = Math.round((Number(update.sizeBytes) || 0) / 104_857.6) / 10;
  return `עדכון חדש ל-TG Backup: גרסה ${update.version} · בנייה ${update.build} (${mb} MB)`;
}

/** A job or an export runs: "עדכן עכשיו" asks first (they come back after the install). */
export function workRuns(state) {
  const jobs = Object.values(state.statuses ?? {}).some((s) => s?.running);
  const exportType = state.runningExport?.state?.type;
  return jobs || exportType === 'Processing' || exportType === 'Idle';
}

export const ASK_WHILE_RUNNING = 'יש משימות שרצות. הן ימשיכו אחרי ההתקנה. להתקין עכשיו?';
