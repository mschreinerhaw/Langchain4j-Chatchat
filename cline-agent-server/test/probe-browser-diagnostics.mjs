// Run inside the networkless preview image, never on a connected host.
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';

const path='output/index.html';
function run(html,options={}){
 const input=JSON.stringify({path,files:{[path]:html},steps:[],...options});
 const result=JSON.parse(execFileSync(process.execPath,['src/browser-preview.mjs'],{
  input,timeout:30000,maxBuffer:6*1024*1024
 }));
 delete result.data;
 return result;
}
const broken='<svg width="100" viewBox="0 0 200 80"><text y="30" font-size="12">sample</text><text y="30">other</text></svg>'+
 '<button id="n" style="width:40px;white-space:nowrap;overflow:hidden">Very long label</button>'+
 '<img src="gone.png?private=hide"><script>console.warn("warn");console.error("broken")</script>';
const legacy=run(broken);
assert.equal(legacy.status,'FAILED');
assert.equal(legacy.diagnostics,undefined);
const detail=run(broken,{diagnostics:true});
assert.equal(detail.status,'FAILED');
assert.ok(detail.diagnostics.events.some(e=>e.kind==='unavailable'&&e.file==='output/gone.png'));
assert.ok(detail.diagnostics.events.some(e=>e.kind==='error'&&e.line===1));
assert.ok(detail.diagnostics.layout.some(e=>e.startsWith('#n clipped')));
assert.ok(detail.diagnostics.layout.some(e=>e.includes('min rendered font=6.00px')));
assert.ok(detail.diagnostics.layout.some(e=>e.includes('overlapping text boxes (1-based)=1/2')));
assert.ok(!JSON.stringify(detail.diagnostics).includes('private'));
const html='<meta name="viewport" content="width=device-width"><button id="flip" onclick="this.textContent=42">start</button>';
const steps=[{action:'click',selector:'#flip'},{action:'exact',selector:'#flip',value:'42'}];
const failed=run(html,{steps:[steps[0],{...steps[1],value:'43'}],diagnostics:true,codegen:true});
assert.equal(failed.diagnostics.failedStep,2);
assert.equal(failed.status,'FAILED');
assert.equal(failed.nativeReplay,undefined);
const batch=run(html,{steps,viewport:['desktop','phone'],diagnostics:true});
assert.ok(batch.reports.every(r=>r.diagnostics&&r.status==='PASSED'));
if(process.argv.includes('--native')){
 const verified=run(html,{steps,diagnostics:true,codegen:true});
 assert.equal(verified.nativeReplay.status,'PASSED',JSON.stringify(verified));
 assert.ok(verified.nativeReplay.actions.some(line=>line.includes('.click(')));
 assert.equal(verified.nativeReplay.assertions,1);
 const unsupported=run(html,{steps:[steps[0]],codegen:true});
 assert.equal(unsupported.nativeReplay.status,'UNSUPPORTED');
}
console.log('PASS offline diagnostics, isolation, failure, batch and opt-in replay');
