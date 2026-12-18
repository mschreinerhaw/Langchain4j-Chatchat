import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir,mkdtemp,rm,symlink,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {DatabaseSync} from 'node:sqlite';
import {test} from 'node:test';
import {captureStoppedOpenCodeCheckpoint,readStoppedOpenCodeCheckpointChunk,verifyStoppedCheckpoint} from '../src/opencode-stopped-checkpoint.mjs';

const workerId='aaddbbee-0055-0000-abcd-998877665544';
const hostId='ccddbbbb-0055-0000-abcd-998877665544';
const nativeId='ses_fixture';
const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
const record={contract:{engineType:'OPENCODE',s3:{},sessionId:'checkpoint-fixture'},
 workerId,nativeSessionId:hostId,workerState:'STOPPED',containerId:'fixture',
 stopProof:{running:false,allocationFenced:true,containerId:'fixture'}};

test('checkpoint requires a stopped and fenced allocation with matching identity',()=>{
 assert.throws(()=>verifyStoppedCheckpoint({...record,workerState:'READY'}),{status:409});
 assert.throws(()=>verifyStoppedCheckpoint({...record,containerId:'other'}),{status:409});
 assert.throws(()=>verifyStoppedCheckpoint({...record,stopProof:{...record.stopProof,allocationFenced:false}}),{status:409});
 verifyStoppedCheckpoint(record);
});

test('SQLite WAL and generated workspace files share a private verified generation',
 {skip:process.platform!=='linux'},async()=>{
 const root=await mkdtemp(join(tmpdir(),'native-checkpoint-'));
 let database;
 try{
  const privateRoot=join(root,'private'),workerRoot=join(root,'workers');
  const workspace=join(workerRoot,workerId,'workspace');
  const state=join(workerRoot,workerId,'state',hostId);
  const profile=join(state,'opencode','data','opencode');
  await Promise.all([mkdir(privateRoot),mkdir(profile,{recursive:true}),mkdir(join(workspace,'input'),{recursive:true}),
   mkdir(join(workspace,'output'),{recursive:true})]);
  await writeFile(join(workspace,'input','authorized.csv'),'protected');
  await writeFile(join(workspace,'output','report.md'),'result');
  await writeFile(join(state,'session.json'),JSON.stringify({id:hostId,nativeSessionId:nativeId}));
  database=new DatabaseSync(join(profile,'opencode.db'));
  database.exec('PRAGMA journal_mode=WAL; CREATE TABLE session_v2 (id TEXT PRIMARY KEY)');
  database.prepare('INSERT INTO session_v2 VALUES (?)').run(nativeId);

  await symlink(join(workspace,'input','authorized.csv'),join(workspace,'leak'));
  await assert.rejects(()=>captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record),{status:409});
  await rm(join(workspace,'leak'));
  const snapshot=await captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record);
  assert.equal(snapshot.nativeSessionId,nativeId);
  assert.equal(snapshot.workerId,workerId);
  assert.deepEqual(snapshot.directories,['output']);
  assert.deepEqual(snapshot.files,[{path:'output/report.md',size:6,sha256:sha('result'),executable:false}]);
  const db=await readStoppedOpenCodeCheckpointChunk(privateRoot,snapshot,-1,0);
  assert.equal(sha(Buffer.from(db.data,'base64')),snapshot.sha256);
  const report=await readStoppedOpenCodeCheckpointChunk(privateRoot,snapshot,0,0);
  assert.equal(Buffer.from(report.data,'base64').toString(),'result');
  await assert.rejects(()=>readStoppedOpenCodeCheckpointChunk(privateRoot,snapshot,1,0),{status:400});
  await assert.rejects(()=>readStoppedOpenCodeCheckpointChunk(privateRoot,snapshot,0,1),{status:400});

  database.close();
  database=undefined;
  await rm(workerRoot,{recursive:true});
  // Simulate losing the registry update and Worker after snapshot publication.
  assert.deepEqual(await captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record),snapshot);
  await assert.rejects(()=>captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,
    {...record,nativeSessionId:workerId}),{status:409});
  await writeFile(join(privateRoot,'opencode-checkpoint','file-0'),'forged');
  await assert.rejects(()=>captureStoppedOpenCodeCheckpoint(workerRoot,privateRoot,record),{status:409});
  const restored=join(root,'restored.sqlite');
  await writeFile(restored,Buffer.from(db.data,'base64'));
  const check=new DatabaseSync(restored,{readOnly:true});
  try{assert.equal(check.prepare('SELECT id FROM session_v2').get().id,nativeId);}
  finally{check.close();}
 }finally{
  database?.close();
  await rm(root,{recursive:true,force:true});
 }
});
