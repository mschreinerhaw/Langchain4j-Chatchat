/** Run inside a Linux image with a pinned OpenCode binary. Uses synthetic provider replies. */
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, rm, writeFile} from 'node:fs/promises';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';

const executable = process.argv[2];
assert.ok(executable, 'Pass the pinned OpenCode binary path');
const root = await mkdtemp(join(tmpdir(), 'opencode-title-'));
const requests = [];
const server = createServer(async (request, response) => {
 const parts = [];
 for await (const part of request) parts.push(part);
 const body = JSON.parse(Buffer.concat(parts).toString());
 requests.push({stream: body.stream === true, tools: body.tools?.length ?? 0});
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
 response.end(chunk({role:'assistant',content:'Fixture reply'}) + chunk({},'stop') + 'data: [DONE]\n\n');
});
await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
const ports = server.address();
try {
 const arms = [];
 for (const named of [false,true,false]) {
  const index = arms.length;
  const start = requests.length;
  const run = join(root,String(index));
  const workspace = join(run,'workspace');
  const profile = join(run,'profile');
  const configFile = join(run,'opencode.json');
  await mkdir(workspace,{recursive:true});
  await mkdir(profile);
  await writeFile(configFile,JSON.stringify({
   providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
    package:'@opencode/ai/providers/openai-compatible',
    settings:{baseURL:`http://127.0.0.1:${ports.port}/v1`},
    models:{fixture:{limit:{context:32768,output:1024}}}}},
   permissions:[{action:'*',resource:'*',effect:'deny'}],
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
 console.log(JSON.stringify(arms));
 assert.equal(arms[0].requestCount,arms[2].requestCount);
 assert.equal(arms[1].requestCount,arms[0].requestCount-1);
} finally {
 server.close();
 await rm(root,{recursive:true,force:true});
}
