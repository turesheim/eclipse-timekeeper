import {chooseTodayDate} from './today-calendar.js';
import {workspaceDockSelector} from './navigation.js';
import {test,expect} from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import {navigateView,setTheme} from './navigation.js';
import {captureScreenshot} from './screenshots.js';

async function signIn(page){
  await page.goto('/web/');await page.locator('#auth-mode').selectOption('token');await page.locator('#token').fill(process.env.TIMEKEEPER_WEB_TOKEN);await page.locator('#login-form button[type=submit]').click();await expect(page.locator('#status')).toHaveAttribute('data-state','ready');
}
async function api(request,method,path,data,headers={}){
  const response=await request.fetch('/api/v1'+path,{method,data,headers:{Authorization:`Bearer ${process.env.TIMEKEEPER_WEB_TOKEN}`,...headers}});expect(response.ok()).toBe(true);return response;
}

test('Sidebar controls appear only for sidebars present in the view',async({page})=>{
  await page.setViewportSize({width:1440,height:1000});await signIn(page);
  for(const present of [[],['left'],['right'],['left','right']]){
    await page.evaluate(async sides=>{
      const {SidebarActions}=await import((document.documentElement.dataset.timekeeperAssets || '') + '/web/sidebar-actions.js');
      const layout=document.createElement('section'),host=document.createElement('div'),panes={};layout.id='sidebar-fixture';host.id='fixture-main-actions';host.setAttribute('role','group');host.setAttribute('aria-label','Example main actions');layout.append(host);
      for(const side of sides){const panel=document.createElement('aside');panel.id='fixture-'+side;panel.textContent=side+' content';layout.append(panel);panes[side]={panel};}
      document.querySelector('main').append(layout);host.append(new SidebarActions(host.id,layout,panes).group);
    },present);
    const fixture=page.locator('#sidebar-fixture'),buttons=fixture.getByRole('button');await expect(buttons).toHaveCount(present.length);
    for(const side of present){
      await fixture.getByRole('button',{name:'Collapse '+side+' sidebar',exact:true}).click();await expect(fixture.locator('#fixture-'+side)).toBeHidden();
      await fixture.getByRole('button',{name:'Expand '+side+' sidebar',exact:true}).click();await expect(fixture.locator('#fixture-'+side)).toBeVisible();
    }
    await fixture.evaluate(node=>node.remove());
  }
});

test('Search is followed by the active view’s sidebar controls across the full workspace',async({page})=>{
  await page.setViewportSize({width:1920,height:1080});await signIn(page);
  const search=page.locator('#titlebar-notes-search button'),buttons=page.locator('#titlebar-sidebars button:visible');
  for(const view of ['today','notes','tasks','track','calendar','activities']){
    await navigateView(page,view);
    const main=await page.locator('#main-content').boundingBox();
    expect(main.x+main.width).toBeCloseTo(await page.evaluate(()=>document.documentElement.clientWidth),0);
    expect((await page.locator('#'+view+'-panel').boundingBox()).width).toBeGreaterThan(1600);
    if(!['today','notes','tasks'].includes(view)){await expect(buttons).toHaveCount(0);continue;}
    for(const width of [1920,768,320]){
      await page.setViewportSize({width,height:900});
      if(view==='today'&&width===320){await expect(buttons).toHaveCount(0);continue;}
      await expect(buttons).toHaveCount(2);
      const box=await search.boundingBox();
      for(const button of await buttons.all()){
        const bounds=await button.boundingBox();
        expect(bounds.x).toBeGreaterThanOrEqual(box.x+box.width);
        expect(bounds.y+bounds.height/2).toBeCloseTo(box.y+box.height/2,0);
        expect(bounds.x+bounds.width).toBeLessThanOrEqual(width);
        expect(await button.getAttribute('aria-controls')).toMatch(new RegExp('^'+view+'-'));
      }
      await search.focus();await page.keyboard.press('Tab');await expect(buttons.first()).toBeFocused();
    }
    await page.setViewportSize({width:1920,height:1080});
  }
  await navigateView(page,'notes');await page.locator('#account').click();
  await expect(page.locator('#account-page')).toBeVisible();await expect(buttons).toHaveCount(0);
  expect((await page.locator('#account-page').boundingBox()).width).toBeGreaterThan(1600);
});

for(const locale of ['en-GB','nb-NO'])test(`Title bar controls independently toggle Today sidebars without losing the journal in ${locale}`,async({browser,request})=>{
  test.setTimeout(90000);
  const date='2026-07-11',path='/day-notes/'+date+'/content',original=await api(request,'GET',path),body=(await original.json()).body;
  await api(request,'PUT',path,{body:'# Sidebar heading\n\nKeep the journal visible.\n\n## Next heading\n'},{'If-Match':original.headers().etag});
  const context=await browser.newContext({baseURL:process.env.TIMEKEEPER_WEB_URL,ignoreHTTPSErrors:true,locale,viewport:{width:1440,height:1000}}),page=await context.newPage();
  try{
    await signIn(page);await chooseTodayDate(page,date);await expect(page.locator('#today-contents-list button')).toHaveCount(2);
    const left=page.locator('#today-sidebar'),right=page.locator('#today-contents'),resize=page.locator('.today-resize'),editor=page.locator('#today-note-editor'),source=page.locator('#today-journal-body');
    const toggles={left:page.locator('#today-main-actions-toggle-left-sidebar'),right:page.locator('#today-main-actions-toggle-right-sidebar')};
    await expect(toggles.left).toHaveAttribute('aria-controls','today-sidebar');await expect(toggles.right).toHaveAttribute('aria-controls','today-contents');
    const resizeTo=async width=>{
      await page.setViewportSize({width,height:1000});
      // Desktop, tablet and phone restore different sidebar states on media change.
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
    };
    const set=async(side,expanded)=>{
      const toggle=toggles[side];
      await expect(toggle).toBeVisible();
      if(await toggle.getAttribute('aria-expanded')!==String(expanded))await toggle.click();
      await expect(toggle).toHaveAttribute('aria-expanded',String(expanded));
    };
    await resize.focus();await resize.press('End');const leftWidth=(await left.boundingBox()).width;
    await expect(editor.locator('.markdown-banner img')).toHaveAttribute('src',/^blob:/);
    const saved=await api(request,'GET',path);
    for(const theme of ['timekeeper','timekeeper-dark']){
      await setTheme(page,theme);
      for(const width of [1440,768]){
        await resizeTo(width);await set('left',true);await set('right',true);
        const initialWidth=(await page.locator('.today-main').boundingBox()).width;
        for(const [showLeft,showRight] of [[true,true],[false,true],[true,false],[false,false]]){
          await set('left',showLeft);await set('right',showRight);
          for(const [side,shown,panel] of [['left',showLeft,left],['right',showRight,right]]){
            await expect(toggles[side]).toHaveAttribute('aria-expanded',String(shown));
            const label=locale==='nb-NO'?(shown?'Skjul ':'Vis ')+(side==='left'?'venstre':'høyre')+' sidepanel':(shown?'Collapse ':'Expand ')+side+' sidebar';
            await expect(toggles[side]).toHaveAccessibleName(label);if(shown)await expect(panel).toBeVisible();else await expect(panel).toBeHidden();
          }
          if(width===1440){
            if(showLeft)await expect(resize).toBeVisible();else await expect(resize).toBeHidden();
            if(!showLeft||!showRight)expect((await page.locator('.today-main').boundingBox()).width).toBeGreaterThan(initialWidth);
          }else await expect(resize).toBeHidden();
          expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
          const journal=await editor.boundingBox(),dock=await page.locator(workspaceDockSelector).boundingBox();expect(journal.y+journal.height).toBeLessThanOrEqual(dock.y+1);
        }
        expect((await new AxeBuilder({page}).include('#today-panel').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);
        await captureScreenshot(page,{path:`test-results/sidebar-controls-${locale}-${theme}-${width}.png`});
      }
      for(const width of [390,320]){
        await resizeTo(width);
        await expect(toggles.left).toBeHidden();await expect(toggles.right).toBeHidden();
        await expect(left).toBeVisible();await expect(right).toBeHidden();await expect(resize).toBeHidden();
        await expect(editor).toBeVisible();
        expect((await new AxeBuilder({page}).include('#today-panel').withTags(['wcag2a','wcag2aa','wcag21aa']).analyze()).violations).toEqual([]);
        await captureScreenshot(page,{path:`test-results/sidebar-controls-${locale}-${theme}-${width}.png`});
      }
    }
    await resizeTo(768);
    expect((await api(request,'GET',path)).headers().etag).toBe(saved.headers().etag);
    await editor.getByRole('button',{name:locale==='nb-NO'?'Markdown-kilde':'Markdown source',exact:true}).click();const draft=(await source.inputValue())+'\nDraft survives sidebar changes.\n';await source.fill(draft);
    await set('left',true);await set('left',false);await set('right',true);await set('right',false);await expect(source).toHaveValue(draft);
    await toggles.left.focus();await toggles.left.press('ControlOrMeta+s');await expect.poll(async()=>(await(await api(request,'GET',path)).json()).body).toBe(draft);
    await navigateView(page,'track');await navigateView(page,'today');await expect(toggles.left).toHaveAttribute('aria-expanded','false');await expect(toggles.right).toHaveAttribute('aria-expanded','false');await expect(source).toHaveValue(draft);
    await resizeTo(1440);await expect(toggles.left).toHaveAttribute('aria-expanded','false');await expect(toggles.right).toHaveAttribute('aria-expanded','false');
    await set('left',true);expect((await left.boundingBox()).width).toBeCloseTo(leftWidth,0);
    await set('right',true);await expect(right.locator('ol button').first()).toHaveText('Sidebar heading');
    await toggles.left.focus();await toggles.left.press('Space');await expect(left).toBeHidden();await expect(toggles.left).toBeFocused();await toggles.left.press('Enter');await expect(left).toBeVisible();
  }finally{await context.close();const current=await api(request,'GET',path);await api(request,'PUT',path,{body},{'If-Match':current.headers().etag});}
});
