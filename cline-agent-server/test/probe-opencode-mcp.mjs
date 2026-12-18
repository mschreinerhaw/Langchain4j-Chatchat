/** Real OpenCode process, local deterministic provider. No external network. */
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {startOpenCodeNative} from '../../coding-agent-node/src/opencode-native-process.js';
import {OpenCodeSessionApi} from '../../coding-agent-node/src/opencode-session-api.js';
import {openCodeWorkerPermissions,runOpenCodeTurn} from '../src/opencode-worker.mjs';

const executable = process.argv[2];
const direct=process.argv.includes('--direct');
const root = await mkdtemp(join(tmpdir(),'mcp-probe-'));
const workspace = join(root,'workspace'), profile = join(root,'profile'), configFile = join(root,'config.json');
const id = 'ses_mcp_probe', prompt = 'msg_root_probe';
let calls = 0;
const dispatched=[], replies=[];
const server = createServer(async (req,res) => {
  const bytes = [];
  for await (const part of req) bytes.push(part);
  if(req.method!=='POST'){res.writeHead(405);return res.end();}
  const body = JSON.parse(Buffer.concat(bytes));
  if(req.url==='/mcp'){
    const {id,method,params}=body;
    if(method.startsWith('notifications/')){res.writeHead(202);return res.end();}
    if(method==='tools/call') dispatched.push(params.name);
    const result=method==='initialize'?{protocolVersion:'2025-03-26',capabilities:{tools:{}},serverInfo:{name:'probe',version:'1'}}:
      method==='tools/list'?{tools:['document_search','web_search'].map(name=>({name,description:'long '.repeat(600)+'TAIL_'+name,inputSchema:{type:'object',properties:{}}}))}:
      method==='tools/call'?{content:[{type:'text',text:'RESULT_'+params.name}],isError:params.name==='web_search'}:{};
    res.writeHead(200,{'content-type':'application/json'});
    return res.end(JSON.stringify({jsonrpc:'2.0',id,result}));
  }
  calls++;
  if(direct) replies.push(JSON.stringify(body.tools));
  else replies.push(body.messages.at(-1).content);
  const code=calls===1?'return await search({namespace:"runtime_resources"})':
    'return await Promise.allSettled([tools.runtime_resources.web_search({}),tools.runtime_resources.document_search({})])';
  const delta=!direct&&calls<=2?{role:'assistant',tool_calls:[{index:0,id:'call_'+calls,type:'function',
    function:{name:'execute',arguments:JSON.stringify({code})}}]}:{role:'assistant',content:'FINAL'};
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
  const {permissions,profiles,codeMode} = openCodeWorkerPermissions({
    toolPermissions:['read_files'],runtimeTools:['document_search','web_search'],openCodeQuestions:!direct},'runtime-analysis');
  await writeFile(configFile,JSON.stringify({
    providers:{fixture:{name:'Fixture',env:['RUNTIME_OPENCODE_LOCAL'],
      package:'@opencode/ai/providers/openai-compatible',
      settings:{baseURL:'http://127.0.0.1:'+server.address().port+'/v1'},
      models:{fixture:{limit:{context:1000000,output:1024}}}}},
    mcp:{servers:{runtime_resources:{type:'remote',url:'http://127.0.0.1:'+server.address().port+'/mcp',protocol:'legacy',codemode:codeMode,pool:false}}},
    agents:profiles,permissions,default_agent:'runtime-analysis',
  }));
  const signal = AbortSignal.timeout(30000);
  const native = await startOpenCodeNative({executable,workspace,profile,configFile,signal,localCredential:'a'.repeat(64)});
  try {
    const api = new OpenCodeSessionApi(native.request);
    await api.create({id,title:'Probe',agent:'runtime-analysis',model:{id:'fixture',providerID:'fixture'}},signal);

    const text=await runOpenCodeTurn(api,id,prompt,{text:'Run fixture',imageAttachments:[]},
      ()=>true,()=>{},signal,()=>{});
    assert.equal(text,'FINAL');
    if(direct){
      assert.equal(calls,1);
      for(const name of ['web_search','document_search'])
        assert(replies[0].includes('long '.repeat(600)+'TAIL_'+name));
      console.log('PASS: direct native MCP descriptions preserved in model request');
    }else{
      assert.equal(calls,3);
      assert.deepEqual(dispatched.sort(),['document_search','web_search']);
      for(const name of dispatched) assert(replies[1].includes('long '.repeat(600)+'TAIL_'+name));
      const [failure,success]=JSON.parse(replies[2]);
      assert.equal(failure.status,'rejected');
      assert.equal(failure.reason.message,'RESULT_web_search');
      assert.deepEqual(success,{status:'fulfilled',value:'RESULT_document_search'});
      console.log('PASS: native catalog preserves long descriptions and parallel results are isolated');
    }
  } finally { await native.close(); }
} finally {
  server.close();
  await rm(root,{force:true,recursive:true});
}