import {createServer} from 'node:http';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as delay} from 'node:timers/promises';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {samples,tools,wire} from './fixtures.mjs';
import {parse} from './check.mjs';
import {formats,render} from './business.mjs';
function fixture(seed){
  if(seed<4)return samples[seed];
  const format=formats[seed%formats.length];
  const expected=[['lookup',{city:'城市-'+seed}]];
  return {format,expected,raw:render(format,expected)};
}
let barrier=0,waiting=[],aborted=0;
const root=mkdtempSync(join(tmpdir(),'gateway-replay-'));
async function listen(server){
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  return 'http://127.0.0.1:'+server.address().port;
}
let count=0;
const upstream=createServer(async(req,res)=>{
  let text='';
  for await(const buf of req)text+=buf;
  const body=JSON.parse(text);
  assert.deepEqual(body.tools,tools);
  if(body.messages.length>1){
    const [,assistant,tool]=body.messages;
    assert.equal(tool.role,'tool');
    assert.equal(tool.tool_call_id,assistant.tool_calls[0].id);
    assert.equal(tool.content,'result-'+tool.tool_call_id);
  }
  count++;
  const seed=Number(body.messages[0].content);
  if(seed<0){
    res.on('close',()=>aborted++);
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.write('data: {"choices":[{"index":0,"delta":{"content":"<tool_call>"}}]}\n\n');
    return;
  }
  if(barrier){
    await new Promise(resolve=>{
      waiting.push(resolve);
      if(waiting.length===barrier) for(const release of waiting.splice(0))release();
    });
  }
  const sample=fixture(seed);
  const data=Buffer.from(wire(sample,seed));
  res.writeHead(200,{'content-type':'text/event-stream'});
  for(let i=0;i<data.length;i+=47)res.write(data.subarray(i,i+47));
  res.end();
});
const origin=await listen(upstream);
const a=createServer(),b=createServer();
const api=await listen(a),admin=await listen(b);
a.close();b.close();
const child=spawn(process.execPath,['dist/server/main.js'],{env:{PATH:process.env.PATH,
  GATEWAY_MAX_CONCURRENCY:'96', DATA_DIR:root,GATEWAY_HTTP_ONLY:'true',UPSTREAM_ALLOWED_ORIGINS:origin,HTTP_TEST_PORT:api.split(':')[2],
  ADMIN_PORT:admin.split(':')[2],ADMIN_PASSWORD:'test-only-password',CONFIG_ENCRYPTION_KEY:'a'.repeat(64),
  GATEWAY_API_KEY:'local-replay-only-key'},stdio:['ignore','pipe','inherit']});
const exit=once(child,'exit');
let log='';
child.stdout.on('data',b=>log+=b);
const headers={'content-type':'application/json'};
async function configure(path,body,method='POST'){
  const res=await fetch(admin+'/admin/'+path,{method,headers,body:JSON.stringify(body)});
  const json=await res.json();
  assert.equal(res.status,200,JSON.stringify(json));
  if(path==='login')headers.cookie=res.headers.get('set-cookie').split(';')[0];
  return json;
}
async function request(seed,history=[],signal) {
  const sample=fixture(seed<0?0:seed);
  const response=await fetch(api+'/v1/chat/completions',{method:'POST',signal:signal??AbortSignal.timeout(20000),
    headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
    body:JSON.stringify({stream:true,model:sample.format,messages:[{role:'user',content:String(seed)},...history],tools})});
  assert.equal(response.status,200);
  return parse(response.body);
}
try{
  for(let i=0;i<200&&!log.includes('ready');i++)await delay(35);
  assert.match(log,/ready/);
  await configure('login',{password:'test-only-password'});
  const config={services:[{id:'mock',name:'mock',origin,concurrency:96}],
    models:[...formats,'glm'].map(alias=>({alias,service:'mock',upstream:'fixture',protocol:{tools:alias}}))};
  await configure('config',{version:1,config},'PUT');
  const results=[];
  let seed=4;
  for(const concurrency of [16,32,80]){
    barrier=concurrency;
    const begin=performance.now();
    await Promise.all(Array.from({length:concurrency},async()=>{
      const n=seed++;
      const actual=await request(n);
      assert.deepEqual(actual.calls,fixture(n).expected);
    }));
    barrier=0;
    results.push({concurrency,ms:performance.now()-begin});
  }
  const first=await request(0);
  const call=first.rawCalls[0];
  const history=[{role:'assistant',content:null,tool_calls:[{id:call.id,type:call.type,function:call.function}]},
    {role:'tool',tool_call_id:call.id,content:'result-'+call.id}];
  const second=await request(0,history);
  assert.notEqual(call.id,second.rawCalls[0].id);
  assert.deepEqual(second.calls,first.calls);
  for(const timeout of [false,true]){
    const controller=new AbortController();
    const signal=timeout?AbortSignal.timeout(500):controller.signal;
    const pending=request(-1,[],signal);
    if(!timeout){await delay(200);controller.abort();}
    await assert.rejects(pending);
  }
  for(let i=0;i<50&&aborted<2;i++)await delay(20);
  assert.equal(aborted,2);
  const start=performance.now();
  for(let round=0;round<8;round++)await Promise.all(Array.from({length:16},async(_,i)=>{
    const seed=round*16+i;
    const {calls,reasoning}=await request(seed);
    const sample=fixture(seed);
    assert.deepEqual(calls,sample.expected);
    assert.equal(reasoning,sample.reasoning??'');
  }));
  const ms=performance.now()-start;
  config.models.find(m=>m.alias==='qwen').protocol.tools='openai';
  await configure('config',{version:2,config},'PUT');
  assert.deepEqual((await request(0)).calls,[]);
  await configure('rollback',{version:3,target:2});
  assert.deepEqual((await request(0)).calls,samples[0].expected);
  assert.equal(count,262);
  console.log(JSON.stringify({barrier:results,steady:{concurrency:16,passed:128,ms},aborted,multiTurn:true,upstreamRequests:count,rollback:true}));
}finally{
  if(child.exitCode===null)child.kill();
  await exit;
  upstream.close();
  rmSync(root,{recursive:true,force:true});
}
