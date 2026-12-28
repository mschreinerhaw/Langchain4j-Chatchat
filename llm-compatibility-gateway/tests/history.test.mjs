import assert from 'node:assert/strict';
import {test} from 'node:test';
import {randomUUID,randomBytes} from 'node:crypto';
import Fastify from 'fastify';
import {History} from '../dist/server/history.js';
import {HistoryCapture} from '../dist/server/history-capture.js';
import {pack,unpack} from '../dist/server/replay-zip.js';
import {replayPackage} from '../dist/server/replay-package.js';
import {samples,tools,chunks} from '../replay/fixtures.mjs';
const key=randomBytes(32);
const base='/admin/request-capture/history';
const event=(content,end=null)=>({choices:[{index:0,delta:{content},finish_reason:end}]});
function capture(client='one',session='sensitive-session',issue=''){
  const body={stream:true,tools,messages:[{role:'user',content:'secret-question'}]};
  const capture=new HistoryCapture(key,client,body,client==='one'?'a'.repeat(32):'b'.repeat(32));
  capture.start(body,{tools:'openai'});
  if(issue==='http')capture.event('error','{"apiKey":"do-not-store"}');
  else{
    for(const part of chunks(samples[0].raw,3)){
      capture.raw(event(part),true);
      capture.output(event(part),true);
    }
    capture.raw(event('','stop'),true);
    capture.output(event('','stop'),true);
    if(!issue)capture.event('done');
  }
  return capture.finish(randomUUID(),'internal-alias',session,'secret-id',{revision:1,status:issue?502:200,
    error:issue==='http'?'upstream_http_error':issue?'upstream_protocol_error':undefined});
}
function container(records){
  return pack(Buffer.from(JSON.stringify({format:'gateway-replay-v2',scope:'selection',records})));
}
test('archive checks both headers, checksum, duplicate records and unknown fields',()=>{
  const row=capture();
  const zip=container([row]);
  assert.doesNotMatch(zip.toString(),/secret-|sensitive-|internal-alias|lookup|city|上海/);
  for(const offset of [0,8,30,47,zip.length-30,zip.length-1]){
    const copy=Buffer.from(zip);copy[offset]^=1;
    assert.throws(()=>unpack(copy));
  }
  assert.throws(()=>unpack(Buffer.concat([zip,zip])));
  assert.throws(()=>replayPackage(container([row,row])));
  assert.throws(()=>replayPackage(container([{...row,commands:[]}])));
  const [valid]=replayPackage(zip);
  assert.equal(valid.results[0].suggested.tools,'qwen');
  assert.equal(replayPackage(zip,'openai')[0].results[0].tested,'text');
});
test('HTTP failures and missing DONE remain exportable and never recommended',()=>{
  const file=container([capture('one','s','http'),capture('one','s','cut')]);
  assert.doesNotMatch(file.toString(),/apiKey|do-not-store/);
  const [http,cut]=replayPackage(file);
  assert.equal(http.issue,'http');
  assert.equal(cut.sse,'missing-done');
  assert.equal(cut.results[0].suggested,undefined);
});
test('fragmented standard names, Unicode keys and JSON escapes survive masking',()=>{
  const req={stream:true,tools,messages:[]};
  const recording=new HistoryCapture(key,'client',req);
  recording.start(req,{tools:'openai'});
  const chunks=[{name:'loo',arguments:'{"ci'},{name:'kup',arguments:'ty":"sensitive\\'},{arguments:'nprivate"}'}];
  for(const [i,fn] of chunks.entries()){
    const delta={tool_calls:[{index:0,...(i===0?{id:'sensitive-id',type:'function'}:{}),function:fn}]};
    const frame={choices:[{index:0,delta,finish_reason:i===2?'tool_calls':null}]};
    recording.raw(frame,true);recording.output(frame,true);
  }
  recording.event('done');
  const row=recording.finish(randomUUID(),'internal',undefined,undefined,{status:200,revision:1});
  const zip=container([row]);
  assert.doesNotMatch(zip.toString(),/sensitive|private|lookup|city/);
  const choice=replayPackage(zip)[0].results[0];
  assert.equal(choice.matches,true);
  assert.equal(choice.tested,'calls/t1');
});
test('filters, anonymous links, session isolation, quota and time-based deletion',async()=>{
  process.env.CAPTURE_COUNT='3';
  const db=new History(':memory:',key);
  const app=Fastify();
  db.register(app,()=> 'admin-session');
  const call=(path,payload)=>app.inject({method:'POST',url:base+path,payload});
  const now=Date.now();
  const old=capture();old.time=now-8*86400000;
  db.save(old,'local');
  assert.equal((await call('',{})).json().rows.length,0);
  const rows=[capture(),capture(),capture('two'),capture('one','sensitive-session','http')];
  for(const [i,row] of rows.entries()){row.time=now+i;db.save(row,'local');}
  assert.equal((await call('',{})).json().rows.length,3);
  const second=(await call('',{page:2,size:2})).json();
  assert.equal(second.total,3);
  assert.equal(second.page,2);
  assert.deepEqual(second.rows.map(row=>row.id),[rows[1].id]);
  assert.equal((await call('',{page:9,size:2,status:'error'})).json().page,1);
  assert.equal((await call('',{page:1,size:2})).json().rows.length,2);
  assert.equal((await call('',{status:'error',from:now+2,to:now+4,model:'local',session:'sensitive-session'})).json().rows.length,1);
  assert.equal((await call('',{request:rows[0].id})).json().rows.length,0);
  const file=await call('/export',{scope:'session',id:rows[1].id});
  assert.deepEqual(unpack(file.rawPayload).records.map(r=>r.id),[rows[1].id,rows[3].id]);
  assert.equal((await call('',{})).json().audit[0].count,2);
  await app.close();
});
