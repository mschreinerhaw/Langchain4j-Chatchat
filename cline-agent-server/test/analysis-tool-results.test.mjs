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

test('native tool hook preserves correlation and compact diagnostics and archives original results',async t=>{
 const {root,hooks}=await fixture(t);
 const original=[{success:false,error:'Command exited with code 1',
  result:'  File "/workspace/analyze.py", line 7\nValueError: RAW PRIVATE ROW\n'+'x'.repeat(80_000)}];
 const context=call('run_commands',{}, {output:original,isError:true});
 const {result}=await hooks.afterTool(context);
 assert.equal(result.isError,true);
 assert.equal(context.toolCall.toolCallId,'native-call-1');
 assert.deepEqual(result.output.diagnostics,[{success:false,exitCode:1,errorType:'ValueError',file:'analyze.py',line:7}]);
 assert.doesNotMatch(JSON.stringify(result),/RAW PRIVATE ROW/);
 assert.doesNotMatch(result.output.guidance,/analysis_summary\.json/);
 assert.ok(JSON.stringify(result).length<1_500);
 const ref=result.output.evidence;
 assert.equal(ref.bytes,Buffer.byteLength(JSON.stringify(original)));
 assert.deepEqual(JSON.parse(await readFile(join(root,ref.path),'utf8')),original);
 assert.equal((await hooks.afterTool(context)).result.output.evidence.path,ref.path);
 assert.equal((await hooks.beforeTool(call('read_files',ref.path))).skip,true);
 for(const name of ['runtime__document_search','tenant_data__search','search_codebase']){
  const response=await hooks.afterTool(call(name,{}, {output:'sensitive'.repeat(600)}));
  assert.equal(response.result.output.evidence.status,'AVAILABLE');
  assert.doesNotMatch(JSON.stringify(response),/sensitive/);
 }
 assert.equal(await hooks.afterTool(call('runtime__web_search',{}, {output:'small receipt'})),undefined);
 assert.equal(await hooks.afterTool(call('skills',{}, {output:'on demand guidance'})),undefined);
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
 await writeFile(path,'report modified by Python');
 assert.equal((await hooks.beforeTool(read)).skip,true);
 assert.equal(await hooks.afterTool(call('run_commands',{commands:['pwd']},{output:'/workspace'})),undefined);
 assert.equal((await hooks.afterTool(call('run_commands',{commands:['pwd; cat input/secret']},
  {output:'raw'}))).result.output.modelView,'REFERENCE_ONLY');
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
 assert.equal(JSON.parse(await readFile(join(root,result.output.evidence.path),'utf8')),raw);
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
 const path=join(root,stored.evidence.path);
 await writeFile(path, 'corrupt');
 const mismatch=await invoke(output);
 assert.equal(mismatch.evidence.status,'WRITE_FAILED');
 assert.equal(mismatch.evidence.path,null);
 assert.doesNotMatch(JSON.stringify(mismatch),/PRIVATE_EVIDENCE_SENTINEL/);

 const directory=dirname(path);
 await rm(path);
 await Promise.all(Array.from({length:512},(_,i)=>writeFile(join(directory,i.toString(16).padStart(64,'0')+'.json'),'')));
 const fileLimit=await invoke(output);
 assert.equal(fileLimit.evidence.status,'RESOURCE_LIMIT');
 assert.equal(fileLimit.evidence.path,null);
 assert.doesNotMatch(JSON.stringify(fileLimit),/PRIVATE_EVIDENCE_SENTINEL/);

 await rm(directory,{recursive:true});
 const byteLimit=await invoke(output.padEnd(32*1024*1024,'x'));
 assert.equal(byteLimit.evidence.status,'RESOURCE_LIMIT');
 assert.equal(byteLimit.evidence.path,null);
 assert.doesNotMatch(JSON.stringify(byteLimit),/PRIVATE_EVIDENCE_SENTINEL/);
});
