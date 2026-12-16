import {createHash} from 'node:crypto';
import {NATIVE_EDITOR_TEXT_LIMIT} from './native-editor-schema.mjs';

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
 if(!value||Object.keys(value).some(k=>!['apiKey','baseUrl','model','maxTokens','contextWindow','imageInput','requestedReasoningEffort','reasoningEffort','reasoningParameter'].includes(k))||!['model','baseUrl','apiKey'].every(k=>typeof value[k]==='string'&&value[k].length>0)||value.model!==contract.runtimeModel.providerModel)throw Error('Runtime model binding differs');
 if(value.imageInput!==undefined&&(value.imageInput!==true||contract.engineType!=='OPENCODE'))throw Error('Invalid published image capability');
 if(value.maxTokens!==undefined&&(!Number.isSafeInteger(value.maxTokens)||value.maxTokens!==-1&&value.maxTokens<1))throw Error('Invalid published model token limit');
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

// Native tool calls and their results form an indivisible protocol unit.
// Drop only complete older groups, never unmatched calls, user goals or the
// newest exchange. Count the wire representation, including short receipts.
function trimCheckpointExchanges(messages, budget) {
 const groups=[];
 for(let i=0;i<messages.length;i++){
  const m=messages[i];
  if(m?.role!=='assistant'||!Array.isArray(m.tool_calls)||!m.tool_calls.length)continue;
  if(m.content!=null&&typeof m.content!=='string'&&
     !(Array.isArray(m.content)&&m.content.every(p=>p?.type==='text')))continue;
  const ids=new Set(m.tool_calls.map(c=>c?.id));
  if(ids.size!==m.tool_calls.length||[...ids].some(id=>typeof id!=='string'||!id))continue;
  let end=i+1;
  while(messages[end]?.role==='tool'&&ids.delete(messages[end].tool_call_id))end++;
  if(ids.size||messages[end]?.role==='tool')continue;
  groups.push({start:i,end});
  i=end-1;
 }
 if(groups.length<2)return 0;
 const sizes=messages.map(m=>m?.role==='assistant'||m?.role==='tool'?JSON.stringify(m).length+1:0);
 let excess=sizes.reduce((sum,n)=>sum+n,0)-budget;
 if(excess<=0)return 0;
 let removed=0;
 const marker={role:'assistant',content:'[… earlier tool exchanges omitted from checkpoint input …]'};
 const overhead=JSON.stringify(marker).length+1;
 const output=[];
 let cursor=0;
 for(const {start,end} of groups.slice(0,-1)){
  if(removed>=excess+overhead)break;
  for(;cursor<start;cursor++)output.push(messages[cursor]);
  if(start===groups[0].start)output.push(marker);
  const content=messages[start].content;
  if(content?.length){
   const text={role:'assistant',content};
   output.push(text);
   removed-=JSON.stringify(text).length+1;
  }
  for(;cursor<end;cursor++)removed+=sizes[cursor];
 }
 for(;cursor<messages.length;cursor++)output.push(messages[cursor]);
 messages.length=0;
 for(const m of output)messages.push(m);
 return removed-overhead;
}

// Only the copy serialized for OpenCode's checkpoint is reduced. Native history,
// work files, the active question and the required summary format remain intact.
function compactHistory(body) {
 if (!Array.isArray(body.messages)) return 0;
 // Character limits bound copied text; provider token usage is measured independently.
 let remaining = 16384, removed = 0;
 const excerpt = (text, cap) => {
  if (typeof text !== 'string') return text;
  if (text.length<=384) return text;
  const keep = Math.max(192, Math.min(remaining, cap));
  if (text.length <= keep) {
   remaining = Math.max(0, remaining-text.length);
   return text;
  }
  const marker = '\n[… omitted from checkpoint input …]\n';
  const head = Math.floor(keep * 0.6), tail = keep - head;
  const result = text.slice(0, head).replace(/[\uD800-\uDBFF]$/, '') + marker
   + text.slice(text.length - tail).replace(/^[\uDC00-\uDFFF]/, '');
  if (result.length >= text.length) return text;
  remaining = Math.max(0, remaining-keep);
  removed += text.length - result.length;
  return result;
 };
 body.messages = body.messages.slice();
 for (let i=body.messages.length-1; i>=0; i--) {
  const message=body.messages[i];
  if (message?.role !== 'tool' && message?.role !== 'assistant') continue;
  const cap=message.role==='tool'?1536:2048;
  const content=Array.isArray(message.content)
   ? message.content.map(part=>part?.type==='text'?{...part,text:excerpt(part.text,cap)}:part)
   : excerpt(message.content,cap);
  body.messages[i]={...message,content};
  if (message.role==='assistant' && Array.isArray(message.tool_calls)) {
   body.messages[i].tool_calls=message.tool_calls.map(call=>{
    const args=call?.function?.arguments;
    if (typeof args!=='string' || args.length<=1024) return call;
    // A checkpoint replays tool history, never executes it. Keep valid JSON
    // and file identity without copying entire reports/scripts into the model.
    let path;
    try { path=JSON.parse(args)?.path; } catch { return call; }
    const reduced=JSON.stringify({...(typeof path==='string' && path.length<=384?{path}:{}),
     _checkpoint:'arguments omitted',originalChars:args.length});
    if (reduced.length>=args.length) return call;
    removed+=args.length-reduced.length;
    return {...call,function:{...call.function,arguments:reduced}};
   });
  }
 }
 return removed+trimCheckpointExchanges(body.messages,16384);
}

// Keep each tool-call/result pair, but serialize identical large receipts once
// per user turn. Nothing is cached across requests or skipped at execution.
// Only normalize flat native selector arguments. Never parse and rewrite model calls.
function replayArguments(fn) {
 if (!['read','glob','grep','skill'].includes(fn.name)) return fn.arguments;
 try {
  const args=JSON.parse(fn.arguments);
  if (!args || Array.isArray(args) || typeof args!=='object' ||
      Object.values(args).some(v=>typeof v!=='string' && typeof v!=='boolean' && !Number.isSafeInteger(v)))
   return fn.arguments;
  if(fn.name==='read'){
   for(const field of ['path','filePath']){
    const value=args[field];
    if(typeof value==='string'&&/^(?:\/workspace\/|\.\/)(?:input|work|output)\//.test(value)
       && !value.split('/').includes('..'))args[field]=value.replace(/^(?:\/workspace\/|\.\/)/,'');
   }
  }
  return Object.fromEntries(Object.entries(args).sort(([a],[b])=>a<b?-1:a>b?1:0));
 } catch { return fn.arguments; }
}
// Only shorten provider history. Native events, audit hashes and workspace files stay intact.
function olderReceipt(fn,content,pressure=false){
 if(content.length<2048)return content;
 if(fn.name==='runtime_python_execute'){
  try{
   const result=JSON.parse(content), file=result.stdoutFile;
   if(result.exitCode!==0||result.stderr!==''||result.error||result.status==='FAILED'||
      typeof result.stdout!=='string'||result.stdout.length<1600||
      !/^work\/python-[a-f0-9-]{36}-stdout\.txt$/.test(file?.path)||
      !/^[a-f0-9]{64}$/.test(file.sha256)||!Number.isSafeInteger(file.bytes)||file.bytes<=4096)return content;
   const width=pressure?96:384;
   return JSON.stringify({...result,stdout:result.stdout.slice(0,width)+
    '\n[Historical preview. Read stdoutFile and verify sha256 before reuse.]\n'+result.stdout.slice(-width)});
  }catch{return content;}
 }
 if(fn.name!=='read'||/(?:error:|permission denied|not found|traceback|execution failed)/i.test(content))return content;
 let args;
 try{args=JSON.parse(fn.arguments);}catch{return content;}
 const path=args?.filePath??args?.path;
 if(typeof path!=='string'||args.offset!=null||args.limit!=null)return content;
 // Keep objective, business records and skill instructions verbatim. Only generated
 // inventories, immutable metadata and readable workspace source are eligible.
 const metadata=/^(?:\/workspace\/)?input\/data\/\d+\/(?:data-supply-manifest|source-\d+-context)\.json$/.test(path);
 const source=/^(?:\/workspace\/)?(?:work|output)\/[\w./-]+\.(?:py|html|css|[cm]?js|tsx?)$/.test(path);
 if(!metadata&&!source||path.split('/').includes('..'))return content;
 const width=pressure?96:metadata?900:512;
 if(content.length<=2*width+512)return content;
 const digest=createHash('sha256').update(content).digest('hex').slice(0,16);
 return content.slice(0,width)+'\n[Historical excerpt, receipt '+digest+
  '. Read '+path+' with offset/limit for details. '+(source?'Current file may differ.':'Keep exact references.')+']\n'+content.slice(-width);
}

// A search loop can vary its flags or description while producing the same bytes.
// Retain every command and the latest raw result. Never skip execution.
function repeatedSearch(messages){
 let last,first,run=0;
 for(let i=1;i<messages.length;i++){
  const current=messages[i],prior=messages[i-1],calls=prior?.tool_calls;
  if(current?.role!=='tool')continue;
  const fn=calls?.[0]?.function;
  if(prior?.role!=='assistant'||calls?.length!==1||!current.tool_call_id||calls[0].id!==current.tool_call_id||
     !['shell','bash'].includes(fn?.name)||typeof current.content!=='string'){
   run=0;continue;
  }
  let command;
  try{command=JSON.parse(fn.arguments)?.command;}catch{run=0;continue;}
  if(typeof command!=='string'||!/^\s*find\s/.test(command)){run=0;continue;}
  run=last?.index===i-2&&last.content===current.content?run+1:1;
  if(run===1)first=current.tool_call_id;
  if(run>=3){
   const earlier=messages[i-2];
   messages[i-2]={...earlier,content:'[Same output as '+first+']'};
   messages[i]={...current,content:current.content+'\n['+run+' consecutive find results identical]'};
  }
  last={index:i,content:current.content};
 }
}

function reduceToolReplay(body){
 if(!Array.isArray(body.messages))return false;
 const calls=new Map(),seen=new Map();
 let truncated=false;
 const recent=body.messages.filter(m=>m?.role==='assistant'&&m.tool_calls?.length).slice(-2);
 const cutoff=recent.length===2?body.messages.lastIndexOf(recent[0]):0;
 const folded=new Set(),older=[],counts=new Map();
 const messages=body.messages.map((message,index)=>{
  if(message?.role==='user'){calls.clear();seen.clear();folded.clear();counts.clear();truncated=false;}
  if(message?.role==='assistant'&&Array.isArray(message.tool_calls)){
   for(const call of message.tool_calls){
    if(typeof call?.id==='string'&&typeof call.function?.arguments==='string')
     calls.set(call.id,call.function);
   }
  }
  if(message?.role!=='tool'||typeof message.content!=='string')return message;
  const fn=calls.get(message.tool_call_id);
  if(!fn)return message;
  if(['write','edit'].includes(fn.name)&&message.content.includes('output token limit (stop reason: length)'))truncated=true;
  if(fn.name==='runtime_browser_test'){
   // A new screenshot is a new artifact. Only fold identical successful observations
   // of the same project, arguments and screenshot; keep the latest artifact locator.
   try{
    const r=JSON.parse(message.content);
    if(r.status!=='PASSED'||!Array.isArray(r.results)||!r.results.length||r.errors?.length||
       ![r.sha256,r.projectSha256].every(hash=>typeof hash==='string'&&/^[a-f0-9]{64}$/.test(hash))||
       !/^work\/preview-[a-f0-9-]+\.png$/.test(r.screenshot))return message;
    const {screenshot,...observation}=r;
    const key='browser:'+createHash('sha256').update(JSON.stringify([fn.arguments,observation])).digest('hex');
    const first=seen.get(key);
    if(!first){seen.set(key,message.tool_call_id);return message;}
    return {...message,content:JSON.stringify({status:r.status,projectSha256:r.projectSha256,
     screenshot,sha256:r.sha256,sameResultsAs:first,steps:r.results.length})};
   }catch{return message;}
  }
  if(!['read','glob','grep','skill','runtime_python_execute'].includes(fn.name))return message;
  const exploratory=['read','glob','grep'].includes(fn.name);
  if(!exploratory&&message.content.length<512)return message;
  const digest=createHash('sha256').update(message.content).digest('hex');
  const key=JSON.stringify([fn.name,replayArguments(fn),digest]);
  const count=(counts.get(key)??0)+1;
  counts.set(key,count);
  const first=seen.get(key);
  if(!first){
   seen.set(key,message.tool_call_id);
   if(index<cutoff){
    const content=olderReceipt(fn,message.content);
    if(content!==message.content){
     folded.add(message.tool_call_id);
     older.push({index,fn});
     return {...message,content};
    }
   }
   return message;
  }
  // An explicit new read must still be able to recover a previously shortened result.
  if(folded.has(first)&&index>=cutoff){seen.set(key,message.tool_call_id);return message;}
  if(exploratory&&count>=3&&index>=cutoff&&message.content.length<512){
   return {...message,content:message.content+'\n[Same observation '+count+' times. Reuse it or narrow the next query if more evidence is needed.]'};
  }
  if(message.content.length<512)return message;
  return {...message,content:'[Same result as tool call '+first+']'};
 });
 // A soft budget for recoverable previews only. Keep locators even after it is spent.
 let remaining=12288;
 for(const {index,fn} of older.reverse()){
  if(messages[index].content.length>remaining)
   messages[index].content=olderReceipt(fn,body.messages[index].content,true);
  remaining-=messages[index].content.length;
 }
 repeatedSearch(messages);
 if(messages.some((m,i)=>m!==body.messages[i]))body.messages=messages;
 return truncated;
}

// Strip generated display annotations only. Descriptions, constraints, choices and defaults
// stay intact. Never traverse example data or rewrite a property named "title".
function compactSchema(schema) {
 if (!schema || typeof schema!=='object' || Array.isArray(schema)) return schema;
 const copy={...schema};
 delete copy.$schema;
 if (typeof copy.title==='string') delete copy.title;
 if (copy.properties) copy.properties=Object.fromEntries(Object.entries(copy.properties)
   .map(([key,value])=>[key,compactSchema(value)]));
 if (copy.items) copy.items=compactSchema(copy.items);
 for(const key of ['anyOf','oneOf','allOf'])if(Array.isArray(copy[key]))copy[key]=copy[key].map(compactSchema);
 return copy;
}
// Fingerprints cover only the bundled 2.5.1 prose. Never shorten custom instructions
// or the per-user catalogue appended to the subagent definition.
const nativeDescriptions=new Map([
 ['edit',['2d71b0c3a25dacc15b17d537','Replace unique exact text; use replaceAll only for all matches. Preserve indent, omit read line numbers. LF matches existing endings; CR-only edits match bytes. Fallback tolerates typography and trailing spaces.']],
 ['read',['f32b56eed9b5c4f22f629e86','Read text, directories, PDFs or images. Ignore 1-based line prefixes. Reuse unchanged results; grep then read a targeted offset/limit range.']],
 ['write',['95008cb3f8ec278237a45d40','Create or overwrite a file and missing parents. Use edit for partial changes.']],
 ['grep',['7f673e0439d39f3baf03353a','Find literal or ripgrep regex matches with paths, lines and previews. Narrow by path/include.']],
 ['skill',['54cd97d5d5285155f2471c4c','Load a matching available or user-specified skill by ID; reuse its instructions.']],
 ['subagent',['a2fb8cd76f132be0b086c44d','Delegate with full context or reuse sessionID to join or continue. Returns immediately. Await background-result on idle by ending this turn or doing independent work; never poll or sleep. ']]
]);
function compactNativeTool(tool) {
 const fn=tool?.function;
 if(!fn?.parameters || !['read','glob','grep','skill','write','edit','subagent','runtime_python_execute',
    'runtime_browser_test','runtime_browser_chunk'].includes(fn.name))return tool;
 const parameters=compactSchema(fn.parameters);
 let description=fn.description;
 const rule=nativeDescriptions.get(fn.name);
 if(rule && typeof description==='string'){
  const prefix=fn.name==='subagent'?description.split('Available subagents:')[0]:description;
  if(createHash('sha256').update(prefix).digest('hex').startsWith(rule[0]))
   description=rule[1]+description.slice(prefix.length);
 }
 if (description===fn.description && JSON.stringify(parameters)===JSON.stringify(fn.parameters))return tool;
 return {...tool,function:{...fn,parameters,description}};
}
// Only rewrite the generated catalogue, never skill contents or conversation history.
function compactOpenCodeDiscovery(body) {
 const system = body.messages?.[0];
 if (system?.role === 'system' && typeof system.content === 'string') {
  const content = system.content.replace(/<available_skills>[\s\S]*?<\/available_skills>/, block =>
   block.replace(/<skill>\s*<id>(runtime-image-[a-f0-9]{12}-[\w-]+)<\/id>\s*<name>\1<\/name>\s*<description>([^<]*)<\/description>\s*<\/skill>/g,
    '<skill id="$1">$2</skill>'));
  if (content !== system.content) body.messages = [{...system,content}, ...body.messages.slice(1)];
 }
 // Worker permission policy never grants worktree removal, even in code mode.
 if (Array.isArray(body.tools) && (!body.tool_choice || body.tool_choice === 'auto')) {
  const available = body.tools.filter(t => t?.function?.name !== 'opencode_worktree_remove');
  const compact = available.map(compactNativeTool);
  if (compact.length && (compact.length !== body.tools.length || compact.some((t,i)=>t!==body.tools[i])))
   body.tools = compact;
 }
}

// A truncated call never executes. Reduce subsequent native section sizes,
// without replaying incomplete JSON or changing the published output budget.
function boundOpenCodeEditor(body, maxTokens, truncated) {
 if (!Array.isArray(body.tools) || !Number.isSafeInteger(maxTokens) || maxTokens < 1) return;
 const size = Math.max(1, Math.min(NATIVE_EDITOR_TEXT_LIMIT, Math.floor(maxTokens * (truncated?0.375:0.75))));
 const canEdit = body.tools.some(t => t?.function?.name === 'edit' && t.function.parameters?.properties?.newString);
 body.tools = body.tools.map(tool => {
  const fn = tool?.function, props = fn?.parameters?.properties;
  if (tool?.type !== 'function' || props?.path?.type !== 'string') return tool;
  const write = fn.name === 'write' && props.content?.type === 'string';
  const edit = fn.name === 'edit' && props.oldString?.type === 'string' && props.newString?.type === 'string';
  if (!write && !edit) return tool;
  const properties = {...props};
  function limit(field, cap) {
   const schema = props[field];
   const maxLength = Math.min(schema.maxLength ?? cap, Math.max(schema.minLength ?? 0, cap));
   properties[field] = {...schema, maxLength};
   return maxLength;
  }
  const anchor = Math.max(1, Math.floor(size / 4));
  const contract = write
   ? 'Maximum content: '+limit('content',size)+' characters per call.' +
     (canEdit ? ' For longer files write only the first section, then extend with edit in separate turns.' : '')
   : 'Maximum oldString: '+limit('oldString',anchor)+' characters; maximum newString: '+limit('newString',Math.max(1,size-anchor))+
     ' characters per call. To append, replace a short unique suffix with itself plus the next section.';
  if (fn.description?.startsWith(contract+'\n')) return tool;
  const description = contract+'\n'+(fn.description ?? '');
  return {...tool,function:{...fn,description,parameters:{...fn.parameters,properties}}};
 });
}

// Resolve limits once, before model admission, hashing and provider dispatch.
export function prepareRuntimeModelRequest(body,profile,responses,engine,headers){
 applyPublishedModelLimit(body,profile,responses,engine);
 const reasoning=applyRuntimeReasoning(body,profile,responses,engine,headers);
 const limit=responses?body.max_output_tokens:body.max_tokens;
 return {reasoning,limit:Number.isSafeInteger(limit)&&limit>0?limit:null};
}

// Compaction shares the published output ceiling with the primary turn.
// Keep that space for the checkpoint on providers with an explicit off switch.
export function applyRuntimeReasoning(body, profile, responses, engine, headers) {
 const compaction = engine === 'OPENCODE' && headers['x-runtime-opencode-compaction'] === '1';
 const switchable=engine==='OPENCODE' && !responses && profile.reasoningParameter==='qwen-thinking';
 let omittedReasoningChars=0;
 if(switchable&&Array.isArray(body.messages)){
  // Only transform the provider copy. Never strip signed blocks or other protocols'
  // mandatory reasoning, or touch the tool arguments paired with this message.
  body.messages=body.messages.map(message=>{
   if(message?.role!=='assistant'||(!message.content&&!message.tool_calls?.length))return message;
   let copy=message;
   for(const key of ['reasoning_content','reasoning']){
    if(typeof message[key]!=='string')continue;
    if(copy===message)copy={...message};
    omittedReasoningChars+=message[key].length;
    delete copy[key];
   }
   return copy;
  });
 }
 if (engine === 'OPENCODE' && !responses && !compaction) {
  compactOpenCodeDiscovery(body);
  boundOpenCodeEditor(body,body.max_tokens??profile.maxTokens,reduceToolReplay(body));
 }
 const omitted = compaction && !responses ? compactHistory(body) : 0;
 const disableThinking = switchable && (compaction || profile.requestedReasoningEffort==='off');
 if (disableThinking) {
  applyPublishedReasoning(body, {requestedReasoningEffort:'off'});
  body.enable_thinking = false;
  body.chat_template_kwargs = {...body.chat_template_kwargs,enable_thinking:false};
 } else {
  applyPublishedReasoning(body, profile, responses, engine);
 }
 return {
  ...(omittedReasoningChars?{omittedReasoningChars}:{}),
  ...(compaction ? {executionStage:'COMPACTION',checkpointOmittedChars:omitted} : {}),
  requestedReasoningEffort:profile.requestedReasoningEffort,
  reasoningEffort:disableThinking ? 'off' : profile.requestedReasoningEffort === undefined
   ? profile.reasoningEffort : profile.reasoningEffort ?? 'off',
 };
}
