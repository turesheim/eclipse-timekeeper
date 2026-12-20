import { test, expect } from '@playwright/test';
import { randomUUID } from 'node:crypto';
import { appendFile, mkdir, writeFile } from 'node:fs/promises';
import { browserRequest } from './browser-request.js';
import { chooseTodayDate } from './today-calendar.js';
import { captureScreenshot } from './screenshots.js';
import { configurePerformanceMeasurements, measureBrowserPhase } from './performance-metrics.js';

const fixture = { date: '2026-05-04', tasks: 40, workSessions: 12, journalParagraphs: 20, warmReloads: 3, idleMs: 11000 };
const journalTitle = 'Performance fixture journal';

test.use({ viewport: { width: 1440, height: 900 }, locale: 'en-GB', timezoneId: 'UTC' });

async function seedAccount(page, request, date, size = fixture) {
  const username = 'performance-' + randomUUID().slice(0, 8);
  const password = 'Independent performance fixture passphrase';
  const created = await request.post('/api/v1/admin/users', {
    headers: { Authorization: 'Bearer ' + process.env.TIMEKEEPER_WEB_TOKEN },
    data: { username, password, email: username + '@example.invalid', displayName: username, administrator: false },
  });
  expect(created.status()).toBe(201);

  // Establish the session through the HTTP fixture without warming the browser's
  // HTTP cache. Only the subsequent real UI traffic enters the measurements.
  const browser = browserRequest(page);
  await browser.get('/api/v1/auth/status');
  expect((await browser.post('/api/v1/auth/login', { data: { username, password, remember: true } })).status()).toBe(200);
  const identity = await (await browser.get('/api/v1/auth/session')).json();
  const api = async (method, path, data, headers = {}) => {
    const reply = await browser.fetch('/api/v1' + path, {
      method, data, headers: { 'X-CSRF-Token': identity.csrf, ...(method === 'POST' ? { 'Idempotency-Key': randomUUID() } : {}), ...headers },
    });
    expect(reply.ok(), `${method} ${path}: ${reply.status()}`).toBe(true);
    return reply;
  };
  const profile = await api('GET', '/me');
  await api('PUT', '/me', { zoneId: 'UTC', locale: 'en-GB' }, { 'If-Match': profile.headers().etag });
  const client = await (await api('POST', '/clients', { name: 'Performance client', color: '#176653' })).json();
  for (let index = 0; index < size.tasks; index++) {
    await api('POST', '/tasks', {
      summary: `Performance task ${index + 1}`, clientId: client.id, projectId: null, parentTaskId: null, url: null,
      ...(size.historical && index === 0 ? { scheduledDate: date } : {}),
    });
  }
  for (let index = 0; index < size.workSessions; index++) {
    const start = new Date(Date.parse(`${date}T08:00:00Z`) + (size.historical ? -index * 3 * 86400000 : index * 1800000));
    await api('POST', '/work-sessions', {
      clientId: client.id, projectId: null, summary: `Performance session ${index + 1}`,
      start: start.toISOString(), end: new Date(start.getTime() + 1200000).toISOString(),
    });
  }
  if (size.historical) {
    await api('GET', '/notes');
    for (let index = 0; index < size.noteDocuments; index++) {
      const body = Array.from({length: size.tasksPerNote}, (_, task) => `- [ ] Linked fixture ${index + 1}.${task + 1}`).join('\n')+'\n';
      await api('PUT', `/notes/files?path=Fixture-${index + 1}.md`, Buffer.from(body), {'Content-Type':'application/octet-stream','If-None-Match':'*'});
    }
    await api('POST', '/work-sessions/start', {clientId:client.id, summary:'Performance running session'});
  }
  const path = `/day-notes/${date}/content`;
  const journal = await api('GET', path);
  const paragraphs = Array.from({ length: size.journalParagraphs }, (_, index) =>
    `Entry ${index + 1}: Review the current work, record decisions and plan the next activity.`);
  await api('PUT', path, { body: `# ${journalTitle}\n\n${paragraphs.join('\n\n')}\n` }, { 'If-Match': journal.headers().etag });
}

async function waitForToday(page) {
  await page.waitForFunction(title =>
    document.querySelector('#status')?.dataset.state === 'ready' &&
    document.querySelector('#workspace')?.getAttribute('aria-busy') === 'false' &&
    document.querySelector('#today-note-editor .ProseMirror')?.textContent.includes(title), journalTitle);
}

test('bundled text assets negotiate compression and private JSON retains its response policy', async ({ request }) => {
  for (const path of ['/web/', '/web/assets/date-holidays/engine.js', '/web/assets/bootstrap/bootstrap.min.css', '/mobile/app.js']) {
    const identity = await request.get(path, { headers: { 'Accept-Encoding': 'identity' } });
    const compressed = await request.get(path, { headers: { 'Accept-Encoding': 'gzip' } });
    expect(identity.status(), path).toBe(200);
    expect(compressed.status(), path).toBe(200);
    expect(identity.headers()['content-encoding'], path).toBeUndefined();
    expect(compressed.headers()['content-encoding'], path).toBe('gzip');
    expect(identity.headers()['vary'].toLowerCase(), path).toContain('accept-encoding');
    expect(compressed.headers()['vary'].toLowerCase(), path).toContain('accept-encoding');
    expect(identity.headers()['content-type'], path).toBe(compressed.headers()['content-type']);
    expect(identity.headers()['cache-control'], path).toBe(compressed.headers()['cache-control']);
    expect((await compressed.body()).equals(await identity.body()), path).toBe(true);
  }
  const status = await request.get('/api/v1/auth/status', { headers: { 'Accept-Encoding': 'gzip' } });
  expect(status.status()).toBe(200);
  expect(status.headers()['cache-control']).toBe('no-store');
  expect(status.headers()['content-encoding']).toBeUndefined();
});

test('Desktop performance measures workspace readiness and browser data transfer', async ({ page, request, browserName }) => {
  test.setTimeout(120000);
  const date = fixture.date;
  await seedAccount(page, request, date);
  await configurePerformanceMeasurements(page);

  const phases = [], changeBatches = [], reportRevisions = [];
  let observedPhase = 'cold-workspace';
  page.on('response', async response => {
    const path = new URL(response.url()).pathname, phase = observedPhase;
    if (!response.ok() || !['/api/v1/changes', '/api/v1/reports/activities'].includes(path)) return;
    const data = await response.json().catch(() => null);
    if (path.endsWith('/changes') && data?.items?.length) {
      changeBatches.push({ phase, nextSequence: data.nextSequence, items: data.items.map(({ sequence, entityType, workspaceImpact }) =>
        ({ sequence, entityType, ...(workspaceImpact ? { workspaceImpact } : {}) })) });
    } else if (path.endsWith('/activities') && Number.isSafeInteger(data?.revision)) {
      reportRevisions.push({ phase, revision: data.revision });
    }
  });
  await page.goto(`/web/?day=${date}`, { waitUntil: 'domcontentloaded' });
  await waitForToday(page);
  const cold = await measureBrowserPhase(page, 'cold-workspace');
  phases.push(cold);
  // Fail if the collector misses real traffic, without imposing timing budgets
  // that would depend on the machine running the browser.
  expect(cold.api.transferBytes).toBeGreaterThan(0);
  expect(cold.assets.transferBytes).toBeGreaterThan(0);
  const coldVersioned = cold.resources.filter(resource => resource.versionedAsset);
  expect(coldVersioned.length).toBeGreaterThan(0);

  for (let index = 0; index < fixture.warmReloads; index++) {
    observedPhase = `warm-reload-${index + 1}`;
    await page.reload({ waitUntil: 'domcontentloaded' });
    await waitForToday(page);
    const warm = await measureBrowserPhase(page, `warm-reload-${index + 1}`);
    phases.push(warm);
    if (browserName === 'chromium') {
      // A journal banner can request new seasonal artwork on reload. Check
      // cache reuse for bundled assets already downloaded in the cold phase.
      const repeated = warm.resources.filter(resource => resource.versionedAsset && coldVersioned.some(item => item.path === resource.path));
      const coldRepeated = coldVersioned.filter(resource => repeated.some(item => item.path === resource.path));
      const transfer = resources => resources.reduce((bytes, resource) => bytes + resource.transferBytes, 0);
      expect(repeated.some(resource => resource.transferBytes === 0 && resource.decodedBodyBytes > 0)).toBe(true);
      expect(transfer(repeated)).toBeLessThan(transfer(coldRepeated) / 10);
    }
  }

  observedPhase = 'manual-refresh';
  let start = await page.evaluate(() => performance.now());
  await page.locator('#refresh').click();
  await waitForToday(page);
  const refresh = await measureBrowserPhase(page, 'manual-refresh', start);
  phases.push(refresh);
  expect(refresh.api.requests).toBeGreaterThan(0);

  observedPhase = 'open-tasks';
  start = await page.evaluate(() => performance.now());
  await page.locator('#workspace-navigation [data-tab=tasks]').click();
  await page.waitForFunction(count => {
    const list = document.querySelector('#tasks-list');
    return document.querySelector('#tasks-panel')?.hidden === false &&
      list?.getAttribute('aria-busy') === 'false' && list.querySelectorAll(':scope > li').length === count;
  }, fixture.tasks);
  phases.push(await measureBrowserPhase(page, 'open-tasks', start));

  observedPhase = 'idle-tasks';
  start = await page.evaluate(() => performance.now());
  // This is an intentional observation window for background polling.
  await page.waitForTimeout(fixture.idleMs);
  phases.push(await measureBrowserPhase(page, 'idle-tasks', start));

  await page.locator('#workspace-navigation [data-tab=today]').click();
  await waitForToday(page);
  await page.locator('#today-note-editor').getByRole('button', { name: 'Markdown source', exact: true }).click();
  const field = page.locator('#today-journal-body');
  await expect(field).toBeEditable();
  const previousBody = await field.inputValue();
  observedPhase = 'journal-save';
  const saved = page.waitForResponse(response => new URL(response.url()).pathname === `/api/v1/day-entries/${date}` && response.request().method() === 'POST' && response.ok());
  const synchronized = page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/reports/activities' && response.ok());
  start = await page.evaluate(() => performance.now());
  await field.fill(previousBody + '\nA measured journal edit.\n');
  await field.press('ControlOrMeta+s');
  await saved;await synchronized;
  await expect(page.locator('#today-note-editor .dialog-actions > [role=status]')).toHaveText('Saved');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy', 'false');
  phases.push(await measureBrowserPhase(page, 'journal-save', start));

  await page.locator('#workspace-navigation [data-tab=tasks]').click();
  await expect(page.locator('#tasks-list')).toBeVisible();
  const browser = browserRequest(page), identity = await (await browser.get('/api/v1/auth/session')).json();
  observedPhase = 'external-task-change';
  start = await page.evaluate(() => performance.now());
  expect((await browser.post('/api/v1/tasks', { data: { summary: 'Performance peer task', projectId: null, parentTaskId: null, url: null },
    headers: { 'X-CSRF-Token': identity.csrf, 'Idempotency-Key': randomUUID() } })).status()).toBe(201);
  await expect(page.locator('#tasks-list')).toContainText('Performance peer task');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy', 'false');
  phases.push(await measureBrowserPhase(page, 'external-task-change', start));

  const report = {
    schemaVersion: 1,
    client: 'Desktop', browser: browserName, viewport: page.viewportSize(),
    transport: new URL(page.url()).protocol.replace(':', ''), fixture, phases, changeBatches, reportRevisions,
  };
  await mkdir('test-results', { recursive: true });
  await writeFile('test-results/web-performance.json', JSON.stringify(report, null, 2) + '\n');
  const rows = phases.map(({ name, elapsedMs, totalTransferBytes, api, assets }) => ({
    phase: name, elapsedMs, apiRequests: api.requests, sessionRequests: api.sessionRequests, profileRequests: api.profileRequests, apiBytes: api.transferBytes,
    assetRequests: assets.requests, cachedAssets: assets.cachedResponses, assetBytes: assets.transferBytes,
    totalBytes: totalTransferBytes,
  }));
  console.table(rows);

  const artifact = `web-acceptance-${process.env.BROWSER_SHARD?.split('/')[0] || '*'}`;
  const summary = [
    '## Desktop browser performance', '',
    `${report.browser} · ${report.transport.toUpperCase()} · ${report.viewport.width} × ${report.viewport.height} px`,
    `${fixture.tasks} tasks, ${fixture.workSessions} work sessions, ${fixture.journalParagraphs} journal paragraphs.`, '',
    '| Phase | Elapsed (ms) | API requests | Session requests | Profile requests | API bytes | Asset requests | Cached assets | Asset bytes | Total bytes |',
    '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |',
    ...rows.map(({ phase, elapsedMs, apiRequests, sessionRequests, profileRequests, apiBytes, assetRequests, cachedAssets, assetBytes, totalBytes }) =>
      `| ${phase} | ${elapsedMs} | ${apiRequests} | ${sessionRequests} | ${profileRequests} | ${apiBytes} | ${assetRequests} | ${cachedAssets} | ${assetBytes} | ${totalBytes} |`), '',
    'Idle elapsed time is the observation window. Bytes are browser-reported response transfers.',
    'Change feed sequences, entity types, invalidation hints and report revisions are included in the JSON report.',
    `Download the detailed \`web-performance.json\` report from the \`${artifact}\` artifact in this workflow run.`, '',
  ].join('\n');
  await writeFile('test-results/web-performance.md', summary);
  if (process.env.GITHUB_STEP_SUMMARY) await appendFile(process.env.GITHUB_STEP_SUMMARY, `\n${summary}\n`);
});

const largeFixture = { ...fixture, tasks: 540, workSessions: 540, historical: true, noteDocuments: 12, tasksPerNote: 5, warmReloads: 2 };

test('Desktop large account measures startup, history and running polling', async ({page, request, browserName}) => {
  test.skip(!process.env.TIMEKEEPER_LARGE_BENCHMARK, 'Opt-in multi-page account benchmark');
  test.setTimeout(300000);
  const date = largeFixture.date, historical = new Date(Date.parse(date+'T12:00:00Z')-300*86400000).toISOString().slice(0,10);
  await seedAccount(page, request, date, largeFixture);
  await configurePerformanceMeasurements(page);
  const phases = [];
  const measure = async (name, action, ready, restart = false) => {
    const start = restart ? 0 : await page.evaluate(() => performance.now());
    await action();await ready();
    await page.waitForFunction(()=>document.querySelector('#workspace')?.getAttribute('aria-busy')==='false');
    phases.push(await measureBrowserPhase(page,name,start));
  };
  await measure('cold-workspace',()=>page.goto(`/web/?day=${date}`,{waitUntil:'domcontentloaded'}),()=>waitForToday(page),true);
  for(let index=0;index<largeFixture.warmReloads;index++)await measure(`warm-reload-${index+1}`,()=>page.reload({waitUntil:'domcontentloaded'}),()=>waitForToday(page),true);
  // Let the initial note/catalog notifications settle through a polling cycle
  // before measuring a user-initiated, completed refresh of the collections.
  await page.waitForTimeout(6000);await waitForToday(page);
  const refreshed=Promise.all(['/api/v1/tasks','/api/v1/work-sessions'].map(path=>
    page.waitForResponse(response=>response.request().method()==='GET'&&new URL(response.url()).pathname===path&&response.ok())));
  await measure('manual-refresh',()=>page.locator('#refresh').click(),async()=>{
    await Promise.all((await refreshed).map(response=>response.finished()));await waitForToday(page);
  });
  for(const path of ['/api/v1/tasks','/api/v1/work-sessions'])expect(phases.at(-1).resources.some(resource=>resource.path===path&&resource.decodedBodyBytes>0)).toBe(true);
  // Sample readiness on animation frames, so assertion retry intervals do
  // not add hundreds of milliseconds to a completed navigation.
  await measure('historical-day',()=>chooseTodayDate(page,historical),()=>page.waitForFunction(date=>
    document.querySelector('#today-title')?.dataset.date===date&&document.querySelector('#today-sessions')?.textContent.includes('0h 20m'),historical));
  if(process.env.TIMEKEEPER_LARGE_BENCHMARK_SCREENSHOTS)await captureScreenshot(page,{path:'test-results/large-account-history.png'});
  await measure('historical-month',async()=>{
    await page.locator('[data-tab=track]').click();
    await page.locator('#track-month').fill(historical.slice(0,7));
  },()=>page.waitForFunction(date=>Array.from(document.querySelectorAll(`[data-track-date="${date}"] [data-track-daily-client]`)).some(value=>value.textContent.includes('0h 20m')),historical));
  await measure('open-tasks',()=>page.locator('[data-tab=tasks]').click(),()=>page.waitForFunction(()=>{
    const list=document.querySelector('#tasks-list');
    return list?.offsetParent!==null&&list?.querySelectorAll(':scope > li').length===50&&list.getAttribute('aria-busy')==='false';
  }));
  if(process.env.TIMEKEEPER_LARGE_BENCHMARK_SCREENSHOTS)await captureScreenshot(page,{path:'test-results/large-account-tasks.png'});
  await measure('running-poll',()=>page.waitForTimeout(largeFixture.idleMs),async()=>{});
  const polling=phases.at(-1).resources;
  expect(polling.some(resource=>resource.path==='/api/v1/reports/activities')).toBe(true);
  expect(polling.some(resource=>['/api/v1/tasks','/api/v1/work-sessions'].includes(resource.path))).toBe(false);
  const report={schemaVersion:1,client:'Desktop',browser:browserName,fixture:largeFixture,phases};
  await mkdir('test-results',{recursive:true});
  await writeFile('test-results/web-large-performance.json',JSON.stringify(report,null,2)+'\n');
  console.table(phases.map(({name,elapsedMs,api})=>({name,elapsedMs,requests:api.requests,bytes:api.transferBytes})));
});

test('public shells pin one cacheable asset graph and reject a stale build path', async ({ page, request }) => {
  const response = await page.goto('/web/');
  expect(response.headers()['cache-control']).toBe('no-cache');
  const root = await page.locator('html').getAttribute('data-timekeeper-assets');
  expect(root).toMatch(/^\/_web-assets\/[0-9a-f]{64}$/);
  const urls = await page.locator('script[src], link[rel=stylesheet]').evaluateAll(elements =>
    elements.map(element => new URL(element.src || element.href).pathname));
  expect(urls.every(path => path.startsWith(root + '/web/'))).toBe(true);
  const asset = await request.get(root + '/web/app.js');
  expect(asset.status()).toBe(200);
  expect(asset.headers()['cache-control']).toContain('immutable');
  const legacy = await request.get('/web/app.js');
  expect(legacy.status()).toBe(200);
  expect(legacy.headers()['cache-control']).toBe('no-cache');
  expect((await asset.body()).equals(await legacy.body())).toBe(true);
  const staleRoot = root.slice(0, -1) + (root.endsWith('0') ? '1' : '0');
  const stale = await request.get(staleRoot + '/web/app.js');
  expect(stale.status()).toBe(410);
  expect(stale.headers()['cache-control']).toBe('no-store');
  const conditional = await request.get('/web/', { headers: { 'If-None-Match': response.headers().etag } });
  expect(conditional.status()).toBe(304);
  await page.reload();
  await expect(page.locator('html')).toHaveAttribute('data-timekeeper-assets', root);
  await expect(page.locator('#login')).toBeVisible();
  const mobile = await page.goto('/mobile');
  expect(mobile.headers()['cache-control']).toBe('no-cache');
  await expect(page.locator('html')).toHaveAttribute('data-timekeeper-assets', root);
  await expect(page.locator('script[data-timekeeper-entry]')).toHaveAttribute('data-timekeeper-entry', root + '/mobile/app.js');
  const mobileAsset = await request.get(root + '/mobile/app.js');
  expect(mobileAsset.status()).toBe(200);
  expect(mobileAsset.headers()['cache-control']).toContain('immutable');
});
