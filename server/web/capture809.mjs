import {chromium,expect} from '@playwright/test';
import {captureScreenshot} from './tests/screenshots.js';
import {resolve} from 'node:path';
const browser=await chromium.launch();
for(const version of ['before','after']){
 const page=await browser.newPage({viewport:{width:960,height:520},locale:'en-GB',colorScheme:'light'});
 page.on('pageerror',e=>console.log(e.message));
 const root=resolve(version==='before'?'../../baseline/server/web/src':'src');
 await page.route('**/*',async route=>{
   const u=new URL(route.request().url());
   if(u.origin!=='http://localhost'||!u.pathname.startsWith('/web/'))return route.fulfill({status:404,body:''});
   if(u.pathname==='/web/capture.html')return route.fulfill({contentType:'text/html',body:'<!doctype html><html lang="en"><meta charset="utf-8"><link rel="stylesheet" href="/web/typography.css"><link rel="stylesheet" href="/web/assets/bootstrap/bootstrap.min.css"><link rel="stylesheet" href="/web/assets/bootstrap-icons/bootstrap-icons.min.css"><link rel="stylesheet" href="/web/style.css"><link rel="stylesheet" href="/web/themes.css"><link rel="stylesheet" href="/web/markdown.css"><body><main class="m-3"></main></body></html>'});
   const file=resolve(root,u.pathname.slice(5));
   if(!file.startsWith(root+'/'))return route.abort();
   try{await route.fulfill({path:file})}catch{await route.abort()}
 });
 await page.goto('http://localhost/web/capture.html',{waitUntil:'domcontentloaded'}).catch(()=>{});
 await page.evaluate(async()=>{
   const {MarkdownField}=await import('/web/markdown-field.js');
   const {vaultEditorResources}=await import('/web/vault-editor-resources.js');
   const items=['Assets/Design.pdf','Assets/Mockup.png','Archive/Design.md','Notes/Design.md','Notes/Research.md'].map(path=>({path,kind:path.endsWith('.md')?'MARKDOWN':'BINARY'}));
   const session={request:async path=>({data:path==='/notes'?{limits:{pageSize:200},snapshot:'demo'}:{items}})};
   const field=globalThis.field=new MarkdownField(document.querySelector('main'),()=>{},()=>{},'example',undefined,vaultEditorResources(()=>session,()=>'Notes/Planning.md'));
   field.setValue('See');field.setReadOnly(false);await field.showFormatted();
   await document.fonts.ready;
 });
 const rich=page.locator('.ProseMirror');
 await rich.click();await page.mouse.move(0,0);await page.keyboard.press('End');await page.keyboard.type(' ');await page.keyboard.type('[');await page.keyboard.type('[');
 await expect(rich).toHaveText('See [[]]');
 await expect(page.locator('.markdown-suggestions button')).toHaveCount(version==='before'?5:3);
 await page.evaluate(()=>document.fonts.ready);
 const saved=(await page.evaluate(()=>globalThis.field.value())).trim();
 console.log(version,saved);
 if(version==='after')expect(saved).toBe('See [[]]');
 await captureScreenshot(page,{path:version+'.png',animations:'disabled',caret:'hide'});
 await page.keyboard.type('Des');
 await expect(page.locator('.markdown-suggestions button')).toHaveCount(version==='before'?3:2);
 await page.keyboard.press('ArrowDown');
 await expect(page.locator('.markdown-suggestions button').first()).toBeFocused();
 await captureScreenshot(page,{path:version+'-des.png',animations:'disabled',caret:'hide'});
 if(version==='after'){
   await page.keyboard.press('ArrowDown');
   await expect(page.locator('.markdown-suggestions button').last()).toBeFocused();
   await page.setViewportSize({width:390,height:520});
   await page.evaluate(()=>{document.documentElement.dataset.theme='timekeeper-dark';document.documentElement.dataset.bsTheme='dark';});
   await captureScreenshot(page,{path:'dark.png',animations:'disabled',caret:'hide'});
 }
 await page.locator('.markdown-suggestions button').filter({hasText:'Notes/Design.md'}).click();
 expect((await page.evaluate(()=>globalThis.field.value())).trim()).toBe('See [[Notes/Design]]');
 await page.close();
}
await browser.close();