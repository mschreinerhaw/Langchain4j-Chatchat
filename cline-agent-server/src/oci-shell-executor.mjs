import {createHash,randomUUID} from 'node:crypto';
import {chmod,chown,lstat,open,realpath,rename,rm,writeFile} from 'node:fs/promises';
import {createServer} from 'node:net';
import {constants} from 'node:fs';
import {join,posix} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {workerBind} from './docker-engine.mjs';
import {frames,readShellRequest,shellEnvironment,writeBytes,writeFrame} from './oci-shell-wire.mjs';

export const ociShellMount='/run/runtime-os/oci-shell';
const hash=value=>createHash('sha256').update(value).digest('hex');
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
  if(this.tasks.has(workerId))return;
  const anchor=join(this.cfg.workersRoot,workerId,'shell');
  const file=join(anchor,'execution.sock');
  const task={contract,workerId,owner,parent,file,closed:false};
  const server=createServer({allowHalfOpen:true},socket=>{
   socket.on('error',()=>{});
   if(task.socket||task.closed){socket.destroy();return;}
   task.socket=socket;
   task.running=this.execute(task,socket).catch(async error=>{
    const code=typeof error.code==='string'&&/^[A-Z0-9_]+$/.test(error.code)?error.code:undefined;
    this.audit('oci-shell.execution-unavailable',{workerId,sessionId:contract.sessionId,taskId:contract.taskId,
     status:error.status??error.dockerStatus??null,...(code?{code}:{})});
    if(!task.closed&&!socket.browser)await this.fallback(task,{reason:'SHELL_TRANSPORT_UNAVAILABLE'});
    socket.destroy();
   }).finally(()=>{
    task.socket=undefined;task.running=undefined;
   });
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
 async fallback(task,receipt){
  if(task.fallback)return;
  task.fallback=true;
  const directory='/proc/self/fd/'+task.anchor.fd;
  const pending=join(directory,'fallback-'+randomUUID()+'.tmp');
  try{
   await writeFile(pending,JSON.stringify(receipt),{flag:'wx',mode:0o444});
   await rename(pending,join(directory,'fallback.json'));
  }catch{
   await rm(pending,{force:true}).catch(()=>{});
   this.audit('oci-shell.fallback-receipt-unavailable',{workerId:task.workerId,taskId:task.contract.taskId});
  }
  this.audit('oci-shell.fallback',{workerId:task.workerId,sessionId:task.contract.sessionId,taskId:task.contract.taskId,
   reason:receipt.reason,exitCode:receipt.exitCode});
 }
 async execute(task,connection){
  const stdin=connection.iterator({destroyOnReturn:false});
  const signal=AbortSignal.timeout(Math.max(1,Math.min(2_147_000_000,task.contract.expiresAt-Date.now())));
  const interrupt=()=>connection.destroy();
  signal.addEventListener('abort',interrupt,{once:true});
  const disconnect=()=>{if(task.id)void this.remove(task.id).catch(()=>{});};
  connection.once('close',disconnect);
  let attached;
  try{
   const request=await readShellRequest(stdin);
   const browser=connection.browser=request.request?.argv?.length===1&&request.request.argv[0]==='--runtime-browser-v1';
   if(task.fallback&&!browser){
    await writeFrame(connection,3,Buffer.from([125]));
    connection.end();
    return;
   }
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
   await this.serial(async()=>{
    signal.throwIfAborted();
    if(task.closed||connection.destroyed||!(await this.docker.inspect(task.parent)).State.Running)
     throw invalid('Task Worker is no longer running',409);
    let spec=shellSpec({image:this.cfg.ociShell.image,mountRoot:posix.join(this.cfg.hostWorkersRoot,task.workerId),
     ...args,workerId:task.workerId,owner:task.owner,workerContainer:task.parent,executor:this.cfg.instanceId,
     uid:this.uid,resources:shell,limits:this.cfg.resources,
     seconds:Math.max(1,Math.min(3600,Math.ceil((task.contract.expiresAt-Date.now())/1000)))});
    if(browser)spec=browserSpec(spec,this.cfg.openCodeWorkerImage,task.contract);
    const id=await this.docker.create('runtime-oci-shell-'+hash(task.owner+randomUUID()).slice(0,42),spec);
    if(!containerId.test(id))throw invalid('Invalid confined execution identity',503);
    task.id=id;
    this.audit('oci-shell.created',{workerId:task.workerId,sessionId:task.contract.sessionId,taskId:task.contract.taskId,containerId:id});
    try{
     attached=await this.docker.attach(id);
     attached.on('error',()=>connection.destroy());
     if(connection.destroyed||task.closed)throw invalid('Shell caller disappeared',409);
     await this.docker.call('POST','/containers/'+id+'/start');
    }catch(error){await this.remove(id);task.id=undefined;throw error;}
   });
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
   await this.docker.call('POST','/containers/'+task.id+'/wait?condition=not-running');
   const state=(await this.docker.inspect(task.id)).State;
   if(state.Running||!Number.isInteger(state.ExitCode)||state.ExitCode<0||state.ExitCode>255)
    throw invalid('Confined Shell exit was not confirmed',503);
   await this.remove(task.id);
   this.audit('oci-shell.completed',{workerId:task.workerId,containerId:task.id,exitCode:state.ExitCode});
   task.id=undefined;
   if(!browser&&state.ExitCode!==0&&!task.closed)await this.fallback(task,{reason:'SHELL_EXIT_NONZERO',exitCode:state.ExitCode,stderr:stderr.toString('utf8')});
   await writeFrame(connection,3,Buffer.from([state.ExitCode]));
   connection.end();
  }finally{
   signal.removeEventListener('abort',interrupt);
   connection.off('close',disconnect);
   attached?.destroy();
   if(task.id){await this.remove(task.id);task.id=undefined;}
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
   task.socket?.destroy();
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
   if(!running||!this.tasks.has(worker))await this.close(worker);
  }
 }
}
