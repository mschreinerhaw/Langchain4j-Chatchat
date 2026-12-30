// Run inside the isolated Linux Worker with its authorized /io/model relay.
import assert from 'node:assert/strict';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {createServer, request} from 'node:http';
import {once} from 'node:events';
import {startOpenCodeNative} from '../src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../src/opencode-session-api.js';

const signal=AbortSignal.timeout(180000);
const workspace='/workspace', profile='/tmp/probe-profile', configFile='/tmp/probe-config.json';
const config=JSON.parse(await readFile('/io/provider.json','utf8'));
const provider=config.providers.runtime;
const [model]=Object.keys(provider.models);
const received=Promise.withResolvers();
signal.addEventListener('abort',()=>received.reject(signal.reason),{once:true});
const observed=[];
const server=createServer(async(req,res)=>{
  const chunks=[];
  for await(const chunk of req) chunks.push(chunk);
  const body=Buffer.concat(chunks);
  const data=JSON.parse(body);
  assert.equal(data.model,model);
  const markers=data.messages.map(m=>({role:m.role,
    revisions:['guide-first-724','guide-updated-819'].filter(key=>JSON.stringify(m.content).includes(key))
  })).filter(m=>m.revisions.length);
  observed.push(markers);
  const upstream=request({socketPath:'/io/model',path:'/v1/chat/completions',method:'POST',
    headers:{'content-type':'application/json','content-length':body.length}},reply=>{
    res.writeHead(reply.statusCode,{'content-type':reply.headers['content-type']});
    reply.pipe(res);
    received.resolve(reply.statusCode);
  });
  upstream.on('error',error=>res.destroy(error));
  res.on('close',()=>upstream.destroy());
  upstream.end(body);
});
server.listen(0,'127.0.0.1');
await once(server,'listening');
provider.settings.baseURL='http://127.0.0.1:'+server.address().port+'/v1';
await mkdir(profile);
await writeFile(configFile,JSON.stringify(config));
const id='ses_'+'a'.repeat(32);
let native;
async function start(){
  native=await startOpenCodeNative({executable:'/opt/runtime-os/opencode/opencode',profile,
    workspace,configFile,signal,localCredential:'a'.repeat(64)});
  return new OpenCodeSessionApi(native.request);
}
try {
  await writeFile(workspace+'/AGENTS.md','Workspace revision guide-first-724',{flag:'wx'});
  let api=await start();
  await api.create({id,title:'Resume test',model:{providerID:'runtime',id:model}},signal);
  const first='msg_'+'1'.repeat(32);
  await api.prompt(id,{id:first,text:'Explain the key differences between CSV and Parquet in detail.'},signal);
  assert.equal(await received.promise,200);
  assert.equal((await api.cancel(id,signal)).interrupted,true);
  await api.wait(id,signal);
  assert.equal((await api.status(id,signal)).data.outcome,'interrupted');
  await native.close();
  await writeFile(workspace+'/AGENTS.md','Workspace revision guide-updated-819');
  api=await start();
  const second='msg_'+'2'.repeat(32);
  await api.prompt(id,{id:second,text:'Reply with the current workspace revision only.'},signal);
  await api.wait(id,signal);
  assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
  const history=await Array.fromAsync(api.history(id,signal));
  for(const key of [first,second]) assert.equal(history.filter(m=>m.id===key).length,1);
  console.log(JSON.stringify(observed));
  assert.deepEqual(observed[0].flatMap(m=>m.revisions),['guide-first-724']);
  assert.deepEqual(observed.at(-1).at(-1).revisions,['guide-updated-819']);
  const final=history.find(m=>m.type==='assistant');
  assert.ok(final.content.some(part=>part.type==='text'&&part.text.includes('guide-updated-819')));
  console.log('Verified real provider response, interruption, restart, instruction refresh and unique user messages.');
} finally {
  await native?.close();
  server.closeAllConnections();
  server.close();
}
