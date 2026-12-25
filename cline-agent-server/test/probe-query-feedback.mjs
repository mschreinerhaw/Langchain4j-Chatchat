import {spawn} from 'node:child_process';
import {mkdirSync,writeFileSync,chownSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';
// Run in a fresh disposable Worker container with --network none --user 0.
// The trusted marker matches the production hook. Drop privileges before any tool access.
process.chdir('/workspace');
process.env.OPENCODE_CONFIG='/tmp/test';
writeFileSync('/tmp/test.progress',JSON.stringify({id:'test',progressDir:'/tmp/state'}),{mode:0o444});
process.setgid(10001);process.setuid(10001);
const hooks={};
const plugin=await import('/opt/runtime-os/coding-node/service/src/opencode-analysis/index.mjs');
await plugin.default.setup({tool:{hook:(k,v)=>hooks[k]=v}});
mkdirSync('/tmp/state');mkdirSync('input/data/0',{recursive:true});
const path='input/data/0/t.csv',csv='k,name\n'+Array.from({length:87},(_,i)=>i+',text'+i).join('\n');
writeFileSync(path,csv);
writeFileSync('input/manifest.json',JSON.stringify({schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'s1',files:[{path,size:Buffer.byteLength(csv),objectVersion:'v1',sha256:createHash('sha256').update(csv).digest('hex')}]}));
const proc=spawn(process.execPath,['/opt/runtime-os/coding-node/service/src/opencode-python.mjs','--dashboard','--engine-limits','1,1,96,24','--create-source','--dataset-profile','--progress-dir','/tmp/state'],{stdio:['pipe','pipe','inherit']});
const lines=createInterface({input:proc.stdout})[Symbol.asyncIterator]();
let id=0;
async function rpc(name,args={}){
 proc.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/call',params:{name,arguments:args}})+'\n');
 const reply=JSON.parse((await lines.next()).value);
 if(reply.error||reply.result.isError)throw Error(JSON.stringify(reply).slice(0,480));
 return JSON.parse(reply.result.content[0].text);
}
try{
 const t=(await rpc('analysis_catalog')).tables[0].tableName;
 const sql="SELECT k,repeat(name,20) as label FROM "+t+" ORDER BY k";
 for(const suffix of ['', ' OFFSET 3',' LIMIT 15 OFFSET 6']){
 const q=sql+suffix,r=await rpc('analysis_query',{sql:q});
 console.log(r.rows,r.preview?.length,r.resultTable,r.pagination?.kind);
 const result={content:[{type:'text',text:JSON.stringify(r.preview)}]};
 await hooks['execute.after']({sessionID:'test',tool:'execute',status:'completed',input:{code:'const out = await tools.runtime_python_analysis_query({sql:'+JSON.stringify(q)+'});return JSON.stringify(out.preview);'},result});
 const metadata=JSON.parse(result.content[0].text.split('[Runtime query] ')[1]);
 assert.equal(metadata.rows,r.rows);
 assert.equal(metadata.previewComplete,r.previewComplete);
 assert.equal(metadata.resultTable,r.resultTable);
 if(suffix)assert.equal(metadata.pagination.resultTable,r.pagination.resultTable);
 if(suffix)assert.ok(r.pagination?.resultTable);
 if(!suffix){
 const page=await rpc('files',{operation:'content',name:r.resultRef.path,startRow:12,rowCount:5});
 assert.deepEqual(JSON.parse(page.text).map(x=>x.k),[12,13,14,15,16]);console.log('range ok');
 }
 }
const last=await rpc('analysis_query',{sql:'SELECT k FROM '+t+' ORDER BY k'});
const file={operation:'content',name:last.resultRef.path,startRow:0,rowCount:3};
await assert.rejects(rpc('files',{...file,offset:0}),/INVALID_REQUEST/);
writeFileSync(file.name,'[]');
await assert.rejects(rpc('files',file),/SCHEMA_MISMATCH/);
}finally{proc.kill()}
