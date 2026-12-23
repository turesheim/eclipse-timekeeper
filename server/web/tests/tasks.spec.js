import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {dateInZone} from '../src/model.js';
import {captureScreenshot} from './screenshots.js';

async function login(page,user){await page.goto('/web/');await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(user.username);await page.locator('#password').fill(user.password);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveText('Up to date');}
async function apiFor(page){const client=browserRequest(page),identity=await(await client.get('/api/v1/auth/session')).json();return async(method,path,data,headers={})=>{const result=await client.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...(method==='POST'?{'Idempotency-Key':randomUUID()}:{}),...headers}});expect(result.ok(),`${method} ${path}: ${result.status()}`).toBe(true);return result;};}
async function setup(page,request,{locale='en-GB',remoteCount=6}={}){
  const user={username:'tasks-'+randomUUID().slice(0,8),password:'Private task browser account password'};
  expect((await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{...user,email:user.username+'@example.invalid',displayName:user.username,administrator:false}})).status()).toBe(201);
  await login(page,user);let api=await apiFor(page);const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'Europe/Oslo',locale},{'If-Match':profile.headers().etag});
  const today=dateInZone(Date.now(),'Europe/Oslo'),clientA=await(await api('POST','/clients',{name:'Client A',color:'#176653'})).json(),clientB=await(await api('POST','/clients',{name:'Client B',color:'#6750a4'})).json();
  const project=await(await api('POST','/projects',{name:'Mylyn category',clientId:clientA.id,icon:'code'})).json();
  const native={};for(const [key,summary,projectId]of [['local','Local task',null],['linked','Imported review',project.id],['done','Finished task',null],['urgent','Urgent task',null]])native[key]=await(await api('POST','/tasks',{summary,projectId,parentTaskId:null,url:null})).json();
  const change=async(key,part,data)=>{const current=await api('GET','/tasks/'+native[key].id);await api('PUT','/tasks/'+native[key].id+'/'+part,data,{'If-Match':current.headers().etag});};
  await change('local','planning',{status:'NOT_STARTED',scheduledDate:today,completedAt:null});
  await change('linked','external-references',{providerId:'mylyn',repositoryId:'https://tracker.example.invalid',externalId:'M-42',externalUrl:'https://tracker.example.invalid/browse/M-42'});
  await change('linked','metadata',{tags:[],categories:['Review'],links:[]});await change('linked','timing',{start:null,due:{kind:'DATE',date:'1999-01-01'}});
  await change('done','planning',{status:'COMPLETED',scheduledDate:today,completedAt:new Date().toISOString()});await change('urgent','importance',{priority:'NORMAL',flagged:false,urgent:true});
  const special=['UID:undated\nSUMMARY:Calendar undated\nCATEGORIES:Team','UID:past\nSUMMARY:Calendar old\nDUE;VALUE=DATE:19990101','UID:future\nSUMMARY:Calendar future\nDUE;VALUE=DATE:20990101','UID:today\nSUMMARY:Calendar today\nDUE;VALUE=DATE:'+today.replaceAll('-',''),'UID:done\nSUMMARY:Calendar completed\nSTATUS:COMPLETED','UID:cancelled\nSUMMARY:Calendar cancelled\nSTATUS:CANCELLED'];
  const values=Array.from({length:remoteCount},(_,index)=>special[index]||`UID:remote-${index}\nSUMMARY:Remote task ${index}\nCATEGORIES:Team`),body='BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Dagsverk//Tasks browser//EN\r\n'+values.map(value=>'BEGIN:VTODO\r\nDTSTAMP:20260101T000000Z\r\n'+value.replaceAll('\n','\r\n')+'\r\nEND:VTODO\r\n').join('')+'END:VCALENDAR\r\n';
  const feed=await(await request.post(process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE+'/feeds',{data:{body}})).json();const subscription=await(await api('POST','/calendar-subscriptions',{name:'Task calendar',clientId:clientB.id,visible:true,includeEvents:false,includeTodos:true,url:feed.url})).json();
  await expect.poll(async()=>((await(await api('GET','/calendar-tasks?limit=500')).json()).items.length)).toBe(remoteCount);
  await page.reload();await expect(page.locator('html')).toHaveAttribute('lang',locale);await expect(page.locator('#workspace')).toBeVisible();api=await apiFor(page);await page.locator('[data-tab=tasks]').click();await expect(page.locator('#tasks-list')).toHaveAttribute('aria-busy','false');
  return {api,user,native,clientA,clientB,project,subscription,feed,today};
}
const filter=(page,name)=>page.locator('#tasks-navigation').getByRole('button',{name,exact:true});
const row=(page,title)=>page.locator('#tasks-list').getByRole('button',{name:'Open task '+title,exact:true});
const taskItem=(page,title)=>page.locator('#tasks-list > li').filter({has:page.getByRole('button',{name:'Open task '+title,exact:true})});

test('Google and Microsoft task names do not display opaque provider IDs',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0});
  for(const providerId of ['google','microsoft']){
    const summary=providerId==='google'?'Oppdater signatur med informasjon om nettbutikk og TicketCo.':'Microsoft task title';
    const task=await api('POST','/tasks',{summary,projectId:null,parentTaskId:null,url:null}),value=await task.json();
    await api('PUT','/tasks/'+value.id+'/external-references',{providerId,repositoryId:'private-account/list',externalId:'Z3A1RjR2MzRnUWo0dzVvSA',externalUrl:null},{'If-Match':task.headers().etag});
    await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();await expect(row(page,summary)).toBeVisible();await expect(row(page,summary).locator('.tasks-task-title')).toHaveText(summary);
    await row(page,summary).click();await expect(page.locator('#task-details-title')).toHaveText(summary);await page.locator('#task-details').getByRole('button',{name:'Close',exact:true}).click();
    expect((await(await api('GET','/tasks/'+value.id)).json()).externalReferences[0].externalId).toBe('Z3A1RjR2MzRnUWo0dzVvSA');
  }
});

test('task tools default to unfinished work and navigation resizes with pointer and keyboard',async({page,request})=>{
  await setup(page,request);const panel=page.locator('#tasks-panel'),tools=panel.getByRole('toolbar',{name:'Task tools',exact:true}),separator=panel.getByRole('separator',{name:'Resize task navigation',exact:true});
  await expect(tools.getByRole('button',{name:'New task',exact:true})).toBeVisible();await expect(tools.getByRole('button',{name:'Refresh tasks',exact:true})).toBeVisible();await expect(tools.getByRole('checkbox',{name:'Hide completed tasks',exact:true})).toBeChecked();await expect(row(page,'Finished task')).toHaveCount(0);
  await separator.focus();await separator.press('End');await expect(separator).toHaveAttribute('aria-valuenow','480');await separator.press('ArrowLeft');await expect(separator).toHaveAttribute('aria-valuenow','460');await separator.press('Home');await expect(separator).toHaveAttribute('aria-valuenow','180');
  const box=await separator.boundingBox();await page.mouse.move(box.x+box.width/2,box.y+30);await page.mouse.down();await page.mouse.move(box.x+104,box.y+30);await page.mouse.up();const width=await separator.getAttribute('aria-valuenow');expect(Number(width)).toBeGreaterThan(250);
  await filter(page,'Today').click();await page.locator('[data-tab=today]').click();await page.locator('[data-tab=tasks]').click();await expect(separator).toHaveAttribute('aria-valuenow',width);
  for(const theme of ['timekeeper','timekeeper-dark']){
    await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=theme==='timekeeper-dark'?'dark':'light';},theme);
    for(const viewport of [{width:1440,height:900},{width:320,height:720}]){await page.setViewportSize(viewport);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);await captureScreenshot(page,{path:`test-results/task-tools-${theme}-${viewport.width}.png`});}
  }
  await expect(separator).toBeHidden();await expect(tools).toBeVisible();
});

test('the task popup completes and reopens a task',async({page,request})=>{
  const {api,native,today}=await setup(page,request,{remoteCount:0});
  const open=row(page,'Local task'),detail=page.locator('#task-details');
  const completed=detail.getByRole('checkbox',{name:'Completed',exact:true});
  const close=detail.getByRole('button',{name:'Close',exact:true});
  await open.click();
  await expect(completed).not.toBeChecked();
  await close.press('Tab');
  await expect(completed).toBeFocused();
  await completed.press('Space');
  await expect(completed).toBeEnabled();
  await expect(completed).toBeChecked();
  await expect(detail.locator('.task-metadata')).toContainText('Completed');
  const path='/tasks/'+native.local.id;
  const saved=await(await api('GET',path)).json();
  expect(saved).toMatchObject({status:'COMPLETED',scheduledDate:today});
  expect(saved.completedAt).toBeTruthy();

  await close.click();
  await expect(open).toHaveCount(0);
  await page.locator('#tasks-hide-completed').uncheck();
  await open.click();
  await expect(completed).toBeChecked();
  await completed.press('Space');
  await expect(completed).toBeEnabled();
  await expect(detail.locator('.task-metadata')).toContainText('Not started');
  expect(await(await api('GET',path)).json()).toMatchObject({status:'NOT_STARTED',scheduledDate:today,completedAt:null});
  await close.click();
  await expect(taskItem(page,'Local task').getByRole('checkbox')).not.toBeChecked();
  await open.click();
  await expect(completed).not.toBeChecked();
});

test('task checkboxes synchronize source Markdown and popup controls start and stop real tracking',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0}),source='- [ ] ==Important== @Client_A #work\n',entry=await(await api('PUT','/notes/files?path=Tracking.md',Buffer.from(source),{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json();
  await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();const title='==Important== @Client_A #work',open=row(page,title),item=taskItem(page,title),checkbox=item.getByRole('checkbox');
  await expect(open.locator('mark')).toHaveText('Important');await expect(open.locator('.markdown-client-mention')).toHaveText('@Client_A');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  const task=(await(await api('GET','/tasks?limit=500')).json()).items.find(value=>value.summary===title);
  let release,held=false;const pending=new Promise(resolve=>{release=resolve;});const pattern='**/api/v1/tasks/'+task.id;
  await page.route(pattern,async route=>{
    if(route.request().method()!=='GET'||held)return route.continue();
    const response=await route.fetch();held=true;await pending;await route.fulfill({response});
  });
  try{
    await checkbox.check();await expect.poll(()=>held).toBe(true);
    await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    await expect(checkbox).toBeChecked();await expect(checkbox).toBeDisabled();
    release();await expect(open).toHaveCount(0);
  }finally{release();await page.unrouteAll({behavior:'wait'});}
  expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe(source.replace('[ ]','[x]'));
  await page.locator('#tasks-hide-completed').uncheck();await expect(checkbox).toBeChecked();await checkbox.uncheck();await expect(item).toContainText('Not started');await expect(checkbox).not.toBeChecked();expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe(source);
  await open.click();const detail=page.locator('#task-details');await expect(detail.locator('h2 mark')).toHaveText('Important');await detail.getByRole('button',{name:'Start tracking',exact:true}).click();await expect(page.locator('#editor-title')).toHaveText('Start tracking');await page.locator('#save').click();await expect(page.locator('#editor')).toBeHidden();
  const active=await(await api('GET','/activities/active')).json();expect(active.taskId).toBe((await(await api('GET','/tasks?limit=500')).json()).items.find(value=>value.summary===title).id);
  await expect(page.locator('#active-title mark')).toHaveText('Important');await expect(item).toHaveAttribute('data-tracking','true');await expect(item.locator('.tasks-status')).toContainText('Tracking');
  await expect(page.locator('#active-elapsed')).toContainText(/\d+s/);const elapsed=await page.locator('#active-elapsed').innerText();await expect.poll(()=>page.locator('#active-elapsed').innerText()).not.toBe(elapsed);
  await page.reload();await expect(page.locator('#active-title mark')).toHaveText('Important');await page.locator('[data-tab=tasks]').click();await expect(item).toHaveAttribute('data-tracking','true');
  await open.click();await detail.getByRole('button',{name:'Stop tracking',exact:true}).click();await expect(page.locator('#editor-title')).toHaveText('Stop tracking');await page.locator('#save').click();await expect(page.locator('#editor')).toBeHidden();expect((await api('GET','/activities/active')).status()).toBe(204);
  await expect(page.locator('.tracking')).toBeHidden();await expect(item).toHaveAttribute('data-tracking','false');const recorded=await(await api('GET','/activities/'+active.id)).json();expect(Date.parse(recorded.end)-Date.parse(recorded.start)).toBeGreaterThan(0);
  const report=await(await api('GET','/reports/activities?'+new URLSearchParams({from:active.start,to:new Date().toISOString(),zoneId:'Europe/Oslo',taskId:active.taskId}))).json();expect(report.total).not.toBe('PT0S');
  await open.click();await expect(detail.getByRole('button',{name:'Start tracking',exact:true})).toBeVisible();
});

async function completeVisible(page,confirm=true){
  await page.locator('#tasks-main-actions').getByRole('button',{name:'Task actions',exact:true}).click();await page.getByRole('menuitem',{name:'Complete all visible tasks',exact:true}).click();
  const dialog=page.locator('#tasks-complete-visible');await expect(dialog).toBeVisible();if(confirm)await dialog.getByRole('button',{name:'Complete all visible tasks',exact:true}).click();return dialog;
}

test('bulk completion reviews the filtered native tasks and skips completed and calendar tasks',async({page,request})=>{
  const {api,native,today}=await setup(page,request);await filter(page,'Today').click();const dialog=await completeVisible(page,false);await expect(dialog).toContainText('Complete 1 visible, unfinished task?');await dialog.getByRole('button',{name:'Cancel',exact:true}).click();expect((await(await api('GET','/tasks/'+native.local.id)).json()).status).toBe('NOT_STARTED');
  await completeVisible(page);await expect(row(page,'Local task')).toHaveCount(0);await expect(row(page,'Calendar today')).toBeVisible();const saved=await(await api('GET','/tasks/'+native.local.id)).json();expect(saved).toMatchObject({status:'COMPLETED',scheduledDate:today});expect((await(await api('GET','/tasks/'+native.urgent.id)).json()).status).toBe('NOT_STARTED');
  await page.locator('#tasks-main-actions').getByRole('button',{name:'Task actions',exact:true}).click();await expect(page.getByRole('menuitem',{name:'Complete all visible tasks',exact:true})).toBeDisabled();await page.keyboard.press('Escape');
});

test('bulk completion applies only to rendered rows and synchronizes source checkboxes',async({page,request})=>{
  test.setTimeout(90000);const {api}=await setup(page,request,{remoteCount:0}),source=Array.from({length:52},(_,index)=>'- [ ] Batch '+String(index).padStart(2,'0')).join('\n')+'\n';const entry=await(await api('PUT','/notes/files?path=Batch.md',Buffer.from(source),{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json();
  await page.locator('#refresh').click();await expect(row(page,'Batch 00')).toBeVisible();await expect(page.locator('#tasks-list > li')).toHaveCount(50);const before=(await(await api('GET','/tasks?limit=500')).json()).items,displayed=await page.locator('#tasks-list > li').evaluateAll(items=>items.map(item=>item.dataset.taskKey));await completeVisible(page);
  await expect(page.locator('#tasks-panel').getByRole('button',{name:'New task',exact:true})).toBeEnabled();await expect(row(page,'Batch 49')).toBeVisible();const tasks=(await(await api('GET','/tasks?limit=500')).json()).items;for(const task of tasks)expect(task.status).toBe(displayed.includes('task:'+task.id)?'COMPLETED':before.find(value=>value.id===task.id).status);
  const text=await(await api('GET','/notes/entries/'+entry.id+'/content')).text();expect(text.match(/\[x\]/g)).toHaveLength(49);expect(text).toContain('- [ ] Batch 51');
});

test('a confirmed completion batch survives a failed background refresh without replaying writes',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0});let first=true,failReads=false,releaseWrite,releaseRecovery;
  const heldWrite=new Promise(resolve=>{releaseWrite=resolve;}),heldRecovery=new Promise(resolve=>{releaseRecovery=resolve;}),writes=[];
  await page.route('**/api/v1/me',route=>failReads?route.abort('failed'):route.continue());
  await page.route('**/api/v1/tasks/*/planning',async route=>{
    if(route.request().method()!=='PUT')return route.continue();writes.push(route.request().url());
    if(!first)return route.continue();first=false;const response=await route.fetch();failReads=true;await heldWrite;await route.fulfill({response});
  });
  try{
    await completeVisible(page);await expect.poll(()=>failReads).toBe(true);
    await page.locator('#refresh').click();await expect(page.locator('#status')).toHaveAttribute('data-state','error');
    await page.route('**/api/v1/projects?*',async route=>{await heldRecovery;await route.continue();});
    failReads=false;releaseWrite();
    await expect.poll(async()=>(await(await api('GET','/tasks?limit=500')).json()).items.filter(task=>task.status!=='COMPLETED').length).toBe(0);
    expect(writes).toHaveLength(3);expect(new Set(writes).size).toBe(3);releaseRecovery();await expect(page.locator('#tasks-panel').getByRole('button',{name:'New task',exact:true})).toBeEnabled();
  }finally{releaseWrite();releaseRecovery();await page.unrouteAll({behavior:'wait'});}
});

test('signing out cancels the remaining confirmed completion batch',async({page,request})=>{
  const {user}=await setup(page,request,{remoteCount:0});let writes=0,committed=false,release;const pending=new Promise(resolve=>{release=resolve;});
  await page.route('**/api/v1/tasks/*/planning',async route=>{if(route.request().method()!=='PUT')return route.continue();writes++;const response=await route.fetch();committed=true;await pending;await route.fulfill({response});});
  try{
    await completeVisible(page);await expect.poll(()=>committed).toBe(true);await page.getByRole('button',{name:'Sign out',exact:true}).click();await expect(page.locator('#login')).toBeVisible();release();await page.unrouteAll({behavior:'wait'});
    await login(page,user);const api=await apiFor(page),tasks=(await(await api('GET','/tasks?limit=500')).json()).items;expect(writes).toBe(1);expect(tasks.filter(task=>task.status==='COMPLETED')).toHaveLength(2);expect(tasks.filter(task=>task.status==='NOT_STARTED')).toHaveLength(2);
  }finally{release();await page.unrouteAll({behavior:'wait'});}
});

test('bulk completion stops after an uncertain reply and reconciles without replaying writes',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0});const first=await page.locator('#tasks-list > li').first().getAttribute('data-task-key'),id=first.slice('task:'.length);let writes=0;
  await page.route('**/api/v1/tasks/*/planning',async route=>{if(route.request().method()!=='PUT')return route.continue();writes++;await route.fetch();return route.abort('internetdisconnected');});
  await completeVisible(page);await expect(page.locator('#tasks-panel > .alert-danger')).toBeVisible();await expect(page.locator('#tasks-list > li')).toHaveCount(2);expect(writes).toBe(1);expect((await(await api('GET','/tasks/'+id)).json()).status).toBe('COMPLETED');await expect(page.locator('#tasks-list input:enabled')).toHaveCount(2);
});

test('bulk completion stops on a stale task without overwriting newer planning or later rows',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0}),ids=await page.locator('#tasks-list > li').evaluateAll(items=>items.map(item=>item.dataset.taskKey.slice('task:'.length))),current=await api('GET','/tasks/'+ids[1]);let changed=false,writes=0;
  await page.route('**/api/v1/tasks/'+ids[1],async route=>{if(route.request().method()==='GET'&&!changed){changed=true;await api('PUT','/tasks/'+ids[1]+'/planning',{status:'WAITING',scheduledDate:'2026-12-01',completedAt:null},{'If-Match':current.headers().etag});}await route.continue();});
  page.on('request',request=>{if(request.method()==='PUT'&&/\/tasks\/[^/]+\/planning$/.test(new URL(request.url()).pathname))writes++;});
  await completeVisible(page);await expect(page.locator('#tasks-panel > .alert-danger')).toBeVisible();await expect(page.locator('#tasks-list > li')).toHaveCount(2);expect(writes).toBe(1);expect((await(await api('GET','/tasks/'+ids[1])).json())).toMatchObject({status:'WAITING',scheduledDate:'2026-12-01'});expect((await(await api('GET','/tasks/'+ids[2])).json()).status).toBe('NOT_STARTED');
});

test('Tasks uses the standard left sidebar toggle and preserves selection and width',async({page,request})=>{
  await setup(page,request);await page.setViewportSize({width:1440,height:900});const toggle=page.locator('#tasks-main-actions-toggle-left-sidebar'),sidebar=page.locator('#tasks-navigation'),separator=page.locator('.tasks-resize');const controls=page.locator('#titlebar-sidebars .sidebar-actions');await expect(controls.getByRole('button',{name:'Collapse right sidebar',exact:true})).toHaveAttribute('aria-controls','tasks-contents');await expect(toggle).toHaveAccessibleName('Collapse left sidebar');await filter(page,'Time critical').click();await separator.focus();await separator.press('End');const width=(await sidebar.boundingBox()).width;
  await toggle.click();await expect(sidebar).toBeHidden();await expect(separator).toBeHidden();await expect(toggle).toHaveAccessibleName('Expand left sidebar');await expect(page.locator('#tasks-list-title')).toHaveText('Time critical');await toggle.click();expect((await sidebar.boundingBox()).width).toBe(width);
  await page.setViewportSize({width:320,height:900});await expect(sidebar).toBeHidden();await toggle.click();await filter(page,'All').focus();await page.keyboard.press('Escape');await expect(toggle).toBeFocused();await expect(sidebar).toBeHidden();
  await page.setViewportSize({width:1440,height:900});await expect(sidebar).toBeVisible();await expect(separator).toHaveAttribute('aria-valuenow','480');
});

test('task Markdown renders safe formatting without executing HTML, fetching images or changing stored text',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:0}),summary='==**Review**== H~2~O X^2^ ~~old~~ `==literal==`',body='==Very **important**==\n\n- Item\n\n[Safe](https://example.invalid/task) [Unsafe](javascript:alert(1))\n\n<img src="https://example.invalid/private-image" onerror="alert(1)">\n\n![private](https://example.invalid/image)';
  const task=await(await api('POST','/tasks',{summary,projectId:null,parentTaskId:null,url:null})).json(),current=await api('GET','/tasks/'+task.id);await api('PUT','/tasks/'+task.id+'/body',{format:'TEXT',content:body},{'If-Match':current.headers().etag});
  let requests=0;page.on('request',request=>{if(request.url().startsWith('https://example.invalid/'))requests++;});await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();await row(page,summary).click();const detail=page.locator('#task-details');await expect(detail.locator('h2 mark strong')).toHaveText('Review');await expect(detail.locator('h2 sub')).toHaveText('2');await expect(detail.locator('h2 sup')).toHaveText('2');await expect(detail.locator('h2 code')).toHaveText('==literal==');await expect(detail.locator('.task-markdown-body mark')).toHaveText('Very important');await expect(detail.getByRole('link',{name:'Safe',exact:true})).toHaveAttribute('rel','noopener noreferrer');await expect(detail.locator('img,script,a[href^="javascript:"]')).toHaveCount(0);expect(requests).toBe(0);
  const saved=await(await api('GET','/tasks/'+task.id)).json();expect(saved.summary).toBe(summary);expect(saved.body).toEqual({format:'TEXT',content:body});
});

test('a lost completion response is reconciled without replaying the task write',async({page,request})=>{
  const {api,native,today}=await setup(page,request,{remoteCount:0});let writes=0;
  await page.route('**/api/v1/tasks/'+native.local.id+'/planning',async route=>{if(route.request().method()==='PUT'){writes++;await route.fetch();return route.abort('internetdisconnected');}return route.continue();});
  await taskItem(page,'Local task').getByRole('checkbox').check();await expect(row(page,'Local task')).toHaveCount(0);expect(writes).toBe(1);const task=await(await api('GET','/tasks/'+native.local.id)).json();expect(task.status).toBe('COMPLETED');expect(task.scheduledDate).toBe(today);
});

test('a completion click cannot overwrite a task changed after the displayed snapshot',async({page,request})=>{
  const {api,native}=await setup(page,request,{remoteCount:0}),current=await api('GET','/tasks/'+native.local.id);let changed=false,writes=0;
  await page.route('**/api/v1/tasks/'+native.local.id,async route=>{
    if(route.request().method()==='GET'&&!changed){changed=true;await api('PUT','/tasks/'+native.local.id+'/planning',{status:'WAITING',scheduledDate:'2026-12-01',completedAt:null},{'If-Match':current.headers().etag});}
    await route.continue();
  });
  page.on('request',request=>{if(request.method()==='PUT'&&request.url().endsWith('/tasks/'+native.local.id+'/planning'))writes++;});
  await taskItem(page,'Local task').getByRole('checkbox').check();
  await expect(taskItem(page,'Local task')).toContainText('Waiting');expect(changed).toBe(true);expect(writes).toBe(0);
  const saved=await(await api('GET','/tasks/'+native.local.id)).json();expect(saved.status).toBe('WAITING');expect(saved.scheduledDate).toBe('2026-12-01');
});

test('Tasks browses all sources by client/project, today and urgency and creates and edits local tasks',async({page,request})=>{
  const {api,native}=await setup(page,request);await expect(page.locator('#tasks-hide-completed')).toBeChecked();await expect(page.locator('#tasks-list > li')).toHaveCount(7);await page.locator('#tasks-hide-completed').uncheck();await expect(page.locator('#tasks-list > li')).toHaveCount(10);await expect(row(page,'M-42: Imported review')).toBeVisible();await expect(row(page,'Calendar future')).toBeVisible();
  await page.locator('#tasks-hide-completed').check();await expect(page.locator('#tasks-list > li')).toHaveCount(7);await expect(row(page,'Calendar completed')).toHaveCount(0);await expect(row(page,'Calendar cancelled')).toHaveCount(0);await page.locator('#tasks-hide-completed').uncheck();await expect(page.locator('#tasks-list > li')).toHaveCount(10);
  await filter(page,'Today').click();await expect(page.locator('#tasks-list > li')).toHaveCount(2);await expect(row(page,'Local task')).toBeVisible();await expect(row(page,'Calendar today')).toBeVisible();
  await filter(page,'Time critical').click();await expect(page.locator('#tasks-list > li')).toHaveCount(4);await expect(row(page,'Urgent task')).toBeVisible();await expect(row(page,'Finished task')).toHaveCount(0);await expect(row(page,'Calendar completed')).toHaveCount(0);
  await filter(page,'Client A').click();await expect(page.locator('#tasks-list > li')).toHaveCount(1);await expect(row(page,'M-42: Imported review')).toBeVisible();
  await filter(page,'Projects for Client A').click();await filter(page,'Mylyn category').click();await expect(page.locator('#tasks-list > li')).toHaveCount(1);
  await filter(page,'Client B').click();await expect(row(page,'Calendar undated')).toBeVisible();await filter(page,'All').click();await row(page,'Calendar old').click();await expect(page.locator('#task-details')).toContainText('1999-01-01');await expect(page.locator('#task-details').getByRole('checkbox',{name:'Completed',exact:true})).toBeDisabled();await expect(page.locator('#task-details').getByRole('button',{name:'Edit task',exact:true})).toBeHidden();await page.keyboard.press('Escape');
  await page.locator('#tasks-panel').getByRole('button',{name:'New task',exact:true}).click();await page.locator('#field-summary').fill('Created in Tasks');await page.locator('#save').click();await expect(page.locator('#editor')).toBeHidden();await expect(row(page,'Created in Tasks')).toBeVisible();
  await row(page,'Local task').click();await page.locator('#task-details').getByRole('button',{name:'Edit task',exact:true}).click();await page.locator('#field-summary').fill('Edited in Tasks');await page.locator('#save').click();await expect(row(page,'Edited in Tasks')).toBeVisible();expect((await(await api('GET','/tasks/'+native.local.id)).json()).summary).toBe('Edited in Tasks');
  expect((await(await api('GET','/tasks?limit=500')).json()).items).toHaveLength(5);
});

test('Tasks nests projects by client and keeps same-name and unassigned projects distinct',async({page,request})=>{
  const {api,clientB}=await setup(page,request,{remoteCount:0});
  const folders=page.locator('#tasks-navigation > details');
  await expect(folders.locator('summary')).toHaveText(['Categories','Clients/Projects']);
  const summary=folders.last().locator('summary'),clientToggle=filter(page,'Projects for Client A');
  await expect(summary.locator('.bi-chevron-right')).toBeVisible();
  await summary.press('Enter');await expect(clientToggle).toBeHidden();
  await summary.press('Space');await expect(clientToggle).toBeVisible();
  await expect(folders.first().getByRole('button')).toHaveText([/^Today/,/^All/,/^Time critical/]);
  for(const [clientId,summary] of [[clientB.id,'Client B project task'],[undefined,'General project task']]){
    const project=await(await api('POST','/projects',{name:'Mylyn category',clientId,icon:'code'})).json();
    await api('POST','/tasks',{summary,projectId:project.id,parentTaskId:null,url:null});
  }
  await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();
  await expect(row(page,'General project task')).toBeVisible();
  const clientBranch=name=>folders.last().locator(':scope > ul > li').filter({has:page.getByRole('button',{name,exact:true})});
  await expect(filter(page,'Mylyn category')).toHaveCount(0);
  for(const [client,title] of [['Client A','M-42: Imported review'],['Client B','Client B project task'],['General','General project task']]){
    const toggle=filter(page,'Projects for '+client),project=clientBranch(client).getByRole('button',{name:'Mylyn category',exact:true});
    await toggle.press('Enter');await expect(toggle).toHaveAttribute('aria-expanded','true');await expect(toggle).toBeFocused();
    await project.click();await expect(row(page,title)).toBeVisible();await expect(page.locator('#tasks-list > li')).toHaveCount(1);
    await toggle.press('Space');await expect(toggle).toHaveAttribute('aria-expanded','false');await expect(project).toBeHidden();
  }
});

test('calendar deadline details distinguish the two occurrences of a repeated account-zone hour',async({page,request})=>{
  const {api,clientB}=await setup(page,request),body='BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Dagsverk//Deadline precision//EN\r\n'+[['early','20261025T003000Z'],['late','20261025T013000Z']].map(([name,due])=>`BEGIN:VTODO\r\nUID:${name}\r\nDTSTAMP:20260101T000000Z\r\nSUMMARY:Repeated ${name}\r\nDUE:${due}\r\nEND:VTODO\r\n`).join('')+'END:VCALENDAR\r\n';
  const feed=await(await request.post(process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE+'/feeds',{data:{body}})).json();await api('POST','/calendar-subscriptions',{name:'Repeated deadlines',clientId:clientB.id,visible:true,includeEvents:false,includeTodos:true,url:feed.url});
  await expect.poll(async()=>((await(await api('GET','/calendar-tasks')).json()).items.length)).toBe(8);await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();
  for(const [name,offset]of [['early','+02:00'],['late','+01:00']]){await row(page,'Repeated '+name).click();await expect(page.locator('#task-details')).toContainText('2026-10-25T02:30:00'+offset+' · Europe/Oslo');await page.keyboard.press('Escape');}
});

test('changing account zone cannot reinterpret cached floating calendar deadlines while their replacement loads',async({page,request})=>{
  const {api,clientB}=await setup(page,request),body='BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Dagsverk//Floating task//EN\r\nBEGIN:VTODO\r\nUID:floating\r\nDTSTAMP:20260101T000000Z\r\nDUE:20260601T003000\r\nSUMMARY:Floating deadline\r\nEND:VTODO\r\nEND:VCALENDAR\r\n';
  const feed=await(await request.post(process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE+'/feeds',{data:{body}})).json();await api('POST','/calendar-subscriptions',{name:'Floating deadlines',clientId:clientB.id,visible:true,includeEvents:false,includeTodos:true,url:feed.url});
  await expect.poll(async()=>((await(await api('GET','/calendar-tasks')).json()).items.length)).toBe(7);await page.locator('#tasks-panel').getByRole('button',{name:'Refresh tasks',exact:true}).click();await expect(row(page,'Floating deadline')).toContainText('Due 2026-06-01');
  let release;const pending=new Promise(resolve=>{release=resolve;});await page.route('**/api/v1/calendar-tasks?**',async route=>{await pending;await route.continue();});
  try{
    const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'America/Los_Angeles'},{'If-Match':profile.headers().etag});await page.locator('#refresh').click();await expect(page.locator('#status')).toHaveText('Up to date');
    await expect(row(page,'Floating deadline')).toHaveCount(0);release();await page.unrouteAll({behavior:'wait'});await expect(row(page,'Floating deadline')).toContainText('Due 2026-06-01');
  }finally{release();await page.unrouteAll({behavior:'wait'});}
});

test('all calendar pages remain available and the task list renders additional rows on demand',async({page,request})=>{
  const {api}=await setup(page,request,{remoteCount:221});await page.locator('#tasks-hide-completed').uncheck();await expect(page.locator('.tasks-results > [role=status]')).toHaveText('225 tasks');await expect(page.locator('#tasks-list > li')).toHaveCount(50);
  for(let count=100;count<=200;count+=50){await page.locator('#tasks-panel').getByRole('button',{name:'Show more tasks',exact:true}).click();await expect(page.locator('#tasks-list > li')).toHaveCount(count);}
  await page.locator('#tasks-panel').getByRole('button',{name:'Show more tasks',exact:true}).click();await expect(page.locator('#tasks-list > li')).toHaveCount(225);await expect(row(page,'Remote task 220')).toBeVisible();await expect(page.locator('#tasks-panel').getByRole('button',{name:'Show more tasks',exact:true})).toBeHidden();
  expect((await(await api('GET','/tasks?limit=500')).json()).items).toHaveLength(4);
});

test('read-only tasks remain browsable and sign-out clears every source before another account signs in',async({page,request,browser})=>{
  const {api}=await setup(page,request),token=await(await api('POST','/auth/tokens',{name:'Read-only task browser',permissions:['read'],expiresAt:null})).json();
  const user={username:'empty-tasks-'+randomUUID().slice(0,8),password:'Separate empty task account password'};
  expect((await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{...user,email:user.username+'@example.invalid',displayName:user.username,administrator:false}})).status()).toBe(201);
  const context=await browser.newContext({baseURL:process.env.TIMEKEEPER_WEB_URL,ignoreHTTPSErrors:true,locale:'en-GB'});
  try{
    const reader=await context.newPage();let writes=0;reader.on('request',request=>{if(!['GET','HEAD'].includes(request.method())&&/^\/api\/v1\/(tasks|calendar-tasks)(\/|$)/.test(new URL(request.url()).pathname))writes++;});
    await reader.goto('/web/');await reader.locator('#auth-mode').selectOption('token');await reader.locator('#token').fill(token.token);await reader.locator('#login-form button[type=submit]').click();await expect(reader.locator('#workspace')).toBeVisible();await reader.locator('[data-tab=tasks]').click();await expect(reader.locator('#tasks-list > li')).toHaveCount(7);await reader.locator('#tasks-hide-completed').uncheck();await expect(reader.locator('#tasks-list > li')).toHaveCount(10);await expect(reader.locator('#tasks-list input[type=checkbox]:enabled')).toHaveCount(0);
    await expect(reader.locator('#tasks-panel').getByRole('button',{name:'New task',exact:true})).toBeDisabled();await row(reader,'Local task').click();await expect(reader.locator('#task-details').getByRole('checkbox',{name:'Completed',exact:true})).toBeDisabled();await expect(reader.locator('#task-details').getByRole('button',{name:'Edit task',exact:true})).toBeDisabled();await expect(reader.locator('#task-details').getByRole('button',{name:'Delete task',exact:true})).toBeDisabled();await expect(reader.locator('#task-details').getByRole('button',{name:'Start tracking',exact:true})).toBeDisabled();await reader.keyboard.press('Escape');await filter(reader,'Time critical').click();await expect(reader.locator('#tasks-list > li')).toHaveCount(4);expect(writes).toBe(0);
    await reader.locator('#tasks-main-actions').getByRole('button',{name:'Task actions',exact:true}).click();await expect(reader.getByRole('menuitem',{name:'Complete all visible tasks',exact:true})).toBeDisabled();await reader.keyboard.press('Escape');expect(writes).toBe(0);
    await reader.getByRole('button',{name:'Sign out',exact:true}).click();await expect(reader.locator('#login')).toBeVisible();await expect(reader.locator('#tasks-panel')).not.toContainText(/Local task|Imported review|Client A|Task calendar/);
    await login(reader,user);await reader.locator('[data-tab=tasks]').click();await expect(reader.locator('#tasks-list > li')).toHaveCount(0);await expect(reader.locator('#tasks-panel')).not.toContainText(/Local task|Imported review|Client A|Task calendar/);
  }finally{await context.close();}
});

for(const locale of ['en-GB','nb-NO'])test(`Tasks supports keyboard/mobile browsing and all themes in ${locale}`,async({page,request})=>{
  test.setTimeout(90000);
  await setup(page,request,{locale});
  const name=locale==='nb-NO'?'Oppgaver':'Tasks',panel=page.locator('#tasks-panel');
  await expect(panel).toHaveAccessibleName(name);
  await expect(panel.getByRole('heading',{name,exact:true})).toHaveCount(0);
  for(const width of [1440,320]){
    await page.setViewportSize({width,height:900});
    for(const theme of ['timekeeper','timekeeper-dark']){
      await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=(theme==='timekeeper')?'light':'dark';},theme);
      expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
      if(width===320)await page.locator('#tasks-main-actions-toggle-left-sidebar').click();
      await expect(filter(page,locale==='nb-NO'?'Tidskritiske':'Time critical')).toBeVisible();
      expect((await new AxeBuilder({page}).include('#tasks-panel').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);
      await captureScreenshot(page,{path:`test-results/tasks-${locale}-${width}-${theme}.png`});
      if(width===320){await filter(page,locale==='nb-NO'?'Alle':'All').focus();await page.keyboard.press('Escape');await expect(page.locator('#tasks-main-actions-toggle-left-sidebar')).toBeFocused();}
    }
  }
});

for(const locale of ['en-GB','nb-NO'])test('provider source links and assignment stay separate from the editable task URL in '+locale,async({page,request})=>{
  test.setTimeout(120000);const {api}=await setup(page,request,{locale,remoteCount:0}),google='https://tasks.google.com/fixture',own='https://example.invalid/own-task-url',assignment='https://docs.google.com/document/d/fixture/edit';
  const created=await api('POST','/tasks',{summary:'Google context',projectId:null,parentTaskId:null,url:own,externalReferences:[{providerId:'google',repositoryId:'account/list',externalId:'g-context',externalUrl:google,assignment:{sourceId:'drive:fixture',sourceUrl:assignment,writable:false}},{providerId:'unsafe',repositoryId:'malformed-source',externalId:'bad-link',externalUrl:'javascript:alert(1)'}],metadata:{tags:[],categories:[],links:[{id:randomUUID(),kind:'PROVIDER_SOURCE',url:'https://mail.google.com/mail/u/0/#inbox/source',title:'Email <source>',providerId:'google',remoteId:null},{id:randomUUID(),kind:'LOCAL',url:'https://example.invalid/retained-link',title:'My local resource',providerId:null,remoteId:null}]}});const task=await created.json();
  await page.reload();await page.locator('[data-tab=tasks]').click();await page.locator('#tasks-list button').filter({hasText:'Google context'}).click();const detail=page.locator('#task-details'),nb=locale==='nb-NO';
  await expect(detail.getByRole('link',{name:nb?'Åpne oppgavens nettadresse':'Open task URL',exact:true})).toHaveAttribute('href',own);await expect(detail.getByRole('link',{name:nb?'Åpne i Google Tasks':'Open in Google Tasks',exact:true})).toHaveAttribute('href',google);await expect(detail.getByRole('link',{name:nb?'Åpne tildelingskilden':'Open assignment source',exact:true})).toHaveAttribute('href',assignment);
  await expect(detail.getByRole('link',{name:'Email <source>',exact:true})).toHaveAttribute('rel','noopener noreferrer');await expect(detail.getByRole('link',{name:'My local resource',exact:true})).toBeVisible();await expect(detail.locator('a[href^="javascript:"]')).toHaveCount(0);await expect(detail.locator('source')).toHaveCount(0);
  for(const theme of ['timekeeper','timekeeper-dark']){
    await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=(theme==='timekeeper')?'light':'dark';},theme);
    for(const width of [1440,390,320]){await page.setViewportSize({width,height:1000});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);expect((await new AxeBuilder({page}).include('#task-details').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);}
  }
  expect((await(await api('GET','/tasks/'+task.id)).json()).url).toBe(own);await captureScreenshot(page,{path:'test-results/task-context-'+locale+'-320.png'});
});

for(const locale of ['en-GB','nb-NO'])test('ordinary editor preserves notes, dates and completion in '+locale,async({page,request})=>{
  const {api,native}=await setup(page,request,{locale,remoteCount:0});const nb=locale==='nb-NO';
  await page.locator('#tasks-list').getByRole('button',{name:nb?'Åpne oppgaven Local task':'Open task Local task',exact:true}).click();
  await page.locator('#task-details').getByRole('button',{name:nb?'Rediger oppgave':'Edit task',exact:true}).click();await expect(page.locator('#editor')).toBeVisible();
  const notes=page.locator('#field-bodyContent');
  await notes.fill('Exact notes <keep> ');
  await notes.pressSequentially(';dd ');
  await expect(notes).toHaveValue(/^Exact notes <keep> \d{4}-\d{2}-\d{2} $/);
  const savedNotes=await notes.inputValue();
  for(const key of ['scheduled_day','start_row','deadline','more_details'])await page.locator('#editor [data-task-row='+key+'] summary').click();
  await expect(page.locator('#field-syncListId')).toHaveValue('');await page.locator('#field-status').selectOption('IN_PROGRESS');await page.locator('#field-scheduledDate').fill('2026-12-01');
  const editor=page.locator('#editor');
  await page.locator('#field-startKind').selectOption('DATE_TIME');await page.locator('#field-startDate').fill('2026-12-01');await editor.getByLabel(nb?'Klokkeslett for start':'Start time',{exact:true}).fill('08:30');await editor.getByLabel(nb?'Tidssone for start':'Start time zone',{exact:true}).fill('Europe/Oslo');
  await page.locator('#field-dueKind').selectOption('DATE_TIME');await page.locator('#field-dueDate').fill('2026-12-01');await editor.getByLabel(nb?'Klokkeslett for tidsfrist':'Deadline time',{exact:true}).fill('17:15');await editor.getByLabel(nb?'Tidssone for tidsfrist':'Deadline time zone',{exact:true}).fill('America/New_York');
  await page.locator('#field-categories').fill('Work\nReview');await page.locator('#save').click();await expect(page.locator('#editor')).toBeHidden();
  const saved=await(await api('GET','/tasks/'+native.local.id)).json();expect(saved.body).toEqual({format:'TEXT',content:savedNotes});expect(saved.status).toBe('IN_PROGRESS');expect(saved.scheduledDate).toBe('2026-12-01');expect(saved.start).toMatchObject({kind:'DATE_TIME',date:'2026-12-01',time:'08:30',timeZone:'Europe/Oslo'});expect(saved.due).toMatchObject({kind:'DATE_TIME',date:'2026-12-01',time:'17:15',timeZone:'America/New_York'});expect(saved.metadata.categories.sort()).toEqual(['Review','Work']);
});

test('task assignments show the selected client color and project icon without stale markers',async({page,request})=>{
  await page.setViewportSize({width:1440,height:1000});
  const {clientA,clientB,project}=await setup(page,request,{remoteCount:0});
  const linked=row(page,'M-42: Imported review'),details=page.locator('#task-details'),editor=page.locator('#editor');
  const swatch=root=>root.locator('.task-client-swatch'),glyph=root=>root.locator('[data-project-icon="code"]');
  await expect(swatch(filter(page,'Client A'))).toHaveCSS('background-color','rgb(23, 102, 83)');
  await filter(page,'Projects for Client A').click();
  await expect(glyph(filter(page,'Mylyn category'))).toBeVisible();
  await expect(glyph(linked)).toBeVisible();
  await expect(swatch(linked)).toHaveCSS('background-color','rgb(23, 102, 83)');
  await expect(swatch(row(page,'Local task'))).toHaveCount(0);
  await captureScreenshot(page,{path:'test-results/desktop-task-assignments.png'});
  await linked.click();
  await expect(glyph(details)).toBeVisible();
  await expect(swatch(details)).toHaveCSS('background-color','rgb(23, 102, 83)');
  await captureScreenshot(page,{path:'test-results/desktop-task-assignment-details.png'});
  await details.getByRole('button',{name:'Edit task',exact:true}).click();
  const clients=editor.getByLabel('Client',{exact:true}),projects=editor.getByLabel('Project',{exact:true});
  await expect(glyph(editor)).toBeVisible();
  await expect(swatch(editor)).toHaveCSS('background-color','rgb(23, 102, 83)');
  await captureScreenshot(page,{path:'test-results/desktop-task-assignment-editor.png'});
  await clients.selectOption(clientB.id);
  await expect(swatch(editor)).toHaveCSS('background-color','rgb(103, 80, 164)');
  await expect(glyph(editor)).toHaveCount(0);
  await clients.selectOption('');
  await expect(swatch(editor)).toHaveCount(0);
  await projects.selectOption(project.id);
  await expect(clients).toHaveValue(clientA.id);
  await expect(swatch(editor)).toHaveCSS('background-color','rgb(23, 102, 83)');
  await expect(glyph(editor)).toBeVisible();
  await page.locator('#cancel').click();
});

test('opening a planned Today task retains the full Tasks navigation selection',async({page,request})=>{
  const {api,native}=await setup(page,request,{remoteCount:0});
  const created=await api('POST','/clients',{name:'Retained task client',color:'#176653'}),client=await created.json();
  await api('POST','/tasks',{summary:'Unscheduled retained task',clientId:client.id,projectId:null,parentTaskId:null,url:null});
  await page.locator('#refresh').click();
  await expect(row(page,'Unscheduled retained task')).toBeVisible();
  await filter(page,client.name).click();
  await expect(page.locator('#tasks-list-title')).toHaveText(client.name);
  await page.locator('[data-tab=today]').click();
  await page.locator(`[data-today-task="${native.local.id}"]`).click();
  await expect(page.locator('#task-details')).toBeVisible();
  await page.keyboard.press('Escape');
  await page.locator('[data-tab=tasks]').click();
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  await expect(page.locator('#tasks-list-title')).toHaveText(client.name);
  await expect(row(page,'Unscheduled retained task')).toBeVisible();
  await expect(page.locator('#tasks-list > li')).toHaveCount(1);
  await api('PUT','/clients/'+client.id,{name:client.name,color:client.color,retired:true},{'If-Match':created.headers().etag});
  await page.locator('#refresh').click();
  await expect(page.locator('#tasks-list-title')).toHaveText('All');
  await expect(filter(page,client.name)).toHaveCount(0);
  await expect(row(page,'Unscheduled retained task')).toBeVisible();
  await expect(row(page,'Unscheduled retained task')).not.toContainText(client.name);
});
