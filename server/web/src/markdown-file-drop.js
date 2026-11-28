import {t} from './i18n.js';

const imageTypes=new Set(['image/png','image/jpeg','image/gif','image/webp']);

/** External files use the same upload and insertion path as the image picker. */
export function bindMarkdownFileDrop(field){
  const marker=document.createElement('span');
  marker.className='markdown-drop-caret';marker.hidden=true;marker.setAttribute('aria-hidden','true');
  field.root.append(marker);
  const clear=()=>{marker.hidden=true;};
  const targetAt=event=>{
    if(field.readOnly||field.loading||field.bannerBusy||!field.onUpload)return null;
    const {clientX:x,clientY:y}=event;
    if(field.editor&&field.rich.contains(event.target))return field.editor.fileDropTarget(x,y);
    if(event.target!==field.text)return null;
    const position=field.caret.sourceDropOffset(field.text,x,y);
    if(position===null)return null;
    const rect=field.caret.sourceRect(field.text,position);
    return rect&&{position,left:rect.left,top:rect.top,height:rect.height};
  };
  field.root.addEventListener('dragover',event=>{
    if(!Array.from(event.dataTransfer?.types||[]).includes('Files'))return;
    event.preventDefault();event.stopPropagation();
    const target=targetAt(event);
    event.dataTransfer.dropEffect=target?'copy':'none';
    if(!target){clear();return;}
    Object.assign(marker.style,{left:target.left+'px',top:target.top+'px',height:target.height+'px'});
    marker.hidden=false;
  },true);
  field.root.addEventListener('dragleave',clear,true);
  field.root.addEventListener('dragend',clear,true);
  field.root.addEventListener('drop',event=>{
    const files=Array.from(event.dataTransfer?.files||[]);
    if(!files.length)return;
    event.preventDefault();event.stopPropagation();clear();
    const target=targetAt(event);
    if(!target)return;
    if(files.some(file=>file.type.startsWith('image/')&&!imageTypes.has(file.type))){
      field.status.textContent=t('markdown.unsupported_image');
      return;
    }
    if(field.editor)void field.uploadFiles(files,field.editor.bookmark(target.position));
    else void field.uploadFiles(files,undefined,undefined,{selection:{start:target.position,end:target.position}});
  },true);
  return clear;
}
