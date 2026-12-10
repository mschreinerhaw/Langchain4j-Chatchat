import assert from 'node:assert/strict';
import { test } from 'node:test';
import { CodingEngineRegistry } from '../dist/engine-adapter.js';
import { OpenCodeEngine } from '../dist/opencode-engine.js';
import { OPENCODE_VERSION } from '../dist/opencode-session-api.js';

const contract = { taskId: 'task-1', scope: { tenantId: 'tenant', userId: 'user', runId: 'run' },
  runtimeContext: { model: { codingEngine: 'OPENCODE' } } };

test('engine resolution defaults legacy tasks to Cline and fails closed for explicit engine selections', () => {
  const cline = { type: 'CLINE' };
  const engines = new CodingEngineRegistry([cline]);
  assert.equal(engines.resolve({}), cline);
  assert.throws(() => engines.resolve(contract), { code: 'ENGINE_UNAVAILABLE' });
  assert.throws(() => engines.resolve({ runtimeContext: { model: { codingEngine: 'other' } } }),
    { code: 'ENGINE_UNSUPPORTED' });
});

test('OpenCode reuses the native Session, records scoped events, and settles through the isolated executor', async () => {
  const id = 'ses_private';
  const emitted = [];
  const observed = [];
  let settled;
  let closed = false;
  const engine = new OpenCodeEngine({
    async acquire() {
      return {
        engineVersion: OPENCODE_VERSION,
        nativeSessionId: id,
        prompt: { text: 'Continue the task' },
        async request(path, { method, body }) {
          if (path === '/api/event') {
            const encoder = new TextEncoder();
            const stream = new ReadableStream({ start(writer) {
              writer.enqueue(encoder.encode('data: {"type":"session.tool.called","data":{"sessionID":"ses_other"}}\n\n'));
              writer.enqueue(encoder.encode('data: {"type":"session.tool.called","data":{"sessionID":"ses_private"}}\n\n'));
            } });
            return new Response(stream, { headers: { 'content-type': 'text/event-stream' } });
          }
          if (path.endsWith('/prompt')) {
            assert.equal(method, 'POST');
            const message = JSON.parse(body);
            assert.match(message.id, /^msg_/);
            assert.equal(message.resume, true);
            return Response.json({ data: { id: message.id, sessionID: id } });
          }
          if (path.endsWith('/wait')) {
            await new Promise(resolve => setImmediate(resolve));
            return new Response(null, { status: 204 });
          }
          if (path.startsWith('/api/session/' + id + '/message/')) {
            const messageId = path.split('/').at(-1);
            return Response.json({ data: { id: messageId, type: 'user' } });
          }
          assert.equal(path, '/api/session/' + id);
          assert.equal(method, 'GET');
          return Response.json({ data: { id, outcome: 'succeeded' } });
        },
        async bindSession(actual) { assert.equal(actual, id); },
        async recordEvent(event) { emitted.push(event.data.sessionID); },
        async settle(outcome) { settled = outcome; return { status: outcome.status }; },
        async close() { closed = true; },
      };
    },
  });
  assert.throws(() => engine.createRun(contract, {}, { checkpoint: { engineType: 'CLINE' } }), { status: 409 });
  const run = engine.createRun(contract, {}, { observe: event => observed.push(event) });
  assert.deepEqual(await run.run(), { status: 'completed' });
  assert.equal(run.nativeSessionId, id);
  assert.deepEqual(emitted, [id]);
  assert.deepEqual(observed, [{ type: 'NATIVE_SESSION_BOUND', nativeSessionId: id }]);
  assert.equal(settled.info.outcome, 'succeeded');
  assert.equal(closed, true);
});

test('worker detach releases the observer without interrupting or settling the native turn', async () => {
  const id = 'ses_retained';
  let started;
  const running = new Promise(resolve => { started = resolve; });
  let closeOptions;
  const engine = new OpenCodeEngine({
    async acquire() {
      return {
        engineVersion: OPENCODE_VERSION,
        nativeSessionId: id,
        prompt: { text: 'Continue the task' },
        async request(path, { body, signal }) {
          if (path === '/api/event') return new Response(new ReadableStream(), {
            headers: { 'content-type': 'text/event-stream' },
          });
          if (path.endsWith('/prompt')) return Response.json({ data: { id: JSON.parse(body).id, sessionID: id } });
          if (path.endsWith('/wait')) {
            started();
            return new Promise((_, reject) => {
              signal.addEventListener('abort', () => reject(signal.reason), { once: true });
            });
          }
          assert.equal(path, '/api/session/' + id);
          return Response.json({ data: { id } });
        },
        async bindSession(actual) { assert.equal(actual, id); },
        async settle() { assert.fail('Detached worker must not settle the native turn'); },
        async revoke() { assert.fail('Detached worker must not revoke the native turn'); },
        async close(options) { closeOptions = options; },
      };
    },
  });
  const run = engine.createRun(contract, {}, { checkpoint: { engineType: 'OPENCODE', nativeSessionId: id } });
  const pending = run.run();
  await running;
  run.detach('Worker is restarting');
  assert.deepEqual(await pending, { status: 'detached' });
  assert.deepEqual(closeOptions, { detached: true });
});

test('user cancellation revokes the Worker when native interruption cannot confirm stop', async () => {
  const id = 'ses_running';
  let started;
  const running = new Promise(resolve => { started = resolve; });
  const actions = [];
  const engine = new OpenCodeEngine({
    async acquire() {
      return {
        engineVersion: OPENCODE_VERSION,
        nativeSessionId: id,
        prompt: { text: 'Continue the task' },
        async request(path, { body, signal }) {
          if (path === '/api/event') return new Response(new ReadableStream(), {
            headers: { 'content-type': 'text/event-stream' },
          });
          if (path.endsWith('/prompt')) return Response.json({ data: { id: JSON.parse(body).id, sessionID: id } });
          if (path.endsWith('/wait')) {
            started();
            return new Promise((_, reject) => {
              signal.addEventListener('abort', () => reject(signal.reason), { once: true });
            });
          }
          if (path.endsWith('/interrupt')) {
            actions.push('interrupt');
            return new Response(null, { status: 503 });
          }
          assert.equal(path, '/api/session/' + id);
          return Response.json({ data: { id } });
        },
        async bindSession() {},
        async settle(outcome) { actions.push('settle'); return outcome; },
        async revoke() { actions.push('revoke'); return { running: false }; },
        async close() { actions.push('close'); },
      };
    },
  });
  const run = engine.createRun(contract, {}, {});
  const pending = run.run();
  await running;
  run.abort('Runtime cancellation');
  const outcome = await pending;
  assert.equal(outcome.status, 'aborted');
  assert.equal(outcome.endReason, 'USER_CANCELLED');
  assert.equal(outcome.stopProof.running, false);
  assert.deepEqual(actions, ['interrupt', 'revoke', 'settle', 'close']);
});
