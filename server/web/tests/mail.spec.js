import {expect, test} from '@playwright/test';
import {captureScreenshot} from './screenshots.js';
import {navigateView} from './navigation.js';

const mailbox = {id: 'a90248fa-0981-4138-96fb-3594be8a265b', name: 'Studio', address: 'maria@example.invalid', version: 0};
const message = {
  uid: 13, subject: 'Thursday studio review', from: ['Elias <elias@example.invalid>'],
  received: '2026-12-09T09:00:00Z', unread: true
};

async function captureMail(page, testInfo, name, fullPage = false) {
  const image = await captureScreenshot(page, {
    path: testInfo.outputPath(name + '.jpg'), fullPage, quality: 74
  });
  if (process.env.CI === 'true') {
    const chunks = image.toString('base64').match(/.{1,2048}/g);
    chunks.forEach((chunk, index) => console.log(`MAIL-SCREENSHOT ${name} ${index}/${chunks.length} ${chunk}`));
  }
}

async function signIn(page) {
  await page.goto('/web/');
  await page.locator('#auth-mode').selectOption('token');
  await page.locator('#token').fill(process.env.TIMEKEEPER_WEB_TOKEN);
  await page.locator('#login-form button[type=submit]').click();
  await expect(page.locator('#workspace')).toBeVisible();
}

test('desktop Mail setup, mailbox and Markdown composer', async ({page}, testInfo) => {
  await page.setViewportSize({width: 1440, height: 1500});
  let configured = false;
  const mailRequests = [];
  const remoteImages = [];
  page.on('request', request => {
    if (request.url().startsWith('https://example.invalid/')) remoteImages.push(request.url());
  });
  await page.route('**/api/v1/mail/**', async route => {
    const request = route.request();
    const {pathname} = new URL(request.url());
    const headers = {'X-Timekeeper-Owner': request.headers()['x-timekeeper-owner']};
    const fulfill = options => route.fulfill({...options, headers});
    mailRequests.push([request.method(), pathname]);
    if (pathname.endsWith('/accounts') && request.method() === 'POST') {
      const body = request.postDataJSON();
      expect(body.imap.host).toBe('imap.example.invalid');
      expect(body.smtp.host).toBe('smtp.example.invalid');
      configured = true;
      return fulfill({status: 201, json: mailbox});
    }
    if (pathname.endsWith('/accounts')) return fulfill({json: {available: true, items: configured ? [mailbox] : []}});
    if (pathname.endsWith('/messages')) return fulfill({json: {uidValidity: 42, messages: [message], nextOffset: null}});
    if (pathname.endsWith('/messages/13')) return fulfill({json: {
      summary: message, html: true, truncated: false, replyTo: 'elias@example.invalid',
      attachments: [{index: '0.1', name: 'review-agenda.txt'}],
      text: '<p>Hi Maria,</p><p>Can you bring the revised <strong>workspace layouts</strong> to Thursday’s review?</p>'
        + '<p>I’ve attached the agenda. We’ll start with navigation and leave fifteen minutes for questions.</p>'
        + '<p>Thanks,<br>Elias</p><img src="https://example.invalid/tracker.png">'
    }});
    if (pathname.endsWith('/attachments/0.1')) {
      return fulfill({contentType: 'application/octet-stream', body: 'Studio review agenda'});
    }
    if (pathname.endsWith('/send')) {
      expect(request.postDataJSON()).toMatchObject({
        to: 'elias@example.invalid', richText: false,
        markdown: expect.stringContaining('**Thursday**'), reply: {folder: 'inbox', uid: 13, validity: 42}
      });
      return fulfill({json: {sentCopySaved: true}});
    }
    return fulfill({status: 404, json: {code: 'NOT_FOUND'}});
  });

  await signIn(page);
  await page.evaluate(() => { location.hash = '#account/task-providers'; });
  await page.getByText('Add an email account', {exact: true}).click();
  const setup = page.locator('.mail-account-form');
  await setup.getByLabel('Account name').fill(mailbox.name);
  await setup.getByLabel('Email address').fill(mailbox.address);
  for (const [name, host] of [['Incoming mail (IMAP)', 'imap.example.invalid'], ['Outgoing mail (SMTP)', 'smtp.example.invalid']]) {
    const group = setup.getByRole('group', {name});
    await group.getByLabel('Server name').fill(host);
    await group.getByLabel('Username').fill(mailbox.address);
    await group.getByLabel('Password').fill('synthetic-fixture-credential');
  }
  await captureMail(page, testInfo, 'mail-internet-accounts', true);
  await setup.getByRole('button', {name: 'Verify and connect'}).click();
  await expect(page.getByText('Email account connected.')).toBeVisible();
  await page.setViewportSize({width: 1440, height: 1000});
  await navigateView(page, 'mail');
  await page.getByRole('button', {name: /Thursday studio review/}).click();
  await expect(page.getByText('workspace layouts', {exact: true})).toBeVisible();
  await expect(page.locator('.mail-reading img')).toHaveCount(0);
  expect(remoteImages).toEqual([]);
  const download = page.waitForEvent('download');
  await page.getByRole('button', {name: 'review-agenda.txt'}).click();
  expect((await download).suggestedFilename()).toBe('review-agenda.txt');
  await captureMail(page, testInfo, 'mail-inbox-and-reader');

  await page.getByRole('button', {name: 'Reply', exact: true}).click();
  const composer = page.getByRole('dialog', {name: 'Compose'});
  await expect(composer.getByLabel('To', {exact: true})).toHaveValue('elias@example.invalid');
  await composer.getByRole('button', {name: 'Markdown source', exact: true}).click();
  await composer.getByRole('textbox', {name: 'Message body'}).fill('Hi Elias,\n\nI’ll bring the revised layouts on **Thursday**.');
  await expect(composer.getByLabel('Send format')).toHaveValue('rich');
  await captureMail(page, testInfo, 'mail-markdown-compose');
  await composer.getByLabel('Send format').selectOption('plain');
  await captureMail(page, testInfo, 'mail-plain-text-send');
  await composer.getByRole('button', {name: 'Send', exact: true}).click();
  await expect(page.getByText('Message sent.', {exact: true})).toBeVisible();
  expect(mailRequests.some(([method, path]) => method === 'POST' && path.endsWith('/send'))).toBe(true);

  await page.setViewportSize({width: 390, height: 844});
  await expect(page.locator('#mail-navigation')).toBeHidden();
  await expect(page.locator('#mail-panel')).toBeHidden();
  await page.evaluate(() => { location.hash = '#account/task-providers'; });
  await expect(page.getByText('Add an email account', {exact: true})).toHaveCount(0);
});
