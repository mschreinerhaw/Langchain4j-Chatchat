import assert from 'node:assert/strict';
import {analysisTools} from '../src/analysis-tools.mjs';
import test from 'node:test';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';
import analysis from '../src/opencode-analysis/write-policy/index.mjs';
import {permitsNativeBrokerRequest,restrictAnalysisModelTools} from '../src/task-contract.mjs';
import compaction from '../src/opencode-compaction/index.mjs';

const contract = {
  engineType: 'OPENCODE', openCodeOciShell: true, openCodeQuestions: true,
  toolPermissions: ['read_files', 'editor', 'python_execute', 'skills'],
  runtimeTools: ['business_agents'],
};

test('analysis helpers inherit signed capabilities and the HTML delivery scope', () => {
  const config = {...contract, chartOutputMode:'HTML_JS',
    deliveryRules:[{directory:'output',type:'REPORT',formats:['html']}]};
  const grants = (patch={},agent='runtime-analysis') => openCodeWorkerPermissions({...config,...patch},agent)
    .permissions.filter(p=>p.effect==='allow').map(p=>p.action);
  const files=actions=>actions.filter(a=>a.startsWith('runtime_file_')).sort();
  assert.deepEqual(files(grants()),['append','compose','finalize','inspect','prepare'].map(n=>'runtime_file_'+n));
  assert.deepEqual(files(grants({openCodeWritePolicy:{enableChunkWrite:false}})),[]);
  assert.deepEqual(files(grants({},'runtime-attachments')),[]);
  assert.ok(grants().includes('runtime_python_dashboard'));
  assert.ok(grants().includes('runtime_python_status'));
  assert.ok(grants().includes('runtime_python_files'));
  for (const patch of [{chartOutputMode:'HTML_PNG'}, {deliveryRules:[]}, {composableReport:true},
    {deliveryRules:[{directory:'output/report',type:'REPORT',formats:['html']}]}])
    assert.ok(!grants(patch).includes('runtime_python_dashboard'));
  for(const actions of [grants({},'runtime-planning'),grants({openCodeStudio:true}),
    ...['read_files','editor','python_execute'].map(key=>grants({toolPermissions:contract.toolPermissions.filter(t=>t!==key)}))])
    assert.ok(!actions.some(a=>a.startsWith('runtime_file_')||['runtime_python_status','runtime_python_dashboard','runtime_python_files'].includes(a)));
});

test('task broker permits bound model discovery without exposing gateway inventory', () => {
  for (const route of ['chat/completions', 'responses'])
    assert.equal(permitsNativeBrokerRequest(contract, 'POST', '/model/v1/' + route), true);
  assert(permitsNativeBrokerRequest(contract,'GET','/model/v1/model/info'));
  for (const route of ['models', 'model/info?all=1', 'model/info/'])
    assert.equal(permitsNativeBrokerRequest(contract, 'GET', '/model/v1/' + route), false);
});

test('native child profiles do not inherit delegation, editing or unrestricted shell', () => {
  const {profiles} = openCodeWorkerPermissions(contract, 'runtime-analysis',
    [{id: 'review', description: 'Review', prompt: 'Review inputs'}]);
  const children = Object.entries(profiles).filter(([, p]) => p.mode === 'subagent');
  assert(children.length >= 3);
  for (const [name, child] of children) {
    assert.deepEqual(child.permissions[0], {action:'*', resource:'*', effect:'deny'});
    const grants = child.permissions.filter(p => p.effect === 'allow').map(p => p.action);
    for (const action of ['*', 'subagent', 'edit', 'execute', 'runtime_python_execute'])
      assert(!grants.includes(action), name + ' grants ' + action);
    assert.equal(grants.includes('shell'), name === 'runtime-shell');
  }
});

test('Code Mode requires an analysis task and an authorized resource independently of questions', () => {
  const enabled = (changes, agent = 'runtime-analysis') =>
    openCodeWorkerPermissions({...contract, ...changes}, agent).codeMode;
  assert.equal(enabled({}), true);
  assert.equal(enabled({openCodeQuestions:false}), true);
  assert.equal(enabled({runtimeTools:['unknown']}), false);
  assert.equal(enabled({}, 'runtime-planning'), false);
});

test('compaction annotation stays on its own native request', async () => {
  let annotate;
  await compaction.setup({session:{hook(name, callback) {
    assert.equal(name, 'model.request');
    annotate = callback;
  }}});
  const requests = ['chat', 'compaction', 'chat'].map(kind => ({kind, headers:{}}));
  await Promise.all(requests.map(request => annotate(request)));
  assert.deepEqual(requests.map(r => r.headers), [{}, {'x-runtime-opencode-compaction':'1'}, {}]);
});

test('analysis removes only whole-file write before Chat or Responses dispatch', async () => {
  const scope={...contract,nativeTaskKind:'DATA_ANALYSIS',openCodeWritePolicy:{
    disableNativeWrite:true,enableChunkWrite:true,recommendedChunkTokens:1800}};
  for(const def of [name=>({type:'function',function:{name}}),name=>({type:'function',name})]){
    const keep=['edit','runtime_browser_chunk','runtime_python_execute','read','custom_write'].map(def);
    const request={tools:[def('write'),...keep],tool_choice:def('write'),max_tokens:4096,
      messages:[{role:'assistant',tool_calls:[def('write')]}]};
    const original=structuredClone(request);
    for(const c of [{...scope,openCodeWritePolicy:undefined},
      {...scope,openCodeWritePolicy:{...scope.openCodeWritePolicy,disableNativeWrite:false}},
      {...scope,engineType:'CLINE'},{...scope,openCodeStudio:true},
      ...['GENERIC','INTERPRETATION_PLANNING','ATTACHMENTS'].map(nativeTaskKind=>({...scope,nativeTaskKind}))]){
      restrictAnalysisModelTools(c,request);
      assert.deepEqual(request,original);
    }
    restrictAnalysisModelTools(scope,request);
    assert.deepEqual(request,{...original,tools:keep,tool_choice:'auto'});
    const selection={type:'allowed_tools',tools:[def('write'),def('edit')]};
    restrictAnalysisModelTools(scope,{tools:[...keep,def('write')],tool_choice:selection});
    assert.deepEqual(selection.tools,[def('edit')]);
    assert.throws(()=>restrictAnalysisModelTools(scope,{tool_choice:{
      type:'allowed_tools',allowed_tools:{tools:[def('write')]}
    }}),{status:403});
    const legacy={tools:[def('write')],parallel_tool_calls:true,tool_choice:'required'};
    restrictAnalysisModelTools({...contract,openCodeWritePolicy:scope.openCodeWritePolicy,analysisMetadataPath:'input/data/0/data-supply-manifest.json'},legacy);
    assert.deepEqual(legacy,{});
  }
  const hooks={};
  await analysis.setup({tool:{hook(name,fn){hooks[name]=fn;}}});
  assert.throws(()=>hooks['execute.before']({tool:'write'}),/disabled/);
  for(const tool of ['edit','runtime_browser_chunk','runtime_python_execute'])
    assert.doesNotThrow(()=>hooks['execute.before']({tool}));
});

test('analysis can use bounded sections without obtaining shell, browser or Python privileges',()=>{
  const grants=(agent,toolPermissions)=>openCodeWorkerPermissions({...contract,openCodeWritePolicy:{enableChunkWrite:true},openCodeOciShell:false,toolPermissions},agent)
    .permissions.filter(p=>p.effect==='allow').map(p=>p.action);
  const edit=['read_files','editor'];
  const allowed=grants('runtime-analysis',edit);
  assert(allowed.includes('runtime_browser_chunk')&&allowed.includes('edit'));
  for(const name of ['runtime_browser_test','runtime_python_execute','shell'])assert(!allowed.includes(name));
  assert(!grants('runtime-analysis',['read_files']).includes('runtime_browser_chunk'));
  assert(!grants('runtime-coding',edit).includes('runtime_browser_chunk'));
});

test('no policy keeps the native profile, opting out of sections leaves browser test available',()=>{
  const native=openCodeWorkerPermissions(contract,'runtime-analysis');
  assert.equal(native.policy,undefined);
  const explicit=openCodeWorkerPermissions({...contract,openCodeWritePolicy:{
    disableNativeWrite:false,enableChunkWrite:false,recommendedChunkTokens:1800}},'runtime-analysis');
  assert.equal(explicit.sections,false);
  assert.equal(explicit.browser,true);
  assert(!explicit.permissions.some(p=>p.action==='runtime_browser_chunk'));
  assert(explicit.permissions.some(p=>p.action==='edit'&&p.effect==='allow'));
});

test('authorized attachment SDK uses the same grants and HTML delivery boundary',()=>{
  const cfg={...contract,toolPermissions:['editor','read_files','python_execute'],chartOutputMode:'HTML_JS',
    deliveryRules:[{type:'REPORT',directory:'output',formats:['html']}]};
  const tools=(overrides={},agent='runtime-attachments')=>openCodeWorkerPermissions({...cfg,...overrides},agent)
    .permissions.filter(p=>p.effect==='allow' && p.action.startsWith('runtime_python_')).map(p=>p.action);
  assert.deepEqual(tools(),tools({},'runtime-analysis'));
  for(const actions of [tools(),tools({openCodeStudio:true}),tools({},'runtime-coding'),
    ...cfg.toolPermissions.map(absent=>tools({toolPermissions:cfg.toolPermissions.filter(t=>t!==absent)}))])
    assert.equal(actions.includes('runtime_python_analysis_run_guide'),actions.includes('runtime_python_analysis_query'));
  assert.equal(tools().includes('runtime_python_analysis_query'),analysisTools.length>0);
  assert.ok(tools().includes('runtime_python_frontend_generate_report'));
  assert.ok(!tools({deliveryRules:[]}).includes('runtime_python_frontend_generate_report'));
  for(const absent of cfg.toolPermissions)
    assert.ok(!tools({toolPermissions:cfg.toolPermissions.filter(t=>t!==absent)}).includes('runtime_python_analysis_query'));
  assert.ok(!tools({openCodeStudio:true}).includes('runtime_python_analysis_query'));
  assert.ok(!tools({},'runtime-coding').includes('runtime_python_analysis_query'));
});

test('file inspection for standalone work inherits read and Python without progress or editing',()=>{
  for(const agent of ['runtime-coding','runtime-attachments']) {
    const permissions=(toolPermissions,openCodeStudio=false)=>openCodeWorkerPermissions(
      {...contract,toolPermissions,openCodeStudio},agent).permissions.filter(p=>p.effect==='allow').map(p=>p.action);
    const grants=permissions(['read_files','python_execute']);
    assert.ok(grants.includes('runtime_python_files'));
    for(const excel of ['runtime_python_excel_inspect', 'runtime_python_excel_read', 'runtime_python_excel_profile', 'runtime_python_excel_search']){
      assert.ok(grants.includes(excel));
      assert.ok(!permissions(['read_files']).includes(excel));
      assert.ok(!permissions(['python_execute']).includes(excel));
      assert.ok(!permissions(['read_files','python_execute'],true).includes(excel));
    }
    assert.ok(!grants.includes('runtime_python_status') && !grants.includes('edit'));
    assert.ok(!permissions(['read_files']).includes('runtime_python_files'));
    assert.ok(!permissions(['python_execute']).includes('runtime_python_files'));
    assert.ok(!permissions(['read_files','python_execute'],true).includes('runtime_python_files'));
  }
});
