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
  const first=await preview('汇总.csv');
  assert.equal(first.exitCode,0,first.stderr);
  const second=await preview(path);
  assert.equal(second.cached,true);
  assert.equal(first.stdout,second.stdout);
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
