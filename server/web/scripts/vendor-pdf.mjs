import {readFile,writeFile,mkdir,readdir} from 'node:fs/promises';
const root=new URL('../',import.meta.url),check=process.argv.includes('--check');
const manifest=JSON.parse(await readFile(new URL('package.json',root)));
const upstream=new URL('node_modules/pdfjs-dist/',root),pkg=JSON.parse(await readFile(new URL('package.json',upstream)));
if(pkg.version!=='6.5.438'||manifest.devDependencies['pdfjs-dist']!==pkg.version||pkg.license!=='Apache-2.0')throw new Error('Review the pinned PDF.js distribution before updating it');
const target=new URL('src/assets/pdfjs/',root),files=new Map();
async function copy(source,destination=source){
  let content=await readFile(new URL(source,upstream));
  // Preserve complete license wording, normalizing line endings and trailing whitespace.
  if(destination.split('/').at(-1).startsWith('LICENSE'))content=Buffer.from(content.toString('utf8').replace(/\r\n/g,'\n').replace(/[ \t]+$/gm,''));
  files.set(destination,content);
}
// Keep the official browser engine and worker, without the executable PDF viewer or scripting sandbox.
await copy('build/pdf.min.mjs','pdf.js');
await copy('build/pdf.worker.min.mjs','pdf.worker.js');
await copy('LICENSE');
for(const directory of ['cmaps','standard_fonts','iccs']){
  for(const name of (await readdir(new URL(directory+'/',upstream))).sort())await copy(directory+'/'+name);
}
// JavaScript image decoders work with the existing WebUI CSP without enabling WebAssembly evaluation.
for(const name of ['jbig2_nowasm_fallback.js','openjpeg_nowasm_fallback.js','LICENSE_JBIG2','LICENSE_OPENJPEG','LICENSE_PDFJS_JBIG2','LICENSE_PDFJS_OPENJPEG'])await copy('wasm/'+name);
const licenses=[...files].filter(([name])=>name.includes('/')&&name.split('/').at(-1).startsWith('LICENSE'));
files.set('THIRD-PARTY-LICENSES.txt',Buffer.from(licenses.map(([name,value])=>name+'\n\n'+value.toString('utf8')).join('\n\n')));
files.set('dependencies.json',Buffer.from(JSON.stringify([{name:pkg.name,version:pkg.version,license:pkg.license}],null,2)+'\n'));
for(const [name,content]of files){
  const path=new URL(name,target);
  if(check){if(!Buffer.from(await readFile(path)).equals(content))throw new Error('Regenerate PDF.js assets: '+name);}
  else{await mkdir(new URL('.',path),{recursive:true});await writeFile(path,content);}
}
console.log(`${check?'Verified':'Bundled'} PDF.js ${pkg.version} (${files.size} files)`);
