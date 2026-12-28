const {chromium}=require('playwright');
const {expect}=require('playwright/test');
const {createConnection}=require('@playwright/mcp');
const {allow}=require('./policy.cjs');
const {randomUUID,createHash}=require('node:crypto');
const fs=require('node:fs/promises');

async function client(context,tests,dir){
 const server=await createConnection({codegen:tests?'typescript':'none',outputDir:dir,
  browser:{isolated:false},timeouts:{action:4000,navigation:12000}},async()=>context);
 let next=0;
 const pending=new Map();
 const transport={async start(){},async close(){},async send(m){
  const cb=pending.get(m.id);
  if(cb){pending.delete(m.id);cb(m.result);}
 }};
 await server.connect(transport);
 const rpc=(method,params)=>new Promise(resolve=>{
  pending.set(++next,resolve);
  transport.onmessage({jsonrpc:'2.0',id:next,method,params});
 });
 await rpc('initialize',{protocolVersion:'2025-03-26',capabilities:{},clientInfo:{name:'granted-browser',version:'1'}});
 transport.onmessage({jsonrpc:'2.0',method:'notifications/initialized'});
 return {server,async call(name,args={}){
  const r=await rpc('tools/call',{name,arguments:args});
  if(!r||r.isError)throw Error('Action unavailable');
  return r.content.filter(x=>x.type==='text').map(x=>x.text).join('\n');
 }};
}

async function start(asset,tests,storageState){
 const entry=new URL(asset.url),policy=JSON.parse(asset.policy);
 const legacy=entry.protocol==='http:'&&asset.url===process.env.BROWSER_HTTP_ENTRY;
 if(entry.origin!==process.env.BROWSER_ORIGIN||(!legacy&&entry.protocol!=='https:')||entry.username||entry.password)throw Error('Origin not assigned');
 const dir=await fs.mkdtemp('/tmp/biz-');
 const args=['--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--disable-quic','--disable-background-networking','--proxy-server=http://127.0.0.1:8877','--proxy-bypass-list=<-loopback>'];
 if(process.env.BROWSER_SPKI)args.push('--ignore-certificate-errors-spki-list='+process.env.BROWSER_SPKI);
 const browser=await chromium.launch({executablePath:'/usr/bin/chromium',args,downloadsPath:dir});
 try{
 const context=await browser.newContext({viewport:{width:1440,height:900},acceptDownloads:true,serviceWorkers:'block',
  storageState:storageState?{cookies:storageState.cookies,origins:[]}:undefined});
 const page=await context.newPage();
 const native=await client(context,tests,dir);
 const edits=!tests&&asset.operationMode==='EDIT' ? new Set(asset.editRoutes.split(/\r?\n/)) : undefined;
 let editing=false;
 let auth=false,logged=asset.loginMode==='NONE',captcha=false,attempts=0,verification;
 let trace,stopReason;
 let imageCount=0,previousImage='',accountDenied=false;
 const maxImages=3;
 const files=new Map(),counts={blocked:0,errors:0,requests:0,failed:0};
 const cases=new Map();
 // Keep only bounded transport evidence; never retain URLs, payloads, credentials or query strings.
 const issues=new Map();
 function pageIssue(q,reason,status){
  if(!logged&&!auth||!['xhr','fetch'].includes(q.resourceType()))return;
  const url=new URL(q.url()), path=url.pathname;
  if(url.origin!==entry.origin||[policy.captchaCheck,policy.loginPost,...(policy.loginSteps||[])].includes(path))return;
  const method=q.method(),routeId=createHash('sha256').update(method+' '+path).digest('hex').slice(0,16);
  if(!reason){issues.delete(routeId);return;}
  const count=(issues.get(routeId)?.count||0)+1;
  issues.delete(routeId);
  issues.set(routeId,{method,routeId,reason,count,status});
  if(issues.size>8)issues.delete(issues.keys().next().value);
 }
 function pageEvidence(){
  const requests=[...issues.values()];
  if(!requests.length)return {};
  const blocked=requests.some(q=>q.reason==='PAGE_POLICY_BLOCKED');
  return {pageIssue:blocked?'PAGE_POLICY_BLOCKED':requests.at(-1).reason,
   recentRequestFailures:requests,
   requestGuidance:'Recent request failures may be unrelated to the current control. If the requested data failed to load or export is disabled, report the relevant blocker and preserve partial results. Do not retry unchanged blocked requests or probe unrelated pages.'};
 }
 page.on('console',m=>{if(m.type()==='error')counts.errors++;});
 page.on('pageerror',()=>counts.errors++);
 let expired=false,readSucceeded=false,loginInfo,redirected=false;
 const entryAuth=require('./entry-auth.cjs');
 context.on('response',r=>{
  if(r.status()>=400)counts.failed++;
  if(r.status()===401||r.status()===403){logged=false;expired=true;}
  if(r.ok()&&['xhr','fetch'].includes(r.request().resourceType())&&r.request().method()==='GET'&&
     new URL(r.url()).origin===entry.origin&&new URL(r.url()).pathname!==policy.captchaCheck)readSucceeded=true;
 });
 context.on('page',p=>{if(p!==page)p.close().catch(()=>{});});
 await context.routeWebSocket('**/*',ws=>ws.close());
 await context.route('**/*',async r=>{
  const q=r.request();counts.requests++;
  const tracked=trace?.track(q);
  if(!allow(q,entry,policy,auth,verification,logged&&editing?edits:undefined)){tracked?.denied();pageIssue(q,'PAGE_POLICY_BLOCKED');counts.blocked++;return r.abort().catch(()=>{});}
  // One approved request per hop. Never follow a redirect outside the policy.
  try{
   const res=await require('./fetch.cjs')(q);
   tracked?.response(res);
   pageIssue(q,res.status>=400?'PAGE_HTTP_ERROR':res.status>=300&&res.status<400&&res.status!==304?'PAGE_POLICY_BLOCKED':null,res.status);
   if(res.status>=300&&res.status<400){
    if(q.isNavigationRequest()&&q.frame()===page.mainFrame())redirected=true;
    counts.blocked++;await r.abort();
   }
   else await r.fulfill(res);
  }catch{tracked?.network();pageIssue(q,'PAGE_NETWORK_ERROR');counts.failed++;await r.abort().catch(()=>{});}
 });
 page.on('download',async d=>{
  try{
   if(!logged||files.size>=5)return await d.cancel();
   const path=await d.path(),size=(await fs.stat(path)).size;
   if(!size||size>4000000)return;
   const ext=d.suggestedFilename().split('.').pop().toLowerCase();
   if(!['csv','xlsx','xls','json','sql','txt','tsv','pdf'].includes(ext))return;
   const id=randomUUID();
   files.set(id,{path,id,size,ext});
  }catch{counts.failed++;}
 });
 const onForm=async()=>!!policy.password&&await page.locator(policy.password).first().isVisible();
 const ready=async()=>logged&&!await onForm()&&new URL(page.url()).origin===entry.origin;
 // A rejected session without a visible sign-in form cannot accept credentials.
 const inactive=async()=>expired&&!await onForm()
  ? {status:'OPEN_REQUIRED',reason:'SESSION_EXPIRED'}
  : {status:'LOGIN_REQUIRED'};
 async function sign(creds,answer){
  if(stopReason)return {status:'LOGIN_UNAVAILABLE',reason:stopReason,retryable:false};
  if(attempts>=3)return {status:'LOGIN_UNAVAILABLE',reason:'VERIFICATION_LIMIT',retryable:false};
  if(!policy.username||!policy.password||!policy.submit||!await onForm())return {status:'LOGIN_UNAVAILABLE',reason:'NO_LOGIN_FORM'};
  const hasImage=policy.code&&policy.image&&await page.locator(policy.code).first().isVisible();
  if((asset.captchaRequired||hasImage)&&!answer){
   if(!policy.code||!policy.image||asset.captchaType==='SMS')return {status:'HUMAN_REQUIRED'};
   if(imageCount>=maxImages)return {status:'LOGIN_UNAVAILABLE',reason:'VERIFICATION_LIMIT'};
   // Some sites rotate the image on account edits. Fill first and never re-fill on challenge submission.
   await page.locator(policy.username).fill(creds.username,{timeout:3000});
   await page.locator(policy.password).fill(creds.password,{timeout:3000});
   if(!await page.locator(policy.code).isVisible()){
    try{
     auth=true;
     await page.locator(policy.submit).click({timeout:4000});
     await page.locator(policy.code).waitFor({state:'visible',timeout:6000});
    }finally{auth=false;}
   }
   await page.waitForLoadState('networkidle',{timeout:2500}).catch(()=>{});
   const image=page.locator(policy.image);
   await image.waitFor({state:'visible',timeout:4000});
   await image.evaluate(img=>img.decode?.());
   const box=await image.boundingBox();
   if(!box||box.width>360||box.height>160||box.width<30)return {status:'LOGIN_UNAVAILABLE'};
   let png;
   for(let retry=0;retry<5;retry++){
    png=await image.screenshot({timeout:3000});
    if(createHash('sha256').update(png).digest('hex')!==previousImage)break;
    await page.waitForTimeout(250);
   }
   if(png.length>48000)return {status:'LOGIN_UNAVAILABLE'};
   const fingerprint=createHash('sha256').update(png).digest('hex');
   if(fingerprint===previousImage)return {status:'LOGIN_UNAVAILABLE',reason:'IMAGE_UNCHANGED'};
   previousImage=fingerprint;
   captcha=true;
   imageCount++;
   return {status:'HUMAN_REQUIRED',challenge:png.toString('base64'),refreshable:imageCount<maxImages};
  }
  if(answer&&!captcha)return {status:'DENIED'};
  captcha=false;
  attempts++;logged=false;
  let submitted=false;
  trace=require('./login-trace.cjs').loginTrace(entry,policy);
  try{
   if(!answer){
    await page.locator(policy.username).fill(creds.username,{timeout:3000});
    await page.locator(policy.password).fill(creds.password,{timeout:3000});
   }
   verification=answer;
   auth=true;
   if(answer)await page.locator(policy.code).fill(answer,{timeout:3000});
   await page.locator(policy.submit).click({timeout:4000});
   submitted=true;
   await page.locator(policy.password).waitFor({state:'hidden',timeout:14000});
   logged=true;captcha=false;expired=false;
   return {status:'AUTHENTICATED'};
  }catch{
   const warning=await page.locator('[role=alert]:visible,[aria-live]:visible').allInnerTexts().catch(()=>[]);
   const reason=redirected?'REDIRECT_REVIEW_REQUIRED':!submitted?'LOGIN_FORM_ERROR':trace.reason(warning.join(' '));
   if(reason==='ACCOUNT_NOT_ACCEPTED')accountDenied=true;
   const renewImage=['VERIFICATION_NOT_ACCEPTED','VERIFICATION_EXPIRED'].includes(reason);
   if(!renewImage)stopReason=reason;
   return {status:'LOGIN_FAILED',reason,retryable:false,
    guidance:'Do not repeat this submission. Explain the failure and wait for the operator.'};
  }
  finally{auth=false;verification=undefined;trace=undefined;}
 }
 // Keep the native accessibility refs. Surface code regions separately from
 // editor accessibility textboxes, which may be hidden behind the rendered text.
 // Re-read before export. IDs bind the visible cells and page, not a caller-supplied selector.
 const tableIds=new Map();
 async function visibleTables(credentials,requested){
  if(policy.allowXlsxExport!==true||!await ready())return [];
  const tables=await page.evaluate(()=>{
   const shown=el=>el.checkVisibility({checkOpacity:true,checkVisibilityCSS:true})&&
    !el.closest('[hidden],[aria-hidden="true"]')&&el.getBoundingClientRect().height>0&&el.getBoundingClientRect().width>0;
   const pages=[...document.querySelectorAll('[aria-current="page"]')].filter(shown).map(el=>el.innerText.trim()).filter(t=>/^\d{1,7}$/.test(t));
   const result=[];
   let budget=200000;
   for(const table of document.querySelectorAll('table')){
    if(!shown(table)||table.closest('[aria-busy="true"]')||table.rows.length>2001)continue;
    const rows=[],headers=[];
    let invalid=false;
    for(const row of table.rows){
     if(!shown(row))continue;
     const cells=[...row.cells].filter(shown);
     if(!cells.length)continue;
     if(cells.length>100||cells.some(c=>c.colSpan!==1||c.rowSpan!==1||c.querySelector('table,input[type=password]'))){invalid=true;break;}
     const values=cells.map(c=>c.innerText.trim());
     if(values.some(v=>v.length>8192)) {invalid=true;break;}
     if((budget-=values.join('').length+values.length*4)<0)return result;
     if(values.every(v=>!v))continue;
     (cells.every(c=>c.tagName==='TH')?headers:rows).push(values);
    }
    // Some grids render the fixed heading as a separate, adjacent table. Only join an unambiguous match.
    if(!invalid&&rows.length&&!headers.length){
     const container=table.parentElement?.parentElement;
     const pair=container?[...container.querySelectorAll('table')].filter(shown):[];
     if(pair.length===2&&pair[1]===table&&pair[0].rows.length===1){
      const cells=[...pair[0].rows[0].cells].filter(shown);
      if(cells.length===rows[0].length&&cells.every(c=>c.tagName==='TH'&&c.colSpan===1&&c.rowSpan===1))
       headers.push(cells.map(c=>c.innerText.trim()));
     }
    }
    if(!invalid&&rows.length&&headers.length<=1&&[...headers,...rows].every(r=>r.length===rows[0].length))
     result.push({headers,rows,page:pages.length===1?pages[0]:''});
    if(result.length>=10)break;
   }
   return result;
  });
  if(!await ready())return [];
  const visible=[];
  for(const [index,t] of tables.entries()){
   const serialized=JSON.stringify(t);
   if(Object.values(credentials).some(v=>v&&[...t.headers,...t.rows].some(row=>row.some(cell=>cell.includes(v)))))continue;
   const hash=createHash('sha256').update(index+':'+serialized).digest('hex');
   const id=tableIds.get(hash)||randomUUID();
   if(!requested){
    if(tableIds.size>=100&&!tableIds.has(hash))tableIds.delete(tableIds.keys().next().value);
    tableIds.set(hash,id);
   }
   if(requested===id)return {status:'OK',origin:'visible_table',ext:'xlsx',table:t};
   visible.push({id,position:index+1,rows:t.rows.length,columns:t.rows[0].length,page:t.page||'unknown',scope:'CURRENT_RENDERED_ROWS'});
  }
  return visible;
 }
 async function observe(credentials,offset=0,summary=false){
  const raw=await native.call('browser_snapshot');
  const match=raw.match(/\x60\x60\x60yaml\r?\n([\s\S]*?)\r?\n\x60\x60\x60/);
  if(!match||!await ready())return {status:'SNAPSHOT_UNAVAILABLE'};
  let text=match[1].replace(/^\s*- \/url:.*$/gm,'').replace(/https?:\/\/\S+/g,'[url]');
  for(const v of Object.values(credentials))if(v)text=text.replaceAll(v,'[redacted]');
  const regions=Array.from(text.matchAll(/^\s*- code\b[^\n]*?\[ref=(e\d+)\]/gm),m=>m[1]).slice(0,20);
  // Only navigation labels are eligible for chat feedback. Never forward input values or raw DOM.
  const safeName=value=>{
   const name=value.trim().replace(/\s+/g,' ');
   if(!/^[\p{L}\p{N} ._()（）·—|,-]{1,48}$/u.test(name)
     ||/password|token|secret|cookie|bearer|密码|口令|验证码|\d{6}|[A-Za-z0-9_-]{24}/i.test(name)
     ||Object.values(credentials).some(v=>v&&name.toLowerCase().includes(v.toLowerCase())))return '';
   return name;
  };
  // Only navigation roles from the same redacted snapshot can label an action.
  const targets={};
  let section='';
  for(const m of text.matchAll(/^\s*- (heading|tab|menuitem|navigation|link|button|treeitem) "([^"\n]{1,48})"([^\n]*)/gm)){
   const name=safeName(m[2]);
   if(!name)continue;
   if(!section&&m[1]==='heading')section=name;
   const ref=m[3].match(/\[ref=(e\d+)\]/)?.[1];
   if(ref&&Object.keys(targets).length<64)targets[ref]=name;
  }
  const labels=new Set();
  for(const m of text.matchAll(/^\s*- (?:heading|tab|menuitem|navigation|link|button|treeitem) "([^"\n]{1,48})"/gm)){
   const name=safeName(m[1]);
   if(name)labels.add(name);
   if(labels.size>=10)break;
  }
  const view={...pageEvidence(),navigationTargets:targets,pageView:{section,title:safeName(await page.title().catch(()=>'')),labels:[...labels]}};
  if(regions.length){
   view.codeRegions=regions;
   view.editorHelp='Code regions above are click targets. Accessibility textboxes may be hidden. To focus a code region, click with input.ref from codeRegions. copy_text takes no input and captures the focused editor; export_text takes input.id and input.fileName.';
  }
  // Do not renumber refs or change pagination between reads.
  text=text.replace(/^[ \t]*- generic \[ref=e\d+\]:?[ \t]*\r?\n/gm,'')
    .replace(/^[ \t]+- /gm,'- ').replace(/ \[cursor=pointer\]/g,'');
  if(summary){
   // Keep large trees and editor contents available via paged snapshots.
   const interactive=text.split('\n').filter(line=>/^- (?:button|textbox|searchbox|combobox|tab|link|treeitem|menuitem|code|option|listbox)\b/.test(line));
   view.controls=interactive.map(line=>line.slice(0,128)).join('\n').slice(0,2000);
   view.guidance='Partial controls only. snapshot reads the current page. Use input.ref for click/double_click, ref and text for type, key for press. open resets the session.';
   return view;
  }
  if(policy.allowXlsxExport===true){
   view.visibleTables=await visibleTables(credentials);
   if(view.visibleTables.length)view.exportHelp='For requested editable XLSX call export_xlsx with input.id from visibleTables and input.fileName. Current rendered rows only. Confirm page coverage.';
  }
  view.total=text.length;
  view.snapshot=text.slice(offset,offset+10000);
  if(offset+10000<text.length)view.nextOffset=offset+10000;
  return view;
 }
 async function renew(credentials,reason){
  if(accountDenied||!imageCount||imageCount>=maxImages||attempts>=3)return {status:'LOGIN_FAILED',reason:'VERIFICATION_LIMIT'};
  captcha=false;
  // Only use a non-submit button wrapping the configured image. Login POSTs stay disabled.
  const refresh=page.locator(policy.image).locator('xpath=ancestor::button[@type="button"][1]');
  if(await refresh.count()===1&&await refresh.isVisible()){
   await refresh.click({timeout:2500});
   await page.waitForLoadState('networkidle',{timeout:2500}).catch(()=>{});
  }else{
   await page.goto(asset.url,{waitUntil:'domcontentloaded',timeout:8000});
   await page.locator(policy.password).first().waitFor({timeout:4000});
  }
  await page.locator(policy.code).first().waitFor({timeout:2500}).catch(()=>{});
  if(!await page.locator(policy.code).first().isVisible())
   return {status:'LOGIN_FAILED',reason:'VERIFICATION_NOT_VISIBLE'};
  const fresh=await sign(credentials);
  if(fresh.challenge)fresh.reason=reason;
  return fresh;
 }
 async function run({action,input,credentials,workbook}){
  input=input||{};
  if(action==='open'){
   const home=storageState?.home;
   const resume=home && new URL(home).origin===entry.origin &&
    (home===entry.origin+entry.pathname||policy.read?.includes(new URL(home).pathname));
   try{await page.goto(resume?home:asset.url,{waitUntil:'domcontentloaded',timeout:18000});}
   catch(e){
    if(storageState)return {status:'RESTORE_UNCONFIRMED'};
    if(redirected)return {status:'DENIED',reason:'REDIRECT_REVIEW_REQUIRED'};
    throw e;
   }
   if(storageState&&!logged){
    await page.waitForLoadState('networkidle',{timeout:4000}).catch(()=>{});
    // Restore only a fresh page on the configured origin. Never transfer page history or files.
    if(!expired&&!await onForm()&&new URL(page.url()).origin===entry.origin&&
       (await page.locator('nav:visible,[role=menu]:visible,[role=tab]:visible,main:visible,header:visible,[role=menuitem]:visible').count()||
        readSucceeded&&await page.locator('a:visible').count()>=2)){
     logged=true;
     const view=await observe(credentials,0,true).catch(()=>null);
     if(view?.pageView&&await ready())return {status:'READY',...view};
     logged=false;
    }
    return {status:'RESTORE_UNCONFIRMED'};
   }
   if(logged)return {status:'READY'};
   await page.locator(policy.password).first().waitFor({timeout:7500}).catch(()=>{});
   if(!await onForm())await page.waitForLoadState('networkidle',{timeout:2000}).catch(()=>{});
   const detected=await entryAuth.inspect(page,entry,policy);
   loginInfo=detected.info;
   // Only a unique, reviewed GET plus a deployment-defined success marker may establish a federated session.
   const marker=process.env.BROWSER_AUTHENTICATED_SELECTOR;
   if(detected.link&&marker){
    await page.goto(detected.link,{waitUntil:'domcontentloaded',timeout:7500}).catch(()=>{});
    await page.locator(marker).first().waitFor({timeout:3000}).catch(()=>{});
    if(!expired&&!redirected&&new URL(page.url()).origin===entry.origin&&!await onForm()&&await page.locator(marker).first().isVisible()){
     logged=true;
     return {status:'READY',loginInfo:{...loginInfo,sso:'CONFIRMED'},...await observe(credentials,0,true)};
    }
    return {status:'DENIED',reason:'SSO_NOT_CONFIRMED',loginInfo};
   }
   if(!await onForm())return {status:'LOGIN_UNAVAILABLE',loginInfo,reason:redirected?'REDIRECT_REVIEW_REQUIRED':'NO_LOGIN_FORM'};
   return {status:'LOGIN_REQUIRED',loginInfo};
  }
  if(action==='login'){
   if(logged&&await ready())return {status:'READY'};
   if(expired&&!await onForm())return inactive();
   if(redirected||loginInfo?.sso==='APPROVED_LINK'&&process.env.BROWSER_AUTHENTICATED_SELECTOR)
    return {status:'DENIED',reason:'SIGN_IN_REVIEW_REQUIRED'};
   if(input.refreshImage===true&&captcha)return renew(credentials,'REFRESHED');
   const result=await sign(credentials,input.verification);
   if(input.verification&&result.status==='LOGIN_FAILED'&&
     ['VERIFICATION_NOT_ACCEPTED','VERIFICATION_EXPIRED'].includes(result.reason)&&imageCount<maxImages&&
     await onForm()&&await page.locator(policy.code).first().isVisible())
    return renew(credentials,result.reason);
   if(result.status==='AUTHENTICATED'){
    await page.waitForLoadState('networkidle',{timeout:2000}).catch(()=>{});
    const view=await observe(credentials,0,true).catch(()=>null);
    if(view?.pageView)Object.assign(result,view);
   }
   return result;
  }
  if(action==='captcha'&&captcha){
   if(asset.captchaType!=='IMAGE')return {status:'HUMAN_REQUIRED'};
   const image=await page.locator(policy.image).screenshot({timeout:3000});
   return {status:'HUMAN_REQUIRED',image:image.toString('base64')};
  }
  if(action==='answer'&&captcha&&typeof input.answer==='string')return sign(credentials,input.answer);
  if(action==='diagnostics')return {status:'OK',counts,...pageEvidence()};
  if(!await ready())return inactive();
  if(action==='exports')return {status:'OK',visibleTables:await visibleTables(credentials),...pageEvidence(),allowXlsxExport:policy.allowXlsxExport===true,files:[...files.values()].map(({id,size,ext,origin})=>({id,size,ext,origin:origin||'download'}))};
  if(action==='copy_text'){
   // Clipboard belongs to this session's private Chromium process. Never return
   // clipboard data as a tool message, or present a selection as a download.
   if(files.size>=5)return {status:'LIMIT'};
   const safe=await page.evaluate(()=>!document.querySelector('input[type=password]:focus')&&
    !!document.activeElement?.closest('textarea,[contenteditable=true],[role=textbox],[role=code]'));
   if(!safe)return {status:'FOCUS_EDITOR_REQUIRED'};
   await context.grantPermissions(['clipboard-read','clipboard-write'],{origin:entry.origin});
   let text;
   try{
    await page.evaluate(()=>navigator.clipboard.writeText(''));
    await page.keyboard.press('Control+a');
    await page.keyboard.press('Control+c');
    text=await page.evaluate(()=>navigator.clipboard.readText());
   }finally{
    await page.evaluate(()=>navigator.clipboard.writeText('')).catch(()=>{});
    await context.clearPermissions();
   }
   if(!text||Buffer.byteLength(text)>2000000||!await ready()||
      Object.values(credentials).some(v=>v&&text.includes(v)))return {status:'NO_SAFE_TEXT'};
   const id=randomUUID(),path=dir+'/'+id;
   await fs.writeFile(path,text,{flag:'wx',mode:0o600});
   files.set(id,{path,id,size:Buffer.byteLength(text),ext:'txt',origin:'selection'});
   return {status:'TEXT_CAPTURED',id,bytes:Buffer.byteLength(text),origin:'selection'};
  }
  if(action==='download'){
   if(workbook===true&&[...tableIds.values()].includes(input.id)){
    const value=await visibleTables(credentials,input.id);
    return Array.isArray(value)?{status:'TABLE_CHANGED',reason:'Refresh exports to verify current rows'}:value;
   }
   const f=files.get(input.id);
   if(!f)return {status:'DENIED'};
   const data=await fs.readFile(f.path);
   return {status:'OK',origin:f.origin||'download',data:data.toString('base64'),ext:f.ext,sha256:createHash('sha256').update(data).digest('hex')};
  }
  if(action==='snapshot'){
   const offset=Number.isSafeInteger(input.offset)?Math.max(0,input.offset):0;
   return {status:'OK',...await observe(credentials,offset)};
  }
  if(tests&&['verify','recheck'].includes(action)){
   const value=action==='recheck'?cases.get(input.id):input.text;
   if(!value||typeof value!=='string'||value.length>120)return {status:'DENIED'};
   await expect(page.getByText(value,{exact:true}).first()).toBeVisible({timeout:3000});
   const id=createHash('sha256').update(value).digest('hex');
   if(cases.size<16)cases.set(id,value);
   return {status:'PASSED',id:cases.has(id)?id:undefined};
  }
  let result;
  editing=!!edits&&['click','double_click','press','type'].includes(action);
  try{
  if(action==='press'&&['Enter','Tab','Escape','ArrowDown','ArrowUp'].includes(input.key))
   result=await native.call('browser_press_key',{key:input.key});
  else if(/^e[0-9]+$/.test(input.ref)){
   if(action==='click')result=await native.call('browser_click',{target:input.ref});
   if(action==='double_click')result=await native.call('browser_click',{target:input.ref,doubleClick:true});
   if(action==='context_menu')result=await native.call('browser_click',{target:input.ref,button:'right'});
   if(action==='hover')result=await native.call('browser_hover',{target:input.ref});
   if(action==='type'&&typeof input.text==='string'&&input.text.length<=512)
    result=await native.call('browser_type',{target:input.ref,text:input.text});
  }
  }finally{editing=false;}
  if(result===undefined)return {status:'DENIED'};
  const response=await ready()?{status:'OK'}:await inactive();
  if(!tests&&response.status==='OK'&&['click','double_click','press'].includes(action)){
   const view=await observe(credentials,0,true).catch(()=>null);
   if(view?.pageView)Object.assign(response,view);
  }
  if(tests&&action==='click'){
   const code=result.match(/### Ran Playwright code\s+\x60\x60\x60[^\n]*\n([^\n]{1,500})\n\x60\x60\x60/)?.[1];
   if(code&&!/https?:|token|secret|password/i.test(code)&&!Object.values(credentials).some(v=>v&&code.includes(v)))response.code=code;
  }
  return response;
 }
 async function loginState(){
  if(expired||!await ready())return null;
  const target=new URL(page.url());
  // Only the approved document path is reusable. Never retain fragment or search parameters.
  const home=target.origin===entry.origin&&!target.search&&
    (target.pathname===entry.pathname||policy.read?.includes(target.pathname))
    ?target.origin+target.pathname:undefined;
  return {cookies:await context.cookies(),home};
 }
 return {run,loginState,async close(){await browser.close();await native.server.close().catch(()=>{});await fs.rm(dir,{recursive:true,force:true});}};
 }catch(e){await browser.close();await fs.rm(dir,{recursive:true,force:true});throw e;}
}
module.exports={start};
