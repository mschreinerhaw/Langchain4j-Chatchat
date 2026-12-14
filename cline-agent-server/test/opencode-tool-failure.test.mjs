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

test('confined Shell failures use the observed stderr and process exit code', () => {
 const fallback={reason:'SHELL_EXIT_NONZERO',exitCode:7,stderr:'fixture diagnostic'};
 assert.deepEqual(openCodeToolFailure({type:'session.tool.success',data:{}},{shell:true,fallback}),
  {error:'Process exited with code 7',exitCode:7,stderr:'fixture diagnostic'});
});
