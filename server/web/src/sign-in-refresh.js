const parameter = 'refresh-ui';
const dialog = document.getElementById('sign-in-refresh');
let navigating = false;
dialog?.addEventListener('cancel', event => event.preventDefault());

function show() {
  if (dialog && !dialog.open) dialog.showModal();
}

export function refreshAfterSignIn() {
  const url = new URL(location.href);
  url.searchParams.set(parameter, 'sign-in');
  show();
  location.replace(url);
  navigating = true;
}

export function resumeSignInRefresh() {
  const url = new URL(location.href);
  if (!dialog || url.searchParams.get(parameter) !== 'sign-in') return;
  url.searchParams.delete(parameter);
  history.replaceState(history.state, '', url);
  show();
}

export function finishSignInRefresh() {
  if (!navigating) dialog?.close();
}
