import { test } from 'node:test';
import assert from 'node:assert/strict';
import { updateLine, workRuns } from '../../desktop/src/main/resources/web/lib/update.js';
import { reduce } from '../../desktop/src/main/resources/web/lib/store.js';

test('the line has the version, the build and the size in MB', () => {
  assert.equal(updateLine({ version: '1.0.0', build: 200, sizeBytes: 89_128_960 }), 'עדכון חדש ל-TG Backup: גרסה 1.0.0 · בנייה 200 (85 MB)');
  assert.equal(updateLine({ version: '1.0.1', build: 7, sizeBytes: 1_572_864 }), 'עדכון חדש ל-TG Backup: גרסה 1.0.1 · בנייה 7 (1.5 MB)');
});

test('work runs: a running job, or an export that is not over', () => {
  assert.equal(workRuns({}), false);
  assert.equal(workRuns({ statuses: { a: { running: false } } }), false);
  assert.equal(workRuns({ statuses: { a: { running: true } } }), true);
  assert.equal(workRuns({ runningExport: { state: { type: 'Processing' } } }), true);
  assert.equal(workRuns({ runningExport: { state: { type: 'Finished' } } }), false);
});

test('the update event replaces the offer', () => {
  const s = reduce({ connected: true, update: null }, 'update', { version: '1.0.0', phase: 'available' });
  assert.equal(s.update.phase, 'available');
  assert.equal(reduce(s, 'update', null).update, null);
});
