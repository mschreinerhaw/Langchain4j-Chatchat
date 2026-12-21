// Run inside a disposable worker with an empty /workspace.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdirSync, writeFileSync} from 'node:fs';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';

process.chdir('/workspace');
mkdirSync('/tmp/state');
mkdirSync('input/data/0',{recursive:true});
const path='input/data/0/汇总.csv';
const contents='a,b\n1,2';
writeFileSync(path,contents);
writeFileSync('input/data/0/private.csv',contents);
const manifest=files=>writeFileSync('input/manifest.json',JSON.stringify({
  schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'s1',files
}));
manifest([{path,size:Buffer.byteLength(contents),objectVersion:'v1',
  sha256:createHash('sha256').update(contents).digest('hex')}]);
const child=spawn(process.execPath,[fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url)),
  '--create-source','--dataset-profile','--progress-dir','/tmp/state'],{stdio:['pipe','pipe','inherit']});
const lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
let id=0;
async function call(name,args={}) {
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/call',params:{name,arguments:args}})+'\n');
  const reply=JSON.parse((await lines.next()).value);
  assert.equal(reply.id,id);
  return JSON.parse(reply.result.content[0].text);
}
const preview=name=>call('execute',{module:'analysis_sdk',args:['--preview',name]});
try {
  assert.deepEqual((await call('status')).inputs.snapshots,[{path,bytes:contents.length}]);
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/list'})+'\n');
  const catalog=JSON.parse((await lines.next()).value).result.tools;
  assert.ok(catalog.some(t=>t.name==='files'));
  assert.equal((await call('files')).files[0].path,path);
  const first=await preview('汇总.csv');
  assert.equal(first.exitCode,0,first.stderr);
  const second=await preview(path);
  assert.equal(second.cached,true);
  assert.equal(first.stdout,second.stdout);
  const compact=await call('files',{name:path});
  assert.equal(compact.cached,true);
  assert.equal(compact.rows,undefined);
  const full=await call('files',{name:path,full:true});
  assert.deepEqual(full.rows,[[1,2]]);
  const size=value=>Buffer.byteLength(JSON.stringify(value));
  assert.ok(size(compact)<size(full));
  console.log('Full and repeated preview bytes',size(full),size(compact));
  const script={path:'work/once.py',source:'print(1)'};
  assert.equal((await call('execute',script)).exitCode,0);
  assert.match((await call('execute',script)).error,/Identical script/);
  writeFileSync(path,'a,b\n3,4');
  assert.match((await preview(path)).error,/SCHEMA_MISMATCH/);
  writeFileSync(path,contents);
  assert.equal((await preview(path)).exitCode,0);
  manifest([]);
  assert.match((await preview(path)).error,/DATASET_NOT_FOUND/);
  assert.deepEqual((await call('status')).inputs.snapshots,[]);
  console.log('Preview reuse, file replacement and revocation passed');
} finally {
  child.stdin.end();
}
