import { test } from 'node:test';
import assert from 'node:assert/strict';
import { MB, bytesText, limitMb, summaryText } from '../../desktop/src/main/resources/web/lib/cacheFormat.js';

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

test('summaryText multiplies the limit by the accounts', () => {
  assert.equal(summaryText(1024, 19), '1.0GB × 19 חשבונות = עד 19.0GB בסך הכול');
  assert.equal(summaryText(NaN, 19), '');
});
