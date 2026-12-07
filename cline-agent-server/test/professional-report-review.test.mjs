import test from 'node:test';import assert from 'node:assert/strict';
import {mkdtemp,writeFile,rm} from 'node:fs/promises';import {tmpdir} from 'node:os';import {join} from 'node:path';
import {reviewProfessionalReports} from './professional-report-review-fixture.mjs';
import {buildDeliveryManifest} from '../src/delivery-manifest.mjs';
test('native delivery archives a report even when the optional research review rejects it',async()=>{
 const root=await mkdtemp(join(tmpdir(),'report-delivery-'));
 const previous=process.env.CLINE_PROFESSIONAL_REPORTS;
 try{
  process.env.CLINE_PROFESSIONAL_REPORTS='true';
  await writeFile(join(root,'report.html'),'<!doctype html><html><title>Analysis</title><p>Actual model output</p></html>');
  const files=[{path:'report.html',type:'REPORT'}];
  await assert.rejects(reviewProfessionalReports(root,files),/requires report_manifest/);
  const binding={taskId:'task',runId:'run',tenantId:'tenant',inputSnapshotVersion:'snapshot',deliveryVersion:'v1'};
  const session={id:'session',epoch:'epoch',status:'turn_completed',
   journal:{events:[{eventId:1,eventType:'turn.completed',epoch:'epoch'}]}};
  const manifest=await buildDeliveryManifest({workspace:root,binding,session,files});
  assert.equal(manifest.artifacts[0].path,'report.html');
  assert.match(manifest.artifacts[0].sha256,/^[a-f0-9]{64}$/);
 }finally{
  if(previous===undefined)delete process.env.CLINE_PROFESSIONAL_REPORTS;
  else process.env.CLINE_PROFESSIONAL_REPORTS=previous;
  await rm(root,{recursive:true,force:true});
 }
});
test('professional HTML requires companions while source-only delivery remains compatible',async()=>{
 await reviewProfessionalReports('.', [{path:'analysis.py',type:'SOURCE'}]);
 await assert.rejects(reviewProfessionalReports('.', [{path:'report.html',type:'REPORT'}]),/requires report_manifest/);
});
test('trusted delivery review detects wrong ranks despite model declaring quality passed',async()=>{
 const root=await mkdtemp(join(tmpdir(),'report-review-'));
 try{
 const files={'report_manifest.json':{schemaVersion:'professional-report.v1'},'quality_report.json':{status:'PASSED',errors:[],browserCheckedHtmlSha256:'html'},'evidence.json':{sources:[{id:'s',file:'source.json',sha256:'actual'}],metrics:[{id:'pe',value:[0,1],sourceIds:['s'],check:{op:'rank',inputs:[8,5],sourceInputs:[{sourceId:'s',path:[0]},{sourceId:'s',path:[1]}]}}]}};
 for(const [name,value]of Object.entries(files))await writeFile(join(root,name),JSON.stringify(value));
 await writeFile(join(root,'source.json'),JSON.stringify([8,5]));
 const artifacts=[...Object.keys(files).map(path=>({path})),{path:'report.html',sha256:'html'},{path:'source.json',sha256:'actual'}];
 await assert.rejects(reviewProfessionalReports(root,artifacts),/ranking mismatch/);
 files['evidence.json'].metrics[0].value=[1,0];await writeFile(join(root,'evidence.json'),JSON.stringify(files['evidence.json']));
 await reviewProfessionalReports(root,artifacts);
 files['evidence.json'].metrics.push({id:'unchecked',value:999,sourceIds:['s']});await writeFile(join(root,'evidence.json'),JSON.stringify(files['evidence.json']));
 await assert.rejects(reviewProfessionalReports(root,artifacts),/metric not independently checked/);
 files['evidence.json'].metrics.pop();
 const bound=files['evidence.json'].metrics[0].check.sourceInputs;
 delete files['evidence.json'].metrics[0].check.sourceInputs;await writeFile(join(root,'evidence.json'),JSON.stringify(files['evidence.json']));
 await assert.rejects(reviewProfessionalReports(root,artifacts),/not bound to source cells/);
 files['evidence.json'].metrics[0].check.sourceInputs=bound;await writeFile(join(root,'evidence.json'),JSON.stringify(files['evidence.json']));
 artifacts.at(-1).sha256='tampered';await assert.rejects(reviewProfessionalReports(root,artifacts),/hash missing/);
 }finally{await rm(root,{recursive:true,force:true});}
});
