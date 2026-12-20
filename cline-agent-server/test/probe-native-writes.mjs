/** Linux-only native integration probe. Run with the pinned binary and --network none. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';

import {fileURLToPath} from 'node:url';
import {prepareRuntimeModelRequest} from '../src/runtime-model.mjs';
const executable = process.argv[2];
assert(executable);
const calls=[['runtime_python_execute',{path:'example.py',source:'print(6*7)'}],
 ['runtime_browser_chunk',{path:'work/script.py',part:1,final:false,content:'#'+'x'.repeat(3000)+'\nn=42\n'}],
 ['runtime_browser_chunk',{path:'work/script.py',part:2,final:true,content:'print(0)'}],
 ['runtime_browser_chunk',{path:'work/script.py'}],
 ['runtime_browser_chunk',{path:'work/script.py',part:2,final:true,content:'print(n)'}],
 ['runtime_python_execute',{path:'work/script.py'}],
 ['write',{path:'page.html',content:'<html><body>42</body></html>'}],
 ['read',{path:'page.html'}],
 ['write',{path:'work/alias.py',source:'print(6*8)'}],
 ['runtime_python_execute',{path:'work/alias.py'}]];
const root = await mkdtemp(join(tmpdir(),'analysis-probe-'));
const workspace = '/workspace', profile = join(root,'profile'), configFile = join(root,'config.json');
let receipts = [];
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  const body = JSON.parse(Buffer.concat(bytes));
  if (!receipts.length) {
    const native=body.tools.find(t=>t.function.name==='write');
    const chunk=body.tools.find(t=>t.function.name==='runtime_browser_chunk');
    console.log('native and chunk schemas',native?.function.parameters.properties.content,chunk?.function.parameters.properties.content);
    prepareRuntimeModelRequest(body,{maxTokens:4096},false,'OPENCODE',{});
    assert.equal(chunk.function.parameters.properties.content.maxLength,2048);
    assert.equal(native.function.parameters.properties.content.maxLength,2048);
  }
  receipts = body.messages.filter(m=>m.role==='tool').map(m=>m.content);
  const index = receipts.length;
  const call = calls[index];
  const interrupted=index===2;
  const delta = call ? {role:'assistant',tool_calls:[{index:0,id:'call_probe_'+index,type:'function',
    function:{name:call[0],arguments:interrupted?JSON.stringify(call[1]).slice(0,-2):JSON.stringify(call[1])}}]} : {role:'assistant',content:'Done'};
  const chunk = (delta,finish_reason=null) => 'data: '+JSON.stringify({
    id:'probe',object:'chat.completion.chunk',created:1,model:'fixture',choices:[{index:0,delta,finish_reason}]
  })+'\n\n';
  res.writeHead(200,{'content-type':'text/event-stream'});
  res.end(chunk(delta)+chunk({},interrupted?'length':call?'tool_calls':'stop')+'data: [DONE]\n\n');
});
try {
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  await mkdir(profile);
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
  const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);
    const id = 'ses_analysis_probe';
    await api.create({id,title:'Probe',model:{id:'fixture',providerID:'fixture'}},signal);
    await api.prompt(id,{id:'msg_analysis_probe',text:'Synthetic probe'},signal);
    await api.wait(id,signal);
    assert.equal((await api.status(id,signal)).data.outcome,'succeeded');
    assert.equal(receipts.length,calls.length);
    assert.match(receipts[0],/42/);
    assert.match(receipts[1],/sha256/);
    assert.match(receipts[2],/output token limit/);
    assert.match(receipts[3],/nextPart.*2/);
    assert.match(receipts[4],/sha256/);
    assert.match(receipts[5],/42/);
    assert.match(receipts[6],/work\/page.html/);
    assert.match(receipts[7],/42/);
    assert.match(receipts[9],/48/);
    console.log('Verified Python and segmented source with native OpenCode');
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
