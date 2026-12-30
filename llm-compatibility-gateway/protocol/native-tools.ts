import {forbiddenIntent} from './tool-lead.js';
import { createRequire } from 'node:module';
import { randomUUID } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { compileTool, validateTool, validationFailures } from './legacy-tools.js';
import { isObject, type JsonObject } from './rules.js';
import { protocolError } from './sse.js';

import {strictJson,EnvelopeRejection,outer,verifyEnvelope, type Format, type Call} from './native-envelope.js';
type Decoder = { feed(text: string, end: boolean): string };
type Output = {content:string; reasoning:string; calls:Call[]};
type State = { thoughtTail?: string; thoughtMarker?: boolean; background?: boolean; decoder?: Decoder; format?: Format; pending: string; json?: JsonStrings; literal?: boolean; emitted: number; raw: string; bytes: number; prose: boolean; standard: boolean; ended: boolean };
const require = createRequire(import.meta.url);
export const normalizedCalls=new WeakMap<object,number>();
export const convertedChoices=new WeakSet<object>();
export const incompleteEnvelopes=new WeakSet<object>();
export const parameterFailures = new WeakSet<object>();
const reasons = {
  declaration:'工具声明缺失、重名或名称无效', choices:'响应选项超过上限', prefix:'协议前缀过长',
  index:'choice.index 缺失或无效', ended:'已结束的选项又收到分片', content:'content 不是文本',
  size:'响应文本超过解析上限', decoder:'解析器拒绝报文或工具调用未闭合', reasoning:'推理字段与正文推理标记冲突',
  marker:'原生标记未被当前解析器完整识别', empty:'结束原因是 tool_calls 但未收到工具调用',
  mixed:'标准工具调用与原生工具标记同时出现', prose:'工具调用与非空正文混排',
  finish:'工具调用结束原因不允许提交', parallel:'请求禁止并行工具调用却返回多次调用',
  envelope:'原始调用边界或参数与解析结果不一致', undeclared:'工具未在请求中声明',
  selection:'工具调用违反 tool_choice 限制', duplicate:'同一响应重复提交相同工具及参数',
  unfinished:'流结束前缺少结束帧',
  reasoningOnly:'工具标记仅出现在推理中，未收到正文或标准调用，未下发工具',
  background:'后台结果不是可验证的只读工具请求，已阻止作为最终正文交付',
};
export const nativeRejections=new WeakMap<object,string>();
function fail(reason:keyof typeof reasons, detail='') {
  const error=protocolError('原生工具调用拒绝 ['+reason+'] '+reasons[reason]+detail);
  nativeRejections.set(error,reason);
  return error;
}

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

// Only direct, explicitly typed properties. Never infer a type from a default,
// enum, reference or conditional branch. Ajv still validates the entire result.
function simpleDeclaration(value:unknown):value is JsonObject {
  return isObject(value)&&!['$ref','$dynamicRef','$recursiveRef','oneOf','anyOf','allOf','not',
    'if','then','else','dependencies','dependentSchemas','patternProperties','discriminator'].some(k=>Object.hasOwn(value,k));
}

function normalizeScalars(schema:unknown,text:string):string|undefined {
  if(!simpleDeclaration(schema)||schema.type!=='object'||!isObject(schema.properties))return;
  const args:unknown=strictJson(text);
  if(!isObject(args))return;
  let changed=false;
  for(const [key,value] of Object.entries(args)){
    if(typeof value!=='string'||!Object.hasOwn(schema.properties,key))continue;
    const field=schema.properties[key];
    if(!simpleDeclaration(field))continue;
    if(field.type==='boolean'&&/^(true|false)$/i.test(value)){
      args[key]=value.toLowerCase()==='true';
    }else if((field.type==='integer'||field.type==='number')&&value.length<=32&&/^-?(0|[1-9]\d*)(\.\d+)?$/.test(value)){
      const n=Number(value);
      // Reject noncanonical forms, loss of precision, negative zero and unsafe integers.
      if(String(n)!==value||Math.abs(n)>Number.MAX_SAFE_INTEGER||
         (field.type==='integer'&&!Number.isSafeInteger(n)))continue;
      args[key]=n;
    }else continue;
    changed=true;
  }
  return changed?JSON.stringify(args):undefined;
}

export class NativeTools {
  private states = new Map<number, State>();
  private readonly declarations = new Map<string,JsonObject>();
  private readonly tools: string;

  constructor(private format: Format | 'deepseek-v4-json' | 'field-auto' | 'adaptive', private request: JsonObject, private mixed = false) {
    const tools = Array.isArray(request.tools) ? request.tools : [];
    this.tools = JSON.stringify(tools);
    for (const tool of tools) {
      const entry = tool?.function;
      if (tool?.type !== 'function' || typeof entry?.name !== 'string' ||
          !/^[\w-]{1,128}$/.test(entry.name) || this.declarations.has(entry.name)) throw fail('declaration');
      this.declarations.set(entry.name,entry);
    }
  }

  private start(): State {
    if (this.states.size >= 16) throw fail('choices');
    return {pending:'',emitted:0,raw:'',bytes:0,prose:false,standard:false,ended:false};
  }

  // A real OpenCode background notification carries result metadata. Only
  // recover a standalone, attribute-free intent for a mounted, named workbook.
  // Never turn arbitrary result text, commands or a prior invocation into tools.
  private workbookIntent(input:string):string {
    const match=/^\s*<background-result>\s*<tool>\s*<name>\s*([\w-]+)\s*<\/name>\s*<arguments>([^<>]*)<\/arguments>\s*<\/tool>\s*<\/background-result>\s*$/u.exec(input);
    if(!match || !this.mixed || !Array.isArray(this.request.messages) ||
       (this.request.n!=null && this.request.n!==1) || this.request.response_format!=null &&
       (!isObject(this.request.response_format)||this.request.response_format.type!=='text')) throw fail('background');
    const [,name,raw]=match;
    if(!/^runtime_python_excel_(?:inspect|profile|read|search)$/.test(name) ||
       !this.declarations.has(name))throw fail('background');
    let args:unknown;
    try{args=strictJson(raw);}catch{throw fail('background');}
    if(!isObject(args)||typeof args.name!=='string')throw fail('background');
    const file=args.name;
    if(file.length>512||!/^input\/(?:[^\x00-\x1f<>\\/:]+\/)*[^\x00-\x1f<>\\/:]+\.xlsx$/iu.test(file) ||
       file.split('/').some(segment=>segment==='.'||segment==='..'))throw fail('background');
    let referenced=false,hasUser=false;
    for(const m of this.request.messages){
      if(!isObject(m))throw fail('background');
      const text=typeof m.content==='string'?m.content:Array.isArray(m.content)?
        m.content.map(part=>typeof part?.text==='string'?part.text:'').join('\n'):'';
      if(/<background-result(?:\s|>)|<tool>/i.test(text))throw fail('background');
      if(m.role==='user'){
        hasUser=true;
        if(forbiddenIntent(text.replace(/[<>]/g,' ')))throw fail('background');
      }
      if(m.role==='user'||m.role==='tool'||m.role==='system'){
        const source=text.replace(/\/workspace\/input\//g,'input/');
        const at=source.indexOf(file);
        if(at>=0 && (at===0||/[\s"'=:：\[\x60（(]/u.test(source[at-1])) &&
           (at+file.length===source.length||/[\s"',，。；;:：\]\x60）)]/u.test(source[at+file.length])))referenced=true;
      }
      if(Array.isArray(m.tool_calls))for(const call of m.tool_calls){
        if(call?.function?.name!==name)continue;
        let prior:unknown;
        try{prior=strictJson(call.function.arguments);}catch{throw fail('background');}
        if(!isObject(prior)||isDeepStrictEqual(args,prior) ||
           (name.endsWith('_inspect') && (!prior.name || prior.name===file || prior.name==='/workspace/'+file || prior.name===file.split('/').at(-1))))throw fail('duplicate');
      }
    }
    if(!referenced||!hasUser)throw fail('background');
    return '<tool_call>'+JSON.stringify({name,arguments:args})+'</tool_call>';
  }

  // Stream ordinary prose. Hold only a possible opening tag until its syntax
  // is known. Once selected the same Symphony decoder owns the entire batch.
  private route(state: State, item: JsonObject, text: string, ending: boolean) {
    const input=state.pending+text;
    state.pending='';
    const adaptive=this.format==='adaptive';
    const pinned=this.format==='qwen25';
    const markers=pinned?['<tool_call>']:adaptive?['<tool_call>','<｜DSML｜tool_calls>','<｜DSML｜function_calls>','<｜DSML｜ calls>']:['<tool_call>','<｜DSML｜tool_calls>'];
    const bg='<background-result';
    markers.push(bg);
    const at=pinned?input.indexOf(markers[0]):adaptive?input.search(/<tool_call>|<｜DSML｜(?:tool_calls|function_calls| calls)>/):input.search(/<tool_call>|<｜DSML｜tool_calls>/);
    const bgAt=input.indexOf(bg);
    if(state.background || (bgAt>=0 && (at<0 || bgAt<at))){
      if(state.standard)throw fail('mixed');
      if(state.prose || bgAt<0 || input.slice(0,bgAt).trim() || input.length>8192)throw fail('background');
      state.background=true;
      item.content='';
      if(!ending){state.pending=input;return;}
      state.format=pinned?'qwen25':'qwen-json';
      return this.workbookIntent(input);
    }
    let split=at<0?input.length:at;
    if(at<0){
      const last=input.lastIndexOf('<');
      if(last>=0 && input.length-last<32 && markers.some(m=>m.startsWith(input.slice(last)))){
        if(!ending)split=last;
        else if(input.length-last>=5)throw fail('unfinished');
      }
    }
    const prose=input.slice(0,split);
    state.raw+=prose;
    state.emitted+=prose.length;
    if(prose.trim())state.prose=true;
    if(prose || item.content!=null)item.content=prose;
    const rest=input.slice(split);
    if(at<0){
      state.pending=rest;
      if(ending && !state.standard && !state.literal) {
        if(rest || state.raw.includes('<think>') || state.raw.includes('</think>'))throw fail('unfinished');
      }
      return;
    }
    if(/^[ \t]*(?:```|~~~|>)/.test(state.raw)){
      item.content=prose+rest;
      state.literal=true;
      return;
    }
    if(state.standard)throw fail('mixed');
    if(state.prose && !this.mixed)throw fail('prose');
    if(pinned){
      state.format='qwen25';
      return rest;
    }
    if(rest.startsWith(markers[1]))state.format='deepseek-v4';
    else if(adaptive&&rest.startsWith(markers[2]))state.format='deepseek';
    else if(adaptive&&rest.startsWith(markers[3]))state.format='deepseek-v41';
    else {
      const body=rest.slice(markers[0].length).trimStart();
      // A GLM name is not sufficient evidence. Wait for the first key tag.
      const glm=adaptive&&/^([\w-]{1,128})\s*(.*)$/s.exec(body);
      if(glm&&glm[2].startsWith('<arg_key>')){
        state.format='glm';
        return rest;
      }
      if(!ending && ((glm&&'<arg_key>'.startsWith(glm[2]))||!body || ('<function='.startsWith(body) && body!=='<function='))){
        if(rest.length>4096)throw fail('prefix');
        state.pending=rest;
        return;
      }
      if(body.startsWith('{'))state.format='qwen-json';
      else if(body.startsWith('<function='))state.format='qwen';
      else throw fail('marker');
    }
    return rest;
  }

  // Commit once per choice. Never retry malformed input with another parser.
  private select(state: State, text: string, ending: boolean): string | undefined {
    if (state.decoder) return text;
    let format = (this.format==='field-auto'||this.format==='adaptive') ? state.format : this.format;
    if(!format)throw fail('marker');
    if (format === 'deepseek-v4-json') {
      text = state.pending + text;
      const prefix = text.trimStart();
      if (!ending && '<tool_call>'.startsWith(prefix) && prefix !== '<tool_call>') {
        if (text.length > 4096) throw fail('prefix');
        state.pending = text;
        return;
      }
      state.pending = '';
      format = prefix.startsWith('<tool_call>') ? 'qwen-json' : 'deepseek-v4';
    }
    try {
      const { Decoder } = require(process.cwd() + '/native/gateway.node');
      state.format = format;
      if (format === 'qwen25' || format === 'qwen-json') state.json = new JsonStrings();
      state.decoder = new Decoder(format,this.tools);
      return text;
    } catch { throw protocolError('无法初始化原生协议解析器'); }
  }

  convert(choice: JsonObject, item: JsonObject, stream: boolean) {
    const index = choice.index;
    if (typeof index !== 'number' || !Number.isSafeInteger(index) || index < 0) throw fail('index');
    const state = this.states.get(index) ?? this.start();
    this.states.set(index,state);
    if (state.ended) throw fail('ended');
    if (item.content != null && typeof item.content !== 'string') throw fail('content');
    if (item.function_call || (Array.isArray(item.tool_calls) && item.tool_calls.length)) state.standard = true;
    const text = item.content ?? '';
    state.bytes += Buffer.byteLength(text);
    if (state.bytes > 2_000_000) throw fail('size');
    const ending = !stream || Boolean(choice.finish_reason);
    state.ended = ending;
    if(state.literal) return;
    let lead='';
    let fragment=text;
    if(this.format==='qwen25' && !state.thoughtMarker){
      for(const field of ['reasoning_content','reasoning','thinking']){
        if(typeof item[field]!=='string')continue;
        const thought=(state.thoughtTail??'')+item[field];
        if(/<tool_call>|<background-result[ >]/.test(thought)){state.thoughtMarker=true;break;}
        state.thoughtTail=thought.slice(-18);
      }
    }
    if((this.format==='field-auto'||this.format==='adaptive'||this.format==='qwen25') && !state.decoder){
      const routed=this.route(state,item,text,ending);
      if(routed===undefined){
        if(ending && state.thoughtMarker && !state.standard && !state.prose)throw fail('reasoningOnly');
        if(ending && !state.standard && !state.literal && choice.finish_reason==='tool_calls')throw fail('empty');
        return;
      }
      fragment=routed;
      lead=String(item.content??'');
      item.content='';
    }
    const selected = this.select(state,fragment,ending);
    if (selected === undefined) {
      if (item.content != null) item.content = '';
      return;
    }
    const safe = state.json?.protect(selected) ?? selected;
    state.raw += safe;
    if(state.raw.length<=safe.length+64 && /^[ \t]*(?:```|~~~|>)/.test(state.raw)){
      // A dialect may have held the first one or two backticks as a partial terminal.
      item.content=state.raw.slice(state.emitted);
      state.literal=true;
      return;
    }
    try {
      this.decode(choice,item,stream,state,safe,ending);
      if(lead)item.content=lead+(item.content??'');
    } catch(error) {
      if(ending&&isObject(error)){
        const tag=outer[state.format!];
        const close=tag.startsWith('｜tool')?'<｜tool▁calls▁end｜>':'</'+tag+'>';
        if(state.raw.lastIndexOf('<'+tag+'>')>state.raw.lastIndexOf(close))incompleteEnvelopes.add(error);
      }
      throw error;
    }
  }

  private decode(choice:JsonObject,item:JsonObject,stream:boolean,state:State,safe:string,ending:boolean){
    let output: Output;
    try { output = JSON.parse(state.decoder!.feed(safe,ending)); }
    catch { throw fail('decoder'); }
    state.emitted+=output.content.length;
    if (output.content.trim()) state.prose = true;
    if (output.content || item.content != null) item.content = output.content;
    if (output.reasoning) {
      if (item.reasoning_content != null) throw fail('reasoning');
      item.reasoning_content = output.reasoning;
    }
    if (!ending) return;
    const raw = state.raw.trimEnd().replace(/^<think>[\s\S]*?<\/think>\s*/, '');
    const calls = output.calls;
    if (!calls.length) {
      if(this.format==='field-auto'||this.format==='adaptive'||this.format==='qwen25')throw fail('marker');
      if (/^\s*<(?:tool_call>|｜DSML｜|｜tool▁calls▁begin｜|think>)/.test(raw)) throw fail('marker');
      if (!state.standard && choice.finish_reason === 'tool_calls') throw fail('empty');
      return;
    }
    if (state.standard) throw fail('mixed');
    if (!this.mixed && state.prose) throw fail('prose');
    if (!['stop','tool_calls'].includes(String(choice.finish_reason))) throw fail('finish');
    if (calls.length > 1 && this.request.parallel_tool_calls === false) throw fail('parallel');
    try { verifyEnvelope(state.format!,raw,calls,this.mixed,this.format==='field-auto'||this.format==='adaptive',this.format==='adaptive'); } catch (error) {
      const cause=error instanceof EnvelopeRejection?error.reason:'boundary';
      const failure=fail('envelope',' ('+this.format+'/'+state.format+'/'+cause+')');
      nativeRejections.set(failure,'envelope/'+cause);
      throw failure;
    }
    const normalize=this.format==='adaptive'&&!state.background&&
      (state.format==='qwen'||state.format==='qwen-json'||state.format==='glm');
    const checked=this.validateCalls(calls,normalize);
    const changed=checked.filter((call,i)=>call[1]!==calls[i][1]).length;
    if(changed)normalizedCalls.set(choice,changed);
    item.tool_calls = checked.map(([name,args],i) => ({
      ...(stream ? {index:i} : {}), id:'call_'+randomUUID(),type:'function',function:{name,arguments:args}
    }));
    convertedChoices.add(choice);
    choice.finish_reason = 'tool_calls';
    if (!stream && !item.content) item.content = null;
  }

  validateCalls(calls:Call[],normalize=false) {
    if (calls.length > 1 && this.request.parallel_tool_calls === false) throw fail('parallel');
    const selection = this.request.tool_choice;
    const previous: unknown[] = [];
    return calls.map(([name,args,flag],i):Call => {
      const entry = this.declarations.get(name);
      if (!entry) throw fail('undeclared');
      if (selection != null && selection !== 'auto' && selection !== 'required' &&
          !(isObject(selection) && selection.type === 'function' && isObject(selection.function) && selection.function.name === name)) throw fail('selection');
      try {
        const validate=compileTool(entry);
        try { validateTool(validate,args,i+1); }
        catch(error){
          if(!normalize||!isObject(error)||validationFailures.get(error)?.rule!=='type')throw error;
          const candidate=normalizeScalars(entry.parameters,args);
          if(candidate===undefined)throw error;
          validateTool(validate,candidate,i+1);
          args=candidate;
        }
      }
      catch (error) {
        if (isObject(error)) parameterFailures.add(error);
        throw error;
      }
      const signature = [name,JSON.parse(args)];
      if (previous.some(other=>isDeepStrictEqual(other,signature))) throw fail('duplicate');
      previous.push(signature);
      return [name,args,flag];
    });
  }

  assertFinished() {
    for (const state of this.states.values()) if (!state.ended) throw fail('unfinished');
  }
}
