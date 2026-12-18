import test from 'node:test';
import assert from 'node:assert/strict';
import {collaborationGrant,collaborationHooks,sessionTree,waitForCollaboration} from '../src/opencode-collaboration/index.mjs';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';

const root='ses_root', child='ses_child', leaf='ses_leaf';
const primary='runtime-analysis', reader='runtime-explore', review='runtime-review';
const config={toolPermissions:['editor','read_files','python_execute','skills'],openCodeCollaboration:true,openCodeOciShell:true};
const policy=changes=>openCodeWorkerPermissions({...config,...changes},primary);
const call=(id,sessionID=root,agent=primary,target=reader,session)=>({
  id,sessionID,agent,tool:'subagent',messageID:'msg_one',input:{agent:target,sessionID:session},
});
const success=(event,sessionID)=>({...event,status:'completed',result:{metadata:{sessionID}}});
const grant={root,turn:'msg_one',children:[],roles:[reader,'runtime-shell']};

test('collaboration needs opt-in and signed workspace grants; only reader may delegate one level',()=>{
  for(const change of [{openCodeCollaboration:false},{openCodeStudio:'SQL'},{toolPermissions:['read_files']}])
    assert.equal(policy(change).collaboration,false);
  for(const agent of ['runtime-coding','runtime-planning','runtime-attachments'])
    assert.equal(openCodeWorkerPermissions(config,agent).collaboration,false);
  const {profiles,permissions}=policy({});
  assert(!permissions.some(p=>p.resource===review));
  for(const name of [reader,review,'runtime-shell']) {
    const allowed=profiles[name].permissions.filter(p=>p.effect==='allow');
    assert.deepEqual(allowed.filter(p=>p.action==='subagent').map(p=>p.resource),name===reader?[review]:[]);
    if(name===review) assert.deepEqual(allowed.map(p=>p.action),['read','skill']);
  }
});

test('accept direct follow-ups only, with no agent switching, model overrides or replay',()=>{
  let active=grant;
  const hooks=collaborationHooks(()=>active);
  const first=call('one');
  hooks.before(first);
  const follow=call('follow',root,primary,reader,child);
  assert.throws(()=>hooks.before(follow));
  hooks.after(success(first,child));
  hooks.before(follow);
  hooks.after(success(follow,child));
  assert.throws(()=>hooks.before(follow));
  const nested=call('nested',child,reader,review);
  hooks.before(nested);
  hooks.after(success(nested,leaf));
  hooks.before(call('again',child,reader,review,leaf));
  for(const denied of [
    call('model'),call('other',root,primary,reader,'ses_other'),
    call('switch',root,primary,'runtime-shell',child),call('root',root,primary,review,leaf),
    call('deep',leaf,review,review),call('cross',child,reader,review,root),
    call('fake',child,primary,reader),call('fork','ses_fork',reader,review),
  ]) {
    if(denied.id==='model') denied.input.model='other/model';
    assert.throws(()=>hooks.before(denied));
  }
  active=undefined;
  assert.throws(()=>hooks.before(call('late')));
});

test('restored grants require creation receipts and preserve deduplication across restart', async()=>{
  const api={
    async children(id){return id===root?[child,'ses_orphan'].map(id=>({id,agent:reader,parentID:root})):[];},
    async *history(id){if(id!==root)return;yield {id:'msg_one',type:'assistant',content:[
      {name:'subagent',type:'tool',id:'one',state:{input:{agent:reader},status:'completed',metadata:{sessionID:child}}},
      {name:'subagent',type:'tool',id:'bad',state:{input:{agent:reader},status:'error',metadata:{sessionID:'ses_orphan'}}},
    ]};},
  };
  const restored=await collaborationGrant(api,root,'msg_two',policy({}).permissions,AbortSignal.timeout(1000));
  assert.deepEqual(restored.children.map(x=>x.id),[child]);
  const hooks=collaborationHooks(()=>restored);
  assert.throws(()=>hooks.before(call('one')));
  assert.throws(()=>hooks.before(call('orphan',root,primary,reader,'ses_orphan')));
  hooks.before(call('follow',root,primary,reader,child));
});

test('parallel creation slots and restored call limits are shared across descendants',()=>{
  const hooks=collaborationHooks(()=>grant);
  hooks.before(call('a'));
  hooks.before(call('b'));
  assert.throws(()=>hooks.before(call('c')),/session limit/);
  const restored=collaborationHooks(()=>({...grant,delivered:['a','b','c','d','e']}));
  assert.throws(()=>restored.before(call('later')),/delegation limit/);
});

test('wait for active grandchild and both parent summaries, respect cancellation and malformed ancestry',async()=>{
  const waits=[];
  const api={
    async children(id){
      if(id===root)return [{id:child,parentID:id,time:{busy:1,idle:2}}];
      if(id===child)return [{id:leaf,parentID:id,time:{busy:3,idle:waits.length?4:0}}];
      return [];
    },
    async wait(id){waits.push(id);},
  };
  await waitForCollaboration(api,root,AbortSignal.timeout(1000));
  assert.deepEqual(waits,[leaf,child,root]);
  await assert.rejects(waitForCollaboration(api,root,AbortSignal.abort()));
  for(const entry of [{id:root,parentID:root},{id:child,parentID:'ses_other'},{id:child,parentID:root,forkID:'ses_fork'}])
    await assert.rejects(sessionTree({children:async()=>[entry]},root));
});
