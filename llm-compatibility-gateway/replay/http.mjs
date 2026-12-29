import {createServer} from 'node:http';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as delay} from 'node:timers/promises';
import {mkdtempSync,rmSync,readFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import {samples,tools,wire} from './fixtures.mjs';
import {replayField} from '../dist/server/field-replay.js';
import {parse} from './check.mjs';
import {formats,render,declarations} from './business.mjs';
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
const fieldCalls=['5/data-supply-manifest.json','1/source-1.jsonl','2/source-1-context.json'].map(s=>['read',{path:'input/data/'+s}]);
const fieldTools=declarations(fieldCalls);
let fieldRequests=0;
let count=0, probes=0, responseMode='native';
const upstream=createServer(async(req,res)=>{
  let text='';
  for await(const buf of req)text+=buf;
  const body=JSON.parse(text);
  if(body.tools?.[0]?.function?.name==='gateway_echo'){
    probes++;
    res.writeHead(200,{'content-type':'text/event-stream'});
    const raw=render('qwen',[['gateway_echo',{value:'OK'}]]);
    if(responseMode==='native')return res.end(wire({raw},31));
    const call={index:0,id:'call_echo',type:'function',function:{name:'gateway_echo',arguments:'{"value":"OK"}'}};
    const delta=responseMode==='cut'?{content:raw.slice(0,-1)}:
      {tool_calls:[call],reasoning_content:'internal',content:responseMode==='mixed'?raw:''};
    const choice={index:0,delta,finish_reason:responseMode==='cut'?'length':'tool_calls'};
    return res.end('data: '+JSON.stringify({choices:[choice]})+'\n\ndata: [DONE]\n\n');
  }
  if(body.model==='field-flash'){
    fieldRequests++;
    assert.deepEqual(body.tools,fieldTools);
    const mode=body.messages[0].content;
    const attack=mode.startsWith('reject-');
    const dialect=attack?mode.slice(7).split(':')[0]:mode==='no-done'?'qwen-json':mode;
    const block=render(dialect,fieldCalls);
    let raw="I'll read the files.\n"+block;
    if(mode.endsWith(':duplicate'))raw="Checking inputs.\n"+render(dialect,[...fieldCalls,fieldCalls[0]]);
    if(mode.endsWith(':truncated'))raw=raw.slice(0,-3);
    if(mode.endsWith(':negative'))raw='Do not execute the following call.\n'+block;
    if(mode.endsWith(':negative-zh'))raw='请勿执行以下工具。\n'+block;
    if(body.messages[0].content==='no-done'){
      res.writeHead(200,{'content-type':'text/event-stream'});
      return res.end(wire({raw},31).split('data: [DONE]')[0]);
    }
    if(body.stream){
      res.writeHead(200,{'content-type':'text/event-stream'});
      return res.end(wire({raw},31));
    }
    res.writeHead(200,{'content-type':'application/json'});
    return res.end(JSON.stringify({model:body.model,choices:[{index:0,message:{role:'assistant',content:raw},finish_reason:'stop'}]}));
  }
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
  const adaptive=process.argv.includes('--adaptive');
  config.models.push({alias:'field-auto',service:'mock',upstream:'field-flash',processingMode:'CUSTOM',protocol:{tools:'field-auto',allowToolText:true}});
  if(adaptive){
    config.models.at(-1).protocol.tools='adaptive';
    config.models.push({alias:'shadow',service:'mock',upstream:'field-flash',processingMode:'CUSTOM',shadowAdaptive:true,protocol:{tools:'openai'}});
  }
  await configure('config',{version:1,config},'PUT');
  const probe=await configure('protocol-probe',{alias:'qwen',version:2});
  assert.equal(probes,1);
  assert.equal(probe.detected,'qwen');
  assert.equal(probe.current,true,JSON.stringify(probe));
  assert.equal(probe.suggested.tools,'qwen');
  await configure('request-capture',{alias:'qwen'});
  await request(1);
  const fixtureFile=await configure('request-capture/export',undefined,'GET');
  assert.doesNotMatch(JSON.stringify(fixtureFile),/lookup|python|print|中文|北京|分析|city|code|options|fixture/);
  assert.equal(replayField(fixtureFile.data),'calls/t2,t1/reasoning',JSON.stringify(fixtureFile));
  assert.equal(fixtureFile.expected,replayField(fixtureFile.data));
  assert.equal(count,1);
  const overview=await configure('overview',undefined,'GET');
  assert.equal(overview.protocol[0].calls,2);
  assert.equal(overview.protocol[0].rate,100);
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
  const soakSeconds=Number(process.env.REPLAY_SECONDS??0);
  const memory=[];
  let repeated=0;
  if(soakSeconds>0){
    assert.ok(global.gc);
    const started=performance.now();
    let next=0;
    do{
      await Promise.all(Array.from({length:8},async(_,i)=>{
        const n=i%4;
        assert.deepEqual((await request(n)).calls,fixture(n).expected);
        repeated++;
      }));
      await delay(Number(process.env.REPLAY_PAUSE_MS??200));
      if(performance.now()-started>=next){
        global.gc();
        const {rss,heapUsed}=process.memoryUsage();
        const gateway=readFileSync('/proc/'+child.pid+'/status','utf8');
        memory.push({seconds:Math.round((performance.now()-started)/1000),driverRss:rss,driverHeap:heapUsed,
          gatewayRssKiB:Number(gateway.match(/VmRSS:\s+(\d+)/)[1])});
        next+=10000;
      }
    }while(performance.now()-started<soakSeconds*1000);
  }
  config.models.find(m=>m.alias==='qwen').protocol.tools='openai';
  await configure('config',{version:2,config},'PUT');
  const recommendation=await configure('protocol-probe',{alias:'qwen',version:3});
  assert.equal(recommendation.current,false);
  assert.equal(recommendation.suggested.tools,'qwen');
  const stale=await fetch(admin+'/admin/protocol-probe',{method:'POST',headers,
    body:JSON.stringify({alias:'qwen',version:2})});
  assert.equal(stale.status,409);
  assert.equal(probes,2);
  for(responseMode of ['standard','mixed','cut']){
    const result=await configure('protocol-probe',{alias:'qwen',version:3});
    assert.equal(result.current,responseMode==='standard');
    if(responseMode==='standard'){
      assert.equal(result.detected,'openai');
      assert.equal(result.reasoning,'separated');
    }else assert.equal(result.suggested,undefined);
  }
  responseMode='native';
  assert.deepEqual((await request(0)).calls,[]);
  await configure('rollback',{version:3,target:2});
  assert.deepEqual((await request(0)).calls,samples[0].expected);
  assert.equal(count,263+repeated);
  const wrong=await configure('protocol-probe',{alias:'glm',version:4});
  assert.equal(wrong.current,false);
  assert.equal(probes,6);
  for(const format of ['qwen','qwen-json','deepseek-v4'])for(const stream of [false,true]){
    const res=await fetch(api+'/v1/chat/completions',{method:'POST',signal:AbortSignal.timeout(5000),
      headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
      body:JSON.stringify({stream,model:'field-auto',messages:[{role:'user',content:format}],tools:fieldTools})});
    assert.equal(res.status,200);
    if(stream)assert.deepEqual((await parse(res.body)).calls,fieldCalls);
    else{
      const choice=(await res.json()).choices[0];
      assert.equal(choice.finish_reason,'tool_calls');
      assert.equal(choice.message.content.trim(),"I'll read the files.");
      assert.deepEqual(choice.message.tool_calls.map(c=>[c.function.name,JSON.parse(c.function.arguments)]),fieldCalls);
    }
  }
  assert.equal(fieldRequests,6);
  const partial=await fetch(api+'/v1/chat/completions',{method:'POST',signal:AbortSignal.timeout(5000),
    headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
    body:JSON.stringify({stream:true,model:'field-auto',messages:[{role:'user',content:'no-done'}],tools:fieldTools})});
  let captured='';
  try{for await(const bytes of partial.body)captured+=Buffer.from(bytes).toString();}catch{ /* stream aborted */ }
  const prose=captured.split('\n').filter(s=>s.startsWith('data: {')).map(s=>JSON.parse(s.slice(6)).choices?.[0]?.delta?.content??'').join('');
  assert.ok(prose.includes('read the files')||partial.status===502);
  assert.doesNotMatch(captured,/"tool_calls"|<tool_call>|\[DONE\]/);
  for(const dialect of ['qwen','qwen-json','deepseek-v4'])for(const label of ['duplicate','truncated','negative','negative-zh']){
    const response=await fetch(api+'/v1/chat/completions',{method:'POST',signal:AbortSignal.timeout(5000),
      headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
      body:JSON.stringify({stream:true,model:'field-auto',messages:[{role:'user',content:'reject-'+dialect+':'+label}],tools:fieldTools})});
    let result='';
    try{for await(const bytes of response.body)result+=Buffer.from(bytes).toString();}catch{/* aborted SSE */}
    assert.doesNotMatch(result,/"tool_calls"|<tool_call>|<｜DSML｜|\[DONE\]/);
    assert.ok(response.status===502||result.includes('upstream_protocol_error')||result.includes('data: '));
  }
  assert.equal(fieldRequests,19);
  if(adaptive){
    async function shadow(){
      const res=await fetch(api+'/v1/chat/completions',{method:'POST',
        headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
        body:JSON.stringify({model:'shadow',stream:false,messages:[{role:'user',content:'qwen-json'}],tools:fieldTools})});
      assert.equal(res.status,200);
      return (await res.json()).choices[0].message;
    }
    const original=await shadow();
    assert.equal(original.tool_calls,undefined);
    assert.equal(original.content,"I'll read the files.\n"+render('qwen-json',fieldCalls));
    let stats;
    for(let i=0;i<20&&!stats;i++){
      await delay(80);
      stats=(await configure('overview',undefined,'GET')).protocol.find(p=>p.model==='shadow');
    }
    assert.equal(stats?.different,1);
    Object.assign(config.models.at(-1),{shadowAdaptive:false,protocol:{tools:'adaptive',allowToolText:true}});
    await configure('config',{version:4,config},'PUT');
    assert.equal((await shadow()).tool_calls.length,3);
    await configure('rollback',{version:5,target:4});
    assert.deepEqual(await shadow(),original);
    assert.equal(fieldRequests,22);
    for(const concurrency of [16,32,80]){
      const before=fieldRequests;
      const start=performance.now();
      await Promise.all(Array.from({length:concurrency},async(_,i)=>{
        const format=['qwen-json','qwen','deepseek-v4'][i%3];
        const res=await fetch(api+'/v1/chat/completions',{method:'POST',signal:AbortSignal.timeout(20000),
          headers:{'content-type':'application/json',authorization:'Bearer local-replay-only-key'},
          body:JSON.stringify({stream:true,model:'field-auto',messages:[{role:'user',content:format}],tools:fieldTools})});
        assert.equal(res.status,200);
        assert.deepEqual((await parse(res.body)).calls,fieldCalls);
      }));
      assert.equal(fieldRequests-before,concurrency);
      console.log(JSON.stringify({adaptive:concurrency,ms:performance.now()-start,upstream:fieldRequests-before}));
    }
    console.log('Shadow -> publish -> rollback: exactly three upstream requests');
  }
  console.log('12 rejected streams, zero tool deltas, zero retries');
  console.log('Missing DONE: zero native calls forwarded');
  console.log('Field XML/JSON/DSML with lead-in via HTTP: 6/6, no retries');
  console.log(JSON.stringify({probes,repeated,memory,field:fixtureFile.expected,barrier:results,steady:{concurrency:16,passed:128,ms},aborted,multiTurn:true,upstreamRequests:count,rollback:true}));
}finally{
  if(child.exitCode===null)child.kill();
  await exit;
  upstream.close();
  rmSync(root,{recursive:true,force:true});
}
