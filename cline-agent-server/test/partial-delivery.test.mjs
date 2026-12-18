import assert from 'node:assert/strict';
import {mkdir,mkdtemp,rm,symlink,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {crc32,deflateSync} from 'node:zlib';
import {partialDelivery,partialDeliveryPolicy} from '../src/partial-delivery.mjs';

test('visual OpenCode recovery has a separate, limited footprint from formal delivery',()=>{
 const generic={nativeTaskKind:'GENERIC',engineType:'OPENCODE',chartOutputMode:'MARKDOWN_PNG'};
 assert.equal(partialDeliveryPolicy(generic).types,undefined);
 const policy=partialDeliveryPolicy({...generic,openCodeReportRecovery:true});
 assert.deepEqual(policy.types,['REPORT','CHART','RESULT']);
 assert.deepEqual(policy.rules.map(rule=>rule.directory),['output']);
 assert.deepEqual(policy.rules[0].htmlCompanions,{CHART:['png'],RESULT:['json']});
 const text=partialDeliveryPolicy({nativeTaskKind:'GENERIC',engineType:'OPENCODE',nativeAnalysisText:true});
 assert.deepEqual(text.types,policy.types);
 assert.deepEqual(text.rules[0].htmlCompanions.RESULT,['json','txt']);
 const results=partialDeliveryPolicy({...generic,openCodeReportRecovery:true,openCodeReportResultRecovery:true});
 assert.deepEqual(results.types,['REPORT','CHART','RESULT']);
 assert.deepEqual(results,policy);
});

test('stage reads include authorized JSON and verified source only', {skip:process.platform!=='linux'}, async()=>{
 const root=await mkdtemp(join(tmpdir(),'stage-artifacts-'));
 try{
  await mkdir(join(root,'output/result'),{recursive:true});
  await mkdir(join(root,'src'));
  await writeFile(join(root,'output/result/report.json'),'{"count":3}');
  await writeFile(join(root,'output/result/unwritten.json'),'{"count":');
  await writeFile(join(root,'src/calculation.py'),'print(3)');
  const types=['RESULT','SOURCE'];
  const inventory=await partialDelivery(root,types,[],[],[],[],null,{preview:true,staging:true});
  assert.deepEqual(inventory.map(file=>file.path),['output/result/report.json']);
  const events=[
   {eventType:'tool.started',payload:{toolName:'write',toolCallId:'c1',input:{path:'/workspace/src/calculation.py',content:'print(3)'}}},
   {eventType:'tool.completed',payload:{toolName:'write',toolCallId:'c1'}}
  ];
  assert.deepEqual((await partialDelivery(root,types,[],[],events,[],null,{preview:true,staging:true}))
   .map(file=>file.path),['output/result/report.json','src/calculation.py']);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('signed stopped report inventory preserves both originals and rejects input copies', {skip:process.platform!=='linux'}, async()=>{
 const root=await mkdtemp(join(tmpdir(),'stopped-report-'));
 try{
  await mkdir(join(root,'output/report'),{recursive:true});
  await writeFile(join(root,'output/report/report.md'),'# Valid Markdown');
  await writeFile(join(root,'output/report/report.html'),'<p>Valid HTML</p>');
  await writeFile(join(root,'output/report/empty.md'),'');
  await symlink('report.md',join(root,'output/report/link.md'));
  const rules=[{directory:'output/report',type:'REPORT',formats:['md','html'],htmlCompanions:{}}];
  const found=await partialDelivery(root,['REPORT'],[],[],[],[],rules);
  assert.deepEqual(found.map(a=>a.path),['output/report/report.html','output/report/report.md']);
  const recovered=await partialDelivery(root,['REPORT'],[],[found[0].sha256],[],[],rules);
  assert.deepEqual(recovered.map(a=>a.path),['output/report/report.md']);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('live preview exposes each completed file independently and excludes invalid or copied files', {skip:process.platform!=='linux'}, async()=>{
 const root=await mkdtemp(join(tmpdir(),'live-report-'));
 try{
  await mkdir(join(root,'output/report/charts'),{recursive:true});
  await mkdir(join(root,'input'));
  const chunk=(type, data)=>{
   const payload=Buffer.concat([Buffer.from(type),data]);
   const result=Buffer.alloc(payload.length+8);
   result.writeUInt32BE(data.length);
   payload.copy(result,4);
   result.writeUInt32BE(crc32(payload),result.length-4);
   return result;
  };
  const chart=Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]),
   chunk('IHDR',Buffer.from([0,0,0,1,0,0,0,1,8,0,0,0,0])),
   chunk('IDAT',deflateSync(Buffer.from([0,0]))),chunk('IEND',Buffer.alloc(0))]);
  await writeFile(join(root,'output/report/charts/partial.png'),chart.subarray(0,25));
  await writeFile(join(root,'input/private.md'),'# private');
  await symlink('../../input/private.md',join(root,'output/report/link.md'));
  await writeFile(join(root,'output/report/report.md'),'# first result');
  const rules=[{directory:'output/report',type:'REPORT',formats:['md','html'],htmlCompanions:{CHART:['png']}}];
  const preview=(baseline=[],inputs=[])=>partialDelivery(root,['REPORT','CHART'],baseline,inputs,[],[],rules,{preview:true});
  const first=await preview();
  assert.deepEqual(first.map(file=>file.path),['output/report/report.md']);
  assert.equal(Buffer.from(first[0].content,'base64').toString(),'# first result');
  await writeFile(join(root,'output/report/charts/partial.png'),chart);
  assert.deepEqual((await preview(first)).map(file=>file.path),['output/report/charts/partial.png']);
  const textPolicy=partialDeliveryPolicy({nativeTaskKind:'GENERIC',engineType:'OPENCODE',nativeAnalysisText:true});
  await writeFile(join(root,'output/any-name.json'),'{"rows": 1}');
  await writeFile(join(root,'output/notes.txt'),'verified text');
  await writeFile(join(root,'output/binary.txt'),Buffer.from([0,1,2]));
  await writeFile(join(root,'output/invalid.txt'),Buffer.from([255]));
  const afterTextTurn=await partialDelivery(root,textPolicy.types,first,[],[],[],textPolicy.rules);
  assert.deepEqual(afterTextTurn.map(({path,type})=>[path,type]),[
   ['output/any-name.json','RESULT'],['output/notes.txt','RESULT'],['output/report/charts/partial.png','CHART']
  ]);
  await writeFile(join(root,'output/report/second.html'),'<p>second result</p>');
  await writeFile(join(root,'output/report/report.md'),'# revised result');
  assert.deepEqual((await preview(first)).map(file=>file.path),
   ['output/report/charts/partial.png','output/report/report.md','output/report/second.html']);
  const copied=(await preview()).find(file=>file.path.endsWith('report.md'));
  assert.deepEqual((await preview([],[copied.sha256])).map(file=>file.path),
   ['output/report/charts/partial.png','output/report/second.html']);
 }finally{await rm(root,{recursive:true,force:true});}
});

test('stopped inventory requires intact output and corroborated source', {skip:process.platform!=='linux'}, async () => {
 const root=await mkdtemp(join(tmpdir(),'native-partial-'));
 try {
  const source='print("already written")\n';
  await mkdir(join(root,'output/result'),{recursive:true});
  await mkdir(join(root,'output/chart'));
  await writeFile(join(root,'work.py'),source);
  await mkdir(join(root,'tests'));
  await writeFile(join(root,'tests/test_work.py'),'assert True\n');
  await writeFile(join(root,'tests/test_incomplete.py'),'assert (');
  await writeFile(join(root,'unfinished.py'),'print(');
  await writeFile(join(root,'output/result/valid.json'),'{"result":[1]}');
  await writeFile(join(root,'output/result/truncated.json'),'{"result":[');
  await writeFile(join(root,'output/chart/truncated.png'),Buffer.from([137,80,78,71,13,10,26,10]));
  await symlink('valid.json',join(root,'output/result/link.json'));
  const events=[
   {eventType:'tool.started',payload:{toolName:'write',toolCallId:'completed',input:{path:'/workspace/work.py',content:source}}},
   {eventType:'tool.completed',payload:{toolName:'write',toolCallId:'completed'}},
   {eventType:'tool.started',payload:{toolName:'write',toolCallId:'pending',input:{path:'unfinished.py',content:'print('}}},
   {eventType:'tool.started',payload:{toolName:'write',toolCallId:'test',input:{path:'/workspace/tests/test_work.py',content:'assert True\n'}}},
   {eventType:'tool.completed',payload:{toolName:'write',toolCallId:'test'}},
  ];
  const result=await partialDelivery(root,['SOURCE','RESULT','CHART'],[],[],events,[]);
  assert.deepEqual(result.map(({path,type})=>[path,type]),[
   ['output/result/valid.json','RESULT'],['tests/test_work.py','TEST'],['work.py','SOURCE'],
  ]);
  const unchanged=await partialDelivery(root,['SOURCE','RESULT','CHART'],result,[],events,[]);
  assert.deepEqual(unchanged,[]);
 } finally { await rm(root,{recursive:true,force:true}); }
});
