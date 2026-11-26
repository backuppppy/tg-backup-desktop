// The update banner (future change 20): an official release newer than this build. The event stream is faked (a
// stand-in EventSource the test pushes events into), so each phase is drawn from a known state; the two commands are
// caught with page.route, so nothing is downloaded or installed.
import { test, expect } from '@playwright/test';

const UPDATE = { version: '1.0.0', build: 200, sizeBytes: 89_128_960, notes: 'מה חדש\n- דבר אחד', phase: 'available', progress: 0, error: null };
const LINE = 'עדכון חדש ל-TG Backup: גרסה 1.0.0 · בנייה 200 (85 MB)';

/** Loads the page with the real snapshot plus `extra`; `push(event, data)` sends one more event. */
async function open(page, extra) {
  const real = await (await page.request.get('/api/state')).json();
  await page.addInitScript(() => {
    window.__sources = [];
    window.EventSource = class {
      constructor() { this.l = {}; this.readyState = 1; window.__sources.push(this); }
      addEventListener(name, fn) { (this.l[name] ??= []).push(fn); }
      close() { this.readyState = 2; }
    };
    window.__push = (name, data) => window.__sources.at(-1).l[name]?.forEach((fn) => fn({ data: JSON.stringify(data) }));
  });
  const calls = [];
  for (const path of ['snooze', 'install']) {
    await page.route(`**/api/update/${path}`, (route) => {
      calls.push(path);
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{"ok":true}' });
    });
  }
  await page.goto('/#jobs');
  await page.evaluate((s) => window.__push('snapshot', s), { ...real, statuses: {}, runningExport: null, ...extra });
  await expect(page.locator('#title')).toContainText('TG Backup  v');
  const push = (name, data) => page.evaluate(([n, d]) => window.__push(n, d), [name, data]);
  return { push, calls };
}

const banner = (page) => page.locator('#update');
const button = (page, name) => banner(page).getByRole('button', { name, exact: true });

test('no update: no banner', async ({ page }) => {
  await open(page, { update: null });
  await expect(banner(page)).toBeHidden();
});

test('available: the line and the three buttons; "מה חדש" shows the notes', async ({ page }) => {
  await open(page, { update: UPDATE });
  await expect(banner(page)).toBeVisible();
  await expect(banner(page).locator('.update-text')).toHaveText(LINE);
  await expect(button(page, 'עדכן עכשיו')).toBeVisible();
  await expect(button(page, 'אחר כך')).toBeVisible();
  await button(page, 'מה חדש').click();
  const dialog = page.getByRole('dialog', { name: 'מה חדש בגרסה 1.0.0' });
  await expect(dialog).toContainText('- דבר אחד');
  await dialog.getByRole('button', { name: 'סגור' }).click();
  await expect(dialog).toBeHidden();
});

test('"אחר כך" asks the server to put it off', async ({ page }) => {
  const { push, calls } = await open(page, { update: UPDATE });
  await button(page, 'אחר כך').click();
  await expect.poll(() => calls).toEqual(['snooze']);
  await push('update', null);
  await expect(banner(page)).toBeHidden();
});

test('"עדכן עכשיו" with nothing running installs at once', async ({ page }) => {
  const { calls } = await open(page, { update: UPDATE });
  await button(page, 'עדכן עכשיו').click();
  await expect.poll(() => calls).toEqual(['install']);
  await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('"עדכן עכשיו" while a job runs asks first', async ({ page }) => {
  const { calls } = await open(page, { update: UPDATE, statuses: { j1: { running: true } } });
  await button(page, 'עדכן עכשיו').click();
  const dialog = page.getByRole('dialog');
  await expect(dialog).toContainText('יש משימות שרצות. הן ימשיכו אחרי ההתקנה. להתקין עכשיו?');
  await dialog.getByRole('button', { name: 'ביטול' }).click();
  expect(calls).toEqual([]);
  await button(page, 'עדכן עכשיו').click();
  await page.getByRole('dialog').getByRole('button', { name: 'אישור' }).click();
  await expect.poll(() => calls).toEqual(['install']);
});

test('"עדכן עכשיו" while an export runs asks first too', async ({ page }) => {
  const runningExport = { accountId: 'a', title: 'x', state: { type: 'Processing', state: {} } };
  await open(page, { update: UPDATE, runningExport });
  await button(page, 'עדכן עכשיו').click();
  await expect(page.getByRole('dialog')).toContainText('יש משימות שרצות');
});

test('downloading shows the percent and no buttons', async ({ page }) => {
  const { push } = await open(page, { update: UPDATE });
  await push('update', { ...UPDATE, phase: 'downloading', progress: 42 });
  await expect(banner(page)).toContainText('מוריד… 42%');
  await expect(banner(page).getByRole('button')).toHaveCount(0);
});

test('an error shows its line and "נסה שוב"', async ({ page }) => {
  const { calls } = await open(page, { update: { ...UPDATE, phase: 'error', error: 'הורדת העדכון נכשלה. אפשר לנסות שוב.' } });
  await expect(banner(page)).toContainText('הורדת העדכון נכשלה. אפשר לנסות שוב.');
  await button(page, 'נסה שוב').click();
  await expect.poll(() => calls).toEqual(['install']);
});

test('the phone sees the text only', async ({ page }) => {
  await open(page, { update: UPDATE, viewer: 'remote' });
  await expect(banner(page).locator('.update-text')).toHaveText(LINE);
  await expect(banner(page).getByRole('button')).toHaveCount(0);
});
