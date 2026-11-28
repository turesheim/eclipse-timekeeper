import {addDays,monday} from './model.js';
import {t} from './i18n.js';
import {TrackDayNotes} from './track-day-notes.js';
import {JournalNoteEditor} from './journal-note-editor.js';

/** ISO week-based year and week number, including weeks crossing calendar years. */
export function isoWeek(date){
  const start=monday(date),thursday=new Date(start+'T12:00:00Z');thursday.setUTCDate(thursday.getUTCDate()+3);
  const year=thursday.getUTCFullYear(),first=monday(String(year).padStart(4,'0')+'-01-04');
  const number=Math.round((Date.parse(start+'T12:00:00Z')-Date.parse(first+'T12:00:00Z'))/604800000)+1;
  return String(year).padStart(4,'0')+'-W'+String(number).padStart(2,'0');
}

export function isoWeekStart(week){
  const [year,number]=week.split('-W');
  return addDays(monday(year+'-01-04'),(Number(number)-1)*7);
}

export async function savedWeeks(session,first,last){
  const range=new URLSearchParams({fromWeek:isoWeek(first),toWeek:isoWeek(last)});
  const {data}=await session.request('/week-notes?'+range);
  return new Set(data.items.filter(note=>note.hasBody).map(note=>note.week));
}

export class WeekNoteEditor extends JournalNoteEditor {
  constructor(root,callbacks){
    super(root,callbacks,'track-week-note','track-weekly-journal');
  }
  open(week,session,writable){
    return super.open({week,originSelector:`[data-track-week-note="${week}"]`,path:'/week-notes/'+week,title:t('today.week_note',{week}),deleteConfirm:t('week_notes.delete_confirm',{week})},session,writable);
  }
}

/** Today uses the daily editor with the week-note API and no day label. */
export class WeekJournal extends TrackDayNotes {
  constructor(root,grid,title,callbacks,{phone,actions}){
    super(root,grid,title,{...callbacks,onDeleted:()=>void this.close(true)},
      {inline:true,weekly:true,prefix:'today-week',mainActions:actions,compactTools:phone});
    this.dialog.hidden=true;
    this.dialog.addEventListener('keydown',event=>{
      if(event.key!=='Escape'||event.defaultPrevented||event.target.closest('dialog'))return;
      event.preventDefault();void this.close();
    });
  }
  get opened(){return !!this.editor&&!this.dialog.hidden;}
  canLeave(){return this.canLeaveInline();}
  openWeek(week,session,writable,draftable){
    const result=this.showInline(week,session,writable,draftable);
    this.dialog.hidden=!this.editor;
    return result;
  }
  async close(force=false){
    const editor=this.editor;
    if(!editor)return;
    if(!force&&(!await this.canLeave()||this.editor!==editor))return;
    this.dialog.hidden=true;
    this.closeEditor();
    this.callbacks.onClosed(editor.key,!force);
  }
  reset(){super.reset();this.dialog.hidden=true;}
}
