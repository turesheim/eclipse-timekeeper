import {button, link, node, section} from './account-ui.js';
import {t} from './i18n.js';
import {icon} from './icons.js';
import {noteIcon} from './note-presentation.js';
import {remarkableProgress} from './remarkable-progress.js';

const resource = '/remarkable/selection';
const account = '#account/remarkable';
const message = key => t('remarkable.' + key);
const label = (key, name) => t('remarkable.' + key, {name});

export async function renderRemarkableSelection(view, entryId) {
  const card = section(view, message('choose'));
  card.classList.add('remarkable-selection');
  const back = link(message('connection'), account, 'link-body-emphasis');
  back.prepend(icon('left'), ' ');
  const intro = node('p', message('scope_help'), 'mt-3 mb-2');
  const boundary = node('p', message('no_transfer'), 'remarkable-limit');
  boundary.prepend(icon('shield-check'));
  const feedback = node('p', message('loading'));
  feedback.setAttribute('role', 'status');
  feedback.tabIndex = -1;
  const form = node('form');
  const browser = node('div', undefined, 'remarkable-browser');
  const summary = node('p', undefined, 'hint mb-0');
  const automatic = node('input', undefined, 'form-check-input');
  automatic.type = 'checkbox';
  const automaticLabel = node('label', undefined, 'form-check d-flex align-items-start gap-2');
  automaticLabel.append(automatic, node('span', message('automatic')));
  const pause = node('input', undefined, 'form-check-input');
  pause.type = 'checkbox';
  const pauseLabel = node('label', undefined, 'form-check d-flex align-items-start gap-2');
  pauseLabel.append(pause, node('span', message('pause')));
  const save = node('button', message('save'), 'btn btn-primary');
  save.type = 'submit';
  const reset = button(message('discard'), () => void refresh());
  const actions = node('div', undefined, 'd-flex flex-wrap align-items-center gap-2 mt-3');
  if (view.canWrite) actions.append(save, reset);
  form.append(browser, automaticLabel, pauseLabel, summary, actions);
  form.hidden = true;
  card.append(back, intro, boundary, feedback, form);
  let tag, initial, included, excluded, page, progress, busy = false, stale = false;
  let previous = [], offset = 0;
  const valid = () => view.valid() && card.isConnected;
  const changed = () => initial && (pause.checked !== initial.paused || automatic.checked !== initial.automaticWrites
    || [included, excluded].some((rules, i) => {
      const ids = i ? initial.excluded : initial.included;
      return ids.length !== rules.size || ids.some(id => !rules.has(id));
    }));

  function controls() {
    if (!initial) return;
    const dirty = changed();
    if (dirty) view.dirty.add(form);
    else view.clean(form);
    for (const control of browser.querySelectorAll('button,input')) {
      control.disabled = busy || stale || (!view.canWrite && !control.dataset.browse);
    }
    automatic.disabled = pause.disabled = !view.canWrite || busy || stale;
    reset.disabled = busy || (!dirty && !stale);
    reset.textContent = stale ? message('reload_selection') : message('discard');
    save.disabled = busy || stale || !dirty || included.size > 2048 || excluded.size > 2048;
    progress?.controls();
    summary.textContent = t('remarkable.rule_count', {included:included.size, excluded:excluded.size});
    if (included.size > 2048 || excluded.size > 2048) summary.textContent += ' ' + message('too_many');
  }

  function notice(text, error = false) {
    feedback.className = error ? 'alert alert-warning' : 'hint';
    feedback.setAttribute('role', error ? 'alert' : 'status');
    feedback.textContent = text;
    feedback.hidden = !text;
    if (text) feedback.focus();
  }

  async function request(query, {fresh = false, write = false, history = [], start = 0} = {}) {
    if (busy || !valid()) return;
    busy = true;
    controls();
    try {
      const options = fresh ? {} : {etag:tag};
      if (write) Object.assign(options, {method:'PUT', body:{
        included:[...included], excluded:[...excluded], paused:pause.checked,
        ...(initial.automaticAvailable ? {automatic:automatic.checked} : {})
      }});
      const reply = await view.session.request(resource + query, options);
      if (!valid()) return;
      if (fresh || write) {
        tag = reply.etag;
        initial = reply.data;
        included = new Set(initial.included);
        excluded = new Set(initial.excluded);
        pause.checked = initial.paused;
        automaticLabel.hidden = !initial.automaticAvailable;
        automatic.checked = initial.automaticWrites;
        stale = false;
        progress?.close();
        describeMode();
        if (initial.included.length || entryId) {
          progress = remarkableProgress(view, card, null, {
            automatic:initial.automaticWrites, blocked:() => busy || stale || changed(),
            onSelection(revision) {
              if (!view.canWrite || stale || revision === initial.selectionRevision) return;
              stale = true;
              controls();
              notice(message('selection_stale'), true);
            }
          });
        }
      }
      page = reply.data;
      offset = start;
      previous = history;
      // The save response is a root page. Do not confuse it with the entry that launched the editor.
      paint();
      form.hidden = false;
      notice(write ? message(initial.automaticWrites ? 'rules_saved' : 'selection_saved') : '');
      if (!fresh && !write) browser.querySelector('nav').focus();
    } catch (error) {
      if (!valid()) return;
      if (error.status === 401) throw error;
      stale = [403, 404, 409, 412].includes(error.status) || !!error.uncertain;
      const key = error.uncertain ? 'selection_uncertain' : error.status === 412 ? 'selection_stale'
        : error.status === 404 ? 'selection_missing' : [403,409].includes(error.status) ? 'selection_connection'
        : 'selection_error';
      notice(message(key), true);
      if (!initial || (!view.canWrite && stale)) {
        const retry = button(message('reload_selection'), () => void refresh());
        feedback.append(' ', retry);
      }
    } finally {
      if (valid()) { busy = false; controls(); }
    }
  }

  function refresh() {
    if (busy || (changed() && !window.confirm(t('ui.discard_unsaved_account_changes')))) return;
    return view.run(() => request('', {fresh:true}));
  }

  function browse(title, parentId, start = 0, history = [], className = 'btn btn-link p-0') {
    const control = button(title, () => {
      const query = new URLSearchParams();
      if (parentId) query.set('parentId', parentId);
      if (start) query.set('offset', start);
      void view.run(() => request(query.size ? '?' + query : '', {start, history}));
    }, className);
    control.dataset.browse = 'true';
    return control;
  }

  function option(item, inherited) {
    const row = node('li', undefined, 'remarkable-choice');
    const check = node('input', undefined, 'form-check-input');
    check.type = 'checkbox';
    check.id = 'scope-' + item.id;
    check.setAttribute('aria-label', label('include', item.name));
    const folder = item.kind === 'FOLDER';
    const name = folder ? browse(item.name, item.id, 0, [], 'btn btn-link text-start p-0') : node('label', item.name);
    if (folder) name.setAttribute('aria-label', label('open_folder', item.name));
    else name.htmlFor = check.id;
    const body = node('div', undefined, 'remarkable-choice-name');
    const reason = node('span', undefined, 'hint');
    reason.id = 'rule-' + item.id;
    check.setAttribute('aria-describedby', reason.id);
    body.append(name, reason);
    row.append(check, icon(noteIcon(item)), body);
    const override = button('', () => {
      if (included.has(item.id) || excluded.has(item.id)) setRule(inherited);
      else setRule(true, true);
    }, 'btn btn-sm btn-outline-secondary');
    if (view.canWrite) row.append(override);

    function reflect() {
      const yes = included.has(item.id), no = excluded.has(item.id);
      check.checked = yes || (inherited && !no);
      reason.textContent = message(yes ? 'explicit' : no ? 'excluded' : inherited ? 'inherited' : 'unselected');
      if (folder && check.checked) reason.textContent += '. ' + message('future');
      override.hidden = !yes && !no && !inherited;
      const action = yes || no ? 'follow' : 'pin';
      override.textContent = message(action);
      override.setAttribute('aria-label', label(action + '_name', item.name));
    }

    function setRule(value, pin = false) {
      included.delete(item.id);
      excluded.delete(item.id);
      if (pin || value !== inherited) (value ? included : excluded).add(item.id);
      reflect();
      notice('');
      controls();
    }

    check.addEventListener('change', () => setRule(check.checked));
    reflect();
    return row;
  }

  function paint() {
    const trail = node('nav', undefined, 'remarkable-trail');
    trail.tabIndex = -1;
    trail.setAttribute('aria-label', message('path'));
    trail.append(browse(t('notes.title'), null));
    let inherited = false;
    for (const folder of page.ancestors) {
      trail.append(icon('right'), browse(folder.name, folder.id));
      inherited = included.has(folder.id) || (inherited && !excluded.has(folder.id));
    }
    const directory = page.ancestors.at(-1);
    browser.replaceChildren(trail);
    const list = node('ul', undefined, 'list-unstyled mb-0');
    for (const item of page.items) list.append(option(item, inherited));
    browser.append(list);
    if (!page.items.length) browser.append(node('p', message('empty'), 'py-3 hint'));
    const navigation = node('div', undefined, 'd-flex gap-2 mt-2');
    if (previous.length) navigation.append(browse(message('previous'), directory?.id, previous.at(-1),
      previous.slice(0,-1), 'btn btn-outline-secondary'));
    if (page.nextOffset != null) navigation.append(browse(message('next'), directory?.id, page.nextOffset,
      [...previous,offset], 'btn btn-outline-secondary'));
    if (navigation.childElementCount) browser.append(navigation);
  }

  function describeMode() {
    const key = pause.checked ? 'progress_paused' : automatic.checked ? 'transfers' : 'no_transfer';
    boundary.replaceChildren(icon('shield-check'), message(key));
  }

  for (const box of [automatic,pause]) box.addEventListener('change', () => {
    describeMode();
    notice('');
    controls();
  });
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (!view.canWrite || save.disabled) return;
    void view.run(() => request('', {write:true}), {write:true});
  });
  await request(entryId ? '?entryId=' + encodeURIComponent(entryId) : '', {fresh:true});
}
