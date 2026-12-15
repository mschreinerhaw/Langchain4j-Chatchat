// Linux, pinned OpenCode binary and loopback fixture only. No provider credentials.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdtemp,mkdir,readFile,writeFile,rm} from 'node:fs/promises';
import {join} from 'node:path';
import {once} from 'node:events';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {applyRuntimeReasoning} from '../src/runtime-model.mjs';

const root=await mkdtemp('/tmp/length-');
const profile=join(root,'profile'),workspace=join(root,'workspace'),configFile=join(root,'opencode.json');
const path='work/state.txt',content='data-'.repeat(200);
const observations=[];
const server=createServer(async(req,res)=>{
 const chunks=[];
 for await(const chunk of req)chunks.push(chunk);
 const body=JSON.parse(Buffer.concat(chunks));
 applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',req.headers);
 const write=body.tools.find(t=>t.function.name==='write');
 const step=observations.push({limit:write.function.parameters.properties.content.maxLength,
  receipt:body.messages.at(-1).content});
 const name=step<=2?'write':step<=4?'read':undefined;
 const args=step===1?'{"path":"work/state.txt","content":"'+('abc'.repeat(3000))
  :JSON.stringify(name==='write'?{path,content}:{path});
 const start=name?{role:'assistant',tool_calls:[{index:0,id:'call_'+step,type:'function',function:{name,arguments:args}}]}
  :{role:'assistant',content:'OK'};
 const usage={prompt_tokens:100,completion_tokens:step===1?4096:35,total_tokens:step===1?4196:135};
 res.writeHead(200,{'Content-Type':'text/event-stream'});
 for(const [delta,finish_reason] of [[start,null],[{},step===1?'length':name?'tool_calls':'stop']]){
  const packet={id:'fixture',object:'chat.completion.chunk',created:1,model:'test',
   choices:[{index:0,delta,finish_reason}],...(finish_reason?{usage}:{})};
  res.write('data: '+JSON.stringify(packet)+'\n\n');
 }
 res.end('data: [DONE]\n\n');
});
let native;
try{
 server.listen(0,'127.0.0.1');
 await once(server,'listening');
 await mkdir(workspace);await mkdir(profile);
 await writeFile(configFile,JSON.stringify({providers:{runtime:{name:'Runtime',env:['RUNTIME_OPENCODE_LOCAL'],
  package:'@opencode/ai/providers/openai-compatible',settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
  models:{test:{limit:{context:16384,output:4096}}}}}}));
 const signal=AbortSignal.timeout(30000);
 native=await startOpenCodeNative({executable:'/opt/runtime-os/opencode/opencode',workspace,profile,configFile,
  signal,localCredential:'a'.repeat(64)});
 const api=new OpenCodeSessionApi(native.request);
 const id='ses_'+'a'.repeat(32);
 await api.create({id,title:'Probe',model:{providerID:'runtime',id:'test'}},signal);
 await api.prompt(id,{id:'msg_'+'1'.repeat(32),text:'test'},signal);
 await api.wait(id,signal);
 assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
 assert.deepEqual(observations.map(o=>o.limit),[3072,1536,1536,1536,1536]);
 assert.match(observations[1].receipt,/tool.input-incomplete/);
 assert.match(observations[2].receipt,/Created file/);
 assert.ok(observations[3].receipt.includes(content));
 assert.equal(observations[4].receipt,'[Same result as tool call call_3]');
 assert.equal(await readFile(join(workspace,path),'utf8'),content);
 console.log('Verified incomplete call, reduced section limit, completed write and duplicate read receipt.');
}finally{
 await native?.close();
 server.close();
 await rm(root,{recursive:true,force:true});
}
