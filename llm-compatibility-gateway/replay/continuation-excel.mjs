// Archived OpenCode receipts only. The mixed content and SSE framing are synthetic.
import {continueTask} from './task-continuation.mjs';
import {createReadStream,readFileSync} from 'node:fs';
import {readEvents} from '../dist/protocol/sse.js';
import assert from 'node:assert/strict';
const dir=process.argv[2];
const request=i=>JSON.parse(readFileSync(dir+'/request-'+i+'.json','utf8'));
const {tools,messages:start}=request(1);
const steps=[];
for(let i=1;i<=9;i++){
  const prev=request(i),next=request(i+1);
  assert.deepEqual(next.tools,tools);
  const [assistant,...receipts]=next.messages.slice(prev.messages.length);
  assert.equal(assistant.role,'assistant');
  const calls=assistant.tool_calls;
  assert.equal(receipts.length,calls.length);
  const results=calls.map(c=>{
    const matches=receipts.filter(m=>m.role==='tool'&&m.tool_call_id===c.id);
    assert.equal(matches.length,1);
    return matches[0].content;
  });
  const expected=calls.map(c=>({name:c.function.name,arguments:JSON.parse(c.function.arguments)}));
  const text='I will process the workbook:\n'+expected.map(c=>'<tool_call>\n'+JSON.stringify(c)+'\n</tool_call>').join('\n');
  steps.push({text,expected,results});
}
let final='',done=false;
for await(const e of readEvents(createReadStream(dir+'/gateway-10'))){
  if(e.data==='[DONE]'){done=true;break;}
  final+=JSON.parse(e.data).choices[0]?.delta?.content??'';
}
assert.ok(final.trim()&&done);
assert.ok(JSON.stringify(steps.map(s=>s.results)).includes('19100'));
for(const mode of process.argv.includes('--qwen25') ? ['qwen25'] : ['field-auto','adaptive']){
  const result=await continueTask({tools:mode,allowToolText:true},tools,steps,0,{start,final});
  console.log(JSON.stringify({mode,...result,reportMatched:!result.error}));
  if(!process.argv.includes('--baseline'))assert.deepEqual(result,{requests:10,results:11});
}
