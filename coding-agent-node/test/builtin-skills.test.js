import test from 'node:test';
import assert from 'node:assert/strict';
import { taskSkillPackages, imageSkillBytes } from '../src/skill-distribution.js';
test('legacy disable hints cannot remove authorized image packages or mutate metadata',()=>{
  const id='builtin:python-data-analysis';
  const packages=taskSkillPackages({builtinSkillPolicy:{disabledSkillIds:[id]}});
  assert.equal(packages.length,taskSkillPackages().length);
  const skill=packages.find(p=>p.card.id===id);
  assert.ok(skill);
  skill.card.name='mutated';
  assert.equal(taskSkillPackages().find(p=>p.card.id===id).card.name,'python-data-analysis');
});
test('delivery rejects duplicate source identities; SDK namespaces handle names',()=>{
  const dynamic={id:'dynamic',name:'python-data-analysis',version:'1'};
  assert.equal(taskSkillPackages({skills:{skills:[dynamic]}}).length,taskSkillPackages().length+1);
  assert.throws(()=>taskSkillPackages({skills:{skills:[dynamic,dynamic]}}),/Duplicate authorized/);
});

test('autonomous analysis stages optional Skills and scopes alternate reports to explicit selection',()=>{
  const ids=context=>taskSkillPackages(context).map(pkg=>pkg.card.id);
  const managed=ids({nativeTaskKind:'DATA_ANALYSIS',analysisFramework:true,skills:{skills:[
    {id:'agent-approved',name:'custom-report',version:'1'},
  ]}});
  assert.ok(managed.includes('builtin:analysis-framework'));
  assert.ok(managed.includes('agent-approved'));
  assert.ok(managed.includes('builtin:html-image-assets'));
  const manual=ids({nativeTaskKind:'DATA_ANALYSIS',analysisFramework:true,composableReport:true});
  for(const id of ['builtin:report-generation','builtin:runtime-report-delivery']){
    assert.ok(manual.includes(id));
    assert.ok(!managed.includes(id));
  }
});
test('image delivery rejects traversal and undeclared resource paths',()=>{
  const pkg=taskSkillPackages().find(p=>p.card.name==='python-data-analysis');
  assert.match(imageSkillBytes(pkg).toString(),/Native Cline tasks run Python/);
  for(const path of ['../catalog.json','scripts/run.py','/etc/passwd','references/../../secret','references%2fdata-methods.md'])
    assert.throws(()=>imageSkillBytes(pkg,path),/outside the delivery manifest/);
});

test('financial scene resources are image-owned and delivered through the existing manifest',()=>{
 const pkg=taskSkillPackages().find(p=>p.card.id==='builtin:financial-visualization');
 assert(pkg);assert.equal(pkg.card.version,'1.0.1');
 assert.match(imageSkillBytes(pkg).toString(),/financial-auto/);
 assert.match(imageSkillBytes(pkg,'references/style-guide.md').toString(),/#C62828/);
 assert.match(imageSkillBytes(pkg,'references/financial_style.py').toString(),/def change_color/);
 assert.throws(()=>imageSkillBytes(pkg,'references/private.py'),/outside the delivery manifest/);
});

test('ECharts resource delivery is discoverable with or without professional reports',()=>{
  for (const enabled of [false, true]) {
    const pkg = taskSkillPackages({professionalReports:{enabled}})
      .find(p => p.card.id === 'builtin:echarts-resource-delivery');
    assert(pkg);
    const instructions = imageSkillBytes(pkg).toString('utf8');
    assert.match(instructions, /Frontend Resource Hub/);
    assert.match(instructions, /standalone\.html/);
    assert.match(instructions, /delivery_manifest\.json/);
  }
});
