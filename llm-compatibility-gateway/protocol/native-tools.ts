import { createRequire } from 'node:module';
import { randomUUID } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { compileTool, validateTool } from './legacy-tools.js';
import { isObject, type JsonObject } from './rules.js';
import { protocolError } from './sse.js';

type Format = 'qwen' | 'deepseek' | 'glm';
type Decoder = { feed(text: string, end: boolean): string };
type Output = {content:string; reasoning:string; calls:[string,string,boolean][]};
type State = { decoder: Decoder; raw: string; bytes: number; prose: boolean; standard: boolean; ended: boolean };
const require = createRequire(import.meta.url);
const fail = () => protocolError('原生工具调用不完整、重复或与请求冲突');

// Some inference parsers recover missing delimiters or overwrite repeated keys.
// Require an explicit, balanced wire envelope before exposing any executable delta.
function verifyEnvelope(format: Format, raw: string, calls: Output['calls']) {
  const dsml = format === 'deepseek';
  const blocks = dsml ? raw.slice('<｜DSML｜function_calls>'.length,-'</｜DSML｜function_calls>'.length)
    .trim().split(/(?<=<\/｜DSML｜invoke>)\s*(?=<｜DSML｜invoke )/) :
    raw.split(/(?<=<\/tool_call>)\s*(?=<tool_call>)/);
  if (blocks.length !== calls.length) throw fail();
  blocks.forEach((block,i) => {
    const [name,args] = calls[i];
    const keys = Object.keys(JSON.parse(args));
    const tags = block.match(/<\/?(?:tool_call|function|parameter|arg_key|arg_value|｜DSML｜(?:invoke|parameter|function_calls))(?:[ =][^<>]*)?>/gu) ?? [];
    const expect = (tag:string) => { if (tags.shift() !== tag) throw fail(); };
    if (dsml) expect(`<｜DSML｜invoke name="${name}">`);
    else {
      expect('<tool_call>');
      if (format === 'qwen') expect(`<function=${name}>`);
    }
    const seen = new Set<string>();
    for (const key of keys) {
      if (format === 'glm') {
        expect('<arg_key>'); expect('</arg_key>'); expect('<arg_value>'); expect('</arg_value>');
      } else {
        const tag = tags.shift() ?? '';
        const match = dsml ? /^<｜DSML｜parameter name="([^"]+)" string="(?:true|false)">$/.exec(tag)
          : /^<parameter=([^<>]+)>$/.exec(tag);
        if (!match || seen.has(match[1]) || !keys.includes(match[1])) throw fail();
        seen.add(match[1]);
        expect(dsml ? '</｜DSML｜parameter>' : '</parameter>');
      }
    }
    if (format === 'qwen') expect('</function>');
    expect(dsml ? '</｜DSML｜invoke>' : '</tool_call>');
    if (tags.length) throw fail();
  });
}

export class NativeTools {
  private states = new Map<number, State>();
  private readonly declarations = new Map<string,JsonObject>();
  private readonly tools: string;

  constructor(private format: Format, private request: JsonObject) {
    const tools = Array.isArray(request.tools) ? request.tools : [];
    this.tools = JSON.stringify(tools);
    for (const tool of tools) {
      const entry = tool?.function;
      if (tool?.type !== 'function' || typeof entry?.name !== 'string' ||
          !/^[\w-]{1,128}$/.test(entry.name) || this.declarations.has(entry.name)) throw fail();
      this.declarations.set(entry.name,entry);
    }
  }

  private start(): State {
    if (this.states.size >= 16) throw fail();
    try {
      const { Decoder } = require(process.cwd() + '/native/gateway.node');
      return {decoder:new Decoder(this.format,this.tools),raw:'',bytes:0,prose:false,standard:false,ended:false};
    } catch { throw protocolError('无法初始化原生协议解析器'); }
  }

  convert(choice: JsonObject, item: JsonObject, stream: boolean) {
    const index = choice.index;
    if (typeof index !== 'number' || !Number.isSafeInteger(index) || index < 0) throw fail();
    const state = this.states.get(index) ?? this.start();
    this.states.set(index,state);
    if (state.ended || (item.content != null && typeof item.content !== 'string')) throw fail();
    if (item.function_call || (Array.isArray(item.tool_calls) && item.tool_calls.length)) state.standard = true;
    const text = item.content ?? '';
    state.bytes += Buffer.byteLength(text);
    if (state.bytes > 2_000_000) throw fail();
    state.raw += text;
    const ending = !stream || Boolean(choice.finish_reason);
    state.ended = ending;
    let output: Output;
    try { output = JSON.parse(state.decoder.feed(text,ending)); }
    catch { throw fail(); }
    if (output.content.trim()) state.prose = true;
    if (output.content || item.content != null) item.content = output.content;
    if (output.reasoning) {
      if (item.reasoning_content != null) throw fail();
      item.reasoning_content = output.reasoning;
    }
    if (!ending) return;
    const raw = state.raw.trim().replace(/^<think>[\s\S]*?<\/think>\s*/, '');
    const calls = output.calls;
    if (!calls.length) {
      if (/^<(?:tool_call>|｜DSML｜function_calls>|think>)/.test(raw) ||
          (!state.standard && choice.finish_reason === 'tool_calls')) throw fail();
      return;
    }
    const dsml = this.format === 'deepseek';
    const marker = dsml ? '｜DSML｜function_calls' : 'tool_call';
    if (state.standard || state.prose || !raw.startsWith('<'+marker+'>') || !raw.endsWith('</'+marker+'>') ||
        !['stop','tool_calls'].includes(String(choice.finish_reason)) ||
        (calls.length > 1 && this.request.parallel_tool_calls === false)) throw fail();
    try { verifyEnvelope(this.format,raw,calls); } catch { throw fail(); }
    const selection = this.request.tool_choice;
    const previous: unknown[] = [];
    item.tool_calls = calls.map(([name,args],i) => {
      const entry = this.declarations.get(name);
      if (!entry || (selection != null && selection !== 'auto' && selection !== 'required' &&
          !(isObject(selection) && selection.type === 'function' && isObject(selection.function) && selection.function.name === name))) throw fail();
      validateTool(compileTool(entry),args);
      const signature = [name,JSON.parse(args)];
      if (previous.some(other=>isDeepStrictEqual(other,signature))) throw fail();
      previous.push(signature);
      return { ...(stream ? {index:i} : {}), id:'call_'+randomUUID(),type:'function',function:{name,arguments:args} };
    });
    choice.finish_reason = 'tool_calls';
    if (!stream && !item.content) item.content = null;
  }

  assertFinished() {
    for (const state of this.states.values()) if (!state.ended) throw fail();
  }
}
