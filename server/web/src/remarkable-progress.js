import {button, link, node} from './account-ui.js';
import {dateTimeFormat, numberFormat} from './formatters.js';
import {getLocale, t} from './i18n.js';
import {icon} from './icons.js';

const resource = '/remarkable/sync';
const message = (key, values) => t('remarkable.' + key, values);
const phases = {
  NOT_SELECTED:'none', PAUSED:'paused', UNAVAILABLE:'off', SYNCING:'running',
  RETRYING:'retry', ATTENTION:'attention', QUEUED:'queued', UP_TO_DATE:'current'
};
const problems = {
  UNSUPPORTED:'sync_format', INCOMPLETE:'sync_incomplete', UNSAFE:'sync_unsafe', STALE:'sync_stale_pass',
  UNCERTAIN:'sync_unconfirmed', RECONNECT:'expired'
};
const reasons = {
  LOCAL_DELETED:'trash', DELETE_REVIEW:'deleted', MISSING:'missing', MOVED:'moved', EXCLUDED_CHILD:'excluded_child',
  QUOTA:'quota', UNRESOLVED:'verify', DIVERGED:'verify', OVERLAP:'overlap',
  STALE_BASE:'structure', STRUCTURE:'structure', LAYOUT:'layout', ATTACHMENT:'attachment', INCOMPLETE:'incomplete'
};

function reviewItem(item) {
  const row = node('li', undefined, 'remarkable-problem');
  const body = node('div');
  const reason = reasons[item.reason] || 'unsupported';
  body.append(node('strong', item.name), node('p', message('review_' + reason), 'hint mb-0'));
  row.append(icon(item.folder ? 'folder' : 'file-text'), body);
  if (item.entryId && item.reason !== 'LOCAL_DELETED') {
    const path = item.comparison ? 'review' : 'selection';
    const action = link(message(item.comparison ? 'compare' : 'review_choice'),
      '#account/remarkable/' + path + '/' + encodeURIComponent(item.entryId), 'btn btn-sm btn-outline-secondary');
    action.setAttribute('aria-label', message(item.comparison ? 'compare_named' : 'review_named', {name:item.name}));
    row.append(action);
  }
  return row;
}

export function syncSwitch(key) {
  const label = node('label', undefined, 'form-check form-switch form-check-inline py-2');
  const input = node('input', undefined, 'form-check-input');
  input.type = 'checkbox';
  input.setAttribute('role', 'switch');
  label.append(input, node('span', message(key), 'form-check-label'));
  return {label, input};
}

/** Keep refresh independent from the one-time code form. Only an explicit click may request work. */
export function remarkableProgress(view, parent, timeZone, {
  automatic, allowToggle = false, blocked = () => false, onSelection, onDisconnect
} = {}) {
  const panel = node('div', undefined, 'remarkable-progress');
  const toggle = syncSwitch('sync_enabled');
  if (allowToggle && view.canWrite) {
    panel.append(toggle.label);
    toggle.input.addEventListener('change', () => run('toggle'));
  }
  const phase = node('h3', message('loading'), 'h5 mb-0');
  const details = node('div');
  const live = node('div');
  live.setAttribute('aria-live', 'polite');
  live.append(phase, details);
  const notice = node('p', undefined, 'alert alert-warning my-2');
  notice.hidden = true;
  notice.setAttribute('role', 'alert');
  const list = node('ul', undefined, 'list-unstyled mb-0');
  const more = button(message('more_issues'), () => run('more'), 'btn btn-link p-0 my-2');
  more.hidden = true;
  const actions = node('div', undefined, 'd-flex flex-wrap gap-2 mt-3');
  const sync = button(message('sync_now'), () => run('sync'), 'btn btn-primary');
  sync.prepend(icon('refresh'), ' ');
  const refresh = button(message('refresh'), () => run('refresh'));
  if (view.canWrite) actions.append(sync);
  actions.append(refresh);
  panel.append(live, notice, list, more, actions);
  parent.append(panel);
  const when = value => dateTimeFormat(getLocale(), {timeZone, dateStyle:'medium', timeStyle:'short'}).format(new Date(value));
  const count = value => numberFormat(getLocale()).format(value);
  let current, timer, pending = false, closed = false;
  const valid = () => !closed && view.valid() && panel.isConnected;

  function controls() {
    sync.hidden = !current || ['NOT_SELECTED','UNAVAILABLE'].includes(current.data.phase);
    sync.disabled = pending || blocked() || !current?.data.canRequest;
    toggle.label.hidden = sync.hidden;
    if (!pending) toggle.input.checked = !!current && current.data.phase !== 'PAUSED';
    toggle.input.disabled = pending || blocked() || !current?.data.selectionRevision;
    refresh.disabled = more.disabled = pending;
    panel.setAttribute('aria-busy', String(pending));
  }

  function run(action) {
    const write = action === 'sync' || action === 'toggle';
    if (action === 'toggle' && (toggle.input.disabled || toggle.label.hidden || view.busy || view.uncertain || blocked()))
      return controls();
    if (pending || !valid() || (write && (!view.canWrite || blocked()))) return;
    if (action === 'sync' && (sync.disabled || !automatic && !window.confirm(message('confirm_sync')))) return;
    void view.run(() => load(action), {write});
  }

  async function toggleSelection() {
    // Progress and selection have different validators. Never apply an old click to a new selection.
    const selection = '/remarkable/selection';
    const {data,etag} = await view.session.request(selection + '?limit=1');
    if (!valid() || blocked()) return;
    if (!etag || data.selectionRevision !== current.data.selectionRevision || data.paused !== (current.data.phase === 'PAUSED')) {
      notice.textContent = message('sync_stale');
      notice.hidden = false;
      return;
    }
    // Omit automatic so a manual selection stays manual, including after an instance restore.
    const {included,excluded,paused} = data;
    await view.session.request(selection, {method:'PUT',etag,body:{included,excluded,paused:!paused}});
  }

  function render(result, append) {
    current = result;
    const data = result.data;
    automatic = data.automaticWrites ?? automatic;
    onSelection?.(data.selectionRevision);
    const key = phases[data.phase] || 'off';
    const ready = !automatic && key === 'queued' && data.canRequest;
    const interrupted = !automatic && data.problem && data.problem !== 'RATE_LIMITED' && (ready || key === 'retry');
    const issue = interrupted || key === 'attention' || key === 'retry';
    const glyph = issue ? 'warning' : key === 'current' ? 'check' : key === 'running' ? 'refresh' : 'clock';
    const heading = interrupted ? 'interrupted' : ready ? 'ready' : key;
    phase.replaceChildren(icon(glyph), ' ', message('progress_' + heading));
    phase.classList.toggle('text-warning-emphasis', issue);
    details.replaceChildren();
    const line = text => details.append(node('p', text, 'mt-2 mb-0'));
    if (interrupted) line(message(problems[data.problem] || 'sync_failed'));
    if (data.queued || data.review) line(message('progress_count', {queued:count(data.queued), review:count(data.review)}));
    if (data.blocked) line(message('progress_blocked', {total:count(data.blocked)}));
    if (data.lastSuccess) line(message('progress_last', {when:when(data.lastSuccess)}));
    if (data.retryAt) line(message(data.problem === 'RATE_LIMITED' ? 'progress_limited' : 'progress_later',
      {when:when(data.retryAt)}));
    if (!append) list.replaceChildren();
    const first = list.childElementCount;
    list.append(...data.issues.map(reviewItem));
    more.hidden = data.nextOffset == null;
    if (append && list.children[first]) {
      const item = list.children[first];
      item.tabIndex = -1;
      item.focus();
    }
    const inProgress = key === 'running' || key === 'retry'
      || (key === 'queued' || key === 'attention') && !data.canRequest;
    if (!append && (inProgress || automatic && key === 'queued')) {
      const wait = data.retryAt ? Math.max(5000, Math.min(60000, Date.parse(data.retryAt) - Date.now())) : 5000;
      timer = setTimeout(function poll() {
        if (!valid()) return;
        if (document.hidden || view.busy || blocked() || list.contains(document.activeElement)) {
          timer = setTimeout(poll, wait);
        } else run('refresh');
      }, wait);
    }
  }

  async function load(action) {
    clearTimeout(timer);
    pending = true;
    controls();
    notice.hidden = true;
    const append = action === 'more';
    const syncNow = action === 'sync';
    const write = syncNow || action === 'toggle';
    const path = append ? resource + '?offset=' + current.data.nextOffset : resource;
    const options = syncNow ? {method:'POST',etag:current.etag} : append ? {etag:current.etag} : {};
    try {
      if (!timeZone) timeZone = (await view.session.request('/me')).data.zoneId;
      if (action === 'toggle') await toggleSelection();
      if (!valid()) return;
      const result = await view.session.request(path, options);
      if (valid()) render(result, append);
    } catch (error) {
      if (!valid()) return;
      if (error.status === 401) { view.signOut(error.message); return; }
      const stale = error.status === 412;
      const unknown = write && error.uncertain;
      const rejected = error.code === 'REMARKABLE_RECONNECT';
      notice.textContent = message(rejected ? 'expired' : unknown ? 'sync_unknown' : stale ? 'sync_stale'
        : error.status === 409 ? 'selection_connection' : action === 'toggle' ? 'selection_error' : 'progress_error');
      notice.hidden = false;
      current = undefined;
      more.hidden = true;
      list.replaceChildren();
      details.replaceChildren();
      phase.textContent = message('progress_unavailable');
      if (rejected || error.code === 'REMARKABLE_NOT_PAIRED') await onDisconnect?.();
      // Reconcile an ambiguous command by reading once. Do not submit it again.
      if (stale || unknown) {
        try {
          const result = await view.session.request(resource);
          if (valid()) render(result, false);
        } catch (readError) {
          if (valid() && readError.status === 401) view.signOut(readError.message);
        }
      }
    } finally {
      if (valid()) { pending = false; controls(); }
    }
  }

  function close() {
    closed = true;
    clearTimeout(timer);
    view.cleanup.delete(close);
    panel.remove();
  }

  view.cleanup.add(close);
  void load('refresh');
  return {controls, close};
}
