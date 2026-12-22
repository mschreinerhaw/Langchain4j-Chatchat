import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {exchangeMcp,selectCatalog,studioQueue} from '../src/runtime-mcp.mjs';

const rpc={jsonrpc:'2.0',id:7,method:'tools/call',params:{name:'execute_template'}};
const good={jsonrpc:'2.0',id:7,result:{content:[]}};
const live=()=>true;
const signal=new AbortController().signal;

test('socket loss renews discovery once but never dispatches a tool twice',async t=>{
  const signal=AbortSignal.timeout(15000);
  const attempts=[];
  const server=createServer(async(req,res)=>{
    let body='';
    for await (const part of req) body+=part;
    const {method}=JSON.parse(body);
    attempts.push(method);
    if(method==='tools/call'){
      // The authority received the entire invocation, but the receipt breaks mid-body.
      res.writeHead(200,{'Content-Length':'200'});
      res.write('{"jsonrpc":"2.0",',()=>req.socket.destroy());
      return;
    }
    if(attempts.length!==2) return req.socket.destroy();
    res.end(JSON.stringify({...good,result:{tools:[]}}));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>{server.closeAllConnections();server.close();});
  const reconnect=[];
  function call(method){
    const request={...rpc,method};
    return exchangeMcp(request,()=>fetch('http://127.0.0.1:'+server.address().port,
      {method:'POST',body:JSON.stringify(request),signal}),signal,live,m=>reconnect.push(m));
  }
  assert.deepEqual((await call('tools/list')).value.result.tools,[]);
  await assert.rejects(call('tools/call'));
  await assert.rejects(call('ping'));
  assert.deepEqual(attempts,['tools/list','tools/list','tools/call','ping','ping']);
  assert.deepEqual(reconnect,['tools/list','ping']);
});

test('empty acknowledgement is only accepted for initialized notifications',async()=>{
  const empty=()=>Promise.resolve(new Response(null,{status:202}));
  assert.deepEqual(await exchangeMcp({method:'notifications/initialized'},empty,signal,live,assert.fail),{status:202});
  await assert.rejects(exchangeMcp(rpc,empty,signal,live,assert.fail));
});

test('reject empty, wrong, mixed and malformed receipts independently',async()=>{
  const call=value=>exchangeMcp(rpc,async()=>new Response(JSON.stringify(value)),signal,live,assert.fail);
  const values=[undefined,{...good,id:'7'},{...good,error:{}},{...good,result:{}},
    {...good,result:{isError:'false',content:[]}},good];
  const results=await Promise.allSettled(values.map(call));
  assert.deepEqual(results.map(x=>x.status),[...Array(5).fill('rejected'),'fulfilled']);
});

test('cancellation, lease loss and HTTP failures prevent discovery replay',async()=>{
  const request={...rpc,method:'tools/list'};
  for(const status of [403,429,503]){
    await assert.rejects(exchangeMcp(request,async()=>new Response(null,{status}),signal,live,assert.fail),{status});
  }
  const ctl=new AbortController();
  const broken=()=>Object.assign(Error('reset'),{code:'ECONNRESET'});
  await assert.rejects(exchangeMcp(request,async()=>{ctl.abort();throw broken();},ctl.signal,live,assert.fail),/reset/);
  let active=true;
  await assert.rejects(exchangeMcp(request,async()=>{active=false;throw broken();},signal,()=>active,assert.fail),/reset/);
  active=true;
  await assert.rejects(exchangeMcp(rpc,async()=>{active=false;return Response.json(good);},signal,()=>active,assert.fail),{status:403});
});

test('signed catalog keeps schema and long description intact and denies collisions',()=>{
  const tool={name:'lookup',description:'说明'.repeat(2048)+'end',inputSchema:{type:'object',properties:{}}};
  const grant=name=>name==='lookup';
  assert.deepEqual(selectCatalog([{name:'private'},tool],grant),[tool]);
  assert.throws(()=>selectCatalog([tool,tool],grant));
  assert.throws(()=>selectCatalog([{name:'lookup'}],grant));
});

test('Studio serializes a burst per task without replay or blocking another task',async()=>{
  const acquire=studioQueue(),other=studioQueue(),seen=[];
  let active=0,peak=0;
  const run=async id=>{
    const release=await acquire();
    try {
      seen.push(id);
      peak=Math.max(peak,++active);
      await new Promise(resolve=>setImmediate(resolve));
      if(id===3)throw Error('rejected');
    } finally {active--;release();}
  };
  const batch=Array.from({length:9},(_,i)=>run(i));
  const independent=await other();
  assert.deepEqual(seen,[0]);
  independent();
  const results=await Promise.allSettled(batch);
  assert.deepEqual(seen,[0,1,2,3,4,5,6,7,8]);
  assert.equal(peak,1);
  assert.equal(results.filter(r=>r.status==='rejected').length,1);
});
