// Offline only. Reuse the original OpenCode request turns and recorded tool results.
// No worker, shell, model or user-supplied program is started.
import {readFileSync} from 'node:fs';
import {randomBytes,randomUUID} from 'node:crypto';
import assert from 'node:assert/strict';
import {runtimeRequest} from '../dist/protocol/runtime.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {HistoryCapture,link} from '../dist/server/history-capture.js';
import {pack} from '../dist/server/replay-zip.js';
import {replayPackage} from '../dist/server/replay-package.js';
import {workbook} from './workbook.mjs';
import {chunks} from './fixtures.mjs';

const [format,dir]=process.argv.slice(2);
assert.ok(['qwen','deepseek-v41'].includes(format));
const read=name=>readFileSync(dir+'/'+name,'utf8');
const requests=[1,2,3,4].map(i=>JSON.parse(read('request-'+i+'.json')));
const key=randomBytes(32);
const records=[];
const ids=new Map();
const principal=link(key,'principal')('demo');
for(const [i,body] of requests.entries()){
  const raw=workbook(format,i+1,body.messages);
  const {trace}=runtimeRequest({'x-runtime-session-id':'workbook','x-runtime-task-id':'analysis',
    'x-runtime-attempt-id':'test','x-runtime-request-id':'recorded-'+i},new AbortController().signal);
  const mapped=structuredClone(body);
  for(const msg of mapped.messages){
    for(const call of msg.tool_calls??[])call.id=ids.get(call.id);
    if(msg.role==='tool')msg.tool_call_id=ids.get(msg.tool_call_id);
  }
  const protocol={tools:format};
  const capture=new HistoryCapture(key,'demo',mapped,principal);
  capture.start(mapped,protocol);
  const parser=new ResponseProtocol(protocol,mapped);
  const calls=[];
  for(const content of [...chunks(raw,2),null]){
    const frame={choices:[{index:0,delta:content===null?{}:{content},finish_reason:content===null?'stop':null}]};
    capture.raw(frame,true);
    const data=parser.normalize(frame,true);
    capture.output(data,true);
    calls.push(...(data.choices[0].delta.tool_calls??[]));
  }
  parser.assertFinished();
  capture.event('done');
  if(i<3){
    const original=requests[i+1].messages.at(-2).tool_calls[0];
    assert.equal(calls.length,1);
    assert.equal(calls[0].function.name,original.function.name);
    assert.deepEqual(JSON.parse(calls[0].function.arguments),JSON.parse(original.function.arguments));
    ids.set(original.id,calls[0].id);
  }else assert.equal(calls.length,0);
  const row=capture.finish(randomUUID(),'lab',trace.sessionId,trace.requestId,{...trace,status:200,revision:1});
  if(i)assert.equal(row.inbound.messages.at(-1).resultOf,records[i-1].gateway.links[0]);
  records.push(row);
}
const file=pack(Buffer.from(JSON.stringify({format:'gateway-replay-v2',scope:'session',records})));
assert.doesNotMatch(file.toString(),/openpyxl|orders.xlsx|net.py|report.md|19100/);
const reports=replayPackage(file);
assert.ok(reports.every(r=>r.results[0]?.matches));
assert.equal(ids.size,3);
console.log(JSON.stringify({format,source:'archived-opencode-requests-and-results',turns:reports.length,
  matchedCalls:ids.size,verifiedResultLinks:3,matchedReplay:reports.filter(r=>r.results[0]?.matches).length,
  modelRequests:0,executedTools:0}));
