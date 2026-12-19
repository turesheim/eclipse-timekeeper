import {t,getLocale} from '../web/i18n.js';
import {node,section,table,button,link,form,field,passwordField} from '../web/account-ui.js';
import {authorizationTarget} from '../web/task-provider-authorization.js';

export async function renderInternetAccounts(view){
  let loaded=await view.session.request('/admin/internet-accounts');if(!view.valid())return;
  let formEtag=loaded.etag;const registrations=new Map();
  const status=section(view,t('task_providers.title')),feedback=node('p'),pending=node('p','','hint'),summary=node('div');feedback.setAttribute('role','status');pending.setAttribute('role','status');
  const checkFeedback=node('p','','form-feedback');checkFeedback.setAttribute('role','status');
  const check=button(t('internet_admin.check'),()=>void view.run(async()=>{
    check.textContent=t('internet_admin.checking');checkFeedback.textContent=t('internet_admin.checking');
    try{
      const reply=await view.session.request('/admin/internet-accounts?check=true',{timeout:20000});if(!view.valid())return;loaded=reply;paint();
      checkFeedback.textContent=t(loaded.data.mode==='DIRECT'?'internet_admin.checked_direct':'internet_admin.checked_managed');
    }finally{if(view.valid())check.textContent=t('internet_admin.check');}
  },{submit:check,feedback:checkFeedback}));
  status.append(node('p',t('internet_admin.help'),'hint'),node('p',t('internet_admin.not_sso'),'hint'),feedback,pending,summary,check,' ',link(t('internet_admin.public_address_action'),'#settings'),checkFeedback);
  function registrationStatus(provider){
    const saved=loaded.data.saved,id=!!saved[provider+'ClientId']?.trim(),secret=!!saved[provider+'ClientSecretConfigured'];
    const state=id&&secret?'saved':id?'missing_secret':secret?'missing_id':'optional';
    return t('internet_admin.registration_'+state,{provider:t('internet_accounts.'+provider)});
  }
  const configured=value=>t(value===null?'internet_admin.not_checked':value?'ui.configured':'ui.not_configured');
  function paintRegistration(provider,fields){
    fields.status.textContent=fields.clear?t('internet_admin.provider_remove_pending',{provider:t('internet_accounts.'+provider)}):registrationStatus(provider);
    fields.remove.hidden=!fields.clear&&(!loaded.data.saved[provider+'ClientSecretConfigured']||!!fields.secret.value);
    fields.remove.textContent=t(fields.clear?'internet_admin.provider_keep_secret':'internet_admin.provider_clear_secret',{provider:t('internet_accounts.'+provider)});
  }
  function paint(){
    const data=loaded.data;feedback.textContent=t('internet_admin.status_'+data.status.toLowerCase());feedback.className=['PUBLIC_ORIGIN_REQUIRED','CALLBACK_INVALID','REGISTRATION_REQUIRED','UNAVAILABLE'].includes(data.status)?'alert alert-warning':'hint';
    pending.textContent=t(data.restartRequired?'internet_admin.restart_required':'internet_admin.active');
    summary.replaceChildren(table([t('ui.setting'),t('internet_admin.current')],[
      [t('internet_admin.active_mode'),t(data.mode==='SHARED'?'internet_admin.shared':'internet_admin.direct')],
      [t('ui.public_https_address'),data.publicOrigin||t('ui.not_configured')],
      [t('internet_admin.return_address'),data.callbackUrl||t('ui.not_configured')],
      [t('internet_admin.service'),data.mode==='DIRECT'?t('internet_admin.not_used'):data.serviceUrl||t('internet_admin.project_discovery')],
      [t('internet_admin.google_redirect'),data.googleRedirectUrl||t('internet_admin.check_for_address')],
      [t('internet_admin.microsoft_redirect'),data.mode==='DIRECT'?data.callbackUrl||t('ui.not_configured'):data.serviceUrl?data.serviceUrl+'/oauth/microsoft/callback':t('internet_admin.check_for_address')],
      [t('internet_admin.google_registration'),configured(data.googleConfigured)],
      [t('internet_admin.microsoft_registration'),configured(data.microsoftConfigured)]
    ]));
    for(const [provider,fields]of registrations)paintRegistration(provider,fields);
  }
  paint();
  if(loaded.data.canEdit){
    let savedDraft;
    const editor=form(view,t('internet_admin.edit'),t('ui.save_settings'),async({value,feedback})=>{
      const body={mode:mode.value,serviceUrl:service.value.trim()||null,currentPassword:proof.value};
      for(const [provider,fields]of registrations){
        body[provider+'ClientId']=fields.id.value.trim();body[provider+'SecretAction']=fields.secret.value?'REPLACE':fields.clear?'CLEAR':'PRESERVE';
        if(fields.secret.value)body[provider+'ClientSecret']=fields.secret.value;
      }
      for(const fields of registrations.values())fields.remove.disabled=true;
      let reply;try{reply=await view.session.request('/admin/internet-accounts',{method:'PUT',etag:formEtag,body});}finally{if(view.valid())for(const fields of registrations.values())fields.remove.disabled=false;}
      if(!view.valid())return;
      loaded=reply;formEtag=reply.etag;proof.value='';
      for(const fields of registrations.values()){fields.secret.value='';fields.clear=false;}
      view.clean(value);savedDraft=draft();paint();feedback.textContent=t(loaded.data.restartRequired?'internet_admin.restart_required':'internet_admin.active');
    });
    editor.value.append(node('p',t('internet_admin.edit_help'),'hint'));
    const saved=loaded.data.saved,mode=field(editor.value,t('internet_admin.mode'),saved.mode,{choices:[['SHARED',t('internet_admin.shared')],['DIRECT',t('internet_admin.direct')]]});
    const help=node('p','','alert alert-info');editor.value.append(help);
    const managed=node('div');editor.value.append(managed);const service=field(managed,t('internet_admin.service_override'),saved.serviceUrl,{type:'url',required:false,maxLength:2048});
    const direct=node('div');editor.value.append(direct);
    for(const provider of ['google','microsoft']){
      const group=node('fieldset');group.append(node('legend',t('internet_accounts.'+provider),'h5'));direct.append(group);
      const id=field(group,t('internet_admin.provider_client_id',{provider:t('internet_accounts.'+provider)}),saved[provider+'ClientId']||'',{required:false,maxLength:1024});
      const callback=field(group,t('internet_admin.direct_callback'),loaded.data.callbackUrl,{required:false});callback.readOnly=true;
      const status=node('p',registrationStatus(provider),'hint');status.setAttribute('role','status');status.dataset.oauthRegistration=provider;group.append(status);
      const secret=field(group,t('internet_admin.provider_new_secret',{provider:t('internet_accounts.'+provider)}),'',{type:'password',required:false,autocomplete:'section-'+provider+' new-password',maxLength:16384});
      const fields={id,secret,status,clear:false};fields.remove=button('',()=>{fields.clear=!fields.clear;view.dirty.add(editor.value);paintRegistration(provider,fields);},'btn btn-outline-secondary btn-sm mb-3');group.append(fields.remove);
      secret.addEventListener('input',()=>{fields.clear=false;paintRegistration(provider,fields);});registrations.set(provider,fields);paintRegistration(provider,fields);
      view.cleanup.add(()=>{secret.value='';});
    }
    const updateMode=()=>{const shared=mode.value==='SHARED';help.textContent=t('internet_admin.managed_help');help.hidden=!shared;managed.hidden=!shared;direct.hidden=shared;};mode.addEventListener('change',updateMode);updateMode();
    const proof=passwordField(editor.value,t('ui.current_administrator_password'),true);proof.autocomplete='section-internet-accounts current-password';
    view.cleanup.add(()=>{proof.value='';});editor.finish();
    function draft(){return JSON.stringify([mode.value,service.value,...[...registrations.values()].flatMap(fields=>[fields.id.value,fields.secret.value,fields.clear])]);}
    savedDraft=draft();
    const verification=section(view,t('internet_admin.verify_title'));
    verification.append(node('p',t('internet_admin.verify_help'),'hint'));
    const calendars=field(verification,t('internet_admin.verify_calendars'),true,{type:'checkbox'}),tasks=field(verification,t('internet_admin.verify_tasks'),true,{type:'checkbox'}),writes=field(verification,t('internet_admin.verify_writes'),false,{type:'checkbox'});
    const updateWrites=()=>{writes.disabled=!tasks.checked;if(!tasks.checked)writes.checked=false;};tasks.addEventListener('change',updateWrites);
    const feedback=node('p','','form-feedback');feedback.setAttribute('role','status');verification.append(feedback);
    for(const provider of ['google','microsoft']){
      const verify=button(t('internet_admin.verify_provider',{provider:t('internet_accounts.'+provider)}),()=>void view.run(async()=>{
        if(draft()!==savedDraft)throw new Error(t('internet_admin.verify_save_first'));
        if(!calendars.checked&&!tasks.checked)throw new Error(t('internet_admin.verify_choose_service'));
        const reply=await view.session.request('/task-providers/'+provider+'/authorize',{method:'POST',timeout:60000,body:{verification:true,services:{calendars:calendars.checked,tasks:tasks.checked},language:getLocale().startsWith('nb')?'nb':'en',...(provider==='google'?{direction:writes.checked?'TWO_WAY':'IMPORT'}:{})}});
        if(!view.valid())return;
        if(draft()!==savedDraft)throw new Error(t('internet_admin.verify_save_first'));
        const target=authorizationTarget(provider,reply.data.authorizationUrl,reply.data.authorizationOrigin);proof.value='';view.clean(editor.value);location.assign(target);
      },{submit:verify,feedback,write:true,authorization:true}));verification.append(verify,' ');
    }
  }else status.append(node('p',t('ui.sign_in_with_your_account_password_or_a_passkey_to_change_service_settings_an_api_tok'),'alert alert-info'));
  const guide=section(view,t('internet_admin.google_setup'));
  for(const mode of ['managed','direct']){
    guide.append(node('h3',t(mode==='managed'?'internet_admin.shared':'internet_admin.direct'),'h5'),node('p',t('internet_admin.'+(mode==='managed'?'managed_help':'self_managed_help')),'hint'));
    guide.append(link(t('internet_admin.guide'),`https://github.com/turesheim/eclipse-timekeeper/blob/main/docs/operations/SHARED-SIGN-IN.md#${mode}`));
  }
  guide.append(node('h3',t('internet_accounts.google'),'h5'),node('p',t('internet_admin.step_google_project'),'hint'));
  const googleLinks=node('p');
  googleLinks.append(link(t('internet_admin.google_console'),'https://console.cloud.google.com/auth/clients'),' · ',
    link('Google Calendar API','https://console.cloud.google.com/apis/library/calendar-json.googleapis.com'),' · ',
    link('Google Tasks API','https://console.cloud.google.com/apis/library/tasks.googleapis.com'));
  guide.append(googleLinks,node('h3',t('internet_accounts.microsoft'),'h5'),
    link(t('internet_admin.microsoft_console'),'https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade'));
  guide.append(node('p',t('internet_admin.microsoft_accounts'),'hint'),node('p',t('internet_admin.live_check'),'hint'));
}
