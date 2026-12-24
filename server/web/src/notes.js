import {noteIcon} from './note-presentation.js';
import {DocumentAutosave,bindDocumentAutosave} from './document-autosave.js';
import {noteRevisionResources} from './note-revisions.js';
import {t,getLocale} from './i18n.js';
import {noteSortOrders,sortedNotes} from './notes-sort.js';
import {MarkdownField} from './markdown-field.js';
import {icon,iconButton} from './icons.js';
import {pdfReference,relativeNotePath,rasterType,notesEntryVisible} from './notes-links.js';
import {vaultEditorResources} from './vault-editor-resources.js';
import {pdfPreview} from './pdf-preview.js';
import {imagePreview,journalAttachmentName} from './image-preview.js';
import {noteTitle} from './note-title.js';
import {dateTimeFormat} from './formatters.js';
import {SidebarActions} from './sidebar-actions.js';
import {SidebarResize} from './sidebar-resize.js';
import {NoteContents} from './note-contents.js';

const node=(tag,text,className)=>{const value=document.createElement(tag);if(text!==undefined)value.textContent=text;if(className)value.className=className;return value;};
const action=(label,run,name)=>{const value=node('button',name?'':label,'btn btn-outline-secondary');value.type='button';if(name)iconButton(value,name,label);value.addEventListener('click',run);return value;};
const textDecoder=new TextDecoder('utf-8',{fatal:true,ignoreBOM:true});

/** In-memory drafts only. A session generation fences every asynchronous response. */
export class NotesView {
  constructor(root,callbacks){
    Object.assign(this,{root,callbacks,generation:0,positions:new Map(),entries:new Map(),children:new Map(),expanded:new Set(),writable:false,sortOrder:'name-asc',expandAllRequested:false});
    this.narrow=matchMedia('(max-width:760px)');
    this.documentTitle=node('h2',undefined,'notes-document-title');this.documentTitle.id='notes-document-title';this.titleText=node('span',t('notes.select'));
    this.titleInput=node('input',undefined,'form-control notes-title-input');this.titleInput.type='text';this.titleInput.maxLength=252;this.titleInput.hidden=true;
    this.titleInput.setAttribute('aria-label',t('notes.document_title'));this.titleInput.title=t('notes.title_help');
    this.titleInput.addEventListener('input',()=>{if(!this.titleBase&&this.note)this.titleBase={id:this.note.id,path:this.note.path,title:noteTitle(this.note,this.note.path)};if(!this.titleDirty())this.titleBase=null;this.controls();});
    this.titleInput.addEventListener('change',()=>void this.renameTitle());
    this.titleInput.addEventListener('keydown',event=>{if(event.key==='Enter'||(event.ctrlKey||event.metaKey)&&event.key.toLowerCase()==='s'){event.preventDefault();void this.renameTitle();}else if(event.key==='Escape'){event.preventDefault();this.updateTitle(true);if(!this.stale)this.error.hidden=true;this.controls();}});
    this.documentTitle.append(this.titleText,this.titleInput);
    this.error=node('p','','alert alert-danger');this.error.hidden=true;this.error.setAttribute('role','alert');
    this.layout=node('div',undefined,'notes-layout');this.sidebar=node('aside',undefined,'notes-sidebar');this.sidebar.id='notes-sidebar';this.sidebar.setAttribute('aria-label',t('notes.navigation'));
    this.navigation=node('section',undefined,'notes-navigation card');this.navigation.id='notes-navigation';this.navigation.setAttribute('aria-label',t('notes.navigation'));
    const tools=node('div',undefined,'btn-toolbar notes-navigation-tools');tools.setAttribute('role','toolbar');tools.setAttribute('aria-label',t('notes.navigation_actions'));
    this.newNote=action(t('notes.new_note'),()=>this.pathDialog('note'),'file-earmark-plus');this.newFolder=action(t('notes.new_folder'),()=>this.pathDialog('folder'),'folder-plus');this.refresh=action(t('notes.refresh'),()=>{void this.reload();this.callbacks.onRefreshRecentNotes?.();},'refresh');
    this.trash=action(t('notes.trash'),()=>{this.showTrash=!this.showTrash;this.trash.setAttribute('aria-pressed',String(this.showTrash));this.trash.classList.toggle('active',this.showTrash);void this.reload();},'trash');this.trash.setAttribute('aria-pressed','false');
    this.sortButton=action(t('notes.sort'),event=>this.showSortMenu(event.detail===0),'sort-alpha-down');
    this.sortButton.setAttribute('aria-haspopup','menu');this.sortButton.setAttribute('aria-expanded','false');this.sortButton.setAttribute('aria-controls','notes-sort-menu');
    this.sortMenu=node('div',undefined,'dropdown-menu notes-sort-menu shadow');this.sortMenu.id='notes-sort-menu';this.sortMenu.popover='auto';this.sortMenu.setAttribute('role','menu');this.sortMenu.setAttribute('aria-label',t('notes.sort'));
    for(const order of noteSortOrders){
      const choice=action(t(order.label),()=>{this.sortOrder=order.value;this.closeSortMenu();this.sortState();this.paint();});choice.className='dropdown-item';choice.dataset.sort=order.value;choice.tabIndex=-1;choice.setAttribute('role','menuitemradio');this.sortMenu.append(choice);
    }
    this.sortMenu.addEventListener('beforetoggle',event=>this.sortButton.setAttribute('aria-expanded',String(event.newState==='open')));
    this.sortButton.addEventListener('keydown',event=>{if(['ArrowDown','ArrowUp'].includes(event.key)){event.preventDefault();if(this.sortMenu.matches(':popover-open'))(event.key==='ArrowUp'?this.sortMenu.lastElementChild:this.sortMenu.querySelector('[aria-checked=true]')).focus();else this.showSortMenu(true,event.key==='ArrowUp');}});
    this.sortMenu.addEventListener('keydown',event=>{
      const choices=[...this.sortMenu.children],index=choices.indexOf(document.activeElement);
      if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){event.preventDefault();choices[event.key==='Home'?0:event.key==='End'?choices.length-1:(index+(event.key==='ArrowDown'?1:-1)+choices.length)%choices.length].focus();}
      else if(event.key==='Escape'||event.key==='Tab'){if(event.key==='Escape'){event.preventDefault();event.stopPropagation();}this.closeSortMenu();this.sortButton.focus();}
    });
    this.collapseAll=action(t('notes.collapse_all'),()=>{this.expandAllRequested=false;this.expanded.clear();this.paint();void this.reload();},'arrows-collapse');
    this.expandAll=action(t('notes.expand_all'),()=>{this.expandAllRequested=true;void this.reload();},'arrows-expand');
    for(const [label,buttons]of [['notes.create_actions',[this.newNote,this.newFolder]],['notes.organize_actions',[this.sortButton,this.collapseAll,this.expandAll]],['notes.browse_actions',[this.refresh,this.trash]]]){
      const group=node('div',undefined,'btn-group');group.setAttribute('role','group');group.setAttribute('aria-label',t(label));group.append(...buttons);tools.append(group);
    }
    tools.addEventListener('keydown',event=>{
      if(event.ctrlKey||event.altKey||event.metaKey||!['ArrowLeft','ArrowRight','Home','End'].includes(event.key))return;
      const buttons=[...tools.querySelectorAll('button:not(:disabled)')],index=buttons.indexOf(event.target.closest('button'));if(index<0)return;
      event.preventDefault();buttons[event.key==='Home'?0:event.key==='End'?buttons.length-1:(index+(event.key==='ArrowRight'?1:-1)+buttons.length)%buttons.length].focus();
    });
    this.sortState();
    window.addEventListener('resize',()=>this.positionSortMenu());document.addEventListener('scroll',()=>this.positionSortMenu(),true);
    this.tree=node('div',undefined,'notes-tree');this.tree.setAttribute('role','tree');this.tree.setAttribute('aria-label',t('notes.navigation'));this.tree.addEventListener('keydown',event=>this.treeKey(event));
    const navigator=node('div',undefined,'notes-navigation-browser');navigator.append(tools,this.tree,this.sortMenu);
    const navigatorTitle=node('h3',t('notes.navigation'),'notes-navigation-title');this.navigation.append(navigatorTitle,navigator);
    this.recentHost=node('div',undefined,'notes-recent');this.sidebar.append(this.navigation);
    this.resize=new SidebarResize(root,this.sidebar,{variable:'--notes-nav-width',label:t('notes.resize'),width:260,breakpoint:760,focusFallback:()=>this.toggle,className:'notes-resize'}).element;
    this.editor=node('section',undefined,'notes-editor card');this.editor.setAttribute('aria-labelledby','notes-document-title');
    const fileTools=this.fileTools=node('div',undefined,'notes-file-tools');this.rename=action(t('notes.move'),()=>this.pathDialog('move'),'edit');this.remove=action(t('notes.delete'),()=>void this.delete(),'delete');this.recover=action(t('notes.restore'),()=>void this.restore(),'arrow-counterclockwise');this.reloadNote=action(t('notes.reload'),()=>void this.reloadDocument(),'refresh');this.download=action(t('notes.download_attachment'),()=>void this.downloadAttachment(),'download');this.documentTools=node('div',undefined,'btn-group markdown-document-tools');this.documentTools.setAttribute('role','group');this.documentTools.setAttribute('aria-label',t('notes.document_actions'));this.documentTools.append(this.remove,this.rename,this.reloadNote,this.recover,this.download);
    const clientMetadata={current:()=>this.note&&!this.note.deleted&&['MARKDOWN','DAY','WEEK','EVENT'].includes(this.note.kind)?{session:this.session,sourceType:this.note.sourceType,sourceKey:this.note.sourceKey,writable:this.writable&&!this.busy}:null,error:error=>this.fail(error)};
    const resources={noteClient:clientMetadata,bookmark:{current:()=>this.note&&!this.note.deleted&&['MARKDOWN','DAY','WEEK','EVENT'].includes(this.note.kind)?{session:this.session,sourceType:this.note.sourceType,sourceKey:this.note.sourceKey,writable:this.writable&&!this.busy}:null,error:error=>this.fail(error),changed:(value,etag)=>void this.bookmarkChanged(value,etag)},...noteRevisionResources(()=>this.session,()=>({sourceType:this.note?.sourceType,sourceId:this.note?.sourceId}),{latest:async()=>{const session=this.session,id=this.note?.id;const reply=await session.request('/notes/entries/'+id+'/content',{binary:'application/octet-stream'});return {text:await reply.data.text(),etag:reply.etag};}}),...vaultEditorResources(()=>this.session,()=>this.note?.path||'',async(entry,heading)=>{await this.select(entry.id);await this.revealHeading(entry.id,heading);},{assetResolver:(reference,session)=>this.resolveLink(reference,session),canCreate:()=>this.writable&&!this.busy&&!this.stale,beforeCreate:()=>this.canLeave(),dailyBannerContext:()=>this.note?.kind==='DAY'&&!this.note.deleted?{date:this.note.sourceKey,zoneId:this.zone,weatherLocation:this.profile?.weatherLocation??null,present:true}:null,afterBannerChange:()=>this.reloadDocument(),serializeBanner:operation=>this.autosave.exclusive(async()=>{
        const saving=this.bannerSaving={};try{return await operation();}finally{if(this.bannerSaving===saving)this.bannerSaving=null;}
      }).finally(()=>this.scheduleReload()),bannerMatches:context=>!!this.note&&context.id===this.note.id&&context.etag===this.note.etag,bannerCommitted:(context,text,reply)=>this.adoptBanner(context,text,reply),bannerFailed:error=>this.bannerFailed(error)}),canonicalAsset:async reference=>(await this.resolveLink(reference)).path,allowsAsset:reference=>!!this.linkPath(reference),allowsLink:reference=>!!this.linkPath(reference),image:(reference,alt)=>this.image(reference,alt),openLink:reference=>void this.openLink(reference)};
    // The workspace resolves vault links by path, including for native weekly notes.
    resources.manualBannerImage=()=>!!this.note&&!this.note.deleted&&['MARKDOWN','WEEK','EVENT'].includes(this.note.kind);
    const host=node('div',undefined,'notes-markdown');this.markdown=new MarkdownField(host,()=>{this.controls();this.autosave?.changed();},()=>{this.contents?.update();if(this.dirty()&&!this.saveFailed&&!this.stale)this.autosave?.changed();},'notes',(file,image)=>this.upload(file,image),resources);
    this.markdown.toolbar.after(this.documentTitle,this.markdown.client.line,this.markdown.banner.dom);
    this.remarkable=action(t('remarkable.note_action'),()=>{
      if(this.note&&!this.remarkable.disabled&&!this.remarkable.hidden)location.hash='#account/remarkable/selection/'+this.note.id;
    },'tablet');
    this.remarkable.hidden=true;this.documentTools.append(this.remarkable);
    this.markdown.addActionsGroup(this.documentTools);this.editor.append(this.markdown.actionsMenu);this.editor.addEventListener('keydown',event=>this.markdown.historyShortcut(event));
    document.addEventListener('timekeeper:remarkable-connection',()=>{this.remarkableSession=null;if(this.visible)void this.checkRemarkable();});
    this.contentsRoot=node('aside',undefined,'notes-contents');this.contentsRoot.id='notes-contents';this.contentsRoot.setAttribute('aria-label',t('layout.right_sidebar'));
    const outline=node('section',undefined,'card');outline.id='notes-outline';this.contentsRoot.append(outline,this.recentHost);
    this.contents=new NoteContents(outline,this.markdown,{available:()=>!!this.note&&!this.binary&&!this.note.deleted});
    this.contentsResize=new SidebarResize(root,this.contentsRoot,{side:'right',variable:'--notes-contents-width',label:t('notes.resize_contents'),focusFallback:()=>this.sidebarActions?.items.find(item=>item.side==='right')?.button,className:'notes-contents-resize'}).element;
    this.preview=node('div',undefined,'notes-image-preview');this.preview.hidden=true;
    this.empty=node('p',t('notes.select'),'hint');this.status=node('p','','hint');this.status.setAttribute('role','status');
    this.timestamps=node('p',undefined,'hint notes-timestamps');this.timestamps.hidden=true;this.savedDates={};
    this.timestamps.addEventListener('keydown',event=>{
      if(this.timestamps.tabIndex!==0||event.ctrlKey||event.metaKey||event.altKey||!['ArrowLeft','ArrowRight','Home','End'].includes(event.key))return;
      event.preventDefault();this.timestamps.scrollLeft=event.key==='Home'?0:event.key==='End'?this.timestamps.scrollWidth:this.timestamps.scrollLeft+(event.key==='ArrowRight'?40:-40);
    });
    for(const [field,key]of [['createdAt','notes.created'],['modifiedAt','notes.modified']]){const label=node('span'),time=node('time');label.append(document.createTextNode(t(key)+' '),time);this.savedDates[field]=time;this.timestamps.append(label);}
    this.documentPath=node('span',undefined,'notes-document-path');this.timestamps.append(this.documentPath);
    const footer=node('div',undefined,'notes-footer');footer.append(this.status,this.timestamps);this.retrySave=action(t('journal.retry_save'),()=>void this.retryCommit());this.retrySave.hidden=true;footer.append(this.retrySave);
    this.editor.append(fileTools,this.empty,host,this.preview,footer);this.layout.append(this.sidebar,this.resize,this.editor,this.contentsResize,this.contentsRoot);root.append(this.error,this.layout);
    this.sidebarActions=new SidebarActions('notes-main-actions',root,{left:{panel:this.sidebar,separator:this.resize,collapseOnNarrow:true,breakpoint:760},right:{panel:this.contentsRoot,separator:this.contentsResize,collapseOnNarrow:true}},()=>{this.closeSortMenu(false);this.fit();});
    this.toggle=this.sidebarActions.items.find(item=>item.side==='left').button;this.toggle.classList.add('notes-drawer-toggle');
    this.dialog=node('dialog',undefined,'app-dialog');this.dialogTitle=node('h2');this.dialogTitle.id='notes-path-title';this.dialog.setAttribute('aria-labelledby',this.dialogTitle.id);
    this.form=node('form');const pathLabel=node('label',t('notes.path'),'form-label');this.pathInput=node('input',undefined,'form-control');this.pathInput.id='notes-path';this.pathInput.required=true;this.pathInput.maxLength=1024;pathLabel.htmlFor=this.pathInput.id;
    this.dialogError=node('p','','alert alert-danger');this.dialogError.hidden=true;this.dialogError.setAttribute('role','alert');
    const buttons=node('div',undefined,'dialog-actions');this.cancel=action(t('ui.cancel'),()=>{if(!this.busy)this.dialog.close();});this.apply=node('button',t('ui.save'),'btn btn-primary');this.apply.type='submit';buttons.append(this.cancel,this.apply);this.form.append(pathLabel,this.pathInput,this.dialogError,buttons);this.dialog.append(this.dialogTitle,this.form);root.append(this.dialog);
    this.dialog.addEventListener('cancel',event=>{if(this.busy)event.preventDefault();});this.form.addEventListener('submit',event=>{event.preventDefault();void this.applyPath();});
    this.autosave=new DocumentAutosave({dirty:()=>this.dirty(),ready:()=>!!this.session&&this.writable&&!this.busy&&!this.stale&&!this.markdown.loading,save:options=>this.commit(options)});bindDocumentAutosave(this.editor,this.autosave,[this.sidebarActions.group]);
    this.sidebarActions.group.addEventListener('keydown',event=>this.markdown.historyShortcut(event));
    window.addEventListener('beforeunload',event=>{if(this.dirty()||this.titleDirty()){event.preventDefault();event.returnValue='';}});
    document.addEventListener('timekeeper:notes-changed',()=>{if(this.treePointerPending||this.dragged)this.reloadAfterDrag=true;else{this.info=null;this.folder=null;}this.markdown.bookmark?.refresh();if(this.session)this.callbacks.onChanged?.();});
    this.observer=new ResizeObserver(()=>this.fit());for(const target of [document.documentElement,this.error])this.observer.observe(target);window.addEventListener('resize',()=>this.fit());
    window.visualViewport?.addEventListener('resize',()=>this.fit());
    this.moveStatus=node('p','','visually-hidden');this.moveStatus.setAttribute('role','status');root.append(this.moveStatus);
    this.navigation.addEventListener('pointerdown',event=>{if(event.button===0&&event.target.closest?.('.notes-tree-pick'))this.treePointerPending=true;});
    // A pending catalog reply must not replace the pressed button between
    // pointer-up and the browser's subsequent click event.
    for(const type of ['pointerup','pointercancel'])window.addEventListener(type,event=>{if(this.treePointerPending&&!this.dragged&&(type==='pointercancel'||!event.target.closest?.('.notes-tree-pick')))this.clearDrag();});
    window.addEventListener('click',()=>{if(this.treePointerPending&&!this.dragged)this.clearDrag();});
    this.navigation.addEventListener('dragstart',event=>{
      const pick=event.target.closest?.('.notes-tree-pick'),entry=pick&&this.entries.get(pick.parentElement.dataset.id);
      if(!entry||!pick.draggable||!this.writable||this.stale||this.busy||this.loading&&!this.treePointerPending){event.preventDefault();return;}
      this.dragged={id:entry.id,session:this.session,generation:this.generation};event.dataTransfer.effectAllowed='move';event.dataTransfer.setData('application/x-timekeeper-note',entry.id);
    });
    this.navigation.addEventListener('dragover',event=>{
      const target=this.dropTarget(event);this.clearDropTarget();if(!target)return;
      event.preventDefault();event.dataTransfer.dropEffect='move';target.element.classList.add('notes-drop-target');
    });
    this.navigation.addEventListener('drop',event=>{
      const target=this.dropTarget(event),source=this.dragged;this.clearDrag();if(!target)return;
      event.preventDefault();void this.moveDocument(source,target.folder);
    });
    this.navigation.addEventListener('dragleave',event=>{if(!this.navigation.contains(event.relatedTarget))this.clearDropTarget();});
    this.navigation.addEventListener('dragend',()=>this.clearDrag());
    this.controls();
  }
  dirty(){return !!this.note&&!this.binary&&!this.markdown.matches(this.original);}
  titleDirty(){return !!this.note&&this.titleInput.value!==this.titleOriginal;}
  updateTitle(force=false){
    const title=this.note?noteTitle(this.note,this.note.path):t('notes.select');this.titleText.textContent=title;
    if(force||!this.titleDirty()){this.titleInput.value=this.note?title:'';this.titleOriginal=this.titleInput.value;this.titleBase=null;}
  }
  async canLeave(){if(this.titleSaving&&!await this.titleSaving)return false;if(this.titleDirty()&&!await this.renameTitle())return false;return !this.busy&&await this.autosave.flush();}
  async reloadDocument(){if(this.saving)await this.autosave.flush();if(!this.note||this.busy||(this.dirty()||this.titleDirty())&&!confirm(t('journal.reload_confirm')))return;await this.select(this.note.id,true);}
  async renameTitle(){
    if(this.titleSaving)return this.titleSaving;if(!this.titleDirty())return true;
    if(!this.session||!this.writable||this.busy||this.stale||this.note.kind!=='MARKDOWN')return false;
    const session=this.session,current=this.generation,id=this.note.id,title=this.titleInput.value;
    const operation=(async()=>{
      if(!await this.autosave.flush()||session!==this.session||current!==this.generation)return false;
      if(this.titleBase&&(this.titleBase.id!==this.note.id||this.titleBase.path!==this.note.path||this.titleBase.title!==noteTitle(this.note,this.note.path))){this.stale=true;this.error.textContent=t('notes.stale');this.error.hidden=false;return false;}
      this.busy=true;this.controls();
      try{
        const reply=await session.request('/notes/entries/'+id+'/title',{method:'PUT',etag:this.note.entryEtag,body:{title}});
        if(session!==this.session||current!==this.generation)return false;
        this.note=reply.data;this.updateTitle(true);this.markdown.resources?.invalidate?.();this.error.hidden=true;this.info=null;await this.reload();this.callbacks.onChanged?.();return true;
      }catch(error){if(session===this.session&&current===this.generation){this.stale=error.status===412||!!error.uncertain;this.fail(error);}return false;}
      finally{if(session===this.session&&current===this.generation){this.busy=false;this.controls();}}
    })();
    this.titleSaving=operation;
    try{return await operation;}finally{if(this.titleSaving===operation){this.titleSaving=null;if(session===this.session&&current===this.generation)this.controls();}}
  }
  async retryCommit(){if(this.uncertain){await this.checkCommitted();return;}this.stale=false;this.error.hidden=true;await this.autosave.flush();}
  update(snapshot,connected,session,writable){
    const revision=snapshot?.revision,zone=snapshot?.profile?.data?.zoneId||'UTC',changed=!Number.isSafeInteger(revision)||this.session!==session||this.zone!==zone||this.revision!==revision;
    if(this.session&&this.session!==session)this.reset();this.session=session;this.zone=zone;this.profile=snapshot?.profile?.data;this.revision=revision;this.writable=connected&&writable;this.controls();
    if(this.visible){void this.checkRemarkable();if(!this.contents.active)this.contents.show();if(changed||!this.info){this.reloadRequested=true;this.scheduleReload();}}
  }
  scheduleReload(){
    if(!this.reloadRequested||this.reloadScheduled||!this.visible||!this.session||this.busy||this.loading||this.bannerSaving)return;
    const scheduled=this.reloadScheduled={session:this.session};
    queueMicrotask(()=>{
      if(this.reloadScheduled!==scheduled)return;this.reloadScheduled=null;
      if(!this.reloadRequested||this.session!==scheduled.session||!this.visible||this.busy||this.loading||this.bannerSaving)return;
      this.reloadRequested=false;void this.reload();
    });
  }
  async checkRemarkable(){
    const session=this.session;
    if(!session||!this.writable||this.remarkableSession===session)return;
    this.remarkableSession=session;this.remarkablePaired=false;
    const attempt=this.remarkableAttempt={};
    try{
      const {data}=await session.request('/remarkable');
      if(this.session!==session||attempt!==this.remarkableAttempt)return;
      this.remarkablePaired=data.available&&data.paired&&!data.reconnect;
    }catch{
      if(this.session!==session||attempt!==this.remarkableAttempt)return;
      this.remarkableSession=null;
    }
    this.controls();
  }
  show(){this.visible=true;this.contents.show();window.scrollTo(0,0);this.fit();if(this.session){void this.checkRemarkable();void this.reload();}}
  hide(){this.visible=false;this.contents.hide();this.clearDrag();}
  clearDropTarget(){this.navigation.classList.remove('notes-drop-target');for(const node of this.navigation.querySelectorAll('.notes-drop-target'))node.classList.remove('notes-drop-target');}
  clearDrag(){
    const refresh=this.reloadAfterDrag,session=this.session;this.dragged=null;this.treePointerPending=false;this.reloadAfterDrag=false;this.clearDropTarget();
    // Let the associated click/drop finish before replacing any tree nodes.
    if(refresh)setTimeout(()=>{if(this.visible&&this.session===session&&!this.busy)void this.reload();},0);
  }
  dropTarget(event){
    if(event.target.closest?.('.notes-recent'))return null;
    const drag=this.dragged;if(!drag||drag.session!==this.session||drag.generation!==this.generation||!this.writable||this.stale||this.busy||this.showTrash||!this.visible||!event.dataTransfer?.types.includes('application/x-timekeeper-note'))return null;
    const source=this.entries.get(drag.id),row=event.target.closest?.('[role=treeitem]');
    const folder=row?this.entries.get(row.dataset.id):{id:this.info.rootId,path:'',kind:'FOLDER'};
    if(!source||source.sourceType!=='VAULT_CONTENT'||!folder||folder.kind!=='FOLDER'||source.parentId===folder.id)return null;
    return {folder,element:row?.querySelector('.notes-tree-pick')||this.navigation};
  }
  async moveDocument(drag,folder){
    if(!await this.canLeave()||drag.session!==this.session||drag.generation!==this.generation||!this.writable||this.stale)return;
    const entry=this.note?.id===drag.id?this.note:this.entries.get(drag.id);if(!entry||entry.deleted||entry.sourceType!=='VAULT_CONTENT')return;
    const path=(folder.path?folder.path+'/':'')+entry.path.split('/').at(-1);this.moveFailed=false;this.busy=true;this.controls();
    try{
      const reply=await drag.session.request('/notes/entries/'+entry.id+'/path',{method:'PUT',etag:entry.entryEtag,body:{path}});
      if(drag.session!==this.session||drag.generation!==this.generation)return;
      this.markdown.resources?.invalidate?.();
      if(this.note?.id===entry.id){this.note={...reply.data};this.updateTitle(true);}
      this.expanded.add(folder.id);this.busy=false;await this.reload();
      if(drag.session!==this.session||drag.generation!==this.generation)return;
      this.moveStatus.textContent=t('notes.moved',{path:reply.data.path});this.callbacks.onChanged?.();
    }catch(error){if(drag.session===this.session&&drag.generation===this.generation){this.moveFailed=true;this.fail(error);}}
    finally{if(drag.session===this.session&&drag.generation===this.generation){this.busy=false;this.controls();}}
  }
  clearPreview(){this.selectedPreview?.destroy();this.selectedPreview=null;this.preview.replaceChildren();this.preview.hidden=true;}
  reset(){this.remarkableAttempt=this.remarkableSession=null;this.remarkablePaired=false;this.reloadRequested=false;this.reloadScheduled=null;this.revision=null;this.invalidateCatalog();this.moveFailed=false;this.autosave.reset();this.saving=false;this.bannerSaving=null;this.titleSaving=null;this.uncertain=null;this.saveFailed=false;this.clearPreview();this.clearDrag();this.moveStatus.textContent='';++this.generation;++this.loadGeneration;this.session=null;this.profile=null;this.info=null;this.note=null;this.original='';this.binary=false;this.stale=false;this.busy=false;this.loading=false;this.expandAllRequested=false;this.showTrash=false;this.trash.setAttribute('aria-pressed','false');this.trash.classList.remove('active');this.sortOrder='name-asc';this.closeSortMenu(false);this.sortState();this.sidebarActions.reset();this.contents.reset();this.positions.clear();this.entries.clear();this.children.clear();this.expanded.clear();this.tree.replaceChildren();this.markdown.clear();this.dialog.close();this.error.hidden=true;this.status.textContent='';this.updateTitle(true);this.controls();}
  fit(){if(!this.visible||!this.root.offsetParent)return;const viewport=window.visualViewport,bottom=viewport?viewport.offsetTop+viewport.height:innerHeight;document.documentElement.style.setProperty('--notes-viewport-height',bottom+'px');this.timestamps.tabIndex=matchMedia('(max-width: 760px), (max-width: 1050px) and (max-height: 650px)').matches?0:-1;}
  // Catalog reads must not disable a visible source between pointer-down and
  // drag-start. The gesture defers repainting; the move still checks its ETag.
  canDrag(entry){return !!(entry&&this.writable&&!this.stale&&!this.busy&&!this.showTrash&&!entry.deleted&&entry.sourceType==='VAULT_CONTENT');}
  controls(){
    this.tree.setAttribute('aria-busy',String(!!this.loading));
    for(const pick of this.tree.querySelectorAll('.notes-tree-pick'))pick.draggable=this.canDrag(this.entries.get(pick.parentElement.dataset.id));
    const write=!!this.session&&this.writable&&!this.busy&&!this.stale;this.markdown.setReadOnly(!write||!this.note||this.binary||this.note.deleted);
    const titled=!!this.note&&this.note.kind==='MARKDOWN'&&!this.note.deleted;
    this.titleInput.hidden=!titled;this.titleInput.readOnly=!write;this.titleText.classList.toggle('visually-hidden',titled);
    this.newNote.disabled=this.newFolder.disabled=!write||!!this.showTrash;
    this.retrySave.hidden=!this.saveFailed||!this.note||this.note.deleted;
    const retryLabel=t(this.uncertain?'journal.check_result':'journal.retry_save');
    if(this.retrySave.textContent!==retryLabel)this.retrySave.textContent=retryLabel;
    this.retrySave.disabled=!!this.busy||!!this.saving||!this.writable||this.stale&&!this.uncertain;
    this.rename.disabled=this.remove.disabled=!write||this.saving||!this.note||this.note.deleted;this.recover.hidden=!this.note?.deleted;this.recover.disabled=!write;
    this.reloadNote.disabled=!this.note||this.busy||this.saving;this.apply.disabled=this.cancel.disabled=!!this.busy;
    this.sortButton.disabled=!this.session||this.busy;
    this.collapseAll.disabled=!this.session||!this.info||this.busy||this.showTrash;
    this.expandAll.disabled=this.collapseAll.disabled||this.expandAllRequested;
    this.download.hidden=!this.note||this.note.kind!=='BINARY'&&this.note.kind!=='ASSET'||this.note.deleted;this.download.disabled=!!this.busy;
    this.remarkable.hidden=!this.writable||!this.session||this.session!==this.remarkableSession||!this.remarkablePaired||
      !this.note||this.note.deleted||!['MARKDOWN','DAY','WEEK','EVENT','FOLDER'].includes(this.note.kind);
    this.remarkable.disabled=!write||!!this.saving||!!this.titleSaving;
    this.empty.hidden=!this.note||!!this.selectedPreview||!this.binary&&!this.note.deleted;this.preview.hidden=!this.selectedPreview;this.markdown.root.hidden=!this.note||this.binary||this.note.deleted;
    const host=this.markdown.root.hidden?this.fileTools:this.markdown.toolbar;if(this.markdown.actionsTrigger.parentElement!==host)host.append(this.markdown.actionsTrigger);
    if(this.documentTitle.previousElementSibling!==host)host.after(this.documentTitle);
    this.markdown.resourceTools.hidden=this.markdown.root.hidden;this.markdown.historyButton.hidden=this.markdown.root.hidden;this.documentTools.hidden=!this.note;this.fileTools.hidden=!this.note||host!==this.fileTools;this.markdown.syncActions();this.contents.update();
    if(!this.note)this.status.textContent='';else if(this.titleSaving)this.status.textContent=t('journal.saving');else if(!this.busy)this.status.textContent=this.saving?t('journal.saving'):this.uncertain?t('notes.save_unconfirmed'):this.stale?t('notes.stale'):this.dirty()||this.titleDirty()?t('journal.unsaved'):t('journal.saved');
    this.timestamps.hidden=!this.note;
    this.documentPath.textContent=this.note?.path||'';this.documentPath.title=this.note?t('notes.path')+': '+this.note.path:'';
    for(const [field,time]of Object.entries(this.savedDates)){
      if(field==='createdAt'){time.parentElement.firstChild.textContent=t(this.note?.createdAtSource==='ORIGINAL'?'notes.created':this.note?.createdAtSource==='ADDED'?'notes.added':'notes.created_or_added')+' ';time.parentElement.title=t('notes.creation_date_help');}
      const value=this.note?.[field],date=new Date(value||NaN),valid=Number.isFinite(date.getTime());time.parentElement.hidden=!valid;
      time.dateTime=valid?value:'';time.textContent=valid?dateTimeFormat(getLocale(),{year:'numeric',month:'short',day:'numeric',hour:'2-digit',minute:'2-digit',second:'2-digit',timeZoneName:'short',timeZone:this.zone||'UTC'}).format(date):'';
    }
    this.scheduleReload();
  }
  async bookmarkChanged(value,etag){
    const session=this.session,note=this.note;if(!note)return;
    note.bookmarked=value.bookmarked;note.bookmarkEtag=etag;
    const entry=this.entries.get(note.id);if(entry)entry.bookmarked=value.bookmarked;this.paint();
    try{
      const reply=await session.request('/notes/entries/'+note.id);
      if(session!==this.session||note!==this.note)return;
      if(reply.data.etag===note.etag)note.entryEtag=reply.data.entryEtag;
    }catch(error){if(session===this.session&&note===this.note)this.fail(error);}
    if(session===this.session)document.dispatchEvent(new CustomEvent('timekeeper:notes-changed'));
  }
  fail(error){this.error.hidden=false;this.error.textContent=error.uncertain?t(this.uncertain?'notes.check_save':'notes.uncertain'):error.message;if(error.status===401)this.callbacks.onUnauthorized?.(error);}
  sortState(){
    const order=noteSortOrders.find(value=>value.value===this.sortOrder);this.sortButton.replaceChildren(icon(order.icon));this.sortButton.title=t('notes.sort')+' · '+t(order.label);this.sortButton.setAttribute('aria-description',t(order.label));
    for(const choice of this.sortMenu.children)choice.setAttribute('aria-checked',String(choice.dataset.sort===this.sortOrder));
  }
  closeSortMenu(focus=true){if(this.sortMenu.matches(':popover-open')){this.sortMenu.hidePopover();if(focus)this.sortButton.focus();}}
  showSortMenu(keyboard=false,last=false){
    if(this.sortButton.disabled)return;if(this.sortMenu.matches(':popover-open')){this.closeSortMenu();return;}
    this.sortMenu.showPopover();this.positionSortMenu();if(keyboard)(last?this.sortMenu.lastElementChild:this.sortMenu.querySelector('[aria-checked=true]')).focus();
  }
  positionSortMenu(){
    if(!this.sortMenu.matches(':popover-open'))return;const anchor=this.sortButton.getBoundingClientRect(),menu=this.sortMenu.getBoundingClientRect();
    this.sortMenu.style.left=Math.max(8,Math.min(anchor.left,innerWidth-menu.width-8))+'px';this.sortMenu.style.top=Math.max(8,Math.min(anchor.bottom+4,innerHeight-menu.height-8))+'px';
  }
  invalidateCatalog(){this.loadGeneration=(this.loadGeneration||0)+1;}
  async revealFolder(entry){
    const session=this.session,current=++this.generation;if(!session)return;
    try{
      const parts=entry.path.split('/'),parents=[];
      for(let count=1;count<=parts.length;count++){
        const reply=await session.request('/notes/resolve?'+new URLSearchParams({path:parts.slice(0,count).join('/')}));if(session!==this.session||current!==this.generation)return;parents.push(reply.data.id);
      }
      for(const parent of parents)this.expanded.add(parent);
      this.showTrash=false;this.trash.setAttribute('aria-pressed','false');this.trash.classList.remove('active');this.folder=entry;this.sidebarActions.setExpanded('left',true);await this.reload();
      if(session===this.session&&current===this.generation)this.tree.querySelector(`[data-id="${entry.id}"]`)?.focus();
    }catch(error){if(session===this.session&&current===this.generation)this.fail(error);}
  }
  async list(parameters,session,snapshot,current){
    const rows=[];let offset=0;
    do{if(session!==this.session||current!==this.loadGeneration)return null;const query=new URLSearchParams({...parameters,offset,limit:this.info.limits.pageSize});const reply=await session.request('/notes/entries?'+query,{etag:snapshot});if(session!==this.session||current!==this.loadGeneration)return null;snapshot=reply.data.snapshot;rows.push(...reply.data.items);offset=reply.data.nextOffset;}while(offset!==undefined);
    return rows;
  }
  async reload(retry=0){
    if(this.treePointerPending||this.dragged){
      // A queued read must supersede the older snapshot before it can replace
      // expansion choices made by the click that is still being dispatched.
      this.loadGeneration=(this.loadGeneration||0)+1;this.reloadAfterDrag=true;return;
    }
    if(!this.session)return;this.reloadRequested=false;const session=this.session,current=(this.loadGeneration||0)+1,expandAll=this.expandAllRequested,expanded=new Set(this.expanded);this.loadGeneration=current;this.loading=true;this.controls();
    try{
      const reply=await session.request('/notes');if(session!==this.session||current!==this.loadGeneration)return;this.info=reply.data;if(this.folder&&!notesEntryVisible(this.folder,this.info.settings))this.folder=null;const snapshot=reply.data.snapshot;
      const children=new Map(),entries=new Map();
      if(this.showTrash){const listed=await this.list({query:'',trash:true},session,snapshot,current);if(!listed)return;const rows=listed.filter(entry=>notesEntryVisible(entry,this.info.settings));children.set('search',rows);for(const row of rows)entries.set(row.id,row);}
      else{const pending=[this.info.rootId];while(pending.length){const parent=pending.shift(),listed=await this.list({parentId:parent},session,snapshot,current);if(!listed)return;const rows=listed.filter(entry=>notesEntryVisible(entry,this.info.settings));children.set(parent,rows);for(const row of rows){entries.set(row.id,row);if(row.kind==='FOLDER'&&(expandAll||expanded.has(row.id))){expanded.add(row.id);pending.push(row.id);}}}}
      if(session!==this.session||current!==this.loadGeneration)return;this.expanded=expanded;this.children=children;this.entries=entries;this.paint();if(!this.stale&&!this.moveFailed&&!this.titleDirty())this.error.hidden=true;
      // A changed version may be our own write. Only the explicit readback can resolve it.
      if(this.note&&!this.saving&&!this.uncertain){
        const inspected=this.note,reply=await session.request('/notes/entries/'+inspected.id);
        if(session!==this.session||current!==this.loadGeneration||this.note!==inspected||this.saving||this.uncertain)return;
        if(reply.data.etag!==this.note.etag){this.stale=true;this.error.textContent=t('notes.stale');this.error.hidden=false;}
        else{this.note={...reply.data};this.updateTitle();}
        this.markdown.bookmark?.refresh();
      }
    }catch(error){if(session===this.session&&current===this.loadGeneration){if(error.status===412&&retry===0){await this.reload(1);return;}this.fail(error);}}
    finally{if(session===this.session&&current===this.loadGeneration){this.loading=false;this.expandAllRequested=false;this.controls();}}
  }
  paint(){
    if(!this.info)return;
    if(this.treePointerPending||this.dragged){this.reloadAfterDrag=true;return;}
    const focused=this.tree.querySelector(':focus')?.dataset.id;this.tree.replaceChildren();
    const append=(parent,host)=>{for(const entry of sortedNotes(this.children.get(parent)||[],this.sortOrder,getLocale())){
      const folder=entry.kind==='FOLDER',row=node('div',undefined,'notes-tree-row');row.setAttribute('role','treeitem');row.setAttribute('aria-selected',String(this.note?.id===entry.id));row.dataset.id=entry.id;row.tabIndex=-1;
      const title=noteTitle(entry,parent==='search'?entry.path:entry.path.split('/').at(-1));
      const pick=action(entry.path,()=>{if(folder&&!this.showTrash){this.expandAllRequested=false;this.folder=entry;this.expanded.has(entry.id)?this.expanded.delete(entry.id):this.expanded.add(entry.id);void this.reload();}void this.select(entry.id);});pick.className='notes-tree-pick';pick.tabIndex=-1;pick.title=entry.kind==='EVENT'?title:entry.path;pick.textContent='';pick.setAttribute('aria-label',entry.kind==='EVENT'&&entry.title?title+' · '+entry.path:entry.path);pick.append(icon(noteIcon(entry)),node('span',title));row.append(pick);
      pick.draggable=this.canDrag(entry);
      row.addEventListener('focus',()=>{for(const item of this.tree.querySelectorAll('[role=treeitem]'))item.tabIndex=item===row?0:-1;});
      if(folder&&!this.showTrash){row.setAttribute('aria-expanded',String(this.expanded.has(entry.id)));if(this.expanded.has(entry.id)){const group=node('div');group.setAttribute('role','group');append(entry.id,group);row.append(group);}}host.append(row);
    }};append(this.children.has('search')?'search':this.info.rootId,this.tree);
    if(!this.tree.children.length)this.tree.append(node('p',t('notes.empty'),'hint'));
    const target=[...this.tree.querySelectorAll('[role=treeitem]')].find(row=>row.dataset.id===focused)||this.tree.querySelector('[role=treeitem]');if(target){target.tabIndex=0;if(focused)target.focus();}
  }
  treeKey(event){
    const row=event.target.closest('[role=treeitem]');if(!row)return;const rows=[...this.tree.querySelectorAll('[role=treeitem]')],index=rows.indexOf(row),entry=this.entries.get(row.dataset.id);
    if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){event.preventDefault();rows[event.key==='Home'?0:event.key==='End'?rows.length-1:Math.max(0,Math.min(rows.length-1,index+(event.key==='ArrowDown'?1:-1)))].focus();}
    if(event.key==='ArrowRight'&&entry.kind==='FOLDER'&&!this.expanded.has(entry.id)){event.preventDefault();this.expandAllRequested=false;this.expanded.add(entry.id);void this.reload();}
    if(event.key==='ArrowLeft'){event.preventDefault();this.expandAllRequested=false;if(this.expanded.delete(entry.id))void this.reload();else row.parentElement.closest('[role=treeitem]')?.focus();}
    if(['Enter',' '].includes(event.key)){event.preventDefault();row.querySelector('button').click();}
  }
  async select(id,force=false){
    if(!id||this.busy||!force&&this.note?.id===id||!force&&!await this.canLeave())return;
    if(this.note&&!this.binary)this.positions.set(this.note.id,this.markdown.position());
    this.moveFailed=false;this.autosave.reset();this.saveFailed=false;this.uncertain=null;const session=this.session,current=++this.generation;this.clearPreview();this.note=null;this.original='';this.binary=false;this.stale=false;this.markdown.clear();this.updateTitle(true);this.controls();
    try{
      const reply=await session.request('/notes/entries/'+id);if(session!==this.session||current!==this.generation)return;
      const metadata={...reply.data};let text='',imageBlob=null,pdfBlob=null;
      if(metadata.kind!=='FOLDER'&&!metadata.deleted){const content=await session.request('/notes/entries/'+id+'/content',{binary:'application/octet-stream'});if(content.etag!==metadata.etag)throw new Error(t('notes.stale'));if(session!==this.session||current!==this.generation)return;
        if(['MARKDOWN','DAY','WEEK','EVENT'].includes(metadata.kind))text=textDecoder.decode(await content.data.arrayBuffer());else{this.binary=true;if(pdfReference(metadata.path))pdfBlob=content.data;else if(rasterType(new Uint8Array(await content.data.slice(0,12).arrayBuffer())))imageBlob=content.data;}}
      if(session!==this.session||current!==this.generation)return;this.note=metadata;this.original=text;this.updateTitle(true);this.markdown.setValue(text);this.error.hidden=true;
      if(imageBlob){this.selectedPreview=imagePreview({alt:metadata.path.split('/').at(-1),load:async()=>imageBlob,active:()=>session===this.session&&current===this.generation});this.preview.append(this.selectedPreview.dom);}
      else if(pdfBlob){this.selectedPreview=pdfPreview({label:metadata.path.split('/').at(-1),load:async()=>pdfBlob,active:()=>session===this.session&&current===this.generation});this.preview.append(this.selectedPreview.dom);}
      this.empty.textContent=metadata.deleted?t('notes.deleted'):this.binary?t('notes.binary'):t('notes.select');this.binary||=metadata.kind==='FOLDER';if(this.narrow.matches)this.sidebarActions.setExpanded('left',false);if(this.sidebarActions.narrow.matches)this.sidebarActions.setExpanded('right',false);this.controls();this.paint();if(this.positions.has(id))await this.markdown.restorePosition(this.positions.get(id));else if(!this.binary&&!metadata.deleted)await this.markdown.showFormatted(false);
    }catch(error){if(session===this.session&&current===this.generation)this.fail(error);}
  }
  adoptBanner(context,text,reply){
    if(context.session!==this.session||context.id!==this.note?.id)return;
    this.markdown.adoptMetadata(context.text,text);this.note={...reply.data,etag:reply.etag};this.original=text;this.updateTitle();this.controls();
  }
  bannerFailed(error){
    if(error.status===401){this.callbacks.onUnauthorized(error);return;}
    if(error.status===412||error.uncertain){this.stale=true;this.saveFailed=true;this.fail(error);}
  }
  async commit({keepalive=false}={}){
    if(!this.session||this.busy||this.saving||this.stale||!this.writable||this.markdown.loading)return false;
    if(!this.dirty())return true;
    const session=this.session,current=this.generation,id=this.note.id,body=this.markdown.value();this.saving=true;this.controls();
    try{
      const reply=await session.request('/notes/entries/'+id+'/content',{method:'PUT',etag:this.note.etag,rawBody:new TextEncoder().encode(body),keepalive:keepalive&&new TextEncoder().encode(body).length<60000});if(session!==this.session||current!==this.generation)return false;
      this.note={...reply.data,etag:reply.etag};this.updateTitle();this.original=body;this.saveFailed=false;this.error.hidden=true;this.callbacks.onChanged?.();return true;
    }catch(error){if(session===this.session&&current===this.generation){this.stale=error.status===412||!!error.uncertain;this.saveFailed=true;if(error.uncertain)this.uncertain={id,body,etag:this.note.etag};this.fail(error);}return false;}
    finally{if(session===this.session&&current===this.generation){this.saving=false;this.controls();}}
  }
  async checkCommitted(){
    const sent=this.uncertain,session=this.session,current=this.generation;if(!sent||this.saving)return false;
    this.saving=true;this.controls();
    try{
      const reply=await session.request('/notes/entries/'+sent.id+'/content',{binary:'application/octet-stream'});const text=textDecoder.decode(await reply.data.arrayBuffer());if(session!==this.session||current!==this.generation)return false;
      const unchanged=reply.etag===sent.etag;
      let saved;
      if(!unchanged&&text===sent.body){
        // Keep the pending write if metadata cannot be read. Retrying must only repeat the reads.
        const metadata=await session.request('/notes/entries/'+sent.id);
        if(session!==this.session||current!==this.generation)return false;
        saved=metadata.data;
      }
      this.uncertain=null;
      if(!reply.etag||(unchanged?text!==this.original:saved?.etag!==reply.etag)){
        this.stale=true;this.error.textContent=t('notes.stale');this.error.hidden=false;return false;
      }
      if(saved){this.note=saved;this.original=sent.body;}
      this.stale=false;this.saveFailed=false;this.error.hidden=true;
      if(saved)this.callbacks.onChanged?.();
      return true;
    }catch(error){if(session===this.session&&current===this.generation)this.fail(error);return false;}
    finally{if(session===this.session&&current===this.generation){this.saving=false;this.controls();if(!this.stale&&this.dirty())this.autosave.changed();}}
  }
  async pathDialog(mode){
    if(!this.writable||this.busy||!await this.canLeave())return;this.pathMode=mode;this.dialogTitle.textContent=t(mode==='move'?'notes.move':mode==='folder'?'notes.new_folder':'notes.new_note');this.dialogError.hidden=true;
    this.pathInput.value=mode==='move'?this.note.path:(this.folder?.path?this.folder.path+'/':'')+(mode==='note'?'Untitled.md':'');this.dialog.showModal();this.pathInput.focus();this.pathInput.select();
  }
  async applyPath(){
    if(this.busy)return;const session=this.session,current=this.generation,mode=this.pathMode,path=this.pathInput.value;this.busy=true;this.controls();
    try{let reply;if(mode==='move')reply=await session.request('/notes/entries/'+this.note.id+'/path',{method:'PUT',etag:this.note.entryEtag,body:{path}});
      else if(mode==='folder')reply=await session.request('/notes/folders',{method:'POST',body:{path}});
      else reply=await session.request('/notes/files?'+new URLSearchParams({path}),{method:'PUT',noneMatch:'*',rawBody:new Uint8Array()});
      if(session!==this.session||current!==this.generation)return;this.dialog.close();this.busy=false;this.info=null;await this.reload();await this.select(reply.data.id,true);this.callbacks.onChanged?.();
    }catch(error){if(session===this.session&&current===this.generation){this.dialogError.textContent=error.message;this.dialogError.hidden=false;}}
    finally{if(session===this.session&&current===this.generation){this.busy=false;this.controls();}}
  }
  async delete(){
    if(this.remove.disabled||!await this.canLeave()||!confirm(t('notes.delete_confirm',{path:this.note.path})))return;
    const session=this.session,current=this.generation;this.busy=true;this.controls();
    try{await session.request('/notes/entries/'+this.note.id,{method:'DELETE',etag:this.note.entryEtag});if(session!==this.session||current!==this.generation)return;this.clearPreview();this.note=null;this.markdown.clear();this.original='';this.busy=false;await this.reload();this.callbacks.onChanged?.();}
    catch(error){if(session===this.session&&current===this.generation){this.stale=true;this.fail(error);}}
    finally{if(session===this.session&&current===this.generation){this.busy=false;this.controls();}}
  }
  async restore(){
    if(this.recover.disabled)return;const session=this.session,current=this.generation;this.busy=true;this.controls();
    try{const reply=await session.request('/notes/entries/'+this.note.id+'/restore',{method:'POST',etag:this.note.entryEtag});if(session!==this.session||current!==this.generation)return;this.busy=false;this.showTrash=false;this.trash.setAttribute('aria-pressed','false');this.trash.classList.remove('active');await this.reload();await this.select(reply.data.id,true);this.callbacks.onChanged?.();}
    catch(error){if(session===this.session&&current===this.generation){this.stale=true;this.fail(error);}}
    finally{if(session===this.session&&current===this.generation){this.busy=false;this.controls();}}
  }
  async upload(file,image){
    if(!this.note||!this.writable||this.stale||this.busy)throw new Error();
    const session=this.session,current=this.generation,parent=this.note.path.split('/').slice(0,-1).join('/'),name=file.name,path=(parent?parent+'/':'')+name;
    if(['DAY','WEEK','EVENT'].includes(this.note.kind)){
      if(file.size>5_000_000||image&&!['image/png','image/jpeg','image/gif','image/webp'].includes(file.type))throw new Error();
      const suffix=(name.match(/\.([a-zA-Z0-9]{1,10})$/)?.[1]||'bin').toLowerCase(),filename=journalAttachmentName(file,suffix),bytes=new Uint8Array(await file.arrayBuffer());let binary='';
      for(let offset=0;offset<bytes.length;offset+=8192)binary+=String.fromCharCode(...bytes.subarray(offset,offset+8192));
      if(session!==this.session||current!==this.generation)throw new Error();
      await session.request('/journal-assets/'+filename,{method:'PUT',noneMatch:'*',body:{data:btoa(binary)},emptyResponse:true,timeout:60000});
      if(session!==this.session||current!==this.generation)throw new Error();this.callbacks.onChanged?.();return 'assets/'+filename;
    }
    const reply=await session.request('/notes/files?'+new URLSearchParams({path}),{method:'PUT',noneMatch:'*',rawBody:file});
    if(session!==this.session||current!==this.generation)throw new Error();this.callbacks.onChanged?.();return encodeURIComponent(name);
  }
  linkPath(reference){return this.note?relativeNotePath(this.note.path,reference,{kind:this.note.kind,assetsFolder:this.info?.settings.assetsFolder}):null;}
  async resolveLink(reference,session=this.session){
    const path=this.linkPath(reference),relative=this.note?relativeNotePath(this.note.path,reference,{legacyAssets:false}):null;if(!path||!relative)throw new Error(t('notes.invalid_link'));
    const find=async path=>{try{return (await session.request('/notes/resolve?'+new URLSearchParams({path}))).data;}catch(error){if(error.status===404)return null;throw error;}};
    if(path===relative){
      const ordinary=await find(relative);
      if(ordinary)return ordinary;
      // Keep old root-assets references renderable after nesting the default
      // folder, without rewriting authored Markdown or shadowing a real path.
      const folder=this.info?.settings.assetsFolder;
      const relocated=relative.startsWith('assets/')&&folder&&folder!=='assets'?await find(folder+'/'+relative.slice(7)):null;
      if(!relocated)throw new Error(t('notes.invalid_link'));return relocated;
    }
    const [ordinary,candidate]=await Promise.all([find(relative),find(path)]),legacy=candidate?.kind==='ASSET'?candidate:null;
    if(ordinary&&legacy&&ordinary.id!==legacy.id)throw new Error(t('notes.ambiguous_link'));
    if(!ordinary&&!legacy)throw new Error(t('notes.invalid_link'));return ordinary||legacy;
  }
  image(reference,alt){
    const session=this.session,current=this.generation;
    return imagePreview({alt,active:()=>session===this.session&&current===this.generation,load:async()=>{
      const entry=await this.resolveLink(reference,session);
      return {blob:(await session.request('/notes/entries/'+entry.id+'/content',{binary:'application/octet-stream'})).data,session,id:entry.id};
    },onError:(error,dom)=>{dom.alt=(alt?alt+' · ':'')+t('notes.unavailable_image');dom.title=error.message;if(error.status===401)this.callbacks.onUnauthorized?.(error);}});
  }
  async revealHeading(id,heading){
    const current=this.generation;
    if(!heading||this.note?.id!==id||this.treePointerPending||this.dragged)return;
    await this.markdown.showFormatted(false);
    if(current===this.generation&&this.note?.id===id&&!this.treePointerPending&&!this.dragged)this.markdown.scrollToHeading(heading);
  }
  async openLink(reference){const session=this.session,current=this.generation;try{const entry=await this.resolveLink(reference,session);if(session===this.session&&current===this.generation){await this.select(entry.id);let heading=reference.split('#').slice(1).join('#');try{heading=decodeURIComponent(heading);}catch{}await this.revealHeading(entry.id,heading);}}catch(error){if(session===this.session&&current===this.generation)this.fail(error);}}
  async downloadAttachment(){
    if(!this.note||this.download.disabled)return;const session=this.session,current=this.generation,note=this.note;
    try{const reply=await session.request('/notes/entries/'+note.id+'/content',{binary:'application/octet-stream'});if(session!==this.session||current!==this.generation)return;
      const url=URL.createObjectURL(reply.data),link=node('a');link.href=url;link.download=note.path.split('/').at(-1);link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);
    }catch(error){if(session===this.session&&current===this.generation)this.fail(error);}
  }
}
