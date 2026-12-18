import {setTimeout as delay} from 'node:timers/promises';

const shellId = /^sh_[A-Za-z0-9_-]{1,128}$/;

// A foreground timeout ends the tool call, not the command. Native Shell
// completion creates a synthetic message and resumes the same turn by itself.
export async function waitForShellResults(api, session, prompt, signal, emit) {
  const pending = new Map();
  let cursor, awaitingIdle = false, interval = 250;
  for (;;) {
    signal.throwIfAborted();
    let newest, bound = false, idle, resultBeforeIdle = false;
    const completed = new Map();
    for await (const message of api.history(session, signal, {limit:cursor ? 10 : 100})) {
      if (message.type === 'user') {
        if (message.id !== prompt) throw Error('OpenCode Shell turn was superseded');
        bound = true;
        break;
      }
      if (cursor && message.id === cursor) {
        bound = true;
        break;
      }
      newest ??= message.id;
      if (message.type === 'idle') idle ??= message;
      if (message.type === 'synthetic' && message.metadata?.source === 'shell') {
        const {shellID,state} = message.metadata;
        if (shellId.test(shellID) && ['completed','failed','cancelled','killed','timed_out'].includes(state)) {
          completed.set(shellID, message.metadata);
          if (!idle) resultBeforeIdle = true;
        }
      }
      if (message.type !== 'assistant') continue;
      for (const part of message.content ?? []) {
        const meta = part.state?.metadata;
        if (part.type !== 'tool' || part.name !== 'shell' || meta?.status !== 'running') continue;
        if (!shellId.test(meta.shellID)) throw Error('Unbound OpenCode background Shell');
        pending.set(meta.shellID,part.id);
      }
    }
    if (!bound) throw Error('OpenCode Shell turn is absent from history');
    if (idle && ['failed','interrupted'].includes(idle.outcome)) return false;
    for (const [id, metadata] of completed) {
      const call = pending.get(id);
      if (!call) continue;
      pending.delete(id);
      const success = metadata.state === 'completed' && metadata.exit === 0;
      emit({type:'runtime.shell.result',data:{sessionID:session,id:call, shellID:id,
        ...(Number.isInteger(metadata.exit) ? {exitCode:metadata.exit} : {}),
        success, state:metadata.state, truncated:metadata.truncated === true}});
    }
    if (resultBeforeIdle) awaitingIdle = true;
    else if (idle) awaitingIdle = false;
    if (!pending.size && !awaitingIdle) return Boolean(cursor || completed.size);
    cursor = newest ?? cursor;
    // Only inspect new native history. Never submit a prompt or execute a
    // command to poll. The Worker lifecycle cancels this wait at the deadline.
    await delay(interval, undefined, {signal});
    interval = newest ? 250 : Math.min(interval * 2, 2000);
  }
}

// A lost HTTP acknowledgement can coincide with completed model work.
// Check this prompt before reattaching to an active wait or accepting an
// already durable terminal record. Neither operation resubmits model work.
export async function waitForTurn(api, session, prompt, signal) {
  try {
    await api.wait(session, signal);
  } catch (error) {
    signal.throwIfAborted();
    if (error.nativeStatus || !['ECONNRESET','UND_ERR_SOCKET','EPIPE'].includes(error.cause?.code ?? error.code))
      throw error;
    let idle;
    for await (const message of api.history(session, signal)) {
      if (message.type === 'idle') idle ??= message;
      if (message.type !== 'user') continue;
      if (message.id !== prompt) break;
      const {data} = await api.status(session, signal);
      if (data?.id !== session || !Number.isFinite(data.time?.busy)) break;
      if (data.time.busy > (data.time.idle ?? 0)) {
        signal.throwIfAborted();
        return api.wait(session, signal);
      }
      if (['succeeded','failed','interrupted'].includes(idle?.outcome)
          && data.outcome === idle.outcome && data.time.idle >= data.time.busy) return;
      break;
    }
    throw error;
  }
}
