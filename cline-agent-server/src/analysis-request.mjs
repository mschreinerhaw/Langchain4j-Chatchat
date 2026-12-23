// Project the outbound chat copy only. Native checkpoints, tool IDs, errors and
// the first full observation remain available even if an input is read again.
const reads=new Set(['read','runtime_python_files','runtime_python_analysis_catalog',
 'runtime_python_analysis_get_api','runtime_python_analysis_get_examples',
 'runtime_python_analysis_search_docs','runtime_python_analysis_search_error']);

export function compactAnalysisRequest(body,profile){
 if(!Array.isArray(body.messages))return;
 const off=profile.requestedReasoningEffort==='off' && profile.reasoningParameter==='qwen-thinking'
   && body.enable_thinking===false;
 const calls=new Map(),seen=new Map();
 body.messages=body.messages.map(message=>{
  if(message?.role==='assistant'){
   if(Array.isArray(message.tool_calls))for(const call of message.tool_calls)
    if(typeof call?.id==='string')calls.set(call.id,call.function?.name);
   if(off && typeof message.reasoning_content==='string'){
    const {reasoning_content,...rest}=message;
    return rest;
   }
  }
  if(message?.role!=='tool'||typeof message.content!=='string'||message.content.length<512
    ||message.is_error||message.isError)return message;
  const name=calls.get(message.tool_call_id);
  if(!reads.has(name)||/error|failed|denied|unavailable/i.test(message.content))return message;
  const key=name+'\n'+message.content;
  const prior=seen.get(key);
  if(!prior){seen.set(key,message.tool_call_id);return message;}
  return {...message,content:JSON.stringify({identicalResultOf:prior,tool:name})};
 });
}
