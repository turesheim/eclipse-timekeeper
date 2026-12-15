import {t} from './i18n.js';
import {icon} from './icons.js';
import {noteTitle} from './note-title.js';

function group(...inputs){
  const grid=document.createElement('div');
  grid.className='task-field-grid';
  for(const input of inputs)grid.append(input.closest('label'));
  return grid;
}

function row(key,glyph,content,describe,clear){
  const details=document.createElement('details'),summary=document.createElement('summary');
  const value=document.createElement('span');
  const update=()=>{value.textContent=describe();};
  details.dataset.taskRow=key;
  summary.append(icon(glyph),t('tasks.'+key),value,icon('down'));
  details.append(summary,content);
  if(clear){
    const button=document.createElement('button');
    button.type='button';
    button.className='btn btn-sm btn-outline-secondary';
    button.textContent=t('tasks.clear');
    button.addEventListener('click',()=>{
      clear();
      update();
      details.open=false;
      summary.focus();
    });
    content.append(button);
  }
  details.addEventListener('input',update);
  details.addEventListener('change',update);
  details.addEventListener('invalid',()=>{details.open=true;},true);
  update();
  return {details,update};
}

function momentRow(key,moment){
  const {kind,date,time,zone,read}=moment;
  return row(key,key==='deadline'?'calendar-check':'clock',group(kind,date,time,zone),()=>{
    const current=read();
    return [current?.date,current?.time,current?.timeZone].filter(Boolean).join(' · ')||t('tasks.add_date');
  },()=>{
    kind.value='';
    date.value=time.value='';
    kind.dispatchEvent(new Event('change'));
  }).details;
}

function heading(key){
  const title=document.createElement('h3');
  title.textContent=t('tasks.'+key);
  return title;
}

/** Move the bound controls once so disclosure toggles never rebuild a draft. */
export function layoutTaskEditor({notes,url,source,openSource,scheduled,due,start,client,project,status,priority}){
  const body=notes.closest('label').parentElement;
  notes.rows=4;
  body.append(notes.closest('label'));
  if(source){
    const link=document.createElement('button');
    link.type='button';
    link.className='btn btn-link p-0 text-start';
    link.textContent=t('tasks.source_note',{title:noteTitle(source)});
    link.addEventListener('click',()=>openSource(link));
    body.append(link);
  }
  if(url)body.append(row('link','link',group(url),()=>url.value||t('tasks.add_link')).details);
  body.append(heading('schedule'),
    row('scheduled_day','calendar',group(scheduled),()=>scheduled.value||t('tasks.add_date'),()=>{scheduled.value='';}).details,
    momentRow('deadline',due));
  if(start)body.append(momentRow('start_row',start));
  body.append(heading('organization'),group(client,project,...(status?[status]:[]),priority));
}

export function moreTaskDetails(parent,home,categories,order,format){
  const selected=input=>input.value&&input.selectedOptions[0]?.textContent;
  const describe=()=>[selected(home),selected(parent),categories.value.trim().replaceAll('\n',', '),
    Number(order.value)?t('tasks.sibling_order')+' '+order.value:'',format.value==='TEXT'?'':format.value]
    .filter(Boolean).join(' · ');
  return row('more_details','sliders',group(parent,home,categories,order,format),describe);
}
