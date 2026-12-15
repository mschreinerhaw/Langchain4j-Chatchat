import test from 'node:test';
import assert from 'node:assert/strict';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';

test('only selected delegates get a profile and no inherited tools', () => {
  const directory = [{id:'analyst',description:'Review',prompt:'Review the question.'},
    {id:'*',description:'bad',prompt:'bad'}];
  const config = {toolPermissions:['read_files','python_execute','editor'],runtimeTools:['business_agents','python_programs']};
  const {profiles,permissions} = openCodeWorkerPermissions(config,'runtime-analysis',directory);
  assert.deepEqual(profiles['business-analyst'].permissions,[{action:'*',resource:'*',effect:'deny'}]);
  assert.equal(profiles['business-analyst'].mode,'subagent');
  assert.equal(profiles['business-*'],undefined);
  assert(permissions.some(p=>p.action==='subagent'&&p.resource==='business-analyst'));
  assert.equal(openCodeWorkerPermissions({...config,runtimeTools:[]},'runtime-analysis',directory).profiles['business-analyst'],undefined);
  assert.equal(openCodeWorkerPermissions(config,'runtime-planning',directory).profiles['business-analyst'],undefined);
});
