// Run only in a disposable 221 Worker as its supervisor with no network.
import assert from 'node:assert/strict';
import {PassThrough} from 'node:stream';
import {mkdtempSync,mkdirSync,readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {bindParameters,captureRequest,monitorReply,observer} from '../src/parameter-gateway.mjs';
import {resolveParameter,parameterFeedback} from '../src/parameter-recovery.mjs';
import {partialField} from '../src/parameter-prefix.mjs';

function frame(index,name,args,finish=null){
 return 'data: '+JSON.stringify({choices:[{index:0,delta:{tool_calls:[{index,id:'call'+index,function:{name,arguments:args}}]},finish_reason:finish}]})+'\n\n';
}
if(process.argv[2]==='restart'){
 const payload=JSON.parse(readFileSync(0,'utf8'));
 const {event,owner}=payload;
 assert.throws(()=>resolveParameter({...event,sessionID:'other'},owner));
 assert.throws(()=>resolveParameter({...event,tool:'shell'},owner));
 if(event.tool==='write'){
  assert.throws(()=>resolveParameter({...event,input:{...event.input,path:'work/other.txt'}},owner));
  assert.throws(()=>resolveParameter({...event,input:{...event.input,unknown:true}},owner));
 }
 if(event.tool==='runtime_python_execute'){
  assert.throws(()=>resolveParameter({...event,input:{source:event.input.source.replace('1)','+') }},owner));
 }
 const replay=structuredClone(event);
 resolveParameter(event,owner);
 assert.deepEqual(event.input,payload.expected);
 assert.throws(()=>resolveParameter(replay,owner));
 console.log('PASS',event.tool);
 process.exit();
}

const rows=[];
const wire=observer((item,state)=>rows.push([item.name,state,item.raw]));
const frames=frame(0,'write','{"content":"甲')+frame(1,'edit','{}')+frame(0,'write','乙','length');
for(const b of Buffer.from(frames))wire.push(Buffer.from([b]));
wire.end();wire.end();
assert.deepEqual(rows,[['write','TRUNCATED','{"content":"甲乙'],['edit','EMPTY_OBJECT','{}']]);
assert.equal(partialField('{"key":"abc","key":"b'),undefined);
assert.equal(partialField('{"password":"abc'),undefined);
assert.equal(partialField('{"sql":"A\\u0').prefix,'A');

for(const [tool,field,prior,start,end,type='string'] of [
 ['write','content',{path:'work/x.md'},'标题\n','正文'],
 ['edit','newString',{path:'work/x.md',oldString:'text'},'correct','ed'],
 ['runtime_python_analysis_query','sql',{},'SELECT ','1 AS test'],
 ['runtime_python_execute','source',{},'print(','1)'],
 ['execute','code',{},'const a=','1;'],
 ['runtime_python_frontend_generate_report','sections',{},'[{"title":"Fi','rst"}]','array'],
 ['runtime_other','payload',{},'{"items":[{"key":','1}]}','object']
]){
 const tmp=mkdtempSync('/tmp/arg-test-');
 const config=tmp+'/config',owner={id:'session1',draftDir:tmp,parameterMode:'assist',parameterChannel:'active'};
 const schema={type:'object',properties:{...Object.fromEntries(Object.keys(prior).map(k=>[k,{type:'string'}])),[field]:{type}},required:[field],additionalProperties:false};
 const body={stream:true,tools:[{type:'function',function:{name:tool,parameters:schema}}],messages:[]};
 const channel=bindParameters(config,owner.id,4096,'assist');
 const req=new PassThrough();
 req.headers={};req.url='/model/v1/chat/completions';
 const ctx=await new Promise(resolve=>{
  captureRequest(req,channel.key,ctx=>{resolve(ctx);return {end(){}};});
  req.end(JSON.stringify(body));
 });
 const reply=new PassThrough();
 reply.statusCode=200;reply.headers={'content-type':'text/event-stream'};
 monitorReply(ctx,reply);
 const prefix=' '.repeat(4100)+JSON.stringify({...prior,[field]:null}).slice(0,-5)+
   (type==='string'?JSON.stringify(start).slice(0,-1):start);
 reply.write(frame(0,tool,prefix));
 assert.equal(JSON.parse(readFileSync(config+'.args/index'))[0].reason,'streaming');
 if(tool==='edit')reply.destroy();
 else reply.end(frame(0,tool,'','length'));
 await new Promise(resolve=>reply.once('close',resolve));
 const [checkpoint]=JSON.parse(readFileSync(config+'.args/index'));
 assert.equal(checkpoint.reason,tool==='edit'?'disconnect':'length');
 const part='@@resume:'+checkpoint.ref+':'+end;
 const input={...prior,[field]:type==='array'?[part]:type==='object'?{$resume:part}:part};
 const expected={...prior,[field]:type==='string'?start+end:JSON.parse(start+end)};
 const event={input,sessionID:owner.id,tool};
 channel.close();
 const r=spawnSync(process.execPath,[process.argv[1],'restart'],{input:JSON.stringify({event,owner,expected}),
  env:{OPENCODE_CONFIG:config},encoding:'utf8'});
 assert.equal(r.status,0,r.stderr);
 console.log(r.stdout.trim());
}

const feedback=parameterFeedback();
const path='work/inline-'+'a'.repeat(64)+'.py';
const send=(sessionID,tool,input,data)=>{
 const event={sessionID,tool,input,status:'completed',result:{content:[{type:'text',text:JSON.stringify(data)}]}};
 feedback(event,{id:sessionID,parameterMode:'assist'});
 return JSON.parse(event.result.content[0].text).executionRecovery;
};
const python=(id,source,response)=>send(id,'runtime_python_execute',{source},response);
const refused={status:'FAILED',error:'Identical script already at '+path+'. Not run.'};
python('one','print(1)',{exitCode:0,scriptPath:path});
assert.equal(python('two','print(1)',refused),undefined);
assert.equal(python('one','print(2)',refused),undefined);
assert.equal(python('one','print(1)',refused).executedThisCall,false);
console.log('PASS scoped duplicate feedback');
