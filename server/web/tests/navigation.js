import {expect} from '@playwright/test';

export const workspaceDockSelector='body:has(#workspace-shell[data-navigation=side]:not([hidden])) > .app-header, #workspace-shell[data-navigation=bottom]:not([hidden]) > #workspace-navigation';

export async function navigateView(page,name){
  if(['clients','projects'].includes(name)){
    if(!new URL(page.url()).hash.startsWith('#account')){
      await expect(page.locator('#workspace')).toBeVisible();
      if(await page.locator('#account-menu').getAttribute('open')===null)await page.locator('#account-menu > summary').click();
      await page.locator('#account').click();
    }
    await expect(page.locator('#account-page')).toBeVisible();
    await page.locator(`#account-navigation a[href="#account/${name}"]`).click();
    await expect(page.locator(`#${name}-panel`)).toBeVisible();
    await expect(page.locator('#account-content')).toHaveAttribute('aria-busy','false');return;
  }
  await page.locator(`#workspace-navigation [data-tab=${name}]`).click();
  await expect(page.locator('#workspace')).toBeVisible();
  await expect(page.locator('#account-page')).toBeHidden();
  await expect(page.locator(`[data-tab=${name}]`)).toHaveAttribute('aria-current','page');
  await expect(page.locator(`#${name}-panel`)).toHaveJSProperty('hidden',false);
}

export async function returnToWorkspace(page) {
  const view=await page.locator('#workspace').getAttribute('data-view');
  const buttons=page.locator('#workspace-navigation');
  const previous=buttons.locator(`[data-tab="${view}"]`);
  await (await previous.count()?previous:buttons.locator('[data-tab=today]')).click();
  await expect(page.locator('#workspace')).toBeVisible();
}

export async function openAccountMenu(page) {
  const menu = page.locator('#account-menu');
  const toggle = page.getByRole('button', {name: 'Account menu', exact: true});
  await expect(toggle).toBeVisible();
  if (await menu.getAttribute('open') === null) await toggle.click();
}

export async function openAbout(page) {
  await openAccountMenu(page);await page.getByRole('button',{name:'About',exact:true}).click();
  await expect(page.getByRole('dialog',{name:'About Dagsverk',exact:true})).toBeVisible();
}

export async function setTimeZone(page, zone) {
  await openAccountMenu(page);
  await page.getByRole('link', {name:'My Account',exact:true}).click();
  await page.getByLabel('Time zone',{exact:true}).fill(zone);
  await page.getByRole('button',{name:'Save time zone',exact:true}).click();
  await expect(page.locator('#account-content')).toContainText('Time zone saved.');
  await returnToWorkspace(page);
}

export async function setDurationFormat(page, value) {
  await openAccountMenu(page);
  await page.getByRole('link',{name:'My Account',exact:true}).click();
  await expect(page.locator('#account-content #duration-format')).toBeVisible();
  await page.getByLabel('Duration format',{exact:true}).selectOption(value);
  await returnToWorkspace(page);
}

export async function openThemeSettings(page){
  if(await page.locator('#account-content #theme').isVisible())return;
  if(await page.locator('#account-menu').getAttribute('open')===null)await page.locator('#account-menu > summary').click();await page.locator('#account').click();await expect(page.locator('#account-content #theme')).toBeVisible();
}
export async function setTheme(page,value){
  await openThemeSettings(page);await page.locator('#theme').selectOption(value);await returnToWorkspace(page);await expect(page.locator('#workspace')).toBeVisible();
}
export async function expandProjectClient(page,clientId) {
  const toggle=page.locator(`#projects tbody[data-client-id="${clientId}"] .projects-client-toggle`);
  if(await toggle.getAttribute('aria-expanded')==='false')await toggle.click();
}

export async function openLabelSettings(page) {
  await openAccountMenu(page);await page.getByRole('link',{name:'My Account',exact:true}).click();
  await page.locator('#account-navigation').getByRole('link',{name:'Labels',exact:true}).click();
  await expect(page.locator('#labels-panel')).toBeVisible();
  await expect(page.locator('#account-content')).toHaveAttribute('aria-busy','false');
}
