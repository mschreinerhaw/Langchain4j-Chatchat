import test from 'node:test';
import assert from 'node:assert/strict';
import {projectProgress} from '../src/analysis-reuse.mjs';

const sql='runtime_python_analysis_query',market='runtime_direct_market_get_history';
const tools=new Map([sql,market,'runtime_analysis_diagnose','runtime_python_analysis_catalog',
  'runtime_python_frontend_generate_report'].map(name=>[name,{}]));
const receipt={status:'SUCCEEDED',resultRef:{sha256:'a'.repeat(64)},rows:1,fields:['v'],
  resultTable:'r_'+'1'.repeat(20),semanticHint:'silent'.repeat(50),previewComplete:true,
  preview:[{v:'q"}\\'.repeat(64)}]};
function add(body,name,r){
  const id=String(body.messages.length);
  body.messages.push({role:'assistant',tool_calls:[{id,function:{name,arguments:'{}'}}]},
    {role:'tool',tool_call_id:id,content:typeof r==='string'?r:JSON.stringify(r)});
}
test('legacy mode is transparent and progress-only never edits native results',()=>{
  const b={messages:[]};
  add(b,sql,receipt);add(b,sql,receipt);
  const copy=structuredClone(b);
  projectProgress(b,tools,'off');assert.deepEqual(copy,b);
  assert.equal(projectProgress(b,tools,'C').sameEvidence,1);
  assert.deepEqual(b.messages.slice(1),copy.messages);
});
test('distinct results with identical previews keep their own references and original precision',()=>{
  const b={messages:[]};
  for(const i of [1,2,3,4])add(b,sql,JSON.stringify({...receipt,resultTable:'r_'+String(i).repeat(20),
    resultRef:{sha256:String(i).repeat(64)}}).replace('"rows":1','"other":9007199254740993,"rows":1'));
  const original=b.messages[3].content;
  const progress=projectProgress(b,tools,'D');
  assert.equal(progress.sameEvidence,0);assert.equal(progress.matchingPreviews,3);
  assert.ok(progress.saved>0);
  assert.ok(b.messages[4].content.includes('9007199254740993'));
  assert.equal(JSON.parse(b.messages[4].content).preview.sameFieldAsEarlierResult,receipt.resultTable);
  assert.equal(JSON.parse(b.messages[4].content).resultRef.sha256,'2'.repeat(64));
  assert.equal(b.messages[4].tool_call_id,'2');
  assert.ok(original.includes('silent'));
  assert.deepEqual(JSON.parse(b.messages.at(-1).content).preview,receipt.preview);
  assert.ok(!b.messages[0].content.includes('silent'));
});
test('different pages, mismatches and new user requests do not inherit an earlier receipt',()=>{
  const b={messages:[]};
  add(b,sql,receipt);b.messages.push({role:'user',content:'next'});
  add(b,sql,{...receipt,projectionCheck:{state:'MISMATCH'}});
  add(b,sql,{...receipt,preview:[2]});
  add(b,market,{_runtimeTrace:{traceId:'original-1',state:'EMPTY_PAGE',parsedRows:0}});
  add(b,market,{_runtimeTrace:{traceId:'original-2',state:'RETURNED',parsedRows:1},items:[1]});
  const p=projectProgress(b,tools,'D');
  assert.equal(p.projectionMismatch,1);assert.equal(p.saved,0);
  assert.equal(p.emptyPages,1);assert.equal(p.sameEvidence,0);
  assert.equal(projectProgress(b,new Map(),'D'),undefined);
});
test('notes are provisional and cannot promote arbitrary text into system context',()=>{
  const b={messages:[]};
  add(b,'runtime_python_analysis_catalog',{status:'SUCCEEDED',items:[{goal:'secret',status:'BLOCKED'}]});
  add(b,'runtime_python_analysis_catalog',{status:'SUCCEEDED',items:[{goal:'secret',status:'COMPLETED'}]});
  assert.deepEqual(projectProgress(b,tools,'D').modelNotes,{COMPLETED:1});
  assert.ok(!b.messages[0].content.includes('secret'));
});

test('deduplicate only byte-identical market items in an identical request scope',()=>{
  const b={messages:[]};
  for(let i=0;i<5;i++){
    add(b,market,{items:[{v:'x'.repeat(256)}],_runtimeTrace:{traceId:'original-'+i,state:'RETURNED',parsedRows:1}});
    if(i===2)b.messages.at(-2).tool_calls[0].function.arguments='{"offset":1}';
    const last=b.messages.at(-1);
    last.content=[{type:'text',text:last.content}];
  }
  const p=projectProgress(b,tools,'D');
  assert.equal(p.sameEvidence,3);
  const read=i=>JSON.parse(b.messages[i].content[0].text);
  assert.equal(read(4).items.sameItemsAsEarlierTrace,'original-0');
  assert.equal(read(4)._runtimeTrace.traceId,'original-1');
  assert.ok(Array.isArray(read(6).items));
  assert.ok(Array.isArray(read(10).items));
});
test('Code Mode receipt markers carry scoped references but never executable text',()=>{
  const b={messages:[]};
  const r={traceId:'trace-1234',javaState:'EMPTY_PAGE',parsedRows:0,content:'secret'};
  add(b,'execute','out\n[runtime.resource-receipts.v1] '+JSON.stringify({receipts:[r]}));
  const p=projectProgress(b,new Map([['execute',{}]]),'D');
  assert.equal(p.lastTrace,r.traceId);
  assert.equal(p.emptyPages,1);
  assert.ok(!b.messages[0].content.includes('secret'));
});
