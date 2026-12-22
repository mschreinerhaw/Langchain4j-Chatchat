/** Linux-only native integration probe. Run with the pinned binary and --network none. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, stat, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';

const executable = process.argv[2];
assert(executable);
const path = 'input/data/0/data-supply-manifest.json';
const command = `python3 -c "print(open('input/data/0/sample.jsonl').read())"`;
const dataset = 'input/data/0/source-1.jsonl';
const resultPath = 'output/result/sample.txt';
const calls = [['read',{path:'input/data-supply-manifest.json'}], ...Array.from({length:7},()=>['shell',{command}]),
  ['read',{path,offset:1,limit:1}], ['read',{path:dataset}], ['read',{path:dataset,offset:48,limit:1}],
  ['read',{path:dataset}], ...Array.from({length:3},()=>['read',{path:dataset,offset:2,limit:12}]),
  ['read',{path:resultPath}],['read',{path:resultPath}],['read',{path:resultPath,offset:1,limit:1}]];
const root = await mkdtemp(join(tmpdir(),'analysis-probe-'));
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
  await mkdir(join(workspace,'input/data/0'),{recursive:true});
  await writeFile(join(workspace,'input/data/0/sample.jsonl'),'12345\n');
  await mkdir(join(workspace,'output/result'),{recursive:true});
  await writeFile(join(workspace,resultPath),'result sample\n'.repeat(300));
  await writeFile(join(workspace,dataset),Array.from({length:48},(_,i)=>
    JSON.stringify({row:i+1,value:'x'.repeat(880)})).join('\n'));
  await writeFile(join(workspace,path),JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
    datasets:[{path:'input/data/0/sample.jsonl',contextPath:'input/data/0/meta.json',
      semantics:{fields:'large'.repeat(8000)}}]},null,2));
  await writeFile(join(workspace,'input/manifest.json'), JSON.stringify({
    schemaVersion:'coding_node_input.v1',files:[{path,size:(await stat(join(workspace,path))).size}]
  }));
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:1024}}}}},
    plugins:[new URL('../src/opencode-analysis/',import.meta.url).href],
    shell:'/bin/sh',permissions:['*','read','shell'].map(action=>({action,resource:'*',effect:action==='*'?'deny':'allow'}))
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
    assert.match(receipts[0],/^Runtime inventory index/);
    assert.match(receipts[1],/^12345/);
    assert.match(receipts[2],/verified twice/);
    for (const receipt of receipts.slice(3,8)) assert.match(receipt,/Duplicate snapshot query skipped/);
    assert.match(receipts[8],/1: \{/);
    assert.match(receipts[9],/snapshot_preview/);
    assert.ok(receipts[9].length < 4096);
    assert.match(receipts[10],/"row":48/);
    assert.match(receipts[11],/snapshot_repeat/);
    assert.match(receipts[13],/snapshot_repeat/);
    assert.equal(receipts[12],receipts[14]);
    assert.ok(receipts[15].length>2048);
    assert.match(receipts[16],/result_repeat/);
    assert.match(receipts[17],/1: result sample/);
    console.log('PASS: result repeat',receipts[15].length,receipts[16].length);
    console.log('PASS: duplicate page and full retry',receipts[12].length,receipts[13].length,receipts[14].length);
    console.log('PASS: bounded JSONL preview and raw page',receipts[9].length);
    console.log('PASS: native inventory, two successful reads, five skipped duplicates, explicit raw read');
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
