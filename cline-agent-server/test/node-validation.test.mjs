import assert from 'node:assert/strict';
import test from 'node:test';
import { createHash } from 'node:crypto';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {matchesNodeValidation,nextValidationAttempt,restoreNodeDraft,snapshotAnalysis,validateSnapshot} from '../src/node-validation.mjs';

const python=process.env.NODE_VALIDATION_PYTHON??'python3';
const encode=value=>Buffer.from(JSON.stringify(value)).toString('base64');
const run=(contract,value,inputs={})=>validateSnapshot(contract,Buffer.from(JSON.stringify(value)),{python,inputs});

test('a report output folder containing only assets identifies the missing report',async()=>{
 const root=await mkdtemp(join(tmpdir(),'node-report-'));
 const report=join(root,'output','report');
 try {
  await mkdir(report,{recursive:true});
  await writeFile(join(report,'layout.css'),'body { margin: 0; }');
  const rules=[{directory:'output/report',type:'REPORT',formats:['html'],minCount:1,maxCount:1,htmlCompanions:{AUXILIARY:['css']}}];
  await assert.rejects(()=>snapshotAnalysis(root,rules),error=>error.code==='ARTIFACT_REQUIRED'
   &&error.artifactPath==='output/report'&&error.message.includes('REPORT file (html)'));
 } finally { await rm(root,{recursive:true,force:true}); }
});

test('draft recovery needs a stopped allocation, the same owner and frozen inputs, and exact bytes',async()=>{
 const root=await mkdtemp(join(tmpdir(),'node-draft-'));
 const contract={tenantId:'tenant',userId:'user',taskId:'task',nodeArtifactContract:'interpretation.v1',
  deliveryBinding:{runId:'run',inputSnapshotVersion:'snapshot'}};
 const bytes=Buffer.from('{"user_intent":"Inspect"}');
 const artifact={path:'output/interpretation_plan.json',size:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex')};
 const previous={contract,workerId:'old',nodeValidationCandidate:bytes.toString('base64'),
  nodeValidationAttempt:{response:{receipt:{artifacts:[artifact]}}}};
 const current={contract,workerId:'new'};
 const uid=process.getuid?.()??0;
 try {
  assert.equal(await restoreNodeDraft(root,previous,current,uid),0);
  previous.stopProof={allocationFenced:true,running:false};
  assert.equal(await restoreNodeDraft(root,previous,{...current,contract:{...contract,userId:'other'}},uid),0);
  assert.equal(await restoreNodeDraft(root,previous,{...current,contract:{...contract,deliveryBinding:{...contract.deliveryBinding,inputSnapshotVersion:'new'}}},uid),0);
  assert.equal(await restoreNodeDraft(root,{...previous,nodeValidationCandidate:Buffer.alloc(bytes.length).toString('base64')},current,uid),0);
  if(process.platform==='linux'){
   assert.equal(await restoreNodeDraft(root,previous,current,uid),1);
   assert.deepEqual(await readFile(join(root,'new','workspace',artifact.path)),bytes);
  }
 } finally { await rm(root,{recursive:true,force:true}); }
});

test('interpretation flags missing fields and rejects execution fields',async()=>{
 const invalid=await run('interpretation.v1',{user_intent:'Status',asset_keywords:[],tool_calls:[]});
 assert.deepEqual(invalid.errors.map(e=>e.code),['REQUIRED_FIELD','UNEXPECTED_FIELD']);
 assert.equal(invalid.errors[0].path,'$.required_data');
 assert.equal((await run('interpretation.v1',{user_intent:'Status',asset_keywords:[],required_data:[]})).valid,true);
 assert.equal((await validateSnapshot('interpretation.v1',Buffer.from('{"a":1,"a":2}'),{python})).errors[0].code,'INVALID_JSON');
});

test('current interpretation leaves identifiers in the intent and excludes tool inputs',async()=>{
 const explanation={user_intent:'Review account 0001',required_data:['Account positions']};
 assert.equal((await run('interpretation.v2',explanation)).valid,true);
 for(const field of ['asset_keywords','tool_calls','parameters']){
  const invalid=await run('interpretation.v2',{...explanation,[field]:[]});
  assert.equal(invalid.errors[0].code,'UNEXPECTED_FIELD');
 }
});

test('v3 projects explicit categories without importing source authority or changing the artifact',async()=>{
 const base={user_intent:'Compare instances',asset_keywords:['lab-db_42']};
 const check=data_scope=>validateSnapshot('interpretation.v3',Buffer.from(JSON.stringify({...base,data_scope})),{python,normalizeInterpretation:true});
 for(const category of ['INPUT_ONLY','EXTERNAL']){
  const data_scope={category,source:'untrusted'};
  const receipt=await check(data_scope);
  assert.deepEqual(receipt.normalizedInterpretation,{...base,data_scope:category});
  const tagged=await check(category+':source_1');
  assert.deepEqual(tagged.normalizedInterpretation,{...base,data_scope:category});
  assert.equal((await run('interpretation.v3',{...base,data_scope})).valid,false);
 }
 for(const scope of ['EXTERNAL:input_only','INPUT_ONLY:EXTERNAL','EXTERNAL:','EXTERNAL:a:b','EXTERNAL:foo bar',
  {source:'EXTERNAL'},{category:'other'},{category:'EXTERNAL',value:'INPUT_ONLY'},
  {category:'EXTERNAL',source:{assetId:'x'}},{category:['EXTERNAL']},null]){
  const receipt=await check(scope);
  assert.equal(receipt.valid,false);
  assert.equal(receipt.normalizedInterpretation,undefined);
  assert.equal(receipt.errors[0].code,'INVALID_SCOPE');
 }
});

test('lean interpretation requires data scope, intent and up to four keyword strings',async()=>{
 const lean={data_scope:'EXTERNAL',user_intent:'Inspect the database engine on lab-db_42',asset_keywords:['lab-db_42']};
 assert.equal((await run('interpretation.v3',lean)).valid,true);
 assert.equal((await run('interpretation.v3',{...lean,data_scope:undefined})).valid,false);
 for(const data_scope of ['INPUT_ONLY','EXTERNAL'])assert.equal((await run('interpretation.v3',{...lean,data_scope})).valid,true);
 assert.equal((await run('interpretation.v3',{...lean,data_scope:'other'})).valid,false);
 assert.equal((await run('interpretation.v3',{...lean,asset_keywords:[]})).valid,true);
 assert.equal((await run('interpretation.v3',{...lean,asset_keywords:['a','b','c','d','e']})).valid,false);
 const extended={...lean,required_data:[],extra:{id:1}};
 assert.equal((await run('interpretation.v3',extended)).valid,true);
 assert.deepEqual((await validateSnapshot('interpretation.v3',Buffer.from(JSON.stringify(extended)),{python,normalizeInterpretation:true})).normalizedInterpretation,lean);
 assert.equal((await run('interpretation.v3',{user_intent:lean.user_intent})).valid,false);
 const fenced=Buffer.from('\uFEFF```json\n'+JSON.stringify(lean)+'\n```');
 const receipt=await validateSnapshot('interpretation.v3',fenced,{python,normalizeInterpretation:true});
 assert.deepEqual(receipt.normalizedInterpretation,lean);
});

test('OpenCode projects a fenced interpretation with descriptive fields while discarding execution instructions',async()=>{
 const plan={schemaVersion:'1.0',businessObjective:'Compare running services',
  requiredData:['Service inventory','Resource usage'],analysisRequirement:{objective:'Summarize',scope:'Current snapshot',
   deliverables:['Summary table'],tool_calls:[{parameters:{trusted:true}}]},
  domainContext:{authorizedTools:['invented']},tool_calls:[{name:'request_data'}]};
 const raw=Buffer.from('\uFEFF```json\r\n'+JSON.stringify({interpretationPlan:plan})+'\r\n```');
 const receipt=await validateSnapshot('interpretation.v2',raw,{python,normalizeInterpretation:true});
 assert.equal(receipt.valid,true,JSON.stringify(receipt.errors));
 assert.deepEqual(receipt.normalizedInterpretation,{user_intent:'Compare running services',
  required_data:['Service inventory','Resource usage'],analysis_requirement:['Summarize','Current snapshot','Summary table']});
});

test('OpenCode still rejects ambiguous, duplicate or incomplete interpretations',async()=>{
 const verify=value=>validateSnapshot('interpretation.v2',Buffer.from(value),{python,normalizeInterpretation:true});
 for(const raw of [
  '{"user_intent":"First","user_intent":"Second","required_data":[]}',
  '{"user_intent":"First","businessObjective":"Second","required_data":[]}',
  '{"plan":{"user_intent":"First","required_data":[]},"required_data":[]}',
  '{"user_intent":"First","required_data":[]}{"user_intent":"Second","required_data":[]}',
  '{"businessObjective":"Missing data needs","tool_calls":[{}]}',
  '{"businessObjective":"Wrong data shape","requiredData":[{"tool":"fake"}]}',
 ]){
  const receipt=await verify(raw);
  assert.equal(receipt.valid,false,raw);
  assert.equal(receipt.normalizedInterpretation,undefined);
 }
 const valid=await verify('{"userIntent":"Find current status","requiredData":"Current status"}');
 assert.deepEqual(valid.normalizedInterpretation,{user_intent:'Find current status',required_data:['Current status']});
});

test('validates optional informational interactions and rejects model-supplied authority',async()=>{
 const interaction={schemaVersion:'1.0',type:'INFORMATION',title:'Study scope',
  items:[{label:'Compare approaches'}],expectedDeliverables:['Summary']};
 const value={user_intent:'Compare options',required_data:[],interaction};
 assert.equal((await run('interpretation.v2',value)).valid,true);
 const badItem={...interaction,items:[{label:'Scope',assetId:'arbitrary'}]};
 for (const invalid of [{...interaction,blocking:true},{...interaction,type:'RISK_CONFIRM'},badItem]) {
  const report=await run('interpretation.v2',{...value,interaction:invalid});
  assert.equal(report.valid,false);
  assert.match(report.errors[0].path,/^\$\.interaction/);
 }
});

test('required business text permits a prompt, never model-supplied response or identity',async()=>{
 const value={user_intent:'Review usage',required_data:['Usage data']};
 const interaction={schemaVersion:'1.0',type:'TEXT_INPUT',title:'Which time range?'};
 assert.equal((await run('interpretation.v2',{...value,interaction})).valid,true);
 for (const field of ['interactionId','value','items']) {
  const invalid=await run('interpretation.v2',{...value,interaction:{...interaction,[field]:'untrusted'}});
  assert.equal(invalid.valid,false);
 }
});

test('Catalog selection can only reference frozen IDs',async()=>{
 const path='input/data/0/template-catalog-1.json';
 const inputs={[path]:encode([{templateId:'status'}]),'input/data/1/catalog-manifest.json':encode({catalogVersion:'v1',catalogFiles:[{path,catalogType:'template'}]})};
 assert.equal((await run('catalog-selection.v1',{selectedTemplateIds:['unknown']},inputs)).errors[0].code,'CATALOG_REFERENCE_INVALID');
 const valid=await run('catalog-selection.v1',{selectedTemplateIds:['status']},inputs);
 assert.equal(valid.valid,true);
 assert.equal(valid.catalogVersion,'v1');
});

test('knowledge search requires a boolean financial decision only when declared in its frozen input',async()=>{
 const terms={queryTerms:['market development']};
 const inputs={'input/data/0/discovery-input.json':encode({includeFinancialDataDecision:true})};
 for(const decision of [true,false]){
  assert.equal((await run('asset-search.v1',{...terms,financial_data_required:decision},inputs)).valid,true);
 }
 for(const value of [terms,{...terms,financial_data_required:'false'}]){
  assert.equal((await run('asset-search.v1',value,inputs)).errors[0].code,'FINANCIAL_DATA_DECISION_REQUIRED');
 }
 assert.equal((await run('asset-search.v1',terms)).valid,true);
 assert.equal((await run('asset-search.v1',{...terms,financial_data_required:true})).valid,true);
});

test('search validates required terms independently of unrelated fields',async()=>{
 const inputs={'input/data/0/discovery-input.json':encode({stage:'SEARCH_TERMS',maximumTerms:4})};
 const check=value=>run('asset-search.v1',value,inputs);
 for(const flag of [true,false,'false',null]){
  assert.equal((await check({queryTerms:['a','b','c','d'],financial_data_required:flag,notes:{},selectedAssetIds:['other']})).valid,true);
 }
 for(const value of [{notes:[]},{queryTerms:['same','same']},{queryTerms:[null]}])assert.equal((await check(value)).valid,false);
});

test('asset selection rejects IDs outside the supplied catalog',async()=>{
 const inputs={'input/data/0/discovery-input.json':encode({candidates:[{assetId:'listed'}]})};
 assert.equal((await run('asset-selection.v1',{selectedAssetIds:['other']},inputs)).errors[0].code,'CATALOG_REFERENCE_INVALID');
 assert.equal((await run('asset-selection.v1',{selectedAssetIds:[],selectionStatus:'TARGET_NOT_FOUND'},inputs)).valid,true);
 const missing=await run('asset-selection.v1',{selectionStatus:'TARGET_NOT_FOUND'},inputs);
 assert.equal(missing.errors[0].code,'SELECTION_IDS_REQUIRED');
 assert.equal(missing.errors[0].path,'$.selectedAssetIds');
 const shape=await run('asset-selection.v1',{selectedAssetIds:{id:'hidden value'}},inputs);
 assert.equal(shape.errors[0].code,'INVALID_SELECTION_IDS');
 assert.match(shape.errors[0].message,/received dict/);
 assert.doesNotMatch(JSON.stringify(shape.errors),/hidden value/);
 const extra=await run('asset-selection.v1',{selectedAssetIds:['listed'],unexpected:'hidden value'},inputs);
 assert.equal(extra.valid,true);
 assert.doesNotMatch(JSON.stringify(extra.errors),/hidden value|unexpected"/);
});

test('binding preserves legal business gaps and rejects wrong parameter types',async()=>{
 const inputs={'input/data/0/template-input.json':encode({templates:[{templateId:'status',parameterSchema:{properties:{limit:{type:'integer'}},required:['limit']}}]})};
 const proposal={protocol_version:'template_parameter_protocol_v2',template_id:'status',arguments:{},unresolved_parameters:['limit']};
 assert.equal((await run('parameter-binding.v1',{parameterProtocols:[proposal]},inputs)).valid,true);
 const annotated={...proposal,notes:'ok',arguments:{limit:{value:4,source:'user_query',notes:1,evidence:{quote:'4',notes:1}}},unresolved_parameters:[]};
 assert.equal((await run('parameter-binding.v1',{parameterProtocols:[annotated],notes:1},inputs)).valid,true);
 proposal.arguments={limit:{value:'4',source:'user_query',evidence:{quote:'4'}}};
 assert.equal((await run('parameter-binding.v1',{parameterProtocols:[proposal]},inputs)).errors[0].code,'INVALID_PARAMETER');
});

test('repeated unchanged errors terminate, and a substituted artifact cannot seal',()=>{
 const artifact={path:'output/catalog-selection.json',type:'RESULT',size:8,sha256:'a'.repeat(64)};
 const invalid={valid:false,errors:[{code:'INVALID_JSON'}]};
 const first=nextValidationAttempt(null,invalid,artifact,3);
 assert.equal(first.terminal,null);
 assert.equal(nextValidationAttempt(first,invalid,artifact,3).terminal,'STRUCTURE_REPAIR_NO_PROGRESS');
 assert.equal(nextValidationAttempt({...first,attempt:3},invalid,{...artifact,sha256:'c'},3).terminal,'STRUCTURE_REPAIR_LIMIT');
 const contract={taskId:'task',sessionId:'session',nodeArtifactContract:'catalog-selection.v1',deliveryBinding:{inputSnapshotVersion:'scope'}};
 const manifest={epoch:'epoch',sessionId:'native',artifacts:[artifact]};
 const receipt={valid:true,schemaVersion:'native_node_validation.v1',taskId:'task',sessionId:'session',
  contractVersion:'catalog-selection.v1',epoch:'epoch',nativeSessionId:'native',inputSnapshotVersion:'scope',artifacts:[artifact]};
 assert.equal(matchesNodeValidation(receipt,contract,manifest),true);
 assert.equal(matchesNodeValidation(receipt,contract,{...manifest,artifacts:[{...artifact,sha256:'b'.repeat(64)}]}),false);
 assert.equal(matchesNodeValidation({valid:true},contract,manifest),false);
});

test('report attachment findings are advisory while invalid structured results still fail',async()=>{
 const report='output/report/report.html',result='output/result/result.json',chart='output/report/chart.png';
 const artifacts=[{path:report,type:'REPORT'},{path:result,type:'RESULT'}];
 const options={python,artifacts,documents:{[report]:Buffer.from('<img src="chart.png">').toString('base64'),[result]:encode({rows:1})}};
 const diagnostic=await validateSnapshot('data-analysis.v1',Buffer.alloc(0),options);
 assert.equal(diagnostic.valid,true);
 assert.deepEqual(diagnostic.errors,[]);
 assert.equal(diagnostic.warnings[0].code,'REPORT_ATTACHMENT_MISSING');
 const valid=await validateSnapshot('data-analysis.v1',Buffer.alloc(0),{...options,artifacts:[...artifacts,{path:chart,type:'CHART'}]});
 assert.equal(valid.valid,true);
 assert.deepEqual(valid.warnings,[]);
 const invalid=await validateSnapshot('data-analysis.v1',Buffer.alloc(0),{
  ...options,documents:{...options.documents,[result]:Buffer.from('not JSON').toString('base64')},
 });
 assert.equal(invalid.valid,false);
 assert.equal(invalid.errors[0].code,'INVALID_JSON');
});
