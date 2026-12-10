import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,writeFile,symlink,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {buildDeliveryManifest,discoverContractDelivery} from '../src/delivery-manifest.mjs';
const binding={taskId:'task-1',runId:'run-2',tenantId:'tenant-3',inputSnapshotVersion:'snapshot-4',deliveryVersion:'delivery-5'};
const session={id:'session',epoch:'epoch',status:'turn_completed',journal:{events:[{eventId:'1',epoch:'epoch',eventType:'tool.completed'},{eventId:'2',epoch:'epoch',eventType:'turn.completed'}]}};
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

test('signed Markdown report discovers optional PNG companions without requiring HTML', async () => {
 const root = await mkdtemp(join(tmpdir(),'markdown-delivery-'));
 const rule = {directory:'output/report',type:'REPORT',formats:['md'],minCount:1,maxCount:1,
  htmlCompanions:{CHART:['png']}};
 try {
  await mkdir(join(root,'output/report/charts'),{recursive:true});
  await writeFile(join(root,'output/report/report.md'),'# Report');
  assert.deepEqual(await discoverContractDelivery(root,[rule]),[{path:'output/report/report.md',type:'REPORT'}]);
  await writeFile(join(root,'output/report/charts/trend.png'),'PNG fixture');
  assert.deepEqual(await discoverContractDelivery(root,[rule]),[
   {path:'output/report/charts/trend.png',type:'CHART'}, {path:'output/report/report.md',type:'REPORT'},
  ]);
  await writeFile(join(root,'output/report/script.js'),'unexpected');
  await assert.rejects(discoverContractDelivery(root,[rule]),/Unsupported file format/);
 } finally { await rm(root,{recursive:true,force:true}); }
});
