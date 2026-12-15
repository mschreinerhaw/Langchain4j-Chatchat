import test from 'node:test';
import assert from 'node:assert/strict';
import {signContract,verifyContract,contractHash,authorizeSession,holdsCapacity,runtimeModelProfile,permitsNativeBrokerRequest} from '../src/task-contract.mjs';
import {workerContainerSpec} from '../src/docker-engine.mjs';
import {workerStoragePolicy,mountAnchor,boundedWorkerStorage,buildSpec,taskGrant} from '../src/worker-executor-policy.mjs';
const key='a'.repeat(64),contract={version:1,tenantId:'tenant-a',userId:'user-a',taskId:'task-a',sessionId:'session-a',workspaceRef:'project',modelProfile:'qwen',budgetPolicy:{status:'DEFERRED_STAGE_2_REVIEW'},toolPermissions:['read_files','editor'],dataPermissions:['dataset-a'],networkPolicy:'broker-only',expiresAt:Date.now()+3600000};
test('signed task identities reject tampering, expiry and arbitrary workspace paths',()=>{
 assert.deepEqual(verifyContract(signContract(contract,key),key),contract);
 const [body,signature]=signContract(contract,key).split('.');const forged=Buffer.from(JSON.stringify({...contract,tenantId:'tenant-b'})).toString('base64url');assert.throws(()=>verifyContract(forged+'.'+signature,key),{status:401});
 assert.throws(()=>verifyContract(signContract({...contract,expiresAt:1},key),key),{status:401});
 assert.throws(()=>verifyContract(signContract({...contract,workspaceRef:'/host/private'},key),key),{status:401});
 assert.throws(()=>verifyContract(body+'.'+signature,'b'.repeat(64)),{status:401});
});
test('session authorization binds tenant, user, task, immutable grant and revocation',()=>{
 const r={contract,contractHash:contractHash(contract)};assert.equal(authorizeSession(contract,r),r);
 for(const field of ['tenantId','userId','taskId','sessionId'])assert.throws(()=>authorizeSession({...contract,[field]:'other'},r),{status:404});
 assert.throws(()=>authorizeSession({...contract,dataPermissions:['dataset-b']},r),{status:409});
 assert.throws(()=>authorizeSession(contract,{...r,revoked:true}),{status:403});
});

test('native Silo grant binds the trusted snapshot and delivery identity without caller paths',()=>{
 const bound={...contract,version:2,runtimeProfile:'native-python-silo-v1',deliveryBinding:{tenantId:contract.tenantId,taskId:contract.taskId,runId:'run-a',inputSnapshotVersion:'snapshot-immutable'}};
 assert.deepEqual(verifyContract(signContract(bound,key),key),bound);
 for(const delta of [{tenantId:'other'}, {taskId:'other'}, {runId:'../other'}, {inputSnapshotVersion:''}, {workspace:'/host'}])
  assert.throws(()=>verifyContract(signContract({...bound,deliveryBinding:{...bound.deliveryBinding,...delta}},key),key),{status:401});
 assert.throws(()=>verifyContract(signContract({...bound,version:1},key),key),{status:401});
});
test('worker launch provides no network, host ports, docker socket or shared tenant state',()=>{
 const a=workerContainerSpec({image:'sha256:pin',root:'/isolated/a',workerId:'a',sessionId:'sa',tenantId:'ta',memoryBytes:1024,cpuSet:'8,9'});
 const b=workerContainerSpec({image:'sha256:pin',root:'/isolated/b',workerId:'b',sessionId:'sb',tenantId:'tb',memoryBytes:1024,cpuSet:'10,11'});
 assert.equal(a.HostConfig.NetworkMode,'none');assert.equal(a.HostConfig.ReadonlyRootfs,true);assert.equal(a.HostConfig.PortBindings,undefined);assert.equal(a.User,'1000:1000');
 assert(!a.HostConfig.Mounts.some(x=>x.Source.includes('docker.sock')||x.Source.startsWith('/isolated/b')));assert(!b.HostConfig.Mounts.some(x=>x.Source.startsWith('/isolated/a')));assert(a.Env.every(x=>!x.includes('KEY=')));
});
test('an explicit OpenCode grant cannot allocate a Cline Worker or reuse its signed Session',()=>{
 const runtimeModel={logicalName:'configured-model',providerModel:'provider-model'};
 const openCode={...contract,version:2,engineType:'OPENCODE',s3:true,dataPermissions:[],runtimeModel,
  modelProfile:runtimeModelProfile(runtimeModel),runtimeProfile:'native-python-silo-v1',
  deliveryBinding:{tenantId:contract.tenantId,taskId:contract.taskId,runId:'run-a',inputSnapshotVersion:'frozen'}};
 const token=signContract(openCode,key);
 assert.equal(verifyContract(token,key).engineType,'OPENCODE');
 assert.throws(()=>taskGrant(token,{signingKey:key,tenants:{}}),{status:503});
 const existing={...openCode,engineType:'CLINE'};
 assert.throws(()=>authorizeSession(openCode,{contract:existing,contractHash:contractHash(existing)}),{status:409});
 assert.throws(()=>verifyContract(signContract({...openCode,runtimeTools:['execute_published_template']},key),key),{status:401});
 assert.throws(()=>verifyContract(signContract({...openCode,toolPermissions:['run_commands']},key),key),{status:401});
 assert.equal(permitsNativeBrokerRequest(openCode,'POST','/model/v1/chat/completions'),true);
 assert.equal(permitsNativeBrokerRequest(openCode,'POST','/mcp'),false);
 assert.equal(permitsNativeBrokerRequest(openCode,'GET','/model/v1/chat/completions'),false);
 assert.equal(permitsNativeBrokerRequest(existing,'POST','/mcp'),true);
 const sqlStudio={...openCode,openCodeStudio:'SQL',studioBudget:{modelCalls:-1,modelTokens:-1},
  runtimeTools:['workspace_metadata','workspace_validate']};
 assert.equal(verifyContract(signContract(sqlStudio,key),key).openCodeStudio,'SQL');
 assert.equal(permitsNativeBrokerRequest(sqlStudio,'POST','/mcp'),true);
 const pythonStudio={...sqlStudio,openCodeStudio:'PYTHON',runtimeTools:[]};
 assert.equal(verifyContract(signContract(pythonStudio,key),key).openCodeStudio,'PYTHON');
 assert.equal(permitsNativeBrokerRequest(pythonStudio,'POST','/mcp'),false);
 for(const delta of [{openCodeStudio:'PYTHON'},{studioBudget:undefined},{runtimeTools:['web_search']},
  {toolPermissions:['python_execute']},{engineType:'CLINE'}])
  assert.throws(()=>verifyContract(signContract({...sqlStudio,...delta},key),key),{status:401});
});
test('enabled OpenCode allocation uses the distinct pinned image and readonly scoped mounts',()=>{
 const workerId='d39e34fe-c648-4828-a360-deafa48faf9f';
 const cfg={workerRuntime:'cline-python311',workerImage:'sha256:'+'1'.repeat(64),
  openCodeWorkerImage:'sha256:'+'2'.repeat(64),hostWorkersRoot:'/isolated',ownershipKey:key,instanceId:'executor',
  resources:{memoryBytes:1073741824,cpuSet:'1',nanoCpus:1000000000,pidsLimit:128}};
 const request={workerId,resourceProfile:'standard',apiToken:'3'.repeat(64),brokerToken:'4'.repeat(64),editTool:'editor'};
 const openCode=buildSpec({...contract,engineType:'OPENCODE'},request,cfg).spec;
 assert.equal(openCode.Image,cfg.openCodeWorkerImage);
 assert.equal(buildSpec(contract,request,cfg).spec.Image,cfg.workerImage);
 assert.equal(openCode.HostConfig.NetworkMode,'none');
 assert.equal(openCode.HostConfig.PidsLimit,128);
 assert(openCode.HostConfig.Mounts.some(m=>m.Target==='/workspace/input'&&m.ReadOnly));
 assert(openCode.HostConfig.Mounts.every(m=>m.Source.startsWith('/isolated/'+workerId+'/')));
 assert.throws(()=>buildSpec({...contract,engineType:'OPENCODE'},request,{...cfg,openCodeWorkerImage:undefined}),{status:503});
});
test('OpenCode uses isolated Silo-backed workers without a disk policy',()=>{
 const root=process.cwd(),cfg={workersRoot:root,hostWorkersRoot:root,maxWorkers:3};
 const c={engineType:'OPENCODE',s3:{}};
 assert.equal(workerStoragePolicy(cfg,c),null);
 assert.equal(workerStoragePolicy({...cfg,workerStorage:{mountPath:root,maxBytes:1}},c),null);
 assert.notEqual(mountAnchor(root,crypto.randomUUID()),mountAnchor(root,crypto.randomUUID()));
 assert.throws(()=>mountAnchor(root,'../other'));
 assert.throws(()=>workerStoragePolicy(cfg,{...c,s3:null}),{status:503});
 for(const patch of [{hostWorkersRoot:'/other'},{maxWorkers:0},{maxWorkers:1.5}])
  assert.throws(()=>workerStoragePolicy({...cfg,...patch},c),{status:503});
});
test('bounded Worker storage rejects an ordinary directory and mismatched daemon mount path',()=>{
 const root=process.cwd(),policy={mountPath:root,maxBytes:64*1024*1024};
 const cfg={maxWorkers:1,workersRoot:root,hostWorkersRoot:root,workerStorage:policy};
 assert.throws(()=>boundedWorkerStorage(cfg),{status:503});
 assert.throws(()=>boundedWorkerStorage({...cfg,hostWorkersRoot:'/other'}),{status:503});
 assert.throws(()=>boundedWorkerStorage({...cfg,maxWorkers:2}),{status:503});
});
test('uncertain or failed provisioning cannot free a worker slot without a stop proof',()=>{
 assert.equal(holdsCapacity({workerState:'RECOVERABLE'}),true);
 assert.equal(holdsCapacity({workerState:'START_FAILED',provisioningAttempted:true}),true);
 assert.equal(holdsCapacity({workerState:'RECOVERABLE',stopProof:{running:false}}),false);
 assert.equal(holdsCapacity({workerState:'START_FAILED',provisioningAttempted:false}),false);
 assert.equal(holdsCapacity({workerState:'COMPLETED'}),true);
});
