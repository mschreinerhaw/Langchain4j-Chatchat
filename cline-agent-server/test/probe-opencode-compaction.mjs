/** Real OpenCode process, local deterministic provider. No external network. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {openCodeWorkerPermissions,runOpenCodeTurn} from '../src/opencode-worker.mjs';

import {turnCompaction} from '../src/opencode-compaction/index.mjs';

const executable = process.argv[2];

async function probe(policy, input) {
  const root = await mkdtemp(join(tmpdir(),'compaction-probe-'));
  const workspace = join(root,'workspace'), profile = join(root,'profile'), configFile = join(root,'config.json');
  const id = 'ses_compaction_probe', prompt = 'msg_root_probe';
  let calls = 0, summaries = 0;
  const server = createServer(async (req,res) => {
    const bytes = [];
    for await (const part of req) bytes.push(part);
    const body = JSON.parse(Buffer.concat(bytes));
    const summary = req.headers['x-runtime-opencode-compaction']==='1';
    if (summary) summaries++;
    else calls++;
    const template = summary ? body.messages.map(m=>m.content).join(' ').match(/^##+ .*/gm)
      .map(section=>section+'\nFixture progress.').join('\n\n') : '';
    const delta = summary ? {role:'assistant',content:template} :
      calls<=3 ? {role:'assistant',tool_calls:[{index:0,id:'call_'+calls,type:'function',
        function:{name:'read',arguments:JSON.stringify({path:'fixture.txt'})}}]} :
        {role:'assistant',content:'FINAL'};
    const tokens = !summary && calls===2 ? input : 500;
    assert(calls<9 && summaries<6);
    const chunk = (delta,finish_reason=null) => 'data: '+JSON.stringify({
      id:'probe',object:'chat.completion.chunk',created:1,...(finish_reason?{usage:{prompt_tokens:tokens,completion_tokens:100,total_tokens:tokens+100}}:{}),model:'fixture',choices:[{index:0,delta,finish_reason}]
    })+'\n\n';
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end(chunk(delta)+chunk({},delta.tool_calls?'tool_calls':'stop')+'data: [DONE]\n\n');
  });
  try {
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    await mkdir(profile);
    await mkdir(workspace);
    await writeFile(join(workspace,'fixture.txt'),'input');
    const {permissions,profiles} = openCodeWorkerPermissions({
      toolPermissions:['read_files','python_execute'],openCodeOciShell:true},'runtime-analysis');
    await writeFile(configFile,JSON.stringify({
      providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
        package:'@opencode/ai/providers/openai-compatible',
        settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
        models:{fixture:{limit:{context:32768,output:4096}}}}},
      ...policy,plugins:[new URL('../src/opencode-compaction/',import.meta.url).href],
      agents:profiles,permissions,default_agent:'runtime-analysis',
    }));
    const signal = AbortSignal.timeout(30000);
    const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
    try {
      const api = new OpenCodeSessionApi(native.request);
      await api.create({id,title:'Probe',agent:'runtime-analysis',model:{id:'fixture',providerID:'fixture'}},signal);

      const text=await runOpenCodeTurn(api,id,prompt,{text:'Run fixture',imageAttachments:[]},
        ()=>true,()=>{},signal,()=>{});
      await new Promise(resolve=>setTimeout(resolve,500));
      assert.equal(text,'FINAL');
      assert.equal(calls,4);
      console.log({policy:policy.compaction?.background??'default',input,calls,summaries});
      return summaries;
    } finally { await native.close(); }
  } finally {
    server.close();
    await rm(root,{force:true,recursive:true});
  }
}

const policy=turnCompaction('runtime-analysis');
assert.deepEqual(turnCompaction('runtime-coding'),{});
assert.deepEqual(turnCompaction('runtime-attachments'),policy);
// Usage is supplied by this fixture, not a provider bill. The first request
// has a small history. The second approaches or crosses the compaction threshold.
for (const n of [14500,16000,29000]) {
  assert.equal(await probe({},n),1);
  assert.equal(await probe(policy,n),n===29000?1:0);
}
