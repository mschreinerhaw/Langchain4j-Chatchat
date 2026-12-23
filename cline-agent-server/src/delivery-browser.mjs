import {lstat,opendir,realpath} from 'node:fs/promises';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {posix} from 'node:path';
import {bundle} from './browser-bundle.mjs';

// Inspect only the newest HTML revision. Never send a whole workspace to Chromium.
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
   if(item.isFile()&&name.endsWith('.html')){
    const stat=await lstat('/workspace/'+name);
    if(stat.isFile() && stat.nlink===1 && stat.size)entries.push({name,time:stat.mtimeMs});
   }
  }
 }
 return entries.sort((a,b)=>b.time-a.time||(a.name<b.name?-1:a.name>b.name?1:0)).map(entry=>entry.name);
}

// A proof lives for this native turn only. Never accept a workspace-supplied receipt.
export function desktopProof(output){
 try{
  const result=JSON.parse(output);
  const desktop=(result.reports??[result]).find(r=>r.viewport==='desktop');
  if(result.status!=='PASSED'||desktop?.status!=='PASSED'||desktop.reused||
     desktop.width!==1200||desktop.height!==800||desktop.overflow!==0||
     !Array.isArray(desktop.errors)||desktop.errors.length||
     ![result.projectSha256,result.entrySha256].every(v=>typeof v==='string'&&/^[a-f0-9]{64}$/.test(v)))return;
  return result.projectSha256+':'+result.entrySha256;
 }catch{return;}
}

export function htmlReportOnly(config){
 const rules=config.deliveryRules;
 return config.chartOutputMode==='HTML_JS'&&!config.composableReport&&!config.nativeAnalysisText&&
   rules?.length===1&&rules[0].type==='REPORT'&&rules[0].directory==='output'&&
   rules[0].minCount===1&&rules[0].formats?.includes('html');
}

export async function deliveryCheck(execute,allowCompanion=false,verifiedDesktop){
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
  if(assets.size)project=await bundle({path,assets:[...assets]});
  if(project.entrySha256!==entrySha256)throw Error('Entry changed during preview');
  // Rebuild the whole bundle even on a hit. An edited entry, renamed file, missing
  // dependency, new companion or changed asset must still go through Chromium.
  if(!derived && verifiedDesktop===project.projectSha256+':'+entrySha256)
   return {entry:path,entrySha256,projectSha256:project.projectSha256,viewport:'desktop',
    elapsedMs:0,status:'PASSED',width:1200,height:800,overflow:0,results:[],errors:[],reused:true};
  const started=Date.now();
  const result=await execute(project);
  return {entry:path,entrySha256,...(derived?{markdownSha256:derived.source}:{}),projectSha256:project.projectSha256,viewport:'desktop',
   elapsedMs:Date.now()-started,status:result.status,width:result.width,height:result.height,overflow:result.overflow,
   results:[],errors:(result.errors??[]).slice(0,3).map(message=>String(message).slice(0,160))};
 }catch{
  return {status:'UNAVAILABLE',entry:path,entrySha256,errors:['Cannot prepare offline preview for selected report'],results:[]};
 }
}
