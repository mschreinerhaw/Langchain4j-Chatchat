import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,writeFile,rename,rm,readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {buildDeliveryManifest,confinedReportRules,discoverAnalysisDelivery,discoverContractDelivery,readDeliverySelection,selectContractPaths} from '../src/delivery-manifest.mjs';
import {compactPlanningReadHistory,isNativeAnalysis,matchesPlanningSubmission,nativeWorkerAnalysisProfile,restrictPlanningModelTools,signContract,verifyContract} from '../src/task-contract.mjs';

test('OpenCode output accepts SDK query JSON alongside a report without requiring a RESULT envelope',async t=>{
 const root=await mkdtemp(join(tmpdir(),'opencode-results-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 const rules=[{directory:'output',type:'REPORT',formats:['md','html','pdf','docx'],minCount:1,maxCount:1000,
  htmlCompanions:{CHART:['png','svg','jpg','jpeg','webp','gif'],AUXILIARY:['json','jsonl','csv','tsv','txt','xlsx','parquet','css','js','woff','woff2']}}];
 await mkdir(join(root,'output/result'),{recursive:true});
 const discover=()=>discoverContractDelivery(root,rules,undefined,true);
 await assert.rejects(discover(),{code:'ARTIFACT_REQUIRED'});
 await writeFile(join(root,'output/result/query.json'),'[1]');
 assert.deepEqual(await discover(),[{path:'output/result/query.json',type:'AUXILIARY'}]);
 await writeFile(join(root,'output/result/result.json'),'{}');
 await writeFile(join(root,'output/index.html'),'<h1>Report</h1>');
 assert.deepEqual((await discover()).map(f=>f.type).sort(),['AUXILIARY','AUXILIARY','REPORT']);
});

test('confined standalone reports are selected without a workspace manifest',async t=>{
 const root=await mkdtemp(join(tmpdir(),'confined-report-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 await mkdir(join(root,'output/report/charts'),{recursive:true});
 await mkdir(join(root,'output/result'),{recursive:true});
 await writeFile(join(root,'output/report/REPORT.md'),'# Report\n![](charts/orders.png)\n');
 await writeFile(join(root,'output/report/charts/orders.png'),'png contents');
 await writeFile(join(root,'output/result/metrics.json'),'{"total":549}');
 const contract={openCodeOciShell:true,openCodeReportRecovery:true,openCodeReportResultRecovery:true,chartOutputMode:'STATIC_PNG'};
 const rules=confinedReportRules(contract);
 assert.equal(confinedReportRules({...contract,openCodeOciShell:false}),null);
 assert.deepEqual(await discoverContractDelivery(root,rules,undefined,true),[
  {path:'output/report/REPORT.md',type:'REPORT'},
  {path:'output/report/charts/orders.png',type:'CHART'},
  {path:'output/result/metrics.json',type:'RESULT'},
 ]);
 assert.deepEqual((await discoverContractDelivery(root,confinedReportRules({...contract,openCodeReportResultRecovery:false}),undefined,true)).map(a=>a.type),['REPORT','CHART']);
 await assert.rejects(readFile(join(root,'delivery_manifest.json')),error=>error.code==='ENOENT');
});

test('planning compacts earlier frozen reads while preserving the draft and current repair context',()=>{
 const contract={engineType:'CLINE',nativeTaskKind:'INTERPRETATION_PLANNING'};
 const path='/workspace/input/data/0/planning-context.json';
 const call=(id,name,args)=>({role:'assistant',tool_calls:[{id,function:{name,arguments:JSON.stringify(args)}}]});
 const oldRead=call('read','read_files',{files:[{path}]});
 const source='authorized input '.repeat(700);
 const result=id=>({role:'tool',tool_call_id:id,content:source});
 const edit=call('edit','editor',{path:'/workspace/output/interpretation_plan.json',new_text:'plan contents'});
 const receipt={role:'tool',tool_call_id:'edit',content:'saved'};
 const newerRead=call('new-read','read_files',{files:[{path}]});
 const newResult={...result('new-read'),content:'Current repair input. '+source};
 const request={messages:[oldRead,result('read'),edit,receipt,newerRead,newResult]};
 const original=structuredClone(request);
 compactPlanningReadHistory({...contract,engineType:'OPENCODE'},request,true);
 assert.deepEqual(request,original);
 compactPlanningReadHistory(contract,request,true);
 assert.match(request.messages[1].content,/immutable contents remain available/);
 assert.equal(request.messages[1].tool_call_id,'read');
 assert.deepEqual(request.messages.slice(2),[edit,receipt,newerRead,newResult]);
 const beforeWrite={messages:[oldRead,result('read')]};
 compactPlanningReadHistory(contract,beforeWrite,false);
 assert.equal(beforeWrite.messages[1].content,source);
 const repeat={messages:[oldRead,result('read'),newerRead,result('new-read')]};
 compactPlanningReadHistory(contract,repeat,false);
 assert.match(repeat.messages[1].content,/more recent/);
 assert.equal(repeat.messages[3].content,source);
 const otherRange=call('other','read_files',{files:[{path,start_line:3,end_line:5}]});
 const ranges={messages:[oldRead,result('read'),otherRange,result('other')]};
 compactPlanningReadHistory(contract,ranges,false);
 assert.equal(ranges.messages[1].content,source);
});

test('a planning submission requires a current authenticated Native tool event',()=>{
 const native={sessionId:'worker-session',nativeSessionId:'core-session',taskId:'task',epoch:'epoch',status:'running'};
 const submission={verified:true,nativeContext:{nativeSessionId:native.nativeSessionId,epoch:native.epoch,nativeToolCallId:'call'}};
 const event={sessionId:native.sessionId,taskId:native.taskId,epoch:native.epoch,eventType:'tool.started',
  payload:{toolName:'submit_and_exit',toolCallId:'call'}};
 assert.equal(matchesPlanningSubmission(submission,native,[event]),true);
 assert.equal(matchesPlanningSubmission({...submission,verified:false},native,[event]),false);
 assert.equal(matchesPlanningSubmission(submission,{...native,epoch:'new-turn'},[event]),false);
 assert.equal(matchesPlanningSubmission(submission,{...native,status:'sealed'},[event]),false);
 assert.equal(matchesPlanningSubmission(submission,native,[{...event,taskId:'other-task'}]),false);
 assert.equal(matchesPlanningSubmission(submission,native,[{...event,payload:{...event.payload,toolName:'editor'}}]),false);
 assert.equal(matchesPlanningSubmission(submission,native,[event,{...event,eventType:'tool.completed'}]),false);
 assert.equal(matchesPlanningSubmission(submission,native,[]),false);
});

test('planning advertises only signed tool capabilities in both model protocols',()=>{
 const contract={nativeTaskKind:'INTERPRETATION_PLANNING',toolPermissions:['read_files','editor','skills','submit_and_exit']};
 const chat=name=>({type:'function',function:{name}});
 const response=name=>({type:'function',name});
 const editor={...response('editor'),parameters:{properties:{old_text:{maxLength:512},new_text:{type:'string'}}}};
 const tools=[chat('read_files'),chat('run_commands'),response('skills'),editor,
  response('submit_and_exit'),response('runtime__workspace_metadata'),{type:'web_search'}];
 const request={tools,tool_choice:chat('run_commands')};
 restrictPlanningModelTools(contract,request);
 assert.deepEqual(request.tools.slice(0,2),[tools[0],tools[2]]);
 assert.equal(request.tools[2].name,'editor');
 assert.equal(request.tools[2].parameters.properties.old_text.maxLength,512);
 assert.equal(request.tools[2].parameters.properties.new_text.maxLength,6000);
 assert.equal(editor.parameters.properties.new_text.maxLength,undefined);
 assert.equal(request.tools[3].name,'submit_and_exit');
 assert.match(request.tools[3].description,/No shell commands/);
 assert.equal(request.tool_choice,'auto');
 const chatSubmission={tools:[chat('submit_and_exit')]};
 restrictPlanningModelTools(contract,chatSubmission);
 assert.match(chatSubmission.tools[0].function.description,/Runtime validation/);
 const generic={tools,tool_choice:chat('run_commands')};
 restrictPlanningModelTools({nativeTaskKind:'GENERIC'},generic);
 assert.equal(generic.tools,tools);
 assert.deepEqual(generic.tool_choice,chat('run_commands'));
});

test('OpenCode planner leaves the native tool request intact',()=>{
 const contract={nativeTaskKind:'INTERPRETATION_PLANNING',engineType:'OPENCODE',
  toolPermissions:['read_files','search_codebase','editor','apply_patch']};
 const request={tools:['read','glob','grep','edit','write','apply_patch','bash','skill','runtime_mcp']
  .map(name=>({type:'function',function:{name}}))};
 request.tool_choice={type:'function',function:{name:'read'}};
 const original=structuredClone(request);
 restrictPlanningModelTools(contract,request);
 assert.deepEqual(request,original);
});

for(const type of ['asset-search.v1','asset-selection.v1','catalog-selection.v1','parameter-binding.v1']){
 test('OpenCode '+type+' proposals preserve the native tool request',()=>{
 const contract={nativeTaskKind:'GENERIC',nodeArtifactContract:type,engineType:'OPENCODE',
  toolPermissions:['read_files','editor']};
 const request={tools:['read','write','bash','python_execute','document_search']
  .map(name=>({type:'function',function:{name}}))};
 const original=structuredClone(request);
 restrictPlanningModelTools(contract,request);
 assert.deepEqual(request,original);
 });
}

test('parameter binding writes its workspace artifact and uses trusted submission in both model protocols',()=>{
 const contract={nativeTaskKind:'GENERIC',nodeArtifactContract:'parameter-binding.v1',
  toolPermissions:['read_files','editor','run_commands','submit_and_exit']};
 for(const definition of [name=>({type:'function',function:{name}}),name=>({type:'function',name})]){
  const request={tools:['read_files','editor','run_commands','submit_and_exit'].map(definition),
   tool_choice:definition('run_commands')};
  restrictPlanningModelTools(contract,request);
  const tools=request.tools.map(tool=>tool.function??tool);
  assert.deepEqual(tools.map(tool=>tool.name),['read_files','editor','submit_and_exit']);
  assert.equal(request.tool_choice,'auto');
  for(const tool of tools.slice(1)){
   assert.match(tool.description,/output\/template-parameters\.json/);
   assert.match(tool.description,/relative to \/workspace/);
   assert.doesNotMatch(tool.description,/interpretation_plan\.json/);
  }
 }
});

test('the Agent declares dynamic deliverables; Markdown repair notes are auxiliary',async()=>{
 const root=await mkdtemp(join(tmpdir(),'cline-selection-'));
 try{
  await writeFile(join(root,'delivery_manifest.json'),JSON.stringify({schemaVersion:'coding_node_delivery_selection.v1',artifacts:[{path:'account/report.md',type:'REPORT'},{path:'FIX_SUMMARY.md',type:'AUXILIARY'},{path:'account/reconcile.py',type:'SOURCE'}]}));
  const selection=await readDeliverySelection(root);
  assert.deepEqual(selection.filter(a=>a.type==='REPORT'),[{path:'account/report.md',type:'REPORT'}]);
  // Canonical manifests can carry the next selection, but their claimed hash,
  // identity or receipt fields confer no authority to this reader.
  await writeFile(join(root,'delivery_manifest.json'),JSON.stringify({schemaVersion:'coding_node_delivery.v1',taskId:'untrusted',nativeReceipts:['untrusted'],artifacts:[{path:'account/report.md',type:'REPORT',sha256:'untrusted',size:999}]}));
  assert.deepEqual(await readDeliverySelection(root),[{path:'account/report.md',type:'REPORT'}]);
 }finally{await rm(root,{recursive:true,force:true});}
});
test('unsafe, absent, duplicate and oversized delivery declarations fail closed',async()=>{
 const root=await mkdtemp(join(tmpdir(),'cline-selection-'));
 try{
  await assert.rejects(readDeliverySelection(root),e=>e.code==='ENOENT');
  for(const artifacts of [[{path:'../tenant/report.md',type:'REPORT'}],[{path:'input/data.parquet',type:'RESULT'}],[{path:'delivery_manifest.json',type:'REPORT'}],[{path:'report.md',type:'REPORT'},{path:'report.md',type:'AUXILIARY'}]]){
   await writeFile(join(root,'delivery_manifest.json'),JSON.stringify({schemaVersion:'coding_node_delivery_selection.v1',artifacts}));
   await assert.rejects(readDeliverySelection(root));
  }
  await writeFile(join(root,'delivery_manifest.json'),'x'.repeat(512*1024+1));
  await assert.rejects(readDeliverySelection(root),/512 KiB/);
 }finally{await rm(root,{recursive:true,force:true});}
});
test('signed analysis layouts still inventory independently named reports and JSON when selection is absent',async()=>{
 const root=await mkdtemp(join(tmpdir(),'cline-analysis-delivery-'));
 try{
  await mkdir(join(root,'output/report/details'),{recursive:true});
  await mkdir(join(root,'output/result'),{recursive:true});
  await writeFile(join(root,'output/draft.py'),'diagnostic only');
  await writeFile(join(root,'output/report/details/measurements.md'),'# Real report');
  await writeFile(join(root,'output/result/observations.json'),'{"observations":[]}');
  let files=await discoverAnalysisDelivery(root,'plain');
  assert.deepEqual(files,[
   {path:'output/report/details/measurements.md',type:'REPORT'},
   {path:'output/result/observations.json',type:'RESULT'}
  ]);
  const binding={taskId:'task',runId:'run',tenantId:'tenant',inputSnapshotVersion:'snapshot',deliveryVersion:'v1'};
  const session={id:'session',epoch:'epoch',status:'running',journal:{events:[]}};
  await assert.rejects(buildDeliveryManifest({workspace:root,binding,session,files}),/Native turn has not completed/);
  session.status='turn_completed';
  await assert.rejects(buildDeliveryManifest({workspace:root,binding,session,files}),/Missing native completion receipt/);
  session.journal.events.push({eventId:1,eventType:'turn.completed',epoch:session.epoch});
  const preview=await buildDeliveryManifest({workspace:root,binding,session,files});
  assert.equal(preview.acceptanceStatus,'PENDING_RUNTIME_VALIDATION');
  assert.equal(preview.artifacts.length,2);
  assert.ok(preview.artifacts.every(x=>x.sha256.length===64));
  await rename(join(root,'output/report/details/measurements.md'),join(root,'output/report/another-name.html'));
  await writeFile(join(root,'output/report/site.css'),'main { display: block }');
  await assert.rejects(discoverAnalysisDelivery(root,'plain'),/Unsupported file format/);
  files=await discoverAnalysisDelivery(root,'visual');
  assert.deepEqual(files.map(x=>x.type),['REPORT','AUXILIARY','RESULT']);
  await writeFile(join(root,'output/report/duplicate.md'),'# Duplicate entry');
  await assert.rejects(discoverAnalysisDelivery(root,'visual'),/exactly one REPORT/);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('explicit signed-layout selection excludes unselected diagnostics and enforces directory, type and linkage',async t=>{
 const root=await mkdtemp(join(tmpdir(),'cline-selected-analysis-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 await mkdir(join(root,'output/report'),{recursive:true});
 await mkdir(join(root,'output/result'),{recursive:true});
 await writeFile(join(root,'output/report/findings.md'),'# Findings');
 await writeFile(join(root,'output/result/observations.json'),'{}');
 await writeFile(join(root,'output/result/diagnostics.log'),'keep as a work note');
 const selected=[{path:'output/report/findings.md',type:'REPORT'},{path:'output/result/observations.json',type:'RESULT'}];
 async function declare(artifacts){
  await writeFile(join(root,'delivery_manifest.json'),JSON.stringify({schemaVersion:'coding_node_delivery_selection.v1',artifacts}));
 }
 await declare(selected);
 assert.deepEqual(await discoverAnalysisDelivery(root,'plain'),selected);
 assert.equal(await readFile(join(root,'output/result/diagnostics.log'),'utf8'),'keep as a work note');
 await declare([...selected,{path:'output/result/diagnostics.log',type:'AUXILIARY'}]);
 await assert.rejects(discoverAnalysisDelivery(root,'plain'),/Unsupported file format/);
 await declare([{...selected[0],type:'RESULT'},selected[1]]);
 await assert.rejects(discoverAnalysisDelivery(root,'plain'),/signed type/);
 await declare([{path:'work/findings.md',type:'REPORT'},selected[1]]);
 await assert.rejects(discoverAnalysisDelivery(root,'plain'),/outside the signed delivery directories/);
 await declare(selected.slice(0,1));
 await assert.rejects(discoverAnalysisDelivery(root,'plain'),{code:'ARTIFACT_REQUIRED'});
 await writeFile(join(root,'delivery_manifest.json'),'invalid selection');
 await assert.rejects(discoverAnalysisDelivery(root,'plain'),error=>typeof error.selectionSha256==='string');
});

test('candidate directory selection uses signed formats and cannot relax publication rules',async t=>{
 const root=await mkdtemp(join(tmpdir(),'cline-prepare-selection-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 await mkdir(join(root,'output/result'),{recursive:true});
 await writeFile(join(root,'output/result/value.json'),'{}');
 await writeFile(join(root,'output/result/notes.txt'),'unselected work note');
 const rule={directory:'output/result',type:'RESULT',formats:['json'],minCount:1,maxCount:1,htmlCompanions:{}};
 const expected=[{path:'output/result/value.json',type:'RESULT'}];
 assert.deepEqual(await selectContractPaths(root,[rule],['output/result']),expected);
 await assert.rejects(selectContractPaths(root,[rule],['output/result/notes.txt']),/Unsupported file format/);
 await assert.rejects(selectContractPaths(root,[rule],['output/result/absent.json']),{code:'ENOENT'});
 const proposal=await selectContractPaths(root,[{...rule,formats:['txt']}],['output/result']);
 await writeFile(join(root,'delivery_manifest.json'),JSON.stringify({
  schemaVersion:'coding_node_delivery_selection.v1',artifacts:proposal
 }));
 await assert.rejects(discoverContractDelivery(root,[rule]),/Unsupported file format/);
 assert.equal(await readFile(join(root,'output/result/notes.txt'),'utf8'),'unselected work note');
});

test('a signed delivery catalog permits alternate formats, extra artifact types and arbitrary file names',async()=>{
 const root=await mkdtemp(join(tmpdir(),'cline-contract-delivery-'));
 const definitions=[
  {directory:'output/summary',type:'REPORT',formats:['html'],minCount:1,maxCount:1,htmlCompanions:{CHART:['svg']}},
  {directory:'output/exchange',type:'RESULT',formats:['json'],minCount:1,maxCount:1,htmlCompanions:{}},
  {directory:'output/checks',type:'TEST',formats:['txt'],minCount:1,maxCount:2,htmlCompanions:{}}
 ];
 try{
  for(const {directory} of definitions)await mkdir(join(root,directory),{recursive:true});
  await writeFile(join(root,'output/summary/resume.HTML'),'<h1>Result</h1>');
  await writeFile(join(root,'output/summary/chart.svg'),'<svg/>');
  await writeFile(join(root,'output/exchange/sample.json'),'[{"reading":1}]');
  await writeFile(join(root,'output/checks/validation.txt'),'verified');
  assert.deepEqual(await discoverContractDelivery(root,definitions),[
   {path:'output/checks/validation.txt',type:'TEST'},
   {path:'output/exchange/sample.json',type:'RESULT'},
   {path:'output/summary/chart.svg',type:'CHART'},
   {path:'output/summary/resume.HTML',type:'REPORT'}
  ]);
  const alternative=definitions.map(r=>r.type==='REPORT'?{...r,formats:['md'],htmlCompanions:{}}:r);
  await assert.rejects(discoverContractDelivery(root,alternative),/Unsupported file format/);
  await assert.rejects(discoverContractDelivery(root,[{...definitions[0],directory:'output/../input'}]),/Invalid host delivery rules/);
  await rm(join(root,'output/checks/validation.txt'));
  await assert.rejects(discoverContractDelivery(root,definitions),/Deliver 1 to 2 TEST files/);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('signed analysis kind controls admission even without a metadata path',()=>{
 const key='test signing key with enough material';
 const grant={version:2,tenantId:'tenant',userId:'user',taskId:'task',sessionId:'session',
  workspaceRef:'project',modelProfile:'approved-provider',runtimeProfile:'native-python-silo-v1',
  expiresAt:Date.now()+60000,toolPermissions:[],dataPermissions:[],networkPolicy:'broker-only',
  budgetPolicy:{status:'DEFERRED_STAGE_2_REVIEW'},s3:{},
  deliveryBinding:{tenantId:'tenant',taskId:'task',runId:'run',inputSnapshotVersion:'snapshot'}};
 const deliveryRules=[{directory:'output/exchange',type:'RESULT',formats:['json'],minCount:1,maxCount:1,htmlCompanions:{}}];
 const analysis={...grant,nativeTaskKind:'DATA_ANALYSIS',deliveryRules,analysisModelBudget:true};
 assert.equal(isNativeAnalysis(verifyContract(signContract(analysis,key),key)),true);
 const metadata={analysisMetadataPath:'input/data/0/data-supply-manifest.json'};
 const generic={...grant,...metadata,nativeTaskKind:'GENERIC'};
 assert.equal(isNativeAnalysis(verifyContract(signContract(generic,key),key)),false);
 assert.deepEqual(nativeWorkerAnalysisProfile(verifyContract(signContract(generic,key),key)),{...metadata,analysisStarter:false});
 assert.deepEqual(nativeWorkerAnalysisProfile({...generic,nodeArtifactContract:'asset-selection.v1'}),{...metadata,analysisStarter:false});
 assert.deepEqual(nativeWorkerAnalysisProfile({...analysis,...metadata}),{...metadata,analysisStarter:true});
 assert.deepEqual(nativeWorkerAnalysisProfile({...grant,...metadata}),{...metadata,analysisStarter:true});
 assert.deepEqual(nativeWorkerAnalysisProfile({...grant,nativeTaskKind:'GENERIC'}),{});
 assert.equal(verifyContract(signContract(generic,key),key).composableReport,undefined);
 assert.equal(verifyContract(signContract({...generic,composableReport:true},key),key).composableReport,true);
 assert.throws(()=>verifyContract(signContract({...generic,composableReport:true,s3:undefined},key),key),/Invalid or expired/);
 assert.throws(()=>verifyContract(signContract({...generic,analysisModelBudget:true},key),key),/Invalid or expired/);
 assert.throws(()=>verifyContract(signContract({...analysis,deliveryRules:[]},key),key),/Invalid or expired/);
 assert.throws(()=>verifyContract(signContract({...analysis,nativeTaskKind:'GENERIC'},key),key),/Invalid or expired/);
 const planning={...grant,nativeTaskKind:'INTERPRETATION_PLANNING',analysisModelBudget:true,
  toolPermissions:['read_files','skills','editor','submit_and_exit']};
 assert.equal(verifyContract(signContract(planning,key),key).nativeTaskKind,'INTERPRETATION_PLANNING');
 for(const nodeArtifactContract of ['interpretation.v1','interpretation.v2','interpretation.v3']){
  const signed=signContract({...planning,nodeArtifactContract},key);
  assert.equal(verifyContract(signed,key).nodeArtifactContract,nodeArtifactContract);
 }
 const userManaged={userManagedDeadline:true,expiresAt:Date.parse('9999-12-31T23:59:59.999Z')};
 for(const contract of [planning,analysis]){
  assert.equal(verifyContract(signContract({...contract,...userManaged},key),key).userManagedDeadline,true);
  assert.throws(()=>verifyContract(signContract({...contract,userManagedDeadline:true},key),key),/Invalid or expired/);
 }
 for(const forbidden of [
  {analysisModelBudget:false},{runtimeTools:['workspace_validate']},{dataPermissions:['dataset']},
  {toolPermissions:['run_commands']},{toolPermissions:['runtime__*']},{composableReport:true},metadata
 ])assert.throws(()=>verifyContract(signContract({...planning,...forbidden},key),key),/Invalid or expired/);
 const legacy={...grant,...metadata,analysisDelivery:'visual',analysisModelBudget:true};
 assert.equal(isNativeAnalysis(verifyContract(signContract(legacy,key),key)),true);
});
