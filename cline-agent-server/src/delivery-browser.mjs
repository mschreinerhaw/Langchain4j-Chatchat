import {lstat,opendir,realpath} from 'node:fs/promises';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {posix} from 'node:path';
import {bundle} from './browser-bundle.mjs';

// Only inspect unambiguous report entries. Never send a whole workspace to Chromium.
async function findEntry(root){
 const entries=[];
 const queue=[root];
 let remaining=512;
 while(queue.length){
  const dir=queue.shift();
  const absolute='/workspace/'+dir;
  if(!(await lstat(absolute)).isDirectory()||await realpath(absolute)!==absolute)continue;
  for await(const item of await opendir(absolute)){
   if(--remaining<0)throw Error('Report directory exceeds preview limit');
   if(item.name.startsWith('.'))continue;
   const name=dir+'/'+item.name;
   if(item.isDirectory()&&name.split('/').length<6)queue.push(name);
   if(item.isFile()&&name.endsWith('.html'))entries.push(name);
  }
 }
 if(entries.length>8)throw Error('Too many HTML entries');
 return entries.sort((a,b)=>a.split('/').length-b.split('/').length||a.localeCompare(b));
}

export async function deliveryCheck(execute,allowCompanion=false){
 let path,entrySha256;
 try{
  let entries=await findEntry('output');
  if(!entries.length)entries=await findEntry('work');
  let derived;
  if(!entries.length&&allowCompanion){
   const script=fileURLToPath(new URL('./markdown-companion.py',import.meta.url));
   derived=JSON.parse(execFileSync('/usr/local/bin/python3',['-I','-B',script],{cwd:'/workspace',timeout:6000,maxBuffer:4096,encoding:'utf8'}));
   if(derived)entries=await findEntry('output');
  }
  path=entries[0];
  if(!path)return null;
  let project=await bundle({path});
  entrySha256=project.entrySha256;
  if(derived&&derived.sha256!==entrySha256)throw Error('Companion changed');
  const html=JSON.parse(project.input).files[path];
  const assets=new Set();
  for(const match of html.matchAll(/<(?:script|link|img|source)\b[^>]*?\s(?:src|href)\s*=\s*["']([^"']+)["']/ig)){
   const url=new URL(match[1],'https://report.invalid/'+path);
   if(url.origin!=='https://report.invalid')continue;
   const asset=decodeURIComponent(url.pathname.slice(1));
   if(!asset.startsWith(path.split('/')[0]+'/')||asset===path)continue;
   assets.add(asset);
   if(assets.size>16)throw Error('Too many report assets');
  }
  // Self-contained copies can be archived under several paths. Relative assets
  // can differ between directories even if the HTML itself matches.
  for(const copy of entries.slice(1)){
   if(assets.size||(await bundle({path:copy})).entrySha256!==entrySha256)
    throw Error('Multiple distinct HTML entries');
  }
  if(assets.size)project=await bundle({path,assets:[...assets]});
  if(project.entrySha256!==entrySha256)throw Error('Entry changed during preview');
  const result=await execute(project);
  return {entry:path,entrySha256,...(derived?{markdownSha256:derived.source}:{}),projectSha256:project.projectSha256,viewport:'desktop',
   status:result.status,width:result.width,height:result.height,overflow:result.overflow,
   results:[],errors:(result.errors??[]).slice(0,3).map(message=>String(message).slice(0,160))};
 }catch{
  return {status:'UNAVAILABLE',entry:path,entrySha256,errors:['Cannot establish an unambiguous offline preview'],results:[]};
 }
}
