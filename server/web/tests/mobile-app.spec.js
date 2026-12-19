import { logicalAssetPath } from './asset-path.js';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import { browserRequest } from './browser-request.js';
import { captureScreenshot } from './screenshots.js';

test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true,
  locale: 'en-GB', timezoneId: 'UTC' });

async function openMobile(page, request) {
  const username = 'mobile-' + randomUUID().slice(0, 8);
  const password = 'Independent mobile fixture passphrase';
  const created = await request.post('/api/v1/admin/users', {
    headers: { Authorization: 'Bearer ' + process.env.TIMEKEEPER_WEB_TOKEN },
    data: { username, password, email: username + '@example.invalid', displayName: username, administrator: false },
  });
  expect(created.status()).toBe(201);

  const response = await page.goto('/mobile?day=2026-05-04#today');
  expect(response.headers()['content-security-policy']).toContain("frame-ancestors 'none'");
  expect(response.headers()['content-security-policy']).not.toContain('frame-src');
  await page.locator('#username').fill(username);
  await page.locator('#password').fill(password);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.locator('#mobile-workspace')).toBeVisible();
  expect(new URL(page.url()).pathname).toBe('/mobile');
  await expect(page.locator('#mobile-date')).toHaveValue('2026-05-04');

  const browser = browserRequest(page);
  const identity = await (await browser.get('/api/v1/auth/session')).json();
  return async function api(method, path, data, extra = {}) {
    const reply = await browser.fetch('/api/v1' + path, {
      method, data, headers: { 'X-CSRF-Token': identity.csrf, ...extra },
    });
    if (!reply.ok()) {
      const problem = await reply.json().catch(() => null);
      throw new Error(method + ' ' + path.split('?')[0] + ' returned ' + reply.status() + ' (' + (problem?.code ?? 'unknown') + ')');
    }
    return reply;
  };
}

test('Mobile shows the account calendar for the selected day', async ({ page, request }) => {
  const api = await openMobile(page, request);
  const client = await (await api('POST', '/clients', { name: 'Mobile client', color: '#176653' })).json();
  const provider = await request.post(process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE + '/feeds', {
    data: { body: [
      'BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//Dagsverk//Mobile test//EN', 'BEGIN:VEVENT',
      'UID:mobile-review', 'DTSTAMP:20260101T000000Z', 'DTSTART:20260504T090000Z',
      'DTEND:20260504T093000Z', 'SUMMARY:Morning review', 'END:VEVENT', 'END:VCALENDAR', '',
    ].join('\r\n') },
  });
  expect(provider.status()).toBe(201);
  const feed = await provider.json();
  const subscription = await (await api('POST', '/calendar-subscriptions', {
    name: 'Mobile calendar', clientId: client.id, url: feed.url, visible: true,
  }, { 'Idempotency-Key': randomUUID() })).json();
  const path = '/calendar-subscriptions/' + subscription.id;
  const browser = browserRequest(page);
  const session = await (await browser.get('/api/v1/auth/session')).json();
  // Request an initial download or join the asynchronous download already scheduled on creation.
  const refresh = await browser.post('/api/v1' + path + '/refresh', { headers: { 'X-CSRF-Token': session.csrf } });
  expect([200, 202, 429]).toContain(refresh.status());
  await expect.poll(async () => {
    const subscription = await (await api('GET', path)).json();
    return subscription.lastError || (subscription.lastSuccess ? 'ready' : 'pending');
  }).toBe('ready');
  const cached = await (await api('GET', '/calendar-events?fromDate=2026-05-04&toDate=2026-05-05')).json();
  expect(cached.items.map(event => event.title)).toContain('Morning review');
  await page.getByRole('button', { name: 'Refresh', exact: true }).click();
  await expect(page.locator('#mobile-agenda')).toContainText('Morning review');
  await page.locator('#mobile-date').fill('2026-05-05');
  await expect(page.locator('#mobile-agenda')).toContainText('No calendar events');
  await expect(page).toHaveURL(/day=2026-05-05/);
});

test('Mobile saves quick notes and renders diagrams without loading the Desktop editor', async ({ page, request }) => {
  const paths = new Set();
  page.on('request', request => paths.add(logicalAssetPath(new URL(request.url()).pathname)));
  const api = await openMobile(page, request);
  const diagram = await readFile(new URL('./fixtures/drawio/two-pages.drawio.png', import.meta.url));
  await api('GET', '/notes');
  await api('PUT', '/notes/files?path=journal%2Fassets%2Fmobile.drawio.png', diagram, {
    'Content-Type': 'application/octet-stream', 'If-None-Match': '*',
  });
  const note = await api('GET', '/day-notes/2026-05-04/content');
  await api('PUT', '/day-notes/2026-05-04/content', {
    body: '![Saved diagram](assets/mobile.drawio.png)\n',
  }, { 'If-Match': note.headers().etag });

  await page.reload();
  const journal = page.locator('#mobile-journal .ProseMirror');
  const preview = journal.getByRole('img', { name: 'Saved diagram' });
  await expect.poll(() => preview.evaluate(image => image.naturalWidth)).toBeGreaterThan(0);
  await journal.press('End');
  await journal.press('Enter');
  await page.keyboard.insertText('Quick note from Mobile ');
  await page.keyboard.type(';dd ');
  await expect(journal).toContainText(/Quick note from Mobile \d{4}-\d{2}-\d{2}/);
  await expect.poll(async () => {
    const reply = await api('GET', '/day-notes/2026-05-04/content');
    return (await reply.json()).body;
  }).toContain('Quick note from Mobile');
  await expect(page.locator('#mobile-note-editor').getByRole('status').filter({ hasText: /^Saved$/ })).toBeVisible();
  await expect(page.locator('#mobile-note-editor .journal-content > p.alert-danger')).toHaveText('');
  await captureScreenshot(page, { path: 'test-results/mobile-today.png' });

  await page.locator('#mobile-date').fill('2026-05-05');
  await expect(page.locator('#mobile-agenda')).toContainText('No calendar events');
  await expect(page).toHaveURL(/day=2026-05-05/);
  await page.locator('#mobile-date').fill('2026-05-04');
  await expect(journal).toContainText('Quick note from Mobile');
  expect(paths.has('/mobile/app.js')).toBe(true);
  for (const path of ['/web/app.js', '/web/account-page.js', '/web/calendar.js', '/web/notes.js',
    '/web/drawio-tools.js', '/web/drawio-editor.js', '/web/drawio-origin']) expect(paths.has(path), path).toBe(false);
});

test('Mobile starts and stops both timers and completes native tasks', async ({ page, request }) => {
  const api = await openMobile(page, request);
  const client = await (await api('POST', '/clients', { name: 'Mobile client', color: '#176653' })).json();
  const task = await (await api('POST', '/tasks', {
    summary: 'Mobile follow-up', clientId: client.id, projectId: null, parentTaskId: null, url: null,
  })).json();
  await page.getByRole('button', { name: 'Refresh', exact: true }).click();
  await page.locator('#work-client').selectOption(client.id);
  await page.getByRole('button', { name: 'Start work session', exact: true }).click();
  await expect(page.locator('#work-session-time')).toContainText('Mobile client');
  await page.getByRole('link', { name: 'Tasks', exact: true }).click();
  const row = page.locator('#mobile-task-list details').filter({ hasText: 'Mobile follow-up' });
  await row.locator('summary').click();
  await row.getByRole('button', { name: 'Start tracking', exact: true }).click();
  await expect(page.locator('#activity-time')).toContainText('Mobile follow-up');
  await page.locator('#activity-stop').click();
  await expect(page.locator('#activity-time')).toBeEmpty();
  await row.getByRole('button', { name: 'Completed', exact: true }).click();
  await expect(row).toHaveCount(0);
  expect((await (await api('GET', '/tasks/' + task.id)).json()).status).toBe('COMPLETED');
  await page.locator('#work-session-stop').click();
  await expect(page.locator('#work-session-time')).toHaveText('Stopped');
});

test('Desktop-only links from Mobile keep the same signed-in account', async ({ page, request }) => {
  await openMobile(page, request);
  // A Desktop-only link preserves the date and destination using the same cookie.
  await page.goto('/mobile?day=2026-05-04#account/profile');
  await page.getByRole('link', { name: 'Open in Desktop', exact: true }).click();
  await expect(page).toHaveURL(/\/web\/\?day=2026-05-04#account\/profile$/);
  await expect(page.locator('#account-heading')).toHaveText('My Account');
  await expect(page.locator('#login')).toBeHidden();
});
