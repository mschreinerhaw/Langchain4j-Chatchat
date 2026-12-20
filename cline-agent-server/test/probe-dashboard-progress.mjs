import {spawnSync} from 'node:child_process';
import {mkdirSync, writeFileSync, symlinkSync, readFileSync, renameSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';

// Run only inside a disposable worker with a fresh workspace.
process.chdir('/workspace');
for(const path of ['/tmp/state','/tmp/other']) mkdirSync(path);
const args=['--create-source','--dataset-profile','--progress-dir','/tmp/state','--dashboard'];
function rpc(name,values={},flags=args){
  const req={jsonrpc:'2.0',id:1,method:name?'tools/call':'tools/list',params:{name,arguments:values}};
  const proc=spawnSync(process.execPath,[fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url)),...flags],
    {encoding:'utf8',input:JSON.stringify(req)+'\n'});
  assert.equal(proc.status,0,proc.stderr);
  return JSON.parse(proc.stdout);
}
const call=(...args)=>JSON.parse(rpc(...args).result.content[0].text);
assert.deepEqual(rpc(null,{},[]).result.tools.map(t=>t.name),['execute']);
assert.ok(rpc('dashboard',{},args.slice(0,-1)).error);
assert.match(call('execute',{path:'analysis_sdk'}).error,/without path/);
mkdirSync('input/data/0',{recursive:true});
writeFileSync('input/data/0/source-1.jsonl','{}');
symlinkSync('/etc/passwd','input/data/0/source-2.jsonl');
const initial=call('status');
assert.equal(initial.directories.work,'empty');
assert.equal(initial.directories['output/result'],'empty');
assert.equal(initial.directories['output/chart'],'missing');
assert.deepEqual(initial.inputs.snapshots,[{path:'input/data/0/source-1.jsonl',bytes:2}]);
const path='work/a.py';
writeFileSync(path,'from analysis_sdk import Report\nprint(1)');
const state=()=>call('status').files.find(f=>f.path===path);
assert.equal(state().execution,'unknown');
assert.equal(call('execute',{path}).exitCode,0);
assert.equal(state().execution,'succeeded');
const help=call('execute',{module:'analysis_sdk',args:['--report-help']});
assert.equal(help.progress.files.find(f=>f.path===path).execution,'succeeded');
const queries=[false,false,true].map((fullHelp,id)=>JSON.stringify({id,method:'tools/call',
  params:{name:'execute',arguments:{module:'analysis_sdk',args:['--report-help'],fullHelp}}}));
const series=spawnSync(process.execPath,[fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url)),...args],
  {encoding:'utf8',input:queries.join('\n')+'\n'});
const [first,second,third]=series.stdout.trim().split('\n').map(line=>JSON.parse(JSON.parse(line).result.content[0].text));
assert.equal(second.cached,true);
assert.ok(second.stdout.length<first.stdout.length);
assert.equal(first.stdout,third.stdout);
writeFileSync(path,'raise ValueError()');
assert.equal(state().execution,'changed');
assert.equal(call('execute',{path}).exitCode,1);
assert.equal(state().execution,'failed');
const rows=[{period:'P1',group:'A',value:2,change:null},{period:'P2',group:'B',value:4,change:5}];
const spec={title:'Overview',x:'period',filters:['group'],charts:[{type:'line',y:'value'},{type:'bar',y:'change'}]};
const {report}=call('dashboard',{...spec,rows});
assert.ok(report, JSON.stringify(call('status')));
assert.equal(report.selectors.detailsTab,'[role=tab]:last-child');
assert.deepEqual(report.selectors.filters,["[data-column='1']"]);
assert.deepEqual(report.bindings,{axis:'period',dropdowns:['group'],fixed:[],aggregates:[]});
assert.equal(createHash('sha256').update(readFileSync(report.path)).digest('hex'),report.sha256);
writeFileSync('work/table.json',JSON.stringify(rows));
assert.equal(call('dashboard',{...spec,rowsFile:'work/table.json'}).report.sha256,report.sha256);
assert.equal(call('status').files.find(f=>f.path===report.path).sdkMarkup,'dashboard');
symlinkSync('table.json','work/link.json');
for(const bad of [{rowsFile:'work/link.json'},{rowsFile:'../a.json'},{rows,script:'alert()'},{rows,x:'missing'}])
  assert.ok(rpc('dashboard',{...spec,...bad}).result.isError);
assert.deepEqual(call('status',{},args.map(v=>v==='/tmp/state'?'/tmp/other':v)).receipts,[]);
const moved='output/renamed.html';
renameSync(report.path,moved);
// Move the render receipt outside the eight most recent calls.
for(let i=0;i<5;i++) assert.equal(call('execute',{path}).exitCode,1);
const snapshot=call('status');
assert.equal(snapshot.receipts.length,8);
assert.ok(snapshot.receipts.every(r=>!r.report));
const restored=snapshot.dashboards;
assert.deepEqual(restored[0].paths,[moved]);
assert.deepEqual(restored[0].chartTypes,['line','bar']);
assert.deepEqual(restored[0].bindings,report.bindings);
assert.deepEqual(restored[0].selectors,report.selectors);
writeFileSync(moved,'changed');
assert.deepEqual(call('status').dashboards,[]);
const {progressStore}=await import('../src/analysis-progress.mjs');
const store=await progressStore('/tmp/state');
assert.equal(store.browser('0'.repeat(64),{status:'FAILED'}),undefined);
assert.equal(store.browser(report.sha256,{status:'PASSED',viewport:'phone'}),undefined);
const controls=store.browser(report.sha256,{status:'FAILED',viewport:'desktop'});
assert.deepEqual(controls.steps,report.browserSteps);
assert.equal(controls.previousPass.viewport,'phone');
assert.deepEqual(controls.options,[['A','B']]);
assert.deepEqual(store.checks(report.sha256),report.browserSteps);
assert.throws(()=>store.checks('0'.repeat(64)),/No matching/);
writeFileSync(path,'import json\nwith open("output/result/computed.json","w") as f: json.dump({"series":'+JSON.stringify(rows).replace('null','None')+'}, f)');
const execution=call('execute',{path});
assert.equal(execution.exitCode,0);
const dataset=execution.dashboardInputs[0];
assert.equal(dataset.arguments.rowsFile,'output/result/computed.json');
assert.equal(dataset.arguments.rowsKey,'series');
assert.equal(dataset.count,2);
assert.deepEqual(dataset.columns,['period','group','value','change']);
assert.ok(!JSON.stringify(execution.dashboardInputs).includes('P1'));
const reuse={...spec,...dataset.arguments};
assert.equal(call('dashboard',reuse).report.sha256,report.sha256);
const result=call('status').dashboards[0];
assert.equal(result.sourceState,'matched');
assert.deepEqual(result.source,{mode:'file',...dataset.arguments});
writeFileSync(dataset.arguments.rowsFile,'[]');
assert.equal(call('status').dashboards[0].sourceState,'changed');
assert.ok(rpc('dashboard',reuse).result.isError);
const {bundle}=await import('../src/browser-bundle.mjs');
for(const viewport of ['desktop','phone']){
  const project=await bundle({path:report.path,viewport});
  const input={...JSON.parse(project.input),steps:store.checks(project.entrySha256)};
  const rendered=spawnSync(process.execPath,[fileURLToPath(new URL('../src/browser-preview.mjs',import.meta.url))],
    {input:JSON.stringify(input),encoding:'utf8',maxBuffer:6*1024*1024,timeout:35000});
  assert.equal(rendered.status,0,rendered.stderr);
  const preview=JSON.parse(rendered.stdout);
  assert.equal(preview.status,'PASSED',JSON.stringify(preview.errors));
  assert.equal(preview.results.length,report.browserSteps.length);
  console.log(viewport,preview.status,preview.results.length);
}
console.log('PASS',report);
