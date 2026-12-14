import {t,getLocale} from './i18n.js';
import {splitMarkdown} from './markdown-document.js';
import {bannerMetadata} from './markdown-banner.js';
import {dailyBannerSnapshot,replaceBanner} from './daily-banner-model.js';
import {seasonalArtwork} from './seasonal-banner-catalog.js';
import {imagePreview} from './image-preview.js';
import {rasterType} from './notes-links.js';
import {automaticDailyBanner} from './daily-banner-automatic.js';

const node=(tag,text,className)=>{const value=document.createElement(tag);if(text!==undefined)value.textContent=text;if(className)value.className=className;return value;};
const button=key=>{const value=node('button',t('daily_banner.'+key),'btn btn-outline-secondary');value.type='button';return value;};

/** Banner changes use the complete, ETagged vault file after flushing prose. */
export function dailyBannerTools(f){
  const resources=f.resources;if(!resources?.readBanner)return;
  automaticDailyBanner(f);
  const manualImage=()=>resources.manualBannerImage?.()||resources.manualWeekBanner?.();
  const group=node('div'),add=button('add'),change=button('change'),restore=button('restore'),retry=button('retry_forecast');group.append(add,change,restore,retry);f.addActionsGroup(group);
  f.syncDailyBanner=()=>{
    const daily=resources.dailyBannerContext?.(),manual=manualImage();
    group.hidden=(!daily&&!manual)||f.readOnly;
    const saved=f.banner.snapshot||dailyBannerSnapshot(f.frontmatter);
    add.hidden=!daily||!!saved;restore.hidden=!daily||!saved;retry.hidden=!daily||!saved||saved.forecast.length===3||!daily.weatherLocation;
    change.textContent=t(manual&&!bannerMetadata(f.frontmatter)?'daily_banner.add_image':'daily_banner.change');
    for(const action of group.children)action.disabled=f.loading||f.readOnly;
    f.syncAutomaticBanner();
  };
  f.banner.dom.addEventListener('timekeeper:banner-metadata',()=>{f.syncDailyBanner();f.syncActions();});
  retry.addEventListener('click',()=>{f.clearAutomaticBanner();f.syncAutomaticBanner();});
  const run=async(operation,{picture=false}={})=>{
    if(f.readOnly||f.loading||(!resources.dailyBannerContext?.()&&!(picture&&manualImage())))return;
    const generation=f.generation,active=()=>generation===f.generation&&!f.readOnly;let saved=false;
    try{
      // Flush before locking: autosave refuses to save a loading editor.
      const context=await resources.readBanner({requireDate:!picture});if(!active())return;
      if(picture&&resources.manualBannerImage?.()&&(!context.id||!resources.bannerMatches(context)))throw new Error(t('notes.stale'));
      f.loading=true;f.bannerBusy=true;f.controls();f.status.textContent='';
      const result=await operation(context,active);if(!result||!active())return;
      await resources.writeBanner(context,result);saved=true;
    }catch(error){if(active())f.status.textContent=error.message||t('daily_banner.failed');}
    finally{if(generation===f.generation){f.loading=false;f.bannerBusy=false;f.controls();if(saved)await resources.bannerChanged();}}
  };
  add.addEventListener('click',()=>void run(async(context,active)=>{
    const header=splitMarkdown(context.text).frontmatter;if(dailyBannerSnapshot(header))return;
    const preview=(await context.session.request('/daily-banners/'+context.date+'/preview')).data;if(!active())return;
    const artwork=seasonalArtwork(preview.season,preview.weather),response=await fetch(artwork.path,{credentials:'same-origin'});
    if(!response.ok)throw new Error(t('daily_banner.failed'));const bytes=new Uint8Array(await response.arrayBuffer());if(!active())return;
    const reference=await resources.uploadBanner(context,bytes,'png');if(!active())return;
    const temperature=new Intl.NumberFormat(getLocale(),{style:'unit',unit:'celsius',maximumFractionDigits:1});
    const snapshot={version:1,date:preview.date,zoneId:preview.zoneId,season:preview.season,seasonal:{reference,x:artwork.x,y:artwork.y,id:artwork.id,version:artwork.version},forecast:preview.forecast.map(slot=>({...slot,label:t('daily_banner.condition_'+slot.condition),temperature:temperature.format(slot.temperatureCelsius)})),provider:preview.provider,capturedAt:preview.capturedAt};
    // An existing user picture stays in place until the owner explicitly restores the seasonal art.
    return replaceBanner(context.text,{...(bannerMetadata(header)||snapshot.seasonal),snapshot});
  }));
  restore.addEventListener('click',()=>void run(async context=>{
    const snapshot=dailyBannerSnapshot(splitMarkdown(context.text).frontmatter);if(!snapshot)return;
    return replaceBanner(context.text,snapshot.seasonal);
  }));
  change.addEventListener('click',()=>void run(async(context,active)=>{
    const value=await chooseImage(f,context,active);if(!value||!active())return;
    let reference=value.reference;
    if(value.file){const bytes=new Uint8Array(await value.file.arrayBuffer());if(!rasterType(bytes))throw new Error(t('daily_banner.invalid_image'));reference=await resources.uploadBanner(context,bytes,value.extension);}
    if(!active())return;return replaceBanner(context.text,{reference,x:value.x,y:value.y});
  },{picture:true}));
}

function chooseImage(f,context,active){
  return new Promise(resolve=>{
    const dialog=node('dialog',undefined,'app-dialog banner-image-dialog shadow-lg'),title=node('h2',t('daily_banner.change'));title.id='banner-title-'+crypto.randomUUID();dialog.setAttribute('aria-labelledby',title.id);
    const makeField=(key,input)=>{const label=node('label',t('daily_banner.'+key));input.classList.add('form-control');label.append(input);dialog.append(label);return input;};
    dialog.append(title);const file=makeField('upload',node('input'));file.type='file';file.accept='image/png,image/jpeg,image/gif,image/webp';
    const search=makeField('search',node('input'));search.type='search';const select=makeField('existing',node('select'));select.size=4;select.append(new Option(t('daily_banner.choose'),''));
    const preview=node('div',undefined,'markdown-banner banner-image-preview');preview.setAttribute('aria-hidden','true');dialog.append(preview);
    const crop=axis=>{const value=makeField('crop_'+axis,node('input'));value.type='range';value.min='0';value.max='1';value.step='.01';value.value=String(bannerMetadata(splitMarkdown(context.text).frontmatter)?.[axis]??.5);return value;};
    const x=crop('x'),y=crop('y'),error=node('p','','alert alert-danger');error.hidden=true;error.setAttribute('role','alert');dialog.append(error);
    const actions=node('div',undefined,'dialog-actions'),cancel=button('cancel'),save=button('save');save.className='btn btn-primary';actions.append(cancel,save);dialog.append(actions);
    let shown,sequence=0;const position=()=>{if(shown)shown.dom.style.objectPosition=x.value*100+'% '+y.value*100+'%';};
    const paint=()=>{shown?.destroy();shown=null;preview.replaceChildren();if(file.files?.[0]){const picked=file.files[0];shown=imagePreview({alt:'',load:async()=>picked});}else if(select.value)shown=f.resources.wikiImage(select.value,'');if(shown)preview.append(shown.dom);position();save.disabled=!shown;};
    x.addEventListener('input',position);y.addEventListener('input',position);file.addEventListener('change',()=>{if(file.files?.[0])select.value='';paint();});select.addEventListener('change',()=>{file.value='';paint();});
    const lookup=async()=>{
      const current=++sequence,query=search.value.trim();
      const valid=()=>active()&&current===sequence&&dialog.open;
      select.setAttribute('aria-busy','true');error.hidden=true;
      try{
        const entries=await f.resources.bannerImages(query);if(!valid())return;
        const selected=select.value,paths=entries.map(entry=>entry.path);
        // Keep an imported short reference available until the user narrows the list.
        if(!query&&selected&&!paths.includes(selected))paths.push(selected);
        const options=document.createDocumentFragment();
        options.append(new Option(t(paths.length?'daily_banner.choose':'daily_banner.no_images'),''));
        for(const path of paths)options.append(new Option(path,path));
        select.replaceChildren(options);select.value=paths.includes(selected)?selected:'';
        if(selected!==select.value)paint();
      }catch(failure){if(valid()){error.hidden=false;error.textContent=failure.message;}}
      finally{if(valid())select.removeAttribute('aria-busy');}
    };
    search.addEventListener('input',()=>void lookup());const original=bannerMetadata(splitMarkdown(context.text).frontmatter);if(original){select.append(new Option(original.reference,original.reference));select.value=original.reference;}
    let result=null;cancel.addEventListener('click',()=>dialog.close());save.addEventListener('click',()=>{
      const picked=file.files?.[0],extension=picked?.name.split('.').at(-1).toLowerCase();
      if(picked&&(picked.size>5_000_000||!['png','jpg','jpeg','gif','webp'].includes(extension))){error.hidden=false;error.textContent=t('daily_banner.invalid_image');return;}
      if(!active()||!picked&&!select.value)return;result={file:picked,extension:extension==='jpeg'?'jpg':extension,reference:select.value,x:Number(x.value),y:Number(y.value)};dialog.close();
    });
    dialog.addEventListener('close',()=>{++sequence;shown?.destroy();dialog.remove();if(f.dailyBannerDialog===dialog)f.dailyBannerDialog=null;resolve(result);},{once:true});
    f.dailyBannerDialog=dialog;f.root.append(dialog);dialog.showModal();paint();void lookup();
  });
}
