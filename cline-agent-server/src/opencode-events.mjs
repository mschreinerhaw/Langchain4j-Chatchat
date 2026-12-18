const sessionId = /^ses_[A-Za-z0-9_-]{1,128}$/;
const messageId = /^msg_[A-Za-z0-9_-]{1,128}$/;
const previewLimit = 8192;
const intervalMs = 750;
const maxSessions = 256;

// Native text deltas are volatile; the text end is authoritative on replay.
export function openCodeTextEvents(emit) {
  const previews = new Map();
  return ({ type, data }, now = Date.now()) => {
    if (!['session.text.delta', 'session.text.ended', 'session.reasoning.ended'].includes(type) || !data) return;
    if (!sessionId.test(data.sessionID ?? '') || !messageId.test(data.assistantMessageID ?? '')
        || !Number.isSafeInteger(data.ordinal) || data.ordinal < 0) return;
    const part = [data.sessionID, data.assistantMessageID, data.ordinal].join(':');
    // Only completed, scoped reasoning parts. Never forward provider state or signatures.
    if (type === 'session.reasoning.ended') {
      if (typeof data.text === 'string' && data.text.trim()) emit('native.event', {
        type: 'agent_event', event: {type: 'content_end', contentType: 'opencode_thought', part,
          text: data.text.slice(0, previewLimit)},
      });
      return;
    }
    const publish = (type, text) => emit('native.event', {
      type: 'agent_event', event: { type, contentType: 'text', part, text },
    });
    if (type === 'session.text.ended' && typeof data.text === 'string') {
      previews.delete(part);
      publish('content_end', data.text.slice(0, previewLimit));
    } else if (type === 'session.text.delta' && typeof data.delta === 'string' && data.delta) {
      const previous = previews.get(part);
      if (!previous && previews.size >= 32) return;
      const text = ((previous?.text ?? '') + data.delta).slice(0, previewLimit);
      if (text === previous?.text) return;
      const flush = !previous || now - previous.publishedAt >= intervalMs || text.length === previewLimit;
      previews.set(part, { text, publishedAt: flush ? now : previous.publishedAt });
      if (flush) publish('content_preview', text);
    }
  };
}

export function openCodeSessionScope(root, descendants = []) {
  const sessions = new Set([root, ...descendants]);
  return ({ type, data }) => {
    if (!sessionId.test(data?.sessionID ?? '')) return false;
    // A fork records ancestry but runs independently of the source Session.
    if (!sessions.has(data.sessionID) && type === 'session.created'
        && sessions.has(data.parentID) && sessions.size < maxSessions) sessions.add(data.sessionID);
    return sessions.has(data.sessionID);
  };
}


export async function restoreOpenCodeSessionScope(api, root, signal) {
  const sessions = new Set([root]);
  for (const parent of sessions) {
    const remaining = maxSessions - sessions.size;
    if (!remaining) break;
    for (const child of await api.children(parent, remaining, signal)) {
      if (!sessionId.test(child?.id ?? '') || child.parentID !== parent || sessions.has(child.id))
        throw new Error('Invalid OpenCode Session ancestry');
      sessions.add(child.id);
    }
  }
  sessions.delete(root);
  return openCodeSessionScope(root, sessions);
}
