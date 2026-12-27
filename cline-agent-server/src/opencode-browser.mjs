import {fileTools,plan,validate} from './file-assist.mjs';
import {createInterface} from 'node:readline';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {open,realpath,mkdir,writeFile,link,unlink} from 'node:fs/promises';
import {bundle} from './browser-bundle.mjs';
import {reviewReport} from './report-review.mjs';
import {resolve} from 'node:path';
import {randomUUID,createHash} from 'node:crypto';
import {constants} from 'node:fs';
import {frames} from './oci-shell-wire.mjs';
const tool={name:'test',description:'Offline work/ or output/ HTML; page-relative assets. Fresh browser per call. CSS steps: fill input/select by value (not option click), reload, value checks persistence in same call. press Enter/Space/Escape/ArrowUp/ArrowDown, text contains, exact equals, route checks pathname+query+hash, bars checks SVG rect data-value and heights against JSON number array.',
 inputSchema:{type:'object',required:['path'],additionalProperties:false,properties:{
  path:{type:'string'},assets:{type:'array',items:{type:'string'},maxItems:16,description:'List all local dependencies (JS, CSS, images, JSON) relative to the HTML file. Omit only for self-contained pages. No automatic file discovery.'},
  viewport:{type:'string',enum:['desktop','tablet','phone']},
  steps:{type:'array',maxItems:40,items:{type:'object',required:['action'],additionalProperties:false,
   properties:{action:{type:'string',enum:['click','fill','press','text','exact','chart','bars','route','reload','value']},selector:{type:'string',
     description:'CSS selector, never visible text. For chart target the canvas or svg itself, not its container. exact compares element text, not attributes. Match attributes in CSS, e.g. [data-ready="1"] canvas. For bars select the parent SVG or chart container, not individual rects.'},
    value:{type:'string',description:'Expected text, input or option value, key, route, or JSON number array for bars.'}}}}
 }}};

// An MCP section can be larger than a model token count. Keep the independent
// request envelope and file byte limits, and count Unicode code points as JSON Schema does.
// Advertise a conservative section size for analysis. A character count is
// not a token count. Leave room for JSON, tool metadata and non-ASCII text.
// Preserve the transport ceiling for already generated, complete requests.
const sectionLimit=16*1024;
const outputTokens=process.argv.includes('--output-tokens')?Number(process.argv[process.argv.indexOf('--output-tokens')+1]):undefined;
const targetIndex=process.argv.indexOf('--chunk-target');
const target=targetIndex>0?Number(process.argv[targetIndex+1]):undefined;
const sectionSize=Number.isSafeInteger(outputTokens)&&outputTokens>0
  ? Math.min(sectionLimit, target??sectionLimit, Math.max(1, Math.floor(outputTokens/2))) : sectionLimit;
const scripts=Number.isSafeInteger(outputTokens) && outputTokens>0 && process.argv.includes('--work-scripts');
// A complete, valid MCP call may exceed the preferred generation size.
// Keep a separate transport ceiling; never reconstruct a truncated call.
const acceptedSize=scripts||targetIndex>0?sectionLimit:sectionSize;
const analysisSections=scripts||process.argv.includes('--sections-only');
const chunkTool={name:'chunk',description:`Write HTML, CSS, JS${analysisSections?', Markdown, JSON, text, CSV, SVG':''}${scripts?', or Python source under work/':''} in resumable sections (target ${sectionSize} characters). Numbered sections: part starts at 1; final=true publishes a new file atomically. Legacy direct create without hash; append with previous sha256. Omit content for current hash and tail. Stale writes rejected.`,
 inputSchema:{type:'object',additionalProperties:false,required:['path'],properties:{
  path:{type:'string'},content:{type:'string',minLength:1,maxLength:acceptedSize},sha256:{type:'string'},part:{type:'integer',minimum:1,maximum:128},final:{type:'boolean'}}}};

// Pin each directory before descending. Recursive mkdir on an unchecked path
// could follow a workspace symlink before the final file identity check.
async function openSection(path,flags,create,publish){
 const parts=path.split('/');
 const name=parts.pop();
 const directory=constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW;
 let parent=await open('/workspace',directory);
 try{
  for(const part of parts){
   const child='/proc/self/fd/'+parent.fd+'/'+part;
   if(create){
    try{await mkdir(child,{mode:0o700});}
    catch(error){if(error.code!=='EEXIST')throw error;}
   }
   const next=await open(child,directory);
   await parent.close();
   parent=next;
  }
  const base='/proc/self/fd/'+parent.fd+'/';
  if(publish){
   const temp=base+'.section-'+randomUUID();
   const fd=await open(temp,'wx',0o600);
   try{
    await fd.writeFile(publish);await fd.sync();
    await link(temp,base+name);
   }finally{await fd.close();await unlink(temp);}
   return;
  }
  return await open(base+name,flags|constants.O_NOFOLLOW|constants.O_NONBLOCK,0o600);
 }finally{await parent.close();}
}

// The parent supplies a private directory outside the workspace. No tool
// argument can select it. Commit each acknowledged part before returning.
const digest=data=>createHash('sha256').update(data).digest('hex');
let journal;
function store(kind){
 if(!journal)return new Map();
 const query=journal.prepare('SELECT data,checksum FROM sections WHERE kind=? AND path=?');
 const save=journal.prepare('INSERT OR REPLACE INTO sections(kind,path,data,checksum) VALUES(?,?,?,?)');
 return {
  get(path){
   const row=query.get(kind,path);
   if(!row)return;
   if(row.checksum!==digest(JSON.stringify([kind,path,row.data])))throw Error('Section record checksum mismatch');
   return JSON.parse(row.data);
  },
  set(path,value){
   const data=JSON.stringify(value);
   save.run(kind,path,data,digest(JSON.stringify([kind,path,data])));
  },
  delete(path){journal.prepare('DELETE FROM sections WHERE kind=? AND path=?').run(kind,path);},
  get size(){return journal.prepare('SELECT count(*) AS n FROM sections WHERE kind=?').get(kind).n;},
  keys(){return journal.prepare('SELECT path FROM sections WHERE kind=? ORDER BY rowid LIMIT 1').all(kind).map(r=>r.path).values();}
 };
}
const dirFlag=process.argv.indexOf('--draft-dir');
if(dirFlag>0){
 const dir=process.argv[dirFlag+1];
 if(process.getuid()!==10001||!dir.startsWith('/')||dir.startsWith('/workspace/')||dir==='/workspace'||await realpath(dir)!==dir)
  throw Error('Invalid draft directory');
 const {DatabaseSync}=await import('node:sqlite');
 journal=new DatabaseSync(dir+'/drafts.sqlite');
 journal.exec('PRAGMA busy_timeout=3000; PRAGMA synchronous=FULL; CREATE TABLE IF NOT EXISTS sections(kind TEXT,path TEXT,data TEXT,checksum TEXT,PRIMARY KEY(kind,path))');
}
const drafts=store('draft'), published=store('published');
async function writeChunk(args,name){
 if(!journal)return chunk(args);
 journal.exec('BEGIN IMMEDIATE');
 try{
  const result=await (assist?fileCall(name,args):chunk(args));
  journal.exec('COMMIT');
  return result;
 }catch(error){
  journal.exec('ROLLBACK');
  throw error;
 }
}
async function existingSection(path,part,content,final){
 let fd;
 try{fd=await openSection(path,constants.O_RDONLY,false);}
 catch(error){if(error.code==='ENOENT')return;throw error;}
 try{
  const prior=published.get(path);
  const info=await fd.stat();
  if(final&&prior?.part===part&&prior.last===digest(content)&&info.isFile()&&info.nlink===1&&
     info.size===prior.receipt.bytes&&digest(await fd.readFile())===prior.receipt.sha256)return prior.receipt;
  throw Error('File already exists. Numbered sections require a new path; edit the existing file in place.');
 }finally{await fd.close();}
}
function draftStatus(count){
 if(count>1)return {nextPart:count+1};
 return {nextPart:count+1,hint:'Draft only. Continue with the same path and nextPart as part. Set final=true on the last part before read, edit or execute.'};
}
async function section(path,content,part,final,composed=false){
 if(!Number.isSafeInteger(part)||part<1||part>128||typeof final!=='boolean'||typeof content!=='string'
    ||(!composed&&[...content].length>acceptedSize))throw Error('Invalid numbered section');
 const parts=drafts.get(path)??[];
 if(!parts.length){
  const receipt=await existingSection(path,part,content,final);
  if(receipt)return receipt;
 }
 if(part===128&&!final)throw Error('Section 128 must be final');
 if(!parts.length&&drafts.size>=8)throw Error('Too many open drafts');
 if(part>parts.length+1 || (part<=parts.length&&(content!==parts[part-1]||final))){
  const reason=part>parts.length+1?'Missing':'Conflicting';
  throw Error(reason+' section; next part '+(parts.length+1)+'; committed bytes '+Buffer.byteLength(parts.join(''))+
    '; path alone returns draft tail');
 }
 const next=part<=parts.length?parts:[...parts,content];
 const data=next.join('');
 if(Buffer.byteLength(data)>2097152)throw Error('File exceeds 2 MiB');
 const receipt={status:'PASSED',path,published:final,bytes:Buffer.byteLength(data),
  sha256:digest(data),...(!final?draftStatus(next.length):{})};
 if(final){
  try{await openSection(path,0,true,data);}
  catch(error){if(error.code==='EEXIST')drafts.delete(path);throw error;}
  if(published.size>=128)published.delete(published.keys().next().value);
  published.set(path,{part,last:digest(content),prefix:digest(parts.join('')),receipt});
  drafts.delete(path);
 }else drafts.set(path,next);
 return receipt;
}

function checkPath(path){
 if(typeof path!=='string'||path.length>400||!/^(work|output)\//.test(path)
    ||(!/\.(html|js|mjs|css)$/.test(path) && !(analysisSections && /\.(md|json|txt|csv|svg)$/.test(path)) && !(scripts && path.startsWith('work/') && path.endsWith('.py')))
    ||!path.split('/').every(part=>/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]*$/u.test(part)))throw Error('Invalid web section path');
}
async function chunk({path,content,sha256,part,final}){
 checkPath(path);
 if(content!==undefined&&(typeof content!=='string'||!content.length||!content.isWellFormed()||[...content].length>acceptedSize))
  throw Error('Invalid web section content');
 if(part!==undefined||final!==undefined){
  if(sha256!==undefined){
   const parts=drafts.get(path)??[];
   const prior=published.get(path);
   const replay=!parts.length && final===true && prior?.part===part && prior?.prefix===sha256;
   if(!replay && (!Number.isSafeInteger(part) || part<2 || part>parts.length+1 ||
       sha256!==digest(parts.slice(0,part-1).join(''))))
    throw Error('Draft prefix mismatch; path alone returns current draft tail and nextPart');
  }
  return section(path,content,part,final===undefined?false:final);
 }
 const draft=drafts.get(path);
 if(draft){
  if(content!==undefined||sha256!==undefined)throw Error('Numbered draft active; next part '+(draft.length+1));
  return {status:'PASSED',path,published:false,...draftStatus(draft.length),sha256:digest(draft.join('')),tail:draft.join('').slice(-480)};
 }
 const file=resolve('/workspace',path);
 const create=content!==undefined&&sha256===undefined;
 const flags=content===undefined?constants.O_RDONLY:constants.O_RDWR|constants.O_APPEND|(create?constants.O_CREAT|constants.O_EXCL:0);
 const fd=await openSection(path,flags,create);
 try{
  const info=await fd.stat();
  if(!info.isFile()||info.nlink!==1||info.size>2097152||
     await realpath('/proc/self/fd/'+fd.fd)!==file)throw Error('Invalid web file');
  const before=await fd.readFile();
  const hash=createHash('sha256').update(before);
  if(content!==undefined){
   if(!create&&sha256!==hash.copy().digest('hex')){
    // A response can be lost after fsync. Acknowledge exactly that append once.
    const bytes=Buffer.from(content);
    if(before.length>=bytes.length && before.subarray(-bytes.length).equals(bytes) &&
        createHash('sha256').update(before.subarray(0,-bytes.length)).digest('hex')===sha256)
     return {status:'PASSED',path,bytes:before.length,sha256:hash.digest('hex'),alreadyApplied:true};
    throw Error('Stale section; inspect current hash before continuing');
   }
   if(before.length+Buffer.byteLength(content)>2097152)throw Error('Web file exceeds 2 MiB');
   await fd.writeFile(content);
   await fd.sync();
   hash.update(content);
  }
  return {status:'PASSED',path,bytes:before.length+Buffer.byteLength(content??''),sha256:hash.digest('hex'),
   ...(content===undefined?{tail:before.subarray(-480).toString()}: {})};
 }finally{await fd.close();}
}

const progressIndex = process.argv.indexOf('--progress-dir');
let progress, verifyBrowser;
if(progressIndex>0) {
 chunkTool.description='For SQL charts, runtime_python_frontend_generate_report accepts reportBinding.draft and embeds data and JS in one file. Use chunks for custom code. '+chunkTool.description;
 tool.description=tool.description.replace('Fresh browser per call.', 'Path alone checks registered SDK reports on desktop. Explicit steps or dashboardChecks:false override defaults. Successful checks reusable for 5 min per viewport and loaded assets.');
 tool.inputSchema.properties.steps.items.properties.viewport={
  ...tool.inputSchema.properties.viewport,description:'Optional for batches. Run this step only on the specified viewport.'};
 tool.inputSchema.properties.viewports={type:'array',items:tool.inputSchema.properties.viewport,
  minItems:1,maxItems:3,uniqueItems:true,description:'Multiple sizes in one browser. Shared steps, per-step viewport or SDK dashboardChecks. Isolated page per size.'};
 tool.inputSchema.properties.fresh={type:'boolean',description:'Bypass reuse. Single viewport runs capture a screenshot.'};
 tool.inputSchema.properties.dashboardChecks={type:'boolean',
  description:'Run the matching SDK dashboard filter, tab, range and reset checks together. Alternative to steps.'};
}
const desktopOnly=process.argv.includes('--desktop-only');
if(desktopOnly){
 const props=tool.inputSchema.properties;
 props.viewport.enum=['desktop'];
 if(props.viewports){
  props.viewports.maxItems=1;
  props.viewports.description='Desktop report preview only.';
  delete props.steps.items.properties.viewport;
 }
}
const codegen=process.argv.includes('--codegen');
const diagnostics=codegen||process.argv.includes('--diagnostics');
const recordings=new Map();
if(diagnostics)tool.description+=' Includes bounded console locations, unavailable resources and layout hints. Hints are not failures.';
if(codegen){
 tool.description+=' Single viewport, single file, 1-4 clicks with text/exact assertions ending with nonempty expected text: native Playwright action code and a session replay ID after verification. Check nativeReplay.status separately. Do not run returned code.';
 tool.inputSchema.properties.replay={type:'string',description:'Re-run a verified case on this same entry and viewport after changes. Omit steps.'};
}
async function run(args){
 const started=Date.now();
 if(args.replay!==undefined){
  const saved=recordings.get(args.replay);
  if(!saved||args.steps!==undefined||args.viewports!==undefined||args.dashboardChecks!==undefined||
     saved.path!==args.path||saved.viewport!==(args.viewport??'desktop'))throw Error('Expected a verified session case for this path and viewport');
  args={...args,steps:saved.steps,fresh:true};
 }
 const views=args.viewports??[args.viewport??'desktop'];
 if(!Array.isArray(views)||views.length<1||views.length>3||new Set(views).size!==views.length||
    views.some(v=>!['desktop','tablet','phone'].includes(v))||
    (args.viewports!==undefined&&(progressIndex<1||args.viewport!==undefined||!Array.isArray(args.viewports))))
   throw Error('Use viewport or 1-3 distinct viewports');
 // Older sessions can replay a saved desktop + phone batch. Never run
 // mobile-only assertions on desktop or claim a mobile check passed.
 const requested=desktopOnly?['desktop']:views;
 const project=await bundle({...args,viewport:args.viewports?requested:requested[0]});
 if(project.steps.some(step=>step.viewport!==undefined&&(!args.viewports||!views.includes(step.viewport))))
  throw Error('Step viewport must belong to the batch');
 if(desktopOnly)project.steps=project.steps.filter(step=>!step.viewport||step.viewport==='desktop');
 const implicit=progressIndex>0 && args.dashboardChecks===undefined && args.steps===undefined;
 if(args.dashboardChecks===true || implicit){
  if(progressIndex<1 || args.steps?.length)throw Error('Use dashboardChecks alone on an authorized dashboard');
  progress ??= await (await import('./analysis-progress.mjs')).progressStore(process.argv[progressIndex+1]);
  const {applyReportChecks}=await import('./analysis-progress.mjs');
  applyReportChecks(project,args,progress);
 }
 if(progressIndex>0)verifyBrowser ??= (await import('./analysis-progress.mjs')).dashboardHistory();
 const render=diagnostics?job=>execute({...job,input:JSON.stringify({
  ...JSON.parse(job.input),diagnostics:true,...(codegen?{codegen:true}:{})
 })}):execute;
 const receipt=verifyBrowser?await verifyBrowser(project,args.fresh,render):await render(project);
 if(codegen&&receipt.nativeReplay?.status==='PASSED'&&receipt.status==='PASSED'&&!receipt.reused&&args.steps?.length){
  const saved={path:args.path,viewport:args.viewport??'desktop',steps:args.steps};
  const id=digest(JSON.stringify(saved));
  if(recordings.size>=16)recordings.delete(recordings.keys().next().value);
  recordings.set(id,saved);
  receipt.nativeReplay.replay=id;
 }
 if(progressIndex>0){
  for(const report of receipt.reports??[receipt]){
   if(report.reused||!report.viewport)continue;
   // A batch reports pass counts, not repeated page text or console output.
   const compact=receipt.reports && report.status==='PASSED';
   const steps=project.steps.filter(step=>!step.viewport||step.viewport===report.viewport)
    .map(({viewport,...step})=>step);
   report.checkSha256=digest(JSON.stringify([project.projectSha256,report.viewport,steps]));
   try{
    progress ??= await (await import('./analysis-progress.mjs')).progressStore(process.argv[progressIndex+1]);
    const check=report.checkSha256;
    const controls=progress.browser(project.entrySha256,report,{...project,check});
    if(controls)report.dashboardControls=controls;
   }catch{report.progressSaved=false;}
   // Earlier successful assertions can contain entire table rows. Keep
   // the failure and step index intact instead of replaying them per viewport.
   if(receipt.reports && report.status==='FAILED' && Array.isArray(report.results)){
    report.verifiedSteps=report.results.length;
    delete report.results;
   }
   if(compact){
    report.verifiedSteps=report.results.length;
    delete report.results;
    delete report.logs;
   }
  }
 }

 if(progressIndex>0 && receipt.status==='PASSED'){
  const {reportRule,outputSummary}=await import('./analysis-progress.mjs');
  const rule=reportRule(process.argv);
  receipt.outputSnapshot=await outputSummary(progress,rule);
  if(rule?.minimumReports===1 && project.path.startsWith('output/') && project.path.endsWith('.html')){
    try{
       progress ??= await (await import('./analysis-progress.mjs')).progressStore(process.argv[progressIndex+1]);
       receipt.businessReview=await progress.reviewDelivery(project.entrySha256);
     }catch{receipt.businessReview={business:'UNVERIFIED',signals:['reviewUnavailable']};}
     receipt.deliveryHint='Desktop check passed. If the requested report is complete, finish with a short answer now. No duplicate MD or JSON is required. Only create other files if requested. Recheck after any edit.';
  }
 }
 if((receipt.reports??[receipt]).some(report=>report.errors?.some(error=>String(error).startsWith('Unavailable resource ')))){
  receipt.assetHint='Check relative URLs and pass local dependencies in assets, including nested resources. Files outside the bundle are unavailable.';
 }
 if(progressIndex>0)reviewReport(project,receipt);
 receipt.elapsedMs=Date.now()-started;
 return {...receipt,entry:project.path,entrySha256:project.entrySha256};
}

async function execute({input,projectSha256},capture=true){
 const socket=createConnection({path:'/run/runtime-os/oci-shell/execution.sock',allowHalfOpen:true});
 let admitted=false;
 const queueTimer=setTimeout(()=>socket.destroy(Error('Browser not started: task Shell queue busy (8s)')),8000);
 const timer=setTimeout(()=>socket.destroy(Error('Browser execution deadline exceeded (42s including queue)')),42000);
 socket.on('error',()=>{});
 try{
  await once(socket,'connect');
  socket.end(JSON.stringify({liveness:true,argv:['--runtime-browser-v1'],environment:{},cwd:'/workspace'})+'\n'+input);
  const chunks=[];
  let size=0,exit;
  for await(const {channel,bytes} of frames(socket)){
   if(channel===4){admitted=true;clearTimeout(queueTimer);continue;}
   if(channel===3)exit=bytes[0];
   if(channel!==1)continue;
   size+=bytes.length;
   if(size>6*1024*1024)throw Error('Oversize preview');
   chunks.push(bytes);
  }
  if(!admitted)throw Error('Browser executor unavailable before admission');
  if(exit===124)throw Error('Browser rendering timed out');
  if(exit!==0)throw Error('Browser execution unavailable');
  const {data,...receipt}=JSON.parse(Buffer.concat(chunks).toString());
  if(data && capture){
   const png=Buffer.from(data,'base64');
   if(png.toString('hex',0,8)!=='89504e470d0a1a0a')throw Error('Invalid screenshot');
   const name='work/preview-'+randomUUID()+'.png';
   await mkdir('/workspace/work',{recursive:true});
   if(await realpath('/workspace/work')!=='/workspace/work')throw Error('Invalid workspace');
   await writeFile('/workspace/'+name,png,{flag:'wx',mode:0o600});
   receipt.screenshot=name;
   receipt.sha256=createHash('sha256').update(png).digest('hex');
  }
  return {...receipt,projectSha256};
 }finally{clearTimeout(queueTimer);clearTimeout(timer);socket.destroy();}
}


const assist=process.argv.includes('--file-assist');
const proactive=process.argv.includes('--proactive');
if(assist&&(!journal||!scripts))throw Error('File assistance needs an analysis draft store');
async function sourceText(path){
 checkPath(path);
 const draft=drafts.get(path);
 if(draft)return draft.join('');
 const fd=await openSection(path,constants.O_RDONLY,false);
 try{
  const info=await fd.stat();
  if(!info.isFile()||info.nlink!==1||info.size>2097152||
     await realpath('/proc/self/fd/'+fd.fd)!==resolve('/workspace',path))throw Error('Invalid source');
  const buffer=Buffer.alloc(info.size);
  if((await fd.read(buffer)).bytesRead!==info.size)throw Error('Source changed');
  return new TextDecoder('utf-8',{fatal:true,ignoreBOM:true}).decode(buffer);
 }finally{await fd.close();}
}


// Check only static local dependencies. Never fetch URLs or expose signed query strings.
async function references(path,data){
 const assets=[],issues=[];
 for(const match of data.matchAll(/<(?:script|img|link)\b[^>]*?\s(?:src|href)\s*=\s*["']([^"']*)["']/gi)){
  if(assets.length+issues.length>=16){issues.push('More than 16 references; check browser bundle');break;}
  const ref=match[1].split(/[?#]/)[0].replace(/^\.\//,'');
  if(!ref||/^data:/i.test(ref))continue;
  if(!/^[\p{L}\p{N}_./ -]{1,200}$/u.test(ref)||ref.startsWith('/')||ref.split('/').includes('..')){
   issues.push('Nonlocal or unsupported offline reference');continue;
  }
  let fd;
  try{
   fd=await openSection(path.slice(0,path.lastIndexOf('/')+1)+ref,constants.O_RDONLY,false);
   const stat=await fd.stat();
   if(!stat.isFile()||stat.nlink!==1)throw Error();
   assets.push(ref);
  }catch{issues.push('Check local asset '+ref);}
  finally{await fd?.close();}
 }
 return {assets,issues};
}
async function fileCall(name,args){
 const {path,part,parts,sha256,replaceSha256,fragments}=args;
 checkPath(path);
 const definition=availableTools.find(t=>t.name===name).inputSchema;
 if(definition.required.some(key=>args[key]===undefined)||Object.keys(args).some(k=>!Object.hasOwn(definition.properties,k)))
  throw Error('Check required fields: '+definition.required.join(', '));
 const draft=drafts.get(path);
 if(name==='prepare'||name==='inspect'){
  let state;
  try{
   const data=await sourceText(path);
   state={stage:draft?'DRAFT':'EXISTING',bytes:Buffer.byteLength(data),sha256:digest(data),
    ...(draft?{nextPart:draft.length+1}:{}),...(name==='inspect'?{tail:data.slice(-480)}:{})};
  }catch(e){if(e.code!=='ENOENT')throw e;state={stage:'NEW',bytes:0,nextPart:1};}
  if(name==='inspect')return {status:'PASSED',path,...state};
  const nativeWriteAllowed=!process.argv.includes('--no-write');
  const budget=plan(args,outputTokens,sectionSize,state.bytes);
  if(state.stage==='EXISTING')budget.recommendedStrategy='NATIVE_EDIT';
  else if(!nativeWriteAllowed&&budget.recommendedStrategy==='NATIVE_WRITE')budget.recommendedStrategy='CHUNKED_WRITE';
  return {status:'PASSED',path,...state,...budget,nativeWriteAllowed,
   availableStrategies:[...(nativeWriteAllowed?['NATIVE_WRITE']:[]),'NATIVE_EDIT','CHUNKED_WRITE','TEMPLATE_COMPOSE','PYTHON_GENERATE']};
 }
 if(name==='finalize'){
  if(!Number.isSafeInteger(parts)||parts<1||parts>127)throw Error('Invalid parts');
  if(!draft){
   const prior=published.get(path);
   if(prior?.receipt.sha256===sha256&&prior.part===parts+1&&prior.last===digest('')){
    const replay=await existingSection(path,parts+1,'',true);
    if(replay)return {...replay,alreadyApplied:true};
   }
   throw Error('No matching draft; inspect path');
  }
  const data=draft.join('');
  if(parts!==draft.length||digest(data)!==sha256)throw Error('Stale draft; inspect before finalize');
  let checked;
  try{checked=validate(path,data);}
  catch(e){return {status:'FAILED',code:'FILE_VALIDATION_FAILED',message:e.message.slice(0,360),
   path,sha256,parts,recovery:'Draft retained. Replace affected part with replaceSha256 or append missing content.'};}
  const resources=proactive&&path.endsWith('.html')?await references(path,data):undefined;
  return {...await section(path,'',parts+1,true),checked,resources};
 }
 if(!Number.isSafeInteger(part)||part<1||part>127)throw Error('Invalid part');
 let content=args.content;
 if(name==='compose'){
  if(!Array.isArray(fragments)||!fragments.length||fragments.length>32)throw Error('Invalid fragments');
  content='';
  for(const f of fragments){
   let value;
   if(typeof f?.text==='string'&&Object.keys(f).length===1)value=f.text;
   else{
    if(!f||f.path===path||Object.keys(f).length!==2||typeof f.sha256!=='string')throw Error('Expected text or source path and sha256');
    value=await sourceText(f.path);
    if(digest(value)!==f.sha256)throw Error('Source changed; inspect again');
   }
   if(Buffer.byteLength(content)+Buffer.byteLength(value)>2097152)throw Error('Composition exceeds 2 MiB');
   content+=value;
  }
 }
 if(typeof content!=='string'||!content.length||!content.isWellFormed()||
    (name==='append'&&[...content].length>acceptedSize))throw Error('Expected nonempty complete content');
 if(replaceSha256!==undefined){
  if(!draft||part>draft.length||typeof replaceSha256!=='string'||
    (draft[part-1]!==content&&digest(draft.join(''))!==replaceSha256))throw Error('Stale repair; inspect draft');
  draft[part-1]=content;
  const data=draft.join('');
  if(Buffer.byteLength(data)>2097152)throw Error('File exceeds 2 MiB');
  drafts.set(path,draft);
  return {status:'PASSED',path,published:false,bytes:Buffer.byteLength(data),sha256:digest(data),nextPart:draft.length+1};
 }
 const receipt=await section(path,content,part,false,name==='compose');
 if(proactive){
  delete receipt.hint;
  receipt.resume={nextPart:receipt.nextPart,finalize:{parts:receipt.nextPart-1,sha256:receipt.sha256}};
 }
 return receipt;
}

const availableTools=assist?fileTools(outputTokens,sectionSize,proactive,process.argv.includes('--html-report')):process.argv.includes('--sections-only')?[chunkTool]:process.argv.includes('--browser-only')?[tool]:[tool,chunkTool];
if(process.getuid()!==10001)throw Error('Restricted Worker required');
if(process.argv[2]==='--delivery-check'){
 const {deliveryCheck}=await import('./delivery-browser.mjs');
 console.log(JSON.stringify(await deliveryCheck(project=>execute(project,false),process.argv.includes('--allow-html-companion'),
   process.argv[3]==='--verified-desktop'?process.argv[4]:undefined)));
}else for await(const line of createInterface({input:process.stdin})){
 let request;
 try{
  request=JSON.parse(line);
  if(request.id===undefined)continue;
  let result;
  if(request.method==='initialize')result={protocolVersion:'2025-03-26',capabilities:{tools:{}},serverInfo:{name:'runtime-browser',version:'1.0.0'}};
  else if(request.method==='tools/list')result={tools:availableTools};
  else if(request.method==='ping')result={};
  else if(request.method==='tools/call'&&availableTools.some(t=>t.name===request.params.name)&&line.length<=32768){
   const receipt=await (request.params.name===tool.name?run:writeChunk)(request.params.arguments,request.params.name);
   if(request.params.name===chunkTool.name)receipt.nextSectionChars=sectionSize;
   result={isError:receipt.status!=='PASSED',content:[{type:'text',text:JSON.stringify(receipt)}]};
  }else throw Error('Unsupported request');
  console.log(JSON.stringify({jsonrpc:'2.0',id:request.id,result}));
 }catch(error){
  console.log(JSON.stringify({jsonrpc:'2.0',id:request?.id??null,error:{code:-32602,message:error.code?(assist?'File unavailable: ':'Preview unavailable: ')+error.code:error.message.slice(0,150)}}));
 }
}
