import assert from 'node:assert/strict';
import {spawn,execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdirSync,writeFileSync,readFileSync,existsSync} from 'node:fs';
import {createInterface} from 'node:readline';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';
import {analysisTools} from '../src/analysis-tools.mjs';

const sectionProbe=process.argv.includes('--section-report');
const chartProbe=process.argv.includes('--chart-only');
const largeExcel=process.argv.includes('--large-excel');
const logical=largeExcel||process.argv.includes('--logical-only');
process.chdir('/workspace');
mkdirSync('/tmp/state');
mkdirSync('input/data/0',{recursive:true});
const files=[];
function mount(path,content){
  writeFileSync(path,content);
  const file={path,size:Buffer.byteLength(content),objectVersion:'v1',sha256:createHash('sha256').update(content).digest('hex')};
  files.push(file);
  return file;
}
let f,snapshot;
const snapshots=process.argv.includes('--snapshots');
const bindings={s1:'source:a',s2:'source:b'};
const emptyProbe=process.argv.includes('--empty-report');
const seriesProbe=process.argv.includes('--series-report');
const csvProbe=seriesProbe||process.argv.includes('--csv-report');
if(csvProbe){
  mount('input/data/0/flow.csv',seriesProbe?`month,equity_million,bond_million,cash_million,net_flow_million
2026-01,30,45,25,5
2026-02,34,44,20,-2
2026-03,35,50,23,10
2026-04,32,46,22,-8
2026-05,39,51,22,12
2026-06,42,53,20,3
`:'category,amount\nA,100\nA,30\nB,70\nB,25\n');
  const file=mount('input/data/0/descriptor.jsonl','{"role":"SOURCE_FILE","fileName":"flow.csv"}\n');
  mount('input/data/0/data-supply-manifest.json',JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
    datasets:[{datasetReference:'user-asset:fixture',representation:'NATIVE_ATTACHMENT',path:file.path,format:'JSON_LINES',
      rowCount:1,bytes:file.size,sha256:file.sha256,inputStatus:'DELIVERED_SNAPSHOT'}]}));
}else if(emptyProbe){
  const file=mount('input/data/0/empty.jsonl','');
  mount('input/data/0/data-supply-manifest.json',JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
    datasets:[{datasetReference:'empty',path:file.path,format:'JSON_LINES',rowCount:0,bytes:0,
      sha256:file.sha256,inputStatus:'VERIFIED_EMPTY_SNAPSHOT',observedFields:['k']}]}));
}else if(snapshots){
  const datasets=Object.values(bindings).map((datasetReference,i)=>{
    mkdirSync('input/data/'+(2*i+1),{recursive:true});
    mkdirSync('input/data/'+(2*i),{recursive:true});
    const file=mount('input/data/'+(2*i)+'/source-'+(i+1)+'.jsonl',i?'{"k":"a","w":2}\n':'{"k":"a","n":3}\n{"k":"b","n":4}\n');
    const contextPath=mount('input/data/'+(2*i+1)+'/source-'+(i+1)+'-context.json','{}').path;
    return {datasetReference,path:file.path,contextPath,format:'JSON_LINES',rowCount:i?1:2,bytes:file.size,
      sha256:file.sha256,inputStatus:'DELIVERED_SNAPSHOT',observedFields:i?['k','w']:['k','n']};
  });
  mkdirSync('input/data/4');
  const part=mount('input/data/4/source-3.jsonl','{"k":"a","n":5}\n{"k":"c","n":7}\n');
  datasets.push({datasetReference:'partial',path:part.path,format:'JSON_LINES',rowCount:2,bytes:part.size,
    sha256:part.sha256,inputStatus:'SOURCE_INCOMPLETE',observedFields:['k','n']});
  mount('input/data/0/data-supply-manifest.json',JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',datasets,queryBindings:bindings}));
}else{
f=mount('input/data/0/a.csv','id,n\n01,3\n02,4\n');
if(process.argv.includes('--enabled')){
  execFileSync('python3',['-I','-c',`
import openpyxl, polars as pl
book=openpyxl.Workbook()
book.active.append(['title'])
book.active.append(['id','n'])
book.active.append(['01',3])
book.active.append(['02',4])
sheet=book.create_sheet('more')
sheet.append(['title'])
sheet.append(['id','label'])
sheet.append(['01','a'])
sheet.append(['01','b'])
sheet.append(['03','c'])
${logical ? `book.active.delete_rows(1)
sheet.delete_rows(1)
third=book.create_sheet("third")
third.append(["k","n"])
third.append(["a",3])
third.append(["b",4])` : ''}
${largeExcel ? "for i in range(51000):third.append([str(i),1])" : ""}
book.save('/tmp/book.xlsx')
pl.DataFrame({'n':[3,4]}).write_parquet('/tmp/sample.parquet')
`]);
  for(const file of ['book.xlsx','sample.parquet'])mount('input/data/0/'+(file==='book.xlsx'?'报表（核对） (1).xlsx':file),readFileSync('/tmp/'+file));
}
if(logical)mount('input/data/0/large.csv','n\n'+Array.from({length:100000},(_,i)=>i+'\n').join(''));
snapshot=mount('input/data/0/source.jsonl','{"n":3,"k":"a"}\n{"n":4,"k":"b"}\n');
mount('input/data/0/lookup.json','[{"k":"a","weight":2},{"k":"b","weight":3}]');
mount('input/data/0/data-supply-manifest.json',JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',
  datasets:[{datasetReference:'stream',path:snapshot.path,format:'JSON_LINES',rowCount:2,bytes:snapshot.size,
    sha256:snapshot.sha256,inputStatus:'DELIVERED_SNAPSHOT',observedFields:['n','k']},{datasetReference:'sample',path:f.path,format:'CSV',rowCount:2,bytes:f.size,sha256:f.sha256,inputStatus:'DELIVERED_SNAPSHOT'}]}));
}
writeFileSync('input/manifest.json',JSON.stringify({schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'s1',files}));
const names=['analysis_catalog','analysis_profile','analysis_discover','analysis_explore','analysis_query','analysis_search_docs','analysis_get_api','analysis_get_examples','analysis_search_error'];
const enabled=process.argv.includes('--enabled');
assert.deepEqual(analysisTools.map(t=>t.name),enabled?names:[]);
const grants=(agent,permissions,studio=false)=>openCodeWorkerPermissions({
  engineType:'OPENCODE',openCodeStudio:studio,toolPermissions:permissions,runtimeTools:[]
},agent).permissions.filter(p=>p.effect==='allow').map(p=>p.action);
const full=['editor','python_execute','read_files'];
for(const name of names.map(n=>'runtime_python_'+n)){
  assert.equal(grants('runtime-analysis',full).includes(name),enabled);
  assert.equal(grants('runtime-attachments',full).includes(name),enabled);
  for(const p of full)assert.ok(!grants('runtime-analysis',full.filter(x=>x!==p)).includes(name));
  assert.ok(!grants('runtime-analysis',full,true).includes(name));
  assert.ok(!grants('runtime-planning',full).includes(name));
}
for(const authorized of sectionProbe?['text']:logical?[false,true]:[false,"text",true]){
  const proc=spawn(process.execPath,['/opt/runtime-os/coding-node/service/src/opencode-python.mjs',
    ...(chartProbe && authorized===true?['--dashboard']:[]),
    ...(authorized==='text'?[sectionProbe?'--section-report':'--text-analysis']:[]),
    ...(authorized?['--engine-limits','1,1,96,24','--create-source','--dataset-profile','--progress-dir','/tmp/state']:['--mounted-files'])],
    {stdio:['pipe','pipe','inherit']});
  const lines=createInterface({input:proc.stdout})[Symbol.asyncIterator]();
  let id=0;
  async function rpc(name,args={}){
    proc.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:name?'tools/call':'tools/list',params:{name,arguments:args}})+'\n');
    const reply=JSON.parse((await lines.next()).value);
    assert.equal(reply.id,id);
    if(!name)return reply.result.tools;
    if(reply.error||reply.result.isError)return {error:reply.error??reply.result.content[0].text};
    return JSON.parse(reply.result.content[0].text);
  }
  try{
    const tools=await rpc();
    console.log(authorized,createHash('sha256').update(JSON.stringify(tools)).digest('hex'));
    if(chartProbe){
      const name='frontend_generate_chart';
      const report='frontend_generate_report';
      assert.equal(tools.some(t=>t.name===report),authorized===true);
      assert.equal(tools.some(t=>t.name===name),authorized===true);
      if(authorized!==true){assert.ok((await rpc(name)).error);continue;}
      if(csvProbe){
        if(process.argv.includes('--reorder-report')){
          const source=(await rpc('analysis_catalog')).tables[0].tableName;
          const sql='SELECT category, count(*) AS n, sum(amount) AS amount FROM '+source+' GROUP BY category ORDER BY ';
          const first=await rpc('analysis_query',{sql:sql+'amount DESC'});
          const next=await rpc('analysis_query',{sql:sql+'category DESC'});
          assert.equal(first.preview[0].category,'A');
          assert.equal(next.preview[0].category,'B');
          assert.equal(next.outerSelect.reusedGroupedOrder,true);
          assert.equal(next.computation,'reused');
          assert.notEqual(first.resultTable,next.resultTable);
          const changed=await rpc('analysis_query',{sql:sql.replace(' GROUP BY',' WHERE amount>50 GROUP BY')+'category'});
          assert.equal(changed.computation,'computed');
          console.log('order-only reuse verified',first.resultTable,next.resultTable);
          continue;
        }
        if(process.argv.includes('--reuse-report')){

          const help=await rpc('analysis_get_api',{query:'ReportSpec'});
          assert.equal(help.source,'frontend-resource-hub',JSON.stringify(help).slice(0,140));
          const directory=await rpc('analysis_get_api',{query:'ReportSpec.components'});
          assert.ok(directory.parameters.reconcile.includes('compare'));
          assert.equal(directory.resourceVersion,help.resourceVersion);
          assert.equal(directory.cached,true);
          const detail=await rpc('analysis_get_api',{query:'ReportSpec.benchmark'});
          assert.equal(detail.cached,true);
          assert.deepEqual(detail.parameters,directory.parameters.benchmark);
          assert.equal(detail.assets,undefined);
          const listing=await rpc('analysis_catalog');
          const r=await rpc('analysis_query',{sql:'select category, sum(amount) as amount from '+listing.tables[0].tableName+' group by category'});
          const asRecords=await rpc('analysis_query',{sql:'select category, sum(amount) as amount from '+listing.tables[0].tableName+' group by category',resultFormat:'records',maxRows:1000});
          assert.equal(asRecords.resultTable,r.resultTable);
          assert.equal(asRecords.reuseSource,'verifiedDelivery');
          assert.equal(asRecords.reuseFeedback.completeRows,r.rows);
          const subset=await rpc('analysis_query',{sql:'select category, sum(amount) as renamed from '+listing.tables[0].tableName+' group by category'});
          console.log('subset',subset.computation,subset.outerSelect);
          assert.equal(subset.outerSelect.reusedProjection,true);
          const source=listing.tables[0].tableName;
          const snapshot=await rpc('analysis_query',{sql:'select category, count(*) as n, sum(amount) as total from '+source+' where category=(select min(category) from '+source+') group by category'});
          assert.equal(snapshot.rows,1);
          const ledger=snapshot.reportBinding.draft.sections.at(-1);
          assert.equal(ledger.tableRef,snapshot.resultTable);
          assert.equal(ledger.component,'ledger');
          assert.deepEqual(ledger.fields,['category','n','total']);
          const byCategory=await rpc('analysis_query',{sql:'select category,count(*) as n from '+source+' group by 1 order by 1'});
          assert.ok(byCategory.rows>1 && byCategory.reportBinding.grain.includes('FROM '+byCategory.resultTable+' then'));
          const derivedSubset=await rpc('analysis_query',{sql:'select *, n+1 as next_n from '+byCategory.resultTable+' where n>0'});
          assert.equal(derivedSubset.rows,byCategory.rows);
          const keysOnly=await rpc('analysis_query',{sql:'select distinct category from '+source+' order by 1'});
          assert.equal(keysOnly.outerSelect?.reusedProjection,true,JSON.stringify(keysOnly).slice(0,400));
          const grouped=await rpc('analysis_query',{sql:'select category,count(*) as n,sum(amount) as x,sum(amount+amount) as y from '+source+' group by 1 order by 2 desc'});
          const rollup='with a as (select category, count(*) as cnt, sum(amount) as total from '+source+' group by category), b as (select sum(total) as z from a) select category,cnt,total,z from a,b order by category';
          const downstream=await rpc('analysis_query',{sql:rollup});
          assert.equal(downstream.outerSelect?.reusedGroupedCTE,true,JSON.stringify(downstream).slice(0,400));
          assert.equal(downstream.computation,'computed');
          assert.equal(downstream.rows,grouped.rows);
          const changed=await rpc('analysis_query',{sql:rollup.replace('group by category','where amount>0 group by category')});
          assert.ok(!changed.error && !changed.outerSelect?.reusedGroupedCTE);
          const prefix='with base as (select category,amount+amount as v from '+source+'), ';
          const reduction=' as (select category,sum(v) as x from base group by 1) ';
          const published=await rpc('analysis_query',{sql:prefix+'a'+reduction+'select * from a order by 2'});
          assert.ok(!published.error);
          const follow=prefix+'b'+reduction+'select b.*,t.z-b.x as diff from b cross join (select sum(v) as z from base) t';
          const nextGroupQuery=await rpc('analysis_query',{sql:follow});
          assert.equal(nextGroupQuery.outerSelect?.reusedGroupedCTE,true,JSON.stringify(nextGroupQuery).slice(0,450));
          const modified=await rpc('analysis_query',{sql:follow.replace('amount+amount','amount-amount')});
          assert.ok(!modified.error && !modified.outerSelect?.reusedGroupedCTE);
          const narrower=await rpc('analysis_query',{sql:'select category,count(*) as num,sum(amount+amount) as doubled from '+source+' group by 1 order by 2 desc'});
          assert.equal(narrower.outerSelect?.reusedProjection,true,JSON.stringify(narrower).slice(0,300));
          const mixedPrefix='with src as (select category,amount from '+source+'), ';
          const mixed=await rpc('analysis_query',{sql:mixedPrefix+
            'g as (select category,sum(amount) as x,count(*) as n from src group by category), '+
            "t as (select 'all' as category,sum(amount) as x from src) "+
            'select a.category,a.x,round(a.n,2) as rounded from g a,t b union all select category,x,0 from t'});
          assert.ok(mixed.outerSelect?.separateBranchRow,JSON.stringify(mixed).slice(0,500));
          assert.ok(mixed.reportBinding?.groupScope && mixed.reportBinding.localExample);
          const queryGroup=measure=>mixedPrefix+'h as (select category,'+measure+' as value1 from src group by category) select sum(value1) as combined from h';
          const reusedArm=await rpc('analysis_query',{sql:queryGroup('sum(amount)')});
          assert.equal(reusedArm.outerSelect?.reusedGroupedCTE,true);
          const rounded=await rpc('analysis_query',{sql:queryGroup('count(*)')});
          assert.ok(!rounded.error && !rounded.outerSelect?.reusedGroupedCTE);
          const dest='output/result/group-check.json';
          const named={sql:'select count(*) as n from '+listing.tables[0].tableName,resultPath:dest};
          const t0=Date.now();
          const firstNamed=await rpc('analysis_query',named);
          const t1=Date.now();
          const replayNamed=await rpc('analysis_query',named);
          console.log('SQL firstMs',t1-t0,'replayMs',Date.now()-t1);
          assert.equal(replayNamed.reuseSource,'verifiedDelivery',JSON.stringify(replayNamed).slice(0,400));
          assert.equal(replayNamed.resultTable,firstNamed.resultTable);
          const retitled=await rpc('analysis_query',{title:'Different heading',resultPath:dest,sql:named.sql});
          assert.equal(retitled.reuseSource,'verifiedDelivery');
          assert.equal(retitled.analysisItem?.reason,'UNCHANGED_RESULT');
          assert.equal(retitled.resultRef.sha256,firstNamed.resultRef.sha256);
          assert.equal(retitled.resultTable,firstNamed.resultTable);
          const other={...named,resultPath:'output/result/another-name.json'};
          const renamed=await rpc('analysis_query',other);
          assert.equal(renamed.computation,'reused');
          assert.equal(renamed.resultRef.path,other.resultPath);
          assert.equal(renamed.reuseSource,'verifiedBytes');
          const derived={sql:'select n from '+renamed.resultTable,resultPath:'output/result/derived.json'};
          const product=await rpc('analysis_query',derived);
          assert.ok(product.resultTable,JSON.stringify(product).slice(0,250));
          assert.equal((await rpc('analysis_query',derived)).reuseSource,'verifiedDelivery');
          assert.deepEqual(readFileSync(dest),readFileSync(other.resultPath));
          writeFileSync(other.resultPath,'changed');
          assert.notEqual((await rpc('analysis_query',derived)).reuseSource,'verifiedDelivery');
          assert.match((await rpc('analysis_query',other)).error,/Omit resultPath/);
          const volatile={sql:'SELECT random() AS v FROM '+listing.tables[0].tableName+' LIMIT 1'};
          const unstable=await rpc('analysis_query',volatile);
          const again=await rpc('analysis_query',volatile);
          assert.ok(!unstable.error && !again.reuseSource && again.computation!=='reused');
          const saved=readFileSync(dest);
          const conflict=await rpc('analysis_query',{...named,sql:named.sql.replace('count(*)','sum(amount)')});
          assert.match(conflict.error,/Omit resultPath/);
          assert.doesNotMatch(conflict.error,/SCHEMA_MISMATCH/);
          assert.deepEqual(readFileSync(dest),saved);
          const request={title:'Report',tableRef:r.resultTable,sections:[
            {title:'Comparison',x:'category',y:['amount'],link:'group'},
            {title:'Details',component:'table',fields:['category','amount'],link:'group',totals:['amount']}
          ]};
          const start=Date.now();
          const receipt=await rpc(report,request);
          const rendered=Date.now();
          assert.equal(receipt.report.evidence.reportSpec.resourceVersion,help.resourceVersion);
          const repeated=await rpc(report,request);
          console.log('renderMs',rendered-start,'repeatMs',Date.now()-rendered,repeated.computation);
          assert.equal(repeated.computation,'reused',JSON.stringify(repeated).slice(0,320));
          assert.equal(receipt.report.sha256,repeated.report.sha256);
          const reordered=await rpc(report,{sections:request.sections,layout:'auto',scene:'analysis',tableRef:r.resultTable,title:'Report',theme:'financial-light'});
          assert.equal(reordered.reuseSource,'verifiedAssembly');
          assert.equal(reordered.analysisItem?.reason,'UNCHANGED_RESULT');
          assert.equal(reordered.report.sha256,receipt.report.sha256);
          assert.ok(reordered.browserBatch);
          const noop=await rpc(report,{base:receipt.report.revision,changes:[{section:1,set:{title:'Comparison'}}]});
          assert.equal(noop.reuseSource,'unchangedEdit');
          assert.equal(noop.report.path,receipt.report.path);
          const edit=await rpc(report,{...request,title:'Changed title'});
          assert.notEqual(edit.report.sha256,repeated.report.sha256);
          const {unlinkSync}=await import('node:fs');
          unlinkSync(receipt.report.path);
          const recovered=await rpc(report,request);
          assert.notEqual(recovered.computation,'reused');
          assert.equal(recovered.report.sha256,receipt.report.sha256);
          assert.equal(receipt.report?.evidence.reportSpec.mode,'quality',JSON.stringify(receipt).slice(0,240));
          console.log('PASS ReportSpec MCP, query and components',help.components.length,receipt.report.charts);
          const joined=await rpc('analysis_query',{sql:'select x.category from '+listing.tables[0].tableName+' x join '+listing.tables[0].tableName+' y on x.category like y.category'});
          assert.equal(joined.outerSelect.patternJoin,true);
          const invalid=await rpc('frontend_generate_report',{title:'Review',version:2,
            sections:[{title:'Invalid',component:'table',fields:['amount'],tableRef:'output/result/unregistered.json'}]});
          const recovery=JSON.parse(invalid.error).recovery;
          assert.equal(recovery.unresolved[0].location,'section 1');
          assert.match(recovery.retry,/analysis_query/);
          const malformed=await rpc('frontend_generate_report',{title:'Check',version:2,
            metrics:{v:{field:'amount',where:"category='x'"}},
            sections:[{title:'Result',component:'table',tableRef:joined.resultTable,fields:['category'],conclusion:'{{cell:1:missing}}'}]});
          const diagnostic=JSON.parse(malformed.error);
          assert.ok(diagnostic.issues.length>=3,malformed.error);
          const fixes=diagnostic.recovery;
          assert.deepEqual(fixes.missingMetricRef,['v']);
          assert.deepEqual(fixes.invalidFilters,['v']);
          assert.equal(fixes.missingLocalFields[0].field,'missing');
          const synthetic=await rpc('analysis_query',{sql:"select 'X' as label, 123.4 as amount from "+r.resultTable+" limit 1"});
          assert.deepEqual(synthetic.outerSelect?.resultLiteralPositions,[2],JSON.stringify(synthetic).slice(0,320));
          assert.match(synthetic.evidenceNote,/WHERE/);
          const flagged=await rpc('frontend_generate_report',{title:'Review',version:2,sections:[
            {title:'Review',component:'table',tableRef:synthetic.resultTable,fields:['label','amount']},
            {title:'Note',markdown:'<b>Test</b>'}]});
          {
  // A table made entirely of literals is rejected before rendering.
            const rejected=JSON.parse(flagged.error);
            assert.equal(rejected.code,'REPORT_PREFLIGHT_FAILED');
            assert.match(rejected.error,/only SQL constants/);
            assert.equal(flagged.report,undefined);
            const mixed=await rpc('analysis_query',{sql:'select category, 123.4 as referenceValue, amount from '+r.resultTable});
            const reviewed=await rpc(report,{title:'Review',version:2,sections:[
              {title:'Review',component:'table',tableRef:mixed.resultTable,fields:['category','referenceValue','amount']},
              {title:'Note',markdown:'Review'}]});
            assert.deepEqual(reviewed.report?.evidence?.sourceReview?.[0]?.selectItems,[2],JSON.stringify(reviewed).slice(0,340));
          }
          writeFileSync('/tmp/report-code-only','1',{flag:'wx'});
          try{
            const skipped=JSON.parse((await rpc(report,request)).error);
            assert.equal(skipped.code,'REPORT_CODE_ONLY');
            assert.equal(skipped.skipped,true);
            assert.ok(!(await rpc('status')).error);
          }finally{unlinkSync('/tmp/report-code-only');}
          continue;
        }
        const docs=await rpc('status',{describe:'runtime_python_dashboard'});
        assert.equal(docs.name,'dashboard');
        assert.ok(docs.description.length>tools.find(t=>t.name==='dashboard').description.length);
        const catalog=await rpc('analysis_catalog');
        assert.equal(catalog.tables.length,1,JSON.stringify(catalog).slice(0,350));
        const [csv]=catalog.tables;
        if(seriesProbe){
          const receipt=await rpc('analysis_query',{sql:'SELECT month,equity_million,bond_million,cash_million,equity_million+bond_million+cash_million AS total,net_flow_million FROM '+csv.tableName+' ORDER BY month'});
          assert.equal(receipt.rows,6,JSON.stringify(receipt).slice(0,220));
          assert.equal(receipt.previewComplete,true);
          assert.equal(receipt.preview.length,6);
          const tableRef=receipt.resultTable;
          assert.match(tools.find(t=>t.name===report).description,/stat:max/);
          assert.match(tools.find(t=>t.name===report).inputSchema.properties.metrics.description,/metric:id/);
          assert.match(receipt.reportBinding.narrative,/stat:min/);
          assert.doesNotMatch(receipt.reportBinding.hint,/intent:"composition"/);
          const sectionSchema=tools.find(t=>t.name===report).inputSchema.properties.sections.items;
          assert.match(sectionSchema.properties.intent.description,/disjoint/);
          const comparison=await rpc(report,{title:'Independent metrics',tableRef,
            sections:[{title:'Snapshot',row:6,columns:['total','equity_million','bond_million']}]});
          assert.ok(['bar','horizontal_bar'].includes(comparison.report?.chartTypes[0]));
          const result=await rpc(report,{title:'Portfolio',tableRef,
            summary:'Range {{stat:min:total}} to {{stat:max:5}} delta {{stat:delta:5}} net {{stat:sum:6}}',sections:[
            {title:'Assets',x:'month',y:['total'],intent:'trend'},
            {title:'Mix',row:6,columns:['equity_million','bond_million','cash_million'],intent:'composition'},
            {title:'Flows',x:'month',y:['net_flow_million'],intent:'change'}]});
          assert.deepEqual(result.report?.chartTypes,['line','donut','bar'],JSON.stringify(result).slice(0,240));
          assert.ok(readFileSync(result.report.path,'utf8').includes('Range 98 to 115 delta 15 net 20'));
          const models=JSON.parse(readFileSync(result.report.path,'utf8').split('id="models">')[1].split('</script>')[0]);
          assert.deepEqual(models.map(m=>m.values[0]),[[100,98,108,100,112,115],[42,53,20],[5,-2,10,-8,12,3]]);
          console.log('PASS one DuckDB query, three verified charts');
          continue;
        }
        assert.deepEqual(csv.sampleFields.map(f=>f.name),['category','amount']);
        const compact=await rpc('analysis_query',{sql:Array.from({length:14},(_,i)=>
          "SELECT 'item"+i+"' AS label, count(*) AS n FROM "+csv.tableName).join(' UNION ALL ')});
        assert.equal(compact.previewComplete,true);
        assert.equal(compact.preview.length,14);
        const derived=await rpc('analysis_query',{sql:compact.reportBinding.deriveSQL});
        assert.equal(derived.rows,14);
        assert.equal(derived.preview[1].previous_value,compact.preview[0].n);
        const largeReceipt=await rpc(report,{title:'Evidence',tableRef:compact.resultTable,
          sections:Array.from({length:12},(_,i)=>({title:'Chart '+i,x:'label',y:['n'],conclusion:'Check 14 rows'}))});
        assert.equal(largeReceipt.report?.charts,12,JSON.stringify(largeReceipt).slice(0,260));
        assert.ok(largeReceipt.report.evidence.chartTies.length);
        assert.equal(largeReceipt.report.browserSteps,undefined);
        const wide=await rpc('analysis_query',{sql:'SELECT count(*) AS size, sum(amount) AS total FROM '+csv.tableName});
        assert.ok(wide.resultTable);
        const narrow=await rpc('analysis_query',{sql:'SELECT sum(amount) AS measure FROM '+csv.tableName});
        assert.equal(narrow.computation,'reused');
        assert.equal(narrow.outerSelect.reusedProjection,true);
        assert.equal(narrow.preview[0].measure,wide.preview[0].total);
        const filtered=await rpc('analysis_query',{sql:'SELECT sum(amount) AS measure FROM '+csv.tableName+' WHERE amount > 0'});
        assert.notEqual(filtered.outerSelect?.reusedProjection,true);
        const cte={sql:'WITH src AS (SELECT * FROM '+csv.tableName+') SELECT count(*) AS n FROM src'};
        const firstPass=await rpc('analysis_query',cte);
        const secondPass=await rpc('analysis_query',cte);
        assert.equal(secondPass.computation,'reused');
        assert.equal(secondPass.resultTable,firstPass.resultTable);
        assert.equal(secondPass.reportBinding.tableRef,firstPass.resultTable);
        assert.equal(secondPass.reportBinding.draft,undefined);
        const literals=await rpc('analysis_explore',{sql:'SELECT * FROM '+csv.tableName+' CROSS JOIN (VALUES (42)) v(k)'});
        assert.match(literals.evidenceNote,/Numeric VALUES/);
        assert.equal(literals.reportBinding?.draft,undefined);
        const copied=await rpc('analysis_explore',{sql:'WITH unused AS (SELECT * FROM '+csv.tableName+') SELECT 10 AS n UNION ALL SELECT 20'});
        assert.match(copied.evidenceNote,/without FROM/);
        assert.equal(firstPass.evidenceNote,undefined);
        const multiple=await rpc('analysis_explore' ,{sql:'SELECT * FROM '+csv.tableName+'; SELECT * FROM '+csv.tableName});
        assert.match(JSON.parse(multiple.error).recovery.retry,/UNION ALL BY NAME/);
        const joined=await rpc('analysis_explore',{sql:"SELECT 'A' AS src,count(*) AS n FROM "+csv.tableName+" UNION ALL BY NAME SELECT 'B' AS src,sum(amount) AS total FROM "+csv.tableName});
        assert.equal(joined.rows,2);
        const bad=await rpc('analysis_query',{sql:'SELECT * FROM s1'});
        assert.equal(JSON.parse(bad.error).recovery.tool,'runtime_python_analysis_catalog');
        const receipt=await rpc('analysis_query',{sql:'SELECT category,sum(amount) AS total FROM '+csv.tableName+' GROUP BY 1 ORDER BY 1'});
        assert.deepEqual(receipt.preview.map(r=>Number(r.total)),[130,95]);
        const repeat=await rpc('analysis_query',{sql:'SELECT category,sum(amount) AS total FROM '+csv.tableName+' GROUP BY 1 ORDER BY 1',resultPath:'output/result/another.json'});
        assert.equal(repeat.reuseFeedback?.completeRows,2);
        assert.equal(repeat.reuseFeedback?.useInSQL,repeat.resultTable);
        assert.equal(repeat.resultRef.path,'output/result/another.json');
        assert.deepEqual(repeat.preview,receipt.preview);
        const compatible=await rpc(report,{title:'Compatible',tableRef:receipt.resultTable,
          sections:[{title:'Chart',charts:[{type:'bar',x:1,y:[2]}]}]});
        assert.deepEqual(compatible.report?.chartTypes,['bar']);
        const result=await rpc(report,receipt.reportBinding.draft);
        assert.equal(result.report?.charts,1,JSON.stringify(result).slice(0,300));
        assert.deepEqual(result.browserBatch.viewports,['desktop']);
        // Distinct subsequent checks must not retire an explicitly referenced delivery.
        for(let i=0;i<13;i++){
          const check=await rpc('analysis_query',{sql:'SELECT count(*)+'+i+' AS n FROM '+csv.tableName});
          assert.ok(check.resultTable);
        }
        const older=await rpc('analysis_query',{sql:'SELECT sum(total) AS n FROM '+receipt.resultTable});
        assert.equal(Number(older.preview[0].n),225);
        const oldReport=await rpc(report,{title:'Earlier',tableRef:receipt.resultTable,
          sections:[{title:'Earlier chart',x:1,y:[2]}]});
        assert.equal(oldReport.report?.charts,1);
        const revised=await rpc(report,{base:oldReport.report.revision,changes:[{set:{title:'Earlier revised'}}]});
        assert.equal(revised.report?.charts,1);
        console.log('PASS explicit SQL and report references beyond recent results');
        console.log('PASS original CSV headers, SQL totals, draft render and on-demand definitions');
        continue;
      }
      const profile=await rpc('analysis_profile',{all:true});
      if(emptyProbe){
        assert.equal(profile.reportBinding?.draft.sections.length,1,JSON.stringify(profile).slice(0,300));
        const narrative=await rpc(report,profile.reportBinding.draft);
        assert.equal(narrative.report?.charts,0,JSON.stringify(narrative).slice(0,250));
        assert.ok(readFileSync(narrative.report.path,'utf8').includes('empty'));
        if(process.argv.includes('--preview-report')){
          const {progressStore,applyReportChecks}=await import('../src/analysis-progress.mjs');
          const project={entrySha256:narrative.report.sha256,viewport:'desktop',steps:[]};
          applyReportChecks(project,{},await progressStore('/tmp/state'));
          const path=narrative.report.path;
          assert.deepEqual(project.viewport,['desktop']);
          assert.equal(project.steps.length,2);
          const rendered=JSON.parse(execFileSync(process.execPath,['/opt/runtime-os/coding-node/service/src/browser-preview.mjs'],{
            input:JSON.stringify({path,files:{[path]:readFileSync(path,'utf8')},viewport:project.viewport,steps:project.steps}),timeout:30000
          }));
          assert.equal(rendered.status,'PASSED',JSON.stringify(rendered.reports?.map(r=>r.errors)??rendered.error));
        }
        console.log('PASS verified empty profile -> narrative report');
        continue;
      }
      assert.equal(profile.reportBinding,undefined);
      const result=await rpc('analysis_query',{sql:'SELECT k,n FROM a ORDER BY k',tables:{a:'stream'},resultPath:'output/result/plot.json'});
      assert.ok(result.resultTable,JSON.stringify(result).slice(0,250));
      assert.equal(result.reportBinding.tableRef,result.resultTable);
      assert.equal(result.reportBinding.numericCell,'{{cell:'+result.resultTable+':1:2}}');
      const section=result.reportBinding.section;
      const single=result.reportBinding.draft;
      assert.deepEqual(single.sections,[{tableRef:result.resultTable,chartType:'bar',x:1,y:[2]}]);
      assert.equal((await rpc(report,single)).report?.charts,1);
      assert.deepEqual(section.charts,[{chartType:'bar',x:1,y:[2]}]);
      assert.ok(section.conclusion.includes(result.reportBinding.numericCell));
      const assembled=await rpc(report,{title:'Auto',sections:[section,{tableRef:result.resultTable,chartType:'line'}]});
      assert.equal(assembled.report?.charts,2,JSON.stringify(assembled).slice(0,300));
      const methods=await rpc('analysis_get_api',{query:'charts'});
      assert.ok(methods.matches[0].methods.includes('charts.line'));
      const signature=await rpc('analysis_get_api',{query:'charts.line'});
      assert.match(signature.matches[0].signature,/charts[.]line/);
      const spec={chartType:'line',data:{tableRef:result.resultTable,x:'k',y:['n']}};
      const receipt=await rpc(name,spec);
      assert.ok(receipt.report,JSON.stringify(receipt).slice(0,250));
      const {artifacts}=receipt.report;
      const data=JSON.parse(readFileSync(artifacts.data));
      assert.deepEqual(data.categories,['a','b']);
      assert.deepEqual(data.values,[[3,4]]);
      assert.ok(readFileSync(artifacts.html,'utf8').includes(readFileSync(artifacts.javascript,'utf8')));
      assert.equal((await rpc(name,spec)).report.sha256,receipt.report.sha256);
      assert.ok((await rpc(name,{...spec,data:{categories:['X'],series:[{name:'z',data:[1,2]}]}})).error);
      assert.ok((await rpc(name,{...spec,fileName:'../unsafe.html'})).error);
      const chart={chartType:'bar',x:'k',y:['n']};
      const second=await rpc('analysis_query',{sql:'SELECT k,n+1 AS v FROM a ORDER BY k',tables:{a:'stream'},resultPath:'output/result/second.json'});
      const draft=second.reportBinding.draft;
      assert.deepEqual(draft.sections.map(s=>s.tableRef),[result.resultTable,second.resultTable]);
      draft.sections[1].conclusion='First '+second.reportBinding.numericCell;
      const combined=await rpc(report,draft);
      assert.equal(combined.report?.charts,2,JSON.stringify(combined).slice(0,300));
      const broken=await rpc('analysis_query',{sql:'SELECT missing_field FROM a',tables:{a:'stream'}});
      assert.equal(JSON.parse(broken.error).reference?.topic,'Binder Error');
      for(let n=2;n<=3;n++){
        const other=await rpc('analysis_query',{sql:'SELECT n+'+n+' AS v FROM a',tables:{a:'stream'}});
        assert.ok(other.resultTable);
      }
      assert.equal((await rpc('status')).pastQueryReceipts.length,3);
      const repeated=await rpc('analysis_query',{sql:' SELECT k, n FROM a ORDER BY k ',tables:{a:'stream'},title:'Renamed',resultPath:'output/result/another.json'});
      assert.equal(repeated.computation,'reused',JSON.stringify(repeated).slice(0,250));
      assert.equal(repeated.resultRef.path,'output/result/another.json');
      assert.deepEqual(readFileSync(repeated.resultRef.path),readFileSync(result.resultRef.path));
      const arrays=await rpc('analysis_query',{sql:'SELECT k,n FROM a ORDER BY k',tables:{a:'stream'},
        resultFormat:'arrays',resultPath:'output/result/arrays.json'});
      assert.equal(arrays.computation,'reused');
      assert.ok(Array.isArray(arrays.preview[0]));
      const request={title:'Multi',summary:'Delta {{metric:gap}}',tableRef:result.resultTable,
        metrics:{gap:{field:'n',where:{k:'b'},minusWhere:{k:'a'},decimals:2}},sections:[
        {title:'A',conclusion:'Comparison',charts:[chart,{...chart,chartType:'line'}]},
        {title:'B',charts:[{...chart,chartType:'donut',tableRef:'stream'}]}
      ]};
      const multi=await rpc(report,request);
      assert.equal(multi.report?.charts,3,JSON.stringify(multi).slice(0,240));
      assert.equal(multi.report.browserSteps,undefined);
      assert.equal(multi.browserBatch.dashboardChecks,true);
      const html=readFileSync(multi.report.path,'utf8');
      assert.ok(html.includes('Delta 1.00'));
      if(process.argv.includes('--preview-report')){
        const {progressStore}=await import('../src/analysis-progress.mjs');
        const store=await progressStore('/tmp/state');
        const {applyReportChecks}=await import('../src/analysis-progress.mjs');
        const project={entrySha256:multi.report.sha256,viewport:'desktop',steps:[]};
        for(const custom of [{steps:[]},{dashboardChecks:false}]){
          const untouched={...project};
          applyReportChecks(untouched,custom,store);
          assert.deepEqual(untouched,project);
        }
        const other={...project,entrySha256:'0'.repeat(64)};
        applyReportChecks(other,{},store);
        assert.equal(other.dashboardChecks,undefined);
        assert.throws(()=>applyReportChecks(other,{dashboardChecks:true},store));
        applyReportChecks(project,{},store);
        assert.deepEqual(project.viewport,['desktop']);
        const steps=project.steps;
        assert.equal(steps.length,12);
        const path=multi.report.path;
        const rendered=JSON.parse(execFileSync(process.execPath,['/opt/runtime-os/coding-node/service/src/browser-preview.mjs'],{
          input:JSON.stringify({path,files:{[path]:html},viewport:project.viewport,steps}),timeout:30000
        }));
        assert.equal(rendered.status,'PASSED',JSON.stringify(rendered.reports?.map(r=>r.errors)??rendered.error));
        console.log('PASS expanded tables on desktop');
      }
      const models=JSON.parse(html.split('id="models">')[1].split('</script>')[0]);
      assert.deepEqual(models.map(m=>m.values),[[[3,4]],[[3,4]],[[3,4]]]);
      const update={base:multi.report.revision,changes:[
        {section:1,set:{conclusion:'Revised'}},{section:1,chart:1,set:{x:1,y:[2],chartType:'line'}}]};
      const changed=await rpc(report,update);
      assert.notEqual(changed.report.path,multi.report.path);
      assert.ok(readFileSync(changed.report.path,'utf8').includes('Revised'));
      assert.equal(readFileSync(multi.report.path,'utf8'),html);
      console.log('PASS multi report',multi.report.sections,multi.report.charts,multi.report.bytes,JSON.stringify(multi).length);
      const scalar=await rpc('analysis_query',{sql:'SELECT sum(n) AS total FROM a',tables:{a:'stream'}});
      const scalarDraft=scalar.reportBinding.draft;
      assert.deepEqual(scalarDraft.sections.at(-1),{tableRef:scalar.resultTable});
      const scalarOnly=await rpc(report,{...scalarDraft,sections:scalarDraft.sections.slice(-1)});
      assert.equal(scalarOnly.report?.charts,0);
      assert.ok(readFileSync(scalarOnly.report.path,'utf8').includes('total 7'));
      const columns={title:'Totals',columns:['total']};
      const typo=await rpc(report,{title:'Repair',sections:[{...columns,tableRef:'r_mem'}]});
      const recovery=JSON.parse(typo.error).recovery;
      assert.equal(recovery.results.at(-1).tableRef,scalar.resultTable);
      assert.ok((await rpc(report,recovery.draft)).report);
      const fixed=await rpc(report,{title:'Fixed',sections:[{...columns,tableRef:'result:'+scalar.resultTable},
        {...columns,tableRef:scalar.resultRef.path}]});
      assert.equal(fixed.report?.charts,2,JSON.stringify(fixed).slice(0,300));
      assert.equal(fixed.correctedRefs.length,2);
      writeFileSync(snapshot.path,'changed');
      assert.ok((await rpc(report,{title:'Stale',sections:[{...columns,tableRef:'result:'+scalar.resultTable}]})).error);
      assert.ok((await rpc(report,update)).error);
      assert.ok((await rpc(report,request)).error);
      assert.ok((await rpc(name,spec)).error);
      console.log('PASS: verified resultTable -> chart, repeat, invalid arrays, path and stale snapshot',JSON.stringify(spec).length,readFileSync(artifacts.javascript).length);
      continue;
    }
    if(!authorized||!enabled){
      for(const name of names)assert.ok((await rpc(name)).error);
      continue;
    }
    for(const name of names)assert.ok(tools.some(t=>t.name===name));
    const lookupDocs=(engine,query)=>rpc('analysis_get_api',{engine,query});
    const sqlDoc=await lookupDocs('duckdb','date_trunc');
    assert.equal(sqlDoc.api,'date_trunc',JSON.stringify(sqlDoc));
    assert.ok(sqlDoc.version && sqlDoc.signatures.length && sqlDoc.example);
    assert.equal((await lookupDocs('duckdb','DATE_TRUNC')).cached,true);
    const plDoc=await lookupDocs('polars','df.join');
    assert.equal(plDoc.api,'DataFrame.join',JSON.stringify(plDoc));
    assert.match(plDoc.signature,/on/);
    assert.equal((await lookupDocs('polars','Expr.str.strptime')).api,'Expr.str.strptime');
    assert.match((await lookupDocs('polars','ColumnNotFoundError')).example,/pl.lit/);
    assert.ok((await lookupDocs('duckdb','date_trun')).matches.includes('date_trunc'));
    for(const q of ['','../input','select 1;','x'.repeat(97)])assert.ok((await lookupDocs('duckdb',q)).error);
    assert.ok((await rpc('analysis_get_api',{engine:'polars',query:'join',path:'input'})).error);
    const guide=await rpc('analysis_search_docs',{query:'tableRef'});
    assert.equal(guide.matches[0].name,'read_table',JSON.stringify(guide));
    assert.match((await lookupDocs('analysis-sdk','read_table')).matches[0].signature,/ref/);
    const example=await rpc('analysis_get_examples',{engine:'analysis-sdk',query:'query'});
    assert.ok(example.matches[0].verified && example.matches[0].code.includes('sdk.query'));
    const fix=await rpc('analysis_search_error',{query:'polars.exceptions.ColumnNotFoundError: missing'});
    assert.match(fix.matches[0].documentation,/pl.lit/);
    assert.ok((await rpc('analysis_search_docs',{query:'query',operation:'get_api'})).error);
    console.log('PASS: offline docs',sqlDoc.version,plDoc.version);
    if(process.argv.includes('--docs-only')){
      if(authorized===true){
        const broken=await rpc('analysis_query',{sql:'SELECT missing FROM t1'});
        assert.ok(broken.error,JSON.stringify(broken));
        const hint=JSON.parse(broken.error).docs;
        assert.equal(hint?.query,'Binder Error',broken.error);
        assert.equal(hint.tool,'runtime_python_analysis_search_error');
        assert.match((await rpc('analysis_search_error',{engine:hint.engine,query:hint.query})).matches[0].documentation,/aliases/);
        const fixed=await rpc('analysis_query',{sql:'SELECT count(*) AS n FROM t1'});
        assert.ok(fixed.preview?.[0].n>0,JSON.stringify(fixed));
        const code="import polars as pl; df=pl.DataFrame({'n':[1]}); print(df.select(pl.when(pl.col('n')>0).then(VALUE).otherwise(pl.lit('no'))).item())";
        const bad=await rpc('execute',{source:code.replace('VALUE',"'yes'")});
        const docs=bad.diagnostic?.docs;
        assert.equal(docs?.query,'ColumnNotFoundError',JSON.stringify(bad));
        assert.match((await rpc('analysis_search_error',{engine:docs.engine,query:docs.query})).matches[0].documentation,/pl.lit/);
        const good=await rpc('execute',{source:code.replace('VALUE',"pl.lit('yes')")});
        assert.equal(good.stdout.trim(),'yes');
        console.log('PASS: error -> reference -> corrected query and script');
      }
      continue;
    }
    if(snapshots){
      assert.match(tools.find(t=>t.name==='analysis_query').description,/queryBindings/);
      const q={tables:bindings,sql:'SELECT sum(n*w) AS total FROM s1 JOIN s2 USING(k)'};
      const result=await rpc('analysis_query',q);
      assert.equal(Number(result.preview?.[0]?.total),6,JSON.stringify(result));
      assert.equal((await rpc('analysis_query',q)).computation,'reused');
      assert.ok((await rpc('analysis_query',{...q,tables:{...bindings,s2:'unmounted'}})).error);
      assert.match((await rpc('analysis_catalog')).sampleQuery,/SOURCE_INCOMPLETE/);
      const sample={...q,tables:{...bindings,s1:'partial'}};
      for(const computation of ['computed','reused']){
        const result=await rpc('analysis_query',sample);
        assert.equal(result.computation,computation,JSON.stringify(result));
        assert.equal(Number(result.preview[0].total),10);
        assert.equal(result.scratch,true);
        assert.equal(result.resultTable,undefined);
        assert.deepEqual(result.sampleScope.capturedRows,{s1:2});
        assert.match(result.sampleScope.warning,/SOURCE_INCOMPLETE/);
      }
      const restricted=await rpc('analysis_query',{...sample,resultPath:'output/result/bad.json',
        resultFormat:'arrays',reportPath:'output/report/bad.html'});
      assert.equal(restricted.scratch,true,JSON.stringify(restricted));
      assert.equal(Number(restricted.preview[0][0]),10);
      assert.match(restricted.sampleScope.delivery,/NOT_WRITTEN/);
      const content=(name,offset=0)=>rpc('files',{operation:'content',name,offset});
      assert.deepEqual((await content(restricted.resultRef.path)).sampleScope,restricted.sampleScope);
      if(authorized===true){
        const name=result.resultRef.path;
        const wide=await rpc('analysis_query',{tables:{s1:'source:a'},sql:"SELECT repeat('X',12223) AS value FROM s1 LIMIT 1"});
        assert.ok(wide.resultRef,JSON.stringify(wide));
        let page=await content(wide.resultRef.path),text=page.text;
        assert.equal(page.complete,false,JSON.stringify(page).slice(0,120));
        while(page.nextOffset){
          page=await content(wide.resultRef.path,page.nextOffset);
          text+=page.text;
        }
        assert.equal(JSON.parse(text)[0].value.length,12223);
        assert.equal(Number(JSON.parse((await content(name)).text)[0].total),6);
        writeFileSync('output/result/unregistered.json','[]');
        assert.ok((await content('output/result/unregistered.json')).error);
        assert.ok((await content('output/result/../result/unregistered.json')).error);
        writeFileSync(name,'[]');
        assert.match((await content(name)).error,/SCHEMA_MISMATCH/);
      }
      assert.match(restricted.resultRef.path,/^work\/analysis\/exploration\//);
      assert.ok(!existsSync('output/result/bad.json') && !existsSync('output/report/bad.html'));
      assert.ok((await rpc('analysis_query',{...sample,resultPath:'output/../bad.json'})).error);
      for(const full of [false,true]){
        const preview=await rpc('files',{operation:'content',name:'input/data/0/source-1.jsonl',full});
        assert.equal(preview.operation,'preview',JSON.stringify(preview));
        assert.equal(preview.complete,false);
        assert.ok(preview.fields.length);
      }
      const path='input/data/4/source-3.jsonl';
      const original=readFileSync(path);
      try{
        writeFileSync(path,'tampered');
        assert.match((await rpc('analysis_query',sample)).error,/Snapshot integrity mismatch/);
      }finally{writeFileSync(path,original);}
      console.log('PASS snapshot join, reuse, sample scope, delivery guard, tamper and unknown ref denial');
      continue;
    }
    if(largeExcel){
      const catalog=await rpc('analysis_catalog');
      const sheet=catalog.tables.find(t=>t.sheet==='third');
      assert.ok(sheet);
      for(const [fn,reader,total] of [['sum','excel_stream',51007],['count','parquet_scan',51002]]){
        const start=Date.now();
        const out=await rpc('analysis_query',{sql:`select ${fn}(n) as total from ${sheet.tableName}`});
        assert.equal(out.inputs?.[0]?.reader,reader,JSON.stringify(out).slice(0,300));
        assert.equal(out.inputs[0].cacheHit,reader==='parquet_scan');
        assert.equal(Number(out.preview[0].total),total);
        console.log('PASS',reader,total,Date.now()-start,'ms');
      }
      continue;
    }
    if(logical){
      const firstLook=tools.find(t=>t.name==='analysis_catalog').description;
      console.log('early aliases',firstLook.includes('Mounted aliases include'));
      const manifest=await rpc('files',{operation:'content',name:'input/data/0/data-supply-manifest.json'});
      assert.match(String(manifest.error),/analysis_catalog/);
      const lines=await rpc('files',{operation:'content',name:snapshot.path});
      assert.equal(lines.operation,'preview');
      assert.equal(lines.complete,false);
      const inventory=await rpc('files');
      const discovered=(await rpc()).find(t=>t.name==='analysis_catalog').description;
      assert.match(discovered,/Mounted aliases include .*_s1/);
      assert.ok(!discovered.includes('报表（核对） (1).xlsx'));
      assert.equal(inventory.tableIndex?.headerSamples.length,3,JSON.stringify(inventory).slice(-500));
      const catalog=await rpc('analysis_catalog');
      const sheets=catalog.tables.filter(t=>t.sheet);
      assert.equal(sheets.length,3);
      const book=await rpc('excel_inspect');
      assert.equal(book.indexReused,true,JSON.stringify(book).slice(-350));
      assert.deepEqual(inventory.tableIndex.headerSamples.map(t=>t.tableName),sheets.map(t=>t.tableName));
      assert.deepEqual(book.keyCoverage[0].right.matchedRowsPerKey,[2,2]);
      assert.deepEqual(book.headerSamples.map(s=>s.tableName),sheets.map(t=>t.tableName));
      const large=catalog.tables.find(t=>t.path.endsWith('/large.csv')).tableName;
      const grouped={sql:`SELECT n%4 AS bucket, count(DISTINCT n) AS unique_n FROM ${large} WHERE n < ? GROUP BY 1 ORDER BY 1`,parameters:[8]};
      const buckets=await rpc('analysis_explore',grouped);
      assert.equal(buckets.previewComplete,true,JSON.stringify(buckets));
      assert.equal(buckets.outerSelect.aggregates.unique_n,'count_distinct');
      assert.deepEqual(buckets.preview.map(r=>r.unique_n),[2,2,2,2]);
      const changedParameters=await rpc('analysis_explore',{...grouped,parameters:[9]});
      assert.equal(changedParameters.computation,'computed');
      assert.deepEqual(changedParameters.preview.map(r=>r.unique_n),[3,2,2,2]);
      writeFileSync(changedParameters.resultRef.path,'[]');
      const fresh=await rpc('analysis_query',{...grouped,parameters:[9]});
      assert.equal(fresh.computation,'computed',JSON.stringify(fresh));
      assert.deepEqual(fresh.preview,changedParameters.preview);
      const count=await rpc('analysis_explore',{sql:`SELECT count(*) AS n FROM ${large}`});
      assert.equal(count.preview[0].n,100000);
      const max=await rpc('analysis_explore',{sql:`SELECT max(n) AS hi FROM ${large}`});
      assert.equal(max.preview[0].hi,99999);
      assert.equal(max.inputs[0].cacheHit,true);
      const stream=catalog.tables.find(t=>t.path===snapshot.path);
      const source=sheets[2].tableName;
      const checked=await rpc('analysis_catalog',{relation:{
        left:source,right:stream.tableName,leftKeys:['k'],rightKeys:['k']}});
      assert.equal(checked.relation?.join.expectedJoinRows,2,JSON.stringify(checked));
      assert.equal(checked.relation.join.semanticConfirmed,false);
      assert.ok(catalog.sharedColumns.some(c=>c.column==='k'));
      const request={sql:`SELECT CAST(sum(a.n*b.n) AS BIGINT) AS total FROM ${source} a JOIN ${stream.tableName} b USING(k)`};
      const exploratory=await rpc('analysis_explore',request);
      const first=await rpc('analysis_query',request);
      assert.equal(first.reusedExploration,true,JSON.stringify(first));
      assert.notEqual(first.resultRef.path,exploratory.resultRef.path);
      assert.deepEqual(JSON.parse(readFileSync(first.resultRef.path)),exploratory.preview);
      assert.deepEqual(first.preview,[{total:25}],JSON.stringify(first));
      const formatted=await rpc('analysis_query',{sql:request.sql.replace('SELECT ', 'select  ').replace(' FROM ', '\nFROM ')});
      assert.equal(formatted.computation,'reused',JSON.stringify(formatted));
      assert.equal(formatted.resultRef.path,first.resultRef.path);
      const second=await rpc('analysis_query',request);
      assert.equal(second.computation,'reused',JSON.stringify(second));
      assert.match(first.resultTable,/^r_[0-9a-f]{20}$/,JSON.stringify(first));
      assert.equal(second.resultTable,first.resultTable);
      assert.equal(first._registry,undefined);
      for(const tool of ['files','excel_inspect']){
        const refreshed=await rpc(tool);
        assert.equal(refreshed.resultTables?.at(-1).resultTable,first.resultTable,JSON.stringify(refreshed).slice(-350));
        assert.ok(!JSON.stringify(refreshed.resultTables).includes('registration'));
      }
      const status=await rpc('status');
      assert.equal(status.pastQueryReceipts.at(-1).resultTable,first.resultTable);
      assert.ok(!JSON.stringify(status).includes('registration'));
      const refreshedCatalog=await rpc('analysis_catalog');
      const prior=refreshedCatalog.resultTables;
      assert.deepEqual(refreshedCatalog.completeResults.find(t=>t.resultTable===first.resultTable).values,[{total:25}]);
      assert.ok(prior.some(t=>t.tableName===first.resultTable));
      const pools=await rpc('execute',{source:`import polars as pl
from analysis_sdk.engine import query
print(pl.thread_pool_size(),query("SELECT current_setting('threads') AS n",tables={}).column(0)[0].as_py())`});
      assert.equal(pools.stdout?.trim(),'1 1',JSON.stringify(pools));
      const py=await rpc('execute',{source:`from analysis_sdk import tables
print(tables.scan("${first.resultTable}").select("total").collect().item())`});
      assert.equal(py.stdout?.trim(),'25',JSON.stringify(py));
      const follow=await rpc('analysis_explore',{sql:`select total+1 as next_value from ${first.resultTable}`});
      assert.deepEqual(follow.preview,[{next_value:26}],JSON.stringify(follow));
      assert.ok((await rpc('analysis_query',{sql:'SELECT * FROM t999'})).error);
      assert.equal(existsSync(count.resultRef.path),false,'expired scratch should be retired');
      assert.ok(existsSync(first.resultRef.path),'preserve delivery files');
      const manifestBytes=readFileSync('input/manifest.json');
      writeFileSync('input/manifest.json',manifestBytes);
      assert.ok((await rpc('analysis_catalog')).resultTables?.some(t=>t.tableName===first.resultTable),
        'revalidate identical snapshot after file identity changes');
      const changed=JSON.parse(manifestBytes);
      changed.files=changed.files.filter(f=>f.path!==snapshot.path);
      writeFileSync('input/manifest.json',JSON.stringify(changed));
      assert.equal((await rpc('status')).pastQueryReceipts?.length??0,0);
      writeFileSync('input/manifest.json',manifestBytes);
      writeFileSync(first.resultRef.path,'[]');
      assert.ok((await rpc('analysis_query',{sql:`select * from ${follow.resultTable}`})).error);
      writeFileSync(snapshot.path,'changed');
      assert.ok((await rpc('analysis_query',request)).error);
      console.log('PASS SQL to SQL/Python, discovery, cache, derived lineage and tamper denial');
      continue;
    }
    if(authorized==='text'){
      const fresh=await rpc('analysis_catalog');
      if(sectionProbe)assert.ok(fresh.tables.length>0);
      else assert.equal(fresh.queryExample.tool,'runtime_python_analysis_query');
      const q={tables:{t:'sample'},sql:'SELECT count(*) AS n FROM t'};
      assert.match(tools.find(t=>t.name==='analysis_query').description,/scratch/);
      const receipt=await rpc('analysis_query',q);
      assert.equal(receipt.scratch,true,JSON.stringify(receipt));
      assert.match(receipt.resultRef.path,/^work[/]analysis[/]exploration[/]/);
      assert.equal(receipt.preview[0].n,2);
      assert.match(receipt.outerSelect.aggregates.n,/^count/);
      if(sectionProbe){
        assert.match(tools.find(t=>t.name==='analysis_query').description,/reportMarkdown/);
        assert.ok(receipt.resultTable,JSON.stringify(receipt));
        const next=await rpc('analysis_query',{sql:'SELECT n FROM '+receipt.resultTable});
        assert.equal(next.scratch,true,JSON.stringify(next));
        assert.equal(next.preview[0].n,2);
        assert.equal(existsSync('output/result/'+receipt.resultRef.path.split('/').at(-1)),false);
        mkdirSync('output',{recursive:true});
        const message=JSON.stringify({id:1,method:'tools/call',params:{name:'section',arguments:{index:1,markdown:'Count '+next.preview[0].n,final:true}}});
        const response=execFileSync('python3',['-I','-B','/opt/runtime-os/coding-node/service/src/opencode-report.py'],{input:message+'\n'});
        assert.equal(JSON.parse(JSON.parse(response).result.content[0].text).published,true);
        assert.deepEqual((await import('node:fs')).readdirSync('output/result'),['result.json']);
        assert.deepEqual(JSON.parse(readFileSync('output/result/result.json')),{reportMarkdown:'Count 2'});
        console.log('PASS scratch query, derived SQL and single report publication');
        continue;
      }
      const explicit=await rpc('analysis_query',{...q,resultPath:'output/result/selected.json'});
      assert.equal(explicit.dashboardInputs.rowsFile,'output/result/selected.json');
      continue;
    }
    assert.ok((await rpc('analysis_catalog',{user:'other'})).error);
    const catalog=await rpc('analysis_catalog');
    assert.equal(catalog.datasets.length,2);
    // This session inherits the preceding text turn. The catalog must surface
    // the verified result instead of suggesting another count.
    assert.equal(catalog.queryExample,undefined);
    assert.ok(catalog.completeResults.some(item=>item.values?.[0]?.n===2));
    assert.ok(!catalog.tables.some(t=>t.path.includes('manifest')));
    assert.equal((await rpc('analysis_profile',{dataset:'sample'})).profile.rows,2);
    assert.ok((await rpc('analysis_profile',{all:true,dataset:'sample'})).error);
    assert.equal((await rpc('analysis_discover')).status,'SUCCEEDED');
    const restored=(await rpc('status')).pastQueryReceipts;
    assert.ok(restored.some(r=>r.preview?.[0]?.n===2 && r.outerSelect.aggregates.n.startsWith('count')));
    const q={tables:{x:'sample'},sql:'select n from x where n > ?',parameters:[3]};
    const a=await rpc('analysis_explore',q), b=await rpc('analysis_explore',q);
    assert.equal(a.rows,1,JSON.stringify(a));
    assert.equal(a.computation,'computed');
    assert.equal(b.computation,'reused',JSON.stringify(b));
    assert.deepEqual(a.resultRef,b.resultRef);
    assert.deepEqual(a.preview,b.preview);
    assert.equal(b.inputs,undefined);
    assert.equal((await rpc('status')).pastQueryReceipts.at(-1).previewComplete,true);
    assert.equal((await rpc('analysis_explore',{...q,parameters:[0]})).rows,2);
    writeFileSync(a.resultRef.path,'[]');
    assert.ok(!(await rpc('status')).pastQueryReceipts?.some(r=>r.resultRef.path===a.resultRef.path));
    const replaced=await rpc('analysis_explore',q);
    assert.equal(replaced.computation,'computed');
    assert.notEqual(replaced.resultRef.path,a.resultRef.path);
    const volatile={...q,sql:'select random() from x'};
    delete volatile.parameters;
    for(let i=0;i<2;i++)assert.equal((await rpc('analysis_explore',volatile)).computation,'computed');
    assert.ok(!existsSync('output/result/query.json'));
    for(const invalid of [{tables:{x:'other'}},{sql:'select 1;select 2'},{sql:"select * from read_csv('outside.csv')"},
        {sql:'select unknown from x'},{resultPath:'output/../private.json'},{maxRows:0},{tenant:'other'}])
      assert.ok((await rpc('analysis_query',{...q,...invalid})).error);
    const result=await rpc('analysis_query',{...q,reportPath:'output/report/report.md'});
    assert.equal(result.outputs.length,2);
    assert.deepEqual(JSON.parse(readFileSync(result.outputs[0].path)),[{n:4}]);
    const files=await rpc('files');
    assert.deepEqual(files.files.find(x=>x.path.endsWith('lookup.json')).outline.sharedFields,['k','weight']);
    const csv=files.files.find(x=>x.format==='CSV').tableRef;
    const parquet=files.files.find(x=>x.format==='PARQUET').tableRef;
    const book=await rpc('excel_inspect',{name:'报表（核对） (1).xlsx',headerRow:2});
    const excel=book.headerSamples[0].tableRef;
    const profile=await rpc('excel_profile',{name:'报表（核对） (1).xlsx',headerRow:2});
    assert.equal(profile.profiles[0].tableRef,excel);
    assert.deepEqual(book.keyCoverage,profile.keyCoverage);
    assert.deepEqual(profile.keyCoverage,[{column:'id',matchedLeftToRight:'one-to-many',
      join:{cardinality:'1:N',expectedJoinRows:2,uniqueNonblank:[true,false],matchesZeroOneMany:[[1,0,1],[1,2,0]],coverage:[0.5,0.666667],expansion:[1,0.666667],risk:'FANOUT',semanticConfirmed:false},
      left:{sheet:'Sheet',distinct:2,nonBlankRows:2,maxPerKey:1,matchedRowsPerKey:[1,1],unmatchedRows:1},
      right:{sheet:'more',distinct:2,nonBlankRows:3,maxPerKey:2,matchedRowsPerKey:[2,2],unmatchedRows:1}}]);
    for(const ref of [csv,parquet,excel])assert.match(ref,/^tbl:/);
    const stream=catalog.tables.find(t=>t.path===snapshot.path).tableRef;
    const lookup=files.files.find(t=>t.path.endsWith('/lookup.json')).tableRef;
    assert.match(stream,/^tbl:/);
    assert.match(lookup,/^tbl:/);
    assert.equal(book.queryExample.arguments.tables.t,excel);
    const preview=await rpc('files',{name:'source.jsonl'});
    assert.equal(preview.tableRef,stream);
    const tableName=catalog.tables.find(t=>t.tableRef===stream).tableName;
    assert.ok(tableName);
    assert.ok(preview.queryExample.arguments.sql.includes(' FROM '+tableName));
    const viaName=await rpc('analysis_query',{tables:{src:tableName},sql:'SELECT sum(n) AS s FROM src'});
    assert.equal(viaName.preview[0].s,'7');
    assert.match((await rpc('analysis_query',{tables:{src:stream},sql:'SELECT absent FROM src'})).error,/Input fields/);
    assert.match((await rpc('analysis_query',{sql:'SELECT * FROM '+stream})).error,/tableName/);
    assert.equal((await rpc('files',{name:'source.jsonl'})).tableRef,stream);
    const join={tables:{a:stream,b:lookup,c:excel},
      sql:'SELECT CAST(sum(c.n*b.weight) AS BIGINT) AS weighted FROM a JOIN b USING(k) JOIN c USING(n)'};
    const linked=await rpc('analysis_query',join);
    assert.ok(linked.resultRef,JSON.stringify(linked));
    assert.equal(linked.previewComplete,true);
    assert.deepEqual(linked.preview,[{weighted:18}]);
    for(const [expression,kind,hint] of [
      ["df.select(pl.col('x').min(),pl.col('x').max())",'DuplicateError',/alias/],
      ["df.select({'out':pl.col('x')})",'TypeError',/select\(\*\*/],
    ]){
      const failed=await rpc('execute',{source:"import polars as pl; df=pl.DataFrame({'x':[1,2]}); "+expression});
      assert.equal(failed.diagnostic?.kind,kind,failed.stderr);
      assert.match(failed.diagnostic.check,hint);
    }
    const branch="import polars as pl; df=pl.DataFrame({'n':[0,1]}); print(df.with_columns(pl.when(pl.col('n')>0).then(VALUE).otherwise(pl.lit('no')).alias('tag'))['tag'].to_list())";
    const bad=await rpc('execute',{source:branch.replace('VALUE',"'yes'")});
    assert.equal(bad.diagnostic?.kind,'ColumnNotFoundError',JSON.stringify(bad));
    assert.match(bad.diagnostic.check,/pl[.]lit/);
    assert.match(bad.stderr,/polars.exceptions.ColumnNotFoundError/);
    const fixed=await rpc('execute',{source:branch.replace('VALUE',"pl.lit('yes')")});
    assert.equal(fixed.stdout.trim(),"['no', 'yes']");
    const frame=await rpc('execute',{source:`from analysis_sdk import read_table, query
df=read_table(${JSON.stringify(excel)})
print(query("SELECT CAST(sum(n) AS BIGINT) AS total FROM t", tables={"t":df}).to_pylist()[0]["total"])`});
    assert.equal(frame.stdout.trim(),'7',frame.stderr);
    assert.deepEqual(JSON.parse(readFileSync(linked.resultRef.path)),[{weighted:18}]);
    const combined={tables:{a:csv,b:parquet,c:excel},sql:'select cast(sum(c.n) as bigint) as total from a join b using(n) join c using(n)'};
    const trial=await rpc('analysis_explore',combined);
    assert.equal(trial.rows,1,JSON.stringify(trial));
    const out=await rpc('analysis_query',combined);
    assert.equal(out.reusedExploration,true,JSON.stringify(out));
    assert.ok(out.inputs,JSON.stringify(out));
    assert.equal((await rpc('analysis_query',combined)).computation,'reused');
    assert.equal(out.inputs.filter(x=>x.cacheHit).length,3);
    assert.deepEqual(JSON.parse(readFileSync(out.dashboardInputs.rowsFile)),[{total:7}]);
    const typed=await rpc('analysis_query',{...combined,resultPath:'output/result/derived.parquet'});
    assert.equal(typed.resultFormat,'parquet',JSON.stringify(typed));
    assert.equal(typed.dashboardInputs,undefined);
    assert.equal(readFileSync(typed.resultRef.path).subarray(0,4).toString(),'PAR1');
    const arrays=await rpc('analysis_query',{...combined,resultFormat:'arrays'});
    assert.deepEqual(JSON.parse(readFileSync(arrays.resultRef.path)),[[7]]);
    assert.ok(!arrays.dashboardInputs);
    assert.ok((await rpc('analysis_query',{...combined,tables:{a:csv+'x'}})).error);
    writeFileSync(snapshot.path,'tampered');
    assert.equal((await rpc('status')).pastQueryReceipts,undefined);
    assert.ok((await rpc('analysis_query',join)).error);
    writeFileSync(f.path,'tampered');
    assert.ok((await rpc('analysis_query',combined)).error);
    assert.ok((await rpc('analysis_query',q)).error);
    assert.ok((await rpc('analysis_explore',q)).error);
    writeFileSync('input/manifest.json','{}');
    assert.ok((await rpc('analysis_profile',{dataset:'sample'})).error);
  } finally {proc.stdin.end();}
}
