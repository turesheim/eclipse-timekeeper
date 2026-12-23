import {chooseTodayDate} from './today-calendar.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {navigateView} from './navigation.js';
import {clickNoteAction} from './editor-interactions.js';
import {noteEntry} from './note-entry.js';
import {captureScreenshot} from './screenshots.js';

test.beforeAll(async({request})=>{
  const headers={Origin:new URL(process.env.TIMEKEEPER_WEB_URL).origin},status=await request.get('/api/v1/auth/status',{headers});
  if((await status.json()).setupRequired){const reply=await request.post('/api/v1/auth/setup',{headers,data:{code:process.env.TIMEKEEPER_WEB_SETUP_CODE,username:'browser-admin',password:process.env.TIMEKEEPER_WEB_PASSWORD,displayName:'browser-admin',email:'browser-admin@example.invalid'}});expect(reply.status()).toBe(200);await request.post('/api/v1/auth/logout',{headers:{...headers,'X-CSRF-Token':(await reply.json()).csrf}});}
});
async function fresh(page,request){
  const username='retirement-'+randomUUID().slice(0,8),password='Synthetic client retirement passphrase';
  expect((await request.post('/api/v1/admin/users',{headers:{Authorization:'Bearer '+process.env.TIMEKEEPER_WEB_TOKEN},data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false}})).status()).toBe(201);
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(username);await page.locator('#password').fill(password);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveText('Up to date');
  const http=browserRequest(page),identity=await(await http.get('/api/v1/auth/session')).json();
  const api=async(method,path,data,headers={})=>{const reply=await http.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...(method==='POST'?{'Idempotency-Key':randomUUID()}:{}),...headers}});expect(reply.ok(),method+' '+path+' '+reply.status()).toBe(true);return reply;};
  const active=await(await api('POST','/clients',{name:'Current client',color:'#176653'})).json(),finished=await(await api('POST','/clients',{name:'Finished client',color:'#6750a4'})).json();
  const change=async(client,retired)=>{const before=await api('GET','/clients/'+client.id);return api('PUT','/clients/'+client.id,{name:client.name,color:client.color,retired},{'If-Match':before.headers().etag});};
  return {api,active,finished,change};
}
const clientRow=(page,name)=>page.locator('#clients tbody tr').filter({has:page.locator('td:first-child').filter({hasText:new RegExp('^'+name+'$')})});
async function save(page){await page.locator('#save').click();await expect(page.locator('#editor')).toBeHidden();await expect(page.locator('#status')).toHaveText('Up to date');}
async function openNote(page,path){
  await navigateView(page,'notes');const nav=page.locator('#notes-navigation'),expand=page.locator('#titlebar-sidebars').getByRole('button',{name:'Expand left sidebar',exact:true});if(await expand.isVisible())await expand.click();await nav.getByRole('button',{name:'Refresh',exact:true}).click();await expect(nav.locator('[role=tree]')).toHaveAttribute('aria-busy','false');
  if(!await noteEntry(nav,path).isVisible())await noteEntry(nav,'Notes').click();await noteEntry(nav,path).click();await expect(page.locator('#notes-document-title')).toBeVisible();
}
async function noteChoice(page){await clickNoteAction(page,page.locator('#notes-panel'),'Associate with client or project');const dialog=page.getByRole('dialog',{name:'Associate with client or project',exact:true});await expect(dialog.getByLabel('Note client',{exact:true})).toBeEnabled();return dialog;}

test('retire and restore hide empty clients from new assignments while retaining their records',async({page,request})=>{
  const {api,active,finished}=await fresh(page,request);await page.reload();await navigateView(page,'clients');await clientRow(page,finished.name).getByRole('button',{name:'Edit',exact:true}).click();await page.getByLabel('Client status',{exact:true}).selectOption('true');await save(page);
  await expect(clientRow(page,finished.name)).toHaveCount(0);expect((await(await api('GET','/clients/'+finished.id)).json()).retired).toBe(true);
  await navigateView(page,'tasks');await expect(page.locator('#tasks-navigation').getByRole('button',{name:finished.name,exact:true})).toHaveCount(0);await page.locator('#tasks-panel').getByRole('button',{name:'New task',exact:true}).click();await expect(page.locator('#field-clientId option[value="'+finished.id+'"]')).toHaveCount(0);await expect(page.locator('#field-clientId option[value="'+active.id+'"]')).toHaveCount(1);await page.keyboard.press('Escape');
  await api('GET','/notes');await api('POST','/notes/folders',{path:'Notes'});await api('PUT','/notes/files?path=Notes%2FUnassigned.md',Buffer.from('# Unassigned note\n'),{'Content-Type':'application/octet-stream','If-None-Match':'*'});await openNote(page,'Notes/Unassigned.md');const dialog=await noteChoice(page);await expect(dialog.getByLabel('Note client',{exact:true}).locator('option[value="'+finished.id+'"]')).toHaveCount(0);await dialog.getByRole('button',{name:'Cancel',exact:true}).click();
  await navigateView(page,'clients');await page.getByLabel('Show retired clients',{exact:true}).focus();await page.keyboard.press('Space');await expect(page.getByLabel('Show retired clients',{exact:true})).toBeChecked();await expect(clientRow(page,finished.name)).toContainText('Retired');
  for(const width of [1200,320])for(const theme of ['timekeeper','timekeeper-dark']){await page.setViewportSize({width,height:900});await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=theme==='timekeeper'?'light':'dark';},theme);expect((await new AxeBuilder({page}).include('#clients-panel').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);await clientRow(page,finished.name).scrollIntoViewIfNeeded();await captureScreenshot(page,{path:`test-results/retired-clients-${theme}-${width}.png`});}
  await clientRow(page,finished.name).getByRole('button',{name:'Edit',exact:true}).click();await expect(page.getByLabel('Client status',{exact:true})).toHaveValue('true');await page.getByLabel('Client status',{exact:true}).selectOption('false');await save(page);await page.getByLabel('Show retired clients',{exact:true}).uncheck();await expect(clientRow(page,finished.name)).toBeVisible();expect((await(await api('GET','/clients/'+finished.id)).json()).retired).toBe(false);
});

test('retired client work, task and note associations survive viewing and unrelated edits',async({page,request})=>{
  const {api,finished,change}=await fresh(page,request),project=await(await api('POST','/projects',{name:'Historical project',clientId:finished.id,icon:null})).json(),task=await(await api('POST','/tasks',{summary:'Historical task',projectId:project.id,parentTaskId:null,url:null})).json(),work=await(await api('POST','/work-sessions',{clientId:finished.id,projectId:project.id,summary:'Historical work',start:'2026-11-02T08:00:00Z',end:'2026-11-02T09:00:00Z'})).json();
  await api('GET','/notes');await api('POST','/notes/folders',{path:'Notes'});const source='# Historical note\r\n\r\nKeep this exact prose.\r\n',entry=await(await api('PUT','/notes/files?path=Notes%2FHistorical.md',Buffer.from(source),{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json(),association='/notes/client?'+new URLSearchParams({sourceType:entry.sourceType,sourceKey:entry.sourceKey}),before=await api('GET',association);await api('PUT',association,{clientId:finished.id,projectId:project.id},{'If-Match':before.headers().etag});await change(finished,true);await page.reload();
  await chooseTodayDate(page,'2026-11-02');await expect(page.locator('#today-sessions')).toContainText(finished.name);await expect(page.locator('#today-sessions')).toContainText('1h');await page.getByRole('button',{name:'Edit work session',exact:true}).click();await expect(page.getByLabel('Client',{exact:true})).toHaveValue(finished.id);await expect(page.getByLabel('Project (optional)',{exact:true})).toHaveValue(project.id);await page.getByLabel('Summary',{exact:true}).fill('Historical work revised');await save(page);
  const after=await(await api('GET','/work-sessions/'+work.id)).json();for(const key of ['clientId','projectId','start','end'])expect(after[key]).toBe(work[key]);
  await navigateView(page,'tasks');
  const historical=page.locator('#tasks-list').getByRole('button',{name:'Open task Historical task',exact:true});
  await expect(historical).toBeVisible();
  await expect(page.locator('#tasks-navigation')).not.toContainText(finished.name);
  await expect(page.locator('#tasks-navigation')).not.toContainText(project.name);
  await expect(historical).not.toContainText(finished.name);
  await historical.click();await page.locator('#task-details').getByRole('button',{name:'Edit task',exact:true}).click();await expect(page.locator('#field-clientId')).toHaveValue(finished.id);await expect(page.locator('#field-projectId')).toHaveValue(project.id);await page.locator('#field-summary').fill('Historical task revised');await save(page);expect((await(await api('GET','/tasks/'+task.id)).json()).projectId).toBe(project.id);
  await openNote(page,'Notes/Historical.md');await expect(page.locator('#notes-panel .note-client-label')).toContainText(finished.name);const dialog=await noteChoice(page);await expect(dialog.getByLabel('Note client',{exact:true})).toHaveValue(finished.id);await expect(dialog.getByLabel('Note project',{exact:true})).toHaveValue(project.id);await dialog.getByRole('button',{name:'Save',exact:true}).click();expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe(source);
  await navigateView(page,'projects');await expect(page.locator('#projects')).toContainText(finished.name);await expect(page.locator('#projects')).toContainText(project.name);await page.getByRole('button',{name:'New project',exact:true}).click();await expect(page.getByLabel('Client',{exact:true}).locator('option[value="'+finished.id+'"]')).toHaveCount(0);
});

test('note task details omit retired choices and retain an existing retired assignment',async({page,request})=>{
  const {api,active,finished,change}=await fresh(page,request),project=await(await api('POST','/projects',{name:'Retained project',clientId:finished.id,icon:null})).json(),other=await(await api('POST','/projects',{name:'Other retired project',clientId:finished.id,icon:null})).json();
  await api('GET','/notes');await api('POST','/notes/folders',{path:'Notes'});
  const put=async(path,text)=>(await api('PUT','/notes/files?'+new URLSearchParams({path}),Buffer.from(text),{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json();
  const source='- [ ] Keep historical assignment\r\n',entry=await put('Notes/Historical task.md',source);await put('Notes/New task.md','- [ ] New assignment\n');
  const association='/notes/client?'+new URLSearchParams({sourceType:entry.sourceType,sourceKey:entry.sourceKey}),before=await api('GET',association);await api('PUT',association,{clientId:finished.id,projectId:project.id},{'If-Match':before.headers().etag});await change(finished,true);await page.reload();await expect(page.locator('#status')).toHaveText('Up to date');
  const root=page.locator('#notes-panel'),edit=async path=>{
    await openNote(page,path);await root.getByRole('button',{name:'Formatted',exact:true}).click();const paragraph=root.locator('li p');await expect(paragraph).toBeVisible();
    await paragraph.evaluate(node=>{node.closest('[contenteditable=true]').focus();const range=document.createRange();range.selectNodeContents(node);range.collapse(false);const selection=getSelection();selection.removeAllRanges();selection.addRange(range);document.dispatchEvent(new Event('selectionchange'));});
    await root.getByRole('button',{name:'Edit task details',exact:true}).click();const dialog=root.locator('.note-task-dialog');await expect(dialog.getByLabel('Priority',{exact:true})).toBeEnabled();return dialog;
  };
  let dialog=await edit('Notes/New task.md');await expect(dialog.getByLabel('Client',{exact:true}).locator('option[value="'+finished.id+'"]')).toHaveCount(0);await expect(dialog.getByLabel('Client',{exact:true}).locator('option[value="'+active.id+'"]')).toHaveCount(1);for(const id of [project.id,other.id])await expect(dialog.getByLabel('Project',{exact:true}).locator('option[value="'+id+'"]')).toHaveCount(0);await dialog.getByRole('button',{name:'Cancel',exact:true}).click();
  dialog=await edit('Notes/Historical task.md');await expect(dialog.getByLabel('Client',{exact:true})).toHaveValue(finished.id);await expect(dialog.getByLabel('Project',{exact:true})).toHaveValue(project.id);await expect(dialog.getByLabel('Project',{exact:true}).locator('option[value="'+other.id+'"]')).toHaveCount(0);await dialog.getByLabel('Notes',{exact:true}).fill('Historical details revised');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();
  const task=(await(await api('GET','/tasks?limit=500')).json()).items.find(task=>task.summary==='Keep historical assignment');expect(task.projectId).toBe(project.id);expect(task.body.content).toBe('Historical details revised');expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe(source);
});

test('stale retirement preserves the draft and read-only clients can inspect but cannot change status',async({page,request,browser})=>{
  const {api,finished,change}=await fresh(page,request);await page.reload();await navigateView(page,'clients');await clientRow(page,finished.name).getByRole('button',{name:'Edit',exact:true}).click();await page.getByLabel('Client status',{exact:true}).selectOption('true');await change(finished,false);let writes=0;page.on('request',r=>{if(r.method()==='PUT'&&new URL(r.url()).pathname==='/api/v1/clients/'+finished.id)writes++;});await page.locator('#save').click();await expect(page.locator('#editor-error')).not.toBeEmpty();await expect(page.getByLabel('Client status',{exact:true})).toHaveValue('true');expect(writes).toBe(1);expect((await(await api('GET','/clients/'+finished.id)).json()).retired).toBe(false);await page.keyboard.press('Escape');await change(finished,true);
  const token=(await(await api('POST','/auth/tokens',{name:'Read-only retired clients',permissions:['read'],expiresAt:null})).json()).token,context=await browser.newContext({baseURL:process.env.TIMEKEEPER_WEB_URL,ignoreHTTPSErrors:true});
  try{const read=await context.newPage();await read.goto('/web/');await read.locator('#auth-mode').selectOption('token');await read.locator('#token').fill(token);await read.locator('#login-form button[type=submit]').click();await expect(read.locator('#status')).toHaveText('Up to date');await navigateView(read,'clients');await expect(clientRow(read,finished.name)).toHaveCount(0);await read.getByLabel('Show retired clients',{exact:true}).check();await expect(clientRow(read,finished.name)).toContainText('Retired');await expect(clientRow(read,finished.name).getByRole('button',{name:'Edit',exact:true})).toBeDisabled();}finally{await context.close();}
});

test('Norwegian client status and retired-list recovery fit narrow screens',async({page,request})=>{
  const {api,finished,change}=await fresh(page,request);await change(finished,true);const profile=await api('GET','/me');await api('PUT','/me',{zoneId:(await profile.json()).zoneId,locale:'nb-NO'},{'If-Match':profile.headers().etag});await page.reload();await page.locator('#account').click();await page.locator('#account-navigation a[href="#account/clients"]').click();await page.setViewportSize({width:320,height:900});await page.getByLabel('Vis avsluttede kunder',{exact:true}).check();await expect(clientRow(page,finished.name)).toContainText('Avsluttet');await clientRow(page,finished.name).getByRole('button',{name:'Rediger',exact:true}).click();await expect(page.getByLabel('Kundestatus',{exact:true})).toHaveValue('true');expect((await new AxeBuilder({page}).include('#editor').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);await captureScreenshot(page,{path:'test-results/retired-client-nb-320.png'});
});


test('calendar mappings retain an assigned retired client and omit it for a new subscription',async({page,request})=>{
  const {api,active,finished,change}=await fresh(page,request),feed=await request.post(process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE+'/feeds',{data:{body:'BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Dagsverk//Retired mapping test//EN\r\nEND:VCALENDAR\r\n'}});expect(feed.status()).toBe(201);
  await api('POST','/calendar-subscriptions',{name:'Historical calendar',clientId:finished.id,url:(await feed.json()).url,visible:true});await change(finished,true);await page.reload();await page.locator('#account').click();await page.locator('#account-navigation a[href="#account/calendars"]').click();const row=page.locator('#calendar-subscription-list > li').filter({hasText:'Historical calendar'});await expect(row).toContainText(finished.name);await row.getByRole('button',{name:/Edit/}).click();const dialog=page.locator('#calendar-subscription-editor');await expect(dialog.locator('select[name=clientId]')).toHaveValue(finished.id);await dialog.getByRole('button',{name:'Cancel',exact:true}).click();
  await page.locator('#calendar-subscription-add').click();await expect(dialog.locator('select[name=clientId] option[value="'+finished.id+'"]')).toHaveCount(0);await expect(dialog.locator('select[name=clientId]')).toHaveValue(active.id);
});
