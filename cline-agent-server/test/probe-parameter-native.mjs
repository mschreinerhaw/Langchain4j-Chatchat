/** Linux-only native integration probe. Run with the pinned binary and --network none. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';

import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';

import {fileURLToPath} from 'node:url';

const executable = process.argv[2];
assert(executable);
// Native integration with injected gateway frames; no real model or business data.
import {PassThrough} from 'node:stream';
import {chmod,chown,readFile} from 'node:fs/promises';
import {bindParameters,captureRequest,monitorReply} from '../src/parameter-gateway.mjs';
const id='ses_analysis_probe',root=await mkdtemp('/tmp/param-native-');
const workspace='/workspace',profile=join(root,'opencode'),configFile=join(root,'opencode-worker.json');
const draftDir=join(root,'section-store');
const channel=bindParameters(configFile,id,4096,'assist');
const receipts=[];
const server=createServer(async(req,res)=>{
 const input=new PassThrough();
 input.url='/model/v1/chat/completions';input.headers=req.headers;
 const wait=new Promise((resolve,reject)=>{
  if(!captureRequest(input,req.headers['x-runtime-parameter-channel'],ctx=>({end:b=>resolve([ctx,JSON.parse(b)])})))reject(Error('no channel'));
 });
 req.pipe(input);
 const [ctx,body]=await wait;
 const rows=body.messages.filter(m=>m.role==='tool');
 const n=rows.length;
 if(n)receipts.push(rows.at(-1).content);
 const name=n<2?'write':n<4?'runtime_python_execute':n===4?'read':n<7?'edit':'write';
 const ref=body.tools.find(t=>t.function.name===name)?.function.description.match(/@@resume:[a-f0-9]{32}:/)?.[0];
 const args=[
  '{"path":"work/demo.md","content":"hello ',
  JSON.stringify({path:'work/demo.md',content:ref+'world'}),
  '{"source":"print(40',
  JSON.stringify({source:ref+'+2)'}),
  JSON.stringify({path:'work/demo.md'}),
  '{"path":"work/demo.md","oldString":"world","newString":"a',
  JSON.stringify({path:'work/demo.md',oldString:'world',newString:ref+'gain'}),
  '{}','{}'
 ][n];
 console.log('turn',n,name,Boolean(ref));
 if(n===1||n===3||n===6)assert.ok(ref);
 if(n===8||n===9)assert.match(body.tools.find(t=>t.function.name==='write').function.description,/EMPTY_OBJECT/);
 const delta=args?{role:'assistant',tool_calls:[{index:0,id:'call_probe_'+n,type:'function',function:{name,arguments:args}}]}:{role:'assistant',content:'Done'};
 const frame=(delta,finish_reason=null)=>'data: '+JSON.stringify({id:'probe',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]})+'\n\n';
 const reply=new PassThrough();reply.headers={'content-type':'text/event-stream'};reply.statusCode=200;
 res.writeHead(200,reply.headers);
 monitorReply(ctx,reply);
 reply.pipe(res);
 reply.end(frame(delta)+frame({},n===0||n===2||n===5?'length':args?'tool_calls':'stop')+'data: [DONE]\n\n');
});
try {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  await chmod(root,0o711);
  await mkdir(profile);await chown(profile,10001,10001);
  await mkdir(draftDir);await chown(draftDir,10001,10001);
  await writeFile(configFile+'.progress',JSON.stringify({id,parameterMode:'assist',parameterChannel:channel.key,draftDir}),{mode:0o444});
  const local=(name,...args)=>({type:'local',command:[process.execPath,
    fileURLToPath(new URL('../src/opencode-'+name+'.mjs',import.meta.url)),...args],cwd:workspace,
    codemode:false,protocol:'legacy'});
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:4096}}}}},
    mcp:{servers:{runtime_python:local('python','--create-source','--output-tokens','4096'),
      runtime_browser:local('browser','--output-tokens','4096','--work-scripts')}},
    plugins:[new URL('../src/opencode-analysis/',import.meta.url).href,new URL('../src/opencode-workspace/',import.meta.url).href],
    shell:'/bin/sh',permissions:['*','edit','read','runtime_python_execute','runtime_browser_chunk'].map(action=>({action,resource:'*',effect:action==='*'?'deny':'allow'}))
  }));
  await chmod(configFile,0o444);const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,uid:10001,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);

    await api.create({id,title:'Probe',model:{id:'fixture',providerID:'fixture'}},signal);
    await api.prompt(id,{id:'msg_analysis_probe',text:'Synthetic probe'},signal);
    await api.wait(id,signal);
    assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
    assert.equal(receipts.length,9);
    assert.match(receipts[0],/output token limit/);
    assert.match(receipts[2],/output token limit/);
    assert.equal(await readFile('/workspace/work/demo.md','utf8'),'hello again');
    assert.match(receipts[3],/42/);
    assert.match(receipts[4],/hello world/);
    console.log('PASS native write, Python, edit and empty argument feedback');
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
