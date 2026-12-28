import { createRequire } from 'node:module';
import { randomUUID } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { compileTool, validateTool } from './legacy-tools.js';
import { isObject, type JsonObject } from './rules.js';
import { protocolError } from './sse.js';

import {outer,verifyEnvelope, type Format, type Call} from './native-envelope.js';
type Decoder = { feed(text: string, end: boolean): string };
type Output = {content:string; reasoning:string; calls:Call[]};
type State = { decoder: Decoder; json?: JsonStrings; literal?: boolean; emitted: number; raw: string; bytes: number; prose: boolean; standard: boolean; ended: boolean };
const require = createRequire(import.meta.url);
export const incompleteEnvelopes=new WeakSet<object>();
export const parameterFailures = new WeakSet<object>();
const fail = () => protocolError('原生工具调用不完整、重复或与请求冲突');

// Symphony treats a literal tool delimiter as a terminal even inside JSON strings.
// JSON's Unicode escape preserves the string value and works across delta boundaries.
class JsonStrings {
  private tail = '';
  private inside = false;
  private quoted = false;
  private escaped = false;

  protect(fragment:string) {
    let output='', start=0;
    for(let i=0;i<fragment.length;i++){
      const ch=fragment[i];
      if(this.inside && this.quoted){
        if(this.escaped) this.escaped=false;
        else if(ch==='\\') this.escaped=true;
        else if(ch==='"') this.quoted=false;
        else if(ch==='<'){
          output+=fragment.slice(start,i)+'\\u003c';
          start=i+1;
        }
        continue;
      }
      if(this.inside && ch==='"') this.quoted=true;
      if(ch==='<') this.tail='<';
      else if(this.tail) this.tail+=ch;
      if(this.tail==='<tool_call>') this.inside=true;
      if(this.tail==='</tool_call>') this.inside=false;
      if(ch==='>' || this.tail.length>12) this.tail='';
    }
    return output+fragment.slice(start);
  }
}

export class NativeTools {
  private states = new Map<number, State>();
  private readonly declarations = new Map<string,JsonObject>();
  private readonly tools: string;

  constructor(private format: Format, private request: JsonObject, private mixed = false) {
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
      const json = ['qwen25','qwen-json'].includes(this.format) ? new JsonStrings() : undefined;
      return {decoder:new Decoder(this.format,this.tools),json,emitted:0,raw:'',bytes:0,prose:false,standard:false,ended:false};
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
    const ending = !stream || Boolean(choice.finish_reason);
    state.ended = ending;
    if(state.literal) return;
    const safe = state.json?.protect(text) ?? text;
    state.raw += safe;
    if(state.raw.length<=safe.length+64 && /^[ \t]*(?:```|~~~|>)/.test(state.raw)){
      // A dialect may have held the first one or two backticks as a partial terminal.
      item.content=state.raw.slice(state.emitted);
      state.literal=true;
      return;
    }
    try {
      this.decode(choice,item,stream,state,safe,ending);
    } catch(error) {
      if(ending&&isObject(error)){
        const tag=outer[this.format];
        const close=tag.startsWith('｜tool')?'<｜tool▁calls▁end｜>':'</'+tag+'>';
        if(state.raw.lastIndexOf('<'+tag+'>')>state.raw.lastIndexOf(close))incompleteEnvelopes.add(error);
      }
      throw error;
    }
  }

  private decode(choice:JsonObject,item:JsonObject,stream:boolean,state:State,safe:string,ending:boolean){
    let output: Output;
    try { output = JSON.parse(state.decoder.feed(safe,ending)); }
    catch { throw fail(); }
    state.emitted+=output.content.length;
    if (output.content.trim()) state.prose = true;
    if (output.content || item.content != null) item.content = output.content;
    if (output.reasoning) {
      if (item.reasoning_content != null) throw fail();
      item.reasoning_content = output.reasoning;
    }
    if (!ending) return;
    const raw = state.raw.trimEnd().replace(/^<think>[\s\S]*?<\/think>\s*/, '');
    const calls = output.calls;
    if (!calls.length) {
      if (/^\s*<(?:tool_call>|｜DSML｜|｜tool▁calls▁begin｜|think>)/.test(raw) ||
          (!state.standard && choice.finish_reason === 'tool_calls')) throw fail();
      return;
    }
    if (state.standard || (!this.mixed && state.prose) ||
        !['stop','tool_calls'].includes(String(choice.finish_reason)) ||
        (calls.length > 1 && this.request.parallel_tool_calls === false)) throw fail();
    try { verifyEnvelope(this.format,raw,calls,this.mixed); } catch { throw fail(); }
    const selection = this.request.tool_choice;
    const previous: unknown[] = [];
    item.tool_calls = calls.map(([name,args],i) => {
      const entry = this.declarations.get(name);
      if (!entry || (selection != null && selection !== 'auto' && selection !== 'required' &&
          !(isObject(selection) && selection.type === 'function' && isObject(selection.function) && selection.function.name === name))) throw fail();
      try { validateTool(compileTool(entry),args); }
      catch (error) {
        if (isObject(error)) parameterFailures.add(error);
        throw error;
      }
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
