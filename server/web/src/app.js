import {activeClients,clientChoices,projectChoices} from './client-state.js';
import {configureSnippets,bindTextareaSnippets} from './snippets.js';
import {updateNoteClientDirectory} from './note-client.js';
import {editorPreferences} from './editor-preferences.js';
import {PlannedTasks} from './planned-tasks.js';
import {RecentNotes} from './recent-notes.js';
import {vaultNoteNavigation} from './vault-editor-resources.js';
import {hashtagKey,tagNavigation} from './hashtags.js';
import {dateTimeFormat} from './formatters.js';
import { getLocale, localeForPreference } from './i18n.js';
import { t as i18nText } from "./i18n.js";import { Api, ApiError } from './api.js';
import { addDays, dateInZone, dayStart, durationText, durationNanos, instantText, instantNanos, weekRange, taskPresentation, activityDayNanos, nanosText, decimalHoursText, workweekGroups, sessionTimeNanos, localDateTime, localDateTimeToInstant, localDateTimeOffsets } from './model.js';
import { authentication } from './auth.js';
import { canDiscardAccountChanges, closeAccount, connectAccount, markActiveWorkspaceTab, returnToWorkspace } from './account-page.js';
import { finishSignInRefresh } from './sign-in-refresh.js';
import { icon, iconButton, projectIcon } from './icons.js';
import { WeekCalendar } from './calendar.js';
import { sameSession } from './calendar-model.js';
import { MonthTrack } from './track.js';
import { TodayView } from './today.js';
import { NotesView } from './notes.js';
import {NotesSearch} from './notes-search.js';
import {NotePopup} from './note-popup.js';
import {CalendarSearchEditor,calendarSearchNavigation} from './calendar-search-editor.js';
import {calendarSearchHit} from './calendar-search-navigation.js';
import { TasksView } from './tasks.js';
import {taskEditorFields} from './task-editor-fields.js';
import { createProjectIconPicker } from './project-icon-picker.js';
import { UndoNotice } from './undo.js';
import { accountMenu } from './account-menu.js';
import { periodSwipe } from './period-swipe.js';
import {dateNavigation} from './date-navigation.js';
import { shiftMonth } from './month-model.js';
import {focusedSnapshot,focusedCurrentSession,focusIncludesActivity} from './focus-model.js';
import {renderFocusSettings} from './focus-settings.js';
import {dailyNoteDate,dailyNoteHref,dailyNoteDateFromSearch,dayNoteNavigation} from './journal-links.js';
import {openAbout} from './about.js';
import {desktopGuide} from './desktop-guide.js';
import {renderMarkdown} from './assets/milkdown/markdown-preview.js';

const $ = (id) => document.getElementById(id);
const focusMenu=$('workspace-focus');
const focusButton=focusMenu.querySelector('summary');
accountMenu(focusMenu);
const accountInitials=new Intl.Segmenter(undefined,{granularity:'grapheme'});
function paintAccount(account){
  const words=(account.displayName?.trim()||account.username?.trim()||'').split(/\s+/u).filter(Boolean);
  const initials=words.length>1?[words[0],words.at(-1)]:words;
  $('owner').dataset.initials=initials.map(word=>accountInitials.segment(word).containing(0).segment).join('').toLocaleUpperCase(getLocale());
}
let openingAccount = null;
function revealWorkspace(account){
  paintAccount(account);openingAccount=null;
  $('startup').hidden = true;$('login').hidden = true;$('workspace-shell').hidden = false;$('workspace').hidden = false;markActiveWorkspaceTab();$('session').hidden = false;$('sync-status').hidden = false;
}
const closeDesktopGuide = desktopGuide($('desktop-guide-open'), $('desktop-guide'));
$('about-open').addEventListener('click', () => openAbout($('server-info'),snapshot?.profile.data.holidayCountry));
$('about-close').addEventListener('click', () => $('server-info').close());
$('server-info').addEventListener('close', () => {if (!$('session').hidden) $('about-open').focus();});
let api = null,snapshot = null,connected = false,refreshing = null,refreshController = null,reloadAgain = false,reloadFull = false,refreshIsSelective = false,refreshScope = null;
let reportController = null;
let editor = null,deleteCandidate = null,selectedActivity = null,selectedDay = null;
let focusId = '';
let watchSession = null;
let canWrite = false;
let serverInfoRequest = 0;
let snapshotAt = 0,activeAsOf = 0n;
const collapsed = new Set(),expandedClients = new Set(),legacyRenderKeys = new Map();
let decimalHours = false,activitiesCollapsed = false;
const displayNanos = (value) => decimalHours ? decimalHoursText(value) : nanosText(value);
const displayDuration = (value) => decimalHours ? decimalHoursText(durationNanos(value)) : durationText(value);
const calendar = new WeekCalendar($('calendar-panel'), {
  onSubscriptionsChanged:()=>void today.loadEvents(true),
  canWrite:()=>canWrite,
  onNotesChanged:()=>void refresh({selective:true}).catch(()=>{}),
  onUnauthorized:error=>auth.clear(errorText(error)),
  onConvertEvent:(event,range)=>void openCalendarActivity(event,range).catch(error=>setStatus(errorText(error))),
  onDate: selectWeek,
  onEditSession: (id) => void openRecord('work-sessions', id).catch((error) => setStatus(errorText(error))),
  onNew: (input) => void openRecord('work-sessions', null, input).catch((error) => setStatus(errorText(error))),
  onPaste: (input) => void openRecord('work-sessions', null, input, i18nText("ui.paste_work_session")).catch((error) => setStatus(errorText(error))),
  onChange: changeCalendarSession
});
const track = new MonthTrack($('track-panel'), { onPeriodChanged:refreshPeriod, onUnauthorized:error=>auth.clear(errorText(error)), onChanged:()=>void refresh({selective:true}).catch(()=>{}), onEditSession: (id) => void openRecord('work-sessions', id).catch((error) => setStatus(errorText(error))) });
const recentNotes=new RecentNotes($('today-recent-notes'),{onUnauthorized:error=>auth.clear(errorText(error))},{section:$('today-recent-notes').closest('section')});
const plannedTasks=new PlannedTasks($('today-planned-tasks'),(id,origin)=>void tasks.openTask(id,origin));
const today = new TodayView($('today-panel'), {
  canWrite:()=>canWrite,
  onPeriodChanged:refreshPeriod,
  onUnauthorized:error=>auth.clear(errorText(error)),
  onNotesChanged:()=>void refresh({selective:true}).catch(()=>{}),
  onEditSession:id=>void openRecord('work-sessions',id).catch(error=>setStatus(errorText(error)))
},plannedTasks);
const noteSearch=new NotesSearch($('titlebar-notes-search'),{onUnauthorized:error=>auth.clear(errorText(error))});
const notes = new NotesView($('notes-panel'),{onUnauthorized:error=>auth.clear(errorText(error)),onChanged:()=>void refresh({selective:true}).catch(()=>{}),onRefreshRecentNotes:()=>void recentNotes.refresh(true)});
const notePopup=new NotePopup($('workspace'),{onUnauthorized:error=>auth.clear(errorText(error)),onNotesChanged:()=>document.dispatchEvent(new CustomEvent('timekeeper:notes-changed'))});
const calendarSearchPanel=element('section');calendarSearchPanel.id='calendar-search-panel';calendarSearchPanel.hidden=true;$('workspace').append(calendarSearchPanel);
const searchEditorCallbacks={onUnauthorized:error=>auth.clear(errorText(error)),onNotesChanged:()=>document.dispatchEvent(new CustomEvent('timekeeper:notes-changed'))};
const calendarSearchPopup=new CalendarSearchEditor($('workspace'),searchEditorCallbacks);
const calendarSearchWorkspace=new CalendarSearchEditor(calendarSearchPanel,searchEditorCallbacks,{inline:true});
let calendarNavigation=0;
async function canLeaveSearchEvents(){return await calendarSearchPopup.canLeave()&&await calendarSearchWorkspace.canLeave();}
const tasks = new TasksView($('tasks-panel'),{onUnauthorized:error=>auth.clear(errorText(error)),onRefresh:()=>{void refresh().catch(()=>{});void recentNotes.refresh(true);},onChanged:()=>refresh().catch(()=>{}),onTrack:id=>snapshot.active.data?.taskId===id?openStop():openStart(id),onNew:()=>void openRecord('tasks').catch(error=>setStatus(errorText(error))),onEdit:id=>void openRecord('tasks',id).catch(error=>setStatus(errorText(error))),onDelete:id=>void openDelete('tasks',id).catch(error=>setStatus(errorText(error)))});
async function navigationGuards(guards,session=api){for(const guard of guards)if(!await guard()||session!==api)return false;return true;}
document.addEventListener(tagNavigation,async event=>{
  event.preventDefault();++calendarNavigation;const session=api,tag=hashtagKey(event.detail.tag);
  if(!tag||!session||!await navigationGuards(event.detail.guards,session))return;
  event.detail.leave.forEach(leave=>leave());noteSearch.show('tag:'+tag);
});
document.addEventListener(vaultNoteNavigation,async event=>{
  event.preventDefault();++calendarNavigation;const session=api,detail=event.detail;
  if(!session||!await navigationGuards(detail.guards,session)||!await notes.canLeave()||!await track.canLeaveWeekNote()||!await today.canLeaveJournal()||!await notePopup.canLeave()||!await canLeaveSearchEvents()||session!==api)return;
  detail.leave.forEach(leave=>leave());
  if(detail.popup){calendarSearchPopup.close(true);await notePopup.openEntry(detail.entry,session,connected&&canWrite,detail);return;}
  if(detail.maximize){noteSearch.hide(false);today.closeEvent();calendar.subscriptions.details.close();}
  if(detail.maximize&&detail.entry.kind==='DAY'){
    const date=dailyNoteDate(detail.entry.sourceKey);if(!date)return;
    if(await today.select(date,{confirmed:true})){await tab('today');await today.journal.reloadEditor();history.replaceState(history.state,'',dailyNoteHref(date));$('today-title').focus({preventScroll:true});}return;
  }
  if(await tab('notes')===false||session!==api)return;if(detail.searchFolder){await notes.revealFolder(detail.entry);return;}await notes.select(detail.entry.id,!!detail.maximize);
  if(detail.heading)await notes.markdown.showFormatted(false);notes.markdown.scrollToHeading?.(detail.heading);
  if(detail.maximize&&notes.note?.id===detail.entry.id)notes.markdown.focus();
});
document.addEventListener(calendarSearchNavigation,async event=>{
  event.preventDefault();const session=api,detail=event.detail,request=++calendarNavigation;
  const current=()=>session===api&&request===calendarNavigation;
  try{
    if(!session||!await navigationGuards(detail.guards,session)||!await notes.canLeave()||!await today.canLeaveJournal()||!await notePopup.canLeave()||!await canLeaveSearchEvents()||!current())return;
    const reply=await calendarSearchHit(session,detail.id,async()=>current()&&await navigationGuards(detail.guards,session)&&current(),detail.pending);
    if(!reply||!current()||!await navigationGuards(detail.guards,session)||!await notes.canLeave()||!await today.canLeaveJournal()||!await notePopup.canLeave()||!await canLeaveSearchEvents()||!current()||!await navigationGuards(detail.guards,session))return;
    detail.leave.forEach(leave=>leave());
    if(detail.maximize){
      if(await tab('calendar-search')===false||session!==api)return;
      noteSearch.hide(false);today.closeEvent();calendar.subscriptions.details.close();
      await calendarSearchWorkspace.openHit(reply.data,session,connected&&canWrite,snapshot.profile.data.zoneId,detail);
      if(session===api&&calendarSearchWorkspace.opened){calendarSearchWorkspace.title.tabIndex=-1;calendarSearchWorkspace.title.focus({preventScroll:true});}
    }else{
      notePopup.close(true);calendarSearchPopup.close(true);
      await calendarSearchPopup.openHit(reply.data,session,connected&&canWrite,snapshot.profile.data.zoneId,detail);
    }
  }catch(error){if(current()&&await navigationGuards(detail.guards,session)){if(error.status===401)auth.clear(errorText(error));else if(calendarSearchPopup.opened){calendarSearchPopup.error.textContent=errorText(error);calendarSearchPopup.error.hidden=false;}else setStatus(errorText(error));}}
  finally{detail.finished?.();}
});
document.addEventListener(dayNoteNavigation,async event=>{
  event.preventDefault();++calendarNavigation;const session=api,date=dailyNoteDate(event.detail?.date);if(!date||!session||!snapshot)return;
  if(!await navigationGuards(event.detail.guards,session)||!await notes.canLeave()||!await canLeaveSearchEvents()||!today.isDayOpen(date)&&!await today.canLeaveJournal()||session!==api)return;
  event.detail.leave.forEach(leave=>leave());today.closeEvent();calendar.subscriptions.details.close();
  if(await today.select(date,{confirmed:true})){await tab('today');await today.journal.reloadEditor();history.replaceState(history.state,'',dailyNoteHref(date));$('today-title').focus({preventScroll:true});}
});
const undoNotice = new UndoNotice($('undo-notice'), {
  available: (session) => session === api && connected && canWrite && !editor,
  changed: async (session) => {if (session === api) {connected = false;readOnlyWhileDisconnected();await refresh().catch(() => {});}},
  unauthorized: (error) => auth.clear(errorText(error))
});
function sessionWindow(first,end,zone) {
  const boundary=date=>{
    try{return dayStart(date,zone);}
    catch{return dayStart(addDays(date,1),zone);}
  };
  const from=boundary(first),to=boundary(end);
  // A civil date skipped entirely by a zone change has no duration. Give the
  // collection a nonempty interval; the day view still clips to zero exactly.
  return {from,to:from===to?boundary(addDays(end,1)):to};
}
function currentDayRange(zone){
  const first=dateInZone(Date.now(),zone);
  return {week:false,first,end:addDays(first,1)};
}
// Stored deadlines can be up to two civil days away from the account date.
function plannedWindow({week,first,end},zone){
  const range={plannedFrom:addDays(first,-2),plannedTo:addDays(end,2)};
  if(!week&&first===dateInZone(Date.now(),zone))range.includeOverdue=true;
  return range;
}
function showNotesTasks(data){
  plannedTasks.showAfter($('notes-outline'),data,currentDayRange(data.profile.data.zoneId));
}
function workspaceScope(zone) {
  const view=$('workspace').dataset.view;
  let sessions,planned=null;
  if(view==='today'){
    const date=openingAccount?(dailyNoteDateFromSearch(location.search)||dateInZone(Date.now(),zone)):today.date;
    planned=plannedWindow(openingAccount?{first:date,end:addDays(date,1)}:today.sidebarRange(),zone);
    const month=date.slice(0,7);
    sessions=sessionWindow(month+'-01',shiftMonth(month,1)+'-01',zone);
  }else if(view==='track'){
    const month=track.month||dateInZone(Date.now(),zone).slice(0,7);
    sessions=sessionWindow(month+'-01',shiftMonth(month,1)+'-01',zone);
  }else if(view==='calendar'){
    const week=weekRange($('week-date').value,zone);sessions={from:week.from,to:week.to};
  }else{
    sessions=snapshot?.profile.data.zoneId===zone?snapshot.scope?.sessions??null:null;
  }
  if(view==='notes')planned=plannedWindow(currentDayRange(zone),zone);
  else if(view!=='today'&&view!=='tasks'&&snapshot?.profile.data.zoneId===zone)planned=snapshot.scope?.planned??null;
  return {sessions,planned,allTasks:view==='tasks'};
}
function refreshPeriod(){
  if(!snapshot||!api)return;
  if(refreshing||JSON.stringify(snapshot.scope)!==JSON.stringify(workspaceScope(snapshot.profile.data.zoneId)))return refresh({selective:true,period:true}).catch(()=>{});
}
function selectWeek(date) {
  if (!date) return;
  $('week-date').value = date;selectedDay = null;void refresh().catch(() => {});
}
periodSwipe($('workspace'), {
  enabled: () => snapshot && connected && !calendar.drag && !calendar.busy && !calendar.rangeMode &&
  ['today', 'track', 'activities', 'calendar'].includes($('workspace').dataset.view) &&
  !document.querySelector('dialog[open], [popover]:popover-open'),
  navigate: (direction) => {
    if ($('workspace').dataset.view === 'today') {
      today.select(addDays(today.date,direction));$('period-announcement').textContent=today.date;
    } else if ($('workspace').dataset.view === 'track') {
      track.select(shiftMonth(track.currentMonth(), direction));
      $('period-announcement').textContent = $('track-title').textContent;
    } else {
      const date = addDays(weekRange($('week-date').value, snapshot.profile.data.zoneId).first, direction * 7);selectWeek(date);
      $('period-announcement').textContent = i18nText("ui.week_of") + dateTimeFormat(getLocale(), { dateStyle: 'long', timeZone: 'UTC' }).format(new Date(date + 'T12:00:00Z'));
    }
  }
});
function startWatch(session) {
  if (watchSession === session) return;
  watchSession = session;
  void watch(session).finally(() => {if (watchSession === session) watchSession = null;});
}
function element(tag, text, className) {
  const node = document.createElement(tag);if (text !== undefined) node.textContent = text;
  if (className) node.className = className;return node;
}
function button(text, action) {
  const node = element('button', text, 'btn btn-outline-secondary');node.type = 'button';node.addEventListener('click', action);return node;
}
function errorText(error) {return error instanceof ApiError ? error.message : i18nText("ui.check_the_entered_values_then_try_again");}
function setStatus(text, state = 'error') {
  $('status').textContent = text;$('status').dataset.state = state;
  $('status-icon').replaceChildren(icon({ ready: 'check', working: 'refresh', notice: 'warning', error: 'error' }[state] || 'warning'));
  $('refresh').dataset.state = state;$('refresh').title = i18nText("ui.click_to_refresh", { value0: text });
  $('refresh').setAttribute('aria-label', i18nText("ui.refresh", { value0: text }));
}
function clearServerInfo() {
  $('server-build').textContent = i18nText("ui.server_build_information_unavailable");
  for (const field of ['version', 'spk', 'commit', 'built', 'deployed', 'started']) $(`server-${field}`).textContent = '—';
}
async function refreshServerInfo(session) {
  const request = ++serverInfoRequest;
  try {
    const { data } = await session.request('/server');
    if (session !== api || request !== serverInfoRequest) return;
    const date = (value) => value ? instantText(value, snapshot.profile.data.zoneId) : i18nText("ui.not_recorded");
    const build = `${data.version}${data.commit ? ` · ${data.commit.slice(0, 8)}` : i18nText("ui.commit_not_recorded")}${data.dirty ? i18nText("ui.modified_source") : ''}`;
    $('server-build').textContent = i18nText("ui.server_deployed", { value0: build, value1: data.spkVersion ? i18nText("ui.spk", { value0: data.spkVersion }) : '', value2: date(data.deployedAt) });
    $('server-version').textContent = data.version;
    $('server-spk').textContent = data.spkVersion || i18nText("ui.not_a_synology_package");
    $('server-commit').textContent = data.commit ? `${data.commit}${data.dirty ? i18nText("ui.modified_source_55f866") : ''}` : i18nText("ui.not_recorded");
    $('server-built').textContent = date(data.builtAt);
    $('server-deployed').textContent = date(data.deployedAt);
    $('server-started').textContent = date(data.startedAt);
  } catch {
    if (session === api && request === serverInfoRequest) clearServerInfo();
  }
}
function readOnlyWhileDisconnected() {
  for (const id of ['add-client', 'add-project', 'add-label', 'add-activity', 'stop', 'session-start', 'session-stop', 'session-new', 'session-edit', 'session-delete']) $(id).disabled = !connected;
  for (const action of document.querySelectorAll('td.actions button')) action.disabled = !connected;
  for (const action of $('labels-panel').querySelectorAll('button')) action.disabled = !connected || !canWrite;
  calendar.setConnected(connected);
  track.setWritable(connected && canWrite);
  today.setConnected(connected);
  notes.writable=connected && canWrite;notes.controls();
  notePopup.writable=connected&&canWrite;notePopup.controls();
  for(const view of [calendarSearchPopup,calendarSearchWorkspace]){view.writable=connected&&canWrite&&!!view.context?.entry;view.controls();}
  tasks.writable=connected && canWrite;tasks.controls();
  $('editor-delete').disabled = !connected || !canWrite || !!(editor?.busy || editor?.loading || editor?.uncertain || editor?.reviewRequired);
  $('editor-delete-confirm').querySelector('[value=delete]').disabled = $('editor-delete').disabled;
  updateSessionActions();
}
async function tab(name) {
  if(['clients','projects'].includes(name)){location.hash='#account/'+name;return true;}
  ++calendarNavigation;const session=api;if(!await notes.canLeave()||!await today.canLeaveJournal()||!await notePopup.canLeave()||!await canLeaveSearchEvents()||session!==api)return false;
  notePopup.close(true);calendarSearchPopup.close(true);calendarSearchWorkspace.close(true);
  for (const item of ['today', 'track', 'calendar', 'activities','notes','tasks','calendar-search']) $(`${item}-panel`).hidden = item !== name;
  $('week-toolbar').hidden = name !== 'activities';
  const previousView=$('workspace').dataset.view;
  $('workspace').dataset.view = name;if (name === 'calendar') calendar.show();else calendar.hide();
  const sidebarGroup={today,notes,tasks}[name]?.sidebarActions.group;
  const controls=$('titlebar-sidebars');
  if(!sidebarGroup)controls.replaceChildren();
  else if(controls.firstElementChild!==sidebarGroup)controls.replaceChildren(sidebarGroup);
  if(name==='notes')notes.show();else notes.hide();
  if(name!=='tasks')tasks.hide();
  if (name === 'track') track.show(previousView==='today'?today.date?.slice(0,7):null);else track.hide();
  if (name === 'today') today.show();else today.hide();
  if(name==='today')recentNotes.show($('today-contents'),'today-recent-notes');else if(name==='notes')recentNotes.show(notes.recentHost,'notes-recent-notes');else if(name==='tasks')recentNotes.show(tasks.recentHost,'tasks-recent-notes');else recentNotes.hide();
  markActiveWorkspaceTab();
  let reading;
  if(snapshot){
    const current=focusedSnapshot(snapshot,currentFocus());
    if(name==='notes')showNotesTasks(current);
    renderLegacyViews(current,current.profile.data.zoneId);
    reading=refreshPeriod();
  }
  if(name==='tasks')tasks.show();
  await reading;
}
for (const button of document.querySelectorAll('[data-tab]')) button.addEventListener('click', async () => {
  const workspace = $('workspace'), returning = workspace.hidden;
  if (returning && !await returnToWorkspace(button)) return;
  if (!returning || workspace.dataset.view !== button.dataset.tab) await tab(button.dataset.tab);
});

const desktopNavigation=matchMedia('(min-width: 1051px) and (hover: hover) and (pointer: fine)');
const navigationToggle=$('workspace-nav-toggle');
const paintNavigation=()=>{
  const wide=desktopNavigation.matches,expanded=navigationToggle.getAttribute('aria-expanded')==='true';
  $('workspace-shell').dataset.navigation=wide?'side':'bottom';
  $('workspace-shell').classList.toggle('workspace-nav-expanded',expanded);
  const account=$('account-tools'),actions=$('account-actions');
  const destination=$(wide?'workspace-nav-items':'session');
  if(account.parentElement!==destination){
    const active=document.activeElement,restore=account.contains(active)||actions.contains(active);
    destination.prepend(account);destination.append(actions);
    if(restore)active.focus({preventScroll:true});
  }
  if(!wide&&document.activeElement===navigationToggle){
    const nav=$('workspace-navigation');
    (nav.querySelector('[aria-current="page"]')||nav).focus();
  }
  navigationToggle.hidden=!wide;
  iconButton(navigationToggle,expanded?'layout-sidebar-inset':'layout-sidebar',i18nText(expanded?'ui.collapse_navigation':'ui.expand_navigation'));
};
desktopNavigation.addEventListener('change',paintNavigation);
navigationToggle.addEventListener('click',()=>{
  navigationToggle.setAttribute('aria-expanded',String(navigationToggle.getAttribute('aria-expanded')!=='true'));
  paintNavigation();
});
paintNavigation();

const desktopAccount = {
  beforeNavigate:async()=>{++calendarNavigation;if(!await notes.canLeave()||!await today.canLeaveJournal()||!await notePopup.canLeave()||!await canLeaveSearchEvents())return false;notePopup.close(true);calendarSearchPopup.close(true);return true;},
  renderFocus:view=>renderFocusSettings(view,()=>refresh().catch(()=>{})),
  renderCalendars:view=>calendar.subscriptions.mount(view),
  renderCatalog(view,part) {
    const panel=$(part+'-panel');view.root.append(panel);panel.hidden=false;
    if(snapshot){const current=focusedSnapshot(snapshot,currentFocus());renderLegacyViews(current,current.profile.data.zoneId);}
    view.cleanup.add(()=>{panel.hidden=true;$('account-'+part+'-home').append(panel);});
  },
  renderLabels(view) {
    const panel=$('labels-panel');view.root.append(panel);panel.hidden=false;
    if(snapshot){const current=focusedSnapshot(snapshot,currentFocus());renderLegacyViews(current,current.profile.data.zoneId);}
    view.cleanup.add(()=>{panel.hidden=true;$('account-labels-home').append(panel);});
  },
  refreshProfile(profile) {
    // The preference write is already committed. New editors must use that
    // confirmed zone even while hidden reports are still being refreshed.
    if (profile && snapshot) snapshot.profile = profile;
    return refresh();
  }
};
const auth = authentication({
  beforeSignOut:async()=>await notes.canLeave()&&await today.canLeaveJournal()&&await notePopup.canLeave()&&await canLeaveSearchEvents()&&canDiscardAccountChanges(),
  mountAccount(session, account, signOut, changePassword) {
    const {refreshProfile, renderCalendars, renderLabels, renderFocus, renderCatalog, beforeNavigate} = desktopAccount;
    return connectAccount(session, account, signOut, paintAccount, refreshProfile, renderCalendars,
      renderLabels, renderFocus, renderCatalog, beforeNavigate, changePassword);
  },
  unmountAccount:closeAccount,
  async connect(session, account, bootstrapProfile) {
    api = session;openingAccount=account;canWrite = account.permissions.includes('write');
    const profileReply = await session.initializeTimeZone(undefined,{profile:bootstrapProfile,reuseForSnapshot:true}), profile = profileReply.data;
    if (session !== api) return false;
    window.timekeeperTypography?.receive(profileReply);editorPreferences.connect(session,error=>auth.clear(errorText(error)));
    if (localeForPreference(profile.locale) !== getLocale()) {location.reload();return false;}
    $('week-date').value = dateInZone(Date.now(), profile.zoneId);
    const requestedDay=dailyNoteDateFromSearch(location.search);
    today.initialize(requestedDay||dateInZone(Date.now(),profile.zoneId));
    const requestedTab = location.hash.slice(1);
    await tab(['track', 'calendar', 'activities', 'notes', 'tasks'].includes(requestedTab) ? requestedTab : 'today');
    if(session!==api)return false;
    // Keep the initial workspace private until fresh owner-bound reads have
    // confirmed the bootstrap profile and the consistent snapshot.
    let consistent=true;
    try {
      await refresh();
    } catch (error) {
      // A consistency conflict can block workspace data while account settings remain usable.
      if (!['BUSY', 'CURSOR_EXPIRED'].includes(error.code)) throw error;
      consistent=false;
    }
    if(session!==api)return false;
    const confirmed=snapshot?.profile??await session.request('/me');
    if(session!==api)return false;
    window.timekeeperTypography?.receive(confirmed);
    if(localeForPreference(confirmed.data.locale)!==getLocale()){location.reload();return false;}
    // A peer can change zones while the bootstrap profile is in flight. Use
    // the confirmed zone for the initial calendar week before revealing it.
    const date=dateInZone(Date.now(),confirmed.data.zoneId);
    $('week-date').value=date;
    if(consistent&&snapshot.dates.first!==weekRange(date,confirmed.data.zoneId).first){
      await refresh();if(session!==api)return false;
      if(localeForPreference(snapshot.profile.data.locale)!==getLocale()){location.reload();return false;}
    }
    if(openingAccount)revealWorkspace(account);
    if(!consistent)return;
    if (requestedTab === 'notes' && $('workspace').dataset.view === 'notes') {
      const note = new URLSearchParams(location.search).get('note');
      if (note && /^[a-zA-Z0-9_-]{1,200}$/.test(note)) await notes.select(note);
    }
    startWatch(session);
  },
  clear({restoring = false} = {}) {
    openingAccount=null;editorPreferences.reset();
    undoNotice.clear();
    refreshController?.abort();refreshController = null;refreshing = null;reloadAgain = false;reloadFull = false;refreshIsSelective = false;refreshScope=null;
    ++serverInfoRequest;clearServerInfo();api?.close();api = null;snapshot = null;updateNoteClientDirectory(null);configureSnippets(null);focusId = '';$('focus-select').replaceChildren();delete $('focus-select').dataset.choices;connected = false;editor = null;selectedActivity = null;selectedDay = null;
    focusMenu.open=false;delete focusMenu.dataset.active;$('focus-selection').textContent='';delete $('owner').dataset.initials;
    focusButton.setAttribute('aria-label',i18nText('focus.control'));focusButton.title=i18nText('focus.control');
    $('server-info').close();
    ++calendarNavigation;closeDesktopGuide();calendar.reset();track.reset();today.reset();plannedTasks.reset();notes.reset();recentNotes.reset();noteSearch.reset();notePopup.reset();calendarSearchPopup.reset();calendarSearchWorkspace.reset();tasks.reset();collapsed.clear();expandedClients.clear();legacyRenderKeys.clear();showRetiredClients.checked=false;canWrite = false;
    $('period-announcement').textContent = '';
    deleteCandidate = null;$('editor-delete-confirm').close();$('editor').close();$('fields').replaceChildren();$('editor-error').textContent = '';$('editor-notice').textContent = '';
    for (const id of ['clients', 'projects', 'labels', 'activities', 'days']) $(id).replaceChildren();
    for (const id of ['owner', 'status', 'active-title', 'active-details', 'work-session-current', 'work-session-state', 'work-session-elapsed', 'zone-caption', 'week-total']) $(id).textContent = '';
    $('startup').hidden = !restoring;$('login').hidden = restoring;$('workspace-shell').hidden = true;$('workspace').hidden = true;$('session').hidden = true;$('sync-status').hidden = true;$('remember-notice').textContent = '';
    tab('today');
  }
});
$('refresh').addEventListener('click', () => {const session = api;setStatus(i18nText("ui.refreshing"), 'working');void refresh().then(() => {if (session === api) startWatch(session);}).catch(() => {});});
$('week-date').addEventListener('change', () => {selectedDay = null;void refresh().catch(() => {});});
for (const [id, days] of [['week-previous', -7], ['week-next', 7]]) $(id).addEventListener('click', () => {
  if (snapshot) selectWeek(addDays(weekRange($('week-date').value || snapshot.dates.first, snapshot.profile.data.zoneId).first, days));
});
$('week-today').addEventListener('click', () => {if (snapshot) selectWeek(dateInZone(snapshot.report.generatedAt, snapshot.profile.data.zoneId));});
$('duration-format').addEventListener('change', () => {decimalHours = $('duration-format').value === 'decimal';if (snapshot) render();});
$('collapse-activities').addEventListener('click', () => {activitiesCollapsed = true;collapsed.clear();if (snapshot) render();});
$('expand-activities').addEventListener('click', () => {activitiesCollapsed = false;collapsed.clear();if (snapshot) render();});

async function refresh({selective=false,period=false}={}) {
  const session = api;
  if (!session) return;
  reportController?.abort();
  if (refreshing) {
    const reading=refreshing;
    // A late notification can refer to a revision that is already published.
    // Do not cancel a manual read unless a newer committed change is known.
    if(selective&&!period&&!refreshIsSelective&&connected&&snapshot){
      let changes;
      try{changes=await session.changes(snapshot.revision,{waitSeconds:0,limit:500});}
      catch(error){if(error.code!=='RESYNC_REQUIRED')throw error;selective=false;}
      if(session!==api)return;
      const newer=!selective||changes.nextSequence>snapshot.revision;
      if(refreshing!==reading){if(newer)return refresh({selective});return;}
      if(!newer){await reading;return;}
    }
    reloadAgain = true;reloadFull ||= !selective;
    const stalePeriod=period&&refreshIsSelective&&snapshot&&refreshScope!==JSON.stringify(workspaceScope(snapshot.profile.data.zoneId));
    if(!selective||stalePeriod||!period&&!refreshIsSelective&&connected&&snapshot)refreshController?.abort();
    await reading;return;
  }
  const pending = (async () => {
    $('workspace').setAttribute('aria-busy', 'true');
    $('refresh').disabled = true;
    if (!snapshot || !connected) setStatus(i18nText("ui.refreshing"), 'working');
    let current=connected?snapshot:null;
    do {
      reloadAgain = false;reloadFull = false;
      const date = $('week-date').value,range=zone=>weekRange(date,zone);
      const controller = new AbortController();refreshController = controller;
      try {
        const options={signal:controller.signal,scope:zone=>{
          const scope=workspaceScope(zone);refreshScope=JSON.stringify(scope);return scope;
        }};
        refreshIsSelective=!!(selective&&current);
        const delta=refreshIsSelective?await session.refreshSnapshot(current,range,options):null;
        if(delta)current=delta;
        else {refreshIsSelective=false;current=await session.snapshot(range,null,options);}
      } catch(error) {
        if(controller.signal.aborted&&error.status===0&&error.code==='UNAVAILABLE'&&reloadAgain&&session===api){selective=!reloadFull;continue;}
        throw error;
      } finally {if (refreshController === controller) refreshController = null;}
      if (session !== api) return;
      if (date !== $('week-date').value || JSON.stringify(current.scope)!==JSON.stringify(workspaceScope(current.profile.data.zoneId))) reloadAgain = true;
      // Keep the completed candidate as the base for a queued notification.
      // The feed determines whether another collection read is necessary.
      if (reloadAgain) {selective=!reloadFull;continue;}
      if(current!==snapshot){
        window.timekeeperTypography?.receive(current.profile);
        const previous=snapshot;
        acceptSnapshot(current);connected = true;
        render();if(!previous||previous.revision!==current.revision||!period)void refreshServerInfo(session);
      }
      setStatus(i18nText("ui.up_to_date"), 'ready');
    } while (reloadAgain && session === api);
  })();
  refreshing = pending;
  try {await pending;}
  catch (error) {
    if (session === api) {if (error.status === 401) auth.clear(errorText(error));else {connected = false;setStatus(errorText(error));readOnlyWhileDisconnected();}}
    throw error;
  } finally {if (refreshing === pending) {refreshing = null;$('refresh').disabled = false;$('workspace').setAttribute('aria-busy', 'false');}}
}
function acceptSnapshot(current) {
  if(snapshot?.report!==current.report){snapshotAt = performance.now();activeAsOf = instantNanos(current.report.generatedAt);}
  snapshot = current;
  if(openingAccount&&localeForPreference(current.profile.data.locale)===getLocale()){
    const date=dateInZone(Date.now(),current.profile.data.zoneId);
    if(current.dates.first===weekRange(date,current.profile.data.zoneId).first){
      $('week-date').value=date;
      today.initialize(dailyNoteDateFromSearch(location.search)||date);
      // The owner and profile are confirmed. Let the first render measure the
      // visible workspace and its navigation using their actual dimensions.
      revealWorkspace(openingAccount);
    }
  }
}
async function refreshRunningReports(session) {
  const previous = snapshot;
  const controller = new AbortController();
  reportController = controller;
  const current = () => session===api && snapshot===previous && !refreshing && connected && !controller.signal.aborted;
  let updated;
  try {
    updated = await session.refreshReports(previous,{signal:controller.signal});
  } catch(error) {
    if(current())throw error;
    return;
  } finally {
    if(reportController===controller)reportController=null;
  }
  if(!current())return;
  if(!updated){await refresh({selective:true});return;}
  acceptSnapshot(updated);
  const visible = focusedSnapshot(updated,currentFocus());
  if(!$('activities-panel').hidden)renderLegacyViews(visible,visible.profile.data.zoneId);
  renderTimeViews(visible);
  renderSessionTime();
}
async function watch(session) {
  let delay = 1000;
  while (session === api) {
    try {
      if (!connected || !snapshot) await refresh();
      const changes = await session.changes(snapshot.revision);
      if (session !== api) return;
      // A local save can already be loading a snapshot containing this batch.
      // Await that read before deciding whether another consistent read is needed.
      const reading=refreshing;if(reading)await reading;if(session!==api)return;
      // Full consistent reads include changes made during pagination/report loading.
      if (changes.nextSequence>snapshot.revision) await refresh({selective:true});
      else if(!reading&&!refreshing){
        if(snapshot.active.data||snapshot.activeWorkSession.data)await refreshRunningReports(session);
        if(session===api)void refreshServerInfo(session);
      }
      delay = 1000;
    } catch (error) {
      if (session !== api) return;
      if (error.code === 'RESYNC_REQUIRED') {connected = false;readOnlyWhileDisconnected();continue;}
      connected = false;setStatus(errorText(error));readOnlyWhileDisconnected();
      if (error.status === 401) {auth.clear(errorText(error));return;}
      if (error.status === 403) return;
      await new Promise((resolve) => setTimeout(resolve, delay));delay = Math.min(delay * 2, 10000);
    }
  }
}
function table(container, headings, rows) {
  const root = $(container);root.replaceChildren();
  if (!rows.length) {
    const [title, hint] = {
      clients: [i18nText("ui.no_clients_yet"), i18nText("ui.add_a_client_to_organize_projects_and_work_sessions")],
      projects: [i18nText("ui.no_projects_yet"), i18nText("ui.create_a_project_and_choose_its_client")],
      labels: [i18nText("ui.no_labels_yet"), i18nText("ui.add_labels_to_categorize_your_activities")],
      activities: [i18nText("ui.no_activities_this_week"), i18nText("ui.choose_another_week_start_a_task_or_add_time")]
    }[container];
    const empty = element('div', undefined, 'empty');
    empty.append(icon('clock'), element('h3', title), element('p', hint));root.append(empty);return;
  }
  const node = element('table', undefined, `table table-hover align-middle mb-0${container === 'activities' ? '' : ' record-table'}`),thead = element('thead'),header = element('tr'),tbody = element('tbody');
  for (const heading of headings) {const th = element('th', heading);th.scope = 'col';header.append(th);}
  thead.append(header);node.append(thead, tbody);
  for (const row of rows) {for (const [index, cell] of [...row.children].entries()) cell.dataset.label = headings[index];tbody.append(row);}root.append(node);
}
function row(values, actions = []) {
  const node = element('tr');for (const value of values) {const cell = element('td');cell.append(value instanceof Node ? value : document.createTextNode(value));node.append(cell);}
  const cell = element('td', undefined, 'actions');for (const action of actions) cell.append(action);node.append(cell);return node;
}
function action(text, operation) {
  const node = button('', () => {void operation().catch((error) => setStatus(errorText(error)));});
  iconButton(node, text === i18nText("ui.start") ? 'start' : text === i18nText("ui.delete") || text.startsWith(i18nText("ui.delete_session")) ? 'delete' : text === i18nText("ui.remove_from_session") ? 'unlink' : 'edit', text);
  node.disabled = !connected;return node;
}
function name(list, id, field = 'name') {const value = list.find((v) => v.id === id);return value && field === 'summary' ? taskPresentation(value).title : value?.[field] ?? i18nText("ui.unassigned");}
function taskLabel(task) {
  if (!task) return element('span', i18nText("ui.unassigned"));
  const { title, url } = taskPresentation(task),node = element(url ? 'a' : 'span', undefined, 'task-title');node.append(renderMarkdown(title,{inline:true,links:false}));
  node.dataset.taskId = task.id;
  if (url) {node.href = url;node.target = '_blank';node.rel = "noopener noreferrer";}
  return node;
}
function renderProjects(s) {
  if (!s.projects.length) {table('projects', [i18nText("ui.name"), i18nText("ui.actions")], []);return;}
  const root = $('projects'),grid = element('table', undefined, 'table align-middle mb-0 projects-table');
  grid.setAttribute('aria-label', i18nText("ui.projects_by_client"));
  const head = element('thead'),header = element('tr');
  for (const caption of [i18nText("ui.client_project"), i18nText("ui.actions")]) {const cell = element('th', caption);cell.scope = 'col';header.append(cell);}
  head.append(header);grid.append(head);
  const clients = [...s.clients].sort((a, b) => a.name.localeCompare(b.name, getLocale(), { numeric: true, sensitivity: 'base' }) || a.id.localeCompare(b.id));
  for (const client of clients) {
    const projects = s.projects.filter((project) => project.clientId === client.id).sort((a, b) => a.name.localeCompare(b.name, getLocale(), { numeric: true, sensitivity: 'base' }) || a.id.localeCompare(b.id));
    if (!projects.length) continue;
    const body = element('tbody'),group = element('tr', undefined, 'projects-client'),label = element('th');
    body.dataset.clientId = client.id;label.colSpan = 2;label.scope = 'rowgroup';
    const toggle = button('', () => {
      if (expandedClients.has(client.id)) expandedClients.delete(client.id);else expandedClients.add(client.id);
      updateToggle();
    });
    toggle.className = 'btn projects-client-toggle';
    const name = element('span', client.name, 'client-color');
    if (/^#[0-9a-f]{6}$/i.test(client.color)) name.style.setProperty('--client-color', client.color);
    const count = element('span', String(projects.length), 'badge text-bg-secondary');count.setAttribute('aria-label', i18nText('count.projects',{count:projects.length}));
    label.append(toggle);group.append(label);body.append(group);
    for (const project of projects) {
      const caption = element('span', undefined, 'project-caption'),glyph = projectIcon(project);if (glyph) caption.append(glyph);caption.append(element('span', project.name));
      const report = element('a');report.href = './project-report.html?' + new URLSearchParams({projectId:project.id});report.target = '_blank';report.rel = 'noopener noreferrer';
      iconButton(report, 'file-earmark-text', i18nText('project_report.open', {project:project.name}));
      const record = row([caption], [action(i18nText("ui.edit"), () => openRecord('projects', project.id)), report, action(i18nText("ui.delete"), () => openDelete('projects', project.id))]);
      record.dataset.projectId = project.id;record.firstElementChild.className = 'projects-project-name';body.append(record);
    }
    function updateToggle() {
      const expanded = expandedClients.has(client.id);
      toggle.replaceChildren(icon(expanded ? 'down' : 'right'), name, count);
      toggle.setAttribute('aria-expanded', String(expanded));toggle.setAttribute('aria-label', `${expanded ? i18nText("ui.collapse") : i18nText("ui.expand")} ${client.name}`);
      for (const row of body.querySelectorAll('[data-project-id]')) row.hidden = !expanded;
    }
    updateToggle();grid.append(body);
  }
  root.replaceChildren(grid);
}
function currentFocus(){return snapshot?.focusAreas.data.areas.find(value=>value.id===focusId)||null;}
function paintFocus(){
  const selector=$('focus-select'),areas=snapshot.focusAreas.data.areas;
  if(!areas.some(value=>value.id===focusId))focusId='';
  const choices=[{id:'',name:i18nText('focus.none')},...areas],key=JSON.stringify(choices.map(({id,name})=>({id,name})));
  if(selector.dataset.choices!==key){selector.replaceChildren();for(const area of choices){const option=element('option',area.name);option.value=area.id;selector.append(option);}selector.dataset.choices=key;}
  selector.value=focusId;
  const name=selector.selectedOptions[0]?.textContent||i18nText('focus.none');
  $('focus-selection').textContent=name;
  const label=i18nText('focus.control_selection',{selection:name});
  if(focusButton.getAttribute('aria-label')!==label){
    focusButton.setAttribute('aria-label',label);focusButton.title=label;
  }
  focusMenu.dataset.active=String(!!focusId);
}
const showRetiredClients=element('input');showRetiredClients.id='show-retired-clients';showRetiredClients.type='checkbox';showRetiredClients.className='form-check-input';
showRetiredClients.setAttribute('role','switch');
const retiredFilter=element('label',undefined,'form-check form-switch mb-0');
retiredFilter.append(showRetiredClients,element('span',i18nText('clients.show_retired'),'form-check-label'));$('add-client').before(retiredFilter);
showRetiredClients.addEventListener('change',()=>render());
$('focus-select').addEventListener('change',()=>{
  // Keep inline edits intact; switching a filter must not discard an editor.
  if(calendar.drag||calendar.busy||document.querySelector('dialog[open]')){
    $('focus-select').value=focusId;setStatus(i18nText('focus.finish_edit'));return;
  }
  focusId=$('focus-select').value;selectedDay=null;render();
});
function render() {
  updateNoteClientDirectory(api,snapshot.clients,snapshot.revision,snapshot.projects);configureSnippets(snapshot.profile.data);
  paintFocus();
  const s = focusedSnapshot(snapshot,currentFocus()),zone = s.profile.data.zoneId;
  $('zone-caption').textContent = `${s.dates.first} – ${addDays(s.dates.first, 6)} · ${zone}`;
  const active = s.active.data;
  $('active-title').closest('.tracking').dataset.active = String(!!active);
  $('active-title').replaceChildren(active && !focusIncludesActivity(s,active) ? document.createTextNode(i18nText('focus.running_outside')) : active ? taskLabel(s.tasks.find((task) => task.id === active.taskId)) : document.createTextNode(i18nText("ui.ready_when_you_are")));
  $('active-details').replaceChildren();
  if(active&&focusIncludesActivity(s,active)){
    $('active-details').append(renderMarkdown(i18nText('ui.started',{value0:instantText(active.start,zone),value1:active.summary||i18nText('ui.tracking_time')}),{inline:true,links:false}));
  }else if(!active)$('active-details').textContent=i18nText('ui.choose_a_task_below_to_start_tracking');
  $('stop').hidden = !active;readOnlyWhileDisconnected();
  renderLegacyViews(s,zone);
  refreshLabelFields();refreshClientChoices();renderSession();
  renderTimeViews(s);
  notes.update(s,connected,api,canWrite);noteSearch.update(api,connected&&canWrite,s.revision);
  recentNotes.update(api,s.profile.data.zoneId,s.revision);
  tasks.update(s,connected,api,canWrite);
  renderSessionTime();
}
function renderTimeViews(s) {
  calendar.update(s, connected, api);
  track.update(s, activeAsOf, displayNanos, connected && canWrite, api);
  today.update(s, connected, api);
  if(notes.visible)showNotesTasks(s);
}
function renderChangedList(id,records,paint){
  const key=JSON.stringify([getLocale(),records]);
  if(legacyRenderKeys.get(id)===key)return;
  paint();legacyRenderKeys.set(id,key);
}
function renderLegacyViews(s,zone){
  const catalogs=snapshot||s;
  const shownClients=showRetiredClients.checked?catalogs.clients:activeClients(catalogs.clients);
  if(!$('clients-panel').hidden)renderChangedList('clients',shownClients,()=>table('clients', [i18nText("ui.name"), i18nText("ui.color"),i18nText('clients.status'), i18nText("ui.actions")], shownClients.map((value) => row([value.name, colorSwatch(value.color),i18nText(value.retired?'clients.retired':'clients.active')], [action(i18nText("ui.edit"), () => openRecord('clients', value.id)), action(i18nText("ui.delete"), () => openDelete('clients', value.id))]))));
  if(!$('projects-panel').hidden)renderChangedList('projects',[catalogs.clients,catalogs.projects],()=>renderProjects(catalogs));
  for(const action of document.querySelectorAll('#add-client,#add-project,#clients td.actions button,#projects td.actions button'))action.disabled=!connected||!canWrite;
  if(!$('labels-panel').hidden){
    renderChangedList('labels',s.labels,()=>table('labels', [i18nText("ui.name"), i18nText("ui.color"), i18nText("ui.actions")], s.labels.map((value) => row([value.name, /^#[0-9a-f]{6}$/i.test(value.color) ? colorSwatch(value.color) : value.color || '—'], [action(i18nText("ui.edit"), () => openRecord('labels', value.id)), action(i18nText("ui.delete"), () => openDelete('labels', value.id))]))));
    for (const action of $('labels-panel').querySelectorAll('button')) action.disabled = !connected || !canWrite;
  }
  if($('activities-panel').hidden)return;
  $('week-total').textContent = displayDuration(s.report.total);$('days').replaceChildren();
  for (let index = 0; index < 7; index++) {
    const date = addDays(s.dates.first, index),day = s.report.days.find((v) => v.date === date);
    const card = element('div', undefined, `day${date === selectedDay ? ' selected' : ''}`);
    const pick = button('', () => {selectedDay = selectedDay === date ? null : date;render();});
    pick.setAttribute('aria-pressed', String(selectedDay === date));
    pick.append(element('span', dateTimeFormat(getLocale(), { weekday: 'short', timeZone: 'UTC' }).format(new Date(`${date}T12:00:00Z`))), element('span', date), element('strong', displayDuration(day?.total || 'PT0S')));
    card.append(pick);$('days').append(card);
  }
  $('activities-heading').textContent = selectedDay ? i18nText("ui.activities_a05abe", { value0: selectedDay }) : i18nText("ui.activities");
  renderActivityReport(s, zone);
}
function renderActivityReport(s, zone) {
  const dates = Array.from({ length: 7 }, (_, index) => addDays(s.dates.first, index));
  const headings = dates.map((date) => dateTimeFormat(getLocale(), { weekday: 'short', day: 'numeric', timeZone: 'UTC' }).format(new Date(`${date}T12:00:00Z`)));
  const visible = (value) => !selectedDay || instantNanos(value.start) < instantNanos(dayStart(addDays(selectedDay, 1), zone)) && (!value.end || instantNanos(value.end) > instantNanos(dayStart(selectedDay, zone)));
  const allActivities = (node) => [...node.activities, ...node.children.flatMap(allActivities)];
  const totals = (activities) => {
    const daily = dates.map((date) => activities.reduce((sum, activity) => sum + activityDayNanos(activity, date, zone, s.report.generatedAt), 0n));
    return [...daily, daily.reduce((sum, value) => sum + value, 0n)].map((value, index) => value || index === 7 ? displayNanos(value) : '—');
  };
  const titleCell = (content, level, key, title) => {
    const node = element('div', undefined, 'tree-title');node.style.setProperty('--level', level);
    if (key) {
      const toggle = button('', () => {if (collapsed.has(key)) collapsed.delete(key);else collapsed.add(key);render();});
      toggle.append(icon(collapsed.has(key) ? 'right' : 'down'));
      toggle.className = 'btn btn-outline-secondary tree-toggle';toggle.setAttribute('aria-label', `${collapsed.has(key) ? i18nText("ui.expand") : i18nText("ui.collapse")} ${title}`);toggle.title = toggle.getAttribute('aria-label');toggle.setAttribute('aria-expanded', String(!collapsed.has(key)));node.append(toggle);
    } else {const marker = element('span', undefined, 'activity-icon');marker.append(icon('clock'));node.append(marker);}
    node.append(content);return node;
  };
  const rows = [];
  const addActivity = (value, level) => {
    if (activitiesCollapsed) return;
    const title = element('span', undefined, 'activity-title');title.append(element('span', value.summary || i18nText("ui.activity")), element('small', `${instantText(value.start, zone)} → ${instantText(value.end, zone)}`));
    const node = row([titleCell(title, level), ...totals([value]), value.labelIds.map((id) => name(s.labels, id)).join(', ') || '—'], [action(i18nText("ui.edit"), () => openRecord('activities', value.id)), action(i18nText("ui.delete"), () => openDelete('activities', value.id))]);
    node.dataset.kind = 'activity';node.dataset.activityId = value.id;node.dataset.taskId = value.taskId;
    if (s.active.data?.id === value.id) node.classList.add('active-activity');
    node.tabIndex = 0;node.setAttribute('aria-selected', String(selectedActivity === value.id));
    const select = () => {selectedActivity = value.id;for (const item of $('activities').querySelectorAll('tr[aria-selected]')) item.setAttribute('aria-selected', String(item === node));};
    node.addEventListener('click', (event) => {if (event.target.closest('button,a')) return;if (selectedActivity === value.id && connected) void openRecord('activities', value.id).catch((error) => setStatus(errorText(error)));else select();});
    node.addEventListener('keydown', (event) => {if (event.key !== "Enter" || event.target !== node) return;event.preventDefault();if (selectedActivity === value.id && connected) void openRecord('activities', value.id).catch((error) => setStatus(errorText(error)));else select();});
    rows.push(node);
  };
  const addTask = (node, level) => {
    const activities = allActivities(node);if (!activities.some(visible)) return;
    const key = `task:${node.task.id}`,title = taskPresentation(node.task).title;
    const taskRow = row([titleCell(taskLabel(node.task), level, key, title), ...totals(activities), ''], [action(i18nText("ui.start"), () => openStart(node.task.id)), action(i18nText("ui.edit_task"), () => openRecord('tasks', node.task.id))]);
    taskRow.dataset.kind = 'task';rows.push(taskRow);
    if (!collapsed.has(key)) {for (const child of node.children) addTask(child, level + 1);for (const value of node.activities.filter(visible)) addActivity(value, level + 1);}
  };
  for (const group of workweekGroups(s.tasks, s.projects, s.activities)) {
    const activities = [...group.tasks.flatMap(allActivities), ...(group.activities || [])];if (!activities.some(visible)) continue;
    const key = `project:${group.id}`;
    const caption = element('span', undefined, 'project-caption'),glyph = projectIcon(s.projects.find((project) => project.id === group.id));if (glyph) caption.append(glyph);caption.append(element('span', group.name));
    const projectRow = row([titleCell(caption, 0, key, group.name), ...totals(activities), '']);
    projectRow.dataset.kind = 'project';rows.push(projectRow);
    if (!collapsed.has(key)) {for (const node of group.tasks) addTask(node, 1);for (const value of (group.activities || []).filter(visible)) addActivity(value, 1);}
  }
  table('activities', [i18nText("ui.activity"), ...headings, i18nText("ui.weekly_total"), i18nText("ui.labels"), i18nText("ui.actions")], rows);
  $('activities').querySelector('table')?.classList.add('workweek-table');
}
function field(labelText, key, value = '', options = {}) {
  const label = element('label', labelText),input = element(options.choices ? 'select' : options.multiline ? 'textarea' : 'input');input.name = key;
  input.id = `field-${key}`;label.htmlFor = input.id;input.setAttribute('aria-label', labelText);
  if (options.choices) for (const [id, text] of options.choices) {const option = element('option', text);option.value = id;input.append(option);} else
  {if (options.multiline) {input.rows = 3;bindTextareaSnippets(input);}else input.type = options.type || 'text';if (options.max) input.maxLength = options.max;}
  input.value = value ?? '';input.required = !!options.required;label.append(input);
  label.className = 'form-label';input.className = options.choices ? 'form-select' : `form-control${input.type === 'color' ? ' form-control-color' : ''}`;
  if (options.hint) {const hint = element('p', options.hint, 'hint');hint.id = `hint-${key}`;label.append(hint);input.setAttribute('aria-describedby', hint.id);}
  $('fields').append(label);return input;
}
function labelFields(ids = []) {
  const group = element('fieldset');group.id = 'editor-labels';group.append(element('legend', i18nText("ui.labels")));
  const hint = element('p', i18nText("ui.manage_labels_in_my_account"), 'hint');hint.id = 'label-choice-hint';group.append(hint);
  $('fields').append(group);refreshLabelFields(ids);
}
function refreshLabelFields(ids = []) {
  const group = $('editor-labels');if (!group || editor?.busy || editor?.uncertain) return;
  const available = new Set(snapshot.labels.map((value) => value.id));
  const existing = new Map([...group.querySelectorAll('input')].map((input) => [input.value, input]));
  for (const value of snapshot.labels) {
    let input = existing.get(value.id);
    if (!input) {
      input = element('input');input.type = 'checkbox';input.name = 'labelIds';input.value = value.id;input.checked = ids.includes(value.id);
      input.className = 'form-check-input';
      const label = element('label');label.append(input, element('span', value.name));group.append(label);
    } else input.closest('label').querySelector('span').textContent = value.name;
    input.dataset.labelName = value.name;
  }
  for (const [id, input] of existing) if (!available.has(id)) {
    if (input.checked) input.closest('label').querySelector('span').textContent = i18nText("ui.deleted", { value0: input.dataset.labelName });else
    input.closest('label').remove();
  }
  $('label-choice-hint').hidden = !!group.querySelector('input');
}
function colorSwatch(color) {
  const swatch = element('span', color, 'client-color');
  if (/^#[0-9a-f]{6}$/i.test(color)) swatch.style.setProperty('--client-color', color);
  return swatch;
}
function clientField(value) {
  return field(i18nText("ui.client"), 'clientId', value || (activeClients(snapshot.clients).length === 1 ? activeClients(snapshot.clients)[0].id : ''), {
    required: true, choices: [['', i18nText("ui.choose_a_client")], ...clientChoices(snapshot.clients,[value]).map((client) => [client.id, client.name])],
    hint: activeClients(snapshot.clients).length ? i18nText("ui.each_project_and_work_session_belongs_to_one_client") : i18nText("ui.create_a_client_in_the_clients_tab_first")
  });
}
function refreshClientChoices() {
  const input = $('field-clientId');if (!input || editor?.busy || editor?.uncertain) return;
  if(editor?.taskFields){editor.taskFields.refresh();return;}
  const selected = input.value;input.replaceChildren();
  for (const [id, label] of [['', i18nText("ui.choose_a_client")], ...clientChoices(snapshot.clients,[selected]).map((client) => [client.id, client.name])]) {const option = element('option', label);option.value = id;input.append(option);}
  if (selected && !snapshot.clients.some((client) => client.id === selected)) {const option = element('option', i18nText("ui.removed_client_choose_another"));option.value = selected;input.append(option);}
  input.value = selected;
  if (editor?.collection === 'work-sessions' || editor?.command === 'session-start') refreshSessionProjectChoices();
}
function sessionProjectChoices(clientId) {return [['', i18nText("ui.no_project")], ...projectChoices(snapshot.projects,snapshot.clients,[editor?.originalProjectId]).filter((project) => !clientId || project.clientId === clientId).map((project) => [project.id, `${project.name} · ${name(snapshot.clients, project.clientId)}`])];}
function refreshSessionProjectChoices(selected = $('field-projectId')?.value || '') {
  const project = $('field-projectId'),client = $('field-clientId');if (!project || !client || editor?.busy || editor?.uncertain) return;
  project.replaceChildren();
  for (const [id, label] of sessionProjectChoices(client.value)) {const option = element('option', label);option.value = id;project.append(option);}
  if (selected && ![...project.options].some((option) => option.value === selected)) {const option = element('option', i18nText("ui.removed_project_choose_another"));option.value = selected;option.disabled = true;project.append(option);}
  project.value = selected;
}
function sessionFields(value) {
  const client = clientField(value.clientId || calendar.preferredClient());
  const project = field(i18nText("ui.project_optional"), 'projectId', '', { choices: [] });refreshSessionProjectChoices(value.projectId || '');
  project.addEventListener('change', () => {const selected = snapshot.projects.find((value) => value.id === project.value);if (selected) client.value = selected.clientId;refreshSessionProjectChoices();});
  client.addEventListener('change', () => {const selected = snapshot.projects.find((value) => value.id === project.value);if (!selected || selected.clientId !== client.value) project.value = '';refreshSessionProjectChoices();});
  field(i18nText("ui.summary"), 'summary', value.summary || '', { max: 4000, multiline: true });
}
function begin(title, state) {
  if (editor || $('editor').open) return false;
  $('editor').classList.toggle('task-editor',state.collection==='tasks'&&!state.remove&&!state.command);
  editor = { ...state, session: api, zone: snapshot.profile.data.zoneId, busy: false, uncertain: false };$('fields').replaceChildren();$('editor-error').textContent = '';$('editor-notice').textContent = '';
  $('save').className = `btn ${state.remove ? 'btn-danger' : 'btn-primary'}`;
  $('editor-delete').hidden = !['work-sessions','tasks'].includes(state.collection) || !state.id || !!state.remove || !!state.command;
  $('editor-delete').disabled = !connected || !canWrite;
  $('editor-title').textContent = title;$('save').textContent = i18nText("ui.save");$('save').disabled = false;$('cancel').disabled = false;return true;
}
function showEditor() {$('editor').showModal();$('fields').querySelector('input,select,textarea')?.focus();}
async function openRecord(collection, id = null, initial = {}, caption = null) {
  ++calendarNavigation;
  const session = api;
  const loaded = id ? await session.request(`/${collection}/${id}`) : { data: initial, etag: null };
  if (session !== api || !connected) return;
  const value = loaded.data;
  let taskHomes=[],taskChoices=snapshot.tasks;
  if((collection==='tasks'||collection==='activities'&&!id)&&!snapshot.scope?.allTasks){
    taskChoices=(await session.page('/tasks')).items;
    if(session!==api||!connected)return;
  }
  if(collection==='tasks'){
    taskHomes=(await session.page('/task-sync/lists')).items;
    if(value.syncListId&&!taskHomes.some(list=>list.id===value.syncListId))taskHomes.push((await session.request('/task-lists/'+value.syncListId)).data);
    if(session!==api||!connected)return;
  }
  let activitySource=collection==='activities'&&id?calendar.subscriptions.sources[id]:null;
  if(collection==='activities'&&id&&!activitySource){
    // Activities remain editable independently of whether Calendar was opened.
    const date=dateInZone(value.start,snapshot.profile.data.zoneId);
    try {const reply=await session.request('/calendar-events?'+new URLSearchParams({fromDate:date,toDate:addDays(date,1)}));activitySource=reply.data.activitySources[id];}
    catch(error){if(error.status===401)throw error;}
    if(session!==api||!connected)return;
  }
  if (!begin(caption || i18nText(`record.${id?'edit':'new'}.${collection}`), { collection, id, etag: loaded.etag,originalProjectId:value.projectId, deletionLabel: value.summary, legacyLabelIds: collection === 'work-sessions' && !id && Array.isArray(value.labelIds) ? [...value.labelIds] : undefined })) return;
  if (['clients', 'projects', 'labels'].includes(collection)) field(i18nText("ui.name"), 'name', value.name, { required: true, max: 1000 });
  if (collection === 'clients') {field(i18nText("ui.color"), 'color', value.color || '#2563eb', { type: 'color', required: true });field(i18nText('clients.status'),'retired',String(!!value.retired),{choices:[['false',i18nText('clients.active')],['true',i18nText('clients.retired')]],hint:i18nText('clients.retire_help')});}
  if (collection === 'projects') {clientField(value.clientId);$('fields').append(createProjectIconPicker(value.icon));}
  if (collection === 'labels') field(i18nText("ui.color_optional"), 'color', value.color, { hint: i18nText("ui.hex_color_for_example_176653") });
  if (collection === 'tasks') {
    field(i18nText('tasks.title'), 'summary', value.summary, { required: true, max: 1024 });
    const source=snapshot.tasks.find(task=>task.id===id)?.sourceNote;
    editor.taskChoices=taskChoices;
    const current=editor;
    const openSource=originElement=>document.dispatchEvent(new CustomEvent(vaultNoteNavigation,{
      cancelable:true,detail:{entry:source,popup:true,guards:[()=>current===editor&&session===api],leave:[],originElement}
    }));
    editor.taskFields=taskEditorFields(field,value,()=>({...snapshot,tasks:snapshot.scope?.allTasks?snapshot.tasks:editor.taskChoices}),id,taskHomes,source,openSource);
  }
  if (collection === 'activities') {
    editor.taskChoices=taskChoices;
    const task = field(i18nText("ui.task"), 'taskId', value.taskId, { choices: [['', i18nText("ui.no_task")], ...taskChoices.map((v) => [v.id, taskPresentation(v).title])] });task.disabled = !!id;
    if (!id) {field(i18nText("ui.project_without_task"), 'projectId', value.projectId, { choices: [['', i18nText("ui.no_project")], ...projectChoices(snapshot.projects,snapshot.clients).map((v) => [v.id, v.name])] });}
    field(i18nText("ui.summary"), 'summary', value.summary, { max: 2000, multiline:true });
    timeFields(value, 'tracking');labelFields(value.labelIds);
    const source=activitySource;if(source)$('fields').prepend(element('p',i18nText('calendar.recorded_source',{title:source.title,calendar:source.calendarName,client:source.clientName}),'hint'));
  }
  if (collection === 'work-sessions') {
    sessionFields(value);timeFields(value, 'running');
  }
  showEditor();
}
async function openCalendarActivity(event,range) {
  ++calendarNavigation;
  const session=api;if(!connected||!canWrite||editor||$('editor').open)return;
  const summary=[event.title,event.description].filter(Boolean).join('\n\n');
  await openRecord('activities',null,{summary:summary.slice(0,2000),start:event.start,end:event.end},i18nText('calendar.create_activity'));
  if(session!==api||editor?.collection!=='activities'||editor.id!==null)return;
  editor.command='calendar-convert';editor.key=crypto.randomUUID();editor.calendarSource={event,...range};
  $('editor-notice').textContent=i18nText(event.allDay?'calendar.choose_interval':'calendar.review_interval')+(summary.length>2000?' '+i18nText('calendar.summary_shortened'):'');
  $('fields').prepend(element('p',i18nText('calendar.recorded_source',{title:event.title,calendar:event.calendarName,client:event.clientName}),'hint'));
  const project=$('field-projectId'),task=$('field-taskId');
  for(const option of [...project.options])if(option.value&&!snapshot.projects.some(value=>value.id===option.value&&value.clientId===event.clientId))option.remove();
  for(const option of [...task.options])if(option.value){const value=editor.taskChoices.find(value=>value.id===option.value),project=snapshot.projects.find(project=>project.id===value?.projectId);if(project&&project.clientId!==event.clientId)option.remove();}
  if(event.allDay){$('field-start').value='';$('field-end').value='';}
  const end=$('field-end');end.required=true;end.setAttribute('aria-label',i18nText('calendar.actual_end'));end.closest('label').firstChild.textContent=i18nText('calendar.actual_end');
}
function timeFields(value, ongoing) {
  if (editor.collection === 'work-sessions') {sessionTimeFields(value, ongoing);return;}
  const hint = i18nText("ui.local_date_and_time_in_for_example_2026_10_13t08_30_00_fractional_seconds_are_preserv", { value0: editor.zone });
  field(i18nText("ui.start_local_time"), 'start', localDateTime(value.start || new Date().toISOString(), editor.zone), { required: true, hint });
  field(i18nText("ui.end_local_time_blank_while", { value0: i18nText(ongoing==='running'?'state.running':'state.tracking') }), 'end', localDateTime(value.end, editor.zone));
}
function sessionTimeFields(value, ongoing) {
  const defaults = { start: value.start || new Date().toISOString().slice(0, 16) + ':00Z', end: value.end };
  const fields = ['start', 'end'].map((key) => {
    const precise = localDateTime(defaults[key], editor.zone);
    const input = field(key === 'start' ? i18nText("ui.start_local_time") : i18nText("ui.end_local_time_blank_while", { value0: i18nText(ongoing==='running'?'state.running':'state.tracking') }), key, precise.slice(0, 19), { type: 'datetime-local', required: key === 'start', hint: key === 'start' ? i18nText("ui.dates_and_times_use_start_cannot_be_in_the_future", { value0: editor.zone }) : undefined });
    input.step = '1';const displayed = input.value;
    const originalOffset = /([+-]\d{2}:\d{2}(?::\d{2})?)$/.exec(precise)?.[1] || '';
    const occurrence = field(i18nText("ui.time_occurrence", { value0: key === 'start' ? i18nText("ui.start") : i18nText("ui.end") }), key + 'Offset', '', { choices: [['', i18nText("ui.choose_occurrence")]] });
    const label = occurrence.closest('label');
    const update = () => {
      const offsets = localDateTimeOffsets(input.value, editor.zone),previous = occurrence.value;
      label.hidden = offsets.length < 2;occurrence.required = !label.hidden;occurrence.replaceChildren();
      for (const [offset, text] of [['', i18nText("ui.choose_occurrence")], ...offsets.map((offset, index) => [offset, i18nText("ui.occurrence_utc", { value0: index === 0 ? i18nText("ui.first") : i18nText("ui.second"), value1: offset })])]) {
        const option = element('option', text);option.value = offset;occurrence.append(option);
      }
      occurrence.value = input.value === displayed ? originalOffset : offsets.includes(previous) ? previous : '';
    };
    input.addEventListener('input', update);update();
    return { key, input, precise, displayed, originalOffset, occurrence, label };
  });
  // Native pickers show whole seconds. Preserve the original instant, including its
  // fractional seconds and DST occurrence, until that endpoint is changed.
  editor.timeValue = (key) => {
    const entry = fields.find((entry) => entry.key === key),offset = entry.label.hidden ? '' : entry.occurrence.value;
    return entry.input.value === entry.displayed && (entry.label.hidden || offset === entry.originalOffset) ?
    entry.precise : entry.input.value + (entry.input.value ? offset : '');
  };
}
async function changeCalendarSession(original, proposal, scope) {
  if (scope !== api || !connected || !begin(i18nText("ui.change_work_session"), { collection: 'work-sessions', id: original.id, etag: null, loading: true, calendarChange: true })) return;
  const state = editor;
  sessionFields(proposal);timeFields(proposal, 'running');freeze(true);$('save').disabled = true;
  setStatus(i18nText("ui.saving_work_session_changes"), 'working');
  $('editor-notice').textContent = i18nText("ui.moving_or_resizing_a_work_session_leaves_its_activities_unchanged");
  try {
    const loaded = await scope.request(`/work-sessions/${original.id}`);
    if (scope !== api || editor !== state) return;
    if (!sameSession(original, loaded.data)) throw new ApiError('STALE_VERSION', 412);
    state.etag = loaded.etag;state.loading = false;freeze(false);
    await saveEditor();
    if (scope === api && editor === state) {setStatus(i18nText("ui.work_session_change_needs_review"));showEditor();}
  } catch (error) {
    if (scope !== api || editor !== state) return;
    state.loading = false;state.reviewRequired = true;freeze(false);$('save').disabled = true;
    $('editor-error').textContent = errorText(error);$('editor-notice').textContent = i18nText("ui.your_proposed_times_are_kept_cancel_and_reopen_the_current_session_to_review_it_befor");
    setStatus(i18nText("ui.work_session_change_needs_review"));showEditor();
  }
}
async function openDelete(collection, id) {
  ++calendarNavigation;
  const session = api,loaded = await session.request(`/${collection}/${id}`);
  if (session !== api || !connected || !begin(i18nText("ui.delete_record"), { collection, id, etag: loaded.etag, remove: true })) return;
  $('fields').append(element('p', i18nText("ui.delete_681b54", { value0: loaded.data.name || loaded.data.summary || (collection === 'work-sessions' ? i18nText("ui.work_session_21aa04") : i18nText("ui.activity")), value1: collection === 'work-sessions' ? i18nText("ui.undo_will_be_available_for_ten_minutes") : i18nText("ui.this_cannot_be_undone_records_with_dependencies_may_be_rejected") })));
  $('save').textContent = i18nText("ui.delete");showEditor();
}
async function openStart(id) {
  const session=api;let taskChoices=snapshot.tasks;
  if(!snapshot.scope?.allTasks){
    try{taskChoices=(await session.page('/tasks')).items;}
    catch(error){if(session===api)setStatus(errorText(error));return;}
  }
  if(session!==api||!connected)return;
  if (!begin(i18nText("ui.start_tracking"), { command: 'start', key: crypto.randomUUID(), expected: snapshot.active.data })) return;
  field(i18nText("ui.task"), 'taskId', id, { required: true, choices: taskChoices.map((v) => [v.id, taskPresentation(v).title]) });
  field(i18nText("ui.summary"), 'summary', '', { max: 2000 });labelFields();$('save').textContent = i18nText("ui.start");
  if (snapshot.active.data) $('editor-notice').textContent = i18nText("ui.starting_this_task_stops_the_current_activity");showEditor();
}
function openStop() {
  const active = snapshot.active;
  if (!active.data || !begin(i18nText("ui.stop_tracking"), { command: 'stop', id: active.data.id, etag: active.etag, key: crypto.randomUUID() })) return;
  $('fields').append(element('p', i18nText("ui.stop_tracking_1e5b16", { value0: name(snapshot.tasks, active.data.taskId, 'summary') })));$('save').textContent = i18nText("ui.stop");showEditor();
}
$('stop').addEventListener('click',openStop);
for (const [id, collection] of [['add-client', 'clients'], ['add-project', 'projects'], ['add-label', 'labels'], ['add-activity', 'activities']]) $(id).addEventListener('click', () => {void openRecord(collection).catch((error) => setStatus(errorText(error)));});
function values() {
  const get = (key) => $('fields').querySelector(`[name="${key}"]`)?.value;
  const time = (key) => editor.timeValue ? editor.timeValue(key) : get(key);
  const labels = () => [...$('fields').querySelectorAll('[name="labelIds"]:checked')].map((node) => node.value);
  if (editor.command === 'stop' || editor.command === 'session-stop' || editor.remove) return undefined;
  if (editor.command === 'session-start') return { summary: get('summary'), clientId: get('clientId'), projectId: get('projectId') || null };
  if (editor.command === 'start') return { taskId: get('taskId'), summary: get('summary'), labelIds: labels(), expectedActiveId: editor.expected?.id ?? null, expectedActiveVersion: editor.expected?.version ?? null };
  switch (editor.collection) {
    case 'clients':return { name: get('name'), color: get('color'),retired:get('retired')==='true' };
    case 'projects':return { name: get('name'), clientId: get('clientId'), icon: $('fields').querySelector('[name=icon]:checked')?.value || null };
    case 'labels':return { name: get('name'), color: get('color') || null };
    case 'tasks':return { summary: get('summary'), clientId:get('clientId')||null,projectId: get('projectId') || null, parentTaskId: get('parentTaskId') || null, url: get('url') || null,...editor.taskFields.values() };
    case 'activities':return { ...(editor.id ? {} : { taskId: get('taskId') || null, projectId: get('taskId') ? null : get('projectId') || null }), summary: get('summary'), start: localDateTimeToInstant(get('start'), editor.zone), end: get('end') ? localDateTimeToInstant(get('end'), editor.zone) : null, labelIds: labels() };
    case 'work-sessions':return { ...(editor.legacyLabelIds?.length ? { labelIds: [...editor.legacyLabelIds] } : {}), clientId: get('clientId'), projectId: get('projectId') || null, summary: get('summary'), start: localDateTimeToInstant(time('start'), editor.zone), end: time('end') ? localDateTimeToInstant(time('end'), editor.zone) : null };
  }
}
function freeze(state) {
  for (const input of $('fields').querySelectorAll('input,select,textarea,.task-editor button')) input.disabled = state || editor.collection === 'activities' && !!editor.id && input.name === 'taskId';
  $('editor-delete').disabled = state || !connected || !canWrite || editor.uncertain || editor.reviewRequired;
}
async function saveEditor(event, remove = editor?.remove) {
  event?.preventDefault();const current = editor;
  if (!current || current.busy || current.loading || current.reviewRequired || current.session !== api) return;
  current.busy = true;$('save').disabled = true;$('cancel').disabled = true;$('editor-error').textContent = '';
  try {
    const body = remove ? undefined : current.uncertain ? current.payload : current.calendarSource?{fromDate:current.calendarSource.fromDate,toDate:current.calendarSource.toDate,eventVersion:current.calendarSource.event.eventVersion,activity:values()}:values();
    current.payload = body;freeze(true);
    const path = current.calendarSource?`/calendar-subscriptions/${current.calendarSource.event.subscriptionId}/events/${current.calendarSource.event.key}/activity`:current.command === 'session-start' ? '/work-sessions/start' : current.command === 'session-stop' ? `/work-sessions/${current.id}/stop` : current.command === 'start' ? '/activities/start' : current.command === 'stop' ? `/activities/${current.id}/stop` : `/${current.collection}${current.id ? '/' + current.id : ''}`;
    const method = current.command ? 'POST' : remove ? 'DELETE' : current.id !== null ? 'PUT' : 'POST';
    const saved = await current.session.request(path, { method, body, etag: current.etag, key: current.key, undo: current.collection === 'work-sessions' && (method === 'PUT' || method === 'DELETE') });
    if (current.session !== api || current !== editor) return;
    undoNotice.offer(saved.undo, current.session, remove ? i18nText("ui.work_session_deleted") : i18nText("ui.work_session_updated"));
    if (!current.calendarChange && !remove && (current.collection === 'work-sessions' || current.command === 'session-start')) calendar.rememberClient(saved.data?.clientId);
    editor = null;$('editor').close();$('fields').replaceChildren();
    connected = false;readOnlyWhileDisconnected();setStatus(i18nText("ui.refreshing_saved_changes"), 'working');
    // Acknowledged saves remain successful even if the following read fails.
    await refresh().catch(() => {});
  } catch (error) {
    if (current !== editor || current.session !== api) return;
    if (error.status === 401) {auth.clear(errorText(error));return;}
    $('editor-error').textContent = error instanceof ApiError ? errorText(error) : error.message;
    if (error.uncertain) {
      current.uncertain = true;
      if (current.key) {$('save').textContent = i18nText("ui.retry_same_command");$('editor-notice').textContent = i18nText("ui.the_outcome_is_unknown_retry_reuses_this_exact_command_and_cannot_record_it_twice");} else
      {$('editor-notice').textContent = i18nText("ui.the_outcome_is_unknown_cancel_and_refresh_to_review_the_records_before_making_another");}
    } else {current.uncertain = false;freeze(false);}
  } finally {
    if (current === editor) {current.busy = false;$('save').disabled = current.uncertain && !current.key;$('cancel').disabled = false;refreshLabelFields();}
  }
}
$('editor-form').addEventListener('submit', saveEditor);
$('editor-delete').addEventListener('click', () => {
  if (!editor || !['work-sessions','tasks'].includes(editor.collection) || !editor.id || editor.command || editor.remove || editor.busy || editor.loading || editor.uncertain || editor.reviewRequired || editor.session !== api || !connected || !canWrite) return;
  deleteCandidate = editor;
  $('editor-delete-confirm').querySelector('[value=delete]').disabled = false;
  $('editor-delete-title').textContent=i18nText(editor.collection==='tasks'?'tasks.delete':'ui.delete_work_session');
  $('editor-delete-description').textContent = i18nText('ui.delete_681b54', {value0: editor.deletionLabel || i18nText('ui.work_session_21aa04'), value1: i18nText(editor.collection==='tasks'?'ui.this_cannot_be_undone_records_with_dependencies_may_be_rejected':'ui.undo_will_be_available_for_ten_minutes')});
  $('editor-delete-confirm').returnValue = '';$('editor-delete-confirm').showModal();
});
$('editor-delete-confirm').addEventListener('close', () => {
  const candidate = deleteCandidate;deleteCandidate = null;
  if ($('editor-delete-confirm').returnValue === 'delete' && candidate && candidate === editor && candidate.session === api && !candidate.busy && !candidate.uncertain && connected && canWrite) void saveEditor(null, true);
  else if (candidate && candidate === editor && $('editor').open) $('editor-delete').focus();
});
$('cancel').addEventListener('click', () => {if (editor?.busy) return;editor = null;$('editor').close();$('fields').replaceChildren();});
$('editor').addEventListener('cancel', (event) => {if (editor?.busy) event.preventDefault();else {editor = null;$('fields').replaceChildren();}});
function displayedSession() {return focusedCurrentSession(snapshot,currentFocus());}
function updateSessionActions() {
  const active = snapshot?.activeWorkSession.data,session = displayedSession(),writable = connected && canWrite;
  $('session-start').disabled = !writable || !!active;$('session-start').hidden = !!active;
  $('session-stop').disabled = !writable || !active;$('session-stop').hidden = !active;
  $('session-new').disabled = !writable;
  for (const id of ['session-edit', 'session-delete']) $(id).disabled = !writable || !session;
}
function renderSession() {
  const active = snapshot.activeWorkSession.data,session = displayedSession();
  const outside = session && currentFocus() && !currentFocus().clientIds.includes(session.clientId);
  $('work-session-state').textContent = active ? i18nText("ui.running") : i18nText("ui.stopped");
  $('work-session-state').className = `badge rounded-pill ${active ? 'text-bg-success' : 'text-bg-secondary'}`;
  $('work-session-title').textContent = outside ? i18nText('focus.running_outside') : session?.summary || i18nText("ui.your_work_session");
  $('work-session').style.setProperty('--session-color', snapshot.clients.find((client) => client.id === session?.clientId)?.color || 'var(--accent)');
  const zone = snapshot.profile.data.zoneId;
  $('work-session-current').textContent = outside ? '' : session ? `${[name(snapshot.clients, session.clientId), session.projectId ? name(snapshot.projects, session.projectId) : null].filter(Boolean).join(' · ')} · ${active ? i18nText("ui.started_fdc851") : ''}${instantText(session.start, zone)}${session.end ? ' → ' + instantText(session.end, zone) : ''}` : '';

  $('work-session-timing').hidden = !session;
  updateSessionActions();
  renderSessionTime();
}
function renderSessionTime() {
  if (!snapshot || document.hidden || $('workspace').hidden) return;
  const elapsed = connected ? BigInt(Math.max(0, Math.floor(performance.now() - snapshotAt))) * 1000000n : 0n;
  const session = displayedSession();
  if (connected) activeAsOf = instantNanos(snapshot.report.generatedAt) + elapsed;
  if (session) $('work-session-elapsed').textContent = displayNanos(sessionTimeNanos(session, [], activeAsOf).duration);
  const active=snapshot.active.data;
  $('active-elapsed').textContent=active?displayNanos(activeAsOf>instantNanos(active.start)?activeAsOf-instantNanos(active.start):0n):'';
  tasks.tick(activeAsOf);
  track.tick(activeAsOf);
}
$('session-start').addEventListener('click', () => {
  if (!connected || snapshot.activeWorkSession.data || !begin(i18nText("ui.start_work_session"), { command: 'session-start', key: crypto.randomUUID() })) return;
  sessionFields({});$('save').textContent = i18nText("ui.start");showEditor();
});
$('session-stop').addEventListener('click', () => {
  const active = snapshot.activeWorkSession;if (!connected || !active.data || !begin(i18nText("ui.stop_work_session"), { command: 'session-stop', id: active.data.id, etag: active.etag, key: crypto.randomUUID() })) return;
  $('fields').append(element('p', i18nText("ui.stopping_your_work_session_activity_timers_remain_running")));showEditor();void saveEditor();
});
for (const [id, work] of [['session-new', () => openRecord('work-sessions')], ['session-edit', () => openRecord('work-sessions', displayedSession().id)], ['session-delete', () => openDelete('work-sessions', displayedSession().id)]]) $(id).addEventListener('click', () => {if (connected && canWrite) void work().catch((error) => setStatus(errorText(error)));});
for (const [id, glyph, label] of [['session-start', 'start', i18nText("ui.start_work_session")], ['session-stop', 'stop', i18nText("ui.stop_work_session")], ['session-new', 'add', i18nText("ui.record_work_session")], ['session-edit', 'edit', i18nText("ui.edit_work_session")], ['session-delete', 'delete', i18nText("ui.delete_work_session")]]) iconButton($(id), glyph, label);
setInterval(renderSessionTime, 1000);
window.addEventListener('pagehide', () => auth.suspend());
window.addEventListener('pageshow', (event) => {if (event.persisted) void auth.initialize();});
$('status-icon').append(icon('refresh'));
iconButton($('collapse-activities'), 'collapse', i18nText("ui.hide_activities"));
iconButton($('expand-activities'), 'expand', i18nText("ui.show_activities"));
dateNavigation($('week-toolbar').querySelector('.calendar-controls'),{input:$('week-date'),previous:$('week-previous'),current:$('week-today'),next:$('week-next'),previousLabel:i18nText('ui.previous_week'),currentLabel:i18nText('ui.today'),nextLabel:i18nText('ui.next_week')});
iconButton($('add-activity'),'add',i18nText('ui.add_time'));
$('stop').prepend(icon('stop'));
void auth.initialize().finally(finishSignInRefresh);
