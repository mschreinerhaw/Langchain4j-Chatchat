import {execFile} from 'node:child_process';
import {inputHash} from '../src/business/native-context.mjs';
import {evidenceServerName,evidenceToolName} from '../src/analysis-evidence-mcp.mjs';

// The tool-start event supplies the exact, authorized arguments. The host
// receipt binds them to the same session and input manifest.
export function trustedBoundReceipts(session) {
 const starts=new Map(), receipts=[];
 for(const event of session.journal.readAfter()){
  if(event.sessionId!==session.id||event.epoch!==session.epoch)continue;
  const data=event.payload;
  if(event.eventType==='tool.started'&&data?.toolName===evidenceToolName){
   starts.set(event.eventId,event);
   continue;
  }
  if(event.eventType!=='evidence.checked'||!data)continue;
  const start=starts.get(data.sourceEventId);
  if(!start||data.workerSessionId!==session.id||data.epoch!==session.epoch
     ||data.roundId!==start.taskId||data.roundId!==event.taskId
     ||evidenceServerName+'__'+data.toolName!==evidenceToolName||data.toolCallId!==start.payload.toolCallId
     ||data.argumentsSha256!==inputHash(start.payload.input??{})
     ||data.result?.schemaVersion!=='analysis.evidence-tool.v1'||data.receiptSha256!==inputHash(data.result)
     ||!Array.isArray(data.result.candidates)||!data.result.candidates.some(item=>item.status==='MATCH')
     ||!/^([a-f0-9]{64})$/.test(data.manifestSha256))continue;
  receipts.push({manifestSha256:data.manifestSha256,request:start.payload.input,result:data.result});
 }
 return receipts;
}

export function validateBoundDelivery(session, config, artifacts){
 const commandInput=JSON.stringify({artifacts:artifacts.filter(({type})=>type==='RESULT'||type==='REPORT'),
  receipts:config.coreUid===undefined?[]:trustedBoundReceipts(session),required:config.requireEvidenceBoundResults===true});
 if(Buffer.byteLength(commandInput)>1048576)throw Error('Evidence validation input exceeds limit');
 return new Promise((resolve,reject)=>{
  const child=execFile('/usr/local/bin/python3',['-I','-B','-m','analysis_sdk.bound_results',
   '--catalog',config.analysisMetadataPath],{
   cwd:session.workspace,uid:config.coreUid,gid:config.coreGid,timeout:30000,killSignal:'SIGKILL',
   maxBuffer:65536,env:{PATH:'/usr/local/bin:/usr/bin:/bin',LANG:'C.UTF-8',OPENBLAS_NUM_THREADS:'1',POLARS_MAX_THREADS:'1'}
  },(error,stdout)=>{
   if(error){reject(error);return;}
   try{
    const value=JSON.parse(stdout);
    if(!['PASSED','FAILED','NOT_APPLICABLE'].includes(value.status)||!Array.isArray(value.findings)
       ||!Number.isSafeInteger(value.metricCount)||!Number.isSafeInteger(value.verifiedMetrics))
     throw Error('Invalid evidence validation response');
    resolve(value);
   }catch(error){reject(error);}
  });
  child.stdin.on('error',()=>{});
  child.stdin.end(commandInput);
 });
}
