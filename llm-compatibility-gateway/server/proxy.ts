import {convertedChoices} from '../protocol/native-tools.js';
import {Shadow} from './shadow.js';
import {Observation} from './protocol-observation.js';
import { isEmbeddingService, isLiteLLM } from './config.js';
import { applyParameters } from '../protocol/parameters.js';
import { performance } from 'node:perf_hooks';
import { openUpstream } from '../adapters/upstream.js';
import { applyRules, isObject, headerName, type JsonObject } from '../protocol/rules.js';
import { eventText, readEvents, protocolError } from '../protocol/sse.js';
import { litellmRequest, litellmUsageBoundary } from '../protocol/litellm.js';
import { classifyModelFailure, modelErrorFields } from './upstream-error-log.js';
import { protocolRequest, ResponseProtocol } from '../protocol/compat.js';
import type { Protocol } from '../protocol/compat-schema.js';
import { GatewayError, limits, diagnosticTimeouts, type Model, type Service } from './config.js';

export const active = new Map<string, number>();
let totalActive = 0;
export const inFlight = () => totalActive;
export type Trace = (stage: 'client' | 'upstream_request' | 'upstream_response' | 'gateway', value: unknown) => Promise<void>;
type StreamWriter = { start: (status: number) => void; write: (value: string, signal: AbortSignal) => Promise<void> };

export function processingMode(model: Model, protocol: Protocol) {
  return model.processingMode ?? (model.rules.length || Object.keys(protocol).length ? 'CUSTOM' : 'DIRECT');
}

export function prepare(body: JsonObject, model: Model, direct = false, protocol: Protocol = model.protocol ?? {}): JsonObject {
  if (!Array.isArray(body.messages) || !body.messages.length || (body.stream !== undefined && typeof body.stream !== 'boolean')
    || (body.tools !== undefined && !Array.isArray(body.tools))) {
    throw new GatewayError(400, 'invalid_request', 'messages 必须为非空数组，stream 必须为布尔，tools 必须为数组');
  }
  if (!direct && Array.isArray(body.tools) && body.tools.length && model.capabilities.tools === 'unsupported') {
    throw new GatewayError(400, 'tools_unsupported', '此模型映射标记为不支持 Native Tool Calling');
  }
  if (!direct && body.stream === true && model.capabilities.streaming === 'unsupported')
    throw new GatewayError(422, 'streaming_unsupported', '此模型映射标记为不支持 SSE 流式响应');
  if (!direct && body.parallel_tool_calls === true && model.capabilities.parallelTools === 'unsupported')
    throw new GatewayError(422, 'parallel_tools_unsupported', '此模型映射标记为不支持并行工具调用');
  if (!direct && model.capabilities.vision === 'unsupported' && body.messages.some(message =>
    Array.isArray(message?.content) && message.content.some((part: JsonObject) => part?.type === 'image_url')))
    throw new GatewayError(422, 'vision_unsupported', '此模型映射标记为不支持图片输入');
  try {
    const transparent = direct || processingMode(model, protocol) === 'DIRECT';
    const mapped = { ...(transparent || !model.rules.length ? body : applyRules(body, model.rules, 'request')), model: model.upstream };
    const result = transparent ? mapped : protocolRequest(mapped, protocol);
    return direct ? result : applyParameters(result, model.requestParameters, model.maxOutput, body);
  } catch (error) {
    if (error instanceof GatewayError) throw error;
    throw new GatewayError(400, 'request_rule_error', '请求字段无法应用当前兼容规则');
  }
}

export function outgoingHeaders(service: Service, model: Model, stream: boolean, direct: boolean, extra: JsonObject = {}) {
  const headers: Record<string, string> = {
    'content-type': 'application/json', accept: stream ? 'text/event-stream' : 'application/json',
  };
  let configured: JsonObject;
  try { configured = direct ? extra : applyRules(extra, model.rules, 'headers'); }
  catch { throw new GatewayError(400, 'header_rule_error', '请求头规则执行失败'); }
  for (const [key, value] of Object.entries(configured)) {
    const parsed = headerName.safeParse(key);
    if (!parsed.success || parsed.data.startsWith('x-runtime-') || (isLiteLLM(service) && parsed.data.startsWith('x-litellm-'))
      || ['authorization', 'accept', 'content-type', service.authHeader, 'x-api-key'].includes(parsed.data)
      || typeof value !== 'string' || !/^[\x20-\x7e]*$/.test(value)) {
      throw new GatewayError(400, 'invalid_header', '请求头配置包含无效、保留或认证字段');
    }
    headers[parsed.data] = value;
  }
  if (isLiteLLM(service)) headers['x-litellm-num-retries'] = '0';
  return headers;
}

export function redact(value: unknown, secrets: string[]): unknown {
  if (typeof value === 'string') {
    for (const secret of secrets) if (secret) {
      for (const form of new Set([secret, JSON.stringify(secret).slice(1, -1)])) {
        value = (value as string).split(form).join('[REDACTED]');
      }
    }
    return value;
  }
  if (Array.isArray(value)) return value.map(item => redact(item, secrets));
  if (isObject(value)) return Object.fromEntries(Object.entries(value).map(([key, item]) => [
    String(redact(key, secrets)), /authorization|api[-_]?key|password|secret|cookie|token$/i.test(key)
      ? '[REDACTED]' : redact(item, secrets),
  ]));
  return value;
}

async function readText(body: AsyncIterable<Uint8Array>, maxBytes = 8_000_000, first?: () => void) {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of body) {
    if (!size) first?.();
    size += chunk.byteLength;
    if (size > maxBytes) throw protocolError('上游响应超过大小限制');
    chunks.push(Buffer.from(chunk));
  }
  return new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks));
}

function parseObject(text: string): JsonObject {
  try {
    const result: unknown = JSON.parse(text);
    if (isObject(result)) return result;
  } catch { /* Report a stable protocol error. */ }
  throw protocolError('上游返回了无效的 JSON 对象');
}

function adapt(raw: JsonObject, model: Model, stage: 'response' | 'sse', direct: boolean,
  response: ResponseProtocol, observation: Observation, eventName?: string) {
  if (raw.error != null) throw new GatewayError(502, 'upstream_error_event', '上游返回了错误对象');
  let data = raw;
  if (!direct) {
    try { data = applyRules(raw, model.rules, stage); }
    catch { throw protocolError('响应字段无法无损应用当前兼容规则'); }
    if (data.model !== undefined && typeof data.model !== 'string') throw protocolError('上游 model 字段无效');
    if (data.model !== undefined) data.model = model.alias;
  }
  observation.normalize(data,stage==='sse',()=>response.normalize(data, stage === 'sse', eventName));
  if (!Array.isArray(data.choices) || (stage === 'response' && !data.choices.length)
    || data.choices.some(choice => !isObject(choice) || !isObject(choice[stage === 'response' ? 'message' : 'delta']))) {
    throw protocolError('上游 choices、message 或 delta 结构不符合 Chat Completions');
  }
  return data;
}

export function translate(error: unknown) {
  if (error instanceof GatewayError) return error;
  const code = isObject(error) && typeof error.code === 'string' ? error.code : '';
  if (code.includes('TIMEOUT')) return new GatewayError(504, 'upstream_timeout', '上游连接或流式读取超时');
  return new GatewayError(502, 'upstream_failure', '上游连接、TLS 或响应读取失败');
}

function hasEffectiveOutput(delta: JsonObject) {
  const text = (value: unknown) => typeof value === 'string' && value.length > 0;
  return [delta.content, delta.reasoning, delta.reasoning_content].some(text)
    || Array.isArray(delta.tool_calls) && delta.tool_calls.some(call => isObject(call)
      && isObject(call.function) && [call.function.name, call.function.arguments].some(text));
}

// Use the same connection limits, TLS, upstream credentials and cancellation as chat.
export async function embeddings(service: Service, model: Model, body: JsonObject, signal: AbortSignal) {
  if (!isEmbeddingService(service)) throw new GatewayError(400,'model_endpoint_mismatch','该模型不支持向量接口');
  const used = active.get(service.id) ?? 0;
  if (used >= service.concurrency || totalActive >= limits().concurrency)
    throw new GatewayError(429,'concurrency_limit','达到并发限制');
  const minutes = model.requestTimeoutMinutes ?? 5;
  const abort = minutes > 0 ? AbortSignal.any([signal, AbortSignal.timeout(minutes * 60000)]) : signal;
  active.set(service.id, used + 1);
  totalActive++;
  let connection: ReturnType<typeof openUpstream> | undefined;
  try {
    connection = openUpstream(service, 'chat', abort, outgoingHeaders(service, model, false, true),
      {...body, model:model.upstream}, {firstMs:service.firstMs,idleMs:service.idleMs});
    const response = await connection.response;
    if (response.statusCode !== 200) {
      const status = response.statusCode;
      throw new GatewayError(status >= 400 ? status : 502,'embedding_upstream_error','向量服务返回 HTTP '+status);
    }
    const result: unknown = JSON.parse(await readText(response.body, limits().responseBytes, connection.stopFirstTimer));
    if (!isObject(result) || result.error || !Array.isArray(result.data) || !result.data.length ||
        !result.data.every(item=>isObject(item) && (Array.isArray(item.embedding) || typeof item.embedding==='string')))
      throw new GatewayError(502,'invalid_embedding_response','向量响应格式无效');
    return {...result,model:model.alias};
  } catch (error) {
    if (abort.aborted && !signal.aborted) throw new GatewayError(504,'model_request_timeout','向量请求超时');
    throw translate(error);
  } finally {
    const left = (active.get(service.id) ?? 1) - 1;
    if (left) active.set(service.id,left); else active.delete(service.id);
    totalActive--;
    await connection?.close();
  }
}

export async function proxy(options: {
  body: JsonObject; model: Model; service: Service; signal: AbortSignal;
  writer: StreamWriter; trace?: Trace; direct?: boolean; headers?: JsonObject; secrets?: string[];
  history?:Pick<import('./history-capture.js').HistoryCapture,'start'|'event'>&{
    raw:(frame:JsonObject,stream:boolean,encoded:string)=>void;
    output:(frame:JsonObject,stream:boolean,encoded?:string)=>void;
  };
  onFrame?: (frame: JsonObject, stream: boolean) => void;
  onForward?: (body: JsonObject, upstreamModel: string, origin: string, path: string, protocol: Protocol) => void;
  onUpstreamError?: (record: JsonObject) => Promise<void>;
  metrics: JsonObject; mode?: 'ordinary' | 'runtime_managed' | 'diagnostic'; probe?: boolean;
}) {
  const { body, model, service, writer, trace, direct = false, headers, metrics } = options;
  const start = performance.now();
  if (isEmbeddingService(service)) throw new GatewayError(400,'model_endpoint_mismatch','该模型仅支持向量接口');
  const used = active.get(service.id) ?? 0;
  const bounds = limits();
  if (used >= service.concurrency || totalActive >= bounds.concurrency) throw new GatewayError(429, 'concurrency_limit', '达到并发限制');
  active.set(service.id, used + 1);
  totalActive++;
  const minutes = model.requestTimeoutMinutes ?? -1;
  const deadline = new AbortController();
  const timer = minutes > 0 ? setTimeout(() => deadline.abort(
    new GatewayError(504, 'model_request_timeout', '模型请求达到 Gateway 总时限')), minutes * 60_000).unref() : undefined;
  const signal = timer ? AbortSignal.any([options.signal, deadline.signal]) : options.signal;
  metrics.requestTimeoutMinutes = minutes;
  metrics.requestTimeoutSource = model.requestTimeoutMinutes === undefined ? 'legacy_unlimited' : 'model';
  let upstream: ReturnType<typeof openUpstream> | undefined;
  const secrets = [...(options.secrets ?? []), service.apiKey ?? ''];
  const report: Trace = async (stage, value) => { if (trace) await trace(stage, redact(value, secrets)); };
  let failureBody: unknown;
  let observation: Observation | undefined;
  let shadow:Shadow|undefined;
  let completedResponse=false;
  try {
    await report('client', body);
    const configured = { ...service.protocol, ...model.protocol };
    const viaFramework = isLiteLLM(service);
    const hideUsage = viaFramework && options.mode === 'runtime_managed';
    const engine = viaFramework ? 'FRAMEWORK' : direct ? 'DIRECT' : processingMode(model, configured);
    metrics.processingMode = engine;
    const protocol = engine === 'DIRECT' ? {} : configured;
    const activeModel = engine === 'DIRECT' ? { ...model, rules: [] } : model;
    const payload = prepare(body, model, direct, protocol);
    if (viaFramework) litellmRequest(payload);
    metrics.requestBytes = Buffer.byteLength(JSON.stringify(payload));
    metrics.messageCount = Array.isArray(payload.messages) ? payload.messages.length : 0;
    metrics.toolCount = Array.isArray(payload.tools) ? payload.tools.length : 0;
    if(model.shadowAdaptive && engine==='CUSTOM')shadow=new Shadow(protocol,payload);
    const response = shadow??new ResponseProtocol(protocol, payload);
    observation=new Observation(protocol.tools);
    metrics.usageStatus = 'UNKNOWN';
    const stream = payload.stream === true;
    const requestHeaders = outgoingHeaders(service, activeModel, stream, direct, headers);
    const timeout = options.probe ? diagnosticTimeouts() : undefined;
    upstream = openUpstream(service, 'chat', signal, requestHeaders, payload, timeout);
    options.history?.start(payload,protocol);
    options.onForward?.(payload, model.upstream, upstream.url.origin, upstream.url.pathname,protocol);
    await report('upstream_request', { url: upstream.url.href, headers: { ...requestHeaders,
      ...(service.apiKey ? { [service.authHeader]: '[REDACTED]' } : {}) }, body: payload });
    const result = await upstream.response;
    metrics.upstreamHeadersMs = Math.round(performance.now() - start);
    const status = result.statusCode;
    metrics.upstreamStatus = status;
    if (typeof result.headers['x-request-id'] === 'string'
      && /^[A-Za-z0-9_.:-]{1,128}$/.test(result.headers['x-request-id']))
      metrics.upstreamRequestId = result.headers['x-request-id'];
    if (status < 200 || status >= 300) {
      {
        const timer = AbortSignal.timeout(1000);
        const raw = await Promise.race([
          readText(result.body, 24_000, upstream.stopFirstTimer).catch(() => ''),
          new Promise<string>(resolve => timer.addEventListener('abort', () => resolve(''), { once:true })),
        ]);
        options.history?.event('error',raw);
        try { failureBody = JSON.parse(raw); } catch { /* Only structured fields go to disk. */ }
        await report('upstream_response', { status, body: failureBody ?? raw });
      }
      if (status >= 300 && status < 400) throw protocolError('上游重定向已拒绝');
      const upstreamError = modelErrorFields(redact(failureBody, secrets));
      const failure = classifyModelFailure(status, upstreamError.code ?? upstreamError.type,
        'upstream_http_error', result.headers['retry-after']);
      const upstreamCode = typeof upstreamError.code === 'string' || typeof upstreamError.code === 'number'
        ? upstreamError.code : undefined;
      const upstreamRequestId = typeof metrics.upstreamRequestId === 'string' ? metrics.upstreamRequestId : undefined;
      throw new GatewayError(status >= 400 && status <= 599 ? status : 502, 'upstream_http_error',
        `上游返回 HTTP ${status}`, { ...failure, upstreamCode, upstreamRequestId });
    }
    if (!stream) {
      const rawText = await readText(result.body, bounds.responseBytes, upstream.stopFirstTimer);
      if (trace) await report('upstream_response', { status, body: rawText });
      let raw:JsonObject;
      try{raw=parseObject(rawText);}catch(e){options.history?.event('invalid',rawText);throw e;}
      options.history?.raw(raw,false,rawText);
      if (raw.error != null) failureBody = raw;
      options.onFrame?.(raw,false);
      const data = adapt(raw, activeModel, 'response', direct, response,observation);
      response.assertFinished();
      recordUsage(metrics, data.usage, viaFramework);
      if (hideUsage) litellmUsageBoundary(data);
      options.history?.output(data,false);
      await report('gateway', { status, body: data });
      completedResponse=true;
      return { status, data };
    }
    if (!/^text\/event-stream(?:\s*;|$)/i.test(String(result.headers['content-type']))) {
      if (trace) await report('upstream_response', { status, body: await readText(result.body, 256_000) });
      throw protocolError('上游流式响应缺少 text/event-stream');
    }
    let started = false;
    let done = false;
    const unfinished = new Set<number>();
    let completed = false;
    let lastUsageFrame: string | undefined;
    const send = async (event: string) => {
      signal.throwIfAborted();
      if (!started) { writer.start(status); started = true; }
      await writer.write(event, signal);
    };
    // Native calls are atomic. A stop frame can precede an upstream error
    // or EOF, so retain it (and subsequent usage frames) until verified DONE.
    const pending:Array<()=>Promise<void>>=[];
    let buffered=0;
    const flush=async()=>{for(const write of pending)await write();pending.length=0;};
    for await (const event of readEvents(result.body, bounds.eventBytes, bounds.streamBytes)) {
      metrics.firstSseEventMs ??= Math.round(performance.now() - start);
      const eventName = event.other.filter(line => line.startsWith('event:')).at(-1)?.slice(6).trim();
      const terminal = Boolean(eventName && eventName === protocol.doneEvent);
      if (eventName === 'error') {
        options.history?.event('error',event.data);
        try { failureBody = JSON.parse(event.data ?? ''); } catch { /* Skip unstructured text. */ }
        throw new GatewayError(502, 'upstream_error_event', '上游发送了 SSE 错误事件');
      }
      if (event.data === undefined && !terminal) { options.history?.event('metadata');await send(eventText(event)); continue; }
      await report('upstream_response', { status, event: event.data, fields: event.other });
      if (terminal || event.data?.trim() === '[DONE]') {
        if (metrics.firstTokenMs === undefined || unfinished.size || (terminal && !completed))
          throw protocolError('上游未提供有效输出或在 choice 完成前发送了 SSE 结束标记');
        response.assertFinished();
        if (terminal && event.data && event.data.trim() !== '[DONE]') {
          const marker = parseObject(event.data);
          if (marker.error != null) failureBody = marker;
          if (marker.error != null || (Array.isArray(marker.choices) && marker.choices.length))
            throw protocolError('上游结束事件包含错误或尚未处理的输出');
          const usage = response.normalize(marker, true, eventName);
          if (!viaFramework && isObject(usage.usage)) {
            recordUsage(metrics, usage.usage);
            await flush();
            await send(eventText({ other:[], data:JSON.stringify({ choices:[], usage:usage.usage }) }));
          }
        }
        await flush();
        options.history?.event('done');
        await report('gateway', { status, event: '[DONE]' });
        await send(eventText({ other:terminal ? event.other.filter(line => !line.startsWith('event:')) : event.other, data:'[DONE]' }));
        done = true;
        break;
      }
      let raw:JsonObject;
      try{raw=parseObject(event.data!);}catch(e){options.history?.event('invalid',event.data);throw e;}
      options.history?.raw(raw,true,event.data!);
      if (raw.error != null) failureBody = raw;
      options.onFrame?.(raw,true);
      const data = adapt(raw, activeModel, 'sse', direct, response,observation,eventName);
      recordUsage(metrics, data.usage, viaFramework);
      if (hideUsage) {
        litellmUsageBoundary(data);
        if (!(data.choices as JsonObject[]).length) continue;
      }
      const choices = data.choices as JsonObject[];
      for (const choice of choices) {
        const delta = choice.delta as JsonObject;
        if (typeof choice.index === 'number') {
          if (typeof choice.finish_reason === 'string' && choice.finish_reason.length) {
            unfinished.delete(choice.index);
            completed = true;
          } else unfinished.add(choice.index);
        }
        if (metrics.firstTokenMs === undefined && hasEffectiveOutput(delta)) {
          metrics.firstTokenMs = Math.round(performance.now() - start);
          upstream.stopFirstTimer();
        }
      }
      if ((protocol.usage || protocol.usageEvent) && !choices.length && isObject(data.usage)) {
        const fingerprint = JSON.stringify(data.usage);
        if (fingerprint === lastUsageFrame) continue;
        lastUsageFrame = fingerprint;
      }
      const encoded=JSON.stringify(data);
      const write=async()=>{
        options.history?.output(data,true,encoded);
        await report('gateway', { status, event: data, fields: event.other });
        const other = eventName && eventName === protocol.usageEvent ? event.other.filter(line => !line.startsWith('event:')) : event.other;
        await send(eventText({ other, data: encoded }));
      };
      if(pending.length || choices.some(c=>convertedChoices.has(c))){
        buffered+=Buffer.byteLength(encoded)+Buffer.byteLength(event.data??'');
        if(pending.length>=64 || buffered>8*1024*1024)throw protocolError('等待 SSE 结束时工具响应超过缓存限制');
        pending.push(write);
      }else await write();
    }
    if (!done) throw protocolError('上游在 SSE 结束标记前断开');
    completedResponse=true;
    return { status, data: undefined };
  } catch (error) {
    if (signal.aborted) {
      const reason = signal.reason;
      metrics.terminationComponent = deadline.signal.aborted && reason === deadline.signal.reason
        ? 'gateway_model_deadline' : reason instanceof GatewayError && reason.code === 'runtime_deadline_exceeded'
          ? 'runtime_deadline' : 'caller_or_shutdown';
      throw reason;
    }
    if (upstream && options.onUpstreamError) {
      const failure = translate(error);
      await options.onUpstreamError({
        ...Object.fromEntries(['taskId', 'sessionId', 'attemptId', 'runtimeRequestId', 'requestId', 'upstreamRequestId',
          'upstreamStatus', 'processingMode', 'mode'].filter(key => metrics[key] !== undefined).map(key => [key, metrics[key]])),
        model: model.alias, upstreamModel: model.upstream, upstreamOrigin: upstream.url.origin,
        code: failure.code, status: failure.status,
        failure: failure.failure ?? classifyModelFailure(failure.status, undefined, failure.code),
        elapsedMs: Math.round(performance.now() - start),
        upstreamError: modelErrorFields(redact(failureBody, secrets)),
      });
    }
    throw error;
  } finally {
    if(observation)metrics.protocolStats={...observation.summary(completedResponse),...(shadow?{shadow:shadow.outcome(completedResponse)}:{})};
    clearTimeout(timer);
    try { await upstream?.close(); }
    finally {
      const remaining = (active.get(service.id) ?? 1) - 1;
      if (remaining) active.set(service.id, remaining);
      else active.delete(service.id);
      totalActive--;
    }
  }
}

function recordUsage(metrics: JsonObject, usage: unknown, viaFramework = false) {
  if (isObject(usage)) {
    const numeric = Object.fromEntries(Object.entries(usage).filter(([key, value]) =>
      ['prompt_tokens', 'completion_tokens', 'total_tokens'].includes(key) && typeof value === 'number' && Number.isSafeInteger(value) && value >= 0));
    if (Object.keys(numeric).length) {
      const merged = { ...(isObject(metrics.usage) ? metrics.usage : {}), ...numeric };
      metrics.usage = merged;
      metrics.usageSource = viaFramework ? 'FRAMEWORK_UNVERIFIED' : 'UPSTREAM';
      metrics.usageStatus = viaFramework ? 'UNVERIFIED'
        : merged.total_tokens != null || (merged.prompt_tokens != null && merged.completion_tokens != null) ? 'COMPLETE' : 'PARTIAL';
    }
  }
}

export async function upstreamModels(service: Service, signal: AbortSignal) {
  const connection = openUpstream(service, 'models', signal, { accept: 'application/json' }, undefined, diagnosticTimeouts());
  try {
    const result = await connection.response;
    connection.stopFirstTimer();
    const raw = await readText(result.body, 512_000);
    let data: unknown = raw;
    try { data = JSON.parse(raw); } catch { /* Preserve diagnostic text. */ }
    return { status: result.statusCode, data };
  } finally { await connection.close(); }
}
