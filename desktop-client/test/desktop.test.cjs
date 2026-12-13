const assert = require('node:assert/strict');
const { mkdtempSync, rmSync, readFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { test } = require('node:test');
const { X509Certificate } = require('node:crypto');
const { getCACertificates } = require('node:tls');
const { openStorage } = require('../storage.cjs');
const { serverOrigin, createTransport } = require('../transport.cjs');
const { createServerTrust } = require('../server-trust.cjs');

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

test('private CA enrollment is explicit, scoped to the configured origin and saved only after login', async () => {
  const managed = 'https://managed.example:18100';
  const other = 'https://managed.example:18101';
  const pin = 'A'.repeat(64);
  const persisted = new Map();
  const reads = [];
  const requests = [];
  const trust = createServerTrust({
    getCa: origin => persisted.get(origin),
    setCa: (origin, ca) => persisted.set(origin, ca)
  }, {
    read: async (...args) => { reads.push(args); return 'test-ca'; },
    fetch: async (url, options) => { requests.push({ url, options }); return Response.json({}); }
  });
  try {
    await trust.fetch(managed, {});
    assert.equal(requests.shift().options.dispatcher, undefined);
    assert.deepEqual(reads, []);
    await trust.enroll(managed, pin);
    await Promise.all([trust.fetch(managed, {}), trust.fetch(managed, {})]);
    assert.deepEqual(reads, [[managed, pin]]);
    assert.equal(persisted.size, 0);
    const checked = trust.pendingCa(managed);
    assert.ok(requests[0].options.dispatcher);
    assert.equal(requests[0].options.dispatcher, requests[1].options.dispatcher);
    await trust.fetch(other, {});
    assert.equal(requests[2].options.dispatcher, undefined);
    await trust.saveAfterLogin(other, checked);
    assert.equal(persisted.size, 0);
    await trust.saveAfterLogin(managed, checked);
    assert.equal(persisted.get(managed), 'test-ca');
    assert.equal(trust.pendingCa(managed), undefined);
  } finally {
    trust.clear();
  }
});

test('invalid CA material is discarded and explicit enrollment can be retried', async () => {
  const origin = 'https://managed.example';
  const mismatch = Object.assign(new Error('CA mismatch'), { code: 'DESKTOP_CA_MISMATCH' });
  let reads = 0;
  const trust = createServerTrust({ getCa: () => undefined }, {
    read: async () => { reads++; throw mismatch; },
    fetch: () => assert.fail('enrollment cannot make authenticated application requests')
  });
  assert.throws(() => trust.importCa(origin, Buffer.from('not a certificate')),
    { code: 'DESKTOP_INVALID_CA' });
  await assert.rejects(trust.enroll(origin, 'A'.repeat(64)), mismatch);
  await assert.rejects(trust.enroll(origin, 'B'.repeat(64)), mismatch);
  assert.equal(reads, 2);
  assert.equal(trust.pendingCa(origin), undefined);
});

test('a public root imported from a file is saved only for the server that successfully logs in', async () => {
  const now = Date.now();
  const root = getCACertificates('bundled').map(pem => new X509Certificate(pem)).find(certificate =>
    certificate.ca && certificate.checkIssued(certificate) && certificate.verify(certificate.publicKey)
      && Date.parse(certificate.validFrom) <= now && now <= Date.parse(certificate.validTo));
  assert.ok(root);
  const persisted = new Map();
  const fetches = [];
  const trust = createServerTrust({
    getCa: origin => persisted.get(origin),
    setCa: (origin, ca) => persisted.set(origin, ca)
  }, { fetch: async (url, options) => { fetches.push({ url, options }); return Response.json({}); } });
  const site = 'https://customer.example:8443';
  const other = 'https://customer.example:8444';
  try {
    assert.throws(() => trust.importCa(site, root.toString() + root.toString()), { code: 'DESKTOP_INVALID_CA' });
    trust.importCa(site, root.raw);
    const pending = trust.pendingCa(site);
    await trust.fetch(site, {});
    await trust.fetch(other, {});
    assert.ok(fetches[0].options.dispatcher);
    assert.equal(fetches[1].options.dispatcher, undefined);
    await trust.saveAfterLogin(other, pending);
    assert.equal(persisted.size, 0);
    await trust.saveAfterLogin(site, pending);
    assert.equal(persisted.get(site), root.toString());
    assert.equal(trust.pendingCa(site), undefined);
  } finally {
    trust.clear();
  }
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

test('platform passwords reuse the local session and revoke it via the desktop logout endpoint', async () => {
  const calls = [];
  const origin = 'https://desktop.example';
  const transport = createTransport(async (url, options) => {
    calls.push({ url, options });
    return Response.json({ code: 200, data: url.endsWith('/desktop/login')
      ? { token: 'local-server-token', user: { username: 'alice' } }
      : null });
  }, () => {});
  const auth = await transport.login(origin, { providerCode: '@local', username: 'alice', accessKey: 'test-only' });
  assert.notEqual(auth.token, 'local-server-token');
  const logout = new URL('guodu://desk/api/v1/enterprise/auth/external/logout');
  await transport.forward(new Request(logout, {
    method: 'POST', headers: { authorization: 'Bearer ' + auth.token }
  }), logout);
  assert.equal(calls[1].url, origin + '/api/v1/enterprise/auth/desktop/logout');
  assert.equal(calls[1].options.headers.get('authorization'), 'Bearer local-server-token');
  assert.equal((await transport.forward(new Request(logout), logout)).status, 401);
});
