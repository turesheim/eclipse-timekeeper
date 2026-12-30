import { t as i18nText } from "./i18n.js";import { renderAccount } from './account.js';
import { settingsView } from './settings-view.js';
import { node, link } from './account-ui.js';
import { icon } from './icons.js';
import { createArchiveDownloads } from './archive-download.js';
const $ = (id) => document.getElementById(id);
let context = null,generation = 0,navigation = 0,view = null,acceptedHash = '';
function disposeView() {for (const cleanup of view?.cleanup || []) cleanup();view = null;}
function route() {return location.hash === '#main-content' ? acceptedHash : location.hash;}
function writeRoute(hash) {if (location.hash !== hash) history.pushState(null, '', location.pathname + location.search + hash);}
export function canDiscardAccountChanges() {
  return !view?.dirty.size || window.confirm(i18nText("ui.discard_unsaved_account_changes"));
}
function canLeaveAccount() {
  if (view?.busy) {$('account-error').textContent = i18nText("ui.wait_for_the_current_change_to_finish_before_navigating");return false;}
  return canDiscardAccountChanges();
}
export function closeAccount() {
  ++generation;++navigation;context?.archiveDownloads.close();context = null;disposeView();acceptedHash = '';
  $('account-page').hidden = true;$('account-content').replaceChildren();$('account-navigation').replaceChildren();
  $('account-error').replaceChildren();$('account-heading').textContent = '';$('account-identity').textContent = '';$('users-link').hidden = true;
}
export async function connectAccount(session, account, signOut, updateAccount, refreshProfile, renderCalendars, renderLabels, renderFocus, renderCatalog, beforeNavigate, changePassword) {
  closeAccount();context = { session, account, signOut, updateAccount, refreshProfile, renderCalendars, renderLabels, renderFocus, renderCatalog, beforeNavigate, changePassword,
    archiveDownloads: createArchiveDownloads(session) };
  $('users-link').hidden = !account.administrator || !account.permissions?.includes('write');
  await show(route(), false);
}
export function markActiveWorkspaceTab() {
  const workspace = $('workspace');
  for (const button of $('workspace-view-links').querySelectorAll('[data-tab]')) {
    const selected = !workspace.hidden && button.dataset.tab === workspace.dataset.view;
    button.classList.toggle('active', selected);
    if (selected) button.setAttribute('aria-current', 'page');else button.removeAttribute('aria-current');
  }
}
export async function returnToWorkspace(button) {
  if (!$('workspace').hidden) return true;
  if (!await show('#tracking', true, button)) return false;
  writeRoute('#tracking');
  return true;
}
async function show(hash, ask = true, focus = $('workspace-navigation')) {
  if (!context) return false;
  const requested = ++navigation;
  if (ask && !canLeaveAccount()) {writeRoute(acceptedHash);return false;}
  const allowed = !ask || !context.beforeNavigate || await context.beforeNavigate();
  if (requested !== navigation) return false;
  if (!allowed || document.querySelector('dialog[open]')) {writeRoute(acceptedHash);return false;}
  if (hash === '#administration' || hash.startsWith('#users')) {
    const legacy = /^#users(?:\/(?:new|[A-Za-z0-9_-]{1,1100}))?$/.test(hash) ? hash : '';
    location.assign('/admin/' + legacy);return;
  }
  acceptedHash = hash;const current = ++generation,scope = context;
  disposeView();
  const valid = () => generation === current && context === scope;
  const page = hash.startsWith('#account') ? 'account' : 'tracking';
  $('account-content').replaceChildren();$('account-error').replaceChildren();$('account-navigation').replaceChildren();
  $('account-content').setAttribute('aria-busy', 'false');
  $('workspace').hidden = page !== 'tracking';$('account-page').hidden = page === 'tracking';
  markActiveWorkspaceTab();
  if (page === 'tracking') {focus.focus();return true;}
  $('account-heading').textContent = i18nText("ui.my_account");
  $('account-identity').textContent = i18nText("ui.signed_in_as_your_work_data_is_private_to_your_account", { value0: scope.account.username || scope.account.displayName });
  $('account-heading').focus();
  view = settingsView({ root: $('account-content'), session: scope.session, account: scope.account, valid, feedback: $('account-error'),
    changed(account) {scope.account = { ...scope.account, ...account };scope.updateAccount(scope.account);$('account-identity').textContent = i18nText("ui.signed_in_as_your_work_data_is_private_to_your_account", { value0: scope.account.username || scope.account.displayName });},
    signOut: scope.signOut, refreshProfile: scope.refreshProfile, navigate: (next) => {location.hash = next;},
    reload: () => void show(acceptedHash)
  });
  view.archiveDownloads = scope.archiveDownloads;
  view.changePassword = scope.changePassword;
  const currentView = view;
  if (!view.canWrite) view.root.append(node('p', i18nText("ui.this_session_is_read_only_sign_in_with_your_password_to_change_settings"), 'alert alert-info'));
  if (page === 'account') {
    const part = ['profile', 'snippets', 'typography', 'password', 'passkeys', 'tokens', 'data', 'import', 'calendars', 'labels', 'clients', 'projects', 'focus', 'notes', 'storage', 'task-providers', 'remarkable'].includes(hash.split('/')[1]) ? hash.split('/')[1] : 'profile';
    for (const [key, title] of [['profile', i18nText("ui.profile")], ['snippets', i18nText('snippets.title')], ['typography', i18nText('typography.title')], ['password', i18nText("ui.password")], ['passkeys', i18nText("ui.passkeys")], ['calendars', i18nText('calendar.subscriptions')], ['task-providers',i18nText('task_providers.title')], ['remarkable',i18nText('remarkable.title')], ['notes', i18nText('notes.title')], ['storage',i18nText('storage.title')], ['clients', i18nText('ui.clients')], ['projects', i18nText('ui.projects')], ['labels', i18nText('ui.labels')], ['focus', i18nText('focus.title')], ['tokens', i18nText("ui.api_tokens")], ['data', i18nText("ui.your_data")], ['import', i18nText("ui.import")]]) {
      const item = link(title, `#account/${key}`, 'nav-link');if (key === part) {item.classList.add('active');item.setAttribute('aria-current', 'page');}
      if (key === 'remarkable') item.prepend(icon('remarkable'), ' ');
      $('account-navigation').append(item);
    }
    await view.run(() => ['clients','projects'].includes(part) ? scope.renderCatalog(currentView,part) : part === 'calendars' ? scope.renderCalendars(currentView) : part === 'labels' ? scope.renderLabels(currentView) : part === 'focus' ? scope.renderFocus(currentView) : renderAccount(currentView, part));
  }
}
window.addEventListener('hashchange', () => {if (context) void show(route());});
window.addEventListener('beforeunload', (event) => {if (view?.dirty.size || view?.busy) {event.preventDefault();event.returnValue = '';}});
