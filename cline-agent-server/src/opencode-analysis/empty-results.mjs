import {readResourceWindow} from './resource-receipts.mjs';
// The broker checks the actual outgoing transcript, independently of the SSE
// observer. Only adjacent, single-call, text-free turns can form a streak.
const marker = '\n[runtime.empty-execution.v1] ';
const maxEmptyTurns = 12;
const empty = value => typeof value === 'string' && value.length <= 4096 &&
  (/^\s*\[\s*\]\s*$/.test(value) || value.startsWith('[]'+marker));

export function emptyExecutionBudget() {
  const boundaries = new WeakMap();
  return {
    diagnostics(messages) {
      const ids=messages.slice(-2*maxEmptyTurns).filter(m=>m.role==='tool').map(m=>m.tool_call_id);
      return {wrapper:'execute',output:'EMPTY_ARRAY',resourceDispatch:'NOT_OBSERVED',
        consecutiveTurns:ids.length,firstCallId:ids[0],lastCallId:ids.at(-1)};
    },
    dispatched(worker) {
      // Skip the next completed round, even if its wrapper projects away data.
      boundaries.set(worker, null);
    },
    exhausted(worker, messages) {
      if (!Array.isArray(messages)) return false;
      const latest = messages.at(-1);
      const lastId = latest?.role === 'tool' ? latest.tool_call_id : undefined;
      if (boundaries.get(worker) === null) {
        if (lastId) boundaries.set(worker, lastId);
        return false;
      }
      const ids = new Set();
      for (let i = messages.length - 1; i > 0; i -= 2) {
        const result = messages[i], assistant = messages[i-1];
        const id = result?.tool_call_id;
        if (result?.role !== 'tool' || !empty(result.content) || typeof id !== 'string' ||
            !id || ids.has(id) || id === boundaries.get(worker) ||
            assistant?.role !== 'assistant' || assistant.content?.length ||
            assistant.tool_calls?.length !== 1) break;
        const call = assistant.tool_calls[0];
        if (call?.id !== id || call.function?.name !== 'execute') break;
        ids.add(id);
        if (ids.size >= maxEmptyTurns) return true;
      }
      return false;
    }
  };
}

// A script may catch an exception and return a successful native envelope.
// Treat its text as a report only, never as authority or proof of denial.
function reportsError(text){
  if(typeof text!=='string'||text.length>8192)return false;
  if(text.startsWith('Error: '))return true;
  try{
    const value=JSON.parse(text.startsWith('Logs:\n')?text.slice(6):text);
    return typeof value?.error==='string'&&value.error.length>0;
  }catch{return false;}
}

// Report the scoped resource grant, never source, raw arguments or credentials.
// The original empty array stays visible. No model instructions or tool choices.
export function emptyExecutionFeedback(binding,read=readResourceWindow) {
  const counts = new Map();
  function observe({sessionID, tool, result, status}, projected=false) {
    if (!sessionID) return;
    const part = result?.content?.[0];
    if (tool !== 'execute' || status !== 'completed' || result?.isError ||
        result?.content?.length !== 1 || part?.type !== 'text' || part.text !== '[]') {
      counts.delete(sessionID);
      if(!projected&&tool==='execute'&&part?.type==='text'&&typeof part.text==='string'&&
          (result.isError||status==='failed'||reportsError(part.text))){
        const grant=binding();
        if(grant?.id!==sessionID||!grant.resources?.length)return;
        const listed=read()?.catalog?.map(t=>t.name).filter(name=>grant.resources.includes(name));
        const detail={scope:'session_window',resourceReceipt:'NOT_OBSERVED',
          wrapperOutput:result.isError||status==='failed'?'EXECUTION_ERROR':'REPORTED_ERROR',
          deniedNative:grant.deniedNative,namespace:'runtime_resources',listed,
          catalogState:listed?'OBSERVED':'UNCONFIRMED',
          directTools:grant.directAlias===false?undefined:listed?.map(name=>'runtime_direct_'+name)};
        part.text+='\n[runtime.resource-availability.v1] '+JSON.stringify(detail);
      }
      return;
    }
    const previous = counts.get(sessionID);
    // Parallel calls share a model turn. Never accumulate a batch as a loop.
    if (previous?.seen) {
      previous.count = 0;
      return;
    }
    const count = (previous?.count ?? 0) + 1;
    if (counts.size >= 256 && !counts.has(sessionID)) counts.delete(counts.keys().next().value);
    counts.set(sessionID,{count,seen:true});
    const grant = binding();
    const grantedResources = grant?.id === sessionID ? grant.resources : undefined;
    if (count < 3 && !grantedResources?.length) return;
    // Actual MCP inventory, distinct from the configured Java grant.
    const catalog=grantedResources && read()?.catalog?.filter(t=>grantedResources.includes(t.name));
    const listed=catalog?.map(t=>t.name);
    const directTools=grant?.directAlias===false?undefined:(listed??grantedResources)?.map(name=>'runtime_direct_'+name);
    const signatures=catalog && JSON.stringify(catalog).length<2200?catalog:undefined;
    const summary={consecutiveEmptyResults:count,wrapperOutput:'EMPTY_ARRAY',resourceReceipt:'NOT_OBSERVED',
      namespace:'runtime_resources',grantedResources,directTools};
    const detail={...summary,deniedNative:grant?.id===sessionID?grant.deniedNative:undefined,listed,catalogState:listed?'OBSERVED':'UNCONFIRMED',signatures:count===1?signatures:undefined};
    const line=JSON.stringify(detail);
    part.text+=marker+(line.length<4000?line:JSON.stringify(summary));
  }
  observe.request = ({sessionID,kind}) => {
    const previous = counts.get(sessionID);
    if (!previous) return;
    if (kind === 'compaction' || !previous.seen) counts.delete(sessionID);
    else previous.seen = false;
  };
  return observe;
}
