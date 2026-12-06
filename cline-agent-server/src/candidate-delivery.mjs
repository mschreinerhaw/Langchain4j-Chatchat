import {selectContractPaths,validDeliveryRules,writeDeliveryManifest} from './delivery-manifest.mjs';
import {snapshotAnalysis,validateSnapshot} from './node-validation.mjs';

const failure=(code)=>({status:'FAILED',codes:[code],artifactCount:0});
async function prepare(){
 let rules;
 try{rules=JSON.parse(process.env.CLINE_DELIVERY_RULES??'null');}catch{return failure('DELIVERY_RULES_UNAVAILABLE');}
 if(!validDeliveryRules(rules))return failure('DELIVERY_RULES_UNAVAILABLE');
 const workspace=process.cwd();
 const paths=process.argv.slice(2);
 let selection;
 try{selection=await selectContractPaths(workspace,rules,paths);}
 catch(error){return failure(error.code==='ENOENT'?'SELECTED_ARTIFACT_MISSING':'DELIVERY_SELECTION_INVALID');}
 let snapshot;
 try{snapshot=await snapshotAnalysis(workspace,rules,selection);}
 catch(error){return failure(error.code==='ARTIFACT_REQUIRED'?'ARTIFACT_REQUIRED':'INVALID_ARTIFACT_FILE');}
 let validation;
 try{validation=await validateSnapshot('data-analysis.v1',Buffer.alloc(0),snapshot);}
 catch{return failure('DELIVERY_VALIDATOR_UNAVAILABLE');}
 if(!validation.valid){
  const issues=validation.errors.filter(error=>['RESULT_SCHEMA_INVALID','INVALID_JSON'].includes(error.code))
   .slice(0,8).map(({code,path,message})=>({code,path,message}));
  return {status:'FAILED',codes:[...new Set(validation.errors.map(error=>error.code))],artifactCount:0,
   ...(issues.length?{issues}:{})};
 }
 try{
  await writeDeliveryManifest(workspace,{schemaVersion:'coding_node_delivery_selection.v1',artifacts:snapshot.artifacts});
 }catch{return failure('DELIVERY_MANIFEST_WRITE_FAILED');}
 return {status:'PASSED',codes:[],artifactCount:snapshot.artifacts.length};
}
const receipt=await prepare();
console.log(JSON.stringify(receipt));
process.exitCode=receipt.status==='PASSED'?0:1;
