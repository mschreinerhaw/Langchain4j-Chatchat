import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {compile,layout,guideCall} from '../src/analysis-guide.mjs';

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
      const row={kind:'DELIVERY',registration:{},resultTable:'r_'+String(sql.length).padStart(20,'0'),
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
  await call('analysis_query',{steps:['reconcile']});
  assert.ok(sql[1].includes(live[0].resultTable));
  assert.deepEqual((await call('analysis_query')).results,[]);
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
});
