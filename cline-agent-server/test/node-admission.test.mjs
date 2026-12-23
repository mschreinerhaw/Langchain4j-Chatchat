import test from 'node:test';
import assert from 'node:assert/strict';
import {nodeAdmission} from '../src/node-admission.mjs';
import {holdsCapacity} from '../src/task-contract.mjs';

const GiB=2**30;
const worker={memoryBytes:3*GiB,nanoCpus:2e9,tmpMiB:160,pidsLimit:256};
const limits={memoryBytes:4*GiB,nanoCpus:3e9,tmpMiB:320,pidsLimit:1024};
const cfg={maxWorkers:4,maxPerTenant:3,nodeAdmission:{worker,limits}};
const task=(id,light=false,tenantId='t')=>({sessionId:id,taskId:id,tenantId,engineType:'OPENCODE',expiresAt:100000,
 budgetPolicy:light?{analysis:{memoryBytes:GiB,cpuMillis:1000,tmpMiB:80}}:{}});
const active=contract=>({contract});
const inputs=size=>[{size}];
test('blocked disk reports the measured bytes and effective threshold',()=>{
 const minDiskBytes=Number.MAX_SAFE_INTEGER;
 const a=nodeAdmission({...cfg,workerRoot:process.cwd(),nodeAdmission:{worker,limits,minDiskBytes}});
 assert.equal(a.admit([],task('probe'),[],1),false);
 const s=a.snapshot([],5001);
 assert.equal(s.pressure,'disk');
 assert.equal(s.diskRequiredBytes,minDiskBytes);
 assert.ok(s.diskAvailableBytes>=0 && s.diskAvailableBytes<minDiskBytes);
 assert.equal(s.queued,1);
 assert.equal(s.oldestWaitMs,5000);
});
test('backfill stops for aged large tasks, independent of retry order',()=>{
 const a=nodeAdmission(cfg),large=task('a'),small=task('b',true),busy=[active(task('busy'))];
 assert.equal(a.admit(busy,large,inputs(800),0),false);
 assert.equal(a.admit(busy,small,inputs(1),1000),true);
 for(const now of [5000,10000,15000])assert.equal(a.admit(busy,large,inputs(800),now),false);
 assert.equal(a.admit(busy,small,inputs(1),15001),false);
 assert.equal(a.admit([],large,inputs(800),16000),true);
 assert.equal(a.snapshot([],16000).queued,1);
 assert.equal(a.admit([active(large)],small,inputs(1),16001),true);
});
test('small inputs get the next slot without bidding down memory; expired tickets disappear',()=>{
 const a=nodeAdmission({...cfg,maxWorkers:1}),busy=[active(task('busy'))],x=task('x'),y=task('y');
 for(let t=1;t<4;t++)assert.equal(a.admit(busy,x,inputs(800),t),false);
 assert.equal(a.admit(busy,y,inputs(50),4),false);
 assert.equal(a.snapshot(busy,4).queued,2);
 assert.equal(a.admit([],x,inputs(800),5),false);
 assert.equal(a.admit([],y,inputs(50),6),true);
 assert.equal(a.snapshot([],12005).queued,0);
});
test('tenant cap and uncertain stop proof reserve capacity',()=>{
 const a=nodeAdmission({...cfg,maxPerTenant:1});
 const record={contract:task('old'),workerState:'RECOVERABLE'};
 const live=()=>[record].filter(holdsCapacity);
 assert.equal(a.admit(live(),task('next',true),[],0),false);
 assert.equal(a.admit(live(),task('other',true,'other'),[],1),true);
 record.stopProof={running:false};
 assert.equal(a.admit(live(),task('next',true),[],2),true);
});
test('executor labels include Shell and count pre-upgrade Workers at the full node ceiling',()=>{
 const a=nodeAdmission(cfg);
 const spec={Labels:{},HostConfig:{Memory:GiB/2,NanoCpus:5e8,PidsLimit:128}};
 assert.ok(a.executorAllows([],task('light',true),spec));
 assert.equal(spec.Labels['cline.reserved.memoryBytes'],String(GiB));
 assert.ok(a.executorAllows([spec],task('big'),{...spec,Labels:{}}));
 assert.equal(a.executorAllows([{Labels:{}}],task('big'),spec),false);
 assert.throws(()=>nodeAdmission({...cfg,resources:{...worker,pidsLimit:300}}));
});
test('memory, CPU, temporary space and PID ceilings independently block a second task',()=>{
 for(const key of Object.keys(limits)){
  const a=nodeAdmission({...cfg,nodeAdmission:{worker,limits:{...limits,[key]:worker[key]}}});
  assert.equal(a.admit([active(task('a'))],task('b',true),[],0),false,key);
 }
 const disk=nodeAdmission({...cfg,workerRoot:'missing-path-123',nodeAdmission:{worker,limits,minDiskBytes:1024}});
 assert.equal(disk.admit([],task('disk'),[],0),false);
});
test('16 mixed submissions drain with no oversubscription or lost task',()=>{
 const a=nodeAdmission(cfg),pending=Array.from({length:16},(_,i)=>task(String(i),i%3!==0)),running=[];
 let completed=0;
 for(let t=0;t<90000 && completed<16;t+=3000){
  if(running.length){running.shift();completed++;}
  for(const c of [...pending]){
   if(!a.admit(running,c,inputs(c.budgetPolicy.analysis?1:10000),t))continue;
   pending.splice(pending.indexOf(c),1);running.push(active(c));
   assert.ok(Object.values(a.snapshot(running,t).free).every(n=>n>=0));
   assert.ok(running.length<=cfg.maxPerTenant);
  }
 }
 assert.equal(completed,16);
 assert.equal(a.snapshot(running,90000).queued,0);
});
