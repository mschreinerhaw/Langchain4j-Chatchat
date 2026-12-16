import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createHash} from 'node:crypto';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';
import {templateWorkflowTools, workflowPath, permitsNativeBrokerRequest} from '../src/task-contract.mjs';
import {stageNativeDownload} from '../src/native-capability-files.mjs';
import {executeWorkflow} from '../src/workflow-approval.mjs';

test('a Java continuation survives a restart and never changes the approved execution',async()=>{
 const id='a'.repeat(64), calls=[];
 const pending=new Response(null,{status:202,headers:{'X-Workflow-Wait':id}});
 const reply=await executeWorkflow(async key=>{
  calls.push(key);
  if(calls.length===1)return pending;
  if(calls.length===2)throw new TypeError('connection lost');
  if(calls.length===3)return new Response(null,{status:503});
  return new Response('ok');
 },new AbortController().signal,()=>true,async()=>{});
 assert.deepEqual(calls,[undefined,id,id,id]);
 assert.equal(await reply.text(),'ok');
});

test('no retry on unknown initial outcome, swapped execution or stopped task',async()=>{
 const signal=new AbortController().signal;
 let calls=0;
 await assert.rejects(executeWorkflow(async()=>{calls++;throw new TypeError('lost');},signal,()=>true));
 assert.equal(calls,1);
 const send=async key=>new Response(null,{status:202,headers:{'X-Workflow-Wait':(key?'b':'a').repeat(64)}});
 await assert.rejects(executeWorkflow(send,signal,()=>true,async()=>{}),/Invalid workflow/);
 await assert.rejects(executeWorkflow(send,signal,()=>false),/no longer active/);
});

test('workflow is a distinct six-tool remote capability, never inherited by studio or planning',()=>{
 const config={engineType:'OPENCODE',toolPermissions:['read_files'],runtimeTools:[...templateWorkflowTools,'document_search']};
 const grant=openCodeWorkerPermissions(config,'runtime-analysis');
 assert.deepEqual(grant.resources,['document_search']);
 assert.equal(grant.permissions.filter(p=>p.action.startsWith('template_workflow_')).length,6);
 assert(permitsNativeBrokerRequest(config,'POST',workflowPath));
 assert(!permitsNativeBrokerRequest(config,'GET',workflowPath));
 for(const c of [{...config,openCodeStudio:'SQL'},{...config,runtimeTools:templateWorkflowTools.slice(1)}]){
  assert(!permitsNativeBrokerRequest(c,'POST',workflowPath));
  assert(!openCodeWorkerPermissions(c,'runtime-analysis').workflows);
 }
 assert(!openCodeWorkerPermissions(config,'runtime-planning').workflows);
});

test('workflow downloads are verified and the payload is removed before model delivery',async t=>{
 const dir=await mkdtemp(join(tmpdir(),'mcp-'));
 t.after(()=>rm(dir,{recursive:true,force:true}));
 const bytes=Buffer.from('[{"a":1}]');
 const value={status:'OK',sha256:createHash('sha256').update(bytes).digest('hex'),size:bytes.length,
   content:bytes.toString('base64'),content_type:'application/json'};
 const first=await stageNativeDownload(dir,value,{workflow:true});
 assert.equal(first.content,undefined);
 assert.equal(first.source,'AUTHORIZED_TEMPLATE_WORKFLOW');
 assert.deepEqual(await readFile(join(dir,'downloads',value.sha256+'.json')),bytes);
 assert.deepEqual(await stageNativeDownload(dir,value,{workflow:true}),first);
 await assert.rejects(stageNativeDownload(dir,{...value,content:'AAAA'},{workflow:true}));
 await assert.rejects(stageNativeDownload(dir,{...value,content_type:'text/html'},{workflow:true}));
});
