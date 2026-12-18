import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { Store } from '../dist/server/config.js';
import { openUpstream } from '../dist/adapters/upstream.js';
import { stopEngine } from '../dist/server/embedded.js';

test('embedded SDK uses the published snapshot for JSON, SSE and rollback', {timeout:60000}, async t => {
  const calls = [];
  const server = createServer(async (req, res) => {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const { model, stream } = JSON.parse(raw);
    calls.push([req.url, model, req.headers.authorization]);
    const frame = { id:'chatcmpl-1', created:1, model, object:stream ? 'chat.completion.chunk':'chat.completion',
      choices:[{ index:0, [stream ? 'delta':'message']:{role:'assistant',content:'hello'}, finish_reason:'stop' }] };
    res.setHeader('content-type', stream ? 'text/event-stream':'application/json');
    res.end(stream ? 'data: '+JSON.stringify(frame)+'\n\ndata: [DONE]\n\n':JSON.stringify(frame));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => { stopEngine(); server.close(); server.closeAllConnections(); });
  const origin = 'http://127.0.0.1:'+server.address().port;
  const store = new Store(':memory:', Buffer.alloc(32), new Set([origin]));
  const config = id => ({
    services:[{ id:'s', name:'S', framework:'litellm-embedded', origin:origin+'/'+id, apiKey:'secret-'+id }],
    models:[{ alias:'test', upstream:'model-'+id, service:'s', processingMode:'FRAMEWORK', rules:[] }]
  });
  const run = async (snapshot, stream) => {
    const upstream = openUpstream(snapshot.services[0], 'chat', AbortSignal.timeout(45000), {},
      {model:snapshot.models[0].upstream, stream, messages:[{role:'user',content:'hi'}]});
    try {
      const result = await upstream.response;
      const text = await result.body.text();
      assert.equal(result.statusCode, 200, text);
      assert.match(text, /hello/);
      if (stream) assert.match(text, /data: \[DONE\]/);
    } finally { await upstream.close(); }
  };
  store.publish(1, config('a'));
  const original = store.snapshot.config;
  await run(original, false);
  store.publish(2, config('b'));
  assert.doesNotMatch(JSON.stringify(store.publicVersion()), /secret-/);
  await run(store.snapshot.config, true);
  store.publish(3, store.getRevision(2).config, {action:'rollback:2',retainSecrets:false});
  await run(store.snapshot.config, false);
  assert.deepEqual(calls, ['a','b','a'].map(id => ['/'+id+'/v1/chat/completions','model-'+id,'Bearer secret-'+id]));
});
