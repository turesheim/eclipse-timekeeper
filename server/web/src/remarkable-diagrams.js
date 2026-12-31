import {button, link, node} from './account-ui.js';
import {t} from './i18n.js';
import {icon} from './icons.js';
import {noteTitle} from './note-title.js';

const message = (key, values) => t('remarkable.diagram_' + key, values);
const fence = /^ {0,3}(?:`{3,}|~{3,})[ \t]*(?:mermaid|plantuml)[ \t]*\r?$/m;

function description(item) {
  const language = item.language === 'plantuml' ? 'PlantUML' : 'Mermaid';
  return item.line ? message('line', {language,line:item.line}) : message('page', {language,page:item.page});
}

function picture(content, title, overlay) {
  const frame = node('figure', undefined, 'mb-0');
  const caption = node('figcaption', title, 'small fw-semibold mb-1');
  const layers = node('div', undefined, 'remarkable-layers');
  const image = node('img');
  image.src = 'data:image/png;base64,' + content;
  image.alt = title;
  layers.append(image);
  if (overlay) {
    const ink = node('img');
    ink.src = 'data:image/png;base64,' + overlay;
    ink.alt = message('handwriting');
    layers.append(ink);
  }
  frame.append(caption, layers);
  return {frame,caption,ink:layers.children[1]};
}

function source(text, label) {
  const code = node('pre', text, 'remarkable-text');
  code.tabIndex = 0;
  code.setAttribute('role', 'region');
  code.setAttribute('aria-label', label);
  return code;
}

function display(host, item) {
  const choices = node('div', undefined, 'remarkable-views gap-1 mb-3');
  choices.setAttribute('role', 'group');
  choices.setAttribute('aria-label', message('view'));
  const images = node('div', undefined, 'remarkable-drawings');
  const current = item.diagram && picture(item.diagram, message('current'), !item.previous && item.ink);
  const previous = item.previous && picture(item.previous, message('previous'), item.ink);
  const text = source(item.source ?? item.previousSource, message('source'));
  const notice = node('p', undefined, 'hint mb-2');
  const controls = new Map();
  const pair = previous || current;
  if (current) images.append(current.frame);
  if (previous) images.append(previous.frame);

  // Switch visibility only. The original image and its matching ink share a single pixel grid.
  function choose(mode) {
    const annotated = mode === 'annotated', code = mode === 'source';
    for (const [name, control] of controls) {
      control.setAttribute('aria-pressed', String(name === mode));
      control.classList.toggle('btn-primary', name === mode);
      control.classList.toggle('btn-outline-secondary', name !== mode);
    }
    images.hidden = code;
    text.hidden = !code;
    if (current) {
      current.frame.hidden = mode === 'previous';
      current.caption.hidden = !(previous && annotated);
    }
    if (previous) previous.frame.hidden = mode === 'clean';
    if (pair?.ink) pair.ink.hidden = !annotated;
    const hint = item.retained ? 'retained' : previous && annotated ? 'older_ink'
      : !item.source ? 'unmatched' : mode === 'previous' ? 'older' : null;
    notice.textContent = hint ? message(hint) : '';
    notice.hidden = !hint;
  }

  for (const [mode, enabled] of [['clean', current], ['annotated', pair?.ink], ['source', true], ['previous', previous]]) {
    if (!enabled) continue;
    const control = button(message(mode), () => choose(mode), 'btn btn-sm');
    choices.append(control);
    controls.set(mode, control);
  }
  host.replaceChildren(choices, notice);
  if (item.unavailable) host.append(node('p', message('unavailable'), 'alert alert-warning py-2'));
  host.append(images, text);
  if (item.previousSource && item.source && item.source !== item.previousSource) {
    const details = node('details', undefined, 'mt-3');
    details.append(node('summary', message('previous_source')), source(item.previousSource, message('previous_source')));
    host.append(details);
  }
  choose(pair?.ink ? 'annotated' : current ? 'clean' : previous ? 'previous' : 'source');
}

function show(body, data, id) {
  const items = data.figures;
  body.replaceChildren();
  if (data.restored) body.append(node('p', message('restored'), 'hint'));
  if (data.limited) body.append(node('p', message('limited'), 'alert alert-warning py-2'));
  if (items.length) {
    const host = node('div');
    if (items.length > 1) {
      const select = node('select', undefined, 'form-select mb-3');
      select.setAttribute('aria-label', message('select'));
      for (const item of items) select.append(node('option', description(item)));
      select.addEventListener('change', () => display(host, items[select.selectedIndex]));
      body.append(select);
    } else body.append(node('p', description(items[0]), 'hint mb-2'));
    body.append(host);
    display(host, items[0]);
  } else if (!data.limited) body.append(node('p', message('empty'), 'hint'));
  if (data.review) {
    const compare = link(message('compare'), '#account/remarkable/review/' + encodeURIComponent(id),
      'btn btn-outline-secondary mt-3');
    compare.prepend(icon('remarkable'), ' ');
    body.append(compare);
  }
}

/** Preview the saved note even when restored, paused or read-only. No pairing or sync action is needed. */
export function diagramAction(view, action) {
  const open = action(message('open'), () => void preview(), 'remarkable');
  open.hidden = true;
  view.documentTools.append(open);
  let active, saved, available = false;

  function controls(id) {
    if (view.original !== saved) {
      saved = view.original;
      available = fence.test(saved || '');
    }
    open.hidden = !id || !available;
    open.disabled = open.hidden || !view.note.etag || view.busy || view.saving || view.titleSaving
      || view.stale || view.dirty() || view.titleDirty();
    if (active && (active.id !== id || active.session !== view.session || active.generation !== view.generation
        || active.etag !== view.note?.etag || open.disabled)) {
      active.dialog.close();
      active.controller.abort();
      active = null;
    }
  }

  async function preview() {
    if (open.hidden || open.disabled || active) return;
    const {id,etag} = view.note;
    const session = view.session;
    const dialog = node('dialog', undefined, 'app-dialog remarkable-diagrams');
    const header = node('div', undefined, 'd-flex align-items-start justify-content-between gap-2 mb-2');
    const title = node('h2', message('title', {name:noteTitle(view.note)}), 'h4 mb-0');
    title.prepend(icon('remarkable'), ' ');
    title.id = 'diagrams-' + id;
    dialog.setAttribute('aria-labelledby', title.id);
    const close = button('', () => dialog.close(), 'btn-close');
    close.setAttribute('aria-label', t('ui.close'));
    header.append(title, close);
    const body = node('div');
    const pending = node('p', t('remarkable.busy'), 'hint');
    pending.setAttribute('role', 'status');
    body.append(pending);
    dialog.append(header, body);
    const controller = new AbortController();
    const target = active = {id,etag,session,dialog,controller,generation:view.generation};
    dialog.addEventListener('close', () => {
      controller.abort();
      dialog.remove();
      if (active === target) {
        active = null;
        view.markdown.actionsTrigger.focus();
      }
    }, {once:true});
    view.editor.append(dialog);
    dialog.showModal();
    close.focus();
    try {
      const {data} = await session.request('/remarkable/diagrams/' + encodeURIComponent(id), {etag,signal:controller.signal});
      if (active === target && dialog.open) show(body, data, id);
    } catch (error) {
      if (active !== target || !dialog.open) return;
      const failure = node('p', message(error.status === 412 ? 'stale' : 'failed'), 'alert alert-warning');
      failure.setAttribute('role', 'alert');
      body.replaceChildren(failure);
    }
  }
  return controls;
}
