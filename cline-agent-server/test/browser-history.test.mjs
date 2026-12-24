import test from 'node:test';
import assert from 'node:assert/strict';
import {dashboardHistory} from '../src/analysis-progress.mjs';

test('browser reuse is scoped to successful checks, loaded dependencies and the current process',async()=>{
 const verify=dashboardHistory();
 const path='output/index.html';
 const files={[path]:'hello','output/style.css':'a','output/b.js':'b'};
 let calls=0;
 let status='PASSED';
 const execute=async p=>{
  calls++;
  return {status,projectSha256:p.projectSha256,viewport:p.viewport,results:p.steps,dependencies:[path,'output/style.css']};
 };
 const run=(options={},fresh=false,check=verify)=>check({
  path,steps:[],viewport:'desktop',input:JSON.stringify({path,files}),projectSha256:'bundle-'+calls,...options
 },fresh,execute);
 await run();
 files['output/b.js']='changed';
 assert.equal((await run()).reused,true);
 assert.equal(calls,1);
 files['output/style.css']='updated';
 await run();
 files[path]='new entry';
 await run();
 await run({steps:[{action:'reload'}]});
 await run({dashboardChecks:true});
 await run({},false,dashboardHistory());
 assert.equal(calls,6);
 status='FAILED';
 await run({},true);
 await run();
 status='PASSED';
 await run();
 assert.equal(calls,9);
 assert.equal((await run()).executed,false);
 delete files['output/b.js'];
 await run();
 assert.equal(calls,10);
});

test('self-contained copies reuse only path-independent checks',async()=>{
 const verify=dashboardHistory();
 const run=(path,html,steps=[],fresh=false)=>verify({path,steps,viewport:'desktop',
  input:JSON.stringify({path,files:{[path]:html}}),projectSha256:path},fresh,async p=>({
   status:'PASSED',projectSha256:path,viewport:p.viewport,results:steps,dependencies:[path]
  }));
 const a='work/draft.html',b='output/result.html';
 const html='<h1>Title</h1>';
 await run(a,html);
 assert.equal((await run(b,html)).checkedEntry,a);
 assert.equal((await run(b,html,[],true)).reused,undefined);
 assert.equal((await run(a,html+'!')).reused,undefined);
 for(const other of ['<script>document.title=location.href</script>','<img src="x.png">','<body onload="f()">']){
  await run(a,other);
  assert.equal((await run(b,other)).reused,undefined);
 }
 const steps=[{action:'route',value:'/work/draft.html'}];
 await run(a,html,steps);
 assert.equal((await run(b,html,steps)).reused,undefined);
});

test('output snapshot is bounded, optional and cannot claim delivery',async()=>{
 const {outputSummary,reportRule}=await import('../src/analysis-progress.mjs');
 const rule=reportRule(['--report-rule',JSON.stringify({minCount:1,formats:['html','md']})]);
 const report={path:'output/index.html',bytes:30,browserHistory:{phone:'succeeded'},content:'secret'};
 const png={path:'output/x.png',bytes:40,pngHeader:{width:40,height:50}};
 const store={status:async()=>({files:[png,report,...Array(15).fill(png)],partial:false})};
 assert.equal(await outputSummary(store,undefined),undefined);
 const result=await outputSummary(store,rule);
 assert.equal(result.partial,true);
 assert.equal(result.observed[0].path,report.path);
 assert.equal(result.observed[1].pngHeader.width,40);
 assert.ok(result.observed.length<=8);
 assert.ok(!JSON.stringify(result).includes('secret'));
 assert.deepEqual((await outputSummary({},rule)),{platformRule:rule,partial:true});
});

test('equivalent step objects reuse checks without ignoring order or assertion changes',async()=>{
 const verify=dashboardHistory();
 const path='output/index.html';
 let calls=0;
 const run=steps=>verify({path,steps,viewport:'desktop',input:JSON.stringify({files:{[path]:'<p>ok</p>'}}),projectSha256:'same'},false,async p=>{
   calls++;
   return {status:'PASSED',viewport:'desktop',results:p.steps,projectSha256:'same'};
 });
 const a={action:'text',selector:'p',value:'ok'}, b={action:'click',selector:'button'};
 await run([a,b]);
 assert.equal((await run([{value:'ok',selector:'p',action:'text'},b])).reused,true);
 await run([b,a]);
 await run([{...a,value:'other'},b]);
 assert.equal(calls,3);
});

test('reused desktop batch retains quality metadata independently of step count',async()=>{
 const verify=dashboardHistory(), path='output/test.html',files={[path]:'offline'};
 const reportQuality={resourceVersion:'2-0123456789abcdef',repairs:['balanced sections 1'],warnings:[]};
 const project={path,steps:[],viewport:['desktop'],input:JSON.stringify({path,files}),projectSha256:'bundle'};
 const rendered=await verify(project,false,async p=>({status:'PASSED',projectSha256:p.projectSha256,
   reports:[{status:'PASSED',viewport:'desktop',results:[],reportQuality}]}));
 const hit=await verify(project,false,()=>assert.fail('unexpected rerender'));
 assert.deepEqual(rendered.reports[0].reportQuality,hit.reports[0].reportQuality);
 assert.equal(hit.reports[0].verifiedSteps,0);
 assert.equal(hit.reports[0].reused,true);
});
