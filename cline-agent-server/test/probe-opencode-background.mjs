/** Real OpenCode process, local deterministic provider. No external network. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile, mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {openCodeWorkerPermissions,runOpenCodeTurn} from '../src/opencode-worker.mjs';

const executable = process.argv[2];
const root = await mkdtemp(join(tmpdir(),'shell-probe-'));
const workspace = join(root,'workspace'), profile = join(root,'profile'), configFile = join(root,'config.json');
const id = 'ses_shell_probe', prompt = 'msg_root_probe';
let calls = 0;
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  const body = JSON.parse(Buffer.concat(bytes));
  calls++;
  const result = body.messages.some(m=>m.role==='user' && m.content.includes('<background-result kind="shell"'));
  const delta = calls===1 ? {role:'assistant',tool_calls:[{index:0,id:'call_shell',type:'function',
    function:{name:'shell',arguments:JSON.stringify({
      command:'echo once >> attempts; sleep 3; echo preserved > result; echo complete',timeout:1000,
    })}}]} : {role:'assistant',content:result?'FINAL_AFTER_SHELL':'PROVISIONAL'};
  const chunk = (delta,finish_reason=null) => 'data: '+JSON.stringify({
    id:'probe',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]
  })+'\n\n';
  res.writeHead(200,{'content-type':'text/event-stream'});
  res.end(chunk(delta)+chunk({},delta.tool_calls?'tool_calls':'stop')+'data: [DONE]\n\n');
});
try {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  await mkdir(profile);
  await mkdir(workspace);
  const {permissions,profiles} = openCodeWorkerPermissions({
    toolPermissions:['read_files','python_execute'],openCodeOciShell:true},'runtime-analysis');
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:1024}}}}},
    shell:'/bin/bash',
    agents:profiles,permissions,default_agent:'runtime-analysis',
  }));
  const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);
    await api.create({id,title:'Probe',agent:'runtime-analysis',model:{id:'fixture',providerID:'fixture'}},signal);

    const events=[];
    const text=await runOpenCodeTurn(api,id,prompt,{text:'Run fixture',imageAttachments:[],waitForShell:true},
      ()=>true,event=>events.push(event),signal,()=>{});
    const terminal=events.filter(e=>e.data.id==='call_shell'&&['runtime.shell.result','session.tool.success'].includes(e.type));
    assert.deepEqual(terminal.map(e=>[e.type,e.data.exitCode]),[['runtime.shell.result',0]]);
    assert.equal(text,'FINAL_AFTER_SHELL');
    assert.equal(calls,3);
    assert.equal((await readFile(join(workspace,'attempts'),'utf8')).trim(),'once');
    assert.equal((await readFile(join(workspace,'result'),'utf8')).trim(),'preserved');
    console.log('PASS: automatic background transition, one dispatch and final reply after file creation');
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{force:true,recursive:true});
}