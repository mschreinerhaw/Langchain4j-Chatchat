// Disposable network-free Worker only. Run as uid 10001 with tmpfs /workspace,
// /run/runtime-os/oci-shell and a root-owned OPENCODE_CONFIG.progress fixture
// containing {"id":"root","progressDir":"/tmp/state"}.
import assert from 'node:assert/strict';
import {desktopProof,deliveryCheck,htmlReportOnly} from '../src/delivery-browser.mjs';
import {spawnSync,spawn} from 'node:child_process';
import {createServer} from 'node:net';
import {once} from 'node:events';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {mkdirSync,appendFileSync} from 'node:fs';
import plugin from '../src/opencode-analysis/index.mjs';
import {writeFrame} from '../src/oci-shell-wire.mjs';

process.chdir('/workspace');
mkdirSync('/tmp/state');
const script=name=>fileURLToPath(new URL('../src/'+name+'.mjs',import.meta.url));
const message=(id,name,args)=>JSON.stringify({id,method:'tools/call',params:{name,arguments:args}})+'\n';
const flags=['--progress-dir','/tmp/state','--report-rule',JSON.stringify({minCount:1,formats:['html','md']})];
const render=spawnSync(process.execPath,[script('opencode-python'),...flags,'--create-source','--dataset-profile','--dashboard'],
  {encoding:'utf8',input:message(1,'dashboard',{title:'Test',rows:[{x:'a',y:1},{x:'b',y:2}],x:'x',charts:[{type:'line',y:'y'}]})});
const {report,browserBatch}=JSON.parse(JSON.parse(render.stdout).result.content[0].text);
assert.ok(report);
let launches=0;
const server=createServer({allowHalfOpen:true},async socket=>{
  const chunks=[];
  socket.on('data',chunk=>chunks.push(chunk));
  await once(socket,'end');
  const raw=Buffer.concat(chunks);
  launches++;
  await writeFrame(socket,4,Buffer.from([1]));
  const result=spawnSync(process.execPath,[script('browser-preview')],{
    input:raw.subarray(raw.indexOf(10)+1),timeout:35000,maxBuffer:6*1024*1024});
  assert.equal(result.status,0);
  await writeFrame(socket,1,result.stdout);
  await writeFrame(socket,3,Buffer.from([0]));
  socket.end();
});
server.listen('/run/runtime-os/oci-shell/execution.sock');
await once(server,'listening');
const desktopOnly=process.argv.includes('--desktop-only');
const child=spawn(process.execPath,[script('opencode-browser'),'--browser-only',...flags,...(desktopOnly?['--desktop-only']:[])]);
const lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
let id=0;
async function check(overrides={}){
  child.stdin.write(message(++id,'test',{path:report.path,dashboardChecks:true,...overrides}));
  const reply=JSON.parse((await lines.next()).value);
  if(reply.error)return reply.error;
  const result=JSON.parse(reply.result.content[0].text);
  assert.equal(result.status,'PASSED',JSON.stringify(result.errors));
  return result;
}
try {
  const initial=await check();
  assert.ok(initial.screenshot);
  assert.deepEqual(initial.outputSnapshot.platformRule,{directory:'output',minimumReports:1,alternativeFormats:['html','md']});
  assert.equal(initial.outputSnapshot.observed[0].browserHistory.desktop,'succeeded');
  assert.equal((await check()).reused,true);
  assert.equal(launches,1);
  if(desktopOnly){
    const legacy=await check({viewports:['desktop','phone'],dashboardChecks:false,
      steps:[{viewport:'phone',action:'text',selector:'body',value:'never-match'}]});
    assert.deepEqual(legacy.reports.map(r=>r.viewport),['desktop']);
    assert.equal((await check({viewport:'phone',fresh:true})).viewport,'desktop');
    assert.deepEqual(Object.keys(legacy.outputSnapshot.observed[0].browserHistory),['desktop']);
    const rule={type:'REPORT',directory:'output',formats:['html','md'],minCount:1};
    const cfg={chartOutputMode:'HTML_JS',deliveryRules:[rule]};
    assert.ok(htmlReportOnly(cfg));
    assert.ok(!htmlReportOnly({...cfg,deliveryRules:[rule,{type:'RESULT'}]}));
    assert.ok(!htmlReportOnly({...cfg,chartOutputMode:'MARKDOWN_PNG'}));
    assert.ok(!htmlReportOnly({...cfg,nativeAnalysisText:true}));
    assert.ok(!htmlReportOnly({...cfg,deliveryRules:[{...rule,minCount:2}]}));
    assert.match(initial.deliveryHint,/short answer/);
    const proof=desktopProof(JSON.stringify(initial));
    assert.ok(proof);
    assert.equal(desktopProof(JSON.stringify({...initial,status:'FAILED'})),undefined);
    assert.equal(desktopProof('truncated'),undefined);
    let renders=0;
    const verify=async()=>{renders++;return {status:'PASSED',errors:[]};};
    const hit=await deliveryCheck(verify,false,proof);
    assert.equal(hit.reused,true);
    assert.equal(renders,0);
    appendFileSync(report.path,'<!-- revision -->');
    const changed=await deliveryCheck(verify,false,proof);
    assert.equal(changed.reused,undefined);
    assert.equal(renders,1);
    console.log('PASS final desktop receipt reuse and changed-entry invalidation');
    console.log('PASS desktop-only report and legacy mobile requests');
  }else{
  const hooks={};
  const bus={hook(name,fn){hooks[name]=fn;}};
  await plugin.setup({session:bus,tool:bus});
  hooks['model.request']({kind:'compaction',sessionID:'root'});
  const result={content:[{type:'text',text:'raw'}]};
  hooks['execute.after']({sessionID:'root',tool:'glob',status:'completed',result});
  const state=JSON.parse(result.content[1].text);
  assert.equal(state.dashboards[0].checks[0].status,'succeeded');
  assert.equal(state.dashboards[0].path,report.path);
  assert.ok((await check({fresh:true})).screenshot);
  assert.ok((await check({viewport:'phone'})).screenshot);
  assert.ok((await check({dashboardChecks:false,steps:report.browserSteps})).screenshot);
  assert.equal(launches,4);
  const batch=await check({viewports:['phone','desktop','tablet']});
  assert.deepEqual(batch.executedViews,['tablet']);
  assert.equal(launches,5);
  const warm=await check({viewports:['desktop','phone','tablet']});
  assert.deepEqual(warm.executedViews,[]);
  const cold=await check({fresh:true,viewports:['desktop','phone','tablet']});
  assert.equal(cold.reports.length,3);
  console.log({sdkBatchMs:cold.elapsedMs,sdkWarmMs:warm.elapsedMs});
  assert.deepEqual(browserBatch,{path:report.path,viewports:['desktop'],dashboardChecks:true});
  const {copyFileSync}=await import('node:fs');
  copyFileSync(report.path,'work/copied.html');
  const copy=await check({...browserBatch,path:'work/copied.html'});
  assert.deepEqual(copy.executedViews,[]);
  assert.equal(copy.reports[0].checkedEntry,report.path);
  const path='work/incremental.html';
  appendFileSync(path,'<meta name="viewport" content="width=device-width"><script>if(innerWidth<500)document.head.append(Object.assign(document.createElement("script"),{src:"phone.js"}))</script><p>ready</p>');
  appendFileSync('work/phone.js','document.title="phone";');
  const options={path,dashboardChecks:false,viewports:['desktop','phone'],assets:['phone.js']};
  assert.deepEqual((await check(options)).executedViews,options.viewports);
  appendFileSync('work/phone.js',' ');
  assert.deepEqual((await check(options)).executedViews,['phone']);
  assert.deepEqual((await check(options)).executedViews,[]);
  const status=async()=> (await (await import('../src/analysis-progress.mjs')).progressStore('/tmp/state')).status();
  const steps=[{action:'text',selector:'body',value:'ready',viewport:'phone'}];
  const mixed=await check({...options,steps});
  assert.deepEqual(mixed.executedViews,['phone']);
  assert.deepEqual(mixed.reports.map(r=>r.verifiedSteps),[0,1]);
  assert.match((await check({...options,steps:[{...steps[0],viewport:'tablet'}]})).message,/viewport/);
  const custom='output/custom.html';
  copyFileSync(path,custom);
  const page=await check({...options,path:custom,assets:['work/phone.js'],viewports:['desktop']});
  assert.equal(page.outputSnapshot.observed.find(f=>f.path===custom).browserHistory.desktop,'succeeded');
  appendFileSync(custom,' ');
  assert.equal((await status()).files.find(f=>f.path===custom).browserHistory,undefined);
  appendFileSync(report.path,' ');
  assert.match((await check()).message,/No matching dashboard/);
  console.log('PASS: compact discovery, reuse, fresh, viewport, explicit steps and changed revision');
  }
} finally {
  child.stdin.end();
  server.close();
}
