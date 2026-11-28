import {expect} from '@playwright/test';
import {navigateView} from './navigation.js';

export async function editWeekSession(page,id,date) {
  await navigateView(page,'calendar');
  await page.locator('#calendar-date').fill(date);
  const session=page.locator(`.calendar-session[data-session-id="${id}"] .calendar-session-select`).first();
  await session.click();
  await page.getByRole('button',{name:'Edit selected work session',exact:true}).click();
  await expect(page.locator('#editor')).toBeVisible();
}

export async function deleteEditedSession(page) {
  await page.locator('#editor-delete').click();
  await page.locator('#editor-delete-confirm').getByRole('button',{name:'Delete',exact:true}).click();
  await expect(page.locator('#editor')).toBeHidden();
}
