import {validationFailures,type ValidationFailure} from '../protocol/legacy-tools.js';
import type {Protocol} from '../protocol/compat-schema.js';
import {isObject, type JsonObject} from '../protocol/rules.js';
import {incompleteEnvelopes,parameterFailures,normalizedCalls} from '../protocol/native-tools.js';

type Parser = NonNullable<Protocol['tools']>;
export function identify(text:string): Parser|'unknown'|undefined {
  if (text.includes('<｜DSML｜ calls>')) return 'deepseek-v41';
  if (text.includes('<｜DSML｜tool_calls>')) return 'deepseek-v4';
  if (text.includes('<｜DSML｜function_calls>')) return 'deepseek';
  if (text.includes('<｜tool▁call▁begin｜>function<｜tool▁sep｜>')) return 'deepseek-v3';
  if (/<｜tool▁call▁begin｜>[\w-]+<｜tool▁sep｜>/.test(text)) return 'deepseek-v31';
  if (/<tool_call>\s*<function=/.test(text)) return 'qwen';
  if (/<tool_call>\s*\{/.test(text)) return 'qwen-json';
  if (text.includes('<arg_key>')) return 'glm';
  if (/<(?:tool_call|function=|[|｜]DSML|｜tool▁call|\|tool_call|invoke\b|function_call)/i.test(text)) return 'unknown';
}
export function nativeParser(name?: string) {
  return !!name && name!=='openai' && name!=='legacy-functions';
}

// Per upstream attempt, per choice. Only counters and enums are returned to the store.
export class Observation {
  private tails=new Map<string,string>();
  private seen=new Set<number>();
  private standard=new Set<number>();
  private restored=0;
  private normalized=0;
  private marker=false;
  private duration=0;
  private failed=false;
  private cut=false;
  private invalid=false;
  private validation?:ValidationFailure;
  private recognized=false;
  private finished=false;
  private timed=false;
  constructor(private parser:Parser='openai') {}

  private scan(index:number,side:string,fragment:unknown) {
    if(typeof fragment!=='string' || !fragment) return;
    const key=side+index;
    const text=(this.tails.get(key)??'')+fragment;
    if(this.tails.size<64 || this.tails.has(key)) this.tails.set(key,text.slice(-256));
    return identify(text);
  }

  normalize(frame:JsonObject,stream:boolean,run:()=>JsonObject) {
    const field=stream?'delta':'message';
    if(Array.isArray(frame.choices)) for(const choice of frame.choices){
      const item=choice?.[field];
      if(!item)continue;
      const id=choice.index??0;
      if(Array.isArray(item.tool_calls)&&item.tool_calls.length)this.standard.add(id);
      const kind=this.scan(id,'in',item.content);
      if(kind)this.seen.add(id);
      if(kind&&kind!=='unknown')this.recognized=true;
      if(choice.finish_reason)this.finished=true;
      if(choice.finish_reason==='length'&&this.seen.has(id))this.cut=true;
    }
    const start=performance.now();
    let result:JsonObject;
    try{result=run();}
    catch(e){
      this.failed=true;
      this.cut ||= incompleteEnvelopes.has(e as object);
      this.validation=validationFailures.get(e as object);
      this.invalid=!!this.validation||parameterFailures.has(e as object);
      throw e;
    }finally{
      this.duration+=performance.now()-start;
      this.timed=true;
    }
    if(Array.isArray(result.choices))for(const choice of result.choices){
      const item=choice?.[field];
      if(!item)continue;
      const id=choice.index??0;
      this.normalized+=normalizedCalls.get(choice)??0;
      if(this.scan(id,'out',item.content))this.marker=true;
      if(this.seen.has(id)&&!this.standard.has(id)&&Array.isArray(item.tool_calls))
        this.restored+=item.tool_calls.length;
    }
    return result;
  }

  summary(completed:boolean) {
    const attempted=nativeParser(this.parser)&&this.seen.size>0;
    const success=completed&&!this.failed&&this.restored>0;
    const truncated=attempted&&!success&&(this.cut||(!completed&&!this.finished&&!this.failed));
    const unknown=this.seen.size>0&&!this.recognized&&!success&&!this.invalid&&!truncated;
    return {parser:this.parser,attempted,success:attempted&&success,calls:success?this.restored:0,
      ...(this.normalized?{normalizedCalls:this.normalized}:{}),
      unknown,invalid:this.invalid,truncated,...(this.validation?{validation:this.validation}:{}),
      leaked:this.marker,ms:this.timed?Number(this.duration.toFixed(4)):null};
  }
}

export function protocolSummary(rows:JsonObject[]) {
  const groups=new Map<string,JsonObject[]>();
  for(const row of rows){
    if(!isObject(row.protocolStats)||typeof row.model!=='string')continue;
    const alias=typeof row.routedModel==='string'?row.routedModel:row.model;
    const group=groups.get(alias)??[];
    group.push(row.protocolStats);groups.set(alias,group);
  }
  return Array.from(groups,([model,group])=>{
    const count=(key:string)=>group.filter(r=>r[key]===true).length;
    const attempts=count('attempted'),success=count('success');
    const times=group.flatMap(r=>r.attempted&&typeof r.ms==='number'?[r.ms]:[]).sort((a,b)=>a-b);
    const shadows=group.filter(r=>r.shadow!==undefined);
    return {model,shadow:shadows.length,different:shadows.filter(r=>r.shadow==='different').length,
      rejected:shadows.filter(r=>r.shadow==='rejected').length,incomplete:shadows.filter(r=>r.shadow==='incomplete').length,
      requests:group.length,attempts,success,calls:group.reduce((n,r)=>n+Number(r.calls),0),
      rate:attempts?Number((100*success/attempts).toFixed(2)):null,unknown:count('unknown'),invalid:count('invalid'),
      truncated:count('truncated'),leaked:count('leaked'),p95:times[Math.ceil(times.length*.95)-1]??null};
  });
}
