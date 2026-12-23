import test from 'node:test';
import assert from 'node:assert/strict';
import {compactAnalysisRequest} from '../src/analysis-request.mjs';

test('preserve native history, pairings, different observations, errors and mutations',()=>{
 const pair=(id,text,name='read')=>[{role:'assistant',reasoning_content:'trace',tool_calls:[{id,function:{name}}]},
   {role:'tool',tool_call_id:id,content:text}];
 const data='a'.repeat(600);
 const messages=[...pair('1',data),...pair('2',data),...pair('3',data+'b'),...pair('4',data,'write'),
   ...pair('5','error '+data),...pair('6','error '+data)];
 const before=structuredClone(messages);
 const body={messages,enable_thinking:false};
 compactAnalysisRequest(body,{requestedReasoningEffort:'off',reasoningParameter:'qwen-thinking'});
 assert.deepEqual(before,messages);
 assert.equal(body.messages[0].reasoning_content,undefined);
 assert.equal(JSON.parse(body.messages[3].content).identicalResultOf,'1');
 for(const i of [1,5,7,9,11])assert.deepEqual(body.messages[i],messages[i]);
 assert.deepEqual(body.messages.map(m=>m.tool_call_id),messages.map(m=>m.tool_call_id));
 const enabled={messages,enable_thinking:true};
 compactAnalysisRequest(enabled,{requestedReasoningEffort:'low',reasoningParameter:'qwen-thinking'});
 assert.equal(enabled.messages[0].reasoning_content,'trace');
});
