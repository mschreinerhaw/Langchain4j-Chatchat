import test from 'node:test';
import assert from 'node:assert/strict';
import compactionPlugin from '../src/opencode-compaction/index.mjs';
import {applyRuntimeReasoning,resolveRuntimeModel,applyPublishedModelLimit,applyPublishedReasoning,prepareRuntimeModelRequest} from '../src/runtime-model.mjs';

test('explicit reasoning preference preserves assistant history and tool pairing',()=>{
 const assistant={role:'assistant',content:null,reasoning_content:'private',tool_calls:[{id:'a',function:{name:'read',arguments:'{}'}}]};
 const messages=[{role:'user',content:'task'},assistant,{role:'tool',tool_call_id:'a',content:'answer'}];
 for(const level of ['off','low']){
  const body={messages,chat_template_kwargs:{enable_thinking:true}};
  const options={requestedReasoningEffort:level,reasoningParameter:'qwen-thinking',reasoningEffort:level==='off'?undefined:level};
  const receipt=applyRuntimeReasoning(body,options,false,'OPENCODE',{});
  assert.equal(body.enable_thinking,level!=='off');
  assert.equal(receipt.omittedReasoningChars,undefined);
  assert.deepEqual(body.messages,messages);
  assert.deepEqual(body.messages[1].tool_calls,assistant.tool_calls);
  assert.equal(body.messages[2],messages[2]);
  assert.equal(assistant.reasoning_content,'private');
 }
 const other={messages};
 applyRuntimeReasoning(other,{reasoningParameter:'deepseek-thinking'},false,'OPENCODE',{});
 assert.equal(other.messages[1].reasoning_content,'private');
});

import {signContract,verifyContract,runtimeModelProfile,hasTaskDeadline,USER_MANAGED_DEADLINE} from '../src/task-contract.mjs';
import {taskGrant} from '../src/worker-executor-policy.mjs';
const model={logicalName:'selected-new',providerModel:'actual-provider-id'};
const contract=()=>({version:2,tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',workspaceRef:'project',modelProfile:runtimeModelProfile(model),runtimeModel:model,budgetPolicy:{status:'DEFERRED_STAGE_2_REVIEW'},toolPermissions:[],dataPermissions:[],networkPolicy:'broker-only',expiresAt:Date.now()+60000,runtimeProfile:'native-python-silo-v1',deliveryBinding:{tenantId:'tenant',taskId:'task',runId:'run',inputSnapshotVersion:'v1'}});
const key='k'.repeat(64);
test('signed local Coding grants can continue an earlier session with Runtime model admission',()=>{
 const c={...contract(),nativeTaskKind:'GENERIC',s3:{origin:'https://example.invalid'},
  toolPermissions:['read_files','run_commands'],runtimeTools:[],resumeCodingSession:'prior-session',codingModelBudget:true};
 assert.equal(verifyContract(signContract(c,key),key).resumeCodingSession,'prior-session');
 for(const change of [
  {resumeCodingSession:c.sessionId},{userId:'invalid/user'},{runtimeTools:['web_fetch']},
  {toolPermissions:['browser']},{dataPermissions:['dataset']},{nativeTaskKind:undefined},
 ])assert.throws(()=>verifyContract(signContract({...c,...change},key),key),/Invalid or expired task identity/);
});
test('only a signed Native S3 grant can opt out of the task deadline',()=>{
 const finite=contract();
 const c={...finite,userManagedDeadline:true,expiresAt:USER_MANAGED_DEADLINE,s3:{origin:'https://example.invalid'}};
 const now=finite.expiresAt+86400000;
 assert.equal(hasTaskDeadline(verifyContract(signContract(c,key),key,now)),false);
 assert.equal(hasTaskDeadline(verifyContract(signContract(finite,key),key)),true);
 assert.throws(()=>verifyContract(signContract(finite,key),key,now),/Invalid or expired task identity/);
 for(const invalid of [{userManagedDeadline:undefined},{expiresAt:finite.expiresAt},{s3:undefined},{studioBudget:{modelCalls:2,modelTokens:1024}}]){
   assert.throws(()=>verifyContract(signContract({...c,...invalid},key),key),/Invalid or expired task identity/);
 }
});
test('user-managed Studio has no model limits and retains source-only permissions',()=>{
 const c={...contract(),userManagedDeadline:true,expiresAt:USER_MANAGED_DEADLINE,
  s3:{origin:'https://example.invalid'},studioBudget:{modelCalls:-1,modelTokens:-1},
  toolPermissions:['workspace_metadata'],runtimeTools:['workspace_metadata']};
 assert.equal(hasTaskDeadline(verifyContract(signContract(c,key),key)),false);
 assert.throws(()=>verifyContract(signContract({...c,toolPermissions:['run_commands']},key),key),/Invalid or expired/);
 assert.throws(()=>verifyContract(signContract({...c,studioBudget:{modelCalls:-1,modelTokens:200}},key),key),/Invalid or expired/);
});
test('dynamic models require exact signed descriptor and explicit Executor tenant opt-in',()=>{
 const c=contract(),cfg={signingKey:key,workerRuntime:'cline-python311',enableNativeSilo:true,dynamicModels:true,tenants:{tenant:{users:['user'],workspaces:{project:'/template'},models:[],tools:[],datasets:[],dynamicModels:true}}};
 assert.equal(taskGrant(signContract(c,key),cfg).runtimeModel.providerModel,'actual-provider-id');
 assert.throws(()=>taskGrant(signContract(c,key),{...cfg,dynamicModels:false}));
 assert.throws(()=>verifyContract(signContract({...c,runtimeModel:{...model,providerModel:'other'}},key),key));
 assert.throws(()=>verifyContract(signContract({...c,runtimeModel:{...model,apiKey:'forbidden'}},key),key));
 assert.throws(()=>taskGrant(signContract({...c,userId:'foreign'},key),cfg));
});
test('Executor only grants Studio metadata tools listed in the signed Native Runtime contract',()=>{
 const tenant={users:['user'],workspaces:{project:'/template'},models:[],tools:[],datasets:[],dynamicModels:true,mcp:{authMode:'native-runtime'}};
 const cfg={signingKey:key,workerRuntime:'cline-python311',enableNativeSilo:true,dynamicModels:true,tenants:{tenant}};
 const c={...contract(),studioBudget:{modelCalls:8,modelTokens:100000},runtimeTools:['workspace_metadata'],toolPermissions:['workspace_metadata','runtime__workspace_metadata','tenant_data__workspace_metadata']};
 assert.deepEqual(taskGrant(signContract(c,key),cfg).toolPermissions,c.toolPermissions);
 assert.throws(()=>taskGrant(signContract({...c,runtimeTools:[]},key),cfg),/policy denied/);
 assert.throws(()=>taskGrant(signContract({...c,toolPermissions:['runtime__workspace_validate']},key),cfg),/policy denied/);
 assert.throws(()=>taskGrant(signContract(c,key),{...cfg,tenants:{tenant:{...tenant,mcp:undefined}}}),/policy denied/);
});
test('model credentials use only fixed authority; response is task-bound and never follows redirects',async()=>{
 const c=contract();let options;
 const resolve=(value,status=200)=>resolveRuntimeModel(c,'http://java/internal/model','signed-grant',{fetchImpl:async(url,o)=>{assert.equal(url.hostname,'java');options=o;return new Response(JSON.stringify(value),{status});}});
 const value=await resolve({model:model.providerModel,baseUrl:'https://provider/v1',apiKey:'private'});
 assert.equal(value.apiKey,'private');assert.equal(options.redirect,'manual');assert.equal(options.headers.Authorization,'Bearer signed-grant');
 const connection={model:model.providerModel,baseUrl:'https://provider/v1',apiKey:'private'};
 const disabled=await resolve({...connection,requestedReasoningEffort:'off',reasoningParameter:'qwen-thinking'});
 const body={reasoning_effort:'low',chat_template_kwargs:{other:true}};
 assert.equal(applyRuntimeReasoning(body,disabled,false,'OPENCODE',{}).reasoningEffort,'off');
 assert.deepEqual(body,{enable_thinking:false,chat_template_kwargs:{enable_thinking:false,other:true}});
 await assert.rejects(resolve({...connection,requestedReasoningEffort:'off',reasoningParameter:'standard'}),/Invalid frozen/);
 const frozen=await resolve({...connection,requestedReasoningEffort:'auto',reasoningEffort:'high'});
 assert.equal(frozen.reasoningEffort,'high');
 for(const requestedReasoningEffort of ['off','xhigh']){
  const profile=await resolve({...connection,requestedReasoningEffort});
  assert.equal(profile.requestedReasoningEffort,requestedReasoningEffort);
  assert.equal(profile.reasoningEffort,undefined);
 }
 await assert.rejects(resolve({...connection,requestedReasoningEffort:'low',reasoningEffort:'high'}),/Invalid frozen model reasoning/);
 await assert.rejects(resolve({model:'other',baseUrl:'https://provider/v1',apiKey:'private'}),/binding differs/);
 await assert.rejects(resolve({},403),/authority rejected/);
 await assert.rejects(resolve({model:model.providerModel,baseUrl:'https://provider/v1',apiKey:'x'.repeat(40000)}),/byte budget/);
});

test('native budgets respect both the stage and the published ceiling',()=>{
 for(const [args,limit] of [[{max_tokens:2457},2457],[{max_completion_tokens:8192},4096],
   [{max_tokens:8192,max_completion_tokens:1200},1200],[{},4096]]){
  const body={...args};
  const result=prepareRuntimeModelRequest(body,{maxTokens:4096},false,'OPENCODE',{'x-runtime-opencode-compaction':'1'});
  assert.equal(result.limit,limit);
  assert.deepEqual(body,{max_tokens:limit});
 }
 const request={max_output_tokens:128};
 assert.equal(prepareRuntimeModelRequest(request,{maxTokens:-1},true,'OPENCODE',{}).limit,128);
 assert.deepEqual(request,{max_output_tokens:128});
});
test('explicit off uses existing switches without guessing provider capabilities',()=>{
 const body={enable_thinking:true,chat_template_kwargs:{enable_thinking:true,extra:1}};
 const off={requestedReasoningEffort:'off'};
 prepareRuntimeModelRequest(body,off,false,'OPENCODE',{});
 assert.deepEqual(body,{enable_thinking:false,chat_template_kwargs:{enable_thinking:false,extra:1}});
 const generic={};
 prepareRuntimeModelRequest(generic,off,false,'OPENCODE',{});
 assert.deepEqual(generic,{});
});
test('publication overrides Core defaults and unlimited removes all token caps',()=>{
 assert.deepEqual(applyPublishedModelLimit({max_tokens:8192,max_completion_tokens:12},{maxTokens:65536}),{max_tokens:65536});
 assert.deepEqual(applyPublishedModelLimit({max_output_tokens:8192},{maxTokens:-1},true),{});
 assert.deepEqual(applyPublishedModelLimit({},{maxTokens:123},true),{max_output_tokens:123});
 assert.throws(()=>applyPublishedModelLimit({},{maxTokens:0}));
});

test('frozen efforts override worker hints in both supported wire formats',()=>{
 const low={requestedReasoningEffort:'low',reasoningEffort:'low'};
 const high={requestedReasoningEffort:'auto',reasoningEffort:'high'};
 assert.deepEqual(applyPublishedReasoning({model:'selected',reasoning_effort:'xhigh'},low),
  {model:'selected',reasoning_effort:'low'});
 assert.deepEqual(applyPublishedReasoning({reasoning_effort:'xhigh',reasoning:{effort:'minimal'}},high,true),{reasoning:{effort:'high'}});
 assert.deepEqual(applyPublishedReasoning({reasoning_effort:'high'},{requestedReasoningEffort:'auto'}),{});
 assert.deepEqual(applyPublishedReasoning({model:'selected',reasoning:{effort:'high'},reasoning_effort:'high',
  enable_thinking:true,thinking:{type:'enabled'},thinking_budget:256,chat_template_kwargs:{reasoning_effort:'high',other:true}},
  {requestedReasoningEffort:'off'}),{model:'selected',chat_template_kwargs:{other:true}});
});

test('mapped provider efforts use only their published request fields',()=>{
 const configured=(reasoningParameter,reasoningEffort)=>({requestedReasoningEffort:'medium',reasoningParameter,reasoningEffort});
 assert.deepEqual(applyPublishedReasoning({reasoning_effort:'xhigh',chat_template_kwargs:{other:true}},
   configured('hunyuan-template','high')),{chat_template_kwargs:{other:true,reasoning_effort:'high'}});
 assert.deepEqual(applyPublishedReasoning({},configured('deepseek-thinking','high')),
   {reasoning_effort:'high',thinking:{type:'enabled'}});
 assert.deepEqual(applyPublishedReasoning({thinking_budget:32},configured('qwen-thinking','medium')),
   {reasoning_effort:'medium',enable_thinking:true});
 assert.deepEqual(applyPublishedReasoning({},configured('standard','xhigh'),true),{reasoning:{effort:'xhigh'}});
 assert.throws(()=>applyPublishedReasoning({},configured('hunyuan-template','xhigh')),/Invalid provider reasoning/);
});

test('native compaction marker affects telemetry only',async()=>{
 let hook;
 await compactionPlugin.setup({session:{hook(name,fn){assert.equal(name,'model.request');hook=fn;}}});
 const profile=Object.freeze({maxTokens:4096,requestedReasoningEffort:'high',reasoningEffort:'high',reasoningParameter:'qwen-thinking'});
 for (const kind of ['primary','compaction','primary','title']) {
  const headers={};
  hook({kind,headers});
  const body={messages:[{role:'user',content:'compaction'}],thinking_budget:8000,
   chat_template_kwargs:{enable_thinking:true,reasoning_effort:'high',other:1}};
  applyPublishedModelLimit(body,profile);
  const receipt=applyRuntimeReasoning(body,profile,false,'OPENCODE',headers);
  assert.equal(body.max_tokens,4096);
  assert.equal(body.enable_thinking,true);
  assert.equal(receipt.executionStage,kind==='compaction'?'COMPACTION':undefined);
  assert.equal(receipt.requestedReasoningEffort,'high');
  assert.equal(receipt.reasoningEffort,'high');
  assert.equal(body.reasoning_effort,'high');
  assert.deepEqual(body.chat_template_kwargs,{other:1});
 }
});
test('compaction policy preserves other engines, provider formats and Responses settings',()=>{
 const headers={'x-runtime-opencode-compaction':'1'};
 for(const [engine,format,responses] of [['CLINE','qwen-thinking',false],['OPENCODE','standard',false],
   ['OPENCODE','deepseek-thinking',false],['OPENCODE','qwen-thinking',true]]){
  const profile={reasoningParameter:format,requestedReasoningEffort:'low',reasoningEffort:'low'};
  const body={};
  applyRuntimeReasoning(body,profile,responses,engine,headers);
  assert.deepEqual(body,applyPublishedReasoning({},profile,responses));
 }
});

test('OpenCode sends complete checkpoint history without supplying defaults',()=>{
 const source='head'+'数据'.repeat(7974)+'end';
 const messages=[{role:'system',content:source},{role:'user',content:source},
  {role:'assistant',content:'keep decision',tool_calls:[{id:'call',function:{name:'read',arguments:'{}'}}]},
  {role:'tool',tool_call_id:'call',content:source},
  {role:'assistant',content:[{type:'text',text:source}]},
  {role:'user',content:'checkpoint format'}];
 const original=structuredClone(messages);
 const body={messages,max_tokens:4096};
 const result=applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',{'x-runtime-opencode-compaction':'1'});
 assert.equal(result.checkpointOmittedChars,undefined);
 assert.deepEqual(body.messages,original);
 assert.equal(body.max_tokens,4096);
 assert.equal(body.enable_thinking,undefined);
 for(const engine of ['OPENCODE','CLINE']){
  const primary={messages};
  applyRuntimeReasoning(primary,{},false,engine,engine==='CLINE'?{'x-runtime-opencode-compaction':'1'}:{});
  assert.deepEqual(primary,{messages:original});
 }
});
const editorTool = (name, ...fields) => ({type:'function',function:{name,description:name,
 parameters:{type:'object',properties:Object.fromEntries(['path',...fields].map(f=>[f,{type:'string'}]))}}});


test('native request preserves system, tools and receipts even after a truncated editor call',()=>{
 const tools=[editorTool('write','content'),editorTool('edit','oldString','newString')];
 tools[0].function.description='Native definition';
 tools[1].function.parameters.properties.oldString.maxLength=256;
 const messages=[{role:'system',content:'<available_skills><skill><id>runtime-image-02ff76b82478-one</id><name>runtime-image-02ff76b82478-one</name><description>Data</description></skill></available_skills>'}];
 for(const name of ['write','read','shell','runtime_browser_test']){
  for(let i=0;i<4;i++){
   const id=name+i;
   messages.push({role:'assistant',tool_calls:[{id,function:{name,arguments:JSON.stringify({command:'find .',path:'work/a.js'})}}]},
    {role:'tool',tool_call_id:id,content:name==='write'?'output token limit (stop reason: length)':'z'.repeat(12000)});
  }
 }
 const body={messages,tools};
 const original=structuredClone(body);
 prepareRuntimeModelRequest(body,{maxTokens:4096},false,'OPENCODE',{});
 assert.deepEqual(body.messages,original.messages);
 assert.deepEqual(body.tools,original.tools);
});

test('stage limits preserve native and signed ceilings for both provider protocols',()=>{
 const profile={maxTokens:8192,openCodeRegularTokens:4096,openCodeCompactionTokens:7000};
 for(const [compact,native,budget,expected] of [[false,8000,8192,4096],[true,8000,8192,7000],[true,2000,8192,2000],[true,8000,3500,3500]]){
  for(const responses of [true,false]){
   const body={max_completion_tokens:native};
   const result=prepareRuntimeModelRequest(body,{...profile,maxTokens:budget},responses,'OPENCODE',
     compact?{'x-runtime-opencode-compaction':'1'}:{});
   assert.equal(result.limit,expected);
   if(compact){
    assert.equal(result.reasoning.nativeMaxOutputTokens,native);
    assert.equal(result.reasoning.maxOutputTokens,expected);
   }
   assert.equal(body[responses?'max_output_tokens':'max_tokens'],expected);
  }
 }
});

test('analysis write contracts respect the actual dispatch ceiling without changing native calls',()=>{
 const def=(name,field='content',maxLength)=>({type:'function',function:{name,parameters:{properties:{
  [field]:{type:'string',...(maxLength?{maxLength}:{})}}}}});
 const tools=[def('write'),def('runtime_browser_chunk','content',2048),def('runtime_python_execute','source'),def('edit')];
 Object.assign(tools[1].function.parameters.properties,{part:{type:'integer'},final:{type:'boolean'}});
 tools[0].function.parameters.properties.content.description='File content.';
 const original=structuredClone(tools);
 const body={tools,max_tokens:3000,messages:[]};
 prepareRuntimeModelRequest(body,{maxTokens:4096},false,'OPENCODE',{});
 assert.deepEqual(tools.map(t=>Object.values(t.function.parameters.properties)[0].maxLength),[1500,1500,1500,undefined]);
 assert.equal(body.max_tokens,3000);
 assert.deepEqual(body.messages,[]);
 const content=tools[0].function.parameters.properties.content;
 assert.match(content.description,/^File content.*runtime_browser_chunk.*repeat path.*final=true/);
 prepareRuntimeModelRequest(body,{maxTokens:4096},false,'OPENCODE',{});
 assert.equal(content.description.split('runtime_browser_chunk').length,2);
 for(const list of [original.slice(0,1), original]){
  const copy=structuredClone(list);
  prepareRuntimeModelRequest({tools:copy},{maxTokens:4096},false,'OPENCODE',list.length>1?{'x-runtime-opencode-compaction':'1'}:{});
  assert.deepEqual(copy,list);
 }
});

test('a signed chunk target only lowers the generation hint and never raises output tokens',()=>{
 const content={type:'string',maxLength:16384};
 const body={tools:[{type:'function',name:'runtime_browser_chunk',parameters:{properties:{content}}}],max_output_tokens:4096};
 prepareRuntimeModelRequest(body,{maxTokens:4096},true,'OPENCODE',{}, {recommendedChunkTokens:1800});
 assert.equal(content.maxLength,1800);
 assert.equal(body.max_output_tokens,4096);
});

test('only classification omits tool definitions, including calendar tools',()=>{
 const body={tools:[{type:'function',function:{name:'system_calendar_get_workdays'}}],tool_choice:'auto',parallel_tool_calls:true};
 const route=structuredClone(body);
 prepareRuntimeModelRequest(route,{routeOnly:true},false,'OPENCODE',{});
 for(const k of ['tools','tool_choice','parallel_tool_calls'])assert.equal(k in route,false);
 prepareRuntimeModelRequest(body,{},false,'OPENCODE',{});
 assert.equal(body.tools.length,1);
});
