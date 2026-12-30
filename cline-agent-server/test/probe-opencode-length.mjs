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
const parallel=process.argv.includes('--parallel');
const complete=process.argv.includes('--complete-length');
const server=createServer(async(req,res)=>{
 const chunks=[];
 for await(const chunk of req)chunks.push(chunk);
 const body=JSON.parse(Buffer.concat(chunks));
 applyRuntimeReasoning(body,{maxTokens:4096},false,'OPENCODE',req.headers);
 const write=body.tools.find(t=>t.function.name==='write');
 const step=observations.push({limit:write.function.parameters.properties.content.maxLength,
  receipt:body.messages.at(-1).content,messages:body.messages});
 const name=step<=2?'write':step<=4?'read':undefined;
 const args=step===1&&complete?JSON.stringify({path:'work/forbidden.txt',content:'must never run'})
  :step===1?'{"path":"work/state.txt","content":"'+('abc'.repeat(3000))
  :JSON.stringify(name==='write'?{path,content}:{path});
 const call=(id,name,args)=>({index:0,id,type:'function',function:{name,arguments:args}});
 const start=name?{role:'assistant',tool_calls:[call('call_'+step,name,args)]}
  :{role:'assistant',content:'OK'};
 const usage={prompt_tokens:100,completion_tokens:step===1?4096:35,total_tokens:step===1?4196:135};
 res.writeHead(200,{'Content-Type':'text/event-stream'});
 // Some OpenAI-compatible servers reuse index zero for distinct tool IDs.
 const chunksOut=parallel?(step===1?[
  [{role:'assistant',tool_calls:[call('call_a','read',JSON.stringify({path:'work/a.txt'}))]},null],
  [{tool_calls:[call('call_b','read',JSON.stringify({path:'work/b.txt'}))]},null],
  [{},'tool_calls']]:[[{role:'assistant',content:'OK'},null],[{},'stop']])
  :[[start,null],[{},step===1?'length':name?'tool_calls':'stop']];
 for(const [delta,finish_reason] of chunksOut){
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
 if(parallel){
  await mkdir(join(workspace,'work'),{recursive:true});
  for(const key of ['a','b'])await writeFile(join(workspace,'work',key+'.txt'),'receipt_'+key);
 }
 const signal=AbortSignal.timeout(30000);
 native=await startOpenCodeNative({executable:'/opt/runtime-os/opencode/opencode',workspace,profile,configFile,
  signal,localCredential:'a'.repeat(64)});
 const api=new OpenCodeSessionApi(native.request);
 const id='ses_'+'a'.repeat(32);
 await api.create({id,title:'Probe',model:{providerID:'runtime',id:'test'}},signal);
 await api.prompt(id,{id:'msg_'+'1'.repeat(32),text:'test'},signal);
 await api.wait(id,signal);
 assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
 if(parallel){
  assert.equal(observations.length,2);
  const history=observations[1].messages;
  const replies=history.filter(m=>m.role==='tool');
  const calls=history.filter(m=>m.role==='assistant').flatMap(m=>m.tool_calls??[]);
  assert.equal(calls.length,2);
  assert.equal(replies.length,2);
  for(const key of ['a','b']){
   const id='call_'+key;
   assert.equal(JSON.parse(calls.find(c=>c.id===id).function.arguments).path,'work/'+key+'.txt');
   assert.ok(JSON.stringify(replies.find(r=>r.tool_call_id===id)?.content)?.includes('receipt_'+key));
  }
  console.log('Verified separate tool IDs, arguments and replies for reused streaming index.');
 }else{
  await assert.rejects(readFile(join(workspace,'work/forbidden.txt')),{code:'ENOENT'});
  assert.deepEqual(observations.map(o=>o.limit),Array(5).fill(undefined));
  assert.match(observations[1].receipt,/tool.input-incomplete/);
  assert.match(observations[2].receipt,/Created file/);
  assert.ok(observations[3].receipt.includes(content));
  assert.equal(observations[4].receipt,observations[3].receipt);
  assert.equal(await readFile(join(workspace,path),'utf8'),content);
  console.log('Verified native handling of incomplete calls, unmodified write schema and repeated reads.');
 }
}finally{
 await native?.close();
 server.close();
 await rm(root,{recursive:true,force:true});
}
