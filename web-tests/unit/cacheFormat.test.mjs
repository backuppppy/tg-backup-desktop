import { test } from 'node:test';
import assert from 'node:assert/strict';
import { MB, bytesText, limitMb, accountText } from '../../desktop/src/main/resources/web/lib/cacheFormat.js';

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
