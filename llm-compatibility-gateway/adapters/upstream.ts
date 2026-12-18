import { waitForEngine } from '../server/embedded.js';
import { Agent, request } from 'undici';
import { GatewayError, type Service } from '../server/config.js';
import { upstreamEndpoint } from '../protocol/origin.js';

export interface Adapter {
  endpoint(service: Service, operation: 'chat' | 'models'): URL;
}

const compatible: Adapter = {
  endpoint: (service, operation) => upstreamEndpoint(service.origin, operation === 'chat' ? service.chatPath : service.modelsPath),
};

// Each profile currently uses its OpenAI-compatible interface.
export const adapters: Record<Service['framework'], Adapter> = {
  openai: compatible, litellm: compatible, 'litellm-embedded': compatible, vllm: compatible, sglang: compatible, ollama: compatible,
  xinference: compatible, 'lm-studio': compatible, 'llama.cpp': compatible, localai: compatible, custom: compatible,
};

export function openUpstream(service: Service, operation: 'chat' | 'models', signal: AbortSignal,
  headers: Record<string, string>, payload?: unknown, timeout = { firstMs: 0, idleMs: 0 }) {
  const url = adapters[service.framework].endpoint(service, operation);
  const embedded = service.framework === 'litellm-embedded' && operation === 'chat';
  let dispatcher: Agent | undefined;
  const connect = () => new Agent({ connect: { timeout: service.connectMs, ca: service.ca, rejectUnauthorized: true } });
  const authorized = { ...headers };
  if (service.apiKey) authorized[service.authHeader] = service.authPrefix + service.apiKey;
  const firstController = new AbortController();
  const expire = () => firstController.abort(new GatewayError(504, 'first_packet_timeout', '上游首包超时'));
  const timer = timeout.firstMs > 0 ? setTimeout(expire, timeout.firstMs).unref() : undefined;
  const stopFirstTimer = () => clearTimeout(timer);
  const abort = timer ? AbortSignal.any([signal, firstController.signal]) : signal;
  const response = (async () => {
    if (embedded) {
      const engine = await waitForEngine(abort);
      abort.throwIfAborted();
      dispatcher = new Agent();
      const extra = Object.fromEntries(Object.entries(headers).filter(([name]) =>
        !['content-type', 'accept', 'x-litellm-num-retries'].includes(name)));
      return request(engine.url, {
        method: 'POST', dispatcher, signal: abort, headers: { 'content-type': 'application/json', authorization: 'Bearer ' + engine.token },
        headersTimeout: timeout.firstMs, bodyTimeout: timeout.idleMs,
        body: JSON.stringify({ body: payload, key: service.apiKey, ca: service.ca, connectMs: service.connectMs,
          base: url.href.replace(/\/chat\/completions$/, ''), headers: extra }),
      });
    }
    dispatcher = connect();
    return request(url, {
      method: operation === 'chat' ? 'POST' : 'GET', body: payload === undefined ? undefined : JSON.stringify(payload),
      headers: authorized, dispatcher, signal: abort,
      headersTimeout: timeout.firstMs, bodyTimeout: timeout.idleMs,
    });
  })();
  // The trace writer can wait for downstream backpressure before awaiting this promise.
  void response.catch(() => {});
  return { response, url, stopFirstTimer, close: async () => { stopFirstTimer(); await dispatcher?.destroy(); } };
}
