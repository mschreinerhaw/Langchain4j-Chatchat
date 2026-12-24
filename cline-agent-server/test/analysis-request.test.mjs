import test from 'node:test';
import assert from 'node:assert/strict';
import {prepareRuntimeModelRequest} from '../src/runtime-model.mjs';

test('preserve native history, pairings, different observations, errors and mutations',()=>{
 const pair=(id,text,name='read')=>[{role:'assistant',reasoning_content:'trace',tool_calls:[{id,function:{name}}]},
   {role:'tool',tool_call_id:id,content:text}];
 const data='a'.repeat(600);
 const messages=[...pair('1',data),...pair('2',data),...pair('3',data+'b'),...pair('4',data,'write'),
   ...pair('5','error '+data),...pair('6','error '+data)];
 const before=structuredClone(messages);
 for(const effort of ['off','low']){
  for(const headers of [{},{'x-runtime-opencode-compaction':'1'}]){
   const body={messages};
   prepareRuntimeModelRequest(body,{requestedReasoningEffort:effort,reasoningEffort:effort==='off'?'none':'low',
     reasoningParameter:'qwen-thinking'},false,'OPENCODE',headers);
   assert.equal(body.messages,messages);
   assert.deepEqual(body.messages,before);
  }
 }
});
