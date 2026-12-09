import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { copyFile, mkdir, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { OpenCodeSessionApi } from '../src/opencode-session-api.js';
import { startOpenCodeNative } from '../src/opencode-native-process.js';

const executable = process.argv[2];
if (!executable) throw new Error('Pass the path to the OpenCode v2.4.5 executable');
const bin = resolve(executable);
const root = await mkdtemp(join(tmpdir(), 'runtime-opencode-native-'));
const workspace = join(root, 'workspace');
const skillName = 'python-data-analysis';
const sessionId = 'ses_' + randomBytes(16).toString('hex');
const messageId = 'msg_' + randomBytes(16).toString('hex');

async function withServer(test) {
  const signal = AbortSignal.timeout(12000);
  const native = await startOpenCodeNative({ executable: bin, workspace, profile: join(root, 'profile'), signal });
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
    for (let attempt = 0; attempt < 2; attempt++) {
      const queued = await api.prompt(sessionId, { id: messageId, text: 'Protocol probe', resume: false }, signal);
      assert.equal(queued.data.id, messageId);
    }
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
  });
  process.stdout.write('OpenCode native Session, scoped SSE, Skill activation, idempotence, transcript pagination and restart persistence passed.\n');
} finally {
  await rm(root, { recursive: true, force: true });
}
