import {createHash,randomUUID} from 'node:crypto';
import {createReadStream,constants} from 'node:fs';
import {lstat,realpath,writeFile,rename,open,opendir,rm} from 'node:fs/promises';
import {join,resolve,relative,isAbsolute} from 'node:path';

export const interpretationPlanArtifact=Object.freeze({path:'output/interpretation_plan.json',type:'RESULT'});

export function deliveryPath(value){
 if(typeof value!=='string'||!value||value.length>768||value.includes('\\')||value.includes(':')||/[\x00-\x1f]/.test(value)||isAbsolute(value)||value.split('/').some(p=>!p||p==='.'||p==='..'))throw Error('Invalid delivery path');
 if(['input','logs','evidence','.git'].includes(value.split('/')[0])||value==='delivery_manifest.json')throw Error('Reserved delivery path');
 return value;
}
export async function fileDigest(file){const hash=createHash('sha256');let size=0;for await(const chunk of createReadStream(file)){hash.update(chunk);size+=chunk.length;}return {size,sha256:hash.digest('hex')};}
const artifactTypes=['SOURCE','REPORT','CHART','RESULT','TEST','AUXILIARY'];
const extensions=values=>Array.isArray(values)&&values.length>0&&values.length<=24
 &&new Set(values).size===values.length&&values.every(x=>typeof x==='string'&&/^[a-z0-9]{1,12}$/.test(x));
export function validDeliveryRules(rules){
 if(!Array.isArray(rules)||!rules.length||rules.length>artifactTypes.length)return false;
 const dirs=new Set(),types=new Set();
 return rules.every(rule=>{
  if(!rule||typeof rule!=='object'||Object.keys(rule).sort().join(',')!=='directory,formats,htmlCompanions,maxCount,minCount,type'
    ||typeof rule.directory!=='string'||(!/^output\/[a-z0-9][a-z0-9_-]{0,49}$/.test(rule.directory)
      &&!(rule.directory==='output'&&rules.length===1&&rule.type==='REPORT'))
    ||dirs.has(rule.directory)||!artifactTypes.includes(rule.type)||types.has(rule.type)||!extensions(rule.formats)
    ||!Number.isInteger(rule.minCount)||!Number.isInteger(rule.maxCount)||rule.minCount<1
    ||rule.minCount>rule.maxCount||rule.maxCount>1000)return false;
  const companions=rule.htmlCompanions;
  if(!companions||typeof companions!=='object'||Array.isArray(companions))return false;
  const used=new Set(rule.formats);
  for(const [type,formats] of Object.entries(companions)){
   const markdown = rule.formats.length === 1 && rule.formats[0] === 'md';
   if(rule.type!=='REPORT'||!(rule.formats.includes('html')||markdown)||!['CHART','AUXILIARY'].includes(type)
      ||markdown && (type!=='CHART'||!Array.isArray(formats)||formats.some(ext=>ext!=='png'))
      ||!extensions(formats)||formats.some(ext=>used.has(ext)))return false;
   for(const ext of formats)used.add(ext);
  }
  dirs.add(rule.directory);types.add(rule.type);
  return true;
 });
}
function legacyRules(mode){
 const visual=mode==='visual';
 return [
  {directory:'output/report',type:'REPORT',formats:visual?['html','md']:['md'],minCount:1,maxCount:1,
   htmlCompanions:visual?{CHART:['png','svg'],AUXILIARY:['css','js','json','csv','txt','jpg','jpeg','webp','gif','woff','woff2']}:{}},
  {directory:'output/result',type:'RESULT',formats:['json'],minCount:1,maxCount:1,htmlCompanions:{}}
 ];
}
export const deliveryRulesFor=contract=>contract.deliveryRules??(contract.analysisDelivery?legacyRules(contract.analysisDelivery):null);
export function confinedReportRules(contract){
 if(contract.openCodeOciShell!==true||contract.openCodeReportRecovery!==true)return null;
 const [report,result]=legacyRules('visual');
 if(contract.chartOutputMode!=='HTML_JS')report.htmlCompanions={CHART:['png']};
 return contract.openCodeReportResultRecovery===true?[report,result]:[report];
}
export const discoverAnalysisDelivery=(workspace,mode)=>discoverContractDelivery(workspace,legacyRules(mode));

export function signedArtifactType(path,rule){
 const ext=/\.([a-z0-9]+)$/i.exec(path)?.[1].toLowerCase();
 return rule.formats.includes(ext)?rule.type
  :Object.entries(rule.htmlCompanions).find(([,formats])=>formats.includes(ext))?.[0];
}

export async function selectContractPaths(workspace,rules,paths){
 if(!validDeliveryRules(rules))throw Error('Invalid host delivery rules');
 if(!Array.isArray(paths)||paths.length<1||paths.length>1000)throw Error('Select between 1 and 1000 paths');
 const root=await realpath(workspace),selected=new Map();
 let entries=0;
 async function visit(path,rule,explicit,depth=0){
  if(++entries>1000||depth>16)throw Error('Delivery inventory is too large');
  const full=join(root,deliveryPath(path));
  if(await realpath(full)!==full)throw Error('Symlink delivery denied');
  const stat=await lstat(full);
  if(stat.isSymbolicLink())throw Error('Symlink delivery denied');
  if(stat.isDirectory()){
   for await(const entry of await opendir(full))await visit(path+'/'+entry.name,rule,false,depth+1);
   return;
  }
  if(!stat.isFile())throw Error('Delivery requires regular files');
  const type=signedArtifactType(path,rule);
  if(type)selected.set(path,{path,type});
  else if(explicit)throw Error('Unsupported file format in '+rule.directory);
 }
 for(const path of paths){
  deliveryPath(path);
  const rule=rules.find(rule=>path===rule.directory||path.startsWith(rule.directory+'/'));
  if(!rule)throw Error('Selected artifact is outside the signed delivery directories');
  await visit(path,rule,true);
 }
 return [...selected.values()];
}

// Auto-discovered SDK snapshots may have a user-named copy. Keep all explicitly
// named files and leave the workspace and signed selection manifests untouched.
async function withoutDashboardAliases(root, files) {
 const generated = /^output\/dashboard-([a-f0-9]{16})\.html$/;
 if (!files.some(f => generated.test(f.path))) return files;
 const html = files.filter(f => f.type==='REPORT' && /\.html$/i.test(f.path));
 if (html.length < 2) return files;
 const sizes = new Map();
 for (const file of html) {
  const {size} = await lstat(join(root,file.path));
  if (size>2097152) continue;
  if (!sizes.has(size)) sizes.set(size,[]);
  sizes.get(size).push(file);
 }
 const aliases=new Set();
 for (const group of sizes.values()) {
  if (!group.some(f=>generated.test(f.path)) || group.every(f=>generated.test(f.path))) continue;
  const entries=await hashDeliveryArtifacts(root,group);
  const named=new Set(entries.filter(f=>!generated.test(f.path)).map(f=>f.sha256));
  for (const {path,sha256} of entries) {
   const match=generated.exec(path);
   if(match && sha256.startsWith(match[1]) && named.has(sha256)) aliases.add(path);
  }
 }
 return files.filter(f=>!aliases.has(f.path));
}

export async function discoverContractDelivery(workspace,rules,selectionOverride,selectReport=false){
 if(!validDeliveryRules(rules))throw Error('Invalid host delivery rules');
 const root=await realpath(workspace),files=[];
 const byExtension=rules.length===1&&rules[0].directory==='output';
 let selection=selectionOverride;
 if(byExtension)selection=undefined;
 else if(selection===undefined && !selectReport){
  try{selection=await readDeliverySelection(root);}
  catch(error){if(error.code!=='ENOENT')throw error;}
 }
 if(selection?.some(item=>!rules.some(rule=>item.path.startsWith(rule.directory+'/'))))
  throw Error('Selected artifact is outside the signed delivery directories');
 const modified=new Map();
 let entries=0;
 async function scan(path,rule,inventory,depth){
  if(++entries>1000||depth>16)throw Error('Delivery inventory is too large');
  const full=join(root,deliveryPath(path)),stat=await lstat(full);
  if(stat.isSymbolicLink())throw Error('Symlink delivery denied');
  if(stat.isDirectory()){
   for await(const entry of await opendir(full)){
    if(byExtension&&(entry.name.startsWith('.')||/^(?:input|logs|evidence|work|node_modules|__pycache__|secrets|credentials|delivery_manifest\.json)$/i.test(entry.name)))continue;
    await scan(path+'/'+entry.name,rule,inventory,depth+1);
   }
   return;
  }
  if(byExtension&&(!signedArtifactType(path,rule)||!stat.size))return;
  if(!stat.isFile()||!stat.size||stat.nlink!==1)throw Error('Delivery requires nonempty unlinked regular files');
  if(selectReport)modified.set(path,stat.mtimeMs);
  if(!selectReport||rule.type!=='REPORT'||signedArtifactType(path,rule))inventoryFile(path,rule,inventory);
 }
 function inventoryFile(path,rule,inventory,selectedType){
  const type=signedArtifactType(path,rule);
  if(!type)throw Error('Unsupported file format in '+rule.directory);
  if(selectedType!==undefined&&type!==selectedType)throw Error('Selected artifact does not match its signed type');
  (type===rule.type?inventory.primary:inventory.companions).push({path,type});
 }
 async function selectFile(item,rule,inventory){
  const segments=item.path.slice(rule.directory.length+1).split('/');
  if(segments.length>16)throw Error('Delivery inventory is too large');
  let current=join(root,rule.directory);
  for(const [index,segment] of segments.entries()){
   current=join(current,segment);
   const stat=await lstat(current);
   if(stat.isSymbolicLink())throw Error('Symlink delivery denied');
   if(index===segments.length-1){
    if(!stat.isFile()||!stat.size||stat.nlink!==1)throw Error('Delivery requires nonempty unlinked regular files');
    if(selectReport)modified.set(item.path,stat.mtimeMs);
   }else if(!stat.isDirectory())throw Error('Expected a regular directory in the selected artifact path');
  }
  inventoryFile(item.path,rule,inventory,item.type);
 }
 const output=await lstat(join(root,'output')).catch(error=>{
  if(error.code==='ENOENT')throw Error('Expected a delivery output directory');
  throw error;
 });
 if(!output.isDirectory()||output.isSymbolicLink())throw Error('Delivery output must be a regular directory');
 for(const rule of rules){
  const path=rule.directory;
  const info=await lstat(join(root,path)).catch(error=>{if(error.code==='ENOENT')return null;throw error;});
  if(!info)throw missingDeliverable(rule);
  if(!info.isDirectory()||info.isSymbolicLink())throw Error('Expected a delivery directory at '+path);
  const inventory={primary:[],companions:[]};
  if(selection){
   for(const item of selection.filter(item=>item.path.startsWith(path+'/')))await selectFile(item,rule,inventory);
  }else await scan(path,rule,inventory,0);
  if(byExtension){
   const discovered=[...inventory.primary,...inventory.companions];
   if(discovered.length<rule.minCount||discovered.length>rule.maxCount)
    throw Object.assign(Error('Write at least one supported delivery file under output/.'),{code:'ARTIFACT_REQUIRED',artifactPath:'output'});
   const unique = rule.minCount===1 ? await withoutDashboardAliases(root,discovered) : discovered;
   files.push(...unique);
   continue;
  }
  if(inventory.primary.length===0)throw missingDeliverable(rule);
  if(selectReport && rule.type==='REPORT' && rule.maxCount===1){
   const rank=({path})=>path.toLowerCase().endsWith('.html')?0:1;
   inventory.primary.sort((a,b)=>rank(a)-rank(b)||modified.get(b.path)-modified.get(a.path)||(a.path<b.path?-1:a.path>b.path?1:0));
   const extras=inventory.primary.splice(1);
   files.push(...extras.map(item=>({...item,type:'AUXILIARY'})));
   // Keep the other format's legal companions available as originals.
   if(inventory.primary[0].path.toLowerCase().endsWith('.md')){
    for(const item of inventory.companions)
     if(item.type!=='CHART'||!/\.png$/i.test(item.path))files.push({...item,type:'AUXILIARY'});
    inventory.companions=inventory.companions.filter(item=>item.type==='CHART'&&/\.png$/i.test(item.path));
   }
  }
  if(inventory.primary.length<rule.minCount||inventory.primary.length>rule.maxCount)
   throw Error(rule.minCount===1&&rule.maxCount===1?'Deliver exactly one '+rule.type+' file in '+path+'/'
    :'Deliver '+rule.minCount+' to '+rule.maxCount+' '+rule.type+' files in '+path+'/');
  if(inventory.companions.length && !inventory.primary.some(a=>/\.html$/i.test(a.path))){
   const markdownWithPng=inventory.primary.some(a=>/\.md$/i.test(a.path))
    &&inventory.companions.every(a=>a.type==='CHART'&&/\.png$/i.test(a.path));
   if(!markdownWithPng)throw Error('Markdown reports support PNG chart companions only');
  }
  files.push(...inventory.primary,...inventory.companions);
 }
 files.sort((a,b)=>a.path<b.path?-1:a.path>b.path?1:0);
 // Silo registers in manifest order. Keep the latest revision last within
 // each format without changing other files' slots or the signed wire schema.
 if(selectReport){
  for(const suffix of ['.html','.md','.json']){
   const slots=[];
   files.forEach((file,i)=>{if(file.path.toLowerCase().endsWith(suffix))slots.push(i);});
   const versions=slots.map(i=>files[i]).sort((a,b)=>modified.get(a.path)-modified.get(b.path)
     ||(a.path<b.path?1:a.path>b.path?-1:0));
   slots.forEach((slot,i)=>{files[slot]=versions[i];});
  }
 }
 return files;
}
function missingDeliverable(rule){
 const required=rule.minCount===1&&rule.maxCount===1?`exactly one ${rule.type} file`:`${rule.minCount} to ${rule.maxCount} ${rule.type} files`;
 return Object.assign(Error(`Deliver ${required} (${rule.formats.join(', ')}) in ${rule.directory}/ before validating.`),
  {code:'ARTIFACT_REQUIRED',artifactPath:rule.directory});
}
export async function readDeliverySelection(workspace){
 const root=await realpath(workspace),file=join(root,'delivery_manifest.json'),limit=512*1024;
 const stat=await lstat(file);if(!stat.isFile()||stat.isSymbolicLink()||stat.size>limit)throw Error('Delivery selection must be a regular JSON file of at most 512 KiB');
 const handle=await open(file,constants.O_RDONLY|constants.O_NOFOLLOW);let raw;
 try{
  const buffer=Buffer.alloc(limit+1);let used=0;
  while(used<buffer.length){const {bytesRead}=await handle.read(buffer,used,buffer.length-used,used);if(!bytesRead)break;used+=bytesRead;}
  if(used>limit)throw Error('Delivery selection exceeds 512 KiB');raw=buffer.subarray(0,used);
 }finally{await handle.close();}
 const selectionSha256=createHash('sha256').update(raw).digest('hex');
 try{
  const proposal=JSON.parse(raw.toString('utf8'));
  if(!['coding_node_delivery_selection.v1','coding_node_delivery.v1'].includes(proposal?.schemaVersion))throw Error('Expected coding_node_delivery_selection.v1 in delivery_manifest.json');
  if(!Array.isArray(proposal.artifacts)||!proposal.artifacts.length||proposal.artifacts.length>1000)throw Error('Declare between 1 and 1000 delivery artifacts');
  const seen=new Set();return proposal.artifacts.map((item,index)=>{
   const path=deliveryPath(item?.path);if(seen.has(path))throw Error('Duplicate delivery path');seen.add(path);
   if(!['SOURCE','REPORT','CHART','RESULT','TEST','AUXILIARY'].includes(item.type))
    throw Error(`Invalid business artifact type at delivery_manifest.json artifacts[${index}].type. Use uppercase SOURCE, REPORT, CHART, RESULT, TEST or AUXILIARY. Keep the selection manifest out of artifacts.`);
   // The declaration selects paths/types only. Host bindings, real hashes and
   // completion receipts are ALWAYS recomputed by buildDeliveryManifest.
   return {path,type:item.type};
  });
 }catch(error){error.selectionSha256=selectionSha256;throw error;}
}
export async function hashDeliveryArtifacts(workspace,files){
 try{
 const root=await realpath(workspace),seen=new Set(),artifacts=[];
 if(!Array.isArray(files)||files.length===0||files.length>1000)throw Error('Declare delivery files');
 for(const item of files){
  const path=deliveryPath(item.path);
  if(seen.has(path))throw Error('Duplicate delivery path');seen.add(path);
  if(!['SOURCE','REPORT','CHART','RESULT','TEST','AUXILIARY'].includes(item.type))throw Error('Invalid business artifact type');
  let candidate=root;
  for(const part of path.split('/')){candidate=join(candidate,part);if((await lstat(candidate)).isSymbolicLink())throw Error('Symlink delivery denied');}
  const actual=await realpath(candidate),rel=relative(root,actual);
  if(rel.startsWith('..')||isAbsolute(rel)||!(await lstat(actual)).isFile())throw Error('Delivery file outside workspace');
  const before=await lstat(actual),digest=await fileDigest(actual),after=await lstat(actual);
  if(before.size!==after.size||before.mtimeMs!==after.mtimeMs||before.ino!==after.ino||digest.size!==after.size)throw Error('Delivery changed during hashing');
  artifacts.push({path,type:item.type,...digest});
 }
 return artifacts;
 }catch(error){error.deliveryContentError=true;throw error;}
}
export async function buildDeliveryManifest({workspace,binding,session,files}){
 for(const key of ['taskId','runId','tenantId','inputSnapshotVersion','deliveryVersion'])if(typeof binding?.[key]!=='string'||!binding[key])throw Error('Missing trusted delivery binding: '+key);
 if(!['turn_completed','sealed'].includes(session.status))throw Error('Native turn has not completed');
 const artifacts=await hashDeliveryArtifacts(workspace,files);
 const receipts=[];
 for(const event of (session.journal.readAfter?.()??session.journal.events))
  if(event.epoch===session.epoch&&(!session.taskId||event.taskId===session.taskId)&&['tool.completed','tool.failed','turn.completed'].includes(event.eventType))
   receipts.push({eventId:event.eventId,eventType:event.eventType,sessionId:session.id,epoch:event.epoch});
 if(!receipts.some(e=>e.eventType==='turn.completed'))throw Error('Missing native completion receipt');
 return {schemaVersion:'coding_node_delivery.v1',...Object.fromEntries(['taskId','runId','tenantId','inputSnapshotVersion','deliveryVersion'].map(k=>[k,binding[k]])),sessionId:session.id,epoch:session.epoch,executionStatus:'NATIVE_TURN_COMPLETED',acceptanceStatus:'PENDING_RUNTIME_VALIDATION',artifacts,nativeReceipts:receipts};
}
export async function writeDeliveryManifest(workspace,manifest){
 const root=await realpath(workspace),path=join(root,'delivery_manifest.json'),temp=join(root,'.delivery-manifest-'+randomUUID()+'.tmp');
 try{
  await writeFile(temp,JSON.stringify(manifest,null,2),{flag:'wx',mode:0o600,flush:true});
  await rename(temp,path);
  if(process.platform!=='win32'){
   const dir=await open(root,'r');
   try{await dir.sync();}finally{await dir.close();}
  }
 }finally{await rm(temp,{force:true});}
 return manifest;
}
