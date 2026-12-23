/** Resolve a task's signed model only through the deployment's fixed Java authority.
 * Credentials stay in the root-owned broker record, never in a Worker grant.
 */
export async function resolveRuntimeModel(contract,authority,grant,{fetchImpl=fetch}={}){
 const url=new URL(authority);
 if(!['http:','https:'].includes(url.protocol)||url.username||url.password||url.search||url.hash)throw Error('Invalid fixed model authority');
 const response=await fetchImpl(url,{method:'POST',headers:{Authorization:'Bearer '+grant},redirect:'manual',signal:AbortSignal.timeout(Math.max(1,Math.min(30000,contract.expiresAt-Date.now())))});
 if(response.status!==200)throw Object.assign(Error('Runtime model authority rejected task: HTTP '+response.status),{status:response.status});
 const chunks=[];let size=0;
 for await(const chunk of response.body){size+=chunk.length;if(size>32768)throw Error('Model connection byte budget exceeded');chunks.push(Buffer.from(chunk));}
 let value;try{value=JSON.parse(Buffer.concat(chunks).toString());}catch{throw Error('Invalid model authority response');}
 if(!value||Object.keys(value).some(k=>!['apiKey','baseUrl','model','routeOnly','maxTokens','openCodeRegularTokens','openCodeCompactionTokens','contextWindow','imageInput','requestedReasoningEffort','reasoningEffort','reasoningParameter'].includes(k))||!['model','baseUrl','apiKey'].every(k=>typeof value[k]==='string'&&value[k].length>0)||value.model!==contract.runtimeModel.providerModel)throw Error('Runtime model binding differs');
 if(value.routeOnly!==undefined && (value.routeOnly!==true || contract.engineType!=='OPENCODE'))throw Error('Invalid routing mode');
 if(value.imageInput!==undefined&&(value.imageInput!==true||contract.engineType!=='OPENCODE'))throw Error('Invalid published image capability');
 if(value.maxTokens!==undefined&&(!Number.isSafeInteger(value.maxTokens)||value.maxTokens!==-1&&value.maxTokens<1))throw Error('Invalid published model token limit');
 for(const cap of [value.openCodeRegularTokens,value.openCodeCompactionTokens]){
  if(cap!==undefined&&(contract.engineType!=='OPENCODE'||!Number.isSafeInteger(cap)||cap<1))throw Error('Invalid OpenCode stage output limit');
 }
 if(value.contextWindow!==undefined&&(!Number.isSafeInteger(value.contextWindow)||value.contextWindow<=Math.max(0,value.maxTokens??0)))throw Error('Invalid published model context window');
 const requested=value.requestedReasoningEffort,effective=value.reasoningEffort;
 const format=value.reasoningParameter;
 if(requested!==undefined&&!['auto','off','minimal','low','medium','high','xhigh'].includes(requested)
  ||format!==undefined&&!(requested==='off'&&format==='qwen-thinking')&&!validEffort(format,effective)
  ||effective!==undefined&&(!requested||!validEffort(format??'standard',effective))
  ||requested==='off'&&effective!==undefined
  ||effective!==undefined&&requested!=='auto'&&format===undefined&&requested!==effective)
   throw Error('Invalid frozen model reasoning');
 const upstream=new URL(value.baseUrl);
 if(!['http:','https:'].includes(upstream.protocol)||upstream.username||upstream.password||upstream.search||upstream.hash)throw Error('Invalid published model endpoint');
 return value;
}

/** Apply the authorized publication after Core builds its request. -1 omits a provider cap. */
export function applyPublishedModelLimit(body,profile,responses=false,engine){
 if(profile.maxTokens===undefined)return body;
 if(!Number.isSafeInteger(profile.maxTokens)||profile.maxTokens!==-1&&profile.maxTokens<1)throw Error('Invalid published model token limit');
 // The publication is a ceiling. Preserve smaller native per-stage budgets.
 const limits=engine==='OPENCODE'?[body.max_tokens,body.max_completion_tokens,body.max_output_tokens]
  .filter(n=>Number.isSafeInteger(n)&&n>0):[];
 if(profile.maxTokens>0)limits.push(profile.maxTokens);
 delete body.max_tokens;delete body.max_completion_tokens;delete body.max_output_tokens;
 if(limits.length)body[responses?'max_output_tokens':'max_tokens']=Math.min(...limits);
 return body;
}

function validEffort(format,effort){
 if(format==='hunyuan-template')return ['no_think','low','high'].includes(effort);
 if(format==='deepseek-thinking')return ['low','high','max'].includes(effort);
 return (format==='standard'||format==='qwen-thinking'&&effort!=='no_think')&&['none','minimal','low','medium','high','xhigh','max','no_think'].includes(effort);
}

/** A task with a frozen preference owns the provider parameter, not the Worker. */
export function applyPublishedReasoning(body,profile,responses=false,engine){
 if(profile.requestedReasoningEffort===undefined)return body;
 const off=engine==='OPENCODE' && profile.requestedReasoningEffort==='off' && !responses;
 const explicitSwitch=off && typeof body.enable_thinking==='boolean';
 const templateSwitch=off && typeof body.chat_template_kwargs?.enable_thinking==='boolean';
 delete body.reasoning_effort;
 delete body.reasoning;
 const effort=profile.reasoningEffort,format=profile.reasoningParameter;
 if(body.chat_template_kwargs&&typeof body.chat_template_kwargs==='object'){
  delete body.chat_template_kwargs.reasoning_effort;
  delete body.chat_template_kwargs.enable_thinking;
 }
 delete body.thinking;
 delete body.enable_thinking;
 delete body.thinking_budget;
 if(effort===undefined){
  // Preserve the protocol's explicit switch when it exists. Never infer a
  // provider capability from a model name or emit an unsupported extension.
  if(explicitSwitch)body.enable_thinking=false;
  if(templateSwitch)body.chat_template_kwargs.enable_thinking=false;
  return body;
 }
 if(!validEffort(format??'standard',effort))throw Error('Invalid provider reasoning configuration');
 if(format==='hunyuan-template'){
  if(responses)throw Error('Hunyuan reasoning requires Chat Completions');
  body.chat_template_kwargs={...body.chat_template_kwargs,reasoning_effort:effort};
 }else if(responses){
  body.reasoning={effort};
 }else{
  body.reasoning_effort=effort;
  if(format==='deepseek-thinking')body.thinking={type:'enabled'};
  if(format==='qwen-thinking'){
   body.enable_thinking=effort!=='none';
  }
 }
 return body;
}

// Resolve limits once, before model admission, hashing and provider dispatch.
// Apply field bounds to the tools remaining after task-specific filtering.
// A schema bound guides generation, it is not permission to use a partial call.
function boundAnalysisWrites(tools, limit, policy) {
 if(!Array.isArray(tools)||!Number.isSafeInteger(limit)||limit<1)return;
 const definitions=tools.filter(t=>t?.type==='function').map(t=>t.function??t);
 const chunk=definitions.find(t=>t.name==='runtime_browser_chunk');
 const section=chunk?.parameters?.properties?.content?.maxLength;
 if(!Number.isSafeInteger(section)||section<1)return;
 const bound=Math.min(section,policy?.recommendedChunkTokens??section,Math.max(1,Math.floor(limit/2)));
 for(const tool of definitions){
  const field=tool.name==='runtime_python_execute'?'source':
   ['write','runtime_browser_chunk'].includes(tool.name)?'content':null;
  const value=field&&tool.parameters?.properties?.[field];
  if(value?.type==='string'&&(value.maxLength===undefined||value.maxLength>bound))value.maxLength=bound;
  if(tool.name==='write' && value?.type==='string' && chunk.parameters.properties.part && chunk.parameters.properties.final){
   const hint='For long new files supported by runtime_browser_chunk';
   if(!value.description?.includes(hint)){
    value.description=[value.description,
     hint+', repeat path on every call, one short part starting at 1, final=true only on the last. After truncation omit content to check saved progress.']
     .filter(Boolean).join(' ');
   }
  }
 }
}

export function prepareRuntimeModelRequest(body,profile,responses,engine,headers,policy){
 // The classification turn returns text only. Leave tools on subsequent execution turns.
 if(engine==='OPENCODE' && profile.routeOnly===true){
  delete body.tools;
  delete body.tool_choice;
  delete body.parallel_tool_calls;
 }
 const nativeLimit=[body.max_tokens,body.max_completion_tokens,body.max_output_tokens]
  .filter(n=>Number.isSafeInteger(n)&&n>0).sort((a,b)=>a-b)[0];
 const stageLimit=engine==='OPENCODE'
  ? headers?.['x-runtime-opencode-compaction']==='1'?profile.openCodeCompactionTokens:profile.openCodeRegularTokens
  : undefined;
 // Never expand a native request or the Java task budget.
 applyPublishedModelLimit(body,stageLimit===undefined?profile:{
  ...profile,maxTokens:profile.maxTokens>0?Math.min(profile.maxTokens,stageLimit):stageLimit
 },responses,engine);
 const reasoning=applyRuntimeReasoning(body,profile,responses,engine,headers);
 const limit=responses?body.max_output_tokens:body.max_tokens;
 if(engine==='OPENCODE' && reasoning.executionStage!=='COMPACTION')boundAnalysisWrites(body.tools,limit,policy);
 if(reasoning.executionStage==='COMPACTION'){
  if(nativeLimit!==undefined)reasoning.nativeMaxOutputTokens=nativeLimit;
  if(limit!==undefined)reasoning.maxOutputTokens=limit;
 }
 return {reasoning,limit:Number.isSafeInteger(limit)&&limit>0?limit:null};
}

export function applyRuntimeReasoning(body, profile, responses, engine, headers) {
 const compaction = engine === 'OPENCODE' && headers['x-runtime-opencode-compaction'] === '1';
 const switchable=engine==='OPENCODE' && !responses && profile.reasoningParameter==='qwen-thinking';
 // The marker is telemetry only. Native messages and history remain intact.
 const disableThinking = switchable && profile.requestedReasoningEffort==='off';
 if (disableThinking) {
  applyPublishedReasoning(body, {requestedReasoningEffort:'off'});
  body.enable_thinking = false;
  body.chat_template_kwargs = {...body.chat_template_kwargs,enable_thinking:false};
 } else {
  applyPublishedReasoning(body, profile, responses, engine);
 }
 return {
  ...(compaction ? {executionStage:'COMPACTION'} : {}),
  requestedReasoningEffort:profile.requestedReasoningEffort,
  reasoningEffort:disableThinking ? 'off' : profile.requestedReasoningEffort === undefined
   ? profile.reasoningEffort : profile.reasoningEffort ?? 'off',
 };
}
