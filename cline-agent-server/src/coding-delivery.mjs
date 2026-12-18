import {constants} from 'node:fs';
import {lstat,open,readdir} from 'node:fs/promises';
import {extname,join,posix} from 'node:path';
import {deliveryPath,signedArtifactType} from './delivery-manifest.mjs';
import {snapshotArtifact} from './node-validation.mjs';

const sourceExtensions=new Set('py pyi js mjs cjs jsx ts tsx java kt kts sh ps1 go rs c cc cpp h hpp cs rb php sql scala swift vue svelte css scss html r qmd ipynb toml gradle'.split(' '));
const sourceNames=new Set(['Makefile','Dockerfile','CMakeLists.txt','package.json','pyproject.toml','pom.xml','go.mod','requirements.txt']);
const ignored=new Set(['input','logs','evidence','downloads','node_modules','__pycache__','venv','target','dist','build','coverage','vendor','secrets','credentials','gradle','terraform.tfstate']);
const reports=new Set(['html','htm','pdf','md','docx','qmd']);
const results=new Set(['json','jsonl','ndjson','csv','tsv','parquet','txt','xlsx']);
const charts=new Set(['png','jpg','jpeg','webp','svg']);
const auxiliaries=new Set(['css','js','woff','woff2','png','jpg','jpeg','svg','webp']);
const fileLimit=64*1024*1024,totalLimit=512*1024*1024,entryLimit=20000;

function artifactType(path,types,outputByExtension,outputRule){
 const parts=path.split('/'),name=parts.at(-1),ext=extname(name).slice(1).toLowerCase();
 if(parts.some(part=>part.startsWith('.')||ignored.has(part.toLowerCase())
    ||/(?:^|[._-])(?:secrets?|credentials?|private[._-]?key|api[._-]?key|passwords?|tokens?)(?:[._-]|$)/i.test(part)))return undefined;
 if(name==='delivery_manifest.json')return undefined;
 if(outputRule&&parts[0]!=='output')return undefined;
 if(parts[0]==='output'){
  if(outputRule)return signedArtifactType(path,outputRule);
  if(outputByExtension){
   const type={md:'REPORT',html:'REPORT',json:'RESULT',txt:'RESULT',png:'CHART'}[ext];
   if(typeof type==='string')return type;
  }
  const directory=parts[1];
  if(directory==='result'&&results.has(ext))return 'RESULT';
  if(directory==='report'&&reports.has(ext))return 'REPORT';
  if(directory==='chart'&&charts.has(ext))return 'CHART';
  if(directory==='auxiliary'&&auxiliaries.has(ext))return 'AUXILIARY';
 }
 if((parts.some(part=>['test','tests'].includes(part))||/(?:^test_|[._-](?:test|spec)\.)/.test(name))&&sourceExtensions.has(ext))return 'TEST';
 if(types.has('REPORT')&&reports.has(ext)&&!/^readme\./i.test(name))return 'REPORT';
 if(types.has('CHART')&&charts.has(ext)&&parts[0]==='output')return 'CHART';
 if(sourceExtensions.has(ext)||sourceNames.has(name))return 'SOURCE';
}

// One bounded inventory before launch, and the same projection after native
// completion. Core never supplies the binding, type, size or digest.
export async function codingDeliveryInventory(workspace,requestedTypes,{skipInvalid=false,previewPath,maxFileBytes=fileLimit,outputByExtension=false,outputRule}={}){
 const types=new Set(requestedTypes),inventory=[];let entries=0,bytes=0;
 async function walk(path,depth,held=null){
  if(depth>32)throw Error('Coding delivery directory depth exceeded');
  const current=held?'/proc/self/fd/'+held.fd:join(workspace,path);
  let names;
  try{names=await readdir(current);}
  catch(err){if(previewPath&&['ENOENT','ENOTDIR','ELOOP'].includes(err.code))return;throw err;}
  for(const name of names.sort()){
   if(++entries>entryLimit)throw Error('Coding delivery inventory limit exceeded');
   if(name.startsWith('.')||ignored.has(name.toLowerCase()))continue;
   if(outputRule&&!path&&name!=='output')continue;
   const local=posix.join(path,name);
   try{deliveryPath(local);}catch{continue;}
   if(previewPath&&!previewPath(local,true))continue;
   let info;
   const entry=join(current,name);
   try{info=await lstat(entry);}
   catch(err){if(previewPath&&['ENOENT','ENOTDIR','ELOOP'].includes(err.code))continue;throw err;}
   if(info.isDirectory()){
    if(!previewPath)await walk(local,depth+1);
    else{
     let child;
     try{child=await open(entry,constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW);}
     catch(err){if(['ENOENT','ENOTDIR','ELOOP'].includes(err.code))continue;throw err;}
     try{await walk(local,depth+1,child);}finally{await child.close();}
    }
    continue;
   }
   if(previewPath&&!previewPath(local,false))continue;
   const type=artifactType(local,types,outputByExtension,outputRule);
   // Tests are part of a source delivery, but do not fulfill a request for implementation source on their own.
   if(!types.has(type)&&!(type==='TEST'&&types.has('SOURCE')))continue;
   if(info.isSymbolicLink()||info.isFile()&&info.nlink!==1){
    if(skipInvalid)continue;
    throw Error('Linked Coding artifact denied: '+local);
   }
   if(!info.isFile())continue;
   if(inventory.length>=1000||info.size>maxFileBytes||bytes+info.size>totalLimit){
    if(skipInvalid)continue;
    throw Error('Coding delivery size limit exceeded');
   }
   let artifact;
   try{({artifact}=await snapshotArtifact(workspace,local,maxFileBytes,false,Boolean(previewPath)));}
   catch(err){if(previewPath&&['ENOENT','ENOTDIR','ELOOP','INVALID_ARTIFACT_FILE'].includes(err.code))continue;throw err;}
   bytes+=artifact.size;
   if(bytes>totalLimit)throw Error('Coding delivery size limit exceeded');
   inventory.push({...artifact,type});
  }
 }
 if(!previewPath)await walk('',0);
 else{
  const root=await open(workspace,constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW);
  try{await walk('',0,root);}finally{await root.close();}
 }
 return inventory.sort((a,b)=>a.path<b.path?-1:a.path>b.path?1:0);
}

export async function discoverCodingDelivery(workspace,types,baseline,inputDigests=[],outputRule){
 const before=new Map(baseline.map(file=>[file.path,file.sha256]));
 const inputs=new Set(inputDigests);
 const allowed=outputRule?[outputRule.type,...Object.keys(outputRule.htmlCompanions)]:types;
 const eligible=(await codingDeliveryInventory(workspace,allowed,{outputRule}))
  .filter(file=>file.size>0&&!inputs.has(file.sha256));
 const changed=eligible.filter(file=>before.get(file.path)!==file.sha256);
 // One changed file triggers a complete, signed web snapshot, including unmodified dependencies.
 // Non-web tasks and unchanged turns retain delta-only handling.
 const files=outputRule && changed.length && eligible.some(file=>/^output\/.+\.html$/i.test(file.path))
  ? eligible : changed;
 const missing=outputRule?(files.length?[]:types):types.filter(type=>!files.some(file=>file.type===type));
 if(missing.length)throw Object.assign(Error('No new or changed deliverable for: '+missing.join(', ')+'. Add the requested project file or place generated results under the matching output directory.'),{code:'CODING_ARTIFACT_REQUIRED'});
 return files.map(({path,type})=>({path,type}));
}
