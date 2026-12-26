import {createHash,randomUUID} from 'node:crypto';
import {readFileSync,lstatSync,writeFileSync,chownSync,renameSync,unlinkSync} from 'node:fs';

// Private to the isolated supervisor. Never forward the correlation key upstream.
const channels=new Map();
const suffix='.resource-receipts';
const limit=65536;
const digest=b=>createHash('sha256').update(b).digest('hex');
export function resourceChannel(configFile,uid,names){
  const key=randomUUID(), file=configFile+suffix;
  let sequence=0, active=true;
  const receipts=[];
  function publish(receipt){
    if(!active)return;
    if(receipt){
      receipts.push({...receipt,sequence:++sequence});
      if(receipts.length>12)receipts.shift();
    }
    const tmp=file+'.'+randomUUID();
    try{
      writeFileSync(tmp,JSON.stringify({sequence,receipts}),{flag:'wx',mode:0o440});
      chownSync(tmp,0,uid);
      renameSync(tmp,file);
    }catch{try{unlinkSync(tmp);}catch{}}
  }
  publish();
  channels.set(key,{names,publish});
  return {key,close(){active=false;channels.delete(key);try{unlinkSync(file);}catch{}}};
}

export function resourceReceipt(tool,status,raw){
  let body;
  try{body=JSON.parse(raw);}catch{}
  const result=body?.result;
  const error=body?.error;
  const failed=status>=400||!!error||result?.isError===true;
  const content=result?.content;
  const text=JSON.stringify(content??error??null);
  return {tool,httpStatus:status,state:failed?'FAILED':Array.isArray(content)?'RETURNED':'UNCONFIRMED',
    bytes:Buffer.byteLength(raw),sha256:digest(raw),
    ...(Number.isInteger(error?.code)?{rpcCode:error.code}:{}),
    ...(text!=='null'?{content:text.slice(0,2600),truncated:text.length>2600}:{})};
}

// Observe bytes on the existing authenticated transport. No retry or extra request.
export function observeResource(key,req,upstream){
  const channel=channels.get(key);
  if(!channel)return;
  let input='',tool,completed=false;
  req.on('data',chunk=>{if(input.length<=limit)input+=chunk.toString('latin1');});
  req.on('end',()=>{
    try{
      const call=JSON.parse(input);
      if(call.method==='tools/call' && channel.names.includes(call.params?.name))tool=call.params.name;
    }catch{}
  });
  function finish(receipt){
    if(completed||!tool)return;
    completed=true;
    channel.publish({tool,...receipt});
  }
  upstream.once('error',()=>finish({state:'TRANSPORT_ERROR'}));
  upstream.prependOnceListener('response',reply=>{
    const chunks=[],hash=createHash('sha256');
    let size=0;
    reply.on('data',chunk=>{size+=chunk.length;hash.update(chunk);if(size<=limit)chunks.push(chunk);});
    reply.once('aborted',()=>finish({state:'INTERRUPTED'}));
    reply.once('end',()=>finish(size<=limit?resourceReceipt(tool,reply.statusCode,Buffer.concat(chunks)):
      {state:reply.statusCode>=400?'FAILED':'UNCONFIRMED',httpStatus:reply.statusCode,bytes:size,sha256:hash.digest('hex'),truncated:true}));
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
      const receipts=pending.map(({content,...item})=>content&&part.text.includes(content)?item:{...item,content});
      while(receipts.length>1&&Buffer.byteLength(JSON.stringify(receipts))>8192)receipts.shift();
      part.text+='\n[runtime.resource-receipts.v1] '+JSON.stringify({scope:'session_window',count,omitted:count-receipts.length,receipts});
      return true;
    }
  };
}
