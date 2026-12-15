import assert from 'node:assert/strict';
import {mkdir,mkdtemp,chmod,chown,open,readFile,rm,writeFile} from 'node:fs/promises';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {test} from 'node:test';
import {DockerEngine} from '../src/docker-engine.mjs';
import {frames} from '../src/oci-shell-wire.mjs';
import {browserSpec,OciShellExecutor,shellReservation,shellSpec} from '../src/oci-shell-executor.mjs';

const workerId='1137169e-c223-4e30-a6d3-da77136406df';
const owner='a'.repeat(64);
const workerContainer='b'.repeat(64);
const policy={image:'sha256:'+'c'.repeat(64),memoryBytes:128*1024*1024,nanoCpus:200_000_000,pidsLimit:32};
const resources={memoryBytes:512*1024*1024,nanoCpus:700_000_000,pidsLimit:96,cpuSet:''};
test('OCI Shell reserves resources out of the original task allocation',()=>{
 const reserved=shellReservation(policy,resources);
 for(const key of ['memoryBytes','nanoCpus','pidsLimit'])assert.equal(reserved.shell[key]+reserved.worker[key],resources[key]);
 assert.throws(()=>shellReservation({...policy,memoryBytes:resources.memoryBytes},resources),{status:503});
});
test('OCI Shell mounts one task and no native service credentials',()=>{
 const spec=shellSpec({image:policy.image,mountRoot:'/candidate/'+workerId,workerId,workerContainer,owner,
  cwd:'/workspace/work',argv:['-c','printf "hello world"'],environment:{LANG:'C.UTF-8'},uid:10001,
  executor:'test',resources:shellReservation(policy,resources).shell,limits:resources});
 assert.equal(spec.User,'10001:10001');
 assert.equal(spec.HostConfig.NetworkMode,'none');
 assert.equal(spec.HostConfig.ReadonlyRootfs,true);
 assert.deepEqual(spec.HostConfig.CapDrop,['ALL']);
 assert.deepEqual(spec.HostConfig.SecurityOpt,['no-new-privileges']);
 assert.deepEqual(spec.HostConfig.Mounts.map(({Target,ReadOnly})=>[Target,ReadOnly]),
  [['/workspace',true],['/workspace/work',false],['/workspace/output',false]]);
 assert.equal(spec.HostConfig.Memory,spec.HostConfig.MemorySwap);
 assert.deepEqual(spec.Cmd,['-c','printf "hello world"']);
 assert.equal(spec.Entrypoint[1],'-i');
});

const dockerProbe=process.env.RUNTIME_OCI_SHELL_TEST_ROOT;
const browserGrant={engineType:'OPENCODE',openCodeOciShell:true,toolPermissions:['python_execute','read_files','editor']};
test('browser accepts no caller mounts, command or environment and requires the full grant',()=>{
 const base=shellSpec({image:policy.image,mountRoot:'/test',cwd:'/workspace',argv:['caller'],environment:{HOME:'/workspace'},
  workerId,owner,workerContainer,executor:'test',uid:10001,resources:policy,limits:resources});
 const spec=browserSpec(base,policy.image,browserGrant);
 assert.deepEqual(spec.HostConfig.Mounts,[]);
 assert.equal(spec.HostConfig.NetworkMode,'none');
 assert.deepEqual(spec.Cmd,[]);
 assert.deepEqual(spec.Env,[]);
 assert.equal(spec.Entrypoint.some(x=>x.includes('/workspace')),false);
 for(const key of Object.keys(browserGrant))assert.throws(()=>browserSpec(base,policy.image,{...browserGrant,[key]:undefined}));
});
test('actual Docker argv, stdin, stdout, stderr, exit, mount guards and cancel', {skip:!dockerProbe,timeout:65000},async()=>{
 const image=process.env.RUNTIME_OCI_SHELL_TEST_IMAGE;
 const root=await mkdtemp(join(dockerProbe,'oci-test-'));
 const worker=join(root,workerId);
 const workspace=join(worker,'workspace');
 await mkdir(join(workspace,'work'),{recursive:true});
 await mkdir(join(workspace,'input'));
 await mkdir(join(workspace,'output'));
 await mkdir(join(worker,'shell'));
 await chmod(root,0o755);await chmod(worker,0o755);await chmod(workspace,0o755);
 for(const name of ['work','output'])await chown(join(workspace,name),10001,10001);
 await writeFile(join(workspace,'input','fixture.txt'),'authorized\n');
 const docker=new DockerEngine(process.env.RUNTIME_OCI_SHELL_TEST_DOCKER??'/var/run/docker.sock');
 const executor='oci-test-'+root.split('/').at(-1);
 const cfg={workersRoot:root,hostWorkersRoot:root,instanceId:executor,resources,ociShell:{...policy,image}};
 let parent,exitAudit;
 const supervisor=new OciShellExecutor({docker,cfg,uid:10001,serial:action=>action(),
  audit:(name,data)=>{if(name==='oci-shell.completed')exitAudit=data;}});
 async function connect(command,options={}){
  const directory=await open(join(worker,'shell'),'r');
  const socket=createConnection({path:'/proc/self/fd/'+directory.fd+'/execution.sock',allowHalfOpen:true});
  socket.on('error',()=>{});
  try{await once(socket,'connect');}
  finally{await directory.close();}
  socket.write(JSON.stringify({argv:options.browser?['--runtime-browser-v1']:['-c',command],cwd:'/workspace/work',
   environment:options.env??{TERM:'xterm-fixture'}})+'\n');
  if(options.stdin!==undefined)socket.end(options.stdin);
  return socket;
 }
 try{
  parent=await docker.create(executor,{Image:image,User:'10001:10001',Entrypoint:['node'],
   Cmd:['-e','setInterval(()=>{},1000)'],HostConfig:{NetworkMode:'none',ReadonlyRootfs:true,CapDrop:['ALL']}});
  await docker.call('POST','/containers/'+parent+'/start');
  await supervisor.activate({...browserGrant,taskId:'test-task',sessionId:'test-session',expiresAt:Date.now()+45000},workerId,owner,parent);
  if(process.env.RUNTIME_BROWSER_TEST_IMAGE){
   cfg.openCodeWorkerImage=process.env.RUNTIME_BROWSER_TEST_IMAGE;
   cfg.resources={...resources,memoryBytes:1024**3,pidsLimit:160};
   Object.assign(cfg.ociShell,{memoryBytes:512*1024**2,pidsLimit:64,nanoCpus:500000000});
   for(const broken of [true,false]){
    const files={'work/app.html':'<input id="x"><button id="add">Add</button><p id="total"></p><script src="a.js"></script>',
     'work/a.js':'add.onclick=()=>{'+(broken?'console.error("bad state");throw Error("missing price")':'total.textContent=Number(x.value)+2')+'}'};
    const steps=[{action:'fill',selector:'#x',value:'3'},{action:'click',selector:'#add'},{action:'text',selector:'#total',value:'5'}];
    const socket=await connect('',{browser:true,stdin:JSON.stringify({path:'work/app.html',files,steps})});
    const data=[];
    for await(const {channel,bytes} of frames(socket)){
     if(channel===1)data.push(bytes);
     if(channel===3)assert.equal(bytes[0],0);
    }
    const receipt=JSON.parse(Buffer.concat(data));
    assert.equal(receipt.status,broken?'FAILED':'PASSED',JSON.stringify(receipt.errors));
    if(broken)assert.match(receipt.errors.join(' '),/bad state.*missing price/);
    else assert.equal(receipt.results.at(-1).actual,'5');
    assert.ok(receipt.data.startsWith('iVBORw0KGgo'));
    assert.equal((await supervisor.ownedContainers(workerId)).length,0);
   }
  }
  const command='read -r line; printf "%s:%s:%s" "$PWD" "$line" "$TERM"; printf "stderr" >&2; '+
   'test -z "$RUNTIME_OPENCODE_LOCAL" && test ! -e /var/run/docker.sock && '+
   'test "$(cat /workspace/input/fixture.txt)" = authorized && '+
   'test ! -w /workspace/input && printf yes > /workspace/output/proof.txt && exit 7';
  const io=await connect(command,{stdin:'stdin fixture\n'});
  const outputs={1:[],2:[],3:[]};
  for await(const {channel,bytes} of frames(io))outputs[channel].push(bytes);
  assert.equal(Buffer.concat(outputs[1]).toString(),'/workspace/work:stdin fixture:xterm-fixture');
  assert.equal(Buffer.concat(outputs[2]).toString(),'stderr');
  assert.deepEqual([...Buffer.concat(outputs[3])],[7]);
  assert.equal(exitAudit.exitCode,7);
  assert.equal((await supervisor.ownedContainers(workerId)).length,0);
  const fallbackPath=join(worker,'shell','fallback.json');
  assert.deepEqual(JSON.parse(await readFile(fallbackPath,'utf8')),{reason:'SHELL_EXIT_NONZERO',exitCode:7,stderr:'stderr'});
  const skipped=await connect('printf must-not-run',{stdin:''});
  const blocked=[];
  for await(const frame of frames(skipped))blocked.push([frame.channel,...frame.bytes]);
  assert.deepEqual(blocked,[[3,125]]);
  assert.equal((await supervisor.ownedContainers(workerId)).length,0);
  await supervisor.close(workerId);
  await rm(fallbackPath);
  await supervisor.activate({taskId:'cancel-test',sessionId:'cancel-session',expiresAt:Date.now()+45000},workerId,owner,parent);
  const aborted=await connect('sleep 60');
  let containers=[];
  for(let i=0;i<50&&containers.length===0;i++){containers=await supervisor.ownedContainers(workerId);if(!containers.length)await delay(100);}
  assert.equal(containers.length,1);
  aborted.destroy();
  await supervisor.close(workerId);
  assert.equal((await supervisor.ownedContainers(workerId)).length,0);

  await supervisor.activate({taskId:'test-task',sessionId:'test-session',expiresAt:Date.now()+45000},workerId,owner,parent);
  const interrupted=await connect('sleep 60');
  containers=[];
  for(let i=0;i<50;i++){
   containers=(await supervisor.ownedContainers(workerId)).filter(c=>c.State==='running');
   if(containers.length)break;
   await delay(100);
  }
  assert.equal(containers.length,1);
  await docker.call('POST','/containers/'+parent+'/kill?signal=SIGKILL');
  await supervisor.sweep();
  assert.equal((await supervisor.ownedContainers(workerId)).length,0);
  interrupted.destroy();
 }finally{
  await supervisor.close(workerId);
  if(parent)await docker.call('DELETE','/containers/'+parent+'?force=1');
  await rm(root,{recursive:true,force:true});
 }
});
