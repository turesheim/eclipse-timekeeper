import {projectIcon} from './icons.js';

export function clientSwatch(client){
  if(!/^#[0-9a-f]{6}$/i.test(client?.color))return null;
  const swatch=document.createElement('span');
  swatch.className='task-client-swatch';
  swatch.style.backgroundColor=client.color;
  swatch.setAttribute('aria-hidden','true');
  return swatch;
}

// Keep the native select, its accessible name and its keyboard behavior.
function decorate(select){
  const wrap=document.createElement('span');
  wrap.className='task-assignment-select';
  select.before(wrap);
  wrap.append(select);
  return marker=>{
    if(wrap.firstChild!==select)wrap.firstChild.remove();
    if(marker)wrap.prepend(marker);
  };
}

export function taskAssignmentMarkers(client,project,directory){
  const showColor=decorate(client),showIcon=decorate(project);
  const update=()=>{
    const {clients,projects}=directory();
    showColor(clientSwatch(clients.find(item=>item.id===client.value)));
    showIcon(projectIcon(projects.find(item=>item.id===project.value)));
  };
  update();
  return update;
}
