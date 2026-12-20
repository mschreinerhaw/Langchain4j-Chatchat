import {lstat,opendir,realpath} from 'node:fs/promises';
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
 if(entries.length>1)throw Error('Multiple HTML entries');
 return entries[0];
}

export async function deliveryCheck(execute){
 let path,entrySha256;
 try{
  path=await findEntry('output')??await findEntry('work');
  if(!path)return null;
  let project=await bundle({path});
  entrySha256=project.entrySha256;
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
  if(assets.size)project=await bundle({path,assets:[...assets]});
  if(project.entrySha256!==entrySha256)throw Error('Entry changed during preview');
  const result=await execute(project);
  return {entry:path,entrySha256,projectSha256:project.projectSha256,viewport:'desktop',
   status:result.status,width:result.width,height:result.height,overflow:result.overflow,
   results:[],errors:(result.errors??[]).slice(0,3).map(message=>String(message).slice(0,160))};
 }catch{
  return {status:'UNAVAILABLE',entry:path,entrySha256,errors:['Cannot establish an unambiguous offline preview'],results:[]};
 }
}
