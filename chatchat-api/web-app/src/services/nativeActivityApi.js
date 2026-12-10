import {apiRequest} from './api';

export async function requestWithNativeActivity(path, body, {onActivity, ...options} = {}) {
  const submission = {...options, method: 'POST', body: JSON.stringify(body)};
  if (!onActivity || !globalThis.crypto?.getRandomValues) return apiRequest(path, submission);

  const progressId = Array.from(globalThis.crypto.getRandomValues(new Uint8Array(16)),
    value => value.toString(16).padStart(2, '0')).join('');
  const polling = new AbortController();
  let timer;
  const poll = async () => {
    try {
      const events = await apiRequest(`${path}/progress/${progressId}`, {
        workspaceContext: options.workspaceContext, signal: polling.signal, cache: 'no-store'
      });
      if (!polling.signal.aborted && Array.isArray(events) && events.length) onActivity(events);
    } catch {
      // A progress poll may fail while the original request still completes.
    } finally {
      if (!polling.signal.aborted) timer = setTimeout(poll, 1000);
    }
  };

  timer = setTimeout(poll, 350);
  try {
    return await apiRequest(`${path}?progressId=${progressId}`, submission);
  } finally {
    polling.abort();
    clearTimeout(timer);
  }
}
