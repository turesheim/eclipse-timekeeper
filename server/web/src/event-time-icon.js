import {dateTimeFormat} from './formatters.js';
import {icon} from './icons.js';
import {instantNanos} from './model.js';

const center=8,radius=7,halfDayMinutes=720;
const halfDayNanos=43_200_000_000_000n;
const svgNamespace='http://www.w3.org/2000/svg';

function faceMinute(instant,zone){
  const parts=dateTimeFormat('en-GB',{hour:'2-digit',minute:'2-digit',hourCycle:'h23',timeZone:zone}).formatToParts(new Date(instant));
  const hour=Number(parts.find(part=>part.type==='hour').value);
  const minute=Number(parts.find(part=>part.type==='minute').value);
  return (hour*60+minute)%halfDayMinutes;
}

function point(minute,distance=radius){
  const angle=minute*2*Math.PI/halfDayMinutes;
  return [center+Math.sin(angle)*distance,center-Math.cos(angle)*distance].map(value=>Number(value.toFixed(4)));
}

export function clockFace(start,end,zone){
  if(end&&instantNanos(end)-instantNanos(start)>=halfDayNanos)return {kind:'full'};
  const from=faceMinute(start,zone),to=end?faceMinute(end,zone):from;
  const sweep=(to-from+halfDayMinutes)%halfDayMinutes;
  // A point in time, or a range whose local endpoints fall in the same minute.
  if(!sweep)return {kind:'point',position:point(from,radius-1.3)};
  return {kind:'range',path:`M ${center} ${center} L ${point(from).join(' ')} A ${radius} ${radius} 0 ${sweep>360?1:0} 1 ${point(to).join(' ')} Z`};
}

function svgElement(name,attributes){
  const element=document.createElementNS(svgNamespace,name);
  for(const [attribute,value] of Object.entries(attributes))element.setAttribute(attribute,value);
  return element;
}

export function weeklyEventTimeIcon(event,zone){
  if(event.allDay)return icon('calendar');
  const face=clockFace(event.start,event.end,zone);
  const svg=svgElement('svg',{viewBox:'0 0 16 16',width:'1em',height:'1em','aria-hidden':'true'});
  svg.append(svgElement('circle',{cx:center,cy:center,r:radius,stroke:'currentColor',fill:face.kind==='full'?'currentColor':'none'}));
  if(face.kind==='range')svg.append(svgElement('path',{d:face.path,fill:'currentColor'}));
  if(face.kind==='point')svg.append(svgElement('circle',{cx:face.position[0],cy:face.position[1],r:1.1,fill:'currentColor'}));
  return svg;
}
