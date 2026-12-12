import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir,mkdtemp,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {readStoppedArtifact,spoolStoppedArtifacts} from '../src/partial-archive-spool.mjs';

test('spooled legal artifact survives deletion of the original Worker directory',
 {skip:process.platform!=='linux'},async()=>{
 const root=await mkdtemp(join(tmpdir(),'stopped-stage-'));
 try{
  const workspace=join(root,'worker'),broker=join(root,'broker');
  await mkdir(join(workspace,'output/report'),{recursive:true});
  await mkdir(broker);
  const name='output/report/report.md';
  const data=Buffer.from('# Authorized result');
  const sha256=createHash('sha256').update(data).digest('hex');
  const artifact={path:name,size:data.length,sha256,type:'REPORT'};
  await writeFile(join(workspace,name),data);
  await spoolStoppedArtifacts(workspace,broker,[artifact]);
  await rm(workspace,{recursive:true});
  assert.deepEqual(await readStoppedArtifact(workspace,broker,artifact),data);
  await rm(join(broker,'stopped-artifacts',sha256+'.blob'));
  await assert.rejects(()=>readStoppedArtifact(workspace,broker,artifact),{status:410});
 }finally{await rm(root,{recursive:true,force:true});}
});
