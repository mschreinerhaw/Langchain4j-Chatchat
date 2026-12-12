import {lstat,mkdir,mkdtemp,open,rename,rm,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {snapshotArtifact} from './node-validation.mjs';

const maxTotal=16*1024*1024;
function entry(file){
 if(!file||!Number.isSafeInteger(file.size)||file.size<1||file.size>4*1024*1024
    ||typeof file.sha256!=='string'||!/^[a-f0-9]{64}$/.test(file.sha256))throw Error('Invalid stopped artifact identity');
 return file.sha256+'.blob';
}
function verify(read,want){
 if(read.artifact.size!==want.size||read.artifact.sha256!==want.sha256)
  throw Object.assign(Error('Stopped artifact integrity differs'),{status:409});
 return read.bytes;
}

export async function spoolStoppedArtifacts(workspace,privateRoot,inventory){
 if(inventory.length>32||inventory.reduce((sum,file)=>sum+file.size,0)>maxTotal)
  throw Object.assign(Error('Stopped artifact inventory exceeds archive bounds'),{status:409});
 if(!(await lstat(privateRoot)).isDirectory())throw Error('Invalid private archive directory');
 const target=join(privateRoot,'stopped-artifacts');
 await mkdir(target,{recursive:true,mode:0o700});
 if(!(await lstat(target)).isDirectory())throw Error('Invalid private archive directory');
 for(const file of inventory){
  const name=entry(file);
  try{verify(await snapshotArtifact(target,name,file.size,true,true),file);continue;}
  catch(error){if(error.code!=='ENOENT')throw error;}
  const bytes=verify(await snapshotArtifact(workspace,file.path,file.size,true,true),file);
  const stage=await mkdtemp(join(target,'.stage-'));
  try{
   await writeFile(join(stage,name),bytes,{flag:'wx',mode:0o600,flush:true});
   await rename(join(stage,name),join(target,name));
   const record=await open(target,'r');
   try{await record.sync();}finally{await record.close();}
  }finally{await rm(stage,{recursive:true,force:true});}
 }
}

export async function readStoppedArtifact(workspace,privateRoot,file){
 const target=join(privateRoot,'stopped-artifacts');
 try{return verify(await snapshotArtifact(target,entry(file),file.size,true,true),file);}
 catch(error){
  if(error.code!=='ENOENT')throw error;
  try{return verify(await snapshotArtifact(workspace,file.path,file.size,true,true),file);}
  catch(unavailable){
   if(unavailable.code==='ENOENT')throw Object.assign(Error('The original artifact could not be recovered'),{status:410});
   throw unavailable;
  }
 }
}
