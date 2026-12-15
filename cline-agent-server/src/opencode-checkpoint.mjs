// Local extractive fallback for OpenCode 2.5.1's internal checkpoint only.
// The provider receipt always describes the original stream, including length.
// Never reuse truncated output, replay a tool or infer task completion.
function excerpt(message,limit) {
 const content=message?.content;
 const text=Array.isArray(content)?content.filter(p=>p?.type==='text' && typeof p.text==='string')
  .map(p=>p.text).join('\n'):content;
 if(typeof text!=='string'||!text.trim())return '';
 const clipped=text.length<=limit?text:text.slice(0,limit/2)+' … '+text.slice(-limit/2);
 return JSON.stringify(clipped).replaceAll('<','\\u003c').replaceAll('>','\\u003e');
}

export function transcriptCheckpoint(messages){
 // The last user-role item is OpenCode's checkpoint template, not a user goal.
 if(!Array.isArray(messages)||messages.at(-1)?.role!=='user')return;
 const history=messages.slice(0,-1);
 const users=history.filter(m=>m?.role==='user');
 const objective=excerpt(users[0],2048);
 if(!objective)return;
 const latest=users.length>1?excerpt(users.at(-1),1024):'';
 const assistant=history.findLast(m=>m?.role==='assistant'&&typeof m.content==='string'&&m.content.trim());
 const files=new Set();
 for(let i=history.length-1;i>=0&&files.size<8;i--){
  const m=history[i];
  if(m?.role!=='assistant'||!Array.isArray(m.tool_calls))continue;
  for(const call of m.tool_calls){
   if(!['write','edit','read'].includes(call?.function?.name))continue;
   let path;
   try{path=JSON.parse(call.function.arguments)?.path;}catch{continue;}
   if(typeof path==='string' && /^(?:\/workspace\/)?(?:work|output|input)\/[\p{L}\p{N}_./ -]{1,180}$/u.test(path)
      && !path.split('/').includes('..'))files.add(path);
   if(files.size===8)break;
  }
 }
 return ['## Objective','- User transcript excerpt: '+objective,
  '## Requirements',latest?'- Latest user excerpt: '+latest:'- (none recorded separately)',
  '## Work State','### Active','- Local transcript excerpts only. Model summary exceeded its output limit. Progress is unverified.',
  ...(assistant?['- Earlier assistant text (unverified): '+excerpt(assistant,768)]:[]),
  '## Next Move','1. (not recorded)',
  ...(files.size?['## Relevant Files',...[...files].map(p=>'- '+JSON.stringify(p)+' (referenced by a tool call; existence unverified)')]:[])
 ].join('\n');
}

// Buffer only a bounded internal SSE summary. On overflow, forward the entire
// original response, including all buffered bytes. No recovery on transport errors.
export async function forwardCheckpoint({source,body,observation,write,signal}){
 const parts=[];
 let bytes=0,pass=false,terminal;
 for await(const chunk of source){
  signal.throwIfAborted();
  const end=observation.observe(chunk);
  terminal=end??terminal;
  bytes+=chunk.length;
  if(!pass && bytes<=4*1024*1024){parts.push(chunk);continue;}
  if(!pass){pass=true;await write(Buffer.concat(parts),end?undefined:terminal);parts.length=0;}
  await write(chunk,end);
 }
 signal.throwIfAborted();
 if(pass)return;
 const limit=observation.checkpointLimit();
 const content=limit && transcriptCheckpoint(body.messages);
 if(!content)return write(Buffer.concat(parts),terminal);
 const chunk={id:'chatcmpl-local-'+observation.requestId,object:'chat.completion.chunk',
  created:Math.floor(Date.now()/1000),model:body.model};
 const frame=(delta,finish_reason)=>'data: '+JSON.stringify({...chunk,choices:[{index:0,delta,finish_reason}],
  ...(finish_reason&&limit.usage?{usage:limit.usage}:{})})+'\n\n';
 const data=frame({role:'assistant',content},null)+frame({},'stop')+'data: [DONE]\n\n';
 await write(Buffer.from(data),terminal);
 observation.checkpointReplaced();
}
