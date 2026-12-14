// Keep authored syntax separate from CSS. Only accept standalone colors that
// the browser can also paint without inheriting values from the document.
let pixel;
export function highlightColor(value){
  if(typeof value!=='string'||!value.trim()||/[<>;{}\\!\r\n]|\/\*|\b(?:currentcolor|inherit|initial|unset|revert(?:-layer)?|var|env|attr|light-dark)\b/i.test(value)
      ||!CSS.supports('background-color',value))return null;
  if(!pixel){
    const canvas=document.createElement('canvas');canvas.width=canvas.height=1;
    pixel=canvas.getContext('2d',{willReadFrequently:true});
  }
  if(!pixel)return null;
  // Invalid canvas assignments leave the previous fill style unchanged.
  pixel.fillStyle='#000';pixel.fillStyle=value;
  const color=pixel.fillStyle;
  pixel.fillStyle='#fff';pixel.fillStyle=value;
  return pixel.fillStyle===color?value:null;
}

export function highlightForeground([r,g,b]){
  const linear=channel=>{
    const v=channel/255;
    return v<=.04045?v/12.92:((v+.055)/1.055)**2.4;
  };
  const luminance=.2126*linear(r)+.7152*linear(g)+.0722*linear(b);
  const black=(luminance+.05)/.05,white=1.05/(luminance+.05);
  return black>white?'black':'white';
}

export function styleHighlight(mark,value){
  const color=highlightColor(value);
  if(!color)return;
  const foreground=base=>{
    pixel.fillStyle=base;pixel.fillRect(0,0,1,1);
    pixel.fillStyle=color;pixel.fillRect(0,0,1,1);
    return highlightForeground(pixel.getImageData(0,0,1,1).data);
  };
  // Match --bs-body-bg in style.css and themes.css. CSS switches the ink
  // with the page's color scheme even for an already open document.
  mark.style.backgroundColor=color;
  mark.style.color='light-dark('+foreground('#fff')+', '+foreground('#1c3029')+')';
  mark.dataset.highlightColor=color;
}
