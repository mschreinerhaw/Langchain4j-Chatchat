import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, writeFile, rm, symlink, readFile, realpath} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import plugin, {inventoryPreview,resumeDiscovery} from '../src/opencode-analysis/index.mjs';

test('compaction discovery is root-only, once, additive, and ignores failed reads',()=>{
  const hooks=resumeDiscovery({id:'root'},()=> 'metadata');
  function read(sessionID='root',status='completed',tool='read'){
    const result={content:[{type:'text',text:'original'}]};
    hooks.after({sessionID,status,tool,result});
    return result.content.map(c=>c.text);
  }
  const request=sessionID=>hooks.request({kind:'compaction',sessionID});
  request('child');
  assert.deepEqual(read(),['original']);
  request('root');
  assert.deepEqual(read('child'),['original']);
  assert.deepEqual(read('root','error'),['original']);
  assert.deepEqual(read(),['original','metadata']);
  assert.deepEqual(read(),['original']);
  request('root');
  read('root','completed','runtime_python_status');
  assert.deepEqual(read(),['original']);
});

test('analysis accepts only unambiguous complete Python write aliases', async () => {
  let before;
  await plugin.setup({tool:{hook(name, fn) { if (name === 'execute.before') before = fn; }}});
  const run = (input,tool='write') => {
    const event={tool,input};
    before(event);
    return event.input;
  };
  const ok={path:'work/alias.py',source:'print(42)'};
  assert.deepEqual(run(ok),{path:ok.path,content:ok.source});
  for(const patch of [{path:'../alias.py'},{path:'input/script.py'},{path:'report.html'},
    {source:' '},{source:'x'.repeat(16385)},{content:''},{extra:1},{source:'x\0'}]){
    const value={...ok,...patch};
    assert.equal(run(value),value);
  }
  assert.equal(run(ok,'runtime_python_execute'),ok);
});

async function observer() {
  let hook;
  await plugin.setup({tool:{hook(name, fn) { if (name === 'execute.after') hook = fn; }}});
  return (sessionID, command, text, changes={}) => {
    const result = {content:[{type:'text',text}],metadata:{status:'completed',exit:0,truncated:false}};
    const event = {sessionID,tool:'shell',input:{command},status:'completed',result,...changes};
    hook(event);
    return result.content[0].text;
  };
}

test('mark only consecutive identical successful shell receipts in the same native session', async () => {
  const emit = await observer();
  assert.equal(emit('s','a','1'),'1');
  assert.equal(emit('child','a','1'),'1');
  assert.match(emit('s','a','1'),/2 times consecutively.*\n1$/);
  assert.match(emit('s','a','1'),/3 times consecutively/);
  assert.equal(emit('s','a','2'),'2');
  assert.equal(emit('s','b','2'),'2');
  emit('s','b','2',{tool:'edit'});
  assert.equal(emit('s','b','2'),'2');
  emit('s','b','2',{status:'error'});
  assert.equal(emit('s','b','2'),'2');
});

test('nonzero exits, background work and incomplete output break the sequence', async () => {
  const emit = await observer();
  for (const override of [{exit:1},{truncated:true},{status:'running'}]) {
    const result = {metadata:{status:'completed',exit:0,truncated:false,...override},content:[{type:'text',text:'1'}]};
    emit('s','a','1');
    emit('s','a','1',{result});
    assert.equal(result.content[0].text,'1');
    assert.equal(emit('s','a','1'),'1');
  }
});

test('index keeps delivery constraints, coverage and citations, leaving explicit reads and file intact', async t => {
  const root = await realpath(await mkdtemp(join(tmpdir(),'native-index-')));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const path = 'input/data/2/data-supply-manifest.json';
  const file = join(root,path);
  await mkdir(join(root,'input/data/2'),{recursive:true});
  const entry = {path:'input/data/0/d.jsonl',contextPath:'input/data/1/c.json',
    reportCitation:'dataset://example',rowCount:7,observedFields:['value']};
  const manifest = {schemaVersion:'native-data-supply-inventory.v1',supplyFacts:{deliveryComplete:false},
    resultSchema:{required:['reportMarkdown']},datasets:[entry]};
  await writeFile(file,JSON.stringify(manifest));
  assert.equal(inventoryPreview(root,{path}),undefined);
  const medium={...entry,datasetReference:'d1',sha256:'abc',semantics:{fields:'z'.repeat(3500)}};
  await writeFile(file,JSON.stringify({...manifest,datasets:[medium],analysisCatalog:{dataset_refs:[{...medium,inputStatus:'FAILED'}]}}));
  const view=JSON.parse(inventoryPreview(root,{path}).split('\n')[1]);
  assert.equal(view.analysisCatalog.dataset_refs[0].inputStatus,'FAILED');
  assert.equal(view.analysisCatalog.dataset_refs[0].semantics,undefined);
  assert.equal(view.datasets[0].sha256,'abc');
  const original = JSON.stringify({...manifest,datasets:[{...entry,semantics:{fields:'a'.repeat(40000)},verifiedSnapshotFacts:['example']}]});
  await writeFile(file,original);
  const index = inventoryPreview(root,{path});
  assert.match(index,/offset=1/);
  assert.deepEqual(JSON.parse(index.split('\n')[1]),manifest);
  assert.equal(await readFile(file,'utf8'),original);
  for (const input of [{path,offset:1},{path,limit:100},{path:'../'+path},{path:'input/data/2/other.json'}])
    assert.equal(inventoryPreview(root,input),undefined);
  if (process.platform !== 'win32') {
    await rm(file);
    await writeFile(join(root,'another'),original);
    await symlink(join(root,'another'),file);
    assert.equal(inventoryPreview(root,{path}),undefined);
  }
});

const query = "python3 -c \"import json; print([json.loads(l) for l in open('input/data/1/rows.jsonl')])\"";
const linux = {skip:process.platform !== 'linux'};

async function fixture(command) {
  const hooks = {};
  await plugin.setup({tool:{hook(name,fn) {hooks[name] = fn;}}});
  const event = {sessionID:'root',tool:'shell',input:{command},status:'completed'};
  return (text='ok', changes={}) => {
    const result = {content:[{type:'text',text}],metadata:{status:'completed',exit:0,truncated:false}};
    const call = {...event,result,...changes};
    hooks['execute.before'](call);
    hooks['execute.after'](call);
    return result.content[0].text;
  };
}

test('check once, verify once, refuse subsequent fixed snapshot repeats until work changes', linux, async () => {
  const run = await fixture(query);
  assert.equal(run(),'ok');
  assert.match(run(),/verified twice/);
  assert.throws(()=>run(),/Duplicate snapshot/);
  assert.equal(run('ok',{sessionID:'other'}),'ok');
  assert.throws(()=>run(),/Duplicate snapshot/);
  run('ok',{tool:'read'});
  assert.equal(run(),'ok');
  assert.equal(run('changed'),'changed');
  assert.match(run('changed'),/verified twice/);
});

test('guard does not classify writes, mutable paths, clock reads or interpolated shell', linux, async () => {
  for (const command of [
    query.replace('input/data','work/data'),query.replace('rows.jsonl','../rows.jsonl'),
    query.replace("rows.jsonl'","rows.jsonl','w'"),query.replace('rows.jsonl', '$FILE'),
    query.replace('import json','import os,json; os.remove(\'x\')'),
    query.replace('import json','import time,json; print(time.time())'),
    query + ' && echo poll', query + ' > work/file', query.replace('rows','$(date)'),
    "python3 -c 'print(1)'", 'cat input/data/1/rows.jsonl'
  ]) {
    const run = await fixture(command);
    run();run();
    assert.doesNotThrow(()=>run(),command);
  }
});

test('break a mutable shell loop without fabricating success or blocking other sessions', async () => {
  const hooks = {};
  await plugin.setup({tool:{hook(name,fn){hooks[name]=fn;}}});
  const event={sessionID:'main',tool:'shell',input:{command:'python3 update.py'}};
  const before=hooks['execute.before'];
  for(let i=0;i<3;i++){
    before(event);
    hooks['execute.after']({...event,status:'completed',result:{
      metadata:{exit:0,truncated:false,status:'completed'},content:[{type:'text',text:'done'}]}});
  }
  assert.throws(()=>before(event),/No command executed/);
  assert.doesNotThrow(()=>before({...event,sessionID:'child'}));
  assert.doesNotThrow(()=>before({...event,input:{command:'python3 inspect.py'}}));
  hooks['execute.after']({...event,tool:'read',status:'completed'});
  assert.doesNotThrow(()=>before(event));
});

test('snapshot repeats require same session, range and native result and allow full retry',async()=>{
  const emit=await observer();
  const input={path:'input/data/3/source-2.jsonl',offset:5,limit:50};
  const text='a'.repeat(21000);
  const read=(session='s',page=input,value=text)=>emit(session,'',value,{tool:'read',input:page});
  assert.equal(read(),text);
  emit('s','ls','done');
  assert.equal(read('child'),text);
  assert.equal(read('s',{...input,offset:6}),text);
  assert.equal(read('s',input,text+'b'),text+'b');
  const duplicate=read();
  assert.equal(JSON.parse(duplicate).type,'snapshot_repeat');
  assert.ok(duplicate.length<1200);
  assert.equal(read(),text);
});

test('default large snapshot reads are bounded without changing explicit pages or failure receipts', async () => {
  const emit=await observer();
  const text='行'.repeat(14500)+'end';
  const path='input/data/0/source-1.jsonl';
  const read=(input,status='completed')=>emit('main','',text,{tool:'read',input,status});
  const preview=JSON.parse(read({path}));
  assert.equal(preview.partial,true);
  assert.equal(preview.nativeResultBytes,Buffer.byteLength(text));
  assert.ok(Buffer.byteLength(preview.nativeReadPrefix)<=3072);
  assert.equal(JSON.parse(read({path:process.cwd()+'/'+path})).count,2);
  assert.equal(JSON.parse(read({path})).count,3);
  assert.equal(read({path},'failed'),text);
  for(const input of [{path,offset:1},{path,limit:2},{path:'work/source-1.jsonl'},{path:'../'+path}])
    assert.equal(read(input),text);
  assert.equal(emit('main','','small',{tool:'read',input:{path}}),'small');
});

import {resumeSummary} from '../src/opencode-analysis/summary.mjs';

test('recovery includes executed script, computed data and checked page despite many images',()=>{
  const files=Array.from({length:20},(_,i)=>({path:'output/'+i+'.png',sha256:'a'.repeat(64)}));
  files.push({path:'work/old.py',execution:'changed'}, {path:'output/data.csv'},
    {path:'work/latest.py',execution:'succeeded'}, {path:'output/index.html',browserHistory:{mobile:'succeeded'}});
  const text=resumeSummary({files:files.map(f=>({...f,sha256:'a'.repeat(64)})),drafts:[],dashboards:[],
    receipts:[{script:'work/latest.py'}]});
  assert.ok(Buffer.byteLength(text)<=2400);
  const summary=JSON.parse(text);
  assert.equal(summary.partial,true);
  assert.deepEqual(summary.files.slice(0,3).map(f=>f.path),['work/latest.py','output/data.csv','output/index.html']);
  const hooks=resumeDiscovery({id:'root'},()=>text);
  hooks.request({kind:'compaction',sessionID:'root'});
  hooks.after({sessionID:'root',status:'completed',tool:'runtime_python_status',result:{isError:true}});
  const event={sessionID:'root',status:'completed',tool:'edit',result:{content:[]}};
  hooks.after(event);
  hooks.after(event);
  assert.deepEqual(event.result.content,[{type:'text',text}]);
});

test('mutable result receipts only compact consecutive identical successful default reads per session/path',async()=>{
  const emit=await observer();
  const path='output/result/report.txt';
  const text='data'.repeat(2048);
  const read=(value=text,input={path},session='main',status='completed')=>emit(session,'',value,{tool:'read',input,status});
  assert.equal(read(),text);
  assert.equal(read(text,{path},'child'),text);
  assert.equal(read(text,{path},'main','failed'),text);
  assert.equal(JSON.parse(read(text,{path:process.cwd()+'/'+path})).count,2);
  for (const input of [{path,limit:20},{path,offset:1},{path:'output/result/../report.txt'},{path:'work/test.txt'}]) {
    assert.equal(read(text,input),text);
    assert.equal(read(text,input),text);
  }
  assert.equal(read(text+'!'),text+'!');
  assert.equal(read(),text);
  assert.equal(read('small'),'small');
  assert.equal(read(),text);
  const result=JSON.parse(read());
  assert.equal(result.type,'result_repeat');
  assert.equal(result.partial,true);
  assert.ok(JSON.stringify(result).length<1200);
});

test('native inventory and MCP preserve source identity but do not infer code meanings',async t=>{
  const {snapshotMeaning,semanticView}=await import('../src/opencode-analysis/snapshot-meaning.mjs');
  const root=await realpath(await mkdtemp(join(tmpdir(),'native-meaning-')));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const path='input/data/2/data-supply-manifest.json';
  await mkdir(join(root,'input/data/2'),{recursive:true});
  const entry={datasetReference:'fact',path:'input/data/10/a.jsonl',contextPath:'input/data/11/c.json',
    inputStatus:'DELIVERED_SNAPSHOT',observedFields:['kind','amount','other'],fieldInventoryComplete:true,
    semantics:{source:{displayName:'Shipments',queryDefinition:'hidden'},declarations:{grain:'one shipment'},
      fields:{kind:{semanticStatus:'DECLARED',declaration:{description:'Route code',type:'string'}},
        amount:{semanticStatus:'DECLARED',declaration:{description:'Weight',unit:'kg'}},
        other:{semanticStatus:'UNKNOWN',declaration:{description:'hidden'}},
        absent:{semanticStatus:'DECLARED',declaration:{description:'hidden'}}}},
    verifiedSnapshotFacts:['x'.repeat(6000)]};
  await writeFile(join(root,path),JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
    datasets:[entry],queryBindings:{s6:'fact'}}));
  const text=inventoryPreview(root,{path});
  assert.doesNotMatch(text,/hidden/);
  const row=JSON.parse(text.split('\n')[1]).datasets[0].sourceSemantics;
  assert.equal(row.alias,'s6');
  assert.equal(row.displayName,'Shipments');
  assert.deepEqual(row.fieldLabels,{kind:'Route code',amount:'Weight / kg'});
  const details=semanticView(snapshotMeaning(entry,entry.semantics,'s6'),true);
  assert.equal(details.fields.kind.valueLabels,undefined);
  assert.equal(details.fields.amount.unit,'kg');
  assert.equal(details.fields.other,undefined);
  assert.equal(details.fields.absent,undefined);
});

test('dictionary preserves opaque codes and resolves only unique observed relationship targets',async()=>{
  const {snapshotMeaning,semanticView,labelPage,bindRelationships}=await import('../src/opencode-analysis/snapshot-meaning.mjs');
  const valueLabels=Object.fromEntries(Array.from({length:64},(_,i)=>[String(i).padStart(3,'0'),'Meaning '+i+'x'.repeat(70)]));
  const entry={observedFields:['status','cost']};
  const semantic={declarations:{sourceTemplateId:'orders'},fields:{
    cost:{semanticStatus:'DECLARED',declaration:{currency:'EUR',unit:'cent',statisticDefinition:'after rebate'}},
    status:{semanticStatus:'DECLARED',declaration:{valueLabels}}},
    relationships:[{field:'status',targetTemplateId:'statuses',targetField:'id'}]};
  const main=()=>({entry,semantic,row:snapshotMeaning(entry,semantic,'s1')});
  const lookup={entry:{observedFields:['id']},semantic:{declarations:{sourceTemplateId:'statuses'}},row:{alias:'s9'}};
  const [row]=bindRelationships([main(),lookup]);
  assert.deepEqual(row.relationships,[{field:'status',targetAlias:'s9',targetField:'id'}]);
  for(const invalid of [[],[lookup,lookup],[{...lookup,entry:{observedFields:['other']}}]]){
    const [single]=bindRelationships([main(),...invalid]);
    assert.equal(single.relationships,undefined);
    assert.equal(single.unresolvedRelationship,true);
  }
  const detail=semanticView(row,true);
  assert.equal(detail.fields.cost.statisticDefinition,'after rebate');
  assert.equal(detail.fields.status.valueLabelCount,64);
  assert.equal(detail.fields.status.valueLabels,undefined);
  const all={};
  for(let i=0;i!==undefined;){
    const page=labelPage(row,'status',i);
    assert.ok(page.nextOffset===undefined || page.nextOffset>i);
    Object.assign(all,page.valueLabels);
    i=page.nextOffset;
  }
  assert.deepEqual(all,valueLabels);
  assert.equal(labelPage(row,'missing',0),undefined);
});

test('Code Mode uses actual resource replies independently of projection source or parallel completion order',async()=>{
  const {receiptProjection,resourceReceipt}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const window={sequence:0,receipts:[]};
  const projection=receiptProjection(()=>window);
  projection.begin();
  const raw=Buffer.from(JSON.stringify({result:{content:[{type:'text',text:'[]'}]}}));
  const event={tool:'execute',input:{code:'arbitrary'},result:{content:[{type:'text',text:'16'}]}};
  assert.equal(projection.project(event),false);
  window.receipts.push({...resourceReceipt('one',200,raw),sequence:++window.sequence});
  window.receipts.push({...resourceReceipt('two',403,Buffer.from('{}')),sequence:++window.sequence});
  assert.equal(projection.project(event),true);
  const feedback=event.result.content[0].text;
  assert.match(feedback,/^16.*\n.*RETURNED.*FAILED/s);
  assert.doesNotMatch(feedback,/arbitrary/);
  assert.equal(projection.project(event),false);
  projection.begin();
  assert.equal(projection.project(event),false);
});

test('wide snapshot pages preserve exact names and keep declarations separate from columns',async()=>{
  const {snapshotMeaning,semanticView,catalogSemantics,snapshotRecovery}=await import('../src/opencode-analysis/snapshot-meaning.mjs');
  const names=Array.from({length:600},(_,i)=>'field_'+i);
  const declared={semanticStatus:'DECLARED',observedTypes:['number'],valueCoverage:{nonNull:4,nullOrMissing:2},
    declaration:{unit:'kg',description:'Net weight'}};
  const entry={observedFields:names,fieldInventoryComplete:true,datasetReference:'verified'};
  const row=snapshotMeaning(entry,{fields:{field_599:declared,absent:declared}},'s4');
  const brief=catalogSemantics(row,480);
  assert.equal(brief.fieldInventoryComplete,false);
  assert.equal(brief.more,true);
  const seen=[];
  let last;
  for(let offset=0;offset!==undefined;){
    last=semanticView(row,true,offset);
    seen.push(...last.observedFields);
    assert.ok(last.nextOffset===undefined||last.nextOffset>offset);
    offset=last.nextOffset;
  }
  assert.deepEqual(seen,names);
  assert.equal(last.fields.field_599.unit,'kg');
  assert.equal(last.fields.field_599.valueCoverage.nonNull,4);
  assert.deepEqual(last.fields.field_599.observedTypes,['number']);
  assert.equal(last.fields.absent,undefined);
  const other=snapshotMeaning({...entry,datasetReference:'other',observedFields:['gross']},{},'s5');
  const fix=snapshotRecovery({tables:{input:'other'}},{code:'SQL_EXECUTION_ERROR',detail:'Binder Error: absent'},[row,other]);
  assert.deepEqual(fix.arguments,{semantics:'s5'});
  assert.deepEqual(fix.sources[0].observedFields,['gross']);
  assert.equal(fix.sources.length,1);
  assert.match(fix.use,/Skills/);
  const invalid=snapshotRecovery({},{code:'INVALID_REQUEST',detail:'Use tableName from analysis_catalog or supply explicit tables'},[other]);
  assert.deepEqual(invalid.sources[0].tables,{s5:'other'});
  assert.equal(snapshotRecovery({},{code:'SQL_EXECUTION_ERROR',detail:'Parser Error'},[row]),undefined);
});

test('verified replay keeps data and distinguishes coverage across session and compaction',async()=>{
  const history=(await import('../src/opencode-analysis/index.mjs')).queryHistory();
  const query=(sessionID,sha256='abc')=>{
    const data={status:'SUCCEEDED',tool:'analysis.query',resultTable:'r_x',resultRef:{sha256},
      computation:'reused',rows:3,preview:[{v:2}],previewComplete:false};
    const result={content:[{text:JSON.stringify(data)}]};
    history.observe({sessionID,input:{sql:'select v from s1'},result});
    return JSON.parse(result.content[0].text);
  };
  assert.equal(query('a').replay,undefined);
  assert.equal(query('b').replay,undefined);
  assert.equal(query('a','changed').replay,undefined);
  const copy=query('a');
  assert.deepEqual(copy.preview,[{v:2}]);
  assert.equal(copy.replay.priorIdenticalResults,1);
  assert.equal(copy.replay.complete,false);
  history.reset();
  assert.equal(query('a').replay,undefined);
});

test('repeat feedback preserves the original numeric literals in SDK results',async()=>{
  const history=(await import('../src/opencode-analysis/index.mjs')).queryHistory();
  const text='{"status":"SUCCEEDED","tool":"analysis.query","resultTable":"r","resultRef":{"sha256":"abc"},"computation":"reused","rows":1,"preview":[{"id":9007199254740993,"v":1.230000}],"previewComplete":true}';
  function read(){
    const result={content:[{text}]};
    history.observe({sessionID:'a',input:{sql:'select * from s1'},result});
    return result.content[0].text;
  }
  assert.equal(read(),text);
  const next=read();
  assert.ok(next.startsWith(text.slice(0,-1)));
  assert.equal(JSON.parse(next).replay.priorIdenticalResults,1);
});

test('population metadata is digest-bound, distinguishes null and zero, and never infers event identity',async()=>{
  const {populationReader,snapshotMeaning}=await import('../src/opencode-analysis/snapshot-meaning.mjs');
  const fs=await import('node:fs');
  const {join}=await import('node:path');
  const {createHash}=await import('node:crypto');
  const root=fs.realpathSync(fs.mkdtempSync(join((await import('node:os')).tmpdir(),'pop-')));
  try{
    fs.mkdirSync(join(root,'input/data/0'),{recursive:true});
    const raw=[0,null,1,-1,'unknown'].map(k=>JSON.stringify({k})).join('\n');
    const entry={path:'input/data/0/t.jsonl',observedFields:['k'],deliveredRowCount:5,bytes:Buffer.byteLength(raw),sha256:createHash('sha256').update(raw).digest('hex')};
    fs.writeFileSync(join(root,entry.path),raw);
    const read=populationReader(root);
    assert.equal(read({...entry,sha256:'bad'}),undefined);
    assert.equal(read({...entry,deliveredRowCount:3}),undefined);
    assert.equal(read({...entry,path:'input/data/0/../t.jsonl'}),undefined);
    const row=snapshotMeaning(entry,{},'s1',read(entry));
    assert.deepEqual(row.fields.k.numericPopulation,{positive:1,zero:1,negative:1,nullOrMissing:1,other:1});
    assert.equal(row.eventGrain,'UNDECLARED');
    assert.equal(JSON.stringify(row).includes('unknown'),false);
  }finally{fs.rmSync(root,{recursive:true,force:true});}
});

test('an empty grouped projection is distinct from an empty MCP page',async()=>{
  const {receiptProjection}=await import('../src/opencode-analysis/resource-receipts.mjs');
  const window={sequence:0,receipts:[]};
  const projection=receiptProjection(()=>window);
  projection.begin();
  window.receipts.push({sequence:++window.sequence,state:'RETURNED',page:{rows:2}});
  const part={type:'text',text:'{"first":[],"second":[]}'};
  assert.ok(projection.project({tool:'execute',result:{content:[part]}}));
  assert.match(part.text,/projection is empty but the session window contains rows/);
  assert.ok(part.text.startsWith('{"first":[],"second":[]}'));
});
