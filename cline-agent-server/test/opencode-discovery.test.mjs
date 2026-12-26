import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import test from 'node:test';
import {permitsNativeBrokerRequest} from '../src/task-contract.mjs';
import {partitionSkills,skillPins,skillPath,skillRpc,taskModelInfo,discoverTaskModel,runtimeProvider,
  waitForSkillCatalog} from '../src/opencode-discovery.mjs';
import {validateCreate} from '../src/worker-executor-policy.mjs';

const hash = text => createHash('sha256').update(text).digest('hex');
const card = (id,content='Verify inventory') => ({id,name:'audit',description:'复核数据',
  files:[{path:'SKILL.md',encoding:'utf8',content,sha256:hash(content)}]});
const rpc = (method, uri) => ({jsonrpc:'2.0',id:1,method,params:{uri}});

test('task directory publishes one model and no upstream credentials or URL', () => {
  const profile = {model:'team/model',baseUrl:'https://internal',apiKey:'sensitive',
    contextWindow:8192,maxTokens:2048,imageInput:true};
  assert.deepEqual(taskModelInfo(profile), {data:[{model_name:'team/model',model_info:{
    mode:'chat',supports_function_calling:true,supports_vision:true,
    max_input_tokens:8192,max_output_tokens:2048}}]});
  assert.equal(taskModelInfo({...profile,maxTokens:-1}).data[0].model_info.max_output_tokens,undefined);
  const provider=runtimeProvider(profile.model,{contextWindow:8192,maxOutputTokens:2048,imageInput:true});
  assert.equal(provider.discovery.format,'litellm');
  assert.equal(provider.models[profile.model].limit.output,2048);
  assert.equal(provider.settings.baseURL,'http://127.0.0.1:18329/model/v1');
});

test('gateway discovery forwards declared efforts without overriding Java or exposing gateway errors',async()=>{
  const profile={model:'test',baseUrl:'https://gateway/v1',contextWindow:32768,maxTokens:4096};
  const origins=new Set(['https://gateway']);
  const load=async (levels,effort,p=profile)=>{
    const model_info={mode:'chat',supports_reasoning:true,reasoning_effort_levels:levels,default_reasoning_effort:effort};
    const result=await discoverTaskModel(p,origins,async()=>Response.json({data:[{model_name:p.model,model_info}]}));
    return result.data[0].model_info;
  };
  const info=await load(['low','high','low','default','private'],'high');
  assert.deepEqual(info.reasoning_effort_levels,['low','high']);
  assert.equal(info.default_reasoning_effort,'high');
  assert.deepEqual((await load([],'medium')).reasoning_effort_levels,[]);
  assert.equal((await load(['low'],'high')).default_reasoning_effort,undefined);
  assert.equal((await load(['low'],'low',{...profile,requestedReasoningEffort:'off'})).reasoning_effort_levels,undefined);
  await assert.rejects(discoverTaskModel(profile,origins,async()=>new Response('private',{status:401})),
    error=>error.status===401&&!error.message.includes('private'));
});

test('gateway discovery narrows the directory without changing a signed model',async()=>{
  const profile={model:'chosen',baseUrl:'https://gateway/team/v1/',apiKey:'fixture',contextWindow:8192,maxTokens:2048};
  const origins=new Set(['https://gateway']);
  let calls=0;
  const chosen={model_name:'chosen',litellm_params:{api_key:'hidden'},model_info:{
    mode:'chat',max_input_tokens:16384,supports_function_calling:true,supports_reasoning:true,supports_vision:true}};
  const load = data => async (url,options)=>{
    calls++;
    assert.equal(url.href,'https://gateway/team/v1/model/info');
    assert.equal(options.redirect,'error');
    assert.equal(options.headers.authorization,'Bearer fixture');
    return Response.json({data});
  };
  await assert.rejects(discoverTaskModel(profile,new Set(),load([chosen])),/trusted/);
  assert.equal(calls,0);
  const result=await discoverTaskModel(profile,origins,load([chosen,{model_name:'other'}]));
  assert.deepEqual(result.data,[{model_name:'chosen',model_info:{
    mode:'chat',max_input_tokens:8192,max_output_tokens:2048,supports_function_calling:true,
    supports_reasoning:true,supports_vision:false}}]);
  const partial=await discoverTaskModel({...profile,contextWindow:undefined},origins,load([chosen]));
  assert.equal(partial.data[0].model_info.max_input_tokens,16384);
  await assert.rejects(discoverTaskModel({...profile,imageInput:true},origins,
    load([{...chosen,model_info:{mode:'chat'}}])),/image support/);
  await assert.rejects(discoverTaskModel(profile,origins,load([])),/missing/);
  await assert.rejects(discoverTaskModel(profile,origins,load([chosen,chosen])),/ambiguous/);
  await assert.rejects(discoverTaskModel({...profile,contextWindow:32768},origins,load([chosen])),/limits/);
  await assert.rejects(discoverTaskModel(profile,origins,async()=>new Response('',{status:403})),/unavailable/);
});

test('skill discovery requires a task grant and the exact POST route', () => {
  const denied={engineType:'OPENCODE',toolPermissions:[]};
  const allowed={...denied,toolPermissions:['skills']};
  assert(!permitsNativeBrokerRequest(denied,'POST',skillPath));
  assert(!permitsNativeBrokerRequest(allowed,'GET',skillPath));
  assert(!permitsNativeBrokerRequest(allowed,'POST',skillPath+'?tenant=other'));
  assert(permitsNativeBrokerRequest(allowed,'POST',skillPath));
  assert.throws(()=>validateCreate({workerId:'00000000-0000-4000-a000-000000000000',
    apiToken:'a'.repeat(64),brokerToken:'b'.repeat(64),editTool:'editor',
    resourceProfile:'standard',openCodeMcpSkills:'true'}),/Skills/);
});

test('workspace preserves manual and multi-file packages, and hash mismatches fail', () => {
  const manual=card('manual','---\nname: x\ndisable-model-invocation: true\n---\nmanual');
  const bundle=card('bundle');
  bundle.files.push({path:'refs/manual.md'});
  const {staged,entries}=partitionSkills([manual,bundle,card('a'),card('b')]);
  assert.deepEqual(staged,[manual,bundle]);
  assert.equal(entries.size,2);
  const changed=card('changed');
  changed.files[0].content='changed';
  assert.throws(()=>partitionSkills([changed]),/hash mismatch/);
  assert.throws(()=>partitionSkills([card('a'),card('a')]),/Duplicate/);
});

test('MCP lists only pinned metadata and verifies content again before reading',async()=>{
  const item=card('a','---\nname: original\ndescription: old\n---\n权限测试');
  const pins=skillPins(partitionSkills([item]).entries);
  let current=[item,card('b')];
  const audit=[];
  const call=(method,uri)=>skillRpc(rpc(method,uri),pins,async()=>current,row=>audit.push(row));
  const list=await call('skills/list');
  assert.equal(list.result.skills.length,1);
  assert.equal(list.result.cacheScope,'private');
  assert(!JSON.stringify(list).includes('权限测试'));
  const [skill]=list.result.skills;
  assert.deepEqual((await call('skills/get',skill.uri)).result.skill,skill);
  const [file]=(await call('resources/read',skill.uri)).result.contents;
  assert.equal('sha256:'+hash(file.text),pins[skill.uri]);
  assert.equal(Buffer.byteLength(file.text),skill.resources[0].size);
  assert(file.text.includes('权限测试'));
  assert.equal((await call('tools/call')).error.code,-32601);
  assert.equal((await call('resources/read','file:///etc/passwd')).error.code,-32002);
  current=[card('a','replacement')];
  assert.equal((await call('resources/read',skill.uri)).error.code,-32002);
  current=[];
  assert.deepEqual((await call('skills/list')).result.skills,[]);
  assert.equal((await call('resources/read',skill.uri)).error.code,-32002);
  assert.equal(audit.length,1);
  assert.equal(audit[0].skillId,item.id);
  assert.equal(audit[0].sha256,hash(file.text));
  assert.equal(audit[0].bytes,Buffer.byteLength(file.text));
  assert.equal(skill.frontmatter.description,item.name+' — '+item.description);
  assert(!JSON.stringify(audit).includes('权限测试'));
});

test('native catalog wait ignores unrelated skills and honors cancellation',async()=>{
  let calls=0;
  const api={call:async()=>({data:[{id:++calls===1?'other:demo':'runtime_skills:demo'}]})};
  await waitForSkillCatalog(api,AbortSignal.timeout(2000));
  assert.equal(calls,2);
  await assert.rejects(waitForSkillCatalog({call:async()=>({data:[]})},AbortSignal.abort()),{name:'AbortError'});
});
