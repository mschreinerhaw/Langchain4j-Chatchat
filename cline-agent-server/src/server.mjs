import http from 'node:http';
import {matchesCompletedTurn} from './turn-continuation.mjs';
import {execFile,spawn,spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {readFileSync,writeFileSync,mkdirSync,existsSync,readdirSync,realpathSync,openSync,readSync,closeSync,chownSync,chmodSync,lstatSync,renameSync,fsyncSync} from 'node:fs';
import {join,resolve} from 'node:path';
import {randomUUID,createHash,timingSafeEqual} from 'node:crypto';
import {Journal} from './journal.mjs';
import {initializePythonStudio, studioSourceDraft, writeStudioProposal} from './python-studio.mjs';
import {verifyWorkspaceAccess} from './workspace-access.mjs';
import {initializeWorkspace} from './workspace-initialize.mjs';
import {loadNative,startHostBridge} from './host-bridge.mjs';
import {executionFacts,reviewSteps,auditToolError,openCodePythonResult,openCodeToolFailure,toolFailed} from './tool-outcome.mjs';
import {validateRuntime} from './runtime-assets.mjs';
import {nativeModelSettings} from './native-model-settings.mjs';
import {forkNativeWorker} from './native-process.mjs';
import {desktopProof,htmlReportOnly} from './delivery-browser.mjs';
import {buildDeliveryManifest,writeDeliveryManifest,readDeliverySelection,discoverContractDelivery,deliveryRulesFor} from './delivery-manifest.mjs';
import {commandEvidence,executionRecords,executionContent} from './command-evidence.mjs';
import {nativeRecoveryTaskId,relocateCodingHistory} from './native-coding-recovery.mjs';
import {discoverCodingDelivery} from './coding-delivery.mjs';
import {evidenceServerName,evidenceToolName,startEvidenceMcp} from './analysis-evidence-mcp.mjs';
import {openCodeWorker} from './opencode-worker.mjs';
import {openCodeLocalCredential} from './opencode-local-auth.mjs';
import {redactDiagnosticText} from './model-receipt.mjs';
import {openCodeTextEvents} from './opencode-events.mjs';

const config=JSON.parse(readFileSync(process.env.CLINE_SERVER_CONFIG,'utf8'));
if(config.coreUid!==undefined&&(!Number.isSafeInteger(config.coreUid)||config.coreUid<1000||config.coreGid!==config.coreUid||process.getuid?.()!==0))throw Error('Explicit non-root Core identity requires a trusted Host supervisor');
const modelSettings=nativeModelSettings(config);
for(const k of ['sourceRoot','distDir','stateDir','apiToken','model','baseUrl','apiKey','workspaces'])if(!config[k])throw Error('Missing config '+k);
const runtimeAssets=validateRuntime(config.distDir);
const execFileAsync=promisify(execFile);
const starterScript=fileURLToPath(new URL('../../coding-agent-node/skills/analysis-framework/scripts/initialize.py',import.meta.url));
const analysisStarterEnabled=process.env.CLINE_ANALYSIS_FRAMEWORK==='1'&&config.analysisMetadataPath&&config.analysisStarter!==false;
const analysisEnv=Object.fromEntries(['ANALYSIS_DUCK_THREADS','ANALYSIS_DUCK_MEMORY_MIB','ANALYSIS_DUCK_TEMP_MIB',
 'POLARS_MAX_THREADS','RAYON_NUM_THREADS'].filter(k=>process.env.ANALYSIS_DUCK_THREADS && process.env[k]).map(k=>[k,process.env[k]]));
const frameworkEnv={PATH:'/usr/local/bin:/usr/bin:/bin',LANG:'C.UTF-8',OPENBLAS_NUM_THREADS:'1',
 OMP_NUM_THREADS:'1',POLARS_MAX_THREADS:'2',RAYON_NUM_THREADS:'2',...analysisEnv,KEDRO_DISABLE_TELEMETRY:'1',
 QUARTO_DENO_NO_UPDATE_CHECK:'1'};
async function initializeAnalysisWorkspace(s,args){
 const command=execFileAsync('/usr/local/bin/python3',['-I','-B',starterScript,...args],{
  cwd:s.workspace,uid:config.coreUid,gid:config.coreGid,timeout:20000,maxBuffer:64*1024,killSignal:'SIGKILL',
  env:{...frameworkEnv,HOME:s.workspace},
 });
 s.frameworkPid=command.child.pid;
 try{return JSON.parse((await command).stdout.trim().split('\n').at(-1));}
 finally{s.frameworkPid=null;}
}
const native=loadNative(resolve(config.sourceRoot),resolve(config.distDir)),sessions=new Map(),permissions=new Map();
const digest=x=>createHash('sha256').update(JSON.stringify(x)).digest('hex');
const redact=x=>JSON.parse(JSON.stringify(x??null,(_k,v)=>{
 if(v instanceof Error)return {name:v.name,message:v.message,stack:v.stack};
 if(typeof v==='string'){
  const evidenceTokens=[...sessions.values()].flatMap(s=>s.evidenceMcp?[s.evidenceMcp.settings.headers.Authorization.slice(7)]:[]);
  for(const secret of [config.apiKey,config.apiToken,...evidenceTokens])v=v.split(secret).join('[REDACTED]');
 }
 return v;
}));
mkdirSync(config.stateDir,{recursive:true,mode:0o700});
if(config.coreUid!==undefined)chmodSync(config.stateDir,0o711);
function coreTree(path,own=false){
 const stat=lstatSync(path);if(stat.isSymbolicLink())throw Error('Symlink in managed Core state');
 if(stat.isDirectory())for(const name of readdirSync(path))coreTree(join(path,name),own);
 if(own)chownSync(path,config.coreUid,config.coreGid);
}
function persist(s){
 const next=join(s.dir,'session.json.'+randomUUID()+'.next');
 writeFileSync(next,JSON.stringify({id:s.id,workspaceRef:s.workspaceRef,editTool:s.editTool,status:s.status,taskId:s.taskId,nativeSessionId:s.nativeSessionId,epoch:s.epoch,revision:s.revision,commands:s.commands,delivery:s.delivery,publishedAnalysisReceipt:s.publishedAnalysisReceipt,failure:s.failure,codingDeliveryBaseline:s.codingDeliveryBaseline,codingDeliveryInputDigests:s.codingDeliveryInputDigests,stopOrigin:s.stopOrigin}),{mode:0o600,flush:true});
 renameSync(next,join(s.dir,'session.json'));
 const dir=openSync(s.dir,'r');try{fsyncSync(dir);}finally{closeSync(dir);}
}
function emitEvents(s,records){
 const events=s.journal.appendBatch(records.map(([eventType,payload])=>({
  sessionId:s.id,taskId:s.taskId??null,epoch:s.epoch,eventType,payload:redact(payload)
 })));
 for(const event of events)for(const response of s.subscribers){
  if(!response.write(`id: ${event.eventId}\nevent: ${event.eventType}\ndata: ${JSON.stringify(event)}\n\n`)){
   s.subscribers.delete(response);response.end();
  }
 }
 return events;
}
function emit(s,eventType,payload={}){return emitEvents(s,[[eventType,payload]])[0];}
function status(s,state){
 s.status=state;s.revision++;
 try{persist(s);}catch(error){s.persistenceFailed=true;throw error;}
}
function failure(s,error){
 if(['cancelled','cancelling','sealing','sealed','failed'].includes(s.status))return;
 if(config.engineType==='OPENCODE'){
  const native=error.openCodeFailure;
  const httpStatus=native?.status??error.nativeStatus;
  const message=redactDiagnosticText(redact(String(error.message??error)),[openCodeLocalCredential])
   .replace(/[\x00-\x1f\x7f]+/g,' ').trim().slice(0,800);
  s.failure={engine:'OPENCODE',outcome:native?.outcome??'failed',message,
   ...(typeof native?.type==='string'&&/^[A-Za-z][\w.-]{0,63}$/.test(native.type)?{type:native.type}:{}),
   ...(Number.isInteger(httpStatus)&&httpStatus>=100&&httpStatus<=599?{httpStatus}:{}),
   ...(['user','shutdown','superseded','inactivity'].includes(native?.reason)?{reason:native.reason}:{})};
 }
 status(s,'failed');
 emit(s,'task.failed',s.failure??{message:String(error.message??error)});
}
for(const name of readdirSync(config.stateDir)){
 const file=join(config.stateDir,name,'session.json');if(!existsSync(file))continue;
 const state=JSON.parse(readFileSync(file,'utf8'));
 const s={...state,dir:join(config.stateDir,name),journal:new Journal(join(config.stateDir,name,'events.jsonl')),subscribers:new Set(),acks:new Map(),workspace:config.workspaces[state.workspaceRef]};
 sessions.set(s.id,s);
 if(!['cancelled','failed','sealed'].includes(s.status)
     &&!(config.publishedAnalysisProgram&&s.status==='turn_completed'&&s.publishedAnalysisReceipt)){
  s.status='recoverable';s.epoch=randomUUID();persist(s);
  emit(s,'session.recovery_required',{reason:'Worker ownership lost; automatic native/remote-operation replay is disabled in POC'});
 }
}
function rpc(client,method,message){return new Promise((res,rej)=>client[method](message,{deadline:Date.now()+60000},(e,v)=>e?rej(e):res(v)));}
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function freePort(){const server=http.createServer();await new Promise(r=>server.listen(0,'127.0.0.1',r));const p=server.address().port;await new Promise(r=>server.close(r));return p;}
function nativeEvent(s,event){
 // Reasoning is not needed for audit. Preserve tool/text/usage/error events.
 const a=event.payload?.event;
 if(a?.contentType==='reasoning')return;
 // Core also serializes AgentEvent into compatibility chunks; avoid duplicates and reasoning leakage.
 if(event.type==='chunk'&&event.payload?.stream==='agent')return;
 if(event.type==='session_snapshot'){
  const {messages,metadata,...snapshot}=event.payload.snapshot;
  event={...event,payload:{...event.payload,snapshot}};
 }
 const records=[['native.event',event]];
 if(a?.type==='iteration_start')records.push(['model.iteration.started',{iteration:a.iteration,source:'AgentEvent.iteration_start'}]);
 if(a?.type==='usage')records.push(['model.usage',{...a,cost:null,totalCost:null,costStatus:'unverified-native-pricing'}]);
 if(a?.contentType==='tool'&&a.type==='content_start')records.push(['tool.started',a]);
 if(a?.contentType==='tool'&&a.type==='content_end')records.push([toolFailed(a)?'tool.failed':'tool.completed',a]);
 if(a?.type==='notice'&&/compact|context.window|context.limit/i.test(String(a.reason)))records.push(['context.notice',a]);
 emitEvents(s,records);
 if(event.payload?.sessionId&&!s.nativeSessionId){s.nativeSessionId=event.payload.sessionId;persist(s);}
 if(a?.type==='error'&&!['turn_completed','failed','cancelled','cancelling','sealing','sealed'].includes(s.status)){
  emit(s,'model.error',a);
  if(a.recoverable===false)failure(s,Error(a.error?.message??'Unrecoverable native model error'));
 }
 if(a?.type==='done'&&['running','awaiting_permission','awaiting_input'].includes(s.status)){
  if(a.reason!=='completed'){failure(s,Error('Native Agent stopped: '+a.reason));return;}
  status(s,'turn_completed');emit(s,'turn.completed',{...a,deliveryValidated:false});
 }
}
async function startWorker(s){
 const confined=config.engineType==='OPENCODE'&&config.openCodeOciShell===true;
 const user={uid:config.coreUid,gid:config.coreGid};
 initializeWorkspace(s.workspace,{...user,rootOwned:confined});
 // Shell mounts work and output separately. Their root-owned parent stays
 // protected so model processes cannot replace a host-side bind anchor.
 if(confined){
  for(const directory of ['work','output'])verifyWorkspaceAccess(join(s.workspace,directory),user);
 }else verifyWorkspaceAccess(s.workspace,user);
 if(config.engineType==='OPENCODE'){
  if(config.openCodeStudio==='PYTHON')s.studioBaseline=await initializePythonStudio(s.workspace,config.coreUid);
  s.openCode=await openCodeWorker(config,s,receipt=>emit(s,'context.configured',{
   model:config.model,contextWindow:config.modelOptions?.contextWindow,...receipt
  }));
  if(s.status!=='starting'){await s.openCode.close();return;}
  s.nativeSessionId=s.openCode.id;s.workerReady=true;status(s,'idle');
  emit(s,'worker.ready',{native:s.openCode.version,engineType:'OPENCODE',runtimeImage:config.runtimeImage});
  return;
 }
 if(s.recoveredCompletion){
  s.nativeSessionId=s.resumeNativeTaskId;s.taskId=s.recoveredCompletion.taskId;
  status(s,'turn_completed');
  emit(s,'turn.completed',{reason:'completed',nativeTaskId:s.nativeSessionId,recoveredFrom:s.recoveredCompletion,deliveryValidated:false});return;
 }
 if(config.publishedAnalysisProgram){
  if(config.coreUid===undefined||!config.deliveryBinding)throw Error('Published analysis requires the isolated Python Worker');
  s.nativeSessionId=s.id;s.workerReady=true;status(s,'idle');
  emit(s,'worker.ready',{mode:'PUBLISHED_ANALYSIS'});return;
 }
 if(analysisStarterEnabled&&config.coreUid!==undefined){
  const started=performance.now();
  try{
   const grantPath=join(s.dir,'disclosed-skills.json');
   const grants=existsSync(grantPath)?JSON.parse(readFileSync(grantPath,'utf8')):[];
   const framework=grants.find(entry=>/^\.agents\/skills\/runtime-image-[a-f0-9]{12}-analysis-framework\/SKILL\.md$/.test(entry.path));
   const folder=framework?.path.replace(/SKILL\.md$/,'context');
   const receipt=await initializeAnalysisWorkspace(s,folder?[folder]:[]);
   if(!['READY','EXISTING'].includes(receipt.status)||receipt.path!=='work/analysis')throw Error('Invalid analysis starter receipt');
   if(folder){
    const paths=['task.json','catalog.json','data_profile.json'].map(file=>folder+'/'+file);
    const disclosure=receipt.status==='READY'?receipt.disclosed:grants.filter(file=>paths.includes(file.path));
    const complete=disclosure?.length===paths.length&&paths.every(path=>disclosure.some(file=>file.path===path
       && /^[a-f0-9]{64}$/.test(file.sha256)&&Number.isSafeInteger(file.size)&&file.size>0&&file.size<=4*1024*1024));
    if(receipt.status==='READY'&&!complete)
     throw Error('Invalid analysis context disclosure');
    if(receipt.status==='READY'){
     const temporary=grantPath+'.next';
     writeFileSync(temporary,JSON.stringify([...grants,...disclosure]),{flag:'wx',mode:0o444});
     renameSync(temporary,grantPath);
    }
    if(complete)s.analysisContextPaths=paths;
   }
   emit(s,'analysis.starter.initialized',{...receipt,runtimeTaskId:config.deliveryBinding?.taskId,
    durationMs:Math.round(performance.now()-started)});
  }catch(error){
   emit(s,'analysis.starter.unavailable',{code:error.killed?'INITIALIZATION_TIMEOUT':'INITIALIZATION_FAILED'});
  }
 }
 s.bridge=await startHostBridge(native,s.workspace,(t,p)=>emit(s,t,p));
 if(config.coreUid!==undefined){chmodSync(s.dir,0o711);if(existsSync(join(s.dir,'cline')))coreTree(join(s.dir,'cline'));}
 const data=join(s.dir,'cline','data');mkdirSync(data,{recursive:true,mode:0o700});
 const global={mode:'act',planModeApiProvider:'openai',actModeApiProvider:'openai',openAiBaseUrl:config.baseUrl,
  planModeOpenAiModelId:config.model,actModeOpenAiModelId:config.model,...modelSettings.global,
  backgroundEditEnabled:true,vscodeTerminalExecutionMode:'backgroundExec',telemetrySetting:'disabled',
  autoApprovalSettings:{version:1,enabled:true,favorites:[],maxRequests:100,enableNotifications:false,actions:{readFiles:false,readFilesExternally:false,editFiles:false,editFilesExternally:false,executeSafeCommands:false,executeAllCommands:false,useBrowser:false,useMcp:false}}};
 writeFileSync(join(data,'globalState.json'),JSON.stringify(global),{mode:0o600});
 writeFileSync(join(data,'secrets.json'),JSON.stringify({openAiApiKey:config.apiKey}),{mode:0o600});
 if(modelSettings.providers){const settings=join(data,'settings');mkdirSync(settings,{recursive:true,mode:0o700});writeFileSync(join(settings,'providers.json'),JSON.stringify(modelSettings.providers),{mode:0o600});}
 if(modelSettings.models){const settings=join(data,'settings');mkdirSync(settings,{recursive:true,mode:0o700});writeFileSync(join(settings,'models.json'),JSON.stringify(modelSettings.models),{mode:0o600});}
 const mcpServers={...config.mcpServers};
 if(config.evidenceTool===true&&config.toolPermissions?.includes(evidenceToolName)&&!mcpServers[evidenceServerName]){
  try{
   s.evidenceMcp=await startEvidenceMcp(s,config,{
    readEvents:()=>{
     const last=BigInt(s.journal.lastEventId);
     return s.journal.after(last>128n?String(last-128n):'0');
    },
    approved:callId=>[...permissions.values()].some(p=>p.sessionId===s.id&&p.taskId===s.taskId&&p.epoch===s.epoch
     &&p.toolName===evidenceToolName&&p.toolCallId===callId&&p.decision==='approve'&&['resolving','resolved'].includes(p.state)),
    audit:payload=>emit(s,'evidence.checked',payload),
   });
   mcpServers[evidenceServerName]=s.evidenceMcp.settings;
  }catch{emit(s,'evidence.unavailable',{code:'EVIDENCE_TRANSPORT_UNAVAILABLE'});}
 }
 if(Object.keys(mcpServers).length){const settings=join(data,'settings');mkdirSync(settings,{recursive:true,mode:0o700});writeFileSync(join(settings,'cline_mcp_settings.json'),JSON.stringify({mcpServers}),{mode:0o600});}
 const port=await freePort();
 const pythonEnvironment=Object.fromEntries(['PYTHONDONTWRITEBYTECODE','PYTHONUNBUFFERED','MPLCONFIGDIR','MATPLOTLIBRC','TZ','LC_ALL','SHELL',
  'OPENBLAS_NUM_THREADS','OMP_NUM_THREADS','MKL_NUM_THREADS','POLARS_MAX_THREADS','RAYON_NUM_THREADS',
  'KEDRO_DISABLE_TELEMETRY','QUARTO_DENO_NO_UPDATE_CHECK'].filter(k=>process.env[k]).map(k=>[k,process.env[k]]));
 const env={...pythonEnvironment,PATH:process.env.PATH,LANG:'C.UTF-8',HOME:join(s.dir,'home'),CLINE_DIR:join(s.dir,'cline'),CLINE_DATA_DIR:data,
  WORKSPACE_STORAGE_DIR:join(s.dir,'workspace-storage'),INSTALL_DIR:resolve(config.distDir),
  HOST_BRIDGE_ADDRESS:`127.0.0.1:${s.bridge.port}`,PROTOBUS_ADDRESS:`127.0.0.1:${port}`,
  CLINE_SERVER_EPOCH:s.epoch,CLINE_SERVER_OPERATION_CONTEXT:config.operationContext||s.evidenceMcp?'1':'0',CLINE_SERVER_EDIT_TOOL:s.editTool??'editor',CLINE_SERVER_REQUIRE_SUBMIT:config.requireSubmitAndExit?'1':'0',...(config.requireSubmitAndExit?{CLINE_SERVER_BROKER_TOKEN:config.apiKey}:{}),
  ...(config.analysisMetadataPath?{CLINE_ANALYSIS_METADATA_PATH:config.analysisMetadataPath,CLINE_ANALYSIS_WORKSPACE:s.workspace,
   ...(config.analysisObservation?{CLINE_ANALYSIS_OBSERVATION:JSON.stringify(config.analysisObservation)}:{}),
   ...(existsSync(join(s.dir,'disclosed-skills.json'))?{CLINE_ANALYSIS_DISCLOSED_SKILLS:join(s.dir,'disclosed-skills.json')}:{})}:{}),
  ...(deliveryRulesFor(config)?{CLINE_DELIVERY_RULES:JSON.stringify(deliveryRulesFor(config))}:{}),
  CLINE_SESSION_BACKEND_MODE:'local',DO_NOT_TRACK:'1'};
 mkdirSync(env.HOME,{recursive:true,mode:0o700});
 mkdirSync(env.WORKSPACE_STORAGE_DIR,{recursive:true,mode:0o700});
 if(config.coreUid!==undefined){coreTree(join(s.dir,'cline'),true);coreTree(env.HOME,true);coreTree(env.WORKSPACE_STORAGE_DIR,true);}
 s.worker=forkNativeWorker(join(config.distDir,'cline-core.js'),['--config',join(s.dir,'cline')],{cwd:resolve(config.distDir),env,detached:true,stdio:['ignore','pipe','pipe','ipc'],
  ...(config.observeCommands?{execArgv:[...process.execArgv,'--import',new URL('./native-command-observer.mjs',import.meta.url).href]}:{}),
  ...(config.coreUid!==undefined?{uid:config.coreUid,gid:config.coreGid}:{})});
 const ready=new Promise((res,rej)=>{
  const timer=setTimeout(()=>rej(Error('Native startup deadline exceeded; inspect worker.log and host.unsupported')),90000);
  s.worker.once('error',e=>{clearTimeout(timer);rej(e);});
  s.worker.once('exit',(code,signal)=>{clearTimeout(timer);s.evidenceMcp?.close();if(!s.workerReady)rej(Error(`Native worker exited during startup: ${code}/${signal}`));else if(!['cancelling','cancelled','sealing','sealed'].includes(s.status))failure(s,Error(`Native worker exited: ${code}/${signal}`));});
  s.worker.on('message',message=>{
   if(message.kind==='host.command'&&config.observeCommands&&message.corePid===s.worker.pid){
    try{commandEvidence(s,message.event,(type,payload)=>emit(s,type,payload));}
    catch(error){emit(s,'command.observation.failed',{message:error.message,recordId:message.event?.recordId});}
    return;
   }
   if(['native.permission','native.question'].includes(message.kind)&&['cancelling','cancelled','sealing','sealed'].includes(s.status)){emit(s,'interaction.rejected',{kind:message.kind,reason:'Worker closing; no new operation admitted'});return;}
   if(message.kind==='native.ready'){s.workerReady=true;clearTimeout(timer);res();}
   if(message.kind==='native.event')nativeEvent(s,message.event);
   if(message.kind==='native.question'){s.question=message;status(s,'awaiting_input');emit(s,'interaction.requested',message);}
   if(message.kind==='native.permission'){
    const p={id:randomUUID(),sessionId:s.id,taskId:s.taskId,epoch:s.epoch,inputHash:message.inputHash,toolCallId:message.request.toolCallId,toolName:message.request.toolName,input:message.request.input,expiresAt:Date.now()+180000,state:'pending'};
    permissions.set(p.id,p);status(s,'awaiting_permission');emit(s,'permission.requested',p);
    if(config.toolPermissions&&!config.toolPermissions.some(t=>t===p.toolName||t.endsWith('*')&&p.toolName.startsWith(t.slice(0,-1)))){respond(s,p,'deny','Task tool policy denied').catch(e=>failure(s,e));return;}
    p.timer=setTimeout(()=>respond(s,p,'deny','Approval expired').catch(e=>failure(s,e)),180000);p.timer.unref();
   }
   if(message.kind==='permission.ack'){const ack=s.acks.get(message.commandId);if(ack){s.acks.delete(message.commandId);ack(message.applied);}}
  });
 });
 const log=new Journal(join(s.dir,'worker-log.jsonl'));
 for(const stream of [s.worker.stdout,s.worker.stderr])stream.on('data',b=>{
  const safe=redact(b.toString());log.append({text:safe});
 });
 await ready;
 emit(s,'core.ready',{source:'native.ready'});
 s.taskClient=new native.proto.cline.TaskService(`127.0.0.1:${port}`,native.grpc.credentials.createInsecure());
 if(s.resumeNativeTaskId){
  const opened=await rpc(s.taskClient,'showTaskWithId',{value:s.resumeNativeTaskId});
  if(opened.id!==s.resumeNativeTaskId)throw Error('Cline did not open the restored native history');
  s.nativeSessionId=opened.id;
  emit(s,'native.coding.history.opened',{nativeTaskId:opened.id});
 }
 status(s,'idle');emit(s,'worker.ready',{native:'v4.1.28',sourceCommit:'cbc7d1419a74464c622117a740fdfe87a5e0a7b2',
  ...(/^sha256:[a-f0-9]{64}$/.test(config.runtimeImage)?{runtimeImage:config.runtimeImage}:{}),
  hostCapabilities:{workspace:true,editorUI:false,diagnostics:false,backgroundShell:true}});
 emit(s,'context.configured',{model:config.model,contextWindow:config.modelOptions?.contextWindow??null,maxOutputTokens:config.modelOptions?.maxOutputTokens??null});
}
async function checkDeliveredPage(s,preview){
 if(!config.openCodeOciShell||config.openCodeStudio||!['runtime-analysis','runtime-coding'].includes(config.openCodeAgent)
    ||config.coreUid!==10001||!['editor','read_files','python_execute'].every(p=>config.toolPermissions.includes(p)))return;
 const rule=deliveryRulesFor(config)?.find(r=>r.directory==='output'&&r.type==='REPORT');
 const companion=config.openCodeAgent==='runtime-analysis'&&rule?.formats.includes('html')&&rule.formats.includes('md')
   &&rule.maxCount>1&&rule.htmlCompanions?.CHART?.includes('png');
 const id='delivery-browser-'+randomUUID();
 const proof=preview && Date.now()-preview.at<300000 ? preview.proof : undefined;
 let receipt;
 try{
  const {stdout}=await promisify(execFile)(process.execPath,[fileURLToPath(new URL('./opencode-browser.mjs',import.meta.url)),'--delivery-check',...(proof?['--verified-desktop',proof]:[]),...(companion?['--allow-html-companion']:[])],
   {cwd:s.workspace,uid:config.coreUid,gid:config.coreGid,env:{PATH:'/usr/local/bin:/usr/bin:/bin',HOME:'/tmp'},
    timeout:40000,killSignal:'SIGKILL',maxBuffer:16384});
  receipt=JSON.parse(stdout);
 }catch{
  receipt={status:'UNAVAILABLE',errors:['Offline browser did not return a receipt'],results:[]};
 }
 if(!receipt||s.status!=='running'||receipt.reused===true)return;
 const passed=receipt.status==='PASSED'&&receipt.errors?.length===0;
 const value=redactDiagnosticText(JSON.stringify(receipt),[openCodeLocalCredential]);
 emit(s,passed?'tool.completed':'tool.failed',{toolName:'runtime_browser_test',toolCallId:id,
  nativeSessionId:s.openCode.id,...(passed?{output:value}:{error:value})});
}

function recordOpenCodePython(s, invocation, result){
 const file=result?.scriptPath ?? invocation.path;
 if(typeof file!=='string'||file.length>512||!file.endsWith('.py')||!result
    ||(!Number.isInteger(result.exitCode)&&!/^SIG[A-Z0-9]+$/.test(result.signal)))return;
 const recordId=randomUUID(), emitCommand=(type,payload)=>emit(s,type,payload);
 commandEvidence(s,{type:'started',recordId,source:'OPENCODE_PYTHON_TOOL_RECEIPT',cwd:s.workspace,
  startedAt:new Date(invocation.startedAt).toISOString(),command:{executable:'/usr/local/bin/python3',args:['-I','-B',...(result.workspaceEntry?[fileURLToPath(new URL('./opencode-python-entry.py',import.meta.url))]:[]),file]}},emitCommand);
 for(const stream of ['stdout','stderr'])commandEvidence(s,{type:'data',recordId,stream,data:Buffer.from(result[stream])},emitCommand);
 commandEvidence(s,{type:'completed',recordId,exitCode:result.exitCode,signal:result.signal??null,
  finishedAt:new Date().toISOString(),durationMs:Date.now()-invocation.startedAt},emitCommand);
}
function runPublishedAnalysis(s){
 const program=config.publishedAnalysisProgram;
 const executable='/usr/local/bin/python3';
 const args=['-I','-B',fileURLToPath(new URL('./published-analysis.py',import.meta.url)),
  program.path,String(program.size),program.sha256,config.deliveryRules.some(rule=>rule.type==='RESULT')?'result':'report'];
 const command={executable,args};
 const startedAt=new Date().toISOString(),started=performance.now(),recordId=randomUUID();
 const child=spawn(executable,args,{cwd:s.workspace,uid:config.coreUid,gid:config.coreGid,detached:true,
  env:{PATH:'/usr/local/bin:/usr/bin:/bin',HOME:'/workspace/work',LANG:'C.UTF-8',
   OPENBLAS_NUM_THREADS:'1',OMP_NUM_THREADS:'1',MKL_NUM_THREADS:'1',POLARS_MAX_THREADS:'2',RAYON_NUM_THREADS:'2',...analysisEnv},stdio:['ignore','ignore','ignore','pipe']});
 s.worker=child;
 emit(s,'command.started',{command,recordId,startedAt,pid:child.pid,status:'RUNNING'});
 const data=[];let size=0;
 const stopGroup=signal=>{if(child.pid)try{process.kill(-child.pid,signal);}catch{}};
 const timer=setTimeout(()=>stopGroup('SIGKILL'),120000);timer.unref();
 child.stdio[3].on('data',chunk=>{size+=chunk.length;if(size>128*1024)stopGroup('SIGKILL');else data.push(chunk);});
 child.on('error',error=>failure(s,error));
 child.on('close',(exitCode,signal)=>{
  clearTimeout(timer);stopGroup('SIGKILL');
  emit(s,'command.completed',{command,recordId,startedAt,finishedAt:new Date().toISOString(),exitCode,signal,
   status:exitCode===0?'SUCCEEDED':'FAILED',durationMs:Math.round(performance.now()-started)});
  if(s.status!=='running')return;
  let receipt;
  try{receipt=JSON.parse(Buffer.concat(data).toString('utf8'));}catch{}
  if(exitCode!==0||size>128*1024||receipt?.schemaVersion!=='native-analysis-receipt.v1'||receipt.status!=='SUCCEEDED'){
   const code=typeof receipt?.code==='string'&&/^[A-Z_]{1,64}$/.test(receipt.code)?receipt.code:'PROGRAM_EXECUTION_FAILED';
   failure(s,Error(code));return;
  }
  s.publishedAnalysisReceipt=receipt;status(s,'turn_completed');emit(s,'turn.completed',{mode:'PUBLISHED_ANALYSIS'});
 });
}
async function respond(s,p,decision,reason){
 if(p.state!=='pending'){if(p.decision===decision)return {id:p.id,state:p.state,decision};throw Object.assign(Error('Conflicting or stale permission response'),{status:409});}
 if(p.epoch!==s.epoch||['cancelling','cancelled','failed'].includes(s.status)||(!s.worker?.connected))throw Object.assign(Error('Permission no longer active'),{status:409});
 if(p.expiresAt<Date.now()&&decision==='approve')throw Object.assign(Error('Permission expired'),{status:410});
 p.state='resolving';p.decision=decision;clearTimeout(p.timer);emit(s,'permission.decision',{id:p.id,decision});
 const commandId=randomUUID();
 const applied=await new Promise((res,rej)=>{const timer=setTimeout(()=>{s.acks.delete(commandId);rej(Error('Native permission ACK timeout'));},10000);s.acks.set(commandId,x=>{clearTimeout(timer);res(x);});s.worker.send({kind:'permission.respond',epoch:p.epoch,toolCallId:p.toolCallId,inputHash:p.inputHash,decision,reason,commandId});});
 p.state=applied?'resolved':'stale';emit(s,'permission.resolved',{id:p.id,decision,applied});
 if(s.status==='awaiting_permission')status(s,'running');
 if(!applied)throw Object.assign(Error('Native resolver no longer matches'),{status:409});
 return {id:p.id,state:p.state,decision,applied};
}
function descendants(pid){
 const map=[];for(const p of readdirSync('/proc').filter(n=>/^\d+$/.test(n))){try{const stat=readFileSync(`/proc/${p}/stat`,'utf8').split(') ')[1].split(' ');map.push({pid:Number(p),ppid:Number(stat[1]),state:stat[0]});}catch{}}
 const found=new Set([pid]);for(let n=0;n<map.length;n++){let added=false;for(const p of map)if(found.has(p.ppid)&&!found.has(p.pid)){found.add(p.pid);added=true;}if(!added)break;}
 return map.filter(p=>found.has(p.pid)&&p.state!=='Z').map(p=>p.pid);
}
async function cancel(s,{seal=false,hostShutdown=false}={}){
 const completedTurn=s.status==='turn_completed';
 s.stopOrigin??=seal?'seal':hostShutdown?'host-shutdown':'requested';
 status(s,seal?'sealing':'cancelling');emit(s,seal?'delivery.seal.requested':'task.cancel.requested',{});
 const frameworkProcesses=s.frameworkPid?descendants(s.frameworkPid):[];
 for(const p of permissions.values())if(p.sessionId===s.id&&p.state==='pending'){clearTimeout(p.timer);p.state='cancelled';emit(s,'permission.resolved',{id:p.id,decision:'deny',reason:'cancelled'});}
 let pids=[...frameworkProcesses,...(s.worker?.pid?descendants(s.worker.pid):[])];
 if(s.openCode)await s.openCode.close();
 if(s.taskClient&&!seal&&!completedTurn)
  await Promise.race([rpc(s.taskClient,'cancelTask',{}).catch(e=>emit(s,'cancel.native_error',{message:e.message})),sleep(3000)]);
 if(s.worker?.pid){pids=[...new Set([...pids,...descendants(s.worker.pid)])];try{process.kill(-s.worker.pid,'SIGTERM');}catch{}}
 for(const pid of pids)try{process.kill(pid,'SIGTERM');}catch{}
 await sleep(750);
 for(const pid of pids)if(existsSync(`/proc/${pid}`))try{process.kill(pid,'SIGKILL');}catch{}
 await sleep(300);
 const alive=pids.filter(pid=>{try{return readFileSync(`/proc/${pid}/stat`,'utf8').split(') ')[1].split(' ')[0]!=='Z';}catch{return false;}});
 s.evidenceMcp?.close();s.bridge?.close();s.taskClient?.close();s.workerReady=false;
 if(alive.length){emit(s,'task.stop_unconfirmed',{pids:alive});return;}
 status(s,seal?'sealed':'cancelled');emit(s,seal?'delivery.sealed':'task.cancelled',{localProcesses:pids,localStopConfirmed:true,externalOperations:config.mcpServers?'remote-stop-unverified':'none-configured-in-poc',...(config.mcpServers?{remoteStopConfirmed:false}:{})});
}
const send=(res,code,body)=>{res.writeHead(code,{'content-type':'application/json; charset=utf-8'});res.end(JSON.stringify(body));};
async function body(req){let s='';for await(const c of req){s+=c;if(s.length>1024*1024)throw Object.assign(Error('Request too large'),{status:413});}try{return JSON.parse(s||'{}');}catch{throw Object.assign(Error('Invalid JSON'),{status:400});}}
function authorize(req){const value=Buffer.from(req.headers.authorization??''),expected=Buffer.from('Bearer '+config.apiToken);if(value.length!==expected.length||!timingSafeEqual(value,expected))throw Object.assign(Error('Authentication required'),{status:401});}
const server=http.createServer(async(req,res)=>{
 try{
  const url=new URL(req.url,'http://localhost'),parts=url.pathname.split('/').filter(Boolean),method=req.method;
  if(url.pathname==='/health/live')return send(res,200,{live:true,version:'4.1.28-poc.1'});
  authorize(req);
  if(url.pathname==='/health/ready')return send(res,200,{ready:true,runtimeAssets,scope:'Runtime assets verified; native worker readiness is per session',productionReady:false});
  if(url.pathname==='/v1/sessions'&&method==='POST'){
   const b=await body(req);if(typeof b.workspaceRef!=='string'||!Object.hasOwn(config.workspaces,b.workspaceRef))return send(res,400,{code:'UNKNOWN_WORKSPACE'});
   if(config.codingDeliveryTypes&&(!Array.isArray(b.codingDeliveryBaseline)||!Array.isArray(b.codingDeliveryInputDigests)))
    return send(res,409,{code:'CODING_DELIVERY_BASELINE_REQUIRED'});
   if(b.editTool&&!['editor','apply_patch'].includes(b.editTool))return send(res,400,{code:'INVALID_NATIVE_EDIT_PROFILE'});
   const recovery=join(config.stateDir,'coding-recovery');
   if(b.resumeNativeTaskId===undefined&&existsSync(recovery))return send(res,409,{code:'NATIVE_HISTORY_ID_REQUIRED'});
   if(b.resumeNativeTaskId!==undefined&&(!config.deliveryBinding||config.coreUid===undefined
     ||typeof b.resumeNativeTaskId!=='string'||!nativeRecoveryTaskId.test(b.resumeNativeTaskId)||!existsSync(recovery)))
    return send(res,409,{code:'NATIVE_HISTORY_RECOVERY_UNAVAILABLE'});
   const restored=b.recoveredCompletion;
   if(b.userContinuation!==undefined&&(b.userContinuation!==true||!b.resumeNativeTaskId||restored))
    return send(res,409,{code:'INVALID_USER_CONTINUATION'});
   if(restored!==undefined&&(!b.resumeNativeTaskId||!restored||Array.isArray(restored)||typeof restored!=='object'
      ||!['taskId','sessionId','epoch'].every(k=>typeof restored[k]==='string'&&/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(restored[k]))
      ||typeof restored.eventId!=='string'||!/^\d+$/.test(restored.eventId)||!/^[a-f0-9]{64}$/.test(restored.sha256??'')))
    return send(res,409,{code:'INVALID_RECOVERED_COMPLETED_TURN'});
   if([...sessions.values()].some(s=>(s.worker?.exitCode===null&&s.status!=='cancelled')||['starting','running','awaiting_permission'].includes(s.status)))return send(res,409,{code:'POC_SINGLE_WORKER_LIMIT',message:'Cancel existing worker before allocating another; multi-tenant isolation is not claimed'});
   const id=randomUUID(),dir=join(config.stateDir,id);mkdirSync(dir,{recursive:true,mode:0o700});
   if(b.resumeNativeTaskId){
    if(config.engineType==='OPENCODE'){
     if(restored||!/^ses_[A-Za-z0-9_-]{1,128}$/.test(b.resumeNativeTaskId))
      return send(res,409,{code:'OPENCODE_RECOVERY_SESSION_INVALID'});
     renameSync(recovery,join(dir,'opencode'));
    }else{
    const cline=join(dir,'cline');mkdirSync(cline,{mode:0o700});
    const data=join(cline,'data');
    renameSync(recovery,data);
    if(!restored)await relocateCodingHistory(data,b.priorHostSessionId,b.resumeNativeTaskId);
    }
   }
   if(config.analysisMetadataPath&&Array.isArray(b.disclosedSkillFiles)&&b.disclosedSkillFiles.length)
    writeFileSync(join(dir,'disclosed-skills.json'),JSON.stringify(b.disclosedSkillFiles),{flag:'wx',mode:0o444});
   const s={id,dir,workspaceRef:b.workspaceRef,editTool:b.editTool??'editor',workspace:realpathSync(config.workspaces[b.workspaceRef]),status:'starting',epoch:randomUUID(),revision:0,commands:Object.create(null),journal:new Journal(join(dir,'events.jsonl')),subscribers:new Set(),acks:new Map(),resumeNativeTaskId:b.resumeNativeTaskId,userContinuation:b.userContinuation===true,recoveredCompletion:restored,codingDeliveryBaseline:b.codingDeliveryBaseline,codingDeliveryInputDigests:b.codingDeliveryInputDigests};
   sessions.set(id,s);persist(s);emit(s,'session.created',{workspaceRef:b.workspaceRef});startWorker(s).catch(e=>failure(s,e));
   return send(res,201,{sessionId:id,status:s.status,epoch:s.epoch});
  }
  if(parts[0]==='v1'&&parts[1]==='permissions'&&parts[3]==='respond'&&method==='POST'){
   const p=permissions.get(parts[2]);if(!p)return send(res,404,{code:'NOT_FOUND'});const b=await body(req);if(!['approve','deny'].includes(b.decision))return send(res,400,{code:'INVALID_DECISION'});
   return send(res,200,await respond(sessions.get(p.sessionId),p,b.decision,b.reason));
  }
  if(parts[0]!=='v1'||parts[1]!=='sessions')return send(res,404,{code:'NOT_FOUND'});
  const s=sessions.get(parts[2]);if(!s)return send(res,404,{code:'NOT_FOUND'});
  if(s.persistenceFailed&&parts[3]!=='cancel')return send(res,503,{code:'SESSION_PERSISTENCE_FAILED'});
  if(method==='GET'&&(parts.length===3||parts[3]==='status')){
   const engine=s.openCode?{engineType:'OPENCODE',engineVersion:s.openCode.version}:
    s.taskClient?{engineType:'CLINE',engineVersion:'4.1.28'}:{};
   return send(res,200,{sessionId:s.id,status:s.status,messageReceipts:true,turnFencing:true,taskId:s.taskId,nativeSessionId:s.nativeSessionId,epoch:s.epoch,revision:s.revision,lastEventId:s.journal.lastEventId,failure:s.failure,publishedAnalysisReceipt:s.publishedAnalysisReceipt,codingDelivery:!!config.codingDeliveryTypes,...engine,pendingPermissions:[...permissions.values()].filter(p=>p.sessionId===s.id&&p.state==='pending').map(({timer,...p})=>redact(p))});
  }
  if(method==='GET'&&parts[3]==='message-receipt'){
   const key=req.headers['idempotency-key'];
   if(typeof key!=='string'||!key||key.length>128)return send(res,400,{code:'IDEMPOTENCY_KEY_REQUIRED'});
   return send(res,200,{messageId:key,receipt:Object.hasOwn(s.commands,key)?s.commands[key].response:null});
  }
  if(parts[3]==='events'&&method==='GET'){
   const last=req.headers['last-event-id']??url.searchParams.get('after')??'0';const events=s.journal.after(last);
   if(req.headers.accept==='application/json')return send(res,200,{events});
   res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-cache','connection':'keep-alive'});
   for(const e of events)res.write(`id: ${e.eventId}\nevent: ${e.eventType}\ndata: ${JSON.stringify(e)}\n\n`);
   s.subscribers.add(res);const heartbeat=setInterval(()=>res.write(': heartbeat\n\n'),15000);req.on('close',()=>{clearInterval(heartbeat);s.subscribers.delete(res);});return;
  }
  if(parts[3]==='questions'&&parts.length===4&&['GET','POST'].includes(method)){
   const questions=s.openCode?.questions;
   if(!questions)return send(res,404,{code:'NATIVE_QUESTIONS_UNAVAILABLE'});
   if(method==='POST'&&!['running','turn_completed'].includes(s.status))
    return send(res,409,{code:'NATIVE_QUESTION_TASK_STOPPED'});
   const signal=AbortSignal.timeout(4000);
   const data=method==='GET'?await questions.list(signal):await questions.respond(await body(req),signal);
   return send(res,200,{data});
  }
  if(parts[3]==='messages'&&method==='GET'){
   const events=[];
   for(const event of s.journal.readAfter())if(event.eventType==='native.event'&&event.payload.type==='agent_event')events.push(event);
   return send(res,200,{events});
  }
  if(parts[3]==='diff'&&method==='GET'){
   if(!existsSync(join(s.workspace,'.git')))return send(res,409,{code:'DIFF_BASELINE_UNAVAILABLE'});
   const options={cwd:s.workspace,encoding:'utf8',maxBuffer:8*1024*1024,
    ...(config.coreUid!==undefined?{uid:config.coreUid,gid:config.coreGid}:{})};
   const baseline=spawnSync('git',['rev-parse','--verify','HEAD^{commit}'],options);
   if(baseline.status!==0)return send(res,409,{code:'DIFF_BASELINE_UNAVAILABLE'});
   const r=spawnSync('git',['diff','--no-ext-diff','--no-textconv','HEAD','--'],options);
   if(r.status!==0)throw Error(r.error?.message??r.stderr);
   return send(res,200,{patch:r.stdout,sha256:digest(r.stdout)});
  }
  if(parts[3]==='artifacts'&&method==='GET')return send(res,200,{artifacts:s.delivery?.artifacts??[],deliveryValidated:false,acceptanceStatus:'PENDING_RUNTIME_VALIDATION'});
  if(parts[3]==='delivery-content'&&method==='POST'){
   if(!config.deliveryBinding||!['turn_completed','sealed'].includes(s.status)||!s.delivery)return send(res,409,{code:'REVIEWABLE_DELIVERY_REQUIRED'});
   const b=await body(req),artifact=s.delivery.artifacts.find(a=>a.path===b.path);
   if(b.deliveryVersion!==s.delivery.deliveryVersion||!artifact)return send(res,409,{code:'DELIVERY_CONTENT_BINDING_MISMATCH'});
   if(artifact.size>8*1024*1024)return send(res,413,{code:'REVIEW_CONTENT_EXCEEDS_8_MIB_USE_S3_DELIVERY'});
   const root=realpathSync(s.workspace),path=realpathSync(join(root,artifact.path));
   if(!path.startsWith(root+'/'))return send(res,409,{code:'DELIVERY_PATH_CHANGED'});
   const fd=openSync(path,'r'),buffer=Buffer.alloc(artifact.size+1);let used=0;
   try{while(used<buffer.length){const n=readSync(fd,buffer,used,buffer.length-used,null);if(!n)break;used+=n;}}finally{closeSync(fd);}
   const data=buffer.subarray(0,used),sha256=createHash('sha256').update(data).digest('hex');
   if(data.length!==artifact.size||sha256!==artifact.sha256)return send(res,409,{code:'DELIVERY_CONTENT_CHANGED'});
   emit(s,'delivery.content.reviewed',{path:artifact.path,deliveryVersion:b.deliveryVersion,size:data.length,sha256});
   return send(res,200,{path:artifact.path,size:data.length,sha256,encoding:'base64',data:data.toString('base64')});
  }
  if(['delivery','delivery-preview'].includes(parts[3])&&method==='POST'){
   if(!config.deliveryBinding)return send(res,409,{code:'TRUSTED_DELIVERY_BINDING_REQUIRED'});
   const preview=parts[3]==='delivery-preview';
   if(preview&&config.allowDeliveryPreview!==true)return send(res,409,{code:'DELIVERY_PREVIEW_NOT_ENABLED'});
   if(s.status!==(preview?'turn_completed':'sealed'))return send(res,409,{code:preview?'ONLY_COMPLETED_TURN_CAN_BE_REVIEWED':'SEAL_COMPLETED_WORKER_BEFORE_DELIVERY'});
   const b=await body(req);
   const version=b.deliveryVersion??s.delivery?.deliveryVersion??config.deliveryBinding.deliveryVersion;
   if(typeof version!=='string'||!version.match(/^[A-Za-z0-9_-]{1,96}$/))return send(res,400,{code:'INVALID_DELIVERY_VERSION'});
   if(!preview&&s.delivery&&version!==s.delivery.deliveryVersion)return send(res,409,{code:'SEAL_DELIVERY_VERSION_MISMATCH'});
   let files=config.openCodeStudio ? [{path:'output/studio-proposal.json',type:'RESULT'}] : b.files;
   if(config.codingDeliveryTypes){
    const outputRule=deliveryRulesFor(config)?.find(rule=>rule.directory==='output');
    try{files=await discoverCodingDelivery(s.workspace,config.codingDeliveryTypes,s.codingDeliveryBaseline,s.codingDeliveryInputDigests,outputRule);}
    catch(error){
     const missing=error.code==='CODING_ARTIFACT_REQUIRED';
     emit(s,'delivery.inventory.rejected',{deliveryVersion:version,reason:missing?'CODING_ARTIFACT_REQUIRED':'CODING_DELIVERY_INVENTORY_FAILED',message:redact(error.message)});
     if(missing)return send(res,422,{code:error.code,message:redact(error.message)});
     if(error.code)return send(res,503,{code:'CODING_DELIVERY_INVENTORY_UNAVAILABLE'});
     return send(res,409,{code:'CODING_DELIVERY_INVENTORY_FAILED',message:redact(error.message)});
    }
   }else if(!config.openCodeStudio&&config.requireDeliverySelection===true){
    const rules=deliveryRulesFor(config);
    try{files=rules?await discoverContractDelivery(s.workspace,rules,undefined,config.engineType==='OPENCODE'):await readDeliverySelection(s.workspace);}
    catch(error){
     const code=error.code==='ARTIFACT_REQUIRED'?'ARTIFACT_REQUIRED':'DELIVERY_SELECTION_INVALID';
     emit(s,'delivery.selection.invalid',{deliveryVersion:version,message:error.message,selectionSha256:error.selectionSha256??null,source:'HOST_DELIVERY_PROTOCOL'});
     return send(res,422,{code,message:redact(error.message),selectionSha256:error.selectionSha256??null});
    }
   }
   let manifest;
   try{manifest=await buildDeliveryManifest({workspace:s.workspace,binding:{...config.deliveryBinding,deliveryVersion:version},session:s,files});}
   catch(error){
    if(config.requireDeliverySelection!==true||!error.deliveryContentError)throw error;
    emit(s,'delivery.selection.invalid',{deliveryVersion:version,message:error.message,source:'HOST_DELIVERY_PROTOCOL'});
    return send(res,config.codingDeliveryTypes?409:422,{code:'DELIVERY_CONTENT_INVALID',message:redact(error.message)});
   }
   // This endpoint prepares an inventory only. Runtime must independently verify
   // immutable Silo versions and its current run fence before formal acceptance.
   if((config.codingDeliveryTypes||deliveryRulesFor(config))&&!preview&&s.delivery&&JSON.stringify(s.delivery.artifacts)!==JSON.stringify(manifest.artifacts))
    return send(res,409,{code:'DELIVERY_CONTENT_CHANGED_SINCE_PREVIEW'});
   // A confined OpenCode workspace has a protected root. The Silo path
   // consumes the host manifest from session state rather than a workspace file.
   s.delivery=config.openCodeOciShell===true||(preview&&config.codingDeliveryTypes)
    ?manifest:await writeDeliveryManifest(s.workspace,manifest);
   persist(s);
   emit(s,preview?'delivery.previewed':'delivery.prepared',{artifacts:manifest.artifacts,deliveryVersion:version,acceptanceStatus:manifest.acceptanceStatus});
   return send(res,200,manifest);
  }
  if(parts[3]==='seal'&&method==='POST'){
   if(!config.deliveryBinding)return send(res,409,{code:'TRUSTED_DELIVERY_BINDING_REQUIRED'});
   if(s.status==='sealed')return send(res,200,{status:s.status});
   if(s.sealBusy||!['turn_completed','sealing'].includes(s.status))return send(res,409,{code:'ONLY_COMPLETED_TURN_CAN_BE_SEALED'});
   s.sealBusy=true;
   try{await cancel(s,{seal:true});return send(res,s.status==='sealed'?200:503,{status:s.status});}
   finally{s.sealBusy=false;}
  }
  if(parts[3]==='messages'&&method==='POST'){
   const b=await body(req),key=req.headers['idempotency-key'];if(!key||typeof b.text!=='string'||!b.text.trim())return send(res,400,{code:'TEXT_AND_IDEMPOTENCY_KEY_REQUIRED'});
   if(key.length>128)return send(res,400,{code:'INVALID_IDEMPOTENCY_KEY'});
   if(Object.hasOwn(s.commands,key))return send(res,s.commands[key].hash===digest(b)?202:409,s.commands[key].hash===digest(b)?s.commands[key].response:{code:'IDEMPOTENCY_CONFLICT'});
   if(Object.hasOwn(b,'continuation')&&!matchesCompletedTurn(s,b.continuation))
    return send(res,409,{code:'CONTINUATION_TURN_MISMATCH'});
   if(s.status==='awaiting_input'){
    if(b.interactionId!==s.question?.questionId)return send(res,409,{code:'INTERACTION_MISMATCH'});
    const response={taskId:s.taskId,status:'accepted'};Object.defineProperty(s.commands,key,{value:{hash:digest(b),response},enumerable:true});status(s,'running');s.worker.send({kind:'question.respond',epoch:s.epoch,questionId:s.question.questionId,text:b.text});s.question=null;emit(s,'interaction.resolved',{});return send(res,202,response);
   }
   if(!s.workerReady||!['idle','turn_completed'].includes(s.status))return send(res,409,{code:'SESSION_BUSY_OR_UNAVAILABLE',status:s.status});
   if(config.publishedAnalysisProgram&&s.status!=='idle')return send(res,409,{code:'PUBLISHED_PROGRAM_ALREADY_EXECUTED'});
   if(s.delivery){emit(s,'delivery.revision.started',{previousDeliveryVersion:s.delivery.deliveryVersion});s.delivery=null;}
   s.taskId=randomUUID();const response={taskId:s.taskId,status:'accepted'};Object.defineProperty(s.commands,key,{value:{hash:digest(b),response},enumerable:true});status(s,'running');emit(s,'task.accepted',{messageId:key});send(res,202,response);
   if(s.openCode){
    let preview;
    const singleReport=htmlReportOnly(config);
    const deliveryHint = s.openCode.reportSections
      ? '\nFor reportMarkdown delivery use runtime_report_section({index:1,markdown:...,final:true}) for up to 1600 characters. For longer reports send sequential chunks with final=false and index from the previous next value. Set final=true on the last chunk.'
      : singleReport
      ? '\nDeliver one self-contained HTML under output/ unless the user requests other files. The listed formats are alternatives. No separate Markdown, result row, JSON summary or manifest is required. Include sources, scope and limitations inside the report before preview (sourceNote). After a successful desktop check, if complete, finish with a brief answer.'
      : config.analysisMetadataPath && !config.nativeAnalysisText
      ? '\nPut requested analysis results under output/result and charts under output/chart.'
      : '';
    let studioDraft=Promise.resolve();
    const publishDraft=async()=>{
     const files=await studioSourceDraft(s.workspace,s.studioBaseline,'.py');
     const revision=digest(files);
     if(s.status==='running'&&revision!==s.studioRevision){
      s.studioRevision=revision;
      emit(s,'studio.draft.updated',{revision,files});
     }
     return files;
    };
    const toolNames=new Map(),review=reviewSteps();
    const textEvents=openCodeTextEvents((type,payload)=>emit(s,type,payload));
    s.openCode.turn(key,b.text+deliveryHint,event=>{
     if(s.status!=='running')return;
     textEvents(event);
     const {sessionID}=event.data;
     if(sessionID!==s.openCode.id){
      const lifecycle={
       'session.created':'created','session.forked':'created','session.execution.started':'running',
       'session.execution.succeeded':'completed','session.execution.failed':'failed','session.execution.interrupted':'cancelled',
      }[event.type];
      if(lifecycle)emit(s,'agent.child.session',{nativeSessionId:sessionID,parentSessionId:event.data.parentID,state:lifecycle});
     }
     const callKey=sessionID+':'+event.data.id;
     if(event.type==='runtime.shell.result'){
      const {id,shellID,success,state,exitCode,truncated}=event.data;
      emit(s,success?'tool.completed':'tool.failed',{
       toolName:'shell',toolCallId:id,nativeSessionId:sessionID,shellID,exitCode,truncated,
       ...(success?{output:'Background Shell completed'}:{error:'Background Shell '+state+
         (exitCode===undefined?' without confirmed exit':' with exit code '+exitCode)}),
      });
      toolNames.delete(callKey);
      return;
     }
     if(event.type==='session.tool.input.started'&&typeof event.data.name==='string'&&toolNames.size<1024)
      toolNames.set(callKey,{name:event.data.name});
     const invocation=toolNames.get(callKey),toolName=invocation?.name;
     if(toolName&&event.type==='session.tool.called'){
      if(toolName==='runtime_python_execute'){
       invocation.path=event.data.input?.path;invocation.startedAt=Date.now();
      }
      emit(s,'tool.started',{toolName,toolCallId:event.data.id,nativeSessionId:sessionID,input:event.data.input,...review.start(sessionID,invocation,event.data.input)});
     }
     if(toolName&&['session.tool.success','session.tool.failed'].includes(event.type)){
      const content=event.data.content;
      const output=Array.isArray(content)?content.filter(item=>item.type==='text').map(item=>item.text).join('\n')
       :typeof content==='string'?content:undefined;
      const python=toolName==='runtime_python_execute', shell=['shell','bash'].includes(toolName);
      const result=python?openCodePythonResult(output):undefined;
      const failure=openCodeToolFailure(event,{python,shell,output,process:result});
      if(singleReport && toolName==='runtime_browser_test' && sessionID===s.openCode.id){
       const proof=!failure && event.type==='session.tool.success' && desktopProof(output);
       preview=proof ? {proof,at:Date.now()} : undefined;
      }
      const safeDiagnostic=value=>redactDiagnosticText(value,[openCodeLocalCredential]);
      emit(s,failure?'tool.failed':'tool.completed',{
       toolName,toolCallId:event.data.id,nativeSessionId:sessionID,
       ...review.finish(sessionID,event.data.id,invocation,failure),...executionFacts(toolName,output,failure),
       ...(failure?{error:auditToolError(failure.error,safeDiagnostic),
        stderr:safeDiagnostic(failure.stderr)?.slice(-4096),exitCode:failure.exitCode,signal:failure.signal}
        :{output:output?.slice(0,16384)}),
      });
      if(invocation.startedAt)recordOpenCodePython(s,invocation,result);
      if(config.openCodeStudio==='PYTHON'&&event.type==='session.tool.success'&&['edit','write','patch'].includes(toolName))
       studioDraft=studioDraft.then(publishDraft).catch(()=>{});
      toolNames.delete(callKey);
     }
     if(event.type==='session.skill.activated')
      emit(s,'skills.loaded',{name:event.data.name});
    }).then(async text=>{
     if(s.status!=='running')return;
     if(config.openCodeStudio){
      await studioDraft;
      const python=config.openCodeStudio==='PYTHON';
      const files=python?await publishDraft():await studioSourceDraft(s.workspace,new Map(),'.sql');
      if(s.status!=='running')return;
      await writeStudioProposal(s.workspace,files,text,python?'python':'sql');
     }
     if(s.status!=='running')return;
     await checkDeliveredPage(s,preview);
     if(s.status!=='running')return;
     status(s,'turn_completed');emit(s,'turn.completed',{reason:'completed',text,deliveryValidated:false});
    }).catch(error=>failure(s,error));
    return;
   }
   if(config.publishedAnalysisProgram){runPublishedAnalysis(s);return;}
   const isNew=!s.nativeSessionId;
   const contextPaths=s.analysisContextPaths;
   const taskText=isNew&&contextPaths?b.text+'\n\nAuthorized dataset catalog: '+contextPaths[1]+
    '. Optional dataset profile: '+contextPaths[2]+'.':b.text;
   const operation=isNew?rpc(s.taskClient,'newTask',{text:taskText,images:[],files:[]}):rpc(s.taskClient,'askResponse',{responseType:'messageResponse',text:taskText,images:[],files:[]});
   operation.then(result=>{if(isNew&&!result.value)throw Error('Native newTask returned empty ID');
    if(s.userContinuation&&result.value&&result.value!==s.resumeNativeTaskId)throw Error('Cline changed the restored Native history identity');
    if(result.value)s.nativeSessionId=result.value;persist(s);emit(s,'task.started',{nativeSessionId:s.nativeSessionId});}).catch(e=>failure(s,e));return;
  }
  if(parts[3]==='cancel'&&method==='POST'){
   if(['sealing','sealed'].includes(s.status))return send(res,409,{code:'DELIVERY_SEAL_ALREADY_STARTED'});
   if(s.status==='cancelled')return send(res,200,{status:'cancelled'});if(s.status==='cancelling')return send(res,202,{status:'cancelling'});
   if(!s.worker&&!s.openCode&&!s.recoveredCompletion)return send(res,409,{code:'NO_OWNED_WORKER'});send(res,202,{status:'cancelling'});cancel(s).catch(e=>failure(s,e));return;
  }
  send(res,404,{code:'NOT_FOUND'});
 }catch(error){if(!res.headersSent)send(res,error.status??500,{code:'REQUEST_FAILED',message:redact(error.message)});else res.end();}
});
server.listen(config.socketPath?{path:config.socketPath}:{port:config.port??18326,host:config.host??'127.0.0.1'},()=>console.log(JSON.stringify({event:'listening',transport:config.socketPath?'private-unix-socket':'http',port:config.port??18326,upstream:'v4.1.28',mode:'single-worker'})));
async function shutdown(){server.close();for(const s of sessions.values())if((s.openCode||s.worker?.exitCode===null)&&!['cancelled','sealed'].includes(s.status))await cancel(s,{hostShutdown:true});process.exit(0);}
process.on('SIGTERM',shutdown);process.on('SIGINT',shutdown);
