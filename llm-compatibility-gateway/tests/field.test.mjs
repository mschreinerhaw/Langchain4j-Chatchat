import {spawnSync} from 'node:child_process';
import {mkdtempSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {FieldCapture,replayField} from '../dist/server/field-replay.js';
import {RequestCapture} from '../dist/server/request-capture.js';
import {compileTool,validateTool} from '../dist/protocol/legacy-tools.js';
import {Observation,protocolSummary,identify} from '../dist/server/protocol-observation.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {samples,tools,chunks} from '../replay/fixtures.mjs';
import {formats,render} from '../replay/business.mjs';
const event=(content,finish_reason=null)=>({choices:[{index:0,delta:{content},finish_reason}]});
test('capture ownership, limits, expiry by clear and split identifiers',()=>{
  const capture=new RequestCapture();
  assert.ok(capture.arm('owner','a'));
  const request=capture.claim('a','client',{}, {tools},[]);
  request.forwarded({tools},'alias','private','path',{tools:'qwen'});
  for(const part of chunks(samples[0].raw,7))request.frame(event(part),true);
  request.frame(event('','stop'),true);
  request.finished({status:200});
  assert.equal(capture.export('other'),undefined);
  const fixture=capture.export('owner');
  assert.doesNotMatch(JSON.stringify(fixture),/private|lookup|city|上海|client/);
  assert.equal(fixture.expected,'calls/t1');
  assert.equal(replayField(fixture.data),fixture.expected);
  const dir=mkdtempSync(join(tmpdir(),'masked-'));
  try{
    const path=join(dir,'fixture.json');
    const check=()=>spawnSync(process.execPath,['replay/field.mjs',path]).status;
    writeFileSync(path,JSON.stringify(fixture));
    assert.equal(check(),0);
    writeFileSync(path,JSON.stringify({...fixture,expected:'text'}));
    assert.equal(check(),1);
  }finally{rmSync(dir,{recursive:true,force:true});}
  capture.clear('owner');
  assert.equal(capture.export('owner'),undefined);
  for(const bad of [event('a'.repeat(512001)),{choices:[{index:1,delta:{}}]}]){
    const buf=new FieldCapture({tools},{});
    buf.add(bad,true);assert.equal(buf.finish(true),undefined);
  }
  assert.throws(()=>replayField({...fixture.data,tools}));
});
test('preview list is bounded, expires per record and is isolated by owner',t=>{
  t.mock.timers.enable({apis:['Date'],now:10000});
  const c=new RequestCapture();
  function take(id){
    assert.ok(c.arm('owner','a'));
    const r=c.claim('a','client',{gatewayRequestId:id},{tools},[]);
    r.forwarded({tools},'alias','private','path',{tools:'openai'});
    r.frame(event('masked','stop'),true);
    r.finished({status:200});
  }
  take('first');
  t.mock.timers.tick(30000);
  take('second');
  assert.equal(c.status('owner','first').evidence.gatewayRequestId,'first');
  assert.ok(c.export('owner','first'));
  assert.equal(c.export('other','first'),undefined);
  assert.equal(c.status('other','first').rows,undefined);
  t.mock.timers.tick(270001);
  assert.equal(c.export('owner','first'),undefined);
  assert.equal(c.status('owner').rows.length,1);
  for(let i=0;i<50;i++)take('next'+i);
  assert.equal(c.status('owner').rows.length,50);
  assert.equal(c.export('owner','second'),undefined);
  c.clear('owner');
  assert.equal(c.status('owner').state,'idle');
});
test('JSON and SSE projection, missing end and invalid schema',()=>{
  const buf=new FieldCapture({tools},{tools:'openai'});
  buf.add({choices:[{index:0,message:{reasoning_content:'sensitive',tool_calls:[
    {id:'original',function:{name:'lookup',arguments:'{"city":"private"}'}}]},finish_reason:'tool_calls'}]},false);
  const data=buf.finish(true);
  assert.doesNotMatch(JSON.stringify(data),/sensitive|original|lookup|private|city/);
  assert.equal(replayField(data),'calls/t1/reasoning');
  assert.equal(replayField({...data,complete:false}),'incomplete');
  for(const sample of samples){
    const buffer=new FieldCapture({tools},{tools:sample.format});
    for(const s of chunks(sample.raw,42))buffer.add(event(s),true);
    buffer.add(event('','stop'),true);
    assert.match(replayField(buffer.finish(true)),/^calls\//,sample.format);
  }
});
test('validator generations reuse exact schemas and isolate constraints',()=>{
  const entry={parameters:{type:'object',required:['a'],properties:{a:{const:1}}}};
  const first=compileTool(entry);
  assert.equal(compileTool(structuredClone(entry)),first);
  for(let i=2;i<=70;i++){
    entry.parameters.properties.a.const=i;
    const next=compileTool(entry);
    assert.throws(()=>validateTool(next,'{"a":1}'));
    validateTool(next,JSON.stringify({a:i}));
  }
  validateTool(first,'{"a":1}');
  entry.parameters.properties.a.const=1;
  assert.notEqual(compileTool(entry),first);
  entry.parameters.properties.a.const=Infinity;
  assert.throws(()=>compileTool(entry));
});
test('marker families and separate failure counters',()=>{
  for(const format of formats)assert.equal(identify(render(format,[['lookup',{city:'x'}]])),format==='qwen25'?'qwen-json':format);
  function observe(text,finish,parser='qwen'){
    const observation=new Observation(parser);
    const response=new ResponseProtocol({tools:parser},{tools});
    try{
      for(const f of [...chunks(text,9).map(s=>event(s)),event('',finish)])
        observation.normalize(f,true,()=>response.normalize(f,true));
      response.assertFinished();
      return observation.summary(true);
    }catch{return observation.summary(false);}
  }
  const raw=samples[0].raw;
  assert.equal(observe(raw.slice(0,-4),'stop').truncated,true);
  const stats=[observe(raw,'stop'),observe(raw,'length'),observe(raw.replace('city','missing'),'stop'),
    observe('<tool_call_new>','stop','openai'),observe(raw,'stop','openai')];
  const [group]=protocolSummary(stats.map(protocolStats=>({model:'m',protocolStats})));
  assert.equal(group.attempts,3);
  assert.equal(group.rate,33.33);
  assert.equal(group.calls,1);
  assert.equal(group.invalid,1);
  assert.equal(group.truncated,1);
  assert.equal(group.unknown,1);
  assert.equal(group.leaked,2);
  assert.ok(group.p95>=0);
});
