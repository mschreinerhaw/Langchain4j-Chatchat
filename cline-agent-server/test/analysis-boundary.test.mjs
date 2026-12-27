import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {analysisBoundary,itemLedger,verifiedReplayPreview} from '../src/analysis-progress.mjs';
import {branchProgress} from '../src/opencode-analysis/index.mjs';

test('verified reuse survives interleaving and respects pages, changed data and repairs',()=>{
  const b=analysisBoundary({repair:2});
  const r={status:'SUCCEEDED',resultTable:'r1',rows:0,resultRef:{sha256:'a'},computation:'reused'};
  for(const k of ['a','b','a','b'])assert.equal(b.verified(k,r),undefined);
  assert.equal(b.verified('a',r).evidence.rows,0);
  assert.equal(b.verified('a',{...r,resultRef:{sha256:'b'}}),undefined);
  assert.equal(b.verified('b',{...r,sampleScope:true}),undefined);
  for(const reason of ['first','second','second'])b.failure('key','SQL_EXECUTION_ERROR',reason);
  assert.equal(b.blocked('key').status,'FAILED');
  assert.equal(b.blocked('key').detail,'second');
  assert.equal(b.blocked('corrected'),undefined);
  b.failure('key','SQL_EXECUTION_ERROR','new');
  assert.equal(b.blocked('key'),undefined);
});
test('item recovery preserves siblings',()=>{
  const db=new DatabaseSync(':memory:');
  const notes=itemLedger(db);
  const item={goal:'one',status:'BLOCKED',reason:'unknown grain',missing:'key',evidence:'none',resume:'supply key'};
  notes(item);
  notes({...item,goal:'two',status:'SKIPPED'});
  notes({...item,status:'COMPLETED',evidence:'new key supplied'});
  assert.deepEqual(notes().map(x=>x.status),['COMPLETED','SKIPPED']);
  assert.throws(()=>notes({...item,goal:''}));
  db.close();
});
test('same-turn probes, sibling sessions and changed catalog stay independent',()=>{
  const b=branchProgress();
  function observe(sessionID,n=1){
    const part={text:JSON.stringify({status:'SUCCEEDED',n})};
    b.observe({sessionID,tool:'runtime_python_analysis_catalog',input:{},status:'completed',result:{content:[part]}});
    return JSON.parse(part.text).analysisItem;
  }
  for(let i=0;i<2;i++){b.request('a');assert.ok(!observe('a'));assert.ok(!observe('a'));}
  b.request('a');assert.equal(observe('a').reason,'NO_NEW_EVIDENCE');
  b.request('b');assert.ok(!observe('b'));
  b.request('a');assert.ok(!observe('a',2));
});

test('skipping recomputation preserves a verified small preview without promoting partial data',()=>{
 const r={status:'SUCCEEDED',resultRef:{sha256:'a'},resultTable:'r1',computation:'reused',
   projectionCheck:{state:'OUTPUT_MATCH'},previewComplete:true,rows:1,fields:['value'],preview:[{value:'0.123456789012345678'}]};
 assert.deepEqual(verifiedReplayPreview(r),{fields:r.fields,preview:r.preview,previewComplete:true});
 const pagination={kind:'duplicate',rows:1};
 assert.deepEqual(verifiedReplayPreview({...r,pagination}).pagination,pagination);
 assert.deepEqual(verifiedReplayPreview({...r,rows:0,preview:[]}).preview,[]);
 for(const patch of [{status:'FAILED'},{rows:2},{previewComplete:false},{sampleScope:{}},{projectionCheck:null},
    {projectionCheck:{state:'MISMATCH'}},{preview:[{value:'甲'.repeat(800)}]},{resultRef:null}])
  assert.deepEqual(verifiedReplayPreview({...r,...patch}),{previewComplete:false});
});
