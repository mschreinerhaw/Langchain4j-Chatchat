import assert from 'node:assert/strict';
import {once} from 'node:events';
import {test} from 'node:test';
import {rollbackDownloads} from '../rollback-artifact-download.mjs';

const files=[{id:'artifact-1',taskId:'task',runId:'run',kind:'ARTIFACT',state:'AVAILABLE',
 sourceRef:'coding-node-partial:task:output/report/report.md',size:3}];
const path='/api/v1/coding/tasks/runs/run/task/delivery/artifact-1/content';

async function serve(t,fetcher,eventHistoryOrigin){
 const server=rollbackDownloads('http://legacy-java:8080',{fetcher,eventHistoryOrigin});
 server.listen(0,'127.0.0.1');
 await once(server,'listening');
 t.after(()=>server.close());
 return 'http://127.0.0.1:'+server.address().port;
}

test('checks the legacy user-scoped inventory and downloads the authorized original',async t=>{
 const queries=[];
 const base=await serve(t,async(url,opts)=>{
  queries.push([url.pathname,url.search,opts.headers.authorization]);
  return url.pathname.endsWith('/content')
   ? new Response('abc',{headers:{'content-length':'3','content-disposition':'attachment; filename="report.md"'}})
   : Response.json({data:{files}});
 });
 const result=await fetch(base+path,{headers:{Authorization:'Bearer test-actor-token'}});
 assert.equal(result.status,200);
 assert.equal(await result.text(),'abc');
 assert.equal(result.headers.get('content-type'),'application/octet-stream');
 assert.deepEqual(queries,[
  ['/api/v1/coding-monitor/tasks/run/task/artifacts','','Bearer test-actor-token'],
  ['/api/v1/coding-monitor/tasks/run/task/artifacts/artifact-1/content','?download=true','Bearer test-actor-token']]);
});

test('propagates scope refusal and rejects an artifact listed under the wrong task',async t=>{
 const base=await serve(t,async(url,opts)=>{
  assert(!url.pathname.endsWith('/content'));
  return opts.headers.authorization==='Bearer denied'?new Response(null,{status:403})
   : Response.json({data:{files:files.map(f=>({...f,taskId:'different'}))}});
 });
 assert.equal((await fetch(base+path,{headers:{Authorization:'Bearer denied'}})).status,403);
 assert.equal((await fetch(base+path,{headers:{Authorization:'Bearer reader'}})).status,404);
});

test('the rollback component has no model or task submission surface',async t=>{
 const base=await serve(t,async()=>assert.fail('this request must never reach the upstream'));
 assert.equal((await fetch(base+path,{method:'POST',headers:{Authorization:'Bearer reader'}})).status,405);
 assert.equal((await fetch(base+path)).status,401);
 assert.equal((await fetch(base+'/api/v1/coding/tasks',{method:'POST'})).status,404);
});

test('the event reader preserves pagination and authorization and cannot submit tasks',async t=>{
 const route='/api/v1/coding-monitor/tasks/run/task/events';
 const base=await serve(t,async(url,options)=>{
  assert.equal(url.href,'http://current-reader:8080'+route+'?afterSequence=128&limit=32');
  assert.equal(options.headers.authorization,'Bearer current-user');
  assert.equal(options.redirect,'error');
  return Response.json({data:{events:[{sequence:129}],nextSequence:129}});
 },'http://current-reader:8080');
 const headers={Authorization:'Bearer current-user'};
 const reply=await fetch(base+route+'?afterSequence=128&limit=32',{headers});
 assert.equal(reply.status,200);
 assert.equal((await reply.json()).data.nextSequence,129);
 assert.equal((await fetch(base+route+'?limit=2&limit=1',{headers})).status,400);
 assert.equal((await fetch(base+route+'?upstream=override',{headers})).status,400);
 assert.equal((await fetch(base+route,{method:'POST',headers})).status,405);
 assert.equal((await fetch(base+route+'/stream',{headers})).status,404);
 assert.equal((await fetch(base+route)).status,401);
});
