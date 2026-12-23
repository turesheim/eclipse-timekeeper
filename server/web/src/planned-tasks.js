import {clientColors} from './calendar-model.js';
import {dateTimeFormat} from './formatters.js';
import {getLocale,t} from './i18n.js';
import {icon,projectIcon} from './icons.js';
import {dateInZone,taskPresentation} from './model.js';
import {taskMomentDate} from './tasks-model.js';

const node=(tag,text,className)=>{const value=document.createElement(tag);if(text!==undefined)value.textContent=text;if(className)value.className=className;return value;};

export function sidebarGroupHeading(date){
  const heading=node('h4',dateTimeFormat(getLocale(),{weekday:'long',day:'numeric',month:'short',timeZone:'UTC'})
    .format(new Date(date+'T12:00:00Z')),'today-group-heading');
  return heading;
}

/** One task list follows the active journal or Notes sidebar. */
export class PlannedTasks {
  constructor(root,onOpenTask){
    this.root=root;
    this.section=root.closest('section');
    this.title=this.section.querySelector('h3');
    this.onOpenTask=onOpenTask;
    this.rows=new Map();
  }
  reset(){
    this.rows.clear();
    delete this.root.dataset.groups;
    this.root.replaceChildren();
  }
  placeAfter(anchor){
    if(this.section.previousElementSibling!==anchor)anchor.after(this.section);
  }
  showAfter(anchor,data,{week,first,end}){
    this.placeAfter(anchor);
    this.title.textContent=t(week?'today.week_tasks':'today.planned_tasks');
    const root=this.root,groups=new Map(),zone=data.profile.data.zoneId;
    const today=dateInZone(Date.now(),zone);
    for(const task of data.tasks){
      if(task.status==='COMPLETED')continue;
      const due=taskMomentDate(task.due,zone).date;
      const critical=!week&&!!due&&due<=today;
      const includeToday=critical&&first===today;
      const date=week?due:(includeToday?today:task.scheduledDate);
      if(!date||date<first||date>=end)continue;
      if(!groups.has(date))groups.set(date,[]);
      groups.get(date).push({task,critical,due});
    }
    const dates=[...groups.keys()].sort(),key=JSON.stringify([week,dates,getLocale()]);
    const focused=root.contains(document.activeElement)?document.activeElement.dataset.todayTask:null;
    if(root.dataset.groups!==key){
      root.dataset.groups=key;root.replaceChildren();this.rows.clear();
      for(const date of dates){
        if(week)root.append(sidebarGroupHeading(date));
        const list=node('ul',undefined,'today-list');list.dataset.taskGroup=date;root.append(list);
      }
      if(!dates.length)root.append(node('p',t(week?'today.no_week_tasks':'today.no_planned_tasks'),'hint'));
    }
    if(!dates.length)return;
    const keys=new Set();
    for(const list of root.querySelectorAll('[data-task-group]'))groups.get(list.dataset.taskGroup).forEach(({task,critical,due},index)=>{
      keys.add(task.id);let entry=this.rows.get(task.id);
      if(!entry){
        const item=node('li',undefined,'today-task'),action=node('button',undefined,'calendar-summary-card today-planned-task'),title=node('strong'),context=node('span');
        action.type='button';action.dataset.todayTask=task.id;action.append(title,context);item.append(action);
        action.addEventListener('click',()=>this.onOpenTask(task.id,action));entry={item,action,title,context};this.rows.set(task.id,entry);
      }
      const presentation=taskPresentation(task),project=data.projects.find(value=>value.id===task.projectId),client=data.clients.find(value=>value.id===(project?.clientId||task.clientId));
      if(entry.title.textContent!==presentation.title||entry.critical!==critical){
        entry.title.textContent=presentation.title;
        if(critical){
          const alarm=icon('alarm');alarm.classList.add('me-1');entry.title.prepend(alarm);
        }
        entry.critical=critical;
      }
      const label=t('tasks.open',{title:presentation.title});
      entry.action.setAttribute('aria-label',critical?label+' · '+t('tasks.due',{date:due}):label);
      entry.action.style.setProperty('--client-color',clientColors(client?.color).background);
      const context=[client?.name,project?.name].filter(Boolean).join(' · ');
      if(entry.context.textContent!==context||entry.projectIcon!==project?.icon){
        entry.context.replaceChildren(client?.name||'');
        if(project)entry.context.append(client?' · ':'',projectIcon(project)||'',project.name);
        entry.projectIcon=project?.icon;
      }
      entry.context.hidden=!context;
      if(list.children[index]!==entry.item)list.insertBefore(entry.item,list.children[index]||null);
    });
    for(const [id,entry]of this.rows)if(!keys.has(id)){entry.item.remove();this.rows.delete(id);}
    if(focused&&document.activeElement===document.body)this.rows.get(focused)?.action.focus({preventScroll:true});
  }
}
