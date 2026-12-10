import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import test from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { requestOpenCodeControl } from '../src/opencode-native-process.js';
import { OpenCodeSessionApi } from '../src/opencode-session-api.js';

test('native wait bypasses fetch response-header timeouts and still cancels its own connection', async t => {
  const requests = [];
  const server = createServer((request, response) => {
    requests.push({ request, response });
    server.emit('observed');
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => {
    server.closeAllConnections();
    server.close();
  });
  t.mock.method(globalThis, 'fetch', () => {
    throw new Error('Native wait must not depend on fetch header timeouts');
  });

  const origin = 'http://127.0.0.1:' + server.address().port;
  const api = new OpenCodeSessionApi((path, options) => requestOpenCodeControl(origin, 'Basic fixture', path, options));
  const observed = once(server, 'observed');
  const completion = api.wait('ses_example');
  await observed;
  await delay(20);
  assert.equal(requests[0].request.headers.authorization, 'Basic fixture');
  assert.equal(requests[0].request.method, 'POST');
  requests[0].response.writeHead(204).end();
  assert.equal(await completion, undefined);

  const controller = new AbortController();
  const waiting = once(server, 'observed');
  const cancelled = api.wait('ses_example', controller.signal);
  await waiting;
  const closed = once(requests[1].response, 'close');
  controller.abort();
  await assert.rejects(cancelled, { name: 'AbortError' });
  await closed;
  assert.equal(requests.length, 2);
});
