import {configureSnippets} from '../web/snippets.js';
import { authentication } from '../web/auth.js';
import { activeClients } from '../web/client-state.js';
import { calendarItemWhen } from '../web/calendar-item.js';
import { dailyNoteDate, dailyNoteDateFromSearch, dayNoteNavigation } from '../web/journal-links.js';
import { editorPreferences } from '../web/editor-preferences.js';
import { addDays, dateInZone, instantNanos, nanosText, taskPresentation } from '../web/model.js';
import { getLocale, localeForPreference, t } from '../web/i18n.js';
import { taskMomentDate } from '../web/tasks-model.js';
import { TrackDayNotes } from '../web/track-day-notes.js';
import { vaultNoteNavigation } from '../web/vault-editor-resources.js';

const $ = id => document.getElementById(id);
const dateInput = $('mobile-date');
const clientInput = $('work-client');
let session, profile, snapshot, selectedDate, request, operation;
let writable = false;
let route = '#today';

const journal = new TrackDayNotes($('mobile-journal'), dateInput, dateInput, {
  onUnauthorized: error => auth.clear(error.message),
}, {
  prefix: 'mobile', inline: true, statusAnchor: $('mobile-journal-status'),
  mainActions: $('mobile-journal-actions'), compactTools: matchMedia('all'),
});

function node(tag, text) {
  const element = document.createElement(tag);
  if (text !== undefined) element.textContent = text;
  return element;
}

function action(text, run) {
  const button = node('button', text);
  button.type = 'button';
  button.className = 'btn btn-outline-primary';
  button.disabled = !writable || !snapshot || !!operation;
  button.addEventListener('click', run);
  return button;
}

function desktopHref(hash = location.hash) {
  const url = new URL('/web/', location.origin);
  url.search = location.search;
  url.hash = hash;
  return url.href;
}

function showRoute() {
  const hash = location.hash;
  route = hash === '#tasks' ? '#tasks' : '#today';
  $('mobile-today').hidden = route !== '#today';
  $('mobile-tasks').hidden = route !== '#tasks';
  for (const link of $('mobile-workspace').querySelectorAll('nav a')) {
    if (link.hash === route) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  $('desktop-link').href = desktopHref(hash === '#main-content' ? '' : hash);
  $('desktop-only').hidden = !hash || ['#today', '#tasks', '#main-content'].includes(hash);
  $('desktop-only-link').href = $('desktop-link').href;
}

async function selectDate(date) {
  const current = session;
  if (!current || !dailyNoteDate(date) || !await journal.canLeaveInline() || current !== session) {
    dateInput.value = selectedDate || '';
    return false;
  }
  selectedDate = date;
  dateInput.value = date;
  const url = new URL(location.href);
  url.searchParams.set('day', date);
  history.replaceState(history.state, '', url);
  showRoute();
  journal.showInline(date, current, writable, writable, profile);
  await refresh();
  return current === session && date === selectedDate;
}

function report(error, current) {
  if (current !== session) return;
  if (error.status === 401) auth.clear(error.message);
  else $('status').textContent = error.message;
}

async function refresh() {
  const current = session, date = selectedDate;
  if (!current || !date || operation) return;
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const options = { signal: controller.signal };
  try {
    const calendarQuery = new URLSearchParams({ fromDate: date, toDate: addDays(date, 1) });
    const [tasks, clients, work, activity, agenda] = await Promise.all([
      current.page('/tasks', {}, options),
      current.page('/clients', {}, options),
      current.request('/work-sessions/active', options),
      current.request('/activities/active', options),
      current.request('/calendar-events?' + calendarQuery, options).catch(error => {
        if (error.status === 401) throw error;
        return { error };
      }),
    ]);
    if (current !== session || request !== controller || date !== selectedDate) return;
    snapshot = { tasks: tasks.items, clients: clients.items, work, activity };
    $('status').textContent = '';
    paintAgenda(agenda);
    paint();
  } catch (error) {
    if (request !== controller || controller.signal.aborted) return;
    snapshot = null;
    clearLists();
    paint();
    report(error, current);
  } finally {
    if (request === controller) request = null;
  }
}

function paintAgenda(reply) {
  const rows = [];
  for (const event of reply.data?.items ?? []) {
    const item = node('li');
    item.append(node('strong', event.title || t('calendar.untitled')),
      node('span', calendarItemWhen(event, profile.zoneId, true)));
    rows.push(item);
  }
  if (reply.error || Object.keys(reply.data?.errors ?? {}).length) {
    rows.unshift(node('li', reply.error?.message ?? t('calendar.refresh_errors')));
  } else if (!rows.length) {
    rows.push(node('li', t('today.no_events')));
  }
  $('mobile-agenda').replaceChildren(...rows);
}

function elapsed(record) {
  const end = instantNanos(new Date().toISOString());
  const start = instantNanos(record.start);
  return nanosText(end > start ? end - start : 0n);
}

function paintTimers() {
  const work = snapshot?.work.data;
  const activity = snapshot?.activity.data;
  const workLabel = snapshot?.clients.find(client => client.id === work?.clientId)?.name;
  $('work-session-time').textContent = work ? [workLabel, elapsed(work)].filter(Boolean).join(' · ') : t('ui.stopped');
  const task = snapshot?.tasks.find(task => task.id === activity?.taskId);
  $('activity-time').textContent = activity ? [task && taskPresentation(task).title, elapsed(activity)].filter(Boolean).join(' · ') : '';
}

function paint() {
  const work = snapshot?.work.data, activity = snapshot?.activity.data;
  const canWrite = !!snapshot && writable && !operation;
  const clients = activeClients(snapshot?.clients ?? []);
  const selected = clientInput.value;
  clientInput.replaceChildren(new Option(t('ui.choose_a_client'), ''), ...clients.map(client => new Option(client.name, client.id)));
  if (clients.some(client => client.id === selected)) clientInput.value = selected;
  else if (clients.length === 1) clientInput.value = clients[0].id;
  clientInput.disabled = !canWrite;
  $('work-session-start').hidden = !!work || !writable;
  $('work-session-start').querySelector('button').disabled = !canWrite || !clients.length;
  $('work-session-stop').hidden = !work || !writable;
  $('activity-stop').hidden = !activity || !writable;
  $('work-session-stop').disabled = $('activity-stop').disabled = !canWrite;
  dateInput.disabled = !!operation;
  paintTasks();
  paintTimers();
}

function paintTasks() {
  const list = $('mobile-task-list');
  const open = new Set([...list.querySelectorAll('details[open]')].map(detail => detail.dataset.task));
  const tasks = (snapshot?.tasks ?? []).filter(task => !['COMPLETED', 'CANCELLED'].includes(task.status))
    .map(task => ({ task, date: taskMomentDate(task.due, profile.zoneId).date || task.scheduledDate }))
    .sort((a, b) => (a.date || '9999').localeCompare(b.date || '9999') || a.task.summary.localeCompare(b.task.summary));
  const rows = tasks.map(({ task, date }) => {
    const item = node('li');
    const detail = node('details');
    detail.dataset.task = task.id;
    detail.open = open.has(task.id);
    const { title, url } = taskPresentation(task);
    const summary = node('summary', title);
    if (date) summary.append(node('span', t('tasks.due', { date })));
    detail.append(summary);
    if (task.body?.content) detail.append(node('p', task.body.content));
    if (url) {
      const link = node('a', t('tasks.open_source'));
      link.href = url;
      link.rel = 'noreferrer';
      link.target = '_blank';
      detail.append(link);
    }
    if (writable) {
      const controls = node('div');
      controls.className = 'mobile-task-actions';
      const active = snapshot.activity.data;
      const tracking = active?.taskId === task.id;
      controls.append(
        action(tracking ? t('ui.stop_tracking') : t('ui.start_tracking'), () => {
          if (tracking) void stop('activities', snapshot.activity);
          else if (!active || window.confirm(t('ui.starting_this_task_stops_the_current_activity'))) {
            void mutate(current => current.request('/activities/start', {
              method: 'POST', key: crypto.randomUUID(),
              body: { taskId: task.id, summary: '', labelIds: [],
                expectedActiveId: active?.id ?? null, expectedActiveVersion: active?.version ?? null },
            }));
          }
        }),
        action(t('tasks.status.COMPLETED'), () => void complete(task.id)),
      );
      detail.append(controls);
    }
    item.append(detail);
    return item;
  });
  list.replaceChildren(...(rows.length ? rows : [node('li', t('tasks.empty'))]));
}

async function mutate(write) {
  const current = session;
  if (!current || !snapshot || !writable || operation) return;
  request?.abort();
  request = null;
  operation = {};
  paint();
  let failure;
  try {
    await write(current);
  } catch (error) {
    failure = error;
    if (error.status === 401) report(error, current);
  } finally {
    if (session === current) {
      operation = null;
      await refresh();
      if (failure) report(failure, current);
    }
  }
}

function stop(collection, record) {
  if (!record?.data) return;
  return mutate(current => current.request('/' + collection + '/' + record.data.id + '/stop', {
    method: 'POST', etag: record.etag, key: crypto.randomUUID(),
  }));
}

function complete(id) {
  return mutate(async current => {
    const task = await current.request('/tasks/' + id);
    if (['COMPLETED', 'CANCELLED'].includes(task.data.status)) return;
    await current.request('/tasks/' + id + '/planning', {
      method: 'PUT', etag: task.etag,
      body: { status: 'COMPLETED', scheduledDate: task.data.scheduledDate ?? null, completedAt: new Date().toISOString() },
    });
  });
}

function clearLists() {
  $('mobile-agenda').replaceChildren();
  $('mobile-task-list').replaceChildren();
}

const auth = authentication({
  async connect(current, account) {
    session = current;
    writable = account.permissions.includes('write');
    const loaded = await current.initializeTimeZone();
    if (session !== current) return false;
    profile = loaded.data;
    configureSnippets(profile);
    if (localeForPreference(profile.locale) !== getLocale()) {
      location.reload();
      return false;
    }
    window.timekeeperTypography?.receive(loaded);
    editorPreferences.connect(current, error => report(error, current));
    selectedDate = dailyNoteDateFromSearch(location.search) || dateInZone(Date.now(), profile.zoneId);
    dateInput.value = selectedDate;
    $('startup').hidden = $('login').hidden = true;
    $('mobile-workspace').hidden = $('sign-out').hidden = false;
    showRoute();
    journal.showInline(selectedDate, current, writable, writable, profile);
    await refresh();
  },
  beforeSignOut: () => !operation && journal.canLeaveInline(),
  clear({ restoring }) {
    request?.abort();
    configureSnippets(null);
    request = session = profile = snapshot = selectedDate = operation = null;
    writable = false;
    editorPreferences.reset();
    journal.reset();
    clientInput.replaceChildren();
    dateInput.value = '';
    $('status').textContent = '';
    clearLists();
    $('mobile-workspace').hidden = $('sign-out').hidden = true;
    $('startup').hidden = !restoring;
    $('login').hidden = restoring;
  },
});

dateInput.addEventListener('change', () => void selectDate(dateInput.value));
$('mobile-refresh').addEventListener('click', () => void refresh());
$('work-session-start').addEventListener('submit', event => {
  event.preventDefault();
  const clientId = clientInput.value;
  if (clientId && !snapshot?.work.data) void mutate(current => current.request('/work-sessions/start', {
    method: 'POST', key: crypto.randomUUID(), body: { clientId, projectId: null, summary: '' },
  }));
});
$('work-session-stop').addEventListener('click', () => void stop('work-sessions', snapshot?.work));
$('activity-stop').addEventListener('click', () => void stop('activities', snapshot?.activity));
document.addEventListener(dayNoteNavigation, event => {
  event.preventDefault();
  void (async () => {
    const current = session;
    for (const guard of event.detail.guards) if (!await guard() || current !== session) return;
    if (await selectDate(event.detail.date)) {
      event.detail.leave.forEach(leave => leave());
      location.hash = '#today';
    }
  })();
});
window.addEventListener('hashchange', showRoute);
document.addEventListener(vaultNoteNavigation, event => {
  event.preventDefault();
  const { entry } = event.detail;
  const url = new URL(desktopHref('#notes'));
  url.searchParams.set('note', entry.id);
  $('desktop-only-link').href = url.href;
  $('desktop-only').hidden = false;
  $('desktop-only-link').focus();
});
document.addEventListener('visibilitychange', () => { if (!document.hidden) void refresh(); });
setInterval(() => { if (session && snapshot && !document.hidden) paintTimers(); }, 1000);

if (/^#(?:reset-password|verify-email)\//.test(location.hash)) location.replace(desktopHref());
else {
  showRoute();
  void auth.initialize();
}
