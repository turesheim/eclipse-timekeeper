import {test,expect} from '@playwright/test';
import {captureScreenshot} from './screenshots.js';
import {chooseTodayDate} from './today-calendar.js';
test('Compare title bars at 768 and 1920',async({page})=>{
  if(process.env.STATE==='distribution')await page.route('**/web/notes.css*',route=>route.fulfill({path:'src/notes.css',contentType:'text/css'}));
  await page.setViewportSize({width:1920,height:900});
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('token');await page.locator('#token').fill(process.env.TIMEKEEPER_WEB_TOKEN);await page.locator('#login-form button[type=submit]').click();
  await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
  await expect(page.locator('#workspace')).toHaveAttribute('aria-busy','false');
  await chooseTodayDate(page,'2026-10-26');
  await expect(page.locator('#today-note-editor .ProseMirror')).toBeVisible();
  for (const width of [1920,768]){
    await page.setViewportSize({width,height:900});
    await page.evaluate(async width=>{document.documentElement.style.setProperty('--font-base',width===768?'18px':'14px');await document.fonts.ready;await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));},width);
    await captureScreenshot(page,{path:process.env.STATE+'-'+width+'.png',animations:'disabled',caret:'hide',clip:{x:0,y:0,width,height:width===768?400:340}});
  }
});