// This entry point runs ONLY in the networkless OCI child, with no task mounts.
import {rasterMime} from './browser-bundle.mjs';
import {spawn} from 'node:child_process';
import {setTimeout as wait} from 'node:timers/promises';

const origin='https://preview.invalid';
const mime={html:'text/html',js:'text/javascript',mjs:'text/javascript',css:'text/css',json:'application/json',svg:'image/svg+xml'};
const csp="default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-src 'none'";
const short=value=>String(value).slice(0,240);
async function inspect({path,files,steps=[],viewport='desktop',diagnostics=false}) {
 const batch=Array.isArray(viewport);
 const views=batch?viewport:[viewport];
 if(!views.length||views.length>3||new Set(views).size!==views.length||
    views.some(v=>!['desktop','tablet','phone'].includes(v)))throw Error('Unknown viewport');
 // Chromium's namespace sandbox is unavailable under the locked-down OCI policy.
 // Use a private pipe, never expose a DevTools socket or load a file URL.
 const chrome=spawn('/usr/bin/chromium',['--headless','--no-sandbox','--no-zygote','--single-process',
  '--disable-software-rasterizer','--disable-crash-reporter','--disable-breakpad','--disable-gpu','--disable-background-networking',
  '--disable-extensions','--disable-sync','--no-first-run','--no-default-browser-check','--renderer-process-limit=1',
  '--user-data-dir=/tmp/preview','--remote-debugging-pipe','about:blank'],
  {stdio:['ignore','ignore','ignore','pipe','pipe'],env:{HOME:'/tmp',PATH:'/usr/bin:/bin',LANG:'C.UTF-8'}});
 const pending=new Map();
 let errors, logs, results, dependencies, evidence;
 function trace(kind,location){
  if(!evidence || evidence.events.length>=8)return;
  const url=String(location?.url??'').split(/[?#]/)[0];
  evidence.events.push({kind,file:url.startsWith(origin+'/')?short(url.slice(origin.length+1)):'(inline or external)',
   ...(Number.isInteger(location?.lineNumber)?{line:location.lineNumber+1,column:(location.columnNumber??0)+1}:{})});
 }
 let sequence=0,sessionId,buffer='',loaded;
 const failure=message=>{if(errors.length<10)errors.push(short(message));};
 function call(method,params={}){
  const id=++sequence;
  return new Promise((resolve,reject)=>{
   pending.set(id,{resolve,reject});
   chrome.stdio[3].write(JSON.stringify({sessionId,id,method,params})+'\0');
  });
 }
 function event({method,params:p,id,result,error,sessionId:s}){
  if(id){
   const request=pending.get(id);
   pending.delete(id);
   if(error)request?.reject(Error(short(error.message)));else request?.resolve(result);
   return;
  }
  if(!sessionId||s!==sessionId)return;
  if(method==='Page.loadEventFired')loaded?.();
  if(method==='Runtime.exceptionThrown'){
   const e=p.exceptionDetails;
   trace('exception',e.stackTrace?.callFrames?.[0]??e);
   failure((e.exception?.description??e.text)+' @'+(e.lineNumber+1));
  }
  if(method==='Runtime.consoleAPICalled'){
   if(['error','assert','warning'].includes(p.type))trace(p.type,p.stackTrace?.callFrames?.[0]);
   const text=p.args.slice(0,5).map(a=>short(a.value??a.description??a.type)).join(' ');
   if(p.type==='error'||p.type==='assert')failure(text);
   else if(logs.length<5)logs.push(short(text));
  }
  if(method==='Page.javascriptDialogOpening'){
   failure('Unexpected dialog: '+p.message);
   void call('Page.handleJavaScriptDialog',{accept:false}).catch(()=>{});
  }
  if(method==='Fetch.requestPaused'){
   const url=new URL(p.request.url);
   let key;
   try{key=decodeURIComponent(url.pathname.slice(1));}catch{}
   const extension=key?.split('.').pop().toLowerCase();
   const imageType=rasterMime.get(extension);
   const type=imageType||mime[extension];
   const send=options=>call('Fetch.fulfillRequest',{requestId:p.requestId,...options}).catch(e=>failure(e.message));
   if(url.origin===origin&&Object.hasOwn(files,key)&&typeof type==='string'&&typeof files[key]==='string'){
    dependencies.add(key);
    void send({responseCode:200,responseHeaders:[{name:'Content-Type',value:imageType||type+'; charset=utf-8'},
     {name:'X-Content-Type-Options',value:'nosniff'},
     {name:'Content-Security-Policy',value:csp}],body:imageType?files[key]:Buffer.from(files[key]).toString('base64')});
   }else{
    if(url.pathname!=='/favicon.ico'){
     trace('unavailable',p.request);
     failure('Unavailable resource '+url.pathname);
    }
    void send({responseCode:404,body:''});
   }
  }
 }
 chrome.stdio[4].setEncoding('utf8');
 chrome.stdio[4].on('data',chunk=>{
  buffer+=chunk;
  if(buffer.length>8*1024*1024){chrome.kill('SIGKILL');return;}
  let end;
  while((end=buffer.indexOf('\0'))>=0){
   const packet=buffer.slice(0,end);buffer=buffer.slice(end+1);
   event(JSON.parse(packet));
  }
 });
 async function render(viewport){
  const sizes=new Map([['desktop',[1200,800]],['tablet',[768,1024]],['phone',[390,844]]]);
  const [width,height]=sizes.get(viewport);
  if(!Array.isArray(steps)||steps.length>40||typeof files?.[path]!=='string')throw Error('Invalid preview');
  errors=[];logs=[];results=[];dependencies=new Set([path]);loaded=null;
  evidence=diagnostics===true?{events:[]}:undefined;
  const started=Date.now();
  const {targetId}=await call('Target.createTarget',{url:'about:blank'});
  ({sessionId}=await call('Target.attachToTarget',{targetId,flatten:true}));
  await Promise.all(['Page','Runtime','Fetch'].map(domain=>call(domain+'.enable')));
  if(views.length>1){
   await call('Storage.clearDataForOrigin',{origin,storageTypes:'all'});
   await call('Network.setCacheDisabled',{cacheDisabled:true});
  }
  await call('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:1,mobile:viewport!=='desktop'});
  const ready=new Promise(resolve=>{loaded=resolve;});
  await call('Page.navigate',{url:origin+'/'+path.split('/').map(encodeURIComponent).join('/')});
  await ready;
  const loadedAt=Date.now();
  // Generated reports publish quality after layout. Allow two actual paints
  // for ResizeObserver and font metrics. Keep the legacy delay for other pages.
  const readyReport=await call('Runtime.evaluate',{returnByValue:true,timeout:500,
   expression:'Boolean(window.reportQuality?.resourceVersion && document.getElementById("report-spec"))'});
  if(readyReport.result?.value){
   await Promise.race([call('Runtime.evaluate',{awaitPromise:true,expression:
    'new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done(true))))'}),wait(180)]);
  }else await wait(180);
  const seenDiagnostics=new Set();
  async function checkBindings(){
   const diagnostic=await call('Runtime.evaluate',{returnByValue:true,timeout:500,
    expression:'('+bindingDiagnostics.toString()+')()'}).catch(()=>null);
   const warnings=diagnostic?.result?.value;
   if(!Array.isArray(warnings))return;
   for(const message of warnings){
    if(seenDiagnostics.has(message))continue;
    seenDiagnostics.add(message);
    failure(short(message));
   }
  }
  for(const step of steps){
   if(batch&&step.viewport!==undefined&&step.viewport!==viewport)continue;
   const {action,selector='',value=''}=step;
   if(typeof selector!=='string'||selector.length>240||typeof value!=='string'||value.length>512)throw Error('Invalid step');
   if(!selector.trim()&&action!=='reload'&&action!=='route'){
    failure('Step '+(results.length+1)+': CSS selector required for '+action);break;
   }
   if(action==='reload'){
    // Wait for a new document, not an old element still visible during navigation.
    const {frameTree:{frame}}=await call('Page.getFrameTree');
    const ready=new Promise(resolve=>{loaded=resolve;});
    await call('Page.reload',{ignoreCache:true});
    const complete=await Promise.race([ready.then(()=>true),wait(4000,false,{ref:false})]);
    const {frameTree:{frame:next}}=await call('Page.getFrameTree');
    if(!complete||!next.loaderId||next.loaderId===frame.loaderId){failure('Page reload did not complete');break;}
    results.push({action,selector,actual:'reloaded'});
    continue;
   }
   if(action==='route'){
    const expected=new URL(value,origin);
    if(!value.startsWith('/')||expected.origin!==origin||!Object.hasOwn(files,decodeURIComponent(expected.pathname.slice(1))))
     throw Error('Expected a bundled route');
    let actual;
    for(let i=0;i<25;i++){
     const {frameTree}=await call('Page.getFrameTree');
     actual=frameTree.frame.url+(frameTree.frame.urlFragment??'');
     if(actual===expected.href)break;
     await wait(60);
    }
    if(actual!==expected.href){failure('Expected route '+value);break;}
    results.push({action,selector,actual:value});
    continue;
   }
   const expression='('+probe.toString()+')('+JSON.stringify({action,selector,value:action==='value'?step.value:value})+')';
   const response=await call('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true,userGesture:true});
   if(response.exceptionDetails){failure('Step '+(results.length+1)+': '+response.exceptionDetails.exception?.description);break;}
   const actual=response.result?.value;
   if(action==='press'){
    const code={Enter:13,Space:32,Escape:27,ArrowDown:40,ArrowUp:38}[value];
    if(!Number.isInteger(code)||actual!==value){failure('Invalid key or target');break;}
    const key=value==='Space'?' ':value;
    const text=value==='Enter'?'\r':value==='Space'?' ':'';
    await call('Input.dispatchKeyEvent',{type:text?'keyDown':'rawKeyDown',key,code:value,
     windowsVirtualKeyCode:code,text,unmodifiedText:text});
    await call('Input.dispatchKeyEvent',{type:'keyUp',key,code:value,windowsVirtualKeyCode:code});
   }else if(action==='click'&&Number.isFinite(actual?.x)&&Number.isFinite(actual?.y)){
    for(const type of ['mousePressed','mouseReleased'])await call('Input.dispatchMouseEvent',
     {type,x:actual.x,y:actual.y,button:'left',clickCount:1});
   }else if(typeof actual!=='string'){failure('Invalid interaction result');break;}
   results.push({action,selector,actual:typeof actual==='string'?short(actual):'clicked'});
   if(['click','fill','press'].includes(action))await wait(90);
   if(action==='click'||action==='press')await checkBindings();
  }
  await checkBindings();
  const images=await call('Runtime.evaluate',{returnByValue:true,
   expression:'Array.from(document.images).filter(i=>i.currentSrc&&i.complete&&!i.naturalWidth).length'});
  if(images.result?.value>0)failure('Undecodable images: '+images.result.value);
  const quality=await call('Runtime.evaluate',{returnByValue:true,timeout:500,expression:
    "document.querySelector('script#report-spec[type=\"application/json\"]')?.textContent.includes('resourceVersion') && !window.reportQuality ? false : document.getElementById('spec-quality') ? [document.getElementById('spec-quality').textContent.slice(0,180),Array.from(document.querySelectorAll('article section')).filter(s=>s.scrollWidth>s.clientWidth+2).length,window.reportQuality?.resourceVersion,window.reportQuality?.warnings,window.reportQuality?.repairs] : null"});
  const check=quality.result?.value;
  let reportQuality;
  if(check===false)failure('ReportSpec did not finish rendering. Check the page script and component errors.');
  if(Array.isArray(check)){
    if(check[1])failure('Report section overflow: '+check[1]+'. Use full span or fewer fields.');
    const summary={action:'report-quality',selector:'#spec-quality',actual:short(check[0])};
    if(typeof check[2]==='string' && /^2-[a-f0-9]{16}$/.test(check[2])){
      summary.resourceVersion=check[2];
      const notes=items=>Array.isArray(items)?items.filter(x=>typeof x==='string').slice(0,8).map(x=>short(x.slice(0,96))):[];
      summary.warnings=notes(check[3]);
      summary.repairs=notes(check[4]);
    }
    // Automated quality checks are not user steps. Batch mode compacts step results.
    if(summary.resourceVersion)reportQuality=summary;
    else results.push(summary);
  }
  const {cssContentSize,cssVisualViewport}=await call('Page.getLayoutMetrics');
  const overflow=Math.max(0,Math.round(cssContentSize.width-cssVisualViewport.clientWidth));
  if(overflow>1){
   const diagnostic=await call('Runtime.evaluate',{returnByValue:true,expression:'('+overflowSources.toString()+')()'});
   const sources=diagnostic.result?.value;
   failure('Horizontal overflow: '+overflow+'px'+(sources?' at '+sources:''));
  }
  if(viewport!=='desktop'&&cssVisualViewport.clientWidth>width+1)failure('Layout wider than device; check viewport meta');
  if(evidence){
   evidence.loaded=dependencies.size;
   evidence.geometry={viewport:width,visibleWidth:cssVisualViewport.clientWidth,
    contentWidth:cssContentSize.width,scrollbarWidth:Math.max(0,width-cssVisualViewport.clientWidth)};
   if(results.length<steps.filter(s=>!s.viewport||s.viewport===viewport).length)
    evidence.failedStep=results.length+1;
   const geometry=await call('Runtime.evaluate',{timeout:350,returnByValue:true,
    expression:'('+layoutEvidence.toString()+')()'}).catch(()=>null);
   const nodes=geometry?.result?.value;
   if(Array.isArray(nodes))evidence.layout=nodes.slice(0,6).filter(v=>typeof v==='string').map(short);
  }
  const checkedAt=Date.now();
  const {data}=batch?{}:await call('Page.captureScreenshot',{format:'png'});
  sessionId=undefined;
  if(views.length>1)await call('Target.closeTarget',{targetId});
  return {status:errors.length?'FAILED':'PASSED',viewport,width,height,overflow,results,errors,logs,data,reportQuality,
    ...(evidence?{diagnostics:evidence}:{}),dependencies:[...dependencies],renderMs:Date.now()-started,
    timings:{loadMs:loadedAt-started,checksMs:checkedAt-loadedAt,captureMs:Date.now()-checkedAt}};
 }
 try{
  if(!Array.isArray(viewport))return await render(viewport);
  const reports=[];
  for(const view of views)reports.push(await render(view));
  return {status:reports.every(r=>r.status==='PASSED')?'PASSED':'FAILED',reports};
 }finally{chrome.kill('SIGKILL');}
}

// Report geometry, never cell contents. Ignore overflow clipped inside scrollable panels.
// Executed only inside the isolated preview. Return counts, never page data.
function bindingDiagnostics(){
 const warnings=[];
 if(!document.querySelector('canvas,svg,[_echarts_instance_]'))return warnings;
 const missing=v=>v==null || typeof v==='string' && /^(?:undefined|nan|[ ]*)$/i.test(v.trim());
 let cells=0, labels=0, charts=0;
 for(const cell of document.querySelectorAll('td,th')){
  if(++cells>4000)break;
  if(cell.getClientRects().length && /^(?:undefined|nan)$/i.test(cell.textContent.trim()))labels++;
 }
 if(labels)warnings.push('Invalid table values: '+labels+' (undefined/NaN). Check field names.');
 for(const el of document.querySelectorAll('[_echarts_instance_]')){
  if(++charts>24)break;
  if(!el.clientWidth || !el.clientHeight)continue;
  const option=window.echarts?.getInstanceByDom?.(el)?.getOption();
  if(!option)continue;
  for(const axis of [...(option.xAxis||[]),...(option.yAxis||[])]){
   if(axis.type==='category' && Array.isArray(axis.data) &&
      axis.data.some(item=>missing(item && typeof item==='object'?item.value:item))){
    warnings.push('Chart '+charts+': missing category label. Check x binding.');
    break;
   }
  }
  if(warnings.length>=4)break;
 }
 return warnings;
}

function overflowSources(){
 const edge=document.documentElement.clientWidth-window.scrollX;
 const found=[];
 const nodes=document.body?.getElementsByTagName('*');
 for(let i=0;nodes&&i<Math.min(nodes.length,2500);i++){
  const el=nodes[i],box=el.getBoundingClientRect();
  if(!box.width||box.right<=edge+1)continue;
  let clipped=false;
  for(let p=el.parentElement;p&&p!==document.body;p=p.parentElement){
   if(getComputedStyle(p).overflowX!=='visible'&&p.getBoundingClientRect().right<=edge+1){clipped=true;break;}
  }
  if(clipped)continue;
  const marker=el.id?'#'+el.id:el.classList[0]?'.'+el.classList[0]:'';
  found.push({right:box.right,label:el.localName+marker.slice(0,42)+' ('+Math.round(box.width)+'px)'});
  if(found.length>=80)break;
 }
 return [...new Set(found.sort((a,b)=>b.right-a.right).map(x=>x.label))].slice(0,3).join(', ');
}

// Evaluated in the page. Arguments are JSON data, never a model-supplied expression.
async function probe({action,selector,value}){
 for(let i=0;i<20;i++){
  const el=document.querySelector(selector);
  if(el){
   el.scrollIntoView({block:'center',inline:'nearest',behavior:'instant'});
   const box=el.getBoundingClientRect();
   const x=box.left+box.width/2,y=box.top+box.height/2;
   if(action==='bars'){
    if(el instanceof SVGRectElement)throw Error('Select the chart container, not an individual bar: '+selector);
    let expected;
    try{expected=JSON.parse(value);}catch{throw Error('bars requires value as a JSON array of amounts');}
    if(!Array.isArray(expected)||!expected.length||expected.length>64||
       !expected.every(v=>Number.isFinite(v)&&v>=0))throw Error('Expected nonnegative bar values');
    const marks=[...el.querySelectorAll('rect[data-value]')];
    if(marks.length===expected.length){
     const heights=marks.map(mark=>mark.getBoundingClientRect().height);
     const maximum=Math.max(...expected);
     const scale=maximum===0?1:Math.max(...heights)/maximum;
     if(scale>0 && marks.every((mark,index)=>{
      const attr=mark.getAttribute('data-value'), amount=expected[index];
      return attr.trim()!==''&&Number(attr)===amount&&mark instanceof SVGRectElement&&
       (amount===0?mark.height.baseVal.value===0&&heights[index]===0:heights[index]>0&&mark.getBoundingClientRect().width>0&&
        mark.checkVisibility({opacityProperty:true,visibilityProperty:true}))&&
       Math.abs(heights[index]-scale*amount)<=0.5;
     }))return JSON.stringify(expected);
    }
    if(i===19){
     const readings=marks.slice(0,6).map(mark=>[mark.getAttribute('data-value').slice(0,16),
      Number(mark.getBoundingClientRect().height.toFixed(2))]);
     throw Error('Chart '+selector.slice(0,36)+' has '+marks.length+' rect[data-value]; [amount,heightPx] '+
      JSON.stringify(readings)+' expected amounts '+JSON.stringify(expected));
    }
   }
   if(action==='value'&&el.matches('input,select,textarea')&&el.checkVisibility({opacityProperty:true,visibilityProperty:true})){
    if(value===undefined)throw Error('Missing expected value for '+selector+'; set step.value to a string. Observed '+JSON.stringify(el.value.slice(0,96)));
    if(el.value===value)return value;
    if(i===19)throw Error('Expected '+selector+' value '+JSON.stringify(value)+', got '+JSON.stringify(el.value.slice(0,96)));
   }
   if(action==='exact'||action==='text'){
    const visible=el.checkVisibility({opacityProperty:true,visibilityProperty:true});
    // SVG has no innerText. Only rendered labels count, never title/desc,
    // template definitions or hidden text. Keep split tspans in reading order.
    let text=el.innerText;
    if(el instanceof SVGElement){
     const labels=[];
     const nodes=document.createTreeWalker(el,NodeFilter.SHOW_TEXT);
     let previous=null;
     for(let node=nodes.nextNode();node;node=nodes.nextNode()){
      const parent=node.parentElement;
      if(!(parent instanceof SVGTextContentElement)||parent.closest('defs,clipPath,mask,pattern,symbol')||
         !parent.checkVisibility({opacityProperty:true,visibilityProperty:true}))continue;
      const label=parent.closest('text');
      if(!labels.length||label!==previous)labels.push('');
      labels[labels.length-1]+=node.data;
      previous=label;
     }
     text=labels.join('\n');
    }
    if(visible&&(action==='exact'?text?.trim()===value:text?.includes(value)))return action==='exact'?value:text.slice(0,240);
    if(i===19){
     if(!visible)throw Error('Hidden element '+selector);
     throw Error('Expected '+selector+' '+value+', got '+text?.trim().slice(0,96));
    }
   }
   if(action==='chart'&&box.width&&box.height&&el.checkVisibility({opacityProperty:true,visibilityProperty:true})){
    if(el instanceof SVGSVGElement){
     const marks=[...el.querySelectorAll('path,rect,circle,ellipse,polygon,polyline,line')].filter(mark=>{
      const bounds=mark.getBoundingClientRect();
      return (bounds.width||bounds.height)&&mark.checkVisibility({opacityProperty:true,visibilityProperty:true});
     });
     if(marks.length)return 'SVG marks: '+marks.length;
    }else if(el instanceof HTMLCanvasElement&&el.width&&el.height){
     const sample=document.createElement('canvas');
     sample.width=sample.height=64;
     const ctx=sample.getContext('2d',{willReadFrequently:true});
     ctx.drawImage(el,0,0,64,64);
     const pixels=new Uint32Array(ctx.getImageData(0,0,64,64).data.buffer);
     if(pixels.some(pixel=>pixel!==pixels[0]))return 'Canvas: nonuniform pixels';
    }
   }
   if(action==='press'){
    if(el.matches(':disabled')||!el.checkVisibility({opacityProperty:true,visibilityProperty:true}))throw Error('Unavailable '+selector);
    el.focus();
    if(document.activeElement!==el)throw Error('Not focusable '+selector);
    return value;
   }
   if(action==='click'||action==='fill'){
    if(el instanceof HTMLOptionElement)throw Error('Use fill on the parent select with an option value');
    const hit=document.elementFromPoint(x,y);
    if(el.matches(':disabled')||!el.contains(hit)){
     if(i<19){await new Promise(resolve=>setTimeout(resolve,60));continue;}
     if(el.matches(':disabled'))throw Error('Disabled control '+selector);
     if(!box.width||!box.height)throw Error('Hidden or empty control '+selector);
     throw Error('Blocked '+selector+' at center by '+(hit?.tagName||'outside viewport'));
    }
    if(action==='click')return {x,y};
    el.focus();
    const setter=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el),'value')?.set;
    if(!setter)throw Error('Not a form control');
    if(el instanceof HTMLSelectElement){
     const option=[...el.options].find(item=>item.value===value);
     if(!option||option.matches(':disabled'))throw Error('Unavailable option for '+selector);
    }
    setter.call(el,value);
    if(el.value!==value)throw Error('Control rejected value for '+selector);
    for(const type of ['input','change'])el.dispatchEvent(new Event(type,{bubbles:true}));
    return el.value;
   }
  }
  await new Promise(resolve=>setTimeout(resolve,60));
 }
 if(!document.querySelector(selector)){
  // HTML parsers recover from unclosed attribute quotes without a JS exception.
  const elements=document.getElementsByTagName('*');
  const ids=[];
  for(let i=0;i<Math.min(elements.length,3000);i++){
   const node=elements[i];
   const attr=node.getAttributeNames().find(name=>/["']/.test(name));
   if(attr&&/^#[\w-]+$/.test(selector)&&attr.toLowerCase().replace(/["']+$/,'')===selector.slice(1).toLowerCase()){
    throw Error('Missing selector '+selector+'; malformed HTML attribute on <'+node.localName+'>: '+attr.slice(0,64)+'; check attribute quotes');
   }
   if(selector.startsWith('#')&&node.id&&ids.length<6&&node.id.startsWith(selector.slice(1,4)))ids.push(node.id.slice(0,28));
  }
  if(action==='text' && selector.trim() && document.body?.innerText.includes(selector)){
   throw Error('Missing CSS selector. Visible text belongs in value; use selector "body" or a narrower CSS selector.');
  }
  throw Error('Missing selector '+selector+(ids.length?'; related IDs: '+ids.join(', '):''));
 }
 throw Error('Element present but not ready for '+action+' '+selector);
}

// Hints only: truncation and intentional scroll regions are not acceptance failures.
function layoutEvidence(){
 const hints=[];
 // SVG font-size is expressed in user units. The viewBox can shrink it
 // substantially even on pages with no horizontal overflow.
 for(const svg of Array.from(document.querySelectorAll('svg')).slice(0,16)){
  let smallest=Infinity;
  const boxes=[],pairs=[];
  for(const [index,text] of Array.from(svg.querySelectorAll('text')).slice(0,160).entries()){
   if(!text.checkVisibility({opacityProperty:true,visibilityProperty:true})||!text.textContent.trim())continue;
   const r=text.getBoundingClientRect();
   if(!r.width||!r.height)continue;
   const matrix=text.getScreenCTM();
   if(!matrix)continue;
   const size=parseFloat(getComputedStyle(text).fontSize)*Math.hypot(matrix.c,matrix.d);
   if(!Number.isFinite(size)||size<=0)continue;
   smallest=Math.min(smallest,size);
   // Report indices in document order, never copy label contents. Rotated
   // glyphs can have intersecting boxes even if the glyphs do not touch.
   for(const [other,b] of boxes){
    if(pairs.length>=3)break;
    if(Math.min(r.right,b.right)-Math.max(r.left,b.left)>1&&
       Math.min(r.bottom,b.bottom)-Math.max(r.top,b.top)>1)pairs.push(other+'/'+(index+1));
   }
   boxes.push([index+1,r]);
  }
  if(boxes.length)hints.push((svg.id?'#'+svg.id.slice(0,60):'svg')+' sampled text='+boxes.length+' min rendered font='+smallest.toFixed(2)+'px'+
   (pairs.length?' overlapping text boxes (1-based)='+pairs.join(','):''));
  if(hints.length>=3)break;
 }
 for(const e of Array.from(document.querySelectorAll('table,th,td,section,article,svg,canvas,[role],button,h1,h2,h3,[data-preview-required]')).slice(0,600)){
  const r=e.getBoundingClientRect();
  const style=getComputedStyle(e);
  if(!r.width||!r.height)continue;
  const clipped=e.scrollWidth>e.clientWidth+2&&['hidden','clip'].includes(style.overflowX);
  const outside=r.right>innerWidth+2||r.left< -2;
  if(!clipped&&!outside)continue;
  const id=e.id?'#'+e.id.slice(0,60):e.localName+':nth-child('+(Array.prototype.indexOf.call(e.parentNode.children,e)+1)+')';
  hints.push(id+' '+(clipped?'clipped':'outside viewport')+' x='+Math.round(r.x)+' width='+Math.round(r.width)+' content='+e.scrollWidth);
  if(hints.length===6)break;
 }
 return hints;
}

const deadline=setTimeout(()=>process.exit(124),25000);
try{
 let input='';
 process.stdin.setEncoding('utf8');
 for await(const chunk of process.stdin){
  input+=chunk;
  if(input.length>3000000)throw Error('Preview too large');
 }
 const request=JSON.parse(input);
 const started=Date.now();
 const receipt=await inspect(request);
 if(request.codegen===true&&receipt.status==='PASSED'&&request.steps?.length){
  if(Date.now()-started>11000)receipt.nativeReplay={status:'SKIPPED_BUDGET'};
  else try{
   const {record}=await import('./browser-codegen.mjs');
   receipt.nativeReplay=await record(request,{origin,csp,mime});
  }catch{receipt.nativeReplay={status:'UNAVAILABLE'};}
 }
 await new Promise(resolve=>process.stdout.write(JSON.stringify(receipt),resolve));
}catch(error){
 process.stdout.write(JSON.stringify({status:'UNAVAILABLE',error:short(error.message)}));
}finally{clearTimeout(deadline);}
