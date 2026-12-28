// Private, read-only validation. Publishes only metrics, hashes and tool names.
import {readFileSync, readdirSync, createReadStream} from 'node:fs';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {readEvents} from '../dist/protocol/sse.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
const dir=process.argv[2]??'excel-once';
const text=name=>readFileSync(dir+'/'+name,'utf8');
const events=text('events').trim().split('\n').map(x=>JSON.parse(x));
const runs=events.filter(e=>e.type==='tool_use').map(e=>e.part);
const ids=new Set();
const rounds=[];
async function* frames(file){
  for await(const event of readEvents(createReadStream(dir+'/'+file))){
    if(event.data==='[DONE]'){yield 'done';return;}
    if(event.data)yield JSON.parse(event.data);
  }
  throw Error('missing DONE');
}
const count=readdirSync(dir).filter(file=>/^wire-\d+$/.test(file)).length;
for(let i=1;i<=count;i++){
  const request=JSON.parse(text('request-'+i+'.json'));
  const protocol=new ResponseProtocol({tools:'qwen'},request);
  const recorded=frames('gateway-'+i);
  const calls=new Map();
  let chunks=0,usage,finish,tokenIds=false,content='';
  for await(const frame of frames('wire-'+i)){
    const actual=(await recorded.next()).value;
    if(frame==='done'){assert.equal(actual,'done');break;}
    chunks++;
    usage=frame.usage??usage;
    for(const choice of frame.choices){
      finish=choice.finish_reason??finish;
      const d=choice.delta;
      content+=d.content??'';
      tokenIds||=Boolean(choice.token_ids||d.token_ids||frame.token_ids);
      for(const c of d.tool_calls??[]){
        const prev=calls.get(c.index)??{name:'',args:'',id:''};
        prev.name+=c.function.name??'';
        prev.args+=c.function.arguments??'';
        prev.id+=c.id??'';
        calls.set(c.index,prev);
      }
    }
    const replay=protocol.normalize(frame,true);
    if(replay.model)replay.model='Qwen3.8-27B';
    assert.deepEqual(replay,actual);
  }
  protocol.assertFinished();
  for(const {id,name,args} of calls.values()){
    assert(!ids.has(id));ids.add(id);
    const matching=runs.filter(p=>p.id===id);
    assert.equal(matching.length,1);
    assert.equal(matching[0].tool,name);
    assert.deepEqual(matching[0].state.input,JSON.parse(args));
  }
  rounds.push({i,chunks,finish,tokenIds,nativeTag:content.includes('<tool_call>'),
    tools:[...calls.values()].map(c=>c.name),usage});
}
const sha=path=>createHash('sha256').update(readFileSync(path)).digest('hex');
console.log(JSON.stringify({source:'real-excel',rounds,uniqueCalls:ids.size,
  tools:runs.map(p=>({name:p.tool,status:p.state.status,exit:p.state.metadata?.metadata?.exit})),
  retries:events.filter(e=>e.type==='retry').length,errors:events.filter(e=>e.type==='error').length,
  finish:events.filter(e=>e.type==='step_finish').at(-1)?.part.reason,
  input:sha('input/orders.xlsx'),report:sha(dir+'/work/report.md')},null,2));
