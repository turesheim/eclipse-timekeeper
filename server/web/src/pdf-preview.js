import {t} from './i18n.js';
import {iconButton} from './icons.js';

const assets=new URL('./assets/pdfjs/',import.meta.url);
let engine;
function loadEngine(){
  engine??=import('./assets/pdfjs/pdf.js').then(pdf=>{
    pdf.GlobalWorkerOptions.workerSrc=new URL('pdf.worker.js',assets).href;
    return pdf;
  }).catch(error=>{engine=null;throw error;});
  return engine;
}

export function pdfPage(reference){
  const match=/#page=([1-9]\d*)$/i.exec(reference.split('|')[0]);
  const page=Number(match?.[1]);return Number.isSafeInteger(page)&&page>0?page:1;
}

/** Render private PDF bytes as one inert canvas page, with no document scripting or link layer. */
export function pdfPreview({label,load,active=()=>true,open,reference,initialPage=1}){
  const dom=document.createElement('span');dom.className='markdown-pdf-preview';dom.contentEditable='false';dom.dataset.pdfState='loading';
  const toolbar=document.createElement('span');toolbar.className='markdown-pdf-toolbar';
  const title=document.createElement(open?'button':'span');title.textContent=label;title.className='markdown-pdf-title';
  if(open){title.type='button';title.classList.add('btn','btn-link');title.addEventListener('click',async event=>{
    event.preventDefault();try{await open(title);}catch(error){if(live()){title.title=error.message;title.dispatchEvent(new CustomEvent('timekeeper:markdown-link-error',{bubbles:true,detail:error.message}));}}
  });}
  if(reference?.kind==='wiki')title.dataset.wikiReference=reference.reference;
  const navigation=document.createElement('span');navigation.className='markdown-pdf-navigation';navigation.hidden=true;
  const previous=document.createElement('button'),next=document.createElement('button');
  for(const button of [previous,next]){button.type='button';button.className='btn btn-sm btn-outline-secondary';button.disabled=true;}
  iconButton(previous,'chevron-left',t('markdown.pdf_previous'));iconButton(next,'chevron-right',t('markdown.pdf_next'));
  const counter=document.createElement('span');counter.setAttribute('role','status');navigation.append(previous,counter,next);toolbar.append(title,navigation);
  const status=document.createElement('span');status.className='markdown-pdf-status';status.setAttribute('role','status');status.textContent=t('markdown.pdf_loading');
  const canvas=document.createElement('canvas');canvas.hidden=true;canvas.setAttribute('role','img');dom.append(toolbar,status,canvas);
  const controller=new AbortController();let destroyed=false,started=false,loadingTask,documentProxy,renderTask,pageNumber=initialPage,observer;
  const live=()=>!destroyed&&active();
  function release(){
    renderTask?.cancel();renderTask=null;
    const task=loadingTask;loadingTask=null;documentProxy=null;
    if(task)void task.destroy().catch(()=>{});
  }
  function fail(){
    if(!live())return;
    dom.dataset.pdfState='error';status.textContent=t('markdown.pdf_invalid');status.hidden=false;canvas.hidden=true;navigation.hidden=true;release();
  }
  async function render(number){
    if(!live()||!documentProxy)return;
    previous.disabled=next.disabled=true;status.hidden=false;status.textContent=t('markdown.pdf_loading');
    let page;
    try{
      page=await documentProxy.getPage(number);if(!live())return;
      const natural=page.getViewport({scale:1});
      if(!Number.isFinite(natural.width)||!Number.isFinite(natural.height)||natural.width<=0||natural.height<=0)throw new Error('Invalid page size');
      const scale=Math.min(2,1400/natural.width,1900/natural.height,Math.sqrt(3_000_000/(natural.width*natural.height)));
      const viewport=page.getViewport({scale});canvas.width=Math.max(1,Math.ceil(viewport.width));canvas.height=Math.max(1,Math.ceil(viewport.height));
      renderTask=page.render({canvas,viewport,background:'#ffffff'});await renderTask.promise;renderTask=null;
      if(!live())return;
      pageNumber=number;const description=t('markdown.pdf_page',{page:number,total:documentProxy.numPages});counter.textContent=description;
      canvas.setAttribute('aria-label',label+' · '+description);canvas.hidden=false;status.hidden=true;navigation.hidden=false;dom.dataset.pdfState='ready';
      previous.disabled=number===1;next.disabled=number===documentProxy.numPages;
    }catch{fail();}finally{if(live()&&documentProxy)page?.cleanup();if(!live())release();}
  }
  async function start(){
    observer?.disconnect();if(started||!live())return;started=true;
    try{
      const loaded=await load(controller.signal);if(!live())return;
      if(loaded.entry)title.dataset.resolved='true';
      const blob=loaded.blob||loaded,head=await blob.slice(0,1024).text();if(!head.includes('%PDF-'))throw new Error('Invalid PDF');
      const pdf=await loadEngine();if(!live())return;
      const data=new Uint8Array(await blob.arrayBuffer());if(!live())return;
      loadingTask=pdf.getDocument({data,disableFontFace:true,useWasm:false,enableXfa:false,disableWorkerRendering:true,
        isOffscreenCanvasSupported:false,isImageDecoderSupported:false,canvasMaxAreaInBytes:32_000_000,
        cMapUrl:new URL('cmaps/',assets).href,cMapPacked:true,standardFontDataUrl:new URL('standard_fonts/',assets).href,
        iccUrl:new URL('iccs/',assets).href,wasmUrl:new URL('wasm/',assets).href});
      documentProxy=await loadingTask.promise;if(!live()){release();return;}
      await render(Math.min(pageNumber,documentProxy.numPages));
    }catch{fail();}finally{if(!live())release();}
  }
  previous.addEventListener('click',()=>void render(pageNumber-1));next.addEventListener('click',()=>void render(pageNumber+1));
  if(typeof IntersectionObserver==='function'){
    observer=new IntersectionObserver(entries=>{if(entries.some(entry=>entry.isIntersecting))void start();},{rootMargin:'200px'});observer.observe(dom);
  }else void start();
  return {dom,stopEvent:()=>true,ignoreMutation:()=>true,destroy(){destroyed=true;observer?.disconnect();controller.abort();release();canvas.width=canvas.height=0;}};
}
