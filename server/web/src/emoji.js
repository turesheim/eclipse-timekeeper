import {emojiNames} from './assets/emoji/emoji.js';
export const emojiFor=name=>Object.hasOwn(emojiNames,name)?emojiNames[name]:null;
/** A colon at a word boundary starts completion, including before the first letter. */
export function emojiCompletion(text,at){
  const match=/(?:^|\s):([a-z0-9_+-]{0,80})$/i.exec(text.slice(0,at));
  if(!match)return null;
  return {query:match[1],from:at-match[1].length-1,to:at+(text[at]===':'?1:0)};
}
export function emojiSuggestions(query,limit=12){
  const term=query.toLowerCase();return Object.keys(emojiNames).filter(name=>name.includes(term)).sort((a,b)=>Number(b.startsWith(term))-Number(a.startsWith(term))).slice(0,limit).map(name=>({name,emoji:emojiNames[name]}));
}
/** Plain display labels only; document parsing separately respects code and escapes. */
export const emojiText=value=>value.replace(/:([a-z0-9_+-]{1,80}):/g,(source,name)=>emojiFor(name)||source);
