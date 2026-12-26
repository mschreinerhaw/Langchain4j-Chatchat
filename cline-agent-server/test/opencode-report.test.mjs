import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, readFile, rm, writeFile, symlink, readdir} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {acceptsReportSections} from '../src/opencode-worker.mjs';

async function workspace(t) {
  const root = await mkdtemp(join(tmpdir(), 'report-'));
  t.after(() => rm(root, {recursive:true, force:true}));
  await mkdir(join(root, 'output'));
  return root;
}

test('only expose the writer for authorized single-report contracts', async t => {
  const root = await workspace(t);
  const config = {openCodeAgent:'runtime-analysis', toolPermissions:['editor'],
    analysisMetadataPath:'input/data/4/data-supply-manifest.json',
    deliveryRules:[{type:'RESULT',directory:'output/result',formats:['json'],maxCount:1}]};
  await mkdir(join(root,'input/data/4'), {recursive:true});
  const schema = {type:'object',required:['reportMarkdown'],properties:{reportMarkdown:{type:'string'}}};
  const save = () => writeFile(join(root,config.analysisMetadataPath),JSON.stringify({resultSchema:schema}));
  await save();
  assert.equal(await acceptsReportSections(config,root),true);
  for (const override of [{toolPermissions:[]},{nativeAnalysisText:true},{openCodeAgent:'runtime-coding'},{deliveryRules:[]}])
    assert.equal(await acceptsReportSections({...config,...override},root),false);
  config.deliveryRules[0].maxCount=1000;
  assert.equal(await acceptsReportSections(config,root),true);
  schema.required.push('dataset');
  await save();
  assert.equal(await acceptsReportSections(config,root),false);
});

function send(cwd, calls) {
  const input = calls.map(([index,markdown,final],id) => JSON.stringify({jsonrpc:'2.0',id,method:'tools/call',
    params:{name:'section',arguments:{index,markdown,final}}})).join('\n');
  const file = fileURLToPath(new URL('../src/opencode-report.py',import.meta.url));
  const child = spawnSync('python3',['-I','-B',file],{cwd,input,encoding:'utf8'});
  assert.equal(child.status,0,child.stderr);
  return child.stdout.trim().split('\n').map(line => !!JSON.parse(line).result.isError);
}

test('reject gaps, conflicting duplicates and overwrite, publish only on final', {skip:process.platform==='win32'},async t => {
  const cwd = await workspace(t);
  const first = [1,'一'.repeat(1500),false], last = [2,'two',true];
  assert.deepEqual(send(cwd,[first]),[false]);
  assert.deepEqual(await readdir(join(cwd,'output')),[]);
  assert.deepEqual(send(cwd,[last,[1,'x'.repeat(1601),false],first,first,[1,'x',false],last,last]),
    [true,true,false,false,true,false,false]);
  assert.deepEqual(send(cwd,[[1,'overwrite',true]]),[true]);
  assert.deepEqual(JSON.parse(await readFile(join(cwd,'output/result/result.json'),'utf8')),
    {reportMarkdown:first[1]+'\n\ntwo'});
});

test('never follow symlinked result directory', {skip:process.platform==='win32'},async t => {
  const cwd = await workspace(t);
  await symlink(cwd,join(cwd,'output/result'));
  assert.deepEqual(send(cwd,[[1,'text',true]]),[true]);
  assert.deepEqual(await readdir(cwd),['output']);
});
