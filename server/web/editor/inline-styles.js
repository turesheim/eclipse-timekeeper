import {highlightColor,styleHighlight} from '../src/markdown-highlight.js';
import {$mark,$remark,$command,$inputRule} from '@milkdown/kit/utils';
import {toggleMark} from '@milkdown/kit/prose/commands';
import {InputRule} from '@milkdown/kit/prose/inputrules';
import {markRule} from '@milkdown/kit/prose';
import {remarkInlineStyles} from './remark-inline-styles.js';

// Preserve unsupported prefixes if ProseMirror reparses an edited DOM range.
// Only our own elements may supply unvalidated source to the serializer.
const authoredColors=new WeakMap();
const definitions=[['underline','u'],['highlight','mark',/(?<!=)==([^=\n]+)==$/],['subscript','sub',/(?<!~)~([^~\s]+)~$/],['superscript','sup',/(?<!\^)\^([^\^\s]+)\^$/]];
const plugins=[$remark('timekeeperInlineStyles',()=>remarkInlineStyles)];
export const inlineStyleCommands={};
for(const [name,tag,pattern]of definitions){
  const schema=$mark(name,()=>({
    excludes:['subscript','superscript'].includes(name)?'subscript superscript':name,
    attrs:name==='highlight'?{color:{default:null}}:{},
    parseDOM:[{tag,getAttrs:dom=>name==='highlight'?{color:authoredColors.get(dom)??highlightColor(dom.dataset.highlightColor)}:{}}],
    toDOM:mark=>{
      if(name!=='highlight'||mark.attrs.color==null)return [tag,0];
      const dom=document.createElement('mark');
      authoredColors.set(dom,mark.attrs.color);styleHighlight(dom,mark.attrs.color);
      return {dom,contentDOM:dom};
    },
    parseMarkdown:{match:node=>node.type===name,runner:(state,node,type)=>state.openMark(type,node.color==null?{}:{color:node.color}).next(node.children).closeMark(type)},
    toMarkdown:{match:mark=>mark.type.name===name,runner:(state,mark)=>{state.withMark(mark,name,undefined,mark.attrs.color==null?{}:{color:mark.attrs.color});}}
  }));
  const command=$command('Toggle'+name,ctx=>()=>toggleMark(schema.type(ctx)));
  inlineStyleCommands[name]=command;plugins.push(schema,command);
  if(!pattern)continue;
  const input=$inputRule(ctx=>{
    const rule=markRule(pattern,schema.type(ctx));
    return new InputRule(pattern,(state,match,start,end)=>{
      const {$from}=state.selection,before=$from.parent.textBetween(0,start-$from.start());
      if($from.parent.type.spec.code||$from.marks().some(mark=>['inlineCode','link'].includes(mark.type.name))||(before.match(/\\+$/)?.[0].length||0)%2)return null;
      if(name==='highlight'){
        const prefix=/^\{([^}=]*)\}(?=.)/.exec(match[1]);
        if(prefix){
          const body=start+2+prefix[0].length,length=match[1].length-prefix[0].length;
          return state.tr.delete(end-1,end).delete(start,body)
            .addMark(start,start+length,schema.type(ctx).create({color:prefix[1]}))
            .setStoredMarks(state.storedMarks||[]);
        }
      }
      return rule.handler(state,match,start,end);
    });
  });
  plugins.push(input);
}
export const inlineStyles=plugins;
