import {button, field, link, node, section} from './account-ui.js';
import {dateTimeFormat, numberFormat} from './formatters.js';
import {getLocale, t} from './i18n.js';
import {icon} from './icons.js';
import {renderRemarkableSelection} from './remarkable-selection.js';
import {remarkableProgress} from './remarkable-progress.js';

const route = '/remarkable';
const pairingPage = 'https://my.remarkable.com/device/desktop/connect';
const failures = {
  INVALID_CODE: 'remarkable.invalid', RECONNECT: 'remarkable.expired', STALE: 'remarkable.stale',
  RATE_LIMITED: 'remarkable.limited', INCOMPLETE: 'remarkable.incomplete', UNSUPPORTED: 'remarkable.unsupported',
  UNCERTAIN: 'remarkable.uncertain', UNAVAILABLE: 'remarkable.unavailable', BUSY: 'remarkable.busy',
  DISABLED: 'remarkable.disabled', NOT_PAIRED: 'remarkable.not_paired'
};

export async function renderRemarkable(view) {
  const review = /^#account\/remarkable\/review\/([a-f0-9-]{36})$/.exec(location.hash);
  if (review) {
    const {renderRemarkableReview} = await import('./remarkable-review.js');
    if (view.valid()) await renderRemarkableReview(view, review[1]);
    return;
  }
  const scope = /^#account\/remarkable\/selection(?:\/([a-f0-9-]{36}))?$/.exec(location.hash);
  if (scope) return renderRemarkableSelection(view, scope[1]);
  const card = section(view, t('remarkable.title'));
  card.classList.add('remarkable-connection');
  const header = card.querySelector('h2');
  const status = node('span', t('remarkable.loading'), 'remarkable-status');
  status.setAttribute('role', 'status');
  header.append(status);
  const columns = node('div', undefined, 'remarkable-columns');
  const content = node('div');
  columns.append(content);
  card.append(columns);
  let current, code, pairing, progress, timeZone, generation = 0;
  const clear = () => {
    if (code) code.value = '';
    if (pairing) view.clean(pairing);
  };
  view.cleanup.add(clear);

  function refreshButton() {
    const refresh = button(t('remarkable.refresh'), () => void view.run(() => loadStatus(), {submit:refresh}));
    return refresh;
  }

  async function checkDisconnect() {
    if (view.dirty.size) return;
    const request = generation;
    try {
      const result = await view.session.request(route);
      if (!view.valid() || request !== generation || view.dirty.size) return;
      if (!result.data.paired || result.data.reconnect) show(result);
    } catch (error) {
      // Keep the progress warning and any code entered during this independent read.
      if (view.valid() && error.status === 401) view.signOut(error.message);
    }
  }

  async function loadStatus(message) {
    const request = ++generation;
    try {
      const [result, profile] = await Promise.all([view.session.request(route), view.session.request('/me')]);
      if (!view.valid() || request !== generation) return;
      timeZone = profile.data.zoneId;
      show(result, message, !!message);
    } catch (error) {
      if (!view.valid() || request !== generation) return;
      if ([401, 403].includes(error.status)) throw error;
      // Never retry an exchange when its outcome and the current ETag are both unknown.
      progress?.close();
      clear();
      code = pairing = current = null;
      status.classList.remove('connected');
      status.textContent = t('remarkable.off');
      const notice = node('p', message || t('remarkable.unavailable'), 'alert alert-warning');
      notice.setAttribute('role', 'alert');
      content.replaceChildren(notice, refreshButton());
    }
  }

  async function change(action, body) {
    const method = action === 'disconnect' ? 'DELETE' : 'POST';
    const target = action === 'disconnect' ? route : route + '/' + action;
    const pending = {pair: 'remarkable.pairing', check: 'remarkable.checking', disconnect: 'remarkable.disconnecting'};
    status.textContent = t(pending[action]);
    ++generation; // Ignore an earlier refresh if the user just disconnected.
    if (code) code.disabled = true;
    try {
      const result = await view.session.request(target, {method, body, etag: current.etag, timeout: 210000});
      if (!view.valid()) return;
      const done = {pair: 'remarkable.paired', check: 'remarkable.checked', disconnect: 'remarkable.disconnected'};
      show(result, t(done[action]));
    } catch (error) {
      if (!view.valid()) return;
      if ([401, 403].includes(error.status)) throw error;
      // A rejected code or a competing action can also advance the ETag. Only repeat the status GET.
      const problem = error.status === 412 ? 'STALE' : error.code?.match(/^REMARKABLE_([A-Z_]+)$/)?.[1];
      const message = action === 'pair' && problem === 'UNAVAILABLE' ? 'remarkable.pair_unavailable'
        : failures[problem] || (error.uncertain ? 'remarkable.uncertain' : 'remarkable.unavailable');
      await loadStatus(t(message));
    }
  }

  function pairingForm(replace) {
    const container = replace ? node('details') : node('div');
    container.className = 'remarkable-pair';
    if (replace) container.append(node('summary', t('remarkable.pair_again'), 'fw-semibold'));
    else container.append(node('h3', t('remarkable.connect'), 'h5'));
    const start = link(t('remarkable.get_code'), pairingPage, 'd-inline-flex gap-2 align-items-center');
    start.target = '_blank';
    start.rel = 'noopener noreferrer';
    start.append(icon('box-arrow-up-right'));
    const instructions = node('p', t('remarkable.instructions'));
    instructions.append(' ', start);
    pairing = node('form');
    const row = node('div', undefined, 'remarkable-code');
    code = field(row, t('remarkable.code'), '', {type:'password', autocomplete:'one-time-code', maxLength:8});
    code.minLength = 8;
    code.pattern = '[A-Za-z0-9]{8}';
    code.autocapitalize = 'none';
    code.spellcheck = false;
    const submit = node('button', t('remarkable.pair'), 'btn btn-primary');
    submit.type = 'submit';
    row.append(submit);
    const hint = node('p', t('remarkable.identity'), 'hint mb-0');
    hint.id = 'remarkable-client';
    code.setAttribute('aria-describedby', hint.id);
    pairing.append(row, hint);
    pairing.addEventListener('input', () => {
      if (code.value) view.dirty.add(pairing);
      else view.clean(pairing);
      progress?.controls();
    });
    pairing.addEventListener('submit', event => {
      event.preventDefault();
      void view.run(async () => {
        const value = code.value;
        clear();
        await change('pair', {code:value});
      }, {submit, write:true});
    });
    container.append(instructions, pairing);
    content.append(container);
  }

  function show(result, message, failed = false) {
    progress?.close();
    clear();
    code = pairing = null;
    if (message) document.dispatchEvent(new Event('timekeeper:remarkable-connection'));
    current = result;
    const state = result.data;
    content.replaceChildren();
    const label = state.busy ? 'remarkable.busy' : !state.available ? 'remarkable.off'
      : state.reconnect ? 'remarkable.reconnect' : state.paired ? 'remarkable.connected' : 'remarkable.not_paired';
    status.textContent = t(label);
    status.classList.toggle('connected', state.available && state.paired && !state.reconnect && !state.busy);
    if (!message && state.problem) {
      message = t(!state.paired && state.problem === 'UNAVAILABLE' ? 'remarkable.pair_unavailable'
        : failures[state.problem] || 'remarkable.unavailable');
      failed = true;
    }
    if (message) {
      const notice = node('p', message, 'alert ' + (failed ? 'alert-warning' : 'alert-success'));
      notice.setAttribute('role', failed ? 'alert' : 'status');
      notice.tabIndex = -1;
      content.append(notice);
      notice.focus();
    }
    content.append(node('p', t('remarkable.scope')));
    const limit = node('div', undefined, 'remarkable-limit');
    limit.append(icon('shield-check'), node('p', t(state.automaticWrites ? 'remarkable.transfers' : 'remarkable.limits'), 'mb-0'));
    content.append(limit);
    if (!state.available) content.append(node('p', t('remarkable.disabled'), 'mt-3 mb-0'));
    if (state.paired && state.lastCheck) {
      const when = dateTimeFormat(getLocale(), {timeZone,dateStyle:'medium',timeStyle:'short'}).format(new Date(state.lastCheck));
      const total = numberFormat(getLocale()).format(state.itemCount);
      content.append(node('p', t('remarkable.last', {when, total}), 'mt-3 mb-0'));
    }
    if (state.available && state.paired && !state.reconnect && !state.busy) {
      const choose = link(t('remarkable.choose'), '#account/remarkable/selection', 'btn btn-outline-secondary mt-3');
      choose.prepend(icon('folder'), ' ');
      content.append(choose);
      progress = remarkableProgress(view, columns, timeZone, {
        automatic:state.automaticWrites, blocked:() => !!view.dirty.size, onDisconnect:checkDisconnect
      });
    }
    if (!view.canWrite) return;
    const actions = node('div', undefined, 'd-flex flex-wrap gap-2 mt-3');
    if (state.busy) {
      actions.append(refreshButton());
    } else if (state.available && state.paired && !state.reconnect) {
      const check = button(t('remarkable.check'), () => {
        if (!view.dirty.size) void view.run(() => change('check'), {write:true,submit:check});
        else code?.focus();
      }, 'btn btn-primary');
      actions.append(check);
    }
    if (state.paired || state.busy) {
      const disconnect = button(t('remarkable.disconnect'), () => {
        if (!view.busy && window.confirm(t('remarkable.confirm'))) {
          clear();
          void view.run(() => change('disconnect'), {write:true,submit:disconnect});
        }
      }, 'btn btn-outline-danger');
      actions.append(disconnect);
      content.append(actions, node('p', t('remarkable.revocation'), 'hint mt-2 mb-0'));
    }
    if (state.available && !state.busy) pairingForm(state.paired && !state.reconnect);
  }

  await loadStatus();
}
