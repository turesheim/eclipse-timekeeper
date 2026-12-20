import {clientChoices} from './client-state.js';
import {t,getLocale} from './i18n.js';
import {dateInZone,localDateTime,localDateTimeToInstant,instantNanos,nanosText} from './model.js';
import {SidebarActions} from './sidebar-actions.js';
import {SidebarResize} from './sidebar-resize.js';
import {clientSwatch} from './task-assignment.js';
import {iconButton,icon,projectIcon} from './icons.js';
import {noteIcon} from './note-presentation.js';
import {noteTitle} from './note-title.js';
import {vaultNoteNavigation,vaultEditorResources} from './vault-editor-resources.js';
import {calendarDescription} from './tooltip-description.js';
import {renderMarkdown} from './assets/milkdown/markdown-preview.js';
import {taskRows,taskMatches} from './tasks-model.js';
import {calendarTasks} from './tasks-api.js';

const node=(tag,text,classes)=>{const result=document.createElement(tag);if(text!==undefined)result.textContent=text;if(classes)result.className=classes;return result;};
const button=(text,run,glyph)=>{const result=node('button',text,'btn btn-outline-secondary');result.type='button';if(glyph)iconButton(result,glyph,text);result.addEventListener('click',run);return result;};
const selectionKey=value=>JSON.stringify([value.kind,value.value]);
const contextLink=(label,value,mail=false)=>{
  if(typeof value!=='string'||value.length>4096||/[\u0000-\u001f\u007f]/.test(value))return null;
  try{const url=new URL(value);if(!['https:','http:',...(mail?['mailto:']:[])].includes(url.protocol)||url.username||url.password)return null;}
  catch{return null;}
  const link=node('a',label,'text-break');link.href=value;link.target='_blank';link.rel='noopener noreferrer';return link;
};


/** All sources remain in their original collections. Filters only change presentation. */
export class TasksView {
  constructor(root,callbacks){
    Object.assign(this,{root,callbacks,generation:0,sourceTasks:[],visibleLimit:50,filterButtons:new Map(),rowElements:new Map(),pending:new Set(),selection:{kind:'smart',value:'all'}});
    this.narrow=matchMedia('(max-width:760px)');
    const heading=node('div',undefined,'tasks-heading');this.title=node('h2',t('ui.tasks'));this.title.id='tasks-title';
    this.mainActions=node('div',undefined,'tasks-main-actions');this.mainActions.id='tasks-main-actions';this.mainActions.setAttribute('role','group');this.mainActions.setAttribute('aria-label',t('today.main_actions'));
    this.create=button(t('tasks.new'),()=>{if(!this.writable)return;this.selection={kind:'smart',value:'all'};this.paint();callbacks.onNew();},'add');
    this.refresh=button(t('tasks.refresh'),()=>{callbacks.onRefresh?.();void this.load();},'refresh');const actions=node('div',undefined,'btn-group');actions.append(this.create,this.refresh);heading.append(this.title,this.mainActions);
    this.error=node('p','','alert alert-danger');this.error.hidden=true;this.error.setAttribute('role','alert');
    this.warning=node('p',t('tasks.source_warning'),'alert alert-warning');this.warning.hidden=true;this.warning.setAttribute('role','status');
    const layout=node('div',undefined,'tasks-layout');this.navigation=node('nav',undefined,'tasks-navigation card');this.navigation.id='tasks-navigation';this.navigation.setAttribute('aria-label',t('tasks.browse'));
    this.folders={};
    for(const [kind,label] of [['smart','tasks.categories'],['client','tasks.clients_projects']]){
      const folder=node('details',undefined,'tasks-folder'),group=node('ul',undefined,'tasks-filter-group');
      folder.open=true;folder.append(node('summary',t(label)),group);this.navigation.append(folder);this.folders[kind]={folder,group};
    }
    this.clientBranches=new Map();
    this.navigation.addEventListener('keydown',event=>{if(event.key==='Escape'&&this.narrow.matches){event.preventDefault();this.navigationState(false);this.toggle.focus();}});
    const content=node('section',undefined,'tasks-results card');this.listTitle=node('h3',t('tasks.all'));this.listTitle.id='tasks-list-title';this.listTitle.tabIndex=-1;content.setAttribute('aria-labelledby',this.listTitle.id);
    const completedLabel=node('label',undefined,'form-check m-0');this.hideCompleted=node('input',undefined,'form-check-input');this.hideCompleted.type='checkbox';this.hideCompleted.checked=true;this.hideCompleted.id='tasks-hide-completed';completedLabel.htmlFor=this.hideCompleted.id;completedLabel.append(this.hideCompleted,node('span',t('tasks.hide_completed'),'form-check-label'));this.hideCompleted.addEventListener('change',()=>{this.visibleLimit=50;this.paint();});
    const toolbar=node('div',undefined,'btn-toolbar tasks-toolbar align-items-center gap-3');toolbar.setAttribute('role','toolbar');toolbar.setAttribute('aria-label',t('tasks.tools'));toolbar.append(actions,completedLabel);
    this.resize=new SidebarResize(root,this.navigation,{variable:'--tasks-nav-width',label:t('tasks.resize'),width:256,breakpoint:760,focusFallback:()=>this.toggle,className:'tasks-resize'}).element;
    this.recentHost=node('aside',undefined,'tasks-recent');
    this.recentHost.id='tasks-contents';this.recentHost.setAttribute('aria-label',t('layout.right_sidebar'));
    this.recentHost.addEventListener('keydown',event=>{
      if(event.key==='Escape'&&this.sidebarActions.narrow.matches){
        event.preventDefault();this.sidebarActions.setExpanded('right',false);
      }
    });
    this.count=node('p','','hint');this.count.setAttribute('role','status');this.list=node('ul',undefined,'tasks-list');this.list.id='tasks-list';this.empty=node('p',t('tasks.empty'),'hint');this.more=button(t('tasks.more'),()=>{this.visibleLimit+=50;this.paint();});this.more.hidden=true;content.append(this.listTitle,toolbar,this.count,this.list,this.empty,this.more);layout.append(this.navigation,this.resize,content,this.recentHost);root.append(heading,this.error,this.warning,layout);
    this.sidebarActions=new SidebarActions(this.mainActions.id,root,{left:{panel:this.navigation,separator:this.resize,collapseOnNarrow:true,breakpoint:760},right:{panel:this.recentHost,collapseOnNarrow:true}});this.toggle=this.sidebarActions.items[0].button;
    this.buildTaskActions();
    this.detail=node('dialog',undefined,'app-dialog task-details');this.detail.id='task-details';this.detailTitle=node('h2');this.detailTitle.id='task-details-title';this.detail.setAttribute('aria-labelledby',this.detailTitle.id);
    const close=button(t('ui.close'),()=>this.detail.close(),'close');close.classList.add('task-details-close');this.detailBody=node('div');
    const completionLabel=node('label',undefined,'form-check');
    this.detailCompletion=node('input',undefined,'form-check-input');this.detailCompletion.type='checkbox';
    completionLabel.append(this.detailCompletion,node('span',t('tasks.status.COMPLETED'),'form-check-label'));
    this.detailCompletion.addEventListener('change',()=>void this.complete(this.detailKey,this.detailCompletion.checked,this.detailError));
    this.detailError=node('p','','alert alert-danger');this.detailError.hidden=true;this.detailError.setAttribute('role','alert');
    this.detailStatus=node('dd');
    this.edit=button(t('ui.edit_task'),()=>{const row=this.rows?.find(row=>row.key===this.detailKey);if(row?.source==='task'&&this.writable){this.detail.close();callbacks.onEdit(row.id);}});
    this.track=button(t('ui.start_tracking'),()=>{const row=this.rows?.find(row=>row.key===this.detailKey);if(row?.source==='task'&&this.writable){this.detail.close();callbacks.onTrack(row.id);}},'start');
    this.remove=button(t('tasks.delete'),()=>{const row=this.rows?.find(row=>row.key===this.detailKey);if(row?.source==='task'&&this.writable){this.detail.close();callbacks.onDelete(row.id);}},'delete');this.remove.className='btn btn-outline-danger';const detailActions=node('div',undefined,'dialog-actions');detailActions.append(this.track,this.remove,this.edit);
    this.detail.append(close,this.detailTitle,completionLabel,this.detailError,this.detailBody,detailActions);(root.closest('#workspace')||root).append(this.detail);
    this.detailImages=[];
    this.detail.addEventListener('close',()=>{if(this.detail.open)return;++this.detailGeneration;this.clearDetailImages();const origin=this.detailOrigin;this.detailOrigin=null;if(origin?.isConnected&&!document.querySelector('dialog[open]'))origin.focus({preventScroll:true});});this.detailGeneration=0;
    this.controls();
  }
  buildTaskActions(){
    this.actionsButton=button(t('tasks.actions'),()=>open(),'three-dots');this.actionsButton.setAttribute('aria-haspopup','menu');this.actionsButton.setAttribute('aria-expanded','false');
    this.actionsMenu=node('div',undefined,'dropdown-menu tasks-actions-menu shadow');this.actionsMenu.id='tasks-actions-menu';this.actionsMenu.popover='auto';this.actionsMenu.setAttribute('role','menu');this.actionsMenu.setAttribute('aria-label',t('tasks.actions'));this.actionsButton.setAttribute('aria-controls',this.actionsMenu.id);
    this.completeVisible=button(t('tasks.complete_visible'),()=>{this.closeTaskActions();this.bulkTargets=this.completable();if(!this.writable||this.bulk||!this.bulkTargets.length)return;this.bulkDescription.textContent=t('tasks.complete_visible_description',{count:this.bulkTargets.length});this.bulkDialog.showModal();});this.completeVisible.className='dropdown-item';this.completeVisible.setAttribute('role','menuitem');this.completeVisible.tabIndex=-1;this.actionsMenu.append(this.completeVisible);this.mainActions.append(this.actionsButton);this.root.append(this.actionsMenu);
    const position=()=>{if(!this.actionsMenu.matches(':popover-open'))return;const box=this.actionsButton.getBoundingClientRect();this.actionsMenu.style.left=Math.max(8,Math.min(box.right-this.actionsMenu.offsetWidth,innerWidth-this.actionsMenu.offsetWidth-8))+'px';this.actionsMenu.style.top=Math.max(8,Math.min(box.bottom+4,innerHeight-this.actionsMenu.offsetHeight-8))+'px';};
    const open=()=>{if(this.actionsMenu.matches(':popover-open'))return this.closeTaskActions();this.actionsMenu.showPopover();position();if(!this.completeVisible.disabled)this.completeVisible.focus();};
    this.actionsButton.addEventListener('keydown',event=>{if(['ArrowDown','ArrowUp'].includes(event.key)){event.preventDefault();if(!this.actionsMenu.matches(':popover-open'))open();}});
    this.actionsMenu.addEventListener('beforetoggle',event=>{const opened=event.newState==='open';this.actionsButton.setAttribute('aria-expanded',String(opened));window[opened?'addEventListener':'removeEventListener']('resize',position);document[opened?'addEventListener':'removeEventListener']('scroll',position,true);});
    this.actionsMenu.addEventListener('keydown',event=>{if(['Escape','Tab'].includes(event.key)){if(event.key==='Escape'){event.preventDefault();event.stopPropagation();}this.closeTaskActions();this.actionsButton.focus();}else if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){event.preventDefault();if(!this.completeVisible.disabled)this.completeVisible.focus();}});
    this.bulkDialog=node('dialog',undefined,'app-dialog');this.bulkDialog.id='tasks-complete-visible';const title=node('h2',t('tasks.complete_visible'));title.id='tasks-complete-visible-title';this.bulkDialog.setAttribute('aria-labelledby',title.id);this.bulkDescription=node('p');this.bulkDescription.id='tasks-complete-visible-description';this.bulkDialog.setAttribute('aria-describedby',this.bulkDescription.id);
    const actions=node('div',undefined,'dialog-actions'),cancel=button(t('ui.cancel'),()=>this.bulkDialog.close()),confirm=button(t('tasks.complete_visible'),()=>{const targets=this.bulkTargets;this.bulkDialog.close();void this.completeAll(targets);});confirm.className='btn btn-primary';actions.append(cancel,confirm);this.bulkDialog.append(title,this.bulkDescription,actions);this.root.append(this.bulkDialog);this.bulkDialog.addEventListener('close',()=>{if(this.visible)this.actionsButton.focus();});
  }
  closeTaskActions(){if(this.actionsMenu.matches(':popover-open'))this.actionsMenu.hidePopover();}
  completable(){const rows=new Map((this.rows||[]).map(row=>[row.key,row]));return [...this.list.children].map(item=>rows.get(item.dataset.taskKey)).filter(row=>row?.source==='task'&&!['COMPLETED','CANCELLED'].includes(row.status)&&!this.pending.has(row.key));}
  async writeCompletion(row,checked,session,operation=null){
    const current=await session.request('/tasks/'+row.id);if(session!==this.session||(operation?this.bulk!==operation:!this.writable))return false;
    if(current.data.version!==row.record.version)throw new Error(t('tasks.completion_stale'));
    await session.request('/tasks/'+row.id+'/planning',{method:'PUT',etag:current.etag,body:{status:checked?'COMPLETED':'NOT_STARTED',scheduledDate:current.data.scheduledDate||null,completedAt:checked?new Date().toISOString():null}});return true;
  }
  async completeAll(targets){
    const session=this.session;if(!this.writable||this.bulk||!targets?.length)return;
    const operation={};this.bulk=operation;this.error.hidden=true;this.errorSource='completion';this.controls();let completed=0;
    // Confirmation authorizes this captured batch. Background snapshot failures
    // can disable new actions while its conditional writes remain in progress.
    // Session changes still cancel it; every read/write checks server permission.
    try{for(const row of targets){if(session!==this.session||this.bulk!==operation)break;if(!await this.writeCompletion(row,true,session,operation))break;++completed;}}
    catch(error){if(session===this.session){this.error.textContent=t('tasks.complete_visible_failed',{count:completed,message:error.message});this.error.hidden=false;if(error.status===401)this.callbacks.onUnauthorized?.(error);}}
    finally{if(session===this.session&&this.bulk===operation){await this.callbacks.onChanged();if(session===this.session&&this.bulk===operation){this.bulk=null;this.paint();this.controls();}}}
  }
  controls(){
    const awaitingCatalog=!!(this.visible&&this.data?.scope&&!this.data.scope.allTasks);
    this.list.inert=awaitingCatalog;
    this.create.disabled=!this.writable||!!this.bulk;this.refresh.disabled=!this.session||this.loading||!!this.bulk;this.edit.disabled=this.remove.disabled=this.track.disabled=!this.writable||!!this.bulk;
    this.completeVisible.disabled=!this.writable||this.loading||awaitingCatalog||!!this.bulk||!!this.pending.size||!this.completable().length;
    const row=this.rows?.find(row=>row.key===this.detailKey),active=row?.source==='task'&&this.data?.active?.data?.taskId===row.id,label=t(active?'ui.stop_tracking':'ui.start_tracking');this.track.hidden=row?.source!=='task';
    const completionPending=this.pending.has(this.detailKey);
    this.detailCompletion.disabled=!this.writable||!!this.bulk||row?.source!=='task'||completionPending;
    if(!completionPending)this.detailCompletion.checked=['COMPLETED','CANCELLED'].includes(row?.status);
    if(row)this.detailStatus.textContent=t('tasks.status.'+row.status);
    if(this.track.getAttribute('aria-label')!==label)iconButton(this.track,active?'stop':'start',label);
    for(const [key,entry]of this.rowElements){const row=this.rows.find(row=>row.key===key);entry.checkbox.disabled=!this.writable||!!this.bulk||row?.source!=='task'||this.pending.has(key);}
    const busy=!!this.loading||awaitingCatalog;
    this.list.setAttribute('aria-busy',String(!!busy));if(busy){this.count.textContent=t('tasks.loading');this.empty.hidden=true;}
  }
  navigationState(open){this.sidebarActions.setExpanded('left',open);}
  update(data,connected,session,writable){
    if(this.session&&session!==this.session)this.reset();const changed=this.data?.revision!==data.revision||this.data?.profile.data.zoneId!==data.profile.data.zoneId;
    this.data=data;this.session=session;this.connected=connected;this.writable=connected&&writable;this.controls();if(this.visible||this.detail.open)this.paint();if(this.visible&&(changed||!this.loading&&this.catalogZone!==data.profile.data.zoneId))void this.load();
  }
  show(){this.visible=true;this.paint();void this.load();this.timer??=setInterval(()=>{this.paint();void this.load();},30000);}
  hide(){this.visible=false;clearInterval(this.timer);this.timer=null;this.controller?.abort();this.controller=null;this.loading=false;this.reloadRequested=false;++this.generation;++this.detailGeneration;this.detailOrigin=null;this.detail.close();this.closeTaskActions();this.bulkDialog.close();if(this.narrow.matches)this.navigationState(false);this.controls();}
  reset(){this.hide();this.bulk=null;this.bulkTargets=null;this.sidebarActions.reset();this.data=null;this.session=null;this.writable=false;this.sourceTasks=[];this.catalogZone=null;this.rows=[];this.selection={kind:'smart',value:'all'};this.hideCompleted.checked=true;this.pending.clear();this.filterButtons.clear();this.rowElements.clear();this.clientBranches.clear();for(const {folder,group} of Object.values(this.folders)){folder.open=true;group.replaceChildren();}this.list.replaceChildren();this.detailBody.replaceChildren();this.detailTitle.textContent='';this.detailKey=null;this.error.hidden=this.warning.hidden=true;this.count.textContent='';this.listTitle.textContent=t('tasks.all');this.error.textContent='';this.visibleLimit=50;this.more.hidden=true;this.controls();}
  async load(){
    if(!this.visible||!this.session||!this.root.offsetParent)return;if(this.loading){this.reloadRequested=true;return;}const session=this.session,current=++this.generation,zone=this.data.profile.data.zoneId;this.controller=new AbortController();const signal=this.controller.signal;this.loading=true;this.controls();
    try{
      const reply=await calendarTasks(session,signal);if(session!==this.session||current!==this.generation||zone!==this.data.profile.data.zoneId)return;
      this.sourceTasks=reply.items;this.catalogZone=reply.zoneId;this.warning.hidden=!Object.keys(reply.errors).length;if(this.errorSource==='load')this.error.hidden=true;
    }catch(error){if(!signal.aborted&&session===this.session&&current===this.generation){this.error.textContent=error.message;this.error.hidden=false;this.errorSource='load';if(error.status===401)this.callbacks.onUnauthorized?.(error);}}
    finally{if(session===this.session&&current===this.generation){this.loading=false;this.controller=null;this.paint();this.controls();if(this.reloadRequested){this.reloadRequested=false;void this.load();}}}
  }
  filter(spec,today){
    const key=selectionKey(spec);let choice=this.filterButtons.get(key);
    if(!choice){
      choice=button('',()=>{
        this.selection={kind:spec.kind,value:spec.value};this.visibleLimit=50;this.paint();
        if(this.narrow.matches){this.navigationState(false);this.listTitle.focus();}
      });
      choice.className='tasks-filter';this.filterButtons.set(key,choice);
    }
    const count=this.rows.filter(row=>taskMatches(row,spec,today,{hideCompleted:this.hideCompleted.checked})).length;
    const selected=key===selectionKey(this.selection),badge=node('span',String(count),'badge text-bg-secondary');
    badge.setAttribute('aria-hidden','true');
    const caption=node('span',spec.label);
    const marker=spec.kind==='client'?clientSwatch(spec.client):projectIcon(spec.project);
    if(marker)caption.prepend(marker);
    choice.replaceChildren(caption,badge);choice.setAttribute('aria-label',spec.label);
    choice.setAttribute('aria-description',t('tasks.count',{count}));choice.setAttribute('aria-pressed',String(selected));choice.classList.toggle('active',selected);
    return choice;
  }
  filterList(group,specs,today){
    specs.forEach((spec,index)=>{
      const choice=this.filter(spec,today),item=choice.parentElement||node('li');
      if(!choice.parentElement)item.append(choice);
      if(group.children[index]!==item)group.insertBefore(item,group.children[index]||null);
    });
    while(group.children.length>specs.length)group.lastElementChild.remove();
  }
  clientFilters(clients,today){
    const group=this.folders.client.group,ids=new Set(clients.map(client=>client.value));
    for(const [id,branch] of this.clientBranches)if(!ids.has(id)){branch.item.remove();this.clientBranches.delete(id);}
    clients.forEach((client,index)=>{
      let branch=this.clientBranches.get(client.value);
      if(!branch){
        const item=node('li'),header=node('div',undefined,'tasks-client-filter'),projects=node('ul',undefined,'tasks-filter-group tasks-project-filters');
        projects.id='tasks-projects-'+(client.value??'unassigned');projects.hidden=true;
        const toggle=button('',()=>{
          projects.hidden=!projects.hidden;toggle.setAttribute('aria-expanded',String(!projects.hidden));
        });
        toggle.className='tasks-project-toggle';toggle.setAttribute('aria-expanded','false');toggle.setAttribute('aria-controls',projects.id);
        const chevron=node('span',undefined,'bi bi-chevron-right');chevron.setAttribute('aria-hidden','true');toggle.append(chevron);
        header.append(toggle);item.append(header,projects);branch={item,header,projects,toggle};this.clientBranches.set(client.value,branch);
      }
      const choice=this.filter(client,today);
      if(choice.parentElement!==branch.header)branch.header.append(choice);
      branch.toggle.setAttribute('aria-label',t('tasks.toggle_projects',{client:client.label}));
      branch.toggle.hidden=!client.projects.length;
      this.filterList(branch.projects,client.projects,today);
      if(group.children[index]!==branch.item)group.insertBefore(branch.item,group.children[index]||null);
    });
  }
  paint(){
    if(!this.data)return;
    this.rows=taskRows(this.data,this.catalogZone===this.data.profile.data.zoneId?this.sourceTasks:[]);
    // A task detail can open from Today using its bounded task projection.
    // Keep the full Tasks navigation and selection until that workspace loads.
    if(!this.visible||this.data.scope&&!this.data.scope.allTasks){this.controls();return;}
    const today=dateInZone(Date.now(),this.data.profile.data.zoneId),collator=new Intl.Collator(getLocale(),{numeric:true,sensitivity:'base'});
    const smart=[['today','tasks.today'],['all','tasks.all'],['critical','tasks.critical']].map(([value,label])=>({kind:'smart',value,label:t(label)}));
    const projectsByClient=new Map();
    for(const project of this.data.projects){
      const clientId=project.clientId??null;
      if(!projectsByClient.has(clientId))projectsByClient.set(clientId,[]);
      projectsByClient.get(clientId).push({kind:'project',value:project.id,label:project.name,project});
    }
    for(const projects of projectsByClient.values())projects.sort((a,b)=>collator.compare(a.label,b.label));
    const makeClient=(value,label,client)=>({kind:'client',value,label,client,projects:projectsByClient.get(value)||[]});
    const retained=[...projectsByClient.keys(),...this.rows.map(row=>row.clientId)];
    const clients=clientChoices(this.data.clients,retained).map(client=>makeClient(client.id,client.name,client));
    if(retained.includes(null))clients.push(makeClient(null,t('ui.unassigned')));
    const all=[...smart,...clients.flatMap(client=>[client,...client.projects])],byKey=new Map(all.map(spec=>[selectionKey(spec),spec]));
    if(!byKey.has(selectionKey(this.selection)))this.selection={kind:'smart',value:'all'};
    this.filterList(this.folders.smart.group,smart,today);this.clientFilters(clients,today);
    for(const [key,choice] of this.filterButtons)if(!byKey.has(key)){choice.remove();this.filterButtons.delete(key);}
    this.listTitle.textContent=byKey.get(selectionKey(this.selection)).label;
    const visible=this.rows.filter(row=>taskMatches(row,this.selection,today,{hideCompleted:this.hideCompleted.checked})).sort((a,b)=>Number(['COMPLETED','CANCELLED'].includes(a.status))-Number(['COMPLETED','CANCELLED'].includes(b.status))||(a.dueDate||'9999').localeCompare(b.dueDate||'9999')||collator.compare(a.title,b.title)||a.key.localeCompare(b.key));
    this.count.textContent=t('tasks.count',{count:visible.length});this.empty.hidden=!!visible.length;this.more.hidden=visible.length<=this.visibleLimit;const visibleKeys=new Set();
    visible.slice(0,this.visibleLimit).forEach((row,index)=>{
      visibleKeys.add(row.key);let entry=this.rowElements.get(row.key);
      if(!entry){const item=node('li'),open=button('',()=>this.open(row.key)),title=node('span',undefined,'tasks-task-title'),context=node('span',undefined,'tasks-context'),timing=node('span',undefined,'tasks-timing'),status=node('span',undefined,'tasks-status'),checkbox=node('input',undefined,'form-check-input');checkbox.type='checkbox';checkbox.addEventListener('change',()=>void this.complete(row.key,checkbox.checked));open.className='tasks-open';open.append(title,context,timing,status);item.append(checkbox,open);item.dataset.taskKey=row.key;entry={item,button:open,title,context,timing,status,checkbox};this.rowElements.set(row.key,entry);}
      entry.button.setAttribute('aria-label',t('tasks.open',{title:row.title}));if(entry.renderedTitle!==row.title){
        if(/^[\p{L}][\p{L}\p{N} .]*$/u.test(row.title))entry.title.textContent=row.title;
        else entry.title.replaceChildren(renderMarkdown(row.title,{inline:true,links:false}));
        entry.renderedTitle=row.title;
      }
      entry.checkbox.setAttribute('aria-label',t('tasks.completion',{title:row.title}));if(!this.pending.has(row.key))entry.checkbox.checked=['COMPLETED','CANCELLED'].includes(row.status);
      const client=this.data.clients.find(item=>item.id===row.clientId);
      const swatch=clientSwatch(client),glyph=projectIcon(row.project);
      entry.context.replaceChildren(client?.name||t('ui.unassigned'));
      if(swatch)entry.context.prepend(swatch);
      if(row.projectName)entry.context.append(' · ',glyph||'',row.projectName);
      entry.context.append(' · ',row.source==='calendar'?row.record.calendarName:t('tasks.native'));
      entry.timing.textContent=[row.dueDate?t('tasks.due',{date:row.dueDate}):'',row.urgent?t('tasks.urgent'):'',row.recurring?t('tasks.recurring'):'',row.unresolvedTiming?t('tasks.unresolved'):''].filter(Boolean).join(' · ');entry.status.textContent=t('tasks.status.'+row.status);
      const source=row.source==='task'?row.record.sourceNote:null;
      if(source){if(!entry.noteLink){const link=node('a',undefined,'btn btn-outline-secondary task-source-note');link.href='#notes';link.addEventListener('click',event=>{event.preventDefault();void this.openSource(row.id,link);});entry.item.append(link);entry.noteLink=link;}const label=t('tasks.source_note',{title:noteTitle(source)}),glyph=noteIcon(source);if(entry.noteLabel!==label||entry.noteGlyph!==glyph){iconButton(entry.noteLink,glyph,label);entry.noteLabel=label;entry.noteGlyph=glyph;}}
      else{entry.noteLink?.remove();entry.noteLink=null;entry.noteLabel=null;}
      if(this.list.children[index]!==entry.item)this.list.insertBefore(entry.item,this.list.children[index]||null);
    });
    for(const [key,entry]of this.rowElements)if(!visibleKeys.has(key)){entry.item.remove();this.rowElements.delete(key);}
    this.tick(instantNanos(this.data.report.generatedAt));this.controls();
  }
  tick(asOf){
    if(!this.visible||!this.data||this.data.scope&&!this.data.scope.allTasks)return;const active=this.data.active.data;
    for(const [key,entry]of this.rowElements){const row=this.rows.find(row=>row.key===key);if(!row)continue;const tracking=row.source==='task'&&active?.taskId===row.id;entry.item.dataset.tracking=String(!!tracking);entry.item.classList.toggle('is-tracking',!!tracking);entry.status.textContent=tracking?t('tasks.tracking',{duration:nanosText(asOf>instantNanos(active.start)?asOf-instantNanos(active.start):0n)}):t('tasks.status.'+row.status);}
  }
  async openSource(id,originElement){
    const session=this.session;try{const reply=await session.request('/tasks/'+id+'/note');if(session!==this.session)return;document.dispatchEvent(new CustomEvent(vaultNoteNavigation,{cancelable:true,detail:{entry:reply.data,popup:true,guards:[()=>session===this.session],leave:[],originElement}}));}
    catch(error){if(session===this.session){this.error.textContent=error.message;this.error.hidden=false;this.errorSource='note';if(error.status===401)this.callbacks.onUnauthorized?.(error);}}
  }
  async complete(key,checked,errorTarget=this.error){
    const row=this.rows.find(row=>row.key===key),session=this.session;if(!this.writable||this.bulk||row?.source!=='task'||this.pending.has(key))return;
    this.pending.add(key);this.controls();errorTarget.hidden=true;const detailGeneration=this.detailGeneration;if(errorTarget===this.error)this.errorSource='completion';
    try{
      if(!await this.writeCompletion(row,checked,session))return;
      if(session===this.session)await this.callbacks.onChanged();
    }catch(error){if(session===this.session){
      if(errorTarget===this.error||this.detail.open&&detailGeneration===this.detailGeneration){errorTarget.textContent=error.message;errorTarget.hidden=false;}
      if(error.status===401)this.callbacks.onUnauthorized?.(error);else await this.callbacks.onChanged();
    }}
    finally{if(session===this.session){this.pending.delete(key);this.paint();}}
  }
  clearDetailImages(){for(const image of this.detailImages)image.destroy();this.detailImages=[];}
  openTask(id,origin){if(!this.session||!this.data)return;this.paint();return this.open('task:'+id,origin);}
  async open(key,origin=this.rowElements.get(key)?.button){
    let row=this.rows.find(value=>value.key===key);if(!row)return;
    const session=this.session,current=++this.detailGeneration;
    this.clearDetailImages();this.detailOrigin=origin;this.detailKey=key;
    this.detailTitle.replaceChildren(renderMarkdown(row.title,{inline:true,links:false}));
    this.detailBody.replaceChildren();this.detailError.hidden=true;this.detailCompletion.checked=['COMPLETED','CANCELLED'].includes(row.status);
    this.edit.hidden=this.remove.hidden=row.source!=='task';this.controls();
    if(!this.detail.open)this.detail.showModal();
    if(row.source==='task'&&!Object.hasOwn(row.record,'body')){
      this.detailBody.append(node('p',t('tasks.loading'),'hint'));
      try{
        const reply=await session.request('/tasks/'+row.id);
        if(session!==this.session||current!==this.detailGeneration||!this.detail.open)return;
        row=taskRows({...this.data,tasks:[{...reply.data,sourceNote:row.record.sourceNote}]})[0];
      }catch(error){
        if(session===this.session&&current===this.detailGeneration&&this.detail.open){this.detailBody.replaceChildren();this.detailError.textContent=error.message;this.detailError.hidden=false;if(error.status===401)this.callbacks.onUnauthorized?.(error);}
        return;
      }
      this.detailTitle.replaceChildren(renderMarkdown(row.title,{inline:true,links:false}));this.detailBody.replaceChildren();
    }
    const resources=vaultEditorResources(()=>session===this.session&&current===this.detailGeneration?session:null,()=>row.record.sourceNote?.path||'task.md');
    const image=(reference,alt)=>{if(!resources.allowsAsset(reference))return node('span',alt);const preview=resources.image(reference,alt);this.detailImages.push(preview);return preview.dom;};
    const fields=node('dl',undefined,'task-metadata'),add=(label,text,marker)=>{
      if(!text)return;
      const value=node('dd',text);
      if(marker)value.prepend(marker);
      fields.append(node('dt',t(label)),value);
    };
    add('tasks.source',row.source==='calendar'?row.record.calendarName:(row.record.externalReferences||[]).map(value=>value.providerId).join(', ')||t('tasks.native'));
    const client=this.data.clients.find(item=>item.id===row.clientId);
    add('ui.client',client?.name||t('ui.unassigned'),clientSwatch(client));
    add('ui.project',row.projectName,projectIcon(row.project));
    fields.append(node('dt',t('tasks.status_label')),this.detailStatus);add('tasks.project_categories',row.categories.join(', '));
    const moment=value=>{
      if(!value)return '';if(value.kind==='DATE')return value.date;
      if(row.source==='calendar'&&value.timeZone==='UTC')return localDateTime(localDateTimeToInstant(value.date+'T'+value.time,'UTC'),this.data.profile.data.zoneId)+' · '+this.data.profile.data.zoneId;
      return value.date+' '+value.time+' · '+value.timeZone;
    };
    add('tasks.scheduled',row.scheduledDate);add('tasks.start',moment(row.record.start));add('tasks.due_label',moment(row.record.due));if(row.source==='task')add('tasks.priority',t('tasks.priority_'+(row.record.priority||'UNSPECIFIED').toLowerCase()));this.detailBody.append(fields);
    if(row.source==='calendar')this.detailBody.append(node('p',t('calendar.todo_read_only'),'hint'));
    if(row.unresolvedTiming)this.detailBody.append(node('p',t('tasks.unresolved_help'),'hint'));
    if(row.source==='task'){const link=contextLink(t('tasks.open_task_url'),row.record.url);if(link)this.detailBody.append(link);}
    else if(row.url){const link=node('a',t('tasks.open_source'));link.href=row.url;link.target='_blank';link.rel='noopener noreferrer';this.detailBody.append(link);}
    if(row.source==='task')this.providerContext(row.record);
    const body=row.source==='calendar'?row.record.description:row.record.body?.content||'';
    if(body){const text=node('div',undefined,'task-markdown-body');text.append(row.source==='calendar'?calendarDescription(body):row.record.body?.format==='HTML'?calendarDescription(body,{image}):renderMarkdown(body,{image}));this.detailBody.append(text);}
    this.controls();
    if(row.source==='task'){
      try{
        const reply=await session.request('/tasks/'+row.id+'/note');if(session!==this.session||current!==this.detailGeneration||!this.detail.open)return;
        const entry=reply.data,link=node('a',undefined,'btn btn-outline-secondary task-source-note');link.href='#notes';link.append(icon(noteIcon(entry)),document.createTextNode(t('tasks.source_note',{title:noteTitle(entry)})));
        link.addEventListener('click',event=>{event.preventDefault();document.dispatchEvent(new CustomEvent(vaultNoteNavigation,{cancelable:true,detail:{entry,popup:true,guards:[()=>session===this.session],leave:[()=>this.detail.close()],originElement:origin}}));});this.detailBody.append(link);
      }catch(error){if(session===this.session&&current===this.detailGeneration&&error.status===401)this.callbacks.onUnauthorized?.(error);}
    }
  }
  providerContext(task){
    const references=task.externalReferences||[],links=task.metadata?.links||[];if(!references.length&&!links.length)return;
    const context=node('section',undefined,'mt-3');context.append(node('h3',t('tasks.provider_context'),'h6'));
    for(const reference of references){
      const provider=reference.providerId==='google'?t('task_providers.google'):reference.providerId==='microsoft'?t('task_providers.microsoft'):reference.providerId;
      context.append(node('p',provider+' · '+reference.repositoryId,'hint text-break mb-1'),node('p',reference.externalId,'small text-break'));
      const open=contextLink(t('tasks.provider_open',{provider}),reference.externalUrl);if(open)context.append(open);
      const assignment=reference.assignment;
      if(assignment){
        const details=node('dl',undefined,'task-metadata mt-2');
        for(const [key,value]of [['tasks.assignee',assignment.assigneeName||assignment.assigneeId],['tasks.assigned_by',assignment.assignedByName||assignment.assignedById],['tasks.assignment_context',assignment.sourceId]])if(value)details.append(node('dt',t(key)),node('dd',value,'text-break'));
        context.append(details);const source=contextLink(t('tasks.assignment_open'),assignment.sourceUrl);if(source)context.append(source);
      }
    }
    if(links.length){const items=node('ul');for(const value of links){const link=contextLink(value.title||value.url,value.url,true);if(link){const item=node('li');item.append(link);items.append(item);}}if(items.childElementCount){context.append(node('h4',t('tasks.resources'),'h6 mt-3'),items);}}
    this.detailBody.append(context);
  }

}
