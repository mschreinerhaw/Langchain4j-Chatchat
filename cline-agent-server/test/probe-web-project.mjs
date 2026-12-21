// Run as 10001 in a disposable offline container with tmpfs /workspace and /tmp.
import {createHash} from 'node:crypto';
import {spawn,spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as delay} from 'node:timers/promises';
import {mkdir,readFile,symlink,stat,writeFile} from 'node:fs/promises';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';

import {deliveryCheck} from '../src/delivery-browser.mjs';
import {bundle} from '../src/browser-bundle.mjs';
const script=name=>fileURLToPath(new URL('../src/'+name+'.mjs',import.meta.url));
await mkdir('/workspace/work',{recursive:true});
let id=0;
function client(...args){
 const child=spawn(process.execPath,[script('opencode-browser'),...args],{stdio:['pipe','pipe','inherit']});
 const reader=createInterface({input:child.stdout})[Symbol.asyncIterator]();
 return {close:()=>child.stdin.end(),async interrupt(){
  const exit=once(child,'exit');
  child.kill('SIGKILL');
  assert.equal((await exit)[1],'SIGKILL');
 },async sectionLimit(){
  child.stdin.write(JSON.stringify({id:++id,method:'tools/list'})+'\n');
  const {result}=JSON.parse((await reader.next()).value);
  if(args.includes('--sections-only'))assert.deepEqual(result.tools.map(t=>t.name),['chunk']);
  const browser=result.tools.find(tool=>tool.name==='test');
  if(browser)assert.match(browser.inputSchema.properties.assets.description,/relative to the HTML/);
  return result.tools.find(tool=>tool.name==='chunk').inputSchema.properties.content.maxLength;
 },async send(path,content,sha256,discard=false,options={}){
  child.stdin.write(JSON.stringify({id:++id,method:'tools/call',params:{name:'chunk',arguments:{path,content,sha256,...options}}})+'\n');
  if(discard)return;
  const reply=JSON.parse((await reader.next()).value);
  if(reply.error)throw Error(reply.error.message);
  return JSON.parse(reply.result.content[0].text);
 }};
}
const entry='work/index.html',js='work/app.js',css='work/app.css';
await mkdir('/tmp/section-test',{mode:0o700});
const resume=()=>client('--output-tokens','4096','--work-scripts','--draft-dir','/tmp/section-test');
const restored='work/resume.py';
let reconnect=resume();
try{
 const first=await reconnect.send(restored,'x=42\n',undefined,false,{part:1});
 assert.match(first.hint,/final=true/);
 assert.equal(first.nextPart,2);
 await reconnect.interrupt();
 reconnect=resume();
 const draft=await reconnect.send(restored);
 assert.equal(draft.sha256,first.sha256);
 assert.equal(draft.hint,first.hint);
 assert.equal((await reconnect.send(restored,'x=42\n',undefined,false,{part:1})).nextPart,2);
 await assert.rejects(reconnect.send(restored,'x=1',undefined,false,{part:1}),/Conflicting section; next part 2; committed bytes 5/);
 const {progressStore}=await import('../src/analysis-progress.mjs');
 const progress=await progressStore('/tmp/section-test','/tmp/section-test');
 assert.deepEqual((await progress.status()).drafts,[{path:restored,published:false,nextPart:2,bytes:5,tool:'runtime_browser_chunk'}]);
 await assert.rejects(reconnect.send(restored,'print(x)','0'.repeat(64),false,{part:2,final:true}),/prefix mismatch/);
 const last=()=>reconnect.send(restored,'print(x)',first.sha256,false,{part:2,final:true});
 const committed=await last();
 assert.deepEqual((await progress.status()).drafts,[]);
 await reconnect.interrupt();
 reconnect=resume();
 assert.deepEqual(await last(),committed);
 assert.equal(committed.sha256,createHash('sha256').update('x=42\nprint(x)').digest('hex'));
 assert.equal(await readFile('/workspace/'+restored,'utf8'),'x=42\nprint(x)');
 console.log('Numbered section interruption and lost acknowledgement verified');
}finally{reconnect.close();}
const advised=client('--output-tokens','4096','--sections-only','--chunk-target','1800');
try{
 const complete=await advised.send('work/complete.md','x'.repeat(3200),undefined,false,{part:1,final:true});
 assert.equal(complete.nextSectionChars,1800);
 assert.equal(complete.bytes,3200);
 assert.equal(await readFile('/workspace/work/complete.md','utf8'),'x'.repeat(3200));
 await assert.rejects(advised.send('work/too-big.md','a'.repeat(16385)),/content/);
}finally{advised.close();}
const standalone=client('--output-tokens','4096','--sections-only');
try{
 assert.equal(await standalone.sectionLimit(),2048);
 await assert.rejects(standalone.send('work/no-grant.py','print(0)'),/Invalid web section path/);
 assert.equal((await standalone.send('work/notes.md','sample',undefined,false,{part:1,final:true})).published,true);
}finally{standalone.close();}
let mcp=client('--output-tokens','4096','--work-scripts');
try {
 for(const ext of ['md','json','csv','txt','svg'])
  assert.equal((await mcp.send('output/result/note.'+ext,'{}',undefined,false,{part:1,final:true})).published,true);
 await assert.rejects(mcp.send('work/large.py','x'.repeat(16385)),/content/);
 const long='#'+'a'.repeat(5000)+'\n';
 const stage=await mcp.send('work/long.py',long,undefined,false,{part:1,final:false});
 assert.equal(stage.nextSectionChars,2048);
 assert.equal((await mcp.send('work/long.py')).nextPart,2);
 await mcp.send('work/long.py','pass',undefined,false,{part:2,final:true});
 assert.equal(await readFile('/workspace/work/long.py','utf8'),long+'pass');
 const draft='work/numbered.py';
 const section=(part,content,final=false)=>mcp.send(draft,content,undefined,false,{part,final});
 const start=await section(1,'x=6\n');
 assert.equal(start.nextPart,2);
 assert.equal(start.published,false);
 assert.equal((await section(1,'x=6\n')).nextPart,2);
 await assert.rejects(section(3,'bad',true),/Missing/);
 await assert.rejects(section(1,'wrong'),/Conflicting/);
 await assert.rejects(stat('/workspace/'+draft),{code:'ENOENT'});
 assert.equal((await mcp.send(draft)).nextPart,2);
 assert.equal((await section(2,'print(x*7)',true)).published,true);
 assert.equal(await readFile('/workspace/'+draft,'utf8'),'x=6\nprint(x*7)');
 assert.equal((await section(2,'print(x*7)',true)).published,true);
 await assert.rejects(section(1,'wrong'),/already exists/);
 await assert.rejects(section(1,'wrong',true));
 const py='work/parts.py';
 const first=await mcp.send(py,'value=6\n');
 await mcp.send(py,'print(value*7)\n',first.sha256);
 assert.equal(await readFile('/workspace/'+py,'utf8'),'value=6\nprint(value*7)\n');
 await assert.rejects(mcp.send('output/report.py','print(0)'));
 assert.equal(await mcp.sectionLimit(),16384);
 const size=stage.nextSectionChars;
 const file='output/sections/test.html';
 const html='<html><body>'+'<p>sample</p>'.repeat(800)+'</body></html>';
 let state;
 for(let i=0;i<html.length;i+=size){
  state=await mcp.send(file,html.slice(i,i+size),state?.sha256);
  assert.equal(state.nextSectionChars,size);
 }
 assert.equal(await readFile('/workspace/'+file,'utf8'),html);
 await writeFile('/workspace/output/copy.html',html);
 const check=await deliveryCheck(({input})=>{
  const result=spawnSync(process.execPath,[script('browser-preview')],{input,timeout:35000,maxBuffer:6*1024*1024});
  return JSON.parse(result.stdout);
 });
 assert.equal(check.status,'PASSED');
 assert.equal(check.entrySha256,state.sha256);
 assert.equal(check.data,undefined);
 console.log('Bounded sections verified for 4096 output tokens');
}finally{mcp.close();}
mcp=client();
try{
 await mcp.send(entry,'<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><link rel="stylesheet" href="app.css"><h1>Orders</h1><button>Add</button><p>0</p><canvas></canvas><script type="module" src="app.js"></script>');
 await mcp.send(css,'body{max-width:900px;margin:20px auto;font:18px sans-serif}canvas{max-width:100%}');
 const first=await mcp.send(js,'const total=document.querySelector("p");\n');
 mcp.close();
 mcp=client();
 const resumed=await mcp.send(js);
 assert.equal(first.sha256,resumed.sha256);
 assert.match(resumed.tail,/const total/);
 await mcp.send(js,'document.querySelector("button").onclick=()=>{total.textContent="36";document.querySelector("canvas").getContext("2d").fillRect(5,5,100,60)};',resumed.sha256);
 await assert.rejects(mcp.send(js,'duplicate',first.sha256),/Stale/);
 await assert.rejects(mcp.send('input/x.js','bad'));
 const limit=await mcp.sectionLimit();
 const nested='output/pages/v2/index.html';
 const header='<!DOCTYPE html><style>'+'/*abc*/'.repeat(1400)+'</style>';
 const created=await mcp.send(nested,header);
 const {utimes}=await import('node:fs/promises');
 await utimes('/workspace/'+nested,2000000000,2000000000);
 const latest=await deliveryCheck(project=>{assert.equal(project.path,nested);return {status:'PASSED'};});
 assert.equal(latest.entry,nested);
 assert.equal(latest.status,'PASSED');
 const body='<p>example</p>';
 const appended=await mcp.send(nested,body,created.sha256);
 assert.equal((await mcp.send(nested,body,created.sha256)).alreadyApplied,true);
 assert.equal(appended.sha256,createHash('sha256').update(header+body).digest('hex'));
 assert.equal(await readFile('/workspace/'+nested,'utf8'),header+body);
 await assert.rejects(mcp.send(nested,'bad',created.sha256),/Stale/);
 await assert.rejects(mcp.send('output/unknown/absent.css'));
 await assert.rejects(stat('/workspace/output/unknown'),{code:'ENOENT'});
 const unicode='a'.repeat(limit-1)+'\u{1F600}';
 assert.equal((await mcp.send('work/assets/style.css',unicode)).bytes,Buffer.byteLength(unicode));
 await assert.rejects(mcp.send('output/too-long.js','x'.repeat(limit+1)),/content/);
 for(const bad of ['output/../escape.js','output/.hidden/file.js','work//file.js','output/pages/a.py','/workspace/work/x.js'])
  await assert.rejects(mcp.send(bad,'bad'));
 await symlink('/workspace/work','/workspace/output/linked');
 await assert.rejects(mcp.send('output/linked/escape/file.js','bad'));
 await assert.rejects(stat('/workspace/work/escape'),{code:'ENOENT'});
 await symlink('/workspace/'+nested,'/workspace/work/linked.html');
 await assert.rejects(mcp.send('work/linked.html','bad',appended.sha256));
 console.log('Nested sections, Unicode limits, hash receipts and path isolation verified');
 const large='work/pricing.js';
 let state=await mcp.send(large,'const rates=[];\n'), expected='const rates=[];\n';
 for(let page=0;page<100;page++){
  const section=Array.from({length:10},(_,k)=>{
   const i=page*10+k;
   return 'rates['+i+']=value=>{\n const cents=value*'+(i+1)+';\n return Math.round(cents/100);\n};\n';
  }).join('');
  const previous=state.sha256;
  const interrupt=[24,49,74].includes(page);
  state=await mcp.send(large,section,previous,interrupt);
  expected+=section;
  if(interrupt){
   for(let i=0;i<100 && await readFile('/workspace/'+large,'utf8')!==expected;i++)await delay(10);
   await mcp.interrupt();mcp=client();
   const replay=await mcp.send(large,section,previous);
   assert.equal(replay.alreadyApplied,true);
   assert.equal(replay.sha256,createHash('sha256').update(expected).digest('hex'));
   state=replay;
   assert.equal((await mcp.send(large)).tail,expected.slice(-480));
  }
 }
 assert.equal(state.sha256,createHash('sha256').update(expected).digest('hex'));
 assert.equal(await readFile('/workspace/'+large,'utf8'),expected);
 console.log('4001 lines, 100 appends, three MCP restarts and lost receipts verified');
}finally{mcp.close();}
const files={};
for(const file of [entry,js,css])files[file]=await readFile('/workspace/'+file,'utf8');
const steps=[{action:'click',selector:'button'},{action:'text',selector:'p',value:'36'},{action:'chart',selector:'canvas'}];
for(const viewport of ['desktop','tablet','phone','overflow','blank']){
 const bad=['overflow','blank'].includes(viewport);
 const input=JSON.stringify({files:{...files,[css]:files[css]+(viewport==='overflow'?'body{min-width:1700px}':'')},
  path:entry,steps:viewport==='blank'?steps.slice(-1):steps,viewport:bad?'phone':viewport});
 const result=spawnSync(process.execPath,[script('browser-preview')],{input,timeout:35000,maxBuffer:6*1024*1024});
 assert.equal(result.status,0,result.stderr.toString());
 const receipt=JSON.parse(result.stdout);
 assert.equal(receipt.status,bad?'FAILED':'PASSED',JSON.stringify(receipt.errors));
 if(viewport==='overflow')assert.ok(receipt.overflow>0);
 if(viewport==='blank')assert.match(receipt.errors.join(' '),/Element present but not ready for chart canvas/);
 assert.ok(receipt.data.startsWith('iVBOR'));
 console.log(viewport,receipt.status,receipt.width,receipt.height,receipt.overflow);
}
// Exercise the same workspace reader and Chromium transport used by the MCP tool.
{
 const path='output/raster-report.html', asset='chart/plot.png';
 const png=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64');
 await mkdir('/workspace/output/chart',{recursive:true});
 await writeFile('/workspace/'+path,`<meta name="viewport" content="width=device-width"><img src="chart/plot.png" onload="document.querySelector('#ok').textContent=this.naturalWidth"><p id="ok"></p>`);
 const file='/workspace/output/'+asset;
 await writeFile(file,png);
 const render=({input})=>JSON.parse(spawnSync(process.execPath,[script('browser-preview')],
  {input,timeout:35000,maxBuffer:6*1024*1024}).stdout);
 for(const viewport of ['desktop','phone']){
  const project=await bundle({path,assets:[asset],viewport,steps:[{action:'exact',selector:'#ok',value:'1'}]});
  assert.deepEqual(Buffer.from(JSON.parse(project.input).files['output/'+asset],'base64'),png);
  const result=render(project);
  assert.equal(result.status,'PASSED',JSON.stringify(result.errors));
 }
 assert.equal(render(await bundle({path})).status,'FAILED');
 await writeFile(file,'invalid image');
 assert.equal(render(await bundle({path,assets:[asset]})).status,'FAILED');
 await symlink(file,'/workspace/output/link.png');
 for(const name of ['../plot.png','link.png','chart/data.exe'])
  await assert.rejects(bundle({path,assets:[name]}));
 await writeFile(file,Buffer.alloc(2097152));
 await assert.rejects(bundle({path,assets:[asset]}),/2 MiB/);
 console.log('Raster transport, decode, missing resources, isolation and size limits verified');
}
const project={
 [entry]:'<input id="n"><button onclick="localStorage.n=document.querySelector(\'#n\').value;location.href=\'report.html?year=2026#totals\'">Run</button>',
 'work/report.html':'<p></p><svg><rect width="12" height="20" data-value="10"/><rect x="20" width="12" height="50" data-value="25"/></svg><script src="pricing.js"></script><script>document.querySelector("p").textContent=rates[999](Number(localStorage.n))</script>',
 'work/pricing.js':await readFile('/workspace/work/pricing.js','utf8')
};
for(const variant of ['valid','wrong-data','wrong-height','wrong-route','partial-text']){
 const files={...project};
 if(variant==='wrong-height')files['work/report.html']=files['work/report.html'].replace('height="50"','height="30"');
 const checks=[{action:'fill',selector:'#n',value:'25'},{action:'press',selector:'button',value:'Enter'},
  {action:'route',selector:'body',value:'/work/report.html?year=2026#'+(variant==='wrong-route'?'bad':'totals')},
  {action:'exact',selector:'p',value:variant==='partial-text'?'25':'250'},
  {action:'bars',selector:'svg',value:variant==='wrong-data'?'[10,24]':'[10,25]'}];
 const result=spawnSync(process.execPath,[script('browser-preview')],{input:JSON.stringify({files,path:entry,steps:checks}),timeout:35000,maxBuffer:6*1024*1024});
 const receipt=JSON.parse(result.stdout);
 assert.equal(receipt.status,variant==='valid'?'PASSED':'FAILED',JSON.stringify(receipt.errors));
 if(variant!=='valid')assert.equal(receipt.results.length,variant==='wrong-route'?2:variant==='partial-text'?3:4);
 console.log(variant,receipt.status,receipt.results.length);
}
{
 const files={[entry]:'<svg><rect width="8" height="12" data-value="1"/></svg>'};
 const validate=value=>{
  const steps=[{action:'bars',selector:'svg',value}];
  const input=JSON.stringify({files,path:entry,steps});
  const result=spawnSync(process.execPath,[script('browser-preview')],{input,timeout:35000,maxBuffer:6*1024*1024});
  assert.equal(result.status,0,result.stderr.toString());
  const receipt=JSON.parse(result.stdout);
  assert.ok(receipt.data);
  return receipt;
 };
 assert.match(validate('[2]').errors[0],/amount,heightPx/);
 assert.equal(validate('[2.00]').status,'FAILED');
 assert.equal(validate('[2]').status,'FAILED');
 assert.equal(validate('[1]').status,'PASSED');
 console.log('All four browser requests executed');
}
for(const variant of ['restored','lost','invalid-option','wrong-zero','missing-expected']){
 const html=`<select><option>all</option><option>east</option></select>
  <svg><rect data-value="0" width="10" height="${variant==='wrong-zero'?10:0}"/></svg>
  <script>const field=document.querySelector("select");
  field.onchange=()=>localStorage.region=field.value;
  ${variant==='lost'?'':'field.value=localStorage.region||"all";'}
  </script><p></p><script>document.querySelector("p").textContent=performance.getEntriesByType("navigation")[0].type;</script>`;
 const steps=[{action:'fill',selector:'select',value:variant==='invalid-option'?'invalid':'east'},
  {action:'reload'},{action:'exact',selector:'p',value:'reload'},
  {action:'value',selector:'select',value:'east'},{action:'bars',selector:'svg',value:'[0]'}];
 if(variant==='missing-expected')delete steps[3].value;
 const input=JSON.stringify({files:{[entry]:html},path:entry,steps});
 const result=spawnSync(process.execPath,[script('browser-preview')],{input,timeout:35000,maxBuffer:6*1024*1024});
 const receipt=JSON.parse(result.stdout);
 assert.equal(receipt.status,variant==='restored'?'PASSED':'FAILED',JSON.stringify(receipt.errors));
 if(variant==='missing-expected')assert.match(receipt.errors[0],/Missing expected value.*Observed "east"/);
 assert.equal(receipt.results.length,{'invalid-option':0,lost:3,'wrong-zero':4,restored:5,'missing-expected':3}[variant]);
 console.log(variant,receipt.status,receipt.results.length);
}
