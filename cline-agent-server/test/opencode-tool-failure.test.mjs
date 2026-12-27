import assert from 'node:assert/strict';
import test from 'node:test';
import { openCodePythonResult, openCodeToolFailure } from '../src/tool-outcome.mjs';

test('a returned Python execution failure keeps its traceback and exit code', () => {
 const output = JSON.stringify({ status:'FAILED', error:'Python exited with code 1', exitCode:1,
  stdout:'', stderr:'ValueError: invalid fixture' });
 const process = openCodePythonResult(output);
 assert.deepEqual(openCodeToolFailure({type:'session.tool.success',data:{}},{python:true,process}),
  {error:'Python exited with code 1',exitCode:1,stderr:'ValueError: invalid fixture'});
 const successful = openCodePythonResult('{"exitCode":0,"stdout":"42","stderr":""}');
 assert.equal(openCodeToolFailure({type:'session.tool.success',data:{}},{python:true,process:successful}),undefined);
});

test('OpenCode tool failures without content retain their native error message', () => {
 const event={type:'session.tool.failed',data:{error:{message:'The Shell command was rejected'}}};
 assert.equal(openCodeToolFailure(event,{shell:true}).error,'The Shell command was rejected');
});

test('Shell failures are scoped to the native invocation even with interleaved events', () => {
 const result=(data,output)=>openCodeToolFailure({type:'session.tool.success',data},{shell:true,output});
 assert.deepEqual(result({metadata:{exit:7}},'fixture diagnostic'),
  {error:'Process exited with code 7',exitCode:7,stderr:'fixture diagnostic'});
 assert.equal(result({metadata:{metadata:{exit:125}}},'command exit').exitCode,125);
 assert.equal(result({content:[{type:'text',text:'Exit code: 2'}]},'failed').exitCode,2);
 assert.equal(result({metadata:{exit:0}},'OCI Shell status unknown.'),undefined);
 assert.equal(result({},'ok'),undefined);
});

test('large diagnostic JSON retains safe parseable error fields without recovery payloads',async()=>{
 const {auditToolError}=await import('../src/tool-outcome.mjs');
 const {redactDiagnosticText}=await import('../src/model-receipt.mjs');
 const raw=JSON.stringify({code:'SQL_EXECUTION_ERROR',detail:'Binder Error: Bearer private '+String.fromCharCode(10).repeat(3000),recovery:{sources:['do-not-copy']}});
 const saved=auditToolError(raw,redactDiagnosticText);
 assert(saved.length<=2048);
 assert.equal(JSON.parse(saved).code,'SQL_EXECUTION_ERROR');
 assert.match(JSON.parse(saved).detail,/Binder Error/);
 assert.doesNotMatch(saved,/private|do-not-copy/);
 assert.equal(auditToolError('exit 1',redactDiagnosticText),'exit 1');
});

test('receipt states and native todo links keep failed updates and sessions separate',async()=>{
 const {executionFacts,reviewSteps}=await import('../src/tool-outcome.mjs');
 const facts=x=>executionFacts('runtime_python_analysis_query',JSON.stringify(x));
 assert.equal(facts({status:'ERROR',executed:false,errorCode:'INVALID_REQUEST'}).executionState,'NOT_EXECUTED');
 assert.equal(facts({status:'SKIPPED',executed:false}).executionState,'SKIPPED');
 assert.equal(facts({errorCode:'RUNTIME_TOOL_OUTCOME_UNKNOWN'}).executionState,'UNKNOWN');
 assert.equal(facts({status:'SUCCEEDED',rows:0}).rowCount,0);
 assert.equal(facts({}).executionState,'UNVERIFIED');
 const tracker=reviewSteps(),first={name:'todowrite'};
 tracker.start('a',first,{todos:[{status:'in_progress'}]});
 tracker.finish('a','1',first,null);
 const failed={name:'todowrite'};
 tracker.start('a',failed,{todos:[]});tracker.finish('a','2',failed,true);
 assert.deepEqual(tracker.start('a',{},{}),{todoCallId:'1',activeItems:[0]});
 assert.deepEqual(tracker.start('b',{},{}),{});
});
