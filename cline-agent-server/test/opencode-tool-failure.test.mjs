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
