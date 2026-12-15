// Run as 10001 in a disposable offline container with tmpfs /workspace and /tmp.
import {spawn,spawnSync} from 'node:child_process';
import {mkdir,readFile} from 'node:fs/promises';
import {createInterface} from 'node:readline';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';

const script=name=>fileURLToPath(new URL('../src/'+name+'.mjs',import.meta.url));
await mkdir('/workspace/work',{recursive:true});
let id=0;
function client(){
 const child=spawn(process.execPath,[script('opencode-browser')],{stdio:['pipe','pipe','inherit']});
 const reader=createInterface({input:child.stdout})[Symbol.asyncIterator]();
 return {close:()=>child.stdin.end(),async send(path,content,sha256){
  child.stdin.write(JSON.stringify({id:++id,method:'tools/call',params:{name:'chunk',arguments:{path,content,sha256}}})+'\n');
  const reply=JSON.parse((await reader.next()).value);
  if(reply.error)throw Error(reply.error.message);
  return JSON.parse(reply.result.content[0].text);
 }};
}
const entry='work/index.html',js='work/app.js',css='work/app.css';
let mcp=client();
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
 await assert.rejects(mcp.send(js,'x'.repeat(1801)));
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
 if(viewport==='blank')assert.match(receipt.errors.join(' '),/Missing element/);
 assert.ok(receipt.data.startsWith('iVBOR'));
 console.log(viewport,receipt.status,receipt.width,receipt.height,receipt.overflow);
}
