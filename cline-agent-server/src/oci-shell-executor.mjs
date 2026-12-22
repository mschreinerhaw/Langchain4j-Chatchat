import {randomUUID} from 'node:crypto';
import {chmod,chown,lstat,open,realpath,rm} from 'node:fs/promises';
import {createServer} from 'node:net';
import {constants} from 'node:fs';
import {join,posix} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {workerBind} from './docker-engine.mjs';
import {frames,readShellRequest,shellEnvironment,writeBytes,writeFrame} from './oci-shell-wire.mjs';

export const ociShellMount='/run/runtime-os/oci-shell';
const imageId=/^sha256:[a-f0-9]{64}$/;
const containerId=/^[a-f0-9]{64}$/;
const anchorId=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const invalid=(message,status=403)=>Object.assign(Error(message),{status});

export function shellReservation(policy,limits) {
 const reservation={memoryBytes:policy.memoryBytes,nanoCpus:policy.nanoCpus,pidsLimit:policy.pidsLimit};
 const remaining={...limits};
 if(!imageId.test(policy.image??''))throw invalid('Pinned Shell image required',503);
 for(const [key,floor] of Object.entries({memoryBytes:128*1024*1024,nanoCpus:100_000_000,pidsLimit:24})){
  const supplied=reservation[key];
  if(!Number.isSafeInteger(supplied)||supplied<floor||!Number.isSafeInteger(limits[key])||limits[key]-supplied<floor)
   throw invalid('Shell resources exceed the shared task allocation',503);
  remaining[key]-=supplied;
 }
 return {shell:reservation,worker:remaining};
}

export function shellSpec({image,mountRoot,cwd,argv,environment,workerId,owner,workerContainer,executor,uid,resources,limits,seconds=3600}){
 if(!imageId.test(image)||!containerId.test(workerContainer)||!anchorId.test(workerId)||!containerId.test(owner)
    ||!Number.isSafeInteger(uid)||uid<1||!posix.isAbsolute(mountRoot)||!posix.isAbsolute(cwd)
    ||!Number.isSafeInteger(seconds)||seconds<1||seconds>3600)throw invalid('Invalid bound Shell container');
 const env=Object.entries({PATH:'/usr/local/bin:/usr/bin:/bin',HOME:'/tmp',LANG:'C.UTF-8',
  PYTHONDONTWRITEBYTECODE:'1',MPLBACKEND:'Agg',MPLCONFIGDIR:'/tmp/matplotlib',...environment}).map(([k,v])=>k+'='+v);
 return {Image:image,User:uid+':'+uid,WorkingDir:cwd,Entrypoint:['/usr/bin/env','-i',...env,'/usr/bin/timeout','--foreground','--kill-after=5s',seconds+'s','/bin/bash'],Cmd:argv,
  OpenStdin:true,StdinOnce:true,AttachStdin:true,AttachStdout:true,AttachStderr:true,Tty:false,
  Labels:{'runtime.oci-shell.executor':executor,'runtime.oci-shell.worker':workerId,
   'runtime.oci-shell.owner':owner,'runtime.oci-shell.parent':workerContainer},
  Healthcheck:{Test:['NONE']},
  HostConfig:{NetworkMode:'none',ReadonlyRootfs:true,CapDrop:['ALL'],SecurityOpt:['no-new-privileges'],
   Init:true,RestartPolicy:{Name:'no'},Memory:resources.memoryBytes,MemorySwap:resources.memoryBytes,NanoCpus:resources.nanoCpus,
   CpusetCpus:limits.cpuSet,PidsLimit:resources.pidsLimit,LogConfig:{Type:'none'},
   Tmpfs:{'/tmp':'rw,nosuid,nodev,size=32m,mode=1777'},
   Mounts:[workerBind(posix.join(mountRoot,'workspace'),'/workspace',true),
    ...['work','output'].map(name=>workerBind(posix.join(mountRoot,'workspace',name),'/workspace/'+name))]}};
}

// Inherit the task allocation and owner labels, never shell arguments or task mounts.
export function browserSpec(spec,image,contract){
 if(!imageId.test(image)||contract.engineType!=='OPENCODE'||contract.openCodeOciShell!==true
    ||!['editor','read_files','python_execute'].every(p=>contract.toolPermissions?.includes(p)))
  throw invalid('Browser access unavailable');
 return {...spec,Image:image,WorkingDir:'/tmp',Cmd:[],Env:[],
  Entrypoint:['/usr/bin/env','-i','HOME=/tmp','PATH=/usr/local/bin:/usr/bin:/bin','LANG=C.UTF-8',
   '/usr/bin/timeout','--kill-after=2s','30s','/usr/local/bin/node','/opt/runtime-os/coding-node/service/src/browser-preview.mjs'],
  HostConfig:{...spec.HostConfig,Mounts:[]}};
}

async function command(request,workspace){
 if(!request||Object.keys(request).sort().join(',')!=='argv,cwd,environment'||!Array.isArray(request.argv)
    ||!request.argv.length||request.argv.length>128
    ||request.argv.some(a=>typeof a!=='string'||a.includes('\0'))
    ||typeof request.cwd!=='string'||!['/workspace','/workspace/'].some(root=>request.cwd===root||root.endsWith('/')&&request.cwd.startsWith(root))
    ||posix.normalize(request.cwd)!==request.cwd||request.cwd.includes('\\')
    ||!request.environment||Array.isArray(request.environment)||typeof request.environment!=='object'
    ||Object.entries(request.environment).some(([key,value])=>!shellEnvironment.includes(key)
       ||typeof value!=='string'||value.includes('\0')||value.length>4096))throw invalid('Shell workspace or arguments outside the task');
 const relative=request.cwd.slice('/workspace'.length);
 const resolved=await realpath(join(workspace,relative));
 if(resolved!==workspace&& !resolved.startsWith(workspace+'/'))throw invalid('Shell working directory leaves the task');
 if(!(await lstat(resolved)).isDirectory())throw invalid('Shell working directory unavailable');
 return {cwd:'/workspace'+resolved.slice(workspace.length),argv:request.argv,environment:request.environment};
}

export class OciShellExecutor {
 constructor({docker,cfg,uid,serial,audit}){
  Object.assign(this,{docker,cfg,uid,serial,audit});
  this.tasks=new Map();
  this.removals=new Map();
 }
 async activate(contract,workerId,owner,parent){
  const existingTask=this.tasks.get(workerId);
  if(existingTask){
   if(existingTask.owner!==owner||existingTask.parent!==parent||existingTask.contract.taskId!==contract.taskId)
    throw invalid('Shell owner mismatch');
   return;
  }
  const anchor=join(this.cfg.workersRoot,workerId,'shell');
  const file=join(anchor,'execution.sock');
  const task={contract,workerId,owner,parent,file,closed:false,clients:new Set(),tail:Promise.resolve()};
  const server=createServer({allowHalfOpen:true},socket=>{
   socket.on('error',()=>{});
   if(task.closed||task.clients.size>=16){
    this.audit('oci-shell.rejected',{workerId,reason:task.closed?'closed':'queue-full'});
    socket.destroy();
    return;
   }
   task.clients.add(socket);
   const queuedAt=Date.now();
   task.tail=task.tail.then(async()=>{
    if(task.closed||socket.destroyed)return;
    socket.queueMs=Date.now()-queuedAt;
    try{await this.execute(task,socket);}
    catch(error){
     const category=socket.lostCaller?'disconnected':this.category(error);
     if(category==='infrastructure'&&!socket.browser&&!task.closed&&socket.phase!=='validate'&&socket.phase!=='receipt'){
      this.failures=(this.failures??0)+1;
      if(this.failures>=3){
       this.openUntil=Date.now()+15000;
       this.audit('oci-shell.cooldown',{until:this.openUntil});
      }
     }
     this.audit('oci-shell.execution-unavailable',{workerId,sessionId:contract.sessionId,taskId:contract.taskId,
      phase:socket.phase,queueMs:socket.queueMs,category,status:error.status??error.dockerStatus,code:error.code,
      detail:String(error.dockerMessage??error.message).slice(-2048)});
     if(!socket.destroyed&&!task.closed){
      await writeFrame(socket,2,Buffer.from('OCI Shell '+category+' at '+socket.phase+'\n'));
      if(category==='denied')await writeFrame(socket,3,Buffer.from([126]));
      socket.end();
     }
    }
   }).catch(error=>{
    socket.destroy();
    this.audit('oci-shell.receipt-failed',{workerId,code:error.code,detail:error.message});
   }).finally(()=>task.clients.delete(socket));
  });
  task.server=server;
  const existing=await lstat(file).catch(error=>{if(error.code!=='ENOENT')throw error;});
  if(existing){
   if(!existing.isSocket())throw invalid('Invalid confined Shell transport anchor',503);
   await rm(file);
  }
  const directory=await open(anchor,constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW);
  // Keep the Linux sockaddr path short even when the host has a deep Worker root.
  task.anchor=directory;
  try{
   await new Promise((resolve,reject)=>{
    server.once('error',reject);
    server.listen('/proc/self/fd/'+directory.fd+'/execution.sock',()=>{server.off('error',reject);resolve();});
   });
   server.on('error',()=>{void this.close(workerId).catch(()=>{});});
   await chown(file,this.uid,this.uid);await chmod(file,0o600);
  }catch(error){server.close();await directory.close();throw error;}
  this.tasks.set(workerId,task);
 }
 category(error){
  if([401,403].includes(error.status??error.dockerStatus)||['EPERM','EACCES'].includes(error.code))return 'denied';
  if(error.status===409||error.status===429)return 'unavailable';
  return 'infrastructure';
 }
 async discard(task){
  const id=task.id;
  if(!id)return;
  await this.remove(id);
  if(task.id===id)task.id=undefined;
 }
 async prepare(task,spec,browser,check){
  // No user command starts in this retry loop.
  if(!browser&&this.openUntil>Date.now())throw invalid('Shell node cooldown',429);
  for(let attempt=0;attempt<2;attempt++){
   check();
   try{
    if(task.id){
     const info=await this.docker.inspect(task.id).catch(e=>{if(e.dockerStatus!==404)throw e;});
     if(browser||!info?.State.Running||info.State.Paused||info.State.Restarting)await this.discard(task);
    }
    if(!task.id){
     // Reconcile an ambiguous create response before allocating another reservation.
     for(const item of await this.ownedContainers(task.workerId))await this.remove(item.Id);
     check();
     const idle={...spec,WorkingDir:'/workspace',Entrypoint:['/usr/bin/sleep'],Cmd:[String(Math.max(1,Math.ceil((task.contract.expiresAt-Date.now())/1000)))],
      OpenStdin:false,StdinOnce:false,AttachStdin:false,AttachStdout:false,AttachStderr:false};
     const id=await this.docker.create('runtime-oci-shell-'+randomUUID(),browser?spec:idle);
     if(!containerId.test(id))throw invalid('Invalid confined execution identity',503);
     task.id=id;
     this.audit('oci-shell.created',{workerId:task.workerId,taskId:task.contract.taskId,containerId:id,browser});
     check();
     if(browser)return id;
     await this.docker.call('POST','/containers/'+id+'/start');
    }
    check();
    const {Id}=await this.docker.call('POST','/containers/'+task.id+'/exec',{
     AttachStdin:true,AttachStdout:true,AttachStderr:true,Tty:false,User:spec.User,
     WorkingDir:spec.WorkingDir,Cmd:[...spec.Entrypoint,...spec.Cmd]});
    if(!containerId.test(Id))throw invalid('Invalid exec identity',503);
    return Id;
   }catch(error){
    if(this.category(error)!=='infrastructure')throw error;
    this.audit('oci-shell.prepare-failed',{workerId:task.workerId,attempt,detail:error.dockerMessage??error.message});
    await this.discard(task);
    if(attempt)throw error;
    await delay(100);
   }
  }
 }
 async execute(task,connection){
  connection.phase='validate';
  const stdin=connection.iterator({destroyOnReturn:false});
  const signal=AbortSignal.timeout(Math.max(1,Math.min(2_147_000_000,task.contract.expiresAt-Date.now())));
  let attached,heartbeat,keep=false;
  const interrupt=()=>{connection.destroy();attached?.destroy();};
  signal.addEventListener('abort',interrupt,{once:true});
  const disconnect=()=>attached?.destroy();
  connection.once('close',disconnect);
  try{
   const request=await readShellRequest(stdin);
   // FIN is also normal stdin EOF. Probe half-open peers without imposing
   // an idle limit on silent computations. Legacy clients never see channel 4.
   if(request.request?.liveness===true){
    delete request.request.liveness;
    const pulse=async()=>{
     try{await writeFrame(connection,4,Buffer.from([1]));}
     catch{connection.lostCaller=true;interrupt();}
    };
    await pulse();
    if(connection.lostCaller)throw invalid('Caller left the Shell queue',409);
    heartbeat=setInterval(()=>{if(!connection.writableLength)void pulse();},1500);
   }
   const browser=connection.browser=request.request?.argv?.length===1&&request.request.argv[0]==='--runtime-browser-v1';
   const workspace=join(this.cfg.workersRoot,task.workerId,'workspace');
   const rootStat=await lstat(workspace);
   if(!rootStat.isDirectory()||rootStat.uid!==0||(rootStat.mode&0o022)!==0||await realpath(workspace)!==workspace)
    throw invalid('Shell workspace anchor is mutable',503);
   for(const name of ['work','output']){
    const directory=join(workspace,name);
    if(!(await lstat(directory)).isDirectory()||await realpath(directory)!==directory)
     throw invalid('Shell writable directory is outside its task',503);
   }
   const args=await command(request.request,workspace);
   const {shell}=shellReservation(this.cfg.ociShell,this.cfg.resources);
   connection.phase='prepare';
   const check=()=>{
    if(task.closed||signal.aborted||connection.destroyed)throw invalid('Shell caller disappeared',409);
   };
   const id=await this.serial(async()=>{
    check();
    const parent=await this.docker.inspect(task.parent);
    if(!parent.State.Running||parent.State.Restarting||parent.State.Paused)
     throw invalid('Task Worker is no longer running',409);
    let spec=shellSpec({image:this.cfg.ociShell.image,mountRoot:posix.join(this.cfg.hostWorkersRoot,task.workerId),
     ...args,...(task.contract.budgetPolicy?.analysis?{environment:{...args.environment,
      POLARS_MAX_THREADS:'1',RAYON_NUM_THREADS:'1',OPENBLAS_NUM_THREADS:'1',MKL_NUM_THREADS:'1',OMP_NUM_THREADS:'1',
      ANALYSIS_DUCK_THREADS:'1',ANALYSIS_DUCK_MEMORY_MIB:String(Math.min(task.contract.budgetPolicy.analysis.duckMemoryMiB,
       Math.floor(shell.memoryBytes/(4*1024*1024)))),ANALYSIS_DUCK_TEMP_MIB:'16'}}:{}),workerId:task.workerId,owner:task.owner,workerContainer:task.parent,executor:this.cfg.instanceId,
     uid:this.uid,resources:shell,limits:this.cfg.resources,
     seconds:Math.max(1,Math.min(3600,Math.ceil((task.contract.expiresAt-Date.now())/1000)))});
    if(browser)spec=browserSpec(spec,this.cfg.openCodeWorkerImage,task.contract);
    return this.prepare(task,spec,browser,check);
   });
   check();
   connection.phase='start';
   this.audit('oci-shell.dispatch',{queueMs:connection.queueMs,workerId:task.workerId,containerId:task.id,execId:id,browser});
   attached=await this.docker.attach(id,!browser);
   attached.on('error',()=>connection.destroy());
   check();
   if(browser)await this.docker.call('POST','/containers/'+id+'/start');
   connection.phase='stream';
   const sendInput=(async()=>{
    if(request.stdin.length)await writeBytes(attached,request.stdin);
    for await(const data of stdin)await writeBytes(attached,data);
    attached.end();
   })();
   void sendInput.catch(()=>{if(!attached.destroyed)attached.destroy();});
   let stderr=Buffer.alloc(0);
   for await(const {channel,bytes} of frames(attached,true)){
    if(channel===2)stderr=Buffer.concat([stderr,bytes.subarray(-4096)]).subarray(-4096);
    await writeFrame(connection,channel,bytes);
   }
   connection.phase='inspect';
   let state;
   if(browser){
    await this.docker.call('POST','/containers/'+id+'/wait?condition=not-running');
    state=(await this.docker.inspect(id)).State;
   }else{
    for(let i=0;i<20;i++){
     state=await this.docker.call('GET','/exec/'+id+'/json');
     if(!state.Running)break;
     await delay(25);
    }
    if(!(await this.docker.inspect(task.id)).State.Running)throw invalid('Shell container lost during exec',503);
   }
   if(state.Running||!Number.isInteger(state.ExitCode)||state.ExitCode<0||state.ExitCode>255)
    throw invalid('Confined Shell exit was not confirmed',503);
   this.audit('oci-shell.completed',{workerId:task.workerId,containerId:task.id,execId:id,browser,
    exitCode:state.ExitCode,...(state.ExitCode?{stderr:stderr.toString('utf8')}:{})});
   if(!browser){this.failures=0;this.openUntil=0;}
   const retire=browser||[124,137].includes(state.ExitCode);
   if(retire)await this.discard(task);
   clearInterval(heartbeat);
   connection.phase='receipt';
   await writeFrame(connection,3,Buffer.from([state.ExitCode]));
   connection.end();
   keep=!retire;
  }finally{
   clearInterval(heartbeat);
   signal.removeEventListener('abort',interrupt);
   connection.off('close',disconnect);
   attached?.destroy();
   if(!keep&&connection.phase!=='validate')await this.discard(task);
  }
 }
 async remove(id){
  if(!containerId.test(id))throw invalid('Invalid confined execution identity');
  if(!this.removals.has(id)){
   const removal=this.removeOnce(id).finally(()=>this.removals.delete(id));
   this.removals.set(id,removal);
  }
  await this.removals.get(id);
 }
 async removeOnce(id){
  try{await this.docker.call('DELETE','/containers/'+id+'?force=1');}
  catch(error){
   if(error.dockerStatus===404)return;
   if(error.dockerStatus!==409)throw error;
   for(let check=0;check<20;check++){
    await delay(250);
    try{await this.docker.inspect(id);}
    catch(observation){if(observation.dockerStatus===404)return;throw observation;}
   }
   throw invalid('OCI Shell process removal was not confirmed',503);
  }
 }
 async ownedContainers(workerId){
  const filters={label:['runtime.oci-shell.executor='+this.cfg.instanceId,'runtime.oci-shell.worker='+workerId]};
  return this.docker.call('GET','/containers/json?all=1&filters='+encodeURIComponent(JSON.stringify(filters)));
 }
 async close(workerId){
  const task=this.tasks.get(workerId);
  if(task){
   task.closed=true;
   task.server.close();
   for(const socket of task.clients)socket.destroy();
   this.tasks.delete(workerId);
   await rm(task.file,{force:true});
   await task.anchor.close();
  }
  for(const shell of await this.ownedContainers(workerId))await this.remove(shell.Id);
 }
 async closeOwner(owner){
  if(!containerId.test(owner))throw invalid('Invalid confined execution owner');
  for(const [worker,task] of this.tasks)if(task.owner===owner)await this.close(worker);
  const filter={label:['runtime.oci-shell.executor='+this.cfg.instanceId,'runtime.oci-shell.owner='+owner]};
  for(const shell of await this.docker.call('GET','/containers/json?all=1&filters='+encodeURIComponent(JSON.stringify(filter))))
   await this.remove(shell.Id);
 }
 async sweep(){
  for(const [worker,task] of this.tasks){
   let running=false;
   try{running=(await this.docker.inspect(task.parent)).State.Running;}
   catch(error){if(error.dockerStatus!==404)throw error;}
   if(!running||task.contract.expiresAt<=Date.now())await this.close(worker);
  }
  const filter={label:['runtime.oci-shell.executor='+this.cfg.instanceId]};
  for(const shell of await this.docker.call('GET','/containers/json?all=1&filters='+encodeURIComponent(JSON.stringify(filter)))){
   const worker=shell.Labels['runtime.oci-shell.worker'];
   const parent=shell.Labels['runtime.oci-shell.parent'];
   if(!containerId.test(parent)||!anchorId.test(worker))continue;
   let running=false;
   try{running=(await this.docker.inspect(parent)).State.Running;}
   catch(error){if(error.dockerStatus!==404)throw error;}
   const task=this.tasks.get(worker);
   if(!task||task.parent!==parent||task.id!==shell.Id)await this.remove(shell.Id);
   else if(!running)await this.close(worker);
  }
 }
}
