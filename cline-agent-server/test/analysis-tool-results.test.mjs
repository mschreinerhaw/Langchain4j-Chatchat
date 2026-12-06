import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtemp, mkdir, readFile, writeFile, rm, symlink} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join, dirname} from 'node:path';
import {createAnalysisToolHooks} from '../scripts/analysis-tool-results.mjs';

const manifest='input/data/1/data-supply-manifest.json';
const call=(toolName,input,result)=>({toolCall:{toolName,toolCallId:'native-call-1'},input,result});

async function fixture(t) {
 const root=await mkdtemp(join(tmpdir(),'cline-analysis-'));
 t.after(()=>rm(root,{recursive:true,force:true}));
 for(const [path,body] of [[manifest,'{"datasets":[]}'],['input/data/0/rows.jsonl','{"raw":"secret"}\n'],
   ['downloads/data.csv','private'],['output/analysis_summary.json','{"rows":1}'],
   ['output/result_detail.json','private'],['analyze.py','print("hello")']]){
  const name=join(root,path);
  await mkdir(dirname(name),{recursive:true});
  await writeFile(name,body);
 }
 return {root,hooks:createAnalysisToolHooks(root,manifest)};
}

test('analysis read policy keeps raw inputs and details off the model path',async t=>{
 const {root,hooks}=await fixture(t);
 for(const input of ['input/data/0/rows.jsonl',{files:[{path:join(root,'input/data/0/rows.jsonl'),start_line:1}]},
   {filePath:'downloads/data.csv'},{file_paths:'output/result_detail.json'},
   {paths:[manifest,'input/data/0/rows.jsonl']},'../outside']){
  assert.equal((await hooks.beforeTool(call('read_files',input))).skip,true);
 }
 assert.equal(await hooks.beforeTool(call('read_files',{files:[{path:manifest}]})),undefined);
 for(const path of ['analyze.py','output/analysis_summary.json'])
  assert.equal((await hooks.beforeTool(call('read_files',{files:[{path}]}))).skip,true);
 await writeFile(join(root,'output/analysis_summary.json'),'X'.repeat(4097));
 assert.equal((await hooks.beforeTool(call('read_files','output/analysis_summary.json'))).skip,true);
 assert.equal(await hooks.beforeTool(call('editor',{})),undefined);
 if(process.platform!=='win32'){
  await symlink(join(root,'input/data/0/rows.jsonl'),join(root,'alias.py'));
  assert.equal((await hooks.beforeTool(call('read_files','alias.py'))).skip,true);
 }
});

test('native patch provenance permits exact authored bytes and keeps protected or unknown content blocked',async t=>{
 const {root}=await fixture(t);
 let changes={};
 const hooks=createAnalysisToolHooks(root,manifest,{},undefined,async()=>({changes}));
 const patch=call('apply_patch',{input:'native patch text'},{output:{success:true}});
 const canRead=async path=>(await hooks.beforeTool(call('read_files',path)))?.skip!==true;

 changes={
  'created.py':{type:'add',newContent:'pass\n'},
  'mismatch.py':{type:'add',newContent:'expected\n'},
  'input/data/0/rows.jsonl':{type:'add',newContent:'{"raw":"secret"}\n'},
  'output/result_detail.json':{type:'update',oldContent:'private',newContent:'private appended'},
 };
 await hooks.beforeTool(patch);
 await writeFile(join(root,'created.py'),'pass\n');
 await writeFile(join(root,'mismatch.py'),'different\n');
 await writeFile(join(root,'output/result_detail.json'),'private appended');
 assert.equal(await hooks.afterTool(patch),undefined);
 assert.equal(await canRead('created.py'),true);
 for(const file of ['mismatch.py','input/data/0/rows.jsonl','output/result_detail.json'])
  assert.equal(await canRead(file),false);

 changes={'created.py':{type:'update',oldContent:'pass\n',newContent:'assert True\n',movePath:'renamed.py'}};
 await hooks.beforeTool(patch);
 await writeFile(join(root,'renamed.py'),'assert True\n');
 assert.equal(await hooks.afterTool(patch),undefined);
 assert.equal(await canRead('renamed.py'),true);
 await writeFile(join(root,'renamed.py'),'altered after the patch');
 assert.equal(await canRead('renamed.py'),false);
});

test('native tool hook preserves correlation and compact diagnostics and archives original results',async t=>{
 const {root,hooks}=await fixture(t);
 const original=[{success:false,error:'Command exited with code 1',
  result:'  File "/workspace/analyze.py", line 7\nValueError: RAW PRIVATE ROW\n'+'x'.repeat(80_000)}];
 const context=call('run_commands',{}, {output:original,isError:true});
 const {result}=await hooks.afterTool(context);
 assert.equal(result.isError,true);
 assert.equal(context.toolCall.toolCallId,'native-call-1');
 assert.deepEqual(result.output.diagnostics,[{success:false,exitCode:1,errorType:'ValueError'}]);
 assert.doesNotMatch(JSON.stringify(result),/RAW PRIVATE ROW/);
 assert.doesNotMatch(result.output.guidance,/analysis_summary\.json/);
 assert.ok(JSON.stringify(result).length<1_500);
 const ref=result.output.evidence;
 const archivePath=join('.runtime-tool-results',ref.sha256+'.json');
 assert.equal(ref.bytes,Buffer.byteLength(JSON.stringify(original)));
 assert.deepEqual(JSON.parse(await readFile(join(root,archivePath),'utf8')),original);
 assert.deepEqual((await hooks.afterTool(context)).result.output.evidence,ref);
 assert.equal(ref.path,undefined);
 assert.equal((await hooks.beforeTool(call('read_files',archivePath))).skip,true);
 for(const name of ['runtime__document_search','tenant_data__search','search_codebase']){
  const response=await hooks.afterTool(call(name,{}, {output:'sensitive'.repeat(600)}));
  assert.equal(response.result.output.evidence.status,'AVAILABLE');
  assert.doesNotMatch(JSON.stringify(response),/sensitive/);
 }
 assert.equal(await hooks.afterTool(call('runtime__web_search',{}, {output:'small receipt'})),undefined);
 assert.equal(await hooks.afterTool(call('skills',{}, {output:'on demand guidance'})),undefined);
});

test('evidence checker exit codes remain visible while its private report stays protected',async t=>{
 const {root,hooks}=await fixture(t);
 await mkdir(join(root,'work'));
 await writeFile(join(root,'work/evidence-check.json'),'{"private":"PRIVATE EVIDENCE"}');
 const command={commands:['python3 -I -B -m analysis_sdk.evidence --request work/question.json']};
 for(const exitCode of [2,3,4,5]){
  const {result}=await hooks.afterTool(call('run_commands',command,{
   output:[{success:false,error:`Command exited with code ${exitCode}`,stdout:'PRIVATE EVIDENCE'}],isError:true,
  }));
  assert.deepEqual(result.output.diagnostics,[{success:false,exitCode}]);
  assert.doesNotMatch(JSON.stringify(result),/PRIVATE EVIDENCE/);
 }
 assert.equal((await hooks.beforeTool(call('read_files','work/evidence-check.json'))).skip,true);
 const {result}=await hooks.afterTool(call('run_commands',{
  commands:[command.commands[0]+'; echo "outer"'],
 },{output:[{success:true,exitCode:0,stdout:'PRIVATE EVIDENCE'}]}));
 assert.deepEqual(result.output.shellStatus,{scope:'OUTER_SHELL',internalCommandStatus:'UNOBSERVED'});
 assert.doesNotMatch(JSON.stringify(result),/PRIVATE EVIDENCE/);
});

test('reports a Python directory error without exposing the exception path or raw stderr',async t=>{
 const {hooks}=await fixture(t);
 const {result}=await hooks.afterTool(call('run_commands',{commands:['python3 analyze.py']},{
  output:[{success:false,error:'Command exited with code 1',
   stderr:"IsADirectoryError: [Errno 21] Is a directory: '/private/catalog-directory'"}],isError:true,
 }));
 assert.deepEqual(result.output.diagnostics,[{success:false,exitCode:1,errorType:'IsADirectoryError'}]);
 assert.doesNotMatch(JSON.stringify(result),/private\/catalog-directory/);
});

test('only an intact authorized delivery checker returns its bounded diagnostic codes',async t=>{
 const {root}=await fixture(t);
 const script='.agents/skills/offline-report/scripts/check-delivery.py';
 const checker='print("trusted")\n';
 await mkdir(dirname(join(root,script)),{recursive:true});
 await writeFile(join(root,script),checker);
 const manifestPath=join(root,'skills.json');
 await writeFile(manifestPath,JSON.stringify([{path:script,size:Buffer.byteLength(checker),
  sha256:createHash('sha256').update(checker).digest('hex')}]));
 const hooks=createAnalysisToolHooks(root,manifest,{},manifestPath);
 const result={output:[{success:false,result:'[Command exited with code 1]\n'+
  JSON.stringify({status:'FAILED',codes:['RESULT_COUNT_INVALID','RESULT_REFERENCE_MISSING_AS_VALUE'],diagnostics:['PRIVATE'],browser:'NOT_RUN'})}]};
 const invoke=command=>hooks.afterTool(call('run_commands',{commands:[command]},result));
 const entry='python3 -I -B '+script;
 const valid=await invoke(entry);
 assert.deepEqual(valid.result.output.preview,{status:'FAILED',codes:['RESULT_COUNT_INVALID','RESULT_REFERENCE_MISSING_AS_VALUE'],browser:'NOT_RUN'});
 assert.deepEqual((await invoke('python3 -I -B .agents/skills/*/scripts/check-delivery.py')).result.output.preview,
  valid.result.output.preview);
 assert.doesNotMatch(JSON.stringify(valid.result),/PRIVATE/);
 assert.equal((await invoke(entry+' && echo unrelated')).result.output.preview,undefined);
 await writeFile(join(root,script),'changed');
 assert.equal((await invoke(entry)).result.output.preview,undefined);
});

test('authorized preparation returns only bounded status, failure codes and count',async t=>{
 const {root}=await fixture(t);
 const script='.agents/skills/analysis-framework/scripts/prepare-delivery.py';
 const body='print("candidate")';
 await mkdir(dirname(join(root,script)),{recursive:true});
 await writeFile(join(root,script),body);
 const grant=join(root,'delivery-skill.json');
 await writeFile(grant,JSON.stringify([{path:script,size:Buffer.byteLength(body),
  sha256:createHash('sha256').update(body).digest('hex')}]));
 const hooks=createAnalysisToolHooks(root,manifest,{},grant);
 const command='python3 -I -B '+script+' output/result/result.json';
 const observed=async (line,invocation=command)=>
  (await hooks.afterTool(call('run_commands',{commands:[invocation]},{
   output:[{success:line.status==='PASSED',result:JSON.stringify({...line,private:'SENSITIVE_FIXTURE'})}]
  }))).result.output;
 const pass={status:'PASSED',codes:[],artifactCount:1};
 const fail={status:'FAILED',codes:['SELECTED_ARTIFACT_MISSING'],artifactCount:0};
 assert.deepEqual((await observed(pass)).preview,pass);
 assert.deepEqual((await observed(fail)).preview,fail);
 const schemaError={status:'FAILED',codes:['RESULT_SCHEMA_INVALID'],artifactCount:0};
 assert.deepEqual((await observed(schemaError,'cd /workspace && '+command)).preview,schemaError);
 const issue={code:'RESULT_SCHEMA_INVALID',path:'output/result/result.json',message:'Invalid evidence-bound result at metrics[4].status'};
 assert.deepEqual((await observed({...schemaError,issues:[issue,{...issue,message:'RAW PRIVATE VALUE'}]})).preview,
  {...schemaError,issues:[issue]});
 assert.equal((await observed(schemaError,'cd /tmp && '+command)).preview,undefined);
 assert.equal((await observed(schemaError,'cd /workspace && '+command+' | cat')).preview,undefined);
 assert.equal((await observed(pass,command+' && cat private')).preview,undefined);
 assert.doesNotMatch(JSON.stringify(await observed(pass)),/SENSITIVE_FIXTURE/);
 await writeFile(join(root,script),'changed');
 assert.equal((await observed(pass)).preview,undefined);
});

test('traceback feedback uses verified authored source, not exception text or restricted files',async t=>{
 const {root,hooks}=await fixture(t);
 const authored='analyze.py', body='return missing_total + 1';
 await writeFile(join(root,authored),body);
 await hooks.afterTool(call('editor',{path:authored,new_text:body},{output:'created'}));
 const traceback=`Traceback (most recent call last):\n  File "${join(root,authored)}", line 1\n    PRIVATE STDOUT\n  File "${join(root,'downloads/data.csv')}", line 1\nNameError: name 'missing_total' is not defined PRIVATE VALUE`;
 const reply=await hooks.afterTool(call('run_commands',{}, {output:[{success:false,result:traceback}]}));
 const diagnostic=reply.result.output.diagnostics[0];
 assert.deepEqual(diagnostic.sourceFrames,[{path:authored,line:1,excerpt:body}]);
 assert.equal(diagnostic.identifier,'missing_total');
 assert.doesNotMatch(JSON.stringify(reply),/PRIVATE/);
 await writeFile(join(root,authored),'changed after editor');
 const changed=await hooks.afterTool(call('run_commands',{}, {output:[{success:false,result:traceback}]}));
 assert.equal(changed.result.output.diagnostics[0].sourceFrames,undefined);
});

test('native line insert preserves authored reads and traceback frames with verified bytes',async t=>{
 const {root,hooks}=await fixture(t);
 const path='report.py', initial='def render():\r\n    return None\r\n';
 await writeFile(join(root,path),initial);
 await hooks.afterTool(call('editor',{path,new_text:initial},{output:'created'}));
 const insert={path,insert_line:2,new_text:'    missing_total\n    # preview'};
 await hooks.beforeTool(call('editor',insert));
 await writeFile(join(root,path),'def render():\r\n    missing_total\r\n    # preview\r\n    return None\r\n');
 await hooks.afterTool(call('editor',insert,{output:'inserted'}));
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
 const read={output:[{query:join(root,path)+':2-2',result:'2 |     missing_total'}]};
 assert.equal(await hooks.afterTool(call('read_files',path,read)),undefined);
 const traceback=`  File "${join(root,path)}", line 2\nNameError: name 'missing_total' is not defined`;
 const result=(await hooks.afterTool(call('run_commands',{}, {output:[{success:false,result:traceback}]}))).result.output;
 assert.deepEqual(result.diagnostics[0].sourceFrames,[{path,line:2,excerpt:'    missing_total'}]);
 await hooks.beforeTool(call('editor',insert));
 await writeFile(join(root,path),'data copied by a different tool');
 await hooks.afterTool(call('editor',insert,{output:'inserted'}));
 assert.equal((await hooks.beforeTool(call('read_files',path))).skip,true);
});

test('quoted literal writes let the model read its own source without disclosing copied data',async t=>{
 const {root,hooks}=await fixture(t);
 const path='work/analysis/business/metrics.py';
 const target=join(root,path);
 await mkdir(dirname(target),{recursive:true});
 await writeFile(target,'def analyze(datasets):\n    return {}\n');
 await hooks.afterTool(call('run_commands',{commands:[`cd /workspace && cat > ${path} <<'PY'\ndef analyze(datasets):\n    return {}\nPY\npython -I -B work/analysis/analysis.py analyze`]}, {output:[]}));
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
 await writeFile(target,'private data copied by shell');
 await hooks.afterTool(call('run_commands',{commands:[`cat input/data/0/rows.jsonl > ${path}`]}, {output:[]}));
 assert.equal((await hooks.beforeTool(call('read_files',path))).skip,true);
});

test('only a successful Starter preview returns bounded execution counts',async t=>{
 const {hooks}=await fixture(t);
 const counts={loadedDatasets:2,analysisMs:45,metricsCount:1,chartsCount:1};
 const metricValues=[{status:'MEASURED_NONZERO',value:35,source:'private'},{status:'MISSING',value:null}];
 const child={success:true,result:'private stdout\n'+JSON.stringify({status:'SUCCEEDED',...counts,metricValues,raw:'private'})};
 const run=input=>hooks.afterTool(call('run_commands',input,{output:[child]})).then(reply=>reply.result.output);
 const command='python -I -B work/analysis/analysis.py analyze';
 const receipt=await run({commands:[command]});
 assert.deepEqual(receipt.preview,counts);
 assert.doesNotMatch(JSON.stringify(receipt),/private/);
 const wrapped={commands:['cd /workspace && '+command.replace('work/','/workspace/work/')+' 2>&1 | tail -40']};
 const shellObject={commands:[{command:wrapped.commands[0]}]};
 assert.deepEqual((await run(wrapped)).preview,receipt.preview);
 assert.deepEqual((await run(shellObject)).preview,receipt.preview);
 assert.equal(await hooks.beforeTool(call('run_commands',wrapped,{})),undefined);
 assert.equal(await hooks.beforeTool(call('run_commands',shellObject,{})),undefined);
 assert.equal(await hooks.beforeTool(call('run_commands',{commands:[command+' && echo unrelated']},{})),undefined);
 assert.equal((await run({commands:[command+'; pwd']})).preview,undefined);
 child.success=false;
 assert.equal((await run({commands:[command]})).preview,undefined);
});

test('the fixed exploration command exposes execution counts without query rows or field names',async t=>{
 const {hooks}=await fixture(t);
 const data={schemaVersion:'analysis-tool-receipt.v1',tool:'analysis.explore',status:'SUCCEEDED',
  rows:2,fieldsCount:1,durationMs:14,fields:['private field'],rowsData:[{secret:43}]};
 const output=[{success:true,result:JSON.stringify(data)}];
 const execute=command=>hooks.afterTool(call('run_commands',{commands:[command]},{output})).then(x=>x.result.output);
 const receipt=await execute('python -I -B -m analysis_sdk --explore');
 assert.deepEqual(receipt.preview,{rows:2,fieldsCount:1,durationMs:14});
 assert.deepEqual((await execute('cd /workspace && python -I -B -m analysis_sdk --explore 2>&1')).preview,receipt.preview);
 assert.deepEqual((await execute({command:'cd /workspace && python -I -B -m analysis_sdk --explore 2>&1'})).preview,receipt.preview);
 assert.doesNotMatch(JSON.stringify(receipt),/private field|secret/);
 assert.equal((await execute('cd /tmp && python -I -B -m analysis_sdk --explore 2>&1')).preview,undefined);
 assert.equal((await execute('python -I -B -m analysis_sdk --query-request work/probe.json')).preview,undefined);
});

test('a Starter validation failure shows a bounded metric diagnostic',async t=>{
 const {hooks}=await fixture(t);
 const input={commands:['python -I -B work/analysis/analysis.py analyze']};
 const result=[{success:false,error:'Command exited with code 2',
  result:'private data\n{"status": "INVALID_METRICS", "code": "METRIC_NUMBER", "metricIndex": 4, "repair": "private data"}'}];
 const receipt=(await hooks.afterTool(call('run_commands',input,{output:result,isError:true}))).result.output;
 assert.equal(receipt.preview?.code,'METRIC_NUMBER');
 assert.equal(receipt.preview?.metricIndex,4);
 assert.doesNotMatch(JSON.stringify(receipt),/private data/);
 assert.equal((await hooks.afterTool(call('run_commands',{commands:['cat work/log']},{output:result,isError:true}))).result.output.preview,undefined);
});

test('a mixed native read preserves requested ranges and returns only authorized files',async t=>{
 const {root,hooks}=await fixture(t);
 const path='analyze.py', body='print("hello")';
 await hooks.afterTool(call('editor',{path,new_text:body},{output:'created'}));
 const allowed={path,start_line:1,end_line:1};
 const input={files:[{path:'input/data/0/rows.jsonl'},allowed,{path:manifest}]};
 const decision=await hooks.beforeTool(call('read_files',input));
 assert.deepEqual(decision.input,{files:[allowed,{path:manifest}]});
 const output=[{query:join(root,path),result:'1 | '+body},{query:join(root,manifest),result:'1 | {"datasets":[]}'}];
 assert.equal(await hooks.afterTool(call('read_files',input,{output})),undefined);
 const leaked=[...output,{query:join(root,'input/data/0/rows.jsonl'),result:'RAW PRIVATE ROW'}];
 assert.equal((await hooks.afterTool(call('read_files',input,{output:leaked}))).result.output.code,
  'ANALYSIS_TOOL_READ_NOT_ADMITTED');
 await mkdir(join(root,'work'));
 await writeFile(join(root,'work','copy.txt'),'RAW PRIVATE ROW');
 await writeFile(join(root,'delivery_manifest.json'), '{}');
 for(const artifact of ['work/copy.txt','delivery_manifest.json'])
  assert.equal((await hooks.beforeTool(call('read_files',{files:[{path:artifact}]}))).skip,true);
});

test('only a verified authored replacement remains readable',async t=>{
 const {root,hooks}=await fixture(t);
 const path='analyze.py', before='print("hello")';
 await writeFile(join(root,path),before);
 await hooks.afterTool(call('editor',{path,new_text:before},{output:'created'}));
 const bad=call('editor',{path,old_text:'absent',new_text:'world'});
 assert.equal(await hooks.beforeTool(bad),undefined);
 assert.equal(await hooks.beforeTool(bad),undefined);
 const edit=call('editor',{path,old_text:'hello',new_text:'world'});
 assert.equal(await hooks.beforeTool(edit),undefined);
 await writeFile(join(root,path),'print("world")');
 await hooks.afterTool({...edit,result:{output:'replaced'}});
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
 await writeFile(join(root,path),'print("outside editor")');
 assert.equal((await hooks.beforeTool(call('read_files',path))).skip,true);
 const replacement='x'.repeat(6500);
 assert.equal(await hooks.beforeTool(call('editor',{path,new_text:replacement})),undefined);
 await writeFile(join(root,path),replacement);
 await hooks.afterTool(call('editor',{path,new_text:replacement},{output:'replaced'}));
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
});

test('bounded native insert and delete preserve provenance of a large authored source',async t=>{
 const {root,hooks}=await fixture(t);
 const path='large.py', file=join(root,path);
 let body='header = True\n';
 await writeFile(file,body);
 await hooks.afterTool(call('editor',{path,new_text:body},{output:'created'}));
 for(let block=0;block<8;block++){
  const lines=Array.from({length:110},(_,line)=>'# block '+block+' '+line+' '+ 'x'.repeat(28));
  const input={path,insert_line:2,new_text:lines.join('\n')};
  assert.ok(input.new_text.length<6000);
  await hooks.beforeTool(call('editor',input));
  body=['header = True',...lines,...body.split('\n').slice(1)].join('\n');
  await writeFile(file,body);
  await hooks.afterTool(call('editor',input,{output:'inserted'}));
  assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
 }
 assert.ok(body.length>=30000);
 const old_text=body.split('\n')[1]+'\n', input={path,old_text,new_text:''};
 await hooks.beforeTool(call('editor',input));
 body=body.replace(old_text,'');
 await writeFile(file,body);
 await hooks.afterTool(call('editor',input,{output:'removed'}));
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
 assert.equal(await readFile(file,'utf8'),body);
});

test('native truncation of an authored long line preserves exact safe prefixes',async t=>{
 const {root,hooks}=await fixture(t);
 const path='analysis.json', body=JSON.stringify({summary:'x'.repeat(2500)});
 await writeFile(join(root,path),body);
 await hooks.afterTool(call('editor',{path,new_text:body},{output:'created'}));
 const read={files:[{path}]};
 const excerpt='1 | '+body.slice(0,2000)+' [line truncated]';
 assert.equal(await hooks.afterTool(call('read_files',read,{output:[{query:path,result:excerpt}]})),undefined);
 for(const result of [excerpt.replace('xx','secret'),excerpt+' more text']){
  const reply=await hooks.afterTool(call('read_files',read,{output:[{query:path,result}]}));
  assert.equal(reply.result.output.code,'ANALYSIS_TOOL_READ_NOT_ADMITTED');
  assert.doesNotMatch(JSON.stringify(reply),/secret|more text/);
 }
});

test('verified CRLF anchors recover when the native acknowledgement is lost',async t=>{
 const {root,hooks}=await fixture(t);
 const path='analysis.py', before='x = 1\r\ny = 2\r\n';
 await writeFile(join(root,path),before);
 await hooks.afterTool(call('editor',{path,new_text:before},{output:'created'}));
 const edit=call('editor',{path,old_text:'x = 1\ny = 2',new_text:'x = 3\ny = 4'});
 const decision=await hooks.beforeTool(edit);
 assert.equal(decision.input.old_text,'x = 1\r\ny = 2');
 await writeFile(join(root,path),'x = 3\r\ny = 4\r\n');
 assert.equal(await hooks.beforeTool(edit),undefined);
 assert.equal(await hooks.beforeTool(call('read_files',path)),undefined);
});

test('unverified scratch diagnostics do not enter the replacement loop',async t=>{
 const {root,hooks}=await fixture(t);
 await mkdir(join(root,'work'));
 await writeFile(join(root,'work','diagnostic.txt'),'private command output');
 const edit=call('editor',{path:'work/diagnostic.txt',old_text:'obsolete contents',new_text:'new'});
 const decision=await hooks.beforeTool(edit);
 assert.match(decision.reason,/ANALYSIS_EDIT_SCRATCH_EVIDENCE/);
 assert.doesNotMatch(decision.reason,/private command output/);
 assert.equal(await hooks.beforeTool(call('editor',{path:'work/analysis.py',new_text:'print(1)'})),undefined);
});

test('model-authored report and safe shell metadata keep native output',async t=>{
 const {root,hooks}=await fixture(t);
 const path=join(root,'output/report/findings.md'), body='# Findings\nKnown observation.';
 await mkdir(dirname(path),{recursive:true});
 await writeFile(path,body);
 const read=call('read_files',{files:[{path}]},{output:[{query:path,result:'1 | # Findings\n2 | Known observation.'}]});
 assert.equal((await hooks.beforeTool(read)).skip,true);
 await hooks.afterTool(call('editor',{path,new_text:body},{output:'created'}));
 assert.equal(await hooks.beforeTool(read),undefined);
 assert.equal(await hooks.afterTool(read),undefined);
 const injected=await hooks.afterTool({...read,result:{output:[{query:path,result:'1 | Raw secret'}]}});
 assert.equal(injected.result.output.code,'ANALYSIS_TOOL_READ_NOT_ADMITTED');
 assert.match(injected.result.output.guidance,/ANALYSIS_MODEL_OBSERVATION_RESTRICTED/);
 assert.doesNotMatch(JSON.stringify(injected.result.output),/Raw secret/);
 await writeFile(path,'report modified by Python');
 assert.equal((await hooks.beforeTool(read)).skip,true);
 assert.equal(await hooks.afterTool(call('run_commands',{commands:['pwd']},{output:'/workspace'})),undefined);
 assert.equal((await hooks.afterTool(call('run_commands',{commands:['pwd; cat input/secret']},
  {output:'raw'}))).result.output.modelView,'BOUNDED_DIAGNOSTICS');
});

test('safe version streams are usable while arbitrary output and audit paths stay private',async t=>{
 const {hooks}=await fixture(t);
 const output=[{success:true,exitCode:0,stderr:'Python 3.11.18\n',stdout:'PRIVATE STDOUT'}];
 const invoke=commands=>hooks.afterTool(call('run_commands',{commands},{output})).then(reply=>reply.result.output);
 const version=await invoke([{command:'python',args:['--version']}]);
 assert.deepEqual(version.streams,{stderr:'Python 3.11.18'});
 assert.deepEqual(version.diagnostics,[{success:true,exitCode:0}]);
 assert.doesNotMatch(JSON.stringify(version),/PRIVATE STDOUT|\.runtime-tool-results/);
 assert.equal((await invoke(['python --version; cat work/log'])).streams,undefined);
 assert.equal((await invoke([{command:'python --version',args:['cat']}])).streams,undefined);
});

test('test diagnostics show the actual exit code and a bounded summary without the test log',async t=>{
 const {hooks}=await fixture(t);
 const input={commands:['python -m unittest']};
 const output=[{success:false,exitCode:1,stderr:'private test fixture\nRan 12 tests in 0.002s\n\nFAILED (failures=1)'}];
 const receipt=(await hooks.afterTool(call('run_commands',input,{output}))).result.output;
 assert.equal(receipt.outcome,'ERROR');
 assert.deepEqual(receipt.diagnostics,[{success:false,exitCode:1,tests:{framework:'unittest',count:12,status:'FAILED'}}]);
 assert.doesNotMatch(JSON.stringify(receipt),/private test fixture/);
});

test('task-distributed Skill reads keep native output and reject substitutions',async t=>{
 const {root}=await fixture(t);
 const path='.agents/skills/runtime-image-a/report/SKILL.md';
 const body='# Safe Skill\nRun the task helper.';
 const file=join(root,path);
 await mkdir(dirname(file),{recursive:true});
 await writeFile(file,body);
 const list=join(root,'disclosed-skills.json');
 const raw='input/data/0/rows.jsonl';
 const grant=(path,bytes)=>({path,size:Buffer.byteLength(bytes),sha256:createHash('sha256').update(bytes).digest('hex')});
 await writeFile(list,JSON.stringify([grant(path,body),grant(raw,await readFile(join(root,raw)))]));
 const hooks=createAnalysisToolHooks(root,manifest,{},list);
 const allowed={path,start_line:2,end_line:2};
 const read=call('read_files',{files:[allowed,{path:raw}]},{output:[{query:path+':2-2',result:'2 | Run the task helper.'}]});
 assert.deepEqual((await hooks.beforeTool(read)).input.files,[allowed]);
 assert.equal(await hooks.afterTool(read),undefined);
 const replaced=await hooks.afterTool({...read,result:{output:[{query:file,result:'2 | RAW DATA'}]}});
 assert.equal(replaced.result.output.code,'ANALYSIS_TOOL_READ_NOT_ADMITTED');
 const unlisted='.agents/skills/runtime-image-a/clone.md';
 await writeFile(join(root,unlisted),body);
 await hooks.afterTool(call('editor',{path:unlisted,new_text:body},{output:'created'}));
 assert.equal((await hooks.beforeTool(call('read_files',unlisted))).skip,true);
 await writeFile(file,body.replace('Safe','Fake'));
 assert.equal((await hooks.beforeTool(call('read_files',path))).skip,true);
});

test('a trusted synthetic projection is readable while raw and derived values stay protected',async t=>{
 const {root}=await fixture(t);
 const raw='input/data/0/rows.jsonl';
 const approved='.agents/skills/runtime-image-a/approved-projection.json';
 const derived='work/derived.json';
 const sentinel='RESTRICTED_SYNTHETIC_VALUE';
 const source=JSON.stringify({observed:5,sensitive:sentinel});
 const projection=JSON.stringify({observed:5});
 for(const [file,body] of [[raw,source],[approved,projection],[derived,source]]){
  await mkdir(dirname(join(root,file)),{recursive:true});
  await writeFile(join(root,file),body);
 }
 const grant=join(root,'disclosed-skills.json');
 await writeFile(grant,JSON.stringify([{path:approved,size:Buffer.byteLength(projection),
  sha256:createHash('sha256').update(projection).digest('hex')}]));
 const hooks=createAnalysisToolHooks(root,manifest,{},grant);
 const read=call('read_files',{files:[{path:approved},{path:raw},{path:derived}]},
  {output:[{query:approved,result:'1 | '+projection}]});
 assert.deepEqual((await hooks.beforeTool(read)).input.files,[{path:approved}]);
 assert.equal(await hooks.afterTool(read),undefined);
 const output=await hooks.afterTool(call('run_commands',{commands:['cat '+derived]},
  {output:[{success:true,exitCode:0,stdout:source}]}));
 assert.doesNotMatch(JSON.stringify(output.result),new RegExp(sentinel));
 assert.equal(output.result.output.modelView,'BOUNDED_DIAGNOSTICS');
});

test('hook failures and results from other large tools never forward the raw payload',async t=>{
 const {root,hooks}=await fixture(t);
 const raw='RAW_DATA_SENTINEL'.repeat(400);
 const broken=createAnalysisToolHooks(root,manifest,{
  beforeTool(){throw new Error('private before detail');},
  afterTool(){throw new Error('private after detail');},
 });
 assert.match((await broken.beforeTool(call('read_file',manifest))).reason,/ANALYSIS_TOOL_POLICY_CHECK_FAILED/);
 const result=(await broken.afterTool(call('python_execute',{}, {output:raw}))).result;
 assert.equal(result.output.code,'ANALYSIS_TOOL_POLICY_FAILED');
 assert.equal(result.output.omitted,true);
 assert.doesNotMatch(JSON.stringify(result),/RAW_DATA_SENTINEL|private after detail/);
 assert.equal(JSON.parse(await readFile(join(root,'.runtime-tool-results',result.output.evidence.sha256+'.json'),'utf8')),raw);
 const recovered=createAnalysisToolHooks(root,manifest);
 const stored=(await recovered.afterTool(call('some_other_tool',{}, {output:raw}))).result.output.evidence;
 assert.deepEqual(stored,result.output.evidence);
 await rm(join(root,'.runtime-tool-results'),{recursive:true,force:true});
 await writeFile(join(root,'.runtime-tool-results'),'not a directory');
 const failed=(await hooks.afterTool(call('run_commands',{}, {output:raw}))).result;
 assert.equal(failed.output.code,'ANALYSIS_TOOL_EVIDENCE_WRITE_FAILED');
 assert.doesNotMatch(JSON.stringify(failed),/RAW_DATA_SENTINEL/);
});

test('analysis evidence fails closed on capacity and integrity errors', async t => {
 const {root,hooks}=await fixture(t);
 const output='PRIVATE_EVIDENCE_SENTINEL'.repeat(300);
 const invoke=async value=>(await hooks.afterTool(call('run_commands',{}, {output:value}))).result.output;
 const stored=await invoke(output);
 const path=join(root,'.runtime-tool-results',stored.evidence.sha256+'.json');
 await writeFile(path, 'corrupt');
 const mismatch=await invoke(output);
 assert.equal(mismatch.evidence.status,'WRITE_FAILED');
 assert.equal(mismatch.evidence.path,undefined);
 assert.doesNotMatch(JSON.stringify(mismatch),/PRIVATE_EVIDENCE_SENTINEL/);

 const directory=dirname(path);
 await rm(path);
 await Promise.all(Array.from({length:512},(_,i)=>writeFile(join(directory,i.toString(16).padStart(64,'0')+'.json'),'')));
 const fileLimit=await invoke(output);
 assert.equal(fileLimit.evidence.status,'RESOURCE_LIMIT');
 assert.equal(fileLimit.evidence.path,undefined);
 assert.doesNotMatch(JSON.stringify(fileLimit),/PRIVATE_EVIDENCE_SENTINEL/);

 await rm(directory,{recursive:true});
 const byteLimit=await invoke(output.padEnd(32*1024*1024,'x'));
 assert.equal(byteLimit.evidence.status,'RESOURCE_LIMIT');
 assert.equal(byteLimit.evidence.path,undefined);
 assert.doesNotMatch(JSON.stringify(byteLimit),/PRIVATE_EVIDENCE_SENTINEL/);
});
