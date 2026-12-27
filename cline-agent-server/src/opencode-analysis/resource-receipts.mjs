import {createHash,randomUUID} from 'node:crypto';
import {readFileSync,lstatSync,writeFileSync,chownSync,renameSync,unlinkSync} from 'node:fs';

// Private to the isolated supervisor. Never forward the correlation key upstream.
const channels=new Map();
const suffix='.resource-receipts';
const limit=65536;
const digest=b=>createHash('sha256').update(b).digest('hex');
function compactReceipt(item){
  const {sequence,tool,traceId,javaState,parsedRows,state,errorCode}=item;
  return {sequence,tool,traceId,javaState,explorationBudget:item.explorationBudget,parsedRows:parsedRows??item.page?.rows??item.rows,
    state,errorCode,truncated:true};
}
export function resourceChannel(configFile,uid,names){
  const key=randomUUID(), file=configFile+suffix;
  let sequence=0, active=true, catalog;
  const schemas=new Map();
  const receipts=[],history=new Map(),pages=pageHistory();
  function publish(receipt){
    if(!active)return;
    if(receipt){
      const {requestKey,payloadKey,...visible}=receipt;
      if(requestKey&&payloadKey){
        const prior=history.get(requestKey);
        if(prior)visible.replay={previousSequence:prior.sequence,identicalPayload:prior.payloadKey===payloadKey};
        if(!prior&&history.size>=128)history.delete(history.keys().next().value);
        history.set(requestKey,{sequence:sequence+1,payloadKey});
      }
      receipts.push({...visible,sequence:++sequence});
      // Keep references after previews age out. A long batch should not lose
      // its early Java lookups just because another page arrived.
      if(receipts.length>12){
        const i=receipts.length-13;
        receipts[i]=compactReceipt(receipts[i]);
      }
      if(receipts.length>96)receipts.shift();
    }
    const tmp=file+'.'+randomUUID();
    try{
      writeFileSync(tmp,JSON.stringify({sequence,receipts,catalog}),{flag:'wx',mode:0o440});
      chownSync(tmp,0,uid);
      renameSync(tmp,file);
    }catch{try{unlinkSync(tmp);}catch{}}
  }
  publish();
  channels.set(key,{names,publish,pages,schemas,list(tools){
    if(!Array.isArray(tools))return;
    schemas.clear();
    for(const t of tools)if(names.includes(t?.name))schemas.set(t.name,t.inputSchema);
    const signatures=tools.filter(t=>names.includes(t?.name)).map(({name,inputSchema:s})=>({
      name,params:Object.entries(s?.properties??{}).map(([k,v])=>
        k+(s?.required?.includes?.(k)?'':'?')+':'+(v?.type??'unknown'))
    }));
    if(JSON.stringify(signatures).length<=16384){catalog=signatures;publish();}
  }});
  return {key,close(){active=false;channels.delete(key);try{unlinkSync(file);}catch{}}};
}

// Report the actual response page, never infer source-wide emptiness from a
// wrapper's projection. Some MCP adapters omit the Java observation envelope.
export function pageReceipt(data){
  if(!data||typeof data!=='object'||Array.isArray(data))return;
  const arrays=['items','chunks','hits'].filter(key=>Array.isArray(data[key]));
  if(arrays.length!==1)return;
  const field=arrays[0],rows=data[field].length;
  const offset=Number.isSafeInteger(data.offset)&&data.offset>=0?data.offset:undefined;
  const more=data.window_may_be_truncated===true||data.complete===false||data.hasMore===true||
    data.next_offset!=null;
  return {field,rows,offset,morePossible:more||undefined,
    ...(Number.isSafeInteger(data.next_offset)&&data.next_offset>=0?{nextOffset:data.next_offset}:{}),
    ...(Number.isSafeInteger(data.count)&&data.count>=0?{reportedCount:data.count}:{}),
    state:rows>0?'NONEMPTY_PAGE':more||offset>0||data.count!==0?'EMPTY_PAGE':'EMPTY_RESULT'};
}

// Count exact row values (including multiplicity) in the previous completed
// page. No inferred pagination, skipped calls or cross-filter comparisons.
export function pageHistory(){
  const last=new Map(),empty=new Map();
  return function observe(tool,args,data,page=pageReceipt(data)){
    if(!page||!args||typeof args!=='object'||Array.isArray(args))return;
    const request=digest(JSON.stringify([tool,args]));
    if(page.state==='EMPTY_RESULT' && !data.errorCode && !data.error && data.success!==false &&
        (!data.status||['SUCCESS','SUCCEEDED','EMPTY_RESULT','OK'].includes(data.status)) &&
        !data.has_more && !data.nextCursor && !data.truncated && !data.nextPage &&
        (args.offset===undefined||args.offset===0) && (args.page===undefined||args.page===1)){
      const count=(empty.get(request)??0)+1;
      empty.delete(request);
      if(empty.size>=128)empty.delete(empty.keys().next().value);
      empty.set(request,count);
      return {...page,emptyResponsesForInput:count,
        next:'Zero rows for this request only. No next page reported. Reuse this observation unless refreshing or checking changed scope. This does not imply zero metric values.'};
    }
    empty.delete(request);
    if(!page.rows||page.rows>512)return;
    const {offset,...scope}=args;
    if(!Number.isSafeInteger(offset)||offset<0||page.offset!==undefined&&offset!==page.offset)return;
    const key=digest(JSON.stringify([tool,page.field,scope]));
    const counts=new Map(),prior=last.get(key);
    let overlap=0;
    for(const row of data[page.field]){
      const id=digest(JSON.stringify(row)),count=(counts.get(id)??0)+1;
      counts.set(id,count);
      if(count<=(prior?.counts.get(id)??0))overlap++;
    }
    if(!prior&&last.size>=32)last.delete(last.keys().next().value);
    last.set(key,{offset,counts});
    return {...page,requestedOffset:offset,...(prior?{previousOffset:prior.offset,
      matchingPreviousRows:overlap,unmatchedRows:page.rows-overlap}:{})};
  };
}

export function resourceReceipt(tool,status,raw,pages,args){
  let body;
  try{body=JSON.parse(raw);}catch{}
  const result=body?.result;
  const error=body?.error;
  const failed=status>=400||!!error||result?.isError===true;
  const content=result?.content;
  const payload=content?.length===1&&content[0]?.type==='text'?content[0].text:undefined;
  let data;
  try{data=JSON.parse(payload);}catch{}
  const observation=data?.dataObservation;
  const code=data?.errorCode??error?.code;
  const payloadKind=payload===undefined?'MCP_CONTENT':data===undefined?'TEXT':
    Array.isArray(data)?'JSON_ARRAY':data===null?'JSON_NULL':'JSON_'+(typeof data).toUpperCase();
  const shape=!failed?pageReceipt(data):undefined;
  const page=shape&&pages?pages(tool,args,data,shape)??shape:shape;
  const sourceStatus=observation?.status??data?.status;
  const dataStatus=typeof sourceStatus==='string'&&/^[A-Z_]{1,64}$/.test(sourceStatus)?sourceStatus:undefined;
  const outcome=status===401||status===403||['ACCESS_DENIED','INTERNET_NOT_AUTHORIZED','AUTHORIZATION_DENIED'].includes(code)?'ACCESS_DENIED':
    status===422||code===-32602||['INVALID_REQUEST','INVALID_ARGUMENT','INVALID_PARAMS'].includes(code)||status===400&&!error?'INVALID_ARGUMENT':
    dataStatus==='BUDGET_EXHAUSTED'||code==='TASK_SEARCH_QUOTA'?'BUDGET_EXHAUSTED':failed?'FAILED':dataStatus??page?.state??(Array.isArray(content)&&content.length?'RETURNED':'UNCONFIRMED');
  const text=typeof payload==='string'&&payload.length?payload:JSON.stringify(content??error??null);
  const verified=result?._meta?.analysisReceipt;
  const evidence=verified && verified.tool===tool && /^[0-9a-f-]{36}$/.test(verified.traceId??'') ?
    {traceId:verified.traceId,rawSha256:verified.rawSha256,rawBytes:verified.rawBytes,
      parsedRows:verified.parsedRows,reportedRows:verified.reportedRows,javaState:verified.state}:{};
  return {tool,...evidence,...(data?.explorationBudget?.scope==='TASK_BUSINESS'?{explorationBudget:data.explorationBudget}:{}),httpStatus:status,outcome,payloadKind,...(page?{page}:{}),
    ...(typeof code==='string'&&/^[A-Z][A-Z0-9_]{0,63}$/.test(code)?{errorCode:code}:{}),
    ...(Number.isSafeInteger(observation?.returnedRowCount)?{rows:observation.returnedRowCount}:{}),
    state:verified?.state==='SKIPPED'&&!failed?'SKIPPED':failed?'FAILED':Array.isArray(content)&&content.length?'RETURNED':'UNCONFIRMED',
    bytes:Buffer.byteLength(raw),sha256:digest(raw),
    ...(Number.isInteger(error?.code)?{rpcCode:error.code}:{}),
    ...(content!=null||error!=null?{content:text.slice(0,2600),truncated:text.length>2600}:{})};
}

// Only annotate a confirmed HTTP rejection with facts from this channel's Java catalog.
// Never echo raw inputs, infer an empty dataset, or retry on the caller's behalf.
export function argumentIssue(schema,args){
  if(schema?.type!=='object'||!args||typeof args!=='object'||Array.isArray(args))return;
  for(const [field,rule] of Object.entries(schema.properties??{})){
    if(!/^[a-zA-Z_][a-zA-Z0-9_]{0,63}$/.test(field))continue;
    if(!Object.hasOwn(args,field)){
      if(Array.isArray(schema.required)&&schema.required.includes(field))return {field,expected:'required'};
      continue;
    }
    if(!['integer','number'].includes(rule?.type))continue;
    const value=args[field],min=rule.minimum,max=rule.maximum;
    const low=Number.isFinite(min),high=Number.isFinite(max);
    if(!Number.isFinite(value)||(rule.type==='integer'&&!Number.isInteger(value))||
       (low&&value<min)||(high&&value>max)){
      return {field,expected:rule.type,...(low?{minimum:min}:{}),...(high?{maximum:max}:{}),
        ...(low&&high&&Number.isSafeInteger(value)&&Math.abs(value)<10000?{actual:value}:{})};
    }
  }
}

// Observe bytes on the existing authenticated transport. No retry or extra request.
export function observeResource(key,req,upstream){
  const channel=channels.get(key);
  if(!channel)return;
  let input='',tool,args,id,requestKey,listing=false,completed=false;
  req.on('data',chunk=>{if(input.length<=limit)input+=chunk.toString('latin1');});
  req.on('end',()=>{
    try{
      const call=JSON.parse(Buffer.from(input,'latin1').toString('utf8'));
      id=call.id;
      listing=call.method==='tools/list';
      if(call.method==='tools/call' && channel.names.includes(call.params?.name)){
        tool=call.params.name;
        args=call.params.arguments;
        requestKey=digest(JSON.stringify([tool,args]));
      }
    }catch{}
  });
  function finish(receipt){
    if(completed||!tool)return;
    completed=true;
    channel.publish({tool,requestKey,...receipt});
  }
  upstream.once('error',()=>finish({state:'TRANSPORT_ERROR'}));
  upstream.prependOnceListener('response',reply=>{
    const issue=reply.statusCode===400 && tool && (typeof id==='string'||Number.isSafeInteger(id))
      && argumentIssue(channel.schemas.get(tool),args);
    if(issue){
      const detail={status:'ERROR',errorCode:'INVALID_REQUEST',httpStatus:400,issue,
        guidance:'Correct the named argument before retrying. For page limits use a valid page size and follow the returned cursor.'};
      const result={isError:true,content:[{type:'text',text:JSON.stringify(detail)}]};
      reply.runtimeRejection=JSON.stringify({jsonrpc:'2.0',id,result});
      // Keep observing the original response bytes for the execution ledger.
    }
    const chunks=[],hash=createHash('sha256');
    let size=0;
    reply.on('data',chunk=>{size+=chunk.length;hash.update(chunk);if(size<=limit)chunks.push(chunk);});
    reply.once('aborted',()=>finish({state:'INTERRUPTED'}));
    reply.once('end',()=>{
      if(listing&&size<=limit&&reply.statusCode===200){
        try{channel.list(JSON.parse(Buffer.concat(chunks)).result.tools);}catch{}
        return;
      }
      if(!tool)return;
      if(issue){
        const visible=resourceReceipt(tool,400,reply.runtimeRejection);
        finish({...visible,issue,projectedSha256:visible.sha256,bytes:size,sha256:hash.digest('hex')});
        return;
      }
      if(size<=limit){
        const bytes=Buffer.concat(chunks);
        let payloadKey;
        try{
          const body=JSON.parse(bytes);
          if(body.result){
            const rawHash=body.result._meta?.analysisReceipt?.rawSha256;
            payloadKey=digest(JSON.stringify([reply.statusCode,rawHash??body.result.content,body.result.isError]));
          }
        }catch{}
        finish({...resourceReceipt(tool,reply.statusCode,bytes,channel.pages,args),payloadKey});
        return;
      }
      finish({state:reply.statusCode>=400?'FAILED':'UNCONFIRMED',httpStatus:reply.statusCode,bytes:size,sha256:hash.digest('hex'),truncated:true});
    });
  });
}

export function readResourceWindow(){
  try{
    const path=process.env.OPENCODE_CONFIG+suffix;
    const stat=lstatSync(path);
    if(stat.uid!==0||!stat.isFile()||(stat.mode&0o022)||stat.size>262144)return;
    return JSON.parse(readFileSync(path,'utf8'));
  }catch{}
}

// Receipts are window-scoped. Do not guess which parallel wrapper issued a call.
export function receiptProjection(read=readResourceWindow){
  let cursor;
  return {
    begin(){cursor=read()?.sequence;},
    project(event){
      if(event.tool!=='execute'||cursor===undefined)return false;
      const window=read(),part=event.result?.content?.[0];
      if(!window||part?.type!=='text'||typeof part.text!=='string')return false;
      const pending=window.receipts.filter(x=>x.sequence>cursor);
      const count=window.sequence-cursor;
      if(count<=0)return false;
      cursor=window.sequence;
      // A transformation can discard a successful response or an error. Inspect
      // JSON shape only, never infer transport outcomes from model source code.
      let projectedRows;
      let emptyWrapper=part.text.trim()==='[]';
      if(!emptyWrapper && part.text.length<=4096){
        try{
          const value=JSON.parse(part.text);
          if(Array.isArray(value))projectedRows=value.length;
          const entries=value && typeof value==='object'?Object.values(value):[];
          emptyWrapper=entries.length>0 && entries.every(x=>Array.isArray(x)&&x.length===0);
        }catch{} // Non-JSON is still valid Code Mode output.
      }
      const discrepancy=emptyWrapper && pending.some(item=>item.page?.rows>0 || item.parsedRows>0 || item.rows>0 || item.state==='FAILED');
      const guidance=discrepancy?
        'The projection is empty but the session window contains rows or an error. Check MCP content and payload shape before drawing conclusions. Reuse existing receipts or use the direct tool to inspect the raw result.':
        emptyWrapper && pending.length && pending.every(item=>item.replay?.identicalPayload)?
        'Repeated identical responses. No new evidence. Resolve missing definitions from authorized sources, or report the gap and finish independent work.':undefined;
      const receipts=pending.map(({content,...item})=>{
        if(content&&part.text.includes(content))return {...item,previewVisible:true};
        return {...item,content};
      });
      // Keep every dispatch status when a batch exceeds the projection budget.
      // Clip previews before considering eviction, measuring escaped UTF-8 bytes.
      if(Buffer.byteLength(JSON.stringify(receipts))>8192){
        const previews=receipts.map(item=>{
          const value=item.content;
          if(value!==undefined){delete item.content;item.truncated=true;}
          return value;
        });
        for(let i=0;i<receipts.length && Buffer.byteLength(JSON.stringify(receipts))>8192;i++){
          if(receipts[i].traceId)receipts[i]=compactReceipt(receipts[i]);
        }
        const room=8192-Buffer.byteLength(JSON.stringify(receipts));
        const share=Math.floor(room/Math.max(1,previews.filter(Boolean).length))-16;
        if(share>2)previews.forEach((value,i)=>{
          if(!value)return;
          let clipped=value.slice(0,share);
          while(clipped && Buffer.byteLength(JSON.stringify(clipped))>share)
            clipped=clipped.slice(0,Math.floor(clipped.length*0.75));
          if(clipped)receipts[i].content=clipped;
        });
      }
      while(receipts.length>1&&Buffer.byteLength(JSON.stringify(receipts))>8192)receipts.shift();
      part.text+='\n[runtime.resource-receipts.v1] '+JSON.stringify({scope:'session_window',emptyWrapper,guidance,projectedRows:emptyWrapper?0:projectedRows,count,omitted:count-receipts.length,receipts});
      return true;
    }
  };
}
