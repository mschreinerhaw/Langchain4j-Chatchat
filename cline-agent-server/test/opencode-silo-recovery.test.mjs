import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {test} from 'node:test';
import {validateSiloRecovery} from '../src/opencode-silo-recovery.mjs';

const sha=data=>createHash('sha256').update(data).digest('hex');
const origin='https://silo.example';
const generation=sha('generation');
const owner=sha('owner');
const parent='native-checkpoint-parent';
const database=Buffer.from('sqlite fixture');
const key='native-checkpoints/'+owner+'/'+generation+'/sqlite/0';
const contract={
 version:2,continueCodingSession:parent,
 s3:{origin,inputPrefix:'/private/tasks/input/',outputPrefix:'/private/tasks/output/',inputManifestSha256:sha('input')}
};
function fixture(change=()=>{}){
 const manifest={schemaVersion:1,generation,sessionId:parent,nativeSessionId:'ses_fixture',directories:[],files:[],
  database:{entry:{path:'',size:database.length,sha256:sha(database),executable:false},
   chunks:[{key,version:'version-1',sha256:sha(database),size:database.length}]}};
 change(manifest);
 const bytes=Buffer.from(JSON.stringify(manifest));
 return {grant:{...contract,siloRecoverySha256:sha(bytes)},recipe:{
  manifest:bytes.toString('base64'),urls:[origin+'/private/'+key+'?versionId=version-1']}};
}
const config={allowedOrigins:[origin]};
test('accepts only the signed manifest and the exact immutable Silo capability',()=>{
 const {grant,recipe}=fixture();
 const plan=validateSiloRecovery(recipe,grant,config);
 assert.equal(plan.db.path,'data/opencode/opencode.db');
 assert.equal(plan.db.parts[0].version,'version-1');
 assert.throws(()=>validateSiloRecovery({...recipe,manifest:recipe.manifest.slice(4)},grant,config),{status:409});
 assert.throws(()=>validateSiloRecovery({...recipe,urls:[recipe.urls[0].replace('version-1','version-2')]},grant,config),{status:409});
 assert.throws(()=>validateSiloRecovery({...recipe,urls:[recipe.urls[0].replace('silo.example','elsewhere.example')]},grant,config),{status:403});
 assert.throws(()=>validateSiloRecovery(recipe,{...grant,continueCodingSession:'native-other-task'},config),{status:409});
});
test('rejects input overlay, escaping paths and unauthorized object prefixes before transport',()=>{
 for(const path of ['../unsafe','input/data.csv','work/../elsewhere','work\\elsewhere']){
  const {grant,recipe}=fixture(m=>m.directories.push(path));
  assert.throws(()=>validateSiloRecovery(recipe,grant,config),{status:409});
 }
 const {grant,recipe}=fixture(m=>{m.database.chunks[0].key='private/'+key;});
 assert.throws(()=>validateSiloRecovery(recipe,grant,config),{status:409});
});
