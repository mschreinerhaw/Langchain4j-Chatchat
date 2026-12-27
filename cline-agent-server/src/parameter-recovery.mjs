import {readFileSync,lstatSync,writeFileSync} from 'node:fs';
import {execFileSync} from 'node:child_process';
import {isDeepStrictEqual} from 'node:util';
import {createHash} from 'node:crypto';
import {partialField} from './parameter-prefix.mjs';

// A reference supplies data only. The model must issue a fresh call to the same
// native tool. No generic tool dispatch, fall-through, eval or upstream replay.
const marker='@@resume:';
const validation=String.raw`
import json,sys,ast
from jsonschema import validators
def unique(items):
    result={}
    for k,v in items:
        if k in result: raise ValueError('duplicate key')
        result[k]=v
    return result
try:
    doc=json.load(sys.stdin)
    schema=doc['schema']
    def local(x):
        if isinstance(x,list):
            for c in x: local(c)
        elif isinstance(x,dict):
            for k,v in x.items():
                if k in ('$id','id','$dynamicRef','$recursiveRef') and isinstance(v,str): raise ValueError()
                if k=='$ref' and not v.startswith('#/'): raise ValueError()
                local(v)
    local(schema)
    if doc['json'] is not None: json.loads(doc['json'],object_pairs_hook=unique)
    validators.validator_for(schema)(schema).validate(doc['args'])
    if doc['tool']=='runtime_python_execute' and 'source' in doc['args']:
        ast.parse(doc['args']['source'])
    if doc['tool']=='runtime_python_analysis_query' and 'sql' in doc['args']:
        import sqlglot
        sqlglot.parse(doc['args']['sql'],read='duckdb')
except Exception:
    sys.exit(1)
`;
function boundedRead(path){
 const info=lstatSync(path);
 if(!info.isFile()||info.uid!==0||info.size>1048576||(info.mode&0o027))throw Error('Unsafe parameter reference');
 return JSON.parse(readFileSync(path,'utf8'));
}
export function resolveParameter(event,owner,read=boundedRead,claim=writeFileSync,check=validate){
 if(!event.input||typeof event.input!=='object'||!owner?.parameterChannel)return;
 const refs=[];
 for(const [key,value] of Object.entries(event.input)){
  const token=typeof value==='string'?value:Array.isArray(value)&&value.length===1?value[0]:
   value&&Object.keys(value).length===1?value.$resume:null;
  if(typeof token==='string'&&token.startsWith(marker))refs.push({key,token});
 }
 if(!refs.length)return;
 const [{key,token}]=refs;
 const match=/^@@resume:([a-f0-9]{32}):/.exec(token);
 if(refs.length!==1||!match||event.sessionID!==owner.id||!owner.draftDir||
    !['assist','checkpoint'].includes(owner.parameterMode))throw Error('Invalid or out-of-scope parameter reference');
 const root=process.env.OPENCODE_CONFIG+'.args/';
 const ref=match[1];
 const record=read(root+ref);
 const part=partialField(record.raw);
 if(!part||record.session!==owner.id||record.name!==event.tool||record.field!==key||
    part.field!==key||record.ref!==ref||!read(root+'index').some(x=>x.ref===ref)||
    createHash('sha256').update(JSON.stringify([owner.id,record.id,record.name,record.raw])).digest('hex').slice(0,32)!==ref)
   throw Error('Stale parameter reference or wrong target');
 for(const [k,v] of Object.entries(part.prior)){
  if(!Object.hasOwn(event.input,k)||!isDeepStrictEqual(event.input[k],v))throw Error('Earlier fields changed; submit a fresh call');
 }
 const value=part.prefix+token.slice(match[0].length);
 if(!value.isWellFormed()||Buffer.byteLength(value)>262144)throw Error('Invalid resumed argument size');
 const structured=part.kind==='json';
 if(structured&&owner.parameterMode!=='assist')throw Error('Structured recovery unavailable');
 let input;
 try{
  input={...event.input,[key]:structured?JSON.parse(value):value};
  check({schema:record.schema,args:input,tool:event.tool,json:structured?value:null});
 }catch{throw Error('Recovered parameters failed syntax or schema checks. No tool dispatched. Correct suffix or submit a fresh call.');}
 // Consume before native dispatch. An ambiguous result must be inspected, never replayed.
 try{claim(owner.draftDir+'/used-'+ref,record.name,{flag:'wx',mode:0o600});}
 catch{throw Error('Reference unavailable or already used. Inspect the prior result before retrying.');}
 event.input=input;
}
function validate(payload){
 execFileSync('/usr/local/bin/python3',['-I','-B','-c',validation],{
  input:JSON.stringify(payload),timeout:4000,killSignal:'SIGKILL',cwd:'/',env:{},stdio:['pipe','ignore','ignore']
 });
}

// Link a refused duplicate to a prior successful execution in this session.
// Only reference its historical location. Never present mutable output as current.
export function parameterFeedback(){
 const scripts=new Map(),results=new Set(),failures=new Map();
 return (event,owner)=>{
  if(owner?.parameterMode!=='assist'||!owner.id||owner.id!==event.sessionID)return;
  const {tool,input,result}=event;
  const part=result?.content?.[0];
  if(part?.type!=='text'||typeof part.text!=='string'||part.text.length>131072)return;
  let value;
  try{value=JSON.parse(part.text);}catch{return;}
  if(!value||typeof value!=='object'||Array.isArray(value))return;
  const key=createHash('sha256').update(JSON.stringify([owner.id,input])).digest('hex');
  if(tool==='runtime_python_execute'&&event.status==='completed'){
   if(typeof input?.source!=='string')return;
   if(!result.isError&&value.exitCode===0&&value.status!=='FAILED'&&/^work\/inline-[a-f0-9]{64}\.py$/.test(value.scriptPath)){
    if(scripts.size>=32)scripts.delete(scripts.keys().next().value);
    scripts.set(key,{scriptPath:value.scriptPath,priorExitCode:0});
   }
   const prior=scripts.get(key);
   if(prior&&value.status==='FAILED'&&String(value.error).startsWith('Identical script already at '+prior.scriptPath+'. Not run.')){
    value.executionRecovery={...prior,action:'REUSE_RESULT',executedThisCall:false,
     historicalOnly:true,inspect:'runtime_python_status',reason:'Prior identical source exited successfully. Check existing output and prior stdout before generating more code.'};
    part.text=JSON.stringify(value);
   }
  }
  if(tool==='runtime_python_analysis_query'){
   if(['SQL_EXECUTION_ERROR','INVALID_REQUEST','DATASET_NOT_FOUND'].includes(value.code)&&typeof value.detail==='string'){
    if(failures.size>=16)failures.delete(failures.keys().next().value);
    failures.set(key,{code:value.code,detail:value.detail.slice(0,480)});
   }
   if(!result.isError&&value.status==='SUCCEEDED'&&/^r_[a-f0-9]{20}$/.test(value.resultTable)&&value.resultRef?.sha256){
    if(results.size>=12)results.delete(results.values().next().value);
    results.add(value.resultTable);
   }
   if(value.status==='SKIPPED'&&value.analysisItem?.reason==='UNCHANGED_SQL_ERROR'){
    value.executionRecovery={action:'REPAIR_CODE',executedThisCall:false,priorTables:[...results],priorFailure:failures.get(key),
      reason:'The previous SQL error still applies. Check fields and bindings against catalog. These previous resultTable references are historical, not new query results.'};
    part.text=JSON.stringify(value);
   }
  }
 };
}
