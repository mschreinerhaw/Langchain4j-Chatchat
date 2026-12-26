// Optional in the networkless preview image only. Never execute generated source.
import {createRequire} from 'node:module';
const require=createRequire(import.meta.url);

// The public MCP server accepts a Transport. Keep both ends inside this child.
async function connect(server){
 const pending=new Map();
 let sequence=0;
 const transport={
  async start(){},
  async close(){},
  async send(message){
   const p=pending.get(message.id);
   if(!p)return;
   pending.delete(message.id);
   if(message.error)p.reject(Error('MCP request failed'));
   else p.resolve(message.result);
  }
 };
 await server.connect(transport);
 const rpc=(method,params)=>new Promise((resolve,reject)=>{
  const id=++sequence;
  pending.set(id,{resolve,reject});
  transport.onmessage({jsonrpc:'2.0',method,params,id});
 });
 await rpc('initialize',{protocolVersion:'2025-03-26',capabilities:{},clientInfo:{name:'offline-preview',version:'1'}});
 transport.onmessage({jsonrpc:'2.0',method:'notifications/initialized'});
 return async(name,args)=>{
  const result=await rpc('tools/call',{name,arguments:args});
  if(result.isError)throw Error('Native action failed');
  const text=result.content.filter(c=>c.type==='text').map(c=>c.text).join('\n');
  const code=text.match(/^### Ran Playwright code\r?\n```[^\n]*\n([\s\S]*?)\r?\n```/m)?.[1];
  if(!code||code.length>1500)throw Error('Native code unavailable');
  return code;
 };
}

export async function record({path,files,steps,viewport='desktop'},{origin,csp,mime}){
 const size={desktop:[1200,800],tablet:[768,1024],phone:[390,844]}[viewport];
 const clicks=steps.filter(s=>s.action==='click').length;
 if(Array.isArray(viewport)||!size||Object.keys(files).length!==1||steps.length>40||
    !clicks||clicks>4||!['text','exact'].includes(steps.at(-1)?.action)||!steps.at(-1).value||
    steps.some(s=>!['click','text','exact'].includes(s.action)||typeof s.selector!=='string'||
      s.selector.includes('>>')||s.viewport))return {status:'UNSUPPORTED'};
 const {chromium}=require('playwright');
 const {expect}=require('playwright/test');
 const {createConnection}=require('@playwright/mcp');
 const browser=await chromium.launch({executablePath:'/usr/bin/chromium',timeout:3000,
  args:['--no-sandbox','--disable-gpu','--disable-dev-shm-usage',
   '--disable-software-rasterizer','--no-zygote','--single-process']});
 let server,step=0,timer;
 async function replay(){
  const context=await browser.newContext({viewport:{width:size[0],height:size[1]},serviceWorkers:'block',acceptDownloads:false});
  const url=origin+'/'+path.split('/').map(encodeURIComponent).join('/');
  await context.route('**/*',route=>route.request().url()===url&&route.request().resourceType()==='document'
   ?route.fulfill({contentType:mime.html+'; charset=utf-8',headers:{'Content-Security-Policy':csp},body:files[path]})
   :route.abort());
  server=await createConnection({codegen:'typescript',outputDir:'/tmp',browser:{isolated:false},
   snapshot:{mode:'none'},timeouts:{action:1200,navigation:2000}},async()=>context);
  const call=await connect(server);
  const actions=[await call('browser_navigate',{url})];
  const page=context.pages()[0];
  for(const s of steps){
   step++;
   if(s.action==='click'){
    actions.push(await call('browser_click',{target:s.selector}));
   }else{
    const loc=page.locator('css='+s.selector);
    try{
     await expect(loc).toBeVisible({timeout:1000});
     if(s.action==='exact')await expect(loc).toHaveText(s.value??'',{timeout:1000,useInnerText:true});
     else if(s.value)await expect(loc).toContainText(s.value,{timeout:1000,useInnerText:true});
    }catch{return {status:'FAILED',step};}
   }
  }
  return {status:'PASSED',language:'typescript',actions,assertions:steps.length-actions.length+1};
 }
 try{
  return await Promise.race([replay(),new Promise(resolve=>{
   timer=setTimeout(()=>resolve({status:'TIMEOUT'}),6500);
  })]);
 }catch{return {status:'UNAVAILABLE',step};}
 finally{
  clearTimeout(timer);
  await browser.close().catch(()=>{});
  await server?.close().catch(()=>{});
 }
}
