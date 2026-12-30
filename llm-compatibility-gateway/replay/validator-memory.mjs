// Run with --expose-gc on a disposable offline process.
import {compileTool,validateTool} from '../dist/protocol/legacy-tools.js';
import assert from 'node:assert/strict';
assert.ok(global.gc);
const sample={parameters:{type:'object',properties:{x:{type:'string'}}}};
const v=compileTool(sample);
const stats={};
for(const mode of ['reuse','compile']){
  const values=[];
  for(let round=0;round<4;round++){
    for(let j=0;j<1000;j++)
      validateTool(mode==='reuse'?v:compileTool(structuredClone(sample)),'{}');
    global.gc();
    values.push(process.memoryUsage().heapUsed);
  }
  stats[mode]=values;
}
console.log(JSON.stringify(stats));
