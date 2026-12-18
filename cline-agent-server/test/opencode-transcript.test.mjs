import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdir, mkdtemp, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { OpenCodeSessionApi } from '../../coding-agent-node/src/opencode-session-api.js';
import { permitsNativeBrokerRequest, calendarTools } from '../src/task-contract.mjs';
import { redactDiagnosticText } from '../src/model-receipt.mjs';
import { nativeImageAttachments, openCodeWorkerPermissions, readOpenCodeTurnText, runOpenCodeTurn } from '../src/opencode-worker.mjs';

test('native image prompts use only bounded files from the verified input inventory', async t => {
  const root = await mkdtemp(join(tmpdir(), 'native-image-test-'));
  t.after(() => rm(root, {recursive: true, force: true}));
  await mkdir(join(root, 'input/data/0'), { recursive: true });
  const path = 'input/data/0/chart sample.png';
  await writeFile(join(root, path), 'fixture');
  const manifest = join(root, 'input/manifest.json');
  const writeManifest = files => writeFile(manifest, JSON.stringify({schemaVersion: 'coding_node_input.v1', files}));
  await writeManifest([{ path, size: 7 }, { path, size: 7 },
    { path: 'input/data/0/large.jpg', size: 6 * 1024 * 1024 },
    { path: 'input/data/0/../external.png', size: 7 },
    { path: 'input/data/1/table.xlsx', size: 23 }]);
  const attachments = await nativeImageAttachments(root);
  assert.equal(attachments.length, 1);
  assert.equal(attachments[0].name, 'chart sample.png');
  assert.match(attachments[0].uri, /^file:.*\/input\/data\/0\/chart%20sample\.png$/);
  if (process.platform !== 'win32') {
    const linked = 'input/data/0/linked.png';
    await symlink(join(root, path), join(root, linked));
    await writeManifest([{ path: linked, size: 7 }]);
    await assert.rejects(nativeImageAttachments(root), /differs from the Native input inventory/);
  }
});

const assistant = (...parts) => ({
  type: 'assistant', content: parts.map(text => ({type: 'text', text})),
});
const user = id => ({id, type: 'user'});

test('truncated or tool-only turns do not promote earlier narration or live text to an answer',async()=>{
 for(const finish of ['length','tool-calls']){
  const api={async *history(){
   yield {...assistant('partial'),finish};
   yield {...assistant('earlier reply'),finish:'stop'};
   yield user('msg_bound');
  }};
  assert.equal(await readOpenCodeTurnText(api,'ses_test','msg_bound',undefined,['partial']),'');
 }
});
test('a resumed answer retains only the terminal segment after truncated output',async()=>{
 const api={async *history(){
  yield {...assistant('final answer'),finish:'stop'};
  yield {...assistant('partial'),finish:'length'};
  yield user('msg_bound');
 }};
 assert.equal(await readOpenCodeTurnText(api,'ses_test','msg_bound'),'final answer');
});
test('a terminal record with separately streamed text stays on its own side of the tool boundary',async()=>{
 const api={async *history(){
  yield {...assistant(),finish:'stop'};
  yield {...assistant('working'),finish:'tool-calls'};
  yield user('msg_bound');
 }};
 assert.equal(await readOpenCodeTurnText(api,'ses_test','msg_bound',undefined,['result']),'result');
});

test('OpenCode worker broker opens only the task-scoped read-only MCP route', () => {
  assert.equal(permitsNativeBrokerRequest({engineType: 'OPENCODE'}, 'POST', '/mcp'), false);
  const contract = {engineType: 'OPENCODE', runtimeTools: ['web_search', 'document_search', 'market_search']};
  assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/mcp'), true);
  assert.equal(permitsNativeBrokerRequest(contract, 'GET', '/mcp'), false);
  assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/execution-mcp'), false);
  assert.equal(permitsNativeBrokerRequest({engineType: 'OPENCODE', runtimeTools: ['execute_published_template']},
    'POST', '/mcp'), false);
});

test('OpenCode reads the bound turn across cursor pages and preserves native text order', async () => {
  const replies = [
    {data: [assistant('final'), {type: 'compaction'}], cursor: {next: 'cursor-2'}},
    {data: [assistant('first', 'second'), user('msg_bound'), assistant('old answer')], cursor: {next: 'unused'}},
  ];
  const paths = [];
  const api = new OpenCodeSessionApi(path => {
    paths.push(path);
    return Response.json(replies.shift());
  });
  assert.equal(await readOpenCodeTurnText(api, 'ses_test', 'msg_bound'), 'first\nsecond\nfinal');
  assert.deepEqual(paths, [
    '/api/session/ses_test/message?order=desc&limit=100',
    '/api/session/ses_test/message?limit=100&cursor=cursor-2',
  ]);
});

test('a native terminal answer excludes tool narration and keeps every final text part', async () => {
  const api={async *history(){
    yield {...assistant('result','limitations'),finish:'stop'};
    yield {...assistant('progress'),finish:'tool-calls'};
    yield assistant('starting');
    yield user('msg_bound');
  }};
  assert.equal(await readOpenCodeTurnText(api,'ses_test','msg_bound'),'result\nlimitations');
});
test('OpenCode preserves long native text and the final conclusion', async () => {
  const api = new OpenCodeSessionApi(() => Response.json({
    data: [assistant('Final: verified total is 5050.'), assistant('x'.repeat(40000)), user('msg_bound')],
  }));
  const answer = await readOpenCodeTurnText(api, 'ses_test', 'msg_bound');
  assert.equal(answer,'x'.repeat(40000) + '\nFinal: verified total is 5050.');
});

test('OpenCode does not attribute text to an older prompt when another user turn exists', async () => {
  const api = new OpenCodeSessionApi(() => Response.json({
    data: [assistant('new reply'), user('msg_other'), user('msg_bound')],
  }));
  await assert.rejects(readOpenCodeTurnText(api, 'ses_test', 'msg_bound'), /newer user message/);
});

test('OpenCode identifies a file admission rejection without exposing native error detail', async () => {
  const api = new OpenCodeSessionApi(() => Response.json({
    _tag: 'InvalidRequestError', field: 'files', message: 'unpublished path',
  }, { status: 400 }));
  await assert.rejects(api.prompt('ses_test', { text: 'Read the image' }), error =>
    error.nativeStatus === 400 && error.imageAdmissionRejected && !error.message.includes('unpublished'));
});


test('OpenCode native completion survives an interrupted activity stream', async () => {
  const emitted = [];
  const prompts = [];
  const activity = {type: 'session.text.ended', data: {sessionID: 'ses_test', text: 'early text'}};
  const api = {
    async *subscribe() { yield activity; throw Error('event transport disconnected'); },
    async prompt(id, prompt) { prompts.push(prompt); return {data: {id: prompt.id, sessionID: id}}; },
    async wait(_id, signal) {
      await new Promise(resolve => setImmediate(resolve));
      signal.throwIfAborted();
    },
    async message() { return {data: user('msg_test')}; },
    async status() { return {data: {outcome: 'succeeded'}}; },
    async *history() { yield assistant('confirmed native answer'); yield user('msg_test'); },
  };
  const answer = await runOpenCodeTurn(api, 'ses_test', 'msg_test',
    {text: 'Compute from the attached data', imageAttachments: []},
    () => true, event => emitted.push(event), new AbortController().signal, () => {});
  assert.equal(answer, 'confirmed native answer');
  assert.deepEqual(prompts, [{id: 'msg_test', text: 'Compute from the attached data'}]);
  assert.deepEqual(emitted, [activity]);
});

test('OpenCode still requires native success when event subscription is unavailable', async () => {
  const api = {
    async subscribe() { throw Error('observation unavailable'); },
    async prompt(id, prompt) { return {data: {id: prompt.id, sessionID: id}}; },
    async wait() {},
    async message() { return {data: user('msg_test')}; },
    async status() { return {data: {outcome: 'failed'}}; },
  };
  await assert.rejects(runOpenCodeTurn(api, 'ses_test', 'msg_test', {text: 'Analyze', imageAttachments: []},
    () => true, () => {}, new AbortController().signal, () => {}), /did not complete the bound turn/);
});

test('a truncated compaction never publishes intermediate text as a successful answer',async()=>{
  const api = {
    async *subscribe() {
      yield {type:'session.text.ended',data:{sessionID:'ses_test',text:'intermediate'}};
      yield {type:'session.execution.failed',data:{sessionID:'ses_test',error:{
        type:'compaction.failed',message:'Compaction summary reached the output token limit'}}};
    },
    async prompt(id,prompt) { return {data:{id:prompt.id,sessionID:id}}; },
    async wait() { await new Promise(resolve=>setImmediate(resolve)); },
    async message() { return {data:user('msg_test')}; },
    async status() { return {data:{outcome:'failed'}}; },
  };
  await assert.rejects(runOpenCodeTurn(api,'ses_test','msg_test',{text:'Analyze',imageAttachments:[]},
    ()=>true,()=>{},new AbortController().signal,()=>{}), /上下文压缩摘要达到模型输出上限/);
});

test('an empty compaction never publishes intermediate text as a successful answer',async()=>{
  const api = {
    async *subscribe() {
      yield {type:'session.text.ended',data:{sessionID:'ses_test',text:'intermediate'}};
      yield {type:'session.execution.failed',data:{sessionID:'ses_test',error:{
        type:'compaction.failed',message:'Compaction produced no summary'}}};
    },
    async prompt(id,prompt) { return {data:{id:prompt.id,sessionID:id}}; },
    async wait() { await new Promise(resolve=>setImmediate(resolve)); },
    async message() { return {data:user('msg_test')}; },
    async status() { return {data:{outcome:'failed'}}; },
  };
  await assert.rejects(runOpenCodeTurn(api,'ses_test','msg_test',{text:'Analyze',imageAttachments:[]},
    ()=>true,()=>{},new AbortController().signal,()=>{}), /上下文压缩未生成摘要/);
});

for (const source of ['event','history','older-turn','interrupted']) {
  test('OpenCode attributes terminal diagnostics to the current turn ('+source+')', async () => {
    const nativeError = {type:'upstream',status:503,message:'Gateway rejected the stream',response:{body:'private body'}};
    const interrupted = source==='interrupted';
    const api = {
      async *subscribe() {
        yield {type:'session.execution.failed',data:{sessionID:'ses_child',error:{message:'Child failure'}}};
        if(source==='event')yield {type:'session.execution.failed',data:{sessionID:'ses_test',error:nativeError}};
        if(interrupted)yield {type:'session.execution.interrupted',data:{sessionID:'ses_test',reason:'inactivity'}};
      },
      async prompt(id,prompt) { return {data:{id:prompt.id,sessionID:id}}; },
      async wait() { await new Promise(resolve=>setImmediate(resolve)); },
      async message() { return {data:user('msg_test')}; },
      async status() { return {data:{outcome:interrupted?'interrupted':'failed'}}; },
      async *history() {
        assert.ok(source==='history'||source==='older-turn');
        if(source==='older-turn')yield user('msg_test');
        yield {type:'idle',outcome:'failed',error:nativeError};
        yield user('msg_test');
      },
    };
    await assert.rejects(runOpenCodeTurn(api,'ses_test','msg_test',{text:'Analyze',imageAttachments:[]},
      ()=>true,()=>{},new AbortController().signal,()=>{}), error => {
        if(interrupted)assert.equal(error.openCodeFailure.reason,'inactivity');
        else if(source==='older-turn')assert.match(error.message,/did not complete the bound turn/);
        else{
          assert.equal(error.message,nativeError.message);
          assert.equal(error.openCodeFailure.status,503);
          assert.equal(error.openCodeFailure.type,'upstream');
          assert.equal(error.openCodeFailure.response,undefined);
        }
        return true;
      });
  });
}

test('published diagnostic text redacts credentials', () => {
  assert.equal(redactDiagnosticText('HTTP 503 Bearer token123 secret=secretvalue local-secret',['local-secret']),
    'HTTP 503 Bearer [REDACTED] secret=[REDACTED] [REDACTED]');
});

test('browser discovery is limited to editable, confined native tasks',()=>{
  const toolPermissions=['read_files','editor','python_execute'];
  const config={toolPermissions,openCodeOciShell:true};
  const allowed=openCodeWorkerPermissions(config,'runtime-coding');
  assert.equal(allowed.browser,true);
  assert.ok(allowed.profiles['runtime-shell'].permissions.some(p=>p.action==='shell'&&p.effect==='allow'));
  assert.ok(!allowed.profiles['runtime-explore'].permissions.some(p=>p.action==='shell'));
  assert.ok(allowed.permissions.some(p=>p.action==='runtime_browser_test'&&p.effect==='allow'));
  assert.ok(!allowed.profiles['runtime-explore'].permissions.some(p=>p.action==='runtime_browser_test'));
  for(const options of [{...config,openCodeOciShell:false},{...config,openCodeStudio:true},
    ...toolPermissions.map(skip=>({...config,toolPermissions:toolPermissions.filter(p=>p!==skip)}))]){
    assert.equal(openCodeWorkerPermissions(options,'runtime-analysis').browser,false);
    assert.equal(openCodeWorkerPermissions(options,'runtime-analysis').profiles['runtime-shell'],undefined);
  }
  assert.equal(openCodeWorkerPermissions(config,'runtime-planning').browser,false);
});

test('an authorized native child has public calendar and parent read capabilities only', () => {
  const config = {toolPermissions: ['read_files', 'editor', 'python_execute', 'search_codebase', 'skills']};
  const {profiles,permissions} = openCodeWorkerPermissions(config, 'runtime-analysis');
  assert.deepEqual(permissions.filter(rule => rule.action === 'subagent'),
    [{action:'subagent',resource:'runtime-explore',effect:'allow'}]);
  assert.deepEqual(profiles['runtime-explore'].permissions.map(({action,effect}) => [action,effect]),
    [['*','deny'], ...calendarTools.map(t=>['system_calendar_'+t,'allow']), ['read','allow'], ['glob','allow'], ['grep','allow'], ['skill','allow']]);
  for (const [profile,options] of [
    ['runtime-planning',config], ['runtime-coding',{...config,openCodeStudio:true}],
    ['runtime-analysis',{toolPermissions:[]}],
  ]) assert.equal(openCodeWorkerPermissions(options,profile).profiles['runtime-explore'], undefined);
});

test('native completion waits for the child and the native parent follow-up', async () => {
  const waits = [];
  const api = {
    async *subscribe() {},
    async prompt(id, prompt) { return {data: {id: prompt.id, sessionID: id}}; },
    async wait(id) { waits.push(id); },
    async children() {
      return [{id:'ses_child',time:{busy:10,...(waits.includes('ses_child') ? {idle:12} : {})}}];
    },
    async message() { return {data: user('msg_test')}; },
    async status() { return {data: {outcome: 'succeeded'}}; },
    async *history() { yield assistant('child evidence included'); yield user('msg_test'); },
  };
  const answer = await runOpenCodeTurn(api, 'ses_test', 'msg_test',
    {text:'Review authorized data',imageAttachments:[],waitForSubagents:true},
    () => true, () => {}, new AbortController().signal, () => {});
  assert.equal(answer, 'child evidence included');
  assert.deepEqual(waits, ['ses_test','ses_child','ses_test']);
});

function disconnectedTurn(history, outcome='succeeded') {
  let prompts = 0;
  return {
    async subscribe() { throw Error('SSE disconnected'); },
    async prompt(sessionID,{id}) { assert.equal(++prompts,1); return {data:{id,sessionID}}; },
    async wait() { throw Object.assign(Error('lost wait'),{cause:{code:'UND_ERR_SOCKET'}}); },
    async message() { return {data:user('msg_bound')}; },
    async status() { return {data:{id:'ses_test',time:{busy:1,idle:2},outcome}}; },
    async *history() { yield* history; },
  };
}
const longTurn = (api,signal=AbortSignal.timeout(3000)) => runOpenCodeTurn(api,'ses_test','msg_bound',
  {text:'Analyze',imageAttachments:[],waitForShell:true},()=>true,()=>{},signal,()=>{});

test('a lost wait acknowledgement uses only the same terminal turn and never resubmits',async()=>{
  const idle={type:'idle',outcome:'succeeded'};
  assert.equal(await longTurn(disconnectedTurn([idle,assistant('done'),user('msg_bound')])),'done');
  await assert.rejects(longTurn(disconnectedTurn([idle,user('msg_new'),user('msg_bound')])),/lost wait/);
  await assert.rejects(longTurn(disconnectedTurn([user('msg_bound'),idle])),/lost wait/);
  await assert.rejects(longTurn(disconnectedTurn([idle,user('msg_bound')],'interrupted')),/lost wait/);
});

test('failed compaction beyond page one survives lost SSE and wait response',async()=>{
  const history=[{type:'idle',outcome:'failed',error:{type:'compaction.failed',
    message:'Compaction produced no summary'}},...Array(120).fill(assistant('provisional')),user('msg_bound')];
  await assert.rejects(longTurn(disconnectedTurn(history,'failed')),error=>error.openCodeFailure?.type==='compaction.failed'
    && error.message.includes('上下文压缩未生成摘要'));
});

test('cancellation stops a pending Shell despite unrelated completion and provisional success',async()=>{
  const abort=new AbortController();
  const idle={id:'msg_idle',type:'idle',outcome:'succeeded'};
  const api=disconnectedTurn([idle,assistant('provisional'),
    {type:'synthetic',metadata:{source:'shell',shellID:'sh_other',state:'completed'}},
    {type:'assistant',content:[{type:'tool',name:'shell',state:{metadata:{status:'running',shellID:'sh_bound'}}}]},
    user('msg_bound')]);
  const result=longTurn(api,abort.signal);
  setTimeout(()=>abort.abort(),25);
  await assert.rejects(result,{name:'AbortError'});
});

test('only the read-only wait is reattached when the same native turn is still busy',async()=>{
  let waits=0;
  const api=disconnectedTurn([assistant('done'),user('msg_bound')]);
  const disconnect=api.wait;
  api.wait=async()=>{ if(++waits===1) await disconnect(); };
  api.status=async()=>({data:{id:'ses_test',time:{busy:3,idle:waits===1?2:4},outcome:waits===1?undefined:'succeeded'}});
  assert.equal(await longTurn(api),'done');
  assert.equal(waits,2);
});

test('a completed background notification with nonzero exit is a failed command',async()=>{
  const api=disconnectedTurn([{type:'idle',outcome:'succeeded'},assistant('failure reported'),
    {type:'synthetic',metadata:{source:'shell',shellID:'sh_job',state:'completed',exit:7}},
    {type:'assistant',content:[{id:'call_job',type:'tool',name:'shell',state:{metadata:{status:'running',shellID:'sh_job'}}}]},
    user('msg_bound')]);
  const events=[];
  assert.equal(await runOpenCodeTurn(api,'ses_test','msg_bound',{text:'Analyze',imageAttachments:[],waitForShell:true},
    ()=>true,e=>events.push(e),AbortSignal.timeout(3000),()=>{}),'failure reported');
  assert.deepEqual(events.map(e=>[e.data.id,e.data.success,e.data.exitCode]),[['call_job',false,7]]);
});
