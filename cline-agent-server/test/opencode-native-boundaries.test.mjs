import assert from 'node:assert/strict';
import test from 'node:test';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';
import {permitsNativeBrokerRequest} from '../src/task-contract.mjs';
import compaction from '../src/opencode-compaction/index.mjs';

const contract = {
  engineType: 'OPENCODE', openCodeOciShell: true, openCodeQuestions: true,
  toolPermissions: ['read_files', 'editor', 'python_execute', 'skills'],
  runtimeTools: ['business_agents'],
};

test('task broker permits bound model discovery without exposing gateway inventory', () => {
  for (const route of ['chat/completions', 'responses'])
    assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/model/v1/' + route), true);
  assert(permitsNativeBrokerRequest(contract,'GET','/model/v1/model/info'));
  for (const route of ['models', 'model/info?all=1', 'model/info/'])
    assert.equal(permitsNativeBrokerRequest(contract, 'GET', '/model/v1/' + route), false);
});

test('native child profiles do not inherit delegation, editing or unrestricted shell', () => {
  const {profiles} = openCodeWorkerPermissions(contract, 'runtime-analysis',
    [{id: 'review', description: 'Review', prompt: 'Review inputs'}]);
  const children = Object.entries(profiles).filter(([, p]) => p.mode === 'subagent');
  assert(children.length >= 3);
  for (const [name, child] of children) {
    assert.deepEqual(child.permissions[0], {action:'*', resource:'*', effect:'deny'});
    const grants = child.permissions.filter(p => p.effect === 'allow').map(p => p.action);
    for (const action of ['*', 'subagent', 'edit', 'execute', 'runtime_python_execute'])
      assert(!grants.includes(action), name + ' grants ' + action);
    assert.equal(grants.includes('shell'), name === 'runtime-shell');
  }
});

test('Code Mode requires an analysis task, questions and an authorized resource', () => {
  const enabled = (changes, agent = 'runtime-analysis') =>
    openCodeWorkerPermissions({...contract, ...changes}, agent).codeMode;
  assert.equal(enabled({}), true);
  assert.equal(enabled({openCodeQuestions:false}), false);
  assert.equal(enabled({runtimeTools:['unknown']}), false);
  assert.equal(enabled({}, 'runtime-planning'), false);
});

test('compaction annotation stays on its own native request', async () => {
  let annotate;
  await compaction.setup({session:{hook(name, callback) {
    assert.equal(name, 'model.request');
    annotate = callback;
  }}});
  const requests = ['chat', 'compaction', 'chat'].map(kind => ({kind, headers:{}}));
  await Promise.all(requests.map(request => annotate(request)));
  assert.deepEqual(requests.map(r => r.headers), [{}, {'x-runtime-opencode-compaction':'1'}, {}]);
});
