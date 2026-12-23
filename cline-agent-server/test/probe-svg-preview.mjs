import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
const path='output/index.html';
const html='<meta name="viewport" content="width=device-width"><svg id="plot"><title>metadata</title><text y="20">20-30<tspan> minutes</tspan></text><text y="50" visibility="hidden">secret</text><rect width="20" height="10"/></svg><p>ready</p>';
function run(steps, page=html){
 return JSON.parse(execFileSync(process.execPath,['src/browser-preview.mjs'],{
  input:JSON.stringify({path,files:{[path]:page},viewport:['desktop','phone'],steps}),timeout:30000
 }));
}
const label={action:'text',selector:'#plot',value:'20-30 minutes'};
const ok=run([label,{action:'exact',selector:'p',value:'ready'},{action:'chart',selector:'#plot'}]);
assert.equal(ok.status,'PASSED',JSON.stringify(ok));
const bad=run([label,{...label,viewport:'desktop',value:'secret'},{...label,viewport:'phone',value:'metadata'}]);
for(const report of bad.reports){
 assert.equal(report.status,'FAILED');
 assert.match(report.errors[0],/Step 2: .*got 20-30 minutes/);
}
console.log('PASS visible SVG, hidden labels, metadata, HTML, chart, desktop and phone');

const missing=run([],html+`
<table><tr><td>undefined</td><td>NaN</td></tr></table>
<div _echarts_instance_="sample" style="height:100px"></div>
<script>window.echarts={getInstanceByDom:()=>({getOption:()=>({xAxis:[{type:"category",data:[null]}]})})}</script>`);
assert.equal(missing.status,'FAILED',JSON.stringify(missing));
for(const report of missing.reports){
 assert.ok(report.errors.some(e=>e.includes('Invalid table values: 2')));
 assert.ok(report.errors.some(e=>e.includes('missing category label')));
}
