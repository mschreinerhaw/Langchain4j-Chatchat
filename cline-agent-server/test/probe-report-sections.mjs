import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdirSync,writeFileSync,readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
const root='/opt/runtime-os/coding-node/service/src/';
process.chdir('/workspace');
mkdirSync('/tmp/state');
mkdirSync('input/data/0',{recursive:true});
const files=[];
function mount(path,data){
 writeFileSync(path,data);
 const sha256=createHash('sha256').update(data).digest('hex');
 files.push({path,sha256,size:Buffer.byteLength(data),objectVersion:'v1'});
 return files.at(-1);
}
const file=mount('input/data/0/source-1.jsonl','{"period":"A","n":4}\n{"period":"B","n":7}\n');
mount('input/data/0/data-supply-manifest.json',JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
 datasets:[{datasetReference:'data',path:file.path,format:'JSON_LINES',rowCount:2,bytes:file.size,sha256:file.sha256,
 inputStatus:'DELIVERED_SNAPSHOT',observedFields:['period','n']}]}));
writeFileSync('input/manifest.json',JSON.stringify({schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'s1',files}));
const query=render({sql:'SELECT period, n AS count FROM s1 ORDER BY period',tables:{s1:'data'}},'analysis_query');
assert.equal(query.reportBinding.tool,'runtime_python_frontend_generate_report');
assert.equal(query.reportBinding.draft.sections[0].tableRef,query.resultTable);
assert.equal(query.dashboardInputs.rowsSha256,query.resultRef.sha256);
const {rowsFile,rowsSha256}=query.dashboardInputs;
const spec={title:'Review',rowsFile,rowsSha256,x:'period',charts:[{type:'bar',y:'count'}],
 sections:[{title:'Findings',markdown:'**Summary** <script>throw Error()</script>'},
 {title:'Breakdown',rows:[{name:'A',n:2},{name:'B',n:1}],chart:{type:'pie',x:'name',y:'n'}},
 {title:'Notes',rows:[{key:'Note',value:'Independent'}]}]};
function render(args,name='dashboard'){
 const input=JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/call',params:{name,arguments:args}})+'\n';
 const r=JSON.parse(execFileSync(process.execPath,[root+'opencode-python.mjs','--engine-limits','1,1,96,24','--create-source','--dataset-profile','--progress-dir','/tmp/state','--dashboard'],{input})).result;
 return JSON.parse(r.content[0].text);
}
{
  const reportTool='frontend_generate_report';
  const sections=[{title:'Totals',component:'table',tableRef:query.resultTable,fields:['period','count']},
   ...Array.from({length:7},(_,i)=>({title:'Note '+i,component:'text',rows:['Evidence '+i]}))];
  const bad=render({title:'Review',sections:'[{"title":"unfinished"}'},reportTool);
  assert.equal(bad.code,'INVALID_REPORT_ARRAY');
  assert.ok(bad.recovery.shape.sections);
  const receipt=render({title:'Review',fileName:'review.html',sections:JSON.stringify(sections)+'}'},reportTool);
  assert.ok(receipt.report,JSON.stringify(receipt).slice(0,550));
  const report=receipt.report;
  const html=readFileSync(report.path,'utf8');
  assert.ok(html.includes('Evidence 6'));
  const steps=[{action:'text',selector:'body',value:'Evidence 6'}];
  const input=JSON.stringify({path:report.path,files:{[report.path]:html},viewport:['desktop'],steps});
  const result=JSON.parse(execFileSync(process.execPath,[root+'browser-preview.mjs'],{input,timeout:30000}));
  assert.equal(result.status,'PASSED',JSON.stringify(result).slice(-500));
  console.log(JSON.stringify({bytes:report.bytes,views:result.reports.map(r=>r.viewport)}));
}
const receipt=render(spec);
assert.ok(receipt.report,JSON.stringify(receipt));
const report=receipt.report;
assert.ok(report.browserSteps.some(step=>step.action==='chart'));
assert.deepEqual(report.chartTypes,['bar','pie']);
const html=readFileSync(report.path,'utf8');
assert.ok(!html.includes('<script>throw Error()</script>'));
assert.equal(render(spec).report.sha256,report.sha256);
const steps=[...report.browserSteps,{action:'text',selector:'main > article',value:'Summary'},{action:'text',selector:'main > article table',value:'Independent'}];
const input=JSON.stringify({path:report.path,files:{[report.path]:html},viewport:receipt.browserBatch.viewports,steps});
const result=JSON.parse(execFileSync(process.execPath,[root+'browser-preview.mjs'],{input,timeout:30000}));
assert.equal(result.status,'PASSED',JSON.stringify(result).slice(-800));
assert.deepEqual(result.reports.map(r=>r.viewport),['desktop']);
console.log(JSON.stringify({bytes:report.bytes,specBytes:JSON.stringify(spec).length,checks:steps.length,views:result.reports.map(r=>r.viewport)}));
