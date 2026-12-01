import test from 'node:test';
import assert from 'node:assert/strict';
import {signContract,restrictPlanningModelTools} from '../src/task-contract.mjs';
import {executionCheckpointId,executionMcpTool,matchesExecutionRound,verifyExecutionPhase} from '../src/execution-phase.mjs';

const key='s'.repeat(64), now=1711000000000;
const turn={sessionId:'WorkerSession',nativeSessionId:'CoreSession',epoch:'Epoch',taskId:'PlanningRound'};
const receipt={taskId:'NativeTask',sessionId:'GatewaySession',turn,deliveryVersion:'v2',sha256:'a'.repeat(64)};
const parent={tenantId:'TenantA',taskId:receipt.taskId,sessionId:receipt.sessionId,
 modelAttemptId:'NativeTask-fence-72',expiresAt:now+60000,deliveryBinding:{runId:'BusinessRun'}};
const record={contract:parent,planCheckpoint:{receipt}};
const phase={schemaVersion:'native_execution_phase.v1',tenantId:'TenantA',businessTaskId:'BusinessTask',
 runId:'BusinessRun',nativeTaskId:'NativeTask',gatewaySessionId:'GatewaySession',coreSessionId:'CoreSession',
 epoch:'Epoch',planningRoundId:'PlanningRound',fenceToken:'72',checkpointId:executionCheckpointId(receipt),
 planSha256:receipt.sha256,catalogVersion:'authorized_catalog.v1',catalogSha256:'b'.repeat(64),expiresAt:now+20000};

test('requires the tenant issuer, original checkpoint, canonical contract shape and active execution fence',()=>{
 const token=signContract(phase,key);
 assert.deepEqual(verifyExecutionPhase(token,key,record,now),phase);
 assert.throws(()=>verifyExecutionPhase(token,'t'.repeat(64),record,now),/Invalid or expired/);
 assert.throws(()=>verifyExecutionPhase(token,key,record,now+20000),/Invalid or expired/);
 assert.throws(()=>verifyExecutionPhase(token,key,{contract:parent},now),/Invalid or expired/);
 for(const change of [{tenantId:'TenantB'},{gatewaySessionId:'OtherSession'},{coreSessionId:'OtherCore'},
  {epoch:'OldEpoch'},{planningRoundId:'OtherRound'},{fenceToken:'71'},{expiresAt:parent.expiresAt+1},
  {runId:'OtherRun'},{planSha256:'c'.repeat(64)},{checkpointId:'c'.repeat(64)},{extra:'not permitted'}]){
  assert.throws(()=>verifyExecutionPhase(signContract({...phase,...change},key),key,record,now),/Invalid or expired/);
 }
});

test('only the accepted new round can use the execution MCP protocol schema',()=>{
 const execution={phase,roundId:'ExecutionRound',workerSessionId:turn.sessionId};
 assert.equal(matchesExecutionRound(execution,turn),false);
 assert.equal(matchesExecutionRound(execution,{...turn,taskId:'ExecutionRound'}),true);
 assert.equal(matchesExecutionRound(execution,{...turn,taskId:'ExecutionRound',epoch:'OldEpoch'}),false);
 const name='tenant_data__'+executionMcpTool;
 const c={nativeTaskKind:'INTERPRETATION_PLANNING',toolPermissions:['read_files','submit_and_exit']};
 const make=()=>({tools:['read_files','submit_and_exit',name,'run_commands'].map(name=>({type:'function',name}))});
 const planning=make(), active=make();
 restrictPlanningModelTools(c,planning);
 restrictPlanningModelTools(c,active,name);
 assert.deepEqual(planning.tools.map(t=>t.name),['read_files','submit_and_exit']);
 assert.deepEqual(active.tools.map(t=>t.name),['read_files',name]);
});
