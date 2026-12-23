import {readFileSync,statfsSync} from 'node:fs';

const keys=['nanoCpus','memoryBytes','pidsLimit','tmpMiB'];
const fits=(cost,free)=>keys.every(k=>cost[k]<=free[k]);
const subtract=(free,cost)=>{for(const k of keys)free[k]-=cost[k];};
const valid=n=>Number.isSafeInteger(n)&&n>0;
const label='cline.reserved.';
const positiveVector=v=>keys.every(k=>valid(v?.[k]));

// Broker and Executor use the same upper bounds, including the Shell reservation.
// Never size a container from compressed input bytes or observed CPU usage.
export function nodeAdmission(cfg){
 const policy=cfg.nodeAdmission;
 if(policy===undefined)return null;
 const {limits,worker,minAvailableBytes=0,minDiskBytes=0}=policy;
 if(!valid(cfg.maxWorkers)||!valid(cfg.maxPerTenant)||!positiveVector(limits)||!positiveVector(worker)||!fits(worker,limits)||worker.tmpMiB<160||
    ![minAvailableBytes,minDiskBytes].every(v=>Number.isSafeInteger(v)&&v>=0)||
    (minDiskBytes>0&&!cfg.resources&&typeof cfg.workerRoot!=='string')||
    (cfg.resources&&keys.slice(0,3).some(k=>worker[k]!==cfg.resources[k])))
   throw Error('Invalid node admission configuration');
 function cost(c){
  const b=c.engineType==='OPENCODE'&&c.budgetPolicy?.analysis;
  if(!b)return {...worker};
  if(![b.cpuMillis,b.memoryBytes,b.tmpMiB].every(valid))throw Error('Invalid signed allocation');
  return {...worker,nanoCpus:Math.min(worker.nanoCpus,b.cpuMillis*1e6),
    memoryBytes:Math.min(worker.memoryBytes,b.memoryBytes),tmpMiB:Math.min(worker.tmpMiB,b.tmpMiB)};
 }
 function executorAllows(active,c,spec){
  const free={...limits};
  for(const item of active){
   const row=Object.fromEntries(keys.map(k=>[k,Number(item.Labels?.[label+k])]));
   subtract(free,positiveVector(row)?row:worker);
  }
  const requested=cost(c);
  const host=spec.HostConfig;
  if(host.Memory>requested.memoryBytes||host.NanoCpus>requested.nanoCpus||host.PidsLimit>requested.pidsLimit)
   return false;
  for(const k of keys)spec.Labels[label+k]=String(requested[k]);
  return fits(requested,free);
 }
 function pressure(sample){
  try{
   if(minAvailableBytes){
    const kb=Number(/^MemAvailable:\s+(\d+) kB/m.exec(readFileSync('/proc/meminfo','utf8'))?.[1]);
    sample.memoryRequiredBytes=minAvailableBytes+limits.memoryBytes;
    if(Number.isSafeInteger(kb)&&kb>=0)sample.memoryAvailableBytes=kb*1024;
    if(!valid(kb)||kb*1024<sample.memoryRequiredBytes)return 'memory';
   }
   if(minDiskBytes){
    const disk=statfsSync(cfg.workerRoot);
    sample.diskRequiredBytes=minDiskBytes;
    sample.diskAvailableBytes=disk.bavail*disk.bsize;
    if(!valid(disk.bavail)||sample.diskAvailableBytes<minDiskBytes)return 'disk';
   }
   return null;
  }catch{return 'unavailable';}
 }
 const pending=new Map();
 function prune(now){
  for(const [id,row] of pending)if(now-row.last>=12000||row.expires<=now)pending.delete(id);
 }
 function snapshot(active,now=Date.now()){
  prune(now);
  const free={...limits};
  for(const r of active)subtract(free,cost(r.contract));
  let oldestWaitMs=0;
  for(const row of pending.values())oldestWaitMs=Math.max(oldestWaitMs,now-row.since);
  const sample={};
  return {limits,free,queued:pending.size,oldestWaitMs,pressure:pressure(sample),...sample};
 }
 function admit(active,c,inputs=[],now=Date.now()){
  const {free,pressure:blocked}=snapshot(active,now);
  const id=c.sessionId;
  const waiting=pending.get(id);
  if(waiting && (waiting.tenant!==c.tenantId||waiting.task!==c.taskId))return false;
  if(!waiting && pending.size>=512)return false;
  if(waiting){
   waiting.last=now;
   waiting.cost=cost(c);
   waiting.expires=c.expiresAt;
  }
  else pending.set(id,{id,task:c.taskId,tenant:c.tenantId,since:now,last:now,expires:c.expiresAt,cost:cost(c),
    bytes:(Array.isArray(inputs)?inputs:[]).reduce((n,f)=>n+(valid(f.size)?f.size:0),0)});
  if(blocked||active.length>=cfg.maxWorkers)return false;
  const counts=new Map();
  const add=tenant=>counts.set(tenant,(counts.get(tenant)??0)+1);
  for(const r of active)add(r.contract.tenantId);
  // Treat retry order as incidental. Admit any member of the currently fitting batch.
  const aged=row=>now-row.since>=15000;
  const order=[...pending.values()].sort((a,b)=>aged(a)||aged(b)?a.since-b.since:a.bytes-b.bytes||a.since-b.since);
  let slots=cfg.maxWorkers-active.length;
  for(const row of order){
   if((counts.get(row.tenant)??0)>=cfg.maxPerTenant)continue;
   if(!fits(row.cost,free)){
    if(aged(row))break;
    continue;
   }
   if(row.id===id){pending.delete(id);return true;}
   subtract(free,row.cost);
   add(row.tenant);
   if(--slots===0)break;
  }
  return false;
 }
 return {admit,snapshot,executorAllows};
}
