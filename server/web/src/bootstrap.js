import {setLocale,applyTranslations} from './i18n.js';
import {installTooltips} from './tooltips.js';
import {resumeSignInRefresh,finishSignInRefresh} from './sign-in-refresh.js';
import {Api,ApiError} from './api.js';
import {stageBootstrapSession} from './bootstrap-session.js';
installTooltips();
window.addEventListener('timekeeper-theme-options',()=>applyTranslations());
applyTranslations();
resumeSignInRefresh();

// Load the verified account preference before evaluating the entry module so
// static UI options use the account language. Only Desktop consumes the handoff.
const entry=document.querySelector('script[data-timekeeper-entry]').dataset.timekeeperEntry;
{
  const bootstrapApi=new Api();let account;
  const cancel=()=>bootstrapApi.close();window.addEventListener('pagehide',cancel,{once:true});
  try {
    account=(await bootstrapApi.request('/auth/session')).data;
    if(!account.ownerId||account.ownerId!==bootstrapApi.owner)throw new ApiError('UNAVAILABLE');
    setLocale(account.locale);
    const profile=await bootstrapApi.request('/me');
    if(profile.data.ownerId!==account.ownerId)throw new ApiError('OWNER_CHANGED',401);
    setLocale(profile.data.locale);
    window.timekeeperTypography?.connect(account.ownerId);
    window.timekeeperTypography?.receive(profile);
    if(entry.endsWith('/web/app.js'))stageBootstrapSession(account,profile);
  } catch(error) {
    if(!account&&error.status===401&&document.getElementById('login')) {
      window.timekeeperTypography?.disconnect();
      document.getElementById('startup').hidden=true;document.getElementById('login').hidden=false;
    }
    // Public sign-in remains available if the initial reads fail.
  } finally {window.removeEventListener('pagehide',cancel);bootstrapApi.close();}
}
applyTranslations();
try {await import(entry);}
catch (error) {finishSignInRefresh();throw error;}

// Reports and Administration also refresh account sizes when
// returning to the tab. The API pins the owner so a switched/expired session
// clears its old font preference rather than showing another account's sizes.
document.addEventListener('visibilitychange', async () => {
  const preferences = window.timekeeperTypography, owner = preferences?.profile()?.data.ownerId;
  if (document.hidden || !owner) return;
  const api = new Api(null, undefined, {ownerId: owner});
  try {preferences.receive(await api.request('/me'));}
  catch (error) {if (error.status === 401 && preferences.profile()?.data.ownerId === owner) preferences.disconnect();}
  finally {api.close();}
});
