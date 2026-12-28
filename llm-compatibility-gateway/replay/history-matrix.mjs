import {randomBytes,randomUUID} from 'node:crypto';
import assert from 'node:assert/strict';
import {HistoryCapture} from '../dist/server/history-capture.js';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {replayPackage} from '../dist/server/replay-package.js';
import {pack} from '../dist/server/replay-zip.js';
import {business,declarations} from './business.mjs';
import {chunks} from './fixtures.mjs';
import upstream from './corpus/upstream.json' with {type:'json'};
const key=randomBytes(32);
const stats={};
const corpus=[...upstream,...business()];
assert.equal(corpus.length,610);
let passed=0;
for(const [i,s] of corpus.entries()){
  const protocol={tools:s.format,allowToolText:!!s.prose,...s.config};
  const req={stream:true,tools:declarations(s.expected),messages:[]};
  const parser=new ResponseProtocol(protocol,req);
  const history=new HistoryCapture(key,'client',req);
  history.start(req,protocol);
  for(const content of [...chunks(s.raw,i+1),null]){
    const frame={choices:[{index:0,delta:content===null?{}:{content},finish_reason:content===null?'stop':null}]};
    history.raw(frame,true);
    history.output(parser.normalize(frame,true),true);
  }
  parser.assertFinished();
  history.event('done');
  const row=history.finish(randomUUID(),'test',undefined,undefined,{revision:1,status:200});
  const file=pack(Buffer.from(JSON.stringify({format:'gateway-replay-v2',scope:'selection',records:[row]})));
  const [result]=replayPackage(file);
  const choice=result.results[0];
  if(choice?.matches&&choice.current.startsWith('calls/'))passed++;
  else{
    const reason=s.format+'/'+(s.expected[0]?.[0]??'')+'/'+choice?.current;
    const entry=stats[reason]??={n:0,first:i};
    entry.n++;
    if(process.env.SHOW_SYNTHETIC_INDEX?.split(',').includes(String(i)))
      console.log(i,row.upstream.parts[0]?.data.frames.map(f=>f.text).join(''),row.gateway.parts[0]?.data.frames.at(-1).calls,choice.argumentShapeMatches);
  }
}
console.log(JSON.stringify({source:'existing-corpus',passed,total:corpus.length,stats}));
assert.equal(passed,corpus.length);
