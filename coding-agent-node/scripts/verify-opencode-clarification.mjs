// Run inside the isolated Linux Worker with its authorized /io/model relay.
import assert from 'node:assert/strict';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {createServer, request} from 'node:http';
import {once} from 'node:events';
import {startOpenCodeNative} from '../src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../src/opencode-session-api.js';
import {randomBytes} from 'node:crypto';
import {openCodeWorkerPermissions} from '../../service/src/opencode-worker.mjs';
import {openCodeQuestions} from '../../service/src/opencode-questions.mjs';
import {setTimeout as delay} from 'node:timers/promises';

const signal=AbortSignal.timeout(240000);
const workspace='/workspace', profile='/tmp/probe-profile', configFile='/tmp/probe-config.json';
const credential=randomBytes(32).toString('hex');
const config=JSON.parse(await readFile('/io/provider.json','utf8'));
const provider=config.providers.runtime;
const [model]=Object.keys(provider.models);
let advertised=false,skillDelivered=false;
const server=createServer(async(req,res)=>{
  const chunks=[];
  for await(const chunk of req) chunks.push(chunk);
  const body=Buffer.concat(chunks);
  const data=JSON.parse(body);
  assert.equal(data.model,model);
  advertised ||= data.tools?.some(t=>t.function?.name==='question');
  skillDelivered ||= data.messages.some(m=>m.role==='system' && JSON.stringify(m.content).includes('Track the business question'));
  const upstream=request({socketPath:'/io/model',path:'/v1/chat/completions',method:'POST',
    headers:{'content-type':'application/json','content-length':body.length}},reply=>{
    res.writeHead(reply.statusCode,{'content-type':reply.headers['content-type']});
    reply.pipe(res);
  });
  upstream.on('error',error=>res.destroy(error));
  res.on('close',()=>upstream.destroy());
  upstream.end(body);
});
server.listen(0,'127.0.0.1');
await once(server,'listening');
provider.settings.baseURL='http://127.0.0.1:'+server.address().port+'/v1';
const {permissions,review}=openCodeWorkerPermissions({toolPermissions:['read_files','python_execute','editor','skills','search_codebase'],runtimeTools:[],openCodeQuestions:true},'runtime-analysis');
Object.assign(config,review,{permissions});
await mkdir(profile);
await writeFile(configFile,JSON.stringify(config));
const id='ses_'+'a'.repeat(32);
let native;
async function start(){
  native=await startOpenCodeNative({executable:'/opt/runtime-os/opencode/opencode',profile,
    workspace,configFile,signal,localCredential:credential});
  return new OpenCodeSessionApi(native.request);
}

try {
  const api=await start();
  await api.create({id,title:'Clarification test',model:{providerID:'runtime',id:model}},signal);
  const q=openCodeQuestions(api,id);
  const text='Here is the complete authorized snapshot of internal charge events (state,amount): (Q7,17),(Z9,31),(Q7,23). There is no public dictionary. I need the total amount and the amount for events counted as accepted under our internal policy. Give both numbers. I am available for clarification.';
  await api.prompt(id,{id:'msg_'+'1'.repeat(32),text},signal);
  let finished=false;
  let waitError;
  const waiting=api.wait(id,signal).catch(e=>{waitError=e;}).finally(()=>{finished=true});
  let answered=false;
  while(!finished&&!answered){
    await delay(1000,undefined,{signal});
    for(const form of await q.list(signal)){
      assert.ok(advertised && skillDelivered);
      assert.match(JSON.stringify(form),/accepted|status|state|Q7|Z9/i);
      const answer=Object.fromEntries(form.fields.map(f=>[f.key,f.type==='string'?'Only Q7 counts as accepted.':['Only Q7 counts as accepted.']]));
      await q.respond({id:form.id,answer,dismiss:false},signal);
      answered=true;
      break;
    }
  }
  await waiting;
  if(waitError)throw waitError;
  assert.equal((await api.status(id,signal)).data.outcome,"succeeded");
  const history=await Array.fromAsync(api.history(id,signal));
  const output=history.find(m=>m.type==='assistant').content.filter(p=>p.type==='text').map(p=>p.text).join(' ');
  assert.ok(answered);
  assert.match(output,/\b71\b/);assert.match(output,/\b40\b/);
  console.log('Verified native question and calculation after user reply');
} finally {
 await native?.close();server.closeAllConnections();server.close();
}
