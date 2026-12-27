import {createInterface} from 'node:readline';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {mkdir,writeFile,realpath} from 'node:fs/promises';
import {bundle} from './browser-bundle.mjs';
import {reviewReport} from './report-review.mjs';
import {randomUUID,createHash} from 'node:crypto';
import {frames} from './oci-shell-wire.mjs';
const digest=value=>createHash('sha256').update(value).digest('hex');
const tool={name:'test',description:'Offline work/ or output/ HTML; page-relative assets. Fresh browser per call. CSS steps: fill input/select by value (not option click), reload, value checks persistence in same call. press Enter/Space/Escape/ArrowUp/ArrowDown, text contains, exact equals, route checks pathname+query+hash, bars checks SVG rect data-value and heights against JSON number array.',
 inputSchema:{type:'object',required:['path'],additionalProperties:false,properties:{
  path:{type:'string'},assets:{type:'array',items:{type:'string'},maxItems:16,description:'List all local dependencies (JS, CSS, images, JSON) relative to the HTML file. Omit only for self-contained pages. No automatic file discovery.'},
  viewport:{type:'string',enum:['desktop','tablet','phone']},
  steps:{type:'array',maxItems:40,items:{type:'object',required:['action'],additionalProperties:false,
   properties:{action:{type:'string',enum:['click','fill','press','text','exact','chart','bars','route','reload','value']},selector:{type:'string',
     description:'CSS selector, never visible text. For chart target the canvas or svg itself, not its container. exact compares element text, not attributes. Match attributes in CSS, e.g. [data-ready="1"] canvas. For bars select the parent SVG or chart container, not individual rects.'},
    value:{type:'string',description:'Expected text, input or option value, key, route, or JSON number array for bars.'}}}}
 }}};
const progressIndex = process.argv.indexOf('--progress-dir');
let progress, verifyBrowser;
if(progressIndex>0) {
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


const availableTools=[tool];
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
   const receipt=await run(request.params.arguments);
   result={isError:receipt.status!=='PASSED',content:[{type:'text',text:JSON.stringify(receipt)}]};
  }else throw Error('Unsupported request');
  console.log(JSON.stringify({jsonrpc:'2.0',id:request.id,result}));
 }catch(error){
  console.log(JSON.stringify({jsonrpc:'2.0',id:request?.id??null,error:{code:-32602,message:error.code?'Preview unavailable: '+error.code:error.message.slice(0,150)}}));
 }
}
