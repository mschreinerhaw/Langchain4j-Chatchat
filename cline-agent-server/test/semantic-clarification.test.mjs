import test from 'node:test';
import assert from 'node:assert/strict';
import {snapshotMeaning,labelPage,clarificationOptions} from '../src/opencode-analysis/snapshot-meaning.mjs';

test('an observed field without semantics differs from an unknown column',()=>{
  const row=snapshotMeaning({observedFields:['empty','number','constructor']},{},'s1',
    {number:{positive:2,negative:0}});
  assert.equal(labelPage(row,'absent',0),undefined);
  for(const key of row.observedFields){
    const page=labelPage(row,key,0);
    assert.equal(page.meaning,'UNKNOWN');
    assert.equal(page.dictionary,'UNKNOWN');
  }
});

test('labels, meanings and dictionaries are independent, conflicting declarations remain visible',()=>{
  const fields={
    code:{title:'State',valueLabels:{'00':'Open'}},
    type:{description:'Kind'},
    conflict:{description:'Start'},
    wide:{valueLabels:Object.fromEntries(Array.from({length:65},(_,i)=>[i,'value']))}
  };
  const row=snapshotMeaning({observedFields:Object.keys(fields)},{
    fields:Object.fromEntries(Object.entries(fields).map(([k,declaration])=>[k,{semanticStatus:'DECLARED',declaration}])),
    producerSemanticDeclaration:{fields:[{name:'conflict',meaning:'End'}]}
  },'s2');
  const read=key=>labelPage(row,key,0);
  assert.equal(read('code').meaning,'UNKNOWN');
  assert.equal(read('code').dictionary,'DECLARED');
  assert.equal(read('code').valueLabels['00'],'Open');
  assert.equal(read('type').meaning,'DECLARED');
  assert.equal(read('type').dictionary,'UNKNOWN');
  assert.equal(read('conflict').meaning,'CONFLICT');
  assert.equal(read('wide').dictionary,'CHECK_FULL_DEFINITION');
});

test('unattended analysis can record gaps without advertising a question tool',()=>{
  assert.equal(clarificationOptions(false).ask,undefined);
  assert.equal(clarificationOptions(false).record.itemStatus,'BLOCKED');
  assert.equal(clarificationOptions(true).ask.tool,'question');
});
