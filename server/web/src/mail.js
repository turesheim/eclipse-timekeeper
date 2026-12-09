import {t} from './i18n.js';
import {MarkdownField} from './markdown-field.js';
import DOMPurify from './assets/dompurify/purify.js';

const create = (tag, text, className) => {
  const element = document.createElement(tag);
  if (text) element.textContent = text;
  if (className) element.className = className;
  return element;
};

function button(label, action, primary = false) {
  const control = create('button', label, 'btn ' + (primary ? 'btn-primary' : 'btn-outline-secondary'));
  control.type = 'button';
  control.addEventListener('click', action);
  return control;
}

function field(parent, label, type = 'text') {
  const container = create('label', label, 'form-label d-block');
  const input = create('input', '', 'form-control');
  input.type = type;
  input.required = true;
  container.append(input);
  parent.append(container);
  return input;
}

function status() {
  const element = create('p', '', 'form-feedback');
  element.setAttribute('role', 'status');
  return element;
}

function mailError(error) {
  const key = 'mail.error_' + (error?.code || 'unknown');
  const message = t(key);
  return message === key ? t('mail.error_unknown') : message;
}

export async function renderMailAccounts(view, chooser, choices) {
  const section = create('section', '', 'mt-4 mail-accounts');
  section.append(create('h3', t('mail.email'), 'h5'));
  const feedback = status();
  const cards = create('div', '', 'list-group mb-3');
  const form = create('form', '', 'mail-account-form');
  form.hidden = true;
  const plainAccount = button(t('mail.add_account'), () => {
    chooser.close();
    form.hidden = false;
    requestAnimationFrame(() => name.focus());
  });
  plainAccount.className = 'btn internet-provider-choice';
  plainAccount.hidden = true;
  choices.append(plainAccount);
  section.append(feedback, cards, form);
  section.hidden = true;
  view.root.append(section);
  const name = field(form, t('mail.name'));
  const address = field(form, t('mail.address'), 'email');
  const endpoints = {};
  for (const [protocol, port] of [['imap', 993], ['smtp', 465]]) {
    const group = create('fieldset', '', 'mb-3');
    group.append(create('legend', t('mail.' + protocol), 'h6'));
    const host = field(group, t('mail.host'));
    const portField = field(group, t('mail.port'), 'number');
    portField.defaultValue = port;
    const login = field(group, t('mail.username'));
    const password = field(group, t('mail.password'), 'password');
    password.autocomplete = 'new-password';
    const tlsLabel = create('label', t('mail.implicit_tls'), 'form-check-label');
    const tls = create('input', '', 'form-check-input me-2');
    tls.type = 'checkbox';
    tls.defaultChecked = true;
    tls.addEventListener('change', () => { portField.value = tls.checked ? port : protocol === 'imap' ? 143 : 587; });
    tlsLabel.prepend(tls);
    group.append(tlsLabel);
    form.append(group);
    endpoints[protocol] = () => ({host: host.value.trim(), port: Number(portField.value),
      username: login.value, password: password.value, implicitTls: tls.checked});
  }
  const sentFolder = field(form, t('mail.sent_folder'));
  sentFolder.defaultValue = 'Sent';
  const saveCopy = create('input', '', 'form-check-input me-2');
  saveCopy.type = 'checkbox';
  saveCopy.defaultChecked = true;
  const saveCopyLabel = create('label', t('mail.save_sent_copy'), 'form-check-label d-block mb-3');
  saveCopyLabel.prepend(saveCopy);
  form.append(saveCopyLabel);
  const save = create('button', t('mail.verify_connect'), 'btn btn-primary');
  save.type = 'submit';
  const cancel = button(t('ui.cancel'), () => {
    form.reset();
    form.hidden = true;
  });
  const actions = create('div', '', 'dialog-actions');
  actions.append(cancel, save);
  form.append(actions);
  const load = async () => {
    const {data} = await view.session.request('/mail/accounts');
    if (!view.valid()) return;
    section.hidden = !data.available && !data.items.length;
    plainAccount.hidden = !view.canWrite || !data.available;
    if (plainAccount.hidden) form.hidden = true;
    cards.replaceChildren();
    if (!data.available) feedback.textContent = t('mail.error_MAIL_UNAVAILABLE');
    for (const account of data.items.filter(item => !item.managed)) {
      const row = create('div', '', 'list-group-item d-flex gap-2 justify-content-between align-items-center');
      row.append(create('span', account.name + ' · ' + account.address));
      if (view.canWrite) row.append(button(t('mail.disconnect'), async event => {
        if (!window.confirm(t('mail.confirm_disconnect'))) return;
        const control = event.currentTarget;
        control.disabled = true;
        try {
          await view.session.request('/mail/accounts/' + account.id, {method: 'DELETE', etag: `"${account.version}"`});
          await load();
        } catch (error) {
          if (view.valid()) feedback.textContent = mailError(error);
        } finally { control.disabled = false; }
      }));
      cards.append(row);
    }
  };
  form.addEventListener('submit', async event => {
    event.preventDefault();
    save.disabled = true;
    cancel.disabled = true;
    feedback.textContent = t('mail.verifying');
    try {
      await view.session.request('/mail/accounts', {method: 'POST', timeout: 45000, body: {
        name: name.value.trim(), address: address.value.trim(), imap: endpoints.imap(), smtp: endpoints.smtp(),
        sentFolder: sentFolder.value.trim(), saveSentCopy: saveCopy.checked
      }});
      if (!view.valid()) return;
      form.reset();
      form.hidden = true;
      feedback.textContent = t('mail.connected');
      await load();
    } catch (error) {
      if (view.valid()) feedback.textContent = mailError(error);
    } finally { save.disabled = false; cancel.disabled = false; }
  });
  try { await load(); }
  catch (error) { if (view.valid()) feedback.textContent = mailError(error); }
}

export function mailWorkspace(root) {
  const heading = create('h2', t('mail.title'));
  heading.id = 'mail-heading';
  const toolbar = create('div', '', 'mail-toolbar');
  const account = create('select', '', 'form-select');
  account.setAttribute('aria-label', t('mail.email_account'));
  const folder = create('select', '', 'form-select');
  folder.setAttribute('aria-label', t('mail.folder'));
  folder.append(new Option(t('mail.inbox'), 'inbox'), new Option(t('mail.sent'), 'sent'));
  const feedback = status();
  const panes = create('div', '', 'mail-panes');
  const list = create('div', '', 'list-group');
  const reading = create('article', '', 'mail-reading');
  reading.setAttribute('aria-label', t('mail.message'));
  const compose = create('dialog', '', 'app-dialog mail-compose');
  const title = create('h2', t('mail.compose'));
  title.id = 'mail-compose-heading';
  compose.setAttribute('aria-labelledby', title.id);
  const form = create('form');
  const to = field(form, t('mail.to'));
  const subject = field(form, t('mail.subject'));
  const editorHost = create('div');
  const editor = new MarkdownField(editorHost, () => {}, () => {}, 'email-compose');
  editor.text.setAttribute('aria-label', t('mail.body'));
  const format = create('select', '', 'form-select');
  const formatLabel = create('label', t('mail.send_format'), 'form-label');
  format.append(new Option(t('mail.rich_text'), 'rich'), new Option(t('mail.plain_text'), 'plain'));
  formatLabel.append(format);
  const send = create('button', t('mail.send'), 'btn btn-primary');
  send.type = 'submit';
  const composeStatus = status();
  const composeActions = create('div', '', 'dialog-actions');
  const discard = button(t('mail.discard'), () => {
    if (!busy && window.confirm(t('mail.discard_draft'))) { dismiss(); clearDraft(); }
  });
  composeActions.append(button(t('ui.cancel'), () => dismiss()), discard, send);
  form.append(editorHost, formatLabel, composeStatus, composeActions);
  compose.append(title, form);

  let session, writable, generation = 0, controller, offset, busy = false, uncertain = false;
  let draftAccount = '', reply = null;
  const composeButton = button(t('mail.compose'), () => openDraft(), true);
  function openDraft(source, message) {
    if (draftAccount && (draftAccount !== account.value || source) && !window.confirm(t('mail.discard_draft'))) return;
    if (draftAccount !== account.value || source) clearDraft();
    draftAccount = account.value;
    if (source) {
      reply = source;
      to.value = message.replyTo;
      subject.value = /^re:/i.test(message.summary.subject || '') ? message.summary.subject
        : 'Re: ' + (message.summary.subject || '');
    }
    compose.showModal();
    void editor.showFormatted(false);
    to.focus();
  }
  const reload = button(t('mail.refresh'), () => void loadMessages());
  const more = button(t('mail.more'), () => void loadMessages(true));
  const setup = create('a', t('mail.email_account'), 'btn btn-outline-secondary');
  setup.href = '#account/task-providers';
  toolbar.append(account, folder, reload, composeButton, setup);
  panes.append(list, reading);
  root.append(heading, toolbar, feedback, panes, more, compose);

  function controls() {
    folder.disabled = !account.value;
    reload.disabled = !account.value;
    composeButton.disabled = !writable || !account.value;
    more.hidden = offset == null;
  }

  function clearDraft() {
    form.reset();
    editor.setValue('');
    editor.setReadOnly(false);
    uncertain = false;
    send.disabled = false;
    discard.disabled = false;
    composeStatus.textContent = '';
    draftAccount = '';
    reply = null;
  }

  function dismiss() {
    if (!busy) compose.close();
  }

  compose.addEventListener('cancel', event => { if (busy) event.preventDefault(); });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy || uncertain || !session || !writable || !draftAccount) return;
    const active = session;
    busy = true;
    send.disabled = true;
    discard.disabled = true;
    editor.setReadOnly(true);
    composeStatus.textContent = t('mail.sending');
    try {
      const {data} = await active.request('/mail/accounts/' + draftAccount + '/send', {method: 'POST', timeout: 30000,
        body: {to: to.value, subject: subject.value, markdown: editor.value(), richText: format.value === 'rich', reply}});
      if (session !== active) return;
      compose.close();
      clearDraft();
      feedback.textContent = t(data.sentCopySaved ? 'mail.sent_confirmation' : 'mail.sent_copy_failed');
    } catch (error) {
      if (session !== active) return;
      uncertain = !error.status || error.code === 'MAIL_SEND_UNCERTAIN';
      composeStatus.textContent = uncertain ? t('mail.error_MAIL_SEND_UNCERTAIN') : mailError(error);
    } finally {
      if (session === active) {
        busy = false;
        send.disabled = uncertain;
        discard.disabled = false;
        editor.setReadOnly(false);
      }
    }
  });

  async function loadMessages(append = false) {
    if (!session) return;
    controller?.abort();
    const request = new AbortController();
    controller = request;
    const version = ++generation;
    if (!append) {
      list.replaceChildren();
      reading.replaceChildren();
      offset = null;
    }
    controls();
    if (!account.value) return;
    const rootPath = '/mail/accounts/' + account.value + '/messages';
    const selectedFolder = folder.value;
    try {
      feedback.textContent = t('mail.loading');
      const query = new URLSearchParams({folder: selectedFolder, offset: append ? offset : 0});
      const {data} = await session.request(rootPath + '?' + query, {signal: request.signal});
      if (version !== generation) return;
      offset = data.nextOffset;
      feedback.textContent = list.children.length || data.messages.length ? '' : t('mail.empty');
      for (const message of data.messages) {
        const row = button(message.subject || t('mail.no_subject'), async () => {
          const readVersion = ++generation;
          controller?.abort();
          controller = new AbortController();
          reading.replaceChildren(create('p', t('mail.loading')));
          try {
            const query = new URLSearchParams({folder: selectedFolder, validity: data.uidValidity});
            const {data: detail} = await session.request(rootPath + '/' + message.uid + '?' + query, {signal: controller.signal});
            if (readVersion !== generation) return;
            for (const other of list.children) other.classList.toggle('active', other === row);
            const body = create('div', '', 'mail-message-text');
            if (detail.html) {
              body.append(DOMPurify.sanitize(detail.text, {RETURN_DOM_FRAGMENT: true,
                ALLOWED_TAGS: ['p', 'br', 'div', 'strong', 'b', 'em', 'i', 'u', 's', 'a', 'blockquote',
                  'ul', 'ol', 'li', 'h1', 'h2', 'h3', 'pre', 'code', 'table', 'thead', 'tbody', 'tr', 'th', 'td'],
                ALLOWED_ATTR: ['href'], ALLOWED_URI_REGEXP: /^https?:\/\//i,
                ALLOW_DATA_ATTR: false, ALLOW_ARIA_ATTR: false}));
              for (const link of body.querySelectorAll('a[href]')) {
                link.target = '_blank';
                link.rel = 'noopener noreferrer';
              }
            } else body.textContent = detail.text || t('mail.no_text');
            reading.replaceChildren(create('h3', detail.summary.subject || t('mail.no_subject'), 'h5'),
              create('p', detail.summary.from.join(', '), 'hint'), body);
            if (detail.truncated) reading.append(create('p', t('mail.truncated'), 'hint'));
            if (writable && detail.replyTo) reading.append(button(t('mail.reply'), () =>
              openDraft({folder: selectedFolder, uid: message.uid, validity: data.uidValidity}, detail)));
            for (const attachment of detail.attachments) {
              reading.append(button(attachment.name, async event => {
                const control = event.currentTarget;
                control.disabled = true;
                try {
                  const {data: blob} = await session.request(rootPath + '/' + message.uid +
                    '/attachments/' + encodeURIComponent(attachment.index) + '?' + query, {binary: 'application/octet-stream'});
                  if (readVersion !== generation) return;
                  const link = create('a');
                  link.href = URL.createObjectURL(blob);
                  link.download = attachment.name;
                  link.click();
                  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
                } catch (error) {
                  if (readVersion === generation) feedback.textContent = mailError(error);
                } finally { control.disabled = false; }
              }));
            }
          } catch (error) {
            if (readVersion === generation) reading.replaceChildren(create('p', mailError(error)));
          }
        });
        row.className = 'list-group-item list-group-item-action text-start';
        row.append(create('span', message.from.join(', '), 'd-block small'));
        if (message.unread) row.classList.add('fw-semibold');
        list.append(row);
      }
    } catch (error) {
      if (version === generation) feedback.textContent = mailError(error);
    } finally {
      if (version === generation) controls();
    }
  }

  account.addEventListener('change', () => void loadMessages());
  folder.addEventListener('change', () => void loadMessages());
  clearDraft();
  controls();

  return {
    async show(active, canWrite) {
      session = active;
      writable = canWrite;
      const version = ++generation;
      const previous = account.value;
      try {
        const {data} = await active.request('/mail/accounts');
        if (version !== generation || session !== active) return;
        account.replaceChildren(...data.items.map(item => new Option(item.name + ' · ' + item.address, item.id)));
        if ([...account.options].some(option => option.value === previous)) account.value = previous;
        feedback.textContent = data.available || data.items.length ? t('mail.no_accounts') : t('mail.error_MAIL_UNAVAILABLE');
        await loadMessages();
      } catch (error) {
        if (version === generation) feedback.textContent = mailError(error);
      }
    },
    hide() {
      ++generation;
      controller?.abort();
      if (compose.open) compose.close();
    },
    reset() {
      this.hide();
      session = null;
      writable = false;
      busy = false;
      account.replaceChildren();
      list.replaceChildren();
      reading.replaceChildren();
      clearDraft();
      offset = null;
      controls();
    }
  };
}
