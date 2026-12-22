import {ociShellMount,shellReservation} from './oci-shell-executor.mjs';
import {createHash,createHmac} from 'node:crypto';
import {lstatSync,realpathSync,statfsSync,statSync} from 'node:fs';
import {dirname,join,resolve,sep,posix} from 'node:path';
import {verifyContract,contractHash,studioMcpPermission,publishedTemplatePermission} from './task-contract.mjs';
import {workerBind,workerContainerSpec} from './docker-engine.mjs';

export const reject=(message,status=403)=>Object.assign(Error(message),{status});
export const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
export function tenantAllowsTaskOwner(tenant, contract) {
 if(tenant.users.includes(contract.userId))return true;
 if(contract.version!==2)return false;
 if(tenant.dynamicUsers===true)return true;
 return tenant.openPageSessions===true&&!!contract.runtimeModel
   &&contract.userId.startsWith('open-')&&uuid.test(contract.userId.slice(5));
}
export function workerRuntime(cfg){
 if(cfg.workerRuntime===undefined||cfg.workerRuntime==='cline-standalone')return {uid:1000,home:'/home/cline',python:false};
 if(cfg.workerRuntime==='cline-python311')return {uid:10001,supervisorUid:0,home:'/home/runner',python:true};
 throw reject('Unknown fixed Worker runtime profile');
}
export function exact(value,keys){if(!value||Array.isArray(value)||typeof value!=='object'||Object.keys(value).some(k=>!keys.includes(k)))throw reject('Unexpected request fields');}
// OpenCode uses the signed Silo task for durable data. Docker needs only
// the same trusted, per-worker scratch directory on both sides of the bind.
export function workerStoragePolicy(cfg,c){
 if(c.engineType!=='OPENCODE')return cfg.workerStorage?boundedWorkerStorage(cfg):null;
 if(!c.s3||!Number.isSafeInteger(cfg.maxWorkers)||cfg.maxWorkers<1
    ||cfg.hostWorkersRoot!==cfg.workersRoot||!cfg.workersRoot
    ||resolve(cfg.workersRoot)!==cfg.workersRoot||!safeTree(cfg.workersRoot).isDirectory()
    ||realpathSync(cfg.workersRoot)!==cfg.workersRoot)
  throw reject('Invalid OpenCode Silo workspace or Worker capacity',503);
 return null;
}
export function boundedWorkerStorage(cfg) {
 const policy=cfg.workerStorage;
 if(!policy||cfg.maxWorkers!==1||cfg.hostWorkersRoot!==cfg.workersRoot||typeof policy.mountPath!=='string'
    ||!Number.isSafeInteger(policy.maxBytes)||policy.maxBytes<=0)
  throw reject('A dedicated bounded filesystem and single Worker capacity are required',503);
 try{
  const mount=realpathSync(policy.mountPath),workers=realpathSync(cfg.workersRoot);
  if(mount!==resolve(policy.mountPath)||workers!==resolve(cfg.workersRoot)
     ||!(workers===mount||workers.startsWith(mount+sep))
     ||statSync(mount).dev===statSync(dirname(mount)).dev
     ||statSync(workers).dev!==statSync(mount).dev)throw Error('Worker root is not on the dedicated filesystem');
  const filesystem=statfsSync(workers,{bigint:true}),capacity=filesystem.bsize*filesystem.blocks;
  if(capacity<=0n||capacity>BigInt(policy.maxBytes))throw Error('Worker backing filesystem exceeds the hard limit');
  return {bytes:Number(capacity),accountsFor:'WORKER_BACKING_FILESYSTEM'};
 }catch{throw reject('Dedicated bounded Worker filesystem is unavailable',503);}
}
export function taskGrant(token,cfg,allowExpired=false,reconciliationOnly=false){
 const c=verifyContract(token,cfg.signingKey,Date.now(),{allowExpired});const t=Object.hasOwn(cfg.tenants,c.tenantId)?cfg.tenants[c.tenantId]:null;
 // Only the authenticated revoke capability uses this path. A retired user,
 // model or tool must not prevent stopping an already owned process. Exact
 // Executor/container ownership is still verified before any Docker action.
 if(reconciliationOnly)return c;
 if(c.engineType==='OPENCODE'&&!/^sha256:[a-f0-9]{64}$/.test(cfg.openCodeWorkerImage??''))
  throw reject('The OpenCode Worker profile is unavailable on this Executor',503);
 if(c.openCodeOciShell===true&&(!cfg.ociShell||t?.openCodeOciShell!==true))
  throw reject('The task has no authorized OCI Shell profile',403);
 if(c.version===2&&(!workerRuntime(cfg).python||cfg.enableNativeSilo!==true))throw reject('Native Silo profile is not enabled on this Executor');
 if(!t||!tenantAllowsTaskOwner(t,c)||!Object.hasOwn(t.workspaces,c.workspaceRef)||!(c.runtimeModel?cfg.dynamicModels===true&&t.dynamicModels===true:t.models.includes(c.modelProfile))||!c.toolPermissions.every(x=>t.tools.includes(x)||studioMcpPermission(c,t,x)||publishedTemplatePermission(c,t,x))||!c.dataPermissions.every(x=>t.datasets.includes(x)))throw reject('Executor task policy denied');
 return c;
}
export function identity(c,cfg){const owner=createHash('sha256').update(JSON.stringify([c.tenantId,c.userId,c.taskId,c.sessionId])).digest('hex');return {name:'cline-p331-'+owner.slice(0,40),owner,contractHash:contractHash(c)};}
export function validateCreate(body){
 exact(body,['workerId','resourceProfile','apiToken','brokerToken','editTool','modelLimits','modelRouteSha256','openCodeMcpSkills']);
 if(body.openCodeMcpSkills!==undefined&&body.openCodeMcpSkills!==true)throw reject('Invalid MCP Skills flag');
 if(!uuid.test(body.workerId)||body.resourceProfile!=='standard'||!['editor','apply_patch'].includes(body.editTool)||![body.apiToken,body.brokerToken].every(x=>typeof x==='string'&&/^[a-f0-9]{64}$/.test(x)))throw reject('Invalid fixed Worker capability request');
 if(body.modelLimits!==undefined){
  exact(body.modelLimits,['contextWindow','maxOutputTokens','imageInput']);
  if((body.modelLimits.imageInput!==undefined&&body.modelLimits.imageInput!==true)||
     !Object.entries(body.modelLimits).filter(([key])=>key!=='imageInput').every(([,value])=>Number.isSafeInteger(value)&&value>0)||
     (body.modelLimits.contextWindow??Infinity)<=(body.modelLimits.maxOutputTokens??0))throw reject('Invalid Worker model limits');
 }
 if(body.modelRouteSha256!==undefined&&(typeof body.modelRouteSha256!=='string'||!(/^[a-f0-9]{64}$/).test(body.modelRouteSha256)))
  throw reject('Invalid Worker model route binding');
}
export function safeTree(path){const stat=lstatSync(path);if(stat.isSymbolicLink())throw reject('Symbolic links forbidden in mount anchors/templates');return stat;}
export function mountAnchor(root,id){if(!uuid.test(id))throw reject('Invalid Worker ID');safeTree(root);const resolved=realpathSync(root);if(resolved!==resolve(root))throw reject('Untrusted anchor root');return join(resolved,id);}
export function assertAnchors(root,id){const anchor=mountAnchor(root,id);safeTree(anchor);for(const name of ['workspace','state','bridge','config.json'])safeTree(join(anchor,name));if(realpathSync(anchor)!==anchor||!anchor.startsWith(realpathSync(root)+sep))throw reject('Mount anchor outside Executor root');}
// Java signs ceilings. Node policy may only lower them; reserve Shell before sizing pools.
function applyAnalysisLimits(c,spec,cfg){
 const b=c.budgetPolicy?.analysis;
 if(b===undefined)return;
 const bounds={cpuMillis:[100,64000],memoryBytes:[128*1024*1024,Number.MAX_SAFE_INTEGER],
  tmpMiB:[48,160],duckThreads:[1,64],polarsThreads:[1,64],duckMemoryMiB:[16,65536]};
 exact(b,Object.keys(bounds));
 for(const [key,[min,max]] of Object.entries(bounds))
  if(!Number.isSafeInteger(b[key])||b[key]<min||b[key]>max)throw reject('Invalid signed analysis budget');
 const host=spec.HostConfig;
 const reserve=c.openCodeOciShell===true?cfg.ociShell:null;
 const cpu=Math.min(host.NanoCpus,b.cpuMillis*1e6-(reserve?.nanoCpus??0));
 const memory=Math.min(host.Memory,b.memoryBytes-(reserve?.memoryBytes??0));
 if(cpu<1e8||memory<128*1024*1024)throw reject('Insufficient analysis budget after Shell reservation');
 host.NanoCpus=cpu;
 host.Memory=host.MemorySwap=memory;
 const tmp=Math.min(128,b.tmpMiB-(reserve?32:0),Math.floor(memory/(4*1024*1024)));
 host.Tmpfs['/tmp']='rw,nosuid,nodev,size='+tmp+'m,mode=1777';
 // Each engine needs a main thread, even under a fractional CPU quota.
 const slots=Math.max(2,Math.floor(cpu/1e9));
 const polars=Math.min(b.polarsThreads,Math.max(1,Math.floor(slots/2)));
 const duck=Math.min(b.duckThreads,slots-polars);
 const limit=Math.min(b.duckMemoryMiB,Math.floor(memory/(4*1024*1024)));
 spec.Env.push('POLARS_MAX_THREADS='+polars,'RAYON_NUM_THREADS='+polars,
  'ANALYSIS_DUCK_THREADS='+duck,'ANALYSIS_DUCK_MEMORY_MIB='+limit,'ANALYSIS_DUCK_TEMP_MIB='+Math.floor(tmp/2));
}

export function buildSpec(c,body,cfg){
 validateCreate(body);const i=identity(c,cfg);const ownership=createHmac('sha256',cfg.ownershipKey).update(i.owner+'\0'+body.workerId).digest('hex');
 const image=c.engineType==='OPENCODE'?cfg.openCodeWorkerImage:cfg.workerImage;
 if(!image)throw reject('Pinned Worker image is required',503);
 const spec=workerContainerSpec({image,root:posix.join(cfg.hostWorkersRoot,body.workerId),workerId:body.workerId,sessionId:c.sessionId,tenantId:c.tenantId,memoryBytes:cfg.resources.memoryBytes,cpuSet:cfg.resources.cpuSet});
 const runtime=workerRuntime(cfg);
 if(runtime.python){
  // The trusted Host owns evidence/configuration; the official Core and every
  // Shell/Python child are explicitly dropped to runtime.uid before execution.
  spec.User='0:0';
  spec.HostConfig.CapAdd=['SETUID','SETGID','CHOWN','KILL','DAC_OVERRIDE'];
  spec.HostConfig.Init=true; // Reap detached Python children while the task runs.
  spec.Env=spec.Env.filter(value=>!value.startsWith('HOME='));
  spec.Env.push('HOME='+runtime.home,'SHELL=/bin/bash','CLINE_PYTHON_RUNTIME=1','PYTHONDONTWRITEBYTECODE=1','MPLCONFIGDIR=/tmp/matplotlib');
  spec.HostConfig.Mounts.push(workerBind(posix.join(cfg.hostWorkersRoot,body.workerId,'workspace/input'),'/workspace/input',true));
 }
 spec.HostConfig.NanoCpus=cfg.resources.nanoCpus;spec.HostConfig.PidsLimit=cfg.resources.pidsLimit;
 if(c.openCodeOciShell===true){
  const {worker}=shellReservation(cfg.ociShell,cfg.resources);
  Object.assign(spec.HostConfig,{Memory:worker.memoryBytes,MemorySwap:worker.memoryBytes,
   NanoCpus:worker.nanoCpus,PidsLimit:worker.pidsLimit});
  spec.HostConfig.Mounts.push(workerBind(posix.join(cfg.hostWorkersRoot,body.workerId,'shell'),ociShellMount,true));
 }

 if(runtime.python && c.engineType==='OPENCODE')applyAnalysisLimits(c,spec,cfg);
 const normalized={workerId:body.workerId,resourceProfile:body.resourceProfile,apiToken:body.apiToken,brokerToken:body.brokerToken,editTool:body.editTool,
  ...(body.openCodeMcpSkills?{openCodeMcpSkills:true}:{}),
  ...(body.modelRouteSha256?{modelRouteSha256:body.modelRouteSha256}:{}),
  ...(body.modelLimits?{modelLimits:{contextWindow:body.modelLimits.contextWindow,maxOutputTokens:body.modelLimits.maxOutputTokens,
   ...(body.modelLimits.imageInput===true?{imageInput:true}:{})}}:{})};
 spec.Labels={...spec.Labels,'cline.executor':cfg.instanceId,'cline.owner':i.owner,'cline.contract':i.contractHash,'cline.ownership':ownership,'cline.request':createHash('sha256').update(JSON.stringify(normalized)).digest('hex')};
 return {spec,...i};
}
export function verifyOwned(info,c,id,cfg){const i=identity(c,cfg),l=info.Config.Labels??{},expected=createHmac('sha256',cfg.ownershipKey).update(i.owner+'\0'+id).digest('hex');if(l['cline.executor']!==cfg.instanceId||l['cline.owner']!==i.owner||l['cline.contract']!==i.contractHash||l['cline.workerId']!==id||l['cline.ownership']!==expected)throw reject('Worker not found in task scope',404);return info;}
