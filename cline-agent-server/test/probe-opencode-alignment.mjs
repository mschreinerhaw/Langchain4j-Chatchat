// Run on either platform with a pinned OpenCode binary and a loopback provider.
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {restoredAliases} from '../src/opencode-workspace/index.mjs';
import {readOpenCodeTurnText} from '../src/opencode-worker.mjs';
import {createServer} from 'node:http';
import {mkdtemp,mkdir,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';

const executable=resolve(process.argv[2]);
const root=await mkdtemp(join(tmpdir(),'opencode-alignment-'));
const workspace=join(root,'workspace'),profile=join(root,'profile'),configFile=join(root,'opencode.json');
const id='ses_'+'a'.repeat(32);
let step=0;
const pages=[];
const content=Array.from({length:1200},(_,i)=>'row-'+(i+1)).join('\n');
const server=createServer(async(req,res)=>{
 const bytes=[];
 for await(const b of req)bytes.push(b);
 const body=JSON.parse(Buffer.concat(bytes));
 const index=++step;
 if(index===4||index===5)pages.push(body.messages.at(-1).content);
 const name=index===1?'write':index===3||index===4?'read':null;
 const args={path:'/tmp/state.txt',...(index===1?{content}:index===4?{offset:513,limit:600}:{})};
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
 for(const turn of [1,2]){
  const signal=AbortSignal.timeout(30000);
  const native=await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'e'.repeat(64)});
  try{
   const api=new OpenCodeSessionApi(native.request);
   if(turn===1)await api.create({id,title:'Fixture',model:{providerID:'runtime',id:'fixture'}},signal);
   if(turn===2){
    const snapshot=await restoredAliases(api,id,signal);
    assert.deepEqual(snapshot.paths,['/tmp/state.txt']);
    await writeFile(configFile+'.paths',JSON.stringify(snapshot),{flag:'wx'});
   }
   const promptId='msg_'+String(turn).repeat(32);
   await api.prompt(id,{id:promptId,text:'test '+turn},signal);
   await api.wait(id,signal);
   assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
   assert.equal(await readOpenCodeTurnText(api,id,promptId,signal),turn===1?'answer-2':'answer-5');
  }finally{await native.close();}
 }
 assert.equal(step,5);
 assert.match(pages[0],/512: row-512\n.*offset: 513/);
 assert.match(pages[1],/513: row-513\n/);
 assert.match(pages[1],/1112: row-1112\n.*offset: 1113/);
 console.log('Verified native session restart, path ownership, offset pagination and final-only delivery.');
}finally{server.close();await rm(root,{recursive:true,force:true,maxRetries:3});}
