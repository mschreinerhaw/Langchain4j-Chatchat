import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
const [format,dir]=process.argv.slice(2);
const read=name=>readFileSync(dir+'/'+name,'utf8');
const events=read('events').trim().split('\n').map(x=>JSON.parse(x));
assert.equal(events.filter(e=>['retry','error'].includes(e.type)).length,0);
assert.equal(events.filter(e=>e.type==='step_finish').at(-1).part.reason,'stop');
const runs=events.filter(e=>e.type==='tool_use').map(e=>e.part);
assert.deepEqual(runs.map(p=>p.tool),['write','shell','read']);
assert.equal(new Set(runs.map(p=>p.id)).size,3);
for(const p of runs)assert.equal(p.state.status,'completed');
assert.equal(runs[1].state.metadata.metadata.exit,0);
const report=read('work/report.md');
assert.deepEqual(report.split('\n'),['# 订单净额','订单 60，退款 20','华东 6271','华北 6737','华南 6092','净额 19100']);
const digest=name=>createHash('sha256').update(read('work/'+name)).digest('hex');
console.log(JSON.stringify({format,source:'scripted-native-offline',turns:4,modelCalls:0,
  completed:runs.map(p=>p.tool),retries:0,script:digest('net.py'),report:digest('report.md'),text:report}));
