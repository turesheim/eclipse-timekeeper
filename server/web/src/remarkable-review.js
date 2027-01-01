import {button, link, node, section} from './account-ui.js';
import {t} from './i18n.js';
import {icon} from './icons.js';
import {mergePlan, mergedText} from './remarkable-diff.js';
import {reviewDiff} from './remarkable-review-diff.js';

const message = (key, values) => t('remarkable.' + key, values);
const options = {LOCAL:'use_local', CLOUD:'use_cloud', MERGE:'combine', BOTH:'keep_both'};
const graphicChanges = {PAGE:'graphic_page', MISSING:'graphic_missing', IMAGE:'graphic_image', PLACEMENT:'graphic_placement'};

function source(label, value) {
  const group = node('div');
  const heading = node('h3', message(label), 'h5');
  const text = value == null ? node('p', message('no_text'), 'hint') : node('pre', value, 'remarkable-text');
  text.tabIndex = 0;
  text.setAttribute('role', 'region');
  text.setAttribute('aria-label', heading.textContent);
  group.append(heading, text);
  return group;
}

function previews(label, layout, index) {
  const column = node('div');
  const local = label === 'local_graphic';
  column.append(node('h4', message(label), 'h6'));
  if (index >= layout.pages) column.append(node('p', message('no_page'), 'hint'));
  else if (!layout.panels.length && !layout.unavailable) column.append(node('p', message('no_graphics'), 'hint'));
  for (const data of layout.panels) {
    const image = node('img');
    image.src = 'data:image/png;base64,' + data;
    image.alt = local ? message('local_graphic_alt', {page:index + 1})
      : message('panel_alt', {name:message(label),page:index + 1});
    column.append(image);
  }
  if (layout.unavailable) column.append(node('p', message(local ? 'local_graphic_issue' : 'preview_issue'), 'hint'));
  return column;
}

export async function renderRemarkableReview(view, entryId) {
  const resource = '/remarkable/reviews/' + encodeURIComponent(entryId);
  const card = section(view, message('compare'));
  card.classList.add('remarkable-review');
  const back = link(message('connection'), '#account/remarkable', 'link-body-emphasis');
  back.prepend(icon('left'), ' ');
  const feedback = node('p', message('loading'), 'mt-3');
  feedback.setAttribute('role','status');
  feedback.tabIndex = -1;
  const content = node('div');
  const refresh = button(message('reload_comparison'), () => void view.run(() => load()));
  const form = node('form');
  const choices = node('fieldset');
  const bothHelp = node('p', message('both_help'), 'hint');
  const stopHelp = node('p', message('local_resolution_help'), 'alert alert-warning');
  const submit = node('button', message('resolve'), 'btn btn-primary');
  submit.type = 'submit';
  const draftBox = node('div', undefined, 'mb-3');
  const draft = node('textarea', undefined, 'form-control font-monospace');
  draft.id = 'remarkable-draft';
  draft.rows = 9;
  draft.maxLength = 4194304;
  const label = node('label', message('combined_text'), 'form-label');
  label.htmlFor = draft.id;
  const restart = button(message('restart_diff'), () => {
    if (!window.confirm(t('ui.discard_unsaved_account_changes'))) return;
    manual = false;
    const keepFigures = current.data.reason === 'LAYOUT' && current.data.canUseCloud;
    for (const hunk of plan.hunks) hunk.choice = keepFigures ? null : hunk.suggested;
    changed = false;
    draft.value = mergedText(plan);
    rejected = false;
    controls();
    comparison.diff.querySelector('button')?.focus();
  }, 'btn btn-outline-secondary btn-sm');
  draftBox.append(label, draft, node('p', message('combine_help'), 'hint'), restart);
  form.append(choices, draftBox, submit);
  form.hidden = true;
  refresh.hidden = true;
  card.append(back, feedback, content, form, refresh);
  let current, busy = false, changed = false, choice = '', done = false;
  let plan, comparison, manual = false, rejected = false;
  const valid = () => view.valid() && card.isConnected;

  function notice(text, error = false) {
    feedback.className = error ? 'alert alert-warning mt-3' : 'mt-3 hint';
    feedback.setAttribute('role', error ? 'alert' : 'status');
    feedback.textContent = text;
    feedback.hidden = !text;
    if (text) feedback.focus();
  }

  function savesLocally() {
    if (!choice || choice === 'BOTH' || !current) return false;
    return rejected || (choice === 'LOCAL' ? !current.data.canUseLocal : !current.data.canUseCloud);
  }

  function controls() {
    const online = current?.data.online;
    const localOnly = savesLocally();
    const separate = choice === 'BOTH';
    const merging = !choice || choice === 'MERGE';
    for (const control of content.querySelectorAll('button')) control.disabled = busy || !current;
    refresh.disabled = busy;
    refresh.hidden = done;
    choices.disabled = busy || !online;
    // Keep a stale draft visible for recovery, but set it aside while a different decision is selected.
    draftBox.hidden = !merging || (!choice && !changed);
    draft.readOnly = busy || choice !== 'MERGE' || !online;
    restart.hidden = !manual || !comparison || draft.readOnly;
    let decision = '';
    if (!merging) {
      decision = separate || localOnly ? message(options[choice])
        : message('whole_diff', {app:message(choice === 'LOCAL' ? 'local_text' : 'cloud_text')});
    }
    comparison?.update({manual,locked:busy || !online,decision});
    const incomplete = !manual && plan?.hunks.some(hunk => !hunk.choice);
    submit.disabled = busy || !choice || !online || (choice === 'MERGE' && incomplete);
    submit.textContent = message(separate ? 'save_separate' : localOnly ? 'resolve_locally' : 'resolve');
    bothHelp.hidden = !separate;
    stopHelp.hidden = !localOnly;
    if (localOnly || separate) submit.setAttribute('aria-describedby', separate ? bothHelp.id : stopHelp.id);
    else submit.removeAttribute('aria-describedby');
    if (changed && !done) view.dirty.add(form);
    else view.clean(form);
  }

  const canMerge = data => data.cloud != null && data.local != null;

  function pick(hunk, value) {
    if (!valid() || busy || manual || !current?.data.online || !view.canWrite || !canMerge(current.data)) return;
    rejected = false;
    hunk.choice = value;
    draft.value = mergedText(plan);
    changed = true;
    choice = 'MERGE';
    choices.querySelector('input[value="MERGE"]').checked = true;
    controls();
  }

  function decisions(data) {
    choices.replaceChildren(node('legend', message('choose_version'), 'h5'));
    choice = '';
    rejected = false;
    for (const [value, key] of Object.entries(options)) {
      const available = value === 'LOCAL' ? data.local != null : value === 'CLOUD' ? data.cloud != null && data.local != null
        : value === 'MERGE' ? canMerge(data) : data.online;
      const row = node('label', undefined, 'form-check mb-2');
      const radio = node('input', undefined, 'form-check-input');
      radio.type = 'radio';
      radio.name = 'decision';
      radio.value = value;
      radio.disabled = !available;
      radio.addEventListener('change', () => {
        choice = value;
        rejected = false;
        controls();
        if (value === 'MERGE') draft.focus();
      });
      const labelKey = value === 'LOCAL' && data.canUseLocal ? 'use_local_both'
        : value === 'CLOUD' && data.canUseCloud ? 'use_cloud_both' : key;
      row.append(radio, node('span', message(labelKey), 'form-check-label'));
      choices.append(row);
    }
    bothHelp.id = 'remarkable-separate-help';
    stopHelp.id = 'remarkable-local-resolution-help';
    choices.append(bothHelp, stopHelp);
    if (!changed) draft.value = plan ? mergedText(plan) : data.local ?? '';
    form.hidden = false;
  }

  function paint(result, pageOnly = false) {
    current = result;
    const data = result.data;
    card.querySelector('h2').textContent = message('compare_named', {name:data.name});
    const keepFigures = data.reason === 'LAYOUT' && data.canUseCloud;
    const detached = Number.isInteger(data.detachedPage) && data.detachedPage >= 0 && data.detachedPage < data.cloudLayout.pages;
    const intro = detached ? message('review_detached', {page:data.detachedPage + 1})
      : message(keepFigures ? 'review_keep_graphics' : data.reason === 'LAYOUT' ? 'review_layout' :
        data.reason === 'OVERLAP' ? 'review_overlap' : 'review_structure');
    const columns = node('div', undefined, 'remarkable-sources');
    columns.append(source('common_text', data.common), source('local_text', data.local), source('cloud_text', data.cloud));
    const explanation = node('p', intro, detached ? 'alert alert-warning mt-3' : 'mt-3');
    if (detached && data.page !== data.detachedPage) {
      explanation.append(' ', button(message('page_number',{page:data.detachedPage + 1,total:data.cloudLayout.pages}),
        () => void view.run(() => load(data.detachedPage)), 'btn btn-sm btn-outline-secondary'));
    }
    content.replaceChildren(explanation);
    if (!pageOnly) {
      // Reloading a different comparison never replays a choice or overwrites the previous draft.
      manual = changed;
      plan = mergePlan(data);
      // A one-sided local change can be the very edit that invalidated the annotated drawing.
      if (keepFigures && plan) for (const hunk of plan.hunks) hunk.choice = null;
      comparison = plan?.hunks.length ? reviewDiff(plan, view.canWrite && data.online && canMerge(data) ? pick : null) : null;
    }
    if (comparison) {
      const complete = node('details', undefined, 'my-3');
      complete.open = manual;
      complete.append(node('summary', message('full_versions')), columns);
      content.append(comparison.diff, complete);
    } else {
      if (!plan && canMerge(data)) content.append(node('p', message('manual_only'), 'hint'));
      content.append(columns);
    }
    if (data.updated) content.append(node('p', message('copies_changed'), 'hint'));
    const index = data.page;
    const total = Math.max(data.originalLayout.pages, data.cloudLayout.pages);
    const displays = [data.originalLayout,data.cloudLayout];
    if (data.localLayout || total > 1 || displays.some(layout => layout.panels.length || layout.unavailable) || data.reason === 'LAYOUT') {
      const layout = node('div', undefined, 'remarkable-layout');
      const title = node('h3', message('page_number',{page:index + 1,total}), 'h5');
      title.tabIndex = -1;
      const navigation = node('div', undefined, 'd-flex flex-wrap gap-2 align-items-center mb-2');
      navigation.append(title);
      for (const [offset, key] of [[-1, 'previous_page'],[1, 'next_page']]) {
        const next = index + offset;
        if (next >= 0 && next < total) navigation.append(button(message(key),
          () => void view.run(() => load(next)), 'btn btn-sm btn-outline-secondary'));
      }
      const panels = node('div', undefined, 'remarkable-sources');
      panels.append(previews('common_text', displays[0], index));
      if (data.localLayout) panels.append(previews('local_graphic', data.localLayout, index));
      panels.append(previews('cloud_text', displays[1], index));
      layout.append(navigation);
      if (data.graphicChanges?.length) {
        const changes = node('div', undefined, 'd-flex flex-wrap gap-2 mb-2');
        for (const {page,kind} of data.graphicChanges) {
          if (!Object.hasOwn(graphicChanges,kind)) continue;
          const text = message(graphicChanges[kind]);
          if (page === index) {
            const summary = node('p', text, 'alert alert-warning mb-0 w-100');
            summary.id = 'remarkable-graphic-change';
            title.setAttribute('aria-describedby',summary.id);
            changes.prepend(summary);
          } else {
            changes.append(button(message('graphic_link',{page:page + 1,change:text}),
              () => void view.run(() => load(page)), 'btn btn-sm btn-outline-secondary text-start'));
          }
        }
        layout.append(changes);
      }
      layout.append(panels, node('p', message('preview_help'), 'hint'));
      content.append(layout);
      if (pageOnly) title.focus();
    }
    const downloads = node('div', undefined, 'd-flex flex-wrap gap-2 my-3');
    for (const copy of ['base','retained','cloud']) {
      if (copy === 'cloud' && !data.online) continue;
      const action = button(message('download_' + copy), () => void view.run(() => download(copy)),
        'btn btn-sm btn-outline-secondary');
      action.prepend(icon('download'), ' ');
      downloads.append(action);
    }
    content.append(downloads);
    if (!data.online) content.append(node('p', message('review_offline'), 'alert alert-warning'));
    if (view.canWrite && !pageOnly) decisions(data);
  }

  async function reconcile(error) {
    if (error.status === 401) throw error;
    const index = current?.data.page;
    const reason = error.uncertain ? 'decision_unknown'
      : current?.data.reason === 'LAYOUT' && !changed ? 'layout_stale' : 'decision_stale';
    current = undefined;
    choice = '';
    try {
      let fresh = await view.session.request(resource,{timeout:210000});
      if (!valid()) return;
      // Return to the graphic under review only after obtaining the new comparison validator.
      if (index > 0 && index < Math.max(fresh.data.originalLayout.pages, fresh.data.cloudLayout.pages)) {
        fresh = await view.session.request(resource + '?page=' + index,{etag:fresh.etag,timeout:210000});
        if (!valid()) return;
      }
      paint(fresh);
      notice(message(reason), true);
    } catch (failure) {
      if (!valid()) return;
      if (failure.status === 401) throw failure;
      content.replaceChildren();
      notice(message(error.uncertain ? 'decision_unknown' : 'comparison_missing'), true);
    }
  }

  async function load(page) {
    if (busy || !valid() || done) return;
    const paging = page != null;
    busy = true;
    controls();
    try {
      const result = await view.session.request(resource + (paging ? '?page=' + page : ''),
        {etag:paging ? current.etag : undefined,timeout:210000});
      if (!valid()) return;
      paint(result, paging);
      notice('');
    } catch (error) {
      if (!valid()) return;
      if (error.status === 401) throw error;
      if (error.status === 412) return await reconcile(error);
      current = undefined;
      content.replaceChildren();
      notice(message([403,404,409].includes(error.status) ? 'comparison_missing' : 'progress_error'), true);
    } finally {
      if (valid()) { busy = false; controls(); }
    }
  }

  async function download(copy) {
    if (!current || busy || !valid()) return;
    busy = true;
    controls();
    try {
      const result = await view.session.request(resource + '/archive?copy=' + copy,
        {etag:current.etag, binary:'application/octet-stream', timeout:210000});
      if (!valid()) return;
      const file = node('a');
      const url = URL.createObjectURL(result.data);
      file.href = url;
      file.download = 'notebook-' + copy + '.rmdoc';
      file.click();
      setTimeout(() => URL.revokeObjectURL(url),1000);
    } catch (error) {
      if (!valid()) return;
      if (error.status === 401) throw error;
      if (error.status === 412) return await reconcile(error);
      notice(message('download_failed'), true);
    } finally {
      if (valid()) { busy = false; controls(); }
    }
  }

  async function resolve() {
    if (!valid() || busy || !current || !choice || !view.canWrite || submit.disabled) return;
    if (changed && choice !== 'MERGE' && !window.confirm(t('ui.discard_unsaved_account_changes'))) return;
    const body = {choice};
    if (savesLocally()) body.localOnly = true;
    if (choice === 'MERGE') body.text = draft.value;
    busy = true;
    controls();
    try {
      const result = await view.session.request(resource, {method:'PUT',body,etag:current.etag,timeout:210000});
      if (!valid()) return;
      done = true;
      current = undefined;
      plan = comparison = undefined;
      draft.value = '';
      form.hidden = true;
      content.replaceChildren();
      notice(result.data.copyName ? message('saved_separate',{name:result.data.copyName})
        : message(result.data.stopped ? 'resolved_locally' : 'resolved'));
    } catch (error) {
      if (!valid()) return;
      if (error.status === 401) throw error;
      if (error.status === 412 || error.uncertain || [404,409].includes(error.status)) return await reconcile(error);
      const key = [413,507].includes(error.status) ? 'review_quota'
        : error.status !== 422 ? 'decision_error'
        : current?.data.reason === 'LAYOUT' && current.data.detachedPage == null ? 'graphics_merge_rejected' : 'merge_rejected';
      if (error.status === 422 && error.code === 'REMARKABLE_UNSAFE' && choice !== 'BOTH') rejected = true;
      notice(message(key), true);
    } finally {
      if (valid()) { busy = false; controls(); }
    }
  }

  draft.addEventListener('input', () => {
    rejected = false;
    manual = changed = true;
    controls();
  });
  form.addEventListener('submit', event => {
    event.preventDefault();
    void view.run(resolve,{write:true});
  });
  view.cleanup.add(() => { draft.value = ''; current = plan = comparison = undefined; });
  await load();
}
