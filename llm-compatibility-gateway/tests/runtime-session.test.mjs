import test from 'node:test';
import assert from 'node:assert/strict';
import {randomBytes,randomUUID} from 'node:crypto';
import {DatabaseSync} from 'node:sqlite';
import Fastify from 'fastify';
import {History} from '../dist/server/history.js';
import {HistoryCapture} from '../dist/server/history-capture.js';
import {runtimeRequest} from '../dist/protocol/runtime.js';
import {unpack} from '../dist/server/replay-zip.js';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

const key=randomBytes(32);
const path='/admin/request-capture/history';
function identity(id,tenant,user){
  return {id,mode:'runtime_managed',capturePrincipal:{tenant,user}};
}
const alice=identity('source','tenant-secret','alice-secret');
function setup(clients,file=':memory:'){
  const db=new History(file,key,clients);
  const app=Fastify();
  app.setErrorHandler((err,_req,res)=>res.code(err.status??400).send({error:'denied'}));
  db.register(app,()=> 'admin-session');
  const call=(action,payload={})=>app.inject({method:'POST',url:path+action,payload});
  const list=async(f={})=>(await call('',f)).json();
  async function policy(mode,params={}){
    const {version,hours,count,mib}=(await list()).policy;
    return call('/policy',{mode,version,hours,count,mib,...params});
  }
  function take(client='source',session='private-session',task='private-task',model='m'){
    const headers={'x-runtime-session-id':session,'x-runtime-task-id':task,
      'x-runtime-request-id':'private-request','x-runtime-attempt-id':'private-attempt'};
    const {trace}=runtimeRequest(headers,new AbortController().signal);
    const claim=db.claim(client,model,trace);
    if(!claim)return;
    const body={messages:[{role:'user',content:'private-secret'}],metadata:{session_id:'ignore'}};
    const capture=new HistoryCapture(key,client,body,claim.principal);
    const row=capture.finish(randomUUID(),model,trace.sessionId,trace.requestId,{...trace,status:502,error:'upstream_http_error',revision:2});
    db.save(row,model);
    return row;
  }
  return {call,list,policy,take,app,db};
}
test('authenticated clients remain searchable before capture and without tenant binding',async()=>{
  const {app,db,call,list,take,policy}=setup([{id:'ordinary',mode:'ordinary'},{id:'shared',mode:'runtime_managed'},alice]);
  try{
    const empty=await list();
    assert.equal(empty.total,0);
    assert.equal(empty.exportable,false);
    assert.deepEqual(empty.clients.map(c=>[c.label,c.bound]),[['ordinary',false],['shared',false],['source',true]]);
    assert.equal(empty.principals.length,1);
    const client=empty.clients[0].value;
    assert.equal((await policy('continuous',{client})).statusCode,200);
    assert.equal(take('shared'),undefined);
    const record=take('ordinary');
    assert.equal(record.client,client);
    assert.equal((await policy('continuous')).statusCode,200);
    take('shared');
    assert.equal((await list({client})).total,1);
    assert.equal((await list({client})).exportable,true);
    const one=await call('/export',{scope:'filter',filter:{client}});
    assert.deepEqual(unpack(one.rawPayload).records.map(r=>r.id),[record.id]);
    assert.equal((await call('/export',{scope:'session',id:record.id})).statusCode,404);
    take('ordinary');
    assert.equal((await list({client})).exportable,false);
    assert.equal((await call('/export',{scope:'filter',filter:{client}})).statusCode,409);
    assert.equal((await policy('task',{client,target:'task'})).statusCode,400);
    take();take();
    assert.equal((await list({client:empty.clients[2].value,size:1})).exportable,true);
    assert.equal((await list({size:1})).exportable,false);
  }finally{await app.close();db.close();}
});
test('switch, atomic single claim, target filters, attempt, stale changes and audit',async()=>{
  const {app,call,list,policy,take,db}=setup([alice,identity('other','tenant-secret','alice-secret')]);
  const principal=(await list()).principals[0].value;
  assert.equal((await policy('off')).statusCode,200);
  assert.equal(take(),undefined);
  assert.equal((await policy('once',{model:'m',principal})).statusCode,200);
  const stale=(await list()).policy;
  assert.equal(take('other'),undefined);
  assert.equal(take('source','x','y','other-model'),undefined);
  assert.equal(Array.from({length:80},()=>db.claim('source','m',{})).filter(Boolean).length,1);
  assert.equal((await list()).policy.mode,'off');
  assert.equal((await call('/policy',stale)).statusCode,409);
  assert.equal((await policy('task',{target:'private-task'})).statusCode,400);
  assert.equal((await policy('task',{principal,target:'private-task'})).statusCode,200);
  assert.equal(take('source','s','miss'),undefined);
  assert.equal(take('other'),undefined);
  assert.ok(take());
  assert.ok(take());
  assert.equal((await policy('session',{principal,target:'private-session'})).statusCode,200);
  assert.equal(take('source','miss'),undefined);
  const row=take('source','private-session','second');
  assert.ok(row.attempt);
  assert.equal((await list({task:'private-task'})).rows.length,2);
  assert.equal((await list({session:row.session})).rows.length,3);
  const file=await call('/export',{scope:'session',id:row.id});
  assert.equal(unpack(file.rawPayload).records.length,3);
  assert.doesNotMatch(file.rawPayload.toString(),/private-|alice-secret|tenant-secret|source/);
  assert.equal((await policy('continuous')).statusCode,200);
  assert.ok(take('other'));
  assert.ok((await list()).audit.some(a=>a.action==='capture-once'));
  await app.close();
});
test('v4 migration, same IDs across credentials, tenant and user rebinding, unbound credentials',async()=>{
  const dir=mkdtempSync(join(tmpdir(),'capture-session-'));
  const file=join(dir,'capture.sqlite');
  const old=new DatabaseSync(file);
  old.exec('CREATE TABLE history(id TEXT PRIMARY KEY,model TEXT,session TEXT,client TEXT,requestId TEXT,status INTEGER,outcome TEXT,time INTEGER,bytes INTEGER,limited INTEGER,data TEXT)');
  old.close();
  const all=[];
  try{
    for(const client of [alice,identity('source','other','alice-secret'),identity('source','tenant-secret','bob'),
      identity('different','tenant-secret','alice-secret'),{id:'shared',mode:'runtime_managed'}]){
      const service=setup([client],file);
      all.push(service);
      const a=service.take(client.id),b=service.take(client.id);
      for(const scope of ['session','task']){
        const res=await service.call('/export',{scope,id:a.id});
        if(client.capturePrincipal)assert.deepEqual(unpack(res.rawPayload).records.map(r=>r.id),[a.id,b.id]);
        else assert.equal(res.statusCode,404);
      }
      if(!client.capturePrincipal)assert.equal((await service.call('/export',{scope:'selection',ids:[a.id,b.id]})).statusCode,409);
    }
    const {list,call}=all.at(-1);
    const rows=(await list()).rows;
    assert.equal(new Set(rows.map(r=>r.session)).size,6);
    assert.equal((await call('/export',{scope:'filter',filter:{session:'private-session'}})).statusCode,409);
    assert.equal((await call('/export',{scope:'selection',ids:[rows[2].id,rows[4].id]})).statusCode,409);
    assert.equal((await call('/timeline',{id:rows[0].id})).statusCode,404);
    assert.equal((await call('/export',{scope:'selection',ids:[rows[0].id]})).statusCode,200);
  }finally{
    for(const service of all){await service.app.close();}
    rmSync(dir,{recursive:true,force:true});
  }
});
