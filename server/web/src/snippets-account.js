import {t} from './i18n.js';
import {node,button,field,section} from './account-ui.js';
import {defaultSnippets,configureSnippets,bindTextareaSnippets,snippetAt} from './snippets.js';

export async function renderSnippets(view){
  let loaded=await view.session.request('/me');if(!view.valid())return;
  const card=section(view,t('snippets.title')),form=node('form',undefined,'snippets-form');
  const feedback=node('p','','form-feedback');feedback.setAttribute('role','status');
  const help=node('details',undefined,'mb-3'),guide=node('p',t('snippets.help'),'hint');
  guide.id='snippets-help';help.append(node('summary',t('snippets.guide')),guide);
  card.append(node('p',t('snippets.description'),'hint'),help);

  const layout=node('div',undefined,'snippets-layout'),sidebar=node('div');
  const list=node('div',undefined,'list-group snippets-list'),details=node('div');
  const entries=[];
  let selected;
  function select(entry){
    selected=entry;
    for(const item of entries){
      item.wrap.hidden=item!==entry;
      item.choice.classList.toggle('active',item===entry);
      item.choice.setAttribute('aria-pressed',String(item===entry));
    }
    add.disabled=!view.canWrite||entries.length>=50;
  }
  function row(value={keyword:'',content:''}){
    const wrap=node('div');
    const keyword=field(wrap,t('snippets.keyword'),value.keyword,{maxLength:33});
    keyword.pattern=';[A-Za-z](?:[A-Za-z0-9_]|-){0,31}';keyword.spellcheck=false;
    const label=node('label',t('snippets.content'),'form-label'),content=node('textarea',undefined,'form-control');
    content.id=keyword.id+'-content';label.htmlFor=content.id;content.value=value.content;
    content.required=true;content.rows=4;content.maxLength=16384;content.setAttribute('aria-describedby',guide.id);
    keyword.disabled=content.disabled=!view.canWrite;
    const choice=button('',()=>select(entry),'list-group-item list-group-item-action text-start');
    const name=node('strong',undefined,'d-block text-truncate'),preview=node('span',undefined,'d-block small text-truncate');
    choice.append(name,preview);
    const entry={keyword,content,wrap,choice};entries.push(entry);
    function update(){
      name.textContent=keyword.value||t('snippets.snippet');
      preview.textContent=content.value.slice(0,100);
    }
    wrap.addEventListener('input',update);update();
    const remove=button(t('snippets.remove'),()=>{
      const index=entries.indexOf(entry);
      entries.splice(index,1);choice.remove();wrap.remove();
      select(entries[index]??entries.at(-1));(selected?.choice??add).focus();changed();
    },'btn btn-sm btn-outline-danger mt-2');
    remove.disabled=!view.canWrite;
    wrap.append(label,content,remove);details.append(wrap);list.append(choice);
    return entry;
  }
  function populate(values){
    const index=entries.indexOf(selected);
    entries.length=0;list.replaceChildren();details.replaceChildren();
    for(const value of values)row(value);
    select(entries[index]??entries[0]);
  }
  function changed(){view.dirty.add(form);feedback.textContent='';}
  function valid({keyword,content}){return keyword.validity.valid&&content.validity.valid;}
  function draft({keyword,content}){return {keyword:keyword.value,content:content.value};}
  const add=button(t('snippets.add'),()=>{
    select(row());list.scrollTop=list.scrollHeight;selected.keyword.focus();changed();
  },'btn btn-sm btn-outline-secondary');
  sidebar.append(list,add);layout.append(sidebar,details);
  const save=node('button',t('snippets.save'),'btn btn-primary');save.type='submit';
  const reset=button(t('snippets.reset'),()=>void persist(null,reset));
  async function persist(values,submit){
    if(!view.valid()||view.busy)return;
    await view.run(async()=>{
      if(values){
        const keys=new Set();let bytes=0;
        for(const entry of values){const key=entry.keyword.toLowerCase();if(keys.has(key)||[...entry.content].length>8192)throw new Error(t('snippets.invalid'));keys.add(key);bytes+=new TextEncoder().encode(entry.keyword+entry.content).length;}
        if(bytes>65536)throw new Error(t('snippets.invalid'));
      }
      const reply=await view.session.request('/me',{method:'PUT',etag:loaded.etag,body:{zoneId:loaded.data.zoneId,textSnippets:values}});if(!view.valid())return;
      loaded=reply;configureSnippets(reply.data);populate(reply.data.textSnippets??defaultSnippets);view.clean(form);feedback.textContent=t('snippets.saved');void view.refreshProfile(reply).catch(()=>{});
    },{submit,feedback,write:true});
  }
  // Reveal invalid fields before the browser tries to focus them.
  form.noValidate=true;
  form.addEventListener('input',changed);
  form.addEventListener('submit',event=>{
    event.preventDefault();
    const invalid=entries.find(entry=>!valid(entry));
    if(invalid){select(invalid);form.reportValidity();return;}
    void persist(entries.map(draft),save);
  });
  save.disabled=reset.disabled=!view.canWrite;
  const actions=node('div',undefined,'d-flex flex-wrap gap-2');actions.append(save,reset);
  form.append(layout,feedback,actions);

  const label=node('label',t('snippets.test'),'form-label mt-3'),test=node('textarea',undefined,'form-control');
  test.id='snippets-test';label.htmlFor=test.id;test.rows=3;test.placeholder=t('snippets.try');
  bindTextareaSnippets(test,prefix=>snippetAt(prefix,{
    snippets:entries.filter(valid).map(draft),
    zone:loaded.data.zoneId,locale:loaded.data.locale||undefined
  }));
  card.append(form,label,test);populate(loaded.data.textSnippets??defaultSnippets);
}
