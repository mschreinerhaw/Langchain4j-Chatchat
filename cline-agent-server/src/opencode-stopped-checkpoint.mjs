import {constants} from 'node:fs';
import {lstat,mkdtemp,open,rename,rm} from 'node:fs/promises';
import {join} from 'node:path';
import {backupStoppedOpenCodeDatabase} from './native-coding-recovery.mjs';
import {snapshotArtifact} from './node-validation.mjs';

const limit=256*1024*1024;
export const checkpointChunkBytes=1024*1024;
const hostSession=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const checkpointName='opencode.sqlite';

export async function captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record){
 const proof=record.stopProof;
 if(record.contract.engineType!=='OPENCODE'||!record.contract.s3||!hostSession.test(record.workerId)
    ||!hostSession.test(record.nativeSessionId)||record.workerState!=='STOPPED'
    ||!proof||proof.running!==false||!record.containerId||proof.containerId!==record.containerId
    ||proof.allocationFenced!==true&&!record.delivery)
  throw Object.assign(Error('A stopped, task-bound OpenCode allocation is required'),{status:409});
 const parent=join(workerRoot,record.workerId,'state',record.nativeSessionId);
 const state=JSON.parse((await snapshotArtifact(parent,'session.json',1024*1024,true,true)).bytes.toString('utf8'));
 if(state.id!==record.nativeSessionId||!/^ses_[A-Za-z0-9_-]{1,128}$/.test(state.nativeSessionId??''))
  throw Object.assign(Error('OpenCode checkpoint Session binding differs'),{status:409});
 const temp=await mkdtemp(join(privateRoot,'.checkpoint-'));
 try{
  const target=join(temp,checkpointName);
  const db=await backupStoppedOpenCodeDatabase(join(parent,'opencode'),target,limit);
  const {DatabaseSync}=await import('node:sqlite');
  const sqlite=new DatabaseSync(target,{readOnly:true,allowExtension:false});
  try{
   sqlite.exec('PRAGMA trusted_schema=OFF');
   if(!sqlite.prepare('SELECT 1 FROM session_v2 WHERE id = ?').get(state.nativeSessionId))
    throw Object.assign(Error('Recovered database lacks the bound native Session'),{status:409});
  }finally{sqlite.close();}
  await rename(target,join(privateRoot,checkpointName));
  return {nativeSessionId:state.nativeSessionId,sessionId:record.contract.sessionId,workerId:record.workerId,
   containerId:record.containerId,size:db.size,sha256:db.sha256};
 }finally{await rm(temp,{recursive:true,force:true});}
}

export async function readStoppedOpenCodeCheckpointChunk(privateRoot,metadata,offset){
 if(!Number.isSafeInteger(offset)||offset<0||offset%checkpointChunkBytes||offset>=metadata.size)
  throw Object.assign(Error('Invalid checkpoint chunk offset'),{status:400});
 const location=join(privateRoot,checkpointName);
 if(!(await lstat(location)).isFile())throw Object.assign(Error('Checkpoint is unavailable'),{status:404});
 const file=await open(location,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
 try{
  const stats=await file.stat();
  if(!stats.isFile()||stats.nlink!==1||stats.size!==metadata.size)
   throw Object.assign(Error('Checkpoint file size or binding differs'),{status:409});
  const data=Buffer.alloc(Math.min(checkpointChunkBytes,metadata.size-offset));
  let read=0;
  while(read<data.length){
   const {bytesRead}=await file.read(data,read,data.length-read,offset+read);
   if(!bytesRead)throw Object.assign(Error('Checkpoint chunk is incomplete'),{status:409});
   read+=bytesRead;
  }
  return {offset,data:data.toString('base64')};
 }finally{await file.close();}
}
