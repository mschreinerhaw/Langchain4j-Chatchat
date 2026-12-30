import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {samples,tools,wire} from './fixtures.mjs';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {readEvents} from '../dist/protocol/sse.js';

export async function parse(bytes,protocol,unchanged=false) {
  let reasoning='', calls=[],rawCalls=[],done=false;
  for await(const event of readEvents(bytes)){
    if(event.data==='[DONE]'){done=true;break;}
    const frame=JSON.parse(event.data);
    const out=protocol ? protocol.normalize(structuredClone(frame),true) : frame;
    if(unchanged) assert.deepEqual(out,frame);
    for(const {delta,finish_reason} of out.choices){
      reasoning+=delta.reasoning_content??'';
      if(delta.tool_calls && !unchanged){
        assert.equal(finish_reason,'tool_calls');
        for(const call of delta.tool_calls){
          assert.equal(call.index,calls.length);
          assert.ok(call.id);
          rawCalls.push(call);
          calls.push([call.function.name,JSON.parse(call.function.arguments)]);
        }
      }
    }
  }
  assert.ok(done);
  protocol?.assertFinished();
  return {calls,reasoning,rawCalls};
}

async function* split(text,n){
  const bytes=Buffer.from(text);
  for(let i=0;i<bytes.length;i+=n) yield bytes.subarray(i,i+n);
}

async function check(){
  const [head,...sse]=readFileSync('replay/real-qwen.txt','utf8').split('\n');
  const {request,status}=JSON.parse(head);
  assert.equal(status,200);
  await parse(split(sse.join('\n'),3),new ResponseProtocol({tools:'qwen'},request),true);
  const real=sse.filter(line=>line.startsWith('data: {')).flatMap(line=>JSON.parse(line.slice(6)).choices.flatMap(c=>c.delta.tool_calls??[]));
  assert.equal(real[0].function.name,'lookup');
  assert.deepEqual(JSON.parse(real.map(c=>c.function.arguments).join('')),{city:'Shanghai'});
  const first=samples[0].raw;
  const convert=content=>new ResponseProtocol({tools:'qwen'},{tools}).normalize({
    choices:[{index:0,message:{content},finish_reason:'stop'}]},false).choices[0].message;
  for (const invalid of [first.replace('</function>',''),first.replace('</parameter>','</parameter><parameter=city>x</parameter>'),
    first.replace('city','other'),first.replace('lookup','unknown'),first+'<tool_call>']) assert.throws(()=>convert(invalid));
  assert.deepEqual(convert('<think>'+first+'</think>ok'),{content:'ok',reasoning_content:first});
  let passed=0, rejected=0;
  for(const sample of samples){
    const {format,raw,expected}=sample;
    for(let seed=0;seed<=100;seed++){
      const actual=await parse(split(wire(sample,seed),1+seed%71),new ResponseProtocol({tools:format},{tools}));
      assert.deepEqual(actual.calls,expected);
      assert.equal(actual.reasoning,sample.reasoning??'');
      passed++;
    }
    const run=(content,finish_reason='stop',options={})=>{
      const response=new ResponseProtocol({tools:format},{tools,...options});
      return response.normalize({choices:[{index:0,message:{content},finish_reason}]},false).choices[0];
    };
    assert.deepEqual(run(raw).message.tool_calls.map(c=>[c.function.name,JSON.parse(c.function.arguments)]),expected);
    for(const reject of [()=>run(raw,'length'),()=>run(raw,'content_filter'),()=>run(raw,'stop',{tool_choice:'none'}),
      ()=>run(raw,'stop',{tools:[]}),()=>run(raw+raw),()=>run('Example: '+raw),()=>run(raw,'stop',{tool_choice:{type:'function',function:{name:'unknown'}}})]){
      assert.throws(reject);rejected++;
    }
    for(let i=1;i<raw.length;i++){
      const prefix=raw.slice(0,i);
      try {
        const result=run(prefix,'length');
        assert.equal(result.message.tool_calls,undefined);
      }catch(e){if(e.code==='ERR_ASSERTION')throw e;}
      rejected++;
    }
    const p=new ResponseProtocol({tools:format},{tools});
    const delta={content:raw};
    p.normalize({choices:[{index:0,delta}]},true);
    assert.equal(delta.tool_calls,undefined);
    assert.throws(()=>p.assertFinished());
  }
  console.log(JSON.stringify({syntheticSSE:passed,nonstream:samples.length,blocked:rejected,realStandard:1}));
}
if(import.meta.main)await check();
