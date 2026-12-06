import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdir, mkdtemp, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {catalogSearchToolName,evidenceModelReceipts,evidenceToolName,startEvidenceMcp} from '../src/analysis-evidence-mcp.mjs';

test('native evidence MCP binds the approved session, arguments and observed catalog',async t=>{
 const workspace=await mkdtemp(join(tmpdir(),'evidence-mcp-'));
 t.after(()=>rm(workspace,{recursive:true,force:true}));
 await mkdir(join(workspace,'input'));
 const deliveryBinding={taskId:'task',tenantId:'tenant',runId:'run',inputSnapshotVersion:'snapshot'};
 const analysisMetadataPath='input/data/0/data-supply-manifest.json';
 await writeFile(join(workspace,'input/manifest.json'),JSON.stringify({schemaVersion:'coding_node_input.v1',...deliveryBinding,
  files:[{path:analysisMetadataPath,sha256:'a'.repeat(64),objectVersion:'version'}]}));
 const session={id:'session',taskId:'native-task',nativeSessionId:'core-session',epoch:'epoch',status:'running',workspace};
 const config={evidenceTool:true,analysisMetadataPath,deliveryBinding};
 const args={questionId:'q1',targetConcept:'Current rows',targetStatisticType:'GAUGE',candidateSources:[{datasetReference:'inventory'}]};
 const event={eventId:'7',eventType:'tool.started',sessionId:session.id,taskId:session.taskId,epoch:session.epoch,
  payload:{toolName:evidenceToolName,toolCallId:'call',input:args}};
 const audit=[],observations=[];let permitted=true;let checked=0;
 const transport=await startEvidenceMcp(session,config,{
  readEvents:()=>[event],approved:id=>permitted&&id==='call',audit:receipt=>audit.push(receipt),
  observe:(type,payload)=>observations.push({type,payload}),
  run:async(_workspace,_config,digest,actual)=>{
   checked++;assert.match(digest,/^[a-f0-9]{64}$/);assert.deepEqual(actual,args);
   return {schemaVersion:'analysis.evidence-tool.v1',status:'UNKNOWN',candidates:[]};
  },
 });
 t.after(()=>transport.close());
 const request=async(method,params={},headers=transport.settings.headers)=>{
  const response=await fetch(transport.settings.url,{method:'POST',headers:{...headers,'Content-Type':'application/json'},
   body:JSON.stringify({jsonrpc:'2.0',id:1,method,params})});
  return response.ok?(await response.json()).result:response.status;
 };
 const invoke=async(overrides={})=>{
  const result=await request('tools/call',{name:'analyze_evidence',arguments:args,
   _meta:{runtimeNative:{nativeToolCallId:'call',nativeSessionId:session.nativeSessionId,epoch:session.epoch}},...overrides});
  return {error:result.isError,status:JSON.parse(result.content[0].text).status};
 };
 assert.equal(await request('tools/list',{},{}),401);
 assert.equal((await request('tools/list')).tools[0].name,'analyze_evidence');
 assert.deepEqual(await invoke({arguments:{...args,targetStatisticType:'COUNTER'}}),{error:true,status:'DENIED'});
 permitted=false;
 assert.deepEqual(await invoke(),{error:true,status:'DENIED'});
 assert.deepEqual(observations.map(e=>e.type),['evidence.mcp.registered']);
 permitted=true;
 assert.deepEqual(await invoke(),{error:false,status:'UNKNOWN'});
 assert.equal(audit[0].toolCallId,'call');assert.equal(audit[0].sourceEventId,'7');
 assert.equal(observations[1].type,'evidence.mcp.dispatched');
 assert.equal(observations[1].payload.toolCallId,'call');
 assert.equal(observations[1].payload.argumentsSha256,audit[0].argumentsSha256);
 assert.doesNotMatch(JSON.stringify(observations),/Current rows|inventory/);
 const wire=JSON.stringify({content:[{type:'text',text:JSON.stringify(audit[0].result)}],isError:false});
 const receipt={toolCallId:'call',receiptSha256:audit[0].receiptSha256,status:'UNKNOWN'};
 assert.deepEqual(evidenceModelReceipts({messages:[{role:'user',content:wire},{role:'tool',tool_call_id:'call',content:wire}]}),[receipt]);
 assert.deepEqual(evidenceModelReceipts({input:[{type:'function_call_output',call_id:'call',output:wire}]}),[receipt]);
 assert.deepEqual(evidenceModelReceipts({messages:[{role:'assistant',content:wire}]}),[]);
 config.analysisObservation={mode:'PROJECTED'};
 assert.deepEqual(await invoke(),{error:true,status:'DENIED'});
 assert.equal(checked,1);
});

test('catalog search requires the same signed catalog disclosure and a matching native invocation',async t=>{
 const workspace=await mkdtemp(join(tmpdir(),'catalog-mcp-'));
 t.after(()=>rm(workspace,{recursive:true,force:true}));
 await mkdir(join(workspace,'input'));
 const deliveryBinding={taskId:'task',tenantId:'tenant',runId:'run',inputSnapshotVersion:'snapshot'};
 const catalog='input/data/0/data-supply-manifest.json';
 await writeFile(join(workspace,'input/manifest.json'),JSON.stringify({schemaVersion:'coding_node_input.v1',
  ...deliveryBinding,files:[{path:catalog,sha256:'b'.repeat(64),objectVersion:'version'}]}));
 const config={evidenceTool:true,analysisMetadataPath:catalog,deliveryBinding,toolPermissions:[catalogSearchToolName]};
 const session={id:'session',taskId:'native-task',nativeSessionId:'core-session',epoch:'epoch',status:'running',workspace};
 const args={query:'power output',offset:0};
 const event={eventType:'tool.started',sessionId:'session',taskId:'native-task',epoch:'epoch',
  payload:{toolName:catalogSearchToolName,toolCallId:'search-1',input:args}};
 let executions=0;
 const transport=await startEvidenceMcp(session,config,{
  readEvents:()=>[event],approved:id=>id==='search-1',audit:()=>assert.fail('Search is not evidence verification'),
  run:async(_path,_config,_sha,request,_previous,_signal,search)=>{
   assert.equal(search,true);assert.deepEqual(request,args);executions++;
   return {status:'FOUND',candidates:[{datasetReference:'metering'}]};
  },
 });
 t.after(()=>transport.close());
 async function rpc(method,params){
  const reply=await fetch(transport.settings.url,{method:'POST',headers:{...transport.settings.headers,
   'Content-Type':'application/json'},body:JSON.stringify({jsonrpc:'2.0',id:1,method,params})});
  return (await reply.json()).result;
 }
 assert.deepEqual((await rpc('tools/list',{})).tools.map(tool=>tool.name),['analyze_evidence','search_catalog']);
 const params={name:'search_catalog',arguments:args,_meta:{runtimeNative:{
  nativeToolCallId:'search-1',nativeSessionId:'core-session',epoch:'epoch'}}};
 assert.equal((await rpc('tools/call',{...params,arguments:{query:'mismatched'}})).isError,true);
 assert.equal((await rpc('tools/call',params)).isError,false);
 config.analysisObservation={mode:'PROJECTED'};
 assert.equal((await rpc('tools/call',params)).isError,true);
 assert.equal(executions,1);
});
