import test from 'node:test';
import assert from 'node:assert/strict';
import {openCodeWorkerPermissions} from '../src/opencode-worker.mjs';

test('offline browser permissions alone do not grant online business access',()=>{
 const before=process.env.RUNTIME_BUSINESS_BROWSER;
 const config={engineType:'OPENCODE',openCodeOciShell:true,toolPermissions:['read_files','python_execute','editor']};
 const enabled=(patch={},agent='runtime-analysis')=>openCodeWorkerPermissions({...config,...patch},agent).business;
 try{
  delete process.env.RUNTIME_BUSINESS_BROWSER;
  assert.equal(enabled(),false);
  process.env.RUNTIME_BUSINESS_BROWSER='1';
  assert.equal(enabled({},'runtime-planning'),false);
  assert.equal(enabled({},'runtime-attachments'),false);
  assert.equal(enabled({openCodeStudio:true}),false);
  assert.equal(enabled({openCodeOciShell:false}),false);
  assert.equal(enabled({toolPermissions:['editor']}),false);
  if(process.env.CHECK_SCOPED_SOCKET==='1')assert.equal(enabled(),true);
 }finally{
  if(before===undefined)delete process.env.RUNTIME_BUSINESS_BROWSER;
  else process.env.RUNTIME_BUSINESS_BROWSER=before;
 }
});
