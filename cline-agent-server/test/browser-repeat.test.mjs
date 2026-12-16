import test from 'node:test';
import assert from 'node:assert/strict';
import {browserRepeatGuard} from '../src/browser-repeat.mjs';

test('requires matching failures, supports a fresh run and expires without extending on reads',async()=>{
 let time=0,calls=0;
 const guard=browserRepeatGuard(()=>time);
 const args=value=>({projectSha256:'p',path:'output/a.html',viewport:'phone',steps:[{action:'bars',selector:'svg',value}]});
 const run=async()=>{calls++;return {status:'FAILED',sha256:'same',errors:['wrong heights']};};
 const check=args('[1,2]');
 assert.equal((await guard(check,run)).status,'FAILED');
 assert.equal((await guard(args('[1.00, 2]'),run)).repeatedFailure,true);
 time=80000;
 assert.equal((await guard(check,run)).status,'NOT_RUN');
 assert.equal(calls,2);
 time=90000;
 await guard(check,run);
 await guard(check,run);
 await guard({...check,fresh:true},run);
 assert.equal(calls,5);
});

test('returning to a failed revision runs again and reports the cycle until a pass',async()=>{
 const guard=browserRepeatGuard();
 let calls=0;
 const check=(projectSha256,status='FAILED')=>guard({projectSha256,steps:[]},async()=>{
  calls++;
  return {status,sha256:'frame',errors:status==='FAILED'?['mismatch']:[]};
 });
 await check('a');
 await check('b');
 const revisit=await check('a');
 assert.equal(revisit.returnedToFailedRevision,true);
 assert.equal(revisit.matchingFailures,2);
 await check('a','PASSED');
 await check('b');
 assert.equal((await check('a')).returnedToFailedRevision,undefined);
 assert.equal(calls,6);
});

test('project changes, other steps, new frames and successes always reach the browser',async()=>{
 const guard=browserRepeatGuard();
 const args={projectSha256:'p',path:'a',viewport:'phone',steps:[]};
 const fail=async()=>({status:'FAILED',sha256:'same',errors:['wrong heights']});
 for(const change of [{projectSha256:'q'},{viewport:'tablet'},{path:'b'},{steps:[{action:'reload'}]}]){
  await guard(args,fail);
  await guard(args,fail);
  assert.equal((await guard({...args,...change},fail)).status,'FAILED');
 }
 await guard(args,fail);
 await guard(args,async()=>({...await fail(),sha256:'other'}));
 for(let i=0;i<4;i++)assert.equal((await guard(args,async()=>({status:'PASSED'}))).status,'PASSED');
});
