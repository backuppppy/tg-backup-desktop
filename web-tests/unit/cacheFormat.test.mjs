import { test } from 'node:test';
import assert from 'node:assert/strict';
import { MB, bytesText, limitMb, accountText, cleanText, cleanAccountText, worthCleaning, cleanable } from '../../desktop/src/main/resources/web/lib/cacheFormat.js';

test('bytesText shows MB below a GB and GB with one decimal above', () => {
  assert.equal(bytesText(320 * MB), '320MB');
  assert.equal(bytesText(1536 * MB), '1.5GB');
  assert.equal(bytesText(-1), '0MB');
});

test('limitMb reads the field in MB or GB', () => {
  assert.equal(limitMb('512', 'MB'), 512);
  assert.equal(limitMb('1.5', 'GB'), 1536);
  assert.equal(limitMb('1,5', 'GB'), 1536);
  assert.ok(Number.isNaN(limitMb('', 'MB')));
  assert.ok(Number.isNaN(limitMb('abc', 'GB')));
  assert.ok(Number.isNaN(limitMb('-3', 'GB')));
});

test('accountText tells what an account takes now, against the limit', () => {
  assert.equal(accountText({ media: 10 * MB, db: 300 * MB, backups: 0 }, 1024), '310MB מתוך 1.0GB (מדיה 10MB · מסד הודעות 300MB)');
  assert.equal(
    accountText({ media: 100 * MB, db: 1500 * MB, backups: 200 * MB }, 1024),
    '1.8GB מתוך 1.0GB ⚠️ מעל המגבלה (מדיה 100MB · מסד הודעות 1.5GB · גיבוי איפוס 200MB)',
  );
});

test('cleanText tells how far the clean is and how much it freed', () => {
  assert.equal(cleanText({ running: false, finishedAt: 0, accounts: [] }), '');
  assert.equal(
    cleanText({ running: true, done: 2, total: 19, current: 'שני', files: 40, freedBytes: 300 * MB, accounts: [] }),
    'מנקה את שני (3/19) — נמחקו עד עכשיו 300MB (40 קבצים)',
  );
  assert.equal(
    cleanText({ running: false, done: 3, total: 3, files: 50, freedBytes: 1536 * MB, finishedAt: 9,
      accounts: [{ tag: 'a', freedBytes: 1536 * MB }, { tag: 'b', freedBytes: 0 }, { tag: 'c', freedBytes: 0, skipped: true }] }),
    'הניקוי הסתיים — נמחקו 1.5GB (50 קבצים) מ-1 חשבונות',
  );
});

test('only an account with a MB of media or more is worth cleaning', () => {
  assert.equal(worthCleaning(0), false);
  assert.equal(worthCleaning(MB - 1), false);
  assert.equal(worthCleaning(MB), true);
  assert.deepEqual(cleanable([{ tag: 'a', media: 0 }, { tag: 'b', media: 5 * MB }]).map((a) => a.tag), ['b']);
  assert.equal(cleanText({ running: false, total: 0, finishedAt: 5, accounts: [] }), 'אין מה למחוק — אין קבצי מדיה באף חשבון');
});

test('cleanAccountText shows what an account freed or that it was left', () => {
  assert.equal(cleanAccountText({ tag: 'שני', freedBytes: 20 * MB, skipped: false }), 'שני — נמחקו 20MB');
  assert.equal(cleanAccountText({ tag: 'שני', freedBytes: 0, skipped: true }), 'שני — לא נוקה (לא מחובר, באמצע רענון או שגיאה)');
});
