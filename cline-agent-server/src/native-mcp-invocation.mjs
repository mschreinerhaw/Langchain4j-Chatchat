import {inputHash} from './business/native-context.mjs';
import {closeSync,fsyncSync,mkdirSync,openSync,readFileSync,writeFileSync} from 'node:fs';
import {dirname} from 'node:path';

export function persistExecutionIntent(path,argumentsSha256){
 const directory=dirname(path);
 mkdirSync(directory,{recursive:true,mode:0o700});
 const parent=openSync(dirname(directory),'r');
 try{fsyncSync(parent);}finally{closeSync(parent);}
 writeFileSync(path,argumentsSha256,{flag:'wx',mode:0o600,flush:true});
 const dir=openSync(directory,'r');
 try{fsyncSync(dir);}finally{closeSync(dir);}
}

export function hasMatchingExecutionIntent(path,argumentsSha256){
 try{persistExecutionIntent(path,argumentsSha256);return false;}
 catch(e){
  if(e.code!=='EEXIST')throw e;
  if(readFileSync(path,'utf8')!==argumentsSha256)
   throw Object.assign(Error('Native execution intent does not match invocation'),{status:409});
  return true;
 }
}

export function matchNativeMcpInvocation(context,native,events,tool,args,prefix='tenant_data__'){
 if(!context||!native||!['running','awaiting_permission'].includes(native.status)
    ||typeof context.nativeToolCallId!=='string'||!context.nativeToolCallId
    ||typeof context.nativeSessionId!=='string'||!context.nativeSessionId
    ||context.nativeSessionId!==native.nativeSessionId||context.epoch!==native.epoch
    ||typeof native.sessionId!=='string'||!native.sessionId
    ||typeof native.taskId!=='string'||!native.taskId
    ||typeof native.epoch!=='string'||!native.epoch) return null;
 const hash=inputHash(args??{});
 const start=events.find(e=>e.eventType==='tool.started'&&e.sessionId===native.sessionId
    &&e.epoch===native.epoch&&e.taskId===native.taskId
    &&e.payload?.toolCallId===context.nativeToolCallId
    &&e.payload?.toolName===prefix+tool&&inputHash(e.payload.input??{})===hash);
 if(!start)return null;
 return {coreSessionId:native.nativeSessionId,workerSessionId:native.sessionId,
    epoch:native.epoch,roundId:native.taskId,toolCallId:context.nativeToolCallId,
    toolName:tool,argumentsSha256:hash,sourceEventId:start.eventId};
}
