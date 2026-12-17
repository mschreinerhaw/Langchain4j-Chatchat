import assert from 'node:assert/strict';
import {randomUUID,randomBytes,createHash} from 'node:crypto';
import {mkdir,mkdtemp,chown,readFile,rm,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {createConnection} from 'node:net';
import {setTimeout as delay} from 'node:timers/promises';
import {DockerEngine} from '../src/docker-engine.mjs';
import {OciShellExecutor} from '../src/oci-shell-executor.mjs';
import {frames} from '../src/oci-shell-wire.mjs';

// Run only in a trusted test supervisor, outside the Worker and Shell containers.
const root=await mkdtemp(join(process.env.RUNTIME_OCI_SHELL_TEST_ROOT,'soak-'));
const docker=new DockerEngine(process.env.RUNTIME_OCI_SHELL_TEST_DOCKER);
const image=process.env.RUNTIME_OCI_SHELL_TEST_IMAGE;
const cfg={workersRoot:root,hostWorkersRoot:root,instanceId:'soak-'+randomUUID(),
 ociShell:{image,memoryBytes:134217728,nanoCpus:200000000,pidsLimit:32},
 resources:{memoryBytes:536870912,nanoCpus:700000000,pidsLimit:96,cpuSet:''}};
const started=Date.now(), duration=Number(process.argv[2]??3600)*1000;
const count=Number(process.argv[3]??16);
const baseline=process.argv[4]==='baseline';
let tail=Promise.resolve(),calls=0,errors=0,created=0,completed=0;
function serial(action){
 const result=tail.then(action);
 tail=result.catch(()=>{});
 return result;
}
const executor=new OciShellExecutor({docker,cfg,uid:10001,serial,audit(name,data){
 if(name==='oci-shell.created')created++;
 else if(name==='oci-shell.completed')completed++;
 else if(name!=='oci-shell.dispatch')console.error(name,data);
}});
const log=()=>console.log(JSON.stringify({instance:cfg.instanceId,seconds:(Date.now()-started)/1000,calls,created,completed,errors}));
const timer=setInterval(log,30000);
const sweep=setInterval(()=>serial(()=>executor.sweep()).catch(e=>{errors++;console.error(e);}),10000);
async function agent(index){
 const worker=randomUUID(),owner=randomBytes(32).toString('hex');
 const anchor=join(root,worker),workspace=join(anchor,'workspace');
 await mkdir(join(anchor,'shell'),{recursive:true});
 for(const name of ['work','output']){
  await mkdir(join(workspace,name),{recursive:true});
  await chown(join(workspace,name),10001,10001);
 }
 await writeFile(join(workspace,'identity'),owner);
 const files={'report.md':Buffer.from('# '+owner+'\n'),'report.json':Buffer.from(JSON.stringify({owner})),
  'pixel.png':Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=','base64')};
 const parent=await docker.create('probe-'+worker,{Image:image,User:'10001:10001',Entrypoint:['/usr/bin/sleep'],
  Cmd:[String(1800+duration/1000)],HostConfig:{NetworkMode:'none',CapDrop:['ALL'],ReadonlyRootfs:true,Memory:134217728,PidsLimit:16}});
 async function run(command){
  calls++;
  const socket=createConnection({path:join(anchor,'shell','execution.sock'),allowHalfOpen:true});
  socket.setTimeout(90000,()=>socket.destroy(Error('call timeout')));
  socket.end(JSON.stringify({cwd:'/workspace/work',argv:['-c',command],environment:{}})+'\n');
  let exit,diagnostic='';
  for await(const {channel,bytes} of frames(socket)){
   if(channel===3)exit=bytes[0];else diagnostic+=bytes;
  }
  assert.equal(exit,0,diagnostic);
 }
 try{
  await docker.call('POST','/containers/'+parent+'/start');
  await executor.activate({taskId:worker,sessionId:worker,expiresAt:started+duration+1800000},worker,owner,parent);
  const guard='[[ $(<../identity) == '+owner+' && ! -e /var/run/docker.sock && ! -w ../identity && ! -e /workspace/../'+worker+' ]]';
  const write=Object.entries(files).map(([name,data])=>'echo '+data.toString('base64')+' | base64 -d > ../output/'+name).join(' && ');
  const n=baseline?10:index===0?1000:600;
  for(let i=0;i<n;i++)await run(i?guard:guard+' && '+write);
  console.log(JSON.stringify({index,n,elapsed:Date.now()-started}));
  while(Date.now()-started<duration){
   await delay(Math.min(30000,started+duration-Date.now()));
   await run(guard);
  }
  for(const [name,data] of Object.entries(files)){
   const digest=b=>createHash('sha256').update(b).digest('hex');
   assert.equal(digest(await readFile(join(workspace,'output',name))),digest(data));
  }
 }finally{
  try{await serial(()=>executor.close(worker));}
  finally{await docker.call('DELETE','/containers/'+parent+'?force=1');}
  assert.equal((await executor.ownedContainers(worker)).length,0);
 }
}
log();
const results=await Promise.allSettled(Array.from({length:count},(_,i)=>agent(i)));
clearInterval(timer);
clearInterval(sweep);
for(const result of results)if(result.status==='rejected'){errors++;console.error(result.reason);}
log();
assert.equal(errors,0);
assert.equal(calls,completed);
assert.equal(created,baseline?calls:count);
await rm(root,{recursive:true,force:true});
