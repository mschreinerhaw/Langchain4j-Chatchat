import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,readFile,rm,symlink,writeFile} from 'node:fs/promises';
import {randomUUID} from 'node:crypto';
import {tmpdir} from 'node:os';
import {dirname,join} from 'node:path';
import {backupStoppedOpenCodeDatabase,relocateCodingHistory,replacesStoppedDialogChild,stageCodingRecovery,verifyCodingRecoveryBinding} from '../src/native-coding-recovery.mjs';

async function fixture(t){
 const root=await mkdtemp(join(tmpdir(),'coding-recovery-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const contract={version:2,nativeTaskKind:'GENERIC',sessionId:'prior',tenantId:'tenant',userId:'user',taskId:'task',
  workspaceRef:'project',toolPermissions:['run_commands'],networkPolicy:'broker-only',modelProfile:'model',expiresAt:60,
  deliveryBinding:{runId:'run',inputSnapshotVersion:'v1'},s3:{inputManifestSha256:'inventory'}};
 const previous={workerId:randomUUID(),nativeSessionId:randomUUID(),containerId:'container',revoked:true,contract,
  stopProof:{allocationFenced:true,running:false,containerId:'container'}};
 const current={workerId:randomUUID(),contract:{...contract,sessionId:'next',resumeCodingSession:'prior'}};
 const old=join(root,previous.workerId),next=join(root,current.workerId);
 const core='native_123',oldState=`state/${previous.nativeSessionId}`;
 async function put(parent,path,content){const target=join(parent,path);await mkdir(dirname(target),{recursive:true});await writeFile(target,content);}
 await put(old,'workspace/src/app.py','recovered source');
 await put(old,'workspace/input/signed.json','old input');
 await put(old,`${oldState}/session.json`,JSON.stringify({id:previous.nativeSessionId,workspaceRef:'project',status:'running',nativeSessionId:core}));
 await put(old,`${oldState}/cline/data/db/sessions.db`,'database bytes');
 await put(old,`${oldState}/cline/data/db/sessions.db-wal`,'committed frames');
 await put(old,`${oldState}/cline/data/sessions/${core}/${core}.json`,'{}');
 await put(old,`${oldState}/cline/data/sessions/${core}/${core}.messages.json`,'[]');
 await put(old,`${oldState}/cline/data/secrets.json`,'old credential');
 await put(next,'workspace/deleted.py','template file that user deleted');
 await put(next,'workspace/input/signed.json','fresh input');
 await mkdir(join(next,'state'));
 return {root,old,next,previous,current,core};
}

test('Native Coding recovery preserves the workspace and native history behind a stopped generation', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,next,previous,current,core}=await fixture(t);
 const sidecar=`sessions/${core}/${core}.compaction.json`;
 const projection=JSON.stringify({version:1,conversation_id:core,source_message_count:3,messages:[{role:'user',content:'fixture'}]});
 await writeFile(join(old,'state',previous.nativeSessionId,'cline/data',sidecar),projection);
 const result=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(await readFile(join(next,'state/coding-recovery',sidecar),'utf8'),projection);
 assert.equal(result.nativeTaskId,core);
 assert.equal(await readFile(join(next,'workspace/src/app.py'),'utf8'),'recovered source');
 assert.equal(await readFile(join(next,'workspace/input/signed.json'),'utf8'),'fresh input');
 assert.equal(await readFile(join(next,'state/coding-recovery/db/sessions.db-wal'),'utf8'),'committed frames');
 await assert.rejects(readFile(join(next,'workspace/deleted.py')),{code:'ENOENT'});
 await assert.rejects(readFile(join(next,'state/coding-recovery/secrets.json')),{code:'ENOENT'});
});

test('Native Coding recovery rejects mismatched scope, an unfenced prior Worker and a linked file', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,next,previous,current,core}=await fixture(t);
 assert.throws(()=>verifyCodingRecoveryBinding({...previous,stopProof:{...previous.stopProof,allocationFenced:false}},current),/stop proof/);
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,contract:{...current.contract,userId:'another-user'}}),/binding/);
 await symlink(join(old,'workspace/input/signed.json'),join(old,'workspace/link'));
 await assert.rejects(stageCodingRecovery(root,previous,current,process.getuid()),/Unsupported workspace entry/);
 await rm(join(old,'workspace/link'));
 const data=join(old,'state',previous.nativeSessionId,'cline/data');
 await symlink(join(data,'secrets.json'),join(data,'sessions',core,core+'.compaction.json'));
 await assert.rejects(stageCodingRecovery(root,previous,current,process.getuid()),/Unsupported optional Native history entry/);
 assert.equal(await readFile(join(next,'workspace/deleted.py'),'utf8'),'template file that user deleted');
});

test('Native Coding recovery preserves a trusted completed turn ID for publication', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,next,previous,current,core}=await fixture(t);
 const path=join(old,'state',previous.nativeSessionId,'session.json'),completedTurnId=randomUUID(),epoch=randomUUID();
 const state=JSON.parse(await readFile(path,'utf8'));
 await writeFile(path,JSON.stringify({...state,status:'turn_completed',taskId:completedTurnId,epoch}));
 await writeFile(join(dirname(path),'events.jsonl'),JSON.stringify({eventId:'10',eventType:'turn.completed',sessionId:state.id,taskId:completedTurnId,epoch,payload:{reason:'completed'}})+'\n');
 const receipt=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(receipt.mode,'COMPLETED_TURN');
 assert.equal(receipt.completedTurn.taskId,completedTurnId);
 assert.equal(receipt.completedTurn.eventId,'10');
 assert.equal(receipt.nativeTaskId,core);
 await assert.rejects(readFile(join(next,'state/coding-recovery/sessions',core,core+'.compaction.json')),{code:'ENOENT'});
});

test('an explicit next turn restores sealed history without inheriting its completion', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,next,previous,current,core}=await fixture(t);
 const digest='a'.repeat(64);
 Object.assign(previous,{workerState:'STOPPED',delivery:{deliveryVersion:'v1'},uploadReceipt:{archived:true}});
 previous.contract.continuationInputSha256=digest;
 delete current.contract.resumeCodingSession;
 Object.assign(current.contract,{taskId:'child',continueCodingSession:'prior',continuationInputSha256:digest,expiresAt:120,
  deliveryBinding:{runId:'run',inputSnapshotVersion:'child'},s3:{inputManifestSha256:'child-immutable-objects'}});
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,contract:{...current.contract,userId:'other'}}),/binding/);
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,contract:{...current.contract,continuationInputSha256:'b'.repeat(64)}}),/binding/);
 assert.throws(()=>verifyCodingRecoveryBinding({...previous,uploadReceipt:null},current),/binding/);
 const path=join(old,'state',previous.nativeSessionId,'session.json'),taskId=randomUUID(),epoch=randomUUID();
 const state=JSON.parse(await readFile(path,'utf8'));
 await writeFile(path,JSON.stringify({...state,status:'sealed',taskId,epoch}));
 await writeFile(join(dirname(path),'events.jsonl'),JSON.stringify({eventId:'10',eventType:'turn.completed',sessionId:state.id,taskId,epoch,payload:{reason:'completed'}})+'\n');
 const recovery=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(recovery.mode,'USER_CONTINUATION');
 assert.equal(recovery.nativeTaskId,core);
 assert.equal(recovery.completedTurn,undefined);
 assert.equal(await readFile(join(next,'workspace/input/signed.json'),'utf8'),'fresh input');
 assert.equal(await readFile(join(old,'workspace/src/app.py'),'utf8'),'recovered source');
});

test('historical Cline continuation compares model snapshot values across serialization order', async t=>{
 const {previous,current}=await fixture(t);
 const digest='a'.repeat(64);
 Object.assign(previous,{workerState:'STOPPED',delivery:{deliveryVersion:'v1'},uploadReceipt:{archived:true}});
 Object.assign(previous.contract,{continuationInputSha256:digest,runtimeModel:{logicalName:'saved',providerModel:'actual'}});
 delete current.contract.resumeCodingSession;
 Object.assign(current.contract,{taskId:'child',continueCodingSession:'prior',continuationInputSha256:digest,
  runtimeModel:{providerModel:'actual',logicalName:'saved'}});
 assert.doesNotThrow(()=>verifyCodingRecoveryBinding(previous,current));
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,contract:{...current.contract,
  runtimeModel:{providerModel:'different',logicalName:'saved'}}}),/binding/);
});

async function nativeSQLiteFixture(path,text){
 const {DatabaseSync}=await import('node:sqlite');
 const database=new DatabaseSync(path);
 try{
  database.exec('CREATE TABLE fixture (value TEXT)');
  database.prepare('INSERT INTO fixture VALUES (?)').run(text);
 }finally{database.close();}
}

test('OpenCode continuation carries the original database but excludes the Profile configuration', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,next,previous,current}=await fixture(t);
 const digest='a'.repeat(64), nativeId='ses_bound_history';
 Object.assign(previous,{workerState:'STOPPED',delivery:{deliveryVersion:'v1'},uploadReceipt:{archived:true},modelRouteSha256:digest});
 current.modelRouteSha256=digest;
 for(const bundle of [previous,current])
  Object.assign(bundle.contract,{engineType:'OPENCODE',toolPermissions:['python_execute'],continuationInputSha256:digest});
 delete current.contract.resumeCodingSession;
 Object.assign(current.contract,{taskId:'child',continueCodingSession:'prior'});
 const oldState=join(old,'state',previous.nativeSessionId),taskId=randomUUID(),epoch=randomUUID();
 await writeFile(join(oldState,'session.json'),JSON.stringify({id:previous.nativeSessionId,
  workspaceRef:'project',status:'sealed',taskId,epoch,nativeSessionId:nativeId}));
 await writeFile(join(oldState,'events.jsonl'),JSON.stringify({eventId:'10',eventType:'turn.completed',
  sessionId:previous.nativeSessionId,taskId,epoch,payload:{reason:'completed'}})+'\n');
 await mkdir(join(oldState,'opencode/data/opencode'),{recursive:true});
 await nativeSQLiteFixture(join(oldState,'opencode/data/opencode/opencode.db'),'original database');
 await writeFile(join(oldState,'opencode/data/opencode/auth.json'),'profile-only data');
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,modelRouteSha256:'c'.repeat(64)}),/binding/);
 assert.throws(()=>verifyCodingRecoveryBinding(previous,{...current,contract:{...current.contract,engineType:'CLINE'}}),/binding/);
 const recovered=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(recovered.nativeTaskId,nativeId);
 assert.equal(recovered.mode,'USER_CONTINUATION');
 const profile=join(next,'state/coding-recovery/data/opencode');
 const {DatabaseSync}=await import('node:sqlite');
 const recoveredDatabase=new DatabaseSync(join(profile,'opencode.db'),{readOnly:true});
 try{assert.equal(recoveredDatabase.prepare('SELECT value FROM fixture').get().value,'original database');}
 finally{recoveredDatabase.close();}
 await assert.rejects(readFile(join(profile,'auth.json')),{code:'ENOENT'});
});

test('a text dialogue can continue after a graceful stop without a delivery manifest', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,previous,current}=await fixture(t);
 const digest='a'.repeat(64);
 Object.assign(previous,{workerState:'STOPPED',modelRouteSha256:digest,revoked:true,workerTerminationReason:'cancel'});
 current.modelRouteSha256=digest;
 for(const bundle of [previous,current])
  Object.assign(bundle.contract,{engineType:'OPENCODE',toolPermissions:[],continuationInputSha256:digest});
 delete current.contract.resumeCodingSession;
 Object.assign(current.contract,{taskId:'dialog-child',continueCodingSession:'prior'});
 const oldState=join(old,'state',previous.nativeSessionId),taskId=randomUUID(),epoch=randomUUID();
 const nativeSessionId='ses_dialog_history';
 await writeFile(join(oldState,'session.json'),JSON.stringify({id:previous.nativeSessionId,workspaceRef:'project',
  status:'cancelled',taskId,epoch,nativeSessionId}));
 const journal=join(oldState,'events.jsonl');
 await writeFile(journal,'');
 await assert.rejects(stageCodingRecovery(root,previous,current,process.getuid()),/Missing original Native completion receipt/);
 await writeFile(journal,JSON.stringify({eventId:'10',eventType:'turn.completed',
  sessionId:previous.nativeSessionId,taskId,epoch,payload:{reason:'completed'}})+'\n');
 await mkdir(join(oldState,'opencode/data/opencode'),{recursive:true});
 await nativeSQLiteFixture(join(oldState,'opencode/data/opencode/opencode.db'),'dialog database');
 const recovery=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(recovery.nativeTaskId,nativeSessionId);
 assert.equal(recovery.mode,'USER_CONTINUATION');
});

test('a completed Java analysis is eligible only as a fenced source with local tools', async t=>{
 const {previous,current}=await fixture(t);
 const digest='a'.repeat(64);
 Object.assign(previous,{workerState:'STOPPED',delivery:{deliveryVersion:'v1'},uploadReceipt:{archived:true}});
 Object.assign(previous.contract,{nativeTaskKind:'DATA_ANALYSIS',analysisMetadataPath:'input/data/1/data-supply-manifest.json',
  continuationInputSha256:digest});
 delete current.contract.resumeCodingSession;
 Object.assign(current.contract,{taskId:'child',continueCodingSession:'prior',continuationInputSha256:digest});
 assert.doesNotThrow(()=>verifyCodingRecoveryBinding(previous,current));
 for(const extra of [{runtimeTools:['execute_published_template']},{dataPermissions:['prior-data']},
  {nodeArtifactContract:'data-analysis.v1'},{composableReport:true}]){
  assert.throws(()=>verifyCodingRecoveryBinding({...previous,contract:{...previous.contract,...extra}},current),/binding/);
 }
});

test('an authorized budget resume can recover a fenced Core that stopped before persisting cancelled', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,previous,current,core}=await fixture(t);
 const path=join(old,'state',previous.nativeSessionId,'session.json');
 const state=JSON.parse(await readFile(path,'utf8'));
 await writeFile(path,JSON.stringify({...state,status:'cancelling'}));
 previous.contract.codingModelStageCalls=3;
 current.contract.codingModelStageCalls=6;
 current.contract.resumeCodingBudget=true;
 await assert.rejects(stageCodingRecovery(root,previous,current,process.getuid()),/cannot be continued/);
 previous.workerTerminationReason='native-core-unavailable';
 await assert.rejects(stageCodingRecovery(root,previous,{...current,contract:{...current.contract,codingModelStageCalls:3}},
  process.getuid()),/cannot be continued/);
 const recovered=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(recovered.nativeTaskId,core);
 assert.equal(recovered.mode,'NATIVE_HISTORY');
});

test('a verified Worker loss can resume an orderly host shutdown without resuming a user cancellation', {skip:process.platform!=='linux'}, async t=>{
 const {root,old,previous,current,core}=await fixture(t);
 const path=join(old,'state',previous.nativeSessionId,'session.json');
 const state={...JSON.parse(await readFile(path,'utf8')),status:'cancelled'};
 previous.workerTerminationReason='worker-lost';
 await writeFile(path,JSON.stringify({...state,stopOrigin:'requested'}));
 await assert.rejects(stageCodingRecovery(root,previous,current,process.getuid()),/cannot be continued/);
 await writeFile(path,JSON.stringify({...state,stopOrigin:'host-shutdown'}));
 await assert.rejects(stageCodingRecovery(root,{...previous,workerTerminationReason:'user-requested'},current,process.getuid()),/cannot be continued/);
 const recovered=await stageCodingRecovery(root,previous,current,process.getuid());
 assert.equal(recovered.nativeTaskId,core);
 assert.equal(recovered.mode,'NATIVE_HISTORY');
});

test('recovery relocates the SQLite transcript index for the same native task', async t=>{
 const root=await mkdtemp(join(tmpdir(),'coding-history-index-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const prior=randomUUID(),current=randomUUID(),task='native_123';
 const data=join(root,current,'cline','data'),filename=join('sessions',task,task+'.messages.json');
 const oldPath=join(root,prior,'cline','data',filename),newPath=join(data,filename);
 const index=join(data,'db','sessions.db');
 await mkdir(dirname(index),{recursive:true});
 const {DatabaseSync}=await import('node:sqlite');
 const database=new DatabaseSync(index);
 database.exec('CREATE TABLE sessions (session_id TEXT PRIMARY KEY, messages_path TEXT NOT NULL)');
 database.prepare('INSERT INTO sessions VALUES (?, ?)').run(task,oldPath);
 database.prepare('INSERT INTO sessions VALUES (?, ?)').run('other',oldPath);
 database.close();
 await assert.rejects(relocateCodingHistory(data,randomUUID(),task),/outside its source task/);
 await relocateCodingHistory(data,prior,task);
 const verified=new DatabaseSync(index,{readOnly:true});
 try{
  const address=verified.prepare('SELECT messages_path FROM sessions WHERE session_id = ?');
  assert.equal(address.get(task).messages_path,newPath);
  assert.equal(address.get('other').messages_path,oldPath);
 }finally{verified.close();}
});

test('only a signed replacement of the same physically stopped dialogue child may reuse its checkpoint',()=>{
 const base={tenantId:'tenant',userId:'user',deliveryBinding:{runId:'dialog'},engineType:'OPENCODE',toolPermissions:[]};
 const parent={contract:{...base,sessionId:'parent'},continuationChild:'failed-task'};
 const previous={contract:{...base,taskId:'failed-task',continueCodingSession:'parent'},
  revoked:true,workerState:'STOPPED',containerId:'container',
  stopProof:{running:false,allocationFenced:true,containerId:'container'}};
 const next={...base,taskId:'new-task',openCodeDialogReplacesTask:'failed-task',continueCodingSession:'parent'};
 assert.equal(replacesStoppedDialogChild(parent,previous,next),true);
 assert.equal(replacesStoppedDialogChild(parent,previous,{...next,openCodeDialogReplacesTask:'another'}),false);
 assert.equal(replacesStoppedDialogChild(parent,previous,{...next,userId:'other'}),false);
 assert.equal(replacesStoppedDialogChild(parent,{...previous,stopProof:{...previous.stopProof,allocationFenced:false}},next),false);
 assert.equal(replacesStoppedDialogChild(parent,{...previous,workerState:'RUNNING'},next),false);
});

test('a stopped SQLite checkpoint includes committed WAL content and excludes credentials', {skip:process.platform!=='linux'},async t=>{
 const {root}=await fixture(t);
 const profile=join(root,'snapshot-profile'), files=join(profile,'data/opencode');
 await mkdir(files,{recursive:true});
 const {DatabaseSync}=await import('node:sqlite');
 const sourceFile=join(root,'source.db');
 const source=new DatabaseSync(sourceFile);
 try{
  source.exec("PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0; CREATE TABLE fixture(value TEXT); INSERT INTO fixture VALUES ('retained')");
  await writeFile(join(files,'opencode.db'),await readFile(sourceFile));
  await writeFile(join(files,'opencode.db-wal'),await readFile(sourceFile+'-wal'));
 }finally{source.close();}
 await writeFile(join(files,'auth.json'),'synthetic credential');
 const recovered=join(root,'recovered.db');
 const receipt=await backupStoppedOpenCodeDatabase(profile,recovered,1024*1024);
 assert.match(receipt.sha256,/^[a-f0-9]{64}$/);
 const check=new DatabaseSync(recovered,{readOnly:true});
 try{assert.equal(check.prepare('SELECT value FROM fixture').get().value,'retained');}
 finally{check.close();}
 await assert.rejects(backupStoppedOpenCodeDatabase(profile,recovered,1024*1024),{code:'EEXIST'});
});

test('OpenCode Worker loss preserves the same interrupted Session and its output behind the stop fence',
 {skip:process.platform!=='linux'},async t=>{
 const {root,old,next,previous,current}=await fixture(t);
 const profile=join(old,'state',previous.nativeSessionId);
 const id='ses_retained', route='b'.repeat(64);
 for(const record of [previous,current]){
  record.modelRouteSha256=route;
  Object.assign(record.contract,{engineType:'OPENCODE',toolPermissions:['python_execute']});
 }
 Object.assign(previous,{workerState:'STOPPED',workerTerminationReason:'worker-lost'});
 await writeFile(join(profile,'session.json'),JSON.stringify({id:previous.nativeSessionId,
  workspaceRef:'project',status:'running',nativeSessionId:id}));
 await mkdir(join(old,'workspace/output'));
 await writeFile(join(old,'workspace/output/progress.txt'),'step one');
 const directory=join(profile,'opencode/data/opencode');
 await mkdir(directory,{recursive:true});
 const {DatabaseSync}=await import('node:sqlite');
 const db=new DatabaseSync(join(directory,'opencode.db'));
 try{
  db.exec('PRAGMA journal_mode=WAL; CREATE TABLE session_v2(id TEXT PRIMARY KEY)');
  db.prepare('INSERT INTO session_v2 VALUES (?)').run(id);
  const stage=()=>stageCodingRecovery(root,previous,current,process.getuid());
  previous.stopProof.allocationFenced=false;
  await assert.rejects(stage,{status:409});
  previous.stopProof.allocationFenced=true;
  current.modelRouteSha256='c'.repeat(64);
  await assert.rejects(stage,{status:409});
  current.modelRouteSha256=route;
  const recovery=await stage();
  assert.equal(recovery.mode,'NATIVE_HISTORY');
  assert.equal(recovery.nativeTaskId,id);
  assert.equal(await readFile(join(next,'workspace/output/progress.txt'),'utf8'),'step one');
  assert.equal(await readFile(join(next,'workspace/input/signed.json'),'utf8'),'fresh input');
  const restored=new DatabaseSync(join(next,'state/coding-recovery/data/opencode/opencode.db'),{readOnly:true});
  try{assert.equal(restored.prepare('SELECT id FROM session_v2').get().id,id);}
  finally{restored.close();}
 }finally{db.close();}
});
