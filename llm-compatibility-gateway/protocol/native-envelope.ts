import {safeLead,executionContext} from './tool-lead.js';
import {isDeepStrictEqual} from 'node:util';
import type {Protocol} from './compat-schema.js';
import {protocolError} from './sse.js';

export type Format = Exclude<Protocol['tools'], undefined|'adaptive'|'field-auto'|'deepseek-v4-json'|'openai'|'legacy-functions'>;
export type Call = [string,string,boolean];
const fail = () => protocolError('原生调用的边界、参数或上下文不安全');
export class EnvelopeRejection extends Error {
  constructor(readonly reason:'context'|'tail'|'boundary'|'count'|'json'|'tags'){super(reason);}
}
export const outer:Record<Format,string> = {
  qwen:'tool_call', qwen25:'tool_call', 'qwen-json':'tool_call', glm:'tool_call',
  deepseek:'｜DSML｜function_calls', 'deepseek-v4':'｜DSML｜tool_calls', 'deepseek-v41':'｜DSML｜ calls',
  'deepseek-v3':'｜tool▁calls▁begin｜', 'deepseek-v31':'｜tool▁calls▁begin｜',
};

// Validate the original JSON as well as Symphony's assembled value. JSON.parse
// accepts duplicate members, so independently count key tokens at every depth.
export function strictJson(source:string) {
  let members = 0;
  const value = JSON.parse(source, function(_key,v) {
    if (typeof v === 'number' && Number.isInteger(v) && !Number.isSafeInteger(v)) throw fail();
    if (v && typeof v === 'object' && !Array.isArray(v)) members += Object.keys(v).length;
    return v;
  });
  let tokens = 0;
  for (const match of source.matchAll(/"(?:[^"\\]|\\.)*"\s*(:?)/g)) if (match[1]) tokens++;
  if (tokens !== members) throw fail();
  return value;
}

function verifyJson(format:Format, block:string, [name,args]:Call) {
  let value;
  if (format==='deepseek-v3' || format==='deepseek-v31') {
    const prefix = format==='deepseek-v3' ? 'function<｜tool▁sep｜>'+name+'\n```json\n' : name+'<｜tool▁sep｜>';
    const suffix = format==='deepseek-v3' ? '\n```' : '';
    if (!block.startsWith(prefix) || !block.endsWith(suffix)) throw fail();
    value = strictJson(block.slice(prefix.length,block.length-suffix.length));
  } else {
    const json = strictJson(block);
    if (json.name!==name) throw fail();
    value = json.arguments;
  }
  if (!isDeepStrictEqual(value,JSON.parse(args))) throw fail();
}

function verifyTags(format:Format, body:string, [name,args]:Call) {
  const dsml = format.startsWith('deepseek');
  const keys = new Set(Object.keys(JSON.parse(args)));
  const prefix = format==='deepseek-v41'?'｜DSML｜ ':'｜DSML｜';
  const tags = (body.match(/<\/?(?:function|parameter|arg_key|arg_value|｜DSML｜ ?(?:invoke|parameter|function_calls|calls|tool_calls))(?:[ =][^<>]*)?>/gu)??[]).filter(tag=>dsml===tag.includes('｜DSML｜'));
  let pos=0;
  const expect = (tag:string) => { if(tags[pos++]!==tag) throw fail(); };
  if(dsml) expect(`<${prefix}invoke name="${name}">`);
  if(format==='qwen') expect(`<function=${name}>`);
  const count=keys.size;
  if(format==='glm'){
    const wire=body.trim();
    if(!wire.startsWith(name)||!wire.slice(name.length).trimStart().startsWith('<arg_key>'))throw fail();
    let cursor=name.length;
    for(const pair of wire.matchAll(/<arg_key>([^<>]+)<\/arg_key>\s*<arg_value>([\s\S]*?)<\/arg_value>/g)){
      if(wire.slice(cursor,pair.index).trim()||!keys.delete(pair[1].trim()))throw fail();
      cursor=pair.index!+pair[0].length;
    }
    if(keys.size||wire.slice(cursor).trim())throw fail();
  }
  if(!count && dsml && body.slice(body.indexOf('>')+1,body.lastIndexOf('</')).trim()) throw fail();
  for(let i=0;i<count;i++){
    if(format==='glm'){
      expect('<arg_key>'); expect('</arg_key>'); expect('<arg_value>'); expect('</arg_value>');
    }else{
      const tag=tags[pos++];
      const match=dsml ? /^<｜DSML｜ ?parameter name="([^"]+)" string="(true|false)">$/.exec(tag)
        : /^<parameter=([^<>]+)>$/.exec(tag);
      if(!match || !keys.delete(match[1]) || (dsml && !tag.startsWith('<'+prefix+'parameter '))) throw fail();
      expect(dsml?'</'+prefix+'parameter>':'</parameter>');
    }
  }
  if(format==='qwen') expect('</function>');
  if(dsml) expect('</'+prefix+'invoke>');
  if(pos!==tags.length) throw fail();
}

// Symphony alone decodes calls. Require explicit block boundaries and closed
// subcalls on the wire even when the library can recover a partial message.
export function verifyEnvelope(format:Format,raw:string,calls:Call[],mixed:boolean,field=false,adaptive=false) {
  const token = outer[format];
  const begin = '<'+token+'>';
  const special = token.startsWith('｜tool');
  const end = special?'<｜tool▁calls▁end｜>':'</'+token+'>';
  const dsml=token.startsWith('｜DSML');
  const space=format==='deepseek-v41'?' ':'';
  const parts=raw.split(begin);
  if(parts.length<2) throw fail();
  let prose=parts[0], index=0;
  for(const part of parts.slice(1)){
    const pair=part.split(end);
    if(pair.length!==2) throw new EnvelopeRejection('boundary');
    const [body,tail]=pair;
    // Indented Markdown is also code, even without a fence.
    if(/(?:^|\n)(?: {4}|\t)[ \t]*$/.test(prose)) throw fail();
    if(field){
      if(tail.trim()) throw new EnvelopeRejection('tail');
      if(prose.trim() && (!mixed || !(adaptive?executionContext(prose):safeLead(prose,calls)))) throw new EnvelopeRejection('context');
    }else if(format==='qwen25'){
      if(prose.trim() && (!mixed || !executionContext(prose)))throw new EnvelopeRejection('context');
      if(tail.trim() && !executionContext(tail+'\n'))throw new EnvelopeRejection('tail');
    }else if(prose.trim() && (!mixed || (!special && !/\n$/.test(prose)) || /[`]|~~~|^\s*>|^ {4}|["'“”]|[:：]\s*$/m.test(prose))) throw fail();
    if(tail.trim() && (!mixed || !tail.startsWith('\n'))) throw fail();
    prose=tail;
    let blocks=[body];
    if(dsml || special){
      const open=special?'<｜tool▁call▁begin｜>':'<｜DSML｜'+space+'invoke ';
      const close=special?'<｜tool▁call▁end｜>':'</｜DSML｜'+space+'invoke>';
      blocks=body.trim().split(open);
      if(blocks.shift()!=='' || !blocks.length) throw fail();
      blocks=blocks.map(block=>{
        const split=block.split(close);
        if(split.length!==2 || split[1].trim()) throw fail();
        return special?split[0]:open+split[0]+close;
      });
    }
    for(const block of blocks){
      if(!calls[index]) throw new EnvelopeRejection('count');
      const json=special || format==='qwen25' || format==='qwen-json';
      try{
        if(json)verifyJson(format,block,calls[index++]);
        else verifyTags(format,block,calls[index++]);
      }catch{throw new EnvelopeRejection(json?'json':'tags');}
    }
  }
  if(index!==calls.length) throw new EnvelopeRejection('count');
}
