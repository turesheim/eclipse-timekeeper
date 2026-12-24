// Only used inside check_application.py's private namespace with an empty browser profile.
import {chromium, expect, request} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';

const origin = 'https://127.0.0.1:8443';
const data = JSON.parse(readFileSync(0, 'utf8'));
const browser = await chromium.launch({args:['--disable-dev-shm-usage']});
let stage = 'account setup';

async function exercise() {
  const context = await browser.newContext({baseURL:origin, ignoreHTTPSErrors:true, locale:'en-GB',
    viewport:{width:1440,height:1000}});
  context.setDefaultTimeout(30000);
  if (!data.reopen) await setupAccount(context);

  stage = 'synthetic notes';
  // Keep the independent writer separate from the signed-in browser's cookie jar.
  const api = await request.newContext({baseURL:origin,ignoreHTTPSErrors:true});
  const headers = {Authorization:'Bearer ' + data.token};
  if (!data.reopen) await prepareNotes(api,headers);
  stage = 'Desktop sign-in';
  const page = await context.newPage();
  await page.goto('/web/');
  await page.locator('#auth-mode').selectOption('token');
  await page.locator('#token').fill(data.token);
  await page.locator('#login-form [type="submit"]').click();
  await page.locator('#workspace').waitFor();
  if (data.reopen) {
    await verifyImportedNotes(page,api,headers);
    await api.dispose();
    return;
  }
  await page.locator('#account').click();
  await page.locator('#account-navigation a[href="#account/remarkable"]').click();
  const card = page.locator('.remarkable-connection');

  stage = 'one-time registration';
  const input = card.getByLabel('One-time code',{exact:true});
  await input.fill(data.code);
  await input.press('Enter');
  await card.getByRole('button',{name:'Check connection'}).click();
  await expect(card).toContainText('2 items in the cloud index',{timeout:30000});
  if ((await card.innerText()).includes(data.code)) throw new Error();
  await page.screenshot({path:'/evidence/remarkable-index.png',fullPage:true});

  stage = 'recursive selection';
  await card.getByRole('link',{name:'Choose notes and folders'}).click();
  const scope = page.locator('.remarkable-selection');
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
  stage = 'local disconnect';
  await scope.getByRole('link',{name:'Back to reMarkable'}).click();
  page.once('dialog',dialog=>dialog.accept());
  await card.getByRole('button',{name:'Disconnect'}).click();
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

async function prepareNotes(api,headers) {
  for (const path of ['Studio','Studio/Research']) {
    const reply = await api.post('/api/v1/notes/folders',{headers,data:{path}});
    if (!reply.ok()) throw new Error('HTTP ' + reply.status());
  }
  await createNote(api,headers,'Studio/Workshop.md','# Test note\nPlan\n');
  await createNote(api,headers,'Studio/Private notes.md');
}

async function createNote(api,headers,path,source = '# Test note\n') {
  const reply = await api.put('/api/v1/notes/files?' + new URLSearchParams({path}), {
    headers:{...headers,'Content-Type':'application/octet-stream','If-None-Match':'*'},data:Buffer.from(source)
  });
  if (!reply.ok()) throw new Error('HTTP ' + reply.status());
  return reply;
}

async function verifyImportedNotes(page,api,headers) {
  const source = readFileSync('/desktop-fixture/note.md');
  const png = readFileSync('/desktop-fixture/panel.png');
  const name = 'remarkable-' + createHash('sha256').update(png).digest('hex') + '.png';
  if (!source.toString('utf8').endsWith('![[' + name + ']]')) throw new Error();
  stage = 'locate imported note';
  const path = 'Studio/Ink and images.md';
  const note = await api.get('/api/v1/notes/resolve?' + new URLSearchParams({path}),{headers});
  if (!note.ok()) throw new Error('HTTP ' + note.status());
  const content = '/api/v1/notes/entries/' + (await note.json()).id + '/content';
  await page.locator('[data-tab=notes]').click();
  const navigation = page.locator('#notes-navigation');
  await navigation.getByRole('button',{name:'Studio',exact:true}).click();
  stage = 'reopen peer text edit';
  await navigation.getByRole('button',{name:/(?:^| · )Studio\/Workshop\.md$/}).click();
  await expect(page.locator('#notes-formatted')).toContainText('Field notes');
  await expect(page.locator('#notes-formatted')).toContainText('Shared plan');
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
  await page.screenshot({path:'/evidence/remarkable-drawing.png',fullPage:true});
  console.log('PASS Desktop rendered every worker PNG pixel, stored PNG and Markdown bytes unchanged');
}

try {
  await exercise();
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
