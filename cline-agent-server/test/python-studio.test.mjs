import assert from 'node:assert/strict';
import {mkdir, mkdtemp, readFile, rm, symlink, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {initializePythonStudio, studioSourceDraft, writeStudioProposal} from '../src/python-studio.mjs';

test('Python Studio stages originals and bundles only changed native files', {skip:process.platform!=='linux'}, async t=>{
 const workspace=await mkdtemp(join(tmpdir(),'python-studio-test-'));
 t.after(()=>rm(workspace,{recursive:true,force:true}));
 const inventory=join(workspace,'input/data/1');
 for(const directory of [inventory,join(workspace,'work'),join(workspace,'output')])await mkdir(directory,{recursive:true});
 const originals=[{path:'src/main.py',content:'value = 1\n'},{path:'settings.py',content:'enabled = True\n'}];
 const originalBytes=JSON.stringify(originals);
 await writeFile(join(inventory,'studio-files.json'),originalBytes);
 const baseline=await initializePythonStudio(workspace,process.getuid());
 assert.deepEqual(await studioSourceDraft(workspace,baseline,'.py'),[]);
 await writeFile(join(workspace,'work/studio/src/main.py'),'value = 2\n');
 await writeFile(join(workspace,'work/studio/added.py'),'label = "新增"\n');
 const files=await studioSourceDraft(workspace,baseline,'.py');
 assert.deepEqual(files,[{path:'added.py',content:'label = "新增"\n'},{path:'src/main.py',content:'value = 2\n'}]);
 await writeStudioProposal(workspace,files,'Updated value','python');
 assert.deepEqual(JSON.parse(await readFile(join(workspace,'output/studio-proposal.json'),'utf8')),
  {schemaVersion:'python-studio.output.v1',files,notes:'Updated value'});
 assert.equal(await readFile(join(inventory,'studio-files.json'),'utf8'),originalBytes);
 await symlink(join(workspace,'work/studio/settings.py'),join(workspace,'work/studio/alias.py'));
 await assert.rejects(studioSourceDraft(workspace,baseline,'.py'),/Invalid Python Studio draft path/);
});

test('SQL Studio creates a notes-only proposal from a native metadata answer', {skip:process.platform!=='linux'}, async t=>{
 const workspace=await mkdtemp(join(tmpdir(),'sql-studio-test-'));
 t.after(()=>rm(workspace,{recursive:true,force:true}));
 await mkdir(join(workspace,'work','studio'),{recursive:true});
 await mkdir(join(workspace,'output'));
 const files=await studioSourceDraft(workspace,new Map(),'.sql');
 const notes='Metadata was collected for the authorized instance.\n'+'字段与来源核对\n'.repeat(700)+'未确认的来源表。';
 await writeStudioProposal(workspace,files,notes,'sql');
 const output=JSON.parse(await readFile(join(workspace,'output/studio-proposal.json'),'utf8'));
 assert.equal(output.schemaVersion,'sql-studio.output.v1');
 assert.deepEqual(output.files,[]);
 assert.equal(output.notes,notes);
});
