import test from 'node:test';
import assert from 'node:assert/strict';
import {modelReceipt,modelTransportErrorCode,permanentModelFailure,providerUsage} from '../src/model-receipt.mjs';
import {inputHash} from '../src/business/native-context.mjs';

test('reasoning off distinguishes observed reasoning, zero and missing provider counts',()=>{
 for(const [count,expected] of [[2,'REASONING_OBSERVED'],[0,'ZERO_REPORTED'],[undefined,'UNKNOWN']]){
  const body={messages:[],enable_thinking:false,chat_template_kwargs:{enable_thinking:false}};
  const events=[];
  const receipt=modelReceipt({body,request:JSON.stringify(body),model:'test',
   reasoning:{reasoningEffort:'off',omittedReasoningChars:12},emit:(_,data)=>events.push(data)});
  receipt.observe(Buffer.from(JSON.stringify({choices:[],usage:{prompt_tokens:10,completion_tokens:4,
   completion_tokens_details:{reasoning_tokens:count}}})));
  receipt.finish({httpStatus:200});
  const c=events.at(-1).requestContext;
  assert.equal(c.enableThinking,false);
  assert.equal(c.templateThinking,false);
  assert.equal(c.omittedReasoningChars,12);
  assert.equal(c.reasoningOffObservation,expected);
 }
});

test('Native model failure retains its opened request identity without publishing the task prompt',()=>{
 const records=[];
 const request=JSON.stringify({messages:[{role:'user',content:'private task fixture'}]});
 const receipt=modelReceipt({model:'test-model',request,requestId:'correlated-call-1',
  emit:(type,payload)=>records.push({type,payload})});
 assert.equal(records.length,1);
 assert.equal(records[0].type,'model.request.started');
 receipt.finish({errorType:'TypeError',errorCode:'UPSTREAM_TIMEOUT'});
 assert.equal(records.length,2);
 assert.equal(records[1].type,'model.request.completed');
 assert.equal(records[1].payload.errorType,'TypeError');
 assert.equal(records[1].payload.errorCode,'UPSTREAM_TIMEOUT');
 assert.equal(records[1].payload.requestId,records[0].payload.requestId);
 assert.equal(records[1].payload.requestSha256,records[0].payload.requestSha256);
 assert.doesNotMatch(JSON.stringify(records),/private task fixture/);
});

test('evidence exposure and model selection are distinct on actual Chat Completions frames',()=>{
 const tool={type:'function',function:{name:'analysis__analyze_evidence',parameters:{type:'object'}}};
 const body={tools:[tool]};
 for(const expected of ['SELECTED','NOT_SELECTED','UNDETERMINED']){
  const events=[];
  const receipt=modelReceipt({model:'fixture',request:JSON.stringify(body),body,requestId:'request-1',
   emit:(type,payload)=>events.push({type,payload})});
  const push=(delta,finish_reason=null)=>receipt.observe(Buffer.from('data: '+JSON.stringify({
   choices:[{index:0,delta,finish_reason}],
  })+'\n\n'));
  if(expected==='SELECTED'){
   push({tool_calls:[{index:0,id:'call-1',function:{name:'analysis__analyze',arguments:'{"q":'}}]});
   push({tool_calls:[{index:0,function:{name:'_evidence',arguments:'"private argument"}'}}]},'tool_calls');
  }else{
   push({content:'private answer'},expected==='NOT_SELECTED'?'stop':null);
  }
  receipt.finish({httpStatus:200});
  assert.equal(events[0].payload.evidenceExposure.toolName,tool.function.name);
  assert.equal(events[1].payload.evidenceDecision,expected);
  assert.equal(events[0].payload.requestSha256,receipt.requestSha256);
  assert.deepEqual(events[1].payload.evidenceCalls.map(call=>[call.toolCallId,call.argumentsSha256]),
   expected==='SELECTED'?[['call-1',inputHash({q:'private argument'})]]:[]);
  assert.doesNotMatch(JSON.stringify(events),/private argument|private answer/);
 }
});

test('accounts for catalog metadata, source reads and exact repeats separately',()=>{
 const events=[], messages=[];
 function add(id,paths,content){
  messages.push({role:'assistant',tool_calls:[{id,function:{name:'read_files',arguments:JSON.stringify({
   files:paths.map(path=>({path})),
  })}}],reasoning_content:'hidden'});
  messages.push({role:'tool',tool_call_id:id,content});
 }
 add('catalog',['input/data/0/data-supply-manifest.json'],'metadata');
 add('source1',['work/analysis.py'],'repeated');
 add('source2',['work/analysis.py'],'repeated');
 add('mixed',['work/analysis.py','/.agents/skills/a/SKILL.md'],'mixed payload');
 add('input',['input/data/source.jsonl'],'sample');
 const body={messages};
 modelReceipt({model:'fixture',request:JSON.stringify(body),body,emit:(_type,event)=>events.push(event)})
  .finish({httpStatus:200});
 const context=events[0].requestContext;
 assert.equal(context.catalogResultChars,8);
 assert.equal(context.sourceReadChars,16);
 assert.equal(context.sourceReadReceipts,2);
 assert.equal(context.repeatedSourceReadChars,8);
 assert.equal(context.mixedReadChars,13);
 assert.equal(context.inputReadChars,6);
 assert.equal(context.reasoningHistoryChars,30);
 assert.doesNotMatch(JSON.stringify(events),/mixed payload|hidden|metadata/);
});

test('classifies account failure after fifteen completed calls for direct or managed models',()=>{
 for(const error of [{code:'account_arrearage'}, {code:'upstream_http_error',failure:{category:'account_unavailable'}}]){
  let rejected=null;
  for(let attempt=1;attempt<=16;attempt++){
   const receipt=modelReceipt({model:'synthetic',request:'{}',emit:(type,payload)=>{
    if(type==='model.request.completed')rejected??=permanentModelFailure(payload);
   }});
   if(attempt===16)receipt.observe(Buffer.from(JSON.stringify({error})));
   receipt.finish({httpStatus:attempt===16?400:200});
   if(attempt<16)assert.equal(rejected,null);
  }
  assert.deepEqual(rejected,{status:402,code:'MODEL_ACCOUNT_UNAVAILABLE'});
 }
 assert.equal(permanentModelFailure({httpStatus:400,providerErrorCode:'invalid_request'}),null);
 assert.equal(permanentModelFailure({httpStatus:429,providerErrorCode:'rate_limit_exceeded'}),null);
});
test('keeps the provider message and case-sensitive code, redacting only sensitive values',()=>{
 const events=[];
 const receipt=modelReceipt({model:'model',request:'{}',secrets:['opaque-fixture-secret'],emit:(_t,p)=>events.push(p)});
 const message='Provider refused access.\nSee https://example.test/help#billing.\nKey: opaque-fixture-secret';
 const body=Buffer.from(JSON.stringify({error:{code:'UnknownVendor.Code',type:'CustomType',message}}));
 receipt.observe(body.subarray(0,20));receipt.observe(body.subarray(20));
 receipt.finish({httpStatus:400,providerRequestId:'upstream-id'});
 const end=events.at(-1);
 assert.equal(end.providerErrorCode,'UnknownVendor.Code');
 assert.equal(end.providerErrorType,'CustomType');
 assert.equal(end.providerErrorMessage,message.replace('opaque-fixture-secret','[REDACTED]'));
 assert.equal(end.providerRequestId,'upstream-id');
 assert.doesNotMatch(JSON.stringify(events),/opaque-fixture-secret/);
});
test('bounds error messages and leaves success receipts free of provider error details',()=>{
 for(const status of [400,200]){
  const events=[];
  const receipt=modelReceipt({model:'model',request:'{}',emit:(_t,p)=>events.push(p)});
  receipt.observe(Buffer.from(JSON.stringify({error:{code:123,message:'x'.repeat(2100)}})));
  receipt.finish({httpStatus:status});
  const end=events.at(-1);
  if(status===400){
   assert.equal(end.providerErrorCode,123);
   assert.equal(end.providerErrorMessage.length,2048);
   assert.equal(end.providerErrorMessageTruncated,true);
  }else assert.equal(end.providerErrorMessage,undefined);
 }
});
test('records a safe transport failure without claiming a provider HTTP response',()=>{
 const error=new TypeError('fetch failed',{cause:Object.assign(new Error('private endpoint'),{code:'UND_ERR_CONNECT_TIMEOUT'})});
 const events=[];
 modelReceipt({model:'deepseek-v4-flash',request:'{}',emit:(_type,payload)=>events.push(payload)})
  .finish({errorType:error.name,errorCode:modelTransportErrorCode(error)});
 assert.equal(events[1].errorCode,'UPSTREAM_TIMEOUT');
 assert.equal(events[1].httpStatus,null);
 assert.equal(events[1].providerDispatched,null);
 assert.equal(events[1].usage,null);
 assert.ok(!JSON.stringify(events).includes('private endpoint'));
 assert.equal(modelTransportErrorCode({cause:{code:'ENOTFOUND'}}),'UPSTREAM_DNS_FAILURE');
});
test('provider input/cache/reasoning totals retain their inclusive semantics',()=>{
 const usage=providerUsage({prompt_tokens:100,completion_tokens:40,total_tokens:140,prompt_tokens_details:{cached_tokens:80},completion_tokens_details:{reasoning_tokens:12}});
 assert.equal(usage.inputTokens,100);assert.equal(usage.outputTokens,40);assert.equal(usage.totalTokens,140);assert.equal(usage.cacheReadTokens,80);assert.equal(usage.reasoningTokens,12);
 const anthropic=providerUsage({input_tokens:10,cache_read_input_tokens:80,cache_creation_input_tokens:5,output_tokens:20});
 assert.equal(anthropic.inputTokens,95);assert.equal(anthropic.totalTokens,115);
});
test('classifies a reset after HTTP 200 and reports SSE timing independently of missing usage',()=>{
 let time=100;const events=[];
 const receipt=modelReceipt({model:'model',request:'{}',emit:(_t,p)=>events.push(p),now:()=>time});
 time=125;receipt.headers();
 time=148;receipt.observe(Buffer.from(': keepalive\n'));
 time=160;receipt.observe(Buffer.from('data: {"choices":[]}\n\n'));
 time=166;receipt.observe(Buffer.from('data: {"choices":[{"delta":{"content":"x"}}]}\n\n'));
 time=431;receipt.finish({httpStatus:200,errorType:'TypeError',errorCode:'UPSTREAM_CONNECTION_FAILURE'});
 const end=events.at(-1);
 assert.equal(end.status,'FAILED');
 assert.equal(end.errorCode,'UPSTREAM_RESPONSE_STREAM_INTERRUPTED');
 assert.equal(end.failurePhase,'RESPONSE_BODY');
 assert.equal(end.usage,null);
 assert.deepEqual(end.responseTiming,{headersMs:25,firstBodyMs:48,lastBodyMs:66,
  firstSseDataMs:60,lastSseDataMs:66,firstModelDeltaMs:66,firstTextDeltaMs:66,firstReasoningDeltaMs:null,
  firstToolDeltaMs:null,maxBodyGapMs:12,idleAfterLastBodyMs:265});
});
test('only confirmed terminal frames qualify a downstream close as a completed model response',()=>{
 const choice=choice=>'data: '+JSON.stringify({choices:[choice]})+'\n\n';
 const done='data: [DONE]\n\n';
 const cases=[
  {frames:[choice({index:0,finish_reason:'stop'})],body:{n:2},forwarded:true,expected:'FAILED'},
  {frames:[choice({index:0,finish_reason:'tool_calls'})],forwarded:false,expected:'FAILED'},
  {frames:[choice({index:0,finish_reason:'tool_calls'})],forwarded:true,expected:'SUCCEEDED'},
  {frames:[choice({index:0,delta:{content:'output'}}),done],forwarded:true,expected:'SUCCEEDED'},
  {frames:[done],forwarded:true,expected:'FAILED'},
  {frames:['data: {"type":"response.completed","response":{"status":"completed"}}\n\n'],forwarded:true,expected:'SUCCEEDED'},
  {frames:[choice({index:0,finish_reason:'stop'})],forwarded:true,code:'RUNTIME_TASK_STOPPED',expected:'FAILED'},
  {frames:[choice({index:0,finish_reason:'stop'}),'data: {"error":{"message":"provider failure"}}\n\n'],
    forwarded:true,expected:'FAILED'},
 ];
 for(const {frames,body={},forwarded,code='CORE_DISCONNECTED',expected} of cases){
  const events=[];
  const receipt=modelReceipt({model:'test',request:'{}',body,emit:(_type,event)=>events.push(event)});
  receipt.headers();
  for(const frame of frames){
   const terminal=receipt.observe(Buffer.from(frame));
   if(terminal&&forwarded)receipt.forwarded(terminal);
  }
  receipt.finish({httpStatus:200,errorType:'Error',errorCode:code});
  const end=events.at(-1);
  assert.equal(end.status,expected,JSON.stringify(frames));
  assert.equal(end.downstreamClosedAfterCompletion,expected==='SUCCEEDED'?true:undefined);
  assert.equal(end.errorCode,expected==='FAILED'?code:undefined);
  assert.equal(end.usage,null);
 }
});
test('distinguishes reasoning, visible output and tool deltas on Chat Completions',()=>{
 let time=0;
 const events=[];
 const receipt=modelReceipt({model:'model',request:'{}',emit:(_type,p)=>events.push(p),now:()=>time});
 for(const [stamp,delta] of [[45,{reasoning_content:'think'}],[86,{content:'answer'}],
                            [121,{tool_calls:[{function:{arguments:'{}'}}]}]]){
  time=stamp;
  receipt.observe(Buffer.from('data: '+JSON.stringify({choices:[{delta}]})+'\n\n'));
 }
 receipt.finish({httpStatus:200});
 const timing=events.at(-1).responseTiming;
 assert.equal(timing.firstModelDeltaMs,45);
 assert.equal(timing.firstReasoningDeltaMs,45);
 assert.equal(timing.firstTextDeltaMs,86);
 assert.equal(timing.firstToolDeltaMs,121);
 assert.equal(timing.maxBodyGapMs,41);
});

test('split UTF-8/SSE frames record each actual attempt without counting text as tokens',()=>{
 const events=[],raw=Buffer.from('data: {"model":"real","choices":[{"delta":{"content":"真实内容"}}]}\n\ndata: {"usage":{"prompt_tokens":23,"completion_tokens":7,"total_tokens":30}}\n\ndata: [DONE]\n\n');
 const receipt=modelReceipt({model:'configured',request:'{}',emit:(type,payload)=>events.push({type,payload})});
 for(let n=0;n<raw.length;n+=3)receipt.observe(raw.subarray(n,n+3));receipt.finish({httpStatus:200,providerRequestId:'provider-id'});receipt.finish({httpStatus:200});
 assert.equal(events.length,2);assert.equal(events[1].payload.usage.totalTokens,30);assert.equal(events[1].payload.providerModel,'real');
 assert.equal(events[1].payload.providerRequestId,'provider-id');
 const retry=[];const next=modelReceipt({model:'configured',request:'{}',emit:(t,p)=>retry.push(p)});next.observe(Buffer.from('{"error":"provider failed"}'));next.finish({httpStatus:500});
 assert.notEqual(next.requestId,receipt.requestId);assert.equal(retry.at(-1).usage,null);assert.equal(retry.at(-1).status,'FAILED');
});
test('missing/invalid usage remains unknown, including failed requests',()=>{
 assert.equal(providerUsage(null),null);assert.equal(providerUsage({prompt_tokens:-1,completion_tokens:NaN}).totalTokens,null);
 const events=[];const receipt=modelReceipt({model:'real',request:'{}',emit:(_t,p)=>events.push(p)});receipt.observe(Buffer.from('{"choices":[{"message":{"content":"not a token count"}}]}'));receipt.finish({httpStatus:200});
 assert.equal(events.at(-1).usage,null);assert.equal(events.at(-1).status,'SUCCEEDED');
});

test('multiline SSE counts complete provider frames once and ignores a truncated usage frame',()=>{
 const events=[];
 const receipt=modelReceipt({model:'test',request:'{}',emit:(_type,payload)=>events.push(payload)});
 const frame='data: {"usage": {\r\ndata: "prompt_tokens": 12, "completion_tokens": 7}}\r\n\r\n';
 for(const char of frame+frame+'data: {"usage":{"total_tokens":999}}')receipt.observe(Buffer.from(char));
 receipt.finish({httpStatus:200,errorType:'TypeError',errorCode:'UPSTREAM_CONNECTION_FAILURE'});
 receipt.finish({httpStatus:200});
 assert.equal(events.length,2);
 assert.equal(events[1].status,'FAILED');
 assert.equal(events[1].usageStatus,'COMPLETE');
 assert.equal(events[1].usage.totalTokens,19);
 const partial=modelReceipt({model:'test',request:'{}',emit:(_type,payload)=>events.push(payload)});
 partial.observe(Buffer.from('{"usage":{"prompt_tokens":0}}'));
 partial.finish({httpStatus:200});
 assert.equal(events.at(-1).usageStatus,'PARTIAL');
 assert.equal(events.at(-1).usage.inputTokens,0);
 assert.equal(events.at(-1).usage.totalTokens,null);
});

test('request context measures both supported provider formats without retaining content',()=>{
 const messages=[{role:'developer',content:'policy'},{role:'user',content:'old question'},
  {role:'assistant',content:'earlier answer'},{role:'tool',content:'result'},
  {role:'user',content:[{type:'text',text:'now'}]}];
 for (const body of [
  {messages,tools:[{type:'function',function:{name:'search'}}]},
  {instructions:'policy',input:messages.slice(1).map(item=>item.role==='tool'
   ?{type:'function_call_output',output:item.content}:item),tools:[{type:'function',name:'search'}]}
 ]) {
  const events=[],request=JSON.stringify(body);
  const receipt=modelReceipt({model:'test',request,body,emit:(_type,payload)=>events.push(payload)});
  receipt.finish({httpStatus:502});
  const shape=events.at(-1).requestContext;
  assert.deepEqual(shape,events[0].requestContext);
  assert.equal(shape.systemChars,6);
  assert.equal(shape.userChars,3);
  assert.equal(shape.historyChars,26);
  assert.equal(shape.toolResultChars,6);
  assert.equal(shape.toolsChars,JSON.stringify(body.tools).length);
  assert.equal(shape.skillsChars,null);
  assert.equal(shape.evidenceChars,null);
  assert.equal(shape.requestBytes,Buffer.byteLength(request));
  assert.doesNotMatch(JSON.stringify(events),/old question|earlier answer|policy/);
 }
});

test('links actual tool results in the request and records only advertised response tool names',()=>{
 const events=[];
 const result={role:'tool',tool_call_id:'call_approved',content:'private result bytes'};
 const body={messages:[result,{...result}],
  tools:[{type:'function',function:{name:'catalog'}}]};
 const receipt=modelReceipt({model:'test',request:JSON.stringify(body),body,emit:(_type,data)=>events.push(data)});
 receipt.observe(Buffer.from('data: {"choices":[{"delta":{"tool_calls":[{"id":"call_catalog","function":{"name":"catalog"}},{"id":"call_other","function":{"name":"unadvertised"}}],"content":"private response"}}]}\n\n'));
 receipt.finish({httpStatus:200});
 assert.deepEqual(events.at(-1).requestContext.toolResultCallIds,['call_approved']);
 assert.equal(events.at(-1).requestContext.messageCount,2);
 assert.equal(events.at(-1).requestContext.duplicateMessageCount,1);
 assert.equal(events.at(-1).requestContext.duplicateMessageBytes,Buffer.byteLength(JSON.stringify(result)));
 assert.deepEqual(events.at(-1).observedOutput,{toolNames:['catalog'],toolCallIds:['call_catalog','call_other'],textProduced:true});
 assert.doesNotMatch(JSON.stringify(events),/private|unadvertised/);
});

test('measures the Skill results carried in model history without keeping their contents',()=>{
 const events=[];
 const body={messages:[
  {role:'assistant',tool_calls:[{id:'skill_call',function:{name:'read_files',arguments:'{"path":".agents/skills/example/SKILL.md"}'}}]},
  {role:'tool',tool_call_id:'skill_call',content:'guide'},
  {role:'tool',tool_call_id:'other_call',content:'result'},
 ]};
 const receipt=modelReceipt({model:'test',request:JSON.stringify(body),body,emit:(_type,data)=>events.push(data)});
 receipt.finish({httpStatus:200});
 assert.equal(events.at(-1).requestContext.skillsChars,5);
 assert.equal(events.at(-1).requestContext.toolResultChars,11);
 assert.doesNotMatch(JSON.stringify(events),/example\/SKILL\.md|guide/);
});

test('attributes OpenCode native tools without exposing arguments or results',()=>{
 const calls=[
  ['skill',{name:'private-method'},'guide'],
  ['read',{filePath:'/workspace/.opencode/skills/private-method/SKILL.md'},'resource'],
  ['read',{filePath:'/workspace/input/data/sales.csv'},'rows'],
  ['read',{filePath:'/workspace/work/compute.py'},'source'],
  ['edit',{filePath:'/workspace/work/compute.py',newString:'private-edit'},'edited'],
  ['write',{filePath:'/workspace/work/report.md',content:'private-write'},'written'],
 ];
 const messages=calls.flatMap(([name,args,content],id)=>[
  {role:'assistant',tool_calls:[{id:'call-'+id,function:{name,arguments:JSON.stringify(args)}}]},
  {role:'tool',tool_call_id:'call-'+id,content},
 ]);
 const body={messages};
 const events=[];
 modelReceipt({model:'fixture',request:JSON.stringify(body),body,emit:(_type,data)=>events.push(data)})
  .finish({httpStatus:200});
 const shape=events[0].requestContext;
 assert.equal(shape.skillsChars,13);
 assert.equal(shape.inputReadChars,4);
 assert.equal(shape.sourceReadChars,6);
 assert.equal(shape.codeEditArgumentChars,calls.slice(-2).reduce((sum,call)=>sum+JSON.stringify(call[1]).length,0));
 assert.doesNotMatch(JSON.stringify(events),/private-method|private-edit|private-write|compute\.py|resource/);
});

test('a truncated checkpoint records the actual finish reason even without reasoning tokens',()=>{
 const records=[];
 const body={messages:[],stream:true,max_tokens:4096};
 const receipt=modelReceipt({model:'example',body,request:JSON.stringify(body),
  reasoning:{executionStage:'COMPACTION'},emit:(_,payload)=>records.push(payload)});
 receipt.observe(Buffer.from('data: {"choices":[{"index":0,"delta":{"content":"part"},"finish_reason":"length"}]}\n\ndata: [DONE]\n\n'));
 receipt.finish({httpStatus:200});
 assert.equal(records.at(-1).finishReason,'length');
 assert.equal(records.at(-1).executionStage,'COMPACTION');
});

test('compaction records native and forwarded output caps independently',()=>{
 const body={messages:[],max_tokens:4096};
 const events=[];
 modelReceipt({body,request:JSON.stringify(body),model:'test',
  reasoning:{executionStage:'COMPACTION',nativeMaxOutputTokens:8192},emit:(_,event)=>events.push(event)});
 assert.equal(events[0].requestContext.nativeMaxOutputTokens,8192);
 assert.equal(events[0].requestContext.forwardedMaxOutputTokens,4096);
});

test('length before a complete tool argument or Markdown reply is never proof of a completed decision',()=>{
 for(const name of ['write','edit','apply_patch','runtime_python_execute','runtime_browser_chunk',null]){
  const events=[];
  const body={stream:true,messages:[],max_tokens:4096,tools:['analysis__analyze_evidence',name].filter(Boolean).map(name=>({type:'function',function:{name}}))};
  const receipt=modelReceipt({model:'example',body,request:JSON.stringify(body),emit:(_,payload)=>events.push(payload)});
  const delta=name?{tool_calls:[{index:0,id:'call_test',type:'function',function:{name,arguments:'{"value":"unfinished-private'}}]}:{content:'# unfinished-private'};
  const frame={choices:[{index:0,delta,finish_reason:'length'}]};
  receipt.observe(Buffer.from('data: '+JSON.stringify(frame)+'\n\ndata: [DONE]\n\n'));
  receipt.finish({httpStatus:200});
  const end=events.at(-1);
  assert.equal(end.finishReason,'length');
  assert.equal(end.evidenceDecision,'UNDETERMINED');
  assert.doesNotMatch(JSON.stringify(events),/unfinished-private/);
 }
});

test('observe query disclosure on actual requests without persisting tool schemas',()=>{
 for(const [tools,expected] of [[undefined,undefined],[[],false],
    [[{name:'runtime_python_analysis_query'}],true],
    [[{function:{name:'runtime_python_analysis_query',description:'private schema'}}],true],
    [[{name:'runtime_python_analysis_run_guide'}],false],
    [[{function:{name:'runtime_python_analysis_run_guide',description:'private schema'}}],false],
    [[{function:{name:'runtime_python_frontend_generate_report',description:'private schema'}}],false],
    [[{name:'runtime_python_analysis_explore'}],false]]){
  const body={messages:[],tools};
  const events=[];
  const receipt=modelReceipt({body,request:JSON.stringify(body),model:'test',emit:(_,data)=>events.push(data)});
  receipt.finish({httpStatus:200});
  assert.equal(events.at(-1).requestContext.analysisQueryVisible,expected);
  assert.equal(events.at(-1).requestContext.frontendReportVisible,tools?.some(t=>
    (t.function?.name??t.name)==='runtime_python_frontend_generate_report'));
  assert.equal(events.at(-1).requestContext.analysisRunGuideVisible,tools?.some(t=>
    (t.function?.name??t.name)==='runtime_python_analysis_run_guide'));
  assert.ok(!JSON.stringify(events).includes('private schema'));
 }
});
