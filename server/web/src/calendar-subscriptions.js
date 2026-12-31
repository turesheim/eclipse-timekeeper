import {activeClients,clientChoices} from './client-state.js';
import {focusIncludes} from './focus-model.js';
import {calendarSourceFailure} from './calendar-source-status.js';
import {calendarDescription,calendarLocation} from './tooltip-description.js';
import {calendarTodo,calendarItemStatus,calendarItemWhen} from './calendar-item.js';
import {EventNoteEditor,eventNoteButton,eventNoteIndicator} from './event-note-editor.js';
import {dateTimeFormat} from './formatters.js';
import {getLocale,t} from './i18n.js';
import {addDays,instantText} from './model.js';
import {icon,iconButton} from './icons.js';
import {clientColors} from './calendar-model.js';

const node=(tag,text,className)=>{const value=document.createElement(tag);if(text!==undefined)value.textContent=text;if(className)value.className=className;return value;};
const button=(label,action,classes='btn btn-outline-secondary')=>{const value=node('button',label,classes);value.type='button';value.addEventListener('click',action);return value;};
const errorText=error=>error?.message||t('calendar.error.CALENDAR_CONNECTION_FAILED');
export const calendarFailure=code=>t('calendar.error.'+code);

function calendarSharingGuide() {
  const guide=node('section',undefined,'calendar-sharing-guide'),title=node('h3',t('calendar.sharing.title'));title.id='calendar-sharing-title';guide.setAttribute('aria-labelledby',title.id);
  guide.append(title,node('p',t('calendar.sharing.privacy'),'hint'));
  for(const [provider,steps,url]of [
    ['microsoft',3,'https://support.microsoft.com/en-gb/outlook/share-your-calendar-in-outlook-on-the-web'],
    ['google',2,'https://support.google.com/calendar/answer/37648'],
    ['apple',3,'https://support.apple.com/en-gb/guide/icloud/mm6b1a9479/icloud']
  ]) {
    const details=node('details'),list=node('ol');details.append(node('summary',t(`calendar.sharing.${provider}.title`)));
    for(let step=1;step<=steps;step++)list.append(node('li',t(`calendar.sharing.${provider}.step${step}`)));
    const help=node('a',t(`calendar.sharing.${provider}.help`));help.href=url;help.target='_blank';help.rel='noopener noreferrer';
    const reference=node('p');reference.append(help);details.append(list,node('p',t(`calendar.sharing.${provider}.note`),'hint'),reference);guide.append(details);
  }
  const tasks=node('details');tasks.append(node('summary',t('calendar.sharing.tasks.title')));
  for(const key of ['support','providers','setup'])tasks.append(node('p',t('calendar.sharing.tasks.'+key)));
  guide.append(tasks);return guide;
}

export function styleCalendarEvent(element,event) {
  const imported=!!event.activityIds?.length,colors=clientColors(event.color);
  element.dataset.imported=String(imported);
  element.style.setProperty('--client-color',colors.background);
}

/** Authenticated calendar loading and dialogs never replace an open activity draft. */
export class CalendarSubscriptions {
  constructor(root,callbacks) {
    this.root=root;this.callbacks=callbacks;this.generation=0;this.rows=[];this.events=[];this.sources={};this.managementGeneration=0;this.busy=new Set();
    this.eventNoteEditor=new EventNoteEditor(root,{...callbacks,onNotesChanged:()=>{void this.load();callbacks.onNotesChanged?.();}},'week');
    this.panel=node('section',undefined,'card account-card calendar-subscriptions');this.panel.setAttribute('aria-labelledby','calendar-subscriptions-title');
    const heading=node('div',undefined,'calendar-subscriptions-heading');this.title=node('h2',t('calendar.subscriptions'));this.title.id='calendar-subscriptions-title';
    this.add=button(t('calendar.add'),()=>this.run(()=>this.edit()),'btn btn-primary');this.add.id='calendar-subscription-add';this.add.dataset.calendarAction='add';this.add.prepend(icon('calendar-plus'),' ');
    heading.append(this.title,this.add);this.list=node('ul',undefined,'calendar-subscription-list');this.list.id='calendar-subscription-list';
    this.message=node('p',undefined,'hint');this.message.id='calendar-subscriptions-message';this.message.setAttribute('role','status');
    this.content=node('div',undefined,'calendar-subscriptions-content');this.content.id='calendar-subscriptions-content';this.content.append(node('p',t('calendar.explanation'),'hint'),node('p',t('calendar.sharing.setup')),this.list,calendarSharingGuide());this.panel.append(heading,this.content,this.message);
    this.allDay=node('section',undefined,'calendar-all-day-plans');this.allDay.hidden=true;this.allDay.setAttribute('aria-labelledby','calendar-all-day-title');
    this.sourceWarnings=node('div',undefined,'alert alert-warning');this.sourceWarnings.id='calendar-source-warnings';this.sourceWarnings.setAttribute('role','status');this.sourceWarnings.hidden=true;
    root.querySelector('.calendar-scroll').before(this.sourceWarnings,this.allDay);
    this.dialog=node('dialog',undefined,'app-dialog shadow-lg');this.dialog.id='calendar-subscription-editor';this.dialog.setAttribute('aria-labelledby','calendar-subscription-editor-title');
    this.form=node('form');
    for(const event of ['input','change'])this.form.addEventListener(event,()=>this.managementView?.dirty.add(this.form));
    this.form.addEventListener('submit',event=>{event.preventDefault();void this.save();});
    this.formTitle=node('h2');this.formTitle.id='calendar-subscription-editor-title';this.fields=node('div');
    this.formError=node('p',undefined,'error');this.formError.setAttribute('role','alert');this.formHint=node('p',undefined,'hint');
    this.submit=node('button',t('ui.save'),'btn btn-primary');this.submit.type='submit';this.submit.id='calendar-subscription-save';
    this.cancel=button(t('ui.cancel'),()=>this.cancelEditor());const actions=node('div',undefined,'dialog-actions');actions.append(this.cancel,this.submit);
    this.form.append(this.formTitle,this.fields,this.formHint,this.formError,actions);this.dialog.append(this.form);
    this.dialog.addEventListener('cancel',event=>{event.preventDefault();this.cancelEditor();});
    this.dialog.addEventListener('close',()=>{const origin=this.draft?.origin;this.draft=null;this.managementView?.clean(this.form);this.fields.replaceChildren();this.formError.textContent='';this.formHint.textContent='';if(origin&&this.managementView?.valid())this.findAction(origin)?.focus();});
    this.details=node('dialog',undefined,'app-dialog shadow-lg calendar-event-details');this.details.id='calendar-event-details';this.details.setAttribute('aria-labelledby','calendar-event-title');root.append(this.details);
    this.details.addEventListener('close',()=>{if(this.details.open)return;const event=this.selected,date=this.originDate;this.selected=null;this.originDate=null;this.details.replaceChildren();if(event&&!root.hidden&&!document.querySelector('dialog[open]'))(root.querySelector(`[data-calendar-event-key="${event.key}"][data-calendar-subscription-id="${event.subscriptionId}"]${date?`[data-date="${date}"]`:''}`)||root.querySelector('#calendar-date'))?.focus();});
    window.addEventListener('beforeunload',event=>{if(this.dirty()){event.preventDefault();event.returnValue='';}});
  }
  mount(view) {
    this.managementView=view;++this.managementGeneration;
    view.root.append(this.panel,this.dialog);this.paint();this.show();
    view.cleanup.add(()=>{
      this.managementView=null;++this.managementGeneration;
      this.draft=null;this.dialog.close();this.fields.replaceChildren();
      this.panel.remove();this.dialog.remove();
      queueMicrotask(()=>{if(this.calendarVisible())this.show();else if(!this.managementView)this.hide();});
    });
  }
  calendarVisible(){return !this.root.closest('[hidden]');}
  visible(){return !!this.managementView?.valid()||this.calendarVisible();}
  findAction(origin){return [...this.panel.querySelectorAll('[data-calendar-action]')].find(value=>value.dataset.calendarAction===origin);}
  run(operation){const session=this.scope;void Promise.resolve().then(()=>{if(session===this.scope)return operation();}).catch(error=>{if(session===this.scope)this.failure(error);});}
  update(data,connected,scope) {
    if(this.scope!==scope){this.reset();this.scope=scope;}
    this.data=data;this.connected=connected;this.writable=connected&&this.callbacks.canWrite();
    const key=data.dates.first+'|'+data.profile.data.zoneId+'|'+data.revision,changed=key!==this.key;this.key=key;
    this.paint();this.paintAllDay();if(this.visible()){this.poll();if(changed)void this.load();}
  }
  setConnected(value){this.connected=value;this.writable=value&&this.callbacks.canWrite();this.paint();}
  poll(){if(!this.timer&&this.scope&&this.data)this.timer=setInterval(()=>void this.load(),30000);}
  show(){if(!this.scope||!this.data)return;this.poll();void this.load();}
  hide(){if(!this.managementView){clearInterval(this.timer);this.timer=null;clearTimeout(this.burst);}this.details.close();}
  reset(){
    ++this.generation;clearInterval(this.timer);this.timer=null;clearTimeout(this.burst);this.eventNoteEditor.reset();this.scope=null;this.data=null;this.key=null;this.allDayKey=null;this.rows=[];this.events=[];this.sources={};this.sourceWarnings.hidden=true;this.sourceWarnings.replaceChildren();this.busy.clear();this.draft=null;this.selected=null;
    this.dialog.close();this.details.close();this.fields.replaceChildren();this.details.replaceChildren();this.list.replaceChildren();this.allDay.replaceChildren();this.allDay.hidden=true;this.message.textContent='';
  }
  async load() {
    if(!this.scope||!this.data||!this.visible())return;
    const session=this.scope,generation=++this.generation,from=this.data.dates.first,to=addDays(from,7),key=this.key;
    if(!this.rows.length)this.message.textContent=t('calendar.loading');
    try {
      const [subscriptions,events]=await Promise.all([session.request('/calendar-subscriptions'),session.request('/calendar-events?'+new URLSearchParams({fromDate:from,toDate:to}))]);
      if(session!==this.scope||generation!==this.generation||key!==this.key)return;
      const plansChanged=JSON.stringify([this.events,this.sources])!==JSON.stringify([events.data.items,events.data.activitySources]);
      this.rows=subscriptions.data.items;this.events=events.data.items;this.sources=events.data.activitySources;this.errors=events.data.errors;this.message.textContent=this.rows.some(value=>!value.managed&&(value.lastError||this.errors?.[value.id]))?t('calendar.refresh_errors'):'';
      this.paint();this.paintAllDay();if(plansChanged)this.callbacks.onEvents({items:this.events,sources:this.sources});this.reviewDetails();
      clearTimeout(this.burst);
      if(this.rows.some(value=>!value.lastError&&(!value.lastSuccess&&Date.now()-Date.parse(value.createdAt)<90000||value.lastAttempt&&(!value.lastSuccess||Date.parse(value.lastAttempt)>Date.parse(value.lastSuccess))&&Date.now()-Date.parse(value.lastAttempt)<90000)))this.burst=setTimeout(()=>void this.load(),2000);
    }catch(error){if(session===this.scope&&generation===this.generation)this.failure(error);}
  }
  failure(error){if(error?.status===401){this.callbacks.onUnauthorized(error);return;}this.message.textContent=errorText(error);}
  date(value){return value?dateTimeFormat(getLocale(),{dateStyle:'medium',timeStyle:'short',timeZone:this.data.profile.data.zoneId}).format(new Date(value)):t('calendar.never');}
  paint() {
    if(!this.data)return;
    const failures=this.rows.filter(value=>value.visible&&focusIncludes(this.data,value.clientId)&&(value.lastError||this.errors?.[value.id]));this.sourceWarnings.hidden=!failures.length;this.sourceWarnings.replaceChildren(...failures.map(value=>calendarSourceFailure(value,calendarFailure(value.lastError||this.errors[value.id]))));
    const subscriptions=this.rows.filter(value=>!value.managed);
    this.title.textContent=subscriptions.length?t('calendar.subscriptions_count',{count:subscriptions.length}):t('calendar.subscriptions');
    const active=document.activeElement,focus=this.panel.contains(active)?active.dataset.calendarAction:null;
    this.add.disabled=!this.writable||!activeClients(this.data.allClients||this.data.clients).length;this.list.replaceChildren();
    if(!subscriptions.length)this.list.append(node('li',activeClients(this.data.allClients||this.data.clients).length?t('calendar.none'):t('calendar.client_required'),'hint'));
    for(const value of subscriptions) {
      const row=node('li',undefined,'calendar-subscription-row'),label=node('label',undefined,'calendar-subscription-choice form-check form-switch ps-0');
      const input=node('input',undefined,'form-check-input m-0');input.type='checkbox';input.setAttribute('role','switch');
      input.checked=value.visible;input.disabled=!this.writable||this.busy.has(value.id);input.dataset.calendarAction='visible:'+value.id;input.setAttribute('aria-label',t('calendar.show_name',{name:value.name}));
      input.addEventListener('change',()=>void this.visibility(value,input.checked));
      const text=node('span');text.append(node('strong',value.name),node('small',(this.data.allClients||this.data.clients).find(client=>client.id===value.clientId)?.name||t('ui.client')));label.append(input,text);
      const status=node('div',undefined,'calendar-subscription-status hint');status.append(node('span',t('calendar.last_success',{date:this.date(value.lastSuccess)})));
      const error=value.lastError||this.errors?.[value.id];if(error)status.append(calendarSourceFailure(value,calendarFailure(error)));
      else if(value.lastAttempt&&(!value.lastSuccess||Date.parse(value.lastAttempt)>Date.parse(value.lastSuccess))&&Date.now()-Date.parse(value.lastAttempt)<90000)status.append(node('span',t('calendar.refreshing')));
      const actions=node('div',undefined,'calendar-subscription-actions');
      for(const [action,glyph,key,operation]of [['refresh','arrow-clockwise','calendar.refresh_name',()=>this.refresh(value)],['edit','pencil-square','calendar.edit_name',()=>this.edit(value.id)],['delete','trash','calendar.remove_name',()=>this.edit(value.id,true)]]) {
        const managed=value.managed&&action==='edit';const control=button('',()=>managed?location.hash='#account/task-providers':this.run(operation),action==='delete'?'btn btn-outline-danger':'btn btn-outline-secondary');iconButton(control,glyph,t(managed?'calendar.manage_account':key,{name:value.name}));control.disabled=!this.writable||this.busy.has(value.id);control.dataset.calendarAction=action+':'+value.id;actions.append(control);
      }
      row.append(label,status,actions);this.list.append(row);
    }
    if(focus&&document.activeElement===document.body)(this.findAction(focus)||this.add)?.focus();
    if(this.draft&&!this.draft.busy)this.submit.disabled=!this.writable||this.draft.uncertain&&!this.draft.key;
  }
  async visibility(value,visible) {
    const session=this.scope;if(!this.writable||this.busy.has(value.id))return;this.busy.add(value.id);this.paint();
    try {
      const current=await session.request('/calendar-subscriptions/'+value.id);if(session!==this.scope)return;
      await session.request('/calendar-subscriptions/'+value.id,{method:'PUT',etag:current.etag,body:{name:current.data.name,clientId:current.data.clientId,visible}});
      if(session===this.scope){await this.load();if(session===this.scope)this.callbacks.onSubscriptionsChanged?.();}
    }catch(error){if(session===this.scope)this.failure(error);}finally{if(session===this.scope){this.busy.delete(value.id);this.paint();if(document.activeElement===document.body)this.findAction('visible:'+value.id)?.focus();}}
  }
  async refresh(value) {
    const session=this.scope;if(!this.writable||this.busy.has(value.id))return;this.busy.add(value.id);this.paint();
    try{await session.request('/calendar-subscriptions/'+value.id+'/refresh',{method:'POST',timeout:30000});if(session===this.scope){await this.load();if(session===this.scope)this.callbacks.onSubscriptionsChanged?.();}}
    finally{if(session===this.scope){this.busy.delete(value.id);this.paint();if(document.activeElement===document.body)this.findAction('refresh:'+value.id)?.focus();}}
  }
  field(label,name,value,{required=false,type='text'}={}) {
    const wrap=node('label',undefined,'form-label');wrap.append(node('span',label));const input=node('input',undefined,'form-control');input.id='calendar-subscription-'+name;input.name=name;input.type=type;input.value=value||'';input.required=required;input.maxLength=name==='url'?8192:1000;input.autocomplete='off';input.spellcheck=false;wrap.append(input);this.fields.append(wrap);return input;
  }
  async edit(id=null,remove=false) {
    if(!this.writable||!this.managementView?.valid()||this.dialog.open)return;const session=this.scope,generation=this.managementGeneration;
    const loaded=id?await session.request('/calendar-subscriptions/'+id):{data:{name:'',clientId:activeClients(this.data.allClients||this.data.clients)[0]?.id,visible:true,includeEvents:true,includeTodos:false},etag:null};
    if(session!==this.scope||generation!==this.managementGeneration||!this.managementView?.valid()||!this.writable||this.dialog.open)return;
    const value=loaded.data;this.fields.replaceChildren();this.formError.textContent='';this.formHint.textContent=remove?t('calendar.remove_explanation'):t('calendar.url_hint');
    this.draft={session,id,remove,etag:loaded.etag,original:value,key:!id?crypto.randomUUID():null,origin:id?(remove?'delete:':'edit:')+id:'add'};
    this.formTitle.textContent=t(remove?'calendar.remove_title':id?'calendar.edit':'calendar.add');
    this.submit.textContent=t(remove?'ui.delete':'ui.save');this.submit.className='btn '+(remove?'btn-danger':'btn-primary');this.submit.disabled=false;this.cancel.disabled=false;
    if(remove)this.fields.append(node('p',t('calendar.remove_confirm',{name:value.name})));
    else {
      this.field(t('ui.name'),'name',value.name,{required:true});const wrap=node('label',undefined,'form-label');wrap.append(node('span',t('ui.client')));const select=node('select',undefined,'form-select');select.id='calendar-subscription-client';select.name='clientId';select.required=true;
      for(const client of clientChoices(this.data.allClients||this.data.clients,[value.clientId])){const option=node('option',client.name);option.value=client.id;select.append(option);}select.value=value.clientId||'';wrap.append(select);this.fields.append(wrap);
      this.field(t(id?'calendar.url_keep':'calendar.url'),'url','',{required:!id,type:'url'});
      const advanced=node('details',undefined,'mt-3');advanced.open=!!value.includeTodos;
      advanced.append(node('summary',t('calendar.advanced_feed_options')));
      const types=node('fieldset',undefined,'mt-2'),legend=node('legend',t('calendar.item_types'),'form-label');types.append(legend);
      for(const [name,key,checked]of [['includeEvents','calendar.include_events',value.includeEvents??true],['includeTodos','calendar.include_todos',value.includeTodos??false]]){
        const label=node('label',undefined,'form-check'),input=node('input',undefined,'form-check-input');input.type='checkbox';input.name=name;input.checked=checked;
        label.append(input,node('span',t(key),'form-check-label'));types.append(label);
      }advanced.append(types);this.fields.append(advanced);
    }
    this.draft.baseline=JSON.stringify(this.formValue());this.dialog.showModal();(this.fields.querySelector('input,select')||this.cancel).focus();
  }
  formValue(){const get=name=>this.fields.querySelector(`[name="${name}"]`)?.value||'';return {name:get('name'),clientId:get('clientId'),url:get('url'),visible:this.draft?.original.visible??true,includeEvents:this.fields.querySelector('[name=includeEvents]')?.checked??true,includeTodos:this.fields.querySelector('[name=includeTodos]')?.checked??false};}
  dirty(){return !!this.draft&&(this.draft.busy||!this.draft.remove&&JSON.stringify(this.formValue())!==this.draft.baseline);}
  cancelEditor(){if(this.draft?.busy)return;if(this.dirty()&&!window.confirm(t('calendar.discard')))return;this.dialog.close();void this.load();}
  async save() {
    const draft=this.draft;if(!draft||draft.busy||draft.session!==this.scope||!this.writable||!this.form.reportValidity())return;
    const view=this.managementView;view.busy=true;draft.busy=true;this.submit.disabled=true;this.cancel.disabled=true;this.formError.textContent='';
    const payload=draft.uncertain?draft.payload:this.formValue();draft.payload=payload;for(const input of this.fields.querySelectorAll('input,select'))input.disabled=true;
    try {
      await draft.session.request('/calendar-subscriptions'+(draft.id?'/'+draft.id:''),{method:draft.remove?'DELETE':draft.id?'PUT':'POST',body:draft.remove?undefined:payload,etag:draft.etag,key:draft.key});
      if(draft!==this.draft||draft.session!==this.scope)return;view.clean(this.form);view.busy=false;draft.busy=false;this.dialog.close();await this.load();if(draft.session===this.scope)this.callbacks.onSubscriptionsChanged?.();
    }catch(error){
      if(draft!==this.draft||draft.session!==this.scope)return;if(error.status===401){this.failure(error);return;}
      this.formError.textContent=errorText(error);draft.uncertain=error.uncertain===true;
      if(draft.uncertain){this.formHint.textContent=t(draft.key?'calendar.retry_exact':'calendar.review_unknown');this.submit.textContent=t('ui.retry_same_command');}
      else for(const input of this.fields.querySelectorAll('input,select'))input.disabled=false;
    }finally{view.busy=false;if(draft===this.draft){draft.busy=false;this.submit.disabled=!this.writable||draft.uncertain&&!draft.key;this.cancel.disabled=false;}}
  }
  eventDate(event) {return calendarItemWhen(event,this.data.profile.data.zoneId);}
  paintAllDay() {
    const values=this.events.filter(value=>value.allDay&&focusIncludes(this.data,value.clientId)),renderKey=JSON.stringify([getLocale(),this.data.profile.data.zoneId,values]);
    if(renderKey===this.allDayKey)return;this.allDayKey=renderKey;
    const active=document.activeElement,key=this.allDay.contains(active)?active.dataset.calendarEventKey:null;this.allDay.replaceChildren();this.allDay.hidden=!values.length;
    if(!values.length)return;const title=node('h3',t('calendar.all_day_plans'));title.id='calendar-all-day-title';this.allDay.append(title);
    for(const value of values){const pick=button('',()=>this.openEvent(value),'btn btn-outline-secondary calendar-all-day-event');pick.dataset.calendarEventKey=value.key;pick.dataset.calendarSubscriptionId=value.subscriptionId;styleCalendarEvent(pick,value);const title=node('strong',value.title||t('calendar.untitled')),marker=eventNoteIndicator(value);if(marker)title.append(' ',marker);pick.append(title,node('span',this.eventDate(value)));if(calendarTodo(value))pick.append(node('small',calendarItemStatus(value)));pick.append(node('small',value.clientName+' · '+value.calendarName));this.allDay.append(pick);}
    if(key&&document.activeElement===document.body)this.allDay.querySelector(`[data-calendar-event-key="${key}"]`)?.focus();
  }
  openEvent(event,date=null) {
    if(!this.details.open)this.originDate=date;
    this.selected=event;this.detailZone=this.data.profile.data.zoneId;this.details.replaceChildren();const title=node('h2',event.title||t('calendar.untitled'));title.id='calendar-event-title';
    this.detailNotice=node('p',undefined,'hint');this.detailNotice.setAttribute('role','status');
    this.convert=button(t('calendar.create_activity'),()=>{const selected=this.selected;if(!selected||calendarTodo(selected)||!this.writable||selected.activityIds?.length)return;const range={fromDate:this.data.dates.first,toDate:addDays(this.data.dates.first,7)};this.details.close();this.callbacks.onConvert(selected,range);},'btn btn-primary');
    this.convert.hidden=calendarTodo(event);this.convert.disabled=calendarTodo(event)||!this.writable||!!event.activityIds?.length;
    if(calendarTodo(event))this.detailNotice.textContent=t('calendar.todo_read_only');else if(event.activityIds?.length)this.detailNotice.textContent=t('calendar.already_recorded');else if(!this.writable)this.detailNotice.textContent=t('calendar.read_only');
    const actions=node('div',undefined,'dialog-actions');actions.append(eventNoteButton(event,()=>void this.eventNoteEditor.open(event,this.scope,this.writable,this.data.profile.data.zoneId)),button(t('ui.close'),()=>this.details.close()),this.convert);
    this.details.append(title,node('p',this.eventDate(event)),node('p',event.clientName+' · '+event.calendarName,'hint'));
    if(calendarTodo(event))this.details.append(node('p',calendarItemStatus(event)));
    if(event.location){const location=node('p');location.append(calendarLocation(t('calendar.location',{location:event.location})));this.details.append(location);}
    if(event.description){const description=calendarDescription(event.description);description.classList.add('calendar-description');this.details.append(description);}
    this.details.append(this.detailNotice,actions);if(!this.details.open)this.details.showModal();actions.querySelector('button').focus();
  }
  reviewDetails() {
    if(!this.details.open||!this.selected)return;const current=this.events.find(event=>event.subscriptionId===this.selected.subscriptionId&&event.key===this.selected.key);
    if(!current||current.eventVersion!==this.selected.eventVersion||this.detailZone!==this.data.profile.data.zoneId){
      this.convert.disabled=true;this.detailNotice.replaceChildren(node('span',t('calendar.event_changed')));
      if(current)this.detailNotice.append(' ',button(t('calendar.review_updated'),()=>this.openEvent(current),'btn btn-link'));
    }else if(current.activityIds?.length){this.convert.disabled=true;this.detailNotice.textContent=t('calendar.already_recorded');}
    else this.convert.disabled=calendarTodo(current)||!this.writable;
  }
}
