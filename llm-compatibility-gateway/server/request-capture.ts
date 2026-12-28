import {FieldCapture,replayField} from './field-replay.js';
import type {Protocol} from '../protocol/compat-schema.js';
import { isObject, type JsonObject } from '../protocol/rules.js';

const masked = '[已遮蔽]';
const omitted = '[已截断]';
const secretKey = /authorization|api[-_]?key|password|secret|cookie|credential|access_token|refresh_token/i;
const wireEnums: Record<string, readonly string[]> = {
  role: ['system', 'developer', 'user', 'assistant', 'tool', 'function'],
  type: ['text', 'input_text', 'image_url', 'input_image', 'input_audio', 'function', 'json_object', 'json_schema',
    'object', 'array', 'string', 'number', 'integer', 'boolean', 'null', 'enabled', 'disabled'],
  tool_choice: ['auto', 'none', 'required'],
  reasoning_effort: ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max'],
  effort: ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max'],
};
const structuralId = /^[A-Za-z0-9_.:/-]{1,128}$/;
const numericFields = new Set(['max_tokens', 'max_completion_tokens', 'max_output_tokens', 'thinking_budget', 'temperature',
  'top_p', 'top_k', 'min_p', 'n', 'frequency_penalty', 'presence_penalty', 'seed', 'logprobs', 'top_logprobs',
  'minimum', 'maximum', 'minLength', 'maxLength', 'minItems', 'maxItems']);

function preview(body: JsonObject, knownModel: string, secrets: string[]) {
  let nodes = 800;
  let truncated = false;
  function limit() { truncated = true; return omitted; }
  function visit(value: unknown, path: string[], depth: number): unknown {
    if (--nodes < 0 || depth > 12) return limit();
    const key = path.at(-1) ?? '';
    if (secretKey.test(key)) return masked;
    if (['arguments', 'reasoning_content', 'input_audio', 'file_data', 'description', 'default', 'examples',
      'metadata', 'user', 'image_url', 'text', 'tool_call_id'].includes(key)) return masked;
    if (key === 'content' && !Array.isArray(value) && !isObject(value) && value !== null) return masked;
    if (typeof value === 'string') {
      if (path.length === 1 && key === 'model') return value === knownModel ? knownModel : masked;
      if (Object.hasOwn(wireEnums, key) && wireEnums[key].includes(value)) return value;
      if (key === 'name' && path.includes('function') && structuralId.test(value)
           && !secrets.some(secret => secret && value.includes(secret))) return value;
      return masked;
    }
    if (typeof value === 'number' && (!numericFields.has(key) || path.includes('messages'))) return masked;
    if (Array.isArray(value)) {
      const items = value.slice(0, 40).map(item => visit(item, path, depth + 1));
      if (value.length > items.length) items.push(limit());
      return items;
    }
    if (isObject(value)) {
      const fields: [string, unknown][] = [];
      for (const [name, child] of Object.entries(value)) {
        if (fields.length >= 75 || nodes < 1) { fields.push([omitted, limit()]); break; }
        if (!structuralId.test(name) || secrets.some(secret => secret && name.includes(secret))) {
          truncated = true;
          continue;
        }
        fields.push([name, visit(child, [...path, name], depth + 1)]);
      }
      return Object.fromEntries(fields);
    }
    return value;
  }
  const result = visit(body, [], 0);
  return { body: result, truncated };
}

type Preview={owner:string;alias:string;clientId?:string;expiresAt:number;evidence?:JsonObject;fixture?:ReturnType<FieldCapture['finish']>};

export class RequestCapture {
  private current?:Preview;
  private recent:Preview[]=[];
  private timer?:ReturnType<typeof setTimeout>;

  private prune(){
    const now=Date.now();
    if(this.current&&this.current.expiresAt<=now)this.current=undefined;
    this.recent=this.recent.filter(item=>item.expiresAt>now);
    clearTimeout(this.timer);
    const deadline=Math.min(this.current?.expiresAt??Infinity,...this.recent.map(item=>item.expiresAt));
    if(Number.isFinite(deadline))this.timer=setTimeout(()=>this.prune(),Math.max(1,deadline-now)).unref();
  }

  arm(owner:string,alias:string,clientId?:string){
    this.prune();
    const active=this.current??this.recent[0];
    if(active&&active.owner!==owner)return false;
    this.current={owner,alias,clientId,expiresAt:Date.now()+120000};
    this.prune();
    return true;
  }

  status(owner:string,id?:string){
    this.prune();
    const active=this.current??this.recent[0];
    if(active?.owner!==owner)return {state:'idle'};
    const selected=id?this.recent.find(r=>r.evidence?.gatewayRequestId===id):active;
    const rows=this.recent.map(r=>({
      id:r.evidence!.gatewayRequestId,alias:r.alias,clientId:r.evidence!.clientId,
      capturedAt:r.evidence!.capturedAt,expiresAt:r.expiresAt,result:r.evidence!.result,exportable:!!r.fixture
    }));
    return {state:active.evidence?'captured':'armed',alias:active.alias,clientId:active.clientId,
      expiresAt:active.expiresAt,rows,evidence:selected?.evidence,exportable:!!selected?.fixture};
  }

  export(owner:string,id?:string){
    this.prune();
    const item=id?this.recent.find(r=>r.evidence?.gatewayRequestId===id):this.current??this.recent[0];
    if(item?.owner!==owner)return;
    const data=item.fixture;
    if(data)return {data,expected:replayField(data)};
  }

  clear(owner:string){
    if(this.current?.owner===owner)this.current=undefined;
    this.recent=this.recent.filter(r=>r.owner!==owner);
    this.prune();
  }

  claim(alias: string, clientId: string, details: JsonObject, body: JsonObject, secrets: string[]) {
    if (!this.current || this.current.expiresAt <= Date.now() || this.current.evidence || this.current.alias !== alias
        || (this.current.clientId && this.current.clientId !== clientId)) return;
    const evidence: JsonObject = { ...details, capturedAt: new Date().toISOString(), inbound: preview(body, alias, secrets) };
    const item=this.current;
    item.evidence=evidence;
    item.expiresAt=Date.now()+300000;
    this.recent.unshift(item);
    this.recent.length=Math.min(this.recent.length,50);
    this.prune();
    let buffer:FieldCapture|undefined;
    return {
      forwarded: (body: JsonObject, upstreamModel: string, origin: string, path: string, protocol:Protocol={}) => {
        buffer=new FieldCapture(body,protocol);
        evidence.forwarded = { origin, path, ...preview(body, upstreamModel, secrets) };
      },
      frame:(frame:JsonObject,stream:boolean)=>{
        if(this.recent.includes(item))buffer?.add(frame,stream);
        else buffer=undefined;
      },
      finished: (details: JsonObject) => {
        evidence.result=details;
        if(this.recent.includes(item))item.fixture=buffer?.finish(!details.error&&details.status===200);
        buffer=undefined;
      },
    };
  }
}
