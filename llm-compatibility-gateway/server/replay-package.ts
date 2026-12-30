import {validationRules,argumentTypes} from '../protocol/legacy-tools.js';
import {z} from 'zod';
import {identify,nativeParser} from './protocol-observation.js';
import {declaration,replayField,sample} from './field-replay.js';
import {protocolSchema} from '../protocol/compat-schema.js';
import {unpack} from './replay-zip.js';
import {createRequire} from 'node:module';

const ref=z.string().regex(/^[a-f0-9]{32}$/);
const call=z.object({id:ref.optional(),name:z.string().regex(/^t\d{1,3}$/).optional(),args:z.string().max(65536).optional()}).strict();
export const requestView=z.object({
  stream:z.boolean(),numbers:z.array(z.object({key:z.enum(['temperature','top_p','max_tokens','max_completion_tokens','n','top_k']),value:z.number().finite()}).strict()),
  messages:z.array(z.object({role:z.enum(['assistant','user','tool','developer','system','function','other']),
    content:z.enum(['masked','parts','empty']),resultOf:ref.optional(),calls:z.array(call).max(128).optional()}).strict()).max(4096),
  tools:z.array(declaration).max(128),limited:z.boolean(),
  choice:z.enum(['auto','none','required','specific']).optional(),parallel:z.boolean().optional()
}).strict();
export const compactProtocol=protocolSchema.pick({tools:true,reasoning:true,allowToolText:true});
export const parserName=protocolSchema.shape.tools;
const side=z.object({parts:z.array(z.object({index:z.number().int().nonnegative(),data:sample}).strict()).max(16),
  events:z.array(z.enum(['data','usage','done','error','invalid','metadata'])).max(8192),
  ms:z.array(z.number().int().nonnegative()).max(8192).optional(),
  links:z.array(ref).max(4096),limited:z.boolean(),fallback:z.string().max(65536).optional()}).strict();
export const record=z.object({
  id:z.string().uuid(),model:ref,session:ref.optional(),task:ref.optional(),attempt:ref.optional(),principal:ref.optional(),client:ref,requestId:ref.optional(),
  time:z.number().int().nonnegative(),revision:z.number().int().nonnegative(),
  status:z.number().int().min(100).max(599),upstreamStatus:z.number().int().min(100).max(599).optional(),
  normalizedCalls:z.number().int().positive().safe().optional(),
  validation:z.object({ordinal:z.number().int().positive().safe().optional(),rule:z.string().refine(v=>validationRules.includes(v)),
    expected:z.enum(argumentTypes).optional(),received:z.enum(argumentTypes).optional()}).strict().optional(),
  finding:z.enum(['parameters','truncated','unknown','marker']).optional(),
  fragmentsExpired:z.boolean().optional(),
  diagnostic:z.object({elapsedMs:z.number().nonnegative(),firstTokenMs:z.number().nonnegative().optional(),
    requestBytes:z.number().nonnegative().optional(),upstreamHeadersMs:z.number().nonnegative().optional()}).strict().optional(),
  outcome:z.enum(['normal','error']),error:z.enum(['http','protocol','cancelled','other']).optional(),
  protocol:compactProtocol,inbound:requestView,forwarded:requestView.optional(),upstream:side,gateway:side
}).strict();
export type RecordView=z.infer<typeof record>;
export const manifest=z.object({format:z.literal('gateway-replay-v2'),scope:z.enum(['selection','filter','session','task']),
  records:z.array(record).min(1).max(2000)}).strict();

export function diagnoseRecord(row:RecordView,override?:z.infer<typeof parserName>){
  const {upstream,gateway}=row;
  const results=upstream.parts.map(({index,data})=>{
    const text=data.frames.map(f=>f.text).join('');
    const tagged=text.includes('<think>');
    const prefilled=(override==='field-auto'||override==='adaptive')&&!tagged&&text.includes('</think>');
    const native=identify(text.replace(/^\s*<think>[\s\S]*?<\/think>/,''));
    const standard=data.frames.some(f=>f.calls?.length);
    const detected=standard?(native?'mixed':'openai'):native??'unobserved';
    const reason=data.frames.find(f=>f.reason)?.reason;
    const reasoning:import('../protocol/compat-schema.js').Protocol['reasoning']=prefilled?'prefilled-think':reason==='thinking'?'thinking-field':reason==='reasoning'?'reasoning-field':tagged?'think-tags':undefined;
    const output=gateway.parts.find(p=>p.index===index)?.data;
    const separated=!!output?.frames.some(f=>f.reason==='reasoning_content')&&!/<\/?think>/.test(output.frames.map(f=>f.text).join(''));
    const candidate=detected==='unknown'||detected==='unobserved'||detected==='mixed'?undefined:detected;
    const trial=override??candidate??data.protocol.tools??'openai';
    const complete=data.complete&&!upstream.limited&&(!data.stream||upstream.events.at(-1)==='done')&&!!data.frames.at(-1)?.end;
    const evidence=():import('./field-replay.js').ReplayEvidence=>({arguments:[],valid:true});
    const original=evidence(),alternative=evidence(),observed=evidence();
    const run=(tools:z.infer<typeof parserName>,change=false)=>{
      if(nativeParser(tools)){
        try{createRequire(import.meta.url)(process.cwd()+'/native/gateway.node');}catch{return 'unavailable';}
      }
      return replayField({...data,protocol:{...data.protocol,tools,...(change&&reasoning?{reasoning}:{}),
        ...(change&&(override==='field-auto'||override==='adaptive')?{allowToolText:true}:{})}},change?alternative:original);
    };
    const current=run(data.protocol.tools);
    const tested=run(trial,true);
    const actual=output?replayField({...output,protocol:{tools:'openai'}},observed):'no-output';
    const shapesMatch=JSON.stringify(original.arguments)===JSON.stringify(observed.arguments);
    const comparable=complete&&!!output?.complete&&!gateway.limited&&!row.inbound.limited&&!row.forwarded?.limited&&
      row.outcome==='normal'&&![current,actual].some(v=>['unavailable','incomplete','no-output'].includes(v));
    const same=comparable?original.valid&&observed.valid&&shapesMatch&&current===actual:null;
    const eligible=complete&&alternative.valid&&row.outcome==='normal'&&!gateway.limited&&!row.inbound.limited&&!row.forwarded?.limited&&detected!=='mixed'&&
      ['stop','tool_calls'].includes(data.frames.at(-1)?.end??'')&&tested.startsWith('calls/');
    return {index,detected,reasoning:separated?'separated':tagged||reason?'unseparated':'unobserved',
      prefilled,complete,current,trial,tested,actual,replayValidation:original.validation,trialValidation:alternative.validation,rejection:original.rejection,trialRejection:alternative.rejection,matches:same,argumentShapeMatches:shapesMatch,trialArgumentsValid:alternative.valid,
      suggested:eligible&&!prefilled&&candidate===trial?{tools:trial,...(reasoning?{reasoning}:{})}:undefined};
  });
  return {id:row.id,status:row.status,upstreamStatus:row.upstreamStatus,normalizedCalls:row.normalizedCalls,validation:row.validation,fragmentsExpired:row.fragmentsExpired,issue:row.finding??row.error,limited:upstream.limited||gateway.limited||row.inbound.limited||!!row.forwarded?.limited,
    sse:row.inbound.stream?(upstream.events.at(-1)==='done'?'done':'missing-done'):'json',results};
}
export function replayPackage(bytes:Buffer,override?:z.infer<typeof parserName>){
  const file=manifest.parse(unpack(bytes));
  const ids=new Set(file.records.map(r=>r.id));
  if(ids.size!==file.records.length)throw Error('duplicate');
  const first=file.records[0];
  for(const row of file.records){
    if(row.client!==first.client||row.principal!==first.principal)throw Error('scope mismatch');
    if(file.scope==='session'&&(!row.session||row.session!==first.session))throw Error('session mismatch');
    if(file.scope==='task'&&(!row.task||row.task!==first.task))throw Error('task mismatch');
  }
  return file.records.map(row=>diagnoseRecord(row,override));
}
