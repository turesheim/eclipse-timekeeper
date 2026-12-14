import {highlightColor} from './markdown-highlight.js';
import {t} from './i18n.js';

export function highlightPicker(field,trigger,id){
  const menu=document.createElement('div'),picker=document.createElement('div');
  menu.id=id;menu.popover='auto';menu.className='dropdown-menu markdown-block-menu shadow';
  menu.setAttribute('role','menu');menu.setAttribute('aria-label',t('markdown.highlight_color'));
  trigger.setAttribute('aria-haspopup','menu');trigger.setAttribute('aria-controls',id);
  trigger.setAttribute('aria-expanded','false');
  const choose=color=>{
    if(!field.editor||field.readOnly||field.loading||field.bannerBusy)return;
    close();field.editor.command('highlight_color',color);
  };
  const item=(label,click)=>{
    const button=document.createElement('button');
    button.type='button';button.className='dropdown-item';button.tabIndex=-1;
    button.setAttribute('role','menuitem');button.textContent=label;
    button.addEventListener('click',click);menu.append(button);return button;
  };
  // The default uses ordinary Markdown and follows the active theme.
  for(const color of ['yellow','red','green','blue']){
    const button=item(t('markdown.highlight_'+color),()=>choose(color==='yellow'?'':color));
    button.setAttribute('role','menuitemradio');button.dataset.color=color;
    const sample=document.createElement('span');sample.className='markdown-highlight-sample';
    sample.dataset.highlightColor=color;button.prepend(sample);
  }
  menu.addEventListener('beforetoggle',event=>{
    if(event.newState!=='open')return;
    const color=highlightColor(field.editor.highlightColor())?.trim().toLowerCase()||'yellow';
    for(const button of menu.querySelectorAll('[data-color]'))button.setAttribute('aria-checked',String(button.dataset.color===color));
  });

  picker.id=id+'-custom';picker.popover='auto';picker.className='markdown-block-menu markdown-highlight-picker shadow p-3 rounded border bg-body text-body';
  picker.setAttribute('role','dialog');picker.setAttribute('aria-label',t('markdown.highlight_custom'));
  const input=document.createElement('input'),label=document.createElement('label');
  input.className='form-control';input.placeholder='rgb(144 238 144 / 70%)';
  label.className='w-100';label.append(t('markdown.highlight_custom'),input);
  const custom=item(t('markdown.highlight_custom')+'…',()=>{
    menu.hidePopover();
    input.value=field.editor.highlightColor()||'';input.setCustomValidity('');
    picker.showPopover();position();input.select();input.focus();
  });
  custom.setAttribute('aria-haspopup','dialog');custom.setAttribute('aria-controls',picker.id);
  item(t('markdown.highlight_remove'),()=>choose(null));
  field.bindFormattingMenu(trigger,menu);
  const apply=()=>{
    const color=input.value.trim();
    if(highlightColor(color))choose(color);
    else{input.setCustomValidity(t('markdown.highlight_invalid'));input.reportValidity();}
  };
  input.addEventListener('input',()=>input.setCustomValidity(''));
  input.addEventListener('keydown',event=>{
    if(event.key==='Enter'&&!event.isComposing){event.preventDefault();event.stopPropagation();apply();}
  });
  const submit=document.createElement('button');
  submit.type='button';submit.className='btn btn-primary mt-2';submit.textContent=t('markdown.highlight_apply');
  submit.addEventListener('click',apply);
  picker.append(label,submit);field.root.append(menu,picker);
  const position=()=>field.positionFormattingMenu(trigger,picker);
  picker.addEventListener('beforetoggle',event=>{
    const listen=event.newState==='open'?'addEventListener':'removeEventListener';
    window[listen]('resize',position);document[listen]('scroll',position,true);
  });
  picker.addEventListener('keydown',event=>{
    if(event.key==='Escape'){event.stopPropagation();event.preventDefault();picker.hidePopover();trigger.focus();}
  });
  function close(){
    if(menu.matches(':popover-open'))menu.hidePopover();
    if(picker.matches(':popover-open'))picker.hidePopover();
  }
  return {close};
}
