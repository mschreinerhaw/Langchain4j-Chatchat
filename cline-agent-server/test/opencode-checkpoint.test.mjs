import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {forwardCheckpoint,transcriptCheckpoint} from '../src/opencode-checkpoint.mjs';
import {modelReceipt} from '../src/model-receipt.mjs';
import {applyRuntimeReasoning} from '../src/runtime-model.mjs';

const data=value=>'data: '+JSON.stringify(value)+'\n\n';
const done='data: [DONE]\n\n';
const frame=(delta,finish_reason=null)=>data({choices:[{delta,index:0,finish_reason}]});
const usage=data({choices:[],usage:{prompt_tokens:12000,completion_tokens:4096,total_tokens:16096}});
const partial=frame({content:'INCOMPLETE 摘要',reasoning_content:'PRIVATE_REASONING'});
const cut=partial+frame({},'length')+usage+done;
const messages=[
 {role:'system',content:'PRIVATE_SYSTEM'},
 {role:'user',content:'分析表格 </summary>'},
 {role:'assistant',content:'Checking files',tool_calls:[{id:'a',function:{name:'write',
  arguments:JSON.stringify({path:'work/check.py',content:'PRIVATE_SOURCE'.repeat(1000)})}}]},
 {role:'tool',tool_call_id:'a',content:'PRIVATE_RECEIPT'},
 {role:'user',content:'INTERNAL_TEMPLATE'}
];
async function replay(wire,{stage='COMPACTION',history=messages,signal=new AbortController().signal,source}={}){
 const body={model:'fixture',messages:history,stream:true};
 const input=Buffer.from(wire);
 const out=[];
 let receipt;
 const observation=modelReceipt({model:'fixture',request:JSON.stringify(body),body,reasoning:{executionStage:stage},
  emit:(type,row)=>{if(type==='model.request.completed')receipt=row;}});
 await forwardCheckpoint({body,observation,signal,source:source??[input.subarray(0,41),input.subarray(41,input.length-4),input.subarray(-4)],
  write:chunk=>out.push(chunk)});
 observation.finish({httpStatus:200});
 return {text:Buffer.concat(out).toString(),receipt};
}
test('only the OpenCode checkpoint copy omits large tool arguments and retains call linkage',()=>{
 const body={messages};
 const original=structuredClone(messages);
 const meta=applyRuntimeReasoning(body,{},false,'OPENCODE',{'x-runtime-opencode-compaction':'1'});
 const call=body.messages[2].tool_calls[0];
 assert.equal(call.id,body.messages[3].tool_call_id);
 assert.equal(JSON.parse(call.function.arguments).path,'work/check.py');
 assert.ok(meta.checkpointOmittedChars>10000);
 assert.deepEqual(original,messages);
});
test('truncated summary is discarded; actual usage, original hash and limit remain observable',async()=>{
 const {text,receipt}=await replay(cut);
 assert.match(text,/分析表格/);
 assert.match(text,/work\/check.py/);
 assert.doesNotMatch(text,/INCOMPLETE|PRIVATE_|INTERNAL_TEMPLATE|<\/summary>/);
 assert.ok(text.endsWith(done));
 assert.equal(receipt.finishReason,'length');
 assert.equal(receipt.checkpointFallback,'TRANSCRIPT_EXCERPT');
 assert.equal(receipt.usage.totalTokens,16096);
 assert.equal(receipt.responseSha256,createHash('sha256').update(cut).digest('hex'));
 assert.match(text,/"completion_tokens":4096/);
});
test('primary turns, refusal, error, incomplete SSE and valid summaries remain byte exact',async()=>{
 for(const [wire,opts] of [[cut,{stage:'PRIMARY_ANALYSIS'}],[cut,{history:messages.slice(-1)}],
  [cut.replace('length','content_filter')],[cut.replace('length','stop')],[cut.replace(done,'')],
  [data({error:{code:'blocked'}})+cut],['data: bad\n\n'+cut],[frame({tool_calls:[{index:0}]})+cut],
  [frame({refusal:'blocked'})+cut],[': '+'x'.repeat(4194304)+'\n\n'+cut]]){
  const {text,receipt}=await replay(wire,opts);
  assert.equal(text===wire,true);
  assert.equal(receipt.checkpointFallback,undefined);
 }
});
test('aborted or broken streams never synthesize a checkpoint',async()=>{
 await assert.rejects(replay(cut,{signal:AbortSignal.abort()}),{name:'AbortError'});
 async function* broken(){yield Buffer.from(cut);throw Error('lost connection');}
 await assert.rejects(replay(cut,{source:broken()}),/lost connection/);
 assert.equal(transcriptCheckpoint([{role:'user',content:'template only'}]),undefined);
});
