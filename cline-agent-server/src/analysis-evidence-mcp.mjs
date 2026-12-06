import http from 'node:http';
import {execFile} from 'node:child_process';
import {createHash, randomBytes, timingSafeEqual} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {matchNativeMcpInvocation} from './native-mcp-invocation.mjs';
import {inputHash} from './business/native-context.mjs';

export const evidenceServerName='analysis';
const toolName='analyze_evidence';
export const evidenceToolName=`${evidenceServerName}__${toolName}`;
export const catalogSearchToolName=`${evidenceServerName}__search_catalog`;
const text={type:'string',minLength:1,maxLength:512};
const choices=(...values)=>({type:'string',enum:values});
const object=(properties,required)=>({type:'object',properties,required,additionalProperties:false});
const specification={name:toolName,
 description:'Check an uncertain result source before relying on it in code: current vs cumulative, instance vs schema version, time range or unit. Use authorized Catalog references. After MISMATCH or UNKNOWN, change the source and calculation and rerun, or return the result as unavailable. MATCH confirms only the declared constraints.',
 inputSchema:object({questionId:text,targetConcept:text,
  targetStatisticType:choices('GAUGE','COUNTER','INTERVAL','SNAPSHOT','HISTOGRAM'),
  targetVersionKind:{...choices('INSTANCE_RUNTIME','DATABASE_PRODUCT','DATA_STRUCTURE','SCHEMA','ASSET','SNAPSHOT','TEMPLATE'),
   description:'Set only when the requested value is a version. Omit for measurements from a versioned instance.'},
  targetTimeScope:choices('CURRENT','REALTIME','CUMULATIVE','INTERVAL','SNAPSHOT'),targetTimeStart:text,targetTimeEnd:text,targetUnit:text,
  candidateSources:{type:'array',minItems:1,maxItems:4,items:object({
   datasetReference:{...text,description:'Exact datasetReference from the Catalog.'},
   fieldName:{...text,description:'One exact Catalog field name. Omit for a dataset-level check.'},
   evidenceReference:{...text,pattern:'^dataset://[0-9a-f]{64}#snapshot$',
    description:'Optional canonical snapshot reference. Usually omit this so the tool resolves it from the datasetReference.'},
   selectionReason:text},['datasetReference'])}},['questionId','targetConcept','candidateSources'])};
const searchSpecification={name:'search_catalog',
 description:'Find candidate fields or datasets in the authorized Catalog using keywords. Use query "*" to page datasets when declarations are missing. Use workspacePath as the exact input path from the workspace root. Results never contain source rows.',
 inputSchema:object({query:{type:'string',minLength:1,maxLength:128},
  offset:{type:'integer',minimum:0,maximum:1000}},['query'])};

export function evidenceModelReceipts(request){
 const messages=Array.isArray(request.messages)?request.messages:Array.isArray(request.input)?request.input:[];
 const received=[];
 for(const message of messages.slice(-128)){
  const id=message?.role==='tool'?message.tool_call_id:message?.type==='function_call_output'?message.call_id:null;
  const wire=message?.role==='tool'?message.content:message?.output;
  if(typeof id!=='string'||!/^[A-Za-z0-9_-]{1,128}$/.test(id)||typeof wire!=='string'||wire.length>4096)continue;
  try{
   const envelope=JSON.parse(wire);
   const value=envelope?.content?.[0]?.type==='text'?JSON.parse(envelope.content[0].text):envelope;
   if(value?.schemaVersion==='analysis.evidence-tool.v1'&&['MATCH','MISMATCH','UNKNOWN','DENIED','FAILED','INVALID_REQUEST'].includes(value.status))
    received.push({toolCallId:id,receiptSha256:inputHash(value),status:value.status});
  }catch{}
 }
 return received.slice(-16);
}

export function allowsEvidenceCatalog(config, transport){
 const binding=config.deliveryBinding;
 if(config.evidenceTool!==true||!binding||!config.analysisMetadataPath||transport.schemaVersion!=='coding_node_input.v1'
  ||!['tenantId','taskId','runId','inputSnapshotVersion'].every(key=>typeof binding[key]==='string'&&binding[key]&&transport[key]===binding[key]))return false;
 const catalog=Array.isArray(transport.files)?transport.files.find(x=>x?.path===config.analysisMetadataPath):null;
 if(!catalog)return false;
 const policy=config.analysisObservation;
 return !policy || (policy.mode==='FULL'&&Date.parse(policy.expiresAt)>Date.now()&&
  policy.inputSnapshotVersion===transport.inputSnapshotVersion&&Array.isArray(policy.assets)&&policy.assets.some(asset=>asset.path===catalog.path&&
   asset.sha256===catalog.sha256&&asset.objectVersion===catalog.objectVersion&&asset.fields?.length===1&&asset.fields[0]==='*'));
}

function invoke(workspace, config, manifestHash, request, previous, signal, search=false){
 return new Promise((resolve,reject)=>{
  const child=execFile('/usr/local/bin/python3',['-I','-B','-m','analysis_sdk.native_evidence',
   '--manifest-sha256',manifestHash,'--catalog',config.analysisMetadataPath,...(search?['--search']:[])],{
   cwd:workspace,uid:config.coreUid,gid:config.coreGid,timeout:15000,signal,killSignal:'SIGKILL',maxBuffer:16384,
   env:{PATH:'/usr/local/bin:/usr/bin:/bin',LANG:'C.UTF-8',OPENBLAS_NUM_THREADS:'1',POLARS_MAX_THREADS:'1'}
  },(error,stdout)=>{
   if(error){reject(error);return;}
   try{resolve(JSON.parse(stdout));}catch(error){reject(error);}
  });
  child.stdin.on('error',()=>{});
  child.stdin.end(JSON.stringify({request,previous}));
 });
}

const failure=(status,reasonCode)=>({schemaVersion:'analysis.evidence-tool.v1',status,reasonCode});
const stringField=value=>typeof value==='string'&&value.length>0&&value.length<=512;
function boundedArguments(args){
 if(!args||typeof args!=='object'||!Array.isArray(args.candidateSources)||args.candidateSources.length<1||args.candidateSources.length>4)return false;
 return Object.entries(args).every(([key,value])=>key==='candidateSources'||stringField(value))&&
  args.candidateSources.every(candidate=>candidate&&typeof candidate==='object'&&!Array.isArray(candidate)&&
   Object.values(candidate).every(stringField));
}
function boundedSearch(args){
 return args&&typeof args.query==='string'&&args.query.length>0&&args.query.length<=128
  &&Object.keys(args).every(key=>['query','offset'].includes(key))
  &&(args.offset===undefined||Number.isSafeInteger(args.offset)&&args.offset>=0&&args.offset<=1000);
}
const reply=(res,code,value)=>{
 if(res.destroyed)return;
 res.writeHead(code,value===undefined?{}:{'content-type':'application/json'});
 res.end(value===undefined?undefined:JSON.stringify(value));
};

export async function startEvidenceMcp(session,config,{readEvents,approved,audit,observe=()=>{},run=invoke}){
 const token=randomBytes(32).toString('hex');
 const expected=Buffer.from(`Bearer ${token}`);
 const manifest=readFileSync(join(session.workspace,'input/manifest.json'));
 const manifestHash=createHash('sha256').update(manifest).digest('hex');
 const transport=JSON.parse(manifest);
 const previous=new Map();
 const searchEnabled=config.toolPermissions?.includes(catalogSearchToolName)===true;
 const stop=new AbortController();
 let busy=false,listed=false;
 const trace=(type,data)=>{
  try{observe(type,data);}catch{/* Diagnostics do not change tool execution. */}
 };
 const server=http.createServer(async(req,res)=>{
  const authorization=Buffer.from(req.headers.authorization??'');
  if(req.url!=='/mcp'||authorization.length!==expected.length||!timingSafeEqual(authorization,expected)){
   reply(res,401);return;
  }
  if(req.method!=='POST'){reply(res,405);return;}
  let rpc;
  try{
   const chunks=[];let size=0;
   for await(const chunk of req){size+=chunk.length;if(size>32768){reply(res,413);return;}chunks.push(chunk);}
   rpc=JSON.parse(Buffer.concat(chunks));
  }catch{reply(res,400);return;}
  if(!rpc||rpc.jsonrpc!=='2.0'){reply(res,400);return;}
  const result=value=>reply(res,200,{jsonrpc:'2.0',id:rpc.id,result:value});
  const toolResult=(value,isError=false)=>result({content:[{type:'text',text:JSON.stringify(value)}],isError});
  if(rpc.method==='initialize'){
   result({protocolVersion:'2025-03-26',capabilities:{tools:{listChanged:false}},serverInfo:{name:'runtime-analysis-evidence',version:'1'}});return;
  }
  if(rpc.method==='notifications/initialized'){reply(res,202);return;}
  if(rpc.method==='ping'){result({});return;}
  if(rpc.method==='tools/list'){
   if(!listed){
    listed=true;
    trace('evidence.mcp.registered',{toolName:evidenceToolName,version:'1',
     definitionSha256:inputHash(specification)});
   }
   result({tools:searchEnabled?[specification,searchSpecification]:[specification]});return;
  }
  const requested=rpc.params?.name,search=searchEnabled&&requested===searchSpecification.name;
  if(rpc.method!=='tools/call'||!(requested===toolName||search)){reply(res,200,{jsonrpc:'2.0',id:rpc.id,error:{code:-32601,message:'Unknown method or tool'}});return;}
  const context=rpc.params._meta?.runtimeNative, args=rpc.params.arguments;
  if(!(search?boundedSearch(args):boundedArguments(args))){toolResult(failure('INVALID_REQUEST','INVALID_EVIDENCE_REQUEST'),true);return;}
  let binding;
  if(context&&approved(context.nativeToolCallId)&&!stop.signal.aborted){
   for(let retry=0;retry<10&&!binding;retry++){
    binding=matchNativeMcpInvocation(context,{...session,sessionId:session.id},readEvents(),requested,args,'analysis__');
    if(!binding)await new Promise(resolve=>setTimeout(resolve,20));
   }
  }
  if(!binding){toolResult(failure('DENIED','NATIVE_CALL_NOT_AUTHORIZED'),true);return;}
  trace(search?'catalog.mcp.dispatched':'evidence.mcp.dispatched',{toolName:search?catalogSearchToolName:evidenceToolName,toolCallId:binding.toolCallId,
   argumentsSha256:binding.argumentsSha256,sourceEventId:binding.sourceEventId,executor:'WORKER_EVIDENCE_MCP'});
  const finish=(value,isError=false)=>{
   try{
    if(search)observe('catalog.mcp.completed',{toolName:catalogSearchToolName,toolCallId:binding.toolCallId,
     status:value.status,receiptSha256:inputHash(value)});
    else audit({...binding,manifestSha256:manifestHash,receiptSha256:inputHash(value),result:value});
   }
   catch{toolResult(failure('FAILED','EVIDENCE_AUDIT_UNAVAILABLE'),true);return;}
   toolResult(value,isError);
  };
  if(!allowsEvidenceCatalog(config,transport)){finish(failure('DENIED','CATALOG_OBSERVATION_NOT_AUTHORIZED'),true);return;}
  if(busy){finish(failure('FAILED','EVIDENCE_TOOL_BUSY'),true);return;}
  const {questionId,candidateSources,...requirements}=args;
  const selectionKey=inputHash(requirements);
  busy=true;
  let value;
  try{value=await run(session.workspace,config,manifestHash,args,search?null:previous.get(selectionKey),stop.signal,search);}
  catch(error){
   finish(error.code===2?failure('INVALID_REQUEST','INVALID_EVIDENCE_REQUEST'):
    failure('FAILED',error.code===3?'SNAPSHOT_NOT_VERIFIED':'EVIDENCE_CHECK_FAILED'),true);return;
  }finally{busy=false;}
  if(stop.signal.aborted||!['running','awaiting_permission'].includes(session.status)){
   finish(failure('DENIED','NATIVE_SESSION_INACTIVE'),true);return;
  }
  if(Buffer.byteLength(JSON.stringify(value))>2400){finish(failure('FAILED','EVIDENCE_RECEIPT_LIMIT'),true);return;}
  if(!search){
   if(previous.size>=32)previous.delete(previous.keys().next().value);
   previous.set(selectionKey,args);
  }
  finish(value);
 });
 await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',resolve);});
 return {settings:{type:'streamableHttp',url:`http://127.0.0.1:${server.address().port}/mcp`,
  headers:{Authorization:`Bearer ${token}`},disabled:false,autoApprove:[]},
  close(){stop.abort();server.close();server.closeAllConnections();}};
}
