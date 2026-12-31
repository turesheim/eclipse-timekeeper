import {t} from './i18n.js';
import {noteTitle} from './note-title.js';
import {diagramAction} from './remarkable-diagrams.js';

const resource = '/remarkable/selection';
const message = (key, values) => t('remarkable.' + key, values);
const kinds = new Set(['MARKDOWN', 'DAY', 'WEEK', 'EVENT']);

/** Keep note actions bound to the displayed document, including while an autosave is finishing. */
export function remarkableNote(view, action) {
  const sync = action(message('note_sync'), () => void change(sync), 'remarkable');
  const now = action(message('note_now'), () => void change(now), 'remarkable');
  const remove = action(message('note_remove'), () => void change(remove), 'remarkable');
  sync.hidden = now.hidden = remove.hidden = true;
  view.documentTools.append(sync, now, remove);
  const diagrams = diagramAction(view, action);
  const feedback = document.createElement('p');
  feedback.hidden = true;
  let current;

  function notice(key, error = false) {
    feedback.className = error ? 'alert alert-warning mb-0' : 'hint mb-0';
    feedback.setAttribute('role', error ? 'alert' : 'status');
    feedback.textContent = key ? message(key) : '';
    feedback.hidden = !key;
  }

  async function read(target) {
    const {data,etag} = await target.session.request(resource + '?entryId=' + target.id);
    const [item] = data.items;
    if (!etag || item?.id !== target.id || !kinds.has(item.kind)) throw new Error();
    return {data,etag,item};
  }

  async function refresh(target) {
    if (target.loading || target.busy) return;
    const request = target.loading = {};
    try {
      const {data,item} = await read(target);
      if (target.loading !== request) return;
      target.selected = item.selected;
      target.paused = data.paused;
      target.revision = data.selectionRevision;
    } catch {
      if (target.loading === request) target.selected = undefined;
    } finally {
      if (target.loading === request) {
        target.loading = null;
        if (target === current) view.controls();
      }
    }
  }

  function controls(write, paired) {
    const note = view.note;
    const visible = view.visible && view.session && !note?.deleted && kinds.has(note?.kind) ? note.id : null;
    diagrams(visible);
    const id = paired ? visible : null;
    if (current && (current.id !== id || current.session !== view.session || current.generation !== view.generation)) {
      current = null;
      notice();
    }
    if (id && !current) {
      current = {id,session:view.session,generation:view.generation};
      void refresh(current);
    }
    sync.hidden = current?.selected !== false;
    now.hidden = remove.hidden = current?.selected !== true;
    sync.disabled = remove.disabled = !write || !!current?.busy || !!view.saving || !!view.titleSaving;
    now.disabled = remove.disabled || !!current?.paused;
  }

  view.markdown.actionsMenu.addEventListener('beforetoggle', event => {
    if (event.newState === 'open' && current) void refresh(current);
  });

  async function change(command) {
    const target = current;
    if (!target || target.busy || command.hidden || command.disabled) return;
    const {id,session,revision} = target;
    const removing = command === remove;
    const ready = () => target === current && !view.busy && !view.saving && !view.titleSaving
      && !view.stale && !view.dirty() && !view.titleDirty();
    target.loading = null;
    target.busy = true;
    view.controls();
    try {
      if (!await view.canLeave() || !ready()) return;
      if (command === now) {
        // The status validator covers the saved selection and vault snapshot, including the final autosave.
        const {data,etag} = await session.request('/remarkable/sync?limit=1');
        if (!ready()) return;
        if (!etag || !revision || data.selectionRevision !== revision) return notice('sync_stale', true);
        if (!data.canRequest) return notice(data.phase === 'PAUSED' ? 'progress_paused' : 'note_busy', true);
        notice('busy');
        await session.request('/remarkable/sync?entryId=' + id, {method:'POST',etag});
        if (target === current) notice('note_queued');
        return;
      }
      const {data,etag,item} = await read(target);
      if (!ready()) return;
      if (data.selectionRevision !== revision || item.selected !== removing) return notice('sync_stale', true);
      if (!removing && data.paused) return notice('progress_paused', true);
      const name = noteTitle(view.note, view.note.path);
      const prompt = removing ? 'confirm_note_remove' : data.automaticWrites ? 'confirm_note_auto' : 'confirm_note_sync';
      if (!window.confirm(message(prompt, {name}))) return;
      notice('busy');
      if (removing) {
        const included = data.included.filter(entry => entry !== id);
        const excluded = item.inherited ? [...data.excluded, id] : data.excluded;
        if (excluded.length > 2048) return notice('too_many', true);
        await session.request(resource, {method:'PUT',etag,body:{included,excluded,paused:data.paused}});
      } else {
        await session.request(resource + '/' + id, {method:'POST',etag});
      }
      if (target === current) {
        target.selected = undefined;
        notice(removing ? 'note_removed' : data.automaticWrites ? 'note_automatic' : 'note_queued');
      }
    } catch (error) {
      if (target !== current) return;
      if (error.status === 401) return view.callbacks.onUnauthorized?.(error);
      notice(error.uncertain ? 'sync_unknown' : error.status === 412 ? 'sync_stale'
        : error.code === 'REMARKABLE_BUSY' ? 'note_busy' : 'selection_error', true);
    } finally {
      if (target === current) {
        target.busy = false;
        view.controls();
        void refresh(target);
      }
    }
  }

  return {controls,feedback};
}
