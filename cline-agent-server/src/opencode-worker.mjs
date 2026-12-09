import { createHash } from 'node:crypto';
import { chmod, chown, mkdir, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { startOpenCodeNative } from '../../coding-agent-node/src/opencode-native-process.js';
import { OpenCodeSessionApi, OPENCODE_VERSION } from '../../coding-agent-node/src/opencode-session-api.js';
import { openCodeSessionScope, restoreOpenCodeSessionScope } from './opencode-events.mjs';
import { openCodeLocalCredential } from './opencode-local-auth.mjs';

const python = fileURLToPath(new URL('./opencode-python.mjs', import.meta.url));
const modelProvider = 'runtime';
const answerLimit = 32768;
const agents = {
  'runtime-coding': 'Implement and verify changes in the authorized task workspace',
  'runtime-attachments': 'Work with the authorized files supplied for this task',
  'runtime-analysis': 'Analyze the frozen datasets supplied by Runtime OS',
  'runtime-planning': 'Prepare the requested plan or structured proposal',
};

export async function readOpenCodeTurnText(api, sessionId, promptId, signal) {
  let text = '';
  for await (const message of api.history(sessionId, signal)) {
    if (message.type === 'user') {
      if (message.id !== promptId) throw Error('OpenCode transcript contains a newer user message');
      return text;
    }
    if (message.type !== 'assistant') continue;
    const segment = message.content.filter(part => part.type === 'text').map(part => part.text).join('\n');
    if (segment) text = (text ? segment + '\n' + text : segment).slice(0, answerLimit);
  }
  throw Error('OpenCode turn is absent from native history');
}

export async function openCodeWorker(config, session) {
  if (process.platform !== 'linux' || process.getuid?.() !== 0 || config.coreUid !== 10001 ||
      config.workspaces.project !== '/workspace' || !config.deliveryBinding)
    throw Error('OpenCode requires the restricted Native Silo Worker');
  const { coreUid, model, modelOptions = {} } = config;
  const agent = config.openCodeAgent ?? 'runtime-analysis';
  if (!Object.hasOwn(agents, agent)) throw Error('Unknown OpenCode Agent profile');
  const { contextWindow, maxOutputTokens } = modelOptions;
  if (![contextWindow, maxOutputTokens].every(Number.isSafeInteger) ||
      maxOutputTokens < 1 || contextWindow <= maxOutputTokens)
    throw Error('OpenCode requires valid published context and output limits');
  const profile = join(session.dir, 'opencode');
  await chmod(session.dir, 0o711);
  await mkdir(profile, { mode: 0o700, recursive: !!session.resumeNativeTaskId });
  await chown(profile, coreUid, coreUid);
  const configFile = join(dirname(profile), 'opencode-worker.json');
  const allow = (action, resource = '*') => ({ action, resource, effect: 'allow' });
  const deny = (action, resource = '*') => ({ action, resource, effect: 'deny' });
  const permissions = [deny('*'),
    ...[['read_files','read'],['search_codebase','glob'],['search_codebase','grep'],
      ['editor','edit'],['skills','skill'],['python_execute','runtime_python_execute']]
      .filter(([capability]) => config.toolPermissions.includes(capability)).map(([,action]) => allow(action)),
    deny('edit', 'input/*'), deny('edit', '.opencode/*'), deny('edit', 'opencode.json*'),
  ];
  await writeFile(configFile, JSON.stringify({
    providers: { [modelProvider]: { name: 'Runtime model broker', env: ['RUNTIME_OPENCODE_LOCAL'],
      package: '@opencode/ai/providers/openai-compatible',
      settings: { baseURL: 'http://127.0.0.1:18329/model/v1' },
      models: { [model]: { limit: { context: contextWindow, output: maxOutputTokens } } } } },
    default_agent: agent,
    permissions,
    // Keep the profile used by persisted sessions available on continuation.
    agents: Object.fromEntries(Object.entries(agents).map(([id, description]) =>
      [id, { mode: 'primary', description, permissions }])),
    ...(config.toolPermissions.includes('python_execute') ? {
      mcp: { servers: { runtime_python: { type: 'local', command: [process.execPath, python],
        cwd: '/workspace', codemode: false, protocol: 'legacy', timeout: { execution: 130000 } } } },
    } : {}),
  }), { flag: 'wx', mode: 0o440 });
  await chown(configFile, 0, coreUid);
  const lifecycle = new AbortController();
  const native = await startOpenCodeNative({ executable: '/opt/runtime-os/opencode/opencode',
    workspace: session.workspace, profile, configFile, localCredential: openCodeLocalCredential,
    uid: coreUid, signal: lifecycle.signal });
  const api = new OpenCodeSessionApi(native.request);
  const close = async () => {
    lifecycle.abort();
    await native.close();
  };
  try {
    const id = session.resumeNativeTaskId ?? 'ses_' + createHash('sha256').update(session.id).digest('hex').slice(0, 32);
    const signal = AbortSignal.timeout(15000);
    const bound = session.resumeNativeTaskId ? await api.status(id, signal)
      : await api.create({ id, agent, model: { id: model, providerID: modelProvider } }, signal);
    if (bound?.data?.id !== id || bound.data.model?.id !== model || bound.data.model?.providerID !== modelProvider)
      throw Error('OpenCode Session binding differs');
    if (session.resumeNativeTaskId && !session.userContinuation) {
      const history = api.history(id, signal, { type: 'user', limit: 1 });
      const latest = await history.next();
      await history.return();
      if (latest.done || latest.value?.type !== 'user')
        throw Error('OpenCode interrupted Session has no persistently bound prompt');
      await api.cancel(id, signal);
      await api.wait(id, signal);
    }
    const inScope = session.resumeNativeTaskId
      ? await restoreOpenCodeSessionScope(api, id, signal)
      : openCodeSessionScope(id);
    return { id, version: OPENCODE_VERSION, close,
      async turn(messageId, text, emit) {
        const promptId = 'msg_' + createHash('sha256').update(id + '\0' + messageId).digest('hex').slice(0, 32);
        const observer = new AbortController();
        const signal = AbortSignal.any([lifecycle.signal, observer.signal]);
        const stream = await api.subscribe(signal);
        const answerParts = [];
        let answerLength = 0;
        const events = (async () => {
          for await (const event of stream) {
            if (!inScope(event)) continue;
            // The native history can store completed text separately from the
            // message record. Capture only native text from this serialized turn.
            if (event.data.sessionID === id && event.type === 'session.text.ended'
                && typeof event.data.text === 'string' && answerLength < answerLimit) {
              const part = event.data.text.slice(0, answerLimit - answerLength);
              if (part) {
                answerParts.push(part);
                answerLength += part.length + 1;
              }
            }
            emit(event);
          }
          if (!signal.aborted) throw Error('OpenCode native event stream lost');
        })();
        void events.catch(() => {});
        try {
          const queued = await api.prompt(id, { id: promptId, text }, signal);
          if (queued.data?.id !== promptId || queued.data?.sessionID !== id) throw Error('Unbound OpenCode message');
          await Promise.race([api.wait(id, signal), events]);
          const delivered = await api.message(id, promptId, signal);
          const info = (await api.status(id, signal)).data;
          if (delivered.data?.id !== promptId || delivered.data?.type !== 'user' || info?.outcome !== 'succeeded')
            throw Error('OpenCode did not complete the bound turn');
          const historyText = await readOpenCodeTurnText(api, id, promptId, signal);
          return historyText || answerParts.join('\n');
        } finally {
          observer.abort();
          await events.catch(() => {});
        }
      },
    };
  } catch (error) {
    await close();
    throw error;
  }
}
