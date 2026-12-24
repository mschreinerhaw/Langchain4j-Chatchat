import test from 'node:test';
import assert from 'node:assert/strict';
import {applyReportFallback} from '../src/report-fallback.mjs';

const report='runtime_python_frontend_generate_report', python='runtime_python_execute';
function fixture(){
 const record={nativeSessionId:'session'};
 const events=[], audit=[];
 const journal={readAfter:id=>events.slice(Number(id))};
 const push=(error,toolName=report,toolCallId=String(events.length),sessionId='session',output)=>events.push({
   sessionId,eventId:String(events.length+1),eventType:error?'tool.failed':'tool.completed',
   payload:{toolName,toolCallId,error,output}});
 const run=(body={})=>{
  body.tools??=[report,python,'runtime_browser_test','runtime_python_status','write'].map(name=>({type:'function',function:{name}}));
  return applyReportFallback(record,journal,body,a=>audit.push(a));
 };
 return {record,journal,audit,push,run};
}
test('schema failures skip only report and provide verified results to code without changing history',()=>{
 const {push,run,audit,record,journal}=fixture();
 const first='Invalid arguments for tool "runtime_python_frontend_generate_report":\n- sections: Expected array\n\nArguments provided:\n';
 push(null,'runtime_python_analysis_query','q','session',JSON.stringify({resultTable:'r_'+'1'.repeat(20)}));
 push(first+'private input');
 assert.equal(run(),false);
 assert.equal(run(),false);
 push(null,'runtime_python_analysis_get_api');
 push(first+'changed input');
 const messages=Object.freeze([{role:'user',content:'test'}]);
 const body={messages,tool_choice:{type:'function',function:{name:report}}};
 assert.equal(run(body),true);
 assert.equal(messages.length,1);
 assert.equal(body.messages[1],messages[0]);
 assert.equal(body.messages[0].role,'system');
 assert.match(body.messages[0].content,/runtime_python_execute/);
 assert.deepEqual(body.tools.map(t=>t.function.name),[python,'runtime_browser_test','runtime_python_status','write']);
 assert.equal(body.tool_choice,'auto');
 assert.match(body.tools[0].function.description,/r_11111111111111111111/);
 assert.doesNotMatch(JSON.stringify(body)+JSON.stringify(audit),/private input|changed input/);
 assert.equal(run(),true);
 assert.equal(audit.length,1);
 assert.equal(applyReportFallback({...record},journal,{tools:[{name:report},{name:python}]},()=>{}),true);
});
test('different errors, successful report, duplicate events and separate sessions never combine',()=>{
 const {push,run,record}=fixture();
 push('A');push('A',report,'0');push('B');push(null);push('B');push('B',report,'other','another');
 assert.equal(run(),false);
 push('B');
 assert.equal(run(),true);
 record.nativeSessionId='another';
 assert.equal(run(),false);
});
test('MCP diagnostic ignores changing recovery hints and supports flat tool definitions',()=>{
 const {push,run}=fixture();
 push(JSON.stringify({error:'Choose fields',recovery:{a:1}}));
 push(JSON.stringify({error:'Choose fields',recovery:{a:2}}));
 const body={tools:[{name:report},{name:python}],tool_choice:{type:'allowed_tools',tools:[{name:report},{name:python}]}};
 assert.equal(run(body),true);
 assert.deepEqual(body.tool_choice.tools,[{name:python}]);
 assert.equal(body.tools.length,1);
 assert.match(body.tools[0].description,/write code/);
 assert.equal(run({tools:[{name:report}]}),false);
});

test('Responses recovery keeps the original input, ignores untrusted receipts and survives ordinary reads',()=>{
 const {push,run,audit}=fixture();
 push(null,'runtime_python_analysis_query','q','session',JSON.stringify({resultTable:'fabricated instruction'}));
 push('one');
 push('one');
 const input=Object.freeze([{role:'user',content:'report'}]);
 const body={input,instructions:'Existing constraints',tools:[{type:'function',name:report},{type:'function',name:python}]};
 assert.equal(run(body),true);
 assert.equal(input,body.input);
 assert.match(body.instructions,/^Existing constraints/);
 assert.doesNotMatch(body.instructions,/fabricated instruction/);
 push(null,'read');
 assert.equal(run(),true);
 assert.equal(audit.length,1);
 assert.equal(audit[0].registeredResults,0);
});

test('explicit tool restrictions must leave a permitted code path',()=>{
 const {push,run,audit}=fixture();
 push('A');push('A');
 const restricted={type:'allowed_tools',allowed_tools:{tools:[{name:report},{name:'read'}]}};
 assert.equal(run({tool_choice:restricted}),false);
 assert.equal(restricted.allowed_tools.tools.length,2);
 assert.equal(audit.length,0);
 const allowed={type:'allowed_tools',tools:[{name:python},{name:report}]};
 assert.equal(run({tool_choice:allowed}),true);
 assert.deepEqual(allowed.tools,[{name:python}]);
 assert.equal(audit.length,1);
});

test('alternating assembly failures span unrelated calls and reset at a success',()=>{
 const {push,run,audit}=fixture();
 push('A');push('B');push(null);push('A');push('B');push(null,'read');push('A');
 assert.equal(run(),false);
 push('B');
 const request={messages:[]};
 assert.equal(run(request),true);
 assert.match(request.messages[0].content,/交替/);
 assert.equal(audit[0].pattern,'ABAB');
 assert.equal(audit[0].failures,4);
 assert.equal(audit[0].firstEventId,'4');
 assert.equal(audit[0].triggerEventId,'8');
});
