// Run inside the disposable source instance with stand.mjs loaded.
import assert from 'node:assert/strict';
import {readEvents} from '../dist/protocol/sse.js';
assert.equal(process.env.FIELD_DEMO,'isolated');
const session='demo-session-private';
const tools=[{type:'function',function:{name:'gateway_echo',description:'forbidden-secret',
  parameters:{type:'object',required:['value'],properties:{value:{type:'string',description:'sensitive-business'}},additionalProperties:false}}}];
async function turn(id,messages){
  const response=await fetch('http://127.0.0.1:18080/v1/chat/completions',{
    method:'POST',headers:{authorization:'Bearer '+process.env.GATEWAY_API_KEY,'content-type':'application/json',
      'x-runtime-session-id':session,'x-runtime-task-id':'demo-task-private','x-runtime-attempt-id':'demo-attempt-private-'+id,'x-runtime-request-id':'seed-private-'+id},
    body:JSON.stringify({model:'demo-qwen',temperature:0.3,stream:true,messages,tools})});
  assert.equal(response.status,200);
  let call;
  for await(const event of readEvents(response.body)){
    if(event.data==='[DONE]')break;
    const delta=JSON.parse(event.data).choices[0].delta;
    if(delta.tool_calls)call=delta.tool_calls[0];
  }
  assert.equal(call.function.name,'gateway_echo');
  return {id:call.id,type:call.type,function:call.function};
}
const messages=[{role:'user',content:'private-question-601899'}];
const call=await turn(1,messages);
await turn(2,[...messages,{role:'assistant',content:null,tool_calls:[call]},
  {role:'tool',tool_call_id:call.id,content:'private-tool-result'}]);
console.log('Seeded two isolated turns, no tool execution');
