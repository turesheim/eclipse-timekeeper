import {highlightPicker} from './markdown-highlight-picker.js';
import {snippetAt,sourceSnippetAt} from './snippets.js';
import {NoteBookmark} from './note-bookmark.js';
import {NoteClient} from './note-client.js';
import {NoteTaskControls} from './note-task-controls.js';
import {MarkdownCaret} from './markdown-caret.js';
import {buildExperience} from './markdown-experience.js';
import {MarkdownInsert} from './markdown-insert.js';
import {t} from './i18n.js';
import {splitMarkdown} from './markdown-document.js';
import {MarkdownBanner} from './markdown-banner.js';
import {bindMarkdownFileDrop} from './markdown-file-drop.js';
import {calloutIcons,toolbarCalloutTypes} from './markdown-callouts.js';
import {dailyBannerTools} from './daily-banner-tools.js';
import {icon,iconButton} from './icons.js';

const {DrawioTools} = globalThis.document?.documentElement.hasAttribute('data-diagram-rendering-only')
  ? {} : await import('./drawio-tools.js');
const node=(tag,text,className)=>{const value=document.createElement(tag);if(text!==undefined)value.textContent=text;if(className)value.className=className;return value;};
const button=text=>{const value=node('button',text,'btn btn-outline-secondary');value.type='button';return value;};
const textStyles=[
  ['bold','type-bold','B'],['italic','type-italic','I'],['underline','type-underline','U'],
  ['strike','type-strikethrough','Shift+S'],['inline_code','code','Shift+M'],
  ['subscript','subscript','Shift+,'],['superscript','superscript','Shift+.'],
  ['highlight','highlighter'],['clear_formatting','eraser','\\']
];
let engine,attempt=0,stylePromise;
function loadStyle(){
  if(!stylePromise)stylePromise=new Promise((resolve,reject)=>{
    const link=document.createElement('link');link.rel='stylesheet';link.href=new URL('./assets/milkdown/milkdown.css',import.meta.url).href;link.onload=resolve;
    link.onerror=()=>{link.remove();stylePromise=null;reject(new Error('Editor style unavailable'));};document.head.append(link);
  });
  return stylePromise;
}
async function loadEngine(){if(!engine)engine=await import('./assets/milkdown/milkdown.js'+(attempt++?'?attempt='+attempt:''));return engine;}

/** One in-memory Markdown field. Neither drafts nor bodies enter browser storage. */
export class MarkdownField {
  constructor(root,onChange,onState,prefix='journal',onUpload,resources){
    Object.assign(this,{root,onChange,onState,onUpload,resources,generation:0,readOnly:true});root.classList.add('markdown-editor');
    this.modes=node('div',undefined,'btn-group markdown-modes');this.modes.setAttribute('role','group');this.modes.setAttribute('aria-label',t('markdown.mode'));
    this.formatted=iconButton(button(),'file-richtext',t('markdown.formatted'));this.source=iconButton(button(),'markdown',t('markdown.source'));this.modes.append(this.formatted,this.source);
    this.status=node('p','','hint');this.status.setAttribute('role','status');
    this.metadata=node('details');this.metadata.hidden=true;this.frontmatterView=node('pre');this.metadata.append(node('summary',t('markdown.metadata')),this.frontmatterView);
    this.tools=node('div',undefined,'btn-group markdown-tools');this.tools.setAttribute('role','group');this.tools.setAttribute('aria-label',t('markdown.formatting'));
    this.blockTrigger=iconButton(button(),'paragraph',t('markdown.block_style'));this.blockTrigger.classList.add('markdown-block-trigger');
    this.blockTrigger.setAttribute('aria-haspopup','menu');this.blockTrigger.setAttribute('aria-expanded','false');this.blockTrigger.setAttribute('aria-controls',prefix+'-block-menu');
    this.blockMenu=node('div',undefined,'dropdown-menu markdown-block-menu shadow');this.blockMenu.id=prefix+'-block-menu';this.blockMenu.popover='auto';this.blockMenu.setAttribute('role','menu');this.blockMenu.setAttribute('aria-label',t('markdown.block_style'));
    for(let level=0;level<=6;level++){
      const choice=button();choice.className='dropdown-item';choice.dataset.level=String(level);choice.tabIndex=-1;choice.setAttribute('role','menuitemradio');choice.setAttribute('aria-checked','false');
      choice.append(icon(level?'type-h'+level:'paragraph'),node('span',level?t('markdown.heading_level',{level}):t('markdown.plain_text')));
      choice.addEventListener('mousedown',event=>event.preventDefault());choice.addEventListener('click',()=>{
        if(this.readOnly||this.loading||!this.editor)return;
        this.closeBlockMenu();this.editor.command(level?'heading':'paragraph',level||undefined);
      });this.blockMenu.append(choice);
    }
    this.blockTrigger.addEventListener('mousedown',event=>event.preventDefault());this.blockTrigger.addEventListener('click',()=>{
      if(this.blockMenu.matches(':popover-open'))this.closeBlockMenu();else this.showBlockMenu();
    });
    this.blockTrigger.addEventListener('keydown',event=>{if(['ArrowDown','ArrowUp'].includes(event.key)){event.preventDefault();this.showBlockMenu(event.key==='ArrowUp');}});
    this.blockMenu.addEventListener('beforetoggle',event=>this.blockTrigger.setAttribute('aria-expanded',String(event.newState==='open')));
    this.blockMenu.addEventListener('keydown',event=>{
      const choices=[...this.blockMenu.children],current=choices.indexOf(document.activeElement);
      if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){
        event.preventDefault();choices[event.key==='Home'?0:event.key==='End'?choices.length-1:(current+(event.key==='ArrowDown'?1:-1)+choices.length)%choices.length].focus();
      }else if(event.key==='Escape'){event.preventDefault();event.stopPropagation();this.closeBlockMenu();this.blockTrigger.focus();}
      else if(event.key==='Tab'){this.closeBlockMenu();this.blockTrigger.focus();}
    });
    document.addEventListener('scroll',()=>this.positionBlockMenu(),true);window.addEventListener('resize',()=>this.positionBlockMenu());
    this.tools.append(this.blockTrigger);
    this.calloutTrigger=iconButton(button(),'chat-left-text',t('markdown.callouts'));
    this.calloutTrigger.append(icon('down'));
    this.calloutMenu=node('div',undefined,'dropdown-menu markdown-block-menu shadow');
    this.calloutMenu.id=prefix+'-callout-menu';
    this.calloutMenu.popover='auto';
    this.calloutMenu.setAttribute('role','menu');
    this.calloutMenu.setAttribute('aria-label',t('markdown.callouts'));
    this.calloutTrigger.setAttribute('aria-haspopup','menu');
    this.calloutTrigger.setAttribute('aria-expanded','false');
    this.calloutTrigger.setAttribute('aria-controls',this.calloutMenu.id);
    for(const type of toolbarCalloutTypes){
      const choice=button();choice.className='dropdown-item';choice.tabIndex=-1;choice.setAttribute('role','menuitem');
      choice.append(icon(calloutIcons.get(type)),node('span',t('markdown.insert_'+type+'_callout')));
      choice.addEventListener('click',()=>{
        this.closeCalloutMenu();
        if(!this.editor?.command('callout',type))this.calloutTrigger.focus();
      });
      this.calloutMenu.append(choice);
    }
    this.bindFormattingMenu(this.calloutTrigger,this.calloutMenu);
    this.listTrigger=iconButton(button(),'list-ul',t('markdown.lists'));this.listTrigger.append(icon('down'));
    this.listTrigger.setAttribute('aria-haspopup','menu');this.listTrigger.setAttribute('aria-expanded','false');this.listTrigger.setAttribute('aria-controls',prefix+'-list-menu');
    this.listMenu=node('div',undefined,'dropdown-menu markdown-block-menu shadow');this.listMenu.id=prefix+'-list-menu';this.listMenu.popover='auto';this.listMenu.setAttribute('role','menu');this.listMenu.setAttribute('aria-label',t('markdown.lists'));
    for(const [name,glyph]of [['list','list-ul'],['ordered','list-ol'],['tasks','list-check']]){
      const choice=button();choice.className='dropdown-item';choice.dataset.command=name;choice.tabIndex=-1;choice.setAttribute('role','menuitemradio');choice.setAttribute('aria-checked','false');choice.append(icon(glyph),node('span',t('markdown.'+name)));
      choice.addEventListener('mousedown',event=>event.preventDefault());choice.addEventListener('click',()=>{if(this.readOnly||this.loading||!this.editor)return;this.closeListMenu();this.editor.command(name);});this.listMenu.append(choice);
    }
    this.listTrigger.addEventListener('mousedown',event=>event.preventDefault());this.listTrigger.addEventListener('click',()=>{if(this.listMenu.matches(':popover-open'))this.closeListMenu();else this.showListMenu();});
    this.listTrigger.addEventListener('keydown',event=>{if(['ArrowDown','ArrowUp'].includes(event.key)){event.preventDefault();this.showListMenu(event.key==='ArrowUp');}});
    this.listMenu.addEventListener('beforetoggle',event=>this.listTrigger.setAttribute('aria-expanded',String(event.newState==='open')));
    this.listMenu.addEventListener('keydown',event=>{const choices=[...this.listMenu.children],current=choices.indexOf(document.activeElement);if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){event.preventDefault();choices[event.key==='Home'?0:event.key==='End'?choices.length-1:(current+(event.key==='ArrowDown'?1:-1)+choices.length)%choices.length].focus();}else if(event.key==='Escape'){event.preventDefault();event.stopPropagation();this.closeListMenu();this.listTrigger.focus();}else if(event.key==='Tab'){this.closeListMenu();this.listTrigger.focus();}});
    document.addEventListener('scroll',()=>this.positionListMenu(),true);window.addEventListener('resize',()=>this.positionListMenu());this.tools.append(this.listTrigger,this.calloutTrigger);
    this.formatTrigger=iconButton(button(),'type',t('markdown.text_formatting'));this.formatTrigger.append(icon('down'));
    this.formatMenu=node('div',undefined,'dropdown-menu markdown-block-menu markdown-format-menu shadow');
    this.formatMenu.id=prefix+'-format-menu';this.formatMenu.popover='auto';this.formatMenu.setAttribute('role','menu');
    this.formatMenu.setAttribute('aria-label',t('markdown.text_formatting'));
    this.formatTrigger.setAttribute('aria-haspopup','menu');this.formatTrigger.setAttribute('aria-expanded','false');
    this.formatTrigger.setAttribute('aria-controls',this.formatMenu.id);
    const mac=/Mac|iPhone|iPad/.test(navigator.platform),modifier=mac?'Meta':'Control';
    for(const [name,glyph,shortcut] of textStyles){
      const choice=button();choice.className='dropdown-item';choice.dataset.command=name;choice.tabIndex=-1;
      choice.setAttribute('role',name==='clear_formatting'?'menuitem':'menuitemcheckbox');
      if(name!=='clear_formatting')choice.setAttribute('aria-checked','false');
      choice.append(icon(glyph),node('span',t('markdown.'+name)));
      if(shortcut){
        choice.setAttribute('aria-keyshortcuts',modifier+'+'+shortcut);
        const keys=node('kbd',mac?'⌘'+shortcut.replace('Shift+','⇧'):'Ctrl+'+shortcut,'ms-auto text-body-secondary bg-transparent');
        keys.setAttribute('aria-hidden','true');choice.append(keys);
      }
      choice.addEventListener('click',()=>{
        if(this.readOnly||this.loading||this.bannerBusy||!this.editor)return;
        this.closeFormatMenu();this.editor.command(name);
      });
      this.formatMenu.append(choice);
    }
    this.bindFormattingMenu(this.formatTrigger,this.formatMenu);
    this.highlightTrigger=iconButton(button(),'highlighter',t('markdown.highlight_color'));
    this.highlightTrigger.append(icon('down'));
    this.highlightPicker=highlightPicker(this,this.highlightTrigger,prefix+'-highlight-menu');
    this.tools.append(this.formatTrigger,this.highlightTrigger);
    for(const [name,glyph] of [
      ['code_block','code-square'],
      ['link','link-45deg'],['quote','quote'],['table','table'],['hr','hr']
    ]){
      const action=iconButton(button(),glyph,t('markdown.'+name));action.dataset.command=name;const shortcuts={bold:'Mod+B',italic:'Mod+I',link:'Mod+K',undo:'Mod+Z',redo:'Mod+Shift+Z'};if(shortcuts[name])action.title+=' ('+shortcuts[name]+')';
      action.addEventListener('mousedown',event=>event.preventDefault());action.addEventListener('click',()=>{
        if(this.readOnly||this.loading||!this.editor)return;
        if(name==='link')this.editLink();
        else this.editor.command(name);
      });this.tools.append(action);
    }
    this.tableButton=this.tools.querySelector('[data-command="table"]');
    this.tableButton.addEventListener('keydown',event=>{
      if(event.isComposing||event.ctrlKey||event.metaKey||event.altKey||this.readOnly||this.loading||!this.editor?.context().table)return;
      const insert={ArrowUp:'row_before',ArrowDown:'row_after',ArrowLeft:'column_before',ArrowRight:'column_after'};
      const move={ArrowUp:'row_up',ArrowDown:'row_down',ArrowLeft:'column_left',ArrowRight:'column_right'};
      const key=event.key.length===1?event.key.toLowerCase():event.key;
      const name=(event.shiftKey?move:insert)[key]||({Backspace:'delete_row',Delete:event.shiftKey?'delete_table':'delete_column',l:'align_left',c:'align_center',r:'align_right'})[key];
      if(!name)return;event.preventDefault();this.editor.command(name,undefined,false);
    });
    this.rich=node('div',undefined,'journal-formatted');this.rich.id=prefix+'-formatted';
    this.plain=node('div',undefined,'journal-source');const label=node('label',t('markdown.body'),'visually-hidden');label.htmlFor=prefix+'-body';
    this.text=node('textarea',undefined,'form-control');this.text.id=prefix+'-body';this.text.rows=14;this.text.spellcheck=false;this.text.setAttribute('aria-description',t('markdown.tab_help'));this.plain.append(label,this.text);
    this.formatted.setAttribute('aria-controls',this.rich.id);this.source.setAttribute('aria-controls',this.text.id);
    this.toolbar=node('div',undefined,'btn-toolbar align-items-center gap-2 markdown-toolbar');this.toolbar.setAttribute('role','toolbar');this.toolbar.setAttribute('aria-label',t('markdown.formatting'));this.toolbar.append(this.modes,this.tools);
    this.banner=new MarkdownBanner();root.append(this.banner.dom,this.toolbar,this.status,this.rich,this.plain,this.metadata,this.blockMenu,this.listMenu,this.calloutMenu,this.formatMenu);
    this.toolbar.addEventListener('keydown',event=>this.historyShortcut(event));
    this.rich.addEventListener('keydown',event=>{
      if(event.defaultPrevented||event.isComposing||event.repeat||event.altKey||!(event.ctrlKey||event.metaKey)
        ||!event.target.matches('.ProseMirror')||this.readOnly||this.loading||this.bannerBusy||!this.editor)return;
      const key={Comma:',',Period:'.',Backslash:'\\'}[event.code]||event.key.toUpperCase();
      const shortcut=(event.shiftKey?'Shift+':'')+key;
      if(shortcut==='K'){event.preventDefault();this.editLink();return;}
      const style=textStyles.find(([, , keys])=>keys===shortcut);
      if(!style)return;
      event.preventDefault();this.editor.syncSelection();this.editor.command(style[0]);
    },true);
    this.rich.addEventListener('timekeeper:markdown-link-error',event=>this.status.textContent=event.detail);
    this.rich.addEventListener('focusin',()=>this.controls());this.rich.addEventListener('focusout',()=>queueMicrotask(()=>{
      if(!this.rich.contains(document.activeElement)&&!this.suggestions?.contains(document.activeElement))this.editor?.finishWiki();
      this.controls();
    }));
    this.source.addEventListener('click',()=>void this.showSource());this.formatted.addEventListener('click',()=>void this.showFormatted());
    this.text.addEventListener('keydown',event=>{if(this.expandSourceSnippet(event))return;if(event.key==='Escape'){this.escapeTab=true;return;}if(event.key==='Tab'&&this.escapeTab){this.escapeTab=false;return;}this.escapeTab=false;if(event.key==='Tab'&&!this.readOnly){event.preventDefault();this.text.setRangeText('  ',this.text.selectionStart,this.text.selectionEnd,'end');this.text.dispatchEvent(new Event('input'));}});
    this.text.addEventListener('paste',event=>{const files=[...(event.clipboardData?.files||[])];if(files.length&&!this.readOnly&&this.onUpload){event.preventDefault();void this.uploadFiles(files);}});
    if(resources?.bookmark)this.bookmark=new NoteBookmark(root,resources.bookmark);
    this.insertControl=new MarkdownInsert(this);
    buildExperience(this);dailyBannerTools(this);if(resources?.noteClient)this.client=new NoteClient(this,resources.noteClient);this.caret=new MarkdownCaret(this);this.clearFileDrop=bindMarkdownFileDrop(this);if(DrawioTools&&resources?.readAsset)this.drawio=new DrawioTools(this);if(resources?.readTaskSource)this.taskControls=new NoteTaskControls(this);
    this.text.addEventListener('input',()=>{this.unterminated=false;this.status.textContent='';this.onChange();});this.clear();
  }
  closeSourceTyping(){
    // WebKit coalesces execCommand replacements with the preceding typed word.
    // Restoring the native typing step closes that group while retaining its
    // Undo/Redo history. Intermediate history events must not publish drafts.
    if(!document.queryCommandEnabled('undo'))return;
    const value=this.text.value,start=this.text.selectionStart,end=this.text.selectionEnd,direction=this.text.selectionDirection,top=this.text.scrollTop,left=this.text.scrollLeft;
    let undone=false;
    const history=event=>{
      if(!['historyUndo','historyRedo'].includes(event.inputType))return;
      if(event.target!==this.text){if(event.type==='beforeinput')event.preventDefault();return;}
      event.stopImmediatePropagation();
      if(event.type==='input'&&event.inputType==='historyUndo')undone=true;
    };
    document.addEventListener('beforeinput',history,true);document.addEventListener('input',history,true);
    try{document.execCommand('undo');if(undone)document.execCommand('redo');}
    finally{
      document.removeEventListener('beforeinput',history,true);document.removeEventListener('input',history,true);
      // A programmatically loaded value may supersede the browser's old step.
      if(this.text.value!==value)this.text.value=value;
      this.text.setSelectionRange(start,end,direction);this.text.scrollTop=top;this.text.scrollLeft=left;
    }
  }
  expandSourceSnippet(event){
    if(event.key!==' '||event.isComposing||event.ctrlKey||event.metaKey||event.altKey||this.readOnly||this.text.selectionStart!==this.text.selectionEnd)return false;
    const end=this.text.selectionStart,result=sourceSnippetAt(this.text.value.slice(0,end));if(!result)return false;
    event.preventDefault();this.closeSourceTyping();this.text.setSelectionRange(end-result.length,end);
    const inserted=result.text+' ';
    if(!document.execCommand('insertText',false,inserted)){this.text.setRangeText(inserted,end-result.length,end,'end');this.text.dispatchEvent(new Event('input'));}
    if(result.cursor!==null)this.text.setSelectionRange(end-result.length+result.cursor,end-result.length+result.cursor);
    return true;
  }
  focus(){if(this.rich.hidden)this.text.focus({preventScroll:true});else this.editor?.focus();}
  editLink(){
    if(this.readOnly||this.loading||this.bannerBusy||!this.editor)return;
    if(this.rich.contains(document.activeElement))this.editor.syncSelection();
    const value=prompt(t('markdown.link_url'),this.editor.linkHref()||'https://');
    if(value===null)return;
    this.status.textContent=this.editor.command('link',value.trim())?'':t('markdown.invalid_link');
  }
  historyShortcut(event){
    if(event.defaultPrevented||event.isComposing||event.altKey||!(event.ctrlKey||event.metaKey)||!this.editor||this.readOnly||this.loading||!event.target.closest?.('button,[role=menuitem]'))return false;
    const key=event.key.toLowerCase();if(key!=='z'&&key!=='y')return false;
    event.preventDefault();event.stopPropagation();this.closeActions();
    this.editor.command(key==='y'||event.shiftKey?'redo':'undo',undefined,!this.toolbar.contains(event.target));return true;
  }
  insertSource(text,from=this.text.selectionStart,to=this.text.selectionEnd){
    if(this.readOnly)return null;
    const follow=this.text.selectionStart===from&&this.text.selectionEnd===to;this.text.setRangeText(text,from,to,'preserve');const end=from+text.length;if(follow)this.text.setSelectionRange(end,end);this.onChange();return end;
  }
  rawBody(){return this.text.value===this.displayedBody?this.raw:this.text.value;}
  captureInsertion(){
    const editor=this.editor;
    if(editor&&this.rich.contains(document.activeElement))editor.syncSelection();
    return {generation:this.generation,editor,bookmark:editor?.bookmark(),body:this.text.value,
      selection:{start:this.text.selectionStart,end:this.text.selectionEnd}};
  }
  canInsertAt(target){
    return !!target&&!this.readOnly&&!this.loading&&!this.bannerBusy&&target.generation===this.generation
      &&target.editor===this.editor&&(!!target.editor||target.body===this.text.value);
  }
  releaseInsertion(target){if(target?.bookmark)target.editor.release(target.bookmark);}
  async uploadFiles(files,target,forceImage,{label:labelOverride,retry=true,selection}={}){
    if(!this.onUpload||this.readOnly||this.loading)return;
    const remaining=[...files];
    const generation=this.generation,editor=this.editor;let start=selection?.start??this.text.selectionStart,end=selection?.end??this.text.selectionEnd;
    this.loading=true;this.controls();this.retryButton.hidden=true;
    try{
      for(let index=0;index<files.length;index++){
        const file=files[index],image=forceImage??['image/png','image/jpeg','image/gif','image/webp'].includes(file.type);
        if(file.size>5_000_000)throw new Error(t('markdown.asset_too_large'));
        this.status.textContent=t('markdown.upload_progress',{name:file.name,current:index+1,total:files.length});this.status.setAttribute('aria-busy','true');
        const path=await this.onUpload(file,image);this.resources?.invalidate?.();if(generation!==this.generation)return;if(this.readOnly)throw new Error(t('markdown.upload_failed'));
        const label=(labelOverride??file.name).replace(/[\[\]()\\\r\n]/g,' ').trim()||t('markdown.attachment');
        if(editor){if(!editor.insertAt(target,image?'image':'asset_link',{path,label}))throw new Error(t('markdown.upload_failed'));}
        else{const inserted=this.insertSource(image?`![${label}](${path})`:`[${label}](${path})`,start,end);start=end=inserted;}
        remaining.shift();
      }
      editor?.release(target);this.retryUpload=null;this.status.textContent='';return true;
    }catch(error){if(generation===this.generation){this.status.textContent=error.message||t('markdown.upload_failed');if(retry){this.retryUpload=()=>this.uploadFiles(remaining,target,forceImage,{label:labelOverride,selection:{start,end}});this.retryButton.hidden=false;}}return false;}
    finally{if(generation===this.generation){this.status.removeAttribute('aria-busy');this.loading=false;this.controls();}}
  }

  setRaw(value){this.raw=value;this.text.value=value;this.displayedBody=this.text.value;}
  value(){const body=this.editor?this.editor.markdown():this.rawBody();return (this.frontmatter||'')+(this.bodyBomMoved&&body.startsWith('\uFEFF')?body.slice(1):body);}
  matches(value){
    if(typeof value!=='string')return false;
    if(this.bodyBomMoved)return this.value()===value;
    if(!this.editor)return this.value()===value;
    const prefix=this.frontmatter||'';
    return value.startsWith(prefix)&&this.editor.matchesSource(value.slice(prefix.length));
  }
  /** Adopt only outer metadata, retaining prose, selection and undo history. */
  adoptMetadata(previous,next,{bodyOnly=false,originalBody}={}){
    const before=splitMarkdown(previous),after=splitMarkdown(next);
    const moved=!before.frontmatter&&before.body.startsWith('\uFEFF')&&after.frontmatter.startsWith('\uFEFF')&&before.body.slice(1)===after.body;
    if(before.body!==after.body&&!moved)throw new Error('A metadata update cannot replace prose');
    if(moved&&(originalBody??before.body)===before.body&&(this.editor?this.editor.markdown():this.rawBody()).startsWith('\uFEFF'))this.bodyBomMoved=true;
    if(!bodyOnly){this.frontmatter=after.frontmatter;this.frontmatterView.textContent=this.frontmatter;this.metadata.hidden=!this.frontmatter;if(!this.rich.hidden)this.banner.update(this.frontmatter,this.resources);}
  }
  setReadOnly(value){this.readOnly=value;this.editor?.setReadOnly(value);this.suspended?.editor.setReadOnly(value);this.controls();}
  paintBlockStyle(){
    this.taskControls?.update();
    const list=this.editor?.listType?.()||'',glyph={list:'list-ul',ordered:'list-ol',tasks:'list-check'}[list]||'list-ul';
    iconButton(this.listTrigger,glyph,t('markdown.lists'));this.listTrigger.append(icon('down'));this.listTrigger.title=t('markdown.lists')+(list?': '+t('markdown.'+list):'');
    for(const choice of this.listMenu.children)choice.setAttribute('aria-checked',String(choice.dataset.command===list));
    const level=this.editor?.headingLevel()||0;
    if(level!==this.blockLevel){
      this.blockLevel=level;iconButton(this.blockTrigger,level?'type-h'+level:'paragraph',t('markdown.block_style'));this.blockTrigger.append(icon('down'));
      this.blockTrigger.title=t('markdown.block_style')+': '+(level?t('markdown.heading_level',{level}):t('markdown.plain_text'));
    }
    for(const choice of this.blockMenu.children)choice.setAttribute('aria-checked',String(Number(choice.dataset.level)===level));
  }
  showBlockMenu(last=false){
    if(this.readOnly||this.loading||!this.editor)return;
    this.closeActions();this.closeListMenu();
    this.paintBlockStyle();if(!this.blockMenu.matches(':popover-open'))this.blockMenu.showPopover();this.positionBlockMenu();
    (last?this.blockMenu.lastElementChild:this.blockMenu.querySelector('[aria-checked="true"]')||this.blockMenu.firstElementChild).focus();
  }
  positionBlockMenu(){this.positionFormattingMenu(this.blockTrigger,this.blockMenu);}
  positionFormattingMenu(trigger,menu){
    if(!menu.matches(':popover-open'))return;
    const rect=trigger.getBoundingClientRect(),height=menu.offsetHeight;
    menu.style.left=Math.max(8,Math.min(rect.left,innerWidth-menu.offsetWidth-8))+'px';
    menu.style.top=Math.max(8,Math.min(rect.bottom+4+height<=innerHeight-8?rect.bottom+4:rect.top-height-4,innerHeight-height-8))+'px';
  }
  closeBlockMenu(){if(this.blockMenu.matches(':popover-open'))this.blockMenu.hidePopover();}
  showListMenu(last=false){if(this.readOnly||this.loading||!this.editor)return;this.closeActions();this.closeBlockMenu();this.paintBlockStyle();this.listMenu.showPopover();this.positionListMenu();(last?this.listMenu.lastElementChild:this.listMenu.querySelector('[aria-checked="true"]')||this.listMenu.firstElementChild).focus();}
  positionListMenu(){this.positionFormattingMenu(this.listTrigger,this.listMenu);}
  bindFormattingMenu(trigger,menu){
    const choices=[...menu.children];
    const position=()=>this.positionFormattingMenu(trigger,menu);
    const open=(last=false)=>{
      if(trigger.disabled||this.bannerBusy||!this.editor)return;
      if(this.rich.contains(document.activeElement))this.editor.syncSelection();
      if(!menu.matches(':popover-open'))menu.showPopover();
      position();
      choices[last?choices.length-1:0].focus();
    };
    trigger.addEventListener('mousedown',event=>event.preventDefault());
    trigger.addEventListener('click',()=>menu.matches(':popover-open')?menu.hidePopover():open());
    trigger.addEventListener('keydown',event=>{
      if(event.key==='ArrowDown'||event.key==='ArrowUp'){event.preventDefault();open(event.key==='ArrowUp');}
    });
    menu.addEventListener('beforetoggle',event=>{
      const opened=event.newState==='open',listen=opened?'addEventListener':'removeEventListener';
      trigger.setAttribute('aria-expanded',String(opened));
      window[listen]('resize',position);
      document[listen]('scroll',position,true);
    });
    menu.addEventListener('keydown',event=>{
      const current=choices.indexOf(document.activeElement);
      if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){
        event.preventDefault();
        choices[event.key==='Home'?0:event.key==='End'?choices.length-1:(current+(event.key==='ArrowDown'?1:-1)+choices.length)%choices.length].focus();
      }else if(event.key==='Escape'||event.key==='Tab'){
        if(event.key==='Escape'){event.preventDefault();event.stopPropagation();}
        menu.hidePopover();trigger.focus();
      }
    });
  }
  closeFormatMenu(){
    this.highlightPicker.close();
    if(this.formatMenu.matches(':popover-open'))this.formatMenu.hidePopover();
  }
  closeCalloutMenu(){if(this.calloutMenu.matches(':popover-open'))this.calloutMenu.hidePopover();}
  closeListMenu(){if(this.listMenu.matches(':popover-open'))this.listMenu.hidePopover();}
  controls(){
    this.editor?.setReadOnly(this.readOnly||this.bannerBusy);this.syncDailyBanner?.();
    this.insertControl?.sync();this.caret?.update();this.bookmark?.sync();this.client?.sync();this.drawio?.sync();this.taskControls?.sync();
    if(this.retryButton)this.retryButton.disabled=this.readOnly||this.loading;this.updateExperience?.();this.text.readOnly=this.readOnly||this.loading;
    const fragmentFocus=this.rich.contains(document.activeElement)&&!!document.activeElement?.closest?.('.markdown-source-fragment');
    for(const action of this.tools.children)action.disabled=this.readOnly||this.loading||fragmentFocus;
    for(const choice of this.blockMenu.children)choice.disabled=this.readOnly||this.loading||fragmentFocus;
    for(const choice of this.listMenu.children)choice.disabled=this.readOnly||this.loading||fragmentFocus;
    for(const choice of this.formatMenu.children)choice.disabled=this.readOnly||this.loading||fragmentFocus;
    if(!this.editor?.highlightColor)this.highlightTrigger.disabled=true;
    if(this.readOnly||this.loading||this.rich.hidden||fragmentFocus){this.closeBlockMenu();this.closeListMenu();this.closeCalloutMenu();this.closeFormatMenu();}
    this.tools.hidden=this.rich.hidden||this.readOnly;
    this.formatted.disabled=this.loading;this.source.disabled=this.loading;this.onState?.();
  }
  mode(formatted){
    this.clearFileDrop?.();
    if(formatted)this.banner.update(this.frontmatter,this.resources);else this.banner.clear({keepMetadata:true});
    this.resetCompletions?.();
    if(!formatted){this.closeBlockMenu();this.closeListMenu();this.closeCalloutMenu();this.closeFormatMenu();}
    this.rich.hidden=!formatted;this.tools.hidden=!formatted;this.plain.hidden=formatted;
    this.formatted.classList.toggle('active',formatted);this.source.classList.toggle('active',!formatted);
    this.formatted.setAttribute('aria-pressed',String(formatted));this.source.setAttribute('aria-pressed',String(!formatted));
  }
  clear(){
    this.clearAutomaticBanner?.();this.bodyBomMoved=false;
    this.dailyBannerDialog?.close();this.drawio?.dialog.close();
    this.banner.clear();
    this.resetCompletions?.();
    this.closeActions?.();this.insertControl?.reset();
    this.caret?.clear();
    this.sourcePosition=null;
    this.restoreGeneration=(this.restoreGeneration||0)+1;this.historyDialog?.close();this.imageDialog?.close();
    this.suspended?.editor.destroy().catch(()=>{});this.suspended=null;this.text.hidden=false;this.retryUpload=null;if(this.retryButton)this.retryButton.hidden=true;
    ++this.generation;const previous=this.editor;this.editor=null;void previous?.destroy().catch(()=>{});
    this.rich.replaceChildren();this.toolbar.scrollLeft=0;this.frontmatter='';this.frontmatterView.textContent='';this.metadata.hidden=true;this.unterminated=false;this.setRaw('');this.loading=false;this.bannerBusy=false;this.status.textContent='';this.paintBlockStyle();this.mode(false);this.controls();
  }
  setValue(value){
    this.resources?.invalidate?.();this.clear();const parts=splitMarkdown(value);this.frontmatter=parts.frontmatter;this.unterminated=parts.unterminated;this.setRaw(parts.body);this.text.setSelectionRange(0,0);this.text.scrollTop=0;
    this.frontmatterView.textContent=this.frontmatter;this.metadata.hidden=!this.frontmatter;
  }
  position(){return {formatted:!!this.editor,...(this.editor?this.editor.position():{anchor:this.text.selectionStart,head:this.text.selectionEnd,scrollTop:this.text.scrollTop})};}
  async outline(){return this.editor?this.editor.outline():(await loadEngine()).markdownOutline(this.text.value);}
  jumpToHeading(heading){
    if(this.editor){
      this.editor.focus();this.editor.scrollTo(heading.pos);
      // Read-only editors do not own the DOM selection used by selection scrolling.
      const host=this.rich.querySelector('.ProseMirror'),rect=this.editor.selectionRect();
      if(host&&rect)host.scrollTop+=rect.top-host.getBoundingClientRect().top-8;
      return;
    }
    this.text.focus({preventScroll:true});this.text.setSelectionRange(heading.offset,heading.offset);
    const rect=this.caret.sourceRect(this.text);if(rect)this.text.scrollTop+=rect.top-rect.box.top-8;
  }
  async restorePosition(position){if(!position)return;const generation=this.restoreGeneration;if(position.formatted)await this.showFormatted(false);if(generation!==this.restoreGeneration)return;if(this.editor)this.editor.restorePosition(position);else{this.text.setSelectionRange(Math.min(position.anchor,this.text.value.length),Math.min(position.head??position.anchor,this.text.value.length));this.text.scrollTop=position.scrollTop||0;}}
  async showSource(){
    if(this.loading||!this.editor)return;
    this.editor.finishWiki();
    const previous=this.editor,position=previous.position(),body=previous.markdown();this.setRaw(body);this.suspended={editor:previous,body};this.editor=null;
    this.mode(false);this.controls();const normalized=position.anchor,head=position.head??normalized;this.text.setSelectionRange(Math.min(normalized,head),Math.max(normalized,head),head<normalized?'backward':'forward');this.text.scrollTop=position.scrollTop;this.text.focus();
  }
  async showFormatted(focus=true){
    if(this.loading)return;if(this.editor){this.editor.focus();return;}
    this.sourcePosition={anchor:this.text.selectionStart,head:this.text.selectionEnd,scrollTop:this.text.scrollTop};
    if(!this.frontmatter){const parts=splitMarkdown(this.rawBody());this.frontmatter=parts.frontmatter;this.unterminated=parts.unterminated;this.setRaw(parts.body);this.frontmatterView.textContent=this.frontmatter;this.metadata.hidden=!this.frontmatter;

    }
    if(new TextEncoder().encode(this.value()).length>200000){this.status.textContent=t('journal.too_large');return;}
    const richBody=this.rawBody();
    if(this.suspended){const suspended=this.suspended;this.suspended=null;if(!this.unterminated&&!splitMarkdown(richBody).frontmatter&&(suspended.body===richBody||suspended.editor.replaceMarkdown(richBody))){this.editor=suspended.editor;this.editor.setReadOnly(this.readOnly);this.mode(true);if(this.sourcePosition)this.editor.restorePosition(this.sourcePosition);this.controls();if(focus)this.editor.focus();return;}await suspended.editor.destroy();this.rich.replaceChildren();}
    if(this.unterminated||splitMarkdown(richBody).frontmatter){this.status.textContent=t('markdown.source_only');return;}
    const current=++this.generation;this.loading=true;this.status.textContent=t('markdown.loading');this.controls();
    const host=node('div');host.inert=true;this.rich.replaceChildren(host);
    try{
      const [module]=await Promise.all([loadEngine(),loadStyle()]);if(current!==this.generation)return;
      const created=await module.createMarkdownEditor({root:host,value:richBody,label:t('markdown.body'),taskLabel:text=>t('markdown.task',{text}),resources:this.drawio?{...this.resources,decorateDiagram:(preview,reference)=>this.drawio.decoratePreview(preview,reference)}:this.resources,uploadFiles:(files,target)=>void this.uploadFiles(files,target),readOnly:this.readOnly,expandSnippet:snippetAt,changed:()=>{if(current===this.generation)this.onChange();},stateChanged:()=>{if(current===this.generation)this.paintBlockStyle();this.updateExperience();},nativeFormatting:()=>this.compactTools?.matches,escape:()=>(this.compactTools?.matches?this.actionsTrigger:this.source).focus()});
      if(current!==this.generation){await created?.destroy();return;}
      this.editor=created;host.inert=false;
      if(!created){this.rich.replaceChildren();this.status.textContent=t('markdown.source_only');return;}
      this.paintBlockStyle();this.mode(true);if(this.sourcePosition)created.restorePosition(this.sourcePosition);this.updateExperience();this.status.textContent='';if(focus)created.focus();
    }catch{if(current===this.generation){this.rich.replaceChildren();this.mode(false);this.status.textContent=t('markdown.failed');}}
    finally{if(current===this.generation){this.loading=false;this.controls();}host.inert=false;}
  }
  focus(){if(this.editor)this.editor.focus();else this.text.focus();}
}
