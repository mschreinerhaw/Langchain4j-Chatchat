import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {compile,layout,guideCall,continuation,keepGuideHandoff} from '../src/analysis-guide.mjs';

const metric={field:'qty',formula:'sum(n)',definition:'units by group',precision:2,unit:'units',label:'Quantity'};
function doc(){
  return {version:1,steps:[
    {id:'reconcile',sql:'SELECT * FROM {{total}} WHERE qty IS NULL',dependsOn:['total'],check:'empty'},
    {id:'total',dimensions:['category'],metrics:[metric],sql:'SELECT * FROM t1'},
    {id:'extra',sql:'SELECT * FROM t1',required:false}],
    report:{title:'Summary',sections:[{title:'Totals',component:'table',fields:['category','qty'],step:'total'}]}};
}
test('guided mode orders dependencies, projects metadata and retains optional work',()=>{
  const plan=compile(doc());
  assert.equal(plan.mode,'guided');
  assert.deepEqual(plan.steps.map(x=>x.id),['total','reconcile','extra']);
  assert.match(plan.steps[0].sql,/round\(\(sum\(n\)\),2\).*GROUP BY "category"/);
  const view=layout(plan,{total:{status:'done',resultTable:'example'}}).sections[0];
  assert.equal(view.tableRef,'example');
  assert.equal(view.labels.qty,'Quantity');
  assert.equal(view.units.qty,'units');
  assert.throws(()=>layout(plan,{}),/Missing report/);
});
test('invalid dependencies, metric contracts and layouts fail before execution',()=>{
  for(const change of [
    d=>d.steps[1].dependsOn=['reconcile'],d=>d.steps[0].dependsOn=[],
    d=>d.steps[1].metrics=[{...metric,precision:-1}],d=>d.steps.push(d.steps[0]),
    d=>d.report.sections[0].step='not_here',d=>d.steps[1].id='constructor']){
    const d=doc();change(d);assert.throws(()=>compile(d));
  }
});
async function harness(t,mode){
  const directory=await mkdtemp(join(tmpdir(),'guide-'));
  t.after(()=>rm(directory,{recursive:true,force:true}));
  const entry={digest:'test',bytes:Buffer.from(JSON.stringify({...doc(),mode}))};
  const live=[],sql=[],dashboards=[];
  const ctx={entry,directory,progress:{recentQueries:async()=>live,status:async()=>({dashboards})},
    query:async q=>{
      sql.push(q.sql);
      const row={kind:'DELIVERY',registration:{},resultRef:{path:'output/result/a.json'},resultTable:'r_'+String(sql.length).padStart(20,'0'),
        rows:q.sql.includes('IS NULL')?0:3,fields:['category','qty']};
      live.push(row);
      return row;
    },render:async()=>({report:{sha256:'h',path:'output/a.html'}})};
  const call=(name,args)=>guideCall(ctx,name,{guide:'example',...args});
  return {ctx,call,live,sql,dashboards};
}
test('successful work is reused and stale registrations invalidate dependents',async t=>{
  const {call,live,sql}=await harness(t);
  assert.deepEqual((await call('analysis_catalog')).missing,['total','reconcile']);
  assert.equal((await call('analysis_catalog')).execute.tool,'runtime_python_analysis_run_guide');
  const calculation=await call('analysis_query',{steps:['reconcile']});
  assert.deepEqual(calculation.reportBinding.draft,{guide:'example'});
  assert.equal(calculation.reportBinding.sections[0].tableRef,live[0].resultTable);
  assert.ok(sql[1].includes(live[0].resultTable));
  assert.deepEqual((await call('analysis_query')).results,[]);
  assert.equal((await call('analysis_catalog')).steps[0].resultRef.path,'output/result/a.json');
  live.shift();
  assert.deepEqual((await call('analysis_catalog')).missing,['total','reconcile']);
  await call('analysis_query');
  assert.equal(sql.length,4);
});
test('free mode only describes the guide and never dispatches computations',async t=>{
  const {call,sql}=await harness(t,'free');
  assert.equal((await call('analysis_catalog')).mode,'free');
  await assert.rejects(call('analysis_query'),/Free mode/);
  assert.equal(sql.length,0);
});
test('violations stay visible and unregistered repairs cannot claim completion',async t=>{
  const {ctx,call}=await harness(t);
  const query=ctx.query;
  ctx.query=async q=>({...await query(q),rows:1});
  const result=await call('analysis_query');
  assert.deepEqual(result.missing,['reconcile']);
  assert.equal(result.steps[1].status,'review');
  await assert.rejects(call('analysis_query',{bindings:{total:'invented'}}),/registered/);
});
test('standard conformance needs matching report and verified desktop receipt',async t=>{
  const {call,dashboards}=await harness(t,'standard');
  await call('analysis_query');
  await call('frontend_generate_report');
  assert.equal((await call('analysis_catalog')).conforms,false);
  dashboards.push({sha256:'h',paths:['output/a.html'],checks:[{path:'output/a.html',viewport:'desktop',status:'succeeded'}]});
  assert.equal((await call('analysis_catalog')).conforms,true);
  const reused=await call('analysis_query');
  assert.equal(reused.reportBinding,undefined);
  assert.equal(reused.existingReport.path,'output/a.html');
  dashboards.length=0;
  assert.ok((await call('analysis_query')).reportBinding);
});

test('SDK lookup returns bounded recovery without repeating long input',async t=>{
  const {analysisTools,sdkArgs}=await import('../src/analysis-tools.mjs');
  if(!analysisTools.length)return t.skip('Requires SDK-enabled image');
  assert.throws(()=>sdkArgs('analysis_search_docs',{query:'x'.repeat(592)}),error=>
    error.message.includes('592 exceeds 192')&&!error.message.includes('xxx')&&error.message.includes('tableRef'));
  assert.deepEqual(sdkArgs('analysis_search_docs',{query:'tableRef'}),['--docs-stdin']);
});

test('desktop feedback identifies raw tables without exposing report cells or changing pass status',async()=>{
  const {reviewReport}=await import('../src/report-review.mjs');
  const path='output/report.html';
  const project=html=>({path,input:JSON.stringify({files:{[path]:html}})});
  const raw='| private | data | |:----|---:| | a | b |';
  const ok={status:'PASSED'};
  reviewReport(project('<pre><code>'+raw+'</code></pre><script>'+raw+'</script>'),ok);
  assert.equal(ok.review,undefined);
  reviewReport(project('<p>'+raw+'</p>'),ok);
  assert.deepEqual(ok.review,['possible_unrendered_table']);
  assert.equal(ok.status,'PASSED');
  assert.ok(!JSON.stringify(ok).includes('private'));
  const markup={status:'PASSED'};
  reviewReport(project('<aside>&lt;strong&gt;confidential&lt;/strong&gt;</aside>'),markup);
  assert.deepEqual(markup.review,['possible_escaped_markup']);
  assert.ok(!JSON.stringify(markup).includes('confidential'));
  const failed={status:'FAILED',errors:['Missing selector .card']};
  reviewReport(project(''),failed);
  assert.ok(failed.selectorHint);
  assert.equal(failed.status,'FAILED');
});

test('a profile without HTML_JS never recommends a disabled renderer',async t=>{
  const {ctx,call}=await harness(t);
  ctx.render=undefined;
  const result=await call('analysis_query');
  assert.equal(result.reportBinding,undefined);
  assert.ok(!result.next.includes('draft'));
});

test('a nested guide in a draft may not override a different explicit guide',async t=>{
  const {draftGuide}=await import('../src/analysis-guide.mjs');
  assert.deepEqual(draftGuide({draft:'{"guide":"g"}',title:'Report'}),{guide:'g',title:'Report'});
  assert.throws(()=>draftGuide({draft:{guide:'other'},guide:'g'}),/Conflicting/);
  const {call}=await harness(t);
  assert.deepEqual((await call('analysis_query',{title:'Report'})).missing,[]);
});

test('custom sections may mix declared step sources and native sections without rebinding conflicts',async t=>{
  const {ctx,call,live}=await harness(t);
  await call('analysis_query');
  ctx.render=async draft=>draft;
  const native={title:'Additional context',conclusion:'Scope'};
  const section={title:'Count',step:'total',fields:['category','qty']};
  const result=await call('frontend_generate_report',{sections:[section,native]});
  assert.equal(result.sections[0].tableRef,live[0].resultTable);
  assert.equal(result.sections[0].labels.qty,'Quantity');
  assert.equal(result.sections[0].step,undefined);
  assert.deepEqual(result.sections[1],native);
  await assert.rejects(call('frontend_generate_report',{sections:[{...section,tableRef:'wrong'}]}),/Conflicting/);
  await assert.rejects(call('frontend_generate_report',{sections:[{...section,step:'reconcile'}]}),/Missing/);
});

test('grouped metrics have stable ordering and exact keys from the registered preview',async t=>{
  const {ctx,call,sql,live}=await harness(t);
  const query=ctx.query;
  ctx.query=async q=>({...await query(q),preview:[{category:'z',qty:2}]});
  const response=await call('analysis_query',{steps:['total']});
  assert.match(sql[0],/GROUP BY "category" ORDER BY "category"$/);
  assert.equal(response.results[0].lookupExample,'{{lookup:'+live[0].resultTable+':qty:category=z}}');
  assert.deepEqual(response.results[0].rowKeys,[{row:1,where:{category:'z'}}]);
  assert.deepEqual(response.results[0].metricExample,{tableRef:live[0].resultTable,field:'qty',where:{category:'z'}});
});

test('guided discovery is optional, uses verified bytes only and omits prose and SQL',async()=>{
  const {guideIndex,runTool}=await import('../src/analysis-guide.mjs');
  const items=new Map([['bad',{error:'invalid'}],['other',{bytes:Buffer.from('{')}],
    ['free',{bytes:Buffer.from(JSON.stringify({...doc(),mode:'free'}))}]]);
  assert.equal(runTool(guideIndex(items)),undefined);
  items.set('g',{bytes:Buffer.from(JSON.stringify(doc()))});
  const tool=runTool(guideIndex(items));
  assert.deepEqual(tool.inputSchema.required,[]);
  assert.match(tool.description,/qty/);
  assert.doesNotMatch(tool.description,/Quantity|SELECT/);
  items.set('g2',items.get('g'));
  assert.deepEqual(runTool(guideIndex(items)).inputSchema.required,['guide']);
});

test('a repeated calculation returns registered results and pending report without new SQL',async t=>{
  const {call,sql}=await harness(t);
  await call('analysis_query');
  const replay=await call('analysis_query');
  assert.equal(replay.computation,'reused');
  assert.equal(replay.reused.length,2);
  assert.match(replay.remaining,/frontend_generate_report/);
  assert.equal(sql.length,2);
});

test('overlap by unique grouped key survives sorting and excludes changed values and samples',async()=>{
  const {groupedEvidence}=await import('../src/analysis-guide.mjs');
  const row={fields:['k','n','v'],resultTable:'new',outerSelect:{grouped:true},kind:'DELIVERY',registration:{},
    rows:2,previewComplete:true,preview:[{k:'z',n:1,v:4},{k:'a',n:3,v:8}]};
  const old={...row,resultTable:'old',preview:[{k:'a',n:3,v:7},{k:'z',n:1,v:4}]};
  const result=groupedEvidence(row,[old]);
  assert.deepEqual(result.overlap.fields,['n']);
  assert.equal(result.lookupExample,'{{lookup:new:n:k=z}}');
  for(const change of [{previewComplete:false},{sampleScope:true},{registration:null},{preview:[row.preview[0],row.preview[0]]}]){
    assert.equal(groupedEvidence(row,[{...old,...change}]).overlap,undefined);
    assert.equal(groupedEvidence({...row,...change},[old]),undefined);
  }
});

test('report binds an explicit registered SQL correction without silently recomputing or certifying it',async t=>{
  const {ctx,call,sql,live}=await harness(t,'standard');
  const row=await ctx.query({sql:'corrected'});
  const bindings={total:row.resultTable};
  const response=await call('frontend_generate_report',{bindings:JSON.stringify(bindings)});
  assert.deepEqual(response.guideReview.missing,['reconcile']);
  assert.equal((await call('analysis_catalog')).conforms,false);
  assert.equal(sql.length,1);
  await call('analysis_query');
  assert.equal(sql.length,2);
  assert.deepEqual((await call('frontend_generate_report',{bindings})).guideReview.missing,[]);
  assert.equal(sql.length,2);
  live.shift();
  await assert.rejects(call('frontend_generate_report',{bindings}),/registered/);
});

test('fully specified custom sections need no prior guide execution and do not certify missing steps',async t=>{
  const {call,sql}=await harness(t,'standard');
  const result=await call('frontend_generate_report',{sections:[{title:'Scope',conclusion:'Unverified'}]});
  assert.equal(result.guideReview.layoutMatched,false);
  assert.deepEqual(result.guideReview.missing,['total','reconcile']);
  assert.equal(sql.length,0);
});

test('computed grain, accuracy and evidence follow the live registration, not a replacement',async t=>{
  const {call,live,ctx}=await harness(t);
  const result=await call('analysis_query');
  const [computed]=result.computed;
  assert.equal(computed.from,'FROM '+live[0].resultTable);
  assert.deepEqual(computed.by,['category']);
  assert.equal(computed.measures[0].formula,'sum(n)');
  assert.equal(computed.measures[0].precision,2);
  assert.equal(computed.evidence.highest,'{{stat:argmax:qty:category}}');
  const receipt={status:'SUCCEEDED',fields:['qty','category','extra'],resultTable:'other',rows:3};
  assert.equal(continuation(result,receipt).candidate,live[0].resultTable);
  assert.equal(continuation(result,{...receipt,sampleScope:true}),undefined);
  assert.equal(continuation(result,{...receipt,fields:['qty']}),undefined);
  assert.equal(continuation({...result,missing:['check']},receipt),undefined);
  const other=await ctx.query({sql:'changed'});
  assert.deepEqual((await call('analysis_query',{bindings:{total:other.resultTable}})).computed,[]);
  live.length=0;
  assert.deepEqual((await call('analysis_catalog')).computed,[]);
});

test('narrative and appended analyses reuse the declared layout without extra SQL',async t=>{
  const {call,ctx,sql,live}=await harness(t,'standard');
  await call('analysis_query');
  const before=sql.length;
  let spec;
  ctx.render=async input=>{spec=input;return {report:{path:'output/report.html',sha256:'s'}};};
  const conclusions={'1':'Highest {{stat:max:qty}}'};
  const notes=await call('frontend_generate_report',{conclusions});
  assert.equal(notes.guideReview.layoutMatched,true);
  assert.equal(spec.sections[0].conclusion,conclusions[1]);
  const extra=await call('frontend_generate_report',{conclusions,appendSections:[{step:'total',title:'More'}]});
  assert.equal(extra.guideReview.layoutMatched,false);
  assert.equal(extra.guideReview.layoutUse,'extended');
  assert.equal(spec.sections.length,2);
  assert.ok(spec.sections.every(s=>s.tableRef===live[0].resultTable && s.labels.qty==='Quantity'));
  await assert.rejects(call('frontend_generate_report',{conclusions:{2:'bad'}}),/Invalid conclusion/);
  await assert.rejects(call('frontend_generate_report',{conclusions,sections:[]}),/custom layout/);
  assert.equal(sql.length,before);
});

test('appended tables do not displace uniquely cited summary measures',async t=>{
  const {call,ctx,live}=await harness(t);
  await call('analysis_query');
  let spec;
  ctx.render=async input=>{spec=input;return {};};
  const ref=live[0].resultTable;
  const appendSections=[{title:'More',tableRef:'r_'+'b'.repeat(20),fields:['qty']}];
  const summary='{{lookup:'+ref+':qty:category=x}} {{stat:sum:qty}}';
  await call('frontend_generate_report',{summary,appendSections});
  assert.equal(spec.tableRef,ref);
  for(const text of ['{{stat:sum:qty}}',summary+' {{stat:max:other}}',summary.replace(ref,appendSections[0].tableRef)]){
    await call('frontend_generate_report',{summary:text,appendSections});
    assert.equal(spec.tableRef,undefined);
  }
  await call('frontend_generate_report',{summary,appendSections,tableRef:appendSections[0].tableRef});
  assert.equal(spec.tableRef,appendSections[0].tableRef);
});

test('a repeated scalar check retains the verified pending guide after cycle compaction',async t=>{
  const {call}=await harness(t);
  const result=await call('analysis_query');
  const receipt={status:'SUCCEEDED',computation:'reused',fields:['n'],rows:1,resultTable:'other',preview:[{n:3}]};
  const configured=continuation(result,receipt);
  assert.equal(configured.candidate,undefined);
  const handoff=keepGuideHandoff({...receipt,notice:'old',reuseFeedback:{draft:{sections:[]}}},configured);
  assert.deepEqual(handoff.reportBinding.draft,{guide:'example'});
  assert.equal(handoff.reuseFeedback.draft,undefined);
  assert.equal(handoff.resultTable,'other');
  assert.deepEqual(handoff.preview,receipt.preview);
  assert.equal(keepGuideHandoff(receipt,undefined),receipt);
});
