import { strictJson, type Call } from './native-envelope.js';
import { GatewayError } from '../server/config.js';
import type { Protocol } from './compat-schema.js';
import { NativeTools, convertedChoices } from './native-tools.js';
import { LegacyToolResponse, legacyRequest, compileTool, validateTool } from './legacy-tools.js';
import { isObject, type JsonObject } from './rules.js';
import { protocolError } from './sse.js';

export function protocolRequest(body: JsonObject, protocol: Protocol): JsonObject {
  let result = protocol.tools === 'legacy-functions' ? legacyRequest(body) : body;
  if (protocol.images !== 'flat-image-url') return result;
  const messages = (result.messages as JsonObject[]).map(message => {
    if (!Array.isArray(message?.content)) return message;
    return { ...message, content: message.content.map(part => {
      if (part?.type !== 'image_url') return part;
      if (!isObject(part.image_url) || typeof part.image_url.url !== 'string'
          || !/^(https?:\/\/|data:image\/[-+\w.]+;base64,)/i.test(part.image_url.url)
          || Object.keys(part.image_url).some(key => key !== 'url') || Object.hasOwn(part, 'detail'))
        throw new GatewayError(422, 'unsupported_image_protocol', '图片地址、格式或 detail 无法保真转换');
      return { ...part, image_url:part.image_url.url };
    }) };
  });
  result = { ...result, messages };
  return result;
}

const opening = '<think>';
const closing = '</think>';
type StandardCall = JsonObject & { function: { name: string; arguments: string } };
type Think = { mode: 'prefix' | 'thinking' | 'text'; pending: string; hasText?: boolean; standardOnly?: Map<number, StandardCall>; bytes?: number };
export class UnclosedReasoning extends GatewayError {
  constructor(readonly limited: boolean, prefilled: boolean) {
    super(502, 'upstream_protocol_error', limited
      ? '推理尚未闭合即达到输出上限（finish_reason=length）'
      : prefilled ? '预填推理缺少 </think>，请核对上游是否实际使用预填推理' : '上游在推理标签闭合前结束');
  }
}
function thinkDelta(state: Think, fragment: string, ending: boolean, limited: boolean, prefilled: boolean, trimPrefix: boolean) {
  let input = state.pending + fragment;
  state.pending = '';
  if (state.mode === 'prefix') {
    const prefix = trimPrefix ? input.trimStart() : input;
    if (!ending && opening.startsWith(prefix) && prefix !== opening) {
      if (input.length > 4096) throw protocolError('推理前缀超出长度限制');
      state.pending = input;
      return { content:'', reasoning:'' };
    }
    state.mode = prefix.startsWith(opening) ? 'thinking' : 'text';
    if (state.mode === 'thinking') input = prefix.slice(opening.length);
  }
  if (state.mode === 'text') return { content:input, reasoning:'' };
  const close = input.indexOf(closing);
  if (close >= 0) {
    state.mode = 'text';
    return { content:input.slice(close + closing.length), reasoning:input.slice(0, close) };
  }
  if (ending) throw new UnclosedReasoning(limited, prefilled);
  for (let length = Math.min(input.length, closing.length - 1); length > 0; length--) {
    if (input.endsWith(closing.slice(0, length))) {
      state.pending = input.slice(-length);
      input = input.slice(0, -length);
      break;
    }
  }
  return { content:'', reasoning:input };
}

function collectStandard(state: Think, item: JsonObject, stream: boolean, ending: boolean, native: NativeTools) {
  const calls = state.standardOnly ??= new Map<number, StandardCall>();
  const invalid = () => protocolError('预填模式下标准工具调用不完整、重复或参数无效');
  if (item.function_call != null || (item.tool_calls != null && !Array.isArray(item.tool_calls))) throw invalid();
  for (const [position,part] of (item.tool_calls ?? []).entries()) {
    if (!isObject(part) || !isObject(part.function)) throw invalid();
    const slot = stream ? part.index : position;
    if (typeof slot !== 'number' || !Number.isSafeInteger(slot) || slot < 0 || slot >= 128) throw invalid();
    const current = calls.get(slot);
    if (current && ((part.id != null && part.id !== current.id) ||
        (part.type != null && part.type !== current.type))) throw invalid();
    const fn = part.function;
    if ((fn.arguments != null && typeof fn.arguments !== 'string') ||
        (fn.name != null && typeof fn.name !== 'string')) throw invalid();
    state.bytes = (state.bytes ?? 0) + Buffer.byteLength(JSON.stringify(part));
    if (state.bytes > 2_000_000) throw invalid();
    const call = current ?? { ...part, function: { ...fn, name:'', arguments:'' } };
    call.function.name += fn.name ?? '';
    call.function.arguments += fn.arguments ?? '';
    calls.set(slot,call);
  }
  if (!ending) {
    delete item.tool_calls;
    return;
  }
  const ids = new Set<string>();
  const complete = Array.from({length:calls.size}, (_,i)=>calls.get(i));
  const checked = complete.map((call):Call=>{
    if (!call || call.type !== 'function' || typeof call.id !== 'string' || !call.id.trim() || ids.has(call.id)) throw invalid();
    ids.add(call.id);
    try { strictJson(call.function.arguments); } catch { throw invalid(); }
    return [call.function.name,call.function.arguments,false];
  });
  native.validateCalls(checked);
  item.tool_calls = complete;
}

function readPath(input: JsonObject, path: string) {
  let value: unknown = input;
  for (const segment of path.split('.')) {
    if (!isObject(value) || !Object.hasOwn(value, segment)) return;
    value = value[segment];
  }
  return value;
}

function mapUsage(data: JsonObject, mapping: NonNullable<Protocol['usage']>) {
  const usage = isObject(data.usage) ? { ...data.usage } : {};
  let mapped = false;
  for (const [field, path] of Object.entries(mapping)) {
    if (!path) continue;
    const count = readPath(data, path);
    if (typeof count !== 'number' || !Number.isSafeInteger(count) || count < 0) continue;
    if (field === 'cached_tokens' || field === 'reasoning_tokens') {
      const key = field === 'cached_tokens' ? 'prompt_tokens_details' : 'completion_tokens_details';
      const details = isObject(usage[key]) ? usage[key] : {};
      usage[key] = { ...details, [field]:details[field] ?? count };
    } else usage[field] ??= count;
    mapped = true;
  }
  if (mapped) data.usage = usage;
  return mapped;
}

export class ResponseProtocol {
  private readonly native?: NativeTools;
  private readonly legacy?: LegacyToolResponse;
  private readonly thinking = new Map<number, Think>();

  private readonly structured?: JsonObject;

  constructor(private readonly config: Protocol, payload: JsonObject) {
    if (config.reasoning === 'prefilled-think' && isObject(payload.response_format) &&
        (payload.tools == null || (Array.isArray(payload.tools) && !payload.tools.length)) && !payload.functions) {
      this.structured = payload.response_format;
    }
    if (config.tools === 'legacy-functions') this.legacy = new LegacyToolResponse(payload);
    else if (config.tools && config.tools !== 'openai') this.native = new NativeTools(config.tools, payload, config.allowToolText);
  }

  normalize(data: JsonObject, stream: boolean, eventName?: string) {
    const mapped = this.config.usage ? mapUsage(data, this.config.usage) : false;
    if (eventName && eventName === this.config.usageEvent && !Array.isArray(data.choices)) {
      if (!mapped && !isObject(data.usage)) throw protocolError('上游用量事件没有可确认的 usage 字段');
      data.choices = [];
    }
    if (!Array.isArray(data.choices)) return data;
    for (const choice of data.choices) {
      if (!isObject(choice)) continue;
      const item = choice[stream ? 'delta' : 'message'];
      if (!isObject(item)) continue;
      this.legacy?.convert(choice, item);
      this.normalizeReasoning(choice, item, stream);
      this.native?.convert(choice, item, stream);
    }
    return data;
  }

  private normalizeReasoning(choice: JsonObject, item: JsonObject, stream: boolean) {
    if (this.config.reasoning === 'reasoning-field' || this.config.reasoning === 'thinking-field') {
      const field = this.config.reasoning === 'reasoning-field' ? 'reasoning' : 'thinking';
      if (item[field] == null) return;
      if (typeof item[field] !== 'string' || (item.reasoning_content != null && item.reasoning_content !== item[field]))
        throw protocolError('上游推理字段格式无效或内容冲突');
      item.reasoning_content = item[field];
      delete item[field];
    } else if (this.config.reasoning === 'think-tags' || this.config.reasoning === 'prefilled-think' ||
        (!this.config.reasoning && (this.config.tools === 'qwen25' || this.config.tools === 'deepseek-v4-json' || this.config.tools === 'field-auto' || this.config.tools === 'adaptive'))) {
      const index = choice.index;
      if (typeof index !== 'number' || !Number.isSafeInteger(index) || index < 0) throw protocolError('推理分片缺少合法 choice.index');
      const existing = this.thinking.get(index);
      const prefilled = this.config.reasoning === 'prefilled-think';
      const standard = Array.isArray(item.tool_calls) && item.tool_calls.length > 0;
      if (!existing && item.content == null && !choice.finish_reason && !(prefilled && standard)) return;
      if (!existing && this.thinking.size >= 16) throw protocolError('上游同时返回过多推理序列');
      const state: Think = existing ?? { mode:this.config.reasoning==='prefilled-think'?'thinking':'prefix', pending:'' };
      if (item.content != null && typeof item.content !== 'string') throw protocolError('上游推理内容必须是文本');
      const ending = !stream || Boolean(choice.finish_reason);
      const fragment = (item.content as string | null | undefined) ?? '';
      // A provider may explicitly separate reasoning and return constrained JSON.
      // Never promote ambiguous untagged text or a truncated response.
      if (!stream && this.structured && choice.finish_reason === 'stop' &&
          typeof item.reasoning_content === 'string' && item.reasoning_content.trim() &&
          !standard && !item.function_call && !/[<>]/.test(fragment)) {
        const format = this.structured;
        const schema = format.type === 'json_object' ? {type:'object'} :
          format.type === 'json_schema' && isObject(format.json_schema) ? format.json_schema.schema : undefined;
        if (isObject(schema)) {
          try {
            if (!isObject(strictJson(fragment))) throw protocolError('结构化输出不是对象');
          } catch { throw protocolError('预填模式下结构化输出不是完整 JSON 对象'); }
          validateTool(compileTool({parameters:schema}),fragment);
          return;
        }
      }
      // Some templates skip the prefilled reasoning channel for forced standard calls.
      // No free text (including a partial opening tag) may enter this branch.
      if (prefilled && this.native && state.mode === 'thinking' &&
          (state.standardOnly || (standard && !(state.pending + fragment).includes(closing)))) {
        if (state.hasText || fragment.trim() || state.pending || (ending && choice.finish_reason !== 'tool_calls'))
          throw protocolError('预填推理与标准工具调用混排或工具调用未完整结束');
        collectStandard(state, item, stream, ending, this.native);
        if (!ending) {
          this.thinking.set(index,state);
          return;
        }
        if (stream) convertedChoices.add(choice);
        this.thinking.delete(index);
        return;
      }
      if (fragment.trim()) state.hasText = true;
      const delta = thinkDelta(state, fragment, ending, choice.finish_reason === 'length', prefilled, this.config.tools === 'qwen25');
      if (standard && state.mode === 'thinking') throw protocolError('推理标签闭合前出现工具调用');
      if (delta.reasoning) {
        if (item.reasoning_content != null && item.reasoning_content !== delta.reasoning)
          throw protocolError('上游推理标签与推理字段内容冲突');
        item.reasoning_content = delta.reasoning;
      }
      if (typeof item.content === 'string' || delta.content) item.content = delta.content;
      if (ending) this.thinking.delete(index);
      else this.thinking.set(index, state);
    }
  }

  assertFinished() {
    this.legacy?.assertFinished();
    this.native?.assertFinished();
    for (const state of this.thinking.values()) {
      if (state.pending || state.mode === 'thinking') throw protocolError('上游在推理分片结束前断开');
    }
  }
}
