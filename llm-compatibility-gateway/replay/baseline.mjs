import samples from './synthetic.json' with {type:'json'};
import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {readEvents} from '../dist/protocol/sse.js';
for (const {format,raw} of samples) {
  const response = new ResponseProtocol({}, {});
  const wire = Buffer.from([...raw].map(content => 'data: '+JSON.stringify({choices:[{index:0,delta:{content}}]})+'\n\n').join('')+
    'data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  let text = '';
  for await (const event of readEvents((async function*(){for(let i=0;i<wire.length;i+=7) yield wire.subarray(i,i+7)})())) {
    if (event.data === '[DONE]') break;
    const {delta} = response.normalize(JSON.parse(event.data),true).choices[0];
    assert.equal(delta.tool_calls,undefined);
    text += delta.content ?? '';
  }
  response.assertFinished();
  assert.equal(text,raw);
  console.log(format, 'native tags returned as plain text, 0 calls');
}
