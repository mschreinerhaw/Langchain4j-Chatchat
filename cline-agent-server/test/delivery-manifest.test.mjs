import test from 'node:test';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,writeFile,utimes,symlink,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {buildDeliveryManifest,discoverContractDelivery,selectContractPaths} from '../src/delivery-manifest.mjs';
test('OpenCode registers newest same-format report last even with earlier filename',async t=>{
 const root=await mkdtemp(join(tmpdir(),'versions-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 await mkdir(join(root,'output'));
 const rules=[{directory:'output',type:'REPORT',formats:['html'],minCount:1,maxCount:10,htmlCompanions:{}}];
 for(const [name,time] of [['a',300],['z',100],['b',200]]){
  const path=join(root,'output',name+'.html');
  await writeFile(path,name);
  await utimes(path,time,time);
 }
 const files=await discoverContractDelivery(root,rules,undefined,true);
 assert.deepEqual(files.map(f=>f.path),['output/z.html','output/b.html','output/a.html']);
});

test('auto discovery folds only digest-matched dashboard aliases and retains named files',async()=>{
 const root=await mkdtemp(join(tmpdir(),'dashboard-alias-'));
 const rules=[{directory:'output',type:'REPORT',formats:['html'],minCount:1,maxCount:10,htmlCompanions:{}}];
 try{
  await mkdir(join(root,'output'));
  const data='offline',sha=createHash('sha256').update(data).digest('hex');
  const generated='output/dashboard-'+sha.slice(0,16)+'.html';
  await writeFile(join(root,generated),data);
  assert.equal((await discoverContractDelivery(root,rules))[0].path,generated);
  for(const name of ['one','two','dashboard-0000000000000000'])
   await writeFile(join(root,'output',name+'.html'),data);
  const files=await discoverContractDelivery(root,rules);
  assert.equal(files.length,3);
  assert.ok(!files.some(f=>f.path===generated));
  await writeFile(join(root,generated),'edited!');
  assert.equal((await discoverContractDelivery(root,rules)).length,4);
 }finally{await rm(root,{force:true,recursive:true});}
});
const binding={taskId:'task-1',runId:'run-2',tenantId:'tenant-3',inputSnapshotVersion:'snapshot-4',deliveryVersion:'delivery-5'};
const session={id:'session',epoch:'epoch',status:'turn_completed',journal:{events:[{eventId:'1',epoch:'epoch',eventType:'tool.completed'},{eventId:'2',epoch:'epoch',eventType:'turn.completed'}]}};
test('file delivery discovers supported outputs by suffix without a report or a selection manifest',async()=>{
 const root=await mkdtemp(join(tmpdir(),'output-delivery-'));
 const rule={directory:'output',type:'REPORT',formats:['md','html','pdf'],minCount:1,maxCount:1000,
  htmlCompanions:{CHART:['png'],AUXILIARY:['csv','json']}};
 try{
  await mkdir(join(root,'output/monthly'),{recursive:true});
  await mkdir(join(root,'input'));
  await writeFile(join(root,'input/前次结论.md'),'input');
  await writeFile(join(root,'output/ignored.exe'),'unsupported');
  await writeFile(join(root,'output/empty.md'),'');
  await writeFile(join(root,'delivery_manifest.json'),'ignored old selection');
  await assert.rejects(discoverContractDelivery(root,[rule]),{code:'ARTIFACT_REQUIRED'});
  await writeFile(join(root,'output/monthly/trend.PNG'),'chart bytes');
  assert.deepEqual(await discoverContractDelivery(root,[rule]),[{path:'output/monthly/trend.PNG',type:'CHART'}]);
  await writeFile(join(root,'output/质检分析.MD'),'# Quality');
  await writeFile(join(root,'output/monthly/另一份报告.md'),'# Details');
  await writeFile(join(root,'output/指标.csv'),'count\n4');
  const files=await discoverContractDelivery(root,[rule]);
  assert.deepEqual(files,[
   {path:'output/monthly/trend.PNG',type:'CHART'},
   {path:'output/monthly/另一份报告.md',type:'REPORT'},
   {path:'output/指标.csv',type:'AUXILIARY'},
   {path:'output/质检分析.MD',type:'REPORT'}
  ]);
  const result=await buildDeliveryManifest({workspace:root,binding,session,files});
  assert.equal(result.artifacts.length,4);
  assert.ok(result.artifacts.every(file=>file.size>0&&file.sha256.length===64));
 }finally{await rm(root,{recursive:true,force:true});}
});
test('dynamic business project paths and native receipts; no fixed analysis.py',async()=>{
 const root=await mkdtemp(join(tmpdir(),'delivery-'));
 try{await mkdir(join(root,'account'));await writeFile(join(root,'account','profit.py'),'print(42)');
 const result=await buildDeliveryManifest({workspace:root,binding,session,files:[{path:'account/profit.py',type:'SOURCE'}]});
 assert.equal(result.artifacts[0].size,9);assert.equal(result.artifacts[0].sha256.length,64);assert.equal(result.nativeReceipts.length,2);assert.equal(result.acceptanceStatus,'PENDING_RUNTIME_VALIDATION');
 }finally{await rm(root,{recursive:true,force:true});}
});
test('reject cancelled sessions, fabricated completion, traversal and input publication',async()=>{
 for(const status of ['cancelled','running','recoverable','failed'])await assert.rejects(buildDeliveryManifest({workspace:'.',binding,session:{...session,status},files:[]}),/not completed/);
 for(const path of ['../x','/tmp/x','input/source.parquet','logs/x','x/../a','x\\a'])await assert.rejects(buildDeliveryManifest({workspace:'.',binding,session,files:[{path,type:'SOURCE'}]}));
});
test('reject symlink artifacts even when the linked file exists',async t=>{
 const root=await mkdtemp(join(tmpdir(),'delivery-'));try{
 await writeFile(join(root,'real.py'),'ok');
 try{await symlink(join(root,'real.py'),join(root,'link.py'));}catch(e){if(e.code==='EPERM'){t.skip('Windows symlink privilege unavailable');return;}throw e;}
 await assert.rejects(buildDeliveryManifest({workspace:root,binding,session,files:[{path:'link.py',type:'SOURCE'}]}),/Symlink/);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('OpenCode selects a deterministic report and archives other signed originals', async () => {
 const root=await mkdtemp(join(tmpdir(),'preferred-report-'));
 const rule={directory:'output/report',type:'REPORT',formats:['md','html'],minCount:1,maxCount:1,
  htmlCompanions:{CHART:['png'],AUXILIARY:['js']}};
 try{
  await mkdir(join(root,'output/report/charts'),{recursive:true});
  const originals={'z.md':'# Extra','report.md':'# Preferred','analysis.html':'<p>HTML</p>',
   'charts/first.png':'first chart','charts/second.png':'second chart','interactivity.js':'// kept'};
  for(const [path,bytes] of Object.entries(originals))await writeFile(join(root,'output/report',path),bytes);
  await assert.rejects(discoverContractDelivery(root,[rule]),/exactly one REPORT/);
  for(const primary of ['analysis.html','report.md']){
   const files=await discoverContractDelivery(root,[rule],undefined,true);
   const result=await buildDeliveryManifest({workspace:root,binding,session,files});
   assert.equal(result.artifacts.length,primary==='analysis.html'?6:5);
   assert.deepEqual(files.filter(file=>file.type==='REPORT').map(file=>file.path),['output/report/'+primary]);
   assert.equal(files.filter(file=>file.type==='CHART').length,2);
   assert.ok(result.artifacts.every(file=>file.size===Buffer.byteLength(originals[file.path.slice(14)])));
   if(primary==='analysis.html')await rm(join(root,'output/report',primary));
  }
  await writeFile(join(root,'output/report','unsafe.exe'),'not signed');
  assert.ok(!(await discoverContractDelivery(root,[rule],undefined,true)).some(file=>file.path.endsWith('.exe')));
 }finally{await rm(root,{recursive:true,force:true});}
});

test('signed visual report discovers either entry format and preserves the delivered bytes', async () => {
 const root = await mkdtemp(join(tmpdir(),'markdown-delivery-'));
 const rule = {directory:'output/report',type:'REPORT',formats:['md','html'],minCount:1,maxCount:1,
  htmlCompanions:{CHART:['png']}};
 try {
  await mkdir(join(root,'output/report/charts'),{recursive:true});
  await writeFile(join(root,'output/report/report.md'),'# Report');
  assert.deepEqual(await discoverContractDelivery(root,[rule]),[{path:'output/report/report.md',type:'REPORT'}]);
  await writeFile(join(root,'output/report/charts/trend.png'),'PNG fixture');
  assert.deepEqual(await discoverContractDelivery(root,[rule]),[
   {path:'output/report/charts/trend.png',type:'CHART'}, {path:'output/report/report.md',type:'REPORT'},
  ]);
  await rm(join(root,'output/report/report.md'));
  await writeFile(join(root,'output/report/answer.html'),'<h1>Report</h1>');
  const selection=await selectContractPaths(root,[rule],['output/report/answer.html','output/report/charts/trend.png']);
  const files=await discoverContractDelivery(root,[rule],selection);
  const receipt=await buildDeliveryManifest({workspace:root,binding,session,files});
  assert.equal(receipt.artifacts.find(file=>file.type==='REPORT').path,'output/report/answer.html');
  assert.equal(receipt.artifacts.find(file=>file.type==='REPORT').size,15);
  assert.equal(receipt.artifacts.find(file=>file.type==='CHART').sha256.length,64);
  await writeFile(join(root,'output/report/script.js'),'unexpected');
  await assert.rejects(discoverContractDelivery(root,[rule]),/Unsupported file format/);
 } finally { await rm(root,{recursive:true,force:true}); }
});

test('OpenCode preserves narrative JSON and query outputs within the signed count', async t=>{
 const root=await mkdtemp(join(tmpdir(),'json-report-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const dir=join(root,'output/result');
 await mkdir(dir,{recursive:true});
 const rule={directory:'output/result',type:'RESULT',formats:['json'],minCount:1,maxCount:1000,htmlCompanions:{}};
 await writeFile(join(dir,'summary.json'),JSON.stringify({reportMarkdown:'summary'}));
 for(let i=0;i<8;i++) await writeFile(join(dir,i+'.json'),JSON.stringify([{count:i}]));
 const files=await discoverContractDelivery(root,[rule],undefined,true);
 assert.equal(files.length,9);
 assert.ok(files.every(file=>file.type==='RESULT'));
 assert.ok(files.some(file=>file.path==='output/result/summary.json'));
 await assert.rejects(discoverContractDelivery(root,[{...rule,maxCount:1}],undefined,true),/exactly one RESULT/);
});
