/** Linux-only native integration probe. Run with the pinned binary and --network none. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';

const executable = process.argv[2];
assert(executable);

const {permissions,profiles}=openCodeWorkerPermissions({
  toolPermissions:['skills','read_files','python_execute'],runtimeTools:['document_search']
},'runtime-analysis');
const calls=['opencode:///api/skill','opencode:///api/session',
  'opencode:///api/skill?location%5Bdirectory%5D=%2Ftmp','https://example.org/'].map(url=>
    ['execute',{code:'const r=await fetch('+JSON.stringify(url)+');console.log("HTTP",r.status)'}]);
const root = await mkdtemp(join(tmpdir(),'api-probe-'));
const workspace = join(root,'workspace'), profile = join(root,'profile'), configFile = join(root,'config.json');
let receipts = [];
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  const body = JSON.parse(Buffer.concat(bytes));
  receipts = body.messages.filter(m=>m.role==='tool').map(m=>m.content);
  const index = receipts.length;
  const call = calls[index];
  const delta = call ? {role:'assistant',tool_calls:[{index:0,id:'call_probe_'+index,type:'function',
    function:{name:call[0],arguments:JSON.stringify(call[1])}}]} : {role:'assistant',content:'Done'};
  const chunk = (delta,finish_reason=null) => 'data: '+JSON.stringify({
    id:'probe',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]
  })+'\n\n';
  res.writeHead(200,{'content-type':'text/event-stream'});
  res.end(chunk(delta)+chunk({},call?'tool_calls':'stop')+'data: [DONE]\n\n');
});
try {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  await mkdir(profile);
  await mkdir(workspace);
  await writeFile(configFile,JSON.stringify({permissions,agents:profiles,default_agent:'runtime-analysis',
    providers:{runtime:{name:'Runtime',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:32768,output:4096}}}}}}));
  const signal=AbortSignal.timeout(45000);
  const native=await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api=new OpenCodeSessionApi(native.request);
    const id='ses_'+'a'.repeat(32);
    await api.create({id,title:'Permissions',model:{providerID:'runtime',id:'fixture'}},signal);
    await api.prompt(id,{id:'msg_'+'1'.repeat(32),text:'test'},signal);
    await api.wait(id,signal);
    console.log(receipts);
    assert.equal(receipts.length,calls.length);
    assert.match(receipts[0],/HTTP 200/);
    for(const [i,action] of ['opencode_api','external_directory','webfetch'].entries()){
      assert.match(receipts[i+1],new RegExp('Permission denied.*'+action,'i'));
    }
  } finally {await native.close();}
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
