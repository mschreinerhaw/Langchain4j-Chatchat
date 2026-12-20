import {spawnSync} from 'node:child_process';
import {mkdirSync, writeFileSync, symlinkSync, readFileSync, renameSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';

// Run only inside a disposable worker with a fresh workspace.
process.chdir('/workspace');
for(const path of ['work','/tmp/state','/tmp/other']) mkdirSync(path);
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
const path='work/a.py';
writeFileSync(path,'from analysis_sdk import Report\nprint(1)');
const state=()=>call('status').files.find(f=>f.path===path);
assert.equal(state().execution,'unknown');
assert.equal(call('execute',{path}).exitCode,0);
assert.equal(state().execution,'succeeded');
const help=call('execute',{module:'analysis_sdk',args:['--report-help']});
assert.equal(help.progress.files.find(f=>f.path===path).execution,'succeeded');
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
assert.deepEqual(call('dashboard',{...spec,rowsFile:'work/table.json'}).report,report);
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
console.log('PASS',report);
