import {highlightColor} from '../src/markdown-highlight.js';
export {markdownOutline} from './markdown-outline.js';
import {emojiPlugin} from './emoji.js';
import {inlineStyles,inlineStyleCommands} from './inline-styles.js';
import {markRule} from '@milkdown/kit/prose';
import {emojiFor} from '../src/emoji.js';
import {cursorMap} from './cursor-map.js';
import {trackedDocument} from './tracked-document.js';
import {closeHistory} from '@milkdown/kit/prose/history';
import {codeTools} from './code-tools.js';
import {plantumlDiagram,plantumlPresentation,plantumlBlock,isPlantUml} from './plantuml.js';
import {hashtagPresentation} from './hashtags.js';
import {bracketPairs} from './bracket-pairs.js';
import {nativeWikiInput,wikiLiteralInput,wikiCompositionEnd,wikiInputComplete} from './wiki-input.js';
import {wikiCompletion,escapedBracket} from '../src/markdown-brackets.js';
// This build-time entry is bundled to one local native ES module. The application
// loads this module when formatted editing or the Today outline needs its parser.
import {Editor,rootCtx,defaultValueCtx,editorViewCtx,editorViewOptionsCtx,remarkCtx,remarkStringifyOptionsCtx,serializerCtx,parserCtx} from '@milkdown/kit/core';
import {commonmark,docSchema,paragraphSchema,linkSchema,codeBlockSchema,toggleStrongCommand,toggleEmphasisCommand,wrapInHeadingCommand,wrapInBulletListCommand,wrapInOrderedListCommand,wrapInBlockquoteCommand,toggleInlineCodeCommand,createCodeBlockCommand,turnIntoTextCommand,toggleLinkCommand,updateLinkCommand,insertHrCommand} from '@milkdown/kit/preset/commonmark';
import {gfm,footnoteReferenceSchema,footnoteDefinitionSchema,insertTableCommand,toggleStrikethroughCommand,remarkGFMPlugin,strikethroughInputRule,strikethroughSchema} from '@milkdown/kit/preset/gfm';
import {history,undoCommand,redoCommand} from '@milkdown/kit/plugin/history';
import {getMarkdown,callCommand,$prose,$node,$remark,$inputRule} from '@milkdown/kit/utils';
import {Fragment,Slice} from '@milkdown/kit/prose/model';
import {wrapIn} from '@milkdown/kit/prose/commands';
import {Plugin,TextSelection,NodeSelection} from '@milkdown/kit/prose/state';
import {isInTable} from '@milkdown/kit/prose/tables';
import {InputRule} from '@milkdown/kit/prose/inputrules';
import {dailyNoteDate,dailyNoteHref,dayNoteNavigation} from '../src/journal-links.js';
import {markdownSource} from './markdown-source.js';
import {structuredCommand,pasteTable} from './structured-commands.js';
import {pdfReference} from '../src/notes-links.js';
import {wikiReference,headingAnchor} from '../src/wiki-links.js';
import {clipboardSlice,spreadsheetSlice} from './clipboard.js';
import {vaultDialect} from './vault-dialect.js';
import {remarkDailyWikilinks} from './remark-daily-wikilinks.js';
import {remarkAutolinks,autolinkSchema} from './autolinks.js';
import {hasUnsupportedSyntax} from '../src/markdown-document.js';
import {t} from '../src/i18n.js';
import {calloutIcons} from '../src/markdown-callouts.js';
import '@milkdown/kit/prose/view/style/prosemirror.css';
import '@milkdown/kit/prose/tables/style/tables.css';

const commands={...inlineStyleCommands,bold:toggleStrongCommand,italic:toggleEmphasisCommand,strike:toggleStrikethroughCommand,inline_code:toggleInlineCodeCommand,code_block:createCodeBlockCommand,paragraph:turnIntoTextCommand,heading:wrapInHeadingCommand,list:wrapInBulletListCommand,ordered:wrapInOrderedListCommand,quote:wrapInBlockquoteCommand,table:insertTableCommand,hr:insertHrCommand,undo:undoCommand,redo:redoCommand};
const doubleStrike=$inputRule(ctx=>markRule(/(?<![\w:/])~~([^~]+)~~(?![\w/])$/,strikethroughSchema.type(ctx)));
const dailyWikilink=$node('daily_wikilink',()=>({
  inline:true,group:'inline',atom:true,selectable:true,leafText:node=>'[['+node.attrs.date+']]',
  attrs:{date:{default:'',validate:'string'}},
  toDOM:node=>['a',{'data-day-note-date':node.attrs.date,href:dailyNoteHref(node.attrs.date),contenteditable:'false'},node.attrs.date],
  parseMarkdown:{match:node=>node.type==='dailyWikilink',runner:(state,node,type)=>state.addNode(type,{date:node.value})},
  toMarkdown:{match:node=>node.type.name==='daily_wikilink',runner:(state,node)=>state.addNode('dailyWikilink',undefined,node.attrs.date)}
}));
const wikiNode=(state,match,start)=>{
  if(Number.isInteger(start)){const position=state.doc.resolve(start),before=position.parent.textBetween(0,position.parentOffset,'','\ufffc');if(escapedBracket(before,before.length))return null;}
  if(!wikiReference(match[2],!!match[1])||state.selection.$from.parent.type.spec.code||state.selection.$from.marks().some(mark=>['inlineCode','link'].includes(mark.type.name)))return null;
  const date=!match[1]&&dailyNoteDate(match[2]);return (date?state.schema.nodes.daily_wikilink.create({date}):state.schema.nodes.vault_wikilink.create({value:match[2],embed:!!match[1]})).mark(state.storedMarks||state.selection.$from.marks());
};
const vaultWikilinkInput=$inputRule(()=>new InputRule(/(!?)\[\[([^\[\]\n]{1,1024})\]\]$/,(state,match,start,end)=>{
  const node=wikiNode(state,match,start);return node?state.tr.replaceWith(start,end,node):null;
}));
const dailyWikilinkRemark=$remark('timekeeperDailyWikilinks',()=>remarkDailyWikilinks);
const autolinkRemark=$remark('timekeeperAutolinks',()=>remarkAutolinks);
const sourceNodes=new Set(['html','imageReference','linkReference','definition']);
const safeAsset=url=>typeof url==='string'&&/^assets\/[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(url);
const safeLink=url=>{if(typeof url!=='string'||!url.trim())return false;try{return ['https:','http:','mailto:'].includes(new URL(url,location.origin).protocol);}catch{return false;}};
const safeDocument=(doc,assetAllowed=safeAsset,linkAllowed=safeLink)=>{
  let safe=true;
  doc.descendants(node=>{if(node.type.name==='image'&&!assetAllowed(node.attrs.src)||node.type.name==='daily_wikilink'&&!dailyNoteDate(node.attrs.date)||node.type.name==='vault_wikilink'&&!wikiReference(node.attrs.value,node.attrs.embed)||node.marks.some(mark=>mark.type.name==='link'&&!linkAllowed(mark.attrs.href)))safe=false;return safe;});
  return safe;
};
const unsupported=(node,assetAllowed=safeAsset,linkAllowed=safeLink)=>node.type==='code'&&!!node.meta||!['code','inlineCode'].includes(node.type)&&(sourceNodes.has(node.type)||node.type==='image'&&!assetAllowed(node.url)||node.type==='link'&&!linkAllowed(node.url)||node.type==='text'&&hasUnsupportedSyntax(node.value.replace(/\[![A-Za-z]+\][+-]?/g,''))||Boolean(node.children?.some(child=>unsupported(child,assetAllowed,linkAllowed))));
// Presentation choices (blank-line spacing, bullet markers) can normalize on an
// actual rich edit. All semantic fields must survive the initial round trip.
const inlineFormatting=new Set(['strong','emphasis','delete','highlight','underline','subscript','superscript']);
const semantic=value=>{
  if(Array.isArray(value))return value.map(semantic);
  // Milkdown writes [**label**](url) as **[label](url)**. Only move
  // bold across a link when it covers the entire label.
  if(value?.type==='link'&&value.children.length===1&&value.children[0].type==='strong'){
    const [bold]=value.children;
    return semantic({...bold,children:[{...value,children:bold.children}]});
  }
  // Inline format order does not change the text's meaning. ProseMirror keeps
  // one mark order, while authored Markdown may nest these marks either way.
  if(value&&inlineFormatting.has(value.type)){
    const marks=[value.type];let leaf=value,color=value.color;
    while(leaf.children?.length===1&&inlineFormatting.has(leaf.children[0].type)){leaf=leaf.children[0];marks.push(leaf.type);color??=leaf.color;}
    if(marks.length>1&&marks.some(name=>['highlight','underline','subscript','superscript'].includes(name)))return {type:'inlineFormatting',marks:marks.sort(),color,children:semantic(leaf.children)};
  }
  if(value&&typeof value==='object')return Object.fromEntries(Object.entries(value).filter(([key])=>!['position','spread'].includes(key)).sort(([left],[right])=>left<right?-1:left>right?1:0).map(([key,entry])=>[key,semantic(entry)]));
  return typeof value==='string'?value.replace(/\r\n?/g,'\n'):value;
};
function syncDOMSelection(view,root){
  if(view.composing||document.activeElement?.matches?.('input,textarea,button')||document.activeElement?.closest?.('.markdown-source-fragment,.markdown-code-controls'))return;
  const selection=root.getRootNode().getSelection?.()||document.getSelection();
  if(!selection?.anchorNode||!selection.focusNode||!root.contains(selection.anchorNode)||!root.contains(selection.focusNode))return;
  try{const from=view.posAtDOM(selection.anchorNode,selection.anchorOffset),to=view.posAtDOM(selection.focusNode,selection.focusOffset);if(view.state.doc.resolve(from).parent.isTextblock&&view.state.doc.resolve(to).parent.isTextblock){const next=TextSelection.create(view.state.doc,from,to);if(view.state.selection.anchor!==from||view.state.selection.head!==to)view.dispatch(view.state.tr.setSelection(next));}}catch{/* Detached DOM is reconciled by the normal observer. */}
}
function taskItem(node,view,getPos,taskLabel){
  const dom=document.createElement('li'),contentDOM=document.createElement('div'),checkbox=document.createElement('input');
  checkbox.type='checkbox';checkbox.contentEditable='false';
  const paint=value=>{
    dom.dataset.task=value.attrs.checked===null?'false':'true';checkbox.hidden=value.attrs.checked===null;
    checkbox.checked=Boolean(value.attrs.checked);checkbox.setAttribute('aria-label',taskLabel(value.textContent));
  };
  paint(node);dom.append(checkbox,contentDOM);
  checkbox.addEventListener('change',()=>{
    const position=getPos();if(typeof position!=='number')return;
    const current=view.state.doc.nodeAt(position);view.dispatch(view.state.tr.setNodeMarkup(position,undefined,{...current.attrs,checked:checkbox.checked}));
  });
  return {dom,contentDOM,update(value){if(value.type!==node.type)return false;paint(value);return true;},stopEvent:event=>event.target===checkbox,ignoreMutation:mutation=>mutation.type==='attributes'&&(mutation.target===checkbox||mutation.target===dom)};
}
let diagrams;
// A diagram is an atomic presentation of its fenced source. There is no hidden
// editable code region for keyboard navigation or Backspace to enter.
const mermaidDiagram=$node('mermaid_diagram',()=>({group:'block',atom:true,selectable:true,
  attrs:{value:{default:'',validate:'string'}},leafText:node=>node.attrs.value,toDOM:()=>['div',{'data-mermaid-diagram':''}],
  parseMarkdown:{match:node=>node.type==='code'&&String(node.lang).toLowerCase()==='mermaid',runner:(state,node,type)=>state.addNode(type,{value:node.value})},
  toMarkdown:{match:node=>node.type.name==='mermaid_diagram',runner:(state,node)=>state.addNode('code',undefined,node.attrs.value,{lang:'mermaid'})}
}));
const diagramPresentation=$prose(()=>new Plugin({appendTransaction:(transactions,_before,state)=>{
  if(!transactions.some(transaction=>transaction.docChanged))return null;
  const blocks=[];state.doc.descendants((node,pos)=>{if(node.type.name==='code_block'&&String(node.attrs.language).toLowerCase()==='mermaid')blocks.push({node,pos});});if(!blocks.length)return null;
  const tr=state.tr,selected=blocks.find(({node,pos})=>state.selection.from>=pos&&state.selection.to<=pos+node.nodeSize);
  for(const {node,pos}of blocks.reverse())tr.replaceWith(pos,pos+node.nodeSize,state.schema.nodes.mermaid_diagram.create({value:node.textContent}));
  if(selected)tr.setSelection(NodeSelection.create(tr.doc,tr.mapping.map(selected.pos)));
  return tr;
}}));
function mermaidBlock(node){
  const dom=document.createElement('div'),preview=document.createElement('div'),status=document.createElement('p'),image=document.createElement('img');
  dom.className='markdown-mermaid-block';dom.contentEditable='false';
  preview.className='markdown-mermaid-preview';status.setAttribute('role','status');
  image.alt=t('markdown.mermaid_diagram');image.hidden=true;
  preview.append(status,image);dom.append(preview);
  let timer,generation=0,source,width;
  const schedule=(value,force=false)=>{
    const changed=value!==source;
    if(!changed&&!force)return;
    source=value;const current=++generation;clearTimeout(timer);
    // Keep the preview in the layout during a redraw. Removing it can remove
    // a scrollbar, change the available width again and restart rendering.
    if(changed){image.hidden=true;image.removeAttribute('src');}
    if(!value.trim()){status.textContent='';return;}
    if(new TextEncoder().encode(value).length>10000){status.textContent=t('markdown.mermaid_too_large');return;}
    if(/(?:https?:\/\/|data:|file:|javascript:)/i.test(value)){status.textContent=t('markdown.mermaid_external');return;}
    if(image.hidden)status.textContent=t('markdown.mermaid_loading');
    timer=setTimeout(async()=>{
      try{
        diagrams??=import(new URL('../mermaid/mermaid.js',import.meta.url).href);
        const {renderDiagram}=await diagrams,svg=renderDiagram(value,{maxWidth:preview.clientWidth||undefined});
        if(current!==generation)return;
        // SVG images cannot inherit page variables. Embed resolved theme colors
        // while retaining the image boundary used for untrusted diagram text.
        const xml=new DOMParser().parseFromString(svg,'image/svg+xml'),root=xml.documentElement,style=getComputedStyle(dom);
        const colors=Object.entries({bg:'--bs-body-bg',fg:'--bs-body-color',muted:'--bs-secondary-color',line:'--bs-body-color',surface:'--bs-tertiary-bg','surface-alt':'--bs-secondary-bg',border:'--bs-border-color',accent:'--bs-primary',critical:'--bs-danger',error:'--bs-danger'}).map(([name,token])=>'--pele-'+name+':'+style.getPropertyValue(token)).join(';');
        // CSP disables the parsed XML's style declaration. Preserve Pele's
        // original aliases verbatim instead of replacing them through CSSOM.
        root.setAttribute('style',root.getAttribute('style')+';'+colors);
        image.src='data:image/svg+xml;charset=utf-8,'+encodeURIComponent(new XMLSerializer().serializeToString(root));
        image.hidden=false;status.textContent='';
      }catch{if(current===generation&&image.hidden)status.textContent=t('markdown.mermaid_invalid');}
    },300);
  };
  const theme=new MutationObserver(()=>schedule(source,true));
  theme.observe(document.documentElement,{attributes:true,attributeFilter:['data-theme','data-bs-theme']});
  const resize=new ResizeObserver(entries=>{const next=Math.round(entries[0].contentRect.width);if(next>0&&next!==width){width=next;schedule(source,true);}});
  resize.observe(dom);
  schedule(node.attrs.value);
  return {dom,update(value){if(value.type!==node.type)return false;schedule(value.attrs.value);return true;},destroy(){++generation;clearTimeout(timer);theme.disconnect();resize.disconnect();image.removeAttribute('src');},ignoreMutation:()=>true};
}
export async function createMarkdownEditor({root,value,label,taskLabel,escape,changed,stateChanged,description,readOnly=false,resources,uploadFiles,expandSnippet,nativeFormatting}){
  let emptyMarker;do{emptyMarker='<!-- timekeeper-empty-'+crypto.randomUUID()+' -->';}while(value.includes(emptyMarker));
  const cleanGenerated=value=>value.replaceAll(emptyMarker,'');
  const assetAllowed=url=>resources?resources.allowsAsset(url):safeAsset(url),linkAllowed=url=>safeLink(url)||!!resources?.allowsLink(url);
  const code=codeTools(()=>readOnly);
  const hashtags=hashtagPresentation(resources);
  const brackets=bracketPairs(()=>readOnly,(view,transaction,at)=>{
    const position=transaction.doc.resolve(at),before=position.parent.textBetween(0,position.parentOffset,'','\ufffc'),match=/(!?)\[\[([^\[\]\n]{1,1024})\]\]$/.exec(before);if(!match)return;
    const from=at-match[0].length,node=wikiNode(view.state,match,from);if(!node)return;transaction.replaceWith(from,at,node).setSelection(TextSelection.near(transaction.doc.resolve(from+node.nodeSize)));
  });
  let composing=false;
  const wikiInput=nativeWikiInput(()=>readOnly,brackets.pending,()=>composing);
  const targets=new Set();let plainPaste=false;
  const bookmark=(position)=>{const view=editor.action(ctx=>ctx.get(editorViewCtx));const target={selection:(position===undefined?view.state.selection:TextSelection.near(view.state.doc.resolve(position))).getBookmark()};targets.add(target);return target;};
  const dialect=vaultDialect({unsupported:node=>unsupported(node,assetAllowed,linkAllowed),resources,readOnly:()=>readOnly,linkAllowed,emptyMarker});
  const changePlugin=$prose(()=>new Plugin({state:{init:()=>null,apply:transaction=>{for(const target of targets)target.selection=target.selection.map(transaction.mapping);return null;}},filterTransaction:transaction=>!transaction.docChanged||!readOnly&&safeDocument(transaction.doc,assetAllowed,linkAllowed),view:()=>({update:(view,previous)=>{
    const documentChanged=!view.state.doc.eq(previous.doc);if(documentChanged)changed?.();
    if(documentChanged||!view.state.selection.eq(previous.selection))stateChanged?.();
  }})}));
  const editor=Editor.make().config(ctx=>{
    ctx.set(rootCtx,root);ctx.set(defaultValueCtx,value);
    ctx.set(remarkGFMPlugin.options.key,{singleTilde:false});
    ctx.update(paragraphSchema.key,previous=>schemaContext=>{const schema=previous(schemaContext);return {...schema,toMarkdown:{...schema.toMarkdown,runner:(state,node)=>{if(node.content.size)schema.toMarkdown.runner(state,node);else state.openNode('paragraph').addNode('html',undefined,emptyMarker).closeNode();}}};});
    ctx.update(linkSchema.key,previous=>schemaContext=>autolinkSchema(previous(schemaContext)));
    ctx.update(codeBlockSchema.key,previous=>schemaContext=>{const schema=previous(schemaContext);return {...schema,parseMarkdown:{...schema.parseMarkdown,match:node=>node.type==='code'&&String(node.lang).toLowerCase()!=='mermaid'&&!isPlantUml(node.lang)}};});
    ctx.update(remarkStringifyOptionsCtx,options=>({...options,resourceLink:true,rule:'-',ruleRepetition:3,ruleSpaces:false}));
    ctx.set(editorViewOptionsCtx,{
      attributes:()=>({role:'textbox','aria-label':label,'aria-multiline':'true','aria-readonly':String(readOnly),...(!readOnly&&description?{'aria-describedby':description}:{}),tabindex:'0',spellcheck:'true'}),
      editable:()=>!readOnly,
      handleTextInput:(view,from,to,text)=>{
        if(text===' '&&from===to&&!readOnly&&!view.composing&&expandSnippet){
          const position=view.state.doc.resolve(from),marks=position.marks();
          if(!position.parent.type.spec.code&&!marks.some(mark=>['inlineCode','inline_code','code','link'].includes(mark.type.name))){
            const result=expandSnippet(position.parent.textBetween(0,position.parentOffset,'','\ufffc'));
            if(result){
              const start=from-result.length,content=result.text+' ',lines=content.split('\n');
              const tr=closeHistory(view.state.tr);
              if(lines.length===1)tr.insertText(content,start,to);
              else tr.replaceRange(start,to,new Slice(Fragment.fromArray(lines.map(line=>view.state.schema.nodes.paragraph.create(null,line?view.state.schema.text(line):null))),1,1));
              const offset=result.cursor??content.length,before=content.slice(0,offset);
              tr.setSelection(TextSelection.near(tr.doc.resolve(start+offset+(before.match(/\n/g)||[]).length)));
              view.dispatch(tr.scrollIntoView());return true;
            }
          }
        }
        return brackets.input(view,from,to,text);
      },
      handleKeyDown:(_view,event)=>{
        // DOM reconciliation also calls this with an undispatched key event.
        // Its DOM already contains the edit; keep the model's pre-edit selection.
        if(event.target&&!event.isComposing)syncDOMSelection(_view,root);
        if(brackets.keyDown(_view,event))return true;
        if(event.key.toLowerCase()==='v'&&(event.metaKey||event.ctrlKey))plainPaste=event.shiftKey;

        const foot=event.target?.closest?.('[data-footnote-reference]');if(foot&&['Enter',' '].includes(event.key)){event.preventDefault();foot.click();return true;}
        const link=event.target?.closest?.('a[href]');
        if(event.key==='Enter'&&link){
          event.preventDefault();link.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,button:0,ctrlKey:event.ctrlKey,metaKey:event.metaKey}));return true;
        }
        if(event.key==='Escape'){escape();return true;}return false;
      },
      nodeViews:{...dialect.nodeViews,list_item:(node,view,getPos)=>taskItem(node,view,getPos,taskLabel),code_block:code.nodeView,mermaid_diagram:mermaidBlock,plantuml_diagram:plantumlBlock,image:node=>{
        if(resources){
          if(resources.pdf&&pdfReference(node.attrs.src))return resources.pdf({kind:'relative',reference:node.attrs.src},node.attrs.alt||node.attrs.src.split('/').at(-1));
          const preview=resources.image(node.attrs.src,node.attrs.alt||'');
          return resources.decorateDiagram?.(preview,{kind:'relative',reference:node.attrs.src})||preview;
        }
        const dom=document.createElement(safeAsset(node.attrs.src)?'img':'span');
        if(dom.tagName==='IMG'){dom.src='/api/v1/journal-assets/'+node.attrs.src.slice(7);dom.alt=node.attrs.alt||'';dom.loading='lazy';}
        else dom.textContent=node.attrs.alt||'';
        return {dom};
      }},
      handleDOMEvents:{compositionstart:()=>{composing=true;return false;},compositionend:view=>{composing=false;setTimeout(()=>{if(!view.isDestroyed)view.dispatch(view.state.tr.setMeta(wikiCompositionEnd,true));},0);return false;},beforeinput:(view,event)=>{
        if(!nativeFormatting?.()||event.target!==view.dom||!event.cancelable||event.isComposing||view.composing||readOnly)return false;
        const action=event.inputType==='formatBold'?toggleStrongCommand:event.inputType==='formatItalic'?toggleEmphasisCommand:null;
        if(!action)return false;
        // Apply the platform edit through the same transaction as the toolbar.
        event.preventDefault();syncDOMSelection(view,root);editor.action(callCommand(action.key));return true;
      },click:(_view,event)=>{
        // Local note navigation uses the owner-aware resource adapter and draft guard.
        if(hashtags.click(event))return true;
        const foot=event.target.closest('[data-footnote-reference]');if(foot){event.preventDefault();const target=[...root.querySelectorAll('[data-footnote-definition]')].find(node=>node.dataset.footnoteDefinition===foot.dataset.footnoteReference);if(target){const pos=_view.posAtDOM(target,0);_view.dispatch(_view.state.tr.setSelection(TextSelection.near(_view.state.doc.resolve(pos))).scrollIntoView());}return true;}
        const link=event.target.closest('a[href]');if(!link)return false;
        const date=dailyNoteDate(link.dataset.dayNoteDate);
        if(date){
          event.preventDefault();
          if(event.button===0&&(event.metaKey||event.ctrlKey))window.open(dailyNoteHref(date),'_blank','noopener,noreferrer');
          else if(event.button===0){
            const navigation=new CustomEvent(dayNoteNavigation,{bubbles:true,cancelable:true,detail:{date,guards:[],leave:[]}});
            if(root.dispatchEvent(navigation))location.assign(dailyNoteHref(date));
          }
          return true;
        }
        event.preventDefault();const href=link.getAttribute('href');
        if(event.button===0&&href?.startsWith('#')){let wanted=href.slice(1);try{wanted=decodeURIComponent(wanted);}catch{}let found=false;view.state.doc.descendants((node,pos)=>{if(!found&&node.type.name==='heading'&&headingAnchor(node.textContent)===headingAnchor(wanted)){found=true;view.dispatch(view.state.tr.setSelection(TextSelection.near(view.state.doc.resolve(pos+1))).scrollIntoView());}});if(!found)root.dispatchEvent(new CustomEvent('timekeeper:markdown-link-error',{bubbles:true,detail:t('markdown.heading_missing',{heading:wanted})}));return true;}
        if(event.button===0&&resources?.allowsLink(href)){Promise.resolve(resources.openLink(href,link)).catch(error=>root.dispatchEvent(new CustomEvent('timekeeper:markdown-link-error',{bubbles:true,detail:error.message})));return true;}
        if(event.button===0&&safeLink(href)){
          const url=new URL(safeAsset(href)?'/api/v1/journal-assets/'+href.slice(7):href,location.href);
          if(['http:','https:'].includes(url.protocol))window.open(url.href,'_blank','noopener,noreferrer');else if(url.protocol==='mailto:')location.assign(url.href);
        }
        return true;
      }},
      handlePaste:(view,event)=>{
        if(readOnly)return true;syncDOMSelection(view,root);const forcePlain=plainPaste;plainPaste=false;
        const files=[...(event.clipboardData?.files||[])];
        if(files.length&&uploadFiles){event.preventDefault();uploadFiles(files,bookmark());return true;}
        const text=event.clipboardData?.getData('text/plain');if(text===undefined)return false;event.preventDefault();
        const selection=view.state.selection,code=selection.$from.parent.type.spec.code||(view.state.storedMarks||selection.$from.marks()).some(mark=>mark.type.name==='inlineCode');
        if(!forcePlain&&!code&&/^https?:\/\/[^\s<>\u0000-\u0020\u007f]+$/i.test(text)&&linkAllowed(text)){
          const type=view.state.schema.marks.link,transaction=view.state.tr;
          if(selection.empty)transaction.insertText(text).addMark(selection.from,selection.from+text.length,type.create({href:text,sourceAutolink:true})).removeStoredMark(type);
          else transaction.addMark(selection.from,selection.to,type.create({href:text}));
          view.dispatch(transaction.scrollIntoView());return true;
        }
        const html=event.clipboardData?.getData('text/html');
        if(!forcePlain&&!code){
          const slice=html?clipboardSlice(view.state.schema,html,text,linkAllowed):spreadsheetSlice(view.state.schema,text,{insideTable:isInTable(view.state)});
          if(slice){if(!pasteTable(view,slice))view.dispatch(view.state.tr.replaceSelection(slice).setMeta(wikiLiteralInput,!!html).scrollIntoView());return true;}
        }
        const match=/^(!?)\[\[([^\[\]\n]{1,1024})\]\]$/.exec(text);
        if(match&&wikiReference(match[2],!!match[1])&&!code&&!forcePlain){const date=!match[1]&&dailyNoteDate(match[2]);view.dispatch(view.state.tr.replaceSelectionWith(date?view.state.schema.nodes.daily_wikilink.create({date}):view.state.schema.nodes.vault_wikilink.create({value:match[2],embed:!!match[1]}),true));}
        else view.dispatch(view.state.tr.insertText(text).setMeta(wikiLiteralInput,forcePlain));plainPaste=false;return true;
      },
      handleDrop:(view,event,slice,moved)=>{
        const files=[...(event.dataTransfer?.files||[])];if(readOnly)return true;
        if(files.length&&uploadFiles){event.preventDefault();uploadFiles(files,bookmark(view.posAtCoords({left:event.clientX,top:event.clientY})?.pos));return true;}
        // Native intra-editor moves retain schema and history; external HTML is
        // routed through the same sanitizer as paste.
        if(moved)return false;
        const text=event.dataTransfer?.getData('text/plain')||'',html=event.dataTransfer?.getData('text/html')||'';
        event.preventDefault();const at=view.posAtCoords({left:event.clientX,top:event.clientY})?.pos;if(at!==undefined)view.dispatch(view.state.tr.setSelection(TextSelection.near(view.state.doc.resolve(at))));
        const safe=html?clipboardSlice(view.state.schema,html,text,linkAllowed):null;
        view.dispatch(safe?view.state.tr.replaceSelection(safe):view.state.tr.insertText(text));return true;
      }
    });
  }).use(dialect.guard).use(inlineStyles).use(commonmark.filter(plugin=>plugin!==docSchema)).use(trackedDocument).use(dialect.plugins).use(gfm.filter(plugin=>![...footnoteReferenceSchema,...footnoteDefinitionSchema,strikethroughInputRule].includes(plugin))).use(history).use(doubleStrike).use(dailyWikilink).use(dailyWikilinkRemark).use(autolinkRemark).use(emojiPlugin).use(vaultWikilinkInput).use(mermaidDiagram).use(diagramPresentation).use(plantumlDiagram).use(plantumlPresentation).use(code.plugin).use(brackets.plugin).use(wikiInput.plugin).use(hashtags.plugin).use(changePlugin);
  try{
    await editor.create();
    const view=editor.action(ctx=>ctx.get(editorViewCtx)),original=view.state.doc;
    const serialized=cleanGenerated(editor.action(getMarkdown()));
    const safe=editor.action(ctx=>{const parser=ctx.get(remarkCtx),tree=dialect.project(parser.parse(value),value);return JSON.stringify(semantic(tree))===JSON.stringify(semantic(dialect.project(parser.parse(serialized),serialized)));});
    if(!safe){await editor.destroy();return null;}
    const serialize=doc=>cleanGenerated(editor.action(ctx=>ctx.get(serializerCtx)(doc)));
    const origins=new Map();let epoch=0;
    const rememberSource=(source,document)=>{
      const render=editor.action(ctx=>{const parser=ctx.get(remarkCtx);return markdownSource({source,tree:dialect.project(parser.parse(source),source),document,serialize,equivalent:(left,right)=>JSON.stringify(semantic(dialect.project(parser.parse(left),left)))===JSON.stringify(semantic(dialect.project(parser.parse(right),right)))});});
      origins.set(document.attrs.sourceEpoch,{source,document,render});
      // PM history retains about 100 events. Keep a larger bounded set of source
      // epochs, plus the initial document, for exact undo across mode changes.
      while(origins.size>160){const oldest=[...origins.keys()].find(key=>key!==0);origins.delete(oldest);}
    };
    rememberSource(value,original);
    const setReadOnly=value=>{
      if(readOnly!==value){
        // A permission/connection refresh must not replace a newer DOM caret
        // with the view's last recorded selection while focus is in the editor.
        syncDOMSelection(view,root);
        readOnly=value;view.setProps({editable:()=>!readOnly});
      }
      code.setReadOnly();for(const checkbox of root.querySelectorAll('input[type=checkbox]'))checkbox.disabled=readOnly;for(const text of root.querySelectorAll('.markdown-source-fragment textarea,.markdown-callout input'))text.readOnly=readOnly;
    };
    const selectedHighlight=()=>{
      const {selection,storedMarks,schema}=view.state;
      if(selection.empty)return schema.marks.highlight.isInSet(storedMarks||selection.$from.marks());
      const start=selection.$from.parent.inlineContent?selection.$from:TextSelection.near(selection.$from).$from;
      return schema.marks.highlight.isInSet(start.nodeAfter?.marks||[]);
    };
    const command=(name,payload,focus=true)=>{
      if(readOnly||root.contains(document.activeElement)&&document.activeElement.closest?.('.markdown-source-fragment'))return false;
      if(name==='highlight_color'){
        if(payload!==null&&payload!==''&&!highlightColor(payload))return false;
        const {selection,schema,tr}=view.state,type=schema.marks.highlight,active=selectedHighlight();
        const mark=payload===null?null:type.create({color:payload||null});
        let {from,to}=selection;
        if(selection.empty&&active){
          // Include differently formatted runs within the same highlight.
          const {$from}=selection;
          from=to=$from.pos;
          while(from>$from.start()){
            const node=tr.doc.resolve(from).nodeBefore;
            if(!active.isInSet(node.marks))break;
            from-=node.nodeSize;
          }
          while(to<$from.end()){
            const node=tr.doc.resolve(to).nodeAfter;
            if(!active.isInSet(node.marks))break;
            to+=node.nodeSize;
          }
        }
        if(from===to){
          if(mark)tr.addStoredMark(mark);else tr.removeStoredMark(type);
        }else if(mark)tr.addMark(from,to,mark);
        else tr.removeMark(from,to,type);
        view.dispatch(closeHistory(tr));
      }else if(name==='callout'){
        if(!calloutIcons.has(payload))return false;
        const marker='[!'+payload.toUpperCase()+']';
        if(!wrapIn(view.state.schema.nodes.callout,{marker})(view.state,view.dispatch))return false;
      }else if(name==='clear_formatting'){
        const {from,to,empty}=view.state.selection;
        const marks=['strong','emphasis','underline','strike_through','inlineCode','highlight','subscript','superscript'];
        const transaction=view.state.tr;
        for(const mark of marks){
          const type=view.state.schema.marks[mark];
          if(empty)transaction.removeStoredMark(type);
          else transaction.removeMark(from,to,type);
        }
        view.dispatch(transaction);
      }else if(name==='link'){
        if(!linkAllowed(payload))return false;
        if(!editor.action(callCommand(updateLinkCommand.key,{href:payload}))){
          const {from,empty}=view.state.selection;
          if(empty)view.dispatch(view.state.tr.insertText(payload,from).addMark(from,from+payload.length,view.state.schema.marks.link.create({href:payload})));
          else editor.action(callCommand(toggleLinkCommand.key,{href:payload}));
        }
      }else if(name==='image_properties'){
        const selected=view.state.selection.node;if(!selected)return false;
        if(selected.type.name==='image'&&!payload?.embed){view.dispatch(view.state.tr.setNodeMarkup(view.state.selection.from,undefined,{...selected.attrs,alt:String(payload?.alt||'').slice(0,2000)}));}
        else if(selected.type.name==='vault_wikilink'&&selected.attrs.embed||selected.type.name==='image'&&payload?.embed){
          const target=selected.type.name==='image'?payload.path:selected.attrs.value.split('|')[0],width=payload.width?Number(payload.width):null,height=payload.height?Number(payload.height):null;
          if(width&&(!Number.isInteger(width)||width<1||width>2000)||height&&(!Number.isInteger(height)||height<1||height>2000)||height&&!width)return false;
          const value=target+(width?'|'+width+(height?'x'+height:''):payload.alt?'|'+String(payload.alt).replace(/[\[\]\r\n|]/g,''): '');if(!wikiReference(value,true))return false;
          view.dispatch(view.state.tr.replaceSelectionWith(view.state.schema.nodes.vault_wikilink.create({value,embed:true})));
        }else return false;
      }else if(name==='wiki_embed'||name==='wiki_link'){
        if(!wikiReference(payload?.value,name==='wiki_embed'))return false;view.dispatch(view.state.tr.replaceSelectionWith(view.state.schema.nodes.vault_wikilink.create({value:payload.value,embed:name==='wiki_embed'})));
      }else if(name==='image'||name==='asset_link'){
        if(!assetAllowed(payload?.path))return false;
        if(name==='image')view.dispatch(view.state.tr.replaceSelectionWith(view.state.schema.nodes.image.create({src:payload.path,alt:payload.label})));
        else{
          const {from,to}=view.state.selection,label=payload.label||payload.path;
          view.dispatch(view.state.tr.insertText(label,from,to).addMark(from,from+label.length,view.state.schema.marks.link.create({href:payload.path})));
        }
      }else if(['list','ordered','tasks'].includes(name)){
        const {from,to,$from}=view.state.selection,lists=new Map();
        // Changing the selected type converts a containing list in place;
        // wrapping an existing list would leave the command unapplied.
        for(let depth=$from.depth;depth>0;depth--){const node=$from.node(depth);if(['bullet_list','ordered_list'].includes(node.type.name)&&to<=$from.end(depth)){lists.set($from.before(depth),node);break;}}
        if(!lists.size)view.state.doc.nodesBetween(from,to,(node,pos)=>{if(['bullet_list','ordered_list'].includes(node.type.name)){lists.set(pos,node);return false;}return true;});
        if(lists.size){
          let transaction=view.state.tr;const type=view.state.schema.nodes[name==='ordered'?'ordered_list':'bullet_list'];
          for(const [pos,node]of lists){
            transaction=transaction.setNodeMarkup(pos,type,node.attrs);
            node.forEach((item,offset)=>{if(item.type.name==='list_item')transaction=transaction.setNodeMarkup(pos+1+offset,undefined,{...item.attrs,checked:name==='tasks'?item.attrs.checked??false:null});});
          }
          view.dispatch(transaction);
        }else editor.action(callCommand(name==='ordered'?wrapInOrderedListCommand.key:wrapInBulletListCommand.key));
        if(name==='tasks'){
        const {from,to,$from,empty}=view.state.selection;let transaction=view.state.tr;
        if(empty){
          for(let depth=$from.depth;depth>0;depth--){const item=$from.node(depth);if(item.type.name==='list_item'){transaction=transaction.setNodeMarkup($from.before(depth),undefined,{...item.attrs,checked:item.attrs.checked??false});break;}}
        }else{
          view.state.doc.nodesBetween(from,to,(item,position)=>{if(item.type.name==='list_item')transaction=transaction.setNodeMarkup(position,undefined,{...item.attrs,checked:item.attrs.checked??false});});
        }
        if(transaction.docChanged)view.dispatch(transaction);
        }
      }else{
        const action=commands[name];if(!action){const applied=structuredCommand(view,name,{singleCell:!focus});if(applied&&focus)view.focus();return applied;}
        const level=name==='heading'?(payload??2):undefined;
        if(name==='heading'&&(!Number.isInteger(level)||level<1||level>6))return false;
        if(name==='hr'&&!view.state.selection.empty)view.dispatch(view.state.tr.setSelection(TextSelection.near(view.state.doc.resolve(view.state.selection.to),-1)));
        editor.action(callCommand(action.key,level));
      }
      if(focus)view.focus();return true;
    };
    let snapshot=original,snapshotText=value,comparisonText,comparisonDocument;
    const markdown=()=>{const current=view.state.doc,result=(origins.get(current.attrs.sourceEpoch)?.render||serialize)(wikiInput.project(view.state));snapshot=current;snapshotText=result;return result;};
    const matchesSource=text=>{
      const current=view.state.doc;
      const origin=origins.get(current.attrs.sourceEpoch);
      if(text===origin?.source&&current.eq(origin.document)||text===value&&current.eq(original)||text===snapshotText&&current.eq(snapshot))return true;
      if(text===origin?.source||text===value&&current.attrs.sourceEpoch===0||text===snapshotText&&current.attrs.sourceEpoch===snapshot.attrs.sourceEpoch)return false;
      if(text!==comparisonText){
        comparisonText=text;comparisonDocument=null;
        try{comparisonDocument=editor.action(ctx=>ctx.get(parserCtx)(text));}catch{/* Unknown source stays conservatively dirty. */}
      }
      // A different document cannot be the saved source. Only an equal parse
      // needs exact serialization, e.g. returning to a saved state after a mode switch.
      return !!comparisonDocument&&current.content.eq(comparisonDocument.content)&&markdown()===text;
    };
    setReadOnly(readOnly);
    return {
      markdown,
      replaceMarkdown:source=>{try{
        if(readOnly)return false;const parsed=editor.action(ctx=>ctx.get(parserCtx)(source)),canonical=serialize(parsed);
        const safe=editor.action(ctx=>{const parser=ctx.get(remarkCtx);return JSON.stringify(semantic(dialect.project(parser.parse(source),source)))===JSON.stringify(semantic(dialect.project(parser.parse(canonical),canonical)));});if(!safe)return false;
        const document=parsed.type.create({...parsed.attrs,sourceEpoch:++epoch},parsed.content);rememberSource(source,document);
        view.dispatch(closeHistory(view.state.tr.replaceWith(0,view.state.doc.content.size,document.content).setDocAttribute('sourceEpoch',epoch)));
        view.dispatch(closeHistory(view.state.tr));rememberSource(source,view.state.doc);snapshot=view.state.doc;snapshotText=source;return true;
      }catch{return false;}},
      bookmark,
      insertAt:(target,name,payload)=>{if(readOnly||!target)return false;const insertion=target.selection.resolve(view.state.doc),follow=view.state.selection.eq(insertion),restore={selection:view.state.selection.getBookmark()};if(!follow)targets.add(restore);try{view.dispatch(view.state.tr.setSelection(insertion));const applied=command(name,payload,false);if(!follow)view.dispatch(view.state.tr.setSelection(restore.selection.resolve(view.state.doc)));return applied;}finally{targets.delete(restore);}},
      release:target=>targets.delete(target),
      matchesSource,
      taskContext:()=>{
        const {empty,$from}=view.state.selection;if(!empty||$from.parent.type.name!=='paragraph'||!$from.parent.textContent.trim())return null;
        const item=$from.node($from.depth-1);if(item?.type.name!=='list_item'||item.attrs.checked==null||item.firstChild!==$from.parent)return null;
        const position=$from.start();
        return {checkboxRect:()=>view.nodeDOM($from.before($from.depth-1))?.querySelector(':scope > input[type=checkbox]')?.getBoundingClientRect(),offset:()=>{const source=markdown().replace(/\r\n?/g,'\n'),tree=editor.action(ctx=>dialect.project(ctx.get(remarkCtx).parse(source),source));return cursorMap(tree,view.state.doc,source).source(position);}};
      },
      focus:()=>view.focus(),
      syncSelection:()=>syncDOMSelection(view,root),
      setReadOnly,
      command,
      listType:()=>{
        const {from,to,$from}=view.state.selection;
        const type=node=>node.type.name==='list_item'&&node.attrs.checked!=null?'tasks':node.type.name==='ordered_list'?'ordered':node.type.name==='bullet_list'?'list':'';
        for(let depth=$from.depth;depth>0;depth--){const value=type($from.node(depth));if(value)return value;}
        // Select-all remains an AllSelection after a list command. Like text
        // style, report the first selected block while retaining that selection.
        let value='';view.state.doc.nodesBetween(from,to,node=>{if(value)return false;const found=type(node);if(found){value=node.firstChild?.attrs.checked!=null?'tasks':found;return false;}return true;});return value;
      },
      imageDetails:()=>{const node=view.state.selection.node;if(node?.type.name==='image')return {path:node.attrs.src,alt:node.attrs.alt||'',embed:false};if(node?.type.name==='vault_wikilink'&&node.attrs.embed){const ref=wikiReference(node.attrs.value,true);return {...ref,alt:ref?.width?'':ref?.label||'',embed:true};}return null;},
      position:()=>{const source=markdown().replace(/\r\n?/g,'\n'),tree=editor.action(ctx=>dialect.project(ctx.get(remarkCtx).parse(source),source)),map=cursorMap(tree,view.state.doc,source);return {anchor:map.source(view.state.selection.anchor),head:map.source(view.state.selection.head,view.state.selection.head>view.state.selection.anchor?-1:1),scrollTop:view.dom.scrollTop};},
      restorePosition:position=>{const source=markdown().replace(/\r\n?/g,'\n'),tree=editor.action(ctx=>dialect.project(ctx.get(remarkCtx).parse(source),source)),map=cursorMap(tree,view.state.doc,source),anchor=map.rich(position.anchor),head=map.rich(position.head??position.anchor);view.dispatch(view.state.tr.setSelection(TextSelection.between(view.state.doc.resolve(anchor),view.state.doc.resolve(head))));view.dom.scrollTop=position.scrollTop||0;},
      composing:()=>view.composing,
      finishWiki:()=>{if(!readOnly&&!view.composing)view.dispatch(view.state.tr.setMeta(wikiInputComplete,true));},
      context:()=>({text:view.state.selection.$from.parent.textContent,table:Array.from({length:view.state.selection.$from.depth},(_,index)=>view.state.selection.$from.node(index+1).type.spec.tableRole).includes('cell')||Array.from({length:view.state.selection.$from.depth},(_,index)=>view.state.selection.$from.node(index+1).type.spec.tableRole).includes('header_cell'),block:view.state.selection.$from.parent.type.name}),
      selectedText:()=>view.state.doc.textBetween(view.state.selection.from,view.state.selection.to,'\n'),
      selectionRect:()=>{try{return view.coordsAtPos(view.state.selection.to);}catch{return null;}},
      fileDropTarget:(left,top)=>{
        const hit=view.posAtCoords({left,top});
        if(!hit)return null;
        const position=TextSelection.near(view.state.doc.resolve(hit.pos)).from;
        const rect=view.coordsAtPos(position);
        return {position,left:rect.left,top:rect.top,height:rect.bottom-rect.top};
      },
      highlightColor:()=>selectedHighlight()?.attrs.color,
      active:name=>{if(name==='highlight')return !!selectedHighlight();const type=view.state.schema.marks[{bold:'strong',italic:'emphasis',strike:'strike_through',inline_code:'inlineCode',link:'link'}[name]||name];return !!type&&!!type.isInSet(view.state.storedMarks||view.state.selection.$from.marks());},
      outline:()=>{const values=[];view.state.doc.descendants((node,pos)=>{if(node.type.name==='heading')values.push({text:node.textContent,level:node.attrs.level,pos,anchor:headingAnchor(node.textContent)});});return values;},
      scrollTo:(position)=>{view.dispatch(view.state.tr.setSelection(TextSelection.near(view.state.doc.resolve(Math.min(position+1,view.state.doc.content.size)))).scrollIntoView());view.focus();},
      slash:()=>{const {$from,empty}=view.state.selection;if(!empty||$from.parent.type.name!=='paragraph')return null;const match=/^\/([\w-]*)$/.exec($from.parent.textBetween(0,$from.parentOffset));return match?{query:match[1],from:$from.start(),to:$from.pos}:null;},
      replaceSlash:(name,payload)=>{const {$from}=view.state.selection;view.dispatch(view.state.tr.delete($from.start(),$from.pos));return command(name,payload);},
      wikiQuery:()=>{const {$from,empty}=view.state.selection;if(!empty||$from.parent.type.spec.code||$from.marks().some(mark=>['inlineCode','link'].includes(mark.type.name)))return null;
        const range=wikiCompletion($from.parent.textBetween(0,$from.parent.content.size,'','\ufffc'),$from.parentOffset);return range?{...range,from:$from.start()+range.from,to:$from.start()+range.to}:null;},
      emojiQuery:()=>{const {$from,empty}=view.state.selection;if(!empty||$from.parent.type.spec.code||$from.marks().some(mark=>['inlineCode','link'].includes(mark.type.name)))return null;const match=/(?:^|\s):([a-z0-9_+-]{1,40})$/.exec($from.parent.textBetween(0,$from.parentOffset));return match?{query:match[1],from:$from.pos-match[1].length-1,to:$from.pos}:null;},
      insertEmoji:(range,name)=>{if(readOnly||!emojiFor(name))return false;view.dispatch(view.state.tr.replaceWith(range.from,range.to,view.state.schema.nodes.emoji_shortcode.create({name})));view.focus();return true;},
      insertWiki:(range,path)=>{if(readOnly)return false;view.dispatch(view.state.tr.replaceWith(range.from,range.to,view.state.schema.nodes.vault_wikilink.create({value:path,embed:!!range.embed})));view.focus();return true;},
      headingLevel:()=>{
        const {from,to,$from}=view.state.selection;
        if($from.parent.isTextblock)return $from.parent.type.name==='heading'?$from.parent.attrs.level:0;
        let level=0,found=false;
        view.state.doc.nodesBetween(from,to,node=>{if(found)return false;if(node.isTextblock){level=node.type.name==='heading'?node.attrs.level:0;found=true;return false;}return true;});
        return level;
      },
      linkHref:()=>view.state.selection.$from.marks().find(mark=>mark.type.name==='link')?.attrs.href||'',
      destroy:()=>editor.destroy()
    };
  }catch(error){await editor.destroy().catch(()=>{});throw error;}
}
