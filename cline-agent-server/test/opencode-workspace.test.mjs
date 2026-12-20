import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { registerWorkspacePaths, restoredAliases } from '../src/opencode-workspace/index.mjs';

async function fixture(t, restore) {
  const root = await mkdtemp(join(tmpdir(), 'opencode-paths-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  await mkdir(join(root, 'work/tmp'), { recursive: true });
  const hooks = {};
  await registerWorkspacePaths({ hook(name, fn) { hooks[name] = fn; } }, root, restore);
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

test('restart rebinds only this session’s verified successful scratch writes', async t => {
  const tool=(path,status)=>({type:'tool',name:'write',state:{status,input:{path}}});
  const snapshot=await restoredAliases({async *history(id) {
    assert.equal(id,'first');
    yield {type:'assistant',content:[tool('/tmp/ok.py','completed'),tool('/tmp/bad.py','error'),
      tool('/tmp/../input/a','completed'),tool('/etc/file','completed')]};
  }},'first');
  assert.deepEqual(snapshot,{id:'first',paths:['/tmp/ok.py']});
  const {root,run}=await fixture(t,()=>snapshot);
  await writeFile(join(root,'work/tmp/ok.py'),'sample');
  assert.equal(run('/tmp/ok.py','read','second'),'/tmp/ok.py');
  assert.equal(run('/tmp/bad.py','read'),'/tmp/bad.py');
  assert.equal(run('/tmp/ok.py','runtime_python_execute'),'work/tmp/ok.py');
  assert.equal(run('/tmp/ok.py','edit'),'work/tmp/ok.py');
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

test('native reads keep their requested range, including omitted limits', async t => {
  const {root} = await fixture(t);
  const hooks = {};
  await registerWorkspacePaths({hook(name, fn) { hooks[name] = fn; }}, root);
  for (const input of [{path:'input/data.csv'}, {path:'work/report.txt',offset:700,limit:1800}]) {
    const event = {tool:'read',input:structuredClone(input)};
    hooks['execute.before'](event);
    assert.deepEqual(event.input,input);
  }
});

test('scratch scripts share relative and absolute spellings only after a successful write', async t => {
  const {root, run} = await fixture(t);
  for (const name of ['calc.py','scripts/explore.py']) {
    assert.equal(run(name,'runtime_python_execute'),name);
    assert.equal(run('/workspace/'+name),'work/'+name);
    assert.equal(run('./'+name,'runtime_python_execute'),'work/'+name);
    assert.equal(run(name,'read','other'),name);
  }
  await writeFile(join(root,'exists.py'),'original');
  for (const path of ['exists.py','input/calc.py','../calc.py','scripts/../a.py','scripts/data.csv'])
    assert.equal(run(path),path);
});

test('web files and previews use only verified task-local writes', async t => {
  const {root, run} = await fixture(t);
  const page = 'page one.html';
  assert.equal(run(page,'runtime_browser_test'),page);
  assert.equal(run(page),'work/'+page);
  await writeFile(join(root,'work',page),'<html></html>');
  assert.equal(run('/workspace/'+page,'runtime_browser_test'),'work/'+page);
  assert.equal(run(page,'runtime_browser_test','other'),page);
  assert.equal(run('./logic.js','runtime_browser_chunk'),'work/logic.js');
  assert.equal(run('style.css'),'work/style.css');
  await writeFile(join(root,'work','old.html'),'kept');
  for (const name of ['old.html','nested/page.html','input/index.html','../x.js','.config.js']) {
    assert.equal(run(name),name);
  }
});
