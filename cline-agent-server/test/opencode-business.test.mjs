import test from 'node:test';
import assert from 'node:assert/strict';
import {calendarTools,calendarPath,permitsNativeBrokerRequest} from '../src/task-contract.mjs';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';

test('selected delegates have public calendar access without inherited business tools', () => {
  const directory = [{id:'analyst',description:'Review',prompt:'Review the question.'},
    {id:'*',description:'bad',prompt:'bad'}];
  const config = {toolPermissions:['read_files','python_execute','editor'],runtimeTools:['business_agents','python_programs']};
  const {profiles,permissions} = openCodeWorkerPermissions(config,'runtime-analysis',directory);
  assert.deepEqual(profiles['business-analyst'].permissions,[{action:'*',resource:'*',effect:'deny'},
    ...calendarTools.map(t=>({action:'system_calendar_'+t,resource:'*',effect:'allow'}))]);
  assert.equal(profiles['business-analyst'].mode,'subagent');
  assert.equal(profiles['business-*'],undefined);
  assert(permissions.some(p=>p.action==='subagent'&&p.resource==='business-analyst'));
  assert.equal(openCodeWorkerPermissions({...config,runtimeTools:[]},'runtime-analysis',directory).profiles['business-analyst'],undefined);
  assert.equal(openCodeWorkerPermissions(config,'runtime-planning',directory).profiles['business-analyst'],undefined);
});

test('calendar is read-only and available without a business grant for every native profile',()=>{
  const config={engineType:'OPENCODE',toolPermissions:[],runtimeTools:[]};
  assert(permitsNativeBrokerRequest(config,'POST',calendarPath));
  assert(!permitsNativeBrokerRequest(config,'GET',calendarPath));
  assert(!permitsNativeBrokerRequest(config,'POST',calendarPath+'/config'));
  assert(!permitsNativeBrokerRequest(config,'POST','/template-workflow/mcp'));
  assert.equal(new Set(calendarTools).size,9);
  for(const agent of ['runtime-analysis','runtime-planning','runtime-attachments']){
    const {permissions}=openCodeWorkerPermissions(config,agent);
    assert.deepEqual(permissions.filter(p=>p.action.startsWith('system_calendar_')).map(p=>p.action),
      calendarTools.map(name=>'system_calendar_'+name));
  }
});
