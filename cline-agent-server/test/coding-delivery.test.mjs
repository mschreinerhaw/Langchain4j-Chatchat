import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtemp,mkdir,rm,symlink,writeFile} from 'node:fs/promises';
import {dirname,join} from 'node:path';
import {tmpdir} from 'node:os';
import {codingDeliveryInventory,discoverCodingDelivery} from '../src/coding-delivery.mjs';
test('a generic signed report task completes with a newly produced CSV alone',{skip:process.platform!=='linux'},async()=>{
 const root=await mkdtemp(join(tmpdir(),'coding-output-'));
 try{
  const rule={directory:'output',type:'REPORT',formats:['md','html'],htmlCompanions:{CHART:['png'],AUXILIARY:['csv']}};
  await mkdir(join(root,'output/exports'),{recursive:true});
  await writeFile(join(root,'old.md'),'unrelated workspace report');
  await writeFile(join(root,'output/exports/existing.csv'),'id,total\n1,8\n');
  const baseline=await codingDeliveryInventory(root,['REPORT','AUXILIARY'],{outputRule:rule});
  await assert.rejects(discoverCodingDelivery(root,['REPORT'],baseline,[],rule),{code:'CODING_ARTIFACT_REQUIRED'});
  await writeFile(join(root,'output/exports/质量.csv'),'id,total\n1,9\n');
  assert.deepEqual(await discoverCodingDelivery(root,['REPORT'],baseline,[],rule),
    [{path:'output/exports/质量.csv',type:'AUXILIARY'}]);
 }finally{await rm(root,{recursive:true,force:true});}
});
import {buildDeliveryManifest} from '../src/delivery-manifest.mjs';

test('web continuation includes unchanged assets but no removed or input files',{skip:process.platform!=='linux'},async t=>{
 const {root,put}=await setup(t);
 const rule={directory:'output',type:'REPORT',formats:['html'],htmlCompanions:{AUXILIARY:['js','css']}};
 await put('output/index.html','<script src="app.js"></script>');
 await put('output/app.js','init()');
 await put('output/theme.css','body{}');
 await put('output/input.js','sensitive');
 const base=await codingDeliveryInventory(root,['REPORT','AUXILIARY'],{outputRule:rule});
 const input=[createHash('sha256').update('sensitive').digest('hex')];
 await assert.rejects(discoverCodingDelivery(root,['REPORT'],base,input,rule),{code:'CODING_ARTIFACT_REQUIRED'});
 await rm(join(root,'output/theme.css'));
 await put('output/index.html','<h1>V2</h1><script src="app.js"></script>');
 assert.deepEqual((await discoverCodingDelivery(root,['REPORT'],base,input,rule)).map(f=>f.path),
  ['output/app.js','output/index.html']);
});

async function setup(t){
 const root=await mkdtemp(join(tmpdir(),'coding-delivery-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const put=async(path,contents)=>{const file=join(root,path);await mkdir(dirname(file),{recursive:true});await writeFile(file,contents);};
 return {root,put};
}

test('Coding delivery uses the original inventory and ignores authored protocol bytes', {skip:process.platform!=='linux'},async t=>{
 const {root,put}=await setup(t);
 await put('src/existing.py','original');
 await put('src/base.py','unchanged');
 const types=['SOURCE','TEST'];
 const baseline=await codingDeliveryInventory(root,types);
 await put('src/existing.py','modified');
 await put('src/other.py','new');
 await put('tests/test_other.py','test content');
 await put('delivery_manifest.json','{"schema":"wrong","files":[]}');
 await put('input/data/input.py','private input');
 await put('src/copied.py','private input');
 await put('src/credentials.py','credential');
 await put('.env','token');
 await put('dist/bundle.js','cache');
 const inputs=[createHash('sha256').update('private input').digest('hex')];
 const files=await discoverCodingDelivery(root,types,baseline,inputs);
 assert.deepEqual(files,[{path:'src/existing.py',type:'SOURCE'},{path:'src/other.py',type:'SOURCE'},{path:'tests/test_other.py',type:'TEST'}]);
 const session={status:'turn_completed',id:'session',epoch:'epoch',taskId:'turn',journal:{events:[
  {eventType:'turn.completed',eventId:'1',epoch:'epoch',taskId:'turn'}]}};
 const binding={taskId:'signed-task',runId:'run',tenantId:'tenant',inputSnapshotVersion:'v1',deliveryVersion:'v1'};
 const manifest=await buildDeliveryManifest({workspace:root,binding,session,files});
 assert.equal(manifest.schemaVersion,'coding_node_delivery.v1');
 assert.equal(manifest.taskId,'signed-task');
 assert.equal(manifest.artifacts[0].size,8);
 assert.equal(manifest.artifacts[0].sha256,createHash('sha256').update('modified').digest('hex'));
});

test('missing content is distinguished from an unsafe candidate or unrelated data', {skip:process.platform!=='linux'},async t=>{
 const {root,put}=await setup(t);
 await put('raw.json','{}');
 await put('output/report/new.pdf','report');
 await assert.rejects(discoverCodingDelivery(root,['RESULT','REPORT'],[]),{code:'CODING_ARTIFACT_REQUIRED'});
 await put('output/result/new.json','{}');
 assert.equal((await discoverCodingDelivery(root,['RESULT','REPORT'],[])).length,2);
 await symlink(join(root,'raw.json'),join(root,'output/result/link.json'));
 await assert.rejects(discoverCodingDelivery(root,['RESULT','REPORT'],[]),/Linked Coding artifact denied/);
});

test('source delivery includes new tests without treating tests as implementation',async t=>{
 const {root,put}=await setup(t);
 await put('tests/test_unit.py','assert True');
 await assert.rejects(discoverCodingDelivery(root,['SOURCE'],[]),{code:'CODING_ARTIFACT_REQUIRED'});
 await put('src/core.py','def answer(): return None');
 assert.deepEqual(await discoverCodingDelivery(root,['SOURCE'],[]),[
  {path:'src/core.py',type:'SOURCE'},
  {path:'tests/test_unit.py',type:'TEST'},
 ]);
});
