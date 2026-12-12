import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { copyFile, mkdir, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { OpenCodeSessionApi, OPENCODE_VERSION } from '../src/opencode-session-api.js';
import { startOpenCodeNative } from '../src/opencode-native-process.js';
import { openCodeSessionScope, restoreOpenCodeSessionScope } from '../../cline-agent-server/src/opencode-events.mjs';

const executable = process.argv[2];
if (!executable) throw new Error(`Pass the path to the OpenCode v${OPENCODE_VERSION} executable`);
const bin = resolve(executable);
const root = await mkdtemp(join(tmpdir(), 'runtime-opencode-native-'));
const workspace = join(root, 'workspace');
const skillName = 'python-data-analysis';
const sessionId = 'ses_' + randomBytes(16).toString('hex');
const messageId = 'msg_' + randomBytes(16).toString('hex');
let persistedChild;
let persistedFork;
let unrelatedSession;

async function withServer(test) {
  const signal = AbortSignal.timeout(12000);
  const native = await startOpenCodeNative({
    executable: bin, workspace, profile: join(root, 'profile'), localCredential: 'a'.repeat(64), signal,
  });
  try {
    await test(new OpenCodeSessionApi(native.request), signal);
  } finally {
    await native.close();
  }
}

try {
  const target = join(workspace, '.opencode', 'skills', skillName);
  await mkdir(target, { recursive: true });
  await copyFile(new URL(`../skills/${skillName}/SKILL.md`, import.meta.url), join(target, 'SKILL.md'));
  await withServer(async (api, signal) => {
    for (let attempt = 0; attempt < 2; attempt++) {
      const created = await api.create({ id: sessionId, title: 'Runtime OS native protocol probe' }, signal);
      assert.equal(created.data.id, sessionId);
    }
    const events = await api.subscribe(signal);
    assert.equal((await events.next()).value.type, 'server.connected');
    const inScope = openCodeSessionScope(sessionId);
    const unrelated = (await api.create({ title: 'Unrelated protocol test' }, signal)).data;
    const child = (await api.create({ parentID: sessionId, title: 'Child protocol test' }, signal)).data;
    assert.equal(child.parentID, sessionId);
    persistedChild = child.id;
    unrelatedSession = unrelated.id;
    const observedSessions = new Map();
    while (observedSessions.size < 2) {
      const {value: event, done} = await events.next();
      assert.equal(done, false);
      const eventSession = event.data?.sessionID;
      const accepted = inScope(event);
      if (event.type === 'session.created' && [unrelated.id, child.id].includes(eventSession))
        observedSessions.set(eventSession, accepted);
    }
    assert.equal(observedSessions.get(unrelated.id), false);
    assert.equal(observedSessions.get(child.id), true);
    await api.setShellEnvironment(unrelated.id, {PATH:'/usr/local/bin:/usr/bin:/bin',LANG:'C.UTF-8'}, signal);
    await api.call('/api/session/' + unrelated.id + '/shell', {
      method: 'POST', body: { command: 'test -z "$RUNTIME_OPENCODE_LOCAL" && printf opencode-native-shell' }, signal,
    });
    await api.wait(unrelated.id, signal);
    const [shell] = await Array.fromAsync(api.history(unrelated.id, signal, { type: 'shell', limit: 1 }));
    assert.equal(shell.type, 'shell');
    assert.match(JSON.stringify(shell.output), /opencode-native-shell/);
    for (let attempt = 0; attempt < 2; attempt++) {
      const queued = await api.prompt(sessionId, { id: messageId, text: 'Protocol probe', resume: false }, signal);
      assert.equal(queued.data.id, messageId);
    }
    await api.call('/api/session/' + sessionId + '/shell', {
      method: 'POST', body: { command: 'printf native-parent-history' }, signal,
    });
    await api.wait(sessionId, signal);
    const fork = (await api.call('/api/session/' + sessionId + '/fork', {
      method: 'POST', body: {}, signal,
    })).data;
    assert.equal(fork.fork.sessionID, sessionId);
    assert.equal(fork.parentID, undefined);
    persistedFork = fork.id;
    const forkHistory = await Array.fromAsync(api.history(fork.id, signal, { type: 'shell' }));
    assert.match(JSON.stringify(forkHistory), /native-parent-history/);
    await api.call('/api/session/' + fork.id + '/shell', {
      method: 'POST', body: { command: 'printf fork-only-history' }, signal,
    });
    await api.wait(fork.id, signal);
    const parentHistory = await Array.fromAsync(api.history(sessionId, signal, { type: 'shell' }));
    assert.doesNotMatch(JSON.stringify(parentHistory), /fork-only-history/);
    const skills = (await api.call('/api/skill', { signal })).data;
    assert(skills.some(skill => skill.id === skillName));
    await api.call('/api/experimental/session/' + sessionId + '/skill', {
      method: 'POST', body: { id: skillName, resume: false }, signal,
    });
    // The event stream is volatile. Confirm a scoped event while it is connected.
    for await (const event of events) {
      if (event.data?.sessionID === sessionId) break;
    }
    for (const agent of ['plan', 'build', 'plan']) {
      await api.call('/api/session/' + sessionId + '/agent', { method: 'POST', body: { agent }, signal });
    }
    const messages = [];
    for await (const message of api.history(sessionId, signal, { type: 'agent-switched', limit: 1 })) {
      messages.push(message.agent);
    }
    assert.deepEqual(messages.slice(0, 3), ['plan', 'build', 'plan']);
    assert.deepEqual(await api.cancel(sessionId, signal), { interrupted: false });
  });
  await withServer(async (api, signal) => {
    assert.equal((await api.status(sessionId, signal)).data.id, sessionId);
    const recovered = await restoreOpenCodeSessionScope(api, sessionId, signal);
    assert.equal(recovered({ type: 'session.text.delta', data: { sessionID: persistedChild } }), true);
    assert.equal(recovered({ type: 'session.text.delta', data: { sessionID: persistedFork } }), false);
    assert.equal(recovered({ type: 'session.text.delta', data: { sessionID: unrelatedSession } }), false);
  });
  process.stdout.write('OpenCode native Session, scoped SSE, fork isolation, direct Shell environment, Skill activation, idempotence, transcript pagination and restart persistence passed.\n');
} finally {
  await rm(root, { recursive: true, force: true });
}
