import {parentPort,workerData} from 'node:worker_threads';
import {History} from './history.js';
import {HistoryCapture} from './history-capture.js';
import {GatewayError} from './config.js';
import {ZodError} from 'zod';

const port=parentPort!;
const key=Buffer.from(workerData.key);
const history=new History(workerData.file,key,workerData.clients);
function state(){
  port.postMessage({policy:history.policy,principals:history.principalsByClient,paused:history.stats.paused});
}
state();
const timer=setInterval(state,60000).unref();

function write(m:any){
  const items=JSON.parse(m.events);
  const capture=new HistoryCapture(key,m.client,items.shift()?.[2]??{},m.principal);
  let input:number[]=[],output:number[]=[];
  for(const [type,ms,v,stream,protocol] of items){
    if(type==='start'){capture.start(v,protocol);input=[];output=[];}
    else if(type==='raw'){capture.raw(v,stream);input.push(ms);}
    else if(type==='output'){capture.output(v,stream);output.push(ms);}
    else{capture.event(type,v);input.push(ms);if(type==='done')output.push(ms);}
  }
  const {trace,metrics}=m;
  const row=capture.finish(m.id,m.model,trace?.sessionId,trace?.requestId,metrics);
  row.time=m.started;
  if(m.limited)row.inbound.limited=row.upstream.limited=row.gateway.limited=true;
  if(row.inbound.stream){
    row.upstream.ms=input.slice(0,row.upstream.events.length);
    row.gateway.ms=output.slice(0,row.gateway.events.length);
  }
  if(m.deepUntil>Date.now()){
    const {firstTokenMs,upstreamHeadersMs,requestBytes,elapsedMs}=metrics;
    row.diagnostic={firstTokenMs,upstreamHeadersMs,requestBytes,elapsedMs};
  }
  history.save(row,m.model);
}
port.on('message',async m=>{
  if(m.id){
    try{write(m);port.postMessage({id:m.id});}
    catch(e){
      const reason=e instanceof Error&&['disk','quota','oversize'].includes(e.message)?e.message:'storage';
      port.postMessage({id:m.id,failure:reason});
      if(reason==='disk')state();
    }
    return;
  }
  const {serial,action,body,actor,params}=m;
  try{
    let result;
    if(action==='close'){clearInterval(timer);history.close();}
    else if(action==='audit')history.audit(...body as Parameters<History['audit']>);
    else if(action==='once'){
      if(history.policy.version===body.version)history.claim(body.client,body.model,body.trace);
      state();
    }else{
      result=await history.execute(action,action==='import'?Buffer.from(body):body,actor,params);
      if(action==='policy'||action==='clean')state();
    }
    port.postMessage({serial,result});
  }catch(e){
    const known=e instanceof GatewayError;
    port.postMessage({serial,status:known?e.status:e instanceof ZodError?400:503,error:known?e.message:'捕获参数无效或存储不可用'});
  }
});
