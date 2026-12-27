import test from 'node:test';
import assert from 'node:assert/strict';
import {checkProjection,deliveryReview,queryWindow,resultRange,cycleReceipt} from '../src/analysis-progress.mjs';

test('pagination only suggests an unpaged, compatible result',()=>{
  const input={sql:'select k from t where k>5 order by k',tables:{t:'ref:a'}};
  const full={window:queryWindow(input,[]),resultTable:'r_original',resultRef:{path:'output/result/test.json'},rows:87};
  const query=tail=>({...input,sql:input.sql+tail});
  const page=queryWindow(query(' OFFSET 3'),[full]);
  assert.equal(page.hint.resultTable,full.resultTable);
  assert.equal(queryWindow(query(' LIMIT 3 OFFSET 6'),[{window:page}]).hint.resultTable,undefined);
  assert.equal(queryWindow(query(' LIMIT 10'),[{...full,sampleScope:{}}]).hint,undefined);
  assert.equal(queryWindow({...query(' offset 1'),tables:{t:'ref:b'}},[full]).hint,undefined);
  assert.equal(queryWindow({sql:input.sql.replace('>5','>8')+' OFFSET 3',tables:input.tables},[full]).hint,undefined);
});

test('row ranges preserve JSON strings, nesting and exact integers',()=>{
  const data='[{"x":1}, {"k":9007199254740993,"v":[",]","a\\"b"]}, {"k":3}]';
  const page=resultRange(data,1,1);
  assert.equal(page.total,3);
  assert.equal(page.text,'[{"k":9007199254740993,"v":[",]","a\\"b"]}]');
  assert.equal(page.nextStartRow,2);
  assert.equal(resultRange(data,3,1).text,'[]');
  assert.ok(resultRange(data,4,1).error);
  assert.ok(resultRange(data,-1,1).error);
  assert.equal(resultRange('[]',0,1).total,0);
  const large=JSON.stringify(Array(50).fill(['\u5b57'.repeat(100)]));
  const first=resultRange(large,0,50);
  assert.ok(Buffer.byteLength(first.text)<=6144 && first.nextStartRow>3);
  assert.equal(JSON.parse(first.text).length,first.nextStartRow);
});

test('overlap is advisory for descending offsets, including LIMIT after OFFSET',()=>{
  const at=n=>({sql:'select * from t order by k offset '+n+' limit 2'});
  const last={window:queryWindow(at(16),[])};
  assert.equal(queryWindow(at(15),[last]).hint.overlapPositions,1);
  assert.equal(queryWindow(at(14),[last]).hint.overlapPositions,undefined);
});

test('replaying an empty page retains the full result locator and never binds the empty table',()=>{
  const full={window:queryWindow({sql:'select * from t'},[]),rows:9,resultTable:'r_full',
    resultRef:{path:'output/result/a.json'},registration:{},kind:'DELIVERY',fields:['k']};
  const pagination=queryWindow({sql:'select * from t OFFSET 9 LIMIT 3'},[full]).hint;
  const data={tool:'analysis.query',status:'SUCCEEDED',computation:'reused',rows:0,
    resultTable:'r_empty',resultRef:{sha256:'hash'},pagination};
  const out=cycleReceipt(data,{completed:['r_empty']},null,true,[full]);
  assert.equal(out.pagination.endOfResult,true);
  assert.equal(out.reuseFeedback.unpagedResult.tableRef,'r_full');
  assert.equal(out.reportBinding,undefined);
});

test('overlap counts the union of older positions but never another binding',()=>{
  const window=(n,prior=[])=>queryWindow({sql:'select * from t order by x limit 10 offset '+n,tables:{t:'one'}},prior);
  const prior=[0,3,24].map(n=>({window:window(n)}));
  assert.equal(window(5,prior).hint.overlapPositions,8);
  assert.equal(window(13,prior).hint.overlapPositions,undefined);
  assert.equal(queryWindow({sql:'select * from t order by x limit 10 offset 5',tables:{t:'two'}},prior).hint,undefined);
});

test('SDK projection comparison does not turn mixed scope, lost bytes or rounded integers into proof',()=>{
  const receipt={resultRef:{sha256:'abc'},rows:1,preview:[{n:2}],previewComplete:true,outerSelect:{source:'t',aggregates:{n:'count_star'}}};
  const page={total:1,sha256:'abc',text:'[{"n":2}]'};
  const verify=(changes={},delta={})=>checkProjection({...receipt,...changes},{...page,...delta},[{alias:'t',snapshotRows:3}]);
  assert.equal(verify().state,'OUTPUT_MATCH');
  assert.equal(verify().business,'UNVERIFIED');
  assert.equal(verify().rowBalance.review,'CHECK_FILTERS_GROUPS_OR_DERIVATION');
  assert.equal(verify({sampleScope:{}}).rowBalance,undefined);
  assert.equal(verify({rows:2}).state,'MISMATCH');
  assert.equal(verify({}, {sha256:'xyz'}).state,'UNVERIFIED');
  assert.equal(verify({}, {text:'[{"n":"2"}]'}).state,'MISMATCH');
  assert.equal(verify({}, {text:'[{"n":9007199254740993}]'}).state,'ROW_COUNT_ONLY');
  assert.equal(verify({rows:2,previewComplete:false},{total:2}).state,'PREFIX_MATCH');
  assert.equal(verify({rows:0,preview:[]},{total:0,text:'[]'}).state,'OUTPUT_MATCH');
});

test('review separates SDK evidence, unused inputs and unresolved business assertions',()=>{
  const review=deliveryReview({evidence:{literalSummary:true,possibleValueConflicts:[{}]}},
    [{registration:{inputs:['a']},outerSelect:{joined:true}}],
    [{path:'a',alias:'s1',sourceComplete:false},{path:'b',alias:'s2'}]);
  assert.deepEqual(review.sources,['s1']);
  assert.deepEqual(review.otherInputs,['s2']);
  assert.ok(review.signals.includes('checkJoinCardinality'));
  assert.ok(review.signals.includes('possibleValueConflicts'));
  assert.ok(review.signals.includes('partialInput'));
  assert.equal(review.business,'UNVERIFIED');
  assert.ok(deliveryReview(undefined,[],[]).signals.includes('noVerifiedTableLink'));
});

test('producer rules and long dictionaries remain available without merging ambiguous field definitions',async()=>{
  const {snapshotMeaning,semanticView,definitionPage,catalogSemantics}=await import('../src/opencode-analysis/snapshot-meaning.mjs');
  const text='长定义🌍'.repeat(2500);
  const row=snapshotMeaning({path:'p',observedFields:['x']},{declarations:{grain:text,dataDescription:text},
    producerSemanticDeclaration:{fields:[{name:'x',meaning:'different',unit:'m'}],
      evidenceScope:{grain:'alternative'},rules:[{ruleId:'a',basis:text}]},
    fields:{x:{semanticStatus:'DECLARED',declaration:{description:text,valueLabels:{x:text}}}}},'s1');
  const view=semanticView(row);
  assert.ok(view.grain.endsWith('…'));
  assert.equal(view.scopeConflict,true);
  assert.equal(row.fields.x.reviewConflict,true);
  const read=field=>{
    let offset=0,json='';
    for(;;){
      const page=definitionPage(row,offset,field);
      assert.ok(Buffer.byteLength(JSON.stringify(page))<4200);
      json+=page.definitionJson;
      if(page.complete)return JSON.parse(json);
      assert.ok(page.nextOffset>offset);
      offset=page.nextOffset;
    }
  };
  assert.deepEqual(catalogSemantics(row,400).fullDefinition,{semantics:'s1',definition:true});
  assert.equal(view.templateNoteTruncated,true);
  assert.ok(view.templateNote.length<320);
  assert.equal(read().declarations.dataDescription,text);
  assert.equal(read().rules[0].basis,text);
  assert.equal(read('x').schema.valueLabels.x,text);
  assert.equal(read('x').producer[0].unit,'m');
  assert.equal(definitionPage(row,0,'absent'),undefined);
});

test('metric evidence requires verified result registrations and reports scope ambiguity',async()=>{
  const {metricReview}=await import('../src/analysis-progress.mjs');
  const input={mode:'metric',name:'k',label:'one',resultTable:'r1',field:'v',displayed:'1.00'};
  const queries=[{resultTable:'r1',registration:{inputs:['p']},resultRef:{sha256:'sha'},outerSelect:{measureInputs:{v:'x'}}}];
  const evidence=metricReview([input,{...input,displayed:'2.00'}],queries,
    [{path:'p',alias:'s1',fields:{x:{unit:'m'}}}]);
  assert.equal(evidence.links[0].inputUnit,'m');
  assert.ok(evidence.issues.includes('sharedLabelCheckScopeAndPrecision'));
  assert.equal(evidence.business,'UNVERIFIED');
  assert.equal(metricReview([input],[],[]).resolved,0);
  assert.equal(metricReview(undefined,[],[]).state,'UNVERIFIED');
});

test('cell comparison uses original digits, never approves unverified precision or derived values',async()=>{
  const {metricReview}=await import('../src/analysis-progress.mjs');
  const q={resultTable:'r',registration:{inputs:[]},resultRef:{sha256:'sha'}};
  const check=(displayed,extra={})=>metricReview([{mode:'cell',field:'x',row:1,resultTable:'r',displayed,...extra}],
    [q],[],new Map([['r',[{x:'9007199254740993.1000'}]]])).links[0].cellCheck;
  assert.equal(check('9,007,199,254,740,993.10'),'MATCH');
  assert.equal(check('9007199254740993.11'),'MISMATCH');
  assert.equal(check('9007199254740993.1',{mode:'metric',decimals:1}),undefined);
});
