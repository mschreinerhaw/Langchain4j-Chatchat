import {chmod,chown,lstat,mkdir,mkdtemp,readdir,rename,rm,writeFile} from 'node:fs/promises';
import {basename,dirname,join} from 'node:path';
import {createHash} from 'node:crypto';
import {isDeepStrictEqual} from 'node:util';
import {snapshotArtifact} from './node-validation.mjs';
import {isLocalAnalysisContinuationSource,isNativeCoding} from './task-contract.mjs';

const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const uuid=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
export const nativeRecoveryTaskId=/^[a-zA-Z0-9_-]{1,128}$/;
const fail=message=>Object.assign(Error(message),{status:409});
const maxBytes=256*1024*1024;
const maxEntries=20000;

// Core persists the transcript path in SQLite as an absolute path. The Worker
// creates a new host session directory even when it keeps the same Core task.
export async function relocateCodingHistory(data,priorHostSessionId,nativeTaskId){
 if(!uuid.test(priorHostSessionId??'')||!nativeRecoveryTaskId.test(nativeTaskId??''))
  throw fail('Invalid persisted Native history identity');
 const hostRoot=dirname(dirname(dirname(data)));
 const file=join('sessions',nativeTaskId,nativeTaskId+'.messages.json');
 const previous=join(hostRoot,priorHostSessionId,'cline','data',file);
 const current=join(data,file);
 const {DatabaseSync}=await import('node:sqlite');
 const database=new DatabaseSync(join(data,'db','sessions.db'));
 try{
  const updated=database.prepare('UPDATE sessions SET messages_path = ? WHERE session_id = ? AND messages_path = ?')
   .run(current,nativeTaskId,previous);
  if(updated.changes!==1)throw fail('Persisted Native history path is missing or outside its source task');
 }finally{database.close();}
}

export function replacesStoppedDialogChild(parent, child, next) {
 const prior=child?.contract;
 return Boolean(prior && next.openCodeDialogReplacesTask===parent.continuationChild
  && prior.taskId===parent.continuationChild && prior.engineType==='OPENCODE'
  && prior.continueCodingSession===parent.contract.sessionId && prior.toolPermissions?.length===0
  && prior.tenantId===next.tenantId && prior.userId===next.userId
  && prior.deliveryBinding.runId===next.deliveryBinding.runId
  && child.revoked && child.workerState==='STOPPED'
  && child.stopProof?.allocationFenced===true && child.stopProof.running===false
  && child.stopProof.containerId===child.containerId && child.containerId);
}

export function verifyCodingRecoveryBinding(previous,current){
 const prior=previous?.contract,next=current.contract;
 const continuation=next.continueCodingSession!==undefined;
 const completedParent=continuation&&previous?.workerState==='STOPPED'&&previous.stopProof?.running===false
  &&(previous.delivery?Boolean(previous.uploadReceipt):previous.revoked&& !previous.sealProgress);
 if(!prior||!(isNativeCoding(prior)||continuation&&isLocalAnalysisContinuationSource(prior))||!isNativeCoding(next)||!prior.s3||!next.s3
    ||(continuation?!completedParent:!previous.revoked||previous.delivery||previous.sealProgress)
    ||previous.frontendMutationStarted||previous.frontendJobs?.length
    ||previous.stopProof?.allocationFenced!==true
    ||previous.stopProof.running!==false||previous.stopProof.containerId!==previous.containerId
    ||!previous.containerId||!uuid.test(previous.workerId)||!uuid.test(current.workerId)
    ||previous.workerId===current.workerId||!uuid.test(previous.nativeSessionId)
    ||(prior.engineType??'CLINE')!==(next.engineType??'CLINE')
    ||next.engineType==='OPENCODE'&&(!previous.modelRouteSha256||previous.modelRouteSha256!==current.modelRouteSha256
       ||!continuation&&previous.workerTerminationReason!=='worker-lost')
    ||(continuation?next.continueCodingSession:next.resumeCodingSession)!==prior.sessionId
    ||!['tenantId','userId','workspaceRef','modelProfile','networkPolicy'].every(key=>prior[key]===next[key])
    ||prior.deliveryBinding.runId!==next.deliveryBinding.runId
    ||(continuation?prior.taskId===next.taskId||prior.continuationInputSha256!==next.continuationInputSha256
       ||!/^([a-f0-9]{64})$/.test(next.continuationInputSha256??'')
       ||!isDeepStrictEqual(prior.runtimeModel??null,next.runtimeModel??null)
       ||prior.nodeArtifactContract||prior.runtimeTools?.length||prior.dataPermissions?.length
       :prior.taskId!==next.taskId||prior.expiresAt!==next.expiresAt
       ||prior.deliveryBinding.inputSnapshotVersion!==next.deliveryBinding.inputSnapshotVersion
       ||prior.s3.inputManifestSha256!==next.s3.inputManifestSha256)
    ||!(continuation?['toolPermissions','dataPermissions','runtimeTools']:['toolPermissions','dataPermissions','runtimeTools','codingDeliveryTypes']).every(key=>
     JSON.stringify([...(prior[key]??[])].sort())===JSON.stringify([...(next[key]??[])].sort())))
  throw fail('Native recovery binding or stop proof differs');
}

// Callers fence the source Worker before copying. SQLite folds the WAL into
// one consistent checkpoint without modifying the original native profile.
export async function backupStoppedOpenCodeDatabase(profile,destination,limit){
 const dbPath='data/opencode/opencode.db';
 const staging=await mkdtemp(join(dirname(destination),'.opencode-sqlite-'));
 let created=false;
 try{
  let remaining=limit;
  for(const path of [dbPath,dbPath+'-wal']){
   let file;
   try{file=await snapshotArtifact(profile,path,remaining,true,true);}
   catch(error){
    if(path.endsWith('-wal')&&error.code==='ENOENT')continue;
    throw error;
   }
   remaining-=file.artifact.size;
   await writeFile(join(staging,basename(path)),file.bytes,{mode:0o600,flag:'wx'});
  }
  const {DatabaseSync,backup}=await import('node:sqlite');
  const database=new DatabaseSync(join(staging,'opencode.db'),{readOnly:true,allowExtension:false});
  try{
   database.exec('PRAGMA trusted_schema=OFF');
   const check=database.prepare('PRAGMA quick_check(1)').get();
   if(check?.quick_check!=='ok')throw fail('OpenCode checkpoint integrity check failed');
   await writeFile(destination,Buffer.alloc(0),{mode:0o600,flag:'wx'});
   created=true;
   await backup(database,destination);
  }finally{database.close();}
  await chmod(destination,0o600);
  return (await snapshotArtifact(dirname(destination),basename(destination),limit,false,true)).artifact;
 }catch(error){
  if(created)await rm(destination,{force:true});
  throw error;
 }finally{await rm(staging,{recursive:true,force:true});}
}

// Both workspace anchors belong to the Executor. The source Worker is fenced
// and the destination has never started. Only transfer regular files and verify
// the destination bytes before allowing Core to start.
export async function stageCodingRecovery(workerRoot,previous,current,uid){
 verifyCodingRecoveryBinding(previous,current);
 const source=join(workerRoot,previous.workerId),destination=join(workerRoot,current.workerId);
 for(const anchor of [workerRoot,source,destination,join(destination,'workspace'),join(destination,'state')])
  if(!(await lstat(anchor)).isDirectory())throw fail('Invalid recovery anchor');
 const oldState=join(source,'state',previous.nativeSessionId);
 for(const anchor of [join(source,'state'),oldState])
  if(!(await lstat(anchor)).isDirectory())throw fail('Invalid recovery history anchor');
 const state=JSON.parse((await snapshotArtifact(oldState,'session.json',1024*1024)).bytes.toString('utf8'));
 const continuation=current.contract.continueCodingSession!==undefined;
 const completed=state.status==='turn_completed'
  ||state.status==='cancelled'&&previous.workerTerminationReason==='broker-lost-after-completion';
 const paused=current.contract.resumeCodingBudget===true&&priorStageBound(previous.contract,current.contract)
  &&['native-core-unavailable','native-core-lost'].includes(previous.workerTerminationReason);
 const stoppedBudgetPause=paused&&['cancelling','cancelled'].includes(state.status);
 const stoppedWorkerLoss=previous.workerTerminationReason==='worker-lost'&&state.stopOrigin==='host-shutdown'
  &&['cancelling','cancelled'].includes(state.status);
 const continuable=completed||stoppedBudgetPause||stoppedWorkerLoss
  ||['running','awaiting_input','awaiting_permission','failed','recoverable'].includes(state.status);
 if(state.id!==previous.nativeSessionId||state.workspaceRef!==current.contract.workspaceRef
    ||!nativeRecoveryTaskId.test(state.nativeSessionId??'')
    ||(continuation?!['sealed','cancelled','turn_completed'].includes(state.status):!continuable))
  throw fail('Native history is missing or cannot be continued');
 if((completed||continuation)&&!uuid.test(state.taskId??''))throw fail('Completed recovery turn has no trusted turn ID');
 let completedTurn;
 if(completed||continuation){
  const {bytes:journal}=await snapshotArtifact(oldState,'events.jsonl',32*1024*1024);
  let completion;
  const lines=journal.toString('utf8').split('\n');
  for(let i=lines.length-2;i>=0&&!completion;i--){
   if(!lines[i])continue;
   const event=JSON.parse(lines[i]);
   if(event.eventType==='turn.completed'&&event.sessionId===state.id&&event.taskId===state.taskId&&event.epoch===state.epoch)completion=event;
  }
  if(!completion||completion.payload?.reason!=='completed')throw fail('Missing original Native completion receipt');
  completedTurn={taskId:state.taskId,sessionId:state.id,epoch:state.epoch,eventId:completion.eventId,
   sha256:digest(Buffer.from(JSON.stringify(completion)))};
 }
 const nativeTaskId=state.nativeSessionId;
 const openCode=current.contract.engineType==='OPENCODE';
 if(openCode&&!/^ses_[A-Za-z0-9_-]{1,128}$/.test(nativeTaskId))throw fail('Invalid OpenCode native Session identity');
 const staging=join(destination,'coding-recovery');
 await mkdir(staging,{mode:0o700});
 let bytes=0,entries=0,files=0;
 const hashes=createHash('sha256');
 async function copy(sourceRoot,path,targetRoot,mode){
  if(++entries>maxEntries)throw fail('Native recovery entry limit exceeded');
  const {bytes:content,artifact}=await snapshotArtifact(sourceRoot,path,maxBytes-bytes);
  bytes+=artifact.size;
  const target=join(targetRoot,path);
  await writeFile(target,content,{flag:'wx',mode,flush:true});
  const result=await snapshotArtifact(targetRoot,path,artifact.size,false);
  if(result.artifact.sha256!==artifact.sha256||result.artifact.size!==artifact.size)throw fail('Native recovery file integrity differs');
  await chown(target,uid,uid);
  files++;
  hashes.update(JSON.stringify([path,artifact.size,artifact.sha256]));
 }
 const workspace=join(staging,'workspace'),history=join(staging,'history');
 const sourceSkills=new Set((previous.nativeSkillIndex??[]).filter(skill=>skill.source!=='project').map(skill=>skill.path.replace(/\/SKILL\.md$/,'')));
 async function workspaceTree(path){
  if(++entries>maxEntries)throw fail('Native recovery entry limit exceeded');
  const target=join(workspace,path);
  await mkdir(target,{mode:0o700});await chown(target,uid,uid);
  for(const name of (await readdir(join(source,'workspace',path))).sort()){
   const next=path?`${path}/${name}`:name;
   if(next==='input'||sourceSkills.has(next))continue;
   const stat=await lstat(join(source,'workspace',next));
   if(stat.isDirectory())await workspaceTree(next);
   else if(stat.isFile()&&stat.nlink===1)await copy(join(source,'workspace'),next,workspace,stat.mode&0o100?0o700:0o600);
   else throw fail('Unsupported workspace entry in Native recovery');
  }
 }
 try{
  if(!(await lstat(join(source,'workspace'))).isDirectory())throw fail('Invalid recovery workspace');
  await workspaceTree('');
  if(openCode){
   const profile=join(oldState,'opencode');
   for(const path of ['', 'data', 'data/opencode']){
    if(!(await lstat(join(profile,path))).isDirectory())throw fail('Invalid OpenCode recovery profile');
    const target=join(history,path);await mkdir(target,{mode:0o700});await chown(target,uid,uid);
   }
   const path='data/opencode/opencode.db', target=join(history,path);
   if(++entries>maxEntries)throw fail('Native recovery entry limit exceeded');
   const snapshot=await backupStoppedOpenCodeDatabase(profile,target,maxBytes-bytes);
   await chown(target,uid,uid);
   bytes+=snapshot.size;
   files++;
   hashes.update(JSON.stringify([path,snapshot.size,snapshot.sha256]));
  }else{
  await mkdir(join(history,'db'),{recursive:true,mode:0o700});
  await mkdir(join(history,'sessions',nativeTaskId),{recursive:true,mode:0o700});
  const core=join(oldState,'cline/data');
  for(const path of [join(oldState,'cline'),core])
   if(!(await lstat(path)).isDirectory())throw fail('Invalid recovery history anchor');
  const sessionPath=`sessions/${nativeTaskId}/${nativeTaskId}`;
  for(const path of ['db/sessions.db',`${sessionPath}.json`,`${sessionPath}.messages.json`])await copy(core,path,history,0o600);
  // Native Core keeps its validated compacted projection alongside the full transcript.
  // Older sessions and sessions that never compacted have no projection sidecar.
  for(const path of ['db/sessions.db-wal',`${sessionPath}.compaction.json`]){
   let stat;
   try{stat=await lstat(join(core,path));}
   catch(error){if(error.code!=='ENOENT')throw error;continue;}
   if(!stat.isFile()||stat.nlink!==1)throw fail('Unsupported optional Native history entry');
   await copy(core,path,history,0o600);
  }
  }
  const newWorkspace=join(destination,'workspace');
  for(const name of await readdir(newWorkspace))if(name!=='input')await rm(join(newWorkspace,name),{recursive:true,force:true});
  for(const name of await readdir(workspace))await rename(join(workspace,name),join(newWorkspace,name));
  await rename(history,join(destination,'state','coding-recovery'));
 return {mode:continuation?'USER_CONTINUATION':completed?'COMPLETED_TURN':'NATIVE_HISTORY',nativeTaskId,priorHostSessionId:previous.nativeSessionId,...(completed&&!continuation?{completedTurn}:{}),
   files,bytes,sha256:hashes.digest('hex'),sessionDigest:digest(Buffer.from(JSON.stringify(state)))};
 }finally{await rm(staging,{recursive:true,force:true});}
}
function priorStageBound(prior,next){
 return Number.isSafeInteger(prior.codingModelStageCalls)&&(!next.codingModelStageCalls||next.codingModelStageCalls>prior.codingModelStageCalls);
}
