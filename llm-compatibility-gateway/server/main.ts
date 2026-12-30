import { engineEndpoint, stopEngine } from './embedded.js';
import { isLiteLLM, isEmbeddingService } from './config.js';
import { timingSafeEqual, createHash, randomBytes, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdirSync } from 'node:fs';
import { readFile, writeFile, rename } from 'node:fs/promises';
import { createServer as createHttp, type Server as HttpServer, type ServerResponse } from 'node:http';
import { createServer as createHttps, type Server as HttpsServer } from 'node:https';
import { isIP } from 'node:net';
import { TLSSocket, type TlsOptions } from 'node:tls';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import Fastify, { type FastifyReply, type FastifyRequest } from 'fastify';
import staticFiles from '@fastify/static';
import { z } from 'zod';
import { settings, limits, Store, GatewayError, withProfile, profileSchema, type Config } from './config.js';
import { embeddings, proxy, translate, prepare, redact, outgoingHeaders, inFlight, upstreamModels, processingMode } from './proxy.js';
import { diagnose } from './diagnostics.js';
import { isObject, applyRules, type JsonObject } from '../protocol/rules.js';
import { profileNames, type Profile } from '../protocol/profiles.js';
import { CertificateStore, importSchema, namesSchema } from './tls.js';
import { probeGateway, requestGateway } from './transport.js';
import { checkIntegrationResponse, integrationBody } from './integration.js';
import { trafficRanges, type TrafficRange } from './traffic.js';
import { runtimeRequest } from '../protocol/runtime.js';
import { litellmRequest } from '../protocol/litellm.js';
import {protocolSummary} from './protocol-observation.js';
import {protocolProbe} from './protocol-probe.js';
import {MetricQueue} from './metrics-writer.js';
import {CaptureQueue} from './capture-queue.js';
import { RequestCapture } from './request-capture.js';
import { UpstreamErrorLog } from './upstream-error-log.js';
import { ModelFailover, modelRoutes } from './model-failover.js';

const settingsValue = settings();
const version = '1.2.0-rc.1';
const dataDir = process.env.DATA_DIR ?? '/app/data';
mkdirSync(dataDir, { recursive: true, mode: 0o700 });
const store = new Store(resolve(dataDir, 'gateway.sqlite'), settingsValue.key, settingsValue.origins);
const certificates = process.env.GATEWAY_HTTP_ONLY === 'true' ? undefined
  : new CertificateStore(process.env.TLS_DATA_DIR ?? '/app/certs', settingsValue.key);
const readPort = (key: string, fallback: number) => z.coerce.number().int().min(1).max(65535).parse(process.env[key] || fallback);
const httpPort = readPort('HTTP_TEST_PORT', 18080);
const managedHttp = !!certificates && process.env.HTTP_MANAGED === 'true';
const httpState = resolve(dataDir,'http-access.json');
let httpEnabled = !certificates || process.env.ENABLE_HTTP_TEST === 'true';
if (managedHttp) {
  try { httpEnabled = JSON.parse(await readFile(httpState,'utf8')).enabled === true; }
  catch (e) {
    if ((e as NodeJS.ErrnoException).code !== 'ENOENT') {
      httpEnabled = false;
      console.error('HTTP disabled: invalid or unreadable http-access.json');
    }
  }
}
const httpPublicPort = managedHttp || httpEnabled ? readPort('HTTP_PUBLIC_PORT', httpPort) : undefined;
const apiPort = certificates ? readPort('HTTPS_PORT', 8443) : httpPort;
const adminPort = readPort('ADMIN_PORT', 18081);
const apiPublicPort = readPort(certificates ? 'HTTPS_PUBLIC_PORT' : 'HTTP_PUBLIC_PORT', apiPort);
const gatewayUrl = () => {
  const name = certificates?.primaryName;
  const host = name && isIP(name) === 6 ? '[' + name + ']' : name;
  const port = certificates?.publicPort ?? apiPublicPort;
  return host ? 'https://' + host + (port === 443 ? '' : ':' + port) + '/v1' : undefined;
};
const options = { bodyLimit: limits().requestBytes, logger: false, genReqId: () => randomUUID(), requestTimeout: 30_000 };
const serverFactory: typeof options & { serverFactory?: import('fastify').FastifyServerFactory<HttpServer> } = certificates
  ? { ...options, serverFactory: handler => createHttps(certificates.options, handler) as unknown as HttpServer } : options;
const api = Fastify(serverFactory);
const admin = Fastify(serverFactory);
const sessions = new Map<string, number>();
const requestCapture = new RequestCapture();
const monitor=new MetricQueue(resolve(dataDir,'gateway.sqlite'));
const history=new CaptureQueue(resolve(dataDir,'capture.sqlite'),settingsValue.key,settingsValue.clients,hours=>monitor.retention(hours));
const upstreamErrorLog = new UpstreamErrorLog(resolve(dataDir, 'model-errors.ndjson'));
type LabTrace = (stage: string, value: unknown) => Promise<void>;
const labRequests = new Map<string, { identity: string; profile: Profile; headers?: JsonObject; trace: LabTrace; probe?: boolean }>();
let loginFailures = 0;
let loginWindow = 0;
let checking = false;
let integrationChecks = 0;
const suppliedSecrets = [settingsValue.password, ...settingsValue.clients.map(client => client.key), settingsValue.key.toString('hex')];
const digest = (value: string) => createHash('sha256').update(value).digest();
const equal = (a: string, b: string) => timingSafeEqual(digest(a), digest(b));
const errorBody = (error: GatewayError) => ({ error: { message: error.message, code: error.code,
  type: error.status >= 500 ? 'server_error' : 'invalid_request_error', param: null,
  ...(error.failure ? { failure: error.failure } : {}) } });
const invalid = (message: string) => new GatewayError(400, 'invalid_request', message);
function localError(error: unknown) {
  if (error instanceof z.ZodError) return invalid(error.issues.map(issue => issue.path.join('.') + ' ' + issue.message).join(' · ').slice(0, 1000));
  if (error instanceof GatewayError) return error;
  if (isObject(error) && typeof error.statusCode === 'number' && error.statusCode < 500) {
    return new GatewayError(error.statusCode, 'invalid_request', 'HTTP 请求无效或超过大小限制');
  }
  return new GatewayError(500, 'internal_error', '网关内部错误');
}

for (const app of [api, admin]) {
  app.addHook('onRequest', async (req, reply) => {
    reply.header('x-request-id', req.id).header('cache-control', 'no-store').header('x-content-type-options', 'nosniff');
  });
  app.setErrorHandler((error, _req, reply) => {
    const failure = localError(error);
    reply.code(failure.status).send(errorBody(failure));
  });
}
api.addHook('onRequest', async (req, reply) => {
  if (['/health', '/ready'].includes(req.routeOptions.url ?? '')) return;
  const token = req.headers.authorization?.match(/^Bearer (.+)$/i)?.[1] ?? '';
  if (token.length <= 8192) {
    const client = settingsValue.clients.find(item => equal(item.key, token));
    if (client) { identities.set(req, client); return; }
  }
  reply.header('www-authenticate', 'Bearer');
  throw new GatewayError(401, 'invalid_api_key', '网关 API Key 无效');
});
type Client = (typeof settingsValue.clients)[number];
const identities = new WeakMap<FastifyRequest, Client>();
const forwardingRequests = new WeakSet<FastifyRequest>();
api.addHook('onResponse', async (req, reply) => {
  if (req.method !== 'POST' || reply.statusCode < 400 || forwardingRequests.has(req)) return;
  const route = req.routeOptions.url;
  const endpoint = route && ['/v1/chat/completions', '/v1/responses', '/v1/embeddings', '/v1/messages', '/v1/messages/count_tokens'].includes(route)
    ? route : 'unmatched';
  try {
    monitor.record(req.id, { endpoint, status: reply.statusCode, phase: 'gateway_ingress',
      client: identities.get(req)?.id, revision: store.snapshot.version });
  } catch { process.stderr.write('Failed to record request metadata\n'); }
});
let draining = false;
const downstreamRequests = new Map<AbortController, ServerResponse>();
function availableModels(config: Config, client: Client) {
  const services = new Set(config.services.filter(service => service.enabled).map(service => service.id));
  return config.models.filter(model => model.enabled && services.has(model.service)
    && (client.models.includes('*') || client.models.includes(model.alias)));
}
function visible(config: Config, req: FastifyRequest) {
  return availableModels(config, identities.get(req)!);
}
const modelInfo = (id: string) => ({ id, object: 'model', created: 0, owned_by: 'internal' });
api.get('/health', async () => ({ status: 'ok', version }));
api.get('/ready', async (_req, reply) => draining ? reply.code(503).send({ status: 'draining' })
  : { status: 'ready', configuration: store.snapshot.version });
api.get('/v1/models', async req => ({ object: 'list', data: visible(store.snapshot.config, req).map(model => modelInfo(model.alias)) }));
// LiteLLM discovery uses the same credentials and current alias grants as generation.
// Never serialize the underlying service, routing parameters or provider keys.
api.get('/v1/model/info', async req => ({
  data: visible(store.snapshot.config, req).map(({alias, service, contextWindow, maxOutput, capabilities}) => ({
    model_name: alias,
    model_info: {
      mode: store.snapshot.config.services.some(s=>s.id===service && isEmbeddingService(s)) ? 'embedding' : 'chat',
      max_input_tokens: contextWindow,
      max_output_tokens: maxOutput,
      supports_function_calling: capabilities.tools === 'supported',
      supports_vision: capabilities.vision === 'supported',
      supports_reasoning: capabilities.reasoning === 'supported',
    },
  })),
}));
api.get('/v1/models/*', async req => {
  const alias = (req.params as { '*': string })['*'];
  if (!visible(store.snapshot.config, req).some(model => model.alias === alias)) {
    throw new GatewayError(404, 'model_not_found', '模型不存在或未授权');
  }
  return modelInfo(alias);
});
const unsupported = () => { throw new GatewayError(501, 'unsupported_endpoint', '此版本不支持该 API'); };
for (const path of ['/v1/responses', '/v1/messages', '/v1/messages/count_tokens']) api.post(path, unsupported);
api.setNotFoundHandler((_req, reply) => reply.code(404).send(errorBody(new GatewayError(404, 'not_found', 'API 路径不存在'))));

function downstream(reply: FastifyReply) {
  const abort = new AbortController();
  const raw = reply.raw;
  const disconnected = new GatewayError(499, 'client_disconnected', 'Client connection closed');
  const closed = () => {
    downstreamRequests.delete(abort);
    if (!raw.writableFinished) abort.abort(disconnected);
  };
  raw.once('close', closed);
  if (raw.destroyed) closed();
  else downstreamRequests.set(abort, raw);
  let started = false;
  const start = (contentType: string, status = 200) => {
    if (started) return;
    abort.signal.throwIfAborted();
    reply.hijack();
    raw.writeHead(status, { 'content-type': contentType, 'cache-control': 'no-store, no-transform',
      'x-accel-buffering': 'no', 'x-request-id': String(reply.getHeader('x-request-id') ?? ''),
      'x-content-type-options': 'nosniff' });
    started = true;
  };
  const write = async (value: string, signal = abort.signal) => {
    signal.throwIfAborted();
    if (!raw.write(value)) await once(raw, 'drain', { signal });
  };
  return { abort, start, write, get started() { return started; }, end: () => raw.end() };
}

api.post('/v1/embeddings', async (req,reply) => {
  if (draining) throw new GatewayError(503,'gateway_draining','Gateway is draining');
  const body = req.body;
  if (!isObject(body) || typeof body.model !== 'string' ||
      !(typeof body.input === 'string' || Array.isArray(body.input)) || body.stream)
    throw invalid('向量请求需要 model 和 input，且不支持流式响应');
  const snapshot = store.snapshot;
  const model = visible(snapshot.config,req).find(m=>m.alias===body.model);
  const service = snapshot.config.services.find(s=>s.id===model?.service);
  if (!service || !model) throw new GatewayError(404,'model_not_found','模型不存在或未授权');
  const client = identities.get(req)!;
  const downstreamSignal = downstream(reply).abort.signal;
  const runtime = client.mode==='runtime_managed' ? runtimeRequest(req.headers,downstreamSignal) : undefined;
  const start = performance.now();
  forwardingRequests.add(req);
  let status=200;
  try {
    return await embeddings(service,model,body,runtime?.signal ?? downstreamSignal);
  } catch (error) {
    status=translate(error).status;
    throw error;
  } finally {
    runtime?.close();
    try {
      monitor.record(req.id,{endpoint:'/v1/embeddings', model:model.alias,client:client.id,status,
        revision:snapshot.version,elapsedMs:Math.round(performance.now()-start),...runtime?.trace});
    } catch { process.stderr.write('Embedding metrics unavailable\n'); }
  }
});

const modelFailover = new ModelFailover();
api.post('/v1/chat/completions', async (req, reply) => {
  if (draining) throw new GatewayError(503, 'gateway_draining', 'Gateway is draining');
  if (!isObject(req.body) || typeof req.body.model !== 'string') throw invalid('model 必须是字符串');
  const snapshot = store.snapshot;
  const identity = identities.get(req)!;
  const ticket = req.headers['x-gateway-lab-ticket'];
  const candidate = req.raw.socket.remoteAddress === '127.0.0.1' && typeof ticket === 'string' ? labRequests.get(ticket) : undefined;
  const lab = candidate?.identity === identity.id ? candidate : undefined;
  if (lab && typeof ticket === 'string') labRequests.delete(ticket);
  const profile = lab?.profile ?? identity.profile;
  const body = req.body;
  const client = downstream(reply);
  const start = performance.now();
  const model = visible(snapshot.config, req).find(item => item.alias === body.model);
  const service = snapshot.config.services.find(item => item.id === model?.service);
  forwardingRequests.add(req);
  const metrics: JsonObject = { client: identity.id, profile, model: model?.alias, upstreamModel: model?.upstream,
    upstreamOrigin: service?.origin, stream: body.stream === true, revision: snapshot.version };
  const mode = lab ? 'diagnostic' : identity.mode;
  metrics.mode = mode;
  let runtime: ReturnType<typeof runtimeRequest> | undefined;
  let recording:ReturnType<CaptureQueue['begin']>;
  let capture: ReturnType<RequestCapture['claim']>;
  try {
    if (mode === 'runtime_managed') runtime = runtimeRequest(req.headers, client.abort.signal);
    const signal = runtime?.signal ?? client.abort.signal;
    Object.assign(metrics, runtime?.trace);
    signal.throwIfAborted();
    if (!model || !service) throw new GatewayError(404, 'model_not_found', '模型不存在或未授权');
    if(!lab)try{
      recording=history.begin(req.id,identity.id,model.alias,body,runtime?.trace);
    }catch{process.stderr.write('Capture policy unavailable\n');}
    if (!lab) capture = requestCapture.claim(model.alias, identity.id, {
      gatewayRequestId: req.id, endpoint: '/v1/chat/completions', clientId: identity.id,
      profile, mode, revision: snapshot.version, ...runtime?.trace,
    }, body, [...suppliedSecrets, service.apiKey ?? '']);
    if (lab) {
      const socket = req.raw.socket;
      await lab.trace('client', redact(body, [...suppliedSecrets, service.apiKey ?? '']));
      await lab.trace('transport', { protocol: socket instanceof TLSSocket ? socket.getProtocol() : 'HTTP',
        verified: socket instanceof TLSSocket, authenticated: true, profile, gatewayRequestId:req.id });
    }
    const invoke = (route: {model: typeof model; service: typeof service}) => {
      metrics.routedModel = route.model.alias;
      metrics.upstreamModel = route.model.upstream;
      metrics.upstreamOrigin = route.service.origin;
      return proxy({ body, model: withProfile({...route.model, alias:model.alias}, profile), service:route.service,
      signal, mode, metrics, probe: lab?.probe,
      history:recording,onForward: capture?.forwarded, onFrame: capture?.frame,
      onUpstreamError: details => upstreamErrorLog.write({ gatewayRequestId: req.id, ...details }),
      trace: lab ? async (stage, value) => { if (stage !== 'client') await lab.trace(stage, value); } : undefined,
      headers: lab?.headers, secrets: suppliedSecrets,
      writer: { start: status => client.start('text/event-stream; charset=utf-8', status), write: client.write } });
    };
    const primary = {model,service};
    const result = lab ? await invoke(primary) : await modelFailover.run(snapshot.version,
      modelRoutes(primary,visible(snapshot.config,req),snapshot.config.services),signal,()=>client.started,invoke);
    metrics.status = result.status;
    await lab?.trace('compatibility', { status: 'PASS', profile, format: body.stream ? 'SSE' : 'JSON',
      nativeToolRequest: Array.isArray(body.tools) && body.tools.length > 0 });
    if (client.started) client.end();
    else if (!client.abort.signal.aborted) return reply.code(result.status).send(result.data);
  } catch (error) {
    const failure = translate(error);
    metrics.status = failure.status;
    metrics.error = failure.code;
    if (!client.abort.signal.aborted) {
      try { await lab?.trace('compatibility', { status: 'FAIL', profile, httpStatus: failure.status, ...errorBody(failure) }); }
      catch { /* The admin client disconnected while receiving the trace. */ }
      if (!client.started) {
        if (failure.code === 'concurrency_limit') reply.header('retry-after', '1');
        if (failure.failure?.retryAfterMs !== undefined) {
          reply.header('retry-after', String(Math.ceil(failure.failure.retryAfterMs / 1000)));
        }
        reply.header('x-gateway-error-code', failure.code);
        return reply.code(failure.status).send(errorBody(failure));
      }
      if (failure.failure) {
        failure.failure = { ...failure.failure, retryable: false, recovery: 'none' };
      }
      try { await client.write('data: ' + JSON.stringify(errorBody(failure)) + '\n\n'); }
      catch { /* Client disconnected while reporting the stream error. */ }
      client.end();
    }
  } finally {
    runtime?.close();
    if(recording&&model)try{
      recording.finish({...metrics,elapsedMs:Math.round(performance.now()-start)});
    }catch{process.stderr.write('Capture history unavailable\n');}
    capture?.finished({ status: metrics.status, upstreamStatus: metrics.upstreamStatus, error: metrics.error,
      elapsedMs: Math.round(performance.now() - start) });
    try { monitor.record(req.id, { ...metrics, phase: 'gateway_forwarding', elapsedMs: Math.round(performance.now() - start),
      clientDisconnected: client.abort.signal.reason?.code === 'client_disconnected' }); }
    catch { process.stderr.write('Failed to record request metadata\n'); }
  }
});

function session(req: FastifyRequest) {
  return req.headers.cookie?.match(/(?:^|;\s*)gateway_session=([a-f0-9]{64})(?:;|$)/)?.[1] ?? '';
}
function sessionCookie(token: string, age: number) {
  return `gateway_session=${token}; Path=/admin; HttpOnly; SameSite=Strict; Max-Age=${age}${certificates || process.env.ADMIN_SECURE_COOKIE === 'true' ? '; Secure' : ''}`;
}

admin.addHook('onRequest', async (req, reply) => {
  reply.header('referrer-policy', 'no-referrer').header('x-frame-options', 'DENY')
    .header('content-security-policy', "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'");
  if (!req.routeOptions.url?.startsWith('/admin/')) return;
  if (req.method !== 'GET' && req.headers['sec-fetch-site'] === 'cross-site') throw new GatewayError(403, 'cross_origin', '禁止跨站管理请求');
  if (req.routeOptions.url === '/admin/login') return;
  if ((sessions.get(session(req)) ?? 0) < Date.now()) throw new GatewayError(401, 'login_required', '请登录管理平台');
});
admin.post('/admin/login', async (req, reply) => {
  const password = isObject(req.body) ? req.body.password : undefined;
  if (Date.now() - loginWindow > 60_000) { loginWindow = Date.now(); loginFailures = 0; }
  if (loginFailures >= 20) throw new GatewayError(429, 'login_rate_limit', '登录尝试过多，请稍后重试');
  if (typeof password !== 'string' || password.length > 8192 || !equal(password, settingsValue.password)) {
    loginFailures++;
    throw new GatewayError(401, 'invalid_credentials', '管理员密码无效');
  }
  for (const [token, expires] of sessions) if (expires < Date.now()) sessions.delete(token);
  if (sessions.size >= 128) sessions.delete(sessions.keys().next().value!);
  sessions.delete(session(req));
  const token = randomBytes(32).toString('hex');
  sessions.set(token, Date.now() + 28_800_000);
  return reply.header('set-cookie', sessionCookie(token, 28_800)).send({ authenticated: true });
});
admin.post('/admin/logout', async (req, reply) => {
  requestCapture.clear(session(req));
  sessions.delete(session(req));
  return reply.header('set-cookie', sessionCookie('', 0)).send({ authenticated: false });
});
const publishedConfig = () => ({ ...store.publicVersion(), allowedOrigins: [...store.allowedOrigins], apiBaseUrl: gatewayUrl() });
function warmEngine() {
  if (store.snapshot.config.services.some(s => s.enabled && s.framework === 'litellm-embedded')) {
    void engineEndpoint().catch(() => process.stderr.write('Embedded LiteLLM startup failed\n'));
  }
}
function publishConfig(...args: Parameters<Store['publish']>) {
  const result = store.publish(...args);
  warmEngine();
  return result;
}
admin.get('/admin/config', async () => publishedConfig());
history.register(admin,session);
admin.get('/admin/request-capture/export', async (req,reply) => {
  reply.header('Cache-Control','no-store');
  const data=requestCapture.export(session(req),previewQuery.parse(req.query).id);
  await history.audit(session(req),'preview-export',!!data,data?1:0,data?createHash('sha256').update(JSON.stringify(data)).digest('hex'):'');
  if (!data) throw new GatewayError(404,'capture_unavailable','没有可导出的响应');
  return data;
});
const previewQuery=z.object({id:z.string().uuid().optional()});
admin.get('/admin/request-capture', async req => requestCapture.status(session(req),previewQuery.parse(req.query).id));
admin.post('/admin/request-capture', async req => {
  const { alias, clientId } = z.object({ alias: z.string().min(1).max(240), clientId: z.string().min(1).max(240).optional() }).parse(req.body);
  const clients = clientId === undefined ? settingsValue.clients : settingsValue.clients.filter(client => client.id === clientId);
  if (!clients.some(client => availableModels(store.snapshot.config, client).some(model => model.alias === alias)))
    throw new GatewayError(404, 'client_model_not_found', '该客户端没有可捕获的已授权模型');
  if (!requestCapture.arm(session(req), alias, clientId))
    throw new GatewayError(409, 'capture_busy', '其他管理员正在捕获请求');
  return requestCapture.status(session(req));
});
admin.delete('/admin/request-capture', async req => {
  requestCapture.clear(session(req));
  return requestCapture.status(session(req));
});
const tlsStore = () => {
  if (!certificates) throw new GatewayError(409, 'tls_disabled', '当前只启用了 HTTP 测试模式');
  return certificates;
};
const clientState = z.enum(['trusted','http_ready','waiting','failed','restart_required','unreachable']);
async function consumerTrust() {
  try {
    const raw = await readFile(resolve(dataDir,'consumer-trust.json'),'utf8');
    return z.object({
      url:z.string().max(300).regex(/^https?:\/\/[a-zA-Z0-9.:\[\]-]+:\d+\/v1$/),
      checkedAt:z.number().int().positive(), fingerprint:z.string().regex(/^[a-f0-9]{64}$/).optional(),
      clients:z.object({api:clientState,mcp:clientState})
    }).parse(JSON.parse(raw));
  } catch { return undefined; }
}
admin.get('/admin/tls', async () => ({ enabled: Boolean(certificates), listener: apiPort,
  consumers: await consumerTrust(),
  publicPort: certificates?.publicPort ?? apiPublicPort, adminPort, apiBaseUrl: gatewayUrl(), certificate: certificates?.status(),
  httpPublicPort: httpEnabled ? httpPublicPort : undefined, managedHttp, httpPort: httpPublicPort, httpBind:process.env.HTTP_BIND,
  clients: settingsValue.clients.map(({ id, profile, models }) => ({ id, profile, models })), profiles: profileNames }));
let changingHttp = false;
admin.patch('/admin/tls/http', async req => {
  if (!managedHttp || !(req.raw.socket instanceof TLSSocket))
    throw new GatewayError(403,'http_not_managed','请使用 HTTPS 管理端，并确认部署时已映射 HTTP 端口');
  const { enabled, confirmPlaintext } = z.object({enabled:z.boolean(),confirmPlaintext:z.boolean()}).strict().parse(req.body);
  if (enabled && !confirmPlaintext) throw new GatewayError(400,'http_confirmation','请确认 HTTP 明文传输风险');
  if (changingHttp || draining) throw new GatewayError(409,'http_busy','网关正在切换状态，请稍后刷新');
  changingHttp = true;
  let next:HttpServer|undefined;
  try {
    if (enabled && !httpEnabled) next = await openHttp();
    await writeFile(httpState+'.tmp', JSON.stringify({enabled,changedAt:Date.now()}), {mode:0o600});
    await rename(httpState+'.tmp',httpState);
    httpEnabled = enabled;
    if (next) testServer = next;
    if (!enabled) {
      testServer?.close();
      testServer = undefined;
    }
    console.info(JSON.stringify({event:'admin.http-access',enabled,port:httpPublicPort}));
    return {enabled};
  } catch (error) {
    next?.close();
    throw new GatewayError(500,'http_switch_failed',(error as NodeJS.ErrnoException).code==='EADDRINUSE'
      ? 'HTTP 监听端口已被占用' : 'HTTP 切换失败，请检查端口及数据目录写入权限');
  } finally { changingHttp = false; }
});
admin.post('/admin/integration/key', async req => {
  if (!(req.raw.socket instanceof TLSSocket)) {
    throw new GatewayError(403, 'https_required', '请通过 HTTPS 管理台查看网关 API Key');
  }
  const { clientId, alias } = z.object({
    clientId: z.string().max(240), alias: z.string().max(240),
  }).parse(req.body);
  const client = settingsValue.clients.find(item => item.id === clientId);
  if (!client || !availableModels(store.snapshot.config, client).some(model => model.alias === alias)) {
    throw new GatewayError(404, 'client_model_not_found', '客户端或已授权的模型不存在');
  }
  return { apiKey: client.key };
});
admin.post('/admin/integration/test', async (req, reply) => {
  const { protocol, clientId, alias, mode } = z.object({
    protocol: z.enum(['http', 'https']), clientId: z.string().max(240), alias: z.string().max(240),
    mode: z.enum(['models', 'chat', 'sse', 'tool']),
  }).parse(req.body);
  if (protocol === 'http' && !httpEnabled || protocol === 'https' && !certificates?.primaryName) {
    throw invalid('所选协议未启用');
  }
  const client = settingsValue.clients.find(item => item.id === clientId);
  const snapshot = store.snapshot;
  const model = client && availableModels(snapshot.config, client).find(item => item.alias === alias);
  if (!client || !model) throw new GatewayError(404, 'client_model_not_found', '客户端或已授权的模型不存在');
  if (integrationChecks >= 4) throw new GatewayError(429, 'integration_busy', '在线测试并发请求过多');
  const service = snapshot.config.services.find(item => item.id === model.service)!;
  const secrets = [...suppliedSecrets, service.apiKey ?? ''];
  const tcp = { port: protocol === 'https' ? apiPort : httpPort, host: protocol === 'https' ? certificates?.primaryName : undefined,
    ca: certificates?.ca, signal: AbortSignal.any([downstream(reply).abort.signal, AbortSignal.timeout(90_000)]) };
  const checks: Array<{ name: string; passed: boolean; request: object; response?: object }> = [];
  async function run(name: string, path: string, verify: (value: Awaited<ReturnType<typeof probeGateway>>) => boolean | Promise<boolean>,
    bearer?: string, body?: object, ticket?: string) {
    const request = { method: body ? 'POST' : 'GET', path, body };
    try {
      const response = await probeGateway({ ...tcp, path, bearer, ticket, body });
      const passed = await verify(response);
      checks.push({ name, passed, request, response });
      return response;
    } catch {
      checks.push({ name, passed: false, request, response: { error: tcp.signal.aborted ? '测试已取消或超时'
        : protocol === 'https' ? 'HTTPS 证书、主机名验证或连接失败' : 'HTTP 连接失败' } });
      return undefined;
    }
  }
  integrationChecks++;
  try {
    const ready = await run(protocol === 'https' ? '连接与 TLS' : '连接', '/ready', result => result.status === 200);
    if (ready?.status === 200) {
      const listed = await run('API Key 与模型列表', '/v1/models', result => {
        if (result.status !== 200 || result.truncated) return false;
        const data = JSON.parse(result.body).data;
        return Array.isArray(data) && data.some(item => item?.id === alias);
      }, client.key);
      if (mode !== 'models' && listed && checks.at(-1)?.passed) {
        const ticket = randomUUID();
        let upstreamRequest: unknown;
        labRequests.set(ticket, { identity: client.id, profile: client.profile, probe: true, trace: async (stage, value) => {
          if (stage === 'upstream_request') upstreamRequest = value;
        } });
        try {
          await run({ chat: '普通对话', sse: '流式对话', tool: '工具调用协议' }[mode],
            '/v1/chat/completions', result => checkIntegrationResponse(mode, alias, result), client.key, integrationBody(alias, mode), ticket);
        } finally { labRequests.delete(ticket); }
        const actual = isObject(upstreamRequest) && isObject(upstreamRequest.body) ? upstreamRequest.body.model : undefined;
        checks.push({ name: '实际模型映射', passed: actual === model.upstream,
          request: { publicModelId: model.alias, configuredUpstreamId: model.upstream }, response: { upstreamRequest } });
      }
    }
    return redact({ protocol, revision: snapshot.version, checks }, secrets);
  } finally { integrationChecks--; }
});
admin.get('/admin/tls/ca', async (_req, reply) => {
  const ca = tlsStore().ca;
  if (!ca) throw new GatewayError(404, 'ca_not_configured', '未配置私有 CA');
  const filename = tlsStore().status().selfSigned ? 'gateway-server.crt' : 'gateway-ca.crt';
  return reply.type('application/x-pem-file').header('content-disposition', 'attachment; filename=' + filename).send(ca);
});
admin.post('/admin/tls/csr', async req => tlsStore().csr(z.object({ names: namesSchema }).parse(req.body).names));
function applyTls(options: TlsOptions) {
  (api.server as unknown as HttpsServer).setSecureContext(options);
  (admin.server as unknown as HttpsServer).setSecureContext(options);
}
admin.put('/admin/tls', async req => tlsStore().update(importSchema.parse(req.body), applyTls));
admin.post('/admin/tls/self-signed', async req => tlsStore().renewSelfSigned(
  z.object({ names: namesSchema }).parse(req.body).names, applyTls));
admin.patch('/admin/tls/endpoint', async req => tlsStore().setPublicPort(z.object({
  apiPublicPort: z.number().int().min(1).max(65535),
}).parse(req.body).apiPublicPort));
admin.get('/admin/history', async () => store.history());
admin.get('/admin/history/:version', async req => store.publicVersion(store.getRevision(z.coerce.number().int().positive().parse((req.params as { version: string }).version))));
admin.get('/admin/backup', async (_req, reply) => reply.header('content-disposition', 'attachment; filename=gateway-config.json').send(store.publicVersion()));
const change = z.object({ version: z.number().int().positive(), config: z.unknown() });
admin.put('/admin/config', async req => {
  const body = change.parse(req.body);
  publishConfig(body.version, body.config, { allowNewOrigins: true });
  return publishedConfig();
});
admin.post('/admin/validate', async req => {
  const body = change.parse(req.body);
  return store.publicVersion({ version: body.version, config: store.validate(body.config, true, true) });
});
admin.post('/admin/restore', async req => {
  const body = change.parse(req.body);
  return publishConfig(body.version, body.config, { action: 'restore', allowNewOrigins: true });
});
admin.post('/admin/rollback', async req => {
  const body = z.object({ version: z.number().int().positive(), target: z.number().int().positive() }).parse(req.body);
  return publishConfig(body.version, store.getRevision(body.target).config, { action: `rollback:${body.target}`, retainSecrets: false });
});
const overviewQuery = z.object({ range: z.enum(Object.keys(trafficRanges) as TrafficRange[]).default('1h') });
admin.get('/admin/overview', async req => {
  const { range } = overviewQuery.parse(req.query);
  const traffic=await monitor.traffic(range);
  const metrics = store.metrics();
  const checks = store.checks();
  const config = store.snapshot.config;
  const enabled = config.services.filter(service => service.enabled);
  const first = metrics.filter(row => typeof row.firstTokenMs === 'number');
  const latest = new Map<string, number>();
  for (const row of metrics) if (row.revision === store.snapshot.version && row.upstreamOrigin && !latest.has(row.upstreamOrigin)
    && !row.cancelled && row.error !== 'concurrency_limit') latest.set(row.upstreamOrigin, row.upstreamStatus ?? 502);
  return { metrics, protocol: protocolSummary(metrics), checks, traffic, metadataLost:monitor.lost, overview: {
    configured: config.services.length, published: config.models.filter(model => model.enabled && enabled.some(service => service.id === model.service)).length,
    online: enabled.filter(service => (latest.get(service.origin) ?? 0) >= 200 && (latest.get(service.origin) ?? 0) < 300).length,
    unhealthy: enabled.filter(service => (latest.get(service.origin) ?? 0) >= 400).length,
    requests: metrics.length, success: metrics.filter(row => row.status >= 200 && row.status < 300).length,
    latency: metrics.length ? Math.round(metrics.reduce((sum, row) => sum + row.elapsedMs, 0) / metrics.length) : null,
    firstToken: first.length ? Math.round(first.reduce((sum, row) => sum + row.firstTokenMs, 0) / first.length) : null,
    active: inFlight(), version, status: 'ready',
  } };
});
admin.post('/admin/preview', async req => {
  const input = z.object({ alias: z.string(), profile: profileSchema.default('generic'), body: z.record(z.string(), z.unknown()),
    config: z.unknown().optional(), stage: z.enum(['request', 'headers', 'response', 'sse']).default('request') }).parse(req.body);
  const config = input.config === undefined ? store.snapshot.config : store.validate(input.config);
  const mapping = config.models.find(item => item.alias === input.alias);
  const model = mapping && withProfile(mapping, input.profile);
  const service = config.services.find(item => item.id === model?.service);
  if (!model || !service) throw invalid('模型映射不存在');
  let result: unknown;
  try {
    const protocol = { ...service.protocol, ...model.protocol };
    const selected = processingMode(model, protocol) === 'DIRECT' ? { ...model, rules: [] } : model;
    if (input.stage === 'request') {
      const prepared = prepare(input.body, selected, false, protocol);
      if (isLiteLLM(service)) litellmRequest(prepared);
      result = prepared;
    }
    else if (input.stage === 'headers') result = outgoingHeaders(service, selected, false, false, input.body);
    else result = applyRules(input.body, selected.rules, input.stage);
  } catch (error) {
    throw error instanceof GatewayError ? error : invalid('预览样本无法应用当前规则');
  }
  const saved = store.snapshot.config.services.flatMap(item => item.apiKey ? [item.apiKey] : []);
  return redact(result, [...suppliedSecrets, ...saved, ...(service.apiKey ? [service.apiKey] : [])]);
});
admin.post('/admin/upstream/models', async (req, reply) => {
  const { id } = z.object({ id: z.string() }).parse(req.body);
  const service = store.snapshot.config.services.find(item => item.id === id);
  if (!service) throw invalid('上游服务不存在');
  const client = downstream(reply);
  try { return redact(await upstreamModels(service, client.abort.signal), [...suppliedSecrets, service.apiKey ?? '']); }
  catch (error) { throw translate(error); }
});
// Short-lived, session-scoped receipts. Never cache request/response bodies or credentials.
type LabReceipt = { requestId:string; gatewayRequestId?:string; stage:string; status?:number;
  code?:string; disconnected?:boolean; expires:number };
const labReceipts = new Map<string,LabReceipt>();
function receiptKey(req:FastifyRequest, id:string) {
  return createHash('sha256').update(session(req)).update(id).digest('hex');
}
const receiptTtl = 10 * 60_000;
setInterval(()=>{
  for (const [key,item] of labReceipts) if (item.expires <= Date.now()) labReceipts.delete(key);
},60_000).unref();
admin.get('/admin/lab/status/:id', async req=>{
  const id=z.string().uuid().parse((req.params as {id:string}).id);
  const item=labReceipts.get(receiptKey(req,id));
  return item && item.expires>Date.now() ? item : {stage:'unknown'};
});
admin.post('/admin/lab', async (req, reply) => {
  const input = z.object({ alias: z.string().optional(), service: z.string().optional(), direct: z.boolean().default(false),
    profile: profileSchema.default('generic'), path: z.string().optional(), body: z.record(z.string(), z.unknown()),
    headers: z.record(z.string(), z.unknown()).optional() }).parse(req.body);
  const config = store.snapshot.config;
  const model = config.models.find(item => item.alias === input.alias);
  const service = config.services.find(item => item.id === (input.direct ? input.service ?? model?.service : model?.service));
  if (!service || (!input.direct && (!model?.enabled || !service.enabled))) throw invalid('模型或服务不可用');
  if (input.path && input.path !== (input.direct ? service.chatPath : '/v1/chat/completions')) throw invalid('请求路径须与已配置接口一致');
  const target = { ...(model ?? { alias: 'direct', service: service.id, enabled: true, rules: [], profileRules: {}, capabilities: {
    tools: 'unverified', reasoning: 'unverified', streaming: 'unverified', vision: 'unverified',
  }, sseEnd: 'require_done' }), upstream: input.direct && typeof input.body.model === 'string' ? input.body.model : model?.upstream };
  if (!target.upstream) throw invalid('直连测试需要真实模型 ID');
  const eligible = settingsValue.clients.filter(client => client.models.includes('*') || client.models.includes(model?.alias ?? ''));
  const identity = eligible.find(client => client.profile === input.profile) ?? eligible[0];
  if (!input.direct && (!identity || input.body.model !== model?.alias)) throw invalid('需要有权访问此映射的客户端且请求 model 必须与所选别名一致');
  if (!input.direct && labRequests.size >= 16) throw new GatewayError(429, 'lab_busy', '实验室并发请求过多');
  const attempt=z.string().uuid().optional().parse(req.headers['x-lab-attempt']);
  const receipt:LabReceipt={requestId:req.id,stage:'accepted',expires:Date.now()+receiptTtl};
  if(attempt){
    const key=receiptKey(req,attempt);
    if((labReceipts.get(key)?.expires??0)>Date.now()) throw new GatewayError(409,'duplicate_lab_request','请求已受理，请查询原请求状态');
    if(labReceipts.size>=1024) labReceipts.delete(labReceipts.keys().next().value!);
    labReceipts.set(key,receipt);
  }
  const client = downstream(reply);
  client.start('application/x-ndjson; charset=utf-8');
  const startedAt = performance.now();
  const trace = async (stage: string, value: unknown) => {
    receipt.expires=Date.now()+receiptTtl;
    if(stage!=='client' && stage!=='compatibility') receipt.stage=stage;
    if(stage==='transport' && isObject(value) && typeof value.gatewayRequestId==='string')
      receipt.gatewayRequestId=value.gatewayRequestId;
    if(stage==='result' && isObject(value)){
      if(typeof value.status==='number') receipt.status=value.status;
      if(isObject(value.error) && typeof value.error.code==='string') receipt.code=value.error.code;
    }
    await client.write(JSON.stringify({ stage, ms: Math.round(performance.now() - startedAt), value }) + '\n');
  };
  try {
    if(attempt) await trace('accepted',{requestId:req.id});
    if (input.direct) {
      const result = await proxy({ body: input.body, model: { ...target, upstream: target.upstream }, service, direct: true, mode: 'diagnostic',
        headers: input.headers, signal: client.abort.signal, secrets: suppliedSecrets, metrics: {}, trace,
        onUpstreamError: details => upstreamErrorLog.write({ gatewayRequestId: req.id, ...details }),
        writer: { start() {}, async write() {} } });
      await trace('result', { status: result.status });
    } else {
      const ticket = randomUUID();
      let protocolFailure: unknown;
      labRequests.set(ticket, { identity: identity.id, profile: input.profile, headers: input.headers, trace: async (stage, value) => {
        if (stage === 'compatibility' && isObject(value) && value.status === 'FAIL') protocolFailure = value;
        await trace(stage, value);
      } });
      try {
        const status = await requestGateway({ port: apiPort, host: certificates?.primaryName, ca: certificates?.ca,
          path: '/v1/chat/completions', bearer: identity.key, ticket, body: input.body, signal: client.abort.signal });
        await trace('result', isObject(protocolFailure) ? { ...protocolFailure, status: protocolFailure.httpStatus } : { status });
      } finally { labRequests.delete(ticket); }
    }
  } catch (error) {
    if (!client.abort.signal.aborted) {
      const failure = translate(error);
      if (failure.code === 'gateway_transport_failed') await trace('transport', { protocol: certificates ? 'HTTPS' : 'HTTP',
        verified: false, authenticated: false, profile: input.profile });
      await trace('result', { status: failure.status, ...errorBody(failure) });
    }
  } finally {
    if(client.abort.signal.aborted) receipt.disconnected=true;
    client.end();
  }
});
admin.post('/admin/protocol-probe', async (req,reply) => {
  if(checking) throw new GatewayError(429,'check_in_progress','已有检测任务正在运行');
  const {alias,version}=z.object({alias:z.string(),version:z.number().int()}).strict().parse(req.body);
  const snapshot=store.snapshot;
  if(version!==snapshot.version) throw new GatewayError(409,'stale_version','请刷新配置后再检测');
  const model=snapshot.config.models.find(m=>m.alias===alias&&m.enabled);
  const service=snapshot.config.services.find(s=>s.id===model?.service&&s.enabled);
  if(!model||!service) throw invalid('模型或上游服务不可用');
  const controller=new AbortController();
  reply.raw.once('close',()=>controller.abort());
  checking=true;
  try {
    return await protocolProbe(withProfile(model,'generic'),service,
      AbortSignal.any([controller.signal,AbortSignal.timeout(90000)]));
  } finally { checking=false; }
});
admin.post('/admin/check', async (req, reply) => {
  if (checking) throw new GatewayError(429, 'check_in_progress', '已有体检任务正在运行');
  const { alias, profile, events, version } = z.object({ alias: z.string(), profile: profileSchema.default('generic'),
    events:z.boolean().default(false),version:z.number().int().optional() }).parse(req.body);
  const snapshot = store.snapshot;
  if (version !== undefined && version !== snapshot.version) throw new GatewayError(409,'config_changed','配置已更新，请刷新后按同一版本检测');
  const model = snapshot.config.models.find(item => item.alias === alias);
  const service = snapshot.config.services.find(item => item.id === model?.service);
  if (!model || !service) throw invalid('模型映射不存在');
  if (!model.enabled || !service.enabled || isEmbeddingService(service)) throw invalid('请选择已启用的对话模型及服务');
  checking = true;
  const client = downstream(reply);
  const start = Date.now();
  const frame = (stage:string,value:unknown) => client.write(JSON.stringify({stage,value,ms:Date.now()-start})+'\n');
  let heartbeat:ReturnType<typeof setInterval>|undefined;
  try {
    client.start('application/x-ndjson; charset=utf-8');
    reply.raw.flushHeaders();
    if (events) {
      await frame('accepted',{alias,profile,version:snapshot.version});
      heartbeat=setInterval(()=>{
        if (!reply.raw.writableNeedDrain && !client.abort.signal.aborted)
          void frame('heartbeat',{}).catch(()=>client.abort.abort());
      },10000);
    }
    const results = await diagnose(withProfile(model, profile), service, client.abort.signal, suppliedSecrets,
      finding => frame('finding',finding));
    client.abort.signal.throwIfAborted();
    store.saveCheck(alias, snapshot.version, results, profile);
    if(events) await frame('result',{count:results.length,time:new Date().toISOString()});
  } catch (error) {
    if (!client.abort.signal.aborted) await frame('error',{test:'诊断',status:'FAIL',reason:translate(error).message});
  } finally { clearInterval(heartbeat); checking = false; if (client.started) client.end(); }
});

await admin.register(staticFiles, { root: fileURLToPath(new URL('../web/', import.meta.url)), index: 'index.html', cacheControl: false });
let testServer: HttpServer | undefined;
async function shutdown() {
  if (draining) return;
  draining = true;
  const stop = new GatewayError(503, 'gateway_shutdown', 'Gateway shutdown drain deadline elapsed');
  const timer = setTimeout(() => {
    for (const [abort, response] of downstreamRequests) {
      abort.abort(stop);
      response.destroy();
    }
    for (const server of [api.server, admin.server, testServer]) server?.closeAllConnections();
  }, limits().drainMs);
  try {
    await Promise.all([api.close(), admin.close(), testServer && new Promise<void>((resolve, reject) =>
      testServer!.close(error => error ? reject(error) : resolve()))]);
  } finally { clearTimeout(timer); monitor.close(); stopEngine(); }
}
for (const signal of ['SIGTERM', 'SIGINT'] as const) process.on(signal, () => {
  void shutdown().catch(() => { process.stderr.write('Gateway shutdown failed\n'); process.exitCode = 1; });
});
warmEngine();
await history.ready;
await api.listen({ host: '0.0.0.0', port: apiPort });
async function openHttp() {
  const listener = createHttp((request, response) => {
    if (!httpEnabled || listener !== testServer) return response.writeHead(503,{connection:'close'}).end();
    api.routing(request, response);
  });
  listener.requestTimeout = options.requestTimeout;
  await new Promise<void>((resolve, reject) => {
    listener.once('error', reject);
    listener.listen(httpPort, '0.0.0.0', resolve);
  });
  return listener;
}
if (certificates && httpEnabled) {
  try { testServer = await openHttp(); }
  catch (error) {
    if (!managedHttp) throw error;
    httpEnabled = false;
    console.error('HTTP listener failed to start, retaining HTTPS');
  }
}
await admin.listen({ host: '0.0.0.0', port: adminPort });
process.stdout.write(`LLM Compatibility Gateway ${version} ready\n`);
