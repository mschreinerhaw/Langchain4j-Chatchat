import assert from 'node:assert/strict';
import {mkdir,mkdtemp,rm,symlink,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {partialDelivery} from '../src/partial-delivery.mjs';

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
