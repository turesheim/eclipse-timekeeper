import {chooseTodayDate} from './today-calendar.js';
import {navigateView,returnToWorkspace} from './navigation.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {openFocusSelector} from './navigation.js';
import {captureScreenshot} from './screenshots.js';

async function login(page,user){
  await page.goto('/web/#account/focus');await page.locator('#auth-mode').selectOption('login');
  await page.locator('#username').fill(user.username);await page.locator('#password').fill(user.password);
  await page.getByRole('button',{name:'Sign in',exact:true}).click();await expect(page.locator('#status')).toHaveText('Up to date');
  await expect(page.locator('#focus-settings')).toBeVisible();
}
async function selectFocus(page,label){
  await openFocusSelector(page);await page.locator('#focus-select').selectOption({label});
  const control=page.getByRole('button',{name:/^Focus(?:,|$)/});
  await expect(control).toHaveAccessibleName(`Focus, ${label}`);await control.click();
}

test('focus areas filter every client view, totals and separately loaded calendar events without losing work',async({page,request})=>{
  test.setTimeout(90000);
  const username='focus-'+randomUUID().slice(0,8),password='Private focus area test password';
  const created=await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{username,password,displayName:username,email:username+'@example.org',administrator:false}});expect(created.status()).toBe(201);
  await login(page,{username,password});
  const identity=await(await browserRequest(page).get('/api/v1/auth/session')).json();
  const headers={'X-CSRF-Token':identity.csrf,'X-Timekeeper-Owner':Buffer.from(identity.ownerId).toString('base64url')};
  const api=async(method,path,data,extra={})=>{const result=await browserRequest(page).fetch('/api/v1'+path,{method,data,headers:{...headers,...extra}});expect(result.ok(),`${method} ${path}: ${result.status()}`).toBeTruthy();return result;};
  const clients=[],projects=[],sessions=[],tasks=[];
  for(const [index,name] of ['Included client','Excluded client'].entries()){
    const client=await(await api('POST','/clients',{name,color:index?'#cc2211':'#118866'})).json();clients.push(client);
    const project=await(await api('POST','/projects',{name:name+' project',clientId:client.id,icon:'code'})).json();projects.push(project);
    const task=await(await api('POST','/tasks',{summary:name+' task',projectId:project.id,parentTaskId:null,url:null})).json();
    tasks.push(task);
    sessions.push(await(await api('POST','/work-sessions',{clientId:client.id,projectId:project.id,summary:name+' session',start:'2025-05-17T08:00:00Z',end:'2025-05-17T09:00:00Z'})).json());
    await api('POST','/activities',{taskId:task.id,projectId:project.id,start:'2025-05-17T08:00:00Z',end:'2025-05-17T09:00:00Z',summary:name+' activity',labelIds:[]});
  }
  await page.route('**/api/v1/calendar-events?**',async route=>{
    const response=await route.fetch(),body=await response.json();await route.fulfill({response,json:{...body,items:clients.map((client,index)=>({key:'focus-event-'+index,subscriptionId:randomUUID(),eventVersion:1,title:client.name+' meeting',description:'Private description',allDay:false,start:'2025-05-17T12:00:00Z',end:'2025-05-17T13:00:00Z',firstDate:'2025-05-17',endDate:'2025-05-18',clientId:client.id,clientName:client.name,calendarName:'Calendar',activityIds:[]}))}});
  });
  await page.reload();await expect(page.locator('#focus-settings')).toBeVisible();
  const form=page.locator('#focus-settings');await form.getByRole('button',{name:'Add focus area',exact:true}).click();
  await form.getByLabel('Name',{exact:true}).fill('Work');await form.getByRole('button',{name:'Clients (0)',exact:true}).click();const popup=page.getByRole('dialog',{name:'Clients',exact:true});await popup.getByLabel(clients[0].name,{exact:true}).check();await popup.getByRole('button',{name:'Apply',exact:true}).click();await expect(form.getByRole('button',{name:'Clients (1)',exact:true})).toBeVisible();await form.getByRole('button',{name:'Save',exact:true}).click();await expect(form).toContainText('Saved');
  await form.getByRole('button',{name:'Add focus area',exact:true}).click();await form.getByLabel('Name',{exact:true}).last().fill('Empty');await form.getByRole('button',{name:'Save',exact:true}).click();await expect(form).toContainText('Saved');
  await form.getByRole('button',{name:'Clients (1)',exact:true}).click();
  await popup.getByLabel(clients[1].name,{exact:true}).check();await popup.getByRole('button',{name:'Cancel',exact:true}).click();
  await form.getByRole('button',{name:'Clients (1)',exact:true}).click();await expect(popup.getByLabel(clients[1].name,{exact:true})).not.toBeChecked();
  await popup.getByRole('searchbox',{name:'Search clients',exact:true}).fill('Included');await expect(popup.getByRole('checkbox')).toHaveCount(1);await popup.getByRole('searchbox').press('Enter');await expect(popup).toBeVisible();
  const row=popup.locator('.focus-client-choice').first(),box=await row.getByRole('checkbox').boundingBox(),text=await row.locator('span').boundingBox();expect(box.x+box.width).toBeLessThan(text.x);
  expect((await new AxeBuilder({page}).include('.focus-clients-dialog').analyze()).violations).toEqual([]);
  await page.setViewportSize({width:390,height:844});await captureScreenshot(page,{path:'test-results/focus-client-popup-mobile.png',fullPage:true});await page.keyboard.press('Escape');await expect(popup).not.toBeVisible();
  await expect(form.getByRole('button',{name:'Clients (1)',exact:true})).toBeFocused();
  await page.setViewportSize({width:1440,height:1000});await captureScreenshot(page,{path:'test-results/focus-settings-compact.png',fullPage:true});
  for(const width of [1440,390]){await page.setViewportSize({width,height:900});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBeTruthy();}
  const accessibility=await new AxeBuilder({page}).withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();expect(accessibility.violations.map(value=>value.id)).toEqual([]);
  await page.setViewportSize({width:1440,height:1000});await returnToWorkspace(page);
  await chooseTodayDate(page,'2025-05-17');await selectFocus(page,'Work');
  await expect(page.locator('#today-sessions')).toContainText(clients[0].name);await expect(page.locator('#today-sessions')).not.toContainText(clients[1].name);
  await expect(page.locator('#today-events')).toContainText(clients[0].name+' meeting');await expect(page.locator('#today-events')).not.toContainText(clients[1].name);
  for(const [tab,root] of [['clients','#clients'],['projects','#projects']]){await navigateView(page,tab);await expect(page.locator(root)).toContainText(clients[0].name);await expect(page.locator(root)).toContainText(clients[1].name);}
  await test.step('Opening catalog settings preserves the focused activity report',async()=>{
    await navigateView(page,'activities');await page.getByLabel('Week containing',{exact:true}).fill('2025-05-17');
    await expect(page.locator('#week-total')).toHaveText('1h 0m');await expect(page.locator('#activities')).toContainText(tasks[0].summary);await expect(page.locator('#activities')).not.toContainText(tasks[1].summary);
    await navigateView(page,'clients');await returnToWorkspace(page);
    await expect(page.locator('#activities-panel')).toBeVisible();await expect(page.locator('#week-total')).toHaveText('1h 0m');
    await expect(page.locator('#activities')).toContainText(tasks[0].summary);await expect(page.locator('#activities')).not.toContainText(tasks[1].summary);
  });
  await navigateView(page,'calendar');await page.locator('#calendar-date').fill('2025-05-17');
  await expect(page.locator(`[data-session-id="${sessions[0].id}"]`).first()).toBeVisible();await expect(page.locator(`[data-session-id="${sessions[1].id}"]`)).toHaveCount(0);
  await expect(page.locator('.calendar-planned')).toContainText([clients[0].name+' meeting']);
  await navigateView(page,'track');await page.locator('#track-month').fill('2025-05');
  await expect(page.locator('#track-panel')).toContainText(clients[0].name);await expect(page.locator('#track-panel')).not.toContainText(clients[1].name);
  await expect(page.locator('#work-session-title')).toHaveText(clients[0].name+' session');
  await captureScreenshot(page,{path:'test-results/focus-calendar.png',fullPage:true});
  await selectFocus(page,'Empty');await expect(page.locator('#track-panel')).not.toContainText(clients[0].name);
  await expect(page.locator('#session-edit')).toBeDisabled();
  await navigateView(page,'clients');await expect(page.locator('#clients')).toContainText(clients[0].name);await expect(page.locator('#clients')).toContainText(clients[1].name);
  await selectFocus(page,'No focus');await expect(page.locator('#clients')).toContainText(clients[1].name);
  expect((await(await api('GET','/work-sessions')).json()).items).toHaveLength(2);
  // Activity reports follow a task's current project after a move. Session
  // client ownership remains unchanged, independently of that task move.
  let task=await api('GET','/tasks/'+tasks[0].id);
  await api('PUT','/tasks/'+tasks[0].id,{summary:tasks[0].summary,projectId:projects[1].id,parentTaskId:null,url:null},{'If-Match':task.headers().etag});
  await page.locator('#refresh').click();await selectFocus(page,'Work');await navigateView(page,'activities');
  await expect(page.locator('#week-total')).toHaveText('0h 0m');await expect(page.locator('#activities')).not.toContainText(tasks[0].summary);
  const report=await(await api('GET','/reports/activities?'+new URLSearchParams({from:'2025-05-12T00:00:00Z',to:'2025-05-19T00:00:00Z',projectId:projects[0].id,zoneId:'UTC'}))).json();expect(report.total).toBe('PT0S');
  task=await api('GET','/tasks/'+tasks[0].id);
  await api('PUT','/tasks/'+tasks[0].id,{summary:tasks[0].summary,projectId:projects[0].id,parentTaskId:null,url:null},{'If-Match':task.headers().etag});
  await page.locator('#refresh').click();await expect(page.locator('#activities')).toContainText(tasks[0].summary);
  // Focus is a view preference, never permission to start a second timer.
  const running=await(await api('POST','/work-sessions/start',{clientId:clients[1].id,summary:'Outside focus timer'},{'Idempotency-Key':randomUUID()})).json();
  await page.locator('#refresh').click();await expect(page.locator('#session-stop')).toBeVisible();
  await expect(page.locator('#work-session-title')).toHaveText('Work outside this focus');await expect(page.locator('#session-start')).toBeHidden();
  await page.locator('#session-stop').click();await expect(page.locator('#session-start')).toBeVisible();
  expect((await(await api('GET','/work-sessions/'+running.id)).json()).end).toBeTruthy();
  await page.getByRole('button',{name:'Sign out',exact:true}).click();await expect(page.locator('#login')).toBeVisible();
  await expect(page.locator('#workspace-focus summary')).toHaveAttribute('aria-label','Focus');
  await expect(page.locator('#focus-selection')).toBeEmpty();
});
