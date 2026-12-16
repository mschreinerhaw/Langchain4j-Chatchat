// Execute in the disposable offline worker with an empty writable /workspace.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {appendFile, mkdir, readFile, writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const tool=fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url));
await mkdir('/workspace/work',{recursive:true});
async function execute(name,code){
 const path='work/'+name+'.py';
 await writeFile('/workspace/'+path,code,{flag:'wx'});
 const input=JSON.stringify({id:1,jsonrpc:'2.0',method:'tools/call',params:{name:'execute',arguments:{path}}})+'\n';
 const reply=JSON.parse(execFileSync(process.execPath,[tool],{input,encoding:'utf8',timeout:30000}));
 return JSON.parse(reply.result.content[0].text);
}
const initial=await execute('compute',`import json
with open("work/runs","a") as log:
    log.write("1")
print(json.dumps([n*n for n in range(2000)]))
`);
assert.equal(initial.exitCode,0);
const file=initial.stdoutFile;
assert.ok(file.bytes>4096);
const reuse=`import hashlib,json,pathlib
data=pathlib.Path(${JSON.stringify(file.path)}).read_bytes()
if hashlib.sha256(data).hexdigest()!=${JSON.stringify(file.sha256)}:
    raise ValueError("changed output")
print(sum(json.loads(data)))
`;
const sum=await execute('reuse',reuse);
assert.equal(sum.exitCode,0);
assert.equal(Number(sum.stdout),1999*2000*3999/6);
await appendFile('/workspace/'+file.path,' ');
const changed=await execute('reject',reuse);
assert.notEqual(changed.exitCode,0);
assert.match(changed.stderr,/changed output/);
assert.equal(await readFile('/workspace/work/runs','utf8'),'1');
console.log('Reused verified output, rejected modified bytes, one producer run');
