const formatting=new Set(['strong','emphasis','delete','highlight','underline','subscript','superscript']);
const ordinaryText=node=>node.type==='text'&&Object.keys(node).every(key=>['type','value','position'].includes(key));

// Some exports put spaces inside bold delimiters or split a bold heading
// into adjacent runs. Only repair literal, unescaped markers in whole headings.
export function headingChildren({children},source){
  const tail=children.at(-1);
  if(tail?.type!=='text'||!tail.position||source?.slice(tail.position.start.offset,tail.position.end.offset)!==tail.value)return children;
  // Milkdown reads the delimiter at the mark's start, inside a linked label.
  const strong=(content,marker=children[0])=>[{type:'strong',children:content,position:{start:marker.position.start,end:tail.position.end}}];
  if(children.length===1){
    const match=/^\*\*([^*\s][^*\r\n]*)[ \t]\*\*$/.exec(tail.value);
    if(match)return strong([{...tail,value:match[1].trimEnd()}]);
  }
  if(children.length===2&&/^\*\*[ \t]+[^*\r\n]+\*\*$/.test(tail.value)){
    const [first]=children,suffix={...tail,value:tail.value.slice(2,-2)};
    if(first.type==='strong')return strong([...first.children,suffix]);
    if(first.type==='link'&&first.children.length===1&&first.children[0].type==='strong')
      return strong([{...first,children:first.children[0].children},suffix],first.children[0]);
  }
  return children;
}

/** ProseMirror stores one mark of each type; flatten redundant authored nesting. */
export function normalizeFormatting(tree,source){
  const visit=(node,active)=>{
    const mark=formatting.has(node.type),redundant=mark&&active.has(node.type)&&Object.keys(node).every(key=>['type','children','position'].includes(key));
    if(!node.children)return [node];
    const next=mark?new Set([...active,node.type]):active,children=[];
    const content=node.type==='heading'?headingChildren(node,source):node.children;
    for(const child of content.flatMap(child=>visit(child,next))){
      const previous=children.at(-1);
      if(previous&&ordinaryText(previous)&&ordinaryText(child))children[children.length-1]={...previous,value:previous.value+child.value,
        ...(previous.position&&child.position?{position:{start:previous.position.start,end:child.position.end}}:{})};
      else children.push(child);
    }
    return redundant?children:[{...node,children}];
  };
  return visit(tree,new Set())[0];
}
