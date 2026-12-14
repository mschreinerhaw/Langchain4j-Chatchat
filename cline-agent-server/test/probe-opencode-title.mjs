/** Run inside a Linux image with a pinned OpenCode binary. Uses synthetic provider replies. */
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, rm, writeFile} from 'node:fs/promises';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {stageNativeSkills} from '../src/native-capability-files.mjs';

const executable = process.argv[2];
const checkSkill = process.argv.includes('--load-skill');
assert.ok(executable, 'Pass the pinned OpenCode binary path');
const root = await mkdtemp(join(tmpdir(), 'opencode-title-'));
const requests = [];
let stagedSkill, resultReceived = false;
const server = createServer(async (request, response) => {
 const parts = [];
 for await (const part of request) parts.push(part);
 const body = JSON.parse(Buffer.concat(parts).toString());
 requests.push({stream: body.stream === true, tools: body.tools?.length ?? 0,
  ...(checkSkill ? {skillAdvertised: body.tools?.some(tool => tool.function?.name === 'skill') ?? false,
   toolResults: body.messages?.filter(message => message.role === 'tool').length ?? 0} : {})});
 const base = {id:'chatcmpl-probe', model:'fixture', created:1};
 if (!body.stream) {
  response.writeHead(200, {'content-type':'application/json'});
  response.end(JSON.stringify({...base,object:'chat.completion',choices:[
   {index:0,message:{role:'assistant',content:'Fixture reply'},finish_reason:'stop'},
  ]}));
  return;
 }
 response.writeHead(200, {'content-type':'text/event-stream'});
 const chunk = (delta, reason = null) => 'data: ' + JSON.stringify({...base,object:'chat.completion.chunk',
  choices:[{index:0,delta,finish_reason:reason}]}) + '\n\n';
 if (stagedSkill && body.tools?.some(tool => tool.function?.name === 'skill')) {
  const output = body.messages?.find(message => message.role === 'tool');
  if (!output) {
   response.end(chunk({role:'assistant',tool_calls:[{index:0,id:'call_fixture_skill',type:'function',
    function:{name:'skill',arguments:JSON.stringify({id:stagedSkill})}}]}) + chunk({},'tool_calls') + 'data: [DONE]\n\n');
   return;
  }
  const content = JSON.stringify(output.content);
  resultReceived = content.includes('computes each dataset independently');
 }
 response.end(chunk({role:'assistant',content:'Fixture reply'}) + chunk({},'stop') + 'data: [DONE]\n\n');
});
await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
const ports = server.address();
try {
 const arms = [];
 for (const named of checkSkill ? [true] : [false,true,false]) {
  const index = arms.length;
  const start = requests.length;
  const run = join(root,String(index));
  const workspace = join(run,'workspace');
  const profile = join(run,'profile');
  const configFile = join(run,'opencode.json');
  await mkdir(workspace,{recursive:true});
  await mkdir(profile);
  if (checkSkill) {
   const skills = await stageNativeSkills(workspace,[],undefined,{
    engineType:'OPENCODE',nativeTaskKind:'DATA_ANALYSIS',chartOutputMode:'MARKDOWN_PNG',
   });
   stagedSkill = skills.find(skill => skill.id === 'builtin:python-data-analysis')?.name;
   assert.ok(stagedSkill);
  }
  await writeFile(configFile,JSON.stringify({
   providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
    package:'@opencode/ai/providers/openai-compatible',
    settings:{baseURL:`http://127.0.0.1:${ports.port}/v1`},
    models:{fixture:{limit:{context:32768,output:1024}}}}},
   permissions:[{action:'*',resource:'*',effect:'deny'},
    ...(checkSkill ? [{action:'skill',resource:stagedSkill,effect:'allow'}] : [])],
  }));
  const signal = AbortSignal.timeout(20000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,
   localCredential:'a'.repeat(64),signal});
  try {
   const api = new OpenCodeSessionApi(native.request);
   const id = 'ses_title_fixture_' + index;
   const created = await api.create({id,model:{id:'fixture',providerID:'fixture'},
    ...(named ? {title:'Runtime OS analysis'} : {})},signal);
   assert.equal(created.data.id,id);
   await api.prompt(id,{id:'msg_title_fixture_'+index,text:'Reply to this synthetic prompt.'},signal);
   await api.wait(id,signal);
   const final = (await api.status(id,signal)).data;
   assert.equal(final.outcome,'succeeded');
   arms.push({named,requestCount:requests.length-start,finalTitle:final.title,
    requests:requests.slice(start)});
  } finally {
   await native.close();
  }
 }
 if (checkSkill) assert.equal(resultReceived,true,`The staged Skill must reach the native tool result: ${JSON.stringify(arms)}`);
 else {
  assert.equal(arms[0].requestCount,arms[2].requestCount);
  assert.equal(arms[1].requestCount,arms[0].requestCount-1);
 }
 console.log(JSON.stringify({arms,stagedSkill,skillResultReceived:resultReceived}));
} finally {
 server.close();
 await rm(root,{recursive:true,force:true});
}
