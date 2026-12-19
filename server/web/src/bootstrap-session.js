// The verified login and profile are usable only once in this document. Never
// retain account context across a navigation or a back/forward cache restore.
let pending = null, available = true;
export function stageBootstrapSession(account, profile) {
  if(available)pending={account,profile};
}
export function takeBootstrapSession() {
  const value=pending;pending=null;available=false;return value;
}
window.addEventListener('pagehide',takeBootstrapSession);
