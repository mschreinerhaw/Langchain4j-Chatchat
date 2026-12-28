import test from 'node:test';
import assert from 'node:assert/strict';
import {staleSnapshotBinding,priorBindingHint,reportSections,missingSnapshotBinding,pageCoverage,cycleObserver,cycleReceipt,reportIdentity,unchangedTextEdit} from '../src/analysis-progress.mjs';

function step(observe,k,hash=k){
  return observe(k==='B'?'files':'analysis_query',{sql:k},{content:[{text:JSON.stringify({
    tool:'analysis.query',status:'SUCCEEDED',resultTable:'table'+k,resultRef:{sha256:hash}
  })}]});
}
test('mixed MCP calls form one bounded cycle while changing evidence or failing breaks it',()=>{
  const observe=cycleObserver();
  let hit;
  for(const k of 'ABCAB')assert.equal(step(observe,k),undefined);
  for(const k of 'CABC')hit=step(observe,k);
  assert.deepEqual(hit,{period:3,cycles:3,tools:['analysis_query','files'],completed:['tableA','tableC']});
  assert.equal(step(observe,'A','changed'),undefined);
  assert.equal(observe('files',{}, {isError:true}),undefined);
  assert.equal(step(observe,'A'),undefined);
  assert.equal(step(observe,'A'),undefined);
  assert.equal(step(observe,'A').cycles,3);
  assert.equal(step(cycleObserver(),'A'),undefined);
});
test('compact only verified replays and distinguish unknown delivery coverage',()=>{
  const result={tool:'analysis.query',status:'SUCCEEDED',resultTable:'r1',resultRef:{sha256:'abc',path:'p'},
    computation:'reused',preview:[1],rows:1};
  const rule={minimumReports:1,alternativeFormats:['html']};
  const compact=data=>cycleReceipt(data,{period:2},{platformRule:rule,observed:[],partial:false},true);
  assert.deepEqual(compact(result).preview,[1]);
  assert.equal(compact(result).previewComplete,false);
  assert.equal(compact({...result,previewComplete:true}).previewComplete,true);
  assert.equal(compact(result).resultRef,result.resultRef);
  assert.equal(compact(result).reuseFeedback.delivery.pending,1);
  for(const extra of [{sampleScope:{}},{scratch:true},{computation:'computed'},{outputs:[{}]},{evidenceNote:'risk'}])
    assert.deepEqual(compact({...result,...extra}).preview,[1]);
  assert.equal(cycleReceipt(result,{}, {platformRule:rule,observed:[],partial:true},true).reuseFeedback.delivery.pending,undefined);
  assert.equal(cycleReceipt(result,{}, {platformRule:rule,observed:[{path:'output/test.html'}]},true).reuseFeedback.delivery.pending,0);
});

test('unchanged failed attempts retain the diagnostic and never count as completed results',()=>{
  const observe=cycleObserver();
  const failure={error:'invalid argument'};
  const call=()=>observe('report',{x:1},{isError:true,content:[{text:JSON.stringify(failure)}]});
  call();call();
  const cycle=call();
  assert.equal(cycle.repeatedErrors,true);
  assert.deepEqual(cycle.completed,[]);
  assert.equal(cycleReceipt(failure,cycle).error,failure.error);
});

test('three interleaved queries keep their own identity over many model requests',()=>{
  const observe=cycleObserver();
  const hits=[];
  for(let i=0;i<114;i++){
    const k=String(i%3);
    const data={tool:'analysis.query',status:'SUCCEEDED',resultTable:'ref'+k,resultRef:{sha256:'digest'+k},
      computation:'reused',previewComplete:false,preview:[i],durationMs:i};
    const hit=observe('analysis_query',{sql:'select '+k},{content:[{text:JSON.stringify(data)}]});
    if(hit)hits.push(hit);
  }
  assert.equal(hits.length,109);
  assert.equal(hits.at(-1).cycles,38);
  assert.deepEqual(hits.at(-1).completed,['ref0','ref1','ref2']);
});

test('only unambiguous report-wide edits move out of sections',async()=>{
  const {normalizeReportChanges}=await import('../src/analysis-progress.mjs');
  const set={summary:'done'},mixed={section:1,set:{...set,title:'local'}};
  const edit=normalizeReportChanges({base:'revision',changes:[{section:0,set},mixed]});
  assert.deepEqual(edit.changes,[{set},mixed]);
  assert.ok(unchangedTextEdit({...edit,changes:[edit.changes[0]]},{version:2,sections:[],...set}));
});

test('assembly identity preserves visible order and rejects actual edits',()=>{
  const sections=[{title:'First',metrics:{a:1,b:2}},{title:'Second'}];
  const base={version:2,sections};
  const key=reportIdentity(base);
  assert.equal(key,reportIdentity({sections,theme:'financial-light',layout:'auto',scene:'analysis',version:2}));
  assert.notEqual(key,reportIdentity({...base,sections:[...sections].reverse()}));
  assert.notEqual(key,reportIdentity({...base,sections:[{title:'First',metrics:{b:2,a:1}},sections[1]]}));
  const edit=(section,set)=>unchangedTextEdit({base:'revision',changes:[{section,set}]},base);
  assert.equal(edit(1,{title:'First'}),true);
  assert.equal(edit(2,{title:'First'}),false);
  assert.equal(edit(3,{title:'First'}),false);
  assert.equal(edit(1,{conclusion:''}),false);
});

test('compacted grouped replay links to the registered source without copying field maps',()=>{
  const receipt=cycleReceipt({tool:'analysis.query',status:'SUCCEEDED',resultTable:'r_test',resultRef:{sha256:'digest'},
    computation:'reused',sourceSemantics:[{alias:'s4',displayName:'Shipments',fieldLabels:{code:'Route'}}]},
    {period:3,cycles:4},null,true);
  assert.deepEqual(receipt.reuseFeedback.sources,[{alias:'s4',displayName:'Shipments'}]);
  assert.match(receipt.reuseFeedback.dictionary,/semantics:"s4"/);
  assert.equal(receipt.reportBinding.tableRef,'r_test');
});

test('only contiguous verified bytes of one version establish coverage, including UTF-8 boundaries',()=>{
  const pages=pageCoverage(2);
  const page={path:'a',sha256:'digest',offset:3,text:'abc',bytes:6};
  const end=pages.record(page);
  assert.equal(end.endOfFile,true);
  assert.equal(end.allPagesReturned,false);
  pages.record({...page,offset:0,text:'abc'});
  assert.equal(pages.has(page),false);
  assert.equal(pages.record(page).allPagesReturned,true);
  assert.equal(pages.has({...page,sha256:'changed'}),false);
  assert.equal(pages.has({...page,path:'b'}),false);
  assert.ok(pages.record({...page,offset:0,path:'c',text:'\u4e00\u4e8c'}).allPagesReturned);
});
test('pending report takes precedence over dictionary advice and only binds live results',()=>{
  const cycle={cycles:3,period:2,completed:['a','b']};
  const data={tool:'analysis.query',computation:'reused',status:'SUCCEEDED',resultTable:'a',resultRef:{sha256:'abc'},
    sourceSemantics:[{alias:'s1'}],reuseFeedback:{allPagesReturned:true}};
  const snapshot={platformRule:{alternativeFormats:['html'],minimumReports:1},observed:[],partial:false};
  const valid=cycle.completed.map(resultTable=>({resultTable,rows:20,fields:['code','value'],registration:{},kind:'DELIVERY'}));
  const feedback=(items,view=snapshot)=>cycleReceipt(data,cycle,view,true,items).reuseFeedback;
  assert.match(feedback(valid).next,/frontend_generate_report/);
  const first=cycleReceipt(data,{...cycle,cycles:2},snapshot,true,valid);
  assert.deepEqual(first.reportBinding.draft.sections.map(s=>s.tableRef),cycle.completed);
  assert.equal(feedback(valid).draft,undefined);
  assert.equal(feedback(valid).allPagesReturned,true);
  assert.equal(feedback(valid.slice(1)).draft,undefined);
  assert.equal(feedback(valid,{...snapshot,partial:true}).draft,undefined);
  assert.equal(feedback(valid,{...snapshot,observed:[{path:'output/report.html'}]}).draft,undefined);
});

test('recover exactly one missing authorized alias without overriding custom bindings',()=>{
  const rows=[{alias:'src',datasetReference:'first'},{alias:'aux',datasetReference:'second'}];
  const err={code:'SQL_EXECUTION_ERROR',detail:'Catalog Error: Table with name aux does not exist!\nDid you mean "src"?'};
  const input={tables:{src:'first'}};
  assert.deepEqual(missingSnapshotBinding(input,err,rows),rows[1]);
  for(const tables of [undefined,{}, {src:'second'}, {src:'first',AUX:'first'}])
    assert.equal(missingSnapshotBinding({tables},err,rows),undefined);
  for(const catalog of [[], rows.slice(0,1), [...rows,rows[1]]])
    assert.equal(missingSnapshotBinding(input,err,catalog),undefined);
  assert.equal(missingSnapshotBinding(input,{...err,detail:'Binder Error: column missing'},rows),undefined);
});

test('decode string sections without altering references or accepting partial JSON',()=>{
  const s=[{title:'test',conclusion:'a"example"b and c"two"d',x:'column'}];
  assert.equal(reportSections(s),s);
  const two=[{conclusion:'{{stat:sum:n}} }, {"x"}'},{labels:{n:'Total'}}];
  assert.deepEqual(reportSections(JSON.stringify(two).replace('},{','}},{')),two);
  assert.throws(()=>reportSections('[{"x":"a"}},{"x":'),/sections must/);
  assert.deepEqual(reportSections('[{"section":3,"set":{"title":"T"}}}]','changes'),[{section:3,set:{title:'T'}}]);
  assert.deepEqual(reportSections('{"set":{"title":"T"}}','changes'),[{set:{title:'T'}}]);
  assert.throws(()=>reportSections('[{"set":{"title":"T"}}','changes'),/changes must/);
  assert.deepEqual(reportSections(JSON.stringify(s)),s);
  assert.deepEqual(reportSections(JSON.stringify(s).replaceAll('\\"','"')),s);
  for(const bad of ['[{"title":"x"}','[{"x":"a"name"b"}]','[]','{}','[1]','[{"conclusion":"a","x":"b"c"}]'])
    assert.throws(()=>reportSections(bad),/sections must/);
});

test('replay prioritizes pending delivery and avoids stale previews or repetitive drafts',()=>{
  const data={tool:'analysis.query',status:'SUCCEEDED',resultTable:'r',computation:'reused',resultRef:{sha256:'abc'},preview:[{amount:42}],fields:['amount']};
  const snapshot={platformRule:{alternativeFormats:['html'],minimumReports:1},observed:[],partial:false};
  const verified=[{resultTable:'r',kind:'DELIVERY',registration:{},rows:10,fields:['amount']}];
  const replay=cycles=>cycleReceipt(data,{period:2,cycles,completed:['r']},snapshot,true,verified);
  assert.ok(replay(2).reportBinding.draft);
  const observe=cycleObserver();
  const hit=[...'ACACA'].map(k=>step(observe,k));
  assert.equal(hit[3].partialPeriod,undefined);
  assert.equal(hit[4].partialPeriod,true);
  assert.ok(replay(3).notice);
  assert.deepEqual(replay(3).preview,data.preview);
  assert.deepEqual(replay(3).fields,data.fields);
  assert.equal(replay(3).reportBinding.draft,undefined);
  assert.equal(replay(3).previewComplete,false);
  assert.equal(replay(3).resultRef.sha256,'abc');
  assert.equal(replay(3).reuseFeedback.delivery.pending,1);
});

test('binder hints require a unique verified equivalent with the same filters and parameters',()=>{
  const input={sql:'select tm from t where a=?',parameters:[1]};
  const keyFor=v=>({calculationKey:JSON.stringify(v)});
  const row=col=>({kind:'DELIVERY',registration:{},resultTable:'r',...keyFor({...input,sql:input.sql.replace('tm',col)})});
  const error={code:'SQL_EXECUTION_ERROR',detail:'Binder Error: Referenced column "tm" not found in FROM clause!\nCandidate bindings: "time", "amt"'};
  const hint=(rows,i=input)=>priorBindingHint(i,error,rows,keyFor);
  assert.equal(hint([row('time')]).candidate,'time');
  assert.equal(hint([row('time'),row('amt')]),undefined);
  assert.equal(hint([row('time')],{...input,parameters:[2]}),undefined);
  assert.equal(hint([{...row('time'),registration:null}]),undefined);
  const observe=cycleObserver();
  let cycle;
  for(let i=0;i<3;i++)cycle=observe('analysis_query',input,{isError:true,content:[{text:JSON.stringify({...error,durationMs:i})}]});
  assert.equal(cycle.repeatedErrors,true);
});

test('only correct a stale UUID inside one exact authorized binding after lookup failure',()=>{
  const ref='events#template-binding-1-11111111-1111-4111-8111-111111111111:events';
  const stale=ref.replace('8111','8222');
  const row={alias:'a',datasetReference:ref};
  const fix=(v,catalog=[row])=>staleSnapshotBinding({tables:{a:v}},catalog);
  assert.deepEqual(fix(stale),row);
  for(const v of [ref,stale.replace('binding-1','binding-2'),stale.replace(':events',':other'),'events'])
    assert.equal(fix(v),undefined);
  assert.equal(fix(stale,[row,{...row,alias:'b'}]),undefined);
  assert.equal(fix(stale,[{...row,alias:'b'}]),undefined);
  assert.equal(fix(stale,[row,{alias:'b',datasetReference:stale}]),undefined);
});

test('output renaming preserves delivery and detects repeated SQL even for empty tables',()=>{
  const observe=cycleObserver();
  const run=(i,sql='select a from t where false',sha256='empty')=>observe('analysis_query',
    {sql,resultPath:i+'.json'},{content:[{text:JSON.stringify({status:'SUCCEEDED',rows:0,
      resultTable:'r_'+i,resultRef:{sha256,path:i+'.json'},fields:['a']})}]});
  assert.equal(run(1),undefined);
  assert.equal(run(2),undefined);
  assert.deepEqual(run(3).completed,['r_3']);
  assert.equal(run(4,'select a from t where a is null'),undefined);
  assert.equal(run(5),undefined);
  assert.equal(run(6,undefined,'new'),undefined);
});

test('verified skips retain cycle identity without suppressing new evidence or treating a skip as success',()=>{
  const observe=cycleObserver();
  function query(sql,observations,sha256=sql){
    const evidence={resultTable:'r'+sql,resultRef:{sha256},fields:['v'],rows:2};
    const receipt=observations===1?{status:'SUCCEEDED',...evidence}:
      {status:'SKIPPED',computation:'reused',resultTable:evidence.resultTable,resultRef:evidence.resultRef,
        rows:2,analysisItem:{reason:'UNCHANGED_RESULT',observations,evidence}};
    return observe('analysis_query',{sql},{content:[{text:JSON.stringify(receipt)}]});
  }
  for(const sql of ['a','b','c'])assert.equal(query(sql,1),undefined);
  let hit;
  for(const sql of ['a','b','c'])hit=query(sql,2);
  assert.equal(hit.period,3);
  assert.deepEqual(hit.completed,['ra','rb','rc']);
  assert.equal(query('a',3).partialPeriod,true);
  assert.equal(query('b',3,'new'),undefined);
});

test('large cycles retain verified references beyond the optional draft size',()=>{
  const completed=Array.from({length:9},(_,i)=>'r'+i);
  const verified=completed.map(resultTable=>({kind:'DELIVERY',registration:true,resultTable,rows:1}));
  const response=cycleReceipt({tool:'analysis.query',status:'SKIPPED',computation:'reused'},
    {completed},{platformRule:{minimumReports:1,alternativeFormats:['html']}},true,verified);
  assert.equal(response.cycleFeedback.completedResults.length,9);
  assert.equal(response.cycleFeedback.draft,undefined);
  assert.equal(response.status,'SKIPPED');
});

test('decode exactly one redundant outer closer after a complete report array',()=>{
  const sections=Array.from({length:8},(_,i)=>({title:'Group '+i,conclusion:'"x" }]} {{cell:1:n}}',
    rows:[{item:'key',detail:'?? \\ "nested"'}],options:{labels:['A','B']}}));
  const raw=JSON.stringify(sections);
  for(const suffix of ['}',']',' \n}\t'])assert.deepEqual(reportSections(raw+suffix),sections);
  assert.deepEqual(reportSections('[{"section":1,"set":{"title":"T"}}]}','changes'),[{section:1,set:{title:'T'}}]);
  for(const suffix of ['}}','}{"extra":1}',',',' trailing','[]'])
    assert.throws(()=>reportSections(raw+suffix),e=>e.field==='sections' && e.position===raw.length+suffix.search(/\S/));
  assert.throws(()=>reportSections('[{"title":"secret"}'),e=>e.field==='sections'&&!e.message.includes('secret'));
  assert.throws(()=>reportSections(JSON.stringify(Array(21).fill({}))+'}'),/Received 21 items/);
  assert.throws(()=>reportSections('[{},null]}'),/Item 2/);
});

test('bounded report wire repairs preserve evidence and reject ambiguous wrappers',()=>{
  const s=[{title:'test ,} ,]',rows:[{item:'a',detail:'quote " and ,]'}]}];
  const raw=JSON.stringify(s);
  assert.deepEqual(reportSections(JSON.stringify(raw)),s);
  assert.deepEqual(reportSections(JSON.stringify({sections:s})),s);
  assert.deepEqual(reportSections(raw.slice(0,-2)+',},]'),s);
  assert.deepEqual(reportSections('{"changes":[{"set":{"title":"T"}},]}','changes'),[{set:{title:'T'}}]);
  for(const bad of ['[,]', '[{},,]', '[{"title":,}]', '{"sections":[{}],"base":"x"}', '{"sections":[]}','[{"x":"incomplete}'])
    assert.throws(()=>reportSections(bad),/sections must/);
});
