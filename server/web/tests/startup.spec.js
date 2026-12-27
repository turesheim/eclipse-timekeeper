import {returnToWorkspace} from './navigation.js';
import {test,expect} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import {browserRequest} from './browser-request.js';
import {captureScreenshot} from './screenshots.js';

for(const client of ['web','mobile'])test(`${client} keeps token sign-in available if the session cookie is lost`,async({page})=>{
  const mobile=client==='mobile';
  await page.setViewportSize(mobile?{width:390,height:844}:{width:1280,height:800});
  const path=mobile?'/mobile?day=2026-05-04#today':'/web/?day=2026-05-04#account/profile';
  await page.goto(path);
  const form=page.locator('#login-form'),method=form.locator('#auth-mode'),token=form.locator('#token');
  const submit=form.locator('button[type="submit"]');
  await method.selectOption('token');
  await expect(submit).toBeEnabled();
  let exchanges=0;
  page.on('request',request=>{if(new URL(request.url()).pathname==='/api/v1/auth/token-login')exchanges++;});
  // Discard only the issued session. Keep the real exchange, browser binding and subsequent HTTP 401.
  await page.route('**/api/v1/auth/token-login',async route=>{
    const response=await route.fetch();
    expect(response.status()).toBe(200);
    await page.context().clearCookies({name:'__Host-timekeeper-session'});
    const headers=response.headers();
    delete headers['set-cookie'];
    await route.fulfill({response,headers});
  },{times:1});
  await token.fill(process.env.TIMEKEEPER_WEB_TOKEN);
  const lost=page.waitForResponse(response=>new URL(response.url()).pathname==='/api/v1/auth/session'&&response.status()===401);
  await token.press('Enter');
  await lost;
  await expect(submit).toBeEnabled();
  await captureScreenshot(page,{path:`test-results/${client}-lost-session.png`});
  await expect(page.locator('#sign-in-refresh')).toBeHidden();
  await expect(method).toHaveValue('token');
  await expect(token).toBeEmpty();
  await expect(page.locator('#login-error')).toContainText('secure session cookie');
  if(new URL(page.url()).protocol==='http:') await expect(page.locator('#login-error')).toContainText('HTTPS');
  await expect(page).toHaveURL(new URL(path,page.url()).href);
  expect(exchanges).toBe(1);
  expect(await page.evaluate(secret=>[location.href,JSON.stringify(localStorage),JSON.stringify(sessionStorage)]
    .some(text=>text.includes(secret)),process.env.TIMEKEEPER_WEB_TOKEN)).toBe(false);
  await token.fill(process.env.TIMEKEEPER_WEB_TOKEN);
  await token.press('Enter');
  await expect(page.locator(mobile?'#mobile-workspace':'#account-page')).toBeVisible();
  await expect(page).toHaveURL(new URL(path,page.url()).href);
  await expect(page.locator('#sign-in-refresh')).toBeHidden();
  await expect(page.locator('#login-error')).toBeEmpty();
  expect(exchanges).toBe(2);
});

for(const method of ['login','token-login'])test(`a new ${method} session reloads the interface and waits for workspace data`,async({page,request})=>{
  const username='refresh-'+randomUUID().slice(0,8),password='Disposable browser refresh passphrase';
  if(method==='login'){
    const created=await request.post('/api/v1/admin/users',{
      data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false},
      headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`}
    });
    expect(created.status()).toBe(201);
  }
  const accountRoute=method==='token-login'?'#account/profile':'';
  await page.goto('/web/?day=2026-11-12'+accountRoute);
  await page.evaluate(()=>{localStorage.setItem('refresh-test-preference','saved');sessionStorage.setItem('refresh-test-tab','saved');});
  const form=page.locator('#login-form');
  await form.locator('#auth-mode').selectOption(method==='login'?'login':'token');
  if(method==='login'){
    await form.locator('#username').fill(username);await form.locator('#password').fill(password);
  }else await form.locator('#token').fill(process.env.TIMEKEEPER_WEB_TOKEN);
  let release,intercept;
  const held=new Promise(resolve=>{release=resolve;}),loading=new Promise(resolve=>{intercept=resolve;});
  await page.route('**/api/v1/reports/activities?*',async route=>{intercept();await held;await route.continue();});
  const documents=[];
  page.on('request',req=>{if(req.isNavigationRequest()&&req.frame()===page.mainFrame())documents.push(req.url());});
  try{
    await form.getByRole('button',{name:'Sign in',exact:true}).click();
    await loading;
    const dialog=page.getByRole('dialog',{name:'Refreshing Dagsverk'});
    await expect(dialog).toBeVisible();
    await expect(dialog).toContainText('loading your data. Please wait…');
    await page.keyboard.press('Escape');await expect(dialog).toBeVisible();
    await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','true');
  }finally{release();}
  await expect(page.locator('#status')).toHaveText('Up to date');
  await expect(page.locator('#sign-in-refresh')).toBeHidden();
  await expect(page).toHaveURL(new URL('/web/?day=2026-11-12'+accountRoute, page.url()).href);
  if(accountRoute){
    await expect(page.locator('#account-content')).toHaveAttribute('aria-busy','false');
    await expect(page.getByRole('heading',{name:'My Account',exact:true})).toBeFocused();
  }
  await expect(page.locator('#today-title')).toHaveAttribute('data-date','2026-11-12');
  expect(documents).toHaveLength(1);
  expect(await page.evaluate(()=>[localStorage.getItem('refresh-test-preference'),sessionStorage.getItem('refresh-test-tab')])).toEqual(['saved','saved']);
});

test('cached modules restore a browser session after reload and opening another tab',async({page,request})=>{
  const username='startup-'+randomUUID().slice(0,8),password='Disposable browser startup passphrase';
  const created=await request.post('/api/v1/admin/users',{data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false},headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`}});
  expect(created.status()).toBe(201);
  const diagnostics=[];
  await page.context().addInitScript(()=>{
    // Keep errors on their document. Reload normally aborts the outgoing
    // document's long poll and status requests, especially in WebKit.
    window.timekeeperStartupErrors=[];
    window.addEventListener('error',event=>{if(event.message) window.timekeeperStartupErrors.push(event.message);});
    window.addEventListener('unhandledrejection',event=>window.timekeeperStartupErrors.push(String(event.reason)));
  });
  function observe(subject) {
    subject.on('pageerror',error=>diagnostics.push({error:error.message}));
    subject.on('requestfailed',request=>diagnostics.push({path:new URL(request.url()).pathname,type:request.resourceType(),error:request.failure()?.errorText}));
    subject.on('response',response=>{
      if(response.request().resourceType()==='script') diagnostics.push({path:new URL(response.url()).pathname,status:response.status(),type:response.headers()['content-type']});
    });
  }
  observe(page);
  await browserRequest(page).get('/api/v1/auth/status');
  expect((await browserRequest(page).post('/api/v1/auth/login',{data:{username,password,remember:true}})).status()).toBe(200);
  for(let iteration=0;iteration<12;iteration++) {
    if(iteration===0) await page.goto('/web/');else await page.reload();
    await expect(page.locator('#status'),JSON.stringify({iteration,diagnostics})).toHaveText('Up to date');
    await expect(page.locator('#owner')).toHaveAttribute('data-initials','S');
    expect(await page.evaluate(()=>window.timekeeperStartupErrors),JSON.stringify(diagnostics)).toEqual([]);
    expect(diagnostics.filter(event=>event.error && event.type==='script'),JSON.stringify(diagnostics)).toEqual([]);
  }
  const second=await page.context().newPage();observe(second);
  try {
    await second.goto('/web/');await expect(second.locator('#status'),JSON.stringify(diagnostics)).toHaveText('Up to date');
    await expect(second.locator('#owner')).toHaveAttribute('data-initials','S');
  } finally {await second.close();}
});

test('restoring and navigating a valid session never paints the sign-in screen',async({page,request})=>{
  const username='navigation-'+randomUUID().slice(0,8),password='Independent navigation browser password';
  expect((await request.post('/api/v1/admin/users',{data:{username,password,displayName:username,email:username+'@example.invalid',administrator:false},headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`}})).status()).toBe(201);
  const api=browserRequest(page);await api.get('/api/v1/auth/status');expect((await api.post('/api/v1/auth/login',{data:{username,password,remember:true}})).status()).toBe(200);
  await page.context().addInitScript(()=>{
    window.loginPaints=0;
    function frame(){const login=document.getElementById('login');if(login&&!login.hidden&&login.getClientRects().length)window.loginPaints++;requestAnimationFrame(frame);}
    requestAnimationFrame(frame);
  });
  let release,intercepted;const held=new Promise(resolve=>{release=resolve;}),blocked=new Promise(resolve=>{intercepted=resolve;});
  await page.route('**/api/v1/auth/session',async route=>{intercepted();await held;await route.continue();});
  try {
    await page.goto('/web/',{waitUntil:'commit'});await blocked;await expect(page.locator('#startup')).toBeVisible();await expect(page.locator('#login')).toBeHidden();
    release();await expect(page.locator('#status')).toHaveText('Up to date');await page.unroute('**/api/v1/auth/session');
    for(let iteration=0;iteration<3;iteration++) {
      await page.locator('#account').click();await expect(page.locator('#account-content')).toHaveAttribute('aria-busy','false');await expect(page.locator('#account-page')).toBeVisible();
      await returnToWorkspace(page);await expect(page.locator('#workspace')).toBeVisible();
      expect(await page.evaluate(()=>window.loginPaints)).toBe(0);
    }
    await page.reload();await expect(page.locator('#status')).toHaveText('Up to date');expect(await page.evaluate(()=>window.loginPaints)).toBe(0);
    await page.route('**/navigation-destination',route=>route.fulfill({contentType:'text/html',body:'<!doctype html><title>Navigation destination</title><p>Destination</p>'}));
    await page.goto('/navigation-destination');await page.goBack();await expect(page.locator('#status')).toHaveText('Up to date');expect(await page.evaluate(()=>window.loginPaints)).toBe(0);
    await page.locator('#sign-out').click();await expect(page.locator('#login')).toBeVisible();await expect(page.locator('#startup')).toBeHidden();await expect(page.locator('#workspace')).toBeHidden();
  } finally {release();}
});

test('an expired session reveals the usable sign-in form after the check finishes',async({page})=>{
  let release,intercepted;const held=new Promise(resolve=>{release=resolve;}),blocked=new Promise(resolve=>{intercepted=resolve;});
  await page.route('**/api/v1/auth/session',async route=>{intercepted();await held;await route.fulfill({status:401,contentType:'application/json',body:JSON.stringify({code:'unauthorized'})});});
  try {
    await page.goto('/web/',{waitUntil:'commit'});await blocked;await expect(page.locator('#login')).toBeHidden();await expect(page.locator('#startup')).toBeVisible();
    release();await expect(page.locator('#login')).toBeVisible();await expect(page.locator('#login-form button[type=submit]')).toBeEnabled();await expect(page.locator('#startup')).toBeHidden();
  } finally {release();}
});

async function startupAccount(page,request,preferences={},displayName){
  const username='startup-'+randomUUID().slice(0,8),password='Independent startup preference passphrase';
  expect((await request.post('/api/v1/admin/users',{data:{username,password,displayName:displayName??username,email:username+'@example.invalid',administrator:false},headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`}})).status()).toBe(201);
  const api=browserRequest(page);await api.get('/api/v1/auth/status');
  const login=await api.post('/api/v1/auth/login',{data:{username,password,remember:true}});expect(login.status()).toBe(200);
  const identity=await login.json(),prior=await api.get('/api/v1/me');
  expect((await api.put('/api/v1/me',{data:{zoneId:'Europe/Oslo',locale:'en-US',typographyCss:':root { --font-base: 18px; }',...preferences},headers:{'X-CSRF-Token':identity.csrf,'If-Match':prior.headers().etag}})).status()).toBe(200);
  return {api,identity,username,password};
}

test('warm Desktop startup uses one verified session and two profile reads',async({page,request})=>{
  await startupAccount(page,request);
  await page.goto('/web/#tasks');await expect(page.locator('#workspace')).toBeVisible();await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  const paths=[];page.on('request',request=>{if(request.method()==='GET')paths.push(new URL(request.url()).pathname);});
  await page.reload();await expect(page.locator('#workspace')).toBeVisible();await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  expect(paths.filter(path=>path==='/api/v1/auth/session')).toHaveLength(1);
  expect(paths.filter(path=>path==='/api/v1/me')).toHaveLength(2);
  await expect(page.locator('html')).toHaveAttribute('lang','en-US');await expect(page.locator('html')).toHaveCSS('font-size','18px');
  await expect(page.locator('#zone-caption')).toContainText('Europe/Oslo');
});

test('a profile update between bootstrap and snapshot is applied before the workspace is usable',async({page,request})=>{
  const {api,identity}=await startupAccount(page,request,{locale:'en-GB'});
  let changed=false;
  await page.route('**/api/v1/me',async route=>{
    if(changed)return route.continue();
    changed=true;const prior=await route.fetch();expect(prior.status()).toBe(200);
    expect((await api.put('/api/v1/me',{data:{zoneId:'America/New_York',locale:'en-US',typographyCss:':root { --font-base: 20px; }'},headers:{'X-CSRF-Token':identity.csrf,'If-Match':prior.headers().etag}})).status()).toBe(200);
    await route.fulfill({response:prior});
  });
  await page.goto('/web/?day=2026-11-12');
  await expect(page.locator('html')).toHaveAttribute('lang','en-US');await expect(page.locator('html')).toHaveCSS('font-size','20px');
  await expect(page.locator('#workspace')).toBeVisible();await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
  await expect(page.locator('#zone-caption')).toContainText('America/New_York');await expect(page.locator('#today-title')).toHaveAttribute('data-date','2026-11-12');
});

test('a peer replacing the browser session during bootstrap cannot reveal the old account',async({page,request})=>{
  const other=await startupAccount(page,request,{typographyCss:null},'Peer Account');const original=await startupAccount(page,request,{},'Original Account');
  let switched=false;
  await page.route('**/api/v1/me',async route=>{
    if(switched)return route.continue();
    switched=true;const prior=await route.fetch();expect(prior.status()).toBe(200);
    const response=await original.api.post('/api/v1/auth/login',{data:{username:other.username,password:other.password,remember:true}});expect(response.status()).toBe(200);
    await route.fulfill({response:prior});
  });
  await page.goto('/web/');await expect(page.locator('#login')).toBeVisible();await expect(page.locator('#workspace')).toBeHidden();
  await expect(page.locator('html')).toHaveCSS('font-size','14px');
  await page.reload();await expect(page.locator('#workspace')).toBeVisible();await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
  await expect(page.locator('html')).toHaveCSS('font-size','14px');
  await expect(page.locator('#owner')).toHaveAttribute('data-initials','PA');
  expect((await(await other.api.get('/api/v1/auth/session')).json()).ownerId).toBe(other.identity.ownerId);
});
