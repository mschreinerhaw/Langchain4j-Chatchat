import http from 'node:http';
export class DockerEngine {
 constructor(socketPath='/var/run/docker.sock'){this.socketPath=socketPath;}
 call(method,path,body){return new Promise((resolve,reject)=>{
  const req=http.request({socketPath:this.socketPath,path:'/v1.45'+path,method,headers:body?{'content-type':'application/json'}:{}},res=>{
   const chunks=[];res.on('data',b=>chunks.push(b));res.on('end',()=>{
    const text=Buffer.concat(chunks).toString();let value;try{value=JSON.parse(text);}catch{value=text;}
    if(res.statusCode>=400)reject(Object.assign(Error('Docker '+method+' '+path+' failed ('+res.statusCode+')'),{dockerStatus:res.statusCode,dockerMessage:value?.message}));else resolve(value);
   });res.on('error',reject);
  });req.setTimeout(30000,()=>req.destroy(Error('Docker control deadline')));req.on('error',reject);req.end(body?JSON.stringify(body):undefined);
 });}
 attach(id,exec=false){return new Promise((resolve,reject)=>{
  if(!/^[a-f0-9]{64}$/.test(id)){reject(Error('Invalid confined execution identity'));return;}
  const body=exec?JSON.stringify({Detach:false,Tty:false}):'';
  const req=http.request({socketPath:this.socketPath,method:'POST',
   path:exec?'/v1.45/exec/'+id+'/start':'/v1.45/containers/'+id+'/attach?stream=1&stdin=1&stdout=1&stderr=1',
   headers:{Connection:'Upgrade',Upgrade:'tcp','Content-Length':Buffer.byteLength(body),'Content-Type':'application/json'}});
  req.once('upgrade',(res,socket,head)=>{
   socket.setTimeout(0);
   if(head.length)socket.unshift(head);
   resolve(socket);
  });
  req.once('response',res=>{let detail='';
   res.on('data',chunk=>{detail=(detail+chunk).slice(-2048);});
   res.once('error',reject);
   res.once('end',()=>reject(Object.assign(Error('Docker did not establish a confined stream'),
    {dockerStatus:res.statusCode,dockerMessage:detail})));});
  req.once('error',reject);
  req.setTimeout(10000,()=>req.destroy(Error('Docker attach deadline')));
  req.end(body);
 });}
 async create(name,options){return (await this.call('POST','/containers/create?name='+encodeURIComponent(name),options)).Id;}
 inspect(id){return this.call('GET','/containers/'+id+'/json');}
 async stop(id){try{await this.call('POST','/containers/'+id+'/stop?t=8');}catch(e){if(e.dockerStatus!==304)throw e;}const info=await this.inspect(id);if(info.State.Running)throw Error('Container stop not confirmed');return {containerId:id,running:false,exitCode:info.State.ExitCode,finishedAt:info.State.FinishedAt};}
}
export function workerBind(source, target, readOnly = false) {
 return {Type:'bind',Source:source,Target:target,ReadOnly:readOnly,BindOptions:{CreateMountpoint:false}};
}
export function workerContainerSpec({image,root,workerId,sessionId,tenantId,memoryBytes,cpuSet}){
 return {Image:image,User:'1000:1000',WorkingDir:'/opt/runtime-os/coding-node/service',Cmd:['node','/opt/runtime-os/coding-node/service/src/isolated-worker.mjs'],Env:['CLINE_SERVER_CONFIG=/run/runtime-os/coding-node/config.json','HOME=/home/cline','PATH=/usr/local/bin:/usr/bin:/bin'],Labels:{'cline.p3':'stage1','cline.workerId':workerId,'cline.sessionId':sessionId,'cline.tenantId':tenantId},Healthcheck:{Test:['NONE']},
  HostConfig:{NetworkMode:'none',ReadonlyRootfs:true,CapDrop:['ALL'],SecurityOpt:['no-new-privileges'],Memory:memoryBytes,NanoCpus:2000000000,CpusetCpus:cpuSet,PidsLimit:256,RestartPolicy:{Name:'no'},Tmpfs:{'/tmp':'rw,nosuid,nodev,size=128m,mode=1777'},Mounts:[
   workerBind(root+'/workspace','/workspace'),
   workerBind(root+'/state','/var/lib/runtime-os/coding-node'),
   workerBind(root+'/bridge','/run/runtime-os/coding-node/bridge'),
   workerBind(root+'/config.json','/run/runtime-os/coding-node/config.json',true)
  ]}};
}
