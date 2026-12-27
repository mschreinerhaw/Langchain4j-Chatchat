import {spoolStoppedArtifacts,readStoppedArtifact} from './partial-archive-spool.mjs';
import {stageSiloRecovery,validateSiloRecovery} from './opencode-silo-recovery.mjs';
import {captureStoppedOpenCodeCheckpoint,readStoppedOpenCodeCheckpointChunk,verifyStoppedCheckpoint} from './opencode-stopped-checkpoint.mjs';
import {reviewWriteHistory} from './write-history.mjs';
import {recentProgress,applyAdvice,includeLookup,resourceHistory,emptyScope,resultCycle} from './analysis-diagnosis.mjs';
import {emptyExecutionBudget} from './opencode-analysis/empty-results.mjs';
import {applyReportFallback} from './report-fallback.mjs';
import {resolveRuntimeModel,prepareRuntimeModelRequest} from './runtime-model.mjs';
import {observationModelRoute} from './analysis-observation.mjs';
import {proxyFrontend,stageFrontendTransport} from './frontend-proxy.mjs';
import {exchangeMcp,selectCatalog,studioQueue} from './runtime-mcp.mjs';
import {stageNativeSkills,stageNativeDownload,nativeSkillDiscoveryContext,
 nativeCodingSkillIndex,nativeCodingSkillContext} from './native-capability-files.mjs';
import http from 'node:http';
import {Readable} from 'node:stream';
import {once} from 'node:events';
import {readFileSync,writeFileSync,mkdirSync,readdirSync,existsSync,renameSync,chownSync,chmodSync,cpSync,unlinkSync,lstatSync,openSync,closeSync,fsyncSync} from 'node:fs';
import {join} from 'node:path';
import {createHash,randomUUID,randomBytes,timingSafeEqual} from 'node:crypto';
import {modelInfoPath, taskModelInfo, discoverTaskModel, partitionSkills, skillPins, skillPath, skillRpc} from './opencode-discovery.mjs';
import {compactPlanningReadHistory,isNativeAnalysis,isNativeCoding,isInterpretationPlanning,matchesPlanningSubmission,restrictPlanningModelTools,validatesOpenCodeArtifact,verifyContract,authorizeSession,contractHash,holdsCapacity,signContract,studioMcpPermission,publishedTemplatePermission,hasTaskDeadline,permitsNativeBrokerRequest,openCodeResourceTools,workflowPath,templateWorkflowTools,calendarPath,calendarTools} from './task-contract.mjs';
import {executeWorkflow} from './workflow-approval.mjs';
import {DockerEngine,workerContainerSpec} from './docker-engine.mjs';
import {WorkerExecutorClient} from './worker-executor-client.mjs';
import {Journal} from './journal.mjs';
import {archiveNativeJournal,sealDelivery} from './seal-delivery.mjs';
import {tenantAllowsTaskOwner,workerRuntime} from './worker-executor-policy.mjs';
import {validateS3Inputs,prepareS3Inputs,verifyStoppedDelivery,uploadS3Delivery,jsonHash} from './s3-task-transport.mjs';
import {evidenceModelReceipts} from './analysis-evidence-mcp.mjs';
import {forwardModelStream,modelReceipt,modelTransportErrorCode,permanentModelFailure} from './model-receipt.mjs';
import {ModelSettlementOutbox} from './model-settlement-outbox.mjs';
import {requestModelGateway} from './model-gateway-transport.mjs';
import {readJsonBody as body,NATIVE_MODEL_BODY_LIMIT} from './request-body.mjs';
import {admitStudioModel,settleStudioModel} from './studio-budget.mjs';
import {verifyIssuedContract,issuerKey} from './task-issuer.mjs';
import {matchNativeMcpInvocation,hasMatchingExecutionIntent} from './native-mcp-invocation.mjs';
import {executionMcpTool,verifyExecutionPhase,executionToolSpecification,matchesExecutionRound} from './execution-phase.mjs';
import {executionRecords,executionContent} from './command-evidence.mjs';
import {replacesStoppedDialogChild,stageCodingRecovery} from './native-coding-recovery.mjs';
import {codingDeliveryInventory} from './coding-delivery.mjs';
import {partialDelivery,partialDeliveryPolicy} from './partial-delivery.mjs';
import {nodeAdmission} from './node-admission.mjs';
import {hashDeliveryArtifacts,interpretationPlanArtifact} from './delivery-manifest.mjs';
import {frozenValidationInputs,matchesNodeValidation,nextValidationAttempt,nodeArtifactPaths,restoreNodeDraft,snapshotAnalysis,snapshotArtifact,validateSnapshot} from './node-validation.mjs';

const cfg=JSON.parse(readFileSync(process.env.CLINE_GOVERNANCE_CONFIG,'utf8'));
const admission=nodeAdmission(cfg);
const maxStructureRepairs=cfg.maxStructureRepairs??3;
const draining=()=>typeof cfg.capacityDrainFile==='string'&&existsSync(cfg.capacityDrainFile);
if(!Number.isInteger(maxStructureRepairs)||maxStructureRepairs<0||maxStructureRepairs>10)throw Error('Invalid maxStructureRepairs');
if(!cfg.signingKey||cfg.signingKey.length<32||!cfg.workerImage?.startsWith('sha256:'))throw Error('Pinned image and private task issuer key required');
if(cfg.executor&&cfg.dockerSocket)throw Error('Executor Gateway must not configure a Docker Socket');
const executor=cfg.executor?new WorkerExecutorClient(cfg.executor):null;
if(cfg.s3&&(!executor||cfg.workerRuntime!=='cline-python311'))throw Error('S3 transport requires the restricted Python Executor');
const docker=executor?null:new DockerEngine(cfg.dockerSocket),records=new Map(),brokers=new Map(),streams=new Map(),calls=new Map();
const bridgeRoot=r=>executor?join(cfg.workerRoot,r.workerId,'bridge'):join(cfg.stateRoot,'workers',r.workerId,'bridge');
const grant=r=>signContract(r.contract,cfg.signingKey);
function runtimeGrant(r){
 // Runtime compares the bearer token to its persisted allocation binding.
 // Parsing and re-signing the JSON can change the original token bytes.
 if(!r.issuerGrant)throw error('Original Runtime task grant unavailable',409);
 return r.issuerGrant;
}
const inspectWorker=r=>executor?executor.inspect(grant(r),r.workerId):docker.inspect(r.containerId);
const stopWorker=r=>executor?executor.stop(grant(r),r.workerId):docker.stop(r.containerId);
const cancelWorker=r=>r.contract.s3&&executor?executor.revoke(grant(r)):stopWorker(r);
mkdirSync(join(cfg.stateRoot,'workers'),{recursive:true,mode:0o700});
const audit=new Journal(join(cfg.stateRoot,'audit.jsonl'));
const providerJournals=new Map();
const observationJournals=new WeakMap();
function providerJournal(r){
 if(!providerJournals.has(r.workerId))providerJournals.set(r.workerId,new Journal(join(cfg.stateRoot,'workers',r.workerId,'provider-events.jsonl')));
 return providerJournals.get(r.workerId);
}
function observationJournal(r){
 const file=join(cfg.workerRoot,r.workerId,'state',r.nativeSessionId,'events.jsonl');
 let journal=observationJournals.get(r);
 if(journal?.file!==file){journal=new Journal(file);observationJournals.set(r,journal);}
 return journal;
}
const error=(message,status=400)=>Object.assign(Error(message),{status});
const checkpointUnavailable=()=>Object.assign(
 error('Verified OpenCode Session checkpoint unavailable',409),{protocolCode:'NATIVE_CHECKPOINT_UNAVAILABLE'});

const delay=ms=>new Promise(r=>setTimeout(r,ms));
function save(r,flush=false){
 const dir=join(cfg.stateRoot,'workers',r.workerId),temp=join(dir,'registry.tmp');
 const {s3Busy,approvalBusy,monitorBusy,executionStartBusy,programValidating,...durable}=r;
 writeFileSync(temp,JSON.stringify(durable),{mode:0o600,flush});
 renameSync(temp,join(dir,'registry.json'));
 if(flush){
  const fd=openSync(dir,'r');
  try{fsyncSync(fd);}finally{closeSync(fd);}
 }
}
const checkpointCaptures=new Map();
function checkpoint(r,delta){save({...r,...delta},true);Object.assign(r,delta);}
function matchesSubmittedTurn(submission,native){
 return !!submission&&['sessionId','nativeSessionId','epoch','taskId']
  .every(key=>typeof submission[key]==='string'&&submission[key]&&submission[key]===native[key]);
}
function matchesSubmittedPlan(r,manifest){
 if(r.contract.nodeArtifactContract)return matchesNodeValidation(r.nodeValidation,r.contract,manifest);
 const artifact=manifest.artifacts?.[0];
 return manifest.artifacts?.length===1&&artifact?.path===interpretationPlanArtifact.path
  &&artifact?.type===interpretationPlanArtifact.type&&artifact?.sha256===r.planSubmissionHash;
}

async function validateOpenCodeArtifact(r,native){
 if(!validatesOpenCodeArtifact(r.contract)||native.status!=='turn_completed'||r.nodeValidation||r.nodeValidationTerminal||r.planValidating)return;
 r.planValidating=true;
 try{
  const contract=r.contract, workspace=join(cfg.workerRoot,r.workerId,'workspace');
  const turn={sessionId:native.sessionId,nativeSessionId:native.nativeSessionId,epoch:native.epoch,taskId:native.taskId};
  const artifact=await snapshotArtifact(workspace,nodeArtifactPaths[contract.nodeArtifactContract]);
  const inputs=await frozenValidationInputs(workspace,r.nodeValidationInputs,contract.nodeArtifactContract);
  const validation=await validateSnapshot(contract.nodeArtifactContract,artifact.bytes,{inputs,
   normalizeInterpretation:isInterpretationPlanning(contract)});
  const {data:current}=await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status');
  if(!live(r)||current.status!=='turn_completed'||!matchesSubmittedTurn(turn,current))return;
  if(!validation.valid){
   const issue=validation.errors[0];
   const terminal=['interpretation.v3','asset-search.v1'].includes(contract.nodeArtifactContract)&&issue
    ? 'STRUCTURED_ARTIFACT_INVALID: '+issue.code+' '+issue.path
    : 'OUTPUT_CONTRACT_VIOLATION: STRUCTURED_ARTIFACT_INVALID';
   const rejectedAsset=contract.nodeArtifactContract==='asset-selection.v1';
   if(rejectedAsset){
    const manifest=Object.entries(inputs).find(([path])=>path.endsWith('/discovery-input.json'));
    const catalog=manifest?JSON.parse(Buffer.from(manifest[1],'base64').toString('utf8')):null;
    checkpoint(r,{nodeValidationTerminal:terminal,rejectedAssetProposal:{
     artifact:artifact.artifact,rawBase64:artifact.bytes.toString('base64'),nativeSessionId:turn.nativeSessionId,
     workerSessionId:turn.sessionId,inputSnapshotVersion:contract.deliveryBinding.inputSnapshotVersion,
     catalogVersion:catalog?.catalogVersion??null,frozenInputs:r.nodeValidationInputs,
     validation,action:'STOP_WITHOUT_ADMITTING_SELECTION'
    }});
   }else checkpoint(r,{nodeValidationTerminal:terminal});
   event(r,'native.node.validation',{status:'FAILED',codes:validation.errors.map(issue=>issue.code),
    ...(rejectedAsset?{contractVersion:contract.nodeArtifactContract,artifactSha256:artifact.artifact.sha256,
     errors:validation.errors,action:'STOP_WITHOUT_ADMITTING_SELECTION'}:{})});
   return;
  }
  const artifacts=[artifact.artifact];
  const nodeValidation={...validation,schemaVersion:'native_node_validation.v1',taskId:contract.taskId,
   sessionId:contract.sessionId,nativeSessionId:turn.sessionId,epoch:turn.epoch,
   inputSnapshotVersion:contract.deliveryBinding.inputSnapshotVersion,attempt:1,artifacts};
  checkpoint(r,{nodeValidation,planSubmissionTurn:turn,planSubmissionHash:jsonHash(artifacts)});
  event(r,'native.node.validation',{status:'PASSED',attempt:1,contractVersion:nodeValidation.contractVersion,
   validatorVersion:nodeValidation.validatorVersion,inventorySha256:jsonHash(artifacts)});
 }catch(failure){
  if(live(r)){
   const missing=['ENOENT','ELOOP','ENOTDIR','INVALID_ARTIFACT_FILE'].includes(failure.code);
   checkpoint(r,{nodeValidationTerminal:missing?'OUTPUT_CONTRACT_VIOLATION: STRUCTURED_ARTIFACT_REQUIRED':'NODE_VALIDATOR_FAILED'});
   event(r,'native.node.validation',{status:missing?'FAILED':'PLATFORM_ERROR'});
  }
 }finally{r.planValidating=false;}
}

async function validatePublishedAnalysis(r,native){
 const binding=r.contract.publishedAnalysisProgram;
 if(!binding||native.status!=='turn_completed'||r.nodeValidation||r.nodeValidationTerminal||r.programValidating)return;
 r.programValidating=true;
 try{
  const workspace=join(cfg.workerRoot,r.workerId,'workspace');
  const program=await snapshotArtifact(workspace,binding.path,binding.size);
  if(program.artifact.sha256!==binding.sha256||program.artifact.size!==binding.size)throw Error('Frozen program changed');
  const request=JSON.parse(program.bytes.toString('utf8'));
  const receipt=native.publishedAnalysisReceipt;
  const snapshot=await snapshotAnalysis(workspace,r.contract.deliveryRules,undefined,r.contract.engineType==='OPENCODE');
  const result=snapshot.artifacts.find(artifact=>artifact.type==='RESULT')??snapshot.artifacts.find(artifact=>artifact.type==='REPORT');
  const inputs=await frozenValidationInputs(workspace,r.nodeValidationInputs,r.contract.nodeArtifactContract);
  const manifest=JSON.parse(Buffer.from(inputs[r.contract.analysisMetadataPath],'base64').toString('utf8'));
  const sourceByRef=new Map(manifest.datasets.map(item=>[item.datasetReference,item]));
  if(receipt?.schemaVersion!=='native-analysis-receipt.v1'||receipt.status!=='SUCCEEDED'||receipt.tool!=='analysis.execute'
     ||!['analysisId','version','sdkVersion','artifactSha256','invocationId'].every(key=>receipt[key]===request[key])
     ||receipt.inputSnapshotVersion!==r.contract.deliveryBinding.inputSnapshotVersion||receipt.resultSha256!==result?.sha256
     ||!Array.isArray(receipt.inputs)||receipt.inputs.length!==request.inputs.length||!request.inputs.every((input,index)=>{
      const actual=receipt.inputs[index], source=sourceByRef.get(input.datasetReference);
      return source&&actual?.datasetReference===input.datasetReference&&actual.sha256===source.sha256
       &&actual.rowCount===source.rowCount&&actual.inputStatus===source.inputStatus;
     }))throw Error('Published calculation receipt differs from frozen inputs or output');
  const validation=await validateSnapshot(r.contract.nodeArtifactContract,Buffer.alloc(0),
   {inputs,artifacts:snapshot.artifacts,documents:snapshot.documents});
  if(!live(r))return;
  if(!validation.valid){
   checkpoint(r,{nodeValidationTerminal:'PUBLISHED_PROGRAM_OUTPUT_INVALID'});
   event(r,'native.node.validation',{status:'FAILED',code:'PUBLISHED_PROGRAM_OUTPUT_INVALID',codes:validation.errors.map(issue=>issue.code)});
   return;
  }
  const turn={sessionId:native.sessionId,nativeSessionId:native.nativeSessionId,epoch:native.epoch,taskId:native.taskId};
  const nodeValidation={...validation,schemaVersion:'native_node_validation.v1',taskId:r.contract.taskId,
   sessionId:r.contract.sessionId,nativeSessionId:turn.sessionId,epoch:turn.epoch,
   inputSnapshotVersion:r.contract.deliveryBinding.inputSnapshotVersion,attempt:1,artifacts:snapshot.artifacts};
  const execution={schemaVersion:receipt.schemaVersion,status:'SUCCEEDED',tool:'analysis.execute',
   analysisId:request.analysisId,version:request.version,sdkVersion:request.sdkVersion,artifactSha256:request.artifactSha256,
   invocationId:request.invocationId,inputSnapshotVersion:receipt.inputSnapshotVersion,resultSha256:result.sha256,
   inputs:request.inputs.map(input=>{
    const source=sourceByRef.get(input.datasetReference);
    return {datasetReference:source.datasetReference,sha256:source.sha256,rowCount:source.rowCount,inputStatus:source.inputStatus};
   }),durationMs:Number.isSafeInteger(receipt.durationMs)&&receipt.durationMs>=0?receipt.durationMs:null};
  checkpoint(r,{nodeValidation,planSubmissionTurn:turn,planSubmissionHash:jsonHash(snapshot.artifacts),publishedAnalysisReceipt:execution});
  event(r,'native.execution.published_analysis',execution);
  event(r,'native.node.validation',{status:'PASSED',attempt:1,contractVersion:nodeValidation.contractVersion,
   validatorVersion:nodeValidation.validatorVersion,inventorySha256:jsonHash(snapshot.artifacts)});
 }catch{
  if(live(r)){
   checkpoint(r,{nodeValidationTerminal:'PUBLISHED_PROGRAM_RECEIPT_INVALID'});
   event(r,'native.node.validation',{status:'FAILED',code:'PUBLISHED_PROGRAM_RECEIPT_INVALID'});
  }
 }finally{r.programValidating=false;}
}
function recordExecutionRound(r,roundId){
 if(r.execution.roundId===roundId)return;
 if(r.execution.roundId||!live(r)||typeof roundId!=='string'||!roundId||roundId===r.execution.phase.planningRoundId)
  throw error('Native execution turn receipt rejected',409);
 checkpoint(r,{execution:{...r.execution,roundId},taskState:'EXECUTION_STARTED'});
 event(r,'native.execution.started',{roundId,checkpointId:r.execution.phase.checkpointId});
}
async function recoverAcceptedExecutionRound(r){
 if(!r.execution||r.execution.roundId)return;
 const session='/v1/sessions/'+r.nativeSessionId;
 const {data:accepted}=await workerJSON(r,session+'/message-receipt','GET',undefined,
  {'idempotency-key':'execute-'+r.execution.phase.checkpointId});
 const receipt=accepted.receipt;
 const {data:native}=await workerJSON(r,session+'/status');
 if(!receipt||native.sessionId!==r.execution.workerSessionId||native.nativeSessionId!==r.execution.phase.coreSessionId
    ||native.epoch!==r.execution.phase.epoch||receipt.taskId!==native.taskId)
  throw error('Native execution turn receipt rejected',409);
 recordExecutionRound(r,receipt.taskId);
}
function rejectPlanPreview(res,message){
 return send(res,422,{code:'DELIVERY_CONTENT_INVALID',message});
}
const emptyExecutions=emptyExecutionBudget();
function event(r,type,detail={}){
 const recorded=audit.append({type,sessionId:r?.contract.sessionId,tenantId:r?.contract.tenantId,workerId:r?.workerId,...detail});
 if(r&&(type.startsWith('model.request.')||type.startsWith('skills.')||type.startsWith('internet.')||type.startsWith('runtime.tool.')||type.startsWith('runtime.analysis.')||type==='template.query.delivered'||type==='template.workflow.delivered'||type.startsWith('native.execution.')||['native.node.validation','delivery.sealed','s3.delivery.uploaded','runtime.phase','worker.stopping','worker.stopped'].includes(type)))providerJournal(r).append({eventType:type,taskId:r.contract.taskId,
  sessionId:r.contract.sessionId,tenantId:r.contract.tenantId,sourceEventId:recorded.eventId,...detail});
}
const settlementDir=r=>join(cfg.stateRoot,'workers',r.workerId,'model-settlement');
const settlements=new ModelSettlementOutbox({
 send:async(r,result)=>{
  const authority=new URL(cfg.tenants[r.contract.tenantId].runtimeModelAuthority);
  if(!authority.pathname.endsWith('/model'))throw error('Runtime model settlement endpoint unavailable',503);
  authority.pathname+='-settlement';
  const response=await fetch(authority,{method:'POST',redirect:'error',signal:AbortSignal.timeout(5000),
   headers:{authorization:'Bearer '+runtimeGrant(r),'content-type':'application/json'},
   body:JSON.stringify(result)});
  await response.body?.cancel();
  if(response.status!==204)throw Error('Settlement rejected');
 },
 onPending:(r,requestId)=>event(r,'model.settlement.pending',{requestId})
});
const flushSettlements=()=>void settlements.flush().catch(()=>console.error('Native model settlement retry deferred'));
for(const id of readdirSync(join(cfg.stateRoot,'workers'))){
 const path=join(cfg.stateRoot,'workers',id,'registry.json');
 if(!existsSync(path))continue;
 const r=JSON.parse(readFileSync(path));
 const validatedProgram=r.contract.publishedAnalysisProgram&&r.nodeValidation?.valid&&r.planSubmissionTurn;
 if(!validatedProgram&&!r.sealProgress&&!['STOPPED','START_FAILED'].includes(r.workerState)){
  if(r.contract.codingDeliveryTypes&&r.taskState==='AGENT_TURN_COMPLETED')r.workerTerminationReason='broker-lost-after-completion';
  r.workerState='RECOVERABLE';r.taskState='UNKNOWN';r.revoked=true;save(r);
  event(r,'recovery.required',{reason:'No side-effect replay or operation reconciliation in stage 1'});
 }
 records.set(r.contract.sessionId,r);
}
for(const r of records.values())settlements.restore(r,settlementDir(r));
setInterval(flushSettlements,1000).unref();
for(const r of records.values())if(r.workerState==='RECOVERABLE'&&(r.containerId||executor&&r.provisioningAttempted)){try{const info=await inspectWorker(r);if(info.Config.Labels['cline.workerId']!==r.workerId)throw Error('Container ownership mismatch');r.stopProof=await stopWorker(r);save(r);}catch{event(r,'recovery.stop_unconfirmed');}}
function templateFiles(path,visit){const stat=lstatSync(path);if(stat.isSymbolicLink())throw Error('Workspace templates must not contain symlinks');visit?.(path);if(stat.isDirectory())for(const name of readdirSync(path))templateFiles(join(path,name),visit);}
function send(res,status,value){res.writeHead(status,{'content-type':'application/json','cache-control':'no-store'});res.end(JSON.stringify(value));}
function granted(req,token){
 const path=new URL(req.url,'http://control').pathname;
 const allowedExpired=/^\/v1\/sessions\/[A-Za-z0-9_-]+\/(?:status|events|observations|receipts|executions|partial-artifacts|recovery-checkpoint)$/.test(path)&&req.method==='GET'
  ||/^\/v1\/sessions\/[A-Za-z0-9_-]+\/(?:cancel|revoke|execution-content|partial-content|recovery-checkpoint-content)$/.test(path)&&req.method==='POST';
 return verifyIssuedContract(token,cfg,{allowExpired:allowedExpired});
}
function expired(c){return hasTaskDeadline(c)&&c.expiresAt<=Date.now();}
function live(r){return !r.revoked&&!existsSync(join(cfg.stateRoot,'revocations',r.contract.sessionId+'.json'))&&!expired(r.contract)&&!['STOPPED','RECOVERABLE','START_FAILED'].includes(r.workerState);}
function taskSignal(contract,controller){
 return hasTaskDeadline(contract)
   ? AbortSignal.any([controller.signal,AbortSignal.timeout(Math.max(1,contract.expiresAt-Date.now()))])
   : controller.signal;
}
const modelGatewayOrigins=new Set((process.env.RUNTIME_MODEL_GATEWAY_ORIGINS??'').split(',').map(value=>value.trim()).filter(Boolean).map(value=>{
 const url=new URL(value);
 if(!['http:','https:'].includes(url.protocol)||url.href!==url.origin+'/')throw Error('Runtime model Gateway requires an exact HTTP(S) origin');
 return url.origin;
}));
const modelAbort=(code)=>Object.assign(Error(code),{code});
function refreshRevocation(r){
 const marker=join(cfg.stateRoot,'revocations',r.contract.sessionId+'.json');if(!existsSync(marker))return;
 const revoked=JSON.parse(readFileSync(marker,'utf8'));
 if(revoked.sessionId!==r.contract.sessionId||revoked.taskId!==r.contract.taskId)throw error('Recovery marker identity differs',409);
 if(r.containerId&&revoked.stopProof?.containerId!==r.containerId)return;
 if(revoked.stopProof?.allocationFenced===true&&revoked.stopProof.running===false){r.revoked=true;r.workerState='STOPPED';r.taskState='CANCELLED';r.stopProof=revoked.stopProof;save(r);}
}
function workerRequest(r,path,method='GET',value,headers={}){return new Promise((resolve,reject)=>{
 const req=http.request({socketPath:join(bridgeRoot(r),'worker.sock'),path,method,headers:{authorization:'Bearer '+r.apiToken,'content-type':'application/json',...headers}},resolve);
 req.setTimeout(path.endsWith('/finish-framework')?175000:95000,()=>req.destroy(error('Native control timeout',504)));req.on('error',reject);req.end(value===undefined?undefined:JSON.stringify(value));
});}
async function workerJSON(r,path,method,value,headers){const response=await workerRequest(r,path,method,value,headers);const chunks=[];for await(const b of response)chunks.push(b);const data=JSON.parse(Buffer.concat(chunks));if(response.statusCode>=400)throw error(data.code??'Native request rejected',response.statusCode);return {code:response.statusCode,data};}
function publicState(r,native){return {sessionId:r.contract.sessionId,runtimeTaskId:r.contract.taskId,workerId:r.workerId,workerState:r.workerState,taskState:r.taskState,revoked:r.revoked,stopProof:r.stopProof??null,remoteStopConfirmed:r.remoteStopConfirmed===true,native:native??null,...(r.nodeValidation?{nodeValidation:r.nodeValidation}:{}),...(r.nodeValidationTerminal?{nodeValidationTerminal:r.nodeValidationTerminal}:{}),...(r.startFailure?{startFailure:r.startFailure}:{}),...(r.contract.s3?{workerTerminationReason:r.workerTerminationReason??null,workerStopDiagnostic:r.workerStopDiagnostic??null,delivery:r.delivery??null,deliveryInProgress:!!r.sealProgress,...(r.planCheckpoint?{planCheckpoint:r.planCheckpoint.receipt}:{}),uploadReceipt:r.uploadReceipt??null,acceptance:r.acceptance??null}:{}),...(executor?{resourceEnforced:r.resourceEnforced??false,productionReady:false,...(isNativeCoding(r.contract)?{codingHistoryRecovery:true,codingRecovery:r.codingRecovery??null}:{})}:{})};}
async function operation(r,path,value={}){
 if(!cfg.operations)throw error('Operation authority unavailable',503);
 const response=await fetch(cfg.operations.url+path,{method:'POST',headers:{authorization:'Bearer '+cfg.operations.secret,'content-type':'application/json'},body:JSON.stringify({identity:r.contract,...value})});
 const result=await response.json();if(!response.ok)throw error(result.message??'Operation authority rejected',response.status===409?409:503);return result;
}
async function reconcileRemote(r,cancel=false){
 if(!cfg.operations||!r.operationSession)return false;
 if(cancel)await operation(r,'/invalidate');
 let operations=await operation(r,'/list');
 if(cancel)for(const o of operations)if(!['COMPLETED','FAILED','CANCELLED'].includes(o.state))await operation(r,'/cancel',{operationId:o.operationId});
 operations=await operation(r,'/list');r.remoteStopConfirmed=operations.every(o=>['COMPLETED','FAILED','CANCELLED'].includes(o.state)&&o.receipt?.stopConfirmed&&o.stopProofRef);r.operations=operations.map(o=>({operationId:o.operationId,state:o.state,stopProofRef:o.stopProofRef??null}));if(cancel&&r.remoteStopConfirmed&&r.stopProof)r.operationOutcome=await operation(r,'/finish',{localStopProof:r.stopProof});save(r);return r.remoteStopConfirmed;
}
async function stop(r,reason,diagnostic){
 if(r.workerState==='STOPPED'&&r.contract.s3&&r.stopProof?.running===false
    &&r.stopProof.allocationFenced===true){
  r.revoked=true;r.taskState='CANCELLED';for(const controller of calls.get(r.workerId)??[])controller.abort();save(r);event(r,'task.revoked',{reason});return;
 }
 if(r.workerState==='STOPPING'||r.workerState==='STOPPED'&&!r.contract.s3)return;r.revoked=true;r.workerState='STOPPING';r.taskState='STOPPING';r.workerTerminationReason??=reason;
 r.workerStopDiagnostic??={reason,...diagnostic};
 save(r,true);event(r,'worker.stopping',r.workerStopDiagnostic);
 for(const response of streams.get(r.workerId)??[])response.end();for(const controller of calls.get(r.workerId)??[])
  controller.abort(modelAbort(reason==='lease-expired'?'RUNTIME_DEADLINE_EXCEEDED':'RUNTIME_TASK_STOPPED'));
 try{if(r.nativeSessionId)await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/cancel','POST',{});}catch{}
 try{if(r.containerId||executor&&(r.provisioningAttempted||r.contract.s3))r.stopProof=await cancelWorker(r);r.workerState='STOPPED';r.taskState='CANCELLED_LOCAL_ONLY';}
 catch{r.workerState='RECOVERABLE';r.taskState='UNKNOWN';}
 if(cfg.operations){try{await reconcileRemote(r,true);r.taskState=r.remoteStopConfirmed?'CANCELLED_REMOTE_CONFIRMED':'UNKNOWN';}catch{r.remoteStopConfirmed=false;r.taskState='UNKNOWN';}if(!r.remoteStopConfirmed)r.workerState='RECOVERABLE';}
 brokers.get(r.workerId)?.close();save(r);event(r,'worker.stopped',{workerState:r.workerState,reason:r.workerTerminationReason,stopProof:r.stopProof??null,remoteStopConfirmed:r.remoteStopConfirmed===true});
 if(r.stopProof?.running===false||r.remoteStopConfirmed===true)
  event(r,'runtime.phase',{phase:'WORKER_STOP_CONFIRMED'});
}
function nativeSkillTransport(contract,tenant){
 return contract.engineType==='OPENCODE' && tenant.mcp?.authMode==='native-runtime'
  && tenant.mcp.openCodeSkills===true && contract.toolPermissions.includes('skills')
  && !isInterpretationPlanning(contract) && !contract.nodeArtifactContract && !contract.openCodeStudio;
}

async function authorizedPackages(r,tenant){
 const response=await fetch(tenant.mcp.url.replace(/\/mcp$/,'/skills'),{method:'POST',
  headers:{Authorization:'Bearer '+runtimeGrant(r)},signal:AbortSignal.timeout(60000),redirect:'error'});
 if(!response.ok)throw Error('Authorized Skill package delivery failed');
 const {packages}=await response.json();
 if(!Array.isArray(packages))throw Error('Invalid Skill package delivery');
 return packages;
}

async function broker(r,path){
 const acquireStudio=studioQueue();
 let validatingNode=false;
 const recent=[],visible=new Set(),resourceLog=resourceHistory(),emptyPages=emptyScope();
 const writeWire=new Map();
 let guard=false,lastPolicy;
 const server=http.createServer(async(req,res)=>{
  let observation,requestBody,upstreamSignal,ownsValidation,releaseStudio,awaitingTool=false;
  const workflow=req.url===workflowPath;
  const calendar=req.url===calendarPath;
  const diagnostic=req.url==='/mcp'&&['observe','guard'].includes(req.headers['x-runtime-analysis-only']);
  const mcpRequest=req.url==='/mcp'||workflow||calendar;
  const planning=isInterpretationPlanning(r.contract);
  const planSubmission=(planning||r.contract.nodeArtifactContract)&&!r.execution&&req.method==='POST'&&req.url==='/native/submit';
  const phaseMcp=planning&&r.contract.executionPhaseSupported===true&&req.url==='/mcp';
  const mcpPrefix=(cfg.mcpServerName??'tenant_data')+'__';
  if(planning&&req.url!==modelInfoPath&&!planSubmission&&!phaseMcp&&!calendar&&!['/model/v1/chat/completions','/model/v1/responses'].includes(req.url))
   return send(res,403,{error:{code:'PLANNING_TOOL_DENIED',message:'Planning only permits model and local file tools'}});

  const modelFailure=e=>upstreamSignal?.aborted
    ?upstreamSignal.reason?.name==='TimeoutError'?'RUNTIME_DEADLINE_EXCEEDED':modelTransportErrorCode(upstreamSignal.reason)
    :modelTransportErrorCode(e);
  try{
   const provided=Buffer.from(req.headers.authorization??''),expected=Buffer.from('Bearer '+r.brokerToken);
   if(provided.length!==expected.length||!timingSafeEqual(provided,expected))throw error('Broker authorization rejected',401);
   if(!live(r))throw error('Task lease inactive',403);
   if(!permitsNativeBrokerRequest(r.contract,req.method,req.url))throw error('Worker broker capability denied',403);
   if(planSubmission){
    if(!r.nativeSessionId||!r.contract.toolPermissions.includes('submit_and_exit'))
     return send(res,403,{code:'PLANNING_SUBMISSION_DENIED'});
    const submission=await body(req,16*1024);
    const session='/v1/sessions/'+r.nativeSessionId;
    const {data:native}=await workerJSON(r,session+'/status');
    const after=Math.max(0,(Number(native.lastEventId)||0)-32);
    const {data:history}=await workerJSON(r,session+'/events?after='+after,'GET',undefined,{accept:'application/json'});
    if(!matchesPlanningSubmission(submission,native,history.events??[]))
     return send(res,403,{code:'PLANNING_SUBMISSION_DENIED'});
    let artifact,artifacts,validation,candidateBase64;
    const validationStarted=performance.now();
    const workspace=join(cfg.workerRoot,r.workerId,'workspace');
    if(r.contract.nodeArtifactContract){
     const toolCallId=submission.nativeContext.nativeToolCallId;
     if(r.nodeValidationAttempt?.toolCallId===toolCallId&&matchesSubmittedTurn(r.nodeValidationAttempt.turn,native)){
      return send(res,r.nodeValidationAttempt.httpStatus,r.nodeValidationAttempt.response);
     }
     if(validatingNode)throw error('Node validation already running',409);
     validatingNode=true;ownsValidation=true;
     try{
      let snapshot;
      const file=nodeArtifactPaths[r.contract.nodeArtifactContract];
      try{
       snapshot=file?await snapshotArtifact(workspace,file):await snapshotAnalysis(workspace,r.contract.deliveryRules,undefined,r.contract.engineType==='OPENCODE');
      }
      catch(e){
       if(!['ENOENT','ELOOP','ENOTDIR','INVALID_ARTIFACT_FILE','ARTIFACT_REQUIRED'].includes(e.code))throw e;
       validation={valid:false,contractVersion:r.contract.nodeArtifactContract,validatorVersion:'1.0.0',
        errors:[{code:'ARTIFACT_REQUIRED',path:file??e.artifactPath??'output',
         message:file?'Expected a bounded regular file at /workspace/'+file
          :e.code==='ARTIFACT_REQUIRED'?e.message:'A permitted inventory of bounded regular artifacts is required',
         repairHint:file?'Save '+file+' with the Native editor and call submit_and_exit to validate it.'
          :'Use the generated file path for verification and submission. Reuse existing analysis and snapshots.'}],warnings:[]};
      }
      if(snapshot){
       artifact=snapshot.artifact;artifacts=snapshot.artifacts;candidateBase64=snapshot.bytes?.toString('base64');
       const inputs=await frozenValidationInputs(workspace,r.nodeValidationInputs,r.contract.nodeArtifactContract);
       validation=await validateSnapshot(r.contract.nodeArtifactContract,snapshot.bytes??Buffer.alloc(0),
        {inputs,artifacts,documents:snapshot.documents});
      }
     }catch(e){
      if(!live(r))return send(res,409,{code:'TASK_LEASE_INACTIVE'});
      checkpoint(r,{nodeValidationTerminal:'NODE_VALIDATOR_FAILED'});
      event(r,'native.node.validation',{status:'PLATFORM_ERROR',code:'NODE_VALIDATOR_FAILED'});
      send(res,503,{code:'NODE_VALIDATOR_FAILED'});void stop(r,'node-validator-failed');return;
     }
    }else{
     try{[artifact]=await hashDeliveryArtifacts(workspace,[interpretationPlanArtifact]);}
     catch{return send(res,422,{code:'PLANNING_ARTIFACT_REQUIRED',message:'Write the preselected interpretation plan before submitting.'});}
     if(!artifact.size)return send(res,422,{code:'PLANNING_ARTIFACT_REQUIRED'});
    }
    const {sessionId,nativeSessionId,epoch,taskId}=native;
    const turn={sessionId,nativeSessionId,epoch,taskId};
    const {data:current}=await workerJSON(r,session+'/status');
    if(!live(r)||r.sealProgress||!matchesSubmittedTurn(turn,current)
        ||!['running','awaiting_permission'].includes(current.status))
     return send(res,403,{code:'PLANNING_SUBMISSION_DENIED'});
    if(validation){
     const attempt=nextValidationAttempt(r.nodeValidationAttempt,validation,artifact,maxStructureRepairs,artifacts);
     const receipt={...validation,schemaVersion:'native_node_validation.v1',taskId:r.contract.taskId,
      sessionId:r.contract.sessionId,nativeSessionId:turn.sessionId,epoch:turn.epoch,
      inputSnapshotVersion:r.contract.deliveryBinding.inputSnapshotVersion,attempt:attempt.attempt,artifacts:artifacts??(artifact?[artifact]:[])};
     const httpStatus=validation.valid?200:422;
     const response=validation.valid?{status:'NODE_ARTIFACT_VALIDATED',receipt}:{code:attempt.terminal??'NODE_STRUCTURE_INVALID',receipt};
     checkpoint(r,{nodeValidationAttempt:{...attempt,turn,toolCallId:submission.nativeContext.nativeToolCallId,httpStatus,response},
      nodeValidation:validation.valid?receipt:null,nodeValidationTerminal:attempt.terminal,nodeValidationCandidate:candidateBase64??null,
      ...(validation.valid?{planSubmissionHash:jsonHash(receipt.artifacts),planSubmissionTurn:turn}:{planSubmissionHash:null,planSubmissionTurn:null})});
     event(r,'native.node.validation',{status:validation.valid?'PASSED':'FAILED',attempt:attempt.attempt,
      contractVersion:receipt.contractVersion,validatorVersion:receipt.validatorVersion,sha256:artifact?.sha256??null,
      inventorySha256:jsonHash(receipt.artifacts),durationMs:Math.round(performance.now()-validationStarted),
      previousSha256:attempt.previousSha256,codes:validation.errors.map(issue=>issue.code),terminal:attempt.terminal});
     send(res,httpStatus,response);
     if(attempt.terminal)void stop(r,'node-structure-repair-ended');
     return;
    }
    if(matchesSubmittedTurn(r.planSubmissionTurn,current)){
     if(r.planSubmissionHash!==artifact.sha256)return send(res,409,{code:'PLANNING_SUBMISSION_CHANGED'});
     return send(res,200,{status:'SUBMITTED_FOR_RUNTIME_VALIDATION',sha256:artifact.sha256});
    }
    checkpoint(r,{planSubmissionHash:artifact.sha256,
     planSubmissionTurn:turn});
    event(r,'native.plan.submitted',{nativeToolCallId:submission.nativeContext.nativeToolCallId,sha256:artifact.sha256});
    return send(res,200,{status:'SUBMITTED_FOR_RUNTIME_VALIDATION',sha256:artifact.sha256});
   }
   const tenant=cfg.tenants[r.contract.tenantId];let url,headers,modelProfile,reasoning,outputLimit;
   if(req.url===modelInfoPath&&r.contract.engineType==='OPENCODE'){
    const profile=r.modelConnection??cfg.modelProfiles[r.contract.modelProfile];
    if(!profile||!r.modelRouteSha256||observationModelRoute(profile)!==r.modelRouteSha256)
     throw error('Task model route changed',403);
    return send(res,200,r.modelDirectory??taskModelInfo(profile));
   }
   if(req.url===skillPath){
    if(!nativeSkillTransport(r.contract,tenant)||!r.skillPins)throw error('MCP Skills unavailable',403);
    const rpc=await body(req,64*1024);
    const reply=await skillRpc(rpc,r.skillPins,()=>authorizedPackages(r,tenant),payload=> {
     if(live(r)){
      if(r.skillExposure)r.skillExposure.mcpSkillReads++;
      event(r,'skills.resource_read',payload);
     }
    });
    if(!live(r))throw error('Task lease inactive',403);
    if(!reply){res.writeHead(202);res.end();return;}
    return send(res,200,reply);
   }
   if(phaseMcp){
    if(tenant.mcp?.authMode!=='native-runtime')throw error('Execution MCP unavailable',403);
    if(req.method!=='POST')return send(res,405,{code:'STATELESS_MCP_POST_ONLY'});
    const rpc=await body(req);
    const result=value=>send(res,200,{jsonrpc:'2.0',id:rpc.id,result:value});
    if(rpc.method==='initialize')return result({protocolVersion:'2025-03-26',
     capabilities:{tools:{}},serverInfo:{name:'runtime-execution',version:'1.0.0'}});
    if(rpc.method==='notifications/initialized'){res.writeHead(202);return res.end();}
    if(rpc.method==='ping')return result({});
    // Core discovers a single protocol schema at connection time. The model
    // cannot see it until the separate execution phase is active.
    if(rpc.method==='tools/list')return result({tools:[executionToolSpecification()]});
    if(rpc.method!=='tools/call'||rpc.params?.name!==executionMcpTool||!r.execution?.roundId)
     throw error('Execution phase tool is not granted',403);
    if(!['discover','execute'].includes(rpc.params.arguments?.operation)
       ||!rpc.params.arguments?.input||typeof rpc.params.arguments.input!=='object'
       ||Array.isArray(rpc.params.arguments.input)||Object.keys(rpc.params.arguments).length!==2)
     throw error('Structured execution phase arguments required',400);
    const phase=verifyExecutionPhase(r.execution.token,issuerKey(cfg,r.contract.tenantId),r);
    const session='/v1/sessions/'+r.nativeSessionId;
    const {data:native}=await workerJSON(r,session+'/status');
    const journal=observationJournal(r), cursor=BigInt(journal.lastEventId);
    const events=journal.page(String(cursor>128n?cursor-128n:0n),128).events;
    const call=matchNativeMcpInvocation(rpc.params?._meta?.runtimeNative,native,events,
     executionMcpTool,rpc.params.arguments,mcpPrefix);
    if(!live(r)||!matchesExecutionRound(r.execution,native)||!call)
     throw error('Execution phase call is outside the active native turn',409);
    const receiptId=createHash('sha256').update(JSON.stringify([call.roundId,call.toolCallId])).digest('hex');
    const receiptDir=join(cfg.stateRoot,'workers',r.workerId,'execution-mcp');
    const receiptFile=join(receiptDir,receiptId+'.json');
    const intentFile=join(receiptDir,receiptId+'.intent');
    if(existsSync(receiptFile)){
     const saved=JSON.parse(readFileSync(receiptFile,'utf8'));
     if(saved.argumentsSha256!==call.argumentsSha256||jsonHash(saved.response)!==saved.resultSha256)
      throw error('Native execution receipt does not match invocation',409);
     event(r,'runtime.tool.response_replayed',{...call,receiptId,resultSha256:saved.resultSha256});
     return result(saved.response);
    }
    const endpoint=new URL(tenant.mcp.url);
    if(!endpoint.pathname.endsWith('/mcp'))throw error('Runtime execution endpoint unavailable',503);
    endpoint.pathname=endpoint.pathname.replace(/\/mcp$/,'/execution-mcp');
    const recovering=hasMatchingExecutionIntent(intentFile,call.argumentsSha256);
    if(recovering){
     if(rpc.params.arguments.operation!=='execute')throw error('Native execution outcome requires reconciliation',409);
     endpoint.pathname+='/receipt';
    }
    const controller=new AbortController();
    if(!calls.has(r.workerId))calls.set(r.workerId,new Set());
    calls.get(r.workerId).add(controller);
    const identity={...call,receiptId,catalogVersion:phase.catalogVersion,fenceToken:phase.fenceToken};
    event(r,recovering?'runtime.tool.receipt_lookup':'runtime.tool.dispatching',identity);
    try{
     const reply=await fetch(endpoint,{method:'POST',redirect:'error',signal:taskSignal(r.contract,controller),
      headers:{authorization:'Bearer '+runtimeGrant(r),'content-type':'application/json'},
      body:JSON.stringify({phaseGrant:r.execution.token,identity,arguments:rpc.params.arguments})});
     if(!reply.ok){await reply.body?.cancel();throw error('Runtime execution callback rejected',reply.status);}
     if(!reply.body)throw error('Missing Runtime execution response body',502);
     const stream=Readable.fromWeb(reply.body);
     stream.headers={'content-length':reply.headers.get('content-length')??undefined};
     const response=await body(stream);
     if(!response||!Array.isArray(response.content)||typeof response.isError!=='boolean')
      throw error('Runtime execution returned an invalid MCP result',502);
     const resultSha256=jsonHash(response);
     const temporaryReceipt=receiptFile+'.'+randomUUID()+'.tmp';
     writeFileSync(temporaryReceipt,JSON.stringify({argumentsSha256:call.argumentsSha256,resultSha256,response}),
      {mode:0o600,flush:true});
     renameSync(temporaryReceipt,receiptFile);
     const dir=openSync(receiptDir,'r');
     try{fsyncSync(dir);}finally{closeSync(dir);}
     event(r,recovering?'runtime.tool.response_recovered':'runtime.tool.response_received',{...identity,resultSha256});
     const {data:current}=await workerJSON(r,session+'/status');
     if(!live(r)||phase.expiresAt<=Date.now()||!matchesExecutionRound(r.execution,current))
      throw error('Native execution receipt lost its turn fence',409);
     return result(response);
    }finally{calls.get(r.workerId).delete(controller);}
   }
   if(await proxyFrontend(req,res,cfg.frontendHub,r,{save}))return;
   if(mcpRequest){
    if((workflow||calendar)&&r.contract.engineType!=='OPENCODE')throw error('Workflow not granted',403);
    if(!tenant.mcp||(r.contract.engineType==='OPENCODE'&&tenant.mcp.authMode!=='native-runtime'))
     throw error('MCP not granted',403);
    if(req.method!=='POST')return send(res,405,{code:'STATELESS_MCP_POST_ONLY'});
    requestBody=await body(req);
    if(tenant.mcp.authMode==='native-runtime'&&(requestBody.jsonrpc!=='2.0'||
      (requestBody.method!=='notifications/initialized'&&typeof requestBody.id!=='string'&&!Number.isSafeInteger(requestBody.id))))
     throw error('Invalid MCP request',400);
    if(diagnostic){
     if(planning || r.contract.engineType!=='OPENCODE'||r.contract.openCodeStudio||tenant.mcp.authMode!=='native-runtime'||
       !['python_execute','editor','read_files'].every(t=>r.contract.toolPermissions?.includes(t)))throw error('Analysis not granted',403);
     if(!['initialize','notifications/initialized','tools/list','ping','tools/call'].includes(requestBody.method))throw error('Unsupported analysis request',403);
     if(requestBody.method==='tools/call'){
       if(requestBody.params?.name!=='analysis_diagnose')throw error('Diagnostic tool required',403);
       requestBody.params._meta={recent:recent.slice(0,6).map(x=>x.traceId),...(lastPolicy?{observed:lastPolicy}:{})};
       event(r,'mcp.authorized',{tool:'analysis_diagnose'});
     }
    }else if(calendar){
     if(requestBody.method==='tools/call'&&!calendarTools.includes(requestBody.params?.name))throw error('Calendar tool not available',403);
     if(!['initialize','notifications/initialized','ping','tools/list','tools/call'].includes(requestBody.method))throw error('Calendar method not available',403);
    }else if(requestBody.method==='tools/call'){
     const name=requestBody.params?.name;
     if(r.contract.engineType==='OPENCODE'&&calendarTools.includes(name))throw error('MCP channel mismatch',403);
     if(r.contract.engineType==='OPENCODE'&&workflow!==templateWorkflowTools.includes(name))throw error('MCP channel mismatch',403);
     const studioTool=r.contract.studioBudget&&tenant.mcp.authMode==='native-runtime'&&['workspace_metadata','workspace_validate'].includes(name);
     const templateTool=publishedTemplatePermission(r.contract,tenant,name);
     const openCodeResource=r.contract.engineType==='OPENCODE'&&tenant.mcp.authMode==='native-runtime'
      &&openCodeResourceTools.includes(name);
     if((!studioTool&&!templateTool&&!openCodeResource&&!tenant.mcp.tools.includes(name))||(tenant.mcp.authMode==='native-runtime'?!r.contract.runtimeTools?.includes(name):!r.contract.dataPermissions.includes(requestBody.params?.arguments?.datasetId)))throw error('Dataset or tool not granted',403);
     emptyExecutions.dispatched(r);
     event(r,'mcp.authorized',{tool:name,datasetId:requestBody.params?.arguments?.datasetId});
     if(studioTool){
      releaseStudio=await acquireStudio();
      if(res.destroyed||req.aborted)return;
      if(!live(r))throw error('Task lease inactive',403);
     }
     if(cfg.operations&&!studioTool&&!templateTool&&!openCodeResource){
      const context=requestBody.params?._meta?.runtimeNative;
      if(!r.nativeSessionId||!context||context.epoch!==r.nativeEpoch)throw error('Native operation context required',409);
      const session='/v1/sessions/'+r.nativeSessionId;
      const {data:native}=await workerJSON(r,session+'/status');
      const journal=observationJournal(r);
      const cursor=BigInt(journal.lastEventId);
      const events=journal.page(String(cursor>128n?cursor-128n:0n),128).events;
      const invocation=matchNativeMcpInvocation(context,native,events,name,requestBody.params.arguments);
      if(!live(r)||!invocation)throw error('Native tool start does not match the active call',409);
      const binding=await operation(r,'/resolve',{...context,toolName:name,arguments:requestBody.params.arguments});
      const {data:current}=await workerJSON(r,session+'/status');
      if(!live(r)||!matchesSubmittedTurn(native,current)||!['running','awaiting_permission'].includes(current.status))
       throw error('Native tool call lost its turn fence',409);
      const scope={...invocation,operationId:binding.operationId};
      event(r,'runtime.tool.dispatching',scope);
      const result=await operation(r,'/dispatch',{operationId:binding.operationId,epoch:context.epoch,rpc:requestBody});
      if(!result.mcpResponse||typeof result.mcpResponse!=='object')throw error('Missing Runtime MCP response',502);
      const resultSha256=jsonHash(result.mcpResponse);
      event(r,'runtime.tool.response_received',{...scope,resultSha256});
      if(!live(r))throw error('Task lease inactive',403);
      const actual={...result.mcpResponse,id:requestBody.id};
      return send(res,200,actual);
     }
    }else if(!['initialize','notifications/initialized','tools/list','ping'].includes(requestBody.method))throw error('MCP method not granted',403);
    const token=tenant.mcp.authMode==='native-runtime'?runtimeGrant(r):
     tenant.mcp.authMode==='task-grant'?signContract(r.contract,issuerKey(cfg,r.contract.tenantId)):tenant.mcp.token;
    url=tenant.mcp.url;headers={'Authorization':'Bearer '+token,'Accept':'application/json, text/event-stream','content-type':'application/json'};
    if(calendar)headers['X-Runtime-Mcp']='chatchat-system-calendar-mcp';
    if(workflow)headers['X-Runtime-Mcp']='chatchat-template-workflow-mcp';
    if(req.headers['mcp-protocol-version'])headers['mcp-protocol-version']=req.headers['mcp-protocol-version'];
   }else if(['/model/v1/chat/completions','/model/v1/responses'].includes(req.url)&&req.method==='POST'){
    const profile=(r.modelConnection??cfg.modelProfiles[r.contract.modelProfile]);modelProfile=profile;
    if(r.modelRouteSha256&&observationModelRoute(profile)!==r.modelRouteSha256)
     throw error('Analysis model route changed after Worker allocation',403);
    try{
     requestBody=await body(req,r.contract.s3&&!r.contract.studioBudget?NATIVE_MODEL_BODY_LIMIT:undefined);
    }catch(e){
     if(e.status!==413)throw e;
     const code='BROKER_MODEL_PAYLOAD_TOO_LARGE';
     event(r,'model.request.rejected',{model:profile.model,code,receivedBytes:e.bytes,limitBytes:e.limit,providerDispatched:false});
     res.setHeader('Connection','close');
     return send(res,413,{error:{code,message:'Model request exceeds the broker byte limit. Use bounded file excerpts or computed summaries.'}});
    }
    if(requestBody.model!==profile.model)throw error('Model outside task profile',403);
    if(r.permanentModelFailure){
     const {status,code}=r.permanentModelFailure;
     event(r,'model.request.rejected',{model:profile.model,code,providerDispatched:false});
     return send(res,status,{error:{code,message:'Model service requires administrator action before retry.'}});
    }
    url=profile.baseUrl.replace('{sessionId}',r.contract.sessionId).replace(/\/$/,'')+req.url.slice('/model/v1'.length);headers={'Authorization':'Bearer '+profile.apiKey,'content-type':'application/json'};
    if(r.execution&&!r.execution.roundId)await recoverAcceptedExecutionRound(r);
    if(r.contract.engineType==='OPENCODE' && isNativeAnalysis(r.contract) && !r.contract.openCodeStudio
       && !profile.routeOnly && req.headers['x-runtime-opencode-compaction']!=='1' && r.nativeSessionId){
     const originalMessages=requestBody.messages;
     const review=reviewWriteHistory(requestBody,writeWire);
     if(review)event(r,'runtime.write.review',review);
     if(guard && req.headers['x-runtime-opencode-child']!=='1'){
      const observed=emptyPages.next()??resultCycle(originalMessages)??recentProgress(originalMessages);
      lastPolicy=observed;
      if(observed && live(r)){
       try{
        const response=await fetch(tenant.mcp.url,{method:'POST',redirect:'error',signal:AbortSignal.timeout(3000),
          headers:{Authorization:'Bearer '+runtimeGrant(r),'content-type':'application/json'},
          body:JSON.stringify({jsonrpc:'2.0',id:randomUUID(),method:'tools/call',
            params:{name:'analysis_diagnose',arguments:{issue:'progress'},_meta:{observed}}})});
        if(!response.ok)throw Error('progress unavailable');
        const rpc=await response.json();
        const {action}=JSON.parse(rpc.result.content[0].text);
        const applied=(review?.current && observed.tool==='write')||applyAdvice(requestBody,observed,action);
        event(r,'runtime.analysis.progress',{...observed,action,applied});
       }catch{event(r,'runtime.analysis.unavailable',{tool:observed.tool});}
      }
     }
     if(emptyExecutions.exhausted(r,originalMessages)){
      const code='OPENCODE_EMPTY_EXECUTION_LIMIT';
      const diagnostics=emptyExecutions.diagnostics(originalMessages);
      event(r,'model.request.rejected',{model:profile.model,code,providerDispatched:false,diagnostics});
      // HTTP 400 follows the native non-replayable request path.
      return send(res,400,{error:{code,diagnostics,message:'Repeated empty Code Mode results without resource dispatch.'}});
     }
     applyReportFallback(r,observationJournal(r),requestBody,
      detail=>{
       // The session directory is owned by the host. The generated-code
       // workspace cannot set or clear this marker.
       const marker=join(cfg.workerRoot,r.workerId,'state',r.nativeSessionId,'report-code-only');
       try{writeFileSync(marker,'1',{flag:'wx',mode:0o644});}
       catch(e){if(e.code!=='EEXIST')throw e;}
       event(r,'runtime.tool.report_fallback',detail);
      });
    }
    restrictPlanningModelTools(r.contract,requestBody,r.execution?.roundId
     &&r.execution.phase.expiresAt>Date.now()?mcpPrefix+executionMcpTool:undefined);
    if(planning)compactPlanningReadHistory(r.contract,requestBody,
     existsSync(join(cfg.workerRoot,r.workerId,'workspace',interpretationPlanArtifact.path)));
    ({reasoning,limit:outputLimit}=prepareRuntimeModelRequest(requestBody,profile,
     req.url.endsWith('/responses'),r.contract.engineType,req.headers));
    admitStudioModel(r,requestBody,req.url.endsWith('/responses'));
   }else throw error('Broker route not found',404);
   if(!live(r))throw error('Task lease inactive',403);
   const controller=new AbortController();if(!calls.has(r.workerId))calls.set(r.workerId,new Set());calls.get(r.workerId).add(controller);
   const close=()=>controller.abort(modelAbort('CORE_DISCONNECTED'));
   res.once('close',close);
   if(res.destroyed)close();
   try{
    const request=JSON.stringify(requestBody);
    const child=modelProfile&&r.contract.engineType==='OPENCODE'&&req.headers['x-runtime-opencode-child']==='1';
    const requestId=modelProfile?(child?'child-':'')+randomUUID():undefined;
    let reservation,admissionMs;
    try{
    if(modelProfile&&tenant.runtimeModelAuthority){
     const admission=new URL(tenant.runtimeModelAuthority);
     if(!admission.pathname.endsWith('/model'))throw error('Runtime model admission endpoint unavailable',503);
     admission.pathname+='-admission';
     const runtimeAuthorization='Bearer '+runtimeGrant(r);
     const media=/"type"\s*:\s*"(input_image|image_url|input_audio|image|audio|file|input_file)"/.test(request);
     const output=modelProfile.maxTokens>0?outputLimit??modelProfile.maxTokens:modelProfile.contextWindow;
     const input=media?(modelProfile.contextWindow??Buffer.byteLength(request)):Buffer.byteLength(request)+256;
     reservation=settlements.begin(r,settlementDir(r),requestId);
     const admissionStarted=performance.now();
     const decision=await fetch(admission,{method:'POST',
      headers:{authorization:runtimeAuthorization,'content-type':'application/json'},
      body:JSON.stringify({requestId,inputUpperBound:input,outputUpperBound:output??null}),
      redirect:'error',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(5000)])});
     await decision.body?.cancel();
     admissionMs=Math.round(performance.now()-admissionStarted);
     if(decision.status!==204){
      const known=[400,401,403,409,429].includes(decision.status);
      if(known&&decision.status!==409){settlements.forget(reservation);reservation=undefined;}
      const reason=decision.headers.get('x-runtime-model-rejection');
      const terminal=decision.status===429&&['RUNTIME_TOKEN_QUOTA_EXHAUSTED','RUNTIME_TASK_MODEL_BUDGET_EXHAUSTED','RUNTIME_CHILD_BUDGET_EXHAUSTED'].includes(reason);
      const taskBudget=terminal||decision.status===429&&['RUNTIME_TASK_MODEL_BUDGET_RESERVED','RUNTIME_CODING_STAGE_BUDGET_EXHAUSTED'].includes(reason);
      event(r,'model.request.rejected',{model:modelProfile.model,requestId,...r.analysisTurn,
       admissionMs,
       admissionBounds:{inputUpperBound:input,outputUpperBound:output??null,requestBytes:Buffer.byteLength(request)},
       code:taskBudget?reason:decision.status===429?'RUNTIME_TOKEN_QUOTA_EXHAUSTED':
        known?'RUNTIME_MODEL_AUTHORIZATION_REJECTED':'RUNTIME_MODEL_AUTHORITY_UNAVAILABLE',providerDispatched:false});
      // Preserve the allowlisted budget reason for the native parent. A generic
      // authorization error would make an exhausted review look like missing access.
      if(terminal)return send(res,403,{code:reason,error:{code:reason,message:reason}});
      throw error('Runtime model admission rejected',known?decision.status:503);
     }
    }
    if(modelProfile)observation=modelReceipt({model:modelProfile.model,request,body:requestBody,requestId,
      secrets:[modelProfile.apiKey,r.apiToken,r.brokerToken],
      reasoning:{...r.analysisTurn,
       ...(admissionMs!==undefined?{admissionMs}:{}),
       modelAttemptId:r.contract.modelAttemptId,
       ...(planning?{executionStage:r.execution?.roundId?'EXECUTION':'PLANNING',
        ...(r.execution?.roundId?{roundId:r.execution.roundId,catalogVersion:r.execution.phase.catalogVersion}:{})}:{}),
       ...(r.nodeValidationAttempt?.response?.receipt?.valid===false?{executionStage:'NODE_STRUCTURE_REPAIR'}:{}),...reasoning},
      emit:(type,payload)=>{
       if(type==='model.request.completed'){
        for(const item of payload.requestContext?.writeCalls??[]){
         if(writeWire.size>=128)writeWire.delete(writeWire.keys().next().value);
         writeWire.set(item.id,{state:item.state,finish:payload.finishReason});
        }
        if(r.skillExposure && payload.requestContext)
         payload={...payload,requestContext:{...payload.requestContext,...r.skillExposure}};
        r.permanentModelFailure??=permanentModelFailure(payload);
        settleStudioModel(r,payload);
        if(reservation)settlements.complete(reservation,{
         providerTokens:payload.usage?.totalTokens??null,neverDispatched:payload.providerDispatched===false
        });
       }
       event(r,type,payload);
      }});
    if(controller.signal.aborted||!live(r)){
     observation?.finish({errorType:'LocalModelAbort',errorCode:'RUNTIME_TASK_STOPPED',providerDispatched:false});
     throw error('Task lease inactive',403);
    }
    const managed=modelProfile&&modelGatewayOrigins.has(new URL(url).origin);
    if(managed){
     headers['x-runtime-task-id']=r.contract.taskId;
     headers['x-runtime-session-id']=r.contract.sessionId;
     headers['x-runtime-request-id']=observation.requestId;
     if(r.contract.modelAttemptId)headers['x-runtime-attempt-id']=r.contract.modelAttemptId;
     if(hasTaskDeadline(r.contract))headers['x-runtime-deadline-ms']=String(r.contract.expiresAt);
    }
    // The managed Gateway enforces the forwarded deadline. A second timer here can
    // close the socket first and make the Gateway record an ordinary disconnect.
    upstreamSignal=modelProfile&&!managed?taskSignal(r.contract,controller):controller.signal;
    if(modelProfile)event(r,'model.forwarded',{model:modelProfile.model,requestId,
     maxTokens:outputLimit,
     ...(reasoning?.executionStage==='COMPACTION'?{executionStage:'COMPACTION',nativeMaxOutputTokens:reasoning.nativeMaxOutputTokens}:{}),
     publishedMaxTokens:modelProfile.maxTokens??null,managedGateway:!!managed});
    if(reservation)settlements.dispatch(reservation);
    const post=resume=>fetch(url,{method:'POST',headers:resume?{...headers,'X-Workflow-Resume':resume}:headers,
      body:request,signal:upstreamSignal,redirect:'error'});
    if(mcpRequest&&tenant.mcp.authMode==='native-runtime'){
     const prior=guard&&!diagnostic&&!workflow&&!calendar&&requestBody.method==='tools/call'
       && requestBody.params.name.startsWith('market_') && resourceLog.candidate(requestBody);
     if(prior && live(r)){
      const tool=requestBody.params.name;
      const verify={jsonrpc:'2.0',id:randomUUID(),method:'tools/call',params:{name:'analysis_diagnose',
        arguments:{traceId:prior.traceId,issue:'reuse'},_meta:{observed:{kind:'duplicate',rounds:prior.rounds,newEvidence:false}}}};
      const check=await exchangeMcp(verify,()=>fetch(url,{method:'POST',headers,body:JSON.stringify(verify),
        signal:upstreamSignal,redirect:'error'}),upstreamSignal,()=>live(r),()=>{});
      const review=JSON.parse(check.value.result.content[0].text);
      const original=review.receipts?.[0];
      if(review.verified===true && review.action==='REUSE_RESULT' && original?.traceId===prior.traceId &&
         original.rawSha256===prior.sha && original.tool===tool){
        event(r,'runtime.analysis.reuse',{tool,traceId:prior.traceId,rawSha256:prior.sha,upstreamDispatched:false});
        const info={status:'SKIPPED',reason:'UNCHANGED_RESULT',upstreamDispatched:false,action:review.action,
          original,explorationBudget:review.explorationBudget,verifiedSample:review.page,nextOffset:review.nextOffset,
          next:'No fresh request. Sample only. Use runtime_analysis_diagnose with the original traceId and offset for verified rows. Change the analysis or finish independent items.'};
        return send(res,200,{jsonrpc:'2.0',id:requestBody.id,result:{isError:false,
          _meta:{analysisReceipt:{traceId:original.traceId,rawSha256:original.rawSha256,
            parsedRows:original.parsedRows,tool,state:'SKIPPED'}},
          content:[{type:'text',text:JSON.stringify(info)}]}});
      }
      resourceLog.invalidate(requestBody);
     }
     const dispatch=workflow&&requestBody.method==='tools/call'&&requestBody.params.name==='execute_template'
       ?()=>executeWorkflow(post,upstreamSignal,()=>live(r)):post;
     awaitingTool=requestBody.method==='tools/call';
     const {status,value}=await exchangeMcp(requestBody,dispatch,upstreamSignal,()=>live(r),
      method=>event(r,'runtime.tool.reconnecting',{name:method,requestId:requestBody.id}));
     awaitingTool=false;
     if(!value){res.writeHead(status);return res.end();}
     if(requestBody.method==='tools/list'&&r.contract.engineType==='OPENCODE'){
      const tools=selectCatalog(value.result.tools,name=>diagnostic?name==='analysis_diagnose':calendar?calendarTools.includes(name)
       :r.contract.runtimeTools?.includes(name)&&workflow===templateWorkflowTools.includes(name));
      value.result.tools=tools;
      if(diagnostic && tools.length && req.headers['x-runtime-analysis-only']==='guard')guard=true;
      event(r,'runtime.tool.catalog',{name:diagnostic?'runtime_analysis':calendar?'system_calendar':workflow?'template_workflow':'runtime_resources',
       requestId:requestBody.id,size:tools.length,bytes:Buffer.byteLength(JSON.stringify(tools)),sha256:jsonHash(tools)});
     }
     if(requestBody.method==='tools/call'&&(requestBody.params.name==='web_download'||workflow&&requestBody.params.name==='get_dataset')&&!value.result.isError){
      const result=JSON.parse(value.result.content[0].text);value.result.content[0].text=JSON.stringify(await stageNativeDownload(join(cfg.workerRoot,r.workerId,'workspace'),result,{uid:workerRuntime(cfg).uid,workflow}));event(r,workflow?'template.workflow.delivered':'internet.download.completed',JSON.parse(value.result.content[0].text));
     }
     if(requestBody.method==='tools/call'&&requestBody.params.name==='execute_published_template'&&!value.result.isError){
      const result=JSON.parse(value.result.content[0].text);
      const staged=await stageNativeDownload(join(cfg.workerRoot,r.workerId,'workspace'),result,{uid:workerRuntime(cfg).uid,parquet:true});
      value.result.content[0].text=JSON.stringify({...staged,explorationBudget:result.explorationBudget});
      event(r,'template.query.delivered',staged);
     }
     if(requestBody.method==='tools/call'){
      const trace=value.result?._meta?.analysisReceipt;
      if(trace?.traceId && trace.tool===requestBody.params.name){
        if(guard){
          emptyPages.observe(requestBody,trace);
          if(value.result.isError)resourceLog.invalidate(requestBody);
          else resourceLog.observe(requestBody,trace);
          includeLookup(value.result,trace);
        }
        recent.unshift(trace);
        if(recent.length>96)visible.delete(recent.pop().traceId);
      }
      event(r,'runtime.tool.completed',{tool:requestBody.params.name,requestId:requestBody.id,isError:value.result?.isError??false,
        ...(trace?.traceId?{traceId:trace.traceId,rawSha256:trace.rawSha256,parsedRows:trace.parsedRows,javaState:trace.state,errorCode:trace.code,explorationBudget:trace.explorationBudget}:{})});
     }
     return send(res,status,value);
    }
    const upstream=managed?await requestModelGateway(url,{headers,body:request,signal:upstreamSignal}):await post();
    if(modelProfile&&upstream.ok&&r.contract.analysisMetadataPath){
     for(const trace of recent){
      if(!visible.has(trace.traceId)&&request.includes(trace.traceId)){
        visible.add(trace.traceId);
        event(r,'runtime.analysis.trace_observed',{traceId:trace.traceId,requestId,rawSha256:trace.rawSha256});
      }
     }
     const receipts=evidenceModelReceipts(requestBody);
     if(receipts.length)try{event(r,'model.request.evidence_observed',{requestId,requestSha256:jsonHash(requestBody),receipts});}catch{}
    }
    observation?.headers(managed?upstream.headers.get('x-request-id'):undefined,
     managed?upstream.headers.get('x-gateway-error-code'):undefined);
    res.writeHead(upstream.status,{'content-type':upstream.headers.get('content-type')??'application/json'});
    try{
     const write=async(chunk,terminal)=>{
      // Record completion only after Node writes the terminal frame to the downstream socket.
      const onWrite=terminal?failure=>{if(!failure)observation.forwarded(terminal);}:undefined;
      if(!res.write(chunk,onWrite))await once(res,'drain',{signal:upstreamSignal});
     };
     await forwardModelStream({source:upstream.body??[],observation,write,signal:upstreamSignal});
     observation?.finish({httpStatus:upstream.status,providerRequestId:upstream.headers.get('x-request-id')??upstream.headers.get('request-id')});res.end();
    }catch(e){observation?.finish({httpStatus:upstream.status,errorType:e.name??'UpstreamError',errorCode:modelFailure(e)});throw e;}
    }catch(e){
     observation?.finish({errorType:e.name??'UpstreamError',errorCode:modelFailure(e),
      ...(reservation?.item.phase==='ADMITTING'?{providerDispatched:false}:{})});
     throw e;
    }finally{
     if(reservation){settlements.abandon(reservation);flushSettlements();}
    }
   }finally{res.off('close',close);calls.get(r.workerId).delete(controller);}
  }catch(e){
   observation?.finish({errorType:e.name??'UpstreamError',errorCode:modelFailure(e)});
   if(!res.headersSent&&mcpRequest&&requestBody?.method==='tools/call'){
    const code=[401,403,409].includes(e.status)?'RUNTIME_AUTHORIZATION_REJECTED':awaitingTool?'RUNTIME_TOOL_OUTCOME_UNKNOWN':/integrity|hash/i.test(e.message)?'DOWNLOAD_INTEGRITY_MISMATCH':/symlink|path changed/i.test(e.message)?'DOWNLOAD_PATH_REJECTED':/byte budget/i.test(e.message)?'DOWNLOAD_RESOURCE_LIMIT':'RUNTIME_TOOL_UNAVAILABLE';
    event(r,'runtime.tool.failed',{tool:requestBody.params?.name,requestId:requestBody.id,code,isError:true});
    send(res,e.status??200,{jsonrpc:'2.0',id:requestBody.id,result:{isError:true,content:[{type:'text',text:JSON.stringify({status:'ERROR',errorCode:code,guidance:code==='RUNTIME_TOOL_OUTCOME_UNKNOWN'?'Execution may have completed. Check the existing receipt before any new invocation.':'No verified file was delivered by this call. Inspect authorization or resource limits and choose a currently authorized alternative.'})}]}});
   }else if(!res.headersSent)send(res,e.status??502,{code:e.status?'BROKER_DENIED':'UPSTREAM_UNAVAILABLE'});else res.destroy();
  }finally{releaseStudio?.();if(ownsValidation)validatingNode=false;}
 });
 if(existsSync(path))unlinkSync(path);await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(path,resolve);});const runtime=workerRuntime(cfg),uid=runtime.supervisorUid??runtime.uid;chownSync(path,uid,uid);chmodSync(path,0o600);brokers.set(r.workerId,server);
}
async function allocate(r){
 const dir=join(cfg.stateRoot,'workers',r.workerId),tenant=cfg.tenants[r.contract.tenantId];
 const disclosedSkillFiles=[];
 let stage='start';
 const phase=(name)=>event(r,'runtime.phase',{phase:name});
 try{
  r.workerState='STARTING';save(r);event(r,'worker.starting');phase('ALLOCATION_STARTED');
  stage='model_binding';
  if(r.contract.runtimeModel&&!r.contract.publishedAnalysisProgram){r.modelConnection=await resolveRuntimeModel(r.contract,tenant.runtimeModelAuthority,runtimeGrant(r));if(r.revoked)throw Error('Allocation revoked');save(r);event(r,'model.bound',{model:r.contract.runtimeModel.logicalName,providerModel:r.modelConnection.model});}
  const profile=r.modelConnection??cfg.modelProfiles[r.contract.modelProfile]??{};
  if(r.contract.analysisMetadataPath||r.contract.engineType==='OPENCODE')r.modelRouteSha256=observationModelRoute(profile);
  if(r.contract.engineType==='OPENCODE' && tenant.openCodeModelDiscovery==='litellm'
     && modelGatewayOrigins.has(new URL(profile.baseUrl).origin)){
   stage='model_discovery';
   r.modelDirectory=await discoverTaskModel(profile,modelGatewayOrigins);
   if(!live(r))throw error('Task lease inactive',403);
  }
  const discovered=r.modelDirectory?.data[0].model_info;
  const contextWindow=profile.contextWindow??discovered?.max_input_tokens;
  const maxOutputTokens=profile.maxTokens>0?profile.maxTokens:discovered?.max_output_tokens;
  const modelLimits={...(contextWindow?{contextWindow}:{}),
   ...(maxOutputTokens?{maxOutputTokens}:{}),
   ...(profile.imageInput===true?{imageInput:true}:{})};
  const modelOptions=Object.keys(modelLimits).length?{modelLimits}:{};
  if(executor){
   const composableReport=r.contract.composableReport===true;
   let workspacePackages;
   if(nativeSkillTransport(r.contract,tenant)){
    stage='skills_and_assets';
    const {staged,entries}=partitionSkills(await authorizedPackages(r,tenant));
    workspacePackages=staged;
    if(entries.size){
     r.skillPins=skillPins(entries);
     for(const {skill,skillId,version} of entries.values())event(r,'skills.discovered',{
      skillId,version,bytes:skill.resources[0].size,sha256:skill.resources[0].digest.slice(7),
      name:skill.frontmatter.name,discovery:'OPENCODE_MCP_SKILLS',digest:skill.resources[0].digest});
    }
   }
   stage='worker_allocation';
   if(!live(r))throw Error('Allocation revoked');r.provisioningAttempted=true;save(r);
   const created=await executor.create(grant(r),{workerId:r.workerId,resourceProfile:'standard',apiToken:r.apiToken,brokerToken:r.brokerToken,editTool:r.editTool,
    ...(r.skillPins?{openCodeMcpSkills:true}:{}),
    ...(r.modelRouteSha256?{modelRouteSha256:r.modelRouteSha256}:{}),...modelOptions});
   r.containerId=created.Id;r.resourceEnforced=created.resources.enforced;save(r);
   phase('CONTAINER_ALLOCATED');
   if(r.contract.s3){
    stage='workspace_inputs';
    const controller=new AbortController();if(!calls.has(r.workerId))calls.set(r.workerId,new Set());calls.get(r.workerId).add(controller);
    try{
     const files=await prepareS3Inputs(join(cfg.workerRoot,r.workerId,'workspace'),r.contract,r.s3Inputs,cfg.s3,{signal:taskSignal(r.contract,controller),uid:workerRuntime(cfg).uid});
     if(r.contract.nodeArtifactContract)r.nodeValidationInputs=files.map(({path,sha256,size})=>({path,sha256,size}));
     r.codingDeliveryInputDigests=[...new Set(files.map(file=>file.sha256))];
     if(composableReport&&files.filter(file=>/^input\/data\/\d+\/data-supply-manifest\.json$/.test(file.path)).length!==1)
      throw Error('Composable report requires exactly one frozen data supply Catalog');
    }
    finally{calls.get(r.workerId).delete(controller);}
    delete r.s3Inputs;save(r);event(r,'s3.inputs.verified',{snapshotVersion:r.contract.deliveryBinding.inputSnapshotVersion});
   }
   if(workerRuntime(cfg).python&&!r.contract.publishedAnalysisProgram){
    stage='skills_and_assets';
    const {types,rules}=partialDeliveryPolicy(r.contract);
    if(types&&!r.contract.resumeCodingSession&&!r.contract.continueCodingSession)
     r.codingDeliveryBaseline=await codingDeliveryInventory(join(cfg.workerRoot,r.workerId,'workspace'),types,
      {outputByExtension:rules?.some(rule=>rule.directory==='output'),
       outputRule:rules?.find(rule=>rule.directory==='output'&&Number.isInteger(rule.maxCount))});
    if(r.contract.resumeCodingSession||r.contract.continueCodingSession){
     stage='coding_recovery';
     const continuation=r.contract.continueCodingSession;
     const previous=records.get(continuation??r.contract.resumeCodingSession);
     if((!previous&&!r.contract.siloRecoverySha256)
        ||(previous&&!continuation&&(!previous.revoked||previous.delivery||previous.sealProgress)))
      throw error('Previous Coding session cannot be resumed',409);
     if(continuation&&previous&&previous.continuationChild!==r.contract.taskId)
      throw error('Previous Coding turn is not linked to this continuation',409);
     const stopped=previous?{...previous,stopProof:await executor.revoke(grant(previous))}:null;
     let recovery;
     try {
      if(r.contract.siloRecoverySha256){
       const controller=new AbortController();
       if(!calls.has(r.workerId))calls.set(r.workerId,new Set());
       calls.get(r.workerId).add(controller);
       try{
        recovery=await stageSiloRecovery(cfg.workerRoot,stopped,r,workerRuntime(cfg).uid,cfg.s3,
         {signal:AbortSignal.any([taskSignal(r.contract,controller),AbortSignal.timeout(120000)])});
       }finally{
        calls.get(r.workerId).delete(controller);
        delete r.siloRecovery;
        save(r);
       }
      }else recovery=await stageCodingRecovery(cfg.workerRoot,stopped,r,workerRuntime(cfg).uid);
     } catch(failure) {
      if(r.contract.engineType==='OPENCODE')throw checkpointUnavailable();
      throw failure;
     }
     if(r.contract.codingDeliveryTypes||r.contract.openCodeReportRecovery){
      if(continuation)r.codingDeliveryBaseline=await codingDeliveryInventory(join(cfg.workerRoot,r.workerId,'workspace'),types,
       {outputByExtension:rules?.some(rule=>rule.directory==='output'),
        outputRule:rules?.find(rule=>rule.directory==='output'&&Number.isInteger(rule.maxCount))});
      else {
       if(!Array.isArray(previous.codingDeliveryBaseline))throw error('Original frozen Coding delivery baseline unavailable',409);
       r.codingDeliveryBaseline=previous.codingDeliveryBaseline;
      }
     }
     r.codingRecovery=recovery;save(r);event(r,'native.coding.recovery.prepared',recovery);
     stage='skills_and_assets';
    }
    if(r.contract.resumeArtifactSession){
     const previous=records.get(r.contract.resumeArtifactSession);
     if(previous)refreshRevocation(previous);
     const count=await restoreNodeDraft(cfg.workerRoot,previous,r,workerRuntime(cfg).uid);
     event(r,'native.node.validation',{status:count?'DRAFT_RESTORED':'DRAFT_UNAVAILABLE',restoredFiles:count});
    }
    let packages=[];
    if(!isInterpretationPlanning(r.contract)&&tenant.mcp?.authMode==='native-runtime'){
     packages=workspacePackages??await authorizedPackages(r,tenant);
    }
    const analysisFramework=process.env.CLINE_ANALYSIS_FRAMEWORK==='1'&&isNativeAnalysis(r.contract);
    r.nativeSkillIndex=await stageNativeSkills(join(cfg.workerRoot,r.workerId,'workspace'),packages,(type,payload)=>{
     event(r,type,payload);
     if(isNativeAnalysis(r.contract)&&type==='skills.discovered'){
      for(const file of payload.files)disclosedSkillFiles.push({path:`.agents/skills/${payload.name}/${file.path}`,sha256:file.stagedSha256,size:file.size});
     }
    },{engineType:r.contract.engineType,nativeTaskKind:r.contract.nativeTaskKind,composableReport,chartOutputMode:r.contract.chartOutputMode,
       nativeCoding:isNativeCoding(r.contract)&&!r.contract.chartOutputMode,
     analysisFramework});
    r.skillExposure={
     businessSkillsStaged:r.nativeSkillIndex.filter(s=>s.source==='agent').length+Object.keys(r.skillPins??{}).length,
     mcpSkillReads:0,
     analysisConfigsStaged:disclosedSkillFiles.filter(f=>/\/analysis\.json$/.test(f.path)).length,
     reportOutputMode:r.contract.chartOutputMode??'UNSPECIFIED'
    };
    if(isNativeCoding(r.contract)){
     r.codingSkillIndex=await nativeCodingSkillIndex(join(cfg.workerRoot,r.workerId,'workspace'),r.nativeSkillIndex);
     for(const skill of r.codingSkillIndex.filter(skill=>skill.source==='project'))
      event(r,'skills.discovered',{name:skill.name,source:skill.source,path:skill.path,discovery:'WORKSPACE_FRONTMATTER'});
    }
    if(cfg.frontendHub)await stageFrontendTransport(join(cfg.workerRoot,r.workerId,'workspace'),r.brokerToken,workerRuntime(cfg).uid);
    save(r);
   }
   phase('WORKSPACE_READY');
   stage='worker_launch';await broker(r,join(bridgeRoot(r),'broker.sock'));
   if(r.revoked)throw Error('Allocation revoked');await executor.start(grant(r),r.workerId);
  }else{
  for(const name of ['workspace','state','bridge']){mkdirSync(join(dir,name),{recursive:true,mode:0o700});chownSync(join(dir,name),1000,1000);}
  templateFiles(tenant.workspaces[r.contract.workspaceRef]);cpSync(tenant.workspaces[r.contract.workspaceRef],join(dir,'workspace'),{recursive:true,dereference:false});templateFiles(join(dir,'workspace'),p=>chownSync(p,1000,1000));
  // Template ownership is prepared by the deployment owner; no host path comes from a client.
  const privateConfig={operationContext:!!cfg.operations,sourceRoot:'/opt/runtime-os/cline/runtime',distDir:'/opt/runtime-os/cline/runtime',stateDir:'/var/lib/runtime-os/coding-node',socketPath:'/run/runtime-os/coding-node/bridge/worker.sock',apiToken:r.apiToken,apiKey:r.brokerToken,model:profile.model,baseUrl:'http://127.0.0.1:18329/model/v1',workspaces:{project:'/workspace'},toolPermissions:r.contract.toolPermissions,
   ...(modelOptions.modelLimits?{modelOptions:modelLimits}:{}),
   ...(tenant.mcp?{mcpServers:{tenant_data:{type:'streamableHttp',url:'http://127.0.0.1:18329/mcp',headers:{Authorization:'Bearer '+r.brokerToken},disabled:false,autoApprove:[]}}}:{})};
  const configFile=join(dir,'config.json');writeFileSync(configFile,JSON.stringify(privateConfig),{mode:0o600});chownSync(configFile,1000,1000);
  await broker(r,join(dir,'bridge/broker.sock'));
  const index=r.slot;
  const spec=workerContainerSpec({image:cfg.workerImage,root:join(cfg.hostStateRoot,'workers',r.workerId),workerId:r.workerId,sessionId:r.contract.sessionId,tenantId:r.contract.tenantId,memoryBytes:cfg.memoryBytes??3221225472,cpuSet:cfg.cpuSets[index%cfg.cpuSets.length]});
  if(r.revoked)throw Error('Allocation revoked');r.provisioningAttempted=true;save(r);r.containerId=await docker.create('cline-p3-'+r.workerId,spec);save(r);if(r.revoked)throw Error('Allocation revoked');await docker.call('POST','/containers/'+r.containerId+'/start');
  }
  phase('CONTAINER_STARTED');
  stage='worker_api_ready';
  for(let n=0;n<180;n++){
   if(r.revoked)throw Error('Allocation revoked');
   try{await workerJSON(r,'/health/ready');break;}
   catch(failure){
    const worker=await (executor?executor.inspect(grant(r),r.workerId):docker.inspect(r.containerId)).catch(()=>null);
    if(['exited','dead'].includes(worker?.State?.Status))
     throw Object.assign(Error('Worker exited before API readiness'),{executorCode:'WORKER_EXITED_BEFORE_READY',exitCode:worker.State.ExitCode});
    if(n===179)throw Object.assign(Error('Worker API startup deadline'),{status:failure.status});
    await delay(500);
   }
  }
  phase('WORKER_API_READY');
  stage='native_session';
  const created=await workerJSON(r,'/v1/sessions','POST',{workspaceRef:'project',editTool:r.editTool,
   ...(r.contract.codingDeliveryTypes?{codingDeliveryBaseline:r.codingDeliveryBaseline,codingDeliveryInputDigests:r.codingDeliveryInputDigests}:{}),
   ...(r.codingRecovery?{resumeNativeTaskId:r.codingRecovery.nativeTaskId,
    priorHostSessionId:r.codingRecovery.priorHostSessionId,
    ...(r.codingRecovery.mode==='USER_CONTINUATION'?{userContinuation:true}:{}),
    ...(r.codingRecovery.completedTurn?{recoveredCompletion:r.codingRecovery.completedTurn}:{})}:{}),
   ...(disclosedSkillFiles.length?{disclosedSkillFiles}:{})});r.nativeSessionId=created.data.sessionId;save(r);
  for(let n=0;n<200;n++){if(r.revoked)throw Error('Allocation revoked');const state=(await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status')).data;if(state.status==='idle'||r.codingRecovery?.mode==='COMPLETED_TURN'&&state.status==='turn_completed')break;if(state.status==='failed'||n===199)throw Error('Native startup failed');await delay(500);}
  if(cfg.operations){const native=(await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status')).data;r.nativeEpoch=native.epoch;await operation(r,'/session',{epoch:native.epoch});r.operationSession=true;}
  if(r.revoked)throw Error('Allocation revoked');r.workerState='READY';r.taskState='READY';save(r);event(r,'worker.ready',{containerId:r.containerId});
  phase('SESSION_READY');
 }catch(e){
  const status=e?.status;
  r.startFailure={stage,...(Number.isInteger(status)&&status>=400&&status<=599?{httpStatus:status}:{}),
   ...(e?.protocolCode==='NATIVE_CHECKPOINT_UNAVAILABLE'?{code:e.protocolCode}:
    ['WORKER_IMAGE_MISSING','WORKER_MOUNT_SOURCE_MISSING','WORKER_EXITED_BEFORE_READY'].includes(e?.executorCode)?{code:e.executorCode}:{}),
   ...(Number.isInteger(e?.exitCode)?{exitCode:e.exitCode}:{})};
  r.revoked=true;r.workerState='START_FAILED';r.taskState='FAILED';
  event(r,'worker.start_failed',{reason:'Worker provisioning or native startup failed',...r.startFailure});
  // Expose the terminal startup state even if the process exits during cleanup.
  save(r);
  if(r.containerId||executor&&(r.provisioningAttempted||r.contract.s3))try{r.stopProof=await cancelWorker(r);}catch{r.workerState='RECOVERABLE';r.taskState='UNKNOWN';}
  save(r);brokers.get(r.workerId)?.close();
 }
}
const server=http.createServer(async(req,res)=>{
 try{
  const path=new URL(req.url,'http://control').pathname;
  if(path==='/health/live'){
   for(const r of records.values())refreshRevocation(r);const active=[...records.values()].filter(holdsCapacity);
   const settling=[...records.values()].filter(r=>r.contract.s3&&r.provisioningAttempted&&!r.revoked&&!r.acceptance).length;
   let memoryBytes=0,cpuTimeNanos=0,available=!!executor;
   if(executor)for(const r of active)try{const m=await executor.metrics(grant(r),r.workerId);if(!Number.isSafeInteger(m.memoryBytes)||!Number.isSafeInteger(m.cpuTimeNanos)){available=false;continue;}memoryBytes+=m.memoryBytes;cpuTimeNanos+=m.cpuTimeNanos;}catch{available=false;}
   return send(res,200,{live:true,engine:'cline-standalone',version:'4.1.28',legacySdkWorker:false,protocolVersion:1,capabilities:['native-s3-v2','message-receipts-v1'],releaseVersion:'1.0.0',enterpriseAcceptance:false,capacity:{maxWorkers:cfg.maxWorkers,activeWorkers:active.length,settling,draining:draining(),...(admission?{admission:admission.snapshot(active)}:{})},gatewayMemoryBytes:process.memoryUsage().rss,workerMemoryBytes:available?memoryBytes:null,workerCpuTimeNanos:available?cpuTimeNanos:null});
  }
  const issuerGrant=(req.headers.authorization??'').replace(/^Bearer /,'');
  const c=granted(req,issuerGrant),tenant=Object.hasOwn(cfg.tenants,c.tenantId)?cfg.tenants[c.tenantId]:undefined;if(!tenant||!tenantAllowsTaskOwner(tenant,c)||!Object.hasOwn(tenant.workspaces,c.workspaceRef)||!(c.runtimeModel?typeof tenant.runtimeModelAuthority==='string':tenant.models.includes(c.modelProfile))||!c.dataPermissions.every(x=>tenant.datasets.includes(x))||!c.toolPermissions.every(x=>tenant.tools.includes(x)||studioMcpPermission(c,tenant,x)||publishedTemplatePermission(c,tenant,x)))throw error('Task policy not granted',403);
  if(path==='/v1/sessions'&&req.method==='POST'){
   if(c.engineType==='OPENCODE'&&(!executor||cfg.enableOpenCode!==true))
    throw error('The OpenCode Worker transport is unavailable on this Native node',503);
   const b=await body(req,c.siloRecoverySha256?8*1024*1024:undefined),key=req.headers['idempotency-key'];if(!key||Object.keys(b).some(k=>!['editTool',...(c.s3?['inputs']:[]),...(c.siloRecoverySha256?['recoveryCheckpoint']:[])].includes(k))||b.editTool&&!['editor','apply_patch'].includes(b.editTool))throw error('Invalid create request');
   if((isNativeAnalysis(c)||isInterpretationPlanning(c))&&!executor)throw error('Analysis requires a restricted Native Executor',409);
   if((c.analysisModelBudget||c.codingModelBudget)&&typeof tenant.runtimeModelAuthority!=='string')throw error('Native task budget requires Runtime model admission',403);
   if(c.s3)validateS3Inputs(c,b.inputs,cfg.s3);
   if(c.siloRecoverySha256&&process.env.OPENCODE_PRIVATE_CHECKPOINTS!=='true')throw checkpointUnavailable();
   const recovery=c.siloRecoverySha256?validateSiloRecovery(b.recoveryCheckpoint,c,cfg.s3):null;
   if(c.continuationInputSha256&&jsonHash(b.inputs.toSorted((a,b)=>a.path<b.path?-1:a.path>b.path?1:0)
      .map(({path,size,sha256})=>({path,size,sha256})))!==c.continuationInputSha256)
    throw error('Continuation input content does not match its authorized inventory',403);
   if(expired(c))throw error('Task identity expired',401);
   const requestedEditTool=b.editTool??'editor';
   let r=records.get(c.sessionId);
   if(r){
    authorizeSession(c,r);
    if(r.createKey!==key||(r.requestedEditTool??r.editTool)!==requestedEditTool)throw error('Create conflict',409);
    return send(res,200,publicState(r));
   }
   if(draining())return send(res,429,{code:'NATIVE_CAPACITY_FULL'});
   for(const r of records.values())refreshRevocation(r);
   const active=[...records.values()].filter(holdsCapacity);
   const allowed=admission?admission.admit(active,c,b.inputs)
    :active.length<cfg.maxWorkers&&active.filter(x=>x.contract.tenantId===c.tenantId).length<cfg.maxPerTenant;
   if(!allowed)return send(res,429,{code:'NATIVE_CAPACITY_FULL'});
   const slot=Array.from({length:cfg.maxWorkers},(_,i)=>i).find(i=>!active.some(x=>x.slot===i));
   if(c.continueCodingSession){
    const previous=records.get(c.continueCodingSession);
    if(!previous){
     if(!recovery?.portable)throw checkpointUnavailable();
     if([...records.values()].some(item=>item.contract.continueCodingSession===c.continueCodingSession
       &&item.contract.tenantId===c.tenantId&&item.contract.userId===c.userId
       &&item.contract.deliveryBinding?.runId===c.deliveryBinding.runId
       &&(item.contract.taskId!==c.openCodeDialogReplacesTask||!item.revoked
        ||item.workerState!=='STOPPED'||item.stopProof?.allocationFenced!==true)))
      throw error('Continuation already has a child Session',409);
    }else{
     if(previous.contract.tenantId!==c.tenantId||previous.contract.userId!==c.userId
         ||previous.contract.deliveryBinding?.runId!==c.deliveryBinding?.runId
         ||previous.contract.continuationInputSha256!==c.continuationInputSha256
         ||previous.workerState!=='STOPPED'||previous.stopProof?.running!==false)
      throw error('Completed continuation parent unavailable',409);
     if(previous.continuationChild&&previous.continuationChild!==c.taskId){
      const children=[...records.values()].filter(item=>item.contract.taskId===previous.continuationChild
       && item.contract.continueCodingSession===previous.contract.sessionId
       && item.contract.tenantId===c.tenantId && item.contract.userId===c.userId);
      if(!children.length||children.some(child=>!replacesStoppedDialogChild(previous,child,c)))
       throw error('Continuation already has a child Session',409);
     }
     previous.continuationChild=c.taskId;save(previous);
    }
   }
   const editTool=b.editTool===undefined&&cfg.nativePlanningUsePatch===true&&isInterpretationPlanning(c)
    &&c.toolPermissions.includes('apply_patch')?'apply_patch':requestedEditTool;
   r={contract:c,contractHash:contractHash(c),workerId:randomUUID(),slot,workerState:'CREATED',taskState:'CREATED',revoked:false,createKey:key,editTool,requestedEditTool,apiToken:randomBytes(32).toString('hex'),brokerToken:randomBytes(32).toString('hex'),...(c.runtimeModel||tenant.mcp?.authMode==='native-runtime'?{issuerGrant}:{}),...(c.s3?{s3Inputs:b.inputs}: {}),...(c.siloRecoverySha256?{siloRecovery:b.recoveryCheckpoint}:{})};
   mkdirSync(join(cfg.stateRoot,'workers',r.workerId),{recursive:true,mode:0o700});records.set(c.sessionId,r);save(r);event(r,'worker.created');send(res,201,publicState(r));void allocate(r);return;
  }
  const parts=path.split('/').filter(Boolean);let r;
  if(parts[0]==='v1'&&parts[1]==='sessions'){if(parts[2]!==c.sessionId)throw error('Session not found',404);const observe=req.method==='GET'&&(parts.length===3||['status','operations',...(c.s3?['events','artifacts','receipts','executions','observations','partial-artifacts','recovery-checkpoint']:[])].includes(parts[3]));r=authorizeSession(c,records.get(parts[2]),observe||req.method==='POST'&&['cancel','revoke','reconcile',...(c.s3?['execution-content','partial-content','recovery-checkpoint-content']:[])].includes(parts[3]));}
  else if(parts[0]==='v1'&&parts[1]==='permissions')r=authorizeSession(c,records.get(c.sessionId));else throw error('Route not found',404);
  if(parts[3]==='questions'&&(!r.contract.openCodeQuestions||parts.length!==4||!['GET','POST'].includes(req.method)))
   throw error('Route not found',404);
  if(r.contract.s3&&parts[3]==='status'&&req.method==='GET')refreshRevocation(r);
  if(r.contract.s3&&parts.length===4&&
     (parts[3]==='recovery-checkpoint'&&req.method==='GET'||parts[3]==='recovery-checkpoint-content'&&req.method==='POST')){
   if(process.env.OPENCODE_PRIVATE_CHECKPOINTS!=='true')throw error('Route not found',404);
   if(r.contract.engineType!=='OPENCODE'||r.workerState!=='STOPPED'||r.stopProof?.running!==false)
    throw error('Stopped OpenCode Worker required',409);
   const privateRoot=join(cfg.stateRoot,'workers',r.workerId);
   if(parts[3]==='recovery-checkpoint'){
    if(!r.openCodeCheckpoint){
     if(!checkpointCaptures.has(r.workerId)){
      const capture=(async()=>{
       if(r.stopProof.allocationFenced!==true&&!r.checkpointStopProof){
        if(!executor)throw error('Checkpoint allocation fence is unavailable',409);
        const proof=await executor.revoke(grant(r));
        if(proof.running!==false||proof.allocationFenced!==true||proof.containerId!==r.containerId)
         throw error('Checkpoint allocation fence differs',409);
        checkpoint(r,{checkpointStopProof:proof});
       }
       const metadata=await captureStoppedOpenCodeCheckpoint(cfg.workerRoot,privateRoot,r);
       checkpoint(r,{openCodeCheckpoint:metadata});
      })().finally(()=>checkpointCaptures.delete(r.workerId));
      checkpointCaptures.set(r.workerId,capture);
     }
     await checkpointCaptures.get(r.workerId);
    }
    verifyStoppedCheckpoint(r);
    const portable=r.contract.continuationInputSha256&&r.modelRouteSha256&&r.nativeSessionId
     ?{tenantId:r.contract.tenantId,userId:r.contract.userId,runId:r.contract.deliveryBinding.runId,
       hostSessionId:r.nativeSessionId,inputSha256:r.contract.continuationInputSha256,modelRouteSha256:r.modelRouteSha256}
     :null;
    return send(res,200,{...r.openCodeCheckpoint,...(portable?{portable}:{})});
   }
   verifyStoppedCheckpoint(r);
   if(!r.openCodeCheckpoint)throw error('No frozen OpenCode checkpoint',409);
   const input=await body(req);
   if(input?.sha256!==r.openCodeCheckpoint.sha256)throw error('Checkpoint hash differs',409);
   return send(res,200,await readStoppedOpenCodeCheckpointChunk(privateRoot,r.openCodeCheckpoint,input.index,input.offset));
  }

  if(r.contract.s3&&parts.length===4&&parts[3]==='live-deliverables'&&req.method==='GET'){
   if(r.contract.engineType!=='OPENCODE'||!live(r)||!r.nativeSessionId)
    return send(res,200,{sessionId:r.contract.sessionId,artifacts:[]});
   const {rules,types}=partialDeliveryPolicy(r.contract);
   const stages=new URL(req.url,'http://control').searchParams.get('stage')==='true';
   const journalStages=stages&&types?.includes('SOURCE');
   const root=join(cfg.workerRoot,r.workerId);
   const artifacts=types&&Array.isArray(r.codingDeliveryBaseline)&&Array.isArray(r.codingDeliveryInputDigests)
    ?await partialDelivery(join(root,'workspace'),types,r.codingDeliveryBaseline,r.codingDeliveryInputDigests,
       journalStages?observationJournal(r).readAfter():[],
       journalStages?executionRecords({dir:join(root,'state',r.nativeSessionId)}):[],rules,{preview:true,staging:stages}):[];
   return send(res,200,{sessionId:r.contract.sessionId,artifacts:live(r)?artifacts:[]});
  }
  if(r?.contract.s3&&parts.length===4&&
      (parts[3]==='partial-artifacts'&&req.method==='GET'||parts[3]==='partial-content'&&req.method==='POST')){
   refreshRevocation(r);
   const proof=r.stopProof;
   if(!r.revoked||r.workerState!=='STOPPED'||proof?.running!==false||proof.allocationFenced!==true||
       !r.containerId||proof.containerId!==r.containerId||r.acceptance||!r.nativeSessionId)
    throw error('Abnormal delivery requires the fenced original Worker to be stopped',409);
   const root=join(cfg.workerRoot,r.workerId),workspace=join(root,'workspace');
   if(parts[3]==='partial-artifacts'){
    const {rules,types}=partialDeliveryPolicy(r.contract);
    if(!r.partialArtifacts&&types&&Array.isArray(r.codingDeliveryBaseline)&&Array.isArray(r.codingDeliveryInputDigests)){
     const records=executionRecords({dir:join(root,'state',r.nativeSessionId)});
     const inventory=await partialDelivery(workspace,types,r.codingDeliveryBaseline,r.codingDeliveryInputDigests,
       observationJournal(r).readAfter(),records,rules);
     try{await spoolStoppedArtifacts(workspace,join(cfg.stateRoot,'workers',r.workerId),inventory);}
     catch(failure){event(r,'artifact.spool.unavailable',{reason:failure.code??'ARCHIVE_SPOOL_FAILED'});}
     checkpoint(r,{partialArtifacts:inventory});
    }
    return send(res,200,{sessionId:r.contract.sessionId,workerId:r.workerId,containerId:r.containerId,artifacts:r.partialArtifacts??[]});
   }
   const input=await body(req);
   const file=r.partialArtifacts?.find(item=>item.path===input?.path);
   if(!file)throw error('Artifact is outside the stopped inventory',404);
   const bytes=await readStoppedArtifact(workspace,join(cfg.stateRoot,'workers',r.workerId),file);
   return send(res,200,{path:file.path,data:bytes.toString('base64')});
  }
  if(r?.contract.s3&&parts[3]==='observations'&&req.method==='GET'){
   const url=new URL(req.url,'http://control'),after=url.searchParams.get('afterEventId')??'0',limit=Number(url.searchParams.get('limit')??128);
   if(!/^\d+$/.test(after)||!Number.isSafeInteger(limit)||limit<1||limit>256)throw error('Invalid event cursor');
   const {events,hasMore}=r.nativeSessionId?observationJournal(r).page(after,limit):{events:[],hasMore:false};
   return send(res,200,{events,nextEventId:events.at(-1)?.eventId??after,hasMore});
  }
  if(r?.contract.s3&&r.nativeSessionId&&parts[3]==='executions'&&req.method==='GET'){
   return send(res,200,{executions:executionRecords({dir:join(cfg.workerRoot,r.workerId,'state',r.nativeSessionId)})});
  }
  if(r?.contract.s3&&r.nativeSessionId&&parts[3]==='execution-content'&&req.method==='POST'){
   const request=await body(req);if(Object.keys(request).some(key=>!['recordId','stream','path','offset','limit'].includes(key)))throw error('Invalid execution content request');
   try{return send(res,200,executionContent({dir:join(cfg.workerRoot,r.workerId,'state',r.nativeSessionId)},request));}
   catch{throw error('Execution evidence unavailable or outside the task',404);}
  }
  if(r?.contract.s3&&parts[3]==='receipts'&&req.method==='GET'){
   const url=new URL(req.url,'http://control'),after=url.searchParams.get('afterEventId')??'0',limit=Number(url.searchParams.get('limit')??128);
   if(!/^\d+$/.test(after)||!Number.isSafeInteger(limit)||limit<1||limit>256)throw error('Invalid receipt cursor');
   const {events,hasMore}=providerJournal(r).page(after,limit);
   return send(res,200,{events,nextEventId:events.at(-1)?.eventId??after,hasMore});
  }
  if(parts[1]==='sessions'&&parts.length===3&&req.method==='GET')return send(res,200,publicState(r));
  if(parts[3]==='operations'&&req.method==='GET')return send(res,200,await operation(r,'/list'));
  if(parts[3]==='reconcile'&&req.method==='POST'){await reconcileRemote(r,r.revoked);return send(res,200,publicState(r));}
  if(parts[3]==='status'&&req.method==='GET'&&r.sealProgress)return send(res,200,publicState(r));
  if(parts[3]==='status'&&req.method==='GET'&&!r.nativeSessionId)return send(res,200,publicState(r));
  if(r.contract.s3&&r.workerState==='STOPPED'&&req.method==='GET'){
   if(parts[3]==='status'||parts.length===3)return send(res,200,publicState(r));
   if(parts[3]==='artifacts')return send(res,200,{artifacts:r.delivery?.artifacts??[],acceptance:r.acceptance??null});
   if(parts[3]==='events'){
    const journal=observationJournal(r);
    res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-store'});
    for(const e of journal.readAfter(req.headers['last-event-id']??'0')){
     if(res.destroyed)return;
     if(!res.write(`id: ${e.eventId}\nevent: ${e.eventType}\ndata: ${JSON.stringify(e)}\n\n`)){
      const disconnected=new AbortController();
      const close=()=>disconnected.abort();
      res.once('close',close);
      try{await once(res,'drain',{signal:disconnected.signal});}
      catch(e){if(!disconnected.signal.aborted)throw e;return;}
      finally{res.off('close',close);}
     }
    }
    res.end();return;
   }
  }
  if(parts[3]==='status'&&req.method==='GET'&&r.revoked)return send(res,200,publicState(r));
  if(parts[1]==='sessions'&&parts.length===4&&parts[3]==='plan-checkpoint-content'&&req.method==='GET'){
   if(!r.contract.s3||!isInterpretationPlanning(r.contract))throw error('Route not found',404);
   if(!live(r)||r.sealProgress||r.delivery||!r.planCheckpoint)throw error('Planning checkpoint unavailable',409);
   return send(res,200,r.planCheckpoint);
  }
  if(['cancel','revoke'].includes(parts[3])&&req.method==='POST'){if(r.acceptance)throw error('Runtime validation is already final',409);send(res,202,{workerState:'STOPPING',remoteStopConfirmed:false});void stop(r,parts[3]);return;}
  const planningPreview=r.contract.s3&&(isInterpretationPlanning(r.contract)||r.contract.nodeArtifactContract)&&parts[3]==='delivery-preview';
  const planningCheckpoint=r.contract.s3&&isInterpretationPlanning(r.contract)
   &&parts[1]==='sessions'&&parts.length===4&&parts[3]==='plan-checkpoint';
  if(r.contract.s3&&(planningPreview||planningCheckpoint||['delivery','upload','acceptance'].includes(parts[3]))&&req.method==='POST'){
   if(!live(r)&&!(r.workerState==='STOPPED'&&!r.revoked&&!expired(r.contract)))throw error('Task lease inactive',403);
   const b=await body(req);
   if(r.s3Busy)throw error('Delivery operation in progress',409);
   r.s3Busy=true;
   try{
    if(planningCheckpoint){
     if(!b||Object.keys(b).sort().join(',')!=='deliveryVersion,epoch,roundId,sha256'
        ||typeof b.deliveryVersion!=='string'||!/^[A-Za-z0-9_-]{1,96}$/.test(b.deliveryVersion)
        ||typeof b.sha256!=='string'||!/^[a-f0-9]{64}$/.test(b.sha256)
        ||typeof b.epoch!=='string'||typeof b.roundId!=='string')
      throw error('Invalid planning checkpoint request');
     if(!live(r)||!r.nativeSessionId||r.sealProgress||r.delivery||r.acceptance)
      throw error('Planning checkpoint unavailable',409);
     const session='/v1/sessions/'+r.nativeSessionId, submitted=r.planSubmissionTurn;
     const {data:before}=await workerJSON(r,session+'/status');
     if(before.status!=='turn_completed'||!matchesSubmittedTurn(submitted,before)
        ||b.roundId!==before.taskId||b.epoch!==before.epoch||b.sha256!==r.planSubmissionHash)
      throw error('Planning checkpoint belongs to another turn or artifact',409);
     if(r.planCheckpoint){
      const receipt=r.planCheckpoint.receipt;
      if(!matchesSubmittedTurn(receipt.turn,before)||receipt.deliveryVersion!==b.deliveryVersion||receipt.sha256!==b.sha256)
       throw error('Planning checkpoint immutable',409);
      return send(res,200,receipt);
     }
     const path=interpretationPlanArtifact.path;
     const {data:content}=await workerJSON(r,session+'/delivery-content','POST',{deliveryVersion:b.deliveryVersion,path});
     if(content.path!==path||content.encoding!=='base64'||typeof content.data!=='string'
         ||!Number.isSafeInteger(content.size)||content.size<1||content.size>128*1024
         ||content.data.length>4*Math.ceil(content.size/3))
      throw error('Invalid planning checkpoint bytes',409);
     const bytes=Buffer.from(content.data,'base64');
     if(bytes.length!==content.size||bytes.toString('base64')!==content.data
         ||createHash('sha256').update(bytes).digest('hex')!==b.sha256)
      throw error('Planning checkpoint hash mismatch',409);
     const {data:after}=await workerJSON(r,session+'/status');
     if(!live(r)||after.status!=='turn_completed'||r.planSubmissionTurn!==submitted
         ||!matchesSubmittedTurn(submitted,after))
      throw error('Planning checkpoint lost its turn fence',409);
     const receipt={schemaVersion:'native_plan_checkpoint.v1',status:'PLAN_COMPLETED',
      taskId:r.contract.taskId,sessionId:r.contract.sessionId,turn:submitted,
      deliveryVersion:b.deliveryVersion,path,size:bytes.length,sha256:b.sha256};
     checkpoint(r,{planCheckpoint:{receipt,data:content.data},taskState:'PLAN_COMPLETED'});
     event(r,'native.plan.checkpointed',{sha256:b.sha256,epoch:b.epoch,roundId:b.roundId});
     return send(res,201,receipt);
    }
    if(planningPreview){
     if(!r.nativeSessionId||r.sealProgress)throw error('Planning preview unavailable',409);
     const session='/v1/sessions/'+r.nativeSessionId;
     const {data:before}=await workerJSON(r,session+'/status');
     const submission=r.planSubmissionTurn;
     if(!matchesSubmittedTurn(submission,before)||before.status!=='turn_completed')
      return rejectPlanPreview(res,'Submit the plan from the current completed turn.');
     const reply=await workerRequest(r,session+'/delivery-preview','POST',b,{accept:'application/json'});
     const chunks=[];
     for await(const chunk of reply)chunks.push(chunk);
     const preview=JSON.parse(Buffer.concat(chunks));
     if(reply.statusCode>=400)return send(res,reply.statusCode,preview);
     const {data:after}=await workerJSON(r,session+'/status');
     if(!live(r)||r.planSubmissionTurn!==submission||after.status!=='turn_completed'
         ||!matchesSubmittedTurn(submission,after)||!matchesSubmittedPlan(r,preview)
         ||preview.sessionId!==submission.sessionId||preview.epoch!==submission.epoch)
      return rejectPlanPreview(res,'The preview no longer matches the current submitted plan.');
     return send(res,reply.statusCode,preview);
    }
    if(parts[3]==='delivery'){
     if(r.delivery){if(b.deliveryVersion!==r.delivery.deliveryVersion)throw error('Delivery version immutable',409);return send(res,200,r.delivery);}
     if(Object.keys(b).some(k=>k!=='deliveryVersion')||!r.nativeSessionId||typeof b.deliveryVersion!=='string'||!(/^[A-Za-z0-9_-]{1,96}$/).test(b.deliveryVersion))throw error('Invalid delivery request');
     const planning=isInterpretationPlanning(r.contract)||!!r.contract.nodeArtifactContract;
     if(planning&&!r.planSubmissionHash)throw error('Native interpretation plan submission required',409);
     const root=join(cfg.workerRoot,r.workerId),session='/v1/sessions/'+r.nativeSessionId;
     const manifest=await sealDelivery(r,b.deliveryVersion,{
      checkpoint,
      nativeStatus:async()=>{
       const {data:native}=await workerJSON(r,session+'/status');
       if(planning&&!matchesSubmittedTurn(r.planSubmissionTurn,native))
        throw error('Native interpretation plan submission belongs to another turn',409);
       return native.status;
      },
      nativeSeal:async()=>(await workerJSON(r,session+'/seal','POST',{})).data.status,
      nativeDelivery:async deliveryVersion=>{
       const {data}=await workerJSON(r,session+'/delivery','POST',{deliveryVersion});
       if(planning&&!matchesSubmittedPlan(r,data))
        throw error('Sealed plan differs from the Native submission',409);
        if(r.contract.nodeArtifactContract&&!matchesNodeValidation(r.nodeValidation,r.contract,data))
         throw error('Sealed artifacts differ from the trusted node validation receipt',409);
       return data;
      },
      workerStop:async()=>{
       const proof=await stopWorker(r);
       if(proof?.running===false)event(r,'runtime.phase',{phase:'WORKER_STOP_CONFIRMED'});
       return proof;
      },
      verify:(candidate,proof)=>verifyStoppedDelivery(join(root,'workspace'),candidate,proof,cfg.s3),
      archive:()=>archiveNativeJournal(root,observationJournal(r).file)
     });
     brokers.get(r.workerId)?.close();event(r,'delivery.sealed',{manifestSha256:jsonHash(manifest)});return send(res,200,manifest);
    }
    if(!r.delivery||r.stopProof?.running!==false)throw error('Sealed delivery required',409);
    if(parts[3]==='upload'){
     if(b.manifestSha256!==jsonHash(r.delivery))throw error('Sealed manifest hash differs',409);
     if(r.uploadReceipt)return send(res,200,r.uploadReceipt);
     const controller=new AbortController();if(!calls.has(r.workerId))calls.set(r.workerId,new Set());calls.get(r.workerId).add(controller);
     try{
      const uploadReceipt=await uploadS3Delivery(join(cfg.workerRoot,r.workerId,'workspace'),r.contract,r.delivery,b,cfg.s3,{signal:taskSignal(r.contract,controller)});
      if(r.revoked)throw error('Cancelled upload cannot deliver',409);
      checkpoint(r,{uploadReceipt,taskState:'DELIVERED_PENDING_RUNTIME_VALIDATION'});
      event(r,'s3.delivery.uploaded',{manifestSha256:jsonHash(r.delivery)});return send(res,200,r.uploadReceipt);
     }finally{calls.get(r.workerId).delete(controller);}
    }
    if(!r.uploadReceipt||Object.keys(b).some(k=>!['manifestSha256','status','validationRef'].includes(k))||b.manifestSha256!==jsonHash(r.delivery)||!['PASSED','FAILED'].includes(b.status)||typeof b.validationRef!=='string'||!b.validationRef.trim()||b.validationRef.length>1024)throw error('Runtime validation receipt required',409);
    if(r.acceptance){
     if(jsonHash(r.acceptance)!==jsonHash(b))throw error('Runtime validation immutable',409);
     return send(res,200,publicState(r));
    }
    checkpoint(r,{acceptance:b,taskState:b.status==='PASSED'?'RUNTIME_ACCEPTED':'RUNTIME_REJECTED'});
    event(r,'runtime.validation.recorded',{status:b.status,manifestSha256:b.manifestSha256});return send(res,200,publicState(r));
   }finally{r.s3Busy=false;}
  }
  if(r.sealProgress)throw error('Delivery sealing in progress',409);
  if(!r.nativeSessionId||['RECOVERABLE','START_FAILED','STOPPED','STOPPING'].includes(r.workerState))throw error('Native worker unavailable',409);
  if(cfg.operations&&!r.operationSession&&(parts[3]==='messages'||parts[1]==='permissions'))throw error('Durable operation session not ready',409);
  const route=parts[1]==='permissions'?path:'/v1/sessions/'+r.nativeSessionId+(parts[3]?'/'+parts[3]:'');
  if(parts[1]==='sessions'&&!['status','messages','events','diff','artifacts','questions',...(r.contract.s3?['delivery-preview','delivery-content','message-receipt']:[])].includes(parts[3]))throw error('Route not found',404);
  const value=req.method==='POST'?await body(req):undefined;
  if(cfg.operations&&parts[1]==='permissions'&&req.method==='POST'&&value.decision==='approve'){
   const native=(await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status')).data;
   const pending=native.pendingPermissions.find(p=>p.id===parts[2]);
   if(pending&&pending.toolName.startsWith('tenant_data__')&&!studioMcpPermission(r.contract,cfg.tenants[r.contract.tenantId],pending.toolName)&&!publishedTemplatePermission(r.contract,cfg.tenants[r.contract.tenantId],pending.toolName))await operation(r,'/bind',{epoch:pending.epoch,nativeSessionId:native.nativeSessionId,nativeToolCallId:pending.toolCallId,toolName:pending.toolName.slice('tenant_data__'.length),arguments:pending.input});
  }
  if(!live(r))throw error('Task lease inactive',403);
  if(parts[3]==='messages'&&req.method==='POST'){
   if(r.s3Busy&&isInterpretationPlanning(r.contract))throw error('Delivery operation in progress',409);
   if(r.planCheckpoint)throw error('Planning checkpoint requires a Runtime tool receipt',409);
   if(r.contract.deliveryRules||r.contract.analysisDelivery){
    const key=req.headers['idempotency-key'];
    if(typeof key==='string'&&/^[A-Za-z0-9_-]{1,128}$/.test(key)){
     const stage=key==='objective-'+r.contract.sessionId?'PRIMARY_ANALYSIS':
      /^delivery-rejection-v[1-9][0-9]*$/.test(key)?'DELIVERY_REPAIR':'UNCLASSIFIED_TURN';
     r.analysisTurn={executionStage:stage,turnMessageId:key};
     save(r);
    }
   }
      // Analysis discovers its staged project Skills through the native loader.
   if(typeof value.text==='string'&&r.contract.engineType!=='OPENCODE'&&!isNativeAnalysis(r.contract)){
    if(!isNativeCoding(r.contract))value.text+=nativeSkillDiscoveryContext(r.nativeSkillIndex);
    else if(!r.contract.resumeCodingSession&&!r.contract.continueCodingSession&&r.contract.toolPermissions.includes('skills')&&!value.continuation&&!value.interactionId
      &&value.text.trim()&&r.codingSkillIndex?.length){
     const key=req.headers['idempotency-key'];
     if(typeof key==='string'&&key.length>0&&key.length<=128){
      if(r.codingSkillObjectiveKey===undefined){r.codingSkillObjectiveKey=key;save(r);}
      if(r.codingSkillObjectiveKey===key)value.text+=nativeCodingSkillContext(r.codingSkillIndex);
     }
    }
   }
  }
  let reply;
  try{
   reply=await workerRequest(r,route,req.method,value,{'accept':req.headers.accept??'application/json',...(req.headers['last-event-id']?{'last-event-id':req.headers['last-event-id']}:{}),...(req.headers['idempotency-key']?{'idempotency-key':req.headers['idempotency-key']}:{} )});
  }catch(failure){
   if(r.contract.s3&&parts[3]==='status'&&req.method==='GET'){
    const state=(await inspectWorker(r).catch(()=>null))?.State;
    if(state?.Running===false&&['exited','dead'].includes(state.Status)){
     await stop(r,'worker-lost');
     return send(res,200,publicState(r));
    }
   }
   throw failure;
  }
  if(parts[3]==='status'&&reply.statusCode===200){
   const chunks=[];for await(const b of reply)chunks.push(b);
   if(r.revoked)return send(res,200,publicState(r));
   const native=JSON.parse(Buffer.concat(chunks));
   if(r.workerState==='STARTING')return send(res,200,publicState(r,native));
   await validatePublishedAnalysis(r,native);
   await validateOpenCodeArtifact(r,native);
   if(r.revoked)return send(res,200,publicState(r));
   if((r.contract.publishedAnalysisProgram||validatesOpenCodeArtifact(r.contract))&&native.status==='turn_completed'&&!r.nodeValidation&&!r.nodeValidationTerminal)
    return send(res,200,publicState(r,{...native,status:'running'}));
   r.workerState=native.status==='awaiting_permission'?'WAITING_APPROVAL':native.status==='turn_completed'?'COMPLETED':native.status==='failed'?'RECOVERABLE':native.status==='idle'?'READY':'RUNNING';
   if(native.status==='turn_completed')
    r.taskState=matchesSubmittedTurn(r.planCheckpoint?.receipt?.turn,native)?'PLAN_COMPLETED':'AGENT_TURN_COMPLETED';
   else if(native.status==='failed')r.taskState='UNKNOWN';
   else if(['running','awaiting_permission','awaiting_input'].includes(native.status))r.taskState='RUNNING';
   save(r);
   if(r.contract.s3&&['failed','recoverable','cancelled'].includes(native.status))
    void stop(r,'native-core-unavailable',{nativeStatus:native.status,nativeFailure:native.failure});
   return send(res,200,publicState(r,native));
  }
  res.writeHead(reply.statusCode,{'content-type':reply.headers['content-type']??'application/json','cache-control':'no-store'});
  if(!streams.has(r.workerId))streams.set(r.workerId,new Set());streams.get(r.workerId).add(res);
  const expiry=hasTaskDeadline(r.contract)?setTimeout(()=>res.end(),Math.max(1,r.contract.expiresAt-Date.now())):undefined;
  expiry?.unref();res.on('close',()=>{clearTimeout(expiry);streams.get(r.workerId).delete(res);reply.destroy();});reply.pipe(res);
 }catch(e){if(!res.headersSent)send(res,e.status??503,{code:e.protocolCode==='NATIVE_CHECKPOINT_UNAVAILABLE'?e.protocolCode:e.status?'REQUEST_REJECTED':'CONTROL_UNAVAILABLE',message:e.status?e.message:'Worker control unavailable'});else res.destroy();}
});
const ticker=setInterval(()=>{for(const r of records.values())if(expired(r.contract)&&(r.contract.s3?!r.revoked&&!r.acceptance&&r.workerState!=='STOPPING':!['STOPPED','START_FAILED','RECOVERABLE','STOPPING'].includes(r.workerState)))void stop(r,'lease-expired');},500);ticker.unref();
if(cfg.s3?.autoApproveAuthorizedTools){
 const approvalMonitor=setInterval(()=>{for(const r of records.values()){
  if(!r.contract.s3||!live(r)||!r.nativeSessionId||r.approvalBusy||r.s3Busy||r.sealProgress)continue;
  r.approvalBusy=true;
  (async()=>{try{
   const state=(await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status')).data;
   for(const p of state.pendingPermissions??[]){
    if(!live(r))break;
    const phaseTool=r.execution?.roundId&&r.execution.phase.expiresAt>Date.now()
     &&p.toolName===(cfg.mcpServerName??'tenant_data')+'__'+executionMcpTool;
    const allowed=phaseTool||r.contract.toolPermissions.some(t=>t===p.toolName||t.endsWith('*')&&p.toolName.startsWith(t.slice(0,-1)));
    await workerJSON(r,'/v1/permissions/'+p.id+'/respond','POST',{decision:allowed?'approve':'deny',reason:'Frozen Runtime task tool authorization'});
   }
  }catch(e){event(r,'permission.control_error',{status:e.status??503});}finally{r.approvalBusy=false;}})();
 }},500);approvalMonitor.unref();
}
if(cfg.operations){
 for(const r of records.values())if(r.operationSession&&r.revoked)try{await reconcileRemote(r,true);}catch{event(r,'recovery.remote_unconfirmed');}
 const monitor=setInterval(()=>{for(const r of records.values())if(r.operationSession&&!r.revoked&&!r.monitorBusy){
  r.monitorBusy=true;
  (async()=>{
   let stage='executor-inspect';
   try{
    const info=await inspectWorker(r);
    if(!info.State.Running){await stop(r,'worker-lost');return;}
    stage='native-status';
    const {data:native}=await workerJSON(r,'/v1/sessions/'+r.nativeSessionId+'/status');
    if(['failed','recoverable','cancelled'].includes(native.status)){
     await stop(r,'native-core-lost',{nativeStatus:native.status,nativeFailure:native.failure});
     return;
    }
    stage='operation-heartbeat';
    await operation(r,'/heartbeat',{epoch:r.nativeEpoch});
   }catch(failure){
    await stop(r,'operation-control-lost',{stage,...(Number.isInteger(failure.status)?{httpStatus:failure.status}:{})});
   }finally{r.monitorBusy=false;}
  })();
 }},3000);monitor.unref();
}
server.listen(cfg.port??18328,cfg.host??'127.0.0.1',()=>console.log(JSON.stringify({event:'governance.ready',stage:'P3.1',recovery:'fail-closed; no operation replay',maxWorkers:cfg.maxWorkers})));
async function shutdown(){server.close();await Promise.all([...records.values()].filter(r=>!r.sealProgress&&!['STOPPED','START_FAILED','RECOVERABLE'].includes(r.workerState)).map(r=>stop(r,'control-shutdown')));process.exit(0);}
process.on('SIGTERM',shutdown);process.on('SIGINT',shutdown);
