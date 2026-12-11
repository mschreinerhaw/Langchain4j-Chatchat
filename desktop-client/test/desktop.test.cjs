const assert = require('node:assert/strict');
const { mkdtempSync, rmSync, readFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { test } = require('node:test');
const { openStorage } = require('../storage.cjs');
const { serverOrigin, createTransport } = require('../transport.cjs');

test('online connection reports the desktop authentication policy without using a credential', async () => {
  const transport = createTransport(async (url, options) => {
    assert.equal(url, 'https://stage.example/api/v1/enterprise/auth/desktop/options');
    assert.equal(options.method, 'GET');
    assert.equal(options.body, undefined);
    return Response.json({ code: 200, data: { enabled: false, providers: [] } });
  });
  assert.deepEqual(await transport.options('https://stage.example'), {
    origin: 'https://stage.example', enabled: false, providers: []
  });
});

test('connection profiles require a canonical HTTPS origin', () => {
  assert.equal(serverOrigin(' https://ai.example:8443/ '), 'https://ai.example:8443');
  for (const input of ['http://ai.example', 'file:///client.db', 'https://user:key@ai.example', 'https://ai.example/path',
    'https://ai.example/#key', 'https://ai.example/?token=value']) assert.throws(() => serverOrigin(input));
});

test('SQLite migration and reopen preserve settings and environment isolation', () => {
  const directory = mkdtempSync(join(tmpdir(), 'guodu-storage-'));
  try {
    const file = join(directory, 'client.db');
    let db = openStorage(file);
    db.remember('https://test.example', 'alice', 'test');
    db.remember('https://prod.example', 'bob', 'prod');
    db.saveBounds({ x: 20, y: 30, width: 1100, height: 720 });
    db.close();
    db = openStorage(file);
    assert.equal(db.profiles().find(x => x.origin === 'https://prod.example').username, 'bob');
    assert.equal(db.profiles().find(x => x.origin === 'https://test.example').username, 'alice');
    assert.equal(db.bounds().width, 1100);
    assert.doesNotMatch(readFileSync(file).toString(), /accesskey|password|authorization|token/i);
    db.clearProfiles();
    assert.deepEqual(db.profiles(), []);
    db.close();
  } finally { rmSync(directory, { recursive: true }); }
});

test('the Java token stays in the main transport and requests cannot follow redirects', async () => {
  const calls = [];
  let expires = 0;
  const transport = createTransport(async (url, options) => {
    calls.push({ url, options });
    if (url.endsWith('/desktop/login')) return Response.json({
      code: 200, data: { token: 'ext_server_token', user: { username: 'alice' } }
    });
    if (url.endsWith('/external/logout')) return Response.json({ code: 200 });
    return new Response('event: message\ndata: hello\n\n', { headers: { 'content-type': 'text/event-stream' } });
  }, () => expires++);
  const auth = await transport.login('https://stage.example', { username: 'alice' });
  assert.notEqual(auth.token, 'ext_server_token');
  const url = new URL('guodu://desk/api/v1/agent/tasks/task-1/events/stream');
  assert.equal((await transport.forward(new Request(url), url)).status, 401);
  const req = new Request(url, { headers: { authorization: 'Bearer ' + auth.token, 'X-Workspace-Id': 'business' } });
  const response = await transport.forward(req, url);
  assert.equal(calls.at(-1).url, 'https://stage.example/api/v1/agent/tasks/task-1/events/stream');
  assert.equal(calls.at(-1).options.redirect, 'error');
  assert.equal(calls.at(-1).options.headers.get('authorization'), 'Bearer ext_server_token');
  assert.equal(calls.at(-1).options.headers.get('x-workspace-id'), 'business');
  assert.equal(await response.text(), 'event: message\ndata: hello\n\n');
  const externalLogout = new URL('guodu://desk/api/v1/enterprise/auth/external/logout');
  await transport.forward(new Request(externalLogout, { method: 'POST', headers: req.headers }), externalLogout);
  assert.equal(expires, 1);
  assert.equal((await transport.forward(req, url)).status, 401);
});
