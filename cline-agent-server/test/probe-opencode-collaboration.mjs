/** Real OpenCode process, local deterministic provider. No external network. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {openCodeWorkerPermissions,runOpenCodeTurn} from '../src/opencode-worker.mjs';
import {collaborationGrant,sessionTree} from '../src/opencode-collaboration/index.mjs';

const executable = process.argv[2];
const root = await mkdtemp(join(tmpdir(),'collaboration-probe-'));
const workspace = join(root,'workspace'), profile = join(root,'profile'), configFile = join(root,'config.json');
const id = 'ses_collaboration_probe', prompt = 'msg_root_probe';
let calls = 0, denied = false, restoredChild;
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  const body = JSON.parse(Buffer.concat(bytes));
  const first = String(body.messages.find(m=>m.role==='user')?.content);
  const role = first.includes('LEAF_TASK')?'leaf':first.includes('CHILD_TASK')?'child':'root';
  assert.equal(req.headers['x-runtime-opencode-child'],role==='root'?undefined:'1');
  const history = JSON.stringify(body.messages.filter(m=>m.role !== 'system'));
  const done = body.messages.some(m=>m.role==='tool');
  const delegate = (agent,prompt,sessionID) => ({role:'assistant',tool_calls:[{
    index:0,id:'call_probe_'+calls,type:'function',function:{name:'subagent',
      arguments:JSON.stringify({agent,description:'Check evidence',prompt,sessionID})}}]});
  const answer = content => ({role:'assistant',content});
  let delta;
  if (++calls > 24) delta = answer('unexpected');
  else if (restoredChild) {
    if (role==='child') {
      assert(history.includes('CHILD_RECHECKED'));
      delta = answer('RESUME_EVIDENCE');
    } else if (!history.includes('RESUME_CHECK')) {
      delta = delegate('runtime-explore','RESUME_CHECK',restoredChild);
    } else delta = answer(history.includes('RESUME_EVIDENCE')?'RESUME_VERIFIED':'waiting');
  }
  else if (role==='leaf') {
    assert(!body.tools?.some(t=>['subagent','write','shell','edit'].includes(t.function.name)));
    await new Promise(resolve=>setTimeout(resolve,300));
    delta = answer('LEAF_VERIFIED');
  } else if (role==='child') {
    delta = !done ? delegate('runtime-review','LEAF_TASK') :
      answer(history.includes('RECHECK_TASK')?'CHILD_RECHECKED':history.includes('LEAF_VERIFIED')?'CHILD_VERIFIED':'child waiting');
  } else if (!done) delta = delegate('runtime-explore','FORBIDDEN_TASK','ses_foreign');
  else if (!denied) {
    assert.match(history,/outside active task binding/);
    denied = true;
    delta = delegate('runtime-explore','CHILD_TASK');
  }
  else if (history.includes('CHILD_RECHECKED')) delta = answer('ROOT_VERIFIED');
  else if (history.includes('CHILD_VERIFIED') && !history.includes('RECHECK_TASK')) {
    const child = JSON.stringify(body.messages.find(m=>m.role==='tool' && m.content.includes('sessionID: ses_'))).match(/ses_[a-zA-Z0-9_-]+/)?.[0];
    assert(child);
    delta = delegate('runtime-explore','RECHECK_TASK',child);
  } else delta = answer('root waiting');
  if (process.env.PROBE_DEBUG) console.log(calls,role,body.messages.at(-1)?.content?.slice(0,180));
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
    toolPermissions:['read_files','python_execute'],openCodeCollaboration:true},'runtime-analysis');
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:1024}}}}},
    plugins:[new URL('../src/opencode-collaboration/',import.meta.url).href],
    agents:profiles,permissions,default_agent:'runtime-analysis',
  }));
  const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);
    await api.create({id,title:'Probe',agent:'runtime-analysis',model:{id:'fixture',providerID:'fixture'}},signal);
    await writeFile(configFile+'.collaboration',JSON.stringify(await collaborationGrant(api,id,prompt,permissions,signal)));
    const text = await runOpenCodeTurn(api,id,prompt,{text:'ROOT_TASK',imageAttachments:[],collaboration:true},
      ()=>true,()=>{},signal,()=>{});
    const tree = await sessionTree(api,id,signal);
    if (process.env.PROBE_DEBUG) console.log(tree,text);
    assert.equal(tree.length,2);
    assert.equal(tree[0].agent,'runtime-explore');
    assert.equal(tree[1].agent,'runtime-review');
    assert.equal(tree[1].parentID,tree[0].id);
    assert.match(text,/ROOT_VERIFIED/);
    restoredChild = tree[0].id;
    await native.close();
    const second = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'b'.repeat(64)});
    try {
      const resumed = new OpenCodeSessionApi(second.request);
      const restored = await collaborationGrant(resumed,id,'msg_next',permissions,signal);
      assert.equal(restored.children.length,2);
      assert.equal(restored.children[0].id,restoredChild);
      assert.equal(restored.delivered.length,4);
      assert(denied);
      await writeFile(configFile+'.collaboration', JSON.stringify(restored));
      const answer = await runOpenCodeTurn(resumed,id,'msg_next',
        {text:'NEXT_TURN',imageAttachments:[],collaboration:true},()=>true,()=>{},signal,()=>{});
      assert.match(answer,/RESUME_VERIFIED/);
      const after = await collaborationGrant(resumed,id,'msg_after',permissions,signal);
      assert.deepEqual(after.children,restored.children);
      assert.equal(after.delivered.length,5);
      console.log('PASS: foreign session denied, nested review, process restart and single resumed follow-up',calls);
    } finally { await second.close(); }
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{recursive:true,force:true});
}
