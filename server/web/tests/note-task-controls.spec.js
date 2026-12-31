import {chooseTodayDate} from './today-calendar.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {noteEntry} from './note-entry.js';
import {notesSource,saveMarkdown,appendEditorText} from './editor-interactions.js';
import {captureScreenshot} from './screenshots.js';

async function setup(page,request,locale='en-GB'){
  const username='note-tasks-'+randomUUID().slice(0,8),password='Synthetic task improvement password';
  expect((await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false}})).status()).toBe(201);
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(username);await page.locator('#password').fill(password);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveText('Up to date');
  const client=browserRequest(page),identity=await(await client.get('/api/v1/auth/session')).json();
  const api=async(method,path,data,headers={})=>{const response=await client.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...(method==='POST'?{'Idempotency-Key':randomUUID()}:{}),...headers}});expect(response.ok(),method+' '+path+': '+response.status()).toBe(true);return response;};
  const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'Europe/Oslo',locale},{'If-Match':profile.headers().etag});await page.reload();await expect(page.locator('#workspace')).toBeVisible();return api;
}

const put=async(api,path,text)=>(await api('PUT','/notes/files?'+new URLSearchParams({path}),Buffer.from(text),{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json();
async function openNote(page,path){await page.locator('#refresh').click();await expect(page.locator('#status')).toHaveText('Up to date');await page.locator('[data-tab=notes]').click();await noteEntry(page.locator('#notes-navigation'),path).click();const root=page.locator('#notes-panel');await root.getByRole('button',{name:'Formatted',exact:true}).click();await expect(root.locator('.ProseMirror')).toBeVisible();return root;}
async function caret(paragraph){await paragraph.evaluate(node=>{node.closest('[contenteditable=true]').focus();const range=document.createRange();range.selectNodeContents(node);range.collapse(false);const selection=getSelection();selection.removeAllRanges();selection.addRange(range);document.dispatchEvent(new Event('selectionchange'));});}
async function taskAction(root,paragraph,label='Edit task details'){
  await caret(paragraph);const action=root.getByRole('button',{name:label,exact:true});await expect(action).toBeVisible();await expect(action.locator('.bi-plus-circle')).toHaveAttribute('aria-hidden','true');
  await expect.poll(async()=>{const a=await action.boundingBox(),c=await paragraph.evaluate(node=>node.closest('li').querySelector(':scope > input[type=checkbox]').getBoundingClientRect().toJSON());return a.x+a.width<c.x&&Math.abs(a.y+a.height/2-c.y-c.height/2)<2;}).toBe(true);
  const box=await action.boundingBox();expect(box.width).toBeGreaterThanOrEqual(24);expect(box.width).toBeLessThanOrEqual(28);expect(box.height).toBeLessThanOrEqual(28);return action;
}
async function edit(root,paragraph){await(await taskAction(root,paragraph)).click();const dialog=root.locator('.note-task-dialog');await expect(dialog).toBeVisible();await expect(dialog.getByLabel('Priority',{exact:true})).toBeEnabled();return dialog;}
const tasks=async api=>(await(await api('GET','/tasks?limit=500')).json()).items;

test('journal task details show editable daily and weekly schedule defaults',async({page,request})=>{
  const api=await setup(page,request),date='2026-12-31',week='2026-W53';
  const dailyNote=await api('GET','/day-notes/'+date),weeklyNote=await api('GET','/week-notes/'+week);
  await api('PUT','/day-notes/'+date,{body:'- [ ] Daily review\n'},{'If-Match':dailyNote.headers().etag});
  await api('PUT','/week-notes/'+week,{body:'- [ ] Weekly review\n'},{'If-Match':weeklyNote.headers().etag});
  // The account may already have this day open with the pre-seed body.
  await page.goto('/web/?day='+date);
  await expect(page.locator('#today-title')).toHaveAttribute('data-date',date);

  const daily=page.locator('#today-note-editor');
  await expect(daily.locator('li p')).toHaveText('Daily review');
  let dialog=await edit(daily,daily.locator('li p'));
  const notes=dialog.locator('textarea[name=bodyContent]');
  await notes.fill('');
  await notes.pressSequentially(';dd ');
  await expect(notes).toHaveValue(/^\d{4}-\d{2}-\d{2} $/);
  await notes.press('ControlOrMeta+z');
  await expect(notes).toHaveValue(';dd');
  await expect(dialog.getByLabel('Scheduled day',{exact:true})).toHaveValue(date);
  await expect(dialog.getByLabel('Due',{exact:true})).toHaveValue(date);
  await dialog.getByRole('button',{name:'Cancel',exact:true}).click();

  await page.locator('#today-month-grid [data-week="'+week+'"]').click();
  const weekly=page.locator('#today-week-note-editor');
  dialog=await edit(weekly,weekly.locator('li p'));
  await expect(dialog.getByLabel('Scheduled day',{exact:true})).toHaveValue('2026-12-28');
  await expect(dialog.getByLabel('Due',{exact:true})).toHaveValue('2027-01-03');
  for(const key of ['scheduled_day','deadline'])await dialog.locator('[data-task-row='+key+'] summary').click();
  await dialog.getByLabel('Scheduled day',{exact:true}).fill('2026-12-30');
  await dialog.getByLabel('Due',{exact:true}).fill('2027-01-05');
  await dialog.getByRole('button',{name:'Save',exact:true}).click();
  await expect(dialog).toBeHidden();
  expect((await tasks(api)).find(task=>task.summary==='Weekly review')).toMatchObject({
    scheduledDate:'2026-12-30',due:{kind:'DATE',date:'2027-01-05'}
  });
});

test('weekly notes support nested task details, client-only assignment and keyboard dismissal',async({page,request})=>{
  const api=await setup(page,request),client=await(await api('POST','/clients',{name:'Weekly client',color:'#176653'})).json();await chooseTodayDate(page,'2026-11-04');const weekButton=page.locator('#today-month-grid [data-week]').first(),week=await weekButton.getAttribute('data-week'),previous=await api('GET','/week-notes/'+week);
  await api('PUT','/week-notes/'+week,{body:'- [ ] Weekly task\n'},{'If-Match':previous.headers().etag});await page.locator('#refresh').click();await expect(page.locator('#status')).toHaveText('Up to date');await weekButton.click();const root=page.locator('#today-week-note-editor'),dialog=await edit(root,root.locator('li p'));
  await dialog.getByLabel('Client',{exact:true}).selectOption(client.id);await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();expect((await tasks(api))[0].clientId).toBe(client.id);await expect(root).toBeVisible();
  await edit(root,root.locator('li p'));await page.keyboard.press('Escape');await expect(dialog).toBeHidden();await expect(root).toBeVisible();await expect(root.locator('.ProseMirror')).toBeFocused();
  await chooseTodayDate(page,'2026-11-04');await expect(root).toBeHidden();await expect(page.locator('#today-note-editor')).toBeVisible();
});

test('read-only note viewers cannot open or materialize task details',async({page,request,browser})=>{
  const api=await setup(page,request);await put(api,'Readonly tasks.md','- [ ] Private task\n');const token=await(await api('POST','/auth/tokens',{name:'Task detail reader',permissions:['read'],expiresAt:null})).json(),context=await browser.newContext({baseURL:process.env.TIMEKEEPER_WEB_URL,ignoreHTTPSErrors:true,locale:'en-GB'});
  try{const reader=await context.newPage(),writes=[];reader.on('request',request=>{if(request.method()==='POST'&&request.url().endsWith('/notes/tasks/resolve'))writes.push(request.url());});await reader.goto('/web/');await reader.locator('#auth-mode').selectOption('token');await reader.locator('#token').fill(token.token);await reader.locator('#login-form button[type=submit]').click();await expect(reader.locator('#workspace')).toBeVisible();const root=await openNote(reader,'Readonly tasks.md');await root.locator('li p').click();await expect(root.locator('.note-task-action')).toBeHidden();const source=await notesSource(reader);await source.focus();await source.press('ArrowRight');await expect(root.locator('.note-task-action')).toBeHidden();expect(writes).toEqual([]);}
  finally{await context.close();}
});

test('sign-out clears a pending task dialog and a late resolve cannot reopen it',async({page,request})=>{
  const api=await setup(page,request);await put(api,'Late task.md','- [ ] Private pending task\n');const root=await openNote(page,'Late task.md');let release,arrive;const gate=new Promise(resolve=>{release=resolve;}),started=new Promise(resolve=>{arrive=resolve;});
  await page.route('**/api/v1/notes/tasks/resolve',async route=>{const response=await route.fetch();arrive();await gate;await route.fulfill({response});});
  try{await caret(root.locator('li p'));await root.getByRole('button',{name:'Edit task details',exact:true}).click();await started;await expect(root.locator('.note-task-dialog')).toBeVisible();await api('POST','/auth/logout',{});await page.evaluate(()=>document.getElementById('refresh').click());await expect(page.locator('#login-form')).toBeVisible();release();await expect(page.locator('.note-task-dialog[open]')).toHaveCount(0);await expect(root.locator('.note-task-dialog')).not.toContainText('Private pending task');}
  finally{release();}
});

test('rich task controls edit the selected duplicate with exact source and deadline precision',async({page,request})=>{
  const api=await setup(page,request),client=await(await api('POST','/clients',{name:'Chosen client',color:'#176653'})).json(),project=await(await api('POST','/projects',{name:'Chosen project',clientId:client.id,icon:'code'})).json();
  const text='\uFEFF---\r\ncustom: [preserved, metadata]\r\n---\r\n# Work 😀\r\n- [ ] Same **title**\r\n  - [ ] Same **title**\r\n';const entry=await put(api,'Task properties.md',text),before=await api('GET','/notes/entries/'+entry.id+'/content');
  const root=await openNote(page,'Task properties.md'),paragraph=root.locator('li li p').first(),dialog=await edit(root,paragraph);
  for(const key of ['scheduled_day','deadline'])await dialog.locator('[data-task-row='+key+'] summary').click();
  await dialog.getByLabel('Client',{exact:true}).selectOption(client.id);await dialog.getByLabel('Project',{exact:true}).selectOption(project.id);
  await expect(dialog.locator('.task-client-swatch')).toHaveCSS('background-color','rgb(23, 102, 83)');
  await expect(dialog.locator('[data-project-icon="code"]')).toBeVisible();
  await dialog.getByLabel('Scheduled day',{exact:true}).fill('2026-11-20');await dialog.getByLabel('Deadline type',{exact:true}).selectOption('DATE_TIME');await dialog.getByLabel('Due',{exact:true}).fill('2026-11-21');await dialog.getByLabel('Deadline time',{exact:true}).fill('12:13:14');await expect(dialog.getByLabel('Deadline time zone',{exact:true})).toHaveValue('Europe/Oslo');await dialog.getByLabel('Priority',{exact:true}).selectOption('HIGH');await dialog.getByLabel('Notes',{exact:true}).fill('Task notes\nSecond line');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();
  const values=await tasks(api),chosen=values.find(task=>task.priority==='HIGH');expect(values).toHaveLength(2);expect(chosen).toMatchObject({projectId:project.id,scheduledDate:'2026-11-20',due:{kind:'DATE_TIME',date:'2026-11-21',time:'12:13:14',timeZone:'Europe/Oslo'},body:{format:'TEXT',content:'Task notes\nSecond line'}});
  expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe(text);expect((await api('GET','/notes/entries/'+entry.id+'/content')).headers().etag).toBe(before.headers().etag);
  const current=await api('GET','/tasks/'+chosen.id),due={...chosen.due,time:'12:13:14.123456789'};await api('PUT','/tasks/'+chosen.id+'/timing',{start:null,due},{'If-Match':current.headers().etag});
  const again=await edit(root,root.locator('li li p').first());await again.getByLabel('Notes',{exact:true}).fill('Only notes changed');await again.getByRole('button',{name:'Save',exact:true}).click();await expect(again).toBeHidden();expect((await(await api('GET','/tasks/'+chosen.id)).json()).due).toEqual(due);
  await appendEditorText(root.locator('.ProseMirror > h1'),' prose');await saveMarkdown(root);expect((await(await api('GET','/tasks/'+chosen.id)).json()).projectId).toBe(project.id);
});

test('source mode ignores code examples, opens real tasks and flushes the current draft',async({page,request})=>{
  const api=await setup(page,request);await put(api,'Source tasks.md','```md\n- [ ] Example\n```\n\n- [ ] Actual\n');const root=await openNote(page,'Source tasks.md'),source=await notesSource(page);
  await source.focus();await source.evaluate(input=>{const at=input.value.indexOf('Example')+2;input.setSelectionRange(at,at);input.dispatchEvent(new Event('select'));});await source.press('ArrowRight');await expect(root.locator('.note-task-action')).toBeHidden();
  await source.fill('```md\n- [ ] Example\n```\n\n- [ ] Actual revised\n');await source.evaluate(input=>{const at=input.value.indexOf('Actual')+3;input.setSelectionRange(at,at);input.dispatchEvent(new Event('select'));});await source.press('ArrowRight');await root.getByRole('button',{name:'Edit task details',exact:true}).click();const dialog=root.locator('.note-task-dialog');await expect(dialog.getByLabel('Priority',{exact:true})).toBeEnabled();await expect(dialog.locator('.note-task-title')).toHaveText('Actual revised');await dialog.getByLabel('Priority',{exact:true}).selectOption('LOW');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();expect((await tasks(api)).map(task=>[task.summary,task.priority])).toEqual([['Actual revised','LOW']]);await expect(source).toBeFocused();
});

test('a stale task retains dialog changes until explicit reload',async({page,request})=>{
  const api=await setup(page,request);await put(api,'Stale task.md','- [ ] Review\n');const root=await openNote(page,'Stale task.md'),dialog=await edit(root,root.locator('li p'));const task=(await tasks(api))[0],current=await api('GET','/tasks/'+task.id);await api('PUT','/tasks/'+task.id+'/importance',{priority:'HIGH',flagged:true,urgent:false},{'If-Match':current.headers().etag});
  await dialog.getByLabel('Notes',{exact:true}).fill('Keep my draft');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog.getByRole('alert')).toBeVisible();await expect(dialog.getByLabel('Notes',{exact:true})).toHaveValue('Keep my draft');await expect(dialog.getByRole('button',{name:'Save',exact:true})).toBeDisabled();
  page.once('dialog',dialog=>dialog.accept());await dialog.getByRole('button',{name:'Reload task',exact:true}).click();await expect(dialog.getByLabel('Priority',{exact:true})).toHaveValue('HIGH');await dialog.getByLabel('Notes',{exact:true}).fill('Reviewed draft');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();expect((await(await api('GET','/tasks/'+task.id)).json()).flagged).toBe(true);
});

test('source validator retry accepts metadata-only changes but retains a peer-edited note',async({page,request})=>{
  const api=await setup(page,request),entry=await put(api,'Source retry.md','- [ ] Source retry\n'),root=await openNote(page,'Source retry.md');let calls=0,peer=false;
  await page.route('**/api/v1/notes/tasks/resolve',async route=>{
    if(++calls===1){if(peer){const current=await api('GET','/notes/entries/'+entry.id+'/content');await api('PUT','/notes/entries/'+entry.id+'/content',Buffer.from('- [ ] Peer changed source\n'),{'Content-Type':'application/octet-stream','If-Match':current.headers().etag});}return route.fulfill({status:412,contentType:'application/problem+json',body:JSON.stringify({type:'urn:timekeeper:problem:stale-version',title:'Stale version',status:412,code:'STALE_VERSION'})});}return route.continue();
  });
  let dialog=await edit(root,root.locator('li p'));expect(calls).toBe(2);await dialog.getByRole('button',{name:'Cancel',exact:true}).click();peer=true;calls=0;
  await caret(root.locator('li p'));await root.getByRole('button',{name:'Edit task details',exact:true}).click();dialog=root.locator('.note-task-dialog');await expect(dialog.getByRole('alert')).toBeVisible();await expect(dialog.getByRole('button',{name:'Save',exact:true})).toBeDisabled();expect(calls).toBe(1);await expect(root.locator('li p')).toHaveText('Source retry');await dialog.getByRole('button',{name:'Cancel',exact:true}).click();
});

test('an uncertain task save is read back without repeating the write',async({page,request})=>{
  const api=await setup(page,request),client=await(await api('POST','/clients',{name:'Unknown result client',color:'#176653'})).json(),project=await(await api('POST','/projects',{name:'Unknown result project',clientId:client.id,icon:null})).json();await put(api,'Uncertain task.md','- [ ] Verify\n');const root=await openNote(page,'Uncertain task.md'),dialog=await edit(root,root.locator('li p'));let writes=0;
  await page.route('**/api/v1/tasks/*',async route=>{if(route.request().method()!=='PUT')return route.continue();writes++;await route.fetch();await route.fulfill({status:503,contentType:'application/problem+json',body:JSON.stringify({type:'urn:timekeeper:problem:unavailable',title:'Unavailable',status:503,code:'UNAVAILABLE'})});});
  await dialog.getByLabel('Client',{exact:true}).selectOption(client.id);await dialog.getByLabel('Project',{exact:true}).selectOption(project.id);await dialog.getByLabel('Notes',{exact:true}).fill('Applied once');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog.getByLabel('Notes',{exact:true})).toHaveValue('Applied once');await expect(dialog.getByRole('button',{name:'Save',exact:true})).toBeDisabled();await dialog.getByRole('button',{name:'Check saved result',exact:true}).click();await expect(dialog).toBeHidden();expect(writes).toBe(1);expect((await tasks(api))[0].body.content).toBe('Applied once');
});

for(const locale of ['en-GB','nb-NO'])test('daily task dialog fits both themes and narrow screens in '+locale,async({page,request})=>{
  const api=await setup(page,request,locale),nb=locale==='nb-NO';await put(api,'journal/2026-11-02.md','- [ ] Daily task\n');await chooseTodayDate(page,'2026-11-02');const root=page.locator('#today-note-editor');await expect(root.locator('.ProseMirror li p')).toBeVisible();await caret(root.locator('li p'));await root.getByRole('button',{name:nb?'Rediger oppgavedetaljer':'Edit task details',exact:true}).click();const dialog=root.locator('.note-task-dialog');await expect(dialog.locator('select[name=priority]')).toBeEnabled();
  for(const width of [1200,320])for(const theme of ['timekeeper','timekeeper-dark']){await page.setViewportSize({width,height:900});await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=theme==='timekeeper'?'light':'dark';},theme);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);const modal=page.locator('.note-task-dialog[open]');
    await expect(modal.locator('[type=submit]')).toBeInViewport({ratio:1});
    expect(await modal.evaluate(node=>[node,node.querySelector('#fields,.note-task-fields')].every(el=>el.scrollWidth<=el.clientWidth))).toBe(true);
    await captureScreenshot(page,{path:`test-results/desktop-note-task-${locale}-${theme}-${width}.png`});
    expect((await new AxeBuilder({page}).include('.note-task-dialog[open]').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);}
  await dialog.getByRole('button',{name:nb?'Avbryt':'Cancel',exact:true}).click();await expect(dialog).toBeHidden();
  for(const width of [1200,320])for(const theme of ['timekeeper','timekeeper-dark']){await page.setViewportSize({width,height:900});await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=theme==='timekeeper'?'light':'dark';},theme);await taskAction(root,root.locator('li p'),nb?'Rediger oppgavedetaljer':'Edit task details');await captureScreenshot(page,{path:`test-results/note-task-action-${locale}-${theme}-${width}.png`});}
});
