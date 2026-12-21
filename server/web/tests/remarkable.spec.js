import {test, expect} from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {captureScreenshot} from './screenshots.js';
import {setTheme} from './navigation.js';
import {noteEntry} from './note-entry.js';
import {clickNoteAction} from './editor-interactions.js';
import {randomUUID} from 'node:crypto';

test.beforeAll(async ({request}) => {
  const headers = {Origin:new URL(process.env.TIMEKEEPER_WEB_URL).origin};
  const status = await request.get('/api/v1/auth/status', {headers});
  if ((await status.json()).setupRequired) {
    const reply = await request.post('/api/v1/auth/setup', {headers, data:{
      code:process.env.TIMEKEEPER_WEB_SETUP_CODE, username:'browser-admin', password:process.env.TIMEKEEPER_WEB_PASSWORD,
      displayName:'Administrator', email:'browser-admin@example.invalid'
    }});
    expect(reply.status()).toBe(200);
    await request.post('/api/v1/auth/logout', {headers:{...headers, 'X-CSRF-Token':(await reply.json()).csrf}});
  }
});

async function locale(request, locale) {
  const headers = {Authorization:'Bearer ' + process.env.TIMEKEEPER_WEB_TOKEN};
  const current = await request.get('/api/v1/me', {headers});
  const reply = await request.put('/api/v1/me', {headers:{...headers,'If-Match':current.headers().etag},
    data:{zoneId:(await current.json()).zoneId,locale}});
  expect(reply.status()).toBe(200);
}

async function login(page, request, {language='en-GB', readOnly=false} = {}) {
  await locale(request, language);
  await page.goto('/web/');
  await page.locator('#auth-mode').selectOption('token');
  await page.locator('#token').fill(process.env[readOnly ? 'TIMEKEEPER_WEB_READ_TOKEN' : 'TIMEKEEPER_WEB_TOKEN']);
  await page.locator('#login-form [type="submit"]').click();
  await expect(page.locator('#workspace')).toBeVisible();
}

test.afterEach(async ({request}) => locale(request,'en-GB'));

async function open(page) {
  await page.locator('#account').click();
  await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  const card = page.locator('.remarkable-connection');
  await expect(card.locator('.remarkable-limit')).toBeVisible();
  return card;
}

// Only the connection API is simulated. No provider endpoints or real credentials are used.
async function fixture(page, paired = false) {
  const owner = (await (await browserRequest(page).get('/api/v1/auth/session')).json()).ownerId;
  const state = {available:true, paired, reconnect:false, busy:false, automaticWrites:false,
    lastCheck:null, itemCount:null, schemaVersion:null, problem:null};
  const calls = [];
  await page.route('**/api/v1/remarkable**', async route => {
    const request = route.request(), method = request.method(), url = new URL(request.url());
    const reply = (body, status=200) => route.fulfill({status, json:body, headers:{
      'Cache-Control':'no-store','X-Timekeeper-Owner':Buffer.from(owner).toString('base64url'),
      ETag:'"pair-' + calls.length + '"'
    }});
    if (method === 'GET') return reply(state);
    expect(request.headers()['if-match']).toBe('"pair-' + calls.length + '"');
    expect(url.search).toBe('');
    calls.push(method + ' ' + url.pathname);
    if (url.pathname.endsWith('/pair')) {
      const code = request.postDataJSON().code;
      expect(request.postDataJSON()).toEqual({code});
      if (code === 'badcode1') return reply({code:'REMARKABLE_INVALID_CODE'}, 422);
      if (code === 'unlinked') {
        state.problem = 'UNAVAILABLE';
        return reply({code:'REMARKABLE_UNAVAILABLE'}, 503);
      }
      expect(code).toBe('abcdefgh');
      state.paired = true;
      state.problem = null;
    } else if (url.pathname.endsWith('/check')) {
      state.lastCheck = '2026-12-20T09:42:00Z';
      state.itemCount = 12;
      state.schemaVersion = 4;
    } else if (method === 'DELETE') {
      state.paired = false;
      state.lastCheck = null;
    } else throw new Error('Unexpected connection action');
    return reply(state);
  });
  return calls;
}

test('packaged server with no device key exposes status without collecting a code', async ({page,request}) => {
  await login(page,request);
  const card = await open(page);
  await expect(card).toContainText('Pairing is off on this server');
  await expect(card.locator('input,button')).toHaveCount(0);
});

test('keyboard pairing, rejected code, read-only listing and local disconnect', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  const calls = await fixture(page);
  const card = await open(page);
  const input = card.getByLabel('One-time code', {exact:true});
  await expect(input).toHaveAttribute('type','password');
  const start = card.getByRole('link', {name:'Get a one-time code'});
  await expect(start).toHaveAttribute('href','https://my.remarkable.com/device/desktop/connect');
  await expect(start).toHaveAttribute('rel','noopener noreferrer');
  await expect(card).toContainText('browser-chrome');
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-pair.png',fullPage:true});
  await input.fill('badcode1');
  await input.press('Enter');
  await expect(card.getByRole('alert')).toContainText('invalid, expired or already used');
  await expect(input).toHaveValue('');
  await input.fill('abcdefgh');
  await input.press('Enter');
  await expect(card).toContainText('Account paired');
  expect(calls).toEqual(['POST /api/v1/remarkable/pair','POST /api/v1/remarkable/pair']);
  await card.getByRole('button',{name:'Check connection'}).click();
  await expect(card).toContainText('12 items in the cloud index');
  await expect(card).not.toContainText('abcdefgh');
  expect(page.url()).not.toContain('abcdefgh');
  await captureScreenshot(page,{path:'test-results/remarkable-checked.png',fullPage:true});
  page.once('dialog', dialog => dialog.accept());
  await card.getByRole('button',{name:'Disconnect'}).click();
  await expect(input).toHaveValue('');
  expect(calls.slice(-2)).toEqual(['POST /api/v1/remarkable/check','DELETE /api/v1/remarkable']);
});

test('Norwegian dark theme at a narrow Desktop viewport', async ({page,request}) => {
  await login(page,request,{language:'nb-NO'});
  await setTheme(page,'timekeeper-dark');
  await fixture(page);
  await page.setViewportSize({width:390,height:844});
  const card = await open(page);
  const code = card.getByLabel('Engangskode',{exact:true});
  await expect(code).toBeVisible();
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  await expect(code).toBeInViewport({ratio:1});
  await expect(card.getByRole('button')).toBeInViewport({ratio:1});
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-pair-narrow.png',fullPage:true});
  await code.fill('unlinked');
  await code.press('Enter');
  await expect(card.getByRole('alert')).toContainText('Innstillinger → Generelt → Konto');
  await expect(code).toHaveValue('');
});

test('a lost pairing response followed by a failed refresh never resends the code', async ({page,request}) => {
  await login(page,request);
  const calls = await fixture(page);
  const card = await open(page);
  const actions = [];
  await page.route('**/api/v1/remarkable**', async route => {
    actions.push(route.request().method());
    return route.abort();
  }, {times:2});
  await card.getByLabel('One-time code', {exact:true}).fill('abcdefgh');
  await card.getByRole('button',{name:'Pair account'}).click();
  await expect(card.getByRole('alert')).toContainText('could not be confirmed');
  await expect(card.locator('input')).toHaveCount(0);
  await card.getByRole('button',{name:'Refresh status'}).click();
  await expect(card.getByLabel('One-time code', {exact:true})).toHaveValue('');
  expect(actions).toEqual(['POST','GET']);
  expect(calls).toEqual([]);
});

test('read-only sessions never see pairing or disconnect actions', async ({page,request}) => {
  await login(page,request,{readOnly:true});
  const calls = await fixture(page);
  const card = await open(page);
  await expect(card.locator('input,button,a')).toHaveCount(0);
  expect(calls).toEqual([]);
});

async function selectionFixture(page, {entry, failure} = {}) {
  const owner = (await (await browserRequest(page).get('/api/v1/auth/session')).json()).ownerId;
  const team = {id:randomUUID(), name:'Studio', kind:'FOLDER'};
  const grouped = entry || {id:randomUUID(), name:'Workshop.md', kind:'MARKDOWN'};
  const privateFile = {id:randomUUID(), name:'Private notes.md', kind:'MARKDOWN'};
  const child = {id:randomUUID(), name:'Research', kind:'FOLDER'};
  const writes = [];
  let rules = {included:entry ? [team.id] : [], excluded:[], paused:false};
  let version = 1;
  const tag = () => '"scope-' + version + '"';
  await page.route('**/api/v1/remarkable/selection**', async route => {
    const request = route.request(), params = new URL(request.url()).searchParams;
    const reply = (json, status = 200) => route.fulfill({status,json,headers:{
      'Cache-Control':'no-store', 'X-Timekeeper-Owner':Buffer.from(owner).toString('base64url'), ETag:tag()
    }});
    const writing = request.method() === 'PUT';
    if (writing || params.has('parentId') || params.has('offset')) expect(request.headers()['if-match']).toBe(tag());
    if (writing) {
      writes.push(request.postDataJSON());
      if (failure === 'stale') return reply({code:'STALE_VERSION'}, 412);
      if (failure === 'lost') return route.abort();
      rules = writes.at(-1);
      version++;
    }
    const focus = params.get('entryId');
    if (focus) expect(focus).toBe(grouped.id);
    const inside = focus || params.get('parentId') === team.id;
    const inherited = !!inside && rules.included.includes(team.id);
    const describe = (item, parent) => ({...item, inherited:parent,
      selected:rules.included.includes(item.id) || (parent && !rules.excluded.includes(item.id))});
    const second = params.get('offset') === '3';
    const items = focus ? [grouped] : !inside ? [team] : second
      ? [{id:randomUUID(), name:'Budget.md',kind:'MARKDOWN'}] : [child,grouped,privateFile];
    return reply({...rules, automaticWrites:false, ancestors:inside ? [describe(team,false)] : [],
      items:items.map(item => describe(item,inherited)), ...(inside && !focus && !second ? {nextOffset:3} : {})});
  });
  return {writes,team,grouped,privateFile};
}

test('choose a folder, review inherited pages, pin, exclude and pause without publishing', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  const calls = await fixture(page,true);
  const {writes,team,grouped,privateFile} = await selectionFixture(page);
  await (await open(page)).getByRole('link',{name:'Choose notes and folders'}).click();
  const card = page.locator('.remarkable-selection');
  await expect(card).toContainText('No notes or attachments are copied or deleted');
  const save = card.getByRole('button',{name:'Save selection'});
  await expect(save).toBeDisabled();
  await card.getByLabel('Include Studio').press('Space');
  await card.getByRole('button',{name:'Open folder Studio'}).press('Enter');
  await expect(card.getByLabel('Include Workshop.md')).toBeChecked();
  await expect(card.getByRole('navigation',{name:'Selection folder path'})).toBeFocused();
  await expect(card.getByLabel('Include Research')).toHaveAccessibleDescription('Included by folder. Includes new items.');
  await card.getByLabel('Include Private notes.md').uncheck();
  await card.getByRole('button',{name:'Keep on move (Workshop.md)'}).click();
  await card.getByRole('button',{name:'Next page'}).click();
  await expect(card.getByLabel('Include Budget.md')).toBeChecked();
  await card.getByRole('button',{name:'Previous page'}).click();
  await expect(card.getByLabel('Include Private notes.md')).not.toBeChecked();
  await expect(card).toContainText('Included by folder');
  await expect(card).toContainText('Excluded');
  await expect(card).toContainText('Included directly');
  await card.getByLabel('Pause this selection').check();
  expect(writes).toEqual([]);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-selection.png',fullPage:true});
  await save.click();
  await expect(card.getByRole('status')).toContainText('Selection saved');
  await expect(save).toBeDisabled();
  expect(writes).toEqual([{included:[team.id,grouped.id], excluded:[privateFile.id], paused:true}]);
  expect(calls).toEqual([]);
});

for (const failure of ['stale','lost']) test('retain selection draft after ' + failure + ' response', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true);
  const {writes} = await selectionFixture(page,{failure});
  await (await open(page)).getByRole('link',{name:'Choose notes and folders'}).click();
  const card = page.locator('.remarkable-selection');
  await card.getByLabel('Include Studio').check();
  await card.getByRole('button',{name:'Save selection'}).click();
  await expect(card.getByRole('alert')).toContainText('Your draft is still here');
  await expect(card.getByLabel('Include Studio')).toBeChecked();
  await expect(card.getByRole('button',{name:'Save selection'})).toBeDisabled();
  // The link dispatches hashchange asynchronously. Finish handling its prompt
  // before registering a listener for the separate reload confirmation.
  const [leave] = await Promise.all([
    page.waitForEvent('dialog').then(async dialog => {
      await dialog.dismiss();
      return dialog.message();
    }),
    card.getByRole('link',{name:'Back to reMarkable'}).click()
  ]);
  expect(leave).toBe('Discard unsaved account changes?');
  await expect(page).toHaveURL(/#account\/remarkable\/selection$/);
  await expect(card.getByLabel('Include Studio')).toBeChecked();
  const [reload] = await Promise.all([
    page.waitForEvent('dialog').then(async dialog => {
      await dialog.accept();
      return dialog.message();
    }),
    card.getByRole('button',{name:'Reload selection'}).click()
  ]);
  expect(reload).toBe(leave);
  await expect(card.getByLabel('Include Studio')).not.toBeChecked();
  expect(writes).toHaveLength(1);
});

test('a read-only user can review the selection in Norwegian on narrow Desktop', async ({page,request}) => {
  await login(page,request,{language:'nb-NO',readOnly:true});
  await fixture(page,true);
  const {writes} = await selectionFixture(page);
  await page.setViewportSize({width:390,height:844});
  await (await open(page)).getByRole('link',{name:'Velg notater og mapper'}).click();
  const card = page.locator('.remarkable-selection');
  await expect(card.getByLabel('Ta med Studio')).toBeDisabled();
  await card.getByRole('button',{name:'Åpne mappen Studio'}).click();
  await expect(card.getByLabel('Ta med Workshop.md')).toBeDisabled();
  await expect(card.getByLabel('Sett utvalget på pause')).toBeDisabled();
  await expect(card.getByRole('button',{name:'Lagre utvalg'})).toHaveCount(0);
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-selection-narrow.png',fullPage:true});
  expect(writes).toEqual([]);
});

test('the Notes action targets the stable ID and clearing an inherited note creates an exclusion', async ({page,request}) => {
  await login(page,request);
  const headers = {Authorization:'Bearer ' + process.env.TIMEKEEPER_WEB_TOKEN};
  const name = 'Workshop-' + randomUUID() + '.md';
  const response = await request.put('/api/v1/notes/files?' + new URLSearchParams({path:name}), {
    headers:{...headers,'Content-Type':'application/octet-stream','If-None-Match':'*'}, data:Buffer.from('Workshop notes')
  });
  expect(response.ok()).toBe(true);
  const {id} = await response.json();
  await fixture(page,true);
  const {writes,team} = await selectionFixture(page,{entry:{id,name,kind:'MARKDOWN'}});
  await page.locator('[data-tab=notes]').click();
  await noteEntry(page.locator('#notes-navigation'),name).click();
  await clickNoteAction(page,page.locator('#notes-panel'),'reMarkable selection');
  await expect(page).toHaveURL(new RegExp('#account/remarkable/selection/' + id + '$'));
  const card = page.locator('.remarkable-selection');
  await expect(card.getByLabel('Include ' + name)).toBeChecked();
  await card.getByLabel('Include ' + name).uncheck();
  await card.getByRole('button',{name:'Save selection'}).click();
  await expect(card.getByRole('status')).toContainText('Selection saved');
  expect(writes).toEqual([{included:[team.id], excluded:[id], paused:false}]);
  const read = await request.get('/api/v1/notes/entries/' + id,{headers});
  expect((await read.json()).path).toBe(name);
});
