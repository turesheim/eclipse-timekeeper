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

const progress = {phase:'NOT_SELECTED', selectionRevision:'a'.repeat(64), queued:0, review:0, blocked:0, canRequest:false,
  lastSuccess:null, problem:null, retryAt:null, issues:[]};

// Only the reMarkable APIs are simulated. No provider endpoints or real credentials are used.
async function fixture(page, paired = false, automaticWrites = false) {
  const owner = (await (await browserRequest(page).get('/api/v1/auth/session')).json()).ownerId;
  const state = {available:true, paired, reconnect:false, busy:false, automaticWrites,
    lastCheck:null, itemCount:null, schemaVersion:null, problem:null};
  const calls = [];
  await page.route('**/api/v1/remarkable**', async route => {
    const request = route.request(), method = request.method(), url = new URL(request.url());
    const reply = (body, status=200) => route.fulfill({status, json:body, headers:{
      'Cache-Control':'no-store','X-Timekeeper-Owner':Buffer.from(owner).toString('base64url'),
      ETag:'"pair-' + calls.length + '"'
    }});
    if (url.pathname.startsWith('/api/v1/remarkable/diagrams/')) return route.fallback();
    if (method === 'GET') return reply(url.pathname.endsWith('/sync') ? progress : state);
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

for (const [language,width,height,label] of [
  ['en-GB',1440,1000,'One-time code'], ['nb-NO',390,844,'Engangskode']
]) {
  test('packaged server offers pairing without administrator configuration in ' + language, async ({page,request}) => {
    await page.setViewportSize({width,height});
    await login(page,request,{language});
    if (width === 390) await setTheme(page,'timekeeper-dark');
    const card = await open(page);
    const settings = page.locator('#account-navigation').getByRole('link',{name:'reMarkable',exact:true});
    await expect(settings.locator('[aria-hidden=true]')).toHaveText('rM');
    await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
    await captureScreenshot(page,{path:'test-results/remarkable-default-' + language + '.png',fullPage:true});
    const reply = await browserRequest(page).get('/api/v1/remarkable');
    expect(await reply.json()).toMatchObject({available:true,paired:false,automaticWrites:false});
    const code = card.getByLabel(label,{exact:true});
    await expect(code).toHaveAttribute('type','password');
    await expect(code).toHaveAccessibleName(label);
    await expect(code).toHaveAttribute('autocomplete','one-time-code');
    await expect(code).toBeVisible();
    await expect(card.locator('button[type=submit]')).toBeVisible();
    await expect(card).not.toContainText('browser-chrome');
  });
}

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

async function selectionFixture(page, {entry, failure, inherited:byFolder = !!entry, paused = false,
  automaticWrites = false, automaticAvailable = automaticWrites, excludePrivate = false,
  selectionRevision = progress.selectionRevision} = {}) {
  const owner = (await (await browserRequest(page).get('/api/v1/auth/session')).json()).ownerId;
  const team = {id:randomUUID(), name:'Studio', kind:'FOLDER'};
  const grouped = entry || {id:randomUUID(), name:'Workshop.md', kind:'MARKDOWN'};
  const privateFile = {id:randomUUID(), name:'Private notes.md', kind:'MARKDOWN'};
  const child = {id:randomUUID(), name:'Research', kind:'FOLDER'};
  const writes = [];
  let rules = {included:byFolder ? [team.id] : [], excluded:excludePrivate ? [privateFile.id] : [], paused};
  let version = 1;
  const tag = () => '"scope-' + version + '"';
  await page.route('**/api/v1/remarkable/selection**', async route => {
    const request = route.request(), params = new URL(request.url()).searchParams;
    const reply = (json, status = 200) => route.fulfill({status,json,headers:{
      'Cache-Control':'no-store', 'X-Timekeeper-Owner':Buffer.from(owner).toString('base64url'), ETag:tag()
    }});
    const writing = request.method() === 'PUT';
    if (request.method() === 'POST') {
      expect(new URL(request.url()).pathname).toBe('/api/v1/remarkable/selection/' + grouped.id);
      expect(request.headers()['if-match']).toBe(tag());
      expect(request.postData()).toBeNull();
      writes.push(grouped.id);
      if (failure === 'stale') return reply({code:'STALE_VERSION'}, 412);
      rules = {...rules,included:[...rules.included,grouped.id]};
      version++;
      if (failure === 'lost') return route.abort();
    }
    if (writing || params.has('parentId') || params.has('offset')) expect(request.headers()['if-match']).toBe(tag());
    if (writing) {
      writes.push(request.postDataJSON());
      if (failure === 'stale') return reply({code:'STALE_VERSION'}, 412);
      if (failure === 'lost') return route.abort();
      rules = writes.at(-1);
      automaticWrites = rules.automatic ?? automaticWrites;
      version++;
    }
    const focus = request.method() === 'POST' ? grouped.id : params.get('entryId');
    if (focus) expect(focus).toBe(grouped.id);
    const inside = focus || params.get('parentId') === team.id;
    const inherited = !!inside && rules.included.includes(team.id);
    const describe = (item, parent) => ({...item, inherited:parent,
      selected:rules.included.includes(item.id) || (parent && !rules.excluded.includes(item.id))});
    const second = params.get('offset') === '3';
    const items = focus ? [grouped] : !inside ? [team] : second
      ? [{id:randomUUID(), name:'Budget.md',kind:'MARKDOWN'}] : [child,grouped,privateFile];
    return reply({...rules, automaticAvailable, automaticWrites, selectionRevision, ancestors:inside ? [describe(team,false)] : [],
      items:items.map(item => describe(item,inherited)), ...(inside && !focus && !second ? {nextOffset:3} : {})});
  });
  return {writes,team,grouped,privateFile,
    get paused() { return rules.paused; },
    get automaticWrites() { return automaticWrites; }};
}

test('choose a folder, review inherited pages, pin, exclude and pause without publishing', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  const calls = await fixture(page,true);
  const {writes,team,grouped,privateFile} = await selectionFixture(page);
  await (await open(page)).getByRole('link',{name:'Choose notes and folders'}).click();
  const card = page.locator('.remarkable-selection');
  await expect(card).toContainText('Saving only stores your selection');
  await expect(card.getByLabel('Sync changes automatically')).toBeHidden();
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
  await card.getByRole('switch',{name:'Enable synchronization when saved'}).uncheck();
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
  await progressFixture(page,{paused:true});
  const account = await open(page);
  await expect(account).toContainText('Synkronisering satt på pause');
  await expect(account.getByRole('switch')).toHaveCount(0);
  await account.getByRole('link',{name:'Velg notater og mapper'}).click();
  const card = page.locator('.remarkable-selection');
  await expect(card.getByLabel('Ta med Studio')).toBeDisabled();
  await card.getByRole('button',{name:'Åpne mappen Studio'}).click();
  await expect(card.getByLabel('Ta med Workshop.md')).toBeDisabled();
  await expect(card.getByRole('switch',{name:'Aktiver synkronisering ved lagring'})).toBeDisabled();
  await expect(card.getByRole('button',{name:'Lagre utvalg'})).toHaveCount(0);
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-selection-narrow.png',fullPage:true});
  expect(writes).toEqual([]);
});

async function openNote(page, request, {language='en-GB',name='Field notes.md', paired=true, readOnly=false,
  inherited=false, failure, paused=false, automaticWrites=false, content='Workshop notes'} = {}) {
  await login(page,request,{language,readOnly});
  if (language === 'nb-NO') await setTheme(page,'timekeeper-dark');
  const headers = {Authorization:'Bearer ' + process.env.TIMEKEEPER_WEB_TOKEN};
  const response = await request.put('/api/v1/notes/files?' + new URLSearchParams({path:name}), {
    headers:{...headers,'Content-Type':'application/octet-stream','If-None-Match':'*'}, data:Buffer.from(content)
  });
  expect(response.ok()).toBe(true);
  const {id} = await response.json();
  await fixture(page,paired,automaticWrites);
  const scope = await selectionFixture(page,{entry:{id,name,kind:'MARKDOWN'},inherited,failure,paused,automaticWrites});
  await page.locator('[data-tab=notes]').click();
  await noteEntry(page.locator('#notes-navigation'),name).click();
  const tools = language === 'en-GB' ? 'Note tools' : 'Notatverktøy';
  const trigger = page.locator('#notes-panel').getByRole('button',{name:tools,exact:true});
  await expect(trigger).toBeEnabled();
  return {...scope, id, headers, trigger, menu:page.getByRole('menu',{name:tools,exact:true})};
}

const ferryDiagram = [
  '~~~mermaid', 'flowchart LR', 'A[Harbour] --> B[Ferry]', 'B --> C[Cabin]', '~~~'
].join('\n');
const ferrySequence = [
  '~~~plantuml', '@startuml', 'participant "Field team" as A', 'participant "Ferry office" as B',
  'A -> B: Check crossings', 'B --> A: 10.45 to Øya', '@enduml', '~~~'
].join('\n');

test('diagram previews read a saved note without pairing and switch between literal fences', async ({page,request}) => {
  const roundTrip = [
    '~~~mermaid', 'flowchart LR',
    'port["Harbour"] --> lake["Lake crossing"] --> ridge["Ridge walk"]',
    'ridge --> wood["Forest trail"] --> beach["Beach"] --> hut["Cabin"]',
    'hut --> pier["East pier"] --> island["Øya"] --> ferry["Ferry back"] --> port',
    'check["Weather and tide report"] -.-> ridge',
    'check -.-> beach', 'check -.-> hut', 'check -.-> pier', '~~~'
  ].join('\n');
  const content = '---\nprivate: hidden\n---\n# Island trip\n\n' + [ferryDiagram,ferrySequence,roundTrip].join('\n\n');
  const {id,trigger,menu,writes} = await openNote(page,request,{name:'Island trip.md',content,paired:false,readOnly:true});
  await page.setViewportSize({width:1440,height:1000});
  const where = page.url();
  const calls = [];
  page.on('request', req => {
    if (req.url().endsWith('/remarkable/diagrams/' + id)) calls.push([req.method(),req.headers()['if-match']]);
  });
  await trigger.press('Enter');
  const item = menu.getByRole('menuitem',{name:'View diagrams'});
  await expect(item.locator('[aria-hidden=true]')).toHaveText('rM');
  await item.press('Enter');
  const dialog = page.getByRole('dialog',{name:/Diagrams in Island trip/});
  const selector = dialog.getByRole('combobox',{name:'Choose a diagram'});
  await expect(selector).toHaveValue('Mermaid · Line 3');
  await expect(dialog.getByRole('img')).toHaveJSProperty('complete',true);
  await expect(dialog.getByRole('button',{name:'Annotated'})).toHaveCount(0);
  await captureScreenshot(page,{path:'test-results/remarkable-diagrams-clean.png'});
  await selector.selectOption({index:1});
  await expect(dialog.getByRole('img')).toHaveJSProperty('complete',true);
  await captureScreenshot(page,{path:'test-results/remarkable-diagrams-sequence.png'});
  await dialog.getByRole('button',{name:'Source'}).press('Enter');
  await expect(dialog.getByRole('region')).toHaveText(ferrySequence);
  await expect(dialog).not.toContainText('private: hidden');
  await captureScreenshot(page,{path:'test-results/remarkable-diagrams-source.png'});
  await selector.selectOption({index:2});
  await dialog.getByRole('img').evaluate(image=>image.decode());
  await captureScreenshot(page,{path:'test-results/remarkable-diagrams-loop.png'});
  await dialog.getByRole('button',{name:'Source'}).press('Enter');
  await expect(dialog.getByRole('region')).toHaveText(roundTrip);
  expect(calls).toEqual([['GET',expect.stringMatching(/^".+"$/)]]);
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(trigger).toBeFocused();
  await expect(page).toHaveURL(where);
  expect(writes).toEqual([]);
});

// Use real server renderings from the saved note. Only the earlier page and its pen mark are simulated.
async function markedDiagram(page,id,{restored=false} = {}) {
  const calls = [];
  await page.route('**/api/v1/remarkable/diagrams/' + id, async route => {
    calls.push(route.request().method());
    const response = await route.fetch();
    expect(response.status()).toBe(200);
    const body = await response.json();
    const [current,old] = body.figures;
    const ink = await page.evaluate(async png => {
      const image = new Image();
      image.src = 'data:image/png;base64,' + png;
      await image.decode();
      const layer = document.createElement('canvas');
      layer.width = image.naturalWidth;
      layer.height = image.naturalHeight;
      const pen = layer.getContext('2d');
      pen.strokeStyle = '#aa331a';
      pen.lineWidth = 4;
      pen.beginPath();
      pen.ellipse(layer.width * .50, layer.height * .51, layer.width * .135, layer.height * .35, -.04, 0, Math.PI * 2);
      pen.stroke();
      return layer.toDataURL().split(',')[1];
    },old.diagram);
    const item = {...current,previous:old.diagram,previousSource:old.source,ink,page:2};
    await route.fulfill({response,json:{...body,restored,review:!restored,figures:[item]}});
  });
  return calls;
}

for (const [language,width,height,name,open,annotated,clean,previous] of [
  ['en-GB',1440,1000,'Travel plan.md','View diagrams','Annotated','Diagram','Previous'],
  ['nb-NO',390,844,'Reiseplan.md','Vis diagrammer','Med håndskrift','Diagram','Tidligere']
]) {
  test('diagram ink stays on the earlier rendering in ' + language, async ({page,request}) => {
    const restored = language === 'nb-NO';
    const content = ferryDiagram.replace('Ferry','Bus') + '\n\n' + ferryDiagram;
    const {id,trigger,menu,writes} = await openNote(page,request,{language,name,content,paired:!restored});
    await page.setViewportSize({width,height});
    const calls = await markedDiagram(page,id,{restored});
    await expect(page.locator('#notes-panel .markdown-mermaid-preview img').first()).toBeVisible();
    await trigger.press('Enter');
    await menu.getByRole('menuitem',{name:open}).press('Enter');
    const dialog = page.locator('dialog.remarkable-diagrams');
    const choose = label => dialog.getByRole('button',{name:label,exact:true});
    await expect(choose(annotated)).toHaveAttribute('aria-pressed','true');
    const images = dialog.getByRole('img');
    await expect(images).toHaveCount(3);
    await expect(images.last()).toHaveJSProperty('complete',true);
    const [now,old,ink] = await Promise.all([0,1,2].map(i => images.nth(i).boundingBox()));
    expect(old).toEqual(ink);
    expect(now).not.toEqual(ink);
    if (restored) {
      await expect(dialog).toContainText('gjenopprettet notatbok');
      await expect(dialog.getByRole('link')).toHaveCount(0);
    } else await expect(dialog.getByRole('link',{name:'Compare versions'})).toHaveAttribute('href','#account/remarkable/review/'+id);
    expect(await dialog.evaluate(d => d.scrollWidth <= d.clientWidth)).toBe(true);
    await captureScreenshot(page,{path:'test-results/remarkable-diagrams-ink-' + language + '.png'});
    expect((await new AxeBuilder({page}).include('.remarkable-diagrams').analyze()).violations).toEqual([]);
    await choose(clean).click();
    await expect(images).toHaveCount(1);
    const latest = await images.first().getAttribute('src');
    await choose(previous).click();
    await expect(images).toHaveCount(1);
    expect(await images.first().getAttribute('src')).not.toBe(latest);
    await choose(annotated).click();
    await expect(images).toHaveCount(3);
    expect(calls).toEqual(['GET']);
    expect(writes).toEqual([]);
    await page.keyboard.press('Escape');
    await expect(trigger).toBeFocused();
  });
}

test('diagram previews keep unsupported source inert and discard a stale result', async ({page,request}) => {
  const content = ferrySequence.replace('A -> B: Check crossings','!include https://example.invalid/never.puml');
  const outside = [];
  page.on('request', req => { if (req.url().includes('example.invalid/never')) outside.push(req.url()); });
  const {id,writes} = await openNote(page,request,{name:'Unknown drawing.md',content,paired:false});
  const panel = page.locator('#notes-panel');
  await clickNoteAction(page,panel,'View diagrams');
  const dialog = page.locator('dialog.remarkable-diagrams');
  await expect(dialog.getByRole('region')).toHaveText(content);
  await expect(dialog.getByRole('img')).toHaveCount(0);
  await expect(dialog).toContainText('unsupported syntax');
  await dialog.getByRole('button',{name:'Close'}).click();
  await page.route('**/api/v1/remarkable/diagrams/' + id, async route => {
    const response = await route.fetch();
    await route.fulfill({response,status:412,json:{code:'STALE_VERSION'}});
  });
  await clickNoteAction(page,panel,'View diagrams');
  await expect(dialog.getByRole('alert')).toContainText('saved note changed');
  await expect(dialog.getByRole('region')).toHaveCount(0);
  expect(outside).toEqual([]);
  expect(writes).toEqual([]);
});

for (const [language,width,height,name,sync,remove] of [
  ['en-GB',1440,1000,'Field notes.md','Sync with reMarkable','Remove from reMarkable'],
  ['nb-NO',390,844,'Feltnotater.md','Synkroniser med reMarkable','Fjern fra reMarkable']
]) {
  test('the note menu stays in Notes in ' + language, async ({page,request}) => {
    const {id,headers,trigger,menu,writes} = await openNote(page,request,{language,name});
    const {changes} = await progressFixture(page,{ready:true});
    await page.setViewportSize({width,height});
    await trigger.press('Enter');
    const item = menu.getByRole('menuitem',{name:sync,exact:true});
    const now = menu.getByRole('menuitem',{name:language === 'en-GB' ?
      'Sync now with reMarkable' : 'Synkroniser med reMarkable nå',exact:true});
    const stop = menu.getByRole('menuitem',{name:remove,exact:true});
    await expect(item).toBeVisible();
    await expect(now).toHaveCount(0);
    await expect(item.locator('[aria-hidden=true]')).toHaveText('rM');
    await expect(stop).toHaveCount(0);
    await item.scrollIntoViewIfNeeded();
    await captureScreenshot(page,{path:'test-results/remarkable-menu-' + language + '.png'});
    const where = page.url();
    page.once('dialog', dialog => dialog.accept());
    await item.press('Enter');
    await expect(page.locator('#notes-panel')).toContainText(language === 'en-GB' ?
      'Note queued for sync' : 'Notatet er lagt i kø');
    await expect(page).toHaveURL(where);
    expect(writes).toEqual([id]);
    await trigger.press('Enter');
    await expect(stop).toBeEnabled();
    await expect(now).toBeEnabled();
    await expect(now.locator('[aria-hidden=true]')).toHaveText('rM');
    await expect(stop.locator('[aria-hidden=true]')).toHaveText('rM');
    await expect(item).toHaveCount(0);
    await stop.scrollIntoViewIfNeeded();
    // WebKit rounds the intersection of the item and the scrolling menu to device pixels.
    expect(await stop.evaluate(button => {
      const item = button.getBoundingClientRect();
      const menu = button.closest('[role=menu]').getBoundingClientRect();
      return item.left >= Math.max(0,menu.left) && item.right <= Math.min(innerWidth,menu.right)
        && item.top >= Math.max(0,menu.top) && item.bottom <= Math.min(innerHeight,menu.bottom);
    })).toBe(true);
    await captureScreenshot(page,{path:'test-results/remarkable-remove-' + language + '.png'});
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await now.press('Space');
    await expect.poll(() => changes).toEqual([id]);
    await expect(page).toHaveURL(where);
    expect(writes).toEqual([id]);
    await trigger.press('Enter');
    await expect(stop).toBeEnabled();
    const [question] = await Promise.all([
      page.waitForEvent('dialog').then(async dialog => {
        await dialog.accept();
        return dialog.message();
      }),
      stop.press('Enter')
    ]);
    expect(question).toContain(language === 'en-GB' ? 'Both copies' : 'Begge kopiene');
    await expect(page.locator('#notes-panel')).toContainText(language === 'en-GB' ?
      'Sync stopped' : 'Synkroniseringen er stoppet');
    await expect(page).toHaveURL(where);
    expect(writes).toEqual([id,{included:[],excluded:[],paused:false}]);
    const read = await request.get('/api/v1/notes/entries/' + id,{headers});
    expect((await read.json()).path).toBe(name);
    await trigger.press('Enter');
    await expect(item).toBeEnabled();
    await expect(now).toHaveCount(0);
  });
}

test('returning to the open note after pairing keeps Note tools enabled', async ({page,request}) => {
  const {trigger,menu,writes} = await openNote(page,request,{name:'Return from pairing.md',paired:false,automaticWrites:true});
  const card = await open(page);
  const code = card.getByLabel('One-time code',{exact:true});
  await code.fill('abcdefgh');
  await code.press('Enter');
  await expect(card.getByRole('link',{name:'Choose notes and folders'})).toBeVisible();
  // Let the paired state and selection reach the editor while My Account still covers the workspace.
  const action = page.locator('#notes-panel [aria-label="Sync with reMarkable"]');
  await expect(action).toHaveJSProperty('hidden',false);
  await page.locator('[data-tab=notes]').click();
  await expect(page.locator('#notes-formatted')).toContainText('Workshop notes');
  await expect(trigger).toBeEnabled();
  await trigger.press('Enter');
  await expect(menu.getByRole('menuitem',{name:'Sync with reMarkable',exact:true})).toBeVisible();
  expect(writes).toEqual([]);
});

test('the note menu confirms recurring sync in place for a new selection', async ({page,request}) => {
  const {id,trigger,menu,writes} = await openNote(page,request,{name:'Trip log.md',automaticWrites:true});
  await trigger.press('Enter');
  const [question] = await Promise.all([
    page.waitForEvent('dialog').then(async dialog => {
      await dialog.accept();
      return dialog.message();
    }),
    menu.getByRole('menuitem',{name:'Sync with reMarkable'}).press('Enter')
  ]);
  expect(question).toContain('Automatically sync');
  expect(question).toContain('Trip log');
  await expect(page.locator('#notes-panel')).toContainText('This note syncs automatically with reMarkable');
  expect(writes).toEqual([id]);
});

test('Sync now in Notes cannot follow a new account selection', async ({page,request}) => {
  const {writes} = await openNote(page,request,{name:'Inherited.md',inherited:true});
  const {changes} = await progressFixture(page,{ready:true,selectionRevision:'b'.repeat(64)});
  const panel = page.locator('#notes-panel');
  await clickNoteAction(page,panel,'Sync now with reMarkable');
  await expect(panel.getByRole('alert')).toContainText('selection or sync status changed');
  expect(changes).toEqual([]);
  expect(writes).toEqual([]);
});

test('removing an inherited note preserves the paused folder and other notes', async ({page,request}) => {
  const {id,team,writes,trigger,menu} = await openNote(page,request,{name:'In the folder.md',inherited:true,paused:true});
  const panel = page.locator('#notes-panel');
  await trigger.press('Enter');
  await expect(menu.getByRole('menuitem',{name:'Sync now with reMarkable'})).toBeDisabled();
  await page.keyboard.press('Escape');
  await Promise.all([
    page.waitForEvent('dialog').then(dialog => dialog.dismiss()),
    clickNoteAction(page,panel,'Remove from reMarkable')
  ]);
  expect(writes).toEqual([]);
  page.once('dialog', dialog => dialog.accept());
  await clickNoteAction(page,panel,'Remove from reMarkable');
  await expect(panel).toContainText('Sync stopped');
  expect(writes).toEqual([{included:[team.id],excluded:[id],paused:true}]);
  await clickNoteAction(page,panel,'Sync with reMarkable');
  await expect(panel.getByRole('alert')).toContainText('paused');
  expect(writes).toHaveLength(1);
});

for (const failure of ['stale','lost']) {
  test('the note action rechecks a ' + failure + ' result without resending', async ({page,request}) => {
    const {id,trigger,menu,writes} = await openNote(page,request,{name:'Save-' + failure + '.md',failure});
    page.once('dialog', dialog => dialog.accept());
    await clickNoteAction(page,page.locator('#notes-panel'),'Sync with reMarkable');
    await expect(page.locator('#notes-panel').getByRole('alert')).toContainText(
      failure === 'stale' ? 'selection or sync status changed' : 'could not be confirmed');
    await trigger.click();
    await expect(menu.getByRole('menuitem',{name:failure === 'lost' ?
      'Remove from reMarkable' : 'Sync with reMarkable'})).toBeEnabled();
    expect(writes).toEqual([id]);
  });
}

for (const readOnly of [false,true]) {
  test('the note menu hides reMarkable when ' + (readOnly ? 'read-only' : 'unpaired'), async ({page,request}) => {
    const {trigger,menu,writes} = await openNote(page,request,
      {name:'Invisible-' + readOnly + '.md',paired:readOnly,readOnly});
    await trigger.click();
    await expect(menu).toBeVisible();
    await expect(menu.getByRole('menuitem',{name:/reMarkable/})).toHaveCount(0);
    expect(writes).toEqual([]);
  });
}

async function progressFixture(page, {failure, retry, paused, issue, ready, problem, selection,
  selectionRevision = progress.selectionRevision} = {}) {
  const owner = (await (await browserRequest(page).get('/api/v1/auth/session')).json()).ownerId;
  const first = {name:'Workshop',folder:false,entryId:randomUUID(),reason:'OVERLAP',comparison:true};
  const second = {...first, name:'Plans and measurements',entryId:randomUUID(),reason:'LAYOUT'};
  const last = {...first,name:'Drafts',folder:true,entryId:randomUUID(),reason:'LOCAL_DELETED',comparison:false};
  const changes = [];
  let version = 1;
  const tag = () => '"pass-' + version + '"';
  let state = {...progress, phase:'ATTENTION', queued:2, review:3, canRequest:true,
    lastSuccess:'2026-12-20T09:42:00Z', issues:[first,second], nextOffset:2};
  if (ready) state = {...progress,phase:'QUEUED',queued:1,canRequest:true,problem:problem ?? null};
  if (paused) state = {...progress, phase:'PAUSED'};
  if (issue) state = {...progress, phase:'ATTENTION', canRequest:true, review:1,
    issues:[{...first, ...issue, comparison:false}]};
  if (retry) state = {...progress, phase:'RETRYING', problem:'RATE_LIMITED', retryAt:'2026-12-20T10:30:00Z'};
  await page.route('**/api/v1/remarkable/sync**', async route => {
    const request = route.request(), params = new URL(request.url()).searchParams;
    const reply = (json, status = 200) => route.fulfill({status,json,headers:{
      'Cache-Control':'no-store', 'X-Timekeeper-Owner':Buffer.from(owner).toString('base64url'), ETag:tag()
    }});
    if (request.method() === 'POST') {
      expect(request.headers()['if-match']).toBe(tag());
      changes.push(params.get('entryId') ?? request.method());
      version++;
      state = {...progress, phase:'SYNCING'};
      if (failure === 'lost') return route.abort();
      if (failure === 'stale') return reply({code:'STALE_VERSION'},412);
      return reply({...state,selectionRevision});
    }
    if (params.has('offset')) {
      expect(request.headers()['if-match']).toBe(tag());
      expect(params.get('offset')).toBe('2');
      return reply({...state, selectionRevision, issues:[last], nextOffset:undefined});
    }
    if (selection) {
      const current = selection.paused ? {...progress,phase:'PAUSED'} : state;
      return reply({...current,selectionRevision,automaticWrites:selection.automaticWrites});
    }
    return reply({...state,selectionRevision});
  });
  return {changes, first, complete() {state = {...progress,phase:'UP_TO_DATE',canRequest:true};version++;}};
}

for (const [language,width,height,include,save,saved,action,running,done] of [
  ['en-GB',1440,1000,'Include Studio','Save selection','Selection saved','Sync now','Synchronizing','Up to date in the cloud'],
  ['nb-NO',390,844,'Ta med Studio','Lagre utvalg','Utvalget er lagret','Synkroniser nå','Synkroniserer','Oppdatert i skyen']
]) {
  test('account switch resumes and pauses the saved selection in ' + language, async ({page,request}) => {
    await page.setViewportSize({width,height});
    await login(page,request,{language});
    const narrow = width === 390;
    if (narrow) await setTheme(page,'timekeeper-dark');
    await fixture(page,true,true);
    const selection = await selectionFixture(page,{inherited:true,excludePrivate:true,paused:true,
      automaticAvailable:true,automaticWrites:!narrow});
    const {changes} = await progressFixture(page,{selection,ready:true});
    const panel = (await open(page)).locator('.remarkable-progress');
    const sync = panel.getByRole('button',{name:action,exact:true});
    const toggle = panel.getByRole('switch',{name:narrow ? 'Synkronisering' : 'Synchronization',exact:true});
    const paused = narrow ? 'Synkronisering satt på pause' : 'Sync paused';
    await expect(panel).toContainText(paused);
    await expect(sync).toBeDisabled();
    await panel.scrollIntoViewIfNeeded();
    await captureScreenshot(page,{path:'test-results/remarkable-paused-' + language + '.png',fullPage:true});
    await expect(toggle).toBeVisible();
    await expect(toggle).not.toBeChecked();
    await toggle.press('Space');
    await expect(sync).toBeEnabled();
    await expect(panel).toContainText(narrow ? 'Klar til å synkronisere' : 'Waiting to sync');
    await expect(toggle).toBeChecked();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
    await captureScreenshot(page,{path:'test-results/remarkable-resumed-' + language + '.png',fullPage:true});
    await toggle.click();
    await expect(panel).toContainText(paused);
    await expect(toggle).not.toBeChecked();
    await expect(sync).toBeDisabled();
    const rules = {included:[selection.team.id],excluded:[selection.privateFile.id]};
    expect(selection.writes).toEqual([{...rules,paused:false},{...rules,paused:true}]);
    expect(changes).toEqual([]);
  });

  test('automatic selection can be paused or switched to manual in ' + language, async ({page,request}) => {
    await page.setViewportSize({width,height});
    await login(page,request,{language});
    const narrow = width === 390;
    if (narrow) await setTheme(page,'timekeeper-dark');
    await fixture(page,true,true);
    const {team,writes} = await selectionFixture(page,{automaticWrites:true});
    await (await open(page)).locator('a[href="#account/remarkable/selection"]').click();
    const card = page.locator('.remarkable-selection');
    const auto = card.getByRole('switch',{name:narrow ? 'Synkroniser endringer automatisk' : 'Sync changes automatically'});
    const active = card.getByRole('switch',{name:narrow ? 'Aktiver synkronisering ved lagring' : 'Enable synchronization when saved'});
    const submit = card.getByRole('button',{name:save});
    await expect(auto).toBeChecked();
    await expect(submit).toBeDisabled();
    await card.getByLabel(include,{exact:true}).check();
    await active.uncheck();
    await expect(card).toContainText(narrow ? 'Synkronisering satt på pause' : 'Sync paused');
    await expect(auto).toBeChecked();
    await active.check();
    const {changes} = await progressFixture(page,{ready:true});
    await submit.click();
    await expect(card.getByRole('status')).toContainText(saved);
    expect(writes).toEqual([{included:[team.id],excluded:[],paused:false,automatic:true}]);
    await expect(card.locator('.remarkable-progress')).toHaveAttribute('aria-busy','false');
    await auto.scrollIntoViewIfNeeded();
    await captureScreenshot(page,{path:'test-results/remarkable-automatic-' + language + '.png',fullPage:true});
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
    await auto.press('Space');
    await expect(card).toContainText(narrow ? 'Når du lagrer, lagres bare utvalget' : 'Saving only stores your selection');
    await expect(card.getByRole('button',{name:action,exact:true})).toBeDisabled();
    await submit.click();
    await expect(submit).toBeDisabled();
    await expect(card.getByRole('button',{name:action,exact:true})).toBeEnabled();
    expect(writes.at(-1)).toEqual({included:[team.id],excluded:[],paused:false,automatic:false});
    expect(changes).toEqual([]);
  });

  test('manual document sync sends only a confirmed, saved selection in ' + language, async ({page,request}) => {
    await page.setViewportSize({width,height});
    await login(page,request,{language});
    if (width === 390) await setTheme(page,'timekeeper-dark');
    await fixture(page,true);
    const {team,writes} = await selectionFixture(page);
    await (await open(page)).locator('a[href="#account/remarkable/selection"]').click();
    const card = page.locator('.remarkable-selection');
    await card.getByLabel(include,{exact:true}).check();
    const {changes,complete} = await progressFixture(page,{ready:true});
    await card.getByRole('button',{name:save}).click();
    await expect(card.getByRole('status')).toContainText(saved);
    expect(writes).toEqual([{included:[team.id],excluded:[],paused:false}]);
    expect(changes).toEqual([]);
    const panel = card.locator('.remarkable-progress');
    if (await panel.count()) await expect(panel).toHaveAttribute('aria-busy','false');
    await card.evaluate(element => element.scrollIntoView({block:'end',behavior:'instant'}));
    await captureScreenshot(page,{path:'test-results/remarkable-manual-' + language + '.png',fullPage:true});
    const sync = card.getByRole('button',{name:action,exact:true});
    await expect(sync).toBeEnabled();
    await expect(sync).toBeInViewport({ratio:1});
    expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
    await card.getByLabel(include,{exact:true}).uncheck();
    await expect(sync).toBeDisabled();
    await card.getByLabel(include,{exact:true}).check();
    page.once('dialog', async dialog => {
      expect(dialog.message()).toContain('Dagsverk');
      await dialog.dismiss();
    });
    await sync.press('Enter');
    expect(changes).toEqual([]);
    page.once('dialog',dialog => dialog.accept());
    await sync.press('Enter');
    await expect(panel).toContainText(running);
    await expect(sync).toBeDisabled();
    complete();
    await expect(panel).toContainText(done,{timeout:15000});
    expect(changes).toEqual(['POST']);
  });
}

test('a newer selection in another session cannot be sent from the older editor', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true);
  const entry = {id:randomUUID(),name:'Workshop.md',kind:'MARKDOWN'};
  await selectionFixture(page,{entry});
  await progressFixture(page,{ready:true});
  await (await open(page)).getByRole('link',{name:'Choose notes and folders'}).click();
  const card = page.locator('.remarkable-selection');
  const sync = card.getByRole('button',{name:'Sync now'});
  await expect(sync).toBeEnabled();
  const selectionRevision = 'b'.repeat(64);
  const {changes} = await progressFixture(page,{ready:true,selectionRevision});
  await card.getByRole('button',{name:'Refresh status'}).click();
  await expect(sync).toBeDisabled();
  await expect(card.getByRole('alert')).toContainText('selection changed');
  await expect(card.getByLabel('Include Studio')).toBeChecked();
  await selectionFixture(page,{entry,selectionRevision});
  await card.getByRole('button',{name:'Reload selection'}).click();
  await expect(sync).toBeEnabled();
  expect(changes).toEqual([]);
});

for (const [language,problem,explanation,refresh,done] of [
  ['en-GB','UNSUPPORTED','can’t update this cloud format','Refresh status','Up to date in the cloud'],
  ['nb-NO','UNCERTAIN','kunne ikke bekrefte oppdateringen i skyen','Oppdater status','Oppdatert i skyen']
]) test('manual sync explains an interrupted pass after backoff in ' + language, async ({page,request}) => {
  await page.setViewportSize(language === 'en-GB' ? {width:1440,height:1000} : {width:390,height:844});
  await login(page,request,{language});
  await fixture(page,true);
  const {changes,complete} = await progressFixture(page,{ready:true,problem});
  const panel = (await open(page)).locator('.remarkable-progress');
  await expect(panel).toContainText(explanation);
  await expect(panel).not.toContainText(problem);
  await panel.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await captureScreenshot(page,{path:'test-results/remarkable-interrupted-' + language + '.png',fullPage:true});
  complete();
  await panel.getByRole('button',{name:refresh}).click();
  await expect(panel).toContainText(done);
  await expect(panel).not.toContainText(explanation);
  expect(changes).toEqual([]);
});

test('manual sync replaces the connected badge after the provider rejects the device', async ({page,request}) => {
  await login(page,request);
  const calls = await fixture(page,true);
  await progressFixture(page,{ready:true});
  const card = await open(page);
  const panel = card.locator('.remarkable-progress');
  await expect(panel).toContainText('Ready to sync');
  const {ownerId} = await (await browserRequest(page).get('/api/v1/auth/session')).json();
  const reads = [];
  await page.route('**/api/v1/remarkable**', route => {
    const req = route.request();
    const name = new URL(req.url()).pathname.split('/').at(-1);
    reads.push(req.method() + ' ' + name);
    const rejected = name === 'sync';
    const json = rejected ? {code:'REMARKABLE_RECONNECT'} : {
      available:true,paired:true,reconnect:true,busy:false,automaticWrites:false,
      lastCheck:null,itemCount:null,schemaVersion:null,problem:'RECONNECT'
    };
    return route.fulfill({status:rejected ? 409 : 200,json, headers:{
      'Cache-Control':'no-store','X-Timekeeper-Owner':Buffer.from(ownerId).toString('base64url'),ETag:'"revoked"'
    }});
  });
  await panel.getByRole('button',{name:'Refresh status'}).click();
  await expect(card.locator('.remarkable-status')).toHaveText('Reconnect required');
  await expect(card.getByRole('alert')).toContainText('Pair again with a new code');
  await expect(card.getByLabel('One-time code',{exact:true})).toHaveValue('');
  await expect(card.getByRole('button',{name:'Sync now'})).toHaveCount(0);
  expect(reads).toEqual(['GET sync','GET remarkable']);
  expect(calls).toEqual([]);
});

test('manual sync is unavailable to a read-only session with a paired account', async ({page,request}) => {
  await login(page,request,{readOnly:true});
  await fixture(page,true);
  const {changes} = await progressFixture(page,{ready:true});
  const card = await open(page);
  await expect(card).toContainText('Ready to sync');
  await expect(card.getByRole('button',{name:'Sync now'})).toHaveCount(0);
  expect(changes).toEqual([]);
});

test('a replacement code blocks manual sync until cleared', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true);
  const {changes} = await progressFixture(page,{ready:true});
  const card = await open(page);
  const sync = card.getByRole('button',{name:'Sync now'});
  const code = card.getByLabel('One-time code',{exact:true});
  await expect(sync).toBeEnabled();
  await card.locator('.remarkable-pair summary').click();
  await code.fill('abcdefgh');
  await expect(sync).toBeDisabled();
  await code.clear();
  await expect(sync).toBeEnabled();
  expect(changes).toEqual([]);
});

test('cloud progress, review pagination and a keyboard Sync now request use the current status', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  await fixture(page,true,true);
  const {changes,first,complete} = await progressFixture(page);
  const card = (await open(page)).locator('.remarkable-progress');
  await expect(card).toContainText('2 queued · 3 to review');
  await expect(card).toContainText('Last successful sync with the cloud');
  await expect(card.getByRole('link',{name:'Compare versions of Workshop'})).toHaveAttribute('href',
    '#account/remarkable/review/' + first.entryId);
  await card.getByRole('button',{name:'Show more items'}).press('Enter');
  await expect(card.getByRole('listitem').last()).toBeFocused();
  await expect(card).toContainText('Restore it there');
  await expect(card).toContainText('handwriting or images');
  await expect(card).not.toContainText(first.entryId);
  await expect(card).not.toContainText('OVERLAP');
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await card.getByRole('button',{name:'Sync now'}).focus();
  await page.evaluate(() => window.scrollTo({top:0,behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-progress.png',fullPage:true});
  expect(changes).toEqual([]);
  const sync = card.getByRole('button',{name:'Sync now'});
  await sync.press('Enter');
  await expect(card).toContainText('Synchronizing');
  await expect(sync).toBeDisabled();
  complete();
  await card.getByRole('button',{name:'Refresh status'}).click();
  await expect(card).toContainText('Up to date in the cloud');
  await expect(card.getByRole('listitem')).toHaveCount(0);
  await expect(sync).toBeEnabled();
  expect(changes).toEqual(['POST']);
});

for (const failure of ['lost','stale']) test('refresh after ' + failure + ' sync response never repeats a request',
  async ({page,request}) => {
    await login(page,request);
    await fixture(page,true,true);
    const {changes} = await progressFixture(page,{failure});
    const card = (await open(page)).locator('.remarkable-progress');
    await card.getByRole('button',{name:'Sync now'}).click();
    await expect(card.getByRole('alert')).toContainText(failure === 'lost' ? 'could not be confirmed' : 'status changed');
    await expect(card).toContainText('Synchronizing');
    await expect(card.getByRole('button',{name:'Sync now'})).toBeDisabled();
    expect(changes).toEqual(['POST']);
  });

for (const [scenario, issue, warnings, capture] of [
  ['a linked PNG', {name:'Route', reason:'ATTACHMENT'},
    ['Could not add the linked PNG','Kunne ikke legge til den lenkede PNG-filen'], 'attachment'],
  ['an excluded child', {name:'Quay', folder:true, reason:'EXCLUDED_CHILD'},
    ['could affect items outside your selection','kan det påvirke innhold utenfor utvalget ditt'], 'excluded-child']
]) for (const [language, width, warning, link, refresh, current] of [
  ['en-GB',1440,warnings[0],'Review selection for ','Refresh status','Up to date in the cloud'],
  ['nb-NO',390,warnings[1],'Utvalg for ','Oppdater status','Oppdatert i skyen']
]) test(scenario + ' warning clears after the next sync in ' + language, async ({page,request}) => {
  await page.setViewportSize({width,height:width === 390 ? 844 : 1000});
  await login(page,request,{language});
  await fixture(page,true,true);
  const {changes,first,complete} = await progressFixture(page,{issue});
  const card = (await open(page)).locator('.remarkable-progress');
  await expect(card).toContainText(warning);
  await expect(card.getByRole('link',{name:link + issue.name})).toHaveAttribute('href',
    '#account/remarkable/selection/' + first.entryId);
  await expect(card).not.toContainText(issue.reason);
  await expect(card.getByRole('link')).toHaveCount(1);
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-' + capture + '-' + language + '.png',fullPage:true});
  complete();
  await card.getByRole('button',{name:refresh}).press('Enter');
  await expect(card).toContainText(current);
  await expect(card.getByRole('listitem')).toHaveCount(0);
  expect(changes).toEqual([]);
});

test('read-only Norwegian progress explains a provider delay on a narrow Desktop', async ({page,request}) => {
  await login(page,request,{language:'nb-NO',readOnly:true});
  await setTheme(page,'timekeeper-dark');
  await page.setViewportSize({width:390,height:844});
  await fixture(page,true,true);
  const {changes} = await progressFixture(page,{retry:true});
  const card = (await open(page)).locator('.remarkable-progress');
  await expect(card).toContainText('reMarkable har bedt oss vente');
  await expect(card.getByRole('button',{name:'Synkroniser nå'})).toHaveCount(0);
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-progress-narrow.png',fullPage:true});
  expect(changes).toEqual([]);
});

test('the account switch never resumes newer rules or retries an uncertain change', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true,true);
  const newer = await selectionFixture(page,{inherited:true,paused:true,selectionRevision:'b'.repeat(64)});
  const {changes} = await progressFixture(page,{paused:true});
  const panel = (await open(page)).locator('.remarkable-progress');
  const toggle = panel.getByRole('switch');
  await toggle.click();
  await expect(panel.getByRole('alert')).toContainText('selection or sync status changed');
  await expect(toggle).toBeEnabled();
  expect(newer.writes).toEqual([]);
  const uncertain = await selectionFixture(page,{inherited:true,paused:true,failure:'lost'});
  await toggle.click();
  await expect(panel.getByRole('alert')).toContainText('could not be confirmed');
  await expect(panel).toContainText('Sync paused');
  await expect(toggle).not.toBeChecked();
  expect(uncertain.writes).toHaveLength(1);
  expect(changes).toEqual([]);
});

test('paused selection and an unsaved Notes choice cannot start a pass', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true,true);
  const paused = await progressFixture(page,{paused:true});
  const account = await open(page);
  await expect(account.locator('.remarkable-progress')).toContainText('Sync paused');
  await expect(account.getByRole('button',{name:'Sync now'})).toBeDisabled();
  const {first,changes} = await progressFixture(page);
  await selectionFixture(page,{entry:{id:first.entryId,name:first.name,kind:'MARKDOWN'},automaticWrites:true});
  await page.evaluate(id => {location.hash = '#account/remarkable/selection/' + id;},first.entryId);
  const card = page.locator('.remarkable-selection');
  const sync = card.getByRole('button',{name:'Sync now'});
  await expect(sync).toBeEnabled();
  await card.getByLabel('Include Workshop').uncheck();
  await expect(sync).toBeDisabled();
  await card.getByLabel('Include Workshop').check();
  await sync.click();
  await expect(card.locator('.remarkable-progress')).toContainText('Synchronizing');
  expect(changes).toEqual(['POST']);
  expect(paused.changes).toEqual([]);
});

async function reviewFixture(page, {failure,layout = false,offline = false,graphic = false,changes,versions,
  unchangedGraphics = false} = {}) {
  const {ownerId} = await (await browserRequest(page).get('/api/v1/auth/session')).json();
  const {first} = await progressFixture(page);
  const path = '/api/v1/remarkable/reviews/' + first.entryId;
  const calls = [];
  let version = 1;
  const tag = () => '"review-' + version + '"';
  const headers = () => ({'Cache-Control':'no-store','X-Timekeeper-Owner':Buffer.from(ownerId).toString('base64url'),ETag:tag()});
  const panel = await page.evaluate(() => {
    // A synthetic inert PNG, used only to exercise panel rendering and paging.
    const canvas = document.createElement('canvas');
    canvas.width = 260;
    canvas.height = 56;
    const draw = canvas.getContext('2d');
    draw.lineWidth = 3;
    draw.lineCap = 'round';
    draw.strokeStyle = '#176653';
    draw.beginPath();
    draw.moveTo(15,35);
    draw.bezierCurveTo(50,42,62,4,74,20);
    draw.bezierCurveTo(87,54,129,2,138,26);
    draw.bezierCurveTo(165,54,183,8,218,32);
    draw.stroke();
    return canvas.toDataURL('image/png').split(',')[1];
  });
  const panels = {pages:layout ? 2 : 1, unavailable:false, panels:[]};
  await page.route('**' + path + '**', async route => {
    const request = route.request(), url = new URL(request.url());
    if (request.method() !== 'GET' || url.search) expect(request.headers()['if-match']).toBe(tag());
    const reply = (json,status = 200) => route.fulfill({status,json,headers:headers()});
    if (url.pathname.endsWith('/archive')) {
      const copy = url.searchParams.get('copy');
      calls.push(copy);
      return route.fulfill({status:200,body:Buffer.from('native fixture'),headers:headers(),contentType:'application/octet-stream'});
    }
    if (request.method() === 'PUT') {
      const decision = request.postDataJSON();
      calls.push(decision);
      if (failure && calls.filter(call => call.choice).length === 1) {
        if (failure === 'unsafe') return reply({code:'REMARKABLE_UNSAFE'},422);
        version++;
        if (failure === 'lost') return route.abort();
        return reply({code:'STALE_VERSION'},412);
      }
      return reply({choice:decision.choice,stopped:decision.localOnly,
        copyName:decision.choice === 'BOTH' ? 'Workshop (reMarkable).rmdoc' : null});
    }
    const index = Number(url.searchParams.get('page'));
    const attached = versions?.detachedPage == null ? null
      : {...panels,panels:index === versions.detachedPage ? [panel] : []};
    return reply({name:layout ? 'Plan.md' : 'Workshop.md',reason:layout ? 'LAYOUT' : 'OVERLAP',
      common:'# Workshop\nMeet at 10:00\n- [ ] Bring plans',
      local:'# Workshop\nMeet at 11:00\n- [ ] Bring plans',
      cloud:'# Workshop\nMeet at ' + (version === 1 ? '14:00' : '16:00') + '\n- [ ] Bring plans',
      ...versions,
      canUseLocal:!layout && !offline,canUseCloud:!offline && !changes && (!layout || unchangedGraphics),
      online:!offline,updated:version > 1,page:index,
      graphicChanges:changes && [{page:1,kind:version === 1 ? changes : 'MISSING'}],
      localLayout:graphic && index === 1 ? {...panels,unavailable:version > 1,panels:version > 1 ? [] : [panel]} : undefined,
      originalLayout:attached ?? (changes && index ? {...panels,panels:[panel]} : panels),
      cloudLayout:attached ?? (changes ? {...panels,panels:index && version === 1 ? [panel] : []}
        : layout ? {...panels,panels:index ? [] : [panel],unavailable:index === 1} : panels)});
  });
  const account = await open(page);
  await account.locator('a[href="#account/remarkable/review/' + first.entryId + '"]').click();
  const card = page.locator('.remarkable-review');
  await expect(card.getByRole('heading',{level:2})).toContainText(layout ? 'Plan.md' : 'Workshop.md');
  return {card,calls};
}

for (const language of ['en-GB','nb-NO']) test('merge notebook changes by paragraph in ' + language, async ({page,request}) => {
  const narrow = language === 'nb-NO';
  await page.setViewportSize(narrow ? {width:390,height:844} : {width:1440,height:1000});
  await login(page,request,{language});
  if (narrow) await setTheme(page,'timekeeper-dark');
  await fixture(page,true,true);
  const versions = {
    common:'# Workshop\nMeet at 10:00\nStudio\n- [ ] Bring plans\n\nCoffee\n',
    local:'# Workshop\nMeet at 11:00\nMain hall\n- [ ] Bring plans\n\nTea\n',
    cloud:'# Workshop\nMeet at 14:00\nPier\n- [x] Bring plans\n\nCoffee\n'
  };
  const {card,calls} = await reviewFixture(page,{versions});
  const changes = card.getByRole('group',{name:narrow ? /^Endring / : /^Change /});
  await expect(changes).toHaveCount(4);
  const comparison = changes.first().getByRole('region');
  await expect(comparison.locator('[data-diff=removed]')).toContainText('Meet at 11:00');
  await expect(comparison.locator('[data-diff=added]')).toContainText('Meet at 14:00');
  await expect(comparison.locator('[data-diff=context]')).toContainText('# Workshop');
  const use = (index,name) => changes.nth(index).getByRole('button',{name,exact:true});
  const cloud = narrow ? 'Bruk reMarkable' : 'Use reMarkable';
  const local = narrow ? 'Bruk Dagsverk' : 'Use Dagsverk';
  const apply = card.getByRole('button',{name:narrow ? 'Bruk valget' : 'Apply decision',exact:true});
  const draft = card.getByLabel(narrow ? 'Sammenslått tekst' : 'Merged text');
  await expect(use(2,cloud)).toHaveAttribute('aria-pressed','true');
  await expect(use(3,local)).toHaveAttribute('aria-pressed','true');
  await use(0,cloud).press('Space');
  await expect(apply).toBeDisabled();
  const whole = card.getByRole('radio',{name:narrow ? 'Bruk Dagsverk-versjonen i begge appene' : 'Use the Dagsverk version in both apps'});
  const merge = card.getByRole('radio',{name:narrow ? 'Slå sammen teksten selv' : 'Merge the text myself'});
  await whole.press('Space');
  await expect(apply).toBeEnabled();
  await card.evaluate(element => element.scrollIntoView({block:'start',behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-whole-' + language + '.png',fullPage:true});
  await expect(draft).toBeHidden();
  await expect(changes.getByRole('button')).toHaveCount(0);
  await expect(card).toContainText(narrow ? 'hele versjonen fra Dagsverk' : 'entire Dagsverk version');
  await merge.press('Space');
  await expect(draft).toBeFocused();
  await expect(use(0,cloud)).toHaveAttribute('aria-pressed','true');
  await expect(apply).toBeDisabled();
  await use(1,narrow ? 'Ta med begge' : 'Include both').press('Enter');
  await expect(draft).toHaveValue('# Workshop\nMeet at 14:00\nMain hall\nPier\n- [x] Bring plans\n\nTea\n');
  await use(1,local).click();
  const text = '# Workshop\nMeet at 14:00\nMain hall\n- [x] Bring plans\n\nTea\n';
  await expect(draft).toHaveValue(text);
  await expect(apply).toBeEnabled();
  await card.evaluate(element => element.scrollIntoView({block:'start',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-merge-' + language + '.png',fullPage:true});
  await draft.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-draft-' + language + '.png',fullPage:true});
  await draft.fill(text + 'Personal draft');
  await expect(use(1,cloud)).toBeDisabled();
  await whole.check();
  await expect(draft).toBeHidden();
  page.once('dialog',dialog => dialog.dismiss());
  await apply.click();
  expect(calls).toEqual([]);
  await merge.check();
  await expect(draft).toHaveValue(text + 'Personal draft');
  await expect(use(1,cloud)).toBeDisabled();
  const start = card.getByRole('button',{name:narrow ? 'Begynn på nytt med linjevalg' : 'Start over with line choices'});
  page.once('dialog',dialog => dialog.dismiss());
  await start.click();
  await expect(draft).toHaveValue(text + 'Personal draft');
  page.once('dialog',dialog => dialog.accept());
  await start.click();
  await expect(apply).toBeDisabled();
  await use(0,cloud).click();
  await use(1,local).click();
  await apply.click();
  await expect(card.getByRole('status')).toContainText(narrow ? 'Valget er lagret' : 'Decision saved');
  expect(calls).toEqual([{choice:'MERGE',text}]);
});

for (const [choice,label] of [
  ['LOCAL','Use the Dagsverk version in both apps'],
  ['CLOUD','Use the reMarkable version in both apps']
]) test('choose the complete ' + choice + ' version and keep syncing', async ({page,request}) => {
  await login(page,request);
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page);
  await card.getByRole('radio',{name:label,exact:true}).check();
  await expect(card).toContainText('entire ' + (choice === 'LOCAL' ? 'Dagsverk' : 'reMarkable') + ' version');
  await expect(card).not.toContainText('left to review');
  await expect(card.getByText(/Keeping both adds/)).toBeHidden();
  await card.getByRole('button',{name:'Apply decision',exact:true}).click();
  await expect(card.getByRole('status')).toContainText('Decision saved');
  expect(calls).toEqual([{choice}]);
});

test('a stale comparison keeps the merge draft, fetches new text and requires a new choice', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{failure:'stale'});
  const pending = page.waitForEvent('download');
  await card.getByRole('button',{name:'Notebook at conflict'}).click();
  expect((await pending).suggestedFilename()).toBe('notebook-retained.rmdoc');
  const merge = card.getByRole('radio',{name:'Merge the text myself'});
  const submit = card.getByRole('button',{name:'Apply decision'});
  const draft = card.getByLabel('Merged text');
  await expect(submit).toBeDisabled();
  await merge.press('Space');
  await expect(draft).toBeFocused();
  const text = '# Workshop\nMeet at 15:00\n- [ ] Bring plans';
  await draft.fill(text);
  await submit.press('Enter');
  await expect(card.getByRole('alert')).toContainText('Your draft is still here');
  await expect(card.getByRole('region',{name:'reMarkable',exact:true})).toContainText('16:00');
  await expect(draft).toHaveValue(text);
  await expect(draft).toHaveAttribute('readonly','');
  await expect(submit).toBeDisabled();
  const dismissed = page.waitForEvent('dialog').then(dialog => dialog.dismiss());
  await card.getByRole('link',{name:'Back to reMarkable'}).click();
  await dismissed;
  await expect(page).toHaveURL(/#account\/remarkable\/review\//);
  await merge.check();
  await expect(draft).toHaveValue(text);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await card.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-review.png',fullPage:true});
  await submit.click();
  await expect(card.getByRole('status')).toContainText('Decision saved');
  expect(calls).toEqual(['retained',{choice:'MERGE',text},{choice:'MERGE',text}]);
});

test('keep an annotated graphic while merging the surrounding text', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1580});
  await login(page,request);
  await fixture(page,true,true);
  const common = '# Crossing\nMeet at 11\n\n| Pier | Boat |\n| --- | --- |\n| East | Blue |';
  const local = common.replace('11','12').replace('Blue','Red');
  const {card,calls} = await reviewFixture(page,{layout:true,unchangedGraphics:true,failure:'unsafe',
    versions:{common,local,cloud:common}});
  await expect(card).toContainText('The reMarkable version can be kept as it is');
  const changes = card.getByRole('group',{name:/^Change /});
  await expect(changes).toHaveCount(2);
  await expect(changes.locator('[aria-pressed=true]')).toHaveCount(0);
  const apply = card.getByRole('button',{name:'Apply decision'});
  const draft = card.getByLabel('Merged text');
  await changes.first().getByRole('button',{name:'Use Dagsverk'}).press('Space');
  await expect(apply).toBeDisabled();
  await changes.last().getByRole('button',{name:'Use reMarkable'}).press('Enter');
  await captureScreenshot(page,{path:'test-results/remarkable-keep-graphic.png'});
  await changes.last().getByRole('button',{name:'Use Dagsverk'}).press('Enter');
  await apply.click();
  await expect(card.getByRole('alert')).toContainText('Keep the reMarkable diagram or table source intact');
  await expect(card.getByRole('button',{name:'Save text and stop syncing this note'})).toBeEnabled();
  await expect(draft).toHaveValue(local);
  await changes.last().getByRole('button',{name:'Use reMarkable'}).press('Enter');
  const combined = common.replace('11','12');
  await expect(draft).toHaveValue(combined);
  await expect(apply).toBeEnabled();
  await apply.click();
  await expect(card.getByRole('status')).toContainText('Decision saved');
  expect(calls).toEqual([{choice:'MERGE',text:local},{choice:'MERGE',text:combined}]);
});

test('follow a deleted paragraph to the affected page and accept the notebook on narrow Norwegian Desktop', async ({page,request}) => {
  await login(page,request,{language:'nb-NO'});
  await setTheme(page,'timekeeper-dark');
  await page.setViewportSize({width:390,height:844});
  await fixture(page,true,true);
  const common = '# Fjordtur\n\nRute\n\n\nNeste stopp';
  const {card,calls} = await reviewFixture(page,{layout:true,unchangedGraphics:true,
    versions:{common,local:common,cloud:common.replace('Rute\n\n','Rute\n'),detachedPage:1}});
  await expect(card).toContainText('På side 2 er håndskrift eller et bilde knyttet til et slettet avsnitt');
  await expect(card).not.toContainText('forhåndsvalgt');
  await expect(card.locator('.remarkable-diff [aria-pressed=true]')).toHaveCount(0);
  await expect(card.getByRole('button',{name:'Bruk valget'})).toBeDisabled();
  await card.evaluate(element=>element.scrollIntoView({block:'start',behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-detached.png',fullPage:true});
  await card.getByRole('button',{name:'Side 2 av 2'}).press('Enter');
  await expect(card.getByRole('heading',{name:'Side 2 av 2'})).toBeFocused();
  await expect(card.locator('.remarkable-layout img')).toHaveCount(2);
  await card.getByRole('radio',{name:'Bruk reMarkable-versjonen i begge appene'}).check();
  await card.getByRole('button',{name:'Bruk valget'}).press('Enter');
  await expect(card.getByRole('status')).toContainText('Valget er lagret');
  expect(calls).toEqual([{choice:'CLOUD'}]);
});

test('unsafe reflow keeps the original notebook and offers a separate file on narrow Norwegian Desktop', async ({page,request}) => {
  await login(page,request,{language:'nb-NO'});
  await setTheme(page,'timekeeper-dark');
  await page.setViewportSize({width:390,height:844});
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{layout:true});
  await expect(card.getByRole('radio',{name:'Behold teksten fra Dagsverk'})).toBeEnabled();
  await expect(card.getByRole('radio',{name:'Slå sammen teksten selv'})).toBeEnabled();
  const image = card.getByRole('img');
  await expect(image).toBeVisible();
  expect(await image.evaluate(element => element.complete && !!element.naturalWidth)).toBe(true);
  await card.getByRole('button',{name:'Neste side'}).click();
  await expect(card).toContainText('Enkelte objekter kunne ikke vises');
  await card.getByRole('button',{name:'Forrige side'}).click();
  await expect(image).toBeVisible();
  await card.getByRole('radio',{name:'Behold begge og stopp synkroniseringen av dette notatet'}).check();
  await expect(card).not.toContainText('gjenstår');
  await expect(card.getByText(/Hvis du beholder begge/)).toBeVisible();
  await image.evaluate(element => element.scrollIntoView({block:'center',behavior:'instant'}));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  await captureScreenshot(page,{path:'test-results/remarkable-layout-narrow.png',fullPage:true});
  await card.getByRole('button',{name:'Lagre en egen kopi'}).click();
  await expect(card.getByRole('status')).toContainText('Workshop (reMarkable).rmdoc');
  expect(calls).toEqual([{choice:'BOTH'}]);
});

test('layout review shows all three versions and saves a combined text with an explicit stop', async ({page,request}) => {
  await page.setViewportSize({width:1440,height:1000});
  await login(page,request);
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{layout:true});
  const change = card.getByRole('group',{name:'Change 1'});
  await expect(change.locator('details[open]')).toContainText('Meet at 10:00');
  await expect(change.locator('[data-diff=removed]')).toContainText('Meet at 11:00');
  await expect(change.locator('[data-diff=added]')).toContainText('Meet at 14:00');
  await change.getByRole('button',{name:'Include both'}).click();
  await expect(card).not.toContainText('The note will stay in sync');
  const draft = card.getByLabel('Merged text');
  await expect(draft).toHaveValue('# Workshop\nMeet at 11:00\nMeet at 14:00\n- [ ] Bring plans');
  const text = '# Workshop\nMeet at 11:00 or 14:00\n- [ ] Bring plans';
  await draft.fill(text);
  const save = card.getByRole('button',{name:'Save text and stop syncing this note'});
  await expect(save).toHaveAccessibleDescription(/The reMarkable notebook stays as it is/);
  await captureScreenshot(page,{path:'test-results/remarkable-layout-merge-after.png',fullPage:true});
  await save.click();
  await expect(card.getByRole('status')).toContainText('Text saved in Dagsverk');
  expect(calls).toEqual([{choice:'MERGE',localOnly:true,text}]);
});

test('a stale graphic choice reopens the same page and flags an unavailable local image', async ({page,request}) => {
  await login(page,request,{language:'nb-NO'});
  await page.setViewportSize({width:390,height:844});
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{layout:true,graphic:true,failure:'stale'});
  await card.getByRole('button',{name:'Neste side'}).press('Enter');
  const local = card.getByRole('img',{name:'Grafikk fra det gjeldende notatet for side 2'});
  await expect(local).toBeVisible();
  await local.evaluate(img=>img.decode());
  await expect(card.getByRole('heading',{name:'Gjeldende grafikk i Dagsverk'})).toBeVisible();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await local.evaluate(img=>img.scrollIntoView({block:'center',behavior:'instant'}));
  await captureScreenshot(page,{path:'test-results/remarkable-local-graphic.png',fullPage:true});
  const keep = card.getByRole('radio',{name:'Behold begge og stopp synkroniseringen av dette notatet'});
  await keep.press('Space');
  await card.getByRole('button',{name:'Lagre en egen kopi'}).press('Enter');
  await expect(card.getByRole('alert')).toContainText('den nyeste grafikken');
  await expect(local).toHaveCount(0);
  await expect(card.getByRole('button',{name:'Forrige side'})).toBeVisible();
  await expect(card).toContainText('Sjekk notatet og vedleggene i Dagsverk');
  await expect(keep).not.toBeChecked();
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  expect(calls).toEqual([{choice:'BOTH'}]);
});

test('changed image position links to the right page and a stale choice reports removal', async ({page,request}) => {
  await login(page,request,{language:'nb-NO'});
  await page.setViewportSize({width:390,height:844});
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{layout:true,graphic:true,changes:'PLACEMENT',failure:'stale'});
  const jump = card.getByRole('button',{name:'Side 2 · Bildet er flyttet, beskåret eller har fått ny størrelse'});
  await jump.press('Enter');
  const heading = card.getByRole('heading',{name:'Side 2 av 2'});
  await expect(heading).toBeFocused();
  await expect(heading).toHaveAccessibleDescription(/Bildet er flyttet/);
  await expect(card.locator('.remarkable-layout img')).toHaveCount(3);
  const keep = card.getByRole('radio',{name:'Behold begge og stopp synkroniseringen av dette notatet'});
  await keep.press('Space');
  await card.getByRole('button',{name:'Lagre en egen kopi'}).press('Enter');
  await expect(card.getByRole('alert')).toContainText('den nyeste grafikken');
  await expect(heading).toHaveAccessibleDescription(/Bildet mangler på denne siden/);
  await expect(card).not.toContainText('Bildet er flyttet');
  await expect(card.locator('.remarkable-layout img')).toHaveCount(1);
  await expect(keep).not.toBeChecked();
  await expect(card.getByRole('radio').and(card.locator(':enabled'))).toHaveCount(4);
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  expect((await new AxeBuilder({page}).include('#account-page').analyze()).violations).toEqual([]);
  expect(calls).toEqual([{choice:'BOTH'}]);
});

test('read-only offline comparison permits retained downloads without a resolution form', async ({page,request}) => {
  await login(page,request,{readOnly:true});
  await fixture(page,true,true);
  const {card,calls} = await reviewFixture(page,{offline:true});
  await expect(card).toContainText('Showing the saved comparison');
  await expect(card.getByRole('button',{name:'Use reMarkable'})).toHaveCount(0);
  await expect(card.getByRole('radio')).toHaveCount(0);
  await expect(card.getByRole('button',{name:'Current notebook'})).toHaveCount(0);
  const pending = page.waitForEvent('download');
  await card.getByRole('button',{name:'Common notebook'}).click();
  expect((await pending).suggestedFilename()).toBe('notebook-base.rmdoc');
  expect(calls).toEqual(['base']);
});

for (const failure of ['lost','unsafe']) test('keep a draft after a ' + failure + ' decision without repeating the command',
  async ({page,request}) => {
    await login(page,request);
    await fixture(page,true,true);
    const {card,calls} = await reviewFixture(page,{failure});
    await card.getByRole('radio',{name:'Merge the text myself'}).check();
    const text = 'My draft';
    await card.getByLabel('Merged text').fill(text);
    await card.getByRole('button',{name:'Apply decision'}).click();
    await expect(card.getByRole('alert')).toContainText(failure === 'lost' ? 'could not be confirmed' : 'cannot be applied safely');
    await expect(card.getByLabel('Merged text')).toHaveValue(text);
    expect(calls).toEqual([{choice:'MERGE',text}]);
  });
