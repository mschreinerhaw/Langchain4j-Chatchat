import { createHash } from 'node:crypto';
import { readSkillResource, resolveSkillPackage, taskSkillPackages } from './skill-distribution.js';
import { OpenCodeSessionApi, OPENCODE_VERSION } from './opencode-session-api.js';

function nativeId(prefix, fields) {
  return prefix + createHash('sha256').update(JSON.stringify(fields)).digest('hex').slice(0, 32);
}

function requiredSession(value, id) {
  if (value?.data?.id !== id) throw new Error('OpenCode returned an unexpected native Session');
  return value.data;
}

function abortAfterDeadline(deadline, controller) {
  let timer;
  const check = () => {
    const remaining = deadline - Date.now();
    if (remaining <= 0) controller.abort(new DOMException('Runtime Coding deadline reached', 'TimeoutError'));
    else timer = setTimeout(check, Math.min(remaining, 2147483647));
  };
  if (Number.isFinite(deadline)) check();
  return () => clearTimeout(timer);
}

async function* nativeSkillFiles(contract, gateway, signal) {
  const tools = contract.authorization?.allowedTools ?? [];
  if (!tools.includes('skills')) return;
  if (!tools.includes('read_files')) throw new TypeError('Native Skills require the task resource-read grant');
  const fetchAuthorized = async (pkg, path) => {
    signal.throwIfAborted();
    const result = await gateway.readSkill(contract, pkg.card.id, path, signal);
    if (result.skillId !== pkg.card.id || result.version !== pkg.card.version)
      throw new TypeError('Skill version differs from the authorized delivery');
    return result;
  };
  const names = new Set();
  for (const pkg of taskSkillPackages(contract.runtimeContext)) {
    signal.throwIfAborted();
    const { name, skill, resources } = await resolveSkillPackage(pkg, fetchAuthorized);
    if (names.has(name)) throw new TypeError('Duplicate OpenCode Skill ID');
    names.add(name);
    const root = '.opencode/skills/' + name;
    yield { path: root + '/SKILL.md', bytes: skill };
    for (const resource of resources) {
      yield { path: root + '/' + resource.path, bytes: await readSkillResource(pkg, resource, fetchAuthorized) };
    }
  }
}

/**
 * The executor grants a task-scoped native connection after verifying the
 * frozen contract and fence. It owns the mounted profile, archive, and sandbox.
 * Reattaching to a persisted Workspace must keep the same native database.
 */
export class OpenCodeEngine {
  type = 'OPENCODE';
  version = OPENCODE_VERSION;

  constructor(isolatedExecutor) {
    if (typeof isolatedExecutor?.acquire !== 'function') throw new TypeError('OpenCode requires an isolated executor');
    this.executor = isolatedExecutor;
  }

  recoveryMode(checkpoint) {
    return checkpoint ? 'OPENCODE_NATIVE_REATTACH' : 'OPENCODE_NATIVE_SESSION';
  }

  createRun(contract, gateway, options) {
    if (options.checkpoint && options.checkpoint.engineType !== this.type)
      throw Object.assign(new Error('Native Session checkpoint belongs to a different engine'), { status: 409 });
    const { tenantId, userId, runId } = contract.scope;
    const taskIdentity = [tenantId, userId, runId, contract.taskId];
    const promptId = nativeId('msg_', taskIdentity);
    const controller = new AbortController();
    const { signal } = controller;
    let started = false;
    let sessionId;

    return {
      get nativeSessionId() { return sessionId; },
      abort(reason) { controller.abort(new DOMException(reason, 'AbortError')); },
      detach(reason) { controller.abort(new DOMException(reason, 'WorkerDetached')); },
      run: async () => {
        if (started) throw new Error('Coding task already started');
        started = true;
        const clearDeadline = abortAfterDeadline(Date.parse(contract.budget?.deadlineAt), controller);
        let lease, api, events, subscription;
        let nativeReady = false;
        let dispatched = false;
        let outcome;
        try {
          signal.throwIfAborted();
          lease = await this.executor.acquire({ contract, gateway, options, signal,
            skillFiles: () => nativeSkillFiles(contract, gateway, signal) });
          if (lease.engineVersion !== this.version) throw new Error('OpenCode Worker version differs from adapter version');
          api = new OpenCodeSessionApi(lease.request);
          const continuation = contract.runtimeContext?.continuationSourceSession;
          if (continuation && !lease.nativeSessionId)
            throw new Error('OpenCode continuation requires an authorized native Session binding');
          if (options.checkpoint && (!lease.nativeSessionId || lease.nativeSessionId !== options.checkpoint.nativeSessionId))
            throw new Error('OpenCode recovery requires the original native Session and profile');
          const id = lease.nativeSessionId ?? nativeId('ses_', taskIdentity);
          const session = lease.nativeSessionId
            ? await api.status(id, signal)
            : await api.create({ ...lease.sessionConfig, id }, signal);
          requiredSession(session, id);
          sessionId = id;
          nativeReady = true;
          await lease.bindSession(id);
          options.observe?.({ type: 'NATIVE_SESSION_BOUND', nativeSessionId: id });
          subscription = new AbortController();
          const eventStream = await api.subscribe(AbortSignal.any([signal, subscription.signal]));
          events = (async () => {
            for await (const event of eventStream) {
              if ((event.sessionID ?? event.data?.sessionID ?? event.properties?.sessionID) === id)
                await lease.recordEvent(event);
            }
          })();
          // A failed event stream must never become an unhandled rejection or
          // allow the task to be reported as successfully observed.
          void events.catch(() => {});
          dispatched = true;
          const queued = await api.prompt(id, { ...lease.prompt, id: promptId, resume: true }, signal);
          if (queued.data?.id !== promptId || queued.data?.sessionID !== id)
            throw new Error('OpenCode did not acknowledge the bound task message');
          await Promise.race([api.wait(id, signal), events.then(() => {
            throw new Error('OpenCode event stream ended before native execution settled');
          })]);
          const info = requiredSession(await api.status(id, signal), id);
          const delivered = await api.message(id, promptId, signal);
          if (delivered.data?.id !== promptId || delivered.data?.type !== 'user')
            throw new Error('OpenCode task message is absent from the native transcript');
          if (!['succeeded', 'failed', 'interrupted'].includes(info.outcome))
            throw new Error('OpenCode native execution has no confirmed outcome');
          const status = { succeeded: 'completed', failed: 'failed', interrupted: 'aborted' }[info.outcome];
          outcome = { status, info, promptId };
        } catch (error) {
          if (signal.reason?.name === 'WorkerDetached') return { status: 'detached' };
          if (!lease) {
            const status = signal.reason?.name === 'AbortError' ? 'aborted' : 'failed';
            await gateway.finish?.(contract, { status, iterations: 0,
              summary: 'OpenCode isolated Worker preparation stopped', operationId: null });
            return { status, error: 'OpenCode isolated Worker preparation stopped' };
          }
          let stopProof;
          if (nativeReady && dispatched) {
            // Native idle only proves the session stopped, so the executor
            // must also confirm that the entire task container stopped.
            try {
              const stop = AbortSignal.timeout(5000);
              await api.cancel(sessionId, stop);
              await api.wait(sessionId, stop);
            } catch { /* Reconciliation below provides the authoritative stop proof. */ }
            stopProof = await lease.revoke();
            if (stopProof?.running !== false) throw new Error('OpenCode isolated Worker stop is unconfirmed');
          }
          const status = signal.reason?.name === 'AbortError' ? 'aborted' : 'failed';
          outcome = { status, error: String((signal.aborted ? signal.reason : error)?.message).slice(0, 512), promptId,
            ...(stopProof ? { stopProof } : {}),
            endReason: signal.reason?.name === 'TimeoutError' ? 'DEADLINE_EXCEEDED'
              : status === 'aborted' ? 'USER_CANCELLED' : 'NATIVE_EXECUTION_ERROR' };
        } finally {
          clearDeadline();
          subscription?.abort();
          await events?.catch(() => {});
          if (!outcome) await lease?.close({ detached: signal.reason?.name === 'WorkerDetached' });
        }
        try {
          return await lease.settle(outcome);
        } finally {
          await lease.close();
        }
      },
    };
  }
}
