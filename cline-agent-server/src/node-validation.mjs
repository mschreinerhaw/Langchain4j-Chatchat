import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {constants} from 'node:fs';
import {chown,mkdir,open,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {discoverContractDelivery} from './delivery-manifest.mjs';

const script=fileURLToPath(new URL('./node-validation.py',import.meta.url));
const sha256=bytes=>createHash('sha256').update(bytes).digest('hex');
export const nodeArtifactPaths=Object.freeze({'interpretation.v1':'output/interpretation_plan.json',
 'interpretation.v2':'output/interpretation_plan.json',
 'interpretation.v3':'output/interpretation_plan.json',
 'catalog-selection.v1':'output/catalog-selection.json','asset-selection.v1':'output/asset-discovery.json',
 'asset-search.v1':'output/asset-discovery.json','parameter-binding.v1':'output/template-parameters.json'});

// Follow neither the artifact nor its model-writable ancestors through a symlink.
export async function snapshotArtifact(workspace,artifactPath,limit=128*1024,includeBytes=true,requireUnlinked=false){
 const handles=[];
 try{
  const path=handle=>'/proc/self/fd/'+handle.fd;
  const flags=constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW;
  const root=await open(workspace,flags);handles.push(root);
  const parts=artifactPath.split('/');
  if(parts.some(part=>!part||part==='.'||part==='..'||part.includes('\\')))throw Error('Invalid snapshot path');
  const name=parts.pop();let parent=root;
  for(const part of parts){parent=await open(join(path(parent),part),flags);handles.push(parent);}
  const file=await open(join(path(parent),name),constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  handles.push(file);
  const stat=await file.stat();
  if(!stat.isFile()||stat.size>limit||requireUnlinked&&stat.nlink!==1)throw Object.assign(Error('Invalid artifact file'),{code:'INVALID_ARTIFACT_FILE'});
  const buffer=Buffer.alloc(Math.min(limit+1,64*1024));
  const hash=createHash('sha256'),chunks=[];
  let size=0;
  while(size<=limit){
   const {bytesRead}=await file.read(buffer,0,Math.min(buffer.length,limit+1-size),size);
   if(!bytesRead)break;
   const chunk=buffer.subarray(0,bytesRead);
   hash.update(chunk);
   if(includeBytes)chunks.push(Buffer.from(chunk));
   size+=bytesRead;
  }
  if(size>limit)throw Object.assign(Error('Artifact exceeds limit'),{code:'INVALID_ARTIFACT_FILE'});
  return {bytes:includeBytes?Buffer.concat(chunks,size):null,artifact:{path:artifactPath,type:'RESULT',size,sha256:hash.digest('hex')}};
 }finally{await Promise.allSettled(handles.reverse().map(handle=>handle.close()));}
}

export async function validateSnapshot(contractVersion,bytes,{python='python3',inputs={},artifacts,documents,rules,normalizeInterpretation=false}={}){
 return new Promise((resolve,reject)=>{
  const child=spawn(python,['-I',script],{stdio:['pipe','pipe','ignore'],timeout:5000,windowsHide:true});
  let size=0;const output=[];
  child.on('error',reject);
  child.stdout.on('data',chunk=>{
   size+=chunk.length;
   if(size>32*1024)child.kill();else output.push(chunk);
  });
  child.stdin.on('error',reject);
  child.on('close',code=>{
   if(code!==0||size>32*1024)return reject(Error('Trusted node validator failed'));
   try{resolve(JSON.parse(Buffer.concat(output).toString('utf8')));}catch(error){reject(error);}
  });
  // Keep the byte representation exact. Python rejects invalid UTF-8 before parsing.
  child.stdin.end(JSON.stringify({contractVersion,artifactBase64:bytes.toString('base64'),inputs,artifacts,documents,rules,normalizeInterpretation}));
 });
}

export async function frozenValidationInputs(workspace,files,contractVersion){
 if(['interpretation.v1','interpretation.v2','interpretation.v3'].includes(contractVersion))return {};
 const wanted=contractVersion==='data-analysis.v1'?/^(?:data-supply-manifest|result-schema)\.json$/
  :contractVersion==='asset-search.v1'?/^discovery-input\.json$/
  :/^(?:catalog-manifest|discovery-input|template-input|template-catalog(?:-\d+)?|asset-catalog-\d+)\.json$/;
 const result={};let total=0;
 for(const file of files??[]){
  if(!/^input\/data\/\d+\//.test(file.path)||!wanted.test(file.path.split('/').at(-1)))continue;
  const snapshot=await snapshotArtifact(workspace,file.path,contractVersion==='data-analysis.v1'?2*1024*1024:128*1024);
  if(snapshot.artifact.sha256!==file.sha256||snapshot.artifact.size!==file.size)throw Error('Frozen validation input changed');
  total+=snapshot.artifact.size;if(total>4*1024*1024)throw Error('Validation inputs exceed bound');
  result[file.path]=snapshot.bytes.toString('base64');
 }
 return result;
}

export async function snapshotAnalysis(workspace,rules,selection,selectReport){
 let files;
 try{files=await discoverContractDelivery(workspace,rules,selection,selectReport);}
 catch(error){
  if(error.code==='ARTIFACT_REQUIRED')throw error;
  throw Object.assign(Error('Candidate does not match signed delivery rules'),{code:'INVALID_ARTIFACT_FILE'});
 }
 const artifacts=[],documents={};let total=0,textBytes=0;
 for(const file of files){
  const text=file.type==='RESULT'||file.type==='REPORT';
  const snapshot=await snapshotArtifact(workspace,file.path,text?8*1024*1024:64*1024*1024,text);
  total+=snapshot.artifact.size;
  if(total>64*1024*1024)throw Object.assign(Error('Delivery inventory exceeds bounds'),{code:'INVALID_ARTIFACT_FILE'});
  artifacts.push({...snapshot.artifact,type:file.type});
  if(text){
   textBytes+=snapshot.artifact.size;
   if(textBytes>12*1024*1024)throw Object.assign(Error('Delivery text exceeds bounds'),{code:'INVALID_ARTIFACT_FILE'});
   documents[file.path]=snapshot.bytes.toString('base64');
  }
 }
 return {artifacts,documents};
}

export function nextValidationAttempt(previous,validation,artifact,maxRepairs,artifacts=artifact?[artifact]:[]){
 const fingerprint=sha256(JSON.stringify([artifacts.map(row=>[row.path,row.sha256]),validation.errors]));
 const attempt=(previous?.attempt??0)+1;
 const terminal=validation.valid?null:previous?.fingerprint===fingerprint?'STRUCTURE_REPAIR_NO_PROGRESS'
  :attempt>maxRepairs?'STRUCTURE_REPAIR_LIMIT':null;
 return {attempt,fingerprint,terminal,artifact,previousSha256:previous?.artifact?.sha256??null};
}

export function matchesNodeValidation(receipt,contract,manifest){
 if(!receipt?.valid||receipt.schemaVersion!=='native_node_validation.v1'||receipt.taskId!==contract.taskId
    ||receipt.sessionId!==contract.sessionId||receipt.contractVersion!==contract.nodeArtifactContract
    ||receipt.inputSnapshotVersion!==contract.deliveryBinding.inputSnapshotVersion||receipt.epoch!==manifest.epoch
    ||receipt.nativeSessionId!==manifest.sessionId||!Array.isArray(manifest.artifacts))return false;
 const expected=receipt.artifacts;
 return Array.isArray(expected)&&expected.length>0&&expected.length===manifest.artifacts.length&&expected.every((item,i)=>
  ['path','type','size','sha256'].every(key=>item[key]===manifest.artifacts[i][key]));
}

export async function restoreNodeDraft(workerRoot,previous,current,uid){
 const contract=current.contract, prior=previous?.contract;
 if(!prior||previous.stopProof?.allocationFenced!==true||previous.stopProof.running!==false||previous.delivery
    ||!['tenantId','userId','taskId','nodeArtifactContract'].every(key=>prior[key]===contract[key])
    ||!['runId','inputSnapshotVersion'].every(key=>prior.deliveryBinding[key]===contract.deliveryBinding[key]))return 0;
 const inventory=previous.nodeValidationAttempt?.response?.receipt?.artifacts??[];
 if(!inventory.length)return 0;
 // The new worker has not started. Read each candidate through pinned file
 // descriptors and check the prior trusted hash before installing any bytes.
 const files=[];let total=0;
 for(const artifact of inventory){
  if(!artifact.path.startsWith('output/')||artifact.path.split('/').some(part=>!part||part==='.'||part==='..'||part.includes('\\')))return 0;
  let bytes;
  try {
   bytes=inventory.length===1&&previous.nodeValidationCandidate
    ?Buffer.from(previous.nodeValidationCandidate,'base64')
    :(await snapshotArtifact(join(workerRoot,previous.workerId,'workspace'),artifact.path,64*1024*1024)).bytes;
  } catch(e) {
   if(e.code==='ENOENT'||e.code==='ENOTDIR'||e.code==='ELOOP')return 0;
   throw e;
  }
  total+=bytes.length;
  if(total>64*1024*1024||bytes.length!==artifact.size||sha256(bytes)!==artifact.sha256)return 0;
  files.push({path:artifact.path,bytes});
 }
 const workspace=join(workerRoot,current.workerId,'workspace');
 for(const file of files){
  const pieces=file.path.split('/');const name=pieces.pop();let directory=workspace;
  for(const piece of pieces){directory=join(directory,piece);await mkdir(directory,{recursive:true,mode:0o755});await chown(directory,uid,uid);}
  const target=join(directory,name);
  await writeFile(target,file.bytes,{flag:'wx',mode:0o600});
  await chown(target,uid,uid);
 }
 return files.length;
}
