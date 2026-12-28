// Use native outcomes, not assistant prose, to track report corrections.
// Only hashes survive here. Native tools and the transcript stay untouched.
import {createHash} from 'node:crypto';

const report='runtime_python_frontend_generate_report';
const states=new WeakMap();
const nameOf=t=>t?.function?.name??t?.name;
const digest=s=>createHash('sha256').update(s).digest('hex');
const maxRepairs=3;

function signature(input){
  if(!input || typeof input!=='object' || Array.isArray(input))return;
  // Renaming a failed report or changing JSON key order is not a correction.
  const {fileName,...spec}=input;
  for(const key of ['sections','changes']){
    if(typeof spec[key]==='string')try{spec[key]=JSON.parse(spec[key]);}catch{}
  }
  return digest(JSON.stringify(spec,(_,value)=>value && typeof value==='object' && !Array.isArray(value)
    ?Object.fromEntries(Object.keys(value).sort().map(k=>[k,value[k]])):value));
}

function repairable(p){
  if(!p.error||['UNKNOWN','OUTCOME_UNKNOWN','BUDGET_EXHAUSTED'].includes(p.executionState))return false;
  let issue;
  try{issue=JSON.parse(p.error);}catch{}
  if(issue?.retryable===false||issue?.retryableInScope===false)return false;
  const code=String(issue?.code??issue?.errorCode??p.errorCode??'');
  if(/DENIED|FORBIDDEN|UNAUTHORIZED|QUOTA|BUDGET|EXHAUSTED|UNKNOWN|TIMEOUT|CANCEL|STOPPED|PERMISSION/i.test(code))return false;
  const reason=String(issue?.error?.message??issue?.error??p.error).split(/Arguments provided:/i)[0];
  if(/permission denied|not authorized|timed? out|outcome unknown|quota exhausted/i.test(reason))return false;
  return /INVALID|SCHEMA|BINDING|VALIDATION|INPUT_INCOMPLETE/i.test(code) ||
    /invalid arguments|output token limit|missing key|section|tableRef|unknown metric|field|chart|report spec|expected array/i.test(reason) ||
    !!(issue?.bindingIssues||issue?.recovery||issue?.issues);
}

function observe(state,event){
  const p=event.payload;
  if(p?.toolName!==report||!p.toolCallId)return;
  const id=JSON.stringify([p.nativeSessionId,p.toolCallId]);
  if(state.seen.has(id))return;
  if(event.eventType==='tool.started'){
    try{state.pending.set(id,signature(p.input));}
    catch{state.pending.set(id,undefined);} // Deep invalid input must not break the model request.
    return;
  }
  if(!['tool.completed','tool.failed'].includes(event.eventType))return;
  state.seen.add(id);
  const key=state.pending.get(id);
  state.pending.delete(id);
  const scope=p.nativeSessionId??state.session;
  if(event.eventType==='tool.completed'||!repairable(p)){
    state.cycles.delete(scope);
    return;
  }
  const cycle=state.cycles.get(scope)??{inputs:new Set(),attempts:0};
  cycle.duplicate=!!key&&cycle.inputs.has(key);
  if(key)cycle.inputs.add(key);
  if(!cycle.duplicate && (key||cycle.attempts===0))cycle.attempts++;
  cycle.eventId=event.eventId;
  cycle.call=p.toolCallId;
  state.cycles.set(scope,cycle);
}

export function applyReportFallback(record,journal,body,notify){
  if(!record.nativeSessionId||!Array.isArray(body.tools)||!body.tools.some(t=>nameOf(t)===report))return false;
  const choice=body.tool_choice;
  const allowed=choice?.allowed_tools?.tools??(choice?.type==='allowed_tools'?choice.tools:undefined);
  if(Array.isArray(allowed)&&!allowed.some(t=>nameOf(t)===report))return false;
  if(choice==='none'||(nameOf(choice)&&nameOf(choice)!==report))return false;
  let state=states.get(record);
  if(state?.session!==record.nativeSessionId){
    state={session:record.nativeSessionId,cursor:'0',seen:new Set(),pending:new Map(),cycles:new Map()};
    states.set(record,state);
  }
  for(const e of journal.readAfter(state.cursor)){
    if(e.sessionId===state.session)observe(state,e);
    state.cursor=e.eventId;
  }
  if(!state.cycles.size)return false;
  // Only advise on a failure actually present in this request, never a sibling's.
  const messages=Array.isArray(body.messages)?body.messages:body.input;
  if(!Array.isArray(messages))return false;
  let cycle;
  for(let i=messages.length-1;i>=0;i--){
    const m=messages[i];
    if(m.role==='user')break;
    const id=m.role==='tool'?m.tool_call_id:m.type==='function_call_output'?m.call_id:null;
    if(!id)continue;
    cycle=[...state.cycles.values()].find(c=>c.call===id);
    if(cycle)break;
  }
  if(!cycle)return false;
  const used=Math.min(maxRepairs,cycle.attempts-1);
  const hint=used<maxRepairs?
    'Report SDK repair '+(used+1)+'/3. '+(cycle.duplicate?'Unchanged input did not count. ':'')+
    'Correct the reported issue and retry '+report+' before switching methods. Keep verified resultTable bindings. Use native arrays for sections. For a saved revision, patch base + changes. Do not replay unchanged inputs.':
    'Three corrected report submissions failed. Reuse verified results with the Analysis SDK Report API where available. Inspect existing output before delivery. Do not repeat failed inputs.';
  if(Array.isArray(body.messages)){
    const at=messages.findIndex(m=>!['system','developer'].includes(m.role));
    if(at<0)return false;
    body.messages=[...messages.slice(0,at),{role:'system',content:hint},...messages.slice(at)];
  }else body.instructions=[body.instructions,hint].filter(Boolean).join('\n');
  if(cycle.logged!==cycle.eventId){
    notify({toolName:report,triggerEventId:cycle.eventId,repairsUsed:used,remaining:maxRepairs-used,
      unchanged:cycle.duplicate,action:used<maxRepairs?'repair_report':'sdk_delivery'});
    cycle.logged=cycle.eventId;
  }
  return true;
}
