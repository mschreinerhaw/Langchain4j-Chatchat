// Run inside a disposable worker with an empty /workspace.
import assert from 'node:assert/strict';
import {spawn,execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdirSync, writeFileSync} from 'node:fs';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';

process.chdir('/workspace');
mkdirSync('/tmp/state');
mkdirSync('input/data/0',{recursive:true});
const path='input/data/0/汇总.csv';
const contents='a,b\n1,2';
writeFileSync(path,contents);
writeFileSync('input/data/0/private.csv',contents);
const manifest=files=>writeFileSync('input/manifest.json',JSON.stringify({
  schemaVersion:'coding_node_input.v1',inputSnapshotVersion:'s1',files
}));
manifest([{path,size:Buffer.byteLength(contents),objectVersion:'v1',
  sha256:createHash('sha256').update(contents).digest('hex')}]);
let child=spawn(process.execPath,[fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url)),
  ...(process.argv.includes('--standalone')?['--mounted-files']:['--create-source','--dataset-profile','--progress-dir','/tmp/state'])],{stdio:['pipe','pipe','inherit']});
let lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
let id=0;
async function call(name,args={}) {
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/call',params:{name,arguments:args}})+'\n');
  const reply=JSON.parse((await lines.next()).value);
  assert.equal(reply.id,id);
  if(reply.result.isError)return {error:reply.result.content[0].text};
  return JSON.parse(reply.result.content[0].text);
}
const preview=name=>call('execute',{module:'analysis_sdk',args:['--preview',name]});
try {
  if(!process.argv.includes("--standalone")) assert.deepEqual((await call('status')).inputs.snapshots,[{path,bytes:contents.length}]);
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/list'})+'\n');
  const catalog=JSON.parse((await lines.next()).value).result.tools;
  assert.ok(!catalog.some(t=>t.name.startsWith('excel_')));
  const tool=catalog.find(t=>t.name==='files');
  assert.match(tool.description,/CSV x1/);
  assert.ok(!tool.description.includes(path));
  assert.equal((await call('files')).files[0].path,path);
  const first=await preview('汇总.csv');
  assert.equal(first.exitCode,0,first.stderr);
  const second=await preview(path);
  assert.equal(second.cached,true);
  assert.equal(first.stdout,second.stdout);
  const compact=await call('files',{name:path});
  assert.equal(compact.cached,true);
  assert.equal(compact.rows,undefined);
  const full=await call('files',{name:path,full:true});
  assert.deepEqual(full.rows,[[1,2]]);
  const size=value=>Buffer.byteLength(JSON.stringify(value));
  assert.ok(size(compact)<size(full));
  console.log('Full and repeated preview bytes',size(full),size(compact));
  if(process.argv.includes('--standalone')) {
    assert.deepEqual(catalog.map(t=>t.name),['execute','files']);
    mkdirSync('work',{recursive:true});
  } else {
    const script={path:'work/once.py',source:'print(1)'};
    assert.equal((await call('execute',script)).exitCode,0);
    const duplicate=await call('execute',script);
    assert.match(duplicate.error,/Identical script/);
    assert.equal(duplicate.executed,false);
    assert.equal(duplicate.code,'SCRIPT_ALREADY_EXISTS');
    assert.equal(duplicate.previousExecution.status,'succeeded');
    assert.equal(duplicate.previousExecution.stdout.trim(),'1');
    assert.equal(duplicate.outputsRevalidated,false);
    const changed=await call('execute',{...script,source:'print(2)'});
    assert.equal(changed.previousExecution,undefined);
    assert.match(changed.error,/already exists/);
    const failed={source:'raise ValueError()'};
    assert.equal((await call('execute',failed)).status,'FAILED');
    const retry=await call('execute',failed);
    assert.equal(retry.previousExecution.status,'failed');
    assert.equal(retry.executed,false);
  }
  writeFileSync(path,'a,b\n3,4');
  assert.match((await preview(path)).error,/SCHEMA_MISMATCH/);
  writeFileSync(path,contents);
  assert.equal((await preview(path)).exitCode,0);
  const marked=Buffer.from('\ufeff'+contents);
  writeFileSync(path,marked);
  const sha256=createHash('sha256').update(marked).digest('hex');
  manifest([{path,size:marked.length,sha256,objectVersion:'v2'}]);
  writeFileSync('work/bom.py',"raise KeyError('a')");
  const failure=await call('execute',{path:'work/bom.py'});
  assert.equal(failure.exitCode,1);
  assert.equal(failure.diagnostic.mountedInputBom.encoding,'utf-8-sig');
  assert.equal(failure.diagnostic.mountedInputBom.sha256Prefix,sha256.slice(0,16));
  const sample=await call('files',{name:path});
  assert.equal(sample.encoding,'utf-8-sig');
  assert.equal(sample.sha256Prefix,sha256.slice(0,16));
  writeFileSync(path,contents);
  const stale=await call('execute',{path:'work/bom.py'});
  assert.equal(stale.diagnostic.mountedInputBom,undefined);
  const other='input/data/0/second.csv';
  const data=Buffer.from('a,c\n2,4\n3,6');
  writeFileSync(other,data);
  const entry=(path,bytes)=>({path,size:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex'),objectVersion:'v3'});
  manifest([entry(path,Buffer.from(contents)),entry(other,data)]);
  assert.deepEqual((await call('files',{operation:'first',name:path})).firstRow,{a:1,b:2});
  assert.equal((await call('files',{operation:'stats',name:other})).fields.c.mean,5);
  const pair={name:path,operation:'compare',compareWith:other};
  assert.equal((await call('files',pair)).rowCountDelta,1);
  assert.equal((await call('files',pair)).cached,true);
  assert.equal((await call('files',{name:other,compareWith:path})).rowCountDelta,-1);
  manifest([entry(path,Buffer.from(contents))]);
  assert.match((await call('execute',{module:'analysis_sdk',args:['--compare',path,other]})).error,/DATASET_NOT_FOUND/);
  const old='input/data/1/selected-v1-of-2-created-2026-12-21T01-01-01Z/table.csv';
  const recent='input/data/0/selected-v2-of-2-created-2026-12-21T02-01-01Z/table.csv';
  for(const file of [old,recent])mkdirSync(file.slice(0,file.lastIndexOf('/')),{recursive:true});
  writeFileSync(old,contents);
  writeFileSync(recent,data);
  manifest([entry(recent,data),entry(old,Buffer.from(contents))]);
  const {comparison}=await call('files');
  assert.deepEqual(comparison,{operation:'compare'});
  const diff=await call('files',comparison);
  assert.equal(diff.left.path,old);
  assert.equal(diff.right.path,recent);
  assert.equal(diff.rowCountDelta,1);
  assert.equal(typeof diff.receiptId,'string');
  const index=await call('files',{operation:'recent'});
  assert.equal(index.receipts[0].receiptId,diff.receiptId);
  assert.equal(index.receipts[0].operation,'compare');
  assert.ok(!JSON.stringify(index).includes('firstRow'));
  const replay=await call('files',{receiptId:diff.receiptId});
  assert.equal(replay.cached,true);
  assert.deepEqual(replay.left,diff.left);
  if(!process.argv.includes('--standalone'))
    assert.deepEqual((await call('status')).fileReceipts,index.receipts);
  assert.match((await call('files',{operation:'stats'})).error,/INVALID_REQUEST/);
  const hit=await call('files',comparison);
  assert.equal(hit.cached,true);
  assert.equal(hit.left.firstRow,undefined);
  assert.deepEqual((await call('files',{...comparison,full:true})).left.firstRow,{a:1,b:2});
  manifest([entry(recent,data)]);
  assert.match((await call('files',{receiptId:diff.receiptId})).error,/RECEIPT_UNAVAILABLE/);
  assert.deepEqual((await call('files',{operation:'recent'})).receipts,[]);
  assert.match((await call('execute',{module:'analysis_sdk',args:['--compare-selected']})).error,/DISTINCT_FILES_REQUIRED/);
  const wide=Buffer.from(Array.from({length:24},(_,i)=>'c'+i).join(',')+'\n'+Array(24).fill('x'.repeat(100)).join(',')+'\n'+Array(24).fill('y'.repeat(100)).join(','));
  writeFileSync(other,wide);
  manifest([entry(other,wide)]);
  const large=await call('files',{name:other});
  assert.ok(size(large)>4096);
  assert.equal(large.rows.length,2);
  assert.equal(large.sha256,entry(other,wide).sha256);
  const doc='input/data/0/review.json';
  const md=recent.replace('table.csv','notes.md');
  const nested=Buffer.from(JSON.stringify({versions:[{text:'x'.repeat(2000)}],count:2}));
  const markdown=Buffer.from('# Test\nDetails');
  writeFileSync(doc,nested);
  writeFileSync(md,markdown);
  manifest([entry(doc,nested),entry(md,markdown)]);
  const catalogHit=await call('files',{operation:'recent'});
  assert.deepEqual(catalogHit.receipts,[]);
  assert.deepEqual(catalogHit.files[0].outline,{keyCount:2,keys:['versions','count']});
  assert.deepEqual(catalogHit.files[1].outline,{lines:2});
  assert.equal((await call('files')).cached,true);
  const request={operation:'content',name:doc};
  const documentResult=await call('files',request);
  assert.equal(documentResult.text,nested.toString());
  const short=await call('files',{...request,name:'review.json'});
  assert.equal(short.cached,true);
  assert.equal(short.complete,false);
  assert.ok(size(short)<size(documentResult)/3);
  console.log('content receipt bytes',size(documentResult),size(short));
  assert.equal((await call('files',{receiptId:short.receiptId})).text,documentResult.text);
  assert.equal((await call('files',{operation:'content',name:md})).text,markdown.toString());
  writeFileSync(doc,'{}');
  assert.match((await call('files',{receiptId:short.receiptId})).error,/RECEIPT_UNAVAILABLE/);
  assert.ok((await call('files',request)).error);
  const excel='input/data/0/report.xlsx';
  const book=execFileSync('python3',['-c',`import openpyxl, sys
b=openpyxl.Workbook()
b.active.append(["Cover"])
s=b.create_sheet("Rows")
s.append(["title"])
s.append(["id","amount"])
s.append(["001",7])
b.save(sys.stdout.buffer)`]);
  writeFileSync(excel,book);
  manifest([entry(excel,book)]);
  child.stdin.end();
  child=spawn(process.execPath,[fileURLToPath(new URL('../src/opencode-python.mjs',import.meta.url)),
    ...(process.argv.includes('--standalone')?['--mounted-files']:['--create-source','--dataset-profile','--progress-dir','/tmp/state'])],{stdio:['pipe','pipe','inherit']});
  lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:++id,method:'tools/list'})+'\n');
  const tools=(JSON.parse((await lines.next()).value)).result.tools;
  assert.deepEqual(tools.filter(t=>t.name.startsWith('excel_')).map(t=>t.name).sort(),['excel_inspect','excel_profile','excel_read','excel_search']);
  assert.ok(!JSON.stringify(tools).includes('report.xlsx'));
  const direct=await call('excel_inspect');
  assert.deepEqual(direct.sheets,['Sheet','Rows'],direct.error);
  const batch=await call('excel_profile',{headerRow:2});
  assert.equal(batch.profiles?.[1]?.nonEmptyRows,1,batch.error);
  assert.deepEqual(batch.profiles[1].headers,['id','amount']);
  assert.equal(batch.profiles[1].columnStats[1].sum,'7');
  assert.equal(batch.profiles[1].columnStats[0].missing,0);
  assert.equal((await call('excel_profile',{headerRow:2,sheet:''})).receiptId,batch.receiptId);
  assert.match((await call('files',{operation:'content',name:excel})).error,/INVALID_REQUEST/);
  assert.equal((await call('excel_profile',{headerRow:2})).cached,true);
  assert.match((await call('excel_profile',{allSheets:true,sheet:'Rows'})).error,/INVALID_REQUEST/);
  assert.match((await call('excel_profile',{name:'../private.xlsx'})).error,/DATASET_NOT_FOUND/);

  const range={sheet:'Rows',startRow:2,endRow:3,startColumn:2,endColumn:2};
  const cells=await call('excel_read',range);
  assert.deepEqual(cells.rows,[['amount'],[7]],cells.error);
  assert.equal((await call('excel_read',range)).receiptId,cells.receiptId);
  assert.match((await call('excel_read',{...range,endRow:1})).error,/INVALID_REQUEST/);
  const foundCell=await call('excel_search',{query:'AMou'});
  assert.deepEqual(foundCell.matches,[{sheet:'Rows',cell:'B2'}],foundCell.error);
  assert.deepEqual((await call('excel_search',{query:'Cover',sheet:'Rows'})).matches,[]);
  const inventory=await call('files',{name:excel,operation:'workbook'});
  assert.equal(inventory.cached,true);
  assert.equal(inventory.receiptId,direct.receiptId);
  const sheetArgs={name:excel,operation:'workbook',sheet:'Rows',headerRow:2};
  const stats=await call('files',sheetArgs);
  assert.equal(stats.columns[1].numeric.sum,'7');
  assert.equal((await call('excel_profile',{sheet:'Rows',headerRow:2})).receiptId,stats.receiptId);
  assert.equal((await call('files',sheetArgs)).cached,true);
  assert.equal((await call('files',{...sheetArgs,full:true})).columns[0].header,'id');
  assert.equal((await call('files',{...sheetArgs,sheet:'Sheet'})).cached,false);
  assert.match((await call('files',{...sheetArgs,headerRow:0})).error,/INVALID_REQUEST/);
  const inventoryPath='input/data/2/data-supply-manifest.json';
  const metadata=Buffer.from(JSON.stringify({schemaVersion:'native-data-supply-inventory.v1',datasets:[]}));
  mkdirSync('input/data/2',{recursive:true});
  writeFileSync(inventoryPath,metadata);
  manifest([entry(inventoryPath,metadata)]);
  const inventoryContent=await call('files',{name:inventoryPath,operation:'content'});
  assert.equal(inventoryContent.complete,true);
  assert.equal(inventoryContent.text,metadata.toString());
  manifest([]);
  assert.ok((await call('files',{name:inventoryPath,operation:'content'})).error);
  assert.match((await call('excel_inspect')).error,/DATASET_NOT_FOUND/);
  assert.match((await call('files',{receiptId:stats.receiptId})).error,/RECEIPT_UNAVAILABLE/);
  assert.match((await preview(path)).error,/DATASET_NOT_FOUND/);
  if(!process.argv.includes("--standalone")) assert.deepEqual((await call('status')).inputs.snapshots,[]);
  console.log('Preview reuse, file replacement and revocation passed');
} finally {
  child.stdin.end();
}
