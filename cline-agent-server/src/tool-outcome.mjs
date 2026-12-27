// Native executors can return structured failure feedback without throwing.
export function toolFailed(event){
 const outputs=Array.isArray(event.output)?event.output:[event.output];
 return Boolean(event.error)||outputs.some(value=>value&&typeof value==='object'&&(value.success===false||value.isError===true||Boolean(value.error)));
}


export function openCodePythonResult(output) {
 if (typeof output !== 'string' || output.length > 768 * 1024) return;
 try {
  const value = JSON.parse(output);
  if (typeof value?.stdout === 'string' && typeof value.stderr === 'string'
      && (Number.isInteger(value.exitCode) || value.exitCode === null)) return value;
 } catch { /* Native tool errors can also arrive as plain text. */ }
}

export function openCodeToolFailure(event, { python, shell, output, process }) {
 const error = event.data.error;
 const message = typeof error === 'string' ? error : error?.message;
 const nativeMessage = typeof message === 'string' && message.trim() ? message : undefined;
 // Per-call OpenCode metadata takes precedence over the native content trailer.
 // A shared task receipt can be stale when child sessions finish out of order.
 const metadata=event.data.metadata;
 const last=Array.isArray(event.data.content)?event.data.content.at(-1):undefined;
 const trailer=shell&&last?.type==='text'&&last.text?.match?.(/^Exit code: (\d{1,3})$/);
 const nativeExit=event.data.exitCode??metadata?.exitCode??metadata?.exit??metadata?.metadata?.exit;
 const exitCode=process?.exitCode??nativeExit??(trailer?Number(trailer[1]):undefined);
 const unknown=shell&&exitCode!==0&&output?.includes?.('OCI Shell status unknown.');
 const signal = process?.signal ?? event.data.signal ?? event.data.metadata?.signal;
 if (event.type !== 'session.tool.failed' && !unknown && process?.status !== 'FAILED'
     && !(Number.isInteger(exitCode) && exitCode !== 0) && !signal) return;
 const summary = process?.error || (unknown
  ? 'OCI Shell execution channel is unavailable' : nativeMessage)
  || (Number.isInteger(exitCode) && exitCode !== 0 ? 'Process exited with code ' + exitCode
   : (python ? 'Python' : shell ? 'Shell' : 'Tool') + ' execution failed');
 return {
  error: summary,
  ...(Number.isInteger(exitCode) ? { exitCode } : {}),
  ...(typeof signal === 'string' && /^SIG[A-Z0-9]+$/.test(signal) ? { signal } : {}),
  stderr: process?.stderr || (!process ? output : undefined),
 };
}

// Preserve a parseable failure envelope in the audit event. Never trim serialized
// JSON mid-field or alter the native tool response that OpenCode receives.
export function auditToolError(raw,redact) {
  const safe=redact(raw);
  if(typeof safe!=='string')return;
  let source;
  try{source=JSON.parse(raw);}catch{return safe.slice(0,2048);}
  if(!source||typeof source!=='object')return safe.slice(0,2048);
  if(safe.length<=2048){
    try{JSON.parse(safe);return safe;}catch{/* redaction may have removed JSON quotes */}
  }
  const nested=source.error;
  const take=(...values)=>values.find(v=>typeof v==='string'&&v.trim());
  const code=take(nested?.errorCode,nested?.code,source.errorCode,source.code);
  const status=take(source.status);
  const detail=redact(take(nested?.detail,nested?.message,source.detail,source.message,source.errorMessage,nested));
  const out={truncated:true};
  if(code)out.code=redact(code.slice(0,128));
  if(status)out.status=redact(status.slice(0,64));
  if(detail)out.detail=detail.slice(0,1600);
  while(JSON.stringify(out).length>2048 && out.detail)out.detail=out.detail.slice(0,Math.floor(out.detail.length*0.8));
  return JSON.stringify(out);
}

// Transport completion alone cannot prove a calculation or an upstream dispatch.
import {failureEvidence} from './receipt-evidence.mjs';
export function executionFacts(tool,output,failure){
 const raw=failure?.error??output;
 let value;
 if(typeof raw==='string'&&raw.length<=768*1024){
  try{value=JSON.parse(raw);}catch{}
 }
 const code=value?.errorCode??value?.code;
 const state=value?.status;
 const observed={...failureEvidence(raw),receiptState:failure?'ERROR':'RECEIVED'};
 if(typeof code==='string'&&/^[A-Z][A-Z0-9_]{1,63}$/.test(code))observed.errorCode=code;
 if(state==='BUDGET_EXHAUSTED'||code==='TASK_EXPLORATION_EXHAUSTED'||code==='TASK_SEARCH_QUOTA'||state==='TASK_SEARCH_QUOTA')observed.executionState='BUDGET_EXHAUSTED';
 else if(code==='RUNTIME_TOOL_OUTCOME_UNKNOWN'||['OUTCOME_UNKNOWN','QUERY_OUTCOME_UNKNOWN','IN_PROGRESS_OR_UNKNOWN','UNKNOWN'].includes(state))observed.executionState='UNKNOWN';
 else if(state==='SKIPPED'||value?.reused===true)observed.executionState='SKIPPED';
 else if(value?.executed===false)observed.executionState='NOT_EXECUTED';
 else if(failure||['FAILED','ERROR','ACCESS_DENIED'].includes(state))observed.executionState='FAILED';
 else if(state==='SUCCEEDED'||value?.exitCode===0||value?._runtimeTrace?.state==='RETURNED'||
   value?._runtimeTrace?.state==='EMPTY_PAGE'||tool==='todowrite')observed.executionState='SUCCEEDED';
 else observed.executionState='UNVERIFIED';
 if(tool==='runtime_python_analysis_query'){
  if(Number.isSafeInteger(value?.rows)&&value.rows>=0)observed.rowCount=value.rows;
  if(/^r_[a-f0-9]{20}$/.test(value?.resultTable))observed.resultTable=value.resultTable;
 }
 return observed;
}

// The reference points to the last successful native Todo update, never a shadow plan.
export function reviewSteps(){
 const latest=new Map();
 return {
  start(session,invocation,input){
   invocation.plan=latest.get(session);
   if(invocation.name==='todowrite'&&Array.isArray(input?.todos))
    invocation.active=input.todos.flatMap((t,i)=>t?.status==='in_progress'?[i]:[]);
   return invocation.plan??{};
  },
  finish(session,id,invocation,failure){
   if(!failure&&invocation.name==='todowrite'&&invocation.active){
    if(latest.size>=128&&!latest.has(session))latest.delete(latest.keys().next().value);
    latest.set(session,{todoCallId:id,activeItems:invocation.active});
   }
   return invocation.plan??{};
  }
 };
}
