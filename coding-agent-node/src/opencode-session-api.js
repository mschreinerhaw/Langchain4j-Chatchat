import { TextDecoderStream } from 'node:stream/web';

export const OPENCODE_VERSION = '2.7.0';

// The transport belongs to the task-scoped executor. No URL or credentials
// from the task payload are used to connect to the native control plane.
export class OpenCodeSessionApi {
  constructor(request) {
    this.request = request;
  }

  async call(path, { method = 'GET', body, signal, stream = false } = {}) {
    const response = await this.request(path, {
      method, signal, redirect: 'error',
      headers: { accept: stream ? 'text/event-stream' : 'application/json',
        ...(body === undefined ? {} : { 'content-type': 'application/json' }) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (!response.ok) {
      const invalidPrompt = response.status === 400 && method === 'POST' && path.endsWith('/prompt');
      const detail = invalidPrompt ? await response.json().catch(() => null) : null;
      if (!invalidPrompt) await response.body?.cancel();
      throw Object.assign(new Error(`OpenCode native API returned HTTP ${response.status}`), {
        nativeStatus: response.status,
        imageAdmissionRejected: detail?._tag === 'InvalidRequestError' && detail.field === 'files',
      });
    }
    if (stream) {
      if (!response.headers.get('content-type')?.startsWith('text/event-stream')) {
        await response.body?.cancel();
        throw new Error('Invalid OpenCode event stream');
      }
      return response.body;
    }
    return response.status === 204 ? undefined : response.json();
  }

  create(body, signal) { return this.call('/api/session', { method: 'POST', body, signal }); }
  status(id, signal) { return this.call(this.sessionPath(id), { signal }); }
  setShellEnvironment(id, variables, signal) {
    return this.call(this.sessionPath(id) + '/environment', { method: 'PUT', body: { variables }, signal });
  }
  async children(id, limit, signal) {
    this.sessionPath(id);
    const query = new URLSearchParams({ parentID: id, limit: String(limit) });
    const { data } = await this.call('/api/session?' + query, { signal });
    if (!Array.isArray(data) || data.length > limit || data.some(child => child?.parentID !== id))
      throw new Error('Invalid OpenCode child Session page');
    return data;
  }
  async *history(id, signal, { type, limit = 100 } = {}) {
    const path = this.sessionPath(id) + '/message';
    const params = new URLSearchParams({ order: 'desc', limit: String(limit) });
    if (type) params.set('type', type);
    const cursors = new Set();
    for (;;) {
      const page = await this.call(path + '?' + params, { signal });
      if (!Array.isArray(page?.data)) throw new Error('Invalid OpenCode transcript page');
      yield* page.data;
      const cursor = page.cursor?.next;
      if (!cursor) return;
      if (typeof cursor !== 'string' || cursors.has(cursor)) throw new Error('Invalid OpenCode transcript cursor');
      cursors.add(cursor);
      params.delete('order');
      params.set('cursor', cursor);
    }
  }
  message(id, messageId, signal) {
    if (typeof messageId !== 'string' || !/^msg_[A-Za-z0-9_-]{1,128}$/.test(messageId))
      throw new TypeError('Invalid OpenCode message ID');
    return this.call(this.sessionPath(id) + '/message/' + encodeURIComponent(messageId), { signal });
  }
  command(id, body, signal) { return this.call(this.sessionPath(id) + '/command', { method: 'POST', body, signal }); }
  prompt(id, body, signal) { return this.call(this.sessionPath(id) + '/prompt', { method: 'POST', body, signal }); }
  wait(id, signal) {
    return this.call('/api/experimental/session/' + encodeURIComponent(id) + '/wait', { method: 'POST', signal });
  }
  cancel(id, signal) {
    return this.call(this.sessionPath(id) + '/interrupt', { method: 'POST', signal });
  }
  sessionPath(id) {
    if (typeof id !== 'string' || !/^ses_[A-Za-z0-9_-]{1,128}$/.test(id)) throw new TypeError('Invalid OpenCode Session ID');
    return '/api/session/' + encodeURIComponent(id);
  }

  async subscribe(signal) {
    const stream = await this.call('/api/event', { stream: true, signal });
    return readEvents(stream, signal);
  }
}

async function* readEvents(stream, signal) {
  const reader = stream.pipeThrough(new TextDecoderStream()).getReader();
  const cancel = () => { void reader.cancel(signal.reason).catch(() => {}); };
  signal?.addEventListener('abort', cancel, { once: true });
  let pending = '';
  let frame = [];
  let size = 0;
  try {
    signal?.throwIfAborted();
    for (;;) {
      const { value, done } = await reader.read();
      signal?.throwIfAborted();
      if (done) break;
      pending += value;
      let end;
      while ((end = pending.indexOf('\n')) !== -1) {
        const line = pending.slice(0, end).replace(/\r$/, '');
        pending = pending.slice(end + 1);
        if (!line) {
          if (frame.length) yield JSON.parse(frame.join('\n'));
          frame = [];
          size = 0;
        } else if (line.startsWith('data:')) {
          const data = line.slice(5).replace(/^ /, '');
          size += data.length;
          if (size > 1024 * 1024) throw new Error('OpenCode event exceeds limit');
          frame.push(data);
        }
      }
      if (pending.length > 1024 * 1024) throw new Error('OpenCode event line exceeds limit');
    }
  } finally {
    signal?.removeEventListener('abort', cancel);
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
