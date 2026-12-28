import {createHash} from 'node:crypto';

const digest=x=>createHash('sha256').update(JSON.stringify(x)).digest('hex');
const stringify=x=>typeof x==='string'?x:JSON.stringify(x??'');
const nameOf=t=>t?.function?.name??t?.name;
const bodyOf=m=>Array.isArray(m.content)?m.content.map(p=>p.text??'').join(''):stringify(m.content);

// Match tool-call IDs in the actual outgoing context. Do not group parallel work
// into sequential failures or compare two distinct pages of a result.
export function recentProgress(messages){
  if(!Array.isArray(messages))return;
  let signature,kind,tool,rounds=0;
  for(let i=messages.length-1;i>0&&i>=messages.length-32;i--){
    const answer=messages[i],prior=messages[i-1];
    if(answer.role!=='tool'||prior?.role!=='assistant'||prior.tool_calls?.length!==1)break;
    const call=prior.tool_calls[0],name=nameOf(call);
    if(!/^[a-zA-Z0-9_.-]{1,100}$/.test(name??''))break;
    if(!name||call.id!==answer.tool_call_id||!call.id||name.length>100)break;
    const content=bodyOf(answer);
    let args=call.function?.arguments??call.arguments??{};
    try{if(typeof args==='string')args=JSON.parse(args);}catch{break;}
    let response;
    try{response=JSON.parse(content);}catch{
      // Code Mode wraps typed SDK failures with an Error prefix and may append
      // a separate resource-window diagnostic. Keep snapshot, code and detail.
      if(content.startsWith('Error: {'))try{response=JSON.parse(content.slice(7).split('\n')[0]);}catch{}
    }
    const invalid=!response&&/Invalid arguments for tool|Missing key|tool.input-incomplete|output token limit/i.test(content);
    const rejected=response?.status==='ERROR' && response.errorCode==='INVALID_REQUEST'
      && response.executed===false && response.upstreamDispatched===false;
    const problem=invalid||rejected||response?.status==='FAILED'||!!response?.error;
    const evidence=response?.resultRef?.sha256??response?.report?.sha256;
    const diagnostic=name==='runtime_analysis_diagnose';
    let next=diagnostic?'diagnostic':problem?'error':evidence?'duplicate':'stalled';
    const stable=rejected?[response.errorCode,response.issue,response.detail]:problem&&response?.schemaVersion==='analysis-tool-receipt.v1'&&response.detail?
      [response.inputSnapshotVersion,response.code,response.detail,response.recovery]:content;
    // Trace IDs identify calls, not changes to a page. Do not treat error text
    // from a successful data cell as an execution error.
    const lookup=response?._runtimeTrace;
    const page=lookup && ['items','rows','records','results'].find(k=>Array.isArray(response[k]));
    const identity=page?[lookup.state,response[page],response.nextOffset,response.hasMore]:undefined;
    let batch;
    const marker='\n[runtime.resource-receipts.v1] ';
    if(name==='execute'&&content.includes(marker)){
      try{
        const window=JSON.parse(content.slice(content.lastIndexOf(marker)+marker.length));
        if(!window.omitted && window.receipts?.length && window.receipts.every(x=>x.rawSha256)){
          const prefix=content.slice(0,content.lastIndexOf(marker));
          batch=[prefix,window.receipts.map(x=>[x.tool,x.state,x.rawSha256])];
          // A verified single replay may carry a changing trace ID, sequence or
          // balance. Preserve changed projections and unknown or mixed batches.
          if(window.receipts.length===1 && window.receipts[0].javaState==='SKIPPED'){
            const replay=JSON.parse(prefix), item=window.receipts[0];
            if(replay.status==='SKIPPED' && replay.upstreamDispatched===false &&
               replay.original?.traceId===item.traceId && replay.original?.rawSha256===item.rawSha256 &&
               replay.original?.tool===item.tool && replay.action==='REUSE_RESULT'){
              next='duplicate';
              batch=[item.tool,item.rawSha256,replay.verifiedSample,replay.nextOffset];
            }
          }
        }
      }catch{} // Cannot establish identical evidence on incomplete windows.
    }
    const key=digest([name,args,next,evidence??batch??identity??stable]);
    if(signature&&signature!==key)break;
    signature=key;kind=next;tool=name;rounds++;i--;
  }
  if(rounds>=2)return {kind,tool,rounds,signature,newEvidence:false};
}

export function applyAdvice(body,observation,action){
  // Use only the registered schema. Never copy model-generated values into a system message.
  if(observation.kind==='error' && ['REPAIR_CODE','CHANGE_STRATEGY'].includes(action)){
    const last=body.messages.at(-1),call=body.messages.at(-2)?.tool_calls?.[0];
    if(last?.role==='tool' && call?.id && call.id===last.tool_call_id && nameOf(call)===observation.tool &&
       /Invalid arguments for tool|Missing key/.test(bodyOf(last))){
      const schema=body.tools?.find?.(t=>nameOf(t)===observation.tool)?.function?.parameters;
      let args=call.function?.arguments;
      try{if(typeof args==='string')args=JSON.parse(args);}catch{args=null;}
      if(args && typeof args==='object' && !Array.isArray(args) && Array.isArray(schema?.required)){
        const missing=schema.required.filter(k=>typeof k==='string' && /^[a-zA-Z_][a-zA-Z_0-9]{0,63}$/.test(k) && !Object.hasOwn(args,k)).slice(0,12);
        if(missing.length){
          const at=body.messages.findIndex(m=>!['system','developer'].includes(m.role));
          body.messages.splice(at<0?0:at,0,{role:'system',content:
            'Execution review: '+observation.tool+' failed argument validation. Missing required keys: '+missing.join(', ')+
            '. The rejected input produced no result. Check the last successful step and actual saved state. If prior output was truncated, reuse completed work and attempt a smaller valid change or another approach. If blocked, deliver verified findings and disclose what remains.'});
          return true;
        }
      }
    }
  }
  if(action==='REPAIR_CODE'&&observation.kind==='error'){
  const at=body.messages.findIndex(m=>!['system','developer'].includes(m.role));
  body.messages.splice(at<0?0:at,0,{role:'system',content:
   'Execution review: '+observation.tool+' returned the same error for unchanged arguments in '+observation.rounds+
   ' consecutive rounds. Compare the last submitted input with the actual error and current schema. Check what changed before another attempt. A transport receipt alone does not prove execution.'});
  return true;
 }
 if(!['REUSE_RESULT','CHANGE_STRATEGY'].includes(action))return false;
  // Only reference a table from the latest matched SDK receipt. Never promote
  // user text, SQL or arbitrary file paths into the instruction.
  if(action==='REUSE_RESULT' && observation.tool==='runtime_python_analysis_query' &&
     observation.kind==='duplicate' && observation.rounds>=2){
    const last=body.messages.at(-1),call=body.messages.at(-2)?.tool_calls?.[0];
    let result;
    try{result=JSON.parse(bodyOf(last));}catch{}
    const ref=result?.resultTable;
    if(last?.role==='tool' && call?.id && call.id===last.tool_call_id && nameOf(call)===observation.tool &&
       typeof ref==='string' && /^r_[a-f0-9]{20}$/.test(ref) &&
       typeof result.resultRef?.sha256==='string' && /^[a-f0-9]{64}$/.test(result.resultRef.sha256) &&
       !result.error && result.projectionCheck?.state!=='MISMATCH' && !result.sampleScope &&
       (result.status==='SUCCEEDED'||(result.status==='SKIPPED' && result.computation==='reused' &&
         result.analysisItem?.reason==='UNCHANGED_RESULT' && result.analysisItem.evidence?.resultTable===ref &&
         result.analysisItem.evidence.resultRef?.sha256===result.resultRef.sha256))){
      const available=name=>body.tools?.some(t=>nameOf(t)===name);
      const at=body.messages.findIndex(m=>!['system','developer'].includes(m.role));
      body.messages.splice(at<0?0:at,0,{role:'system',content:
        'SQL review: '+observation.rounds+' matching calls returned unchanged evidence. Reuse '+ref+'. '+
        (available('runtime_python_files')&&result.resultRef.path?'For clipped rows use runtime_python_files with name=resultRef.path, startRow and rowCount. ':'')+
        (available('runtime_python_frontend_generate_report')?'For a report bind tableRef to '+ref+'. ':'')+
        'Check the next open goal. If a comparison is missing, identify the missing input or change the calculation before querying again.'});
      return true;
    }
  }
  if(observation.reason==='REPEATED_VERIFIED_REUSE'){
    const at=body.messages.findIndex(m=>!['system','developer'].includes(m.role));
    body.messages.splice(at<0?0:at,0,{role:'system',content:
      'The recent sequence revisits verified results without new upstream data. Use the original trace IDs and verified pages if rows are missing. Check remaining objectives against existing evidence, then address distinct gaps or deliver with limitations.'});
    return true;
  }
  const text=(observation.reason==='REPEATED_RESULT_SET'?
    'These operations return references, not the underlying values. Inspect registered results through the Analysis SDK if needed, or use existing verified values and finish. Repeated references: '+observation.references.join(', ')+'. ':'')+
    (observation.reason==='UNCHANGED_EMPTY_PAGES'?
    'Repeated empty pages for the same scope across turns. Date changes alone do not establish coverage. Check the requested period, source availability and existing evidence. Do not extrapolate outside the requested period. Skip this unsupported comparison if needed. ':'')+
    'Runtime observation: '+observation.rounds+' unchanged '+observation.tool+
    ' results. '+action+'. Do not repeat that unchanged request. If the resource response disagrees with your projection, inspect runtime_analysis_diagnose using its traceId. Keep verified results, continue independent items. If blocked, deliver available evidence and list unresolved items, reasons and needed inputs in your reply. Technical errors are not missing business rules.';
  const at=body.messages.findIndex(m=>!['system','developer'].includes(m.role));
  body.messages.splice(at<0?0:at,0,{role:'system',content:text});
  return true;
}

// Preserve the upstream object and add a task-scoped lookup, never content from
// other pages. The Java asset digest always refers to the unmodified original.
export function includeLookup(result,trace){
  const part=result?.content?.[0];
  if(!trace?.traceId||typeof part?.text!=='string'||result.content.length!==1)return;
  try{
    const data=JSON.parse(part.text);
    if(!data||typeof data!=='object'||Array.isArray(data)||Object.hasOwn(data,'_runtimeTrace'))return;
    const lookup={traceId:trace.traceId,state:trace.state,parsedRows:trace.parsedRows};
    // Avoid reserializing original currency decimals and large identifiers.
    const end=part.text.lastIndexOf('}');
    part.text=part.text.slice(0,end)+(Object.keys(data).length?',':'')+
      '"_runtimeTrace":'+JSON.stringify(lookup)+part.text.slice(end);
  }catch{} // Plain text is not recoded.
}


// Session-local metadata only. Distinct input pages and changed observations
// never count as repeats. Expiry allows an independent freshness check.
export function resourceHistory(){
  const seen=new Map();
  const key=rpc=>digest([rpc.params.name,rpc.params.arguments??{}]);
  return {
    observe(rpc,trace){
      if(!trace?.traceId||!trace?.rawSha256||!['RETURNED','EMPTY_PAGE'].includes(trace.state))return;
      const id=key(rpc),prior=seen.get(id),now=Date.now();
      const same=prior&&prior.sha===trace.rawSha256&&prior.until>now;
      if(seen.size>=128&&!seen.has(id))seen.delete(seen.keys().next().value);
      seen.set(id,{traceId:trace.traceId,sha:trace.rawSha256,rounds:same?prior.rounds+1:1,
        until:same?prior.until:now+120000});
    },
    candidate(rpc){
      const item=seen.get(key(rpc));
      if(item?.rounds>=2 && item.until>Date.now())return item;
    },
    invalidate(rpc){seen.delete(key(rpc));}
  };
}

// Count completed model rounds, not requests in a parallel batch. Ignore
// pagination and reset on new evidence, changed target or an unrelated turn.
export function emptyScope(){
  let pending=[],last;
  return {
    observe(rpc,trace){
      if(pending.length>=32)return;
      const args=rpc.params.arguments??{};
      const dimensions=Object.entries(args).sort(([a],[b])=>a.localeCompare(b));
      if(trace.state!=='EMPTY_PAGE'||trace.parsedRows!==0||!trace.rawSha256||
          dimensions.some(([k])=>/offset|limit|page|cursor|continuation|skip|after|before/i.test(k))){
        pending.push(null);return;
      }
      const stable=dimensions.filter(([,x])=>typeof x!=='string'||!/^\d{4}[-/]?\d{2}[-/]?\d{2}(?:T.*)?$/.test(x));
      if(!stable.length){pending.push(null);return;}
      pending.push({tool:trace.tool,key:digest([trace.tool,stable,dimensions.map(([n])=>n),trace.rawSha256])});
    },
    next(){
      const batch=pending;pending=[];
      const first=batch[0];
      if(!first||!batch.every(x=>x?.key===first.key)){last=undefined;return;}
      last={...first,rounds:last?.key===first.key?last.rounds+1:1};
      if(last.rounds>=2)return {kind:'stalled',tool:last.tool,rounds:last.rounds,
        signature:last.key,newEvidence:false,reason:'UNCHANGED_EMPTY_PAGES'};
    }
  };
}

// A cycle can permute tools. Only count the suffix where *every* completed
// input/output pair already occurred since the last boundary.
export function repeatedEvidence(turns){
  const known=new Set();
  let rounds=0;
  for(const {tool,args,evidence} of turns){
    const key=digest([tool,args,evidence]);
    rounds=known.has(key)?rounds+1:0;
    known.add(key);
  }
  return rounds;
}

export function resultCycle(messages){
  if(!Array.isArray(messages))return;
  const turns=[],refs=new Set(),verified=new Map();
  for(let i=messages.length-1;i>0&&turns.length<32;i-=2){
    const answer=messages[i],prior=messages[i-1];
    if(answer?.role!=='tool'||prior?.role!=='assistant'||prior.tool_calls?.length!==1)break;
    const call=prior.tool_calls[0],name=nameOf(call);
    if(!call?.id||call.id!==answer.tool_call_id)break;
    const content=bodyOf(answer);
    let result;
    try{result=JSON.parse(content);}catch{break;}
    if(name?.startsWith('runtime_direct_') && result?.status==='SKIPPED' &&
       result.reason==='UNCHANGED_RESULT' && result.upstreamDispatched===false &&
       result.action==='REUSE_RESULT' && result.original?.tool===name.slice('runtime_direct_'.length) &&
       result.original.traceId && /^[a-f0-9]{64}$/.test(result.original.rawSha256)){
      const args=call.function?.arguments;
      if(refs.size||!args)break;
      const key=digest([name,args]);
      const evidence=digest([result.original.rawSha256,result.verifiedSample,result.nextOffset]);
      if(verified.has(key)&&verified.get(key)!==evidence)break;
      verified.set(key,evidence);
      turns.unshift({tool:name,args:key,evidence});
      continue;
    }
    if(verified.size||!['execute','runtime_python_analysis_query'].includes(name))break;
    const table=result?.table??result?.resultTable;
    if(!/^r_[a-f0-9]{20}$/.test(table)||!Number.isSafeInteger(result?.rows))break;
    turns.unshift({tool:name,args:digest(call.function?.arguments??call.arguments??null),evidence:digest(content)});
    refs.add(table);
  }
  const rounds=repeatedEvidence(turns);
  if(rounds>=2&&verified.size>=2)return {kind:'stalled',tool:'analysis',rounds,newEvidence:false,
    signature:digest(turns),reason:'REPEATED_VERIFIED_REUSE'};
  if(rounds<2||refs.size<2)return;
  return {kind:'stalled',tool:'analysis',rounds,newEvidence:false,
    signature:digest(turns),reason:'REPEATED_RESULT_SET',references:[...refs].slice(0,12)};
}
