// Project only rejected, empty native write pairs in outbound Chat Completions.
// The native transcript, tool schema, execution ledger and latest receipt stay intact.
function rejection(messages,i){
 const assistant=messages[i],reply=messages[i+1];
 if(assistant?.role!=='assistant'||assistant.tool_calls?.length!==1||reply?.role!=='tool')return;
 const call=assistant.tool_calls[0];
 if(!call?.id||call.id!==reply.tool_call_id||call.function?.name!=='write')return;
 let args=call.function.arguments;
 try{if(typeof args==='string')args=JSON.parse(args);}catch{return;}
 if(!args||typeof args!=='object'||Array.isArray(args)||Object.keys(args).length)return;
 let text=Array.isArray(reply.content)?reply.content.map(p=>p?.text??'').join(''):reply.content;
 if(typeof text!=='string')return;
 if(text.trimStart().startsWith('{')){
  try{
   const envelope=JSON.parse(text);
   if(typeof envelope?.error?.message!=='string'||envelope.content?.length)return;
   text=envelope.error.message;
  }catch{return;}
 }
 if(text.includes('Invalid arguments for tool "write"')&&text.includes('path: Missing key')&&text.includes('content: Missing key'))
  return {id:call.id,kind:'MISSING_FIELDS'};
 if(/tool call was not executed because the output token limit/i.test(text))
  return {id:call.id,kind:'OUTPUT_LIMIT'};
}

export function reviewWriteHistory(body,wire=new Map()){
 const {messages,tools}=body;
 const required=Array.isArray(tools)&&tools.find(t=>t?.function?.name==='write')?.function.parameters?.required;
 if(!Array.isArray(messages)||!Array.isArray(required)||!required.includes('path')||!required.includes('content'))return;
 const skip=new Set(),seen=new Set();
 let current;
 for(let i=messages.length-2;i>=0;i--){
  const m=messages[i];
  if(m.role==='user')break;
  const hit=rejection(messages,i);
  if(!hit)continue;
  if(i===messages.length-2)current=hit;
  // Truncation receipts may carry unique input excerpts even with empty native arguments.
  if(hit.kind==='MISSING_FIELDS'&&seen.has(hit.kind)&&!m.content&&!m.reasoning_content&&!m.reasoning&&!m.function_call){
   skip.add(i);skip.add(i+1);
  }
  seen.add(hit.kind);
 }
 if(!current&&!skip.size)return;
 const projected=messages.filter((_,i)=>!skip.has(i));
 const source=wire.get(current?.id);
 if(current){
  const cause=current.kind==='OUTPUT_LIMIT'?
   'The output limit interrupted the write. Reuse existing results or generate the file with a shorter complete program.':
   source?.state==='HAS_FIELDS'?
    'The provider returned fields but native validation received an empty object. Check the file state and consider another method.':
    'An empty object cannot create a file. Supply both required strings in one JSON object using the real destination and file text, e.g. {"path":"<destination>","content":"<text>"}; do not send placeholders.';
  const at=projected.findIndex(m=>!['system','developer'].includes(m.role));
  projected.splice(at,0,{role:'system',content:'Native write was not executed. '+cause+
    (skip.size?' '+skip.size/2+' earlier empty rejections folded. Avoid repeating the unchanged call.':'')});
 }
 body.messages=projected;
 return {current:!!current,folded:skip.size/2,toolCallId:current?.id,kind:current?.kind,wireState:source?.state,finishReason:source?.finish};
}
