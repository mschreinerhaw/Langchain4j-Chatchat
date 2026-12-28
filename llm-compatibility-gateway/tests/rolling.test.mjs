import test from 'node:test';
import assert from 'node:assert/strict';
import {randomBytes,randomUUID} from 'node:crypto';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {mkdtempSync,rmSync,readFileSync,writeFileSync,readdirSync,renameSync,statSync} from 'node:fs';
import {DatabaseSync} from 'node:sqlite';
import {gunzipSync} from 'node:zlib';
import {History} from '../dist/server/history.js';
import {HistoryCapture} from '../dist/server/history-capture.js';
import {CaptureQueue} from '../dist/server/capture-queue.js';
import {unpack} from '../dist/server/replay-zip.js';
import Fastify from 'fastify';
import {setTimeout as sleep} from 'node:timers/promises';

const key=randomBytes(32);
const clients=[{id:'demo',mode:'runtime_managed',capturePrincipal:{tenant:'tenant',user:'user'}}];
const secret='private-approval-600000';
const request={stream:true,messages:[{role:'user',content:secret}],apiKey:secret,Authorization:secret,Cookie:secret,AccessKey:secret};
const frame={choices:[{index:0,delta:{content:secret},finish_reason:'stop'}]};
const trace={sessionId:'session-private',requestId:'request-private',taskId:'task-private'};
const meta={status:200,revision:1,elapsedMs:12,firstTokenMs:8,requestBytes:1200,...trace};
function view(){
  const c=new HistoryCapture(key,'demo',request,'a'.repeat(32));
  c.start(request,{});c.raw(frame,true);c.output(frame,true);c.event('done');
  return c.finish(randomUUID(),'alias',trace.sessionId,trace.requestId,meta);
}
function setup(t){
  const dir=mkdtempSync(join(tmpdir(),'rolling-'));
  const cleanup=()=>rmSync(dir,{recursive:true,force:true});
  return {cleanup,file:join(dir,'capture.sqlite'),bodies:join(dir,'replay-bodies')};
}
const hour=3600000;
test('pin isolates credentials, tier expiry compacts SSE, protected and manual cleanup',async t=>{
  const {file,bodies,cleanup}=setup(t);
  const history=new History(file,key,clients);
  t.after(()=>{history.close();cleanup();});
  const call=(action,b)=>history.execute(action,b,'admin');
  const a=view(),b=view(),err=view(),old=view();
  b.principal='b'.repeat(32);
  err.session='b'.repeat(32);err.finding='marker';err.time-=26*hour;
  err.diagnostic={elapsedMs:5};err.upstream.ms=[2,3];
  old.time-=26*hour;
  for(const r of [a,b,err,old])history.save(r,'alias');
  assert.equal(history.stats.count,3);
  assert.equal(history.stats.errors,1);
  await call('pin',{id:a.id,keep:true});
  const next=view();history.save(next,'alias');
  const {rows}=await call('list',{});
  assert.equal(rows.filter(r=>r.pin>Date.now()).length,2);
  assert.equal(rows.find(r=>r.id===b.id).pin,0);
  history.clean();
  const compact=await call('detail',{id:err.id});
  assert.equal(compact.fragmentsExpired,true);
  assert.equal(compact.upstream.ms,undefined);
  assert.equal(compact.diagnostic,undefined);
  assert.equal(compact.upstream.limited,true);
  await call('clean',{purge:true});
  assert.equal(history.stats.count,2);
  await call('pin',{id:next.id,keep:false});
  await call('clean',{purge:true});
  assert.deepEqual(readdirSync(bodies),[]);
  assert.equal(history.stats.used,0);
});
test('90/80 rolling cap includes block rounding, oversize is partial, index holds no payload, tampering fails closed',async t=>{
  const {file,bodies,cleanup}=setup(t);
  const h=new History(file,key);
  t.after(()=>{h.close();cleanup();});
  await h.execute('policy',{...h.policy,mib:1},'admin');
  let peak=0,rolled=false;
  const row=view();
  for(let i=0;i<310;i++){
    row.id=randomUUID();
    h.save(row,'alias');
    const {used}=h.stats;
    if(used<peak&&!rolled){rolled=true;assert.ok(used<=0.8*1048576);}
    peak=Math.max(peak,used);
    assert.ok(used<=1048576);
  }
  assert.ok(rolled);
  const db=new DatabaseSync(file,{readOnly:true});
  assert.equal(db.prepare('SELECT count(data) n FROM history').get().n,0);
  db.close();
  const path=join(bodies,row.id+'.gz');
  assert.doesNotMatch(gunzipSync(readFileSync(path)).toString(),/private-|600000|Cookie|Authorization|AccessKey/);
  if(process.platform!=='win32')assert.equal(statSync(path).mode&0o777,0o600);
  const zip=await h.execute('export',{scope:'selection',ids:[row.id]},'admin');
  assert.doesNotMatch(JSON.stringify(unpack(zip)),/private-|600000/);
  writeFileSync(path,Buffer.from('altered'));
  await assert.rejects(h.execute('export',{scope:'selection',ids:[row.id]},'admin'));
  await h.execute('policy',{...h.policy,requestKiB:1},'admin');
  const big=view();big.gateway.fallback='x'.repeat(4000);h.save(big,'alias');
  assert.equal((await h.execute('detail',{id:big.id},'admin')).gateway.limited,true);
  t.diagnostic(JSON.stringify({peak,rolled}));
});
test('queue, disk guard, storage failure, database contention, worker recovery and scoped debugging',async t=>{
  const {file,bodies,cleanup}=setup(t);
  const app=Fastify();
  const queue=new CaptureQueue(file,key,clients,()=>{});
  queue.register(app,()=> 'admin');
  t.after(async()=>{await app.close();cleanup();});
  await queue.ready;
  async function call(path='',data={}){
    const r=await app.inject({url:'/admin/request-capture/history'+path,method:'POST',payload:data});
    assert.equal(r.statusCode,200,r.body.slice(0,150));
    return r.json();
  }
  function send(headers=trace){
    const id=randomUUID();
    const c=queue.begin(id,'demo','alias',request,headers);
    if(c){c.start(request,{});c.raw(frame,true);c.output(frame,true);c.event('done');c.finish(meta);}
    return id;
  }
  const {policy,principals}=await call();
  const p=await call('/policy',{...policy,freeMiB:10485760});
  const dropped=send();
  let listing=await call();
  assert.equal(listing.storage.paused,true);
  assert.equal(listing.storage.failures[0].id,dropped);
  assert.equal(listing.total,0);
  const normal=await call('/policy',{...p,freeMiB:1,freePercent:1});
  renameSync(bodies,bodies+'-saved');
  send();
  assert.equal((await call()).storage.lost,2);
  renameSync(bodies+'-saved',bodies);
  await call('/clean',{purge:false});
  const db=new DatabaseSync(file);
  try{
    db.exec('BEGIN IMMEDIATE');
    send();listing=await call();
    assert.equal(listing.storage.lost,3);
    assert.equal(readdirSync(bodies).length,0);
    db.exec('ROLLBACK');
  }finally{db.close();}
  const deep=await call('/policy',{...normal,mode:'session',principal:principals[0].value,target:trace.sessionId,deep:true});
  assert.ok(deep.deepUntil>Date.now());
  send({...trace,sessionId:'different'});
  const id=send();
  listing=await call();
  assert.equal(listing.total,1);
  const view=await call('/detail',{id});
  assert.equal(view.diagnostic.firstTokenMs,8);
  assert.equal(view.upstream.ms.length,2);
  assert.doesNotMatch(JSON.stringify(view),/private-|600000/);
  const worker=queue.worker;
  await worker.terminate();
  send();
  for(let i=0;i<80&&!queue.policy;i++)await sleep(100);
  assert.ok(queue.policy);
  send();
  const final=await call();
  assert.equal(final.total,2);
  assert.equal(final.storage.lost,4);
  t.diagnostic(JSON.stringify({losses:final.storage.failures.map(x=>x.reason),recovered:true}));
});

test('reopening a nonempty store preserves the exact allocated quota',async t=>{
  const {file,cleanup}=setup(t);
  let history=new History(file,key);
  t.after(()=>{history.close();cleanup();});
  for(let i=0;i<24;i++)history.save(view(),'alias');
  const before=history.stats.used;
  history.close();
  history=new History(file,key);
  assert.equal(history.stats.used,before);
  history.clean(true);
  assert.equal(history.stats.used,0);
});

test('bounded in-flight event buffers shed load and release every reservation',async t=>{
  const {file,cleanup}=setup(t);
  const app=Fastify();
  const queue=new CaptureQueue(file,key,clients,()=>{});
  queue.register(app,()=> 'admin');
  t.after(async()=>{await app.close();cleanup();});
  await queue.ready;
  const pending=[];
  const raw={choices:[{index:0,delta:{content:'x'.repeat(512*1024)},finish_reason:'stop'}]};
  for(let i=0;i<110;i++){
    const c=queue.begin(randomUUID(),'demo','alias',request,trace);
    if(c){c.raw(raw,true);pending.push(c);}
  }
  // Fail the active reservations without writing the test payloads.
  await queue.worker.terminate();
  for(const c of pending)c.finish(meta);
  assert.ok(queue.peak<=96*1048576);
  assert.ok(queue.peak>90*1048576);
  assert.equal(queue.used,0);
  assert.equal(queue.lost,110);
  assert.ok(queue.failures.some(f=>f.reason==='queue'));
  t.diagnostic(JSON.stringify({peak:queue.peak,released:true}));
});
test('gzip failure leaves no file or index entry and next record succeeds',async t=>{
  const {file,bodies,cleanup}=setup(t);
  const history=new History(file,key);
  t.after(()=>{history.close();cleanup();});
  const {syncBuiltinESMExports}=await import('node:module');
  const {default:zlib}=await import('node:zlib');
  const old=zlib.gzipSync;
  try{
    zlib.gzipSync=()=>{throw Error('compression fault');};
    syncBuiltinESMExports();
    assert.throws(()=>history.save(view(),'alias'),/compression fault/);
  }finally{zlib.gzipSync=old;syncBuiltinESMExports();}
  assert.equal(history.stats.count,0);
  assert.equal(readdirSync(bodies).length,0);
  history.save(view(),'alias');
  assert.equal(history.stats.count,1);
});
