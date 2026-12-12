import {createHash} from 'node:crypto';
import {open,chmod,chown,lstat,mkdir,mkdtemp,readdir,rename,rm} from 'node:fs/promises';
import {dirname,join} from 'node:path';
import {verifyCodingRecoveryBinding} from './native-coding-recovery.mjs';
import {objectCapability,storageGrant} from './s3-task-transport.mjs';

const sha=value=>createHash('sha256').update(value).digest('hex');
const isHash=value=>typeof value==='string'&&/^[a-f0-9]{64}$/.test(value);
const CHUNK=1024*1024;
const workerId=value=>typeof value==='string'&&/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
const fail=()=>Object.assign(Error('Silo checkpoint integrity or recovery binding differs'),{status:409});

function workspacePath(path){
 if(typeof path!=='string'||!path||path.length>1024||/[\\\x00-\x1f]/.test(path)
    ||path.split('/').some(p=>!p||p==='.'||p==='..')||path==='input'||path.startsWith('input/'))throw fail();
 return path;
}

export function validateSiloRecovery(recipe,contract,config){
 if(!recipe||typeof recipe.manifest!=='string'||!Array.isArray(recipe.urls))throw fail();
 const bytes=Buffer.from(recipe.manifest,'base64');
 if(sha(bytes)!==contract.siloRecoverySha256)throw fail();
 const manifest=JSON.parse(bytes.toString('utf8'));
 const {origin,inputPrefix}=storageGrant(contract,config);
 const bucket=inputPrefix.split('/')[1];
 if(manifest.schemaVersion!==1||manifest.sessionId!==contract.continueCodingSession
    ||!isHash(manifest.generation)||!/^ses_[A-Za-z0-9_-]{1,128}$/.test(manifest.nativeSessionId??'')
    ||!Array.isArray(manifest.files)||!Array.isArray(manifest.directories)
    ||manifest.files.length+manifest.directories.length>20000)throw fail();
 const portable=manifest.portable;
 if(portable!==undefined&&(!portable||portable.tenantId!==contract.tenantId
    ||portable.userId!==contract.userId||portable.runId!==contract.deliveryBinding?.runId
    ||!isHash(portable.inputSha256)||portable.inputSha256!==contract.continuationInputSha256
    ||!isHash(portable.modelRouteSha256)||!workerId(portable.hostSessionId)
    ||!workerId(manifest.workerId)||!isHash(manifest.containerId)
    ||typeof manifest.taskId!=='string'||!manifest.taskId||manifest.taskId===contract.taskId))throw fail();
 const prefix='/'+bucket+'/native-checkpoints/';
 const seen=new Set();
 let next=0,total=0,scope;
 function object(item,index){
  if(!item?.entry||!Array.isArray(item.chunks))throw fail();
  const {entry,chunks}=item;
  if(!isHash(entry.sha256)||!Number.isSafeInteger(entry.size)||entry.size<0
     ||typeof entry.executable!=='boolean'||(index<0&&entry.size===0)
     ||(total+=entry.size)>256*CHUNK||chunks.length!==Math.ceil(entry.size/CHUNK))throw fail();
  const path=index<0?'data/opencode/opencode.db':workspacePath(entry.path);
  if(index>=0){if(seen.has(path))throw fail();seen.add(path);}
  const parts=chunks.map((part,i)=>{
   const [root,owner,generation,name,offset,...extra]=(part.key??'').split('/');
   if(root!=='native-checkpoints'||!isHash(owner)||scope&&scope!==owner
      ||generation!==manifest.generation||name!==(index<0?'sqlite':'file-'+index)
      ||offset!==String(i*CHUNK)||extra.length||part.size!==Math.min(CHUNK,entry.size-i*CHUNK)
      ||!isHash(part.sha256)||typeof part.version!=='string'||!part.version||part.version==='null')throw fail();
   scope=owner;
   const link=objectCapability(recipe.urls[next++],{origin,inputPrefix:prefix},'input');
   if(link.pathname!==prefix+part.key.slice('native-checkpoints/'.length)
      ||link.searchParams.getAll('versionId').length!==1||link.searchParams.get('versionId')!==part.version)throw fail();
   return {...part,url:link};
  });
  return {...entry,path,parts};
 }
 const directories=manifest.directories.map(path=>{
  workspacePath(path);if(seen.has(path))throw fail();seen.add(path);return path;
 });
 const db=object(manifest.database,-1);
 const files=manifest.files.map(object);
 if(next!==recipe.urls.length)throw fail();
 return {manifest,portable,db,files,directories,total};
}

export async function stageSiloRecovery(workerRoot,previous,current,uid,config,{signal,fetcher=fetch}={}){
 const {manifest,portable,db,files,directories,total}=validateSiloRecovery(current.siloRecovery,current.contract,config);
 if(previous){
  verifyCodingRecoveryBinding(previous,current);
  if(manifest.taskId!==previous.contract.taskId||manifest.workerId!==previous.workerId
     ||manifest.containerId!==previous.containerId
     ||previous.openCodeCheckpoint?.nativeSessionId!==manifest.nativeSessionId)throw fail();
 }else if(!portable||portable.modelRouteSha256!==current.modelRouteSha256||manifest.workerId===current.workerId)throw fail();
 const destination=join(workerRoot,current.workerId),workspace=join(destination,'workspace'),state=join(destination,'state');
 for(const anchor of [workerRoot,destination,workspace,state])if(!(await lstat(anchor)).isDirectory())throw fail();
 const staging=await mkdtemp(join(destination,'.silo-recovery-'));
 const recoveredWorkspace=join(staging,'workspace'),history=join(staging,'history');
 async function directory(path){
  await mkdir(path,{recursive:true,mode:0o700});
  await chown(path,uid,uid);
 }
 async function restore(root,file){
  const target=join(root,file.path);
  const parent=dirname(target);
  // Build every ancestor from a private, empty staging tree.
  const levels=parent.slice(root.length+1).split('/').filter(Boolean);
  let cursor=root;
  for(const level of levels){cursor=join(cursor,level);await directory(cursor);}
  const fd=await open(target,'wx',file.executable?0o700:0o600);
  try{
   const digest=createHash('sha256');
   for(const part of file.parts){
    signal?.throwIfAborted();
    const response=await fetcher(part.url,{signal,redirect:'error'});
    if(response.status!==200||response.headers.get('x-amz-version-id')!==part.version){await response.body?.cancel();throw fail();}
    const chunks=[];
    let size=0;
    for await(const chunk of response.body??[]){
     size+=chunk.length;if(size>part.size)throw fail();chunks.push(chunk);
    }
    const bytes=Buffer.concat(chunks,size);
    if(size!==part.size||sha(bytes)!==part.sha256)throw fail();
    digest.update(bytes);await fd.writeFile(bytes);
   }
   if(digest.digest('hex')!==file.sha256)throw fail();
   await fd.sync();
  }finally{await fd.close();}
  await chmod(target,file.executable?0o700:0o600);await chown(target,uid,uid);
 }
 try{
  await directory(recoveredWorkspace);await directory(history);
  await restore(history,db);
  const {DatabaseSync}=await import('node:sqlite');
  const sqlite=new DatabaseSync(join(history,db.path),{readOnly:true,allowExtension:false});
  try{
   sqlite.exec('PRAGMA trusted_schema=OFF');
   if(sqlite.prepare('PRAGMA quick_check(1)').get()?.quick_check!=='ok'
      ||!sqlite.prepare('SELECT 1 FROM session_v2 WHERE id = ?').get(manifest.nativeSessionId))throw fail();
  }finally{sqlite.close();}
  for(const path of directories)await directory(join(recoveredWorkspace,path));
  for(const file of files)await restore(recoveredWorkspace,file);
  signal?.throwIfAborted();
  for(const name of await readdir(workspace))if(name!=='input')await rm(join(workspace,name),{recursive:true,force:true});
  for(const name of await readdir(recoveredWorkspace))await rename(join(recoveredWorkspace,name),join(workspace,name));
  await rename(history,join(state,'coding-recovery'));
  return {mode:'USER_CONTINUATION',source:'PRIVATE_SILO',generation:manifest.generation,
   nativeTaskId:manifest.nativeSessionId,priorHostSessionId:previous?.nativeSessionId??portable.hostSessionId,
   files:files.length+1,bytes:total,sha256:current.contract.siloRecoverySha256};
 }finally{await rm(staging,{recursive:true,force:true});}
}
