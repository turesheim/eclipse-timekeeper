import {chooseTodayDate} from './today-calendar.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {captureScreenshot} from './screenshots.js';
import {resolvedLength} from './style-metrics.js';

const date='2026-11-16',image=await readFile(new URL('./fixtures/banner.png',import.meta.url));
async function setup(page,request){
  const username='planned-'+randomUUID().slice(0,8),password='Synthetic planned task password';
  expect((await request.post('/api/v1/admin/users',{headers:{Authorization:'Bearer '+process.env.TIMEKEEPER_WEB_TOKEN},data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false}})).status()).toBe(201);
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(username);await page.locator('#password').fill(password);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveText('Up to date');
  const client=browserRequest(page),identity=await(await client.get('/api/v1/auth/session')).json();
  const api=async(method,path,data,headers={})=>{const reply=await client.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...(method==='POST'?{'Idempotency-Key':randomUUID()}:{}),...headers}});expect(reply.ok(),method+' '+path+': '+reply.status()).toBe(true);return reply;};
  const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'UTC',locale:'en-GB'},{'If-Match':profile.headers().etag});
  const owner=await(await api('POST','/clients',{name:'Planning client',color:'#285ca8'})).json(),project=await(await api('POST','/projects',{name:'Website',clientId:owner.id,icon:'globe'})).json();
  await api('GET','/notes');await api('POST','/notes/folders',{path:'Images'});const asset=await(await api('PUT','/notes/files?path=Images%2Foverview.png',image,{'Content-Type':'application/octet-stream','If-None-Match':'*'})).json();
  const create=async(summary,format='TEXT',content='')=>{
    const task=await(await api('POST','/tasks',{summary,clientId:owner.id,projectId:project.id,parentTaskId:null,url:'https://example.invalid/work',scheduledDate:date})).json();
    if(content){const current=await api('GET','/tasks/'+task.id);await api('PUT','/tasks/'+task.id+'/body',{format,content},{'If-Match':current.headers().etag});}
    return task;
  };
  return {api,asset,create};
}
async function today(page){await page.reload();await expect(page.locator('#status')).toHaveText('Up to date');await chooseTodayDate(page,date);}
const card=(page,id)=>page.locator('[data-today-task="'+id+'"]');

test('daily right sidebar combines planned and time-critical tasks once',async({page,request})=>{
  test.setTimeout(90000);
  const {api,create}=await setup(page,request);
  await page.clock.setFixedTime(new Date(date+'T12:00:00Z'));
  const dueTask=async(summary,deadline,scheduledDate=null)=>{
    const created=await api('POST','/tasks',{summary,projectId:null,parentTaskId:null,url:null,scheduledDate});
    const {id}=await created.json();
    await api('PUT','/tasks/'+id+'/timing',{start:null,due:{kind:'DATE',date:deadline}},{'If-Match':created.headers().etag});
    return id;
  };
  const planned=await create('Planned only'),both=await dueTask('Planned and due',date,date);
  const due=await dueTask('Unscheduled deadline',date),late=await dueTask('Late','2026-11-15','2026-11-17');
  const overdue=await dueTask('Older unfinished task','2026-04-01','2026-03-30');
  await dueTask('Future deadline','2026-11-17');
  const done=await dueTask('Done',date,date),current=await api('GET','/tasks/'+done);
  await api('PUT','/tasks/'+done+'/planning',{status:'COMPLETED',scheduledDate:date,completedAt:date+'T10:00:00Z'},{'If-Match':current.headers().etag});
  await today(page);
  const tasks=page.locator('#today-contents #today-planned-tasks');
  await expect(tasks.locator('[data-today-task]')).toHaveCount(5);
  await expect(card(page,planned.id)).toBeVisible();
  await expect(card(page,planned.id).locator('.bi-alarm')).toHaveCount(0);
  for(const id of [both,due,late,overdue])await expect(card(page,id).locator('strong > .bi-alarm:first-child')).toBeVisible();
  await expect(card(page,late)).toHaveAccessibleName(/Due 2026-11-15/);
  await chooseTodayDate(page,'2026-11-17');
  await expect(tasks.locator('[data-today-task]')).toHaveCount(1);
  await expect(card(page,late)).toBeVisible();

  // Notes always uses the account day, even after viewing another journal date.
  await page.locator('[data-tab=notes]').click();
  const notesTasks=page.locator('#notes-contents').getByRole('region',{name:'Planned tasks',exact:true});
  await expect(notesTasks.getByRole('button')).toHaveCount(5);
  await expect(notesTasks.locator('.bi-alarm')).toHaveCount(4);
  await expect(card(page,overdue)).toHaveAccessibleName(/Due 2026-04-01/);
  const action=notesTasks.getByRole('button',{name:'Open task Planned only',exact:true});
  await action.focus();await action.press('Enter');
  const popup=page.locator('#task-details');await expect(popup).toBeVisible();
  await expect(page.locator('#notes-panel')).toBeVisible();
  await popup.getByRole('button',{name:'Close',exact:true}).click();await expect(action).toBeFocused();
  await captureScreenshot(page,{path:'test-results/notes-planned-tasks.png',fullPage:false});
  await page.locator('[data-tab=today]').click();
  await expect(tasks.locator('[data-today-task]')).toHaveCount(1);
  await expect(card(page,late)).toBeVisible();
  await page.locator('[data-tab=tasks]').click();
  await page.locator('[data-tab=notes]').click();
  await expect(notesTasks.getByRole('button')).toHaveCount(5);

  const previous=await api('GET','/tasks/'+overdue);
  await api('PUT','/tasks/'+overdue+'/planning',{status:'COMPLETED',scheduledDate:'2026-03-30',completedAt:date+'T11:00:00Z'},{'If-Match':previous.headers().etag});
  await page.locator('#refresh').click();
  await expect(notesTasks.getByRole('button')).toHaveCount(4);
  await expect(card(page,overdue)).toHaveCount(0);
  await page.locator('[data-tab=today]').click();await chooseTodayDate(page,date);
  await expect(tasks.locator('[data-today-task]')).toHaveCount(4);
  await expect(card(page,overdue)).toHaveCount(0);
});

for(const format of ['TEXT','HTML'])test('planned task details show safe links and private images from '+format,async({page,request})=>{
  const {api,create}=await setup(page,request),body=format==='TEXT'?'[Specification](https://example.invalid/spec)\n\n![Overview](Images/overview.png)\n\n![Remote](https://example.invalid/tracker.png)':'<p><a href="https://example.invalid/spec">Specification</a></p><img src="Images/overview.png" alt="Overview" onerror="window.taskImageUnsafe=true"><img src="https://example.invalid/tracker.png" alt="Remote"><script>window.taskImageUnsafe=true</script>';
  const task=await create('Review website',format,body);let external=0;page.on('request',request=>{if(request.url().startsWith('https://example.invalid/'))external++;});await today(page);
  const action=card(page,task.id);await expect(action).toContainText('Website');
  await expect(action.locator('[data-project-icon="globe"]')).toBeVisible();
  await expect(action).toHaveCSS('border-left-color','rgb(40, 92, 168)');await action.focus();await action.press('Enter');
  const popup=page.locator('#task-details');await expect(popup).toBeVisible();await expect(page.locator('#today-panel')).toBeVisible();await expect(page.locator('#tasks-panel')).toBeHidden();await expect(popup).toContainText('Planning client');
  await expect(popup.getByRole('link',{name:'Specification',exact:true})).toHaveAttribute('rel','noopener noreferrer');await expect(popup.getByRole('link',{name:'Open task URL',exact:true})).toHaveAttribute('href','https://example.invalid/work');
  const preview=popup.getByRole('img',{name:'Overview',exact:true});await expect(preview).toHaveAttribute('src',/^blob:/);await preview.scrollIntoViewIfNeeded();await expect.poll(()=>preview.evaluate(image=>image.naturalWidth)).toBeGreaterThan(0);await expect(popup.locator('script,img[src^="https:"]')).toHaveCount(0);expect(await page.evaluate(()=>window.taskImageUnsafe)).toBeUndefined();expect(external).toBe(0);
  expect((await(await api('GET','/tasks/'+task.id)).json()).body).toEqual({format,content:body});
  expect((await new AxeBuilder({page}).include('#task-details').analyze()).violations).toEqual([]);
  // A delayed Close hint consumes Escape before the containing native dialog.
  // Wait for it explicitly rather than racing accessibility-analysis duration.
  await popup.getByRole('button',{name:'Close',exact:true}).focus();const hint=page.getByRole('tooltip');await expect(hint).toBeVisible();await page.keyboard.press('Escape');await expect(hint).toBeHidden();await expect(popup).toBeVisible();
  await page.keyboard.press('Escape');await expect(popup).toBeHidden();await expect(action).toBeFocused();
  await page.locator('[data-tab=tasks]').click();await page.locator('#tasks-list').getByRole('button',{name:'Open task Review website',exact:true}).click();await expect(popup.getByRole('img',{name:'Overview',exact:true})).toHaveAttribute('src',/^blob:/);
});

test('planned cards match summary typography, retain keyboard focus and fit narrow themes',async({page,request})=>{
  const {create}=await setup(page,request),task=await create('A long planned review title that must fit the sidebar');await today(page);
  const action=card(page,task.id),heading=page.locator('#today-sidebar .today-summary h3').first();
  for(const width of [1440,390,320]){
    await page.setViewportSize({width,height:1000});
    for(const theme of ['timekeeper','timekeeper-dark']){
      await page.evaluate(theme=>{document.documentElement.dataset.theme=theme;document.documentElement.dataset.bsTheme=theme==='timekeeper'?'light':'dark';},theme);
      await expect(action).toHaveCSS('font-size',await resolvedLength(page,'--calendar-card-font-size'));await expect(action.locator('strong')).toHaveCSS('font-size',await action.evaluate(node=>getComputedStyle(node).fontSize));await expect(action).toHaveCSS('border-left-color','rgb(40, 92, 168)');await expect(heading).toBeVisible();expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
      await action.click();const popup=page.locator('#task-details');await expect(popup).toBeVisible();expect((await new AxeBuilder({page}).include('#task-details').analyze()).violations).toEqual([]);await popup.getByRole('button',{name:'Close',exact:true}).click();await expect(action).toBeFocused();await captureScreenshot(page,{path:`test-results/planned-tasks-${theme}-${width}.png`});
    }
  }
  await page.setViewportSize({width:1440,height:1000});await action.hover();await page.evaluate(()=>window.plannedAction=document.querySelector('[data-today-task]'));
  await page.mouse.down();await page.evaluate(()=>document.querySelector('#refresh').click());await expect(page.locator('#status')).toHaveText('Up to date');await page.mouse.up();
  const popup=page.locator('#task-details');await expect(popup).toBeVisible();await popup.getByRole('button',{name:'Close',exact:true}).click();await expect(action).toBeFocused();expect(await action.evaluate(node=>node===window.plannedAction)).toBe(true);
});

test('opening planned task details preserves an editable daily draft',async({page,request})=>{
  const {api,create}=await setup(page,request),task=await create('Review without leaving Today');await today(page);
  const journal=page.locator('#today-note-editor');await journal.getByRole('button',{name:'Markdown source',exact:true}).click();const draft=page.locator('#today-journal-body');await draft.fill('# Keep this daily draft\n\nMy work stays here.');
  await card(page,task.id).click();await expect(page.locator('#task-details')).toBeVisible();await expect(page.locator('#today-panel')).toBeVisible();await page.keyboard.press('Escape');await expect(draft).toHaveValue('# Keep this daily draft\n\nMy work stays here.');
  await expect.poll(async()=>(await(await api('GET','/day-entries/'+date)).json()).body).toBe('# Keep this daily draft\n\nMy work stays here.');
});

test('read-only planned details allow private images while write actions stay disabled',async({page,request,browser})=>{
  const {api,create}=await setup(page,request),task=await create('Read-only review','TEXT','![Overview](Images/overview.png)'),token=await(await api('POST','/auth/tokens',{name:'Planned viewer',permissions:['read'],expiresAt:null})).json();
  const viewer=await browser.newContext({baseURL:process.env.TIMEKEEPER_WEB_URL,ignoreHTTPSErrors:true}),read=await viewer.newPage();
  try{
    await read.goto('/web/');await read.locator('#auth-mode').selectOption('token');await read.locator('#token').fill(token.token);await read.locator('#login-form button[type=submit]').click();await expect(read.locator('#status')).toHaveText('Up to date');await chooseTodayDate(read,date);await card(read,task.id).click();
    const popup=read.locator('#task-details');await expect(popup.getByRole('img',{name:'Overview',exact:true})).toHaveAttribute('src',/^blob:/);for(const name of ['Edit task','Delete task','Start tracking'])await expect(popup.getByRole('button',{name,exact:true})).toBeDisabled();
  }finally{await viewer.close();}
});

test('closing or signing out cancels a late private task image',async({page,request})=>{
  const {api,asset,create}=await setup(page,request),task=await create('Delayed private review','TEXT','![Private overview](Images/overview.png)');let release,arrived;
  const gate=new Promise(resolve=>release=resolve),started=new Promise(resolve=>arrived=resolve);
  await page.route('**/api/v1/notes/entries/'+asset.id+'/content',async route=>{const response=await route.fetch();arrived();await gate;await route.fulfill({response}).catch(()=>{});});
  try{
    await today(page);await card(page,task.id).click();await started;
    // Model session revocation in another tab, then the next background refresh.
    await api('POST','/auth/logout');await page.evaluate(()=>document.querySelector('#refresh').click());await expect(page.locator('#workspace')).toBeHidden();release();await page.unrouteAll({behavior:'wait'});await expect(page.locator('#task-details')).toBeHidden();await expect(page.locator('#task-details img')).toHaveCount(0);await expect(page.locator('#task-details-title')).toBeEmpty();
  }finally{release();}
});
