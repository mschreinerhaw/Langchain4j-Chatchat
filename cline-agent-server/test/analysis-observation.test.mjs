import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtemp,mkdir,rm,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {observationModelRoute,resolveAnalysisObservation,validateObservationGrants} from '../src/analysis-observation.mjs';
import {createAnalysisToolHooks} from '../scripts/analysis-tool-results.mjs';

const digest=body=>createHash('sha256').update(body).digest('hex');
const route=observationModelRoute({baseUrl:'https://model.example/v1',model:'test'});
const metadata='input/data/0/data-supply-manifest.json';
const contract={
 tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',modelProfile:'model',
 analysisMetadataPath:metadata,deliveryBinding:{inputSnapshotVersion:'snapshot-v1'},
 s3:{inputManifestSha256:digest('inputs')},
};
const purposes=['schema','sample','statistics','diagnostics'];
const grantBase={
 tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',modelProfile:'model',
 inputSnapshotVersion:'snapshot-v1',inputManifestSha256:contract.s3.inputManifestSha256,
 modelRouteSha256:route,expiresAt:'2099-01-01T00:00:00Z',
};
const input={path:'input/data/1/records.jsonl',objectVersion:'version-1',sha256:digest('approved\n')};

test('observation grant matches verified task identity, version, route and input inventory',()=>{
 const full={...grantBase,mode:'FULL',assets:[{...input,fields:['*'],purposes}]};
 const grants=validateObservationGrants([full]);
 assert.equal(resolveAnalysisObservation(contract,grants,route).mode,'FULL');
 for(const key of ['tenantId','userId','taskId','sessionId','modelProfile'])
  assert.equal(resolveAnalysisObservation({...contract,[key]:'foreign'},grants,route),undefined);
 assert.equal(resolveAnalysisObservation(contract,grants,digest('another route')),undefined);
 assert.equal(resolveAnalysisObservation({...contract,deliveryBinding:{inputSnapshotVersion:'snapshot-v2'}},grants,route),undefined);
 assert.equal(resolveAnalysisObservation({...contract,s3:{inputManifestSha256:digest('changed')}},grants,route),undefined);
 assert.equal(resolveAnalysisObservation(contract,grants,route,Date.parse('2099-02-01')).mode,'COMPUTE_ONLY');
 assert.throws(()=>validateObservationGrants([full,full]),/Duplicate/);
 assert.throws(()=>validateObservationGrants([{...full,assets:[{...input,fields:['secret'],purposes}]}]),/Invalid/);
});

test('native reads require immutable version, actual bytes and permitted projection fields and purposes',async t=>{
 const root=await mkdtemp(join(tmpdir(),'cline-observation-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 for(const dir of ['input/data/0','input/data/1','input/data/2','work'])
  await mkdir(join(root,dir),{recursive:true});
 const projection=JSON.stringify({schemaVersion:'analysis.observation-projection.v1',fields:{temperature:{schema:'number'}}});
 const projected={path:'input/data/2/approved.json',objectVersion:'projection-1',sha256:digest(projection)};
 await writeFile(join(root,metadata),'{}');
 await writeFile(join(root,input.path),'approved\n');
 await writeFile(join(root,projected.path),projection);
 await writeFile(join(root,'work/copied.json'),projection);
 const files=[{...input,size:9},{...projected,size:Buffer.byteLength(projection)}];
 const writeManifest=version=>writeFile(join(root,'input/manifest.json'),
  JSON.stringify({inputSnapshotVersion:version,files}));
 await writeManifest('snapshot-v1');
 const hook=(mode,assets=[])=>createAnalysisToolHooks(root,metadata,{},undefined,undefined,
  JSON.stringify({...grantBase,mode,assets}));
 const canRead=async (hooks,path)=>!(await hooks.beforeTool({toolCall:{toolName:'read_files'},input:path}))?.skip;
 const compute=hook('COMPUTE_ONLY');
 assert.equal(await canRead(compute,metadata),false);
 assert.equal(await canRead(compute,input.path),false);
 const full=hook('FULL',[{...input,fields:['*'],purposes}]);
 assert.equal(await canRead(full,input.path),true);
 await writeManifest('snapshot-other');
 assert.equal(await canRead(full,input.path),false);
 await writeManifest('snapshot-v1');
 const projectedHook=hook('PROJECTED',[{...projected,fields:['temperature'],purposes:['schema']}]);
 assert.equal(await canRead(projectedHook,projected.path),true);
 assert.equal(await canRead(projectedHook,metadata),false);
 assert.equal(await canRead(projectedHook,input.path),false);
 assert.equal(await canRead(projectedHook,'work/copied.json'),false);
 assert.equal(await canRead(hook('PROJECTED',[{...projected,fields:['temperature'],purposes:['sample']}]),projected.path),false);
 const command={toolCall:{toolName:'run_commands'},input:{commands:['python inspect.py']},
  result:{output:[{success:true,result:'PROTECTED_VALUE'}]}};
 assert.doesNotMatch(JSON.stringify(await full.afterTool(command)),/PROTECTED_VALUE/);
 await writeFile(join(root,projected.path),projection.replace('number','secret'));
 assert.equal(await canRead(projectedHook,projected.path),false);
});
