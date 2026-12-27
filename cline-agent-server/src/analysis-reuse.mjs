import {createHash} from 'node:crypto';

const digest=text=>createHash('sha256').update(text).digest('hex');
const hash=/^[a-f0-9]{64}$/;
const table=/^r_[a-f0-9]{20}$/;
const trace=/^[a-zA-Z0-9_-]{8,96}$/;
const marker='\n[runtime.resource-receipts.v1] ';
const noteStates=new Set(['BLOCKED','SKIPPED','FAILED','COMPLETED']);

// Input was already parsed. Locate exact wire slices so large integers and
// decimals are never rounded by a JSON parse/stringify round trip.
function spans(text){
  const fields=new Map();
  let depth=0,quoted=false,start=text.indexOf('{')+1,key;
  for(let i=0;i<text.length;i++){
    const c=text[i];
    if(quoted){
      if(c==='\\')i++;
      else if(c==='"')quoted=false;
      continue;
    }
    if(c==='"'){quoted=true;continue;}
    if(c==='['||c==='{')depth++;
    if(depth===1&&c===':'){
      const match=text.slice(start,i).trim().match(/^"(preview|sourceSemantics|semanticHint|items|fields)"$/);
      key=match?.[1]; start=i+1;
    }
    if(depth===1&&(c===','||c==='}')){
      if(key){
        if(fields.has(key))return new Map();
        fields.set(key,{start,end:i,raw:text.slice(start,i)});
      }
      start=i+1;key=undefined;
    }
    if(c===']'||c==='}')depth--;
  }
  return fields;
}

// Preserve the first occurrence, the latest model turn, and every distinct
// result locator. Identical samples never imply identical full datasets.
function reduceHistory(rows,messages){
  const first=new Map();
  let saved=0,samples=0,last;
  for(const {i,ref,text,full,scope} of rows){
    const fields=spans(text);
    const edits=[];
    for(const [key,part] of fields){
      if((key==='items')!==Boolean(scope)||key==='fields'||part.raw.length<160)continue;
      const sample=key==='preview';
      if(sample&&!fields.has('fields'))continue;
      const id=digest(JSON.stringify([key,scope,part.raw,sample&&fields.get('fields').raw,sample&&full]));
      if(!first.has(id)){first.set(id,ref);continue;}
      if(sample){samples++;last=first.get(id);}
      if(i>=messages.length-4)continue;
      edits.push({...part,source:first.get(id),key});
    }
    if(!edits.length)continue;
    let next=text;
    for(const {start,end,source,key} of edits.reverse()){
      next=next.slice(0,start)+JSON.stringify(scope?{sameItemsAsEarlierTrace:source}:{sameFieldAsEarlierResult:source,field:key})+next.slice(end);
    }
    const m=messages[i];
    messages[i]={...m,content:Array.isArray(m.content)?[{...m.content[0],text:next}]:next};
    saved+=text.length-next.length;
  }
  return {saved,samples,last};
}

// A request-local projection of visible receipts. Never a source of authority,
// never replay an operation. Rebuild after branching or native compaction.
export function projectProgress(body,tools,mode){
  if(!['C','D'].includes(mode))return;
  const calls=new Map(),results=new Map(),notes=new Map(),history=[],seen=new Set();
  let repeat=0,unchanged=0,empty=0,projection=0,report,lookup,script,missing=0;
  const messages=body.messages;
  const start=messages.findLastIndex(m=>m.role==='user');
  for(let i=Math.max(0,start);i<messages.length;i++){
    const m=messages[i];
    if(!m)continue;
    if(m.role==='assistant'&&Array.isArray(m.tool_calls)){
      for(const c of m.tool_calls)if(c?.id&&tools.has(c.function?.name))calls.set(c.id,c.function);
    }
    if(m.role!=='tool')continue;
    const text=Array.isArray(m.content)&&m.content.length===1?m.content[0]?.text:m.content;
    if(typeof text!=='string')continue;
    const call=calls.get(m.tool_call_id);
    if(!call)continue;
    calls.delete(m.tool_call_id);
    const name=call.name;
    if(name==='execute'&&text.includes(marker)){
      let batch;
      try{batch=JSON.parse(text.slice(text.lastIndexOf(marker)+marker.length));}catch{continue;}
      if(!Array.isArray(batch?.receipts))continue;
      for(const t of batch.receipts){
        if(typeof t?.traceId!=='string'||!trace.test(t.traceId)||!['RETURNED','EMPTY_PAGE'].includes(t.javaState))continue;
        lookup=t.traceId;
        if(t.javaState==='EMPTY_PAGE'&&t.parsedRows===0)empty++;
        if(hash.test(t.rawSha256)){
          const id='batch:'+t.tool+':'+t.rawSha256;
          if(seen.has(id))unchanged++;
          seen.add(id);
        }
      }
      continue;
    }
    let r;
    try{r=JSON.parse(text);}catch{continue;}
    if(!r||typeof r!=='object')continue;
    let key;
    if(name==='runtime_python_analysis_catalog'&&r.status==='SUCCEEDED'&&Array.isArray(r.items)){
      for(const item of r.items)if(typeof item?.goal==='string'&&noteStates.has(item.status))
        notes.set(item.goal.trim(),item.status);
      continue;
    }
    if(name==='runtime_python_analysis_query'&&['SUCCEEDED','SKIPPED'].includes(r.status)
        &&typeof r.resultTable==='string'&&table.test(r.resultTable)&&hash.test(r.resultRef?.sha256)&&!r.sampleScope){
      if(r.projectionCheck?.state==='MISMATCH'){projection++;continue;}
      key='sql:'+r.resultRef.sha256;
      if(mode==='D'&&r.status==='SUCCEEDED')history.push({i,ref:r.resultTable,text,full:r.previewComplete===true});
      results.delete(r.resultTable);
      results.set(r.resultTable,Number.isSafeInteger(r.rows)?r.rows:'?');
    }else if(name.startsWith('runtime_direct_market_')){
      const prior=r.status==='SKIPPED'&&r.action==='REUSE_RESULT'&&r.upstreamDispatched===false;
      const t=prior?r.original:r._runtimeTrace;
      if(typeof t?.traceId!=='string'||!trace.test(t.traceId)||!['RETURNED','EMPTY_PAGE'].includes(t.state))continue;
      lookup=t.traceId;
      if(t.state==='EMPTY_PAGE'&&t.parsedRows===0)empty++;
      // Direct traces omit raw hashes. Compare exact wire bytes excluding
      // only the appended trace. Do not round decimals through JSON.stringify.
      const at=text.lastIndexOf('"_runtimeTrace":');
      const scope=JSON.stringify([name,call.arguments,t.state,t.parsedRows]);
      if(prior&&hash.test(t.rawSha256)){
        key=digest(scope+t.rawSha256);
        repeat++;
      }else if(!prior&&at>0){
        const tail=text.slice(at);
        if(mode==='D'&&Array.isArray(r.items)&&typeof call.arguments==='string'&&tools.has('runtime_analysis_diagnose'))
          history.push({i,ref:t.traceId,text,scope});
        if(/^"_runtimeTrace":\s*\{[^{}]*\}\s*\}\s*$/.test(tail))key=digest(scope+text.slice(0,at));
      }
    }else if(name==='runtime_python_execute'&&r.exitCode===0&&r.status!=='FAILED'&&
      typeof r.scriptPath==='string'&&/^work\/inline-[a-f0-9]{64}\.py$/.test(r.scriptPath)){
      script=r.scriptPath;
    }else if(name==='runtime_python_frontend_generate_report'&&typeof r.report?.sha256==='string'&&hash.test(r.report.sha256)
        &&['SUCCEEDED','SKIPPED'].includes(String(r.status).toUpperCase())){
      report=r.report.sha256.slice(0,12);
    }else if(r.retryableInScope===false)missing++;
    if(!key)continue;
    if(seen.has(key))unchanged++;
    seen.add(key);
    if(r.computation==='reused')repeat++;
  }
  if(!results.size&&!lookup&&!script&&!report&&!notes.size&&!projection&&!missing)return;
  const {saved,samples,last}=reduceHistory(history,messages);
  const noteCounts={};
  for(const state of notes.values())noteCounts[state]=(noteCounts[state]??0)+1;
  const summary={tablesAndRows:[...results].slice(-5),lastTrace:lookup,emptyPages:empty,
    lastSuccessfulScript:script,reportHashPrefix:report,modelNotes:noteCounts,
    projectionMismatch:projection,nonRetryable:missing,sameEvidence:unchanged,reuses:repeat,matchingPreviews:samples};
  const hints=[];
  if(mode==='D'){
    if(last)hints.push('Preview matches earlier '+last+'. Equal previews do not prove equal full results. Check full resultRef only for unresolved differences.');
    if(projection)hints.push('Reconcile projection differences before citing.');
    if(lookup&&(empty||unchanged)&&tools.has('runtime_analysis_diagnose'))
      hints.push('Review the relevant trace via runtime_analysis_diagnose. Empty pages cover only their request scope.');
    if(samples||unchanged||missing||noteCounts.BLOCKED||noteCounts.SKIPPED){
      if(results.size)hints.push('Reuse resultTable in SDK queries. A new resultPath is not new evidence. Bind the existing tableRef directly instead of exporting copies. Verify changed inputs or a distinct question only where needed.');
      if(notes.size)hints.push('Review remaining goals in analysis_catalog(items:true).');
      hints.push('Compare the original request with evidence. Deliver independent findings and list gaps, reasons and needed inputs.');
    }
    if(report)hints.push('Validate existing report before delivery. Revise only unresolved findings.');
    else if(results.size&&tools.has('runtime_python_frontend_generate_report'))
      hints.push('For a requested report bind tableRef in runtime_python_frontend_generate_report when ready.');
  }
  const content='Current turn receipt index (historical observations only, not verified business conclusions): '+
    JSON.stringify(summary)+' '+hints.join(' ');
  const at=messages.findIndex(m=>!['system','developer'].includes(m.role));
  messages.splice(at<0?0:at,0,{role:'system',content});
  return {...summary,saved};
}
