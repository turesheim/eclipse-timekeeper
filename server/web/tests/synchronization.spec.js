import {navigateView} from './navigation.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import {browserRequest} from './browser-request.js';
import {noteEntry} from './note-entry.js';
import {expandProjectClient} from './navigation.js';
import {appendEditorText} from './editor-interactions.js';

test.beforeAll(async({request})=>{
  const headers={Origin:new URL(process.env.TIMEKEEPER_WEB_URL).origin},status=await request.get('/api/v1/auth/status',{headers});
  if((await status.json()).setupRequired){const reply=await request.post('/api/v1/auth/setup',{headers,data:{code:process.env.TIMEKEEPER_WEB_SETUP_CODE,username:'browser-admin',password:process.env.TIMEKEEPER_WEB_PASSWORD,displayName:'browser-admin',email:'browser-admin@example.invalid'}});expect(reply.status()).toBe(200);await request.post('/api/v1/auth/logout',{headers:{...headers,'X-CSRF-Token':(await reply.json()).csrf}});}
});
async function setup(page,request){
  const username='sync-'+randomUUID().slice(0,8),password='Private synchronization test password';
  const created=await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false}});expect(created.status()).toBe(201);
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(username);await page.locator('#password').fill(password);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveText('Up to date');
  const client=browserRequest(page),identity=await(await client.get('/api/v1/auth/session')).json();
  const api=async(method,path,data,extra={})=>{const reply=await client.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...extra}});expect(reply.ok(),method+' '+path+': '+reply.status()).toBe(true);return reply;};
  await api('GET','/notes');const folder=await(await api('POST','/notes/folders',{path:'Notes'})).json();await api('PUT','/notes/files?path=Notes%2FDraft.md',Buffer.from('# Draft\n\nBefore.\n'),{'Content-Type':'application/octet-stream','If-None-Match':'*'});
  return {api,folder};
}
async function openNote(page){
  await navigateView(page,'notes');const navigation=page.locator('#notes-navigation');await navigation.getByRole('button',{name:'Refresh',exact:true}).click();await expect(navigation.locator('[role=tree]')).toHaveAttribute('aria-busy','false');await noteEntry(navigation,'Notes').click();await noteEntry(navigation,'Notes/Draft.md').click();await expect(page.locator('#notes-formatted .ProseMirror')).toBeVisible();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
}

test('expired workspace cursors leave a useful status and recover on the next refresh',async({page,request})=>{
  await setup(page,request);
  const requestId=randomUUID(),pattern='**/api/v1/tasks?*';
  await page.route(pattern,route=>route.fulfill({
    status:409,
    json:{code:'CURSOR_EXPIRED'},
    headers:{'X-Timekeeper-Request-Id':requestId}
  }));
  const diagnostic=page.waitForEvent('console',{predicate:message=>message.text().includes('Dagsverk workspace synchronization exhausted its retries')});
  await page.locator('#refresh').click();
  await diagnostic;
  await expect(page.locator('#status')).toHaveText('Records are changing too quickly to load a consistent view. Try Refresh.');
  await expect(page.locator('#workspace')).toBeVisible();
  await page.unroute(pattern);
  await page.locator('#refresh').click();
  await expect(page.locator('#status')).toHaveText('Up to date');
});

test('an expired cursor during session restore keeps account settings accessible',async({page,request})=>{
  await setup(page,request);
  const pattern='**/api/v1/tasks?*';
  await page.route(pattern,route=>route.fulfill({status:409,json:{code:'CURSOR_EXPIRED'}}));
  await page.reload();
  await expect(page.locator('#status')).toHaveText('Records are changing too quickly to load a consistent view. Try Refresh.');
  await expect(page.locator('#login')).toBeHidden();
  await page.getByRole('link',{name:'My Account',exact:true}).click();
  await page.locator('#account-navigation a[href="#account/task-providers"]').click();
  await expect(page.getByRole('heading',{name:'Internet accounts'})).toBeVisible();

  await page.unroute(pattern);
  await page.goto('/web/#tracking');
  await page.locator('#refresh').click();
  await expect(page.locator('#status')).toHaveText('Up to date');
});

test('background synchronization preserves typing and defers inactive work views until they are opened',async({page,request})=>{
  const {api}=await setup(page,request);await api('POST','/clients',{name:'Seed client',color:'#305070'});await navigateView(page,'clients');await expect(page.locator('#clients')).toContainText('Seed client');await navigateView(page,'track');await expect(page.locator('#track-calendar')).not.toBeEmpty();await openNote(page);
  await page.evaluate(()=>{
    const ids=['clients','projects','labels','activities','days','track-calendar'];globalThis.syncMutations={};globalThis.syncObservers=ids.map(id=>{globalThis.syncMutations[id]=0;const observer=new MutationObserver(records=>{globalThis.syncMutations[id]+=records.length;});observer.observe(document.getElementById(id),{childList:true,subtree:true});return observer;});
  });
  const paragraph=page.locator('#notes-formatted .ProseMirror p');await appendEditorText(paragraph,' ');const text='Continuous typing remains in this private note.';const typing=page.keyboard.type(text,{delay:30});
  for(let index=0;index<3;index++){
    const name='Synchronized client '+index,published=page.waitForResponse(async reply=>{if(reply.request().method()!=='GET'||new URL(reply.url()).pathname!=='/api/v1/clients')return false;const data=await reply.json();return data.items?.some(row=>row.name===name);});
    await api('POST','/clients',{name,color:'#507030'});await published;await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  }
  await typing;await expect(paragraph).toHaveText('Before. '+text);await expect(page.locator('#notes-formatted .ProseMirror')).toBeFocused();await expect(page.locator('.notes-footer > [role=status]')).toHaveText('Saved');
  const changes=await page.evaluate(()=>{globalThis.syncObservers.forEach(observer=>observer.disconnect());return globalThis.syncMutations;});expect(changes).toEqual(Object.fromEntries(Object.keys(changes).map(key=>[key,0])));
  await navigateView(page,'clients');for(let index=0;index<3;index++)await expect(page.locator('#clients')).toContainText('Synchronized client '+index);
  await navigateView(page,'notes');await expect(page.locator('#notes-formatted .ProseMirror p')).toHaveText('Before. '+text);
});

test('unchanged visible lists retain their focused actions across unrelated synchronization',async({page,request})=>{
  const {api}=await setup(page,request),client=await(await api('POST','/clients',{name:'Stable client',color:'#305070'})).json();
  await api('POST','/projects',{name:'Stable project',clientId:client.id});await api('POST','/labels',{name:'Stable label',color:'#507030'});
  for(const [tab,list,title] of [['clients','clients','Stable client'],['projects','projects','Stable project'],['labels','labels','Stable label']]){
    if(tab==='labels')await page.goto('/web/#account/labels');else await navigateView(page,tab);
    const row=page.locator('#'+list+' tr').filter({hasText:title}),action=row.getByRole('button',{name:'Edit',exact:true});
    if(tab==='projects')await expandProjectClient(page,client.id);
    await expect(action).toBeVisible();await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');await action.focus();await expect(action).toBeFocused();
    const revision=(await(await api('GET','/projects?limit=500')).json()).revision,published=page.waitForResponse(async reply=>reply.request().method()==='GET'&&new URL(reply.url()).pathname==='/api/v1/projects'&&(await reply.json()).revision>revision);
    await api('POST',tab==='labels'?'/projects':'/labels',tab==='labels'?{name:'Unrelated '+tab,clientId:client.id}:{name:'Unrelated '+tab,color:'#507030'});await published;await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    await expect(action).toBeFocused();await page.keyboard.press('Enter');await expect(page.locator('#editor')).toBeVisible();await expect(page.getByLabel('Name',{exact:true})).toHaveValue(title);await page.locator('#cancel').click();
  }
});

test('unchanged account refreshes retain the Notes catalog while note changes and explicit refresh still reload it',async({page,request})=>{
  const {api}=await setup(page,request);await openNote(page);await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');await expect(page.locator('#notes-navigation [role=tree]')).toHaveAttribute('aria-busy','false');let catalogReads=0;await page.route('**/api/v1/notes',async route=>{catalogReads++;await route.continue();});
  for(let index=0;index<3;index++){await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');}
  expect(catalogReads).toBe(0);
  await api('PUT','/notes/files?path=Notes%2FIncoming.md',Buffer.from('# Incoming\n'),{'Content-Type':'application/octet-stream','If-None-Match':'*'});await expect(noteEntry(page.locator('#notes-navigation'),'Notes/Incoming.md')).toBeVisible();expect(catalogReads).toBeGreaterThan(0);
  await expect(page.locator('#notes-navigation [role=tree]')).toHaveAttribute('aria-busy','false');catalogReads=0;await page.locator('#notes-panel').getByRole('button',{name:'Refresh',exact:true}).click();await expect(page.locator('#notes-navigation [role=tree]')).toHaveAttribute('aria-busy','false');expect(catalogReads).toBeGreaterThan(0);await expect(page.locator('#notes-formatted .ProseMirror p')).toHaveText('Before.');
});

test('a local note save and its change notification reuse unaffected collections',async({page,request})=>{
  const {api}=await setup(page,request),entry=await(await api('GET','/notes/resolve?path=Notes%2FDraft.md')).json();
  let saving=false,changesHeld=false,releaseChanges,reportHeld=false,releaseReport,reportReads=0;
  const changesPending=new Promise(resolve=>{releaseChanges=resolve;}),reportPending=new Promise(resolve=>{releaseReport=resolve;});
  const paths=[];
  await page.route('**/api/v1/changes?*',async route=>{
    const reply=await route.fetch(),data=await reply.json();
    if(saving&&new URL(route.request().url()).searchParams.get('waitSeconds')==='5'&&data.items.some(item=>item.workspaceImpact==='NOTES')){changesHeld=true;await changesPending;}
    await route.fulfill({response:reply});
  });
  try{
    await page.reload();await page.locator(`#today-recent-notes [data-recent-note="${entry.id}"]`).click();const popup=page.locator('#note-popup-editor');
    await expect(popup.locator('.ProseMirror')).toBeVisible();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    await page.route('**/api/v1/reports/activities?*',async route=>{reportReads++;if(!reportHeld){reportHeld=true;await reportPending;}await route.continue();});
    page.on('request',request=>{if(saving&&request.method()==='GET')paths.push(new URL(request.url()).pathname);});
    await popup.getByRole('button',{name:'Markdown source',exact:true}).click();await page.locator('#note-popup-body').fill('# Draft\n\nOne saved edit.\n');saving=true;
    await popup.getByRole('button',{name:'Formatted',exact:true}).press('ControlOrMeta+s');
    await expect.poll(()=>reportHeld).toBe(true);await expect.poll(()=>changesHeld).toBe(true);
    releaseChanges();releaseReport();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    expect(reportReads).toBe(1);
    for(const collection of ['clients','projects','tasks','labels','activities','work-sessions','me','focus-areas'])expect(paths).not.toContain('/api/v1/'+collection);
    expect(await(await api('GET','/notes/entries/'+entry.id+'/content')).text()).toBe('# Draft\n\nOne saved edit.\n');
  }finally{releaseChanges();releaseReport();await page.unrouteAll({behavior:'wait'});}
});

test('unrelated Notes changes reuse tasks even when linked tasks exist, and peer checklist edits update them',async({page,request})=>{
  const {api}=await setup(page,request);
  await api('PUT','/notes/files?path=Notes%2FLinked.md',Buffer.from('# Linked\n\n- [ ] Peer checklist task\n'),{'Content-Type':'application/octet-stream','If-None-Match':'*'});
  await navigateView(page,'tasks');await expect(page.locator('#tasks-list')).toContainText('Peer checklist task');
  await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  const paths=[];page.on('request',request=>{if(request.method()==='GET')paths.push(new URL(request.url()).pathname);});
  const writeNote=async(path,text)=>{
    const entry=await(await api('GET','/notes/resolve?path='+encodeURIComponent(path))).json();
    const current=await api('GET','/notes/entries/'+entry.id+'/content');
    await api('PUT','/notes/entries/'+entry.id+'/content',Buffer.from(text),{'Content-Type':'application/octet-stream','If-Match':current.headers().etag});
  };
  const unrelated=page.waitForResponse(async response=>new URL(response.url()).pathname==='/api/v1/changes'&&response.ok()&&(await response.json()).items.some(item=>item.workspaceImpact==='NOTES'));
  const reported=page.waitForResponse(response=>new URL(response.url()).pathname==='/api/v1/reports/activities'&&response.ok());
  await writeNote('Notes/Draft.md','# Draft\n\nUnrelated change from a peer.\n');await unrelated;await reported;await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  expect(paths).not.toContain('/api/v1/tasks');expect(paths).not.toContain('/api/v1/work-sessions');
  paths.length=0;
  await writeNote('Notes/Linked.md','# Linked\n\n- [ ] Peer checklist updated\n');
  await expect(page.locator('#tasks-list')).toContainText('Peer checklist updated');await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  expect(paths).toContain('/api/v1/tasks');expect(paths).not.toContain('/api/v1/work-sessions');
});

test('a notification for the published revision does not cancel a manual refresh',async({page,request})=>{
  await setup(page,request);await openNote(page);await page.locator('#refresh').click();
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  let held,release;const pending=new Promise(resolve=>{release=resolve;}),cancelled=[];
  page.on('requestfailed',request=>{if(request===held)cancelled.push(request);});
  await page.route('**/api/v1/projects?*',async route=>{if(!held){held=route.request();await pending;}await route.continue();});
  try{
    await page.locator('#refresh').click();await expect.poll(()=>!!held).toBe(true);
    const checked=page.waitForResponse(response=>new URL(response.url()).pathname==='/api/v1/changes'&&new URL(response.url()).searchParams.get('waitSeconds')==='0'&&response.ok());
    await page.evaluate(()=>document.dispatchEvent(new CustomEvent('timekeeper:notes-changed')));
    expect((await(await checked).json()).items).toHaveLength(0);
    await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
    await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','true');
    release();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');expect(cancelled).toHaveLength(0);
  }finally{release();await page.unrouteAll({behavior:'wait'});}
});

test('a change newer than an in-flight snapshot still triggers the required second refresh',async({page,request})=>{
  const {api}=await setup(page,request);await navigateView(page,'clients');await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  let reads=0,held=false,revision,release;const pending=new Promise(resolve=>{release=resolve;});
  await page.route('**/api/v1/projects?*',async route=>{const number=++reads,reply=await route.fetch();if(number===2){revision=(await reply.json()).revision;held=true;await pending;}await route.fulfill({response:reply});});
  try{
    await page.locator('#refresh').click();await expect.poll(()=>held).toBe(true);const delivered=page.waitForResponse(async reply=>new URL(reply.url()).pathname==='/api/v1/changes'&&(await reply.json()).nextSequence>revision);
    await api('POST','/clients',{name:'Arrived after the captured snapshot',color:'#305070'});await delivered;release();
    await expect(page.locator('#clients')).toContainText('Arrived after the captured snapshot');await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');expect(reads).toBe(4);
  }finally{release();await page.unrouteAll({behavior:'wait'});}
});

test('an unchanged revision refreshes running totals without reloading the account snapshot',async({page,request})=>{
  const {api}=await setup(page,request);
  const task=await(await api('POST','/tasks',{summary:'Running synchronization fixture',projectId:null,parentTaskId:null,url:null})).json();
  await api('POST','/work-sessions/start',{summary:'Running work session'},{'Idempotency-Key':randomUUID()});
  await api('POST','/activities/start',{taskId:task.id,summary:'Running activity',labelIds:[],workSessionId:null,
    expectedActiveId:null,expectedActiveVersion:null},{'Idempotency-Key':randomUUID()});
  await page.reload();
  await expect(page.locator('#status')).toHaveText('Up to date');
  await expect(page.locator('#work-session-state')).toHaveText('Running');
  await navigateView(page,'activities');
  const total=page.locator('#week-total'),activity=page.locator('#active-elapsed'),session=page.locator('#work-session-elapsed');
  const initial=await Promise.all([total.textContent(),activity.textContent(),session.textContent()]);
  const paths=[];
  const record=request=>{if(request.method()==='GET')paths.push(new URL(request.url()).pathname);};
  page.on('request',record);
  try{
    await expect(total).not.toHaveText(initial[0]);
    await expect(activity).not.toHaveText(initial[1]);await expect(session).not.toHaveText(initial[2]);
    expect(paths).toContain('/api/v1/reports/activities');
    expect(paths.some(path=>/^\/api\/v1\/work-sessions\/[^/]+\/report$/.test(path))).toBe(true);
    for(const collection of ['me','clients','projects','tasks','labels','activities','focus-areas','work-sessions'])
      expect(paths).not.toContain('/api/v1/'+collection);

    const name='Client committed during timer';
    const refreshed=page.waitForResponse(async response=>response.request().method()==='GET'
      &&new URL(response.url()).pathname==='/api/v1/clients'&&response.ok()
      &&(await response.json()).items.some(value=>value.name===name));
    await api('POST','/clients',{name,color:'#507030'});await refreshed;
    await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    expect(paths).toContain('/api/v1/me');expect(paths).toContain('/api/v1/tasks');
  }finally{page.off('request',record);}
});

test('a Notes catalog refresh arriving during an older catalog read is retained',async({page,request})=>{
  const {api,folder}=await setup(page,request);await openNote(page);await page.locator('#refresh').click();await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');await expect(page.locator('#notes-navigation [role=tree]')).toHaveAttribute('aria-busy','false');
  const revision=(await(await api('GET','/projects?limit=500')).json()).revision;let held=false,release;const pending=new Promise(resolve=>{release=resolve;});
  await page.route('**/api/v1/notes/entries?*',async route=>{if(!held&&new URL(route.request().url()).searchParams.get('parentId')===folder.id){const reply=await route.fetch();held=true;await pending;await route.fulfill({response:reply});}else await route.continue();});
  try{
    await page.locator('#notes-panel').getByRole('button',{name:'Refresh',exact:true}).click();await expect.poll(()=>held).toBe(true);const published=page.waitForResponse(async reply=>reply.request().method()==='GET'&&new URL(reply.url()).pathname==='/api/v1/reports/activities'&&(await reply.json()).revision>revision);
    await api('PUT','/notes/files?path=Notes%2FWhile-loading.md',Buffer.from('# Arrived during loading\n'),{'Content-Type':'application/octet-stream','If-None-Match':'*'});await published;await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');release();
    await expect(noteEntry(page.locator('#notes-navigation'),'Notes/While-loading.md')).toBeVisible();await expect(page.locator('#notes-formatted .ProseMirror p')).toHaveText('Before.');
  }finally{release();await page.unrouteAll({behavior:'wait'});}
});
