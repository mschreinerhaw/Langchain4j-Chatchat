import assert from 'node:assert/strict';
import test from 'node:test';
import { openCodeQuestions } from '../src/opencode-questions.mjs';
import { openCodeWorkerPermissions } from '../src/opencode-worker.mjs';

const root = 'ses_question';
const form = {
  id:'frm_question',sessionID:root,metadata:{kind:'question',private:'ignore'},
  fields:[{key:'q0',type:'string',title:'Period',description:'Which period?',custom:true,options:[]}],
};
const nativeConflict = Object.assign(new Error('Native form already settled'),{nativeStatus:409});

test('native forms are projected only for their owning session', async () => {
  const scoped = openCodeQuestions({
    sessionPath:id=>'/api/session/'+id,
    async call() { return {data:[form,{...form,id:'frm_other',sessionID:'ses_other'}]}; },
  },root);
  assert.deepEqual(await scoped.list(),[{id:form.id,fields:[{key:'q0',type:'string',title:'Period',
    description:'Which period?',options:[]}]}]);
});

test('an identical native question response can be retried but cannot be overwritten', async () => {
  let state;
  const native = {
    sessionPath:id=>'/api/session/'+id,
    async call(path,{method,body}) {
      if (!method) return {data:{...form,state}};
      if (state) throw nativeConflict;
      state = {status:'answered',answer:body.answer};
    },
  };
  const scoped = openCodeQuestions(native,root);
  const answer = {id:form.id,dismiss:false,answer:{q0:'Morning'}};
  await assert.rejects(scoped.respond({...answer,answer:{injected:'Night'}}),{status:400});
  assert.deepEqual(await scoped.respond(answer),await scoped.respond(answer));
  await assert.rejects(scoped.respond({...answer,answer:{q0:'Evening'}}),{status:409});
  await assert.rejects(scoped.respond({id:form.id,dismiss:true}),{status:400});
});

test('Code Mode is available only with an authorized interactive resource catalog', () => {
  const eligible = {toolPermissions:['read_files','python_execute'],openCodeQuestions:true,
    runtimeTools:['web_search','document_search','execute_published_template']};
  const {permissions,resources,codeMode} = openCodeWorkerPermissions(eligible,'runtime-analysis');
  assert.deepEqual(resources,['web_search','document_search']);
  assert.equal(codeMode,true);
  assert(permissions.some(rule=>rule.action==='execute'&&rule.effect==='allow'));
  assert(permissions.some(rule=>rule.action==='webfetch'&&rule.effect==='deny'));
  assert(!permissions.some(rule=>rule.action==='shell'&&rule.effect==='allow'));
  const silent=openCodeWorkerPermissions({...eligible,openCodeQuestions:false},'runtime-analysis');
  assert.equal(silent.codeMode,true);
  assert(!permissions.some(p=>p.action==='opencode_api'));
  const granted=openCodeWorkerPermissions({...eligible,toolPermissions:[...eligible.toolPermissions,'skills'],
    openCodeOciShell:true},'runtime-analysis');
  assert.deepEqual(granted.permissions.filter(p=>p.action==='opencode_api'),
    [{action:'opencode_api',resource:'GET /api/skill',effect:'allow'}]);
  assert(granted.permissions.some(p=>p.action==='external_directory'&&p.effect==='deny'));
  for(const child of Object.values(granted.profiles).filter(p=>p.mode==='subagent')){
    assert.equal(child.permissions[0].effect,'deny');
    assert(!child.permissions.some(p=>p.action==='opencode_api'));
  }
  assert(!silent.permissions.some(rule=>rule.action==='question'));
  assert.equal(openCodeWorkerPermissions(eligible,'runtime-planning').codeMode,false);
});

test('native direct schemas mirror only granted Code Mode resources', async()=>{
  const {resourceServers}=await import('../src/opencode-worker.mjs');
  const {permissions}=openCodeWorkerPermissions({toolPermissions:[],runtimeTools:['document_search'],openCodeQuestions:true},'runtime-analysis');
  assert.deepEqual(permissions.filter(p=>p.action.startsWith('runtime_direct_')).map(p=>p.action),['runtime_direct_document_search']);
  const servers=resourceServers(true,'test');
  assert.deepEqual(servers.runtime_direct,{...servers.runtime_resources,codemode:false});
  assert.equal(resourceServers(false,'test').runtime_direct,undefined);
  const tagged=resourceServers(true,'test','trace');
  assert.equal(tagged.runtime_resources.headers['x-runtime-resource-channel'],'trace');
  assert.equal(tagged.runtime_direct.headers['x-runtime-resource-channel'],'trace');
});

test('image exposure does not widen the grant or depend on questions',async()=>{
  const {resourceServers}=await import('../src/opencode-worker.mjs');
  for(const mode of ['direct','code','dual']){
    const policy=openCodeWorkerPermissions({toolPermissions:[],runtimeTools:['document_search']},'runtime-analysis',[],mode);
    const {codeMode,directAlias,resources}=policy;
    assert.deepEqual(resources,['document_search']);
    assert.equal(codeMode,mode!=='direct');
    assert.equal(directAlias,mode==='dual');
    const servers=resourceServers(codeMode,'test',undefined,directAlias);
    assert.equal(!!servers.runtime_direct,directAlias);
    assert.equal(servers.runtime_resources.codemode,codeMode);
  }
});
