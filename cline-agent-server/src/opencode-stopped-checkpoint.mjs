import {constants} from 'node:fs';
import {lstat,mkdir,mkdtemp,open,readdir,rename,rm,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {backupStoppedOpenCodeDatabase} from './native-coding-recovery.mjs';
import {snapshotArtifact} from './node-validation.mjs';

const limit=256*1024*1024;
export const checkpointChunkBytes=1024*1024;
const hostSession=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const checkpointName='opencode.sqlite';
const bundleName='opencode-checkpoint';
const maxEntries=20000;

export function verifyStoppedCheckpoint(record){
 const proof=record.checkpointStopProof??record.stopProof;
 if(record.contract.engineType!=='OPENCODE'||!record.contract.s3||!hostSession.test(record.workerId)
    ||!hostSession.test(record.nativeSessionId)||record.workerState!=='STOPPED'
    ||!proof||proof.running!==false||!record.containerId||proof.containerId!==record.containerId
    ||proof.allocationFenced!==true)
  throw Object.assign(Error('A stopped, task-bound OpenCode allocation is required'),{status:409});
}

export async function captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record){
 verifyStoppedCheckpoint(record);
 const source=join(workerRoot,record.workerId), stateRoot=join(source,'state');
 const parent=join(stateRoot,record.nativeSessionId);
 for(const anchor of [workerRoot,source,stateRoot,parent,privateRoot])
  if(!(await lstat(anchor)).isDirectory())throw Object.assign(Error('Invalid OpenCode checkpoint anchor'),{status:409});
 const profile=join(parent,'opencode');
 if(!(await lstat(profile)).isDirectory())throw Object.assign(Error('Invalid OpenCode checkpoint profile'),{status:409});
 const state=JSON.parse((await snapshotArtifact(parent,'session.json',1024*1024,true,true)).bytes.toString('utf8'));
 if(state.id!==record.nativeSessionId||!/^ses_[A-Za-z0-9_-]{1,128}$/.test(state.nativeSessionId??''))
  throw Object.assign(Error('OpenCode checkpoint Session binding differs'),{status:409});
 const workspace=join(source,'workspace');
 if(!(await lstat(workspace)).isDirectory())throw Object.assign(Error('Invalid OpenCode checkpoint workspace'),{status:409});
 const temp=await mkdtemp(join(privateRoot,'.checkpoint-'));
 try{
  const target=join(temp,checkpointName);
  const db=await backupStoppedOpenCodeDatabase(profile,target,limit);
  const {DatabaseSync}=await import('node:sqlite');
  const sqlite=new DatabaseSync(target,{readOnly:true,allowExtension:false});
  try{
   sqlite.exec('PRAGMA trusted_schema=OFF');
   if(!sqlite.prepare('SELECT 1 FROM session_v2 WHERE id = ?').get(state.nativeSessionId))
    throw Object.assign(Error('Recovered database lacks the bound native Session'),{status:409});
  }finally{sqlite.close();}
  const files=[];
  const directories=[];
  const suppliedSkills=new Set((record.nativeSkillIndex??[]).filter(skill=>skill.source!=='project')
   .map(skill=>skill.path.replace(/\/SKILL\.md$/,'')));
  let remaining=limit-db.size,entries=0;
  async function copyWorkspace(path){
   if(++entries>maxEntries)throw Object.assign(Error('OpenCode checkpoint entry budget exceeded'),{status:409});
   const stat=await lstat(join(workspace,path));
   if(stat.isDirectory()){
    if(path)directories.push(path);
    for(const name of (await readdir(join(workspace,path))).sort()){
     const child=path?`${path}/${name}`:name;
     if(child!=='input'&&!suppliedSkills.has(child))await copyWorkspace(child);
    }
    return;
   }
   if(!stat.isFile()||stat.nlink!==1)throw Object.assign(Error('Unsupported OpenCode workspace entry'),{status:409});
   const {artifact,bytes}=await snapshotArtifact(workspace,path,remaining,true,true);
   remaining-=artifact.size;
   const index=files.length;
   await writeFile(join(temp,'file-'+index),bytes,{mode:0o600,flag:'wx',flush:true});
   files.push({path,size:artifact.size,sha256:artifact.sha256,executable:Boolean(stat.mode&0o100)});
  }
  await copyWorkspace('');
  const metadata={nativeSessionId:state.nativeSessionId,sessionId:record.contract.sessionId,workerId:record.workerId,
   containerId:record.containerId,size:db.size,sha256:db.sha256,files,directories};
  await writeFile(join(temp,'manifest.json'),JSON.stringify(metadata),{mode:0o600,flag:'wx',flush:true});
  const bundle=join(privateRoot,bundleName);
  try{await rename(temp,bundle);}
  catch(error){
   if(error.code!=='EEXIST'&&error.code!=='ENOTEMPTY')throw error;
   const retained=JSON.parse((await snapshotArtifact(bundle,'manifest.json',16*1024*1024,true,true)).bytes.toString('utf8'));
   if(retained.sessionId!==metadata.sessionId||retained.nativeSessionId!==metadata.nativeSessionId||
      retained.workerId!==metadata.workerId||retained.containerId!==metadata.containerId)
    throw Object.assign(Error('Retained checkpoint belongs to another stop'),{status:409});
   return retained;
  }
  return metadata;
 }finally{await rm(temp,{recursive:true,force:true});}
}

export async function readStoppedOpenCodeCheckpointChunk(privateRoot,metadata,index,offset){
 if(!Number.isSafeInteger(index)||index< -1||index>=metadata.files.length)
  throw Object.assign(Error('Invalid checkpoint file index'),{status:400});
 const entry=index===-1?metadata:metadata.files[index];
 if(!Number.isSafeInteger(offset)||offset<0||offset%checkpointChunkBytes||offset>=entry.size)
  throw Object.assign(Error('Invalid checkpoint chunk offset'),{status:400});
 const location=join(privateRoot,bundleName,index===-1?checkpointName:'file-'+index);
 if(!(await lstat(location)).isFile())throw Object.assign(Error('Checkpoint is unavailable'),{status:404});
 const file=await open(location,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
 try{
  const stats=await file.stat();
  if(!stats.isFile()||stats.nlink!==1||stats.size!==entry.size)
   throw Object.assign(Error('Checkpoint file size or binding differs'),{status:409});
  const data=Buffer.alloc(Math.min(checkpointChunkBytes,entry.size-offset));
  let read=0;
  while(read<data.length){
   const {bytesRead}=await file.read(data,read,data.length-read,offset+read);
   if(!bytesRead)throw Object.assign(Error('Checkpoint chunk is incomplete'),{status:409});
   read+=bytesRead;
  }
  return {index,offset,data:data.toString('base64')};
 }finally{await file.close();}
}
