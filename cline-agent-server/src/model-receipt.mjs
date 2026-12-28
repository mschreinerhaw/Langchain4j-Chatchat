import {analyzeCommand} from './analysis-command.mjs';
const commandPrefix=analyzeCommand.template.split('$ARGUMENTS')[0];
// Observation of real provider bytes only. No model policy, retries or estimates.
import {failureEvidence} from './receipt-evidence.mjs';
import {createHash,randomUUID} from 'node:crypto';
import {evidenceToolName} from './analysis-evidence-mcp.mjs';
import {inputHash} from './business/native-context.mjs';
const count=value=>Number.isSafeInteger(value)&&value>=0?value:null;
const validToolCallId=value=>typeof value==='string'&&/^[A-Za-z0-9_.:-]{1,160}$/.test(value);
const unavailableAccounts = new Set(['insufficient_quota','insufficient_user_quota','arrearage','account_arrearage',
 'account_deactivated','billing_hard_limit_reached','balance_insufficient']);
export function permanentModelFailure(receipt) {
 const {httpStatus,providerErrorCode,providerErrorType,modelFailureCategory}=receipt;
 if(httpStatus===402 || modelFailureCategory==='account_unavailable'
   || [providerErrorCode,providerErrorType].some(code=>unavailableAccounts.has(String(code).toLowerCase()))) {
  return {status:402,code:'MODEL_ACCOUNT_UNAVAILABLE'};
 }
 if(httpStatus===401||httpStatus===403||modelFailureCategory==='credential_or_permission') {
  return {status:httpStatus===401?401:403,code:'MODEL_CREDENTIAL_OR_PERMISSION'};
 }
 return null;
}
export function redactDiagnosticText(value,secrets=[]){
 if(typeof value!=='string')return undefined;
 for(const secret of secrets)if(typeof secret==='string'&&secret)value=value.split(secret).join('[REDACTED]');
 return value.replace(/(\b(?:Bearer|Basic)\s+)[\w.~+/-]+=*/gi,'$1[REDACTED]')
   .replace(/(\b(?:api[_-]?key|authorization|password|secret|access[_-]?token|refresh[_-]?token|x-amz-signature|x-amz-security-token)["']?\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s&,;]+)/gi,'$1[REDACTED]')
   .replace(/([a-z][a-z0-9+.-]*:\/\/)[^/\s@]+@/gi,'$1[REDACTED]@')
   .replace(/\bsk-[A-Za-z0-9_-]{8,}\b|\b\d{10,20}\b/g,'[REDACTED]');
}
function providerErrorDetails(document,secrets){
 const error=document?.error??document?.response?.error??document;
 const message=typeof error==='string'?error:error?.message;
 const safe=value=>redactDiagnosticText(value,secrets);
 const code=Number.isSafeInteger(error?.code)?error.code:safe(error?.code)?.slice(0,128);
 const type=safe(error?.type)?.slice(0,128);
 const detail=safe(message);
 if(code==null&&!type&&!detail)return undefined;
 return {providerErrorCode:code,providerErrorType:type,providerErrorMessage:detail?.slice(0,2048),
  ...(['account_unavailable','credential_or_permission'].includes(error?.failure?.category)
   ? {modelFailureCategory:error.failure.category}:{}),
  ...(detail?.length>2048?{providerErrorMessageTruncated:true}:{})};
}
export function providerUsage(raw){
 if(!raw||typeof raw!=='object')return null;
 const anthropic=Object.hasOwn(raw,'cache_read_input_tokens')||Object.hasOwn(raw,'cache_creation_input_tokens');
 const uncached=count(raw.prompt_tokens??raw.input_tokens),output=count(raw.completion_tokens??raw.output_tokens);
 const cached=count(raw.prompt_tokens_details?.cached_tokens??raw.input_tokens_details?.cached_tokens??raw.cache_read_input_tokens);
 const written=count(raw.cache_creation_input_tokens),reasoning=count(raw.completion_tokens_details?.reasoning_tokens??raw.output_tokens_details?.reasoning_tokens);
 const input=anthropic&&uncached!==null?uncached+(cached??0)+(written??0):uncached;
 const declared=count(raw.total_tokens);
 return {inputTokens:input,outputTokens:output,totalTokens:declared??(input!==null&&output!==null?input+output:null),
  cacheReadTokens:cached,cacheWriteTokens:written,reasoningTokens:reasoning,
  totalSource:declared!==null?'PROVIDER':input!==null&&output!==null?'SUM_OF_PROVIDER_COUNTS':'NOT_PROVIDED',
  cacheAccounting:anthropic?'NORMALIZED_INPUT_INCLUDES_CACHE':'CACHE_IS_INPUT_SUBSET',raw};
}
function textChars(content) {
 if (typeof content === 'string') return content.length;
 if (!Array.isArray(content)) return 0;
 return content.reduce((sum, part) => sum + (typeof part?.text === 'string' ? part.text.length : 0), 0);
}

function observedReadKind(args){
 try{
  const input=JSON.parse(args);
  const reads=typeof input==='string'?[input]:input.files??input.paths??[input.path??input.file_path??input.filePath];
  if(!Array.isArray(reads)||reads.length===0)return null;
  const classes=new Set(reads.map(read=>{
   const path=typeof read==='string'?read:read?.path;
   if(typeof path!=='string')return 'other';
   if(/(?:^|\/)context\/data_profile\.json$/.test(path))return 'profile';
   if(/(?:^|\/)(?:context\/catalog|data-supply-manifest)\.json$/.test(path))return 'catalog';
   if(/(?:^|\/)\.(?:agents|opencode)\/skills\//.test(path))return 'skill';
   if(/(?:^|\/)input\//.test(path))return 'input';
   return /\.(?:py|[cm]?js|tsx?|sql|r|java)$/i.test(path)?'source':'other';
  }));
  return classes.size===1?[...classes][0]:'mixed';
 }catch{return null;}
}

function contextShape(body, request) {
 if (!body) return null;
 const messages = Array.isArray(body.messages) ? body.messages : Array.isArray(body.input) ? body.input : [];
 const lastUser = messages.findLastIndex(message => message?.role === 'user');
 let systemChars = textChars(body.instructions), userChars = textChars(body.input), historyChars = 0, toolResultChars = 0;
 let skillsChars = null,profileResultChars = null,catalogResultChars = null,codeEditArgumentChars = null,failedReceiptChars = null;
 let analysisGuideSha256;
 let analysisCommandCount=0,analysisGuideCount=0,analysisGuideChars=0,analysisCoreCount=0;
 let runtimeInstructionChars = 0,developerChars = 0,reasoningHistoryChars=0;
 let sourceReadChars=null,inputReadChars=null,mixedReadChars=null,sourceReadReceipts=0;
 const repeatedSourceReceipts=new Set();
 let repeatedSourceReadChars=0;
 const toolResults=new Map();
 const messageHashes=new Set();
 let duplicateMessageCount=0,duplicateMessageBytes=0,messageCount=0;
 const skillCalls=new Set(),profileCalls=new Set(),catalogCalls=new Set(),sourceCalls=new Set(),inputCalls=new Set(),mixedCalls=new Set();
 for(const message of messages){
  if(!message||typeof message!=='object')continue;
  const calls=message.type==='function_call'?[message]:message.tool_calls;
  if(!Array.isArray(calls))continue;
  for(const call of calls){
   const tool=call?.function??call;
   const id=call?.call_id??call?.id;
   const args=tool?.arguments;
   if(!tool)continue;
   if(['editor','apply_patch','edit','write','multiedit'].includes(tool.name)&&typeof args==='string')
    codeEditArgumentChars=(codeEditArgumentChars??0)+args.length;
   if(typeof id!=='string')continue;
   const read=['read','read_file','read_files'].includes(tool.name)&&typeof args==='string'?observedReadKind(args):null;
   if(read==='profile')profileCalls.add(id);
   if(read==='catalog'||tool.name==='analysis__search_catalog')catalogCalls.add(id);
   if(['skill','skills'].includes(tool.name)||read==='skill')skillCalls.add(id);
   if(read==='source')sourceCalls.add(id);
   if(read==='input')inputCalls.add(id);
   if(read==='mixed')mixedCalls.add(id);
  }
 }
 for (const [index, message] of messages.entries()) {
  if (!message || typeof message !== 'object') continue;
  const serialized=JSON.stringify(message);
  const digest=createHash('sha256').update(serialized).digest('hex');
  messageCount++;
  if(messageHashes.has(digest)){
   duplicateMessageCount++;
   duplicateMessageBytes+=Buffer.byteLength(serialized);
  }else messageHashes.add(digest);
  const content = textChars(message.content);
  const parts=typeof message.content==='string'?[message.content]
   :Array.isArray(message.content)?message.content.map(part=>part?.text):[];
  if (message.role==='user') for(const part of parts){
   if(typeof part==='string' && part.startsWith(commandPrefix))analysisCommandCount++;
   if(typeof part==='string') for(const block of part.matchAll(/\[runtime-analysis\][\s\S]*?\[\/runtime-analysis\]/g))
    runtimeInstructionChars+=block[0].length;
  }
  if(message.role==='developer')developerChars+=content;
  if (message.role === 'system' || message.role === 'developer') {
    systemChars += content;
    for(const part of parts)if(typeof part==='string'){
      for(const match of part.matchAll(/# Analysis Workspace[\s\S]*?<!-- end runtime analysis brief -->/g)){
        analysisGuideCount++;analysisGuideChars+=match[0].length;
        analysisGuideSha256=analysisGuideCount===1?createHash('sha256').update(match[0]).digest('hex'):undefined;
      }
      analysisCoreCount+=(part.match(/^## Define the goals\s*$/gim)??[]).length;
    }
  }
  else if (index === lastUser) userChars += content;
  else if (message.role === 'tool' || message.type === 'function_call_output') {
   const chars=content+textChars(message.output);
   toolResultChars += chars;
   const callId=message.tool_call_id??message.call_id;
   if(skillCalls.has(callId))skillsChars=(skillsChars??0)+chars;
   if(profileCalls.has(callId))profileResultChars=(profileResultChars??0)+chars;
   if(catalogCalls.has(callId))catalogResultChars=(catalogResultChars??0)+chars;
   const output=message.content??message.output;
   if(sourceCalls.has(callId)){
    sourceReadChars=(sourceReadChars??0)+chars;
    sourceReadReceipts++;
    if(typeof output==='string'&&output.length){
     const hash=createHash('sha256').update(output).digest('hex');
     if(repeatedSourceReceipts.has(hash))repeatedSourceReadChars+=chars;
     repeatedSourceReceipts.add(hash);
    }
   }
   if(mixedCalls.has(callId))mixedReadChars=(mixedReadChars??0)+chars;
   if(inputCalls.has(callId))inputReadChars=(inputReadChars??0)+chars;
   if(typeof output==='string'&&output.length<=16384
      &&/"schemaVersion"\s*:\s*"runtime\.analysis\.tool-receipt\.v1"/.test(output)
      &&/"outcome"\s*:\s*"ERROR"/.test(output))failedReceiptChars=(failedReceiptChars??0)+chars;
   if(validToolCallId(callId)) {
    const payload=typeof output==='string'?output:JSON.stringify(output??null);
    toolResults.set(callId,{callId,chars,...failureEvidence(output),bytes:Buffer.byteLength(payload),
     sha256:createHash('sha256').update(payload).digest('hex'),encoding:typeof output==='string'?'UTF8_TEXT':'JSON'});
   }
  } else {
   reasoningHistoryChars+=textChars(message.reasoning_content??message.reasoning);
   historyChars += content + textChars(message.name) + textChars(message.arguments);
   for (const call of Array.isArray(message.tool_calls) ? message.tool_calls : []) {
    historyChars += textChars(call?.function?.name) + textChars(call?.function?.arguments);
   }
  }
 }
 const recentToolResults=[...toolResults.values()].slice(-32);
 return {
  format: Array.isArray(body.messages) ? 'CHAT_COMPLETIONS' : 'RESPONSES',
  systemChars, userChars, historyChars, toolResultChars, messageCount, duplicateMessageCount, duplicateMessageBytes,
  toolResultCallIds:recentToolResults.map(receipt=>receipt.callId),toolResults:recentToolResults,
  toolResultObservationTruncated:toolResults.size>recentToolResults.length,
  ...(Array.isArray(body.tools)?{analysisQueryVisible:body.tools.some(t=>
    (t?.function?.name??t?.name)==='runtime_python_analysis_query'),
    frontendReportVisible:body.tools.some(t=>(t?.function?.name??t?.name)==='runtime_python_frontend_generate_report'),
    analysisRunGuideVisible:body.tools.some(t=>(t?.function?.name??t?.name)==='runtime_python_analysis_run_guide')}:{}),
  toolsChars: Array.isArray(body.tools) ? JSON.stringify(body.tools).length : 0,
  skillsChars, profileResultChars, catalogResultChars, codeEditArgumentChars, failedReceiptChars,
  sourceReadChars,inputReadChars,sourceReadReceipts,repeatedSourceReadChars,mixedReadChars,reasoningHistoryChars,
  analysisCommandCount, analysisGuideCount, analysisGuideChars, ...(analysisGuideSha256?{analysisGuideSha256}:{}), analysisCoreCount,
  runtimeInstructionChars, developerChars, evidenceChars: null,
  streamRequested: typeof body.stream==='boolean'?body.stream:null,
  requestBytes: Buffer.byteLength(request)
 };
}

export function modelTransportErrorCode(error){
 if(error.code==='RUNTIME_DEADLINE_EXCEEDED'||error.code==='RUNTIME_TASK_STOPPED'||error.code==='CORE_DISCONNECTED')return error.code;
 if(error.code==='GATEWAY_REDIRECT')return 'GATEWAY_REDIRECT';
 if(error.name==='AbortError')return 'UPSTREAM_ABORTED';
 const causes=[error.code,error.cause?.code,...(error.cause?.errors??[]).map(item=>item.code)];
 if(error.name==='TimeoutError'||causes.some(code=>['UND_ERR_CONNECT_TIMEOUT','UND_ERR_HEADERS_TIMEOUT','UND_ERR_BODY_TIMEOUT','ETIMEDOUT'].includes(code)))return 'UPSTREAM_TIMEOUT';
 if(causes.some(code=>['ENOTFOUND','EAI_AGAIN'].includes(code)))return 'UPSTREAM_DNS_FAILURE';
 if(causes.some(code=>['ECONNREFUSED','ECONNRESET','UND_ERR_SOCKET','EHOSTUNREACH','ENETUNREACH'].includes(code)))return 'UPSTREAM_CONNECTION_FAILURE';
 if(causes.some(code=>['CERT_HAS_EXPIRED','ERR_TLS_CERT_ALTNAME_INVALID','UNABLE_TO_VERIFY_LEAF_SIGNATURE','SELF_SIGNED_CERT_IN_CHAIN','DEPTH_ZERO_SELF_SIGNED_CERT','UNABLE_TO_GET_ISSUER_CERT_LOCALLY','ERR_SSL_WRONG_VERSION_NUMBER'].includes(code)))return 'UPSTREAM_TLS_FAILURE';
 return 'UPSTREAM_TRANSPORT_FAILURE';
}

export function modelReceipt({model,request,body,reasoning={},secrets=[],emit,now=Date.now,requestId=randomUUID()}){
 const started=now(),responseHash=createHash('sha256'),decoder=new TextDecoder();
 const requestSha256=createHash('sha256').update(request).digest('hex');
 let requestContext = null;
 try { requestContext = contextShape(body, request); } catch { /* Usage observation still proceeds. */ }
 if(requestContext){
  if(typeof body?.enable_thinking==='boolean')requestContext.enableThinking=body.enable_thinking;
  if(typeof body?.chat_template_kwargs?.enable_thinking==='boolean')
   requestContext.templateThinking=body.chat_template_kwargs.enable_thinking;
  if(reasoning.executionStage==='COMPACTION'){
   requestContext.compaction=true;
   if(Number.isSafeInteger(reasoning.nativeMaxOutputTokens))requestContext.nativeMaxOutputTokens=reasoning.nativeMaxOutputTokens;
   const forwarded=body.max_tokens??body.max_output_tokens??body.max_completion_tokens;
   if(Number.isSafeInteger(forwarded))requestContext.forwardedMaxOutputTokens=forwarded;
  }
  if(reasoning.omittedReasoningChars)requestContext.omittedReasoningChars=reasoning.omittedReasoningChars;
 }
 let pending='',jsonBody='',usage=null,providerModel=model,responseBytes=0,finished=false,observationTruncated=false,streamError,observedProviderError;
 let frameLines=[],frameSize=0,discardFrame=false;
 let headersAt=null,firstBodyAt=null,lastBodyAt=null,firstDataAt=null,lastDataAt=null,firstModelDeltaAt=null;
 let firstTextAt=null,firstReasoningAt=null,lastReasoningAt=null,firstToolAt=null,maxBodyGapMs=null;
 const completedChoices=new Set();
 const expectedChoices=Number.isSafeInteger(body?.n)&&body.n>0?body.n:1;
 let terminalFrame=null,terminalForwarded=null;
 const MAX=4*1024*1024;
 const advertised=new Set((Array.isArray(body?.tools)?body.tools:[]).map(tool=>tool?.function?.name??tool?.name));
 const evidenceTool=Array.isArray(body?.tools)&&body.tools.find(tool=>(tool?.function?.name??tool?.name)===evidenceToolName);
 const evidenceExposure=evidenceTool?{toolName:evidenceToolName,
  definitionSha256:createHash('sha256').update(JSON.stringify(evidenceTool)).digest('hex')}:null;
 const chatToolCalls=new Map();
 let finishReason;
 let finishedChatChoice=false, opaqueChatCalls=false;
 function observeChatChoice(choice, ordinal){
  if(!choice||typeof choice!=='object')return;
  if ((choice.index??ordinal)===0 && ['stop','length','content_filter','tool_calls','function_call'].includes(choice.finish_reason))
   finishReason=choice.finish_reason;
  const message=choice.delta??choice.message;
  if(evidenceExposure||advertised.has("write")){
   if(['stop','tool_calls','function_call'].includes(choice.finish_reason))finishedChatChoice=true;
   if(['length','content_filter','function_call'].includes(choice.finish_reason))opaqueChatCalls=true;
   if(choice.finish_reason==='tool_calls'&&!chatToolCalls.size&&!message?.tool_calls?.length)opaqueChatCalls=true;
   for(const [index,call] of (Array.isArray(message?.tool_calls)?message.tool_calls:[]).entries()){
    if(!call||typeof call!=='object'){opaqueChatCalls=true;continue;}
    const key=`${choice.index??ordinal}:${call.index??index}`;
    if(chatToolCalls.size>=64&&!chatToolCalls.has(key)){opaqueChatCalls=true;continue;}
    const state=chatToolCalls.get(key)??{name:'',id:null,args:'',truncated:false};
    if(typeof call.id==='string'&&/^[A-Za-z0-9_.:-]{1,160}$/.test(call.id))state.id=call.id;
    if(typeof call.function?.name==='string'&&state.name!==evidenceToolName)
     state.name=(state.name+call.function.name).slice(0,256);
    const args=call.function?.arguments;
    if(typeof args==='string'&&!state.truncated){
     if(state.args.length+args.length>32768){state.args='';state.truncated=true;}
     else state.args+=args;
    }
    chatToolCalls.set(key,state);
   }
  }
  observeOutput(message);
 }
 const toolNames=new Set(),toolCallIds=new Set();
 let producedText=false;
 const recordCall=(name,id)=>{
  if(typeof name==='string'&&advertised.has(name))toolNames.add(name);
  if(validToolCallId(id)) {
   if(toolCallIds.size<128)toolCallIds.add(id);
   else if(!toolCallIds.has(id))observationTruncated=true;
  }
 };
 const observeOutput=item=>{
  if(!item||typeof item!=='object')return;
  for(const call of item.tool_calls??[])recordCall(call.function?.name,call.id);
  if(['function_call','tool_use'].includes(item.type))recordCall(item.name,item.call_id??item.id);
  if(item.type==='response.output_text.delta'&&textChars(item.delta)>0
      ||item.type==='output_text'&&textChars(item.text)>0||textChars(item.content)>0)producedText=true;
 };
 function value(document){
  if(!document||typeof document!=='object')return;
  providerModel=document.model??document.message?.model??document.response?.model??providerModel;
  const observed=document.usage??document.message?.usage??document.response?.usage;
  if(observed){usage={...(usage??{}),...observed};}
  for(const [ordinal,choice] of (Array.isArray(document.choices)?document.choices:[]).entries())observeChatChoice(choice,ordinal);
  observeOutput(document);
  observeOutput(document.item);
  observeOutput(document.content_block);
  for(const item of document.response?.output??document.output??[])observeOutput(item);
 }
 function line(text){
  if(text.startsWith('data:')){
   const data=text.slice(5).replace(/^ /,'');
   frameSize+=data.length+1;
   if(frameSize>MAX){discardFrame=true;observationTruncated=true;frameLines=[];}
   if(!discardFrame)frameLines.push(data);
   return;
  }
  if(text!=='')return;
  const data=discardFrame?'':frameLines.join('\n').trim();
  frameLines=[];frameSize=0;discardFrame=false;
  if(!data)return;
  if(data==='[DONE]'){
   if(firstDataAt!==null)terminalFrame='SSE_DONE';
   return;
  }
  try{
   const frame=JSON.parse(data);
   if(frame?.error&&typeof frame.error==='object'){
    streamError=gatewayRequestId?gatewayError(frame.error.code)??'UPSTREAM_STREAM_ERROR':'UPSTREAM_STREAM_ERROR';
    observedProviderError??=providerErrorDetails(frame,secrets);
   }
   if(frame.type==='response.failed'){
    streamError??='UPSTREAM_STREAM_ERROR';
    observedProviderError??=providerErrorDetails(frame,secrets);
   }
   if(['response.completed','response.incomplete'].includes(frame.type)&&frame.response?.status===frame.type.slice(9))
    terminalFrame=frame.type;
   if(Array.isArray(frame.choices)&&expectedChoices<=64){
    for(const [ordinal,choice] of frame.choices.entries()){
     const index=choice?.index??ordinal;
     if(Number.isInteger(index)&&index>=0&&index<expectedChoices
       &&['stop','length','content_filter','tool_calls','function_call'].includes(choice?.finish_reason))
      completedChoices.add(index);
    }
    if(completedChoices.size===expectedChoices)terminalFrame='CHAT_FINISH_REASON';
   }
   firstDataAt??=now();lastDataAt=now();
   const deltas=Array.isArray(frame.choices)?frame.choices.map(choice=>choice?.delta):[];
   if(deltas.some(delta=>textChars(delta?.content)>0)
      ||(frame.type==='response.output_text.delta'&&textChars(frame.delta)>0)
      ||(frame.type==='content_block_delta'&&textChars(frame.delta?.text)>0))firstTextAt??=lastDataAt;
   if(deltas.some(delta=>textChars(delta?.reasoning_content??delta?.reasoning)>0)
      ||(['response.reasoning_text.delta','response.reasoning_summary_text.delta'].includes(frame.type)
          &&textChars(frame.delta)>0)
      ||(frame.type==='content_block_delta'&&textChars(frame.delta?.thinking)>0)){
    firstReasoningAt??=lastDataAt;lastReasoningAt=lastDataAt;
   }
   if(deltas.some(delta=>delta?.tool_calls?.length)
      ||frame.type==='response.function_call_arguments.delta'
      ||(frame.type==='content_block_start'&&frame.content_block?.type==='tool_use'))firstToolAt??=lastDataAt;
   if (frame && ((Array.isArray(frame.choices)&&frame.choices.some(choice=>
     choice?.delta?.content||choice?.delta?.reasoning_content||choice?.delta?.tool_calls?.length))
     ||(typeof frame.type==='string'&&frame.type.startsWith('response.')&&frame.type.endsWith('.delta')&&frame.delta)
     ||(frame.type==='content_block_delta'&&frame.delta))) firstModelDeltaAt??=lastDataAt;
   value(frame);
  }catch{/* An unparseable event is still forwarded unchanged. */}
 }
 emit('model.request.started',{...reasoning,requestId,model,startedAt:new Date(started).toISOString(),requestSha256,requestContext,
  ...(evidenceExposure?{evidenceExposure}:{}),source:'PROVIDER_HTTP_OBSERVATION'});
 let gatewayRequestId,gatewayHttpError;
 function gatewayError(code){
  return ['runtime_deadline_exceeded','gateway_draining','gateway_shutdown','upstream_protocol_error','upstream_error_event',
   'upstream_timeout','first_packet_timeout','upstream_failure','upstream_http_error','concurrency_limit']
   .includes(code)?'GATEWAY_'+code.toUpperCase():undefined;
 }
 return {requestId,requestSha256,headers(gatewayId,errorCode){
  headersAt??=now();
  if(/^[A-Za-z0-9_-]{1,128}$/.test(gatewayId??'')){gatewayRequestId=gatewayId;gatewayHttpError=gatewayError(errorCode);}
 },observe(chunk){
  const previousTerminal=terminalFrame;
  if(chunk.length){
   const arrived=now();
   firstBodyAt??=arrived;
   if(lastBodyAt!==null)maxBodyGapMs=Math.max(maxBodyGapMs??0,arrived-lastBodyAt);
   lastBodyAt=arrived;
  }
  responseHash.update(chunk);responseBytes+=chunk.length;
  const text=decoder.decode(chunk,{stream:true});
  if(jsonBody.length<MAX)jsonBody+=text.slice(0,MAX-jsonBody.length);else observationTruncated=true;
  pending+=text;
  for(let newline;(newline=pending.indexOf('\n'))!==-1;){line(pending.slice(0,newline).replace(/\r$/,''));pending=pending.slice(newline+1);}
  if(pending.length>MAX){pending='';discardFrame=true;observationTruncated=true;}
  return terminalFrame===previousTerminal?null:terminalFrame;
 },forwarded(terminal){
  terminalForwarded=terminal;
 },finish({httpStatus=null,providerRequestId=null,errorType=null,errorCode=null,providerDispatched=httpStatus!==null?true:null}={}){
  if(finished)return;finished=true;
  decoder.decode();
  if(!usage||httpStatus>=400)try{
   const document=JSON.parse(jsonBody);
   if(!usage)value(document);
   if(httpStatus>=400)observedProviderError??=providerErrorDetails(document,secrets);
  }catch{}
  const downstreamClosedAfterCompletion=errorCode==='CORE_DISCONNECTED'&&terminalForwarded!==null
   &&httpStatus>=200&&httpStatus<300&&!streamError;
  if(downstreamClosedAfterCompletion){errorType=null;errorCode=null;}
  if(streamError&&!errorType){errorType='UpstreamStreamError';errorCode=streamError;}
  errorCode??=gatewayHttpError;
  const ended=now();
  const phase=headersAt===null?'BEFORE_HEADERS':firstBodyAt===null?'WAITING_FOR_BODY':'RESPONSE_BODY';
  const relative=at=>at===null?null:Math.max(0,at-started);
  const code=errorCode==='UPSTREAM_CONNECTION_FAILURE'&&headersAt!==null
   ?'UPSTREAM_RESPONSE_STREAM_INTERRUPTED':errorCode;
  const measured=providerUsage(usage);
  const usageStatus=measured?.totalTokens!=null?'COMPLETE'
   :[measured?.inputTokens,measured?.outputTokens,measured?.cacheReadTokens,measured?.cacheWriteTokens,measured?.reasoningTokens].some(count=>count!=null)?'PARTIAL':'UNKNOWN';
  // Keep wire diagnostics independent of native JSON parsing. Never log file contents.
  const writeCalls=[];
  for(const call of chatToolCalls.values()){
   if(call.name!=='write'||!call.id||!advertised.has('write'))continue;
   let state=call.truncated||observationTruncated?'UNOBSERVED':!call.args?'NO_ARGUMENTS':'INVALID_JSON';
   if(state==='INVALID_JSON'){
    try{
     const value=JSON.parse(call.args);
     state=!value||typeof value!=='object'||Array.isArray(value)?'NOT_OBJECT':
      !Object.keys(value).length?'EMPTY_OBJECT':
      typeof value.path==='string'&&typeof value.content==='string'?'HAS_FIELDS':'MISSING_FIELDS';
    }catch{} // A partial JSON object is never safe to replay.
   }
   writeCalls.push({id:call.id,state,bytes:call.truncated?null:Buffer.byteLength(call.args)});
  }
  if(writeCalls.length)requestContext={...requestContext,writeCalls};
  const evidenceCalls=[...chatToolCalls.values()].filter(call=>call.name===evidenceToolName).map(call=>{
   if(call.truncated||!finishedChatChoice)return {toolCallId:call.id,rawArgumentsSha256:null,argumentsSha256:null};
   let argumentsSha256=null;
   try{argumentsSha256=inputHash(JSON.parse(call.args));}catch{/* Invalid JSON is still a model decision. */}
   return {toolCallId:call.id,rawArgumentsSha256:createHash('sha256').update(call.args).digest('hex'),argumentsSha256};
  });
  const evidenceDecision=evidenceCalls.length||toolNames.has(evidenceToolName)?'SELECTED':
   !errorType&&httpStatus>=200&&httpStatus<300&&finishedChatChoice&&!opaqueChatCalls&&!observationTruncated
    &&[...chatToolCalls.values()].every(call=>advertised.has(call.name))?'NOT_SELECTED':'UNDETERMINED';
  // Missing provider usage is not proof that reasoning was disabled.
  if(requestContext && reasoning.reasoningEffort==='off'){
   const observed=lastReasoningAt!==null||measured?.reasoningTokens>0;
   requestContext={...requestContext,reasoningOffObservation:observed?'REASONING_OBSERVED':
    measured?.reasoningTokens===0?'ZERO_REPORTED':'UNKNOWN'};
  }
  emit('model.request.completed',{...reasoning,...(finishReason?{finishReason}:{}),requestId,model,providerModel,providerRequestId,usageStatus,
   startedAt:new Date(started).toISOString(),finishedAt:new Date(ended).toISOString(),durationMs:Math.max(0,ended-started),
   httpStatus,status:errorType||httpStatus===null||httpStatus>=400?'FAILED':'SUCCEEDED',errorType,
   ...(downstreamClosedAfterCompletion?{downstreamClosedAfterCompletion,terminalFrame:terminalForwarded}:{}),
   ...(gatewayRequestId?{gatewayRequestId}:{}),
   ...observedProviderError,
   ...(code?{errorCode:code,failurePhase:phase,transportErrorCode:errorCode}:{}),
   ...(lastReasoningAt!==null?{lastObservedReasoningDeltaMs:relative(lastReasoningAt)}:{}),
   nonReasoningOutputTokens:measured?.outputTokens!=null&&measured?.reasoningTokens!=null&&measured.outputTokens>=measured.reasoningTokens
    ?measured.outputTokens-measured.reasoningTokens:null,
   requestedOutputTokens:count(body?.max_completion_tokens??body?.max_output_tokens??body?.max_tokens),
   responseTiming:{headersMs:relative(headersAt),firstBodyMs:relative(firstBodyAt),lastBodyMs:relative(lastBodyAt),
    firstSseDataMs:relative(firstDataAt),lastSseDataMs:relative(lastDataAt),firstModelDeltaMs:relative(firstModelDeltaAt),
    firstTextDeltaMs:relative(firstTextAt),firstReasoningDeltaMs:relative(firstReasoningAt),
    firstToolDeltaMs:relative(firstToolAt),maxBodyGapMs,
    idleAfterLastBodyMs:lastBodyAt===null?null:Math.max(0,ended-lastBodyAt)},
   providerDispatched,usage:measured,responseBytes,observedOutput:{toolNames:[...toolNames],toolCallIds:[...toolCallIds],textProduced:producedText},
   ...(evidenceExposure?{evidenceExposure,evidenceDecision,evidenceCalls}:{}),
   responseSha256:responseHash.digest('hex'),requestSha256,requestContext,observationTruncated,source:'PROVIDER_HTTP_OBSERVATION'});
 }};
}

// Native OpenCode owns completion and compaction. Observe bytes without parsing
// them into a replacement response, including on length and provider errors.
export async function forwardModelStream({source,observation,write,signal}) {
 for await (const chunk of source) {
  signal?.throwIfAborted();
  await write(chunk,observation?.observe(chunk));
 }
}
