import test from 'node:test';
import assert from 'node:assert/strict';
import {applyReportFallback} from '../src/report-fallback.mjs';

const report='runtime_python_frontend_generate_report';
const error=JSON.stringify({code:'INVALID_REPORT_ARRAY',error:'private section'});
function fixture(){
 const record={nativeSessionId:'session'},events=[],audit=[];
 const journal={readAfter:id=>events.slice(Number(id))};
 function push(id,input,problem=error,nativeSessionId='main',sessionId='session'){
   const payload={toolName:report,toolCallId:id,nativeSessionId};
   for(const [eventType,detail] of [['tool.started',{input}],[problem?'tool.failed':'tool.completed',{error:problem}]]){
     events.push({sessionId,eventType,eventId:String(events.length+1),payload:{...payload,...detail}});
   }
 }
 function run(id,custom={},owner=record){
   const tools=[report,'runtime_python_execute','write','edit','read'].map(name=>({type:'function',function:{name}}));
   const messages=[{role:'user',content:'test'},{role:'tool',tool_call_id:id,content:'failure'}];
   const body={messages,tools,tool_choice:{type:'function',function:{name:report}},...custom};
   const original=structuredClone(body);
   const applied=applyReportFallback(owner,journal,body,e=>audit.push(e));
   assert.deepEqual(body.tools,original.tools);
   assert.deepEqual(body.tool_choice,original.tool_choice);
   if(!applied){assert.deepEqual(body,original);return '';}
   if(body.messages)assert.deepEqual(body.messages.slice(1),original.messages);
   const hint=body.messages?.[0]?.content??body.instructions;
   assert.doesNotMatch(hint+JSON.stringify(audit),/private/);
   return hint;
 }
 return {record,events,push,run,audit};
}
test('initial failure plus three corrections; no tool removal, success resets',()=>{
 const {push,run,audit}=fixture();
 for(let i=0;i<=3;i++){
   push('c'+i,{title:'private '+i},i%2?'Invalid arguments for tool "report"':error);
   const hint=run('c'+i);
   if(i<3)assert.ok(hint.includes('repair '+(i+1)+'/3'));
   else assert.match(hint,/Analysis SDK Report/);
   assert.equal(run('c'+i),hint);
 }
 assert.deepEqual(audit.map(e=>e.remaining),[3,2,1,0]);
 push('ok',{},null);
 assert.equal(run('c3'),'');
 push('next',{});
 assert.match(run('next'),/repair 1\/3/);
});
test('same input, filename-only changes, HTTP retries and duplicate events do not count',()=>{
 const {push,run,record,audit}=fixture();
 push('a',{fileName:'first',sections:[{title:'private',x:1}]});
 push('a',{title:'ignored'});
 push('b',{fileName:'second',sections:'[{"x":1,"title":"private"}]'});
 const hint=run('b');
 assert.match(hint,/repair 1\/3.*Unchanged/);
 assert.equal(audit.length,1);
 assert.equal(run('b',{}, {...record}),hint);
 push('c',{sections:[{x:2}]});
 assert.match(run('c'),/repair 2\/3/);
});
test('no advice for unrelated sessions, unadvertised tools, new user turns and nonretryable errors',()=>{
 const {push,run}=fixture();
 push('a',{},error,'main','another');
 assert.equal(run('a'),'');
 push('b',{},error,'sibling');
 assert.equal(run('elsewhere'),'');
 assert.equal(run('b',{tools:[]}), '');
 assert.equal(run('b',{tool_choice:{type:'allowed_tools',tools:[{name:'read'}]}}),'');
 assert.equal(run('b',{messages:[{role:'tool',tool_call_id:'b'},{role:'user',content:'new'}]}),'');
 for(const code of ['AUTHORIZATION_DENIED','BUDGET_EXHAUSTED','RUNTIME_TOOL_OUTCOME_UNKNOWN','TIMEOUT']){
   push(code,{},JSON.stringify({code,error:'section'}));
   assert.equal(run(code),'');
 }
 push('invalid',{},JSON.stringify({code:'INVALID_REQUEST',retryable:false}));
 assert.equal(run('invalid'),'');
});
test('Responses API retains original instructions and the allowed set',()=>{
 const {push,run}=fixture();
 push('a',{});
 const hint=run('a',{messages:undefined,instructions:'prior',input:[{type:'function_call_output',call_id:'a'}],
    tool_choice:{type:'allowed_tools',tools:[{name:report}]}});
 assert.match(hint,/prior\nReport SDK repair 1\/3/);
});
