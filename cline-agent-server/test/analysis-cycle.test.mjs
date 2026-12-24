import test from 'node:test';
import assert from 'node:assert/strict';
import {cycleObserver,cycleReceipt,reportIdentity,unchangedTextEdit} from '../src/analysis-progress.mjs';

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
  assert.equal(compact(result).preview,undefined);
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
  assert.match(receipt.reuseFeedback.next,/semantics:"s4"/);
  assert.equal(receipt.reportBinding.tableRef,'r_test');
});
