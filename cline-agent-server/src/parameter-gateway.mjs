import {createHash,randomUUID} from 'node:crypto';
import {StringDecoder} from 'node:string_decoder';
import {appendFileSync,mkdirSync,lstatSync} from 'node:fs';

const channels=new Map();
const hash=s=>createHash('sha256').update(s).digest('hex');
const max=262144;
const modes=['monitor','checkpoint','assist'];
export function bindParameters(configFile,session,limit,mode){
 if(!modes.includes(mode))return;
 const root=configFile+'.args';
 try{mkdirSync(root,{mode:0o711});}catch(e){if(e.code!=='EEXIST')throw e;}
 const st=lstatSync(root);
 if(!st.isDirectory()||st.uid!==0||(st.mode&0o022))throw Error('Invalid parameter store');
 const key=randomUUID();
 channels.set(key,{root,session,limit,mode,wire:new Map()});
 return {key,close:()=>channels.delete(key)};
}
function log(ctx,event){
 try{
  const path=ctx.root+'/audit.jsonl';
  if(lstatSync(path,{throwIfNoEntry:false})?.size>1048576)return;
  appendFileSync(path,JSON.stringify(event)+'\n',{mode:0o600});
 }catch{} // Observation cannot break native streaming.
}
function classify(item,reason){
 if(item.oversize)return 'OVER_LIMIT';
 if(!item.raw)return 'NO_ARGUMENT_DELTA';
 try{
  const value=JSON.parse(item.raw);
  if(!value||typeof value!=='object'||Array.isArray(value))return 'NOT_OBJECT';
  return Object.keys(value).length?'COMPLETE':'EMPTY_OBJECT';
 }catch{return reason==='length'?'TRUNCATED':reason==='disconnect'?'INTERRUPTED':'INVALID_JSON';}
}

// Chat Completions SSE. Keep distinct buffers for interleaved choices and parallel calls.
export function observer(onClose){
 const decoder=new StringDecoder('utf8'),calls=new Map(),reasons=new Map();
 let pending='',closed=false,done=false,usage;
 function line(s){
  if(!s.startsWith('data:'))return;
  const data=s.slice(5).trim();
  if(data==='[DONE]'){done=true;return;}
  let frame;
  try{frame=JSON.parse(data);}catch{return;}
  if(Number.isSafeInteger(frame?.usage?.completion_tokens))usage=frame.usage.completion_tokens;
  for(const choice of frame?.choices??[]){
   const i=choice.index??0;
   if(choice.finish_reason)reasons.set(i,choice.finish_reason);
   for(const t of choice.delta?.tool_calls??[]){
    const key=i+'/'+(t.index??0);
    if(!calls.has(key)&&calls.size>=16)continue;
    const item=calls.get(key)??{i,raw:'',count:0,bytes:0};
    calls.set(key,item);
    if(typeof t.id==='string')item.id=t.id.slice(0,160);
    if(typeof t.function?.name==='string')item.name=t.function.name.slice(0,160);
    const frag=t.function?.arguments;
    if(typeof frag!=='string')continue;
    item.count++;item.bytes+=Buffer.byteLength(frag);
    if(item.bytes>max){item.oversize=true;item.raw='';continue;}
    item.raw+=frag;
   }
  }
 }
 return {push(chunk){
  if(closed)return;
  pending+=decoder.write(chunk);
  let n;
  while((n=pending.indexOf('\n'))!==-1){
   const value=pending.slice(0,n);pending=pending.slice(n+1);line(value);
  }
  if(pending.length>max*2)pending='';
 },end(){
  if(closed)return;closed=true;
  line(pending+decoder.end());
  for(const item of calls.values()){
   const reason=reasons.get(item.i)??(done?'unknown':'disconnect');
   onClose(item,classify(item,reason),reason,usage);
  }
 }};
}

// Only classify machine receipts for their matching tool call. Never promote cell
// text, captured SQL, user messages or tool output to system instructions.
function compareNext(ctx,messages){
 for(const m of messages.slice(-24)){
  if(m.role!=='assistant'||!Array.isArray(m.tool_calls))continue;
  for(const call of m.tool_calls){
   const before=ctx.wire.get(call?.id);
   if(!before||call.function?.name!==before.name)continue;
   const next=call.function.arguments;
   let shape='MISSING';
   try{
    const value=typeof next==='string'?JSON.parse(next):next;
    if(value&&typeof value==='object')shape=Object.keys(value).length?'POPULATED':'EMPTY_OBJECT';
   }catch{shape='UNPARSEABLE';}
   log(ctx,{phase:'next',id:call.id,name:before.name,wire:before.state,shape,
    exact:typeof next==='string'&&hash(next)===before.digest,argumentBytes:typeof next==='string'?Buffer.byteLength(next):null});
   ctx.wire.delete(call.id);
  }
 }
}
export function monitorReply(ctx,reply){
 if(!ctx||reply.statusCode!==200||!String(reply.headers['content-type']).includes('text/event-stream'))return;
 const listener=observer((item,state,reason,usage)=>{
  try{

   const required=ctx.tools.get(item.name)?.parameters?.required;
   if(state==='COMPLETE'&&Array.isArray(required)){
    const args=JSON.parse(item.raw);
    if(required.some(k=>!Object.hasOwn(args,k)))state='MISSING_REQUIRED';
   }
   if(state==='COMPLETE'&&reason==='length')state='AT_LIMIT_VERIFY_STATE';
   if(item.id&&item.name){
    if(ctx.wire.size>=128)ctx.wire.delete(ctx.wire.keys().next().value);
    ctx.wire.set(item.id,{name:item.name,state,digest:hash(item.raw)});
   }
   log(ctx,{id:item.id,name:item.name,state,reason,requiredCount:required?.length,usage,fragments:item.count,bytes:item.bytes,limit:ctx.limit});
  }catch{log(ctx,{state:'OBSERVATION_ERROR'});}
 });
 reply.on('data',chunk=>{try{listener.push(chunk);}catch{}});
 const end=()=>{try{listener.end();}catch{}};
 reply.once('end',end);reply.once('close',end);
}

// The credential and channel are removed at the worker boundary.
export function captureRequest(req,key,forward){
 const channel=channels.get(key);
 if(!channel||req.url!=='/model/v1/chat/completions'||req.headers['x-runtime-opencode-compaction']==='1')return false;
 const chunks=[];
 let size=0,stream;
 req.on('data',chunk=>{
  if(stream){stream.write(chunk);return;}
  size+=chunk.length;chunks.push(chunk);
  if(size>8388608){
   stream=forward();
   for(const c of chunks)stream.write(c);
   chunks.length=0;
  }
 });
 req.on('end',()=>{
  if(stream)return stream.end();
  const original=Buffer.concat(chunks);
  let ctx;
  try{
   const body=JSON.parse(original);
   if(body.stream===true&&Array.isArray(body.tools)&&Array.isArray(body.messages)){
    const tools=new Map(body.tools.filter(t=>t.type==='function'&&t.function?.name).map(t=>[t.function.name,t.function]));
    ctx={...channel,tools,limit:Math.min(...[channel.limit,body.max_tokens,body.max_completion_tokens].filter(n=>Number.isSafeInteger(n)&&n>0))};
    compareNext(ctx,body.messages);
   }
  }catch{}
  forward(ctx,original.length).end(original);
 });
 return true;
}
