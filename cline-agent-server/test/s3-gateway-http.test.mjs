// HTTP/Unix transport and fencing fixture with scripted upstream SSE responses.
import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtemp,mkdir,writeFile,readFile,rm} from 'node:fs/promises';
import {join,dirname} from 'node:path';
import {tmpdir} from 'node:os';
import {fileURLToPath} from 'node:url';
import {createHash,createHmac} from 'node:crypto';
import {runtimeModelProfile,signContract} from '../src/task-contract.mjs';
import {inputManifestHash,jsonHash} from '../src/s3-task-transport.mjs';
import {interpretationPlanArtifact} from '../src/delivery-manifest.mjs';

const pause=ms=>new Promise(r=>setTimeout(r,ms));
const listen=(server,address)=>new Promise(r=>server.listen(address,r));
const close=server=>new Promise(r=>{server.close(r);server.closeAllConnections?.();});
for(const scenario of ['delivery','planning-submission','autonomous-analysis','published-analysis','cancel-upload','cancel-model','published-model','account-unavailable','worker-exit','native-failure','recovery-archive','seal-restart','seal-early-restart','settlement-restart','child-budget','admission-disconnect','silo-outage'])test('S3 gateway HTTP '+scenario+' preserves SSE and rejects cross-task access',{
 skip:process.platform==='win32'||process.getuid?.()!==0?'Linux/root Unix-socket integration fixture':false,
},async()=>{
 const cancelUpload=scenario==='cancel-upload';
 const planning=scenario==='planning-submission';
 const direct=scenario==='published-analysis';
 const autonomous=scenario==='autonomous-analysis';
 const analysis=direct||autonomous;
 const published=planning||['published-model','settlement-restart','child-budget','admission-disconnect'].includes(scenario);
 const gatewayEntry=scenario==='published-model'?process.env.TEST_LOCAL_GATEWAY_ENTRY:undefined;
 const root=await mkdtemp(join(tmpdir(),'s3gw-')),workers=join(root,'w'),states=join(root,'s');
 await mkdir(workers);await mkdir(states);
 const hash=x=>createHash('sha256').update(x).digest('hex');
 let workerId,brokerToken,manifest,nativeState='idle',stopped=false,blockUploads=false,releaseUpload,submitEvent=false;
 const nativeIdentity={sessionId:'native-session',nativeSessionId:'core-session',taskId:'native-task',epoch:'epoch'};
 const dataset={datasetReference:'fixture-dataset',sha256:hash('a,b\n'),rowCount:1,inputStatus:'DELIVERED_SNAPSHOT'};
 const program={analysisId:'fixture',version:'1.0.0',sdkVersion:'0.1.0',artifactSha256:hash('source'),
  invocationId:'execute-1',inputs:[{datasetReference:dataset.datasetReference}]};
 const directFiles={
  'data-supply-manifest.json':JSON.stringify({datasets:[dataset]}),
  'published-analysis-program.json':JSON.stringify(program),
 };
 const directResult=JSON.stringify({reportMarkdown:'Fixture result'});
 const directReport=autonomous?'<!doctype html><title>Fixture</title><h1>Fixture report</h1>':'Fixture report';
 const reportExt=autonomous?'html':'md';
 const reportPath='output/report/report.'+reportExt;
 let sentNativeText,submitCallId='submit-call';
 const backlogSize=5000;
 let planContents='{}';
 let storageAvailable=scenario!=='silo-outage';
 const uploads=[];
 const s3=http.createServer(async(req,res)=>{
  if(req.method==='GET'){
   const data=Buffer.from(directFiles[new URL(req.url,'http://localhost').pathname.split('/').at(-1)]??'a,b\n');
   res.writeHead(206,{'content-range':'bytes 0-'+(data.length-1)+'/'+data.length});res.end(data);return;
  }
  const chunks=[];for await(const b of req)chunks.push(b);
  if(!storageAvailable){res.writeHead(503);res.end();return;}
  uploads.push({path:req.url,bytes:Buffer.concat(chunks)});
  if(blockUploads)await new Promise(r=>{releaseUpload=r;});
  res.writeHead(200,{'x-amz-version-id':'immutable-'+uploads.length});res.end();
 });await listen(s3,{host:'127.0.0.1',port:0});
 const origin='http://127.0.0.1:'+s3.address().port;
 let activeProviderRequest,observedUpstream,gateway,gatewayBase,providerCalls=0,admitModel=true;
 const provider=http.createServer(async(req,res)=>{
  providerCalls++;
  const chunks=[];for await(const data of req)chunks.push(data);
  const body=JSON.parse(Buffer.concat(chunks)),mode=body.messages[0].content;
  observedUpstream={path:req.url,authorization:req.headers.authorization,model:body.model};
  if(scenario==='account-unavailable'&&providerCalls===16){
   res.writeHead(400,{'content-type':'application/json'});
   return res.end(JSON.stringify({error:{code:'account_arrearage',message:'Synthetic account failure'}}));
  }
  if(gatewayEntry&&!body.stream){
   res.writeHead(200,{'content-type':'application/json'});
   return res.end(JSON.stringify({id:'offline',object:'chat.completion',model:body.model,created:1,
    choices:[{index:0,message:{role:'assistant',content:'fixture reply'},finish_reason:'stop'}]}));
  }
  if(gatewayEntry){
   res.writeHead(200,{'content-type':'text/event-stream'});
   for(const choice of [{index:0,delta:{role:'assistant',content:'fixture delta'}},{index:0,delta:{},finish_reason:'stop'}]){
    res.write('data: '+JSON.stringify({id:'offline',object:'chat.completion.chunk',created:1,model:body.model,choices:[choice]})+'\n\n');
   }
   return res.end('data: [DONE]\n\n');
  }
  res.on('close',()=>{if(activeProviderRequest?.mode===mode)activeProviderRequest.closed=true;});
  if(mode.startsWith('hold-'))activeProviderRequest={mode,closed:false};
  if(mode==='hold-headers')return;
  res.writeHead(200,{'content-type':'text/event-stream'});
  if(mode==='hold-no-delta'){res.write(': heartbeat\n\n');return;}
  res.write('data: '+JSON.stringify({choices:[{delta:{content:'fixture delta'}}]})+'\n\n');
  if(mode==='hold-idle')return;
  if(mode==='hold-completed'){
   res.write('data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"total_tokens":17}}\n\n');
   res.write('data: [DONE]\n\n');
   return;
  }
  if(mode==='reset')activeProviderRequest={mode,interrupt:()=>res.destroy()};
  else res.end('data: [DONE]\n\n');
 });await listen(provider,{host:'127.0.0.1',port:0});
 let token,settlementAvailable=scenario!=='settlement-restart',failNativeDelivery=scenario==='seal-early-restart';
 const authorityPaths=[], modelAdmissions=[],modelSettlements=[];
 const authority=http.createServer(async(req,res)=>{
  if(req.headers.authorization!=='Bearer '+token){res.writeHead(403);res.end();return;}
  authorityPaths.push(req.url);
  if(req.url.endsWith('/model-admission')||req.url.endsWith('/model-settlement')){
   const chunks=[];for await(const chunk of req)chunks.push(chunk);
   const value=JSON.parse(Buffer.concat(chunks));
   if(req.url.endsWith('/model-settlement')){
    modelSettlements.push(value);res.writeHead(settlementAvailable?204:503);res.end();return;
   }
   modelAdmissions.push(value);
   if(scenario==='child-budget'){
    res.writeHead(429,{'X-Runtime-Model-Rejection':'RUNTIME_CHILD_BUDGET_EXHAUSTED'});
    res.end();return;
   }
   if(scenario==='admission-disconnect'){res.destroy();return;}
   res.writeHead(admitModel?204:403);res.end();return;
  }
  res.setHeader('content-type','application/json');
  res.end(JSON.stringify(req.url.endsWith('/model')?{model:'qwen-3.6-plus',
   baseUrl:gatewayBase??('http://127.0.0.1:'+provider.address().port+'/v1'),apiKey:'gateway-fixture-key-long'}:{packages:[]}));
 });await listen(authority,{host:'127.0.0.1',port:0});
 const native=http.createServer(async(req,res)=>{
  const chunks=[];for await(const b of req)chunks.push(b);const b=JSON.parse(Buffer.concat(chunks).toString()||'{}');let value;
  if(req.url==='/health/ready')value={ready:true};
  else if(req.url==='/v1/sessions')value={sessionId:'native-session'};
  else if(req.url.endsWith('/status'))value={status:nativeState,pendingPermissions:[],...(planning||analysis?nativeIdentity:{}),
   ...(nativeState==='failed'&&scenario==='native-failure'?{failure:{engine:'OPENCODE',outcome:'interrupted',reason:'inactivity',message:'OpenCode execution interrupted'}}:{}),
   ...(direct&&nativeState==='turn_completed'?{publishedAnalysisReceipt:{...program,inputs:[dataset],
    schemaVersion:'native-analysis-receipt.v1',status:'SUCCEEDED',tool:'analysis.execute',inputSnapshotVersion:'fixed',
    resultSha256:hash(directResult),durationMs:37}}:{})};
  else if((planning||autonomous)&&req.url.includes('/events?after='))value={events:submitEvent?[{
   ...nativeIdentity,eventType:'tool.started',payload:{toolName:'submit_and_exit',toolCallId:submitCallId}
  }]:[]};
  else if(req.url.endsWith('/message-receipt'))value={messageId:req.headers['idempotency-key'],
   receipt:nativeState==='idle'?null:{status:'accepted',taskId:'native-task'}};
  else if(req.url.endsWith('/messages')){
   nativeState=autonomous?'running':'turn_completed';value={status:'accepted'};
   sentNativeText=b.text;
   const workspace=join(workers,workerId,'workspace');
   if(direct){
    await mkdir(join(workspace,'output/result'),{recursive:true});
    await mkdir(join(workspace,'output/report'),{recursive:true});
    await writeFile(join(workspace,'output/result/result.json'),directResult);
    await writeFile(join(workspace,reportPath),directReport);
   }else if(!autonomous)await writeFile(join(workspace,'business.py'),'fixture');
  }else if(req.url.endsWith('/seal')){nativeState='sealed';value={status:nativeState};}
  else if(planning&&req.url.endsWith('/delivery-content')){
   value={path:interpretationPlanArtifact.path,encoding:'base64',size:Buffer.byteLength(planContents),
    data:Buffer.from(planContents).toString('base64')};
  }
  else if(req.url.endsWith('/delivery')||(planning||analysis)&&req.url.endsWith('/delivery-preview')){
   if(failNativeDelivery){failNativeDelivery=false;res.writeHead(503);res.end('{}');return;}
   const artifact=planning?{...interpretationPlanArtifact,size:planContents.length,sha256:hash(planContents)}:
    {path:'business.py',type:'SOURCE',size:7,sha256:hash('fixture')};
   const artifacts=analysis?[
    {path:reportPath,type:'REPORT',size:directReport.length,sha256:hash(directReport)},
    {path:'output/result/result.json',type:'RESULT',size:directResult.length,sha256:hash(directResult)},
   ]:[artifact];
   manifest={schemaVersion:'coding_node_delivery.v1',deliveryVersion:b.deliveryVersion,artifacts,
    ...(planning||analysis?{sessionId:nativeIdentity.sessionId,epoch:nativeIdentity.epoch}:{})};value=manifest;
  }else if(req.url.endsWith('/cancel')){nativeState='cancelled';value={status:nativeState};}
  else{res.writeHead(404);res.end('{}');return;}
  res.writeHead(200,{'content-type':'application/json'});res.end(JSON.stringify(value));
 });
 const executor=http.createServer(async(req,res)=>{
  const chunks=[];for await(const b of req)chunks.push(b);const b=JSON.parse(Buffer.concat(chunks).toString()||'{}');let value;
  if(req.url==='/internal/workers'){
   workerId=b.workerId;brokerToken=b.brokerToken;
   for(const dir of ['workspace','state/native-session','bridge'])await mkdir(join(workers,workerId,dir),{recursive:true});
   const backlog=direct?Array.from({length:backlogSize},(_,index)=>JSON.stringify({eventId:String(index+1),eventType:'model.iteration.started'})).join('\n')+'\n':
    JSON.stringify({eventId:'1',eventType:'tool.failed',payload:{stderr:'TypeError: fixture'}})+'\n'+JSON.stringify({eventId:'2',eventType:'delivery.sealed',payload:{localStopConfirmed:true}})+'\n';
   await writeFile(join(workers,workerId,'state/native-session/events.jsonl'),backlog);
   await listen(native,join(workers,workerId,'bridge/worker.sock'));
   value={Id:'1'.repeat(64),resources:{enforced:true}};
  }else if(req.url.endsWith('/stop')||req.url==='/internal/tasks/revoke'){
   stopped=true;value={containerId:'1'.repeat(64),running:false,...(req.url==='/internal/tasks/revoke'?{allocationFenced:true}:{})};
  }
  else value={State:{Running:!stopped,Status:stopped?'exited':'running'},Config:{Labels:{'cline.workerId':workerId}}};
  res.writeHead(200,{'content-type':'application/json'});res.end(JSON.stringify(value));
 });await listen(executor,join(root,'executor.sock'));
 const cfg={workerImage:'sha256:'+'1'.repeat(64),workerRuntime:'cline-python311',workerRoot:workers,stateRoot:states,
  signingKey:'k'.repeat(64),executor:{socketPath:join(root,'executor.sock'),token:'private'},host:'127.0.0.1',port:0,maxWorkers:1,maxPerTenant:1,
  tenants:{tenant:{users:['user'],workspaces:{project:'/unused'},models:['model'],datasets:[],tools:['run_commands']}},
  modelProfiles:{model:{model:'fixture-model',baseUrl:'http://127.0.0.1:'+provider.address().port,apiKey:'never-used'}},
  s3:{allowedOrigins:[origin],maxInputBytes:1024,maxOutputBytes:1024}};
 const portServer=http.createServer();await listen(portServer,{host:'127.0.0.1',port:0});cfg.port=portServer.address().port;await close(portServer);
 const issuer='i'.repeat(64);
 if(published){
  const authorityBase='http://127.0.0.1:'+authority.address().port+'/internal/runtime/native-coding';
  cfg.issuerKeys={tenant:issuer};
  Object.assign(cfg.tenants.tenant,{runtimeModelAuthority:authorityBase+'/model',
   mcp:{authMode:'native-runtime',url:authorityBase+'/mcp'}});
 }
 if(planning||analysis)cfg.tenants.tenant.tools=['submit_and_exit'];
 const configFile=join(root,'config.json');await writeFile(configFile,JSON.stringify(cfg));
 let logs='';
 function launch(){
  const broker=spawn(process.execPath,[fileURLToPath(new URL('../src/governance-server.mjs',import.meta.url))],{env:{...process.env,CLINE_GOVERNANCE_CONFIG:configFile},stdio:['ignore','pipe','pipe']});
  broker.stdout.on('data',b=>logs+=b);broker.stderr.on('data',b=>logs+=b);
  return broker;
 }
 let child=launch();
 const base='http://127.0.0.1:'+cfg.port;
 const inputs=[{path:'input/data.csv',size:4,sha256:hash('a,b\n'),objectVersion:'v1',url:origin+'/bucket/tenant/task/run/input/data.csv?versionId=v1'}];
 if(analysis)for(const [index,[name,content]] of Object.entries(directFiles).filter(([name])=>direct||name==='data-supply-manifest.json').entries())inputs.push({
  path:'input/data/'+index+'/'+name,size:Buffer.byteLength(content),sha256:hash(content),objectVersion:'v1',
  url:origin+'/bucket/tenant/task/run/input/'+name+'?versionId=v1'});
 const contract={version:2,tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',workspaceRef:'project',modelProfile:'model',
  budgetPolicy:{status:'DEFERRED_STAGE_2_REVIEW'},toolPermissions:['run_commands'],dataPermissions:[],networkPolicy:'broker-only',expiresAt:Date.now()+60000,
  runtimeProfile:'native-python-silo-v1',deliveryBinding:{tenantId:'tenant',taskId:'task',runId:'run',inputSnapshotVersion:'fixed'},
  s3:{origin,inputPrefix:'/bucket/tenant/task/run/input/',outputPrefix:'/bucket/tenant/task/run/output/',inputManifestSha256:inputManifestHash(inputs)}};
 if(scenario==='recovery-archive')Object.assign(contract,{nativeTaskKind:'GENERIC',codingDeliveryTypes:['RESULT']});
 if(planning)Object.assign(contract,{nativeTaskKind:'INTERPRETATION_PLANNING',analysisModelBudget:true,toolPermissions:['submit_and_exit']});
 if(analysis)Object.assign(contract,{nativeTaskKind:'DATA_ANALYSIS',nodeArtifactContract:'data-analysis.v1',
  analysisMetadataPath:inputs[1].path,toolPermissions:['submit_and_exit'],
  deliveryRules:[['REPORT',reportExt],['RESULT','json']].map(([type,ext])=>({type,directory:'output/'+type.toLowerCase(),
   formats:[ext],minCount:1,maxCount:1,htmlCompanions:{}})),
  ...(direct?{publishedAnalysisProgram:Object.fromEntries(['path','size','sha256'].map(key=>[key,inputs[2][key]]))}:{})});
 if(published){
  contract.runtimeModel={logicalName:'Site gateway',providerModel:'qwen-3.6-plus'};
  contract.modelProfile=runtimeModelProfile(contract.runtimeModel);
  // Runtime checks the issued token byte-for-byte. JSON formatting must not affect the binding.
  const encoded=Buffer.from(JSON.stringify(contract,null,1)).toString('base64url');
  token=encoded+'.'+createHmac('sha256',issuer).update(encoded).digest('base64url');
 }else token=signContract(contract,cfg.signingKey);
 async function request(path,body,authorization=token){
  const response=await fetch(base+path,{method:body===undefined?'GET':'POST',headers:{authorization:'Bearer '+authorization,'content-type':'application/json','idempotency-key':'fixed'},body:body===undefined?undefined:JSON.stringify(body)});
  return {status:response.status,body:await response.json()};
 }
 function modelRequest(mode){
  const payload=JSON.stringify({model:published?'qwen-3.6-plus':'fixture-model',stream:true,messages:[{role:'user',content:mode}]});
  let client;
  const state={receivedResponse:false,text:''};
  const result=new Promise(resolve=>{
   client=http.request({socketPath:join(workers,workerId,'bridge/broker.sock'),path:'/model/v1/chat/completions',method:'POST',
    headers:{authorization:'Bearer '+brokerToken,'content-type':'application/json','content-length':Buffer.byteLength(payload)}},response=>{
     state.receivedResponse=true;
     response.on('error',()=>resolve(response.statusCode));response.on('end',()=>resolve(response.statusCode));
     response.on('data',chunk=>state.text+=chunk);
    });
   client.on('error',()=>resolve(null));client.setTimeout(3000,()=>client.destroy());client.end(payload);
  });
  return {client,result,state};
 }
 const receipts=async()=>{
  const path=join(states,'workers',workerId,'provider-events.jsonl');
  const lines=(await readFile(path,'utf8').catch(e=>{if(e.code==='ENOENT')return '';throw e;})).trim();
  return lines.split('\n').filter(Boolean).map(line=>JSON.parse(line)).filter(event=>event.eventType==='model.request.completed');
 };
 async function until(check){for(let i=0;i<150;i++){const value=await check();if(value)return value;await pause(20);}throw new Error('Timed out waiting for the Broker fixture');}
 async function restartBroker(){
  const exited=once(child,'exit');
  child.kill('SIGKILL');
  await exited;
  child=launch();
  await until(()=>fetch(base+'/health/live').then(r=>r.ok,()=>false));
 }
 try{
  if(gatewayEntry){
   const listeners=[http.createServer(),http.createServer()];
   await Promise.all(listeners.map(server=>listen(server,{host:'127.0.0.1',port:0})));
   const [apiPort,adminPort]=listeners.map(server=>server.address().port);
   await Promise.all(listeners.map(close));
   gatewayBase='http://127.0.0.1:'+apiPort+'/v1';
   const admin='http://127.0.0.1:'+adminPort+'/admin/';
   const providerOrigin='http://127.0.0.1:'+provider.address().port;
   gateway=spawn(process.execPath,[gatewayEntry],{env:{...process.env,GATEWAY_HTTP_ONLY:'true',
    HTTP_TEST_PORT:String(apiPort),ADMIN_PORT:String(adminPort),DATA_DIR:join(root,'gateway-data'),
    CONFIG_ENCRYPTION_KEY:'c'.repeat(64),ADMIN_PASSWORD:'fixture-only-admin-password',
    GATEWAY_API_KEY:'gateway-fixture-key-long',UPSTREAM_ALLOWED_ORIGINS:providerOrigin},
    stdio:['ignore','ignore','inherit']});
   await until(async()=>fetch(gatewayBase.replace(/\/v1$/,'/ready')).then(r=>r.ok,()=>false));
   const json={'content-type':'application/json'};
   const login=await fetch(admin+'login',{method:'POST',headers:json,body:JSON.stringify({password:'fixture-only-admin-password'})});
   assert.equal(login.status,200);
   const headers={...json,cookie:login.headers.get('set-cookie').split(';')[0]};
   const current=await (await fetch(admin+'config',{headers})).json();
   const saved=await fetch(admin+'config',{method:'PUT',headers,body:JSON.stringify({version:current.version,config:{
    services:[{id:'offline',name:'Offline upstream',origin:providerOrigin,apiKey:'fixture-upstream-auth'}],
    models:[{alias:'qwen-3.6-plus',service:'offline',upstream:'/models/Qwen3.6-35B-A3B'}]
   }})});
   assert.equal(saved.status,200,await saved.text());
   const direct=await fetch(gatewayBase+'/chat/completions',{method:'POST',headers:{...json,
    authorization:'Bearer gateway-fixture-key-long'},body:JSON.stringify({model:'qwen-3.6-plus',stream:false,
     messages:[{role:'user',content:'Direct path'}]})});
   assert.equal(direct.status,200);
   assert.equal((await direct.json()).choices[0].message.content,'fixture reply');
  }
  for(let i=0;i<100;i++){try{if((await fetch(base+'/health/live')).ok)break;}catch{}if(child.exitCode!==null)throw Error(logs);await pause(20);}
  assert.equal((await request('/v1/sessions',{inputs})).status,201);
  for(let i=0;i<100;i++){const r=await request('/v1/sessions/session/status');if(['READY','START_FAILED','RECOVERABLE'].includes(r.body.workerState))break;await pause(20);}
  const status=(await request('/v1/sessions/session/status')).body;
  assert.equal(status.workerState,'READY',JSON.stringify(status)+' '+logs);
  assert.equal(await readFile(join(workers,workerId,'workspace/input/data.csv'),'utf8'),'a,b\n');
  if(direct){
   assert.equal((await request('/v1/sessions/session/messages',{text:'execute approved program'})).status,200);
   const completed=await request('/v1/sessions/session/status');
   assert.equal(completed.status,200);
   assert.equal(completed.body.nodeValidation?.valid,true,JSON.stringify(completed.body));
   assert.equal((await request('/v1/sessions/session/delivery-preview',{deliveryVersion:'v1'})).status,200);
   await restartBroker();
   assert.equal((await request('/v1/sessions/session/status')).body.nodeValidation.valid,true);
   assert.equal((await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'})).status,200);
   const output=origin+contract.s3.outputPrefix;
   const plan={manifestSha256:jsonHash(manifest),artifacts:manifest.artifacts.map((item,index)=>
    ({path:item.path,parts:[{url:output+'part'+index}]})),manifestUrl:output+'manifest.json',evidenceUrl:output+'events.json'};
   storageAvailable=false;
   assert.equal((await request('/v1/sessions/session/upload',plan)).status,503);
   await restartBroker();
   storageAvailable=true;
   assert.equal((await request('/v1/sessions/session/upload',plan)).status,200);
   const originalLog=uploads.find(item=>item.path.endsWith('events.json'));
   assert.equal(JSON.parse(originalLog.bytes).events.length,backlogSize);
   const accepted=await request('/v1/sessions/session/acceptance',{
    manifestSha256:jsonHash(manifest),status:'PASSED',validationRef:'runtime-independent-verifier:fixture'});
   assert.equal(accepted.body.taskState,'RUNTIME_ACCEPTED');
   assert.equal(providerCalls,0);
   return;
  }
  if(planning||autonomous){
   const submission={verified:true,nativeContext:{nativeSessionId:'core-session',epoch:'epoch',nativeToolCallId:'submit-call'}};
   const submit=(payload,auth=brokerToken)=>new Promise((resolve,reject)=>{
    const req=http.request({socketPath:join(workers,workerId,'bridge/broker.sock'),path:'/native/submit',method:'POST',
     headers:{authorization:'Bearer '+auth,'content-type':'application/json'}},async response=>{
      try{const chunks=[];for await(const chunk of response)chunks.push(chunk);
       resolve({status:response.statusCode,body:JSON.parse(Buffer.concat(chunks))});}
      catch(error){reject(error);}
     });
    req.on('error',reject);req.setTimeout(3000,()=>req.destroy(Error('Planning submission timed out')));
    req.end(JSON.stringify(payload));
   });
   if(autonomous){
    const text='Analyze the supplied rows and deliver a report.';
    assert.equal((await request('/v1/sessions/session/messages',{text})).status,200);
    assert.equal(sentNativeText,text);
   }else nativeState='running';
   assert.equal((await submit(submission,'wrong-token')).status,401);
   assert.equal((await submit(submission)).status,403);
   submitEvent=true;
   assert.equal((await submit({...submission,nativeContext:{...submission.nativeContext,epoch:'old'}})).status,403);
   assert.equal((await submit(submission)).status,422);
   const workspace=join(workers,workerId,'workspace');
   if(autonomous){
    for(const [path,content] of [[reportPath,directReport],['output/result/result.json',directResult]]){
     await mkdir(join(workspace,path,'..'),{recursive:true});
     await writeFile(join(workspace,path),content);
    }
    submitCallId='submit-completed-files';
    submission.nativeContext.nativeToolCallId=submitCallId;
    assert.equal((await submit(submission)).status,200);
    nativeState='turn_completed';
    const preview=await request('/v1/sessions/session/delivery-preview',{deliveryVersion:'v1'});
    assert.equal(preview.status,200,JSON.stringify(preview.body));
    assert.deepEqual(preview.body.artifacts.map(a=>a.sha256),[hash(directReport),hash(directResult)]);
    assert.equal(providerCalls,0);
    return;
   }
   await mkdir(join(workspace,'output'));
   await writeFile(join(workspace,interpretationPlanArtifact.path),planContents);
   const preview=()=>request('/v1/sessions/session/delivery-preview',{deliveryVersion:'v1'});
   nativeState='turn_completed';
   assert.equal((await preview()).body.code,'DELIVERY_CONTENT_INVALID');
   nativeState='running';
   assert.deepEqual(await submit(submission),{status:200,body:{status:'SUBMITTED_FOR_RUNTIME_VALIDATION',sha256:hash(planContents)}});
   nativeState='turn_completed';
   assert.equal((await preview()).status,200);
   assert.equal(stopped,false);
   const checkpoint=(patch={})=>request('/v1/sessions/session/plan-checkpoint',{
    deliveryVersion:'v1',epoch:nativeIdentity.epoch,roundId:nativeIdentity.taskId,sha256:hash(planContents),...patch});
   assert.equal((await checkpoint({epoch:'old'})).status,409);
   nativeIdentity.taskId='another-turn';
   assert.equal((await preview()).status,422);
   assert.equal((await checkpoint()).status,409);
   assert.equal((await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'})).status,409);
   assert.equal(stopped,false);
   nativeState='running';
   assert.equal((await submit(submission)).status,200);
   nativeState='turn_completed';
   const validPlan=planContents;
   planContents='{"modifiedAfterSubmission":true}';
   assert.equal((await preview()).status,422);
   assert.equal(stopped,false);
   planContents=validPlan;
   assert.equal((await preview()).status,200);
   planContents='{"checkpointBytesChanged":true}';
   assert.equal((await checkpoint({sha256:hash(validPlan)})).status,409);
   planContents=validPlan;
   const staged=await checkpoint();
   assert.equal(staged.status,201,JSON.stringify(staged));
   assert.equal(staged.body.status,'PLAN_COMPLETED');
   assert.equal(staged.body.sha256,hash(planContents));
   assert.equal(staged.body.turn.taskId,'another-turn');
   assert.equal(staged.body.turn.epoch,nativeIdentity.epoch);
   for(let attempt=0;attempt<10;attempt++)
    assert.deepEqual(await checkpoint(),{status:200,body:staged.body});
   assert.equal((await checkpoint({deliveryVersion:'v2'})).status,409);
   const current=(await request('/v1/sessions/session/status')).body;
   assert.equal(current.taskState,'PLAN_COMPLETED');
   assert.deepEqual(current.planCheckpoint,staged.body);
   assert.equal(Object.hasOwn(current.planCheckpoint,'data'),false);
   const registry=JSON.parse(await readFile(join(states,'workers',workerId,'registry.json'),'utf8'));
   assert.deepEqual(registry.planCheckpoint,{receipt:staged.body,data:Buffer.from(validPlan).toString('base64')});
   const frozen=await request('/v1/sessions/session/plan-checkpoint-content');
   assert.deepEqual(frozen,{status:200,body:registry.planCheckpoint});
   assert.equal((await request('/v1/sessions/session/messages',{text:'Unbound continuation'})).status,409);
   assert.equal(stopped,false);
   const delivered=await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'});
   assert.equal(delivered.status,200,JSON.stringify(delivered));
   assert.equal(delivered.body.artifacts[0].sha256,hash(planContents));
   assert(stopped);
   assert.equal((await checkpoint()).status,409);
   return;
  }
  if(published){
   assert.deepEqual(authorityPaths,['/internal/runtime/native-coding/model','/internal/runtime/native-coding/skills']);
   const chat=modelRequest('published HTTP model');
   if(scenario==='child-budget'){
    assert.equal(await chat.result,403);
    assert.equal(JSON.parse(chat.state.text).code,'RUNTIME_CHILD_BUDGET_EXHAUSTED');
    assert.equal(providerCalls,0);
    assert.equal(modelSettlements.length,0);
    return;
   }
   if(scenario==='admission-disconnect'){
    assert.equal(await chat.result,502);
    const recovered=await until(()=>modelSettlements[0]);
    assert.deepEqual(recovered,{requestId:modelAdmissions[0].requestId,providerTokens:null,neverDispatched:true});
    assert.equal(providerCalls,0);
    assert.deepEqual(await receipts(),[]);
    return;
   }
   assert.equal(await chat.result,200);
   assert.match(chat.state.text,/fixture delta/);
   assert.match(chat.state.text,/\[DONE\]/);
   assert.deepEqual(observedUpstream,{path:'/v1/chat/completions',
    authorization:gatewayEntry?'Bearer fixture-upstream-auth':'Bearer gateway-fixture-key-long',
    model:gatewayEntry?'/models/Qwen3.6-35B-A3B':'qwen-3.6-plus'});
   const receipt=await until(async()=>(await receipts())[0]);
   assert.equal(receipt.status,'SUCCEEDED');
   const settled=await until(()=>modelSettlements[0]);
   assert.equal(receipt.requestId,modelAdmissions[0].requestId);
   assert.deepEqual(settled,{requestId:receipt.requestId,providerTokens:null,neverDispatched:false});
   if(scenario==='settlement-restart'){
    settlementAvailable=true;
    const attempts=modelSettlements.length;
    await restartBroker();
    await until(()=>modelSettlements.length>attempts);
    assert.deepEqual(modelSettlements.at(-1),settled);
    const queue=join(states,'workers',workerId,'model-settlement',receipt.requestId+'.json');
    await until(()=>readFile(queue).then(()=>false,e=>e.code==='ENOENT'));
    assert.equal(providerCalls,1);
    return;
   }
   const callsBeforeExpiry=providerCalls;
   admitModel=false;
   assert.equal(await modelRequest('expired identity').result,403);
   assert.equal(providerCalls,callsBeforeExpiry);
   assert.ok(!JSON.stringify(status).includes(token)&&!JSON.stringify(status).includes('gateway-fixture-key'));
   return;
  }
  if(scenario==='account-unavailable'){
   for(let n=1;n<=15;n++)assert.equal(await modelRequest('synthetic '+n).result,200);
   assert.equal(await modelRequest('synthetic 16').result,400);
   assert.equal(await modelRequest('new request after account failure').result,402);
   assert.equal(providerCalls,16);
   const usageReceipts=await until(async()=>{const seen=await receipts();return seen.length===16&&seen;});
   assert.equal(usageReceipts[15].providerErrorCode,'account_arrearage');
   return;
  }
  if(scenario==='worker-exit'){
   await close(native);
   assert.equal((await request('/v1/sessions/session/status')).status,503);
   stopped=true;
   const exit=await request('/v1/sessions/session/status');
   assert.equal(exit.status,200);
   assert.equal(exit.body.workerState,'STOPPED');
   assert.equal(exit.body.stopProof.running,false);
   assert.equal(exit.body.revoked,true);
   assert.equal(exit.body.workerTerminationReason,'worker-lost');
   return;
  }
  if(scenario==='native-failure'){
   const route='/v1/sessions/session';
   nativeState='failed';
   const first=await request(route+'/status');
   assert.equal(first.status,200);
   const terminal=await until(async()=>{
    const status=await request(route+'/status');
    return status.body.workerState==='STOPPED'&&status.body;
   });
   assert.equal(terminal.workerTerminationReason,'native-core-unavailable');
   assert.equal(terminal.workerStopDiagnostic.nativeFailure.reason,'inactivity');
   assert.equal(terminal.native,null);
   const events=(await request(route+'/receipts')).body.events;
   assert.equal(events.find(event=>event.eventType==='worker.stopping').nativeFailure.reason,'inactivity');
   assert.equal(events.find(event=>event.eventType==='worker.stopped').stopProof.running,false);
   return;
  }
  if(scenario==='recovery-archive'){
   const route='/v1/sessions/session';
   const workspace=join(workers,workerId,'workspace');
   const path='output/result/summary.json';
   const content='{"rows":313}';
   const containerId='1'.repeat(64);
   await mkdir(join(workspace,'output/result'),{recursive:true});
   await writeFile(join(workspace,path),content);
   assert.equal((await request(route+'/partial-artifacts')).status,409);
   const revocations=join(states,'revocations');
   await mkdir(revocations,{recursive:true});
   const marker=join(revocations,'session.json');
   const writeStopProof=id=>writeFile(marker,JSON.stringify({
    sessionId:'session',taskId:'task',stopProof:{containerId:id,running:false,allocationFenced:true}
   }));
   await writeStopProof('2'.repeat(64));
   assert.equal((await request(route+'/partial-artifacts')).status,409);
   stopped=true;
   await writeStopProof(containerId);
   const inventory=await request(route+'/partial-artifacts');
   assert.equal(inventory.status,200,JSON.stringify(inventory.body));
   assert.equal(inventory.body.containerId,containerId);
   assert.equal(inventory.body.workerId,workerId);
   assert.deepEqual(inventory.body.artifacts,[{path,type:'RESULT',size:Buffer.byteLength(content),sha256:hash(content)}]);
   const saved=await request(route+'/partial-content',{path});
   assert.equal(saved.status,200);
   assert.equal(Buffer.from(saved.body.data,'base64').toString(),content);
   assert.equal((await request(route+'/partial-content',{path:'input/data.csv'})).status,404);
   const other=signContract({...contract,sessionId:'other-session'},cfg.signingKey);
   assert.equal((await request(route+'/partial-artifacts',undefined,other)).status,404);
   return;
  }
  if(scenario==='cancel-model'){
   const idle=modelRequest('hold-idle');
   await until(()=>idle.state.receivedResponse);
   assert.equal((await request('/v1/sessions/session/cancel',{})).status,202);
   await idle.result;await until(()=>activeProviderRequest.closed);
   const cancelled=await until(async()=>(await receipts())[0]);
   assert.equal(cancelled.errorCode,'RUNTIME_TASK_STOPPED');assert.notEqual(cancelled.responseTiming.firstModelDeltaMs,null);
   return;
  }
  if(!cancelUpload&&!['seal-restart','seal-early-restart','silo-outage'].includes(scenario)){
   assert.equal(await modelRequest('missing-usage').result,200);
   const success=await until(async()=>(await receipts())[0]);
   assert.equal(success.status,'SUCCEEDED');assert.equal(success.usage,null);
   const interrupted=modelRequest('reset');
   await until(()=>interrupted.state.receivedResponse);
   activeProviderRequest.interrupt();
   await interrupted.result;
   const reset=await until(async()=>(await receipts())[1]);
   assert.equal(reset.httpStatus,200);assert.equal(reset.errorCode,'UPSTREAM_RESPONSE_STREAM_INTERRUPTED');
   assert.equal(reset.failurePhase,'RESPONSE_BODY');assert.notEqual(reset.responseTiming.firstModelDeltaMs,null);
   const hold=modelRequest('hold-headers');
   await until(()=>activeProviderRequest?.mode==='hold-headers');
   hold.client.destroy();await hold.result;await until(()=>activeProviderRequest.closed);
   const aborted=await until(async()=>(await receipts())[2]);
   assert.equal(aborted.failurePhase,'BEFORE_HEADERS');assert.equal(aborted.errorCode,'CORE_DISCONNECTED');
   const noDelta=modelRequest('hold-no-delta');
   await until(()=>noDelta.state.receivedResponse);
   noDelta.client.destroy();await noDelta.result;await until(()=>activeProviderRequest.closed);
   const empty=await until(async()=>(await receipts())[3]);
   assert.equal(empty.httpStatus,200);assert.equal(empty.errorCode,'CORE_DISCONNECTED');
   assert.equal(empty.responseTiming.firstModelDeltaMs,null);
   const completed=modelRequest('hold-completed');
   await until(()=>completed.state.text.includes('[DONE]'));
   completed.client.destroy();await completed.result;await until(()=>activeProviderRequest.closed);
   const closedAfterCompletion=await until(async()=>(await receipts())[4]);
   assert.equal(closedAfterCompletion.status,'SUCCEEDED');
   assert.equal(closedAfterCompletion.errorCode,undefined);
   assert.equal(closedAfterCompletion.downstreamClosedAfterCompletion,true);
   assert.equal(closedAfterCompletion.usage.totalTokens,17);
   await close(provider);
   assert.equal(await modelRequest('connect-failure').result,502);
   const refused=await until(async()=>(await receipts())[5]);
   assert.equal(refused.failurePhase,'BEFORE_HEADERS');assert.equal(refused.errorCode,'UPSTREAM_CONNECTION_FAILURE');
  }
  const other=signContract({...contract,taskId:'other',deliveryBinding:{...contract.deliveryBinding,taskId:'other'}},cfg.signingKey);
  assert.equal((await request('/v1/sessions/session/status',undefined,other)).status,404);
  assert.equal((await request('/v1/sessions/session/message-receipt',undefined,other)).status,404);
  assert.deepEqual((await request('/v1/sessions/session/message-receipt')).body,{messageId:'fixed',receipt:null});
  assert.equal((await request('/v1/sessions/session/messages',{text:'protocol fixture'})).status,200);
  assert.deepEqual((await request('/v1/sessions/session/message-receipt')).body,
   {messageId:'fixed',receipt:{status:'accepted',taskId:'native-task'}});
  if(scenario==='seal-restart'){
   const blocked=join(workers,workerId,'sealed-native-events.json');
   await mkdir(blocked);
   assert.equal((await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'})).status,503);
   assert(stopped);
   await rm(blocked,{recursive:true});
   await close(native);
   await restartBroker();
  }
  if(scenario==='seal-early-restart'){
   assert.equal((await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'})).status,503);
   assert.equal(nativeState,'sealed');
   assert.equal(stopped,false);
   await restartBroker();
   assert.equal((await request('/v1/sessions/session/status')).body.deliveryInProgress,true);
  }
  const delivered=await request('/v1/sessions/session/delivery',{deliveryVersion:'v1'});assert.equal(delivered.status,200,JSON.stringify(delivered));assert(stopped);
  assert.equal((await request('/v1/sessions/session/acceptance',{manifestSha256:jsonHash(manifest),status:'PASSED',validationRef:'unverified'})).status,409);
  const sse=await fetch(base+'/v1/sessions/session/events',{headers:{authorization:'Bearer '+token}});
  assert.match(await sse.text(),/TypeError: fixture/);
  const output=origin+contract.s3.outputPrefix;
  const plan={manifestSha256:jsonHash(manifest),artifacts:[{path:'business.py',parts:[{url:output+'source.part0'}]}],manifestUrl:output+'manifest.json',evidenceUrl:output+'events.json'};
  if(scenario==='silo-outage'){
   assert.equal((await request('/v1/sessions/session/upload',plan)).status,503);
   const checkpoint=(await request('/v1/sessions/session/status')).body;
   assert.equal(checkpoint.taskState,'SEALED_PENDING_UPLOAD');
   assert.equal(checkpoint.uploadReceipt,null);
   await restartBroker();
   storageAvailable=true;
  }
  if(!cancelUpload){
   assert.equal((await request('/v1/sessions/session/upload',plan)).body.acceptanceStatus,'PENDING_RUNTIME_VALIDATION');
   assert.equal((await request('/v1/sessions/session/status')).body.taskState,'DELIVERED_PENDING_RUNTIME_VALIDATION');
   assert.equal((await request('/v1/sessions/session/upload',plan)).status,200);assert.equal(uploads.length,3);
   const acceptance={manifestSha256:jsonHash(manifest),status:'PASSED',validationRef:'runtime-independent-verifier:fixture'};
   assert.equal((await request('/v1/sessions/session/acceptance',acceptance)).body.taskState,'RUNTIME_ACCEPTED');
   assert.equal((await request('/v1/sessions/session/acceptance',acceptance)).status,200);
   assert.equal((await request('/v1/sessions/session/acceptance',{...acceptance,status:'FAILED'})).status,409);
   assert.equal((await request('/v1/sessions/session/cancel',{})).status,409);
   return;
  }
  blockUploads=true;const pending=request('/v1/sessions/session/upload',plan);
  for(let i=0;i<100&&!releaseUpload;i++)await pause(10);
  assert.equal((await request('/v1/sessions/session/cancel',{})).status,202);releaseUpload?.();
  assert.notEqual((await pending).status,200);
  const state=await request('/v1/sessions/session/status');assert.equal(state.body.revoked,true);assert.equal(state.body.uploadReceipt,null);
  assert.equal((await request('/v1/sessions/session/upload',plan)).status,403);
  assert.equal((await request('/v1/sessions/session/acceptance',{manifestSha256:jsonHash(manifest),status:'PASSED',validationRef:'late'})).status,403);
 }finally{
  if(child.exitCode===null&&child.signalCode===null){
   const exited=new Promise(r=>child.once('exit',r));child.kill('SIGTERM');await exited;
  }
  if(gateway&&gateway.exitCode===null){gateway.kill('SIGTERM');await new Promise(r=>gateway.once('exit',r));}
  releaseUpload?.();await Promise.all([close(native),close(executor),close(s3),close(provider),close(authority)]);await rm(root,{recursive:true,force:true});
 }
});
