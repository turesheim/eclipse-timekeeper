import {chooseTodayDate} from './today-calendar.js';
import {appendEditorText,clickNoteAction} from './editor-interactions.js';
import {saveMarkdown} from './editor-interactions.js';
import {captureScreenshot} from './screenshots.js';
import {setTheme,returnToWorkspace} from './navigation.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import AxeBuilder from '@axe-core/playwright';
import {browserRequest} from './browser-request.js';
import {tooltipFor} from './tooltips.js';

const fixture=()=>process.env.TIMEKEEPER_WEB_CALENDAR_FIXTURE;
const base=()=>process.env.TIMEKEEPER_WEB_URL;
const activitiesPath='/activities?from=2026-05-03T00:00:00Z&to=2026-05-12T00:00:00Z';
const reportPath='/reports/activities?from=2026-05-03T00:00:00Z&to=2026-05-12T00:00:00Z&zoneId=Europe%2FOslo';
const ics=(events)=>'BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Timekeeper//Browser calendar test//EN\r\n'+events.map(value=>'BEGIN:VEVENT\r\nDTSTAMP:20260101T000000Z\r\n'+value.replaceAll('\n','\r\n')+'\r\nEND:VEVENT\r\n').join('')+'END:VCALENDAR\r\n';
const meeting='UID:browser-meeting\nDTSTART:20260504T083000Z\nDTEND:20260504T093000Z\nSUMMARY:Planned meeting\nDESCRIPTION:Discuss the release\\nReview open items\nLOCATION:Meeting room';
test.beforeAll(async({request})=>{
  expect(fixture(),'Calendar browser tests require the loopback iCalendar fixture').toBeTruthy();
  const headers={Origin:new URL(base()).origin},status=await request.get('/api/v1/auth/status',{headers});
  if((await status.json()).setupRequired){const reply=await request.post('/api/v1/auth/setup',{headers,data:{code:process.env.TIMEKEEPER_WEB_SETUP_CODE,username:'browser-admin',password:process.env.TIMEKEEPER_WEB_PASSWORD,displayName:'browser-admin',email:'browser-admin@example.org'}});expect(reply.status()).toBe(200);await request.post('/api/v1/auth/logout',{headers:{...headers,'X-CSRF-Token':(await reply.json()).csrf}});}
});
async function fresh(request){
  const username='calendar-'+randomUUID().slice(0,8),password='Independent calendar subscription password';
  const result=await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false}});expect(result.status()).toBe(201);return {username,password};
}
async function ready(page){await expect(page.locator('#session')).toBeVisible();await expect(page.locator('#status')).toHaveText((await page.locator('html').getAttribute('lang'))==='nb-NO'?'Oppdatert':'Up to date');}
async function login(page,user,navigate=true){if(navigate)await page.goto('/web/');await expect(page.locator('#login-form button[type=submit]')).toBeEnabled();await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(user.username);await page.locator('#password').fill(user.password);await page.locator('#login-form button[type=submit]').click();await ready(page);}
async function apiFor(page){
  const request=browserRequest(page),identity=await(await request.get('/api/v1/auth/session')).json();
  return async(method,path,data,extra={})=>{const reply=await request.fetch('/api/v1'+path,{method,data,headers:{'X-CSRF-Token':identity.csrf,...extra}});expect(reply.ok(),`${method} ${path}: ${reply.status()}`).toBe(true);return reply;};
}
async function provider(request,events=[meeting],options={}){const reply=await request.post(fixture()+'/feeds',{data:{body:ics(events),...options}});expect(reply.status()).toBe(201);return reply.json();}
async function setup(browser,request,{fastCalendarPolls=false}={}){
  const user=await fresh(request),context=await browser.newContext({baseURL:base(),ignoreHTTPSErrors:true,locale:'en-GB',timezoneId:'America/Los_Angeles'}),page=await context.newPage();
  // Exercise real interval callbacks without advancing request deadlines or autosave.
  if(fastCalendarPolls)await page.addInitScript(()=>{const interval=window.setInterval;window.setInterval=(callback,delay,...args)=>interval(callback,delay===30000?1000:delay,...args);});
  await login(page,user);let api=await apiFor(page);
  const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'Europe/Oslo'},{'If-Match':profile.headers().etag});
  const client=await(await api('POST','/clients',{name:'Meeting client',color:'#176653'})).json();await page.reload();await ready(page);api=await apiFor(page);
  return {user,context,page,api,client};
}
async function calendar(page){await page.locator('[data-tab=calendar]').click();await page.locator('#calendar-date').fill('2026-05-04');await expect(page.locator('#calendar-zone')).toContainText('2026-05-04');await expect(page.locator('#calendar-panel .calendar-subscriptions')).toHaveCount(0);}
async function subscribe(page,client,feed,name='Team planning',types={}){
  await manage(page);await page.locator('#calendar-subscription-add').click();const dialog=page.locator('#calendar-subscription-editor');await dialog.getByLabel('Name',{exact:true}).fill(name);await dialog.locator('select[name=clientId]').selectOption(client.id);await dialog.getByLabel('Calendar feed URL',{exact:true}).fill(feed.url);
  if(types.includeTodos)await dialog.getByText('Advanced feed options',{exact:true}).click();
  for(const [name,checked]of Object.entries(types))await dialog.locator(`input[name=${name}]`).setChecked(checked);
  const response=page.waitForResponse(reply=>reply.request().method()==='POST'&&new URL(reply.url()).pathname==='/api/v1/calendar-subscriptions');await dialog.getByRole('button',{name:'Save',exact:true}).click();const reply=await response;expect(reply.status()).toBe(201);await expect(dialog).toBeHidden();await tracking(page);return reply.json();
}
const planned=(page,subscription)=>page.locator(`.calendar-planned[data-calendar-subscription-id="${subscription.id}"]`);
async function manage(page){
  if(!page.url().endsWith('#account/calendars')){if(await page.locator('#account-menu').getAttribute('open')===null)await page.locator('#account-menu > summary').click();await page.locator('#account').click();await page.locator('#account-navigation a[href="#account/calendars"]').click();}
  await expect(page.locator('#account-content .calendar-subscriptions')).toBeVisible();await expect(page.locator('#account-content')).toHaveAttribute('aria-busy','false');
}
async function tracking(page){await returnToWorkspace(page);await expect(page.locator('#workspace')).toBeVisible();}
async function expectClientIndicator(page,item){
  const expected=await page.evaluate(()=>{
    const reference=document.createElement('div');reference.className='calendar-summary-card track-client-day';reference.style.setProperty('--client-color','#176653');document.body.append(reference);
    const style=getComputedStyle(reference),values=Object.fromEntries(['background-color','color','border-inline-start-color','border-inline-start-width','border-inline-start-style'].map(property=>[property,style.getPropertyValue(property)]));reference.remove();return values;
  });
  for(const [property,value]of Object.entries(expected))await expect(item).toHaveCSS(property,value);
}
async function convert(page,subscription){await planned(page,subscription).click();await page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true}).click();}
async function saveActivity(page){const reply=page.waitForResponse(response=>response.request().method()==='POST'&&new URL(response.url()).pathname.endsWith('/activity'));await page.locator('#save').click();const response=await reply;expect(response.status()).toBe(201);await expect(page.locator('#editor')).toBeHidden();return response.json();}

test('subscription settings exclude Internet account calendars while Week still presents their events',async({browser,request})=>{
  const {page,context,api,client}=await setup(browser,request);
  try{
    const linkFeed=await provider(request),accountFeed=await provider(request,[meeting.replace('browser-meeting','account-meeting').replace('Planned meeting','Internet account meeting')]);
    const link=await(await api('POST','/calendar-subscriptions',{name:'Same calendar name',clientId:client.id,url:linkFeed.url,visible:true},{'Idempotency-Key':randomUUID()})).json();
    const account=await(await api('POST','/calendar-subscriptions',{name:'Same calendar name',clientId:client.id,url:accountFeed.url,visible:true},{'Idempotency-Key':randomUUID()})).json();
    await page.route('**/api/v1/calendar-subscriptions',async route=>{
      if(route.request().method()!=='GET')return route.continue();const response=await route.fetch(),data=await response.json();
      for(const item of data.items)if(item.id===account.id){item.managed=true;item.connectionId=randomUUID();}
      await route.fulfill({response,json:data});
    });
    await page.reload();await ready(page);await manage(page);
    await expect(page.locator('#calendar-subscriptions-title')).toHaveText('Calendars (1)');await expect(page.locator('#calendar-subscription-list > li')).toHaveCount(1);
    await expect(page.locator(`[data-calendar-action="visible:${link.id}"]`)).toBeVisible();await expect(page.locator(`[data-calendar-action="visible:${account.id}"]`)).toHaveCount(0);
    await tracking(page);await calendar(page);await expect(planned(page,link)).toBeVisible();await expect(planned(page,account)).toBeVisible();
  }finally{await context.close();}
});

test('calendar sharing guidance explains provider links and task limits with keyboard-accessible help',async({browser,request})=>{
  const {page,context}=await setup(browser,request);
  try{
    await page.goto('/web/#account/calendars');await ready(page);await manage(page);
    const guide=page.getByRole('region',{name:'Calendar subscriptions without sign-in',exact:true});await expect(guide).toBeVisible();
    await expect(page.locator('#calendar-subscriptions-content')).toContainText('HTTPS or webcal');
    await expect(guide).toContainText('Removing a subscription here does not revoke its link');
    for(const [name,step,host,key]of [
      ['Microsoft 365 (Office 365 / Outlook)','Copy the ICS link','support.microsoft.com','Enter'],
      ['Google Calendar','Secret address in iCal format','support.google.com','Space'],
      ['Apple Calendar (iCloud)','Turn on Public Calendar','support.apple.com','Enter']
    ]){
      const summary=guide.locator('summary').filter({hasText:name}),details=summary.locator('..');await expect(details).not.toHaveAttribute('open','');
      await summary.focus();await page.keyboard.press(key);await expect(details).toHaveAttribute('open','');await expect(details).toContainText(step);
      const help=details.getByRole('link');expect(new URL(await help.getAttribute('href')).hostname).toBe(host);await expect(help).toHaveAttribute('rel','noopener noreferrer');
    }
    const tasks=guide.locator('summary').filter({hasText:'Specialized task feeds'});await tasks.focus();await page.keyboard.press('Enter');
    await expect(tasks.locator('..')).toContainText('VTODO');await expect(tasks.locator('..')).toContainText('Google Tasks and Microsoft To Do are not included');await expect(tasks.locator('..')).toContainText('ordinary Google or Microsoft calendar subscription supplies calendar events');
    await captureScreenshot(page,{path:'test-results/account-calendar-sharing-desktop.png',fullPage:true});
    await page.setViewportSize({width:390,height:844});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
    await captureScreenshot(page,{path:'test-results/account-calendar-sharing-mobile.png',fullPage:true});
    await page.locator('#calendar-subscription-add').click();await expect(page.locator('#calendar-subscription-editor')).toBeVisible();await page.keyboard.press('Escape');await expect(page.locator('#calendar-subscription-add')).toBeFocused();
  }finally{await context.close();}
});

test('calendar subscriptions show client-coloured plans and create reviewed activities at their actual times',async({browser,request})=>{
  const f=await setup(browser,request);const {page,api,context,client}=f;
  try{
    const work=await(await api('POST','/work-sessions',{clientId:client.id,projectId:null,summary:'Actual work',labelIds:[],start:'2026-05-04T08:00:00Z',end:'2026-05-04T12:00:00Z'})).json();
    const independent=await(await api('POST','/activities',{taskId:null,projectId:null,summary:'Independent research',labelIds:[],start:'2026-05-04T07:00:00Z',end:'2026-05-04T07:30:00Z'})).json();
    await page.reload();await ready(page);await calendar(page);const beforeReport=await(await api('GET',reportPath)).json();const feed=await provider(request),subscription=await subscribe(page,client,feed);
    await expect(planned(page,subscription)).toHaveCount(1);await expect(planned(page,subscription)).toContainText('Planned meeting');await expect(planned(page,subscription)).toContainText('Meeting client');await expect(planned(page,subscription)).toContainText('Team planning');
    expect((await(await api('GET',reportPath)).json()).total).toBe(beforeReport.total);
    await expect(planned(page,subscription)).toHaveAttribute('data-imported','false');await expect(planned(page,subscription)).toHaveCSS('border-top-style','dotted');await expect(planned(page,subscription).locator('.icon')).toHaveCount(0);
    await expectClientIndicator(page,planned(page,subscription));
    const before=await api('GET','/work-sessions/'+work.id),activities=(await(await api('GET',activitiesPath)).json()).items;expect(activities).toHaveLength(1);
    await expect(page.locator('[data-calendar-activity-id]')).toHaveCount(0);expect((await(await api('GET','/activities/'+independent.id)).json()).summary).toBe('Independent research');
    await planned(page,subscription).focus();await page.keyboard.press('Enter');const details=page.locator('#calendar-event-details');await expect(details).toBeVisible();await expect(details).toContainText('Discuss the release');await expect(details).toContainText('Review open items');await expect(details).toContainText('Meeting room');await expect(page.locator('#editor')).toBeHidden();
    await details.getByRole('button',{name:'Create activity',exact:true}).click();await expect(page.locator('#editor')).toBeVisible();await expect(page.locator('#field-summary')).toHaveValue('Planned meeting\n\nDiscuss the release\nReview open items');await expect(page.locator('#field-start')).toHaveValue('2026-05-04T10:30:00');
    await page.locator('#cancel').click();expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(1);
    await planned(page,subscription).click();await details.getByRole('button',{name:'Create activity',exact:true}).click();
    const response=page.waitForResponse(reply=>reply.request().method()==='POST'&&new URL(reply.url()).pathname.endsWith('/activity'));await page.locator('#save').click();const created=await response;expect(created.status()).toBe(201);const ids=(await created.json()).activityIds;expect(ids).toHaveLength(1);await expect(page.locator('#editor')).toBeHidden();
    expect((await(await api('GET',reportPath)).json()).total).toBe('PT1H30M');
    await expect(planned(page,subscription)).toHaveAttribute('data-imported','true');await expect(planned(page,subscription)).toHaveCSS('border-top-style','solid');await expectClientIndicator(page,planned(page,subscription));await expect(planned(page,subscription).locator('.icon')).toHaveCount(0);
    await expect(page.locator('[data-calendar-activity-id]')).toHaveCount(0);await page.locator('[data-tab=activities]').click();const recorded=page.locator(`#activities [data-activity-id="${ids[0]}"]`);await expect(recorded).toContainText('Planned meeting');await recorded.getByRole('button',{name:'Edit',exact:true}).click();await expect(page.locator('#fields')).toContainText('Team planning');await page.locator('#cancel').click();await calendar(page);
    expect((await api('GET','/work-sessions/'+work.id)).headers().etag).toBe(before.headers().etag);expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(2);
    await planned(page,subscription).click();await expect(details.getByRole('button',{name:'Create activity',exact:true})).toBeDisabled();await expect(details).toContainText('already been created');await page.keyboard.press('Escape');
    const observed=await(await request.get(feed.control)).json();expect(observed.headers.Authorization).toBeUndefined();expect(observed.headers.Cookie).toBeUndefined();
    await page.setViewportSize({width:1440,height:1000});await captureScreenshot(page,{path:'test-results/calendar-subscriptions-desktop.png',fullPage:true});
  }finally{await context.close();}
});

test('meeting links render with provider icons in event dialogs and tooltips without loading description resources',async({browser,request})=>{
  const {page,context,client}=await setup(browser,request),loads=[];
  page.on('request',request=>{if(request.url().includes('untrusted.example.test'))loads.push(request.url());});
  try{
    const teams='https://teams.microsoft.com/l/meetup-join/19%3ameeting?context=%7B%7D',meet='https://meet.google.com/abc-defg-hij',zoom='https://us02web.zoom.us/j/123456789?pwd=private';
    const feed=await provider(request,[`UID:video-call\nDTSTART:20260504T083000Z\nDTEND:20260504T093000Z\nSUMMARY:Video call\nLOCATION:${teams}\nDESCRIPTION:<p><strong>Join remotely</strong></p><a href="${meet}">Join room</a> <a href="${zoom}">Join Zoom</a><img src="https://untrusted.example.test/image" onerror="window.calendarInjection=true"><a href="javascript:alert(1)">Unsafe</a>`,
      'UID:generic-call\nDTSTART:20260504T110000Z\nDTEND:20260504T113000Z\nSUMMARY:Other video call\nLOCATION:https://video.example.test/room\nDESCRIPTION:Office <img> text and https://teams.microsoft.com.evil.example.test/join']);
    await calendar(page);const subscription=await subscribe(page,client,feed),item=planned(page,subscription).filter({has:page.locator('strong',{hasText:/^Video call$/})});
    const assertLinks=async host=>{
      for(const [provider,href,glyph]of [['teams',teams,'microsoft-teams'],['google-meet',meet,'google'],['zoom',zoom,'camera-video-fill']]){
        const link=host.locator(`[data-meeting-provider="${provider}"]`);await expect(link).toHaveAttribute('href',href);await expect(link.locator('.bi-'+glyph)).toHaveCount(1);await expect(link).toHaveAttribute('target','_blank');await expect(link).toHaveAttribute('rel','noopener noreferrer');
      }
      await expect(host.locator('img,script,iframe')).toHaveCount(0);await expect(host.getByText('Unsafe',{exact:true})).not.toHaveAttribute('href');
    };
    await assertLinks(await tooltipFor(item));await page.keyboard.press('Escape');await item.click();const details=page.locator('#calendar-event-details');await assertLinks(details);await expect(details.locator('strong')).toHaveText('Join remotely');
    for(const theme of ['timekeeper','timekeeper-dark']){
      await details.getByRole('button',{name:'Close',exact:true}).click();await setTheme(page,theme);await page.setViewportSize({width:320,height:844});await item.click();await assertLinks(details);expect(await details.evaluate(node=>node.scrollWidth<=node.clientWidth+1)).toBe(true);
      expect((await new AxeBuilder({page}).include('#calendar-event-details').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);
    }
    await captureScreenshot(page,{path:'test-results/calendar-meeting-links-mobile.png'});await details.getByRole('button',{name:'Close',exact:true}).click();await page.setViewportSize({width:1280,height:900});
    await planned(page,subscription).filter({hasText:'Other video call'}).click();await expect(details.locator('[data-meeting-provider=video] .bi-camera-video')).toHaveCount(1);await expect(details.locator('[data-meeting-provider=teams]')).toHaveCount(0);await expect(details.getByRole('link',{name:'https://teams.microsoft.com.evil.example.test/join',exact:true})).toBeVisible();await details.getByRole('button',{name:'Close',exact:true}).click();
    await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');await page.locator('#today-events button').filter({has:page.locator('strong',{hasText:/^Video call$/})}).click();const today=page.locator('#today-event-details');await assertLinks(today);await captureScreenshot(page,{path:'test-results/today-meeting-links.png'});
    await context.route('https://meet.google.com/**',route=>route.fulfill({contentType:'text/html',body:'Meeting fixture'}));const opened=page.waitForEvent('popup');await today.locator('[data-meeting-provider=google-meet]').click();const popup=await opened;await popup.waitForLoadState();expect(await popup.evaluate(()=>window.opener)).toBeNull();await expect(popup.locator('body')).toHaveText('Meeting fixture');await popup.close();
    expect(await page.evaluate(()=>!!window.calendarInjection)).toBe(false);expect(loads).toEqual([]);
  }finally{await context.close();}
});

test('calendar manual refresh applies cancellations while removing subscriptions preserves converted activities',async({browser,request})=>{
  test.setTimeout(90000);const {page,api,context,client}=await setup(browser,request);
  try{
    await calendar(page);const feed=await provider(request),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(1);
    await convert(page,subscription);const saved=await saveActivity(page),id=saved.activityIds[0],before=await api('GET','/activities/'+id);
    const current=await(await api('GET','/calendar-subscriptions/'+subscription.id)).json();await request.put(feed.control,{data:{body:ics([])}});
    // The server's documented manual-refresh cooldown starts at lastAttempt.
    // Wait for that explicit deadline, rather than retrying a write repeatedly.
    await page.waitForTimeout(Math.max(0,Date.parse(current.lastAttempt)+30100-Date.now()));
    await manage(page);await page.getByRole('button',{name:'Refresh calendar Team planning',exact:true}).click();await expect(planned(page,subscription)).toHaveCount(0);expect((await api('GET','/activities/'+id)).headers().etag).toBe(before.headers().etag);
    await page.getByRole('button',{name:'Remove calendar Team planning',exact:true}).click();const dialog=page.locator('#calendar-subscription-editor');await expect(dialog).toContainText('Activities already created from this calendar will be kept');await dialog.getByRole('button',{name:'Delete',exact:true}).click();await expect(dialog).toBeHidden();
    await expect(page.locator('#calendar-subscription-list')).toContainText('No calendar subscriptions yet');await tracking(page);await expect(page.locator('[data-calendar-activity-id]')).toHaveCount(0);expect((await api('GET','/activities/'+id)).headers().etag).toBe(before.headers().etag);
  }finally{await context.close();}
});

test('calendar recurring meetings spanning midnight convert only the selected occurrence and restore its focused day',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);
  try{
    await calendar(page);const feed=await provider(request,['UID:night-series\nDTSTART:20260504T215900Z\nDTEND:20260504T220100Z\nRRULE:FREQ=WEEKLY;COUNT=2\nSUMMARY:Late recurring meeting']),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(2);
    const secondDay=planned(page,subscription).filter({has:page.locator('strong',{hasText:'Late recurring meeting'})}).and(page.locator('[data-date="2026-05-05"]'));
    await secondDay.click();await page.keyboard.press('Escape');await expect(secondDay).toBeFocused();await page.keyboard.press('Enter');await page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true}).click();
    await expect(page.locator('#field-start')).toHaveValue('2026-05-04T23:59:00');await expect(page.locator('#field-end')).toHaveValue('2026-05-05T00:01:00');const saved=await saveActivity(page);expect(saved.activityIds).toHaveLength(2);expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(2);
    await secondDay.click();await expect(page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true})).toBeDisabled();await page.keyboard.press('Escape');
    await page.locator('#calendar-date').fill('2026-05-11');await expect(page.locator('#calendar-zone')).toContainText('2026-05-11');const next=planned(page,subscription).and(page.locator('[data-date="2026-05-12"]'));await expect(next).toBeAttached();await next.click();await expect(page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true})).toBeEnabled();await page.keyboard.press('Escape');
  }finally{await context.close();}
});

test('calendar all-day conversions require actual intervals and future plans keep their rejected drafts',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);
  try{
    const futureDate=new Date(Date.now()+14*86400000).toISOString().slice(0,10),day=futureDate.replaceAll('-','');
    const feed=await provider(request,['UID:all-day\nDTSTART;VALUE=DATE:20260504\nDTEND;VALUE=DATE:20260506\nSUMMARY:Conference','UID:milestone\nDTSTART:20260504T120000Z\nSUMMARY:Milestone',`UID:future\nDTSTART:${day}T090000Z\nDTEND:${day}T100000Z\nSUMMARY:Future appointment`]);
    await calendar(page);const subscription=await subscribe(page,client,feed);const allDay=page.locator('.calendar-all-day-event');await expect(allDay).toHaveCSS('border-top-style','dotted');await expectClientIndicator(page,allDay);await expect(allDay.locator('.icon')).toHaveCount(0);await expect(allDay).toContainText('4 May 2026 – 5 May 2026');await expect(planned(page,subscription)).toContainText('Milestone');await allDay.click();await page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true}).click();
    await expect(page.locator('#editor-notice')).toContainText('Choose the actual start and end');await expect(page.locator('#field-start')).toHaveValue('');await expect(page.locator('#field-end')).toHaveValue('');await page.locator('#save').click();await expect(page.locator('#editor')).toBeVisible();expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(0);
    await page.locator('#field-start').fill('2026-05-04T09:00:00');await page.locator('#field-end').fill('2026-05-04T10:00:00');await saveActivity(page);await expect(allDay).toHaveCSS('border-top-style','solid');await expectClientIndicator(page,allDay);
    await page.locator('#calendar-date').fill(futureDate);await expect(planned(page,subscription)).toContainText('Future appointment');await convert(page,subscription);const draft=await page.locator('#field-start').inputValue();
    const rejected=page.waitForResponse(response=>response.request().method()==='POST'&&new URL(response.url()).pathname.endsWith('/activity'));await page.locator('#save').click();expect((await rejected).status()).toBe(422);await expect(page.locator('#editor-error')).toContainText('cannot start in the future');await expect(page.locator('#field-start')).toHaveValue(draft);await expect(page.locator('#editor')).toBeVisible();await page.locator('#cancel').click();
  }finally{await context.close();}
});

test('calendar event details remain available with read-only access while subscription and conversion controls are disabled',async({browser,request})=>{
  const f=await setup(browser,request);let viewer;
  try{
    await calendar(f.page);const feed=await provider(request),subscription=await subscribe(f.page,f.client,feed);await expect(planned(f.page,subscription)).toHaveCount(1);
    const issued=await(await f.api('POST','/auth/tokens',{name:'Read-only calendar',permissions:['read'],expiresAt:null})).json();
    viewer=await browser.newContext({baseURL:base(),ignoreHTTPSErrors:true,locale:'en-GB'});const page=await viewer.newPage();await page.goto('/web/');await expect(page.locator('#login-form button[type=submit]')).toBeEnabled();await page.locator('#auth-mode').selectOption('token');await page.locator('#token').fill(issued.token);await page.locator('#login-form button[type=submit]').click();await ready(page);
    await page.locator('[data-tab=calendar]').click();await page.locator('#calendar-date').fill('2026-05-04');await expect(planned(page,subscription)).toHaveCount(1);await manage(page);await expect(page.locator('#calendar-subscription-add')).toBeDisabled();
    await expect(page.getByRole('button',{name:'Refresh calendar Team planning',exact:true})).toBeDisabled();await expect(page.getByRole('checkbox',{name:'Show calendar Team planning',exact:true})).toBeDisabled();
    await tracking(page);await planned(page,subscription).click();await expect(page.locator('#calendar-event-details')).toContainText('Read-only access');await expect(page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true})).toBeDisabled();await page.keyboard.press('Escape');await expect(planned(page,subscription)).toBeFocused();
  }finally{if(viewer)await viewer.close();await f.context.close();}
});

test('calendar conversion retries the exact committed command after a lost response without duplicating an activity',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);const pattern='**/api/v1/calendar-subscriptions/*/events/*/activity';
  try{
    await calendar(page);const feed=await provider(request),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(1);await convert(page,subscription);await page.locator('#field-summary').fill('Reviewed precise meeting notes');
    let original,saved;await page.route(pattern,async route=>{original={body:route.request().postDataJSON(),key:route.request().headers()['idempotency-key']};const response=await route.fetch();expect(response.status()).toBe(201);saved=await response.json();await route.abort('connectionfailed');});
    await page.locator('#save').click();await expect(page.locator('#save')).toHaveText('Retry same command');await expect(page.locator('#field-summary')).toBeDisabled();expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(1);
    await page.unroute(pattern);let retried;await page.route(pattern,async route=>{retried={body:route.request().postDataJSON(),key:route.request().headers()['idempotency-key']};await route.continue();});await saveActivity(page);expect(retried).toEqual(original);expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(1);
    expect((await(await api('GET','/activities/'+saved.activityIds[0])).json()).summary).toBe('Reviewed precise meeting notes');await expect(page.locator('[data-calendar-activity-id]')).toHaveCount(0);await planned(page,subscription).click();await expect(page.locator('#calendar-event-details').getByRole('button',{name:'Create activity',exact:true})).toBeDisabled();
  }finally{await context.close();}
});

test('calendar subscription creation retries its original command after a lost response and clears the secret input',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request),pattern='**/api/v1/calendar-subscriptions';
  try{
    await calendar(page);const feed=await provider(request);await manage(page);await page.locator('#calendar-subscription-add').click();const dialog=page.locator('#calendar-subscription-editor');await dialog.getByLabel('Name',{exact:true}).fill('One calendar only');await dialog.locator('select[name=clientId]').selectOption(client.id);await dialog.getByLabel('Calendar feed URL',{exact:true}).fill(feed.url);
    let original;await page.route(pattern,async route=>{if(route.request().method()!=='POST'){await route.continue();return;}original={key:route.request().headers()['idempotency-key'],body:route.request().postDataJSON()};const response=await route.fetch();expect(response.status()).toBe(201);await route.abort('connectionfailed');});
    await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog.getByRole('button',{name:'Retry same command',exact:true})).toBeEnabled();await expect(dialog.getByLabel('Calendar feed URL',{exact:true})).toBeDisabled();await page.unroute(pattern);
    let retried;await page.route(pattern,async route=>{if(route.request().method()==='POST')retried={key:route.request().headers()['idempotency-key'],body:route.request().postDataJSON()};await route.continue();});await dialog.getByRole('button',{name:'Retry same command',exact:true}).click();await expect(dialog).toBeHidden();expect(retried).toEqual(original);
    const subscriptions=(await(await api('GET','/calendar-subscriptions')).json()).items;expect(subscriptions).toHaveLength(1);expect(JSON.stringify(subscriptions)).not.toContain(feed.url);await expect(dialog.locator('input[name=url]')).toHaveCount(0);
  }finally{await context.close();}
});

test('calendar refresh errors explain the cause and delayed event changes preserve an open conversion draft',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);let release=()=>{};
  try{
    await calendar(page);const feed=await provider(request,[meeting],{status:403}),subscription=await subscribe(page,client,feed);await manage(page);await expect(page.locator('#calendar-subscriptions-message')).toContainText('could not refresh');await expect(page.locator('#calendar-subscription-list')).toContainText('denied access');
    await request.put(feed.control,{data:{status:200}});await page.getByRole('button',{name:'Edit calendar Team planning',exact:true}).click();const dialog=page.locator('#calendar-subscription-editor');await expect(dialog.locator('input[name=url]')).toHaveValue('');await dialog.locator('input[name=url]').fill(feed.url+'?repaired=1');await dialog.getByRole('button',{name:'Save',exact:true}).click();await expect(dialog).toBeHidden();await tracking(page);await expect(planned(page,subscription)).toHaveCount(1);
    let requested;const arrived=new Promise(resolve=>{requested=resolve;}),gate=new Promise(resolve=>{release=resolve;});
    await page.route('**/api/v1/calendar-events?*',async route=>{requested();await gate;await route.continue();});await page.locator('[data-tab=calendar]').click();await arrived;
    await convert(page,subscription);await page.locator('#field-summary').fill('Keep this reviewed meeting draft');
    await request.put(feed.control,{data:{body:ics([])}});const current=await api('GET','/calendar-subscriptions/'+subscription.id);await api('PUT','/calendar-subscriptions/'+subscription.id,{name:'Team planning',clientId:client.id,visible:true,url:feed.url+'?cancelled=2'},{'If-Match':current.headers().etag});
    await expect.poll(async()=>Boolean((await(await api('GET','/calendar-subscriptions/'+subscription.id)).json()).lastSuccess)).toBe(true);release();await expect(planned(page,subscription)).toHaveCount(0);await expect(page.locator('#field-summary')).toHaveValue('Keep this reviewed meeting draft');
    await page.locator('#save').click();await expect(page.locator('#editor-error')).toContainText('changed or was cancelled');await expect(page.locator('#field-summary')).toHaveValue('Keep this reviewed meeting draft');expect((await(await api('GET',activitiesPath)).json()).items).toHaveLength(0);await page.locator('#cancel').click();
  }finally{release();await context.close();}
});

test('calendar failures identify the source and offer provider status from settings, Today and Calendar',async({browser,request})=>{
  const {page,context,client}=await setup(browser,request);
  try{
    await calendar(page);const feed=await provider(request,[meeting],{status:503}),subscription=await subscribe(page,client,feed);
    await page.route('**/api/v1/calendar-subscriptions',async route=>{if(route.request().method()!=='GET')return route.continue();const response=await route.fetch(),data=await response.json();for(const item of data.items)if(item.id===subscription.id)item.origin='outlook.office365.com';await route.fulfill({response,json:data});});
    await manage(page);const settings=page.locator('#calendar-subscription-list .calendar-source-failure');await expect(settings).toContainText('Team planning (Microsoft)');await expect(settings.getByRole('link',{name:'Microsoft service status',exact:true})).toHaveAttribute('href','https://status.cloud.microsoft/');
    await tracking(page);await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');const today=page.locator('#today-events .calendar-source-failure');await expect(today).toContainText('Team planning (Microsoft)');await expect(today.getByRole('link')).toHaveAttribute('rel','noopener noreferrer');
    await calendar(page);const warning=page.locator('#calendar-source-warnings');await expect(warning).toContainText('Team planning (Microsoft)');await expect(warning.getByRole('link')).toHaveAttribute('href','https://status.cloud.microsoft/');await expect(warning).not.toContainText(feed.url);
  }finally{await context.close();}
});

test('calendar subscriptions and event dialogs fit narrow screens and remain accessible in Norwegian across every theme',async({browser,request})=>{
  test.setTimeout(90000);const {page,api,context,client}=await setup(browser,request);
  try{
    await calendar(page);const feed=await provider(request,[meeting,'UID:all-day-layout\nDTSTART;VALUE=DATE:20260504\nDTEND;VALUE=DATE:20260506\nSUMMARY:Conference']),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(1);
    const profile=await api('GET','/me');await api('PUT','/me',{zoneId:'Europe/Oslo',locale:'nb-NO'},{'If-Match':profile.headers().etag});await page.reload();await ready(page);await calendar(page);await expect(planned(page,subscription)).toContainText('Planlagt');await page.setViewportSize({width:390,height:844});
    for(const theme of ['timekeeper','timekeeper-dark']){
      await setTheme(page,theme);
      await page.mouse.move(0,0);await expectClientIndicator(page,planned(page,subscription));await expectClientIndicator(page,page.locator('.calendar-all-day-event'));
      const month=await new AxeBuilder({page}).include('#calendar-panel').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();expect(month.violations.map(value=>({id:value.id,nodes:value.nodes.map(node=>node.target)}))).toEqual([]);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
      await planned(page,subscription).click();const event=await new AxeBuilder({page}).withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();expect(event.violations.map(value=>({id:value.id,nodes:value.nodes.map(node=>node.target)}))).toEqual([]);await page.keyboard.press('Escape');
      await manage(page);const guide=page.getByRole('region',{name:'Kalenderabonnementer uten pålogging',exact:true});await expect(guide).toBeVisible();for(const summary of await guide.locator('summary').all())if(await summary.locator('..').getAttribute('open')===null)await summary.click();await expect(guide).toContainText('Hemmelig adresse i iCal-format');await expect(guide).toContainText('Apple Påminnelser');const account=await new AxeBuilder({page}).include('#account-page').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();expect(account.violations).toEqual([]);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);await page.locator(`[data-calendar-action="edit:${subscription.id}"]`).click();await expect(page.locator('#calendar-subscription-editor input[name=url]')).toHaveValue('');const edit=await new AxeBuilder({page}).withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();expect(edit.violations.map(value=>({id:value.id,nodes:value.nodes.map(node=>node.target)}))).toEqual([]);await page.locator('#calendar-subscription-editor button[type=button]').click();await tracking(page);
    }
    await setTheme(page,'timekeeper');await captureScreenshot(page,{path:'test-results/calendar-subscriptions-mobile.png',fullPage:true});await page.locator('.calendar-all-day-event').click();await expect(page.locator('#calendar-event-details')).toContainText('Hele dagen');await captureScreenshot(page,{path:'test-results/calendar-subscriptions-details-mobile.png',fullPage:false});
  }finally{await context.close();}
});

test('calendar responses from a previous account cannot reopen dialogs or sign out the next account',async({browser,request})=>{
  const {page,context,client}=await setup(browser,request);let release=()=>{};
  try{
    await calendar(page);const feed=await provider(request),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(1);await manage(page);const next=await fresh(request);
    let requested;const arrived=new Promise(resolve=>{requested=resolve;}),gate=new Promise(resolve=>{release=resolve;});
    await page.route('**/api/v1/calendar-subscriptions/'+subscription.id,async route=>{requested();await gate;try{await route.fulfill({status:401,contentType:'application/json',body:JSON.stringify({code:'UNAUTHENTICATED'})});}catch{/* The retired API context may already have aborted this request. */}});
    await page.locator(`[data-calendar-action="edit:${subscription.id}"]`).click();await arrived;await page.locator('#account-menu > summary').click();await page.locator('#sign-out').click();await expect(page.locator('#workspace')).toBeHidden();await login(page,next,false);release();await page.unrouteAll({behavior:'wait'});
    await expect(page.locator('#owner')).toHaveText(next.username);await expect(page.locator('#calendar-subscription-editor')).toBeHidden();await expect(page.locator('#calendar-subscription-editor input')).toHaveCount(0);await manage(page);await expect(page.locator('#calendar-subscription-list')).toContainText('Create a client');await tracking(page);await page.locator('[data-tab=calendar]').click();await expect(page.locator('.calendar-planned')).toHaveCount(0);
  }finally{release();await context.close();}
});


test('My Account calendars supports direct links, visibility changes and safe navigation away from pending editors',async({browser,request})=>{
  const {page,context,client}=await setup(browser,request);let release=()=>{};
  try{
    await calendar(page);const feed=await provider(request),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toBeVisible();
    await manage(page);await page.reload();await ready(page);await manage(page);await expect(page.locator('#calendar-subscription-list')).toContainText('Team planning');
    await captureScreenshot(page,{path:'test-results/account-calendars-desktop.png',fullPage:true});
    await expect(page.locator('#account-navigation a[href="#account/calendars"]')).toHaveAttribute('aria-current','page');
    await page.getByRole('checkbox',{name:'Show calendar Team planning',exact:true}).uncheck();await expect(page.getByRole('checkbox',{name:'Show calendar Team planning',exact:true})).not.toBeChecked();
    await tracking(page);await page.locator('[data-tab=calendar]').click();await page.locator('#calendar-date').fill('2026-05-04');await expect(planned(page,subscription)).toHaveCount(0);
    await manage(page);await page.getByRole('checkbox',{name:'Show calendar Team planning',exact:true}).check();await tracking(page);await expect(planned(page,subscription)).toBeVisible();
    await manage(page);let requested;const arrived=new Promise(resolve=>{requested=resolve;}),gate=new Promise(resolve=>{release=resolve;});
    await page.route('**/api/v1/calendar-subscriptions/'+subscription.id,async route=>{requested();await gate;await route.continue();});
    await page.getByRole('button',{name:'Edit calendar Team planning',exact:true}).click();await arrived;await tracking(page);release();await page.unrouteAll({behavior:'wait'});
    await expect(page.locator('#calendar-subscription-editor')).toHaveCount(0);await manage(page);await expect(page.locator('#calendar-subscription-editor')).toBeHidden();
  }finally{release();await context.close();}
});

test('calendar event notes share the guarded editor in Week and Today and round-trip Markdown',async({browser,request})=>{
  const {context,page,client,api}=await setup(browser,request);
  try{
    const feed=await provider(request,[meeting.replace('Meeting room','Meeting room ![logo](https://example.test/logo.png)')+'\nATTENDEE;CN=Ada Lovelace:mailto:ada@example.test']);await calendar(page);const subscription=await subscribe(page,client,feed);
    await planned(page,subscription).click();const details=page.locator('#calendar-event-details');
    const add=details.getByRole('button',{name:'Add event note',exact:true});await expect(add.locator('.bi-journal-plus')).toHaveCount(1);await add.click();
    const editor=page.locator('#week-event-note-editor');await expect(editor).toBeVisible();await expect(editor).toContainText('Planned meeting');
    const formatted=editor.locator('.ProseMirror');
    await expect(formatted).toContainText(/When:.*10:30.*11:30/);
    await expect(formatted).toContainText('Location: Meeting room ![logo](https://example.test/logo.png)');
    await expect(formatted).toContainText('Attendees: Ada Lovelace');
    await expect(formatted.locator('img')).toHaveCount(0);
    await saveMarkdown(editor);
    const events=await(await api('GET','/calendar-events?fromDate=2026-05-04&toDate=2026-05-11')).json(),event=events.items.find(value=>value.subscriptionId===subscription.id);
    expect(event.hasNote).toBe(true);const path='/event-notes/'+subscription.id+'/'+event.key;
    const association='/notes/client?'+new URLSearchParams({sourceType:'EVENT_NOTE',sourceKey:'event-'+subscription.id+'-'+event.key+'.md'});
    expect(await(await api('GET',association)).json()).toMatchObject({clientId:client.id,projectId:null});
    expect((await(await api('GET',path)).json()).body).toContain('**Attendees:** Ada Lovelace');
    await editor.getByRole('button',{name:'Markdown source',exact:true}).click();
    let markdown='# Minutes\n\n- [ ] Follow up\n\n<https://example.org/a?q=1>\n\n---\n';
    await editor.locator('textarea').fill(markdown);await saveMarkdown(editor);await expect(editor).toContainText('Saved');
    expect((await(await api('GET',path)).json()).body).toBe(markdown);
    const download=await api('GET',path+'/markdown');expect(download.headers()['content-disposition']).toMatch(/filename="event-[a-f0-9-]{36}-[a-f0-9]{64}\.md"/);expect((await download.text()).endsWith(markdown)).toBe(true);
    // A synced event stores its banner in the file header, outside the native
    // event-note body's API. Display it without copying YAML into that body.
    await api('GET','/notes');const folder='Event-banner-'+randomUUID();await api('POST','/notes/folders',{path:folder});
    await api('PUT','/notes/files?'+new URLSearchParams({path:folder+'/cover.png'}),await readFile(new URL('./fixtures/banner.png',import.meta.url)),{'Content-Type':'application/octet-stream','If-None-Match':'*'});
    const eventFile='events/event-'+subscription.id+'-'+event.key+'.md',entry=await(await api('GET','/notes/resolve?'+new URLSearchParams({path:eventFile}))).json();
    const content=await api('GET','/notes/entries/'+entry.id+'/content');
    const synced=(await download.text()).replace('\n---\n','\n# Obsidian banner\nbanner: "![[ '+folder+'/cover.png ]]"\nbanner_x: 0.25\nbanner_y: 0.75\n---\n');
    await api('PUT','/notes/entries/'+entry.id+'/content',Buffer.from(synced),{'Content-Type':'application/octet-stream','If-Match':content.headers().etag});
    // Finish external fixture setup before reopening a writable editor. A
    // refresh triggered by those writes can temporarily make the view read-only.
    await editor.getByRole('button',{name:'Close',exact:true}).click();await page.reload();await ready(page);await calendar(page);
    await planned(page,subscription).click();await details.getByRole('button',{name:/^(Open|Add) event note$/}).click();
    await editor.getByRole('button',{name:'Formatted',exact:true}).click();await expect(editor.locator('.markdown-banner')).toBeVisible();await expect(editor.locator('.markdown-banner img')).toHaveCSS('object-position','25% 75%');
    await appendEditorText(editor.locator('.ProseMirror h1'),' Reviewed.');await saveMarkdown(editor);markdown=markdown.replace('# Minutes','# Minutes Reviewed.');
    expect(await(await api('GET',path+'/markdown')).text()).toBe(synced.replace('# Minutes','# Minutes Reviewed.'));expect((await(await api('GET',path)).json()).body).toBe(markdown);
    await expect(editor.getByRole('button',{name:'Download Markdown'})).toHaveCount(0);
    expect((await new AxeBuilder({page}).include('#week-event-note-editor').analyze()).violations).toEqual([]);
    await editor.getByRole('button',{name:'Close',exact:true}).click();await details.getByRole('button',{name:'Close',exact:true}).click();
    await expect(planned(page,subscription).locator('.bi-journal-text')).toHaveCount(1);
    await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');
    const today=page.locator('#today-events [data-today-event="'+event.key+'"]');await expect(today.locator('.bi-journal-text')).toHaveCount(1);await today.click();
    await page.locator('#today-event-details').getByRole('button',{name:'Open event note',exact:true}).click();
    const todayEditor=page.locator('#today-event-note-editor');await expect(todayEditor).toBeVisible();await expect(todayEditor.locator('.markdown-banner')).toBeVisible();await todayEditor.getByRole('button',{name:'Markdown source',exact:true}).click();await expect(todayEditor.locator('.markdown-banner')).toBeHidden();await expect(todayEditor.locator('textarea')).toHaveValue(markdown);
    await captureScreenshot(page,{path:'test-results/calendar-event-note-editor.png',fullPage:false});
    page.once('dialog',dialog=>dialog.accept());await clickNoteAction(page,todayEditor,'Delete note');await expect(todayEditor).toBeHidden();
    expect((await(await api('GET',path)).json()).deleted).toBe(true);
    await page.locator('#today-event-details').getByRole('button',{name:'Close',exact:true}).click();await expect(today.locator('.bi-journal-text')).toHaveCount(0);
  }finally{await context.close();}
});

test('subscribed calendar to-dos show due dates and completion in Week and Today without counting worked time',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);
  try{
    const body='BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Timekeeper//To-do browser test//EN\r\nBEGIN:VEVENT\r\nUID:included-meeting\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20260504T090000Z\r\nDTEND:20260504T100000Z\r\nSUMMARY:Selected meeting\r\nEND:VEVENT\r\n'+[
      'UID:due-task\nDUE;VALUE=DATE:20260504\nSUMMARY:Submit report\nSTATUS:NEEDS-ACTION\nDESCRIPTION:Read-only calendar task',
      'UID:timed-task\nDUE:20260504T120000Z\nSUMMARY:Finished review\nSTATUS:COMPLETED',
      'UID:undated-task\nSUMMARY:Someday task'
    ].map(fields=>'BEGIN:VTODO\r\nDTSTAMP:20260101T000000Z\r\n'+fields.replaceAll('\n','\r\n')+'\r\nEND:VTODO\r\n').join('')+'END:VCALENDAR\r\n';
    const reply=await request.post(fixture()+'/feeds',{data:{body}});expect(reply.status()).toBe(201);const feed=await reply.json();
    await calendar(page);const before=(await(await api('GET',reportPath)).json()).total,subscription=await subscribe(page,client,feed,'Team planning',{includeEvents:false,includeTodos:true});
    await expect(page.locator('.calendar-all-day-event').filter({hasText:'Submit report'})).toBeVisible();
    await expect(page.locator('.calendar-all-day-event').filter({hasText:'Someday task'})).toContainText('No date');
    await expect(planned(page,subscription)).toContainText('To-do · Completed');
    await planned(page,subscription).click();const details=page.locator('#calendar-event-details');await expect(details).toContainText('read-only');await expect(details.getByRole('button',{name:'Create activity',exact:true})).toBeHidden();await details.getByRole('button',{name:'Close',exact:true}).click();
    await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');
    const events=page.locator('#today-events');await expect(events.locator('[data-today-event]')).toHaveCount(3);await expect(events).toContainText('Submit report');await expect(events).toContainText('To-do · Completed');await expect(events).toContainText('14:00');await expect(events).toContainText('No date');
    await events.getByRole('button').filter({hasText:'Submit report'}).click();await expect(page.locator('#today-event-details')).toContainText('Read-only calendar task');await page.locator('#today-event-details').getByRole('button',{name:'Close',exact:true}).click();
    expect((await(await api('GET',reportPath)).json()).total).toBe(before);
    await manage(page);await page.locator(`[data-calendar-action="edit:${subscription.id}"]`).click();
    const edit=page.locator('#calendar-subscription-editor');await expect(edit.getByLabel('Calendar events',{exact:true})).not.toBeChecked();await expect(edit.getByLabel('Tasks supplied by a specialized task feed',{exact:true})).toBeChecked();
    await edit.getByLabel('Tasks supplied by a specialized task feed',{exact:true}).uncheck();await edit.getByRole('button',{name:'Save',exact:true}).click();await expect(edit.getByRole('alert')).toContainText('Select calendar events');
    await edit.getByLabel('Calendar events',{exact:true}).check();await edit.getByRole('button',{name:'Save',exact:true}).click();await expect(edit).toBeHidden();await tracking(page);
    await expect(events.locator('[data-today-event]')).toHaveCount(1);await expect(events).toContainText('Selected meeting');
    await manage(page);await page.locator(`[data-calendar-action="edit:${subscription.id}"]`).click();await edit.getByText('Advanced feed options',{exact:true}).click();await edit.getByLabel('Tasks supplied by a specialized task feed',{exact:true}).check();await edit.getByRole('button',{name:'Save',exact:true}).click();await expect(edit).toBeHidden();await tracking(page);await expect(events.locator('[data-today-event]')).toHaveCount(4);
  }finally{await context.close();}
});

test('Today weekly events display clock ranges with exact accessible times',async({browser,request})=>{
  const {context,page,client}=await setup(browser,request);
  try{
    const feed=await provider(request,[
      'UID:weekly-regular\nDTSTART:20260504T110000Z\nDTEND:20260504T120000Z\nSUMMARY:Review',
      'UID:weekly-point\nDTSTART:20260504T130500Z\nSUMMARY:Reminder',
      'UID:weekly-full\nDTSTART:20260505T080000Z\nDTEND:20260505T200000Z\nSUMMARY:Conference',
      'UID:weekly-wrap\nDTSTART:20260504T215000Z\nDTEND:20260504T222500Z\nSUMMARY:Overnight',
      'UID:weekly-all-day\nDTSTART;VALUE=DATE:20260504\nSUMMARY:Holiday'
    ]);
    await page.setViewportSize({width:1440,height:900});
    await subscribe(page,client,feed);
    await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');
    const events=page.locator('#today-events'),event=title=>events.getByRole('button',{name:new RegExp(title)}).first();
    await expect(event('Review').locator('.calendar-summary-time')).toHaveText('13:00–14:00');
    await page.locator('#today-month-grid [data-week="2026-W19"]').click();
    await expect(event('Review').locator('.calendar-summary-time')).toHaveCount(0);
    await expect(event('Review')).toHaveAccessibleName(/Review 13:00–14:00/);
    await expect(event('Review').locator('svg path')).toHaveCount(1);
    await expect(event('Overnight')).toHaveAccessibleName(/Overnight 23:50–00:25/);
    await expect(event('Overnight').locator('svg path')).toHaveCount(1);
    await expect(event('Reminder')).toHaveAccessibleName(/Reminder 15:05 Meeting client/);
    await expect(event('Reminder').locator('svg circle')).toHaveCount(2);
    await expect(event('Conference').locator('svg circle')).toHaveAttribute('fill','currentColor');
    await expect(event('Holiday').locator('.bi-calendar3')).toBeVisible();
    await expect(event('Holiday')).toHaveAccessibleName(/Holiday All day/);
    for(const width of [1440,320]){
      await page.setViewportSize({width,height:900});
      await expect(event('Review')).toBeVisible();
      await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
      await events.screenshot({path:`test-results/today-week-event-times-${width}.png`});
    }
    await expect(await tooltipFor(event('Review'))).toContainText('13:00–14:00');
  }finally{await context.close();}
});

test('Today keeps unchanged calendar cards and typing responsive during background synchronization',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request,{fastCalendarPolls:true});
  let release;
  try{
    const date='2026-05-04',reply=await api('GET','/calendar-events?fromDate='+date+'&toDate=2026-05-05'),snapshot=await reply.json();
    const event={key:'stable-meeting',subscriptionId:randomUUID(),eventVersion:1,title:'Stable meeting',description:'Original details',allDay:false,start:date+'T08:00:00Z',end:date+'T09:00:00Z',firstDate:date,endDate:'2026-05-05',clientId:client.id,clientName:client.name,calendarName:'Team planning',activityIds:[]};
    snapshot.items=[event];let reads=0,gate,held=false;
    await page.route('**/api/v1/calendar-events?*',async route=>{
      if(gate){held=true;await gate;}
      await route.fulfill({json:snapshot,headers:{'X-Timekeeper-Owner':reply.headers()['x-timekeeper-owner']}});++reads;
    });
    await chooseTodayDate(page,date);
    const events=page.locator('#today-events'),card=events.locator('[data-today-event]');await expect(card).toHaveText(/Stable meeting/);
    await card.focus();
    await events.evaluate(root=>{window.calendarCard=root.querySelector('button');window.calendarMutations=0;new MutationObserver(records=>window.calendarMutations+=records.length).observe(root,{subtree:true,childList:true,characterData:true});});
    let before=reads;await expect.poll(()=>reads).toBeGreaterThan(before);
    expect(await events.evaluate(root=>root.querySelector('button')===window.calendarCard)).toBe(true);await expect(card).toBeFocused();
    expect(await page.evaluate(()=>window.calendarMutations)).toBe(0);

    // A snapshot and its calendar read must leave the existing cards and editor usable.
    await page.locator('#today-note-editor').getByRole('button',{name:'Markdown source',exact:true}).click();
    const draft=page.locator('#today-journal-body');await draft.fill('Typing before sync');
    gate=new Promise(resolve=>release=resolve);before=reads;await expect.poll(()=>held).toBe(true);
    await page.locator('#refresh').click();await expect(page.locator('#refresh')).toBeEnabled();
    await expect(card).toBeVisible();await draft.focus();await page.keyboard.press('End');await page.keyboard.type(' and during sync');
    await expect(draft).toHaveValue('Typing before sync and during sync');await expect(draft).toBeFocused();
    expect(await events.evaluate(root=>root.querySelector('button')===window.calendarCard)).toBe(true);
    gate=null;release();release=null;await expect.poll(()=>reads).toBeGreaterThan(before);
    await expect(draft).toBeFocused();expect(await page.evaluate(()=>window.calendarMutations)).toBe(0);

    event.title='Changed meeting';event.description='Updated details';event.hasNote=true;snapshot.errors[event.subscriptionId]='CALENDAR_INVALID_FEED';
    before=reads;await expect.poll(()=>reads).toBeGreaterThan(before);
    await expect(card).toContainText('Changed meeting');await expect(card.locator('.bi-journal-text')).toHaveCount(1);await expect(events.locator('.alert-warning')).toBeVisible();
    await expect(draft).toBeFocused();await expect(draft).toHaveValue('Typing before sync and during sync');
    await card.click();await expect(page.locator('#today-event-details')).toContainText('Updated details');await page.locator('#today-event-details').getByRole('button',{name:'Close',exact:true}).click();
    await page.locator('#today-note-editor').getByRole('button',{name:'Formatted',exact:true}).click();
    const formatted=page.locator('#today-journal-formatted .ProseMirror');await expect(formatted).toBeVisible();
    await saveMarkdown(page.locator('#today-note-editor'));await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
    await expect(page.locator('#status')).toHaveText('Up to date');await expect(formatted).toHaveAttribute('contenteditable','true');
    await expect.poll(()=>formatted.locator('p').evaluate(node=>node.isContentEditable&&!node.closest('[inert]'))).toBe(true);
    let snapshotHeld=false;const snapshotGate=new Promise(resolve=>release=resolve);
    await page.route('**/api/v1/projects?*',async route=>{snapshotHeld=true;await snapshotGate;await route.continue();});
    // Dispatch refresh without an action wait for its deliberately held response.
    await page.locator('#refresh').dispatchEvent('click');await expect.poll(()=>snapshotHeld).toBe(true);await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','true');
    await appendEditorText(formatted.locator('p'),' and formatted typing');await expect(formatted).toBeFocused();
    release();release=null;await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');await expect(formatted).toBeFocused();await expect(formatted).toContainText('and formatted typing');
    snapshot.items=[];snapshot.errors={};before=reads;await expect.poll(()=>reads).toBeGreaterThan(before);
    await expect(card).toHaveCount(0);await expect(events).toContainText('No calendar events');await expect(events.locator('.alert-warning')).toHaveCount(0);
    await expect(formatted).toBeFocused();await expect(formatted).toContainText('and formatted typing');
  }finally{release?.();await context.close();}
});

test('Week retains unchanged timed and all-day calendar cards across feed polls',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request,{fastCalendarPolls:true});
  try{
    const reply=await api('GET','/calendar-events?fromDate=2026-05-04&toDate=2026-05-11'),snapshot=await reply.json();
    const event={key:'stable-week-meeting',subscriptionId:randomUUID(),eventVersion:1,title:'Stable week meeting',allDay:false,start:'2026-05-04T08:00:00Z',end:'2026-05-04T09:00:00Z',firstDate:'2026-05-04',endDate:'2026-05-05',clientId:client.id,clientName:client.name,calendarName:'Team planning',color:client.color,activityIds:[]};
    snapshot.items=[event,{...event,key:'stable-all-day',title:'Stable all-day plan',allDay:true}];let reads=0;
    await page.route('**/api/v1/calendar-events?*',async route=>{await route.fulfill({json:snapshot,headers:{'X-Timekeeper-Owner':reply.headers()['x-timekeeper-owner']}});++reads;});
    await calendar(page);const timed=page.locator('.calendar-planned[data-calendar-event-key="stable-week-meeting"]'),allDay=page.locator('.calendar-all-day-event');await expect(timed).toBeVisible();await expect(allDay).toContainText('Stable all-day plan');
    await allDay.focus();
    await page.evaluate(()=>{window.weekTimed=document.querySelector('.calendar-planned');window.weekAllDay=document.querySelector('.calendar-all-day-event');});
    let before=reads;await expect.poll(()=>reads).toBeGreaterThan(before);
    expect(await page.evaluate(()=>document.querySelector('.calendar-planned')===window.weekTimed&&document.querySelector('.calendar-all-day-event')===window.weekAllDay)).toBe(true);await expect(allDay).toBeFocused();
    event.title='Updated week meeting';snapshot.items[1].title='Updated all-day plan';before=reads;await expect.poll(()=>reads).toBeGreaterThan(before);
    await expect(timed).toContainText('Updated week meeting');await expect(allDay).toContainText('Updated all-day plan');await expect(allDay).toBeFocused();
  }finally{await context.close();}
});

test('Today periodically reloads calendar items and shows subscription errors without losing an editor draft',async({browser,request})=>{
  const {page,api,context,client}=await setup(browser,request);
  try{
    await calendar(page);const feed=await provider(request),subscription=await subscribe(page,client,feed);await expect(planned(page,subscription)).toHaveCount(1);
    await page.locator('[data-tab=today]').click();await chooseTodayDate(page,'2026-05-04');
    await expect(page.locator('#today-events')).toContainText('Planned meeting');
    // Simulate a newly refreshed server snapshot without emitting a domain change.
    const snapshotReply=await api('GET','/calendar-events?fromDate=2026-05-04&toDate=2026-05-05'),snapshot=await snapshotReply.json();
    snapshot.items[0].title='Newly fetched meeting';snapshot.errors[subscription.id]='CALENDAR_INVALID_FEED';
    await page.route('**/api/v1/calendar-events?*',route=>route.fulfill({json:snapshot,headers:{'X-Timekeeper-Owner':snapshotReply.headers()['x-timekeeper-owner']}}));
    const source=page.locator('#today-note-editor').getByRole('button',{name:'Markdown source',exact:true});await source.click();
    const draft=page.locator('#today-journal-body');await draft.fill('Keep this unsaved note');
    await expect(page.locator('#today-events')).toContainText('Newly fetched meeting',{timeout:35000});await expect(page.locator('#today-events .alert-warning')).toBeVisible();await expect(draft).toHaveValue('Keep this unsaved note');
  }finally{await context.close();}
});
