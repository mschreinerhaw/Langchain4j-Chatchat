import {populationReader,snapshotMeaning,semanticView,bindRelationships,labelPage} from './opencode-analysis/snapshot-meaning.mjs';
export {semanticView,labelPage};
import {constants} from 'node:fs';
import {createHash} from 'node:crypto';
import {open, opendir, realpath, lstat, unlink} from 'node:fs/promises';
import {DatabaseSync} from 'node:sqlite';

const text = {type:'string'};
const names = {type:'array',items:text};
// Use the checks recorded for this exact HTML revision only.
export function applyReportChecks(project,args,progress){
  const implicit=args.dashboardChecks===undefined && args.steps===undefined;
  if(!implicit && args.dashboardChecks!==true)return;
  const checks=progress.checks(project.entrySha256,implicit);
  if(checks){
   project.steps=checks;
   project.dashboardChecks=true;
   if(implicit && args.viewport===undefined && args.viewports===undefined)project.viewport=['desktop'];
  }
}

export function browserBatch(path) {
  return {path,viewports:['desktop'],dashboardChecks:true};
}

export const dashboardTool = {
  name:'dashboard',
  description:'One call builds an offline HTML report with ECharts, CSS, filters, tabs and narrative sections. Supply title, x, charts:[{type:"bar",y:"amount"}] and rows or spread dashboardInputs from SQL/Python. All main fields displayed. Add independent charts and tables via sections. Pass returned browserBatch to runtime_browser_test once for desktop.',
  inputSchema:{type:'object',additionalProperties:false,required:['title','x','charts'],properties:{
    title:text,subtitle:text,summary:text,theme:{type:'string',enum:['professional','financial','dashboard','minimal','presentation','print']},
    fileName:{type:'string',maxLength:96,description:'Final .html filename without directories. Existing files never overwritten.'},
    rows:{type:'array',items:{type:'object',additionalProperties:true},maxItems:5000},
    rowsFile:text,rowsKey:{type:'string',description:'Top-level array key when rowsFile contains an object'},
    rowsSha256:{type:'string',description:'Optional exact file revision from status'},
    x:{type:'string',description:'Ordered axis field. Its range controls are automatic.'},
    filters:{...names,maxItems:8,description:'Dropdown grouping columns, independent of the x range. Include each grouping field in every row.'},
    charts:{type:'array',minItems:1,maxItems:12,items:{type:'object',additionalProperties:false,required:['type','y'],properties:{
      type:{type:'string',enum:['line','bar','area','stacked_bar','combo']},
      y:{oneOf:[text,names],description:'For dual axis combo use [bar field, line field]'},title:text}}},
    aggregates:{type:'array',maxItems:24,description:'Numeric cards ignoring nulls. Same field/op can appear in both scopes.',
      items:{type:'object',additionalProperties:false,required:['label','field','op','scope'],properties:{
        scope:{type:'string',enum:['all','visible'],description:'all = entire dataset unchanged. visible = responds to selection.'},
        label:text,field:text,op:{type:'string',enum:['sum','mean','min','max','count']},
        digits:{type:'integer',minimum:0,maximum:6},unit:text}}},
    metrics:{type:'array',maxItems:24,description:'Fixed literals supplied by caller. For calculated cards use aggregates.',
      items:{type:'object',additionalProperties:false,required:['label','value'],properties:{
      label:text,value:{oneOf:[text,{type:'number'}]},unit:text,format:{type:'string',enum:['percent'],description:'Numeric ratio'}}}},
    sections:{type:'array',maxItems:12,description:'After the linked dashboard: independent findings. Markdown, rows as a table, or rows with chart. Not filtered by the main controls.',
      items:{type:'object',additionalProperties:false,required:['title'],properties:{
        title:text,markdown:text,rows:{type:'array',maxItems:200,items:{type:'object',additionalProperties:true}},
        chart:{type:'object',additionalProperties:false,required:['type','x','y'],properties:{
          type:{type:'string',enum:['bar','line','area','pie','scatter']},x:text,y:text}}
      }}},
    tabs:{type:'boolean'},columns:{type:'integer',minimum:1,maximum:4}
  }}
};

export const statusTool = {
  name:'status',
  description:'Read task-local progress after compaction or interruption. Mounted snapshot paths and sizes, directory availability, existing work scripts, source revisions, Python execution receipts, report components and output files. Includes verified recent SQL summaries with result fields and small complete previews. No execution.',
  inputSchema:{type:'object',additionalProperties:false,properties:{}}
};

// Only column names and counts, never sample values. This is a discovery
// hint; the Python renderer validates the complete input before delivery.
function rowSets(data) {
  try {
    const value = JSON.parse(data.toString());
    const candidates = Array.isArray(value) ? [[undefined,value]] : Object.entries(value ?? {}).slice(0,32);
    const found = [];
    for (const [rowsKey,rows] of candidates) {
      if (rowsKey?.length>64 || !Array.isArray(rows) || !rows.length || rows.length>5000 ||
          !rows[0] || typeof rows[0]!=='object' || Array.isArray(rows[0])) continue;
      const keys=Object.keys(rows[0]);
      if (!keys.length || keys.length>64 || keys.some(k=>typeof rows[0][k]==='object' && rows[0][k]!==null)) continue;
      const columns=keys.filter(k=>k.length<=48).slice(0,12);
      found.push({rowsKey,count:rows.length,columns,...(columns.length<keys.length?{partial:true}:{})});
      if(found.length===2)break;
    }
    return found;
  } catch { return []; }
}

async function inspect(path, describe=false,metadataOnly=false,recipeDigest=null,preserveDecimals=false) {
  const file = '/workspace/' + path;
  if (await realpath(file) !== file) return;
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const info = await handle.stat();
    if (!info.isFile() || info.nlink !== 1 || await realpath('/proc/self/fd/'+handle.fd) !== file) return;
    const item = {path, bytes:info.size};
    if(metadataOnly && !path.endsWith('.html') && !path.endsWith('.png'))return item;
    if (info.size > 2097152 && !(metadataOnly && path.endsWith('.png'))) return item;
    const data = Buffer.alloc(metadataOnly && path.endsWith('.png')?Math.min(33,info.size):info.size);
    if ((await handle.read(data)).bytesRead !== data.length) return item;
    if(data.length===info.size)item.sha256 = createHash('sha256').update(data).digest('hex');
    if(recipeDigest && item.sha256===recipeDigest && data.length<=1048576)
      item.recipe=JSON.parse(data.toString('utf8'),preserveDecimals?
        (k,v,ctx)=>typeof v==='number'?ctx?.source:v:undefined);
    if (describe && path.endsWith('.json') && data.length<=1048576 && /^(work|output\/result)\//.test(path)) {
      const arrays=rowSets(data);
      if (arrays.length) item.arrays=arrays;
    }
    if (path.endsWith('.png') && data.length>=33 &&
        data.toString('hex',0,8)==='89504e470d0a1a0a' && data.readUInt32BE(8)===13 &&
        data.toString('ascii',12,16)==='IHDR'){
      item.pngHeader={width:data.readUInt32BE(16),height:data.readUInt32BE(20)};
    }
    if (path.endsWith('.py')) {
      // Source references are hints, never proof of execution.
      item.references = [...new Set(data.toString().match(/\b(?:analysis_sdk|dashboard|echarts_js|echarts_script|Report|metrics|tabs)\b/g))];
    } else if (path.endsWith('.html') && data.includes('id="echarts-license"')) {
      item.sdkMarkup = data.includes('class="board"') ? 'dashboard' : 'report';
    }
    return item;
  } finally { await handle.close(); }
}

// Only use the Java-mounted input inventory. Use file identities only within this task and mounted workspace.
async function identity(path) {
  const absolute='/workspace/'+path;
  if (!path.startsWith('input/') || path.length>512 || /[\\:\x00-\x1f]/.test(path)
      || path.split('/').some(part=>!part || part==='.' || part==='..')
      || await realpath(absolute)!==absolute) throw Error('Invalid snapshot path');
  const stat=await lstat(absolute,{bigint:true});
  if (!stat.isFile() || stat.nlink!==1n) throw Error('Invalid snapshot file');
  return [stat.dev,stat.ino,stat.size,stat.mtimeNs,stat.ctimeNs].join(':');
}

// Retire only SDK-generated scratch paths registered by the task, never delivery files.
async function retireScratch(old, current){
  const retained=new Set();
  for(const item of current){
    retained.add(item.resultRef.path);
    if(item.registration){
      retained.add('work/analysis/cache/'+item.registration.digest+'.parquet');
      for(const path of Object.keys(item.registration.outputs))retained.add(path);
    }
  }
  for(const item of old){
    const targets=[];
    if(item.kind==='TEMP' && /^work\/analysis\/exploration\/[a-f0-9]{32}\.json$/.test(item.resultRef.path))
      targets.push(item.resultRef);
    const digest=item.registration?.digest;
    if(/^[a-f0-9]{64}$/.test(digest))
      targets.push({path:'work/analysis/cache/'+digest+'.parquet',sha256:digest});
    for(const {path,sha256} of targets){
      if(retained.has(path) || !sha256)continue;
      const live=await inspect(path).catch(()=>null);
      if(live?.sha256===sha256)await unlink('/workspace/'+path).catch(()=>{});
    }
  }
}

// The progress database belongs to one task. Remounting can change inode numbers.
async function verifyRemount(scope){
  const {files}=await inventory();
  for(const file of files){
    if(!/^[a-f0-9]{64}$/.test(file.sha256))return false;
    const identityBefore=await identity(file.path);
    const handle=await open('/workspace/'+file.path,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
    try{
      if(await realpath('/proc/self/fd/'+handle.fd)!=='/workspace/'+file.path)return false;
      const stat=await handle.stat();
      if(!stat.isFile() || stat.size!==file.size)return false;
      const digest=createHash('sha256');
      for await(const chunk of handle.createReadStream({autoClose:false}))digest.update(chunk);
      if(digest.digest('hex')!==file.sha256 || identityBefore!==await identity(file.path))return false;
    }finally{await handle.close();}
  }
  return scope.before===await inventoryKey();
}

async function verifiedQueryScope(){
  const before=await inventoryKey();
  if(!before)return;
  const manifest=await open('/workspace/input/manifest.json',constants.O_RDONLY|constants.O_NOFOLLOW);
  try{
    const data=await manifest.readFile();
    if(data.length>1048576 || before!==await inventoryKey())return;
    const hash=createHash('sha256').update('query-scope-v2').update(data).digest('hex');
    return {hash,before};
  }finally{await manifest.close();}
}

export async function guideInputs() {
  try{return (await inventory()).files;}catch{return [];}
}

async function inventory() {
  const path='input/manifest.json';
  const version=await identity(path);
  const file=await open('/workspace/'+path,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try {
    const info=await file.stat();
    if (!info.isFile() || info.size>1048576 || await realpath('/proc/self/fd/'+file.fd)!=='/workspace/'+path)
      throw Error('Invalid inventory');
    const {schemaVersion,files}=JSON.parse(await file.readFile('utf8'));
    if (schemaVersion!=='coding_node_input.v1' || !Array.isArray(files) || version!==await identity(path))
      throw Error('Invalid inventory');
    return {version,files};
  } finally { await file.close(); }
}

// Only registered metadata. Never forward sourceContext, SQL, parameters or sample values.
async function verifiedMetadata(file){
  // Match inventoryPreview's byte budget. Wide schemas are paged after verification.
  if(!file || file.size>16*1024*1024 || !/^[a-f0-9]{64}$/.test(file.sha256))return;
  const before=await identity(file.path);
  const fd=await open('/workspace/'+file.path,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try{
    const info=await fd.stat();
    if(!info.isFile() || info.size!==file.size || await realpath('/proc/self/fd/'+fd.fd)!=='/workspace/'+file.path)return;
    const raw=await fd.readFile();
    if(before!==await identity(file.path) || createHash('sha256').update(raw).digest('hex')!==file.sha256)return;
    return JSON.parse(raw);
  }finally{await fd.close();}
}

// Only retry a DuckDB bind failure, before any result has been produced.
export function missingSnapshotBinding(input,receipt,catalog){
  if(receipt.code!=='SQL_EXECUTION_ERROR'||!input.tables||Array.isArray(input.tables)||
     typeof input.tables!=='object'||!Object.keys(input.tables).length)return;
  const alias=/^Catalog Error: Table with name ([a-z][a-z0-9_]{0,63}) does not exist!(?:\n|$)/i.exec(receipt.detail)?.[1];
  if(!alias||Object.keys(input.tables).some(k=>k.toLowerCase()===alias.toLowerCase()))return;
  const matches=catalog.filter(r=>r.alias.toLowerCase()===alias.toLowerCase());
  if(matches.length!==1||matches[0].alias!==alias||!matches[0].datasetReference)return;
  if(!Object.entries(input.tables).every(([k,v])=>catalog.some(r=>r.alias===k&&r.datasetReference===v)))return;
  return {alias,datasetReference:matches[0].datasetReference};
}

export async function snapshotCatalog(){
  const {version,files}=await inventory();
  const manifests=files.filter(f=>f.path.endsWith('/data-supply-manifest.json'));
  if(manifests.length!==1)return [];
  const byPath=new Map(files.map(f=>[f.path,f]));
  if(byPath.size!==files.length)return [];
  const supply=await verifiedMetadata(manifests[0]);
  if(supply?.schemaVersion!=='native-data-supply-inventory.v1' || !Array.isArray(supply.datasets))return [];
  const rows=[],seen=new Set(),ids=new Set();
  const populations=populationReader('/workspace');
  for(const entry of supply.datasets){
    const {datasetReference:id,contextPath,path,sha256,inputStatus}=entry;
    if(ids.has(id)||seen.has(path))return [];
    ids.add(id);seen.add(path);
    const bound=byPath.get(path);
    if(!bound || bound.sha256!==sha256 || bound.size!==entry.bytes ||
       !['DELIVERED_SNAPSHOT','VERIFIED_EMPTY_SNAPSHOT'].includes(inputStatus))continue;
    const aliases=Object.entries(supply.queryBindings??{}).filter(([key,value])=>value===id && /^[a-z][a-z0-9_]{0,63}$/i.test(key));
    if(aliases.length!==1)continue;
    let semantic=entry.semantics;
    if(contextPath){
      const context=await verifiedMetadata(byPath.get(contextPath)).catch(()=>null);
      if(!context || context.datasetReference!==id || context.sha256!==sha256)continue;
      semantic=context.semantics??semantic;
    }
    if(semantic)rows.push({entry,semantic,row:snapshotMeaning(entry,semantic,aliases[0][0],populations(entry))});
  }
  return version===(await inventory()).version?bindRelationships(rows):[];
}

// The SDK verifies the bytes on a miss. Only reuse while the read-only mount,
// selected file and supply inventory all retain their original identities.
export async function previewKey(name) {
  try {
    const {version,files}=await inventory();
    const matches=files.filter(({path})=>name.includes('/')?path===name:path.split('/').at(-1)===name);
    if(matches.length!==1)return null;
    const supply=files.filter(({path})=>path.endsWith('/data-supply-manifest.json'));
    if(supply.length>1)return null;
    const {path,sha256,objectVersion}=matches[0];
    return JSON.stringify([version,path,sha256,objectVersion,await identity(path),
      supply.length?await identity(supply[0].path):null]);
  } catch { return null; }
}

export async function inventoryKey() {
  try {
    const {version,files}=await inventory();
    if(files.length>32)return null;
    const identities=await Promise.all(files.map(({path})=>identity(path)));
    return version===(await inventory()).version ? JSON.stringify([version,...identities]) : null;
  } catch { return null; }
}

// Bind implicit pair comparisons to both paths and to the inventory that selected them.
// Python alone validates the version markers, ordering, name and input digests.
export async function pairKey() {
  try {
    const {files,version}=await inventory();
    const paths=files.map(f=>f.path).filter(path=>path.includes('/selected-v'));
    if(paths.length!==2)return null;
    const keys=await Promise.all(paths.map(previewKey));
    return keys.every(Boolean) && version===(await inventory()).version ? JSON.stringify(keys) : null;
  } catch { return null; }
}

export async function mountedWorkbooks(){
  const {files}=await inventory();
  return files.map(file=>file.path).filter(path=>/\.xlsx?$/i.test(path));
}

// Tool schemas contain fixed format labels only, never untrusted names or row values.
export async function smallTableInventory(){
  const {files}=await inventory();
  return files.length>0 && files.length<=12 &&
    files.every(f=>Number.isSafeInteger(f.size)&&f.size>=0) &&
    files.reduce((sum,f)=>sum+f.size,0)<=1024*1024 &&
    files.filter(f=>/\.xlsx?$/i.test(f.path)).every(f=>f.size<=128*1024);
}

export async function fileCapabilities() {
  const {files}=await inventory();
  const counts=new Map();
  for(const {path} of files) {
    const match=/\.(csv|tsv|jsonl?|ndjson|arrow|ipc|feather|parquet|xlsx?|md|txt)$/i.exec(path);
    if (!match || /\/(data-supply-manifest|source-\d+-context|manifest)\.json$/.test(path)) continue;
    const format=match[1].toUpperCase();
    counts.set(format,(counts.get(format)??0)+1);
  }
  const labels=[...counts].map(([format,count])=>format+' x'+count);
  if(files.filter(f=>f.path.includes('/selected-v')).length===2)labels.push('version pair candidate');
  return labels.join(', ');
}

// Only diagnose a single small mounted text input. Verify its registered bytes
// before reporting a signature. This does not prove the failing code used it.
export async function inputBom() {
  const {files,version}=await inventory();
  const text=files.filter(f=>/\.(csv|tsv|jsonl|ndjson)$/i.test(f.path));
  if(text.length!==1 || files.some(f=>f.path.endsWith('/data-supply-manifest.json')))return;
  const {path,size,sha256}=text[0];
  if(!Number.isSafeInteger(size)||size<2||size>65536)return;
  const before=await identity(path);
  const file=await open('/workspace/'+path,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try {
    const info=await file.stat();
    if(!info.isFile()||info.size!==size||await realpath('/proc/self/fd/'+file.fd)!=='/workspace/'+path)return;
    const bytes=Buffer.alloc(size);
    if((await file.read(bytes,0,size,0)).bytesRead!==size ||
       createHash('sha256').update(bytes).digest('hex')!==sha256 ||
       before!==await identity(path)||version!==await identity('input/manifest.json'))return;
    const prefix=bytes.subarray(0,4).toString('hex');
    for(const [mark,encoding] of [['fffe0000','utf-32'],['0000feff','utf-32'],['efbbbf','utf-8-sig'],
      ['fffe','utf-16'],['feff','utf-16']]) {
      if(prefix.startsWith(mark))return {encoding,sha256Prefix:sha256.slice(0,16)};
    }
  } finally { await file.close(); }
}

// Bounded metadata only. Never walk links or read snapshot contents.
async function mountedInputs() {
  const base='/workspace/input/data';
  const snapshots=[];
  try {
    const {files}=await inventory();
    for(const {path,size} of files) {
      if(!/\.(csv|tsv|jsonl?|ndjson|arrow|ipc|feather|parquet|xlsx?|md|txt)$/i.test(path)
        || /\/(data-supply-manifest|source-\d+-context|manifest)\.json$/.test(path))continue;
      if(snapshots.length>=8)return {state:'partial',snapshots};
      await identity(path);
      snapshots.push({path,bytes:size});
    }
    return {state:'scanned',snapshots};
  } catch(e) {
    if(e.code!=='ENOENT' || snapshots.length)return {state:'unavailable'};
    try { await lstat('/workspace/input/manifest.json'); return {state:'unavailable'}; }
    catch(missing) { if(missing.code!=='ENOENT')return {state:'unavailable'}; }
  }
  // Legacy tasks without a transport manifest expose only native snapshot names.
  try {
    if (await realpath(base)!==base) return {state:'unavailable'};
    let scanned=0;
    for await (const dir of await opendir(base)) {
      if (++scanned>64) return {state:'partial',snapshots};
      if (!dir.isDirectory() || !/^\d{1,9}$/.test(dir.name)) continue;
      const parent=base+'/'+dir.name;
      if (await realpath(parent)!==parent) continue;
      for await (const entry of await opendir(parent)) {
        if (++scanned>64 || snapshots.length>=8) return {state:'partial',snapshots};
        if (!entry.isFile() || !/^source-\d+\.jsonl?$/.test(entry.name)) continue;
        const path=parent+'/'+entry.name;
        const fd=await open(path, constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
        try {
          const info=await fd.stat();
          if (info.isFile() && info.nlink===1 && await realpath('/proc/self/fd/'+fd.fd)===path)
            snapshots.push({path:path.slice('/workspace/'.length),bytes:info.size});
        } finally { await fd.close(); }
      }
    }
    return {state:'scanned',snapshots};
  } catch (e) { return {state:e.code==='ENOENT'?'missing':'unavailable',snapshots}; }
}

// Reuse is process-local. Persisted progress is discovery metadata only.
export function dashboardHistory() {
  const passed=new Map();
  const hash=value=>createHash('sha256').update(JSON.stringify(value)).digest('hex');
  return async function verify(project,fresh,execute) {
    const batch=Array.isArray(project.viewport);
    const views=batch?project.viewport:[project.viewport];
    const {files}=JSON.parse(project.input);
    const names=Object.keys(files);
    const fingerprints=new Map(names.map(name=>[name,hash(files[name])]));
    // Only a closed, single-file document can move without changing asset resolution.
    // Custom scripts can inspect location, so allow scripting only for digest-bound SDK checks.
    const html=files[project.path];
    const portable=names.length===1 && typeof html==='string' &&
      !project.steps.some(step=>step.action==='route') &&
      (project.dashboardChecks || !/(?:<\s*(?:script|base|meta\b[^>]*http-equiv|iframe|object|embed|svg|math)|\bon[\w-]+\s*=|\b(?:href|src|srcset|action|poster|background|data)\s*=|url\s*\(|@import|\\)/i.test(html));
    const identity=portable?['document',fingerprints.get(project.path)]:['project',project.path,names];
    const stepsFor=view=>project.steps.filter(step=>!step.viewport||step.viewport===view)
      .map(({viewport,...step})=>step);
    // Field order in a JSON object is immaterial. Preserve action order and all values.
    const key=view=>hash([identity,view,stepsFor(view).map(step=>
      Object.keys(step).sort().map(k=>[k,step[k]])),!!project.dashboardChecks]);
    const reports=new Map();
    const missing=[];
    for(const view of views){
      const previous=passed.get(key(view));
      if(!fresh && previous && Date.now()-previous.at<300000 &&
          previous.dependencies.every(([name,sha])=>fingerprints.get(name)===sha)){
        reports.set(view,{...previous.summary,reused:true,executed:false,
          checkedAt:new Date(previous.at).toISOString(),projectSha256:project.projectSha256,
          checkedEntry:previous.entry,checkedProjectSha256:previous.projectSha256});
      }else{
        passed.delete(key(view));
        missing.push(view);
      }
    }
    if(missing.length){
      const viewport=batch?missing:missing[0];
      const input=JSON.stringify({path:project.path,files,steps:project.steps,viewport});
      if(input.length>3000000)throw Error('Encoded preview too large');
      const result=await execute({...project,input,viewport});
      if(batch && !result.reports)return result;
      const rendered=batch?result.reports:[result];
      if(rendered.length!==missing.length)throw Error('Incomplete browser batch');
      for(const [i,r] of rendered.entries()){
        const view=missing[i];
        if(batch && r.viewport!==view)throw Error('Unexpected viewport');
        reports.set(view,r);
        if(r.status!=='PASSED'||r.viewport!==view||r.results?.length!==stepsFor(view).length||
            result.projectSha256!==project.projectSha256)continue;
        const used=new Set([project.path,...(r.dependencies??names)]);
        if(passed.size>=24)passed.delete(passed.keys().next().value);
        passed.set(key(view),{at:Date.now(),entry:project.path,projectSha256:project.projectSha256,
          dependencies:portable?[]:names.filter(name=>used.has(name)).map(name=>[name,fingerprints.get(name)]),
          summary:{status:'PASSED',viewport:view,verifiedSteps:stepsFor(view).length,
            width:r.width,height:r.height,overflow:r.overflow,...(r.reportQuality?{reportQuality:r.reportQuality}:{})}});
      }
    }
    if(!batch)return reports.get(views[0]);
    const ordered=views.map(v=>reports.get(v));
    return {status:ordered.every(r=>r.status==='PASSED')?'PASSED':'FAILED',
      projectSha256:project.projectSha256,reports:ordered,executedViews:missing};
  };
}

// A numbered draft is not a workspace file until final publication.

// Property order is not visual order, except for named metric cards.
// Do not normalize arrays, user text, explicit output names or numeric values.
export function reportIdentity(input){
  const normalized=input?.version===2?
    {layout:'auto',scene:'analysis',theme:'financial-light',...input}:input;
  return JSON.stringify(normalized,(key,v)=>{
    if(!v || typeof v!=='object' || Array.isArray(v) || key==='metrics')return v;
    return Object.fromEntries(Object.keys(v).sort().map(k=>[k,v[k]]));
  });
}

export function normalizeReportChanges(input){
  if(!input?.base || !Array.isArray(input.changes))return input;
  return {...input,changes:input.changes.map(change=>{
    const keys=Object.keys(change?.set??{});
    if(Number.isInteger(change?.section) && change.section>=0 && Object.keys(change).length===2 &&
        keys.length && keys.every(k=>k==='summary'||k==='sourceNote'))return {set:change.set};
    return change;
  })};
}

export function unchangedTextEdit(input,recipe){
  if(!Array.isArray(recipe?.sections) || recipe.version!==2 ||
      Object.keys(input).some(k=>!['base','changes'].includes(k)) ||
      !Array.isArray(input.changes) || !input.changes.length || input.changes.length>32)return false;
  return input.changes.every(change=>{
    if(!change || Object.keys(change).some(k=>k!=='section' && k!=='set'))return false;
    const local=Object.hasOwn(change,'section');
    if(local && (!Number.isInteger(change.section)||change.section<1))return false;
    const target=local?recipe.sections[change.section-1]:recipe;
    const allowed=local?['title','conclusion']:['title','summary','sourceNote'];
    const entries=Object.entries(change.set??{});
    return entries.length>0 && entries.every(([k,v])=>allowed.includes(k) && typeof v==='string' && target?.[k]===v);
  });
}

export function reportRule(args) {
  const index=args.indexOf('--report-rule');
  if(index<0)return;
  const rule=JSON.parse(args[index+1]);
  if(!Number.isSafeInteger(rule.minCount)||rule.minCount<1||!Array.isArray(rule.formats)||
    !rule.formats.includes('html')||!rule.formats.every(f=>/^[a-z0-9]{1,12}$/.test(f)))return;
  return {directory:'output',minimumReports:rule.minCount,alternativeFormats:rule.formats};
}

// Observations only. Never infer that a requested attachment or business objective is satisfied.
export async function outputSummary(store,rule){
  if(!rule)return;
  try{
    const {files,partial}=await store.status({outputsOnly:true});
    const outputs=files.filter(f=>f.bytes>0);
    const primary=f=>rule.alternativeFormats.includes(f.path.split('.').at(-1));
    outputs.sort((a,b)=>Number(primary(b))-Number(primary(a)));
    const summary={platformRule:rule,observed:[],partial};
    for(const {path,bytes,pngHeader,browserHistory} of outputs){
      const item={path,bytes,pngHeader,browserHistory};
      if(summary.observed.length>=8||Buffer.byteLength(JSON.stringify(summary))+Buffer.byteLength(JSON.stringify(item))>1600){
        summary.partial=true;
        break;
      }
      summary.observed.push(item);
    }
    return summary;
  }catch{return {platformRule:rule,partial:true};}
}

// A result locator is not an input mount. Only admit paths issued by the SDK
// for this task and verify the exact bytes before releasing even a single page.
const queryPath = path => typeof path==='string' && path.length<=512 &&
  /^(?:output\/|work\/analysis\/exploration\/).+\.json$/.test(path) &&
  !/[\\:\x00-\x1f]/.test(path) && path.split('/').every(p=>p && p!=='.' && p!=='..');
const identityDigest = scope => createHash('sha256').update(scope.before).digest('hex');

// Suggestions only. Never merge or cancel SQL with different windows.
export function queryWindow(input,prior){
  const sql=input.sql?.trim().replace(/;$/, '').trimEnd();
  if(!sql)return;
  const base=sql.replace(/(?:\s+limit\s+\d+(?:\s+offset\s+\d+)?|\s+offset\s+\d+(?:\s+limit\s+\d+)?)$/i,'');
  const {sql:unused,resultPath,title,...context}=input;
   const family=createHash('sha256').update(JSON.stringify([base,Object.keys(context).sort().map(k=>[k,context[k]])])).digest('hex');
  const paged=base!==sql;
  const matches=prior.filter(r=>r.window?.family===family && !r.sampleScope);
  const full=matches.findLast(r=>!r.window.paged && r.resultTable);
  const suffix=sql.slice(base.length);
  const offset=Number(suffix.match(/\boffset\s+(\d+)/i)?.[1]??0);
  const limit=Number(suffix.match(/\blimit\s+(\d+)/i)?.[1]);
  const range=Number.isSafeInteger(offset+limit)?{offset,limit}:{};
   // Count a position only once across every retained overlapping window.
   let overlap=0,right=offset;
   if(range.limit)for(const {window:w} of matches.filter(r=>Number.isSafeInteger(r.window.limit))
     .sort((a,b)=>a.window.offset-b.window.offset)){
     const hi=Math.min(offset+limit,w.offset+w.limit);
     overlap+=Math.max(0,hi-Math.max(w.offset,right));
     right=Math.max(right,hi);
   }
   const end=full && Number.isSafeInteger(offset) && offset>=full.rows;
  const hint=!paged && full ? {kind:'priorResult',resultTable:full.resultTable,rows:full.rows,
     next:'Same SQL and inputs seen. Compare result hashes and scope. Use the verified table in FROM for derived calculations.'}:
     paged && matches.length ? {
    kind:'pagination',relatedQueries:matches.length,...(overlap?{overlapPositions:overlap,offset,limit}:{}),
    ...(full?{resultTable:full.resultTable,rows:full.rows,
      ...(full.resultRef.path.endsWith('.json')?{name:full.resultRef.path}:{})}:{}),
    ...(end?{endOfResult:true,offset}:{}),
    next:end?'Offset is at or beyond the full result. No rows remain. Reuse the unpaged resultTable for this scope.':
      full?'Reuse unpaged result in FROM or report. For JSON use runtime_python_files content with name, startRow and rowCount.':
      overlap?'Overlapping row positions. For adjacent comparisons use lag/lead over a stable order in one query. For full detail remove the final OFFSET/LIMIT once and reuse the registered result.':
      'Related paged queries. Aggregate before paging. Pages can overlap or omit rows.'
  }:undefined;
  return {family,paged,...range,hint};
}

// Slice the verified JSON bytes directly so integer and decimal text survives a JS round trip.
export function resultRange(text,startRow,rowCount){
  if(!Number.isSafeInteger(startRow)||startRow<0||!Number.isSafeInteger(rowCount)||rowCount<1)
    return {error:'INVALID_REQUEST: startRow is zero-based and rowCount must be positive.'};
  if(!text.trimStart().startsWith('['))return {error:'Expected a JSON row array.'};
  let depth=0,quoted=false,first=-1,total=0,size=2;
  const rows=[];
  for(let i=0;i<text.length;i++){
    const ch=text[i];
    if(quoted){if(ch==='\\')i++;else if(ch==='"')quoted=false;continue;}
    if(depth===1 && (ch===','||ch===']') && first!==-1){
      if(total>=startRow && total===startRow+rows.length && rows.length<rowCount){
        const raw=text.slice(first,i).trim();
        size+=Buffer.byteLength(raw)+1;
        if(size<=6144)rows.push(raw);
      }
      total++;first=-1;
    }else if(depth===1 && first===-1 && !/\s/.test(ch))first=i;
    if(ch==='"')quoted=true;
    if(ch==='['||ch==='{')depth++;
    if(ch===']'||ch==='}')depth--;
  }
  if(startRow>total)return {error:'INVALID_REQUEST: startRow exceeds result length.',total};
  if(!rows.length && startRow<total)return {error:'Row exceeds page budget. Read with byte offset or project fewer fields.'};
  const end=startRow+rows.length;
  return {text:'['+rows.join(',')+']',total,startRow,returnedRows:rows.length,
    ...(end<total?{nextStartRow:end}:{}),complete:startRow===0 && end===total};
}

// Check the projection against the SDK artifact, not the business interpretation.
 export function checkProjection(receipt,page,sources){
   const lineage=sources.map(({alias,snapshotRows,eventGrain,sourceComplete})=>({
     alias,snapshotRows,eventGrain,sourceComplete
   }));
   const info={lineage,scope:receipt.sampleScope?'SAMPLE':'QUERY_OUTPUT',business:'UNVERIFIED'};
   if(!page||page.error||page.sha256!==receipt.resultRef.sha256||!Number.isSafeInteger(page.total))
     return {...info,state:'UNVERIFIED',reason:page?.error?'READ_CHECK_FAILED':'NO_VERIFIED_JSON_PAGE'};
   if(page.total!==receipt.rows)return {...info,state:'MISMATCH',artifactRows:page.total};
   const actual=JSON.parse(page.text),preview=receipt.preview;
   if(!Array.isArray(preview)||!Array.isArray(actual))return {...info,state:'ROW_COUNT_ONLY'};
   if(preview.length>page.total||receipt.previewComplete && preview.length!==page.total)
     return {...info,state:'MISMATCH',previewRows:preview.length,artifactRows:page.total};
   let checked=0;
   for(const [i,row] of actual.entries()){
     if(i>=preview.length)break;
     const other=preview[i];
     if(!row||!other||typeof row!=='object'||typeof other!=='object'||
       Array.isArray(row)!==Array.isArray(other)||Object.keys(row).length!==Object.keys(other).length)
       return {...info,state:'MISMATCH',rowIndex:i};
     for(const [field,value] of Object.entries(row)){
       if(value!==null && typeof value==='object'||typeof value==='number' &&
           (!Number.isFinite(value)||Number.isInteger(value)&&!Number.isSafeInteger(value)))
         return {...info,state:'ROW_COUNT_ONLY',reason:'COMPLEX_OR_UNSAFE_VALUE'};
       if(!Object.hasOwn(other,field)||other[field]!==value)
         return {...info,state:'MISMATCH',rowIndex:i,field};
     }
     checked++;
   }
   // Compare physical row populations only. A difference can be intentional.
   const facts=receipt.outerSelect;
   if(checked===page.total && lineage.length===1 && !receipt.sampleScope && facts?.source &&
       !facts.outerFilter && !facts.joined && !facts.limited && !facts.constantRows &&
       Number.isSafeInteger(lineage[0].snapshotRows)){
     const field=Object.keys(facts.aggregates??{}).find(k=>facts.aggregates[k]==='count_star');
     if(field && actual.length){
       const counts=actual.map(r=>r[Array.isArray(r)?receipt.fields.indexOf(field):field]);
       if(counts.every(n=>Number.isSafeInteger(n)&&n>=0)){
         const observed=counts.reduce((sum,n)=>sum+n,0);
         if(Number.isSafeInteger(observed))info.rowBalance={field,observed,snapshot:lineage[0].snapshotRows,
           review:observed===lineage[0].snapshotRows?'ROW_TOTAL_ONLY':'CHECK_FILTERS_GROUPS_OR_DERIVATION'};
       }
     }
   }
   return {...info,state:checked===page.total?'OUTPUT_MATCH':checked?'PREFIX_MATCH':'ROW_COUNT_ONLY',checked};
 }

 async function queryPage(db,path,offset,range){
  if(!queryPath(path))return;
  const scope=await verifiedQueryScope();
  if(!scope)return;
  const record=db.prepare('SELECT * FROM query_files WHERE path=? AND scope=?').get(path,scope.hash);
  if(!record || (record.identity!==identityDigest(scope) && !await verifyRemount(scope)))return;
  const absolute='/workspace/'+path;
  if(await realpath(absolute)!==absolute)return;
  const file=await open(absolute,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try{
    const info=await file.stat();
    if(!info.isFile()||info.nlink!==1||info.size>16*1024*1024||
       await realpath('/proc/self/fd/'+file.fd)!==absolute)return;
    if(offset>=info.size)return {error:'INVALID_REQUEST: Use a returned nextOffset.'};
    const hash=createHash('sha256');
    const page=Buffer.alloc(range?info.size:6144);
    let length=0,bytes=0;
    for await(const chunk of file.createReadStream({autoClose:false})){
      if(bytes+chunk.length>info.size)return;
      hash.update(chunk);
      if(bytes+chunk.length>offset && length<page.length)
        length+=chunk.copy(page,length,Math.max(0,offset-bytes));
      bytes+=chunk.length;
    }
    if(bytes!==info.size||hash.digest('hex')!==record.sha||scope.before!==await inventoryKey())
      return {error:'SCHEMA_MISMATCH: Query output or inputs changed. Check runtime_python_status.'};
    const text=new TextDecoder('utf-8',{fatal:true}).decode(page.subarray(0,length),{stream:offset+length<bytes});
    if(range)return {path,format:'JSON',sha256:record.sha,bytes,sampleScope:JSON.parse(record.coverage),
      ...resultRange(text,range.startRow,range.rowCount)};
    const next=offset+Buffer.byteLength(text);
    return {path,format:'JSON',sha256:record.sha,bytes,offset,text,complete:offset===0&&next===bytes,
      ...(next<bytes?{nextOffset:next}:{}),sampleScope:JSON.parse(record.coverage)};
  }finally{await file.close();}
}

// Reuse SDK bindings and revision evidence. A rendered page cannot prove a claim.
 export function deliveryReview(report,queries,sources){
   const evidence=report?.evidence??{};
   const dependencies=new Set(queries.flatMap(r=>r.registration?.inputs??[]));
   const used=sources.filter(r=>dependencies.has(r.path));
   const signals=Object.keys(evidence).filter(k=>k.startsWith('possible')||
     ['sourceReview','missingLabels','unconfirmedSharedAxes'].includes(k));
   if(evidence.literalSummary||evidence.literalNumberSections?.length)signals.push('literalNumbers');
   if(!queries.length)signals.push('noVerifiedTableLink');
   if(used.some(r=>r.eventGrain!=='DECLARED'))signals.push('undeclaredEventGrain');
   if(used.some(r=>r.sourceComplete===false))signals.push('partialInput');
   if(queries.some(r=>r.outerSelect?.joined))signals.push('checkJoinCardinality');
   if(queries.some(r=>r.outerSelect?.limited))signals.push('limitedResult');
   return {business:'UNVERIFIED',signals,verifiedReferences:queries.length,
     sources:used.map(r=>r.alias),otherInputs:sources.filter(r=>!dependencies.has(r.path)).map(r=>r.alias),
     next:'Check requested coverage against sources (otherInputs may be irrelevant or used outside bindings). Reconcile grain, time range, units, denominators and literal claims with evidence. Correct discrepancies and recheck or label unsupported claims.'};
 }

 // Compare explicit SDK metric bindings only. Equal labels need not mean equal scopes.
// Normalize decimal notation without converting significant digits through Number.
function decimalKey(value){
  if(typeof value!=='string'||value.length>1024)return;
  const m=/^([+-]?)([0-9]+)(?:\.([0-9]+))?(?:[Ee]([+-]?\d{1,6}))?$/.exec(value);
  if(!m)return;
  const digits=(m[2]+(m[3]||'')).replace(/^0+/,'');
  if(!digits)return '0';
  const sig=digits.replace(/0+$/,'');
  return (m[1]==='-'?'-':'')+sig+'e'+(Number(m[4]||0)-(m[3]?.length??0)+digits.length-sig.length);
}
function displayedCell(binding,rows){
  if(!Array.isArray(rows)||typeof binding.displayed!=='string')return;
  const simple=binding.mode==='metric'&&rows.length===1&&binding.decimals==null&&
    !binding.minusWhere&&!binding.percentOf&&!Object.keys(binding.where??{}).length;
  if(!simple&&binding.mode!=='cell')return;
  const row=rows[simple?0:binding.row-1];
  if(!row||Array.isArray(row)||!Object.hasOwn(row,binding.field))return;
  const expected=decimalKey(row[binding.field]);
  const actual=decimalKey(binding.displayed.replaceAll(',',''));
  if(actual===undefined||expected===undefined)return;
  return actual===expected?'MATCH':'MISMATCH';
}
export function metricReview(bindings,queries,sources,artifacts=new Map()){
  if(!Array.isArray(bindings))return {state:'UNVERIFIED'};
  const links=[],issues=new Set(),seen=new Map();
  let total=0,resolved=0;
  for(const b of bindings){
    if(!b||!['metric','cell','lookup','stat'].includes(b.mode))continue;
    total++;
    const source=queries.find(q=>q.registration && q.resultTable===b.resultTable);
    if(!source){issues.add('unresolvedResult');continue;}
    resolved++;
    const inputs=sources.filter(s=>source.registration.inputs?.includes(s.path));
    const field=b.field,operand=source.outerSelect?.measureInputs?.[field];
    const meta=inputs.length===1 && operand && Object.hasOwn(inputs[0].fields,operand)?inputs[0].fields[operand]:null;
    if(meta?.reviewConflict||inputs.some(s=>s.scopeConflict))issues.add('conflictingDeclarations');
    if(inputs.some(s=>!s.grain))issues.add('unspecifiedGrain');
    if(b.mode==='metric' && typeof b.label==='string'){
      const previous=seen.get(b.label);
      if(previous && (previous.displayed!==b.displayed||previous.resultTable!==b.resultTable||
          previous.field!==field||JSON.stringify(previous.where)!==JSON.stringify(b.where)))
        issues.add('sharedLabelCheckScopeAndPrecision');
      seen.set(b.label,b);
    }
    const cellCheck=displayedCell(b,artifacts.get(b.resultTable));
    if(cellCheck==='MISMATCH')issues.add('displayedCellDiffersFromResult');
    const link={cellCheck,metric:b.name,field,tableRef:b.resultTable,sha256:source.resultRef.sha256,
      aliases:inputs.map(s=>s.alias),operand,inputUnit:meta?.unit||undefined,
      displayed:b.mode==='metric'?b.displayed:undefined,decimals:b.decimals,
      percentOf:b.percentOf?true:undefined,operation:b.operation??source.outerSelect?.aggregates?.[field]};
    if(links.length<5 && Buffer.byteLength(JSON.stringify([...links,link]))<=1800)links.push(link);
  }
  return {state:total===0?'NO_NAMED_OR_CELL_BINDINGS':resolved===total?'REFERENCES_RESOLVED':'PARTIAL',
    total,resolved,links,issues:[...issues],business:'UNVERIFIED',
    review:'Compare definitions via analysis_catalog with semantics and definition=true. Input units do not prove output units. Confirm scope, rounding and period. Ask or disclose uncertainty if unresolved.'};
}

async function reviewBindings(report,queries,sources){
  const src=report?.source,hash=src?.bindingsSha256;
  if(!/^[a-f0-9]{64}$/.test(hash)||src.bindingsFile!=='work/bindings-'+hash.slice(0,20)+'.json')
    return {state:'UNVERIFIED'};
  const data=await inspect(src.bindingsFile,false,false,hash);
  const artifacts=new Map();
  if(Array.isArray(data?.recipe)){
    const requested=new Set(data.recipe.filter(b=>['cell','metric'].includes(b?.mode)).map(b=>b.resultTable));
    let budget=4*1024*1024;
    for(const q of queries){
      const {path,sha256}=q.resultRef;
      if(!requested.has(q.resultTable)||!queryPath(path)||budget<=0||artifacts.has(q.resultTable))continue;
      const file=await inspect(path,false,false,sha256,true);
      budget-=file?.bytes??0;
      if(file?.recipe)artifacts.set(q.resultTable,file.recipe);
    }
  }
  return metricReview(data?.recipe,queries,sources,artifacts);
}

export async function progressStore(directory) {
  if (!directory.startsWith('/') || directory.startsWith('/workspace/') || directory === '/workspace'
      || await realpath(directory) !== directory) throw Error('Invalid task progress directory');
  const db = new DatabaseSync(directory+'/progress.sqlite');
  db.exec('PRAGMA busy_timeout=3000; CREATE TABLE IF NOT EXISTS receipts(seq INTEGER PRIMARY KEY, value TEXT)');
  db.exec('CREATE TABLE IF NOT EXISTS queries(path TEXT PRIMARY KEY, scope TEXT, value TEXT)');
  db.exec('CREATE TABLE IF NOT EXISTS query_files(path TEXT PRIMARY KEY, scope TEXT, identity TEXT, sha TEXT, coverage TEXT)');
  const insert = db.prepare('INSERT INTO receipts(value) VALUES(?)');
  const last = db.prepare('SELECT value FROM receipts ORDER BY seq DESC LIMIT 32');
  return {
    items:itemLedger(db),
    async reviewDelivery(sha){
       const saved=last.all().map(row=>JSON.parse(row.value)).find(r=>r.report?.sha256===sha);
       const refs=saved?.resultDependencies??[];
       const linked=refs.length?(await this.recentQueries({tables:refs})).filter(r=>r.registration && refs.includes(r.resultTable)):[];
       const sources=await snapshotCatalog().catch(()=>[]);
      const review=deliveryReview(saved?.report,linked,sources);
      review.metrics=await reviewBindings(saved?.report,linked,sources).catch(()=>({state:'UNVERIFIED'}));
       if(linked.length<refs.length)review.signals.push('unresolvedPriorReferences');
       return review;
     },
     reviewBindings,
    priorScript(path,digest) {
      if(!digest)return;
      const prior=last.all().map(row=>JSON.parse(row.value)).find(r=>r.script===path);
      if(prior?.sourceSha256!==digest)return;
      const {at,status,exitCode,stdoutFile}=prior;
      return {at,status,exitCode,stdoutFile};
    },
    async source(path) {
      return (await inspect(path).catch(()=>null))?.sha256;
    },
    queryContent(path,offset=0,range){return queryPage(db,path,offset,range);},
    async rememberQuery(summary, reportMode=false) {
      const scope=await verifiedQueryScope();
      if(!scope)return false;
      const saved=()=>db.prepare('SELECT value FROM queries ORDER BY rowid').all().map(row=>JSON.parse(row.value));
      // Page history is independent of the bounded set of verified table registrations.
      const {path,sha256}=summary.resultRef;
      if(queryPath(path) && /^[a-f0-9]{64}$/.test(sha256)){
        db.prepare('INSERT OR REPLACE INTO query_files VALUES(?,?,?,?,?)')
          .run(path,scope.hash,identityDigest(scope),sha256,JSON.stringify(summary.sampleScope??null));
        db.exec('DELETE FROM query_files WHERE rowid NOT IN (SELECT rowid FROM query_files ORDER BY rowid DESC LIMIT 128)');
      }
      const previous=saved();
      db.prepare('INSERT OR REPLACE INTO queries VALUES(?,?,?)')
        .run(summary.resultRef.path,scope.hash,JSON.stringify({...summary,inventoryIdentity:scope.before}));
      // Match the bounded file index for registered deliveries. Scratch expiry
      // and the default model-visible window are independent of this archive.
      db.prepare(`DELETE FROM queries WHERE rowid NOT IN
        (SELECT rowid FROM queries ORDER BY rowid DESC LIMIT 3)
        AND rowid NOT IN (SELECT rowid FROM queries WHERE scope=? AND
          json_extract(value,'$.kind')='DELIVERY' AND json_type(value,'$.registration')='object'
          ORDER BY rowid DESC LIMIT ?)`).run(scope.hash,reportMode?128:0);
      await retireScratch(previous,saved());
      return true;
    },
    async reportReplay(input, registrations) {
      // Only task-local, still verified inputs. Preserve explicit output paths,
      // section order and metric order. Unknown or expired references miss.
      const scope=await verifiedQueryScope();
      if(!scope)return {};
      const text=JSON.stringify(input);
      const refs=new Set(text.match(/r_[a-f0-9]{20}/g)||[]);
      const history=last.all().map(row=>JSON.parse(row.value));
      let unchanged;
      if(input.base){
        const parent=history.find(r=>r.report?.revision===input.base && r.reportKey);
        if(!parent || !/^[a-f0-9]{64}$/.test(input.base))return {};
        const recipe=(await inspect('work/report-'+input.base+'.json',false,false,input.base))?.recipe;
        if(!recipe)return {};
        if(unchangedTextEdit(input,recipe))unchanged=parent;
        for(const k of parent.resultDependencies)refs.add(k);
      }
      if([...refs].some(k=>!Object.hasOwn(registrations,k)) ||
         /"tableRef":"(?!((result:)?r_[a-f0-9]{20}"))/.test(text))return {};
      const dependencies=[...refs].sort().map(k=>[k,registrations[k]]);
      let catalogDigest;
      try{
        catalogDigest=(await inspect('work/catalog.json'))?.sha256;
        if(!catalogDigest)return {};
      }catch(e){if(e.code!=='ENOENT')return {};}
      const scopeKey=createHash('sha256').update(JSON.stringify(['assembly-v3',scope.hash,scope.before,dependencies,catalogDigest])).digest('hex');
      const key=createHash('sha256').update(scopeKey).update(reportIdentity(input)).digest('hex');
      const prior=unchanged?.reportScope===scopeKey?unchanged:history.find(r=>r.reportKey===key);
      if(!prior?.report?.source?.bindingsSha256)return {key,scopeKey};
      const {report}=prior;
      if(report.catalogDigest!==catalogDigest)return {key,scopeKey};
      const files=[[report.path,report.sha256],['work/report-'+report.revision+'.json',report.revision],
                   [report.source.bindingsFile,report.source.bindingsSha256]];
      for(const [path,digest] of files){
        if(!/^[a-f0-9]{64}$/.test(digest) || (await inspect(path))?.sha256!==digest)return {key,scopeKey};
      }
      if(scope.before!==await inventoryKey())return {};
      return {key,report,unchanged:prior===unchanged};
    },
    reportDependencies(base){
      if(typeof base!=='string')return [];
      return last.all().map(row=>JSON.parse(row.value))
        .find(r=>r.report?.revision===base || r.failedDraft===base)?.resultDependencies??[];
    },
    async recentQueries(request, calculationKey) {
      const scope=await verifiedQueryScope();
      if(!scope)return [];
      const rows=db.prepare('SELECT value FROM queries WHERE scope=? ORDER BY rowid')
        .all(scope.hash);
      const current=rows.map(row=>JSON.parse(row.value));
      const recent=new Set([...current.slice(-3),
        ...current.filter(r=>r.kind==='DELIVERY' && r.registration).slice(-12)]);
      // Include earlier pages of this exact query family even outside the recent
       // delivery list. Scope, artifact and typed cache checks below still apply.
       if(typeof request?.sql==='string'){
         const family=queryWindow(request,[])?.family;
         if(family)for(const r of current.filter(r=>r.window?.family===family && !r.sampleScope).slice(-12))
           recent.add(r);
       }
       const parent=this.reportDependencies(request?.base);
      const requested=JSON.stringify([request,parent]);
      const valid=[];
      let verified=false;
      for(const summary of current){
        if(!recent.has(summary) && !(calculationKey && summary.calculationKey===calculationKey)
            && !(summary.resultTable &&
            (requested.includes(summary.resultTable.slice(2)) ||
             requested.includes(JSON.stringify(summary.resultRef.path)))))continue;
        if(summary.inventoryIdentity!==scope.before){
          if(!verified && !await verifyRemount(scope))return [];
          verified=true;
          summary.inventoryIdentity=scope.before;
          db.prepare('UPDATE queries SET value=? WHERE scope=? AND path=?')
            .run(JSON.stringify(summary),scope.hash,summary.resultRef.path);
        }
        delete summary.inventoryIdentity;
        const {path,sha256}=summary.resultRef;
        const live=await inspect(path).catch(()=>null);
        if(live?.sha256!==sha256)continue;
        if(summary.registration){
          const {outputs,digest}=summary.registration;
          const path='work/analysis/cache/'+digest+'.parquet';
          const deps=Object.entries(outputs).filter(([name])=>name!==summary.resultRef.path);
          deps.push([path,digest]);
          if(!(await Promise.all(deps.map(async ([name,hash])=>(await inspect(name).catch(()=>null))?.sha256===hash))).every(Boolean)){
            delete summary.resultTable;
            delete summary.registration;
          }
        }
        valid.push(summary);
      }
      return scope.before===await inventoryKey()?valid:[];
    },
    save(receipt) {
      insert.run(JSON.stringify(receipt));
      db.exec('DELETE FROM receipts WHERE seq <= (SELECT MAX(seq) FROM receipts)-32');
    },
    checks(sha, optional=false) {
      if (!/^[a-f0-9]{64}$/.test(sha)) throw Error('Invalid dashboard digest');
      const match = last.all().map(row=>JSON.parse(row.value)).find(r=>r.report?.sha256===sha);
      if (optional && !match?.report?.browserSteps?.length) return;
      if (!match?.report?.browserSteps?.length) throw Error('No matching dashboard revision. Supply explicit steps.');
      return match.report.browserSteps;
    },
    browser(entrySha256, receipt, project) {
      if (!/^[a-f0-9]{64}$/.test(entrySha256)) return;
      const history = last.all().map(row=>JSON.parse(row.value));
      const report = history.find(r=>r.report?.sha256===entrySha256)?.report;
      if (!report && !project?.path) return;
      const passed = receipt.status==='PASSED';
      const previousPass = history.find(r=>r.browserSha256===entrySha256 && r.status==='succeeded'
        && project?.check && r.viewport===receipt.viewport && r.projectSha256===project.projectSha256 && r.check===project.check);
      this.save({component:'browser',browserSha256:entrySha256,at:new Date().toISOString(),
        entry:project?.path,projectSha256:project?.projectSha256,check:project?.check,
        viewport:receipt.viewport,status:passed?'succeeded':'failed',steps:receipt.results?.length});
      if (!passed && report) return {selectors:report.selectors,options:report.optionExamples,
        rangeValues:report.rangeValues,steps:report.browserSteps,previousPass};
    },
    async datasets() {
      const results=[];
      for (const dir of ['output/result','work']) {
        const base='/workspace/'+dir;
        try {
          if (await realpath(base)!==base) continue;
          let scanned=0, inspected=0;
          for await (const entry of await opendir(base)) {
            if (++scanned>128 || inspected>=6) break;
            if (!entry.isFile() || !/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]{0,126}\.json$/u.test(entry.name)) continue;
            inspected++;
            const item=await inspect(dir+'/'+entry.name,true);
            for (const {rowsKey,...schema} of item?.arrays ?? []) {
              results.push({arguments:{rowsFile:item.path,rowsKey,rowsSha256:item.sha256},...schema});
              if (results.length===2) return results;
            }
          }
        } catch { /* Optional discovery must not invalidate execution. */ }
      }
      return results;
    },
    async status({outputsOnly=false}={}) {
      const receipts = last.all().map(row=>JSON.parse(row.value));
      const files = [];
      let partial = false;
      const directories={};
      for (const dir of ['work','output','output/result','output/chart','output/report']) {
        if(outputsOnly && dir==='work')continue;
        const base = '/workspace/'+dir;
        try {
          directories[dir]='unavailable';
          if (await realpath(base) !== base) { partial=true; continue; }
          directories[dir]='empty';
          let scanned=0, included=0;
          for await (const entry of await opendir(base)) {
            directories[dir]='nonempty';
            if (++scanned > 256 || included >= 12) { partial=true; break; }
            if(outputsOnly && entry.isDirectory() && !(dir==='output' && ['report','chart','result'].includes(entry.name)))partial=true;
            if (!entry.isFile() || !/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]{0,126}\.(?:py|json|html|md|png|xlsx|pdf|docx|csv|svg)$/u.test(entry.name)){
              if(outputsOnly && !entry.isDirectory())partial=true;
              continue;
            }
            const item = await inspect(dir+'/'+entry.name,!outputsOnly && files.filter(f=>f.arrays).length<2,outputsOnly);
            if (!item) {partial=true;continue;}
            if (item.path.endsWith('.py')) {
              const prior = receipts.find(r=>r.script === item.path);
              item.execution = !prior || !item.sha256 || !prior.sourceSha256 ? 'unknown'
                : prior.sourceSha256 === item.sha256 ? prior.status : 'changed';
            }
            if(item.sha256 && item.path.endsWith('.html')){
              const checks=new Map();
              for(const r of receipts){
                if(r.browserSha256===item.sha256 && r.entry===item.path && r.viewport && !checks.has(r.viewport))
                  checks.set(r.viewport,r.status);
              }
              if(checks.size)item.browserHistory=Object.fromEntries(checks);
            }
            files.push(item);
            included++;
          }
        } catch (err) { if (err.code === 'ENOENT') directories[dir]='missing'; else { directories[dir]='unavailable'; partial=true; } }
      }
      if(outputsOnly)return {files,partial};
      // Match by content even after a rename. Never report stale selectors for a changed file.
      const seen = new Set();
      const dashboards = [];
      for (const receipt of receipts) {
        const report = receipt.report;
        if (!report || seen.has(report.sha256)) continue;
        const paths = files.filter(f=>f.sha256===report.sha256).map(f=>f.path);
        if (!paths.length) continue;
        seen.add(report.sha256);
        const source=report.source;
        const current=source?.rowsFile && files.find(f=>f.path===source.rowsFile);
        const sourceState=!source?.rowsFile ? undefined : !current?.sha256 ? 'unknown'
          : source.rowsSha256===current.sha256 ? 'matched' : 'changed';
        const checks=[];
        for(const r of receipts){
          if(r.browserSha256!==report.sha256 || !paths.includes(r.entry) || !r.check ||
              checks.some(c=>c.viewport===r.viewport && c.path===r.entry)) continue;
          checks.push({path:r.entry,viewport:r.viewport,status:r.status,steps:r.steps,at:r.at});
          if(checks.length===3)break;
        }
        dashboards.push({paths,checks,revision:report.revision,browserBatch:paths.length?browserBatch(paths[0]):undefined,sha256:report.sha256,chartTypes:report.chartTypes,source,sourceState,
          liveMetrics:report.liveMetrics,bindings:report.bindings,selectors:report.selectors,browserSteps:report.browserSteps,
          optionExamples:report.optionExamples,rangeValues:report.rangeValues});
        if (dashboards.length===3) break;
      }
      const recent = receipts.slice(0,8).map(r=>r.report
        ? {...r,report:{path:r.report.path,sha256:r.report.sha256,revision:r.report.revision}} : r);
      return {inputs:await mountedInputs(),directories,files,receipts:recent,dashboards,partial};
    }
  };
}

// Observe successful MCP exchanges in this session, across model requests. Never
// skip a call or use this history to authorize access to a prior output.
// Track only contiguous, digest-verified pages within this MCP process.
// A page is not a whole file, and a complete file is not proof of source completeness.
export function pageCoverage(limit=64){
  const ends=new Map();
  const key=r=>JSON.stringify([r.path,r.sha256]);
  return {
    has:r=>!!r && ends.get(key(r))?.done===true,
    record(page){
      const id=key(page),last=ends.get(id);
      const end=page.offset+Buffer.byteLength(page.text);
      if(page.offset<=(last?.end??0) && end>(last?.end??0)){
        if(!last && ends.size>=limit)ends.delete(ends.keys().next().value);
        ends.set(id,{end,done:end===page.bytes});
      }
      const allPagesReturned=ends.get(id)?.done===true;
      return {...page,endOfFile:end===page.bytes,allPagesReturned,
        ...(allPagesReturned?{next:'All JSON bytes returned across pages. complete describes this page only. Use the registered resultTable; do not restart paging.'}:{})};
    }
  };
}

export function cycleObserver(limit=12){
  const history=[];
  let active;
  return (name,input,body)=>{
    const receipt=body?.content?.[0]?.text;
    if(typeof receipt!=='string'){
      history.length=0;active=undefined;return;
    }
    let data;
    try{data=JSON.parse(receipt);}catch{data=null;}
    const query=['analysis_query','analysis_explore'].includes(name);
    const failed=body.isError===true;
    // Only verified reuse shares identity with a successful calculation. The skip
    // counter and delivery hints change independently of the underlying evidence.
    const reuse=data?.status==='SKIPPED' && data.computation==='reused' &&
      data.analysisItem?.reason==='UNCHANGED_RESULT' && data.projectionCheck?.state!=='MISMATCH' &&
      data.analysisItem.evidence?.resultTable===data.resultTable &&
      data.analysisItem.evidence?.resultRef?.sha256===data.resultRef?.sha256;
    const verified=!failed && query && (data?.status==='SUCCEEDED'||reuse) && data.resultTable && data.resultRef?.sha256;
    // A new destination gets a new registration. Ignore it for loop feedback
    // only, never for execution, delivery, evidence or SQL cache identity.
    const named=verified && typeof input?.sql==='string' && typeof input.resultPath==='string'
      && !data.sampleScope && !data.scratch;
    const args=named?Object.entries(input).filter(([k])=>k!=='resultPath').sort(([a],[b])=>a.localeCompare(b)):input;
    const signature=createHash('sha256').update(JSON.stringify([name,args,failed,
      verified?[named?null:data.resultTable,data.resultRef.sha256,reuse?data.analysisItem.evidence.fields:data.fields,data.rows]:
      failed && query && data?.code==='SQL_EXECUTION_ERROR' && typeof data.detail==='string' ?
        [data.code,data.detail]:receipt])).digest('hex');
    const step={signature,name,failed,table:verified?data.resultTable:undefined};
    history.push(step);
    if(history.length>limit*3)history.shift();
    if(active && signature===active.pattern[active.count%active.pattern.length].signature){
      active.count++;
    }else{
      active=undefined;
      for(let n=1;n<=limit && n*2<=history.length;n++){
        const length=n===1?3:n*2;
        if(history.length<length)continue;
        const tail=history.slice(-length);
        if(!tail.slice(n).every((s,i)=>s.signature===tail[i].signature))continue;
        active={pattern:tail.slice(0,n),count:length};
        break;
      }
    }
    if(!active)return;
    return {period:active.pattern.length,cycles:Math.floor(active.count/active.pattern.length),
      ...(active.count%active.pattern.length?{partialPeriod:true}:{}),
      ...(active.pattern.some(s=>s.failed)?{repeatedErrors:true}:{}),
      tools:[...new Set(active.pattern.map(s=>s.name))],
      completed:[...new Set(history.slice(-active.pattern.length).map(s=>s.table).filter(Boolean))]};
  };
}

export function cycleReceipt(data,cycle,snapshot,canReport,verified=[]){
  const rule=snapshot?.platformRule;
  const observed=snapshot?.observed?.filter(x=>rule?.alternativeFormats.includes(x.path.split('.').at(-1)))??[];
  const delivery=rule?{minimum:rule.minimumReports,observed:observed.map(x=>x.path),
    pending:snapshot.partial?undefined:Math.max(0,rule.minimumReports-observed.length),
    partial:snapshot.partial}:undefined;
  const next=cycle.repeatedErrors?
    'The same sequence returned the same errors. Check the failing arguments and tool schema before retrying. Reuse completed results.':
    delivery?.pending && canReport?
    'Reports pending. Use runtime_python_frontend_generate_report with the completed tableRefs or custom code. Repeating these calls returns unchanged results.':
    'Repeated sequence with unchanged results. Check remaining deliverables. Use existing tableRefs, change the operation for new evidence, or finish if complete.';
  const feedback={cycle,delivery,next};
  if(data.sourceSemantics?.length && data.tool==='analysis.query' && !cycle.repeatedErrors){
    feedback.sources=data.sourceSemantics.map(({alias,displayName})=>({alias,displayName}));
    feedback.dictionary='Only for unknown codes: analysis_catalog({semantics:"'+feedback.sources[0].alias+'"}). Keep unmapped codes unchanged.';
  }
  if(data.reuseFeedback?.allPagesReturned)feedback.allPagesReturned=true;
  const repeated=cycle.completed??[];
  if(canReport && delivery?.pending && !cycle.repeatedErrors && data.computation==='reused'
      && !data.scratch && !data.sampleScope && data.tool==='analysis.query' && repeated.length){
    const registered=verified.filter(r=>r.kind==='DELIVERY' && r.registration && r.resultTable &&
      !r.sampleScope && r.rows>0 && r.rows<=2000);
    const inputs=repeated.map(id=>registered.find(r=>r.resultTable===id));
    // A long cycle can exceed the draft size. Still expose every verified
    // binding and its coverage without expanding the report or inventing sections.
    if(inputs.length>6 && inputs.some(Boolean)){
      feedback.completedResults=inputs.filter(Boolean).map(r=>({tableRef:r.resultTable,rows:r.rows,allPagesReturned:r.allPagesReturned}));
    }
    if(inputs.length<=6 && inputs.every(Boolean)){
      feedback.next='NO NEW DATA. Stop repeating the same SQL. The preview is not the row limit. Use the full registered tables below in FROM for missing measures, or edit the draft and call runtime_python_frontend_generate_report. Check scope and choose safe display fields before delivery.';
      feedback.completedResults=inputs.map(r=>({tableRef:r.resultTable,rows:r.rows,allPagesReturned:r.allPagesReturned}));
      feedback.otherResults=registered.filter(r=>!repeated.includes(r.resultTable)).slice(-4)
        .map(r=>({tableRef:r.resultTable,rows:r.rows,fields:r.fields.slice(0,6)}));
      if(inputs.every(r=>r.fields?.length && r.fields.every(k=>typeof k==='string' && k.trim() && k.length<=60))){
        feedback.draft={title:'Analysis',sections:inputs.map((r,i)=>({title:'Result '+(i+1),
          component:'ledger',tableRef:r.resultTable,fields:r.fields.slice(0,8)}))};
      }
    }
  }
  // Compact only a replay with an independent locator. Preserve incomplete
  // coverage, errors, new file deliveries, and evidence diagnostics in full.
  if(data.computation==='reused' && data.status==='SUCCEEDED' && data.resultTable && data.resultRef?.sha256 &&
      !data.sampleScope && !data.scratch && !data.outputs && !data.evidenceNote && !data.reuseCandidates &&
      data.reuseSource!=='verifiedBytes' && data.tool==='analysis.query'){
    const {status,tool,computation,reuseSource,resultTable,resultRef,rows,resultFormat}=data;
    // Code Mode reads these fields directly. A partial preview is still data.
    const projection={projectionCheck:data.projectionCheck,fields:data.fields,preview:data.preview,previewComplete:data.previewComplete===true,
      ...(data.pagination?{pagination:data.pagination}:{})};
    if(rows===0){
      const page=data.pagination;
      const full=page?.endOfResult && verified.find(r=>r.resultTable===page.resultTable &&
        r.registration && r.kind==='DELIVERY' && !r.sampleScope && !r.outerSelect?.constantRows &&
        r.rows>0 && r.rows===page.rows);
      if(full)feedback.unpagedResult={tableRef:full.resultTable,rows:full.rows,fields:full.fields?.slice(0,8)};
      return {status,tool,computation,reuseSource,resultTable,resultRef,rows,resultFormat,...projection,reuseFeedback:feedback};
    }
    if(feedback.draft && cycle.cycles>=2){
      // Distinguish a verified replay from a new partial preview. Keep the
      // machine-readable locator and the first draft, but don't echo the same
      // layout, dictionary and file advice on every subsequent cycle.
      const notice='重复查询已命中已有结果，未产生新数据。还有 '+delivery.pending+
        ' 份报告待交付。可直接用 tableRef 调用 runtime_python_frontend_generate_report，缺少计算时从结果表派生，或自定义代码。';
      const {completedResults,otherResults,draft}=feedback;
      const first=cycle.cycles===Math.max(2,Math.ceil(3/cycle.period)) && !cycle.partialPeriod;
      const reuseFeedback={cycle,delivery,...(first?{completedResults,otherResults}:{}),next:'runtime_python_frontend_generate_report or custom code',
        ...(feedback.allPagesReturned?{allPagesReturned:true}:{})};
      return {notice,status,tool,computation,reuseSource,resultTable,resultRef,rows,resultFormat,...projection,
        reportBinding:{tableRef:resultTable,tool:'runtime_python_frontend_generate_report',
          ...(first?{draft}:{})},reuseFeedback};
    }
    return {status,tool,computation,reuseSource,resultTable,resultRef,rows,resultFormat,
      ...(canReport?{reportBinding:{tableRef:resultTable,tool:'runtime_python_frontend_generate_report'}}:{}),
      ...projection,reuseFeedback:{...feedback,read:feedback.allPagesReturned||resultFormat==='parquet'?'Use tableRef':'files content by resultRef.path'}};
  }
  return {...data,cycleFeedback:feedback};
}

// Scope correction to one mounted binding. Never resolve by name alone or
// replace a valid reference, even when the caller uses a different SQL alias.
export function staleSnapshotBinding(input,catalog){
  if(!input.tables || typeof input.tables!=='object'||Array.isArray(input.tables))return;
  const token=/#template-binding-(\d+)-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}:/i;
  const key=s=>s.replace(token,'#template-binding-$1-:');
  const unknown=Object.entries(input.tables).filter(([,v])=>!catalog.some(r=>r.datasetReference===v));
  if(unknown.length!==1)return;
  const [alias,value]=unknown[0];
  if(typeof value!=='string'||!token.test(value))return;
  const matches=catalog.filter(r=>typeof r.datasetReference==='string' && token.test(r.datasetReference)
    && key(r.datasetReference)===key(value));
  if(matches.length===1 && matches[0].alias===alias)
    return {alias,datasetReference:matches[0].datasetReference};
}

export function priorBindingHint(input,receipt,prior,keyFor){
  if(receipt.code!=='SQL_EXECUTION_ERROR'||typeof input.sql!=='string'||input.reportPath)return;
  const m=/^Binder Error: Referenced column "([a-z_][a-z0-9_]*)" not found in FROM clause!\nCandidate bindings: ([^\n]+)/i.exec(receipt.detail);
  if(!m)return;
  const hits=[];
  for(const [,candidate] of [...m[2].matchAll(/"([a-z_][a-z0-9_]*)"/gi)].slice(0,8)){
    // Compare hashes only. Never submit a guessed correction or substitute
    // another result as the requested answer.
    const sql=input.sql.replace(new RegExp('\\b'+m[1]+'\\b','g'),candidate);
    if(sql===input.sql)continue;
    const key=keyFor({...input,sql}).calculationKey;
    const r=prior.find(q=>q.registration && q.kind==='DELIVERY' && q.resultTable && !q.sampleScope && q.calculationKey===key);
    if(r)hits.push({candidate,tableRef:r.resultTable,rows:r.rows});
  }
  if(hits.length===1)return {unknown:m[1],...hits[0],
    next:'\u5df2\u6709\u7ed3\u679c\u4ec5\u5b57\u6bb5\u62fc\u5199\u4e0d\u540c\u3002\u8bf7\u6838\u5b9e\u5b57\u6bb5\u542b\u4e49\uff0c\u5339\u914d\u65f6\u76f4\u63a5\u5f15\u7528 tableRef\uff0c\u65e0\u9700\u91cd\u8dd1\u3002\u5f53\u524d SQL \u672a\u6210\u529f\u3002'};
}

// Remove only a redundant closing brace between complete top-level
// objects or before the final bracket. Never modify quoted evidence.
function trimSectionClosers(text,limit){
  const stack=[],parts=[];
  let start=0,quoted=false,last='';
  for(let i=0;i<text.length;i++){
    const c=text[i];
    if(quoted){
      if(c==='\\')i++;
      else if(c==='"')quoted=false;
      continue;
    }
    if(/\s/.test(c))continue;
    if(c==='"')quoted=true;
    else if(c==='['||c==='{')stack.push(c);
    else if(c==='}' && stack.length===1 && stack[0]==='[' && last==='}'){
      if(parts.length>=limit || !/^\s*(?:,\s*\{|\])/.test(text.slice(i+1)))return text;
      parts.push(text.slice(start,i));
      start=i+1;
    }else if(c==='}'||c===']'){
      if(stack.pop()!==(c==='}'?'{':'['))return text;
    }
    last=c;
  }
  return parts.join('')+text.slice(start);
}

// Drop a trailing comma only after a value, never inside strings or sparse arrays.
function trimReportCommas(text){
  let quoted=false,last='',start=0;
  const parts=[];
  for(let i=0;i<text.length;i++){
    const c=text[i];
    if(quoted){
      if(c==='\\')i++;
      else if(c==='"'){quoted=false;last=c;}
      continue;
    }
    if(/\s/.test(c))continue;
    if(c==='"')quoted=true;
    if(c===',' && !['[','{',',',':',''].includes(last)){
      let j=i+1;
      while(j<text.length && /\s/.test(text[j]))j++;
      if(text[j]===']'||text[j]==='}'){
        parts.push(text.slice(start,i));
        start=i+1;
      }
    }
    last=c;
  }
  return parts.join('')+text.slice(start);
}

export function reportSections(value,field='sections'){
  if(typeof value!=='string')return value;
  const limit=field==='changes'?32:20;
  const invalid=(reason,position)=>{
    const location=Number.isInteger(position)?' at offset '+position:'';
    return Object.assign(Error(field+' must be a JSON array of 1-'+limit+' objects. '+reason+location+'.'),
      {field,position});
  };
  if(value.length>131072)throw invalid('Encoded input exceeds 131072 characters');
  let sections;
  try{sections=JSON.parse(value);}
  catch(original){
    // A serialized array may include the outer tool object's closing delimiter inside
    // the field. Require an independently valid array before discarding it.
    const text=value.trimEnd();
    if(/[\]}]$/.test(text) && text.trimStart().startsWith('[')){
      try{
        const candidate=JSON.parse(text.slice(0,-1));
        if(Array.isArray(candidate))sections=candidate;
      }catch{} // Continue with the existing bounded repairs.
    }
    if(sections===undefined){
      // Do not cross a property boundary or repair truncated output.
      const repaired=value.replace(/("conclusion"\s*:\s*")((?:[^"\\]|\\.|(?<=[\p{L}\p{N}])"[\p{L}\p{N}][^"\\{}\[\]\r\n:]{0,127}"(?=[\p{L}\p{N}]))*)("(?=\s*[,}]))/gu,
        (_,start,text,end)=>start+text.replace(/\\.|"/gu,x=>x==='"'?'\\"':x)+end);
      try{sections=JSON.parse(repaired);}catch{
        try{sections=JSON.parse(trimSectionClosers(trimReportCommas(repaired),limit));}catch{
          const offset=/position (\d+)/.exec(original.message);
          const incomplete=/unexpected end|unterminated/i.test(original.message);
          throw invalid(incomplete?'Incomplete JSON':'Invalid JSON syntax',offset?Number(offset[1]):incomplete?value.length:undefined);
        }
      }
    }
  }
  // Decode at most one extra serialization layer and one exact field wrapper.
  // A sibling key might carry a binding or a revision. Never discard it.
  if(typeof sections==='string'){
    try{sections=JSON.parse(sections);}catch{throw invalid('Invalid nested JSON');}
  }
  if(sections && !Array.isArray(sections) && Object.keys(sections).length===1 &&
     Array.isArray(sections[field]))sections=sections[field];
  // A single structured patch is unambiguous. Never guess missing syntax or targets.
  if(field==='changes' && sections?.set && typeof sections.set==='object' &&
     !Array.isArray(sections.set) && Object.keys(sections).every(k=>['set','section','chart','replace'].includes(k)))
    sections=[sections];
  if(!Array.isArray(sections))throw invalid('Expected an array');
  if(!sections.length||sections.length>limit)throw invalid('Received '+sections.length+' items');
  const bad=sections.findIndex(s=>!s||typeof s!=='object'||Array.isArray(s));
  if(bad>=0)throw invalid('Item '+(bad+1)+' is not an object');
  return sections;
}

// Per task MCP process. Only decisions about immutable, SDK-verified receipts.
// No text similarity, mutable commands, or model-declared claims as cache keys.
export function analysisBoundary(config={}) {
  const limit=(n,d)=>Number.isSafeInteger(+n)&&+n>0?+n:d;
  const duplicate=limit(config.duplicate,2), repair=limit(config.repair,3);
  const observations=new Map();
  function record(key,signature) {
    const last=observations.get(key);
    const count=last?.signature===signature?last.count+1:1;
    observations.delete(key);
    observations.set(key,{signature,count});
    if(observations.size>256)observations.delete(observations.keys().next().value);
    return count;
  }
  return {
    verified(key,r) {
      if(!r.resultRef?.sha256 || !r.resultTable || r.scratch || r.sampleScope ||
          r.status!=='SUCCEEDED')return;
      const count=record(key,JSON.stringify([r.resultTable,r.resultRef.sha256,r.rows,r.fields]));
      if(count<=duplicate || r.computation!=='reused')return;
      return {status:'SKIPPED',reason:'UNCHANGED_RESULT',observations:count,
        evidence:{resultTable:r.resultTable,resultRef:r.resultRef,rows:r.rows,fields:r.fields},
        missing:'No new evidence from this request. This does not imply missing data.',
        resume:'Use the registered table directly or change the question or evidence. Finish independent items and disclose unresolved gaps.'};
    },
    failure(key,code,detail) {
      if(!['INVALID_REQUEST','DATASET_NOT_FOUND','SQL_EXECUTION_ERROR'].includes(code)||!detail)return;
      return record(key,JSON.stringify([code,detail]));
    },
    blocked(key) {
      const last=observations.get(key);
      if(!last||last.count<repair)return;
      return {status:'FAILED',reason:'UNCHANGED_SQL_ERROR',observations:last.count,
        evidence:JSON.parse(last.signature)[0],detail:String(JSON.parse(last.signature)[1]).slice(0,768),missing:'A corrected statement or new binding',
        resume:'Change the failing input or use new evidence. Only this unchanged request is paused. Continue other items.'};
    }
  };
}

// A skipped recomputation still has a verified result. Preserve the original
// complete small projection for Code Mode without re-reading data or growing a page.
export function verifiedReplayPreview(r){
  const projection={fields:r.fields,preview:r.preview,previewComplete:true,...(r.pagination?{pagination:r.pagination}:{})};
  if(r.status==='SUCCEEDED' && r.computation==='reused' && r.resultRef?.sha256 && r.resultTable &&
     !r.scratch && !r.sampleScope && r.projectionCheck?.state==='OUTPUT_MATCH' &&
     r.previewComplete===true && Array.isArray(r.preview) && r.preview.length===r.rows &&
     Buffer.byteLength(JSON.stringify(projection))<=2048)return projection;
  return {previewComplete:false};
}

export function itemLedger(db){
  db.exec('CREATE TABLE IF NOT EXISTS analysis_items(goal TEXT PRIMARY KEY, body TEXT NOT NULL)');
  const states=['COMPLETED','SKIPPED','BLOCKED','FAILED'];
  const fields=['goal','status','reason','missing','evidence','resume'];
  return item=>{
    if(item!==undefined){
      if(!item||!states.includes(item.status)||Object.keys(item).some(k=>!fields.includes(k))||
         fields.some(k=>typeof item[k]!=='string'||item[k].length>(k==='goal'?120:400)||
         (!item[k].trim() && (item.status!=='COMPLETED'||!['missing','resume'].includes(k)))))
        throw Error('Expected goal, status, reason, missing, evidence and resume as short plain text. State absence explicitly.');
      db.prepare('INSERT OR REPLACE INTO analysis_items(goal,body) VALUES(?,?)')
        .run(item.goal.trim(),JSON.stringify(item));
    }
    return db.prepare('SELECT body FROM analysis_items ORDER BY rowid DESC').all().map(row=>JSON.parse(row.body));
  };
}
