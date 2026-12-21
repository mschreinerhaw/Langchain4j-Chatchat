// Execute in the disposable offline worker with an empty writable /workspace.
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {appendFile, mkdir, readFile, writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const tool=fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url));
await mkdir('/workspace/work',{recursive:true});
async function execute(name,code){
 const path='work/'+name+'.py';
 await writeFile('/workspace/'+path,code,{flag:'wx'});
 return call({path});
}
function call(args,create=false,profile=false){
 const input=JSON.stringify({id:1,jsonrpc:'2.0',method:'tools/call',params:{name:'execute',arguments:args}})+'\n';
 const reply=JSON.parse(execFileSync(process.execPath,[tool,...(create?['--create-source']:[]),...(profile?['--dataset-profile']:[])],{input,encoding:'utf8',timeout:30000}));
 return JSON.parse(reply.result.content[0].text);
}
if(process.argv.includes('--readonly-root')){
 const r=call({path:'demo.py',source:`from pathlib import Path
with open("page.html","w") as page:
    page.write("head")
with Path("page.html").open("a") as page:
    page.write("tail")
assert Path("page.html").read_text()=="headtail"
Path("output/normal.html").write_text("normal")
print("ok")`},true);
 assert.equal(r.stdout.trim(),'ok',r.stderr);
 assert.equal(await readFile('/workspace/work/page.html','utf8'),'headtail');
 assert.equal(await readFile('/workspace/output/normal.html','utf8'),'normal');
 for (const [i,path] of ['page.html','input/x.html','../x.html'].entries()) {
  const denied=call({path:'deny'+i+'.py',source:'open("'+path+'","w").write("bad")'},true);
  assert.notEqual(denied.exitCode,0);
 }
 assert.equal(await readFile('/workspace/work/page.html','utf8'),'headtail');
 console.log('Read-only workspace web output and conflict isolation passed');
 process.exit(0);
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

const inline={source:'with open("work/count","a") as f: f.write("1")\nprint(42)'};
assert.match(call(inline).error,/not authorized/);
for (const args of [{path:null},{path:''},{path:'../out.py'},{module:'analysis_sdk'},{args:[]},{source:' '},{source:'x'.repeat(16385)}])
  assert.equal(call({...inline,...args},true).status,'FAILED');
const first=call(inline,true);
assert.equal(first.stdout.trim(),'42',first.error);
assert.match(first.scriptPath,/^work\/inline-[a-f0-9]{64}\.py$/);
assert.equal(await readFile('/workspace/'+first.scriptPath,'utf8'),inline.source);
assert.match(call(inline,true).error,/already exists/);
assert.equal(await readFile('/workspace/work/count','utf8'),'1');
assert.notEqual(call({source:'print(43)'},true).scriptPath,first.scriptPath);

const script={path:'work/fresh.py',source:'print(42)'};
assert.match(call({path:script.path}).error,/not found/);
assert.equal(call(script).status,'FAILED');
for (const path of ['input/a.py','work/../a.py','work/sub/a.py','work/a.js'])
  assert.equal(call({...script,path},true).status,'FAILED');
assert.equal(call(script,true).stdout.trim(),'42');
assert.match(call({...script,source:'print(0)'},true).error,/already exists/);
assert.equal(call({path:script.path}).stdout.trim(),'42');
console.log('Verified creation scope, execution and overwrite protection');

const bare=call({path:'sample.py',source:'print(6*7)'},true);
assert.equal(bare.scriptPath,'work/sample.py');
assert.equal(bare.stdout.trim(),'42');
assert.equal(call({path:'/workspace/sample.py'},true).stdout.trim(),'42');
assert.equal(call({path:'./sample.py',source:'print(0)'},true).status,'FAILED');
assert.equal(call({path:'/workspace/work/new.py',source:'print(9)'},true).stdout.trim(),'9');
await mkdir('/workspace/input/data/0',{recursive:true});
const path='input/data/0/source-1.jsonl';
const snapshot='{"amount":5}\n{"amount":7}\n';
const bound=(path,body)=>({path,objectVersion:'1',size:Buffer.byteLength(body),sha256:createHash('sha256').update(body).digest('hex')});
const data=bound(path,snapshot);
const manifestPath='input/data/0/data-supply-manifest.json';
const manifest=JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',datasets:[
 {...data,datasetReference:'ds-A',format:'JSON_LINES',bytes:data.size,rowCount:2,inputStatus:'AVAILABLE'}]});
await writeFile('/workspace/'+path,snapshot);
await writeFile('/workspace/'+manifestPath,manifest);
await writeFile('/workspace/input/manifest.json',JSON.stringify({schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'1',
 files:[data,bound(manifestPath,manifest)]}));
assert.equal(call({path},true).status,'FAILED');
assert.equal(call({path,source:'print(0)'},true,true).status,'FAILED');
const profile=call({path},false,true);
assert.equal(profile.exitCode,0,JSON.stringify(profile));
assert.equal(JSON.parse(profile.stdout).evidence.datasetReference,'ds-A');
assert.equal(call({path:manifestPath},false,true).status,'FAILED');
await appendFile('/workspace/'+path,' ');
assert.equal(call({path},false,true).status,'FAILED');
console.log('Verified bare source, read-only registered snapshot profile, unregistered path and tamper rejection');
