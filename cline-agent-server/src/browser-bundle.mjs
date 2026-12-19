import {createHash} from 'node:crypto';
import {open,realpath} from 'node:fs/promises';
import {resolve,posix} from 'node:path';
import {constants} from 'node:fs';

export const rasterMime = new Map([
 ['png','image/png'],['jpg','image/jpeg'],['jpeg','image/jpeg'],['gif','image/gif'],
 ['webp','image/webp'],['avif','image/avif']
]);

export async function bundle({path,assets=[],steps=[],viewport='desktop'}){
 if(!Array.isArray(assets)||assets.length>16||!Array.isArray(steps)||steps.length>40||typeof path!=='string'||!path.endsWith('.html'))
  throw Error('Expected HTML and bounded interaction steps');
 // Accept both native absolute paths and HTML-relative names without normalizing traversal.
 const relative=name=>{
  if(typeof name!=='string'||name.includes('\\')||name.split('/').includes('..'))throw Error('Invalid project asset');
  return name.replace(/^\/workspace\//,'').replace(/^\.\//,'');
 };
 path=relative(path);
 if(!/^(work|output)\//.test(path))throw Error('Use work/index.html or output/index.html as the preview entry');
 assets=assets.map(name=>{
  const value=relative(name);
  if(value.startsWith('/'))throw Error('Expected a workspace or page-relative asset');
  return /^(work|output)\//.test(value)?value:posix.dirname(path)+'/'+value;
 });
 const files=Object.create(null);
 let remaining=2*1024*1024;
 for(const name of new Set([path,...assets.slice().sort()])){
  const binary=rasterMime.has(name.split('.').pop().toLowerCase());
  if(name.length>400||!/^(work|output)\//.test(name)||(!binary&&!/\.(html|js|mjs|css|json|svg)$/i.test(name))
     ||!name.split('/').every(p=>/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]*$/u.test(p)))throw Error('Invalid preview path');
  const file=resolve('/workspace',name);
  const handle=await open(file,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try{
   const stat=await handle.stat();
   if(!stat.isFile()||stat.nlink!==1||await realpath('/proc/self/fd/'+handle.fd)!==file||stat.size>remaining)
    throw Error('Expected local regular files up to 2 MiB');
   const data=Buffer.alloc(stat.size);
   if((await handle.read(data)).bytesRead!==data.length)throw Error('Preview source changed');
   files[name]=data.toString(binary?'base64':'utf8');
   remaining-=stat.size;
  }finally{await handle.close();}
 }
 const input=JSON.stringify({path,files,steps,viewport});
 if(input.length>3000000)throw Error('Encoded preview too large');
 return {path,steps,viewport,input,
  entrySha256:createHash('sha256').update(files[path]).digest('hex'),
  projectSha256:createHash('sha256').update(JSON.stringify(files)).digest('hex')};
}
