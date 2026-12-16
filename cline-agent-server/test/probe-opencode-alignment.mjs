// Run on either platform with a pinned OpenCode binary and a loopback provider.
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {restoredAliases} from '../src/opencode-workspace/index.mjs';
import {readOpenCodeTurnText} from '../src/opencode-worker.mjs';
import {codingDeliveryInventory,discoverCodingDelivery} from '../src/coding-delivery.mjs';
import {backupStoppedOpenCodeDatabase} from '../src/native-coding-recovery.mjs';
import {channel} from 'node:diagnostics_channel';
import {createServer} from 'node:http';
import {mkdtemp,mkdir,writeFile,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';

const executable=resolve(process.argv[2]);
const interrupt=process.argv.includes('--interrupt');
if(interrupt)assert.equal(process.platform,'linux');
let worker;
const capture=event=>{worker=event.process;};
const root=await mkdtemp(join(tmpdir(),'opencode-alignment-'));
const workspace=join(root,'workspace'),profile=join(root,'profile'),configFile=join(root,'opencode.json');
const id='ses_'+'a'.repeat(32);
let step=0;
const pages=[];
const report='/output/report/分析结果.md';
const draft='# Report\n\nRevision A\n';
const content=Array.from({length:1200},(_,i)=>'row-'+(i+1)).join('\n');
const server=createServer(async(req,res)=>{
 const bytes=[];
 for await(const b of req)bytes.push(b);
 const body=JSON.parse(Buffer.concat(bytes));
 const index=++step;
 if(interrupt&&index===6){
  // The tool completed, but the model has not returned its final response.
  assert.equal(worker.spawnfile,executable);
  assert.equal(worker.spawnargs[1],'serve');
  assert.equal(worker.kill('SIGKILL'),true);
  return;
 }
 if(index===4||index===5)pages.push(body.messages.at(-1).content);
 const name=({1:'write',3:'read',4:'read',5:'write',7:'read',8:'edit'})[index];
 const args=index>=5?{path:report,...(index===5?{content:draft}:index===8?{oldString:'Revision A',newString:'Revision B'}:{})}
  :{path:'/tmp/state.txt',...(index===1?{content}:index===4?{offset:513,limit:600}:{})};
 const frame=(delta,finish_reason=null)=>'data: '+JSON.stringify({object:'chat.completion.chunk',model:'fixture',created:1,id:'fixture',
  choices:[{index:0,finish_reason,delta}]})+'\n\n';
 res.writeHead(200,{'content-type':'text/event-stream'});
 res.end(frame({role:'assistant',content:name?'progress-'+index:'answer-'+index})+
  (name?frame({tool_calls:[{index:0,id:'call_'+index,type:'function',function:{name,arguments:JSON.stringify(args)}}]}):'')+
  frame({},name?'tool_calls':'stop')+'data: [DONE]\n\n');
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
try{
 await mkdir(workspace);await mkdir(profile);
 await writeFile(configFile,JSON.stringify({plugins:[new URL('../src/opencode-workspace/',import.meta.url).href],providers:{runtime:{name:'Runtime',env:['RUNTIME_OPENCODE_LOCAL'],
  package:'@opencode/ai/providers/openai-compatible',settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
  models:{fixture:{limit:{context:32768,output:4096}}}}},
  permissions:[{action:'*',resource:'*',effect:'deny'},...['read','edit'].map(action=>({action,resource:'*',effect:'allow'}))]}));
 for(const turn of [1,2,3]){
  // The production scanner requires Linux /proc/self/fd for safe file opens.
  const baseline=process.platform==='linux'?await codingDeliveryInventory(workspace,['REPORT']):undefined;
  const signal=AbortSignal.timeout(30000);
  const recovering=interrupt&&turn===3;
  const home=recovering?join(root,'recovered'):profile;
  if(recovering){
   const db=join(home,'data/opencode');
   await mkdir(db,{recursive:true});
   await backupStoppedOpenCodeDatabase(profile,join(db,'opencode.db'),256*1024*1024);
  }
  if(interrupt&&turn===2)channel('child_process').subscribe(capture);
  const native=await startOpenCodeNative({executable,workspace,profile:home,configFile,signal,localCredential:'e'.repeat(64)})
   .finally(()=>channel('child_process').unsubscribe(capture));
  try{
   const api=new OpenCodeSessionApi(native.request);
   if(turn===1)await api.create({id,title:'Fixture',model:{providerID:'runtime',id:'fixture'}},signal);
   if(turn>1){
    if(recovering){
     await api.cancel(id,signal);
     await api.wait(id,signal);
    }
    const snapshot=await restoredAliases(api,id,signal);
    assert.deepEqual(snapshot.paths,turn===2?['/tmp/state.txt']:[report,'/tmp/state.txt']);
    await writeFile(configFile+'.paths',JSON.stringify(snapshot));
   }
   const promptId='msg_'+String(turn).repeat(32);
   await api.prompt(id,{id:promptId,text:'test '+turn},signal);
   if(interrupt&&turn===2){
    await assert.rejects(api.wait(id,signal));
    assert.equal(worker.signalCode??(await new Promise(resolve=>worker.once('exit',(_,s)=>resolve(s)))),'SIGKILL');
    assert.equal((await readFile(join(workspace,report.slice(1)),'utf8')).trim(),draft.trim());
    continue;
   }
   await api.wait(id,signal);
   assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
   assert.equal(await readOpenCodeTurnText(api,id,promptId,signal),'answer-'+[0,2,6,9][turn]);
   if(turn>1){
    if(baseline)assert.deepEqual(await discoverCodingDelivery(workspace,['REPORT'],baseline),
     [{path:report.slice(1),type:'REPORT'}]);
    assert.equal((await readFile(join(workspace,report.slice(1)),'utf8')).trim(),(turn===2?draft:draft.replace('Revision A','Revision B')).trim());
   }
  }finally{await native.close();}
 }
 assert.equal(step,9);
 assert.match(pages[0],/1200: row-1200\b/);
 assert.doesNotMatch(pages[0],/offset: 513/);
 assert.match(pages[1],/513: row-513\n/);
 assert.match(pages[1],/1112: row-1112\n.*offset: 1113/);
 console.log('Verified three native turns, two restarts, pagination and revised report contents.',
  interrupt?'Recovered from forced exit using the stopped SQLite checkpoint.':'',
  process.platform==='linux'?'Linux delivery scan passed.':'Linux-only delivery scan skipped.');
}finally{server.close();await rm(root,{recursive:true,force:true,maxRetries:3});}
