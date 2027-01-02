// Only used inside check_application.py's private namespace with an empty browser profile.
import {chromium, webkit, expect, request} from '@playwright/test';
import {readFileSync, writeFileSync} from 'node:fs';
import {createHash, randomUUID} from 'node:crypto';

const origin = 'https://127.0.0.1:8443';
const routeSource = '# Inspection route\nCheck the trail\n\n![Route](Route.png)\n\nRecord the water level.';
const check = process.argv[2] === '--check';
const data = check ? {} : JSON.parse(readFileSync(0, 'utf8'));
if (check && !process.versions.node.startsWith('24.')) throw new Error('Use Node 24 for the Desktop fixture');
const engine = process.env.DAGSVERK_RIG_BROWSER;
if (!['chromium','webkit'].includes(engine)) throw new Error('Missing Desktop test browser');
const browser = engine === 'webkit' ? await webkit.launch() : await chromium.launch({args:['--disable-dev-shm-usage']});
let stage = 'account setup';

async function exercise() {
  const context = await browser.newContext({baseURL:origin, ignoreHTTPSErrors:true, locale:'en-GB',
    viewport:{width:1440,height:1000}});
  context.setDefaultTimeout(30000);
  if (data.instance) {
    const {instance} = await import('./instance_panel.mjs');
    return instance(context,origin,data,message=>{stage = message;});
  }
  if (data.setup) await setupAccount(context);

  stage = 'synthetic notes';
  // Keep the independent writer separate from the signed-in browser's cookie jar.
  const api = await request.newContext({baseURL:origin,ignoreHTTPSErrors:true});
  const headers = {Authorization:'Bearer ' + data.token};
  if (data.setup && !data.automatic) await prepareNotes(api,headers);
  stage = 'Desktop sign-in';
  const page = await context.newPage();
  await page.goto('/web/');
  await page.locator('#auth-mode').selectOption('token');
  await page.locator('#token').fill(data.token);
  await page.locator('#login-form [type="submit"]').click();
  await page.locator('#workspace').waitFor();
  if (data.inline) {
    await checkGuide(page,api,headers);
    await api.dispose();
    return;
  }
  if (data.restoredDiagrams) {
    await checkDiagramInk(page,api,headers);
    await api.dispose();
    return;
  }
  if (data.pen) {
    stage = 'reopen the native pen edit after restart';
    await page.locator('[data-tab=notes]').click();
    const navigation = page.locator('#notes-navigation');
    await navigation.getByRole('button',{name:'Studio',exact:true}).click();
    await verifyDrawing(page,navigation,api,headers);
    await page.setViewportSize({width:1440,height:1000});
  }
  if (data.reopen || data.complete || data.restored) {
    await page.locator('[data-tab=notes]').click();
    const navigation = page.locator('#notes-navigation');
    await navigation.getByRole('button',{name:'Studio',exact:true}).click();
    if (!data.restored) await checkTasks(page,navigation,api,headers);
    if (data.complete) await editJournal(api,headers);
    if (data.reopen) {
      await verifyJournal(page,navigation,api,headers);
      await verifyImportedNotes(page,navigation,api,headers);
      await resolveLayout(page,api,headers);
    }
    if (data.restored) {
      await verifyImportedNotes(page,navigation,api,headers);
      stage = 'restored account without cloud access';
      await page.setViewportSize({width:1440,height:1000});
      await page.locator('#account').click();
      await page.locator('#account-navigation a[href="#account/remarkable"]').click();
      const card = page.locator('.remarkable-connection');
      await expect(card.getByLabel('One-time code',{exact:true})).toHaveValue('');
      await expect(card.getByRole('button',{name:'Disconnect'})).toHaveCount(0);
      await page.mouse.move(1,1);
      await expect(page.getByRole('tooltip')).toHaveCount(0);
      await page.screenshot({path:'/evidence/restored-connection.png',fullPage:true});
      console.log('PASS restored account opened the merged source and drawing without a paired device');
    }
    await api.dispose();
    return;
  }
  await page.locator('#account').click();
  await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  const card = page.locator('.remarkable-connection');

  if (data.automatic) {
    await automaticSync(page,api,headers,card);
    await api.dispose();
    return;
  }

  if (data.exclusion) {
    const folder = data.local_move ? 'Port' : 'Quay';
    const scenario = data.local_move ? 'local-move' : 'exclusion';
    stage = 'check the renamed folder after a selection change for ' + folder;
    await page.setViewportSize({width:1440,height:1250});
    const held = data.exclusion === 'held';
    const issues = card.locator('.remarkable-problem');
    await expect(issues).toHaveCount(held ? 4 : 3);
    const warning = issues.filter({has:page.getByRole('link',{name:'Review selection for ' + folder})});
    if (held) {
      await expect(warning).toContainText('Moving or renaming this folder could affect items outside your selection.');
      await expect(warning.getByRole('link',{name:'Review selection for ' + folder})).toBeVisible();
    } else {
      await expect(warning).toHaveCount(0);
    }
    await expect(card).not.toContainText('Wind');
    if (data.local_move) await expect(card).not.toContainText('Compass');
    for (const name of ['Return','Workshop','Route']) {
      await expect(issues.filter({hasText:name}).getByRole('link',{name:/Compare versions/})).toBeVisible();
    }
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/' + scenario + '-' + data.exclusion + '.png',fullPage:true});
    console.log('PASS Desktop checked the folder warning without exposing the excluded notebook');
    await api.dispose();
    return;
  }

  if (data.ambiguous || data.repaired) {
    stage = 'inspect a local PNG before and after a file-only repair';
    await page.setViewportSize({width:1440,height:1250});
    const issues = card.locator('.remarkable-problem');
    await expect(issues).toHaveCount(data.repaired ? 3 : 5);
    await expect(card).toContainText(data.repaired ? '0 queued · 3 to review' : '1 queued · 5 to review');
    const hill = issues.filter({hasText:'Hill'});
    const trail = issues.filter({hasText:'Trail map'});
    if (data.repaired) {
      await expect(hill).toHaveCount(0);
      await expect(trail).toHaveCount(0);
    } else {
      await expect(hill).toContainText('The name or location has changed. Check both folders before continuing.');
      await expect(hill.getByRole('link',{name:'Review selection for Hill'})).toBeVisible();
      await expect(trail).toContainText('Could not add the linked PNG');
      await expect(trail.getByRole('link',{name:/Review selection for Trail map/})).toBeVisible();
    }
    for (const name of ['Return','Workshop','Route']) {
      await expect(issues.filter({hasText:name}).getByRole('link',{name:/Compare versions/})).toBeVisible();
    }
    const state = data.repaired ? 'repaired' : 'held';
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/attachment-' + state + '.png',fullPage:true});
    await compareRoute(page,issues,data.repaired);
    if (data.repaired) {
      await pinnedNote(page,card,true);
      console.log('PASS Desktop cleared the repaired attachment and folder warnings and kept all three conflicts');
      await api.dispose();
      return;
    }
    const common = '# Field notes\nBring the trail map\nUpdated plan\nMeet at the hut 🐦\n';
    const comparisons = [
      {name:'Workshop', file:'repeated-end', versions:[
        common, common + 'Meet at the hut 🐦\n', common.replace('Meet','Stay')
      ]},
      {name:'Return', file:'reordered', versions:[
        'Return to base\nCheck supplies\n', 'Check supplies\nReturn to base\n', 'Check supplies\nCheck supplies\n'
      ]}
    ];
    for (const {name,file,versions} of comparisons) {
      stage = 'inspect the original, local and peer paragraphs in ' + name;
      const item = issues.filter({hasText:name});
      await expect(item).toContainText('The paragraphs no longer match. Both versions are kept.');
      await item.getByRole('link',{name:'Compare versions of ' + name}).press('Enter');
      const review = page.locator('.remarkable-review');
      stage = 'read all three versions of ' + name;
      await expect(review.locator('.remarkable-text')).toHaveCount(3);
      expect(await review.locator('.remarkable-text').allTextContents()).toEqual(versions);
      for (const label of ['Use the Dagsverk version in both apps','Use the reMarkable version in both apps','Merge the text myself']) {
        stage = 'offer ' + label + ' for ' + name;
        await expect(review.getByRole('radio',{name:label})).toBeEnabled();
      }
      stage = 'require an explicit decision for ' + name;
      await expect(review.getByRole('radio',{checked:true})).toHaveCount(0);
      await expect(review.getByRole('radio',{name:'Keep both and stop syncing this note'})).toBeEnabled();
      await expect(review.getByRole('button',{name:'Apply decision'})).toBeDisabled();
      await page.mouse.move(1,1);
      await expect(page.getByRole('tooltip')).toHaveCount(0);
      await page.screenshot({path:'/evidence/' + file + '.png',fullPage:true});
      await review.getByRole('link',{name:'Back to reMarkable'}).click();
      console.log('PASS Desktop compared all three versions of ' + name + ' after restart');
    }
    await pinnedNote(page,card,false);
    await api.dispose();
    return;
  }

  if (data.format_check) {
    stage = 'check the affected notebook after a peer format change';
    await page.setViewportSize({width:1440,height:1250});
    await expect(card).toContainText('items in the cloud index');
    await expect(card.getByRole('alert')).toHaveCount(0);
    const issues = page.locator('.remarkable-problem');
    await expect(issues).toHaveCount(data.compatible ? 1 : 2);
    await expect(issues.filter({hasText:'Route'}).getByRole('link',{name:/Compare versions/})).toBeVisible();
    const workshop = issues.filter({hasText:'Workshop'});
    if (data.compatible) {
      await expect(workshop).toHaveCount(0);
    } else {
      await expect(workshop).toContainText('Dagsverk cannot safely update this format. The original is kept.');
      await expect(workshop.getByRole('link',{name:/Review selection for Workshop/})).toBeVisible();
    }
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    const state = data.compatible ? 'recovered' : 'held';
    await page.screenshot({path:'/evidence/format-' + state + '.png',fullPage:true});
    await api.dispose();
    return;
  }

  if (data.resume) {
    stage = 'verify that a rejected code left the restored connection usable';
    await expect(card.getByRole('alert')).toContainText('This code is invalid, expired or already used.');
    await card.getByRole('button',{name:'Check connection'}).click();
    await expect(card).toContainText('Cloud index checked. No documents were downloaded.');
    await expect(card.getByRole('alert')).toHaveCount(0);
    stage = 'explicitly resume the restored selection';
    await page.setViewportSize({width:1440,height:1250});
    await card.getByRole('link',{name:'Choose notes and folders'}).click();
    const rules = page.locator('.remarkable-selection');
    const enabled = rules.getByRole('switch',{name:'Enable synchronization when saved'});
    await rules.getByRole('button',{name:'Open folder Studio'}).click();
    await expect(rules.getByLabel('Include Workshop.md')).toBeChecked();
    await expect(rules.getByLabel('Include Private notes.md')).not.toBeChecked();
    await expect(enabled).not.toBeChecked();
    await rules.getByRole('link',{name:'Back to reMarkable'}).click();
    const toggle = card.getByRole('switch',{name:'Synchronization',exact:true});
    await expect(card).toContainText('Sync paused');
    await expect(toggle).toBeInViewport({ratio:1});
    await expect(toggle).not.toBeChecked();
    await toggle.click({trial:true});
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/instance-paused.png',fullPage:true});
    await toggle.press('Space');
    await expect(toggle).toBeChecked();
    await expect(toggle).toBeEnabled();
    await expect(card).not.toContainText('Sync paused');
    await api.dispose();
    return;
  }

  stage = 'one-time registration';
  const input = card.getByLabel('One-time code',{exact:true});
  if (data.reconnect) {
    stage = 'reconnect after a rejected device credential';
    await expect(card).toContainText('Reconnect required');
    await expect(input).toBeVisible();
    await expect(input).toHaveValue('');
    await expect(card.getByRole('button',{name:'Check connection'})).toHaveCount(0);
    await expect(card.getByRole('link',{name:'Choose notes and folders'})).toHaveCount(0);
    await page.screenshot({path:'/evidence/device-rejected.png',fullPage:true});
  }
  await input.fill(data.code);
  await input.press('Enter');
  await card.getByRole('button',{name:'Check connection'}).click();
  await expect(card).toContainText('2 items in the cloud index',{timeout:30000});
  if ((await card.innerText()).includes(data.code)) throw new Error();
  if (data.reconnect) {
    await expect(input).toHaveValue('');
    await expect(card).toContainText('Cloud index checked. No documents were downloaded.');
    await expect(card).not.toContainText('Reconnect required');
    await expect(card.getByRole('link',{name:'Choose notes and folders'})).toBeVisible();
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/device-renewed.png',fullPage:true});
    await api.dispose();
    return;
  }
  await page.screenshot({path:'/evidence/remarkable-index.png',fullPage:true});

  stage = 'recursive selection without background transfers during the controlled worker probes';
  await card.getByRole('link',{name:'Choose notes and folders'}).click();
  const scope = page.locator('.remarkable-selection');
  const automatic = scope.getByLabel('Sync changes automatically');
  await expect(automatic).toBeChecked();
  await automatic.uncheck();
  await scope.getByLabel('Include Studio').check();
  await scope.getByRole('button',{name:'Open folder Studio'}).click();
  await expect(scope.getByLabel('Include Workshop.md')).toBeChecked({timeout:30000});
  await scope.getByLabel('Include Private notes.md').uncheck();
  await page.screenshot({path:'/evidence/remarkable-scope.png',fullPage:true});
  await scope.getByRole('button',{name:'Save selection'}).click();
  await expect(scope.getByRole('status')).toContainText('Selection saved',{timeout:30000});
  stage = 'future descendants';
  const future = await createNote(api,headers,'Studio/Follow-up.md');
  await page.reload();
  await scope.getByRole('button',{name:'Open folder Studio'}).click();
  await expect(scope.getByLabel('Include Workshop.md')).toBeChecked({timeout:30000});
  await expect(scope.getByLabel('Include Follow-up.md')).toBeChecked({timeout:30000});
  await expect(scope.getByLabel('Include Private notes.md')).not.toBeChecked({timeout:30000});

  stage = 'concurrent move and stale draft';
  await scope.getByLabel('Include Workshop.md').uncheck();
  const entry = '/api/v1/notes/entries/' + (await future.json()).id;
  const moved = await api.put(entry + '/path', {
    headers:{...headers,'If-Match':future.headers().etag},data:{path:'Moved.md'}
  });
  if (!moved.ok()) throw new Error('HTTP ' + moved.status());
  await scope.getByRole('button',{name:'Save selection'}).click();
  await expect(scope.getByRole('alert')).toContainText('Your draft is still here',{timeout:30000});
  await expect(scope.getByLabel('Include Workshop.md')).not.toBeChecked();
  page.once('dialog',dialog=>dialog.accept());
  await scope.getByRole('button',{name:'Reload selection'}).click();
  await expect(scope.getByLabel('Include Moved.md')).toBeVisible({timeout:30000});
  await expect(scope.getByLabel('Include Moved.md')).not.toBeChecked();
  await scope.getByRole('button',{name:'Open folder Studio'}).click();
  await expect(scope.getByLabel('Include Workshop.md')).toBeChecked({timeout:30000});
  if (await (await api.get(entry + '/content',{headers})).text() !== '# Test note\n') throw new Error();
  if (data.checklist) await prepareChecklist(api,headers);
  stage = 'local disconnect';
  await scope.getByRole('link',{name:'Back to reMarkable'}).click();
  page.once('dialog',dialog=>dialog.accept());
  await card.getByRole('button',{name:'Disconnect'}).click();
  // A paired account also has an empty replacement-code field. Wait for the actual disconnect.
  await expect(card).toContainText('Dagsverk removed the stored credential.',{timeout:30000});
  await expect(input).toHaveValue('',{timeout:30000});
  console.log('PASS Desktop setup, sign-in, pairing, index, inheritance, move, stale draft, reload and disconnect');

  await api.dispose();
}

async function setupAccount(context) {
  const setup = context.request;
  stage = 'first administrator status';
  const status = await setup.get('/api/v1/auth/status',{headers:{Origin:origin}});
  if (!status.ok() || !(await status.json()).setupRequired) throw new Error();
  stage = 'first administrator registration';
  const created = await setup.post('/api/v1/auth/setup', {headers:{Origin:origin},data:{
    code:data.setup,username:'fixture-admin',displayName:'Studio',email:'studio@example.invalid',password:data.password
  }});
  if (created.status() !== 200) {
    stage += ' HTTP ' + created.status();
    throw new Error();
  }
  stage = 'first administrator sign-out';
  const logout = await setup.post('/api/v1/auth/logout',{headers:{Origin:origin,'X-CSRF-Token':(await created.json()).csrf}});
  if (logout.status() !== 204) throw new Error();
}

async function waitForTripPictures(note) {
  // The editor inserts the image elements before the owned blob URLs have loaded.
  const pictures = note.getByRole('img',{name:/^(Schedule\.png|Trail route)$/});
  await expect(pictures).toHaveCount(2,{timeout:30000});
  await expect.poll(() => pictures.evaluateAll(images =>
    images.filter(image=>image.complete && image.naturalWidth > 0).length),{timeout:30000}).toBe(2);
}

async function automaticSync(page,api,headers,card) {
  const previous = data.automatic === 'legacy';
  const repairing = data.automatic === 'repair';
  const sending = data.automatic === 'send' || previous;
  const receiving = data.automatic === 'receive';
  const extending = data.automatic === 'extend';
  const extra = {
    trail:{name:'North trail.md',marker:'START - North trail'},
    diagrams:{name:'Coast route.md',marker:'Next stop'}
  }[data.automatic];
  const ids = '/tmp/automatic-notes.json';
  const url = '/api/v1/remarkable/sync';
  const trip = JSON.parse(readFileSync('/tmp/trip.json','utf8'));
  const {original,returned,updated,prefixed,extended} = trip;
  async function openTrip(image) {
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:/Trip log\.md$/}).click();
    await captureTrip(image);
  }
  async function captureTrip(image) {
    const note = page.locator('#notes-formatted');
    const phrase = {updated:'compass',prefixed:'brass compass',extended:'brass compass case',shifted:'brass compass case'}[image];
    if (image === 'shifted') await expect(note).toContainText('At dawn.');
    if (phrase) await expect(note.locator('strong').first()).toHaveText(phrase);
    else await expect(note).toContainText('Take the map.');
    await expect(note.getByRole('checkbox',{name:/Check the route/})).toBeChecked({checked:image !== 'original'});
    await waitForTripPictures(note);
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/automatic-' + image + '.png'});
  }
  const manualRequests = [];
  page.on('request', req => {
    const target = new URL(req.url());
    if (req.method() === 'POST' && target.pathname === url) manualRequests.push(target.search || req.method());
  });
  if (sending) {
    stage = 'create an ordinary user’s test document and private control note';
    const folder = await api.post('/api/v1/notes/folders',{headers,data:{path:'Field kit'}});
    if (!folder.ok()) throw new Error('HTTP ' + folder.status());
    await createNote(api,headers,'Field kit/Schedule.png',readFileSync('/tmp/schedule.png'));
    await createNote(api,headers,'Trail route.drawio.png',readFileSync('/tmp/route.png'));
    const selected = await createNote(api,headers,'Trip log.md',original);
    const privateNote = await createNote(api,headers,'Keep local.md');
    writeFileSync(ids,JSON.stringify([(await selected.json()).id,(await privateNote.json()).id]),{flag:'wx',mode:0o600});
    await openTrip('original');
    stage = 'open account from Trip log';
    await page.locator('#account').click();
    await page.locator('#account-navigation a[href="#account/remarkable"]').click();
    await page.setViewportSize({width:1440,height:1120});
    stage = 'pair the regular account for automatic sync';
    const code = card.getByLabel('One-time code',{exact:true});
    await code.fill(data.code);
    await code.press('Enter');
    await expect(card.getByRole('link',{name:'Choose notes and folders'})).toBeVisible({timeout:30000});
  }
  const poll = {timeout:120000,intervals:[500,1000,2000]};
  if (extra) {
    stage = 'create ' + extra.name;
    const reply = await createNote(api,headers,extra.name,readFileSync('/tmp/'+data.automatic+'.md','utf8'));
    writeFileSync('/tmp/'+data.automatic+'-id',(await reply.json()).id,{flag:'wx',mode:0o600});
  }
  if (previous || repairing) {
    stage = previous ? 'save a selection on the previous server' : 'check the upgraded selection';
    await page.setViewportSize({width:1440,height:1120});
    await card.getByRole('link',{name:'Choose notes and folders'}).click();
    const scope = page.locator('.remarkable-selection');
    const selected = scope.getByLabel('Include Trip log.md');
    await expect(scope.getByLabel('Include Keep local.md')).not.toBeChecked();
    const automatic = scope.getByLabel('Sync changes automatically');
    const previousAuto = previous && await automatic.isVisible();
    if (previous) {
      if (previousAuto) await automatic.check();
      await selected.check();
    } else {
      await expect(selected).toBeChecked();
      await expect(automatic).toBeChecked({checked:data.alreadyAutomatic});
      await page.mouse.move(1,1);
      await page.screenshot({path:'/evidence/upgrade-before.png'});
      if (!data.alreadyAutomatic) {
        stage = 'enable automatic sync for the existing selection';
        await automatic.check();
      }
    }
    if (previous || !data.alreadyAutomatic) {
      await scope.getByRole('button',{name:'Save selection'}).click();
      await expect(scope).toContainText('Selection saved',{timeout:30000});
    }
    if (previous) {
      if (!previousAuto) {
        stage = 'request one manual sync on the previous server';
        page.once('dialog',dialog=>dialog.accept());
        await scope.getByRole('button',{name:'Sync now',exact:true}).click();
      }
      await expect.poll(async()=>{
        const {value} = await resource(api,headers,url);
        return value.canRequest && value.lastSuccess && value.phase;
      },poll).toBe('UP_TO_DATE');
      await expect(scope).toContainText('Up to date in the cloud',{timeout:30000});
      expect(manualRequests).toEqual(previousAuto ? [] : ['POST']);
      await page.mouse.move(1,1);
      await page.screenshot({path:'/evidence/manual-previous.png'});
      console.log('PASS previous Desktop synced the original note ' + (previousAuto ? 'automatically' : 'on one manual request'));
      return;
    }
  } else if (sending || extra) {
    stage = 'open the note to sync';
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:extra?.name ?? 'Trip log.md'}).click();
    await expect(page.locator('#notes-formatted')).toContainText(extra?.marker ?? 'Take the map.');
    stage = 'wait for the active editor after returning from the account';
    await expect(page.locator('#notes-formatted')).toBeVisible({timeout:30000});
    const tools = page.locator('#notes-panel .markdown-actions-trigger');
    stage = 'find the visible note tools trigger in the active editor';
    await expect(tools).toBeVisible({timeout:30000});
    stage = 'wait for note tools to be enabled';
    await expect(tools).toBeEnabled({timeout:30000});
    stage = 'open the visible note tools menu';
    await tools.click();
    stage = 'locate Sync with reMarkable in the paired note menu';
    const item = page.getByRole('menuitem',{name:'Sync with reMarkable',exact:true});
    await expect(item).toBeVisible({timeout:30000});
    await expect(item).toBeEnabled();
    await item.scrollIntoViewIfNeeded();
    await page.mouse.move(1,1);
    if (!extra) await page.screenshot({path:'/evidence/automatic-selection.png'});
    stage = 'confirm automatic sync in place';
    page.once('dialog',dialog=>dialog.accept());
    await item.press('Enter');
    await expect(page.locator('#notes-panel')).toContainText('This note syncs automatically with reMarkable.',{timeout:30000});
    stage = 'view progress for the newly selected note';
    await page.locator('#account').click();
    await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  }
  const [document,control] = JSON.parse(readFileSync(ids,'utf8'));
  const content = async id => (await api.get('/api/v1/notes/entries/' + id + '/content',{headers})).text();
  if (data.automatic === 'trip-shifted') {
    const checkTrip = async () => {
      const {tag} = await resource(api,headers,url);
      const response = await api.post(url+'?entryId='+document,{headers:{...headers,'If-Match':tag}});
      if (!response.ok()) throw new Error('HTTP ' + response.status());
      await expect.poll(async()=> (await resource(api,headers,url)).value.canRequest,poll).toBe(true);
      const {value} = await resource(api,headers,url);
      expect(value.problem).toBeFalsy();
      expect(value.review).toBe(0);
      expect(await content(document)).toBe(trip.shifted);
    };
    stage = 'receive a paragraph above two linked pictures';
    expect(await content(document)).toBe(trip.shared);
    await checkTrip();
    stage = 'update only the PNG beside the first checkbox';
    const asset = await api.get('/api/v1/notes/resolve?'+new URLSearchParams({path:'Field kit/Schedule.png'}),{headers});
    if (!asset.ok()) throw new Error('HTTP ' + asset.status());
    const path = '/api/v1/notes/entries/' + (await asset.json()).id + '/content';
    const old = await api.get(path,{headers});
    expect((await old.body()).equals(readFileSync('/tmp/schedule.png'))).toBe(true);
    await replace(api,{...headers,'Content-Type':'application/octet-stream'},path,old.headers().etag,
      readFileSync('/tmp/longer.png'));
    await checkTrip();
    await openTrip('shifted');
    console.log('PASS Desktop kept the peer paragraph and updated the schedule beside the checked task');
    return;
  }
  if (data.automatic === 'note-now') {
    stage = 'request a single pass from the selected note in manual mode';
    const before = (await resource(api,headers,url)).value;
    expect(before.automaticWrites).toBe(false);
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:/Trip log\.md$/}).click();
    await waitForTripPictures(page.locator('#notes-formatted'));
    await page.locator('#notes-panel .markdown-actions-trigger').click();
    const now = page.getByRole('menuitem',{name:'Sync now with reMarkable',exact:true});
    await expect(now).toBeEnabled();
    await now.scrollIntoViewIfNeeded();
    await page.mouse.move(1,1);
    await page.screenshot({path:'/evidence/note-now.png'});
    await now.press('Enter');
    await expect(page.locator('#notes-panel')).toContainText('Note queued for sync with reMarkable');
    await expect.poll(async()=> (await resource(api,headers,url)).value.canRequest,poll).toBe(true);
    expect(manualRequests).toEqual(['?entryId=' + document]);
    expect((await resource(api,headers,url)).value.selectionRevision).toBe(before.selectionRevision);
    expect(await content(document)).toBe(trip.shared);
    expect(await content(control)).toBe('# Test note\n');
    console.log('PASS Desktop requested just the selected note and left the manual scope unchanged');
    return;
  }
  async function converged() {
    stage = 'verify automatic sync status after ' + data.automatic;
    await expect.poll(async()=>{
      const {value} = await resource(api,headers,url);
      return value.automaticWrites && value.canRequest && value.lastSuccess && value.phase;
    },poll).toBe('UP_TO_DATE');
    expect(await content(control)).toBe('# Test note\n');
    expect(manualRequests).toEqual([]);
  }

  if (data.automatic.startsWith('trip-')) {
    await reviewTrip(page,api,headers,card,trip,document,poll,converged);
    expect(await content(control)).toBe('# Test note\n');
    expect(manualRequests).toEqual([]);
    return;
  }
  if (data.automatic === 'diagrams') return converged();
  if (['diagrams-returned','diagrams-resolve'].includes(data.automatic)) {
    await checkDiagramInk(page,api,headers,poll,converged);
    expect(manualRequests).toEqual([]);
    return;
  }
  const trail = data.automatic === 'trail';
  if (trail || data.automatic === 'trail-returned') {
    stage = 'verify the complete long note and the separate checkmark';
    const id = readFileSync('/tmp/trail-id','utf8');
    const source = readFileSync('/tmp/trail.md','utf8');
    await expect.poll(() => content(id),poll).toBe(trail ? source : source.replace('[ ] Point 07.1.', '[x] Point 07.1.'));
    await converged();
    if (trail) return;
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:/North trail\.md$/}).click();
    const note = page.locator('#notes-formatted');
    await expect(note.getByRole('checkbox',{name:/Point 07\.1\./})).toBeChecked({timeout:30000});
    await expect(note.getByRole('checkbox')).toHaveCount(26);
    await page.mouse.move(1,1);
    for (const [name,label] of [['start','START - North trail'],['middle','Trail 07 - Lake and forest'],
                                ['finish','FINISH - North trail']]) {
      stage = 'show the ' + name + ' of the long note';
      const marker = note.getByText(label,{exact:true});
      await marker.evaluate(node => node.scrollIntoView({block:'center',behavior:'instant'}));
      await expect(marker).toBeInViewport();
      await page.screenshot({path:'/evidence/trail-' + name + '.png'});
    }
    console.log('PASS Desktop reopened the start, middle and end with all 26 tasks and exact Markdown after restart');
    return;
  }

  const outbound = sending || repairing;
  stage = outbound ? 'wait for automatic HTTPS upload' : 'wait for automatic peer edit after restart';
  const current = extending ? prefixed : returned;
  await expect.poll(() => content(document),poll).toBe(outbound ? original : current);
  await converged();
  if (outbound) {
    stage = 'refresh the automatic progress indicator';
    const panel = repairing ? page.locator('.remarkable-selection') : card;
    const progress = panel.locator('.remarkable-progress');
    await progress.getByRole('button',{name:'Refresh status'}).click();
    await expect(progress).toContainText('Up to date in the cloud',{timeout:30000});
    await page.mouse.move(1,1);
    if (repairing) {
      await expect(panel.getByLabel('Sync changes automatically')).toBeChecked();
      await page.screenshot({path:'/evidence/upgrade-after.png'});
      console.log(data.alreadyAutomatic ? 'PASS existing selection refreshed automatically without a user edit or request'
        : 'PASS upgraded selection stayed manual until opt-in, then synced without Sync now');
    } else {
      await page.screenshot({path:'/evidence/automatic-synced.png'});
      console.log('PASS ordinary user synced one note from Notes through the packaged HTTPS worker without Sync now');
    }
  } else if (receiving) {
    await openTrip('returned');
    // Receiving a task changes the vault snapshot. Finish any resulting scan before shutting down.
    await converged();
    console.log('PASS Desktop received the peer edit into the same note after restart and kept the control unchanged');
  } else {
    stage = 'save an edit in the Dagsverk Markdown editor';
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:/Trip log\.md$/}).click();
    await expect(page.locator('#notes-formatted').getByRole('checkbox',{name:/Check the route/})).toBeChecked();
    if (extending) await captureTrip('prefixed');
    const panel = page.locator('#notes-panel');
    await panel.getByRole('button',{name:'Markdown source',exact:true}).click();
    const source = panel.locator('#notes-body');
    const next = extending ? extended : updated;
    await expect(source).toHaveValue(current);
    await source.fill(next);
    await source.press('ControlOrMeta+s');
    await expect.poll(() => content(document),{timeout:30000}).toBe(next);
    await expect(panel.locator('.notes-footer > [role=status]')).toHaveText('Saved');
    stage = 'automatic sync of the saved edit';
    await converged();
    await panel.getByRole('button',{name:'Formatted',exact:true}).click();
    await captureTrip(extending ? 'extended' : 'updated');
    console.log(extending ? 'PASS Desktop received a bold prefix and synced a suffix before the closing switch'
      : 'PASS Desktop added emphasis to an existing paragraph and synced the save automatically after restart');
  }
}

async function applyComparison(page,image,{first,second,text,whole}) {
  const review = page.locator('.remarkable-review');
  const changes = review.getByRole('group',{name:/^Change /});
  await expect(changes).toHaveCount(2);
  await expect(changes.locator('[aria-pressed=true]')).toHaveCount(0);
  const apply = review.getByRole('button',{name:'Apply decision',exact:true});
  if (!whole) {
    await changes.first().getByRole('button',{name:first,exact:true}).press('Space');
    await expect(apply).toBeDisabled();
    await changes.last().getByRole('button',{name:second,exact:true}).press('Enter');
    await expect(review.getByLabel('Merged text')).toHaveValue(text);
  } else {
    await expect(apply).toBeDisabled();
    await review.getByRole('radio',{name:'Use the '+whole+' version in both apps',exact:true}).check();
    await expect(review).toContainText('entire '+whole+' version');
    await expect(changes.getByRole('button')).toHaveCount(0);
    await expect(changes.locator('[aria-pressed=true]')).toHaveCount(0);
    await expect(review.getByLabel('Merged text')).toBeHidden();
  }
  await expect(apply).toBeEnabled();
  await review.evaluate(node=>node.scrollIntoView({block:'start',behavior:'instant'}));
  await expect(changes.first()).toBeInViewport();
  await expect(apply).toBeInViewport();
  await page.mouse.move(1,1);
  await page.screenshot({path:'/evidence/'+image+'.png'});
  stage = 'apply '+image+' and continue automatic sync';
  await apply.press('Enter');
  await expect(review.getByRole('status')).toContainText('Decision saved',{timeout:30000});
}

async function reviewTrip(page,api,headers,card,trip,id,poll,converged) {
  const progress = card.locator('.remarkable-progress');
  const toggle = progress.getByRole('switch',{name:'Synchronization'});
  const status = async () => (await resource(api,headers,'/api/v1/remarkable/sync')).value;
  const last = '/tmp/trip-last-success';
  const path = '/api/v1/notes/entries/'+id+'/content';
  const read = async () => (await api.get(path,{headers})).text();
  const edits = trip.edits[data.decision];
  if (data.automatic === 'trip-pause') {
    stage = 'pause the saved selection before two independent edits';
    await expect(toggle).toBeChecked();
    await toggle.press('Space');
    await expect(progress).toContainText('Sync paused');
    await expect(toggle).not.toBeChecked();
    const source = await api.get(path,{headers});
    expect(await source.text()).toBe(edits.common);
    await replace(api,{...headers,'Content-Type':'application/octet-stream'},path,source.headers().etag,
      Buffer.from(edits.local));
    expect(await read()).toBe(edits.local);
    expect((await status()).phase).toBe('PAUSED');
  } else if (data.automatic === 'trip-review') {
    stage = 'resume the saved selection after both edits';
    await expect(progress).toContainText('Sync paused');
    await expect(toggle).not.toBeChecked();
    await toggle.press('Space');
    if (data.decision === 'spelling') {
      stage = 'receive the peer edit while removing the escaped colon in Dagsverk';
      await expect.poll(read,poll).toBe(edits.result);
      await converged();
      await progress.getByRole('button',{name:'Refresh status'}).click();
      await expect(progress).toContainText('Up to date in the cloud');
      await expect(toggle).toBeChecked();
      await expect(card.locator('.remarkable-problem')).toHaveCount(0);
      await page.mouse.move(1,1);
      await expect(page.getByRole('tooltip')).toHaveCount(0);
      await page.setViewportSize({width:1440,height:1250});
      await page.screenshot({path:'/evidence/trip-spelling.png'});
      await page.setViewportSize({width:1440,height:1000});
      await page.locator('[data-tab=notes]').click();
      await page.locator('#notes-navigation').getByRole('button',{name:/Trip log\.md$/}).click();
      const note = page.locator('#notes-formatted');
      await expect(note).toContainText('Coast survey');
      await expect(note).toContainText('Meet: Dusk.');
      await expect(note.locator('strong').filter({hasText:/^Meet:$/})).toBeVisible();
      await waitForTripPictures(note);
      await page.mouse.move(1,1);
      await expect(page.getByRole('tooltip')).toHaveCount(0);
      await page.screenshot({path:'/evidence/trip-meeting.png'});
      console.log('PASS Desktop received the peer time and kept the local colon spelling without review');
      return;
    }
    await expect.poll(async()=> (await status()).phase,poll).toBe('ATTENTION');
    await progress.getByRole('button',{name:'Refresh status'}).click();
    stage = 'open the two overlapping paragraphs';
    // Fit the draft and choices above the fixed application bar in the same capture.
    await page.setViewportSize({width:1440,height:1600});
    await progress.getByRole('link',{name:'Compare versions of Trip log'}).click();
    await expect(page.locator('.remarkable-review .remarkable-text')).toHaveCount(3);
    expect(await page.locator('.remarkable-review .remarkable-text').allTextContents()).toEqual(
      [edits.common,edits.local,edits.peer]);
    if (data.decision === 'merge') {
      stage = 'combine the peer heading and local paragraph';
      await applyComparison(page,'trip-review',{first:'Use reMarkable',second:'Use Dagsverk',text:edits.result});
    } else {
      const name = data.decision === 'local' ? 'Dagsverk' : 'reMarkable';
      stage = 'choose the complete ' + name + ' version for both apps';
      await applyComparison(page,'trip-'+data.decision,{whole:name});
    }
    await converged();
    stage = 'read the accepted ' + data.decision + ' version';
    expect(await read()).toBe(edits.result);
    if (data.decision === 'merge') writeFileSync(last,(await status()).lastSuccess,{flag:'wx',mode:0o600});
    console.log('PASS Desktop saved the exact ' + data.decision + ' version and kept automatic sync enabled');
  } else {
    const previousSuccess = readFileSync(last,'utf8');
    const wait = 'wait for a fresh automatic pass after the peer trashed the notebook';
    stage = wait;
    await expect.poll(async()=>{
      const value = await status();
      const advanced = !!value.lastSuccess && value.lastSuccess !== previousSuccess;
      // Report only the phase and counts. Never log the status object or issue details.
      const phase = /^[A-Z_]{1,32}$/.test(value.phase) ? value.phase : 'UNKNOWN';
      stage = wait + ' (' + phase + ', queued ' + Number(value.queued) + ', review ' +
        Number(value.review) + ', new success ' + advanced + ')';
      return advanced && value.phase;
    },poll).toBe('UP_TO_DATE');
    await converged();
    stage = 'verify the saved Trip log after cloud recovery';
    expect(await read()).toBe(trip.shared);
    stage = 'confirm the automatic status after recovery';
    await progress.getByRole('button',{name:'Refresh status'}).click();
    await expect(progress).toContainText('Up to date in the cloud');
    await expect(toggle).toBeChecked();
    stage = 'reopen the restored Trip log';
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:/Trip log\.md$/}).click();
    const note = page.locator('#notes-formatted');
    await expect(note).toContainText('Hill survey');
    await expect(note).toContainText('and the key.');
    stage = 'load both images in the restored Trip log';
    await waitForTripPictures(note);
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/trip-restored.png'});
  }
}

async function checkDiagramInk(page,api,headers,poll,converged) {
  const id = readFileSync('/tmp/diagrams-id','utf8');
  const content = '/api/v1/notes/entries/'+id+'/content';
  const original = readFileSync('/tmp/diagrams.md','utf8');
  const offset = original.lastIndexOf('Bus');
  expect(offset).toBeGreaterThan(0);
  const revised = original.slice(0,offset) + 'Van' + original.slice(offset + 3);
  const status = async (polling = false) => {
    const response = await api.get(content,{headers});
    if (!response.ok()) throw new Error('HTTP ' + response.status());
    const match = response.headers().etag;
    expect(match).toBeTruthy();
    const view = await api.get('/api/v1/remarkable/diagrams/'+id,{headers:{...headers,'If-Match':match}});
    // A worker can change the review while the server paints the PNGs outside its transaction.
    // Only the bounded read polls may acquire a new snapshot. Never retry a stale save.
    if (polling && view.status() === 412) return null;
    if (!view.ok()) throw new Error('HTTP ' + view.status());
    expect(view.headers().etag).toBeTruthy();
    return view.json();
  };
  const dialog = page.locator('dialog.remarkable-diagrams');
  const select = dialog.getByRole('combobox',{name:'Choose a diagram'});
  const images = dialog.getByRole('img');
  const mode = name => dialog.getByRole('button',{name,exact:true});
  async function open() {
    await page.locator('[data-tab=notes]').click();
    await page.locator('#notes-navigation').getByRole('button',{name:'Coast route.md'}).click();
    await expect(page.locator('#notes-formatted')).toContainText('Next stop');
    await page.locator('#notes-panel .markdown-actions-trigger').click();
    await page.getByRole('menuitem',{name:'View diagrams',exact:true}).click();
    await expect(select.locator('option')).toHaveCount(4);
  }
  async function compareHeld() {
    const restored = !!data.restoredDiagrams;
    const view = await status();
    expect(view.review).toBe(!restored);
    expect(view.restored).toBe(restored);
    expect(view.figures.map(item=>!!item.ink)).toEqual([false,true,false,true]);
    expect(view.figures.map(item=>!!item.previous)).toEqual([false,false,false,true]);
    const last = view.figures[3];
    expect(last.source).toContain('Van');
    expect(last.previousSource).toContain('Bus');
    // Include both PNGs, the transparent ink and the two exact sources in the comparison.
    const hash = createHash('sha256').update(JSON.stringify(view.figures)).digest('hex');
    const file = '/tmp/diagrams-held.sha256';
    if (restored) expect(hash).toBe(readFileSync(file,'utf8'));
    else writeFileSync(file,hash,{flag:'wx',mode:0o600});
    await open();
    await select.selectOption({index:3});
    const link = dialog.getByRole('link',{name:'Compare versions'});
    if (restored) {
      await expect(link).toHaveCount(0);
      await expect(dialog).toContainText('From a restored notebook');
      await mode('Previous').click();
      await expect(images).toHaveCount(1);
      await mode('Annotated').click();
    } else {
      await expect(link).toHaveAttribute('href','#account/remarkable/review/'+id);
    }
    await expect(images).toHaveCount(3);
    await images.evaluateAll(nodes=>Promise.all(nodes.map(node=>node.decode())));
    expect(await images.nth(1).boundingBox()).toEqual(await images.last().boundingBox());
    await page.mouse.move(1,1);
    await page.screenshot({path:restored ? '/evidence/diagram-restored.png' : '/evidence/diagram-held.png'});
    expect((await (await api.get(content,{headers})).body()).equals(Buffer.from(revised))).toBe(true);
  }
  if (data.restoredDiagrams) {
    stage = 'reopen the same four diagrams and the earlier annotation without a connection after restart';
    await compareHeld();
    console.log('PASS Desktop reopened all four restored diagrams with the earlier annotation and no live review');
    return;
  }
  if (data.automatic === 'diagrams-resolve') {
    stage = 'update one paragraph after the held diagram survived backup and restore';
    const source = await api.get(content,{headers});
    expect((await source.body()).equals(Buffer.from(revised))).toBe(true);
    const prose = text => text.replace('Last stop','Harbour stop');
    await replace(api,{...headers,'Content-Type':'application/octet-stream'},content,source.headers().etag,
      Buffer.from(prose(revised)));
    stage = 'keep local prose and recover the second sequence with its pen mark';
    await page.setViewportSize({width:1440,height:1700});
    await page.getByRole('link',{name:'Compare versions of Coast route'}).click();
    const shared = prose(original);
    const body = shared.slice(shared.indexOf('# Coast route')).replaceAll('\r\n','\n');
    await applyComparison(page,'diagram-review',{first:'Use Dagsverk',second:'Use reMarkable',text:body});
    await converged();
    expect((await (await api.get(content,{headers})).body()).equals(Buffer.from(shared))).toBe(true);
    stage = 'reopen the synchronized annotations on the same two occurrences';
    const view = await status();
    expect(view.review).toBe(false);
    expect(view.figures.map(item=>!!item.ink)).toEqual([false,true,false,true]);
    expect(view.figures.some(item=>item.previous)).toBe(false);
    expect(view.figures[3].source).toContain('Bus');
    await page.setViewportSize({width:1440,height:1000});
    await open();
    await expect(page.locator('#notes-formatted')).toContainText('Harbour stop');
    await select.selectOption({index:3});
    await expect(mode('Annotated')).toHaveAttribute('aria-pressed','true');
    await expect(dialog.getByRole('link',{name:'Compare versions'})).toHaveCount(0);
    await expect(images).toHaveCount(2);
    await images.evaluateAll(nodes=>Promise.all(nodes.map(node=>node.decode())));
    await page.screenshot({path:'/evidence/diagram-resolved.png'});
    console.log('PASS Desktop kept the annotated sequence and merged local prose with automatic sync enabled');
    return;
  }
  stage = 'wait for both independently annotated diagrams';
  await expect.poll(async()=> (await status(true))?.figures.map(item=>!!item.ink),poll).toEqual([false,true,false,true]);
  stage = 'check the unchanged Markdown and open all four diagrams';
  const source = await api.get(content,{headers});
  expect((await source.body()).equals(Buffer.from(original))).toBe(true);
  await open();
  for (const [index,file] of [[1,'diagram-flow'],[3,'diagram-sequence']]) {
    stage = 'toggle ink on '+file;
    await select.selectOption({index:index-1});
    await expect(mode('Annotated')).toHaveCount(0);
    await select.selectOption({index});
    await expect(mode('Annotated')).toHaveAttribute('aria-pressed','true');
    await expect(images).toHaveCount(2);
    await images.evaluateAll(nodes=>Promise.all(nodes.map(node=>node.decode())));
    expect(await images.first().boundingBox()).toEqual(await images.last().boundingBox());
    await page.mouse.move(1,1);
    await page.screenshot({path:'/evidence/'+file+'.png'});
    const ink = await images.last().getAttribute('src');
    await mode('Diagram').click();
    await expect(images).toHaveCount(1);
    await mode('Annotated').click();
    await expect(images).toHaveCount(2);
    expect(await images.last().getAttribute('src')).toBe(ink);
  }
  await page.keyboard.press('Escape');
  await page.locator('#account').click();
  stage = 'change just the second annotated sequence from an independent editor';
  const saved = await api.put(content,{headers:{...headers,'Content-Type':'application/octet-stream',
    'If-Match':source.headers().etag},data:Buffer.from(revised)});
  expect(saved.ok()).toBe(true);
  stage = 'wait for review of the annotated layout';
  await expect.poll(async()=> (await status(true))?.review,poll).toBe(true);
  stage = 'compare the current sequence with the previous annotated sequence';
  await page.reload();
  await compareHeld();
  console.log('PASS Desktop showed ink on the right copies and held the earlier annotated sequence for review');
}

async function waitForGuideSync(api,headers,review) {
  const counts = async () => (await resource(api,headers,'/api/v1/remarkable/sync')).value;
  const poll = {timeout:120000,intervals:[500,1000,2000]};
  await expect.poll(counts,poll).toMatchObject({
    phase:'ATTENTION',automaticWrites:true,canRequest:true,queued:0,blocked:0,review
  });
}

async function checkGuideReview(page,api,headers,id,expected) {
  stage = 'hold the deleted paragraph and keep the earlier diagram review';
  const content = async () => (await api.get('/api/v1/notes/entries/'+id+'/content',{headers})).text();
  await waitForGuideSync(api,headers,2);
  expect(await content()).toBe(expected);
  const {value} = await resource(api,headers,'/api/v1/remarkable/reviews/'+id);
  expect(value).toMatchObject({reason:'LAYOUT',detachedPage:0,canUseCloud:true,canUseLocal:false});
  expect(value.originalLayout.panels).toHaveLength(4);
  expect(value.cloudLayout).toEqual(value.originalLayout);
  const accepted = expected.replace('2. Route\n\n','2. Route\n');
  expect(accepted).not.toBe(expected);
  expect(value.cloud).toBe(value.common.replace('2. Route\n\n','2. Route\n'));

  stage = 'accept the entire guide after checking the identical crops';
  await page.locator('#account').click();
  await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  await page.getByRole('link',{name:/^Compare versions of (Landing\/)?Fjord guide(\.md)?$/}).click();
  const review = page.locator('.remarkable-review');
  await expect(review).toContainText('on page 1 is linked to a deleted paragraph');
  const pictures = review.locator('.remarkable-layout img');
  await expect(pictures).toHaveCount(8);
  await pictures.evaluateAll(images=>Promise.all(images.map(image=>image.decode())));
  const apply = review.getByRole('button',{name:'Apply decision',exact:true});
  await expect(apply).toBeDisabled();
  await review.getByRole('radio',{name:'Use the reMarkable version in both apps'}).check();
  await expect(apply).toBeEnabled();
  await page.setViewportSize({width:1440,height:2200});
  await review.evaluate(node=>node.scrollIntoView({block:'start',behavior:'instant'}));
  await expect(review.locator('.alert-warning').first()).toBeInViewport();
  await expect(apply).toBeInViewport();
  await page.mouse.move(1,1);
  await page.screenshot({path:'/evidence/inline-review.png'});
  await apply.press('Enter');
  await expect(review.getByRole('status')).toContainText('Decision saved',{timeout:30000});
  await waitForGuideSync(api,headers,1);
  expect(await content()).toBe(accepted);
  console.log('PASS Desktop retained the guide, identified the lost attachment and accepted the notebook with sync on');
}

async function checkGuide(page,api,headers) {
  stage = 'receive a one-page guide while an unrelated diagram is under review';
  const path = 'Landing/Fjord guide.md';
  const url = '/api/v1/notes/resolve?' + new URLSearchParams({path});
  await expect.poll(async()=>(await api.get(url,{headers})).status(),
    {timeout:120000,intervals:[500,1000,2000]}).toBe(200);
  const {id} = await (await api.get(url,{headers})).json();
  const expected = readFileSync('/tmp/inline-note.md');
  if (data.inline === 'detached') return checkGuideReview(page,api,headers,id,expected.toString());
  const source = await api.get('/api/v1/notes/entries/'+id+'/content',{headers});
  expect((await source.body()).equals(expected)).toBe(true);
  const text = expected.toString();
  // This is a first import. Only the native paragraphs are available, including the space under each caption.
  expect(text.startsWith('# Fjord guide 🫐\nFørste stopp.\n- [ ] Add the **map** to [[Trip log]].\n'
    + '```python\nif rain:\n    wait()\n```\n## 1. Distance table' + '\n'.repeat(8) + '## 2. Route')).toBe(true);
  expect(text).toMatch(/## 1\. Distance table\s+## 2\. Route\s+## 3\. Ferry message\s+## 4\. Colour key\s+FINISH/);
  const names = text.match(/remarkable-[a-f0-9]{64}\.png/g);
  expect(names).toHaveLength(4);
  expect(new Set(names).size).toBe(4);
  for (const name of names) {
    const asset = await api.get('/api/v1/journal-assets/'+name,{headers});
    expect(asset.ok()).toBe(true);
    expect('remarkable-'+createHash('sha256').update(await asset.body()).digest('hex')+'.png').toBe(name);
  }
  stage = 'reopen the received text and all four owned pictures';
  await page.reload();
  await page.locator('#workspace').waitFor();
  await page.locator('[data-tab=notes]').click();
  const navigation = page.locator('#notes-navigation');
  await navigation.getByRole('button',{name:'Landing',exact:true}).click();
  await navigation.getByRole('button',{name:/(?:^| · )Landing\/Fjord guide\.md$/}).click();
  const note = page.locator('#notes-formatted');
  await expect(note.getByRole('heading',{name:'Fjord guide 🫐',level:1})).toBeVisible();
  await expect(note.getByRole('heading',{level:2})).toHaveCount(4);
  const task = note.getByRole('checkbox',{name:/Add the map/});
  await expect(task).toBeVisible();
  await expect(task).not.toBeChecked();
  await expect(note.locator('strong')).toHaveText('map');
  await expect(note).toContainText('FINISH');
  await expect(note.locator('[data-wiki-reference="Trip log"]')).toHaveAttribute('data-resolved','true');
  await expect(note.getByRole('button',{name:'Copy code',exact:true})).toBeVisible();
  await expect(note).toContainText('if rain:\n    wait()');
  const pictures = note.locator('img[data-wiki-embed]');
  await expect(pictures).toHaveCount(4);
  await page.setViewportSize({width:1440,height:1960});
  for (const picture of await pictures.all()) {
    await picture.scrollIntoViewIfNeeded();
    await expect(picture).toHaveAttribute('src',/^blob:/);
    await picture.evaluate(img=>img.decode());
  }
  await note.locator('p, h1').first().evaluate(node=>node.scrollIntoView({block:'start',behavior:'instant'}));
  for (const picture of await pictures.all()) await expect(picture).toBeInViewport({ratio:0.99});
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  await page.screenshot({path:'/evidence/inline-panels.png'});
  await page.setViewportSize({width:1440,height:1000});
  await page.screenshot({path:'/evidence/inline-text.png'});
  await waitForGuideSync(api,headers,1);
  console.log('PASS Desktop received the entire guide and four distinct owned previews with the earlier review intact');
}

async function prepareNotes(api,headers) {
  for (const path of ['Studio','Studio/Research']) {
    const reply = await api.post('/api/v1/notes/folders',{headers,data:{path}});
    if (!reply.ok()) throw new Error('HTTP ' + reply.status());
  }
  await createNote(api,headers,'Studio/Workshop.md','# Test note\nPlan\n');
  await createNote(api,headers,'Studio/Private notes.md');
  if (data.checklist) await prepareJournal(api,headers);
}

async function createNote(api,headers,path,source = '# Test note\n') {
  const reply = await api.put('/api/v1/notes/files?' + new URLSearchParams({path}), {
    headers:{...headers,'Content-Type':'application/octet-stream','If-None-Match':'*'},data:Buffer.from(source)
  });
  if (!reply.ok()) throw new Error('HTTP ' + reply.status());
  return reply;
}

const journal = '/tmp/journal.json';
const dayLabel = '/api/v1/day-labels/2026-10-26';

async function resource(api,headers,path) {
  const response = await api.get(path,{headers});
  if (!response.ok()) throw new Error('HTTP ' + response.status());
  const tag = response.headers().etag;
  expect(tag).toBeTruthy();
  return {value:await response.json(),tag};
}

async function replace(api,headers,path,tag,value,status=200) {
  const response = await api.put(path,{headers:{...headers,'If-Match':tag},data:value});
  if (response.status() !== status) throw new Error('HTTP ' + response.status());
}

async function prepareJournal(api,headers) {
  stage = 'configure selected journal and events folders';
  const settings = '/api/v1/notes/settings';
  await replace(api,headers,settings,(await resource(api,headers,settings)).tag,
    {journalFolder:'Studio/Journal',eventsFolder:'Studio/Meetings',assetsFolder:'assets'});
  // Monday and its week have the same canonical source UUID, but need distinct notebook bindings.
  const subscriptionId = randomUUID(), eventKey = 'ad'.repeat(32);
  const event = {uid:'field-team',recurrenceId:'2026-10-26T09:00:00Z',title:'Weekly meeting'};
  const frontmatter = '\uFEFF---\r\n# Keep the comment\r\ntimekeeper-event: ' +
    JSON.stringify({subscriptionId,eventKey,event}) + '\r\n---\r\n';
  const notes = [
    {path:'Studio/Journal/2026-10-26.md',api:'/api/v1/day-notes/2026-10-26/content',
      original:'Field notes\r\n',peer:'Checked the northern trail\r\n',merged:'Checked the northern trail\r\n'},
    {path:'Studio/Journal/2026-W44.md',api:'/api/v1/week-notes/2026-W44',
      original:'# Expedition\r\nCheck the route\r\nPrepare report  \r\n',
      peer:'# Expedition\r\nRoute confirmed\r\nPrepare report  \r\n',
      local:'# Expedition\r\nCheck the route\r\nReport submitted  \r\n',
      merged:'# Expedition\r\nRoute confirmed\r\nReport submitted  \r\n'},
    {path:'Studio/Meetings/event-' + subscriptionId + '-' + eventKey + '.md',
      api:'/api/v1/event-notes/' + subscriptionId + '/' + eventKey,event,frontmatter,
      original:'Minutes\r\nNext steps\r\n',peer:'Decisions\r\nNext steps\r\n',
      local:'Minutes\r\nActions\r\n',merged:'Decisions\r\nActions\r\n'}
  ];
  for (const note of notes) {
    stage = 'create ' + note.path;
    const created = await createNote(api,headers,note.path,(note.frontmatter || '') + note.original);
    note.id = (await created.json()).id;
    const {value,tag} = await resource(api,headers,note.api);
    expect(value.body).toBe(note.original);
    note.tag = tag;
  }
  expect(new Set(notes.map(note=>note.id)).size).toBe(3);
  writeFileSync(journal,JSON.stringify(notes),{flag:'wx',mode:0o600});
}

async function editJournal(api,headers) {
  stage = 'edit the day label independently of the daily text';
  await replace(api,headers,dayLabel,(await resource(api,headers,dayLabel)).tag,{text:'Travel'});
  for (const note of JSON.parse(readFileSync(journal,'utf8'))) {
    if (!note.local) continue;
    stage = 'independent edit and stale retry for ' + note.path;
    await replace(api,headers,note.api,note.tag,{body:note.local});
    await replace(api,headers,note.api,note.tag,{body:note.original},412);
  }
  console.log('PASS local day label, independent week and event edits and rejected stale retries');
}

async function verifyJournal(page,navigation,api,headers) {
  stage = 'read back the day label and journal history';
  expect((await resource(api,headers,dayLabel)).value.text).toBe('Travel');
  const history = await api.get('/api/v1/day-notes/2026-10-26/history',{headers});
  if (!history.ok()) throw new Error('HTTP ' + history.status());
  const {items,current} = await history.json();
  expect(current).toMatchObject({noteVersion:2,labelVersion:1,label:'Travel'});
  expect(items.map(item=>item.resource)).toEqual(['NOTE','LABEL','NOTE']);
  expect(items[2].build).toEqual(items[0].build);
  expect(items[2].client.authentication).toBe('INTERNAL');
  for (const note of JSON.parse(readFileSync(journal,'utf8'))) {
    stage = 'verify merged journal source for ' + note.path;
    const {value,tag} = await resource(api,headers,note.api);
    expect(tag).not.toBe(note.tag);
    expect(value.body).toBe(note.merged);
    const bytes = Buffer.from((note.frontmatter || '') + note.merged);
    const file = await api.get('/api/v1/notes/entries/' + note.id + '/content',{headers});
    if (!file.ok() || !(await file.body()).equals(bytes)) throw new Error();
    if (note.event) {
      expect(value.event).toEqual(note.event);
      const download = await api.get(note.api + '/markdown',{headers});
      if (!download.ok() || download.headers().etag !== tag || !(await download.body()).equals(bytes)) throw new Error();
    }
  }
  stage = 'open the merged week in Notes';
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Journal$/}).click();
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Journal\/2026-W44\.md$/}).click();
  await expect(page.locator('#notes-formatted')).toContainText('Route confirmed');
  await expect(page.locator('#notes-formatted')).toContainText('Report submitted');
  await expect(page.locator('#notes-outline').getByRole('button',{name:'Expedition',exact:true})).toBeVisible();
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  await page.screenshot({path:'/evidence/journal-week.png',fullPage:true});
  console.log('PASS daily body and label, weekly merge, event identity and exact frontmatter in the packaged application');
}

const titles = ['Check field notes','Send report'];
const checklist = '# Fieldwork\n\n- [ ] Check field notes\n- [ ] Send report\n';
const history = '/tmp/checklist.json';

async function linkedTasks(api,headers) {
  const response = await api.get('/api/v1/tasks?limit=500',{headers});
  if (!response.ok()) throw new Error('HTTP ' + response.status());
  const items = (await response.json()).items;
  return titles.map(title => {
    const matches = items.filter(item => item.summary === title);
    if (matches.length !== 1) throw new Error();
    return matches[0];
  });
}

async function prepareChecklist(api,headers) {
  stage = 'create checklist and record work';
  await createNote(api,headers,'Studio/Checklist.md',checklist);
  const tasks = await linkedTasks(api,headers);
  const response = await api.post('/api/v1/activities',{
    headers:{...headers,'Idempotency-Key':randomUUID()},
    data:{taskId:tasks[0].id,summary:'Inspect measurements',labelIds:[],
      start:'2025-10-25T12:00:00Z',end:'2025-10-25T12:05:00Z'}
  });
  if (!response.ok()) throw new Error('HTTP ' + response.status());
  const activity = await response.json();
  // The private tmpfs survives only until the application rehearsal ends.
  writeFileSync(history,JSON.stringify({ids:tasks.map(task=>task.id),activity}),{flag:'wx',mode:0o600});
}

async function checkTasks(page,navigation,api,headers) {
  stage = data.complete ? 'complete two tasks in Notes' : 'reopen tasks from the peer';
  const original = JSON.parse(readFileSync(history,'utf8'));
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Checklist\.md$/}).click();
  const panel = page.locator('#notes-panel');
  for (const title of titles) {
    const checkbox = panel.getByRole('checkbox',{name:'Task: ' + title,exact:true});
    await expect(checkbox).toBeVisible();
    await expect(checkbox).not.toBeChecked();
    if (data.complete) await checkbox.check();
  }
  if (data.complete) {
    await panel.getByRole('button',{name:'Formatted',exact:true}).press('ControlOrMeta+s');
    await expect(panel.locator('.notes-footer > [role=status]')).toHaveText('Saved');
  }
  stage = 'unchanged task identities and work history';
  const tasks = await linkedTasks(api,headers);
  expect(tasks.map(task=>task.id)).toEqual(original.ids);
  expect(tasks.map(task=>task.status)).toEqual(titles.map(()=>data.complete ? 'COMPLETED' : 'NOT_STARTED'));
  const activity = await api.get('/api/v1/activities/' + original.activity.id,{headers});
  if (!activity.ok()) throw new Error('HTTP ' + activity.status());
  expect(await activity.json()).toEqual(original.activity);
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  await page.screenshot({path:'/evidence/tasks-' + (data.complete ? 'completed' : 'reopened') + '.png',fullPage:true});
  if (data.complete) {
    stage = 'authored checklist source';
    await panel.locator('button[aria-controls="notes-body"]').click();
    await expect(panel.locator('#notes-body')).toHaveValue(checklist.replaceAll('[ ]','[x]'));
    await page.mouse.move(1,1);
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.screenshot({path:'/evidence/tasks-markdown.png',fullPage:true});
  }
  console.log('PASS Desktop ' + (data.complete ? 'completed' : 'reopened') + ' both linked tasks with original work');
}

async function verifyImportedNotes(page,navigation,api,headers) {
  stage = 'reopen peer text edit';
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Workshop\.md$/}).click();
  await expect(page.locator('#notes-formatted')).toContainText('Field notes');
  await expect(page.locator('#notes-formatted')).toContainText('Bring the trail map');
  await expect(page.locator('#notes-formatted')).toContainText('Shared plan');
  await expect(page.locator('#notes-formatted')).toContainText('Meet at the lake');
  await page.locator('#notes-panel button[aria-controls="notes-body"]').click();
  await expect(page.locator('#notes-body')).toHaveValue('# Field notes\nBring the trail map\nShared plan\nMeet at the lake 🐦\n');
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  if (!data.restored) await page.screenshot({path:'/evidence/peer-append.png',fullPage:true});
  await verifyDrawing(page,navigation,api,headers);
}

async function verifyDrawing(page,navigation,api,headers) {
  const filename = png=>'remarkable-' + createHash('sha256').update(png).digest('hex') + '.png';
  const original = readFileSync('/desktop-fixture/panel.png');
  const png = data.pen ? readFileSync('/tmp/' + data.pen + '.png') : original;
  const name = filename(png);
  const baseline = readFileSync('/desktop-fixture/note.md','utf8');
  const link = '![[' + filename(original) + ']]';
  if (!baseline.endsWith(link)) throw new Error();
  const source = Buffer.from(baseline.slice(0,-link.length) + '![[' + name + ']]');
  stage = 'locate imported note';
  const path = 'Studio/Ink and images.md';
  const note = await api.get('/api/v1/notes/resolve?' + new URLSearchParams({path}),{headers});
  if (!note.ok()) throw new Error('HTTP ' + note.status());
  const content = '/api/v1/notes/entries/' + (await note.json()).id + '/content';
  stage = 'open imported drawing in Notes';
  await page.setViewportSize({width:1440,height:1550});
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Ink and images\.md$/}).click();
  await page.mouse.move(1,1);
  await expect(page.locator('#notes-formatted')).toContainText('Første avsnitt.');
  stage = 'one embedded journal image';
  const image = page.locator('#notes-formatted img[data-wiki-embed]');
  await expect(image).toHaveCount(1);
  stage = 'load owned PNG';
  await image.scrollIntoViewIfNeeded();
  await expect(image).toHaveAttribute('src',/^blob:/,{timeout:30000});
  stage = 'decode owned PNG';
  await image.evaluate(img => img.decode());
  await expect.poll(() => image.evaluate(img => img.naturalWidth)).toBe(png.readUInt32BE(16));
  stage = 'exact stored PNG bytes';
  const stored = await api.get('/api/v1/journal-assets/' + name,{headers});
  if (!stored.ok()) throw new Error('HTTP ' + stored.status());
  if (!(await stored.body()).equals(png)) throw new Error();
  stage = 'decoded PNG pixels';
  // Compare decoded pixels without making an extra request to the private blob URL.
  const matches = await image.evaluate(async (img, base64) => {
    const bytes = Uint8Array.from(atob(base64),c=>c.charCodeAt(0));
    const expected = await createImageBitmap(new Blob([bytes],{type:'image/png'}));
    try {
      const {width,height} = expected;
      if (img.naturalWidth !== width || img.naturalHeight !== height) return false;
      const canvas = Object.assign(document.createElement('canvas'),{width,height});
      const ctx = canvas.getContext('2d',{willReadFrequently:true});
      const pixels = source => {
        ctx.clearRect(0,0,width,height);
        ctx.drawImage(source,0,0);
        return ctx.getImageData(0,0,width,height).data;
      };
      const actual = pixels(img);
      return pixels(expected).every((value,i)=>actual[i] === value);
    } finally { expected.close(); }
  },png.toString('base64'));
  if (!matches) throw new Error();
  stage = 'unchanged worker Markdown';
  const saved = await api.get(content,{headers});
  if (!saved.ok() || !(await saved.body()).equals(source)) throw new Error();
  stage = 'capture drawing';
  await expect(image).toBeInViewport({ratio:1});
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  const capture = data.pen ? data.pen + '.png' : data.restored ? 'restored-drawing.png' : 'remarkable-drawing.png';
  await page.screenshot({path:'/evidence/' + capture,fullPage:true});
  console.log('PASS Desktop verified the Markdown bytes, stored PNG and every rendered pixel in ' + capture);
}

async function pinnedNote(page,card,moved) {
  stage = 'follow a direct rule after excluding its parent';
  await card.getByRole('link',{name:'Choose notes and folders'}).click();
  const rules = page.locator('.remarkable-selection');
  const open = name => rules.getByRole('button',{name:'Open folder ' + name,exact:true}).click();
  const choice = name => rules.getByLabel('Include ' + name,{exact:true});
  if (!moved) {
    await open('Studio');
    await open('Coast');
    await expect(choice('Wind.md')).toBeChecked();
    await rules.getByRole('button',{name:'Keep on move (Tide.md)'}).press('Enter');
    await expect(choice('Tide.md')).toHaveAccessibleDescription('Included directly');
    await rules.getByRole('navigation',{name:'Selection folder path'}).getByRole('button',{name:'Studio'}).click();
    await choice('Coast').uncheck();
    await rules.getByRole('button',{name:'Save selection'}).click();
    await expect(rules.getByRole('status')).toContainText('Selection saved',{timeout:30000});
    await open('Studio');
    await expect(choice('Coast')).not.toBeChecked();
    await open('Coast');
    await expect(choice('Wind.md')).toHaveAccessibleDescription('Not selected');
    await expect(choice('Wind.md')).not.toBeChecked();
  }
  const note = choice(moved ? 'Tide chart.md' : 'Tide.md');
  await expect(note).toBeChecked();
  await expect(note).toHaveAccessibleDescription('Included directly');
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  await page.screenshot({path:'/evidence/' + (moved ? 'pin-moved.png' : 'pin-saved.png'),fullPage:true});
  if (moved) {
    await open('Studio');
    await expect(choice('Coast')).toHaveAccessibleDescription('Excluded');
    await open('Coast');
    await expect(choice('Wind.md')).toBeVisible();
    await expect(choice('Wind.md')).not.toBeChecked();
    await expect(choice('Tide.md')).toHaveCount(0);
    console.log('PASS Desktop retained the direct rule and kept Coast and Wind outside the selection');
  }
}

async function checkLayoutChoices(review) {
  stage = 'verify that unsafe text decisions explicitly stop synchronization';
  await expect(review.getByRole('radio',{checked:true})).toHaveCount(0);
  await expect(review.getByRole('button',{name:'Apply decision'})).toBeDisabled();
  await expect(review.getByRole('radio',{name:/in both apps/})).toHaveCount(0);
  for (const label of ['Keep the Dagsverk text','Use the reMarkable text in this note','Merge the text myself']) {
    await review.getByRole('radio',{name:label,exact:true}).check();
    await expect(review.getByRole('button',{name:'Save text and stop syncing this note'})).toBeEnabled();
    await expect(review.getByText(/The reMarkable notebook stays as it is/)).toBeVisible();
  }
  await review.getByRole('radio',{name:'Keep both and stop syncing this note'}).check();
  await expect(review.getByRole('button',{name:'Save a separate copy'})).toBeEnabled();
  await expect(review.getByText(/The reMarkable notebook stays as it is/)).toBeHidden();
}

async function compareRoute(page,issues,removed) {
  stage = 'inspect a changed placement on the restored Route page';
  const message = removed ? 'The image is missing from this page' : 'The image position, size or crop has changed';
  await issues.filter({hasText:'Route'}).getByRole('link',{name:/Compare versions/}).press('Enter');
  const review = page.locator('.remarkable-review');
  await review.getByRole('button',{name:'Page 2 · ' + message}).press('Enter');
  const title = review.getByRole('heading',{name:'Page 2 of 2'});
  await expect(title).toBeFocused();
  await expect(title).toHaveAccessibleDescription(message);
  await expect(review.locator('.remarkable-text')).toHaveCount(3);
  expect(await review.locator('.remarkable-text').allTextContents()).toEqual([routeSource,routeSource,routeSource]);
  const images = review.locator('.remarkable-layout img');
  await expect(images).toHaveCount(removed ? 2 : 3);
  await images.evaluateAll(items=>Promise.all(items.map(item=>item.decode())));
  if (!removed) expect(await images.first().getAttribute('src')).toBe(await images.last().getAttribute('src'));
  await checkLayoutChoices(review);
  await title.focus();
  const name = removed ? 'missing' : 'moved';
  await page.mouse.move(1,1);
  await expect(page.getByRole('tooltip')).toHaveCount(0);
  await page.screenshot({path:'/evidence/route-' + name + '.png',fullPage:true});
  await review.getByRole('link',{name:'Back to reMarkable'}).click();
  console.log('PASS Desktop explained the ' + name + ' placement and preserved the original text');
}

async function resolveLayout(page,api,headers) {
  async function content(path) {
    const result = await api.get('/api/v1/notes/resolve?' + new URLSearchParams({path:'Studio/' + path}),{headers});
    if (!result.ok()) throw new Error('HTTP ' + result.status());
    return '/api/v1/notes/entries/' + (await result.json()).id + '/content';
  }
  stage = 'open the real layout comparison';
  await page.locator('#account').click();
  await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  await page.getByRole('link',{name:/^Compare versions of Route(\.md)?$/}).press('Enter');
  const review = page.locator('.remarkable-review');
  const keep = review.getByRole('radio',{name:'Keep both and stop syncing this note'});
  const save = review.getByRole('button',{name:'Save a separate copy'});
  await checkLayoutChoices(review);
  await review.getByRole('button',{name:'Next page'}).press('Enter');
  await expect(review.locator('.remarkable-text')).toHaveCount(3);
  expect(await review.locator('.remarkable-text').allTextContents()).toEqual([routeSource,routeSource,routeSource]);
  const panels = review.locator('.remarkable-layout img');
  await expect(panels).toHaveCount(3);
  await panels.evaluateAll(images=>Promise.all(images.map(image=>image.decode())));
  const local = review.getByRole('img',{name:'Graphic from the current note for page 2'});
  const before = await local.getAttribute('src');
  expect(before).not.toBe(await panels.first().getAttribute('src'));
  await expect(keep).toBeChecked();
  await expect(save).toBeEnabled();
  await page.screenshot({path:'/evidence/route-layout.png',fullPage:true});

  stage = 'edit only the linked PNG from an independent client';
  const image = await content('Route.png');
  const original = await api.get(image,{headers});
  const png = readFileSync('/desktop-fixture/panel.png');
  if (!original.ok() || (await original.body()).equals(png)) throw new Error();
  const result = await api.put(image,{
    headers:{...headers,'Content-Type':'application/octet-stream','If-Match':original.headers().etag},data:png
  });
  if (!result.ok()) throw new Error('HTTP ' + result.status());
  stage = 'refuse a stale copy and require a new choice';
  const answer = page.waitForResponse(response=>response.request().method()==='PUT' &&
    new URL(response.url()).pathname.startsWith('/api/v1/remarkable/reviews/'));
  await save.press('Enter');
  expect((await answer).status()).toBe(412);
  await expect(review.getByRole('alert')).toContainText('The versions changed');
  await expect(review).toContainText('since the conflict was first detected');
  await expect(panels).toHaveCount(3);
  await local.evaluate(image=>image.decode());
  expect(await local.getAttribute('src')).not.toBe(before);
  expect(await local.evaluate(image=>Math.max(image.naturalWidth,image.naturalHeight))).toBeLessThanOrEqual(512);
  await expect(keep).not.toBeChecked();
  await expect(review.getByRole('button',{name:'Apply decision'})).toBeDisabled();
  await page.screenshot({path:'/evidence/route-refreshed.png',fullPage:true});

  stage = 'save both versions and verify the native download';
  const downloaded = page.waitForEvent('download');
  await review.getByRole('button',{name:'Current notebook'}).click();
  const archive = readFileSync(await (await downloaded).path());
  expect(archive.subarray(0,4).toString('hex')).toBe('504b0304');
  await keep.press('Space');
  await save.press('Enter');
  const name = 'Route (reMarkable).rmdoc';
  await expect(review).toContainText('Saved ' + name + ' beside the note.');
  await page.setViewportSize({width:1440,height:1000});
  await page.mouse.move(1,1);
  await page.screenshot({path:'/evidence/route-saved.png',fullPage:true});
  const copy = await api.get(await content(name),{headers});
  const note = await api.get(await content('Route.md'),{headers});
  const current = await api.get(image,{headers});
  if (!copy.ok() || !note.ok() || !current.ok() || !(await copy.body()).equals(archive) ||
      !(await current.body()).equals(png) ||
      await note.text() !== routeSource) throw new Error();
  console.log('PASS same page with updated Dagsverk graphic, stale choice rejected, both sources and native copy verified');
}

try {
  if (check) {
    stage = 'start the requested browser';
    const page = await browser.newPage();
    await page.setContent('<title>Dagsverk</title>');
    await expect(page).toHaveTitle('Dagsverk');
  } else {
    if (data.setup) console.log('Desktop browser',engine,browser.version());
    await exercise();
  }
} catch (error) {
  // Errors and Playwright traces can include login and code-bearing requests.
  const reason = /^HTTP [0-9]{3}$/.test(error.message) ? error.message :
    ['ECONNREFUSED','ECONNRESET','EPIPE','Socket timeout','Timeout','socket hang up','SSL','certificate']
    .find(name => String(error.message).includes(name));
  console.error('Desktop fixture failed during ' + stage + (reason ? ' (' + reason + ')' : ''));
  process.exitCode = 1;
} finally {
  await browser.close();
}
