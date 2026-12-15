import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { registerWorkspacePaths } from '../src/opencode-workspace/index.mjs';

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'opencode-paths-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  await mkdir(join(root, 'work/tmp'), { recursive: true });
  const hooks = {};
  await registerWorkspacePaths({ hook(name, fn) { hooks[name] = fn; } }, root);
  function run(path, tool = 'write', sessionID = 'first', status = 'completed') {
    const event = { id: 'call', sessionID, tool, input: { path, content: 'sample' } };
    hooks['execute.before'](event);
    hooks['execute.after']({ ...event, status });
    assert.equal(event.input.content, 'sample');
    return event.input.path;
  }
  return { root, run };
}

test('scratch writes return task-local paths and only successful writes establish session aliases', async t => {
  const { root, run } = await fixture(t);
  const path = '/tmp/图表.py';
  assert.equal(run(path, 'read'), path);
  assert.equal(run(path, 'write', 'first', 'error'), 'work/tmp/图表.py');
  assert.equal(run(path, 'edit'), path);
  assert.equal(run(path), 'work/tmp/图表.py');
  await writeFile(join(root, 'work/tmp/图表.py'), 'sample');
  for (const tool of ['read', 'edit', 'write']) {
    assert.equal(run(path, tool), 'work/tmp/图表.py');
    assert.equal(run(path, tool, 'second'), path);
  }
  assert.equal(run('/work/sub/test.py'), 'work/sub/test.py');
  assert.equal(run('/output/report/result.md'), 'output/report/result.md');
  assert.equal(run('/mnt/data/book.xlsx'), 'work/mnt-data/book.xlsx');
  assert.equal(run('/var/tmp/test.py'), 'work/var-tmp/test.py');
});

test('never rewrite existing files, unknown roots, protected paths, shell or traversal', async t => {
  const { root, run } = await fixture(t);
  await writeFile(join(root, 'work/tmp/occupied.py'), 'original');
  for (const path of ['/tmp/occupied.py', '/etc/passwd', '/input/data/0', '/workspace/work/a',
    'work/a', '../a', '/tmp/../../input/key', '/tmp/.agents/a', '/tmp//a', '/tmp/..\\a',
    '/tmp/a\0b', '/tmp/', '/tmp/.env', '/output/../input/x', '/tmpx/a']) assert.equal(run(path), path);
  assert.equal(run('/tmp/a', 'shell'), '/tmp/a');
  await symlink(join(root, 'work'), join(root, 'work/tmp/linked'), 'junction');
  assert.equal(run('/tmp/linked/other'), '/tmp/linked/other');
});
