import {dateTimeFormat} from './formatters.js';
import {getLocale,t} from './i18n.js';
import {hasUnsupportedSyntax} from './markdown-document.js';
import {addDays,instantText} from './model.js';

export const calendarTodo=item=>item.componentType==='VTODO';
export const calendarItemStatus=item=>calendarTodo(item)?t('calendar.todo')+' · '+t('calendar.todo_status.'+(item.todoStatus||'NEEDS-ACTION')):t(item.activityIds?.length?'calendar.recorded':'calendar.planned');
export function calendarItemWhen(item,zone,compact=false){
  if(item.undated)return t('calendar.undated');
  if(!item.allDay){
    const format=compact?value=>dateTimeFormat(getLocale(),{hour:'2-digit',minute:'2-digit',hourCycle:'h23',timeZone:zone}).format(new Date(value)):value=>instantText(value,zone);
    return format(item.start)+(!item.end||item.start===item.end?'':(compact?'–':' → ')+format(item.end));
  }
  if(compact)return t('calendar.all_day');
  const format=date=>dateTimeFormat(getLocale(),{dateStyle:'medium',timeZone:'UTC'}).format(new Date(date+'T12:00:00Z'));
  const last=addDays(item.endDate,-1);
  return t('calendar.all_day')+' · '+format(item.firstDate)+(last!==item.firstDate?' – '+format(last):'');
}

function noteMetadataText(value){
  const text=value?.trim().replace(/\s*\r?\n\s*|\r/g,' ');
  if(!text)return '';
  // Escapes protect Markdown syntax. A code span also keeps text resembling
  // unsupported extensions visible in the formatted editor.
  if(hasUnsupportedSyntax(text)){
    const delimiter='`'.repeat(1+Math.max(0,...(text.match(/`+/g)||[]).map(run=>run.length)));
    return delimiter+' '+text+' '+delimiter;
  }
  return text.replace(/[\\*`_[\]~^=<>&!@:/]/g,'\\$&');
}

export function calendarEventNoteBody(event,zone){
  const fields=[
    ['event_notes.when',calendarItemWhen(event,zone)],
    ['event_notes.location',noteMetadataText(event.location)],
    ['event_notes.attendees',noteMetadataText(event.attendees?.join(', '))]
  ];
  return fields.filter(([,value])=>value).map(([label,value])=>'**'+t(label)+':** '+value).join('\n\n')+'\n\n';
}
