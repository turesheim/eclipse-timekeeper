const parameter = 'refresh-ui';
const dialog = document.getElementById('sign-in-refresh');
let navigating = false;
let retryMethod = null;
dialog?.addEventListener('cancel', event => event.preventDefault());

function show() {
  if (dialog && !dialog.open) dialog.showModal();
}

export function refreshAfterSignIn(method) {
  const url = new URL(location.href);
  // Carry only a fixed form hint across the reload. No credential or account data.
  url.searchParams.set(parameter, method === 'token' ? 'token-sign-in' : 'sign-in');
  show();
  location.replace(url);
  navigating = true;
}

export function resumeSignInRefresh() {
  const url = new URL(location.href);
  const value = url.searchParams.get(parameter);
  if (!dialog || !['sign-in', 'token-sign-in'].includes(value)) return;
  retryMethod = value === 'token-sign-in' ? 'token' : 'login';
  url.searchParams.delete(parameter);
  history.replaceState(history.state, '', url);
  show();
}

export function takeSignInRetry() {
  const method = retryMethod;
  retryMethod = null;
  return method;
}

export function finishSignInRefresh() {
  if (!navigating) dialog?.close();
}
