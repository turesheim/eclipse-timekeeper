import { logicalAssetPath } from './asset-path.js';
import {captureScreenshot} from './screenshots.js';
import {browserRequest} from './browser-request.js';
import {test,expect} from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import {returnToWorkspace} from './navigation.js';
import {localDateTime} from '../src/model.js';
import {randomUUID} from 'node:crypto';

test('iOS home-screen metadata serves the bundled Dagsverk icon without sign-in',async({page})=>{
  await page.goto('/web/');
  const icon=page.locator('link[rel="apple-touch-icon"]');await expect(icon).toHaveCount(1);await expect(icon).toHaveAttribute('sizes','256x256');
  await expect(page.locator('meta[name="apple-mobile-web-app-title"]')).toHaveAttribute('content','Dagsverk');
  const url=await icon.evaluate(node=>node.href);expect(logicalAssetPath(new URL(url).pathname)).toBe('/web/apple-touch-icon.png');
  const response=await browserRequest(page).get(url);expect(response.status()).toBe(200);expect(response.headers()['content-type']).toContain('image/png');
  const bytes=await response.body();expect(bytes.subarray(0,8).toString('hex')).toBe('89504e470d0a1a0a');
  expect([bytes.readUInt32BE(16),bytes.readUInt32BE(20)]).toEqual([256,256]);
});

test('saved account zone applies to new editors while hidden reports refresh',async({page,request})=>{
  async function api(method,path,data,extra={}) {
    const response=await request.fetch('/api/v1'+path,{method,data,headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`,...extra}});
    expect(response.ok()).toBe(true);return response;
  }
  const original=await api('GET','/me'),zone=(await original.json()).zoneId;let client,session,release;
  try {
    await api('PUT','/me',{zoneId:'America/New_York'},{'If-Match':original.headers().etag});
    client=await (await api('POST','/clients',{name:'Zone refresh '+randomUUID(),color:'#176653'})).json();
    const now=Date.now();session=await (await api('POST','/work-sessions',{clientId:client.id,summary:'Confirmed time zone',start:new Date(now-7200000).toISOString(),end:new Date(now-3600000).toISOString()})).json();
    await page.goto('/web/');await page.locator('#auth-mode').selectOption('token');await page.locator('#token').fill(process.env.TIMEKEEPER_WEB_TOKEN);
    await page.getByRole('button',{name:'Sign in',exact:true}).click();await expect(page.locator('#status')).toHaveText('Up to date');
    await page.locator('[data-tab=calendar]').click();await page.getByRole('link',{name:'My Account',exact:true}).click();
    await expect(page.getByLabel('Time zone',{exact:true})).toHaveValue('America/New_York');
    let written=false,waiting=false;const blocked=new Promise(resolve=>{release=resolve;});
    await page.route('**/api/v1/me',async route=>{
      if(route.request().method()==='PUT') written=true;
      else if(written) {waiting=true;await blocked;}
      await route.continue();
    });
    await page.getByLabel('Time zone',{exact:true}).fill('Europe/Oslo');await page.getByRole('button',{name:'Save time zone',exact:true}).click();
    await expect(page.locator('#account-content')).toContainText('Time zone saved.');await expect.poll(()=>waiting).toBe(true);
    await returnToWorkspace(page);
    await page.locator('#session-edit').click();
    await expect(page.getByLabel('Start (local time)',{exact:true})).toHaveValue(localDateTime(session.start,'Europe/Oslo').slice(0,19).replace(/:00$/, ''));
    await page.locator('#cancel').click();
  } finally {
    release?.();await page.unrouteAll({behavior:'wait'});
    if(session) {const current=await api('GET','/work-sessions/'+session.id);await api('DELETE','/work-sessions/'+session.id,undefined,{'If-Match':current.headers().etag});}
    if(client) {const current=await api('GET','/clients/'+client.id);await api('DELETE','/clients/'+client.id,undefined,{'If-Match':current.headers().etag});}
    const current=await api('GET','/me');await api('PUT','/me',{zoneId:zone},{'If-Match':current.headers().etag});
  }
});

for(const administrator of [true,false])test(`account controls are directly reachable at 320 px for ${administrator?'administrators':'standard accounts'}`,async({page,request})=>{
  const username=administrator?'browser-admin':'compact-toolbar-'+randomUUID().slice(0,8);
  const password=administrator?process.env.TIMEKEEPER_WEB_PASSWORD:'Private toolbar fixture passphrase';
  if(!administrator){
    const create=await request.post('/api/v1/admin/users',{headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`},data:{username,password,displayName:'Sigrid Marie Åsen',email:username+'@example.invalid',administrator:false}});
    expect(create.status()).toBe(201);
  }
  await page.setViewportSize({width:320,height:844});await page.goto('/web/');
  const account=page.getByRole('link',{name:'My Account',exact:true}),focus=page.getByRole('button',{name:/^Focus(?:,|$)/}),
    admin=page.getByRole('link',{name:'Administration',exact:true}),signOut=page.getByRole('button',{name:'Sign out',exact:true}),about=page.getByRole('button',{name:'About',exact:true});
  await expect(account).toBeHidden();
  await page.locator('#auth-mode').selectOption('login');await page.locator('#username').fill(username);await page.locator('#password').fill(password);
  await page.getByRole('button',{name:'Sign in',exact:true}).click();await expect(page.locator('#status')).toHaveText('Up to date');
  await expect(page.getByRole('button',{name:'Account menu',exact:true})).toHaveCount(0);
  await expect(account.locator('#owner')).toHaveAttribute('data-initials',administrator?'B':'SÅ');
  for(const action of [account,focus,about,signOut,...(administrator?[admin]:[])]){
    await expect(action).toBeInViewport();
    const box=await action.boundingBox();expect(box.x).toBeGreaterThanOrEqual(0);expect(box.x+box.width).toBeLessThanOrEqual(320);
    expect(await action.evaluate(node=>!!node.closest('.app-header'))).toBe(true);
  }
  if(!administrator)await expect(admin).toBeHidden();
  await expect(page.locator('#workspace-navigation').getByRole('button',{name:/^Focus(?:,|$)/})).toHaveCount(0);
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await focus.focus();await focus.press('Enter');await expect(focus).toHaveAttribute('aria-expanded','true');
  const selector=page.getByRole('combobox',{name:'Focus area',exact:true});
  await expect(selector).toBeVisible();await expect(selector).toContainText('No focus');
  await selector.press('Escape');await expect(selector).toBeHidden();await expect(focus).toBeFocused();
  await about.click();await expect(page.getByRole('dialog',{name:'About Dagsverk',exact:true})).toBeVisible();
  await page.keyboard.press('Escape');await expect(about).toBeFocused();
  const audit=await new AxeBuilder({page}).include('.app-header').withTags(['wcag2a','wcag2aa','wcag21a','wcag21aa']).analyze();expect(audit.violations).toEqual([]);
  await captureScreenshot(page,{path:`test-results/account-toolbar-mobile-${administrator?'admin':'standard'}.png`});
  await account.click();await expect(page.getByRole('heading',{name:'Time zone',exact:true})).toBeVisible();
  await page.getByLabel('Time zone',{exact:true}).fill('America/New_York');
  page.once('dialog',dialog=>dialog.dismiss());await signOut.click();
  await expect(page.getByLabel('Time zone',{exact:true})).toHaveValue('America/New_York');
  page.once('dialog',dialog=>dialog.accept());await signOut.click();await expect(page.locator('#login')).toBeVisible();
  await expect(account).toBeHidden();
});
