import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,readdir,writeFile,mkdir,symlink,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {dirname,join} from 'node:path';
import {createHash} from 'node:crypto';
import {stageNativeSkills,stageNativeDownload,runtimeMcpReply,nativeSkillDiscoveryContext,nativeReportSkillContext,
 nativeCodingSkillIndex,nativeCodingSkillContext} from '../src/native-capability-files.mjs';
import {isNativeCoding,publishedTemplatePermission} from '../src/task-contract.mjs';
const sha=b=>createHash('sha256').update(b).digest('hex');
async function root(t){const p=await mkdtemp(join(tmpdir(),'capability-'));t.after(()=>rm(p,{recursive:true,force:true}));return p;}
const card={id:'agent-skill',name:'python-data-analysis',description:'Custom authorized methodology',version:'v1',files:[{path:'SKILL.md',content:'---\nname: original-name\ndescription: Custom methodology\ndisable-model-invocation: true\n---\nRead references/check.txt',encoding:'utf8'},{path:'references/check.txt',content:'data quality checklist',encoding:'utf8'}]};
test('native task directories preserve image Skills, namespace Agent collisions, metadata and resources',async t=>{
 const p=await root(t),events=[];const index=await stageNativeSkills(p,[card],(type,data)=>events.push({type,...data}));
 const entry=index.find(s=>s.id===card.id);assert.equal(entry.version,'v1');assert.equal(entry.description,card.description);
 assert.equal(await readFile(join(p,entry.path),'utf8').then(t=>t.includes('disable-model-invocation: true')),true);
 const context=nativeSkillDiscoveryContext(index);assert(context.includes(entry.path));assert(context.includes('Respect each Skill frontmatter'));
 assert(!context.includes('data quality checklist'));assert.equal(nativeSkillDiscoveryContext([]),'');
 const folders=await readdir(join(p,'.agents/skills'));assert(folders.some(n=>n.startsWith('runtime-image-')));
 const name=folders.find(n=>n.startsWith('runtime-agent-'));
 const text=await readFile(join(p,'.agents/skills',name,'SKILL.md'),'utf8');assert(text.includes('disable-model-invocation: true'));assert(text.includes('name: '+name));assert(text.includes('Read references/check.txt'));
 assert.equal(await readFile(join(p,'.agents/skills',name,'references/check.txt'),'utf8'),'data quality checklist');assert(events.some(e=>e.skillId===card.id&&e.version==='v1'));
});
test('Native Coding stages only authorized task Skills and leaves project Skills in place',async t=>{
 const workspace=await root(t),contract={version:2,nativeTaskKind:'GENERIC'};
 const projectSkill=join(workspace,'.agents','skills','project','SKILL.md');
 await mkdir(dirname(projectSkill),{recursive:true});
 await writeFile(projectSkill,'Project Skill');
 const context={nativeCoding:isNativeCoding(contract)};
 assert.equal(context.nativeCoding,true);
 const empty=await stageNativeSkills(workspace,[],undefined,context);
 assert.equal(nativeSkillDiscoveryContext(empty),'');
 const index=await stageNativeSkills(workspace,[card],undefined,context);
 assert.deepEqual(index.map(entry=>entry.id),[card.id]);
 assert.equal(await readFile(projectSkill,'utf8'),'Project Skill');
 assert.equal(isNativeCoding({...contract,analysisMetadataPath:'input/catalog.json'}),true);
 for(const specialized of [{nativeTaskKind:'DATA_ANALYSIS'},{nativeTaskKind:'INTERPRETATION_PLANNING'},
  {composableReport:true},{nodeArtifactContract:'asset-selection.v1'},{nativeTaskKind:undefined}]){
  assert.equal(isNativeCoding({...contract,...specialized}),false);
 }
});
test('HTML image guidance is staged as an on-demand native Skill',async t=>{
 const workspace=await root(t),index=await stageNativeSkills(workspace);
 const skill=index.find(entry=>entry.id==='builtin:html-image-assets');
 assert.equal(skill?.source,'image');
 const contents=await readFile(join(workspace,skill.path),'utf8');
 assert.equal(contents.split('\n')[1],'name: '+skill.name);
 const discovery=nativeSkillDiscoveryContext(index);
 assert(discovery.includes(skill.path));
 assert(!discovery.includes('./assets/images/monthly-balance.png'));
});
test('Native Coding advertises only compact opt-in frontmatter from its workspace and grant',async t=>{
 const workspace=await root(t);
 const skills=join(workspace,'.agents','skills');
 for(const name of ['discovery','manual']){
  await mkdir(join(skills,name),{recursive:true});
  await writeFile(join(skills,name,'SKILL.md'),
   '---\nname: '+name+'\ndescription: '+('d'.repeat(200))+'\n'+(name==='manual'?'disable-model-invocation: true\n':'')
   +'---\nbody should never be injected');
 }
 const index=await stageNativeSkills(workspace,[card],undefined,{nativeCoding:true});
 const compact=await nativeCodingSkillIndex(workspace,index);
 assert.deepEqual(compact.map(({name,source})=>({name,source})),[{name:'discovery',source:'project'}]);
 const context=nativeCodingSkillContext(compact);
 assert.match(context,/\.agents\/skills\/discovery\/SKILL\.md/);
 assert.doesNotMatch(context,/body should never be injected|runtime-agent|manual|d{141}/);
 assert.equal(nativeCodingSkillContext([]),'');
});
test('interpretation planning stages the lightweight Skill without archived-plan tooling',async t=>{
 const workspace=await root(t),events=[];
 const index=await stageNativeSkills(workspace,[],(type,data)=>events.push({type,...data}),
  {nativeTaskKind:'INTERPRETATION_PLANNING'});
 const skill=index.find(entry=>entry.id==='builtin:interpretation-plan-builder');
 assert.ok(skill);
 assert.deepEqual(events.find(e=>e.skillId===skill.id)?.files.map(f=>f.path),['SKILL.md']);
 const instructions=await readFile(join(workspace,skill.path),'utf8');
 assert.match(instructions,/frozen output contract/);
 assert.match(instructions,/empty keyword list/);
 assert.doesNotMatch(instructions,/submit_and_exit|tool_calls|template_id|planned_mcp_call_count/);
 assert.doesNotMatch(instructions,/check_plan\.py|JSON Schema/);
});
test('data acquisition stages the verified snapshot helper for Native analysis',async t=>{
 const workspace=await root(t),events=[];
 const index=await stageNativeSkills(workspace,[],(type,data)=>events.push({type,...data}),
  {nativeTaskKind:'DATA_ANALYSIS'});
 const skill=index.find(entry=>entry.id==='builtin:data-acquisition');
 assert.ok(skill);
 const resource=events.find(e=>e.skillId===skill.id)?.files.find(f=>f.path==='scripts/runtime_jsonl.py');
 assert.ok(resource);
 assert.equal(sha(await readFile(join(workspace,dirname(skill.path),resource.path))),resource.sourceSha256);
});
test('an explicitly composable report stages its generator, schema and linked data helper',async t=>{
 const workspace=await root(t),events=[];
 const index=await stageNativeSkills(workspace,[],(type,data)=>events.push({type,...data}),
  {nativeTaskKind:'DATA_ANALYSIS',composableReport:true});
 assert.ok(index.some(entry=>entry.id==='builtin:data-acquisition'));
 const skill=index.find(entry=>entry.id==='builtin:report-generation');
 assert.ok(skill);
 const resources=events.find(e=>e.skillId===skill.id).files.filter(f=>f.path!=='SKILL.md');
 assert.deepEqual(resources.map(f=>f.path).sort(),['assets/report.css','examples/report_example.py','references/catalog-report.md','schemas/report-descriptor.json','schemas/report.json','scripts/build_report.py','scripts/component_registry.py']);
 for(const f of resources)assert.equal(sha(await readFile(join(workspace,dirname(skill.path),f.path))),f.sourceSha256);
});
test('OpenCode can discover the report SDK for each selected output mode without enabling alternate renderers',async t=>{
 for(const chartOutputMode of ['MARKDOWN_PNG','HTML_PNG','HTML_JS']){
  const workspace=await root(t);
  const index=await stageNativeSkills(workspace,[],undefined,{engineType:'OPENCODE',nativeTaskKind:'DATA_ANALYSIS',chartOutputMode});
  const skill=index.find(entry=>entry.id==='builtin:report-generation');
  assert.ok(skill);
  assert.ok(!index.some(entry=>entry.id==='builtin:runtime-report-delivery'));
  assert.match(await readFile(join(workspace,dirname(skill.path),'examples/report_example.py'),'utf8'),/from analysis_sdk.reporting import/);
  const hint=nativeReportSkillContext(index,chartOutputMode);
  assert.ok(hint.includes(skill.path));
  assert.match(hint,chartOutputMode==='MARKDOWN_PNG'?/single Markdown \(\.md\)/:/single HTML \(\.html\)/);
  assert.ok(!hint.includes('from analysis_sdk.reporting import'));
  assert.equal(nativeReportSkillContext([],chartOutputMode),'');
 }
});
test('framework Skills are scoped to the enabled analysis path and stage the executable starter',async t=>{
 const workspace=await root(t),events=[];
 const index=await stageNativeSkills(workspace,[],(type,data)=>events.push({type,...data}),
  {nativeTaskKind:'DATA_ANALYSIS',analysisFramework:true});
 const skill=index.find(entry=>entry.id==='builtin:analysis-framework');
 assert.ok(skill);
 const resource=events.find(e=>e.skillId===skill.id)?.files.find(f=>f.path==='templates/analysis/run.py');
 assert.ok(resource);
 assert.equal(sha(await readFile(join(workspace,dirname(skill.path),resource.path))),resource.sourceSha256);
 const planning=await stageNativeSkills(await root(t),[],undefined,
  {nativeTaskKind:'INTERPRETATION_PLANNING',analysisFramework:true});
 assert.ok(!planning.some(entry=>entry.id===skill.id));
});
test('frozen report Catalog tasks stage the renderer dependency without enabling other professional Skills',async t=>{
 const workspace=await root(t),index=await stageNativeSkills(workspace,[],undefined,
  {composableReport:true,professionalReports:{enabled:false}});
 const designer=index.find(entry=>entry.id==='builtin:report-designer');
 assert.ok(designer);
 assert.match(await readFile(join(workspace,dirname(designer.path),'scripts/reportkit.py'),'utf8'),/def render_bound_report/);
 assert.ok(!index.some(entry=>entry.id==='builtin:chart-designer'));
});
test('Native analysis stages the Excel Skill and hash-verified workbook profiler',async t=>{
 const workspace=await root(t),events=[];
 const index=await stageNativeSkills(workspace,[],(type,data)=>events.push({type,...data}),
  {nativeTaskKind:'DATA_ANALYSIS'});
 const skill=index.find(entry=>entry.id==='builtin:excel-analysis');
 assert.ok(skill);
 assert.match(await readFile(join(workspace,skill.path),'utf8'),/scripts\/profile_excel\.py/);
 const helper=events.find(e=>e.skillId===skill.id)?.files.find(f=>f.path==='scripts/profile_excel.py');
 assert.ok(helper);
 assert.equal(sha(await readFile(join(workspace,dirname(skill.path),helper.path))),helper.sourceSha256);
});
test('package traversal, changed source hash and symlink ancestry are rejected',async t=>{
 for(const files of [[{path:'../escape',content:'bad'}],[{path:'SKILL.md',content:'changed',sha256:'0'.repeat(64)}]]){
  const p=await root(t);await assert.rejects(stageNativeSkills(p,[{...card,files}]));
 }
 if(process.platform==='win32')return;
 const p=await root(t),outside=await root(t);await symlink(outside,join(p,'.agents'));await assert.rejects(stageNativeSkills(p),/symlink/);assert.deepEqual(await readdir(outside),[]);
});
const bytes=Buffer.from('date,value\n2026-01-01,42\n');const receipt={status:'OK',url:'https://example.org/data.csv',content_type:'text/csv',size:bytes.length,sha256:sha(bytes),encoding:'base64',content:bytes.toString('base64')};
test('verified downloads expose readable file paths and metadata without binary model content',async t=>{
 const p=await root(t),value=await stageNativeDownload(p,receipt);assert(!('content' in value));assert.equal(value.path,'/workspace/downloads/'+sha(bytes)+'.csv');assert.deepEqual(await readFile(join(p,value.path.slice('/workspace/'.length))),bytes);
 assert.deepEqual(await stageNativeDownload(p,receipt),value);await assert.rejects(stageNativeDownload(p,{...receipt,size:1}),/integrity/);
 await writeFile(join(p,value.path.slice('/workspace/'.length)),'changed');await assert.rejects(stageNativeDownload(p,receipt),/changed/);
});
test('failed downloads remain explicit and cannot create a file',async t=>{
 const p=await root(t),failure={status:'ERROR',errorCode:'HTTP_TIMEOUT'};assert.equal(await stageNativeDownload(p,failure),failure);assert.deepEqual(await readdir(p),[]);
 if(process.platform==='win32')return;
 const outside=await root(t);await symlink(outside,join(p,'downloads'));await assert.rejects(stageNativeDownload(p,receipt),/symlink/);assert.deepEqual(await readdir(outside),[]);
});

test('published template files require a scoped Runtime tool grant and verified Parquet transfer',async t=>{
 const tenant={mcp:{authMode:'native-runtime'}};
 const grant={runtimeTools:['execute_published_template']};
 assert(publishedTemplatePermission(grant,tenant,'runtime__execute_published_template'));
 assert(publishedTemplatePermission(grant,tenant,'tenant_data__execute_published_template'));
 assert(!publishedTemplatePermission({runtimeTools:[]},tenant,'execute_published_template'));
 assert(!publishedTemplatePermission(grant,{mcp:{authMode:'task-grant'}},'execute_published_template'));
 const workspace=await root(t), file={...receipt,content_type:'application/vnd.apache.parquet'};
 await assert.rejects(stageNativeDownload(workspace,file),/not authorized/);
 const staged=await stageNativeDownload(workspace,file,{parquet:true});
 assert.equal(staged.source,'AUTHORIZED_PUBLISHED_TEMPLATE');
 assert.equal(staged.path,'/workspace/downloads/'+sha(bytes)+'.parquet');
 assert(!Object.hasOwn(staged,'content'));
 assert.deepEqual(await readFile(join(workspace,staged.path.slice('/workspace/'.length))),bytes);
});

test('HTTP success without an actual MCP result cannot be reported as tool success',()=>{
 const reply={jsonrpc:'2.0',id:1,result:{content:[{type:'text',text:'verified receipt'}]}};
 assert.deepEqual(runtimeMcpReply(Buffer.from(JSON.stringify(reply)),200,1),reply);
 for(const value of [{code:500,message:'backend failure'},null,{jsonrpc:'2.0',id:1,error:{code:-32000,message:'failed'}}])assert.throws(()=>runtimeMcpReply(Buffer.from(JSON.stringify(value)),200,1),{status:502});
 assert.throws(()=>runtimeMcpReply(Buffer.from(JSON.stringify(reply)),403,1),{status:403});
});


test('Skill directories remain traversable with private supervisor umask',{skip:process.platform!=='linux'},async t=>{
 const p=await root(t),previous=process.umask(0o077);
 try{await stageNativeSkills(p,[{...card,files:[{path:'SKILL.md',content:'test'},{path:'references/check.txt',content:'ok'}]}]);}
 finally{process.umask(previous);}
 const {stat}=await import('node:fs/promises');
 for(const folder of ['.agents','.agents/skills'])assert.equal((await stat(join(p,folder))).mode&0o777,0o755);
 const names=await readdir(join(p,'.agents/skills'));
 for(const name of names)assert.equal((await stat(join(p,'.agents/skills',name))).mode&0o777,0o755);
});
