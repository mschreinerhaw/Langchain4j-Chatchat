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
const entry='work/index.html',js='work/app.js',css='work/app.css';
 await writeFile('/workspace/'+entry,'<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><link rel="stylesheet" href="app.css"><h1>Orders</h1><button>Add</button><p>0</p><canvas></canvas><script type="module" src="app.js"></script>');
 await writeFile('/workspace/'+css,'body{max-width:900px;margin:20px auto;font:18px sans-serif}canvas{max-width:100%}');
 const start=('const total=document.querySelector("p");\n');
 await writeFile('/workspace/'+js,start+'document.querySelector("button").onclick=()=>{total.textContent="36";document.querySelector("canvas").getContext("2d").fillRect(5,5,100,60)};');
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
