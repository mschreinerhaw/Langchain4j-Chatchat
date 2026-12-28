import test from 'node:test';
import assert from 'node:assert/strict';
import {recentProgress,applyAdvice} from '../src/analysis-diagnosis.mjs';
import {resourceReceipt} from '../src/opencode-analysis/resource-receipts.mjs';

const pair=(id,args,out,name='write')=>[
  {role:'assistant',tool_calls:[{id,function:{name,arguments:JSON.stringify(args)}}]},
  {role:'tool',tool_call_id:id,content:out},
];
test('initialization and missing response must not create a trace',()=>{
  assert.equal(resourceReceipt(undefined,200,Buffer.from('{}')).traceId,undefined);
  assert.equal(resourceReceipt('test',200,Buffer.from('{}')).state,'UNCONFIRMED');
});
test('Java trace survives empty raw page and is not reused for another tool',()=>{
  const traceId='f4d1a6b7-93f2-4c8a-a191-3cc437fc9bdd';
  const result={content:[{type:'text',text:'{"items":[]}'}],_meta:{analysisReceipt:{tool:'read',traceId,parsedRows:0}}};
  const body=Buffer.from(JSON.stringify({result}));
  assert.equal(resourceReceipt('read',200,body).traceId,traceId);
  assert.equal(resourceReceipt('read',200,body).parsedRows,0);
  assert.equal(resourceReceipt('other',200,body).traceId,undefined);
});
test('same error requires unchanged parameters and adjacent matched responses',()=>{
  const a=pair('a',{},'Missing key'),b=pair('b',{},'Missing key');
  const messages=[...a,...b,...pair('c',{},'Missing key')];
  const observed=recentProgress(messages);
  assert.equal(observed.kind,'error');
  assert.equal(observed.rounds,3);
  assert.equal(recentProgress([...a,...pair('b',{path:'x'},'Missing key')]),undefined);
  assert.equal(recentProgress([...a,...pair('b',{},'changed')]),undefined);
  assert.equal(recentProgress([...a,{role:'user',content:'new evidence'},...b]),undefined);
  assert.equal(recentProgress([...a,b[0],a[1]]),undefined);
  const request={messages:[...messages],tools:[{name:'write'}]};
  assert.ok(applyAdvice(request,observed,'CHANGE_STRATEGY'));
  assert.deepEqual(request.messages.slice(1),messages);
  assert.equal(request.tools.length,1);
});
test('page offsets, output changes and concurrent batches are distinct',()=>{
  const output=JSON.stringify({resultRef:{sha256:'a'}});
  const a=pair('a',{offset:0},output,'query'),b=pair('b',{offset:10},output,'query');
  assert.equal(recentProgress([...a,...b]),undefined);
  assert.equal(recentProgress([...a,...pair('c',{offset:0},output,'query')]).kind,'duplicate');
  assert.equal(recentProgress([...a,{...b[0],tool_calls:[...b[0].tool_calls,...a[0].tool_calls]},b[1]]),undefined);
});

import {supplyBinding} from '../src/supply-binding.mjs';
test('only bind the complete set of unique verified supply aliases',()=>{
  const receipt={code:'INVALID_REQUEST',unboundTables:['source_a','source_b']};
  const sources=[{alias:'source_a',datasetReference:'a'},{alias:'source_b',datasetReference:'b'}];
  assert.deepEqual(supplyBinding({},receipt,sources),{source_a:'a',source_b:'b'});
  assert.equal(supplyBinding({tables:{}},receipt,sources),undefined);
  assert.equal(supplyBinding({},receipt,sources.slice(1)),undefined);
  assert.equal(supplyBinding({},receipt,[...sources,sources[0]]),undefined);
  assert.equal(supplyBinding({},{...receipt,code:'SQL_EXECUTION_ERROR'},sources),undefined);
});

import {includeLookup} from '../src/analysis-diagnosis.mjs';
test('adding a lookup preserves exact numeric text and tracks repeated pages',()=>{
  const page=id=>{
    const result={content:[{text:'{"items":[{"n":9007199254740993,"price":1.2300}]}'}]};
    includeLookup(result,{traceId:id,state:'RETURNED'});
    assert.match(result.content[0].text,/9007199254740993.*1[.]2300/);
    return pair(id,{},result.content[0].text,'resource');
  };
  assert.equal(recentProgress([...page('a'),...page('b')]).rounds,2);
});

import {resourceHistory} from '../src/analysis-diagnosis.mjs';
test('repeated upstream page must have the same request and identical Java evidence',()=>{
  const log=resourceHistory();
  const request={params:{name:'resource',arguments:{offset:0}}};
  const receipt={traceId:'a',rawSha256:'first',state:'EMPTY_PAGE'};
  log.observe(request,receipt);
  assert.equal(log.candidate(request),undefined);
  log.observe(request,{...receipt,traceId:'b'});
  assert.equal(log.candidate(request).traceId,'b');
  assert.equal(log.candidate({params:{name:'resource',arguments:{offset:2}}}),undefined);
  log.observe(request,{...receipt,rawSha256:'next'});
  assert.equal(log.candidate(request),undefined);
  log.invalidate(request);
  assert.equal(log.candidate(request),undefined);
});
test('SDK timing noise cannot hide the same failure; changed snapshot resets diagnosis',()=>{
  const error=(id,version,durationMs)=>pair(id,{code:'query'},'Error: '+JSON.stringify({
    schemaVersion:'analysis-tool-receipt.v1',status:'FAILED',code:'INVALID_REQUEST',
    inputSnapshotVersion:version,detail:'Unknown binding',durationMs}),'execute');
  assert.equal(recentProgress([...error('a','s1',10),...error('b','s1',30)]).kind,'error');
  assert.equal(recentProgress([...error('a','s1',10),...error('b','s2',10)]),undefined);
});

import {emptyScope} from '../src/analysis-diagnosis.mjs';
test('no progress across empty periods is distinct from pagination or other goals',()=>{
  const log=emptyScope();
  const observe=(day,extra={})=>log.observe({params:{arguments:{target:'abc',day,...extra}}},
    {tool:'resource',state:'EMPTY_PAGE',parsedRows:0,rawSha256:'same'});
  observe('2025-01-01');observe('2025-02-01');
  assert.equal(log.next(),undefined);
  observe('2025-03-01');assert.equal(log.next().rounds,2);
  observe('2025-04-01');assert.equal(log.next().rounds,3);
  observe('2025-05-01',{offset:12});assert.equal(log.next(),undefined);
  observe('2025-06-01');assert.equal(log.next(),undefined);
  observe('2025-07-01',{target:'def'});assert.equal(log.next(),undefined);
  observe('2025-08-01',{target:'def'});log.observe({params:{}},{state:'RETURNED'});
  assert.equal(log.next(),undefined);
});

import {receiptProjection} from '../src/opencode-analysis/resource-receipts.mjs';
test('20-call batch retains early trace lookups in the original byte budget',()=>{
  const window={sequence:0,receipts:[]};
  const projection=receiptProjection(()=>window);
  projection.begin();
  for(let i=0;i<20;i++)window.receipts.push({
    sequence:++window.sequence,tool:'read',traceId:'id-'+i,parsedRows:1,
    state:'RETURNED',content:'a'.repeat(2500),metadata:'b'.repeat(530)
  });
  const part={type:'text',text:'[]'};
  assert.ok(projection.project({tool:'execute',result:{content:[part]}}));
  const summary=JSON.parse(part.text.split('[runtime.resource-receipts.v1] ')[1]);
  assert.equal(summary.omitted,0);
  assert.equal(summary.receipts[0].traceId,'id-0');
  assert.ok(Buffer.byteLength(JSON.stringify(summary.receipts))<=8192);
});

import {resultCycle} from '../src/analysis-diagnosis.mjs';
test('rotating references trigger a review, new values and user turns reset it',()=>{
  const ref=(id,k,n=1)=>pair(id,{code:k},JSON.stringify({table:'r_'+k.repeat(20),rows:n}),'execute');
  const messages=[...ref('1','a'),...ref('2','b'),...ref('3','b'),...ref('4','a'),...ref('5','b')];
  assert.equal(resultCycle(messages).rounds,3);
  assert.equal(resultCycle([...messages,...ref('6','a',2)]),undefined);
  assert.equal(resultCycle([...messages,{role:'user',content:'check'},...ref('7','b')]),undefined);
});

test('confirmed validation failures retain error identity across trace IDs without modifying tool calls',()=>{
 const rejected=id=>pair(id,{size:12},JSON.stringify({status:'ERROR',executed:false,upstreamDispatched:false,
    errorCode:'INVALID_REQUEST',issue:{field:'size',maximum:9},_runtimeTrace:{traceId:id}}),'runtime_direct_sample');
 const messages=[...rejected('a'),...rejected('b')];
 const observation=recentProgress(messages);
 assert.equal(observation.kind,'error');
 const request={messages:structuredClone(messages)};
 assert.equal(applyAdvice(request,observation,'REPAIR_CODE'),true);
 assert.deepEqual(request.messages.slice(1),messages);
});

test('review identifies missing required arguments from current schema without echoing user values',()=>{
 const body={tools:[{function:{name:'build',parameters:{required:['target','payload','optional.bad']}}}],
  messages:[1,2,3].flatMap(i=>[{role:'assistant',tool_calls:[{id:'c'+i,function:{name:'build',arguments:'{"target":"private"}'}}]},
    {role:'tool',tool_call_id:'c'+i,content:'Invalid arguments for tool build: Missing key'}])};
 const original=structuredClone(body.messages);
 assert.ok(applyAdvice(body,recentProgress(body.messages),'CHANGE_STRATEGY'));
 assert.match(body.messages[0].content,/Missing required keys: payload\./);
 assert.doesNotMatch(body.messages[0].content,/private|optional.bad|target/);
 assert.deepEqual(body.messages.slice(1),original);
});

test('unchanged SQL gives an actionable authorized reference without copying raw parameters',()=>{
  const ref='r_'+'f'.repeat(20);
  const make=(id,page=0,patch={})=>pair(id,{sql:'private query',page},JSON.stringify({
    status:'SKIPPED',computation:'reused',resultTable:ref,resultRef:{sha256:'a'.repeat(64),path:'private path'},
    analysisItem:{reason:'UNCHANGED_RESULT',evidence:{resultTable:ref,resultRef:{sha256:'a'.repeat(64)}}},...patch
  }),'runtime_python_analysis_query');
  assert.equal(recentProgress([...make('1'),...make('2',1)]),undefined);
  assert.equal(recentProgress([...make('1'),...make('2',0,{resultRef:{sha256:'b'.repeat(64)}})]),undefined);
  for(const [patch,enabled,expected] of [[{},true,true],[{status:'SUCCEEDED'},true,true],[{},false,true],[{resultTable:'untrusted'},true,false],
     [{projectionCheck:{state:'MISMATCH'}},true,false],[{sampleScope:true},true,false],[{analysisItem:null},true,false]]){
    const messages=[...make('1'),...make('2',0,patch)];
    const original=structuredClone(messages);
    const tools=enabled?['runtime_python_files','runtime_python_frontend_generate_report'].map(name=>({function:{name}})):[];
    assert.ok(applyAdvice({messages,tools},recentProgress(messages),'REUSE_RESULT'));
    assert.equal(messages[0].content.includes(ref),expected);
    assert.equal(messages[0].content.includes('tableRef'),enabled&&expected);
    assert.equal(messages[0].content.includes('startRow'),enabled&&expected);
    assert.doesNotMatch(messages[0].content,/private|untrusted/);
    assert.deepEqual(messages.slice(1),original);
  }
});
