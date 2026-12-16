import test from 'node:test';
import assert from 'node:assert/strict';
import compactionPlugin from '../src/opencode-compaction/index.mjs';
import {applyRuntimeReasoning,resolveRuntimeModel,applyPublishedModelLimit,applyPublishedReasoning,prepareRuntimeModelRequest} from '../src/runtime-model.mjs';

test('published thinking switch drops only assistant reasoning from the provider copy',()=>{
 const assistant={role:'assistant',content:null,reasoning_content:'private',tool_calls:[{id:'a',function:{name:'read',arguments:'{}'}}]};
 const messages=[{role:'user',content:'task'},assistant,{role:'tool',tool_call_id:'a',content:'answer'}];
 for(const level of ['off','low']){
  const body={messages,chat_template_kwargs:{enable_thinking:true}};
  const options={requestedReasoningEffort:level,reasoningParameter:'qwen-thinking',reasoningEffort:level==='off'?undefined:level};
  const receipt=applyRuntimeReasoning(body,options,false,'OPENCODE',{});
  assert.equal(body.enable_thinking,level!=='off');
  assert.equal(receipt.omittedReasoningChars,7);
  assert.equal(body.messages[1].reasoning_content,undefined);
  assert.deepEqual(body.messages[1].tool_calls,assistant.tool_calls);
  assert.equal(body.messages[2],messages[2]);
  assert.equal(assistant.reasoning_content,'private');
 }
 const other={messages};
 applyRuntimeReasoning(other,{reasoningParameter:'deepseek-thinking'},false,'OPENCODE',{});
 assert.equal(other.messages[1].reasoning_content,'private');
});

test('browser reuse requires the same project, screenshot, steps and successful observations',()=>{
 const call=(id,override={},args='{}')=>[
  {role:'assistant',tool_calls:[{id,function:{name:'runtime_browser_test',arguments:args}}]},
  {role:'tool',tool_call_id:id,content:JSON.stringify({status:'PASSED',screenshot:'work/preview-'+id+'.png',
   projectSha256:'a'.repeat(64),sha256:'b'.repeat(64),results:[{actual:'ok'}],...override})}];
 const body={messages:[...call('1'),...call('2'),...call('3',{projectSha256:'c'.repeat(64)}),
  ...call('4',{status:'FAILED'}),...call('5',{sha256:'d'.repeat(64)}),...call('6',{},'{"viewport":"phone"}'),
  {role:'user',content:'next'},...call('7')]};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 const results=body.messages.filter(m=>m.role==='tool').map(m=>JSON.parse(m.content));
 assert.deepEqual(results.map(r=>r.sameResultsAs),[undefined,'1',undefined,undefined,undefined,undefined,undefined]);
 assert.equal(results[1].screenshot,'work/preview-2.png');
});
import {signContract,verifyContract,runtimeModelProfile,hasTaskDeadline,USER_MANAGED_DEADLINE} from '../src/task-contract.mjs';
import {taskGrant} from '../src/worker-executor-policy.mjs';
const model={logicalName:'selected-new',providerModel:'actual-provider-id'};
const contract=()=>({version:2,tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',workspaceRef:'project',modelProfile:runtimeModelProfile(model),runtimeModel:model,budgetPolicy:{status:'DEFERRED_STAGE_2_REVIEW'},toolPermissions:[],dataPermissions:[],networkPolicy:'broker-only',expiresAt:Date.now()+60000,runtimeProfile:'native-python-silo-v1',deliveryBinding:{tenantId:'tenant',taskId:'task',runId:'run',inputSnapshotVersion:'v1'}});
const key='k'.repeat(64);
test('OpenCode shortens only pinned descriptions and reuses reordered native reads',()=>{
 const description='Writes a file to the local filesystem, overwriting if one exists.\n\nMissing parent directories are created automatically.\n\nUse this tool to create new files or overwrite existing files. For partial changes, use the edit tool instead.';
 const parameters={type:'object',title:'WriteInput',properties:{title:{type:'string',title:'Title',minLength:3}},required:['title']};
 const tools=[description,description+' CUSTOM'].map(text=>({type:'function',function:{name:'write',description:text,parameters}}));
 const pair=(id,args)=>[{role:'assistant',tool_calls:[{id,function:{name:'read',arguments:args}}]},
  {role:'tool',tool_call_id:id,content:'abc'.repeat(500)}];
 const body={tools,messages:[...pair('one','{"path":"a","offset":1}'),...pair('two','{ "offset": 1, "path":"a"}')]};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.ok(body.tools[0].function.description.length<description.length);
 assert.equal(body.tools[1].function.description,description+' CUSTOM');
 assert.deepEqual(body.tools[0].function.parameters,{type:'object',required:['title'],properties:{title:{type:'string',minLength:3}}});
 assert.equal(parameters.title,'WriteInput');
 assert.equal(body.messages.at(-1).content,'[Same result as tool call one]');
});
test('OpenCode reduces only duplicate image labels and unavailable worktree discovery',()=>{
 const id='runtime-image-02ff76b82478-analysis-framework';
 const content='<available_skills><skill><id>'+id+'</id><name>'+id+'</name><description>Data</description></skill></available_skills>';
 const tools=['read','opencode_worktree_remove'].map(name=>({type:'function',function:{name}}));
 const messages=[{role:'system',content},{role:'user',content}];
 const body={messages,tools};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.equal(body.messages[0].content,'<available_skills><skill id="'+id+'">Data</skill></available_skills>');
 assert.equal(messages[0].content,content);
 assert.equal(body.messages[1].content,content);
 assert.deepEqual(body.tools,[tools[0]]);
 const other={messages,tools};
 applyRuntimeReasoning(other,{},false,'CLINE',{});
 assert.deepEqual(other,{messages,tools});
});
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

test('native compaction saves the published output budget for summary text, without changing the primary turn',async()=>{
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
  assert.equal(body.enable_thinking,kind!=='compaction');
  assert.equal(receipt.executionStage,kind==='compaction'?'COMPACTION':undefined);
  assert.equal(receipt.requestedReasoningEffort,'high');
  if(kind==='compaction'){
   assert.equal(receipt.reasoningEffort,'off');
   assert.equal(body.reasoning_effort,undefined);
   assert.deepEqual(body.chat_template_kwargs,{other:1,enable_thinking:false});
   assert.equal(body.thinking_budget,undefined);
  }else assert.equal(body.reasoning_effort,'high');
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

test('OpenCode checkpoint bounds large history with no reasoning mapping and preserves native inputs',()=>{
 const source='head'+'数据'.repeat(7974)+'end';
 const messages=[{role:'system',content:source},{role:'user',content:source},
  {role:'assistant',content:'keep decision',tool_calls:[{id:'call',function:{name:'read',arguments:'{}'}}]},
  {role:'tool',tool_call_id:'call',content:source},
  {role:'assistant',content:[{type:'text',text:source}]},
  {role:'user',content:'checkpoint format'}];
 const original=structuredClone(messages);
 const body={messages,max_tokens:4096};
 const result=applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',{'x-runtime-opencode-compaction':'1'});
 assert.ok(result.checkpointOmittedChars>26000);
 assert.deepEqual(messages,original);
 assert.deepEqual(body.messages.slice(0,3),original.slice(0,3));
 assert.equal(body.messages[3].tool_call_id,'call');
 assert.match(body.messages[3].content,/^head.*omitted.*end$/s);
 assert.equal(body.messages.at(-1).content,'checkpoint format');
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

test('OpenCode publishes section sizes for native writes and anchored edits without altering completed arguments',()=>{
 const tools=[editorTool('write','content'),editorTool('edit','oldString','newString'),editorTool('other','content')];
 const messages=[{role:'assistant',tool_calls:[{function:{name:'write',arguments:'x'.repeat(12000)}}]}];
 const body={tools,messages};
 const original=structuredClone(body);
 applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',{});
 const [write,edit,other]=body.tools.map(t=>t.function);
 assert.equal(write.parameters.properties.content.maxLength,3072);
 assert.match(write.description,/first section/);
 assert.equal(edit.parameters.properties.oldString.maxLength,768);
 assert.equal(edit.parameters.properties.newString.maxLength,2304);
 assert.match(edit.description,/unique suffix/);
 assert.deepEqual(other,tools[2].function);
 assert.deepEqual({tools,messages:body.messages},original);
});

test('only identical large tool replies in the same turn are folded, retaining ids and real failures',()=>{
 const text='abc'.repeat(200);
 const pair=(id,name='read',args='{}',content=text)=>[
  {role:'assistant',tool_calls:[{id,function:{name,arguments:args}}]},
  {role:'tool',tool_call_id:id,content}];
 const messages=[...pair('a'),...pair('b'),...pair('c','read','{"offset":2}'),
  ...pair('d','read','{}',text+'!'),...pair('e','write','{}','output token limit (stop reason: length)')];
 const body={messages,tools:[editorTool('write','content')],max_tokens:4096};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.equal(body.messages[3].content,'[Same result as tool call a]');
 assert.equal(body.messages[3].tool_call_id,'b');
 assert.deepEqual(body.messages.slice(4),messages.slice(4));
 assert.equal(messages[3].content,text);
 assert.equal(body.tools[0].function.parameters.properties.content.maxLength,1536);
 const next={messages:[...messages,{role:'user',content:'next'},...pair('f')],tools:[editorTool('write','content')],max_tokens:4096};
 applyRuntimeReasoning(next,{},false,'OPENCODE',{});
 assert.equal(next.messages.at(-1).content,text);
 assert.equal(next.tools[0].function.parameters.properties.content.maxLength,3072);
});

test('tiered history preserves recent retries, errors, evidence and explicit line ranges',()=>{
 const value='head'+'x'.repeat(6000)+'tail';
 const path='/workspace/input/data/5/data-supply-manifest.json';
 const stdoutFile={path:'work/python-'+'a'.repeat(36)+'-stdout.txt',bytes:9000,sha256:'b'.repeat(64)};
 const result=JSON.stringify({stdoutFile,exitCode:0,stderr:'',stdout:value});
 const call=(id,content=value,args={filePath:path},name='read')=>[
  {role:'assistant',tool_calls:[{id,function:{name,arguments:JSON.stringify(args)}}]},
  {role:'tool',tool_call_id:id,content}];
 const messages=[...call('a'),...call('b',value,{filePath:path,offset:1}),
  ...call('c','Error: '+value),...call('d',value,{filePath:'input/data/1/source-1.jsonl'}),
  ...call('e',result,{},'runtime_python_execute'),...call('f',value,{filePath:'work/script.py'}),
  ...call('g'),...call('h',value,{filePath:'work/app.js'})];
 const body={messages};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.match(body.messages[1].content,/Historical excerpt/);
 assert.equal(messages[1].content,value);
 assert.deepEqual(body.messages.slice(2,8),messages.slice(2,8));
 const replay=JSON.parse(body.messages[9].content);
 assert.deepEqual(replay.stdoutFile,stdoutFile);
 assert.ok(replay.stdout.length<1100);
 assert.match(body.messages[11].content,/Current file may differ/);
 assert.deepEqual(body.messages.slice(12),messages.slice(12));
 for(const invalid of [{exitCode:1},{stderr:'warning'},{stdoutFile:null},{stdoutFile:{...stdoutFile,path:'../out'}}]){
  const raw=JSON.stringify({...JSON.parse(result),...invalid});
  const retry={messages:[...call('p',raw,{},'runtime_python_execute'),...call('1'),...call('2')]};
  applyRuntimeReasoning(retry,{},false,'OPENCODE',{});
  assert.equal(retry.messages[1].content,raw);
 }
});

test('repeated exploration uses task-local selectors and actual bytes, with a soft historical budget',()=>{
 const read=(id,filePath,content)=>[
  {role:'assistant',tool_calls:[{id,function:{name:'read',arguments:JSON.stringify({filePath})}}]},
  {role:'tool',tool_call_id:id,content}];
 const old=Array.from({length:20},(_,i)=>read('old'+i,'work/file'+i+'.js','x'.repeat(6000))).flat();
 const messages=[...old,...read('a','work/a.py','42'),...read('b','/workspace/work/a.py','42'),
  ...read('c','./work/a.py','42'),...read('d','work/a.py','43')];
 const body={messages};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.ok(body.messages[1].content.length<450);
 assert.ok(body.messages[39].content.length>1024);
 assert.equal(messages[1].content.length,6000);
 assert.match(body.messages.at(-3).content,/Same observation 3 times/);
 assert.equal(body.messages.at(-1).content,'43');
 const next={messages:[...messages,{role:'user',content:'again'},...read('e','work/a.py','42')]};
 applyRuntimeReasoning(next,{},false,'OPENCODE',{});
 assert.equal(next.messages.at(-1).content,'42');
});

test('consecutive native searches retain commands and most recent result across flag variations',()=>{
 const query=(id,content='x'.repeat(500),name='shell')=>[
  {role:'assistant',tool_calls:[{id,function:{name,arguments:JSON.stringify({command:'find . -name '+id})}}]},
  {role:'tool',tool_call_id:id,content}];
 const messages=[...query('a'),...query('b'),...query('c'),...query('d')];
 const body={messages};
 applyRuntimeReasoning(body,{},false,'OPENCODE',{});
 assert.deepEqual(body.messages.filter(m=>m.role==='assistant'),messages.filter(m=>m.role==='assistant'));
 assert.match(body.messages[3].content,/Same output as a/);
 assert.match(body.messages[5].content,/Same output as a/);
 assert.ok(body.messages[7].content.startsWith(messages[7].content));
 assert.match(body.messages[7].content,/4 consecutive/);
 for(const gap of [[{role:'user',content:'next'}],query('e','changed'),query('f',undefined,'other')]){
  const retry={messages:[...messages,...gap,...query('g')]};
  applyRuntimeReasoning(retry,{},false,'OPENCODE',{});
  assert.equal(retry.messages.at(-1).content,messages[7].content);
 }
});

test('Native editor hints preserve stricter contracts, permissions and protocol boundaries',()=>{
 const tools=[editorTool('write','content')];
 tools[0].function.parameters.properties.content.maxLength=256;
 for(const args of [[{},false,'OPENCODE',{}],[{maxTokens:4096},false,'CLINE',{}],
  [{maxTokens:4096},true,'OPENCODE',{}],[{maxTokens:4096},false,'OPENCODE',{'x-runtime-opencode-compaction':'1'}]]){
  const body={tools};
  applyRuntimeReasoning(body,...args);
  assert.equal(body.tools,tools);
 }
 const body={tools};
 applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',{});
 assert.match(body.tools[0].function.description,/256 characters/);
 assert.doesNotMatch(body.tools[0].function.description,/edit/);
 assert.equal(body.tools.length,1);
});
