import test from 'node:test';
import assert from 'node:assert/strict';
import {failureEvidence} from '../src/receipt-evidence.mjs';
import {executionFacts} from '../src/tool-outcome.mjs';
import {resourceReceipt} from '../src/opencode-analysis/resource-receipts.mjs';
import {modelReceipt} from '../src/model-receipt.mjs';

test('provider context compares error facts across wrappers without storing text',()=>{
 const detail={errorCode:'INVALID_REQUEST',issue:{field:'page',minimum:1,maximum:7},detail:'invalid value'};
 const raw=JSON.stringify(detail);
 const messages=[{role:'tool',tool_call_id:'call_123',content:JSON.stringify({error:{message:raw}})}];
 const events=[];
 const r=modelReceipt({body:{messages},request:JSON.stringify({messages}),model:'test',emit:(_,data)=>events.push(data)});
 r.finish({httpStatus:200});
 const sent=events.at(-1).requestContext.toolResults[0];
 assert.equal(sent.failureEvidenceSha256,executionFacts('read',null,{error:raw}).failureEvidenceSha256);
 assert.ok(sent.failureEvidenceSha256);
 assert.ok(!JSON.stringify(sent).includes('invalid value'));
 assert.notDeepEqual(failureEvidence(raw),failureEvidence({...detail,issue:{}}));
 assert.equal(failureEvidence('unverified'),undefined);
});
test('last valid page remains successful and later refusals never look empty',()=>{
 const budget={scope:'TASK_BUSINESS',limit:7,remaining:0,used:7};
 const last={status:'SUCCEEDED',explorationBudget:budget};
 const error={status:'BUDGET_EXHAUSTED',errorCode:'TASK_EXPLORATION_EXHAUSTED',executed:false,explorationBudget:budget};
 assert.equal(executionFacts('fetch',JSON.stringify(last)).executionState,'SUCCEEDED');
 assert.equal(executionFacts('fetch',null,{error:JSON.stringify(error)}).executionState,'BUDGET_EXHAUSTED');
 const wire=Buffer.from(JSON.stringify({result:{isError:true,content:[{type:'text',text:JSON.stringify(error)}]}}));
 const receipt=resourceReceipt('fetch',200,wire);
 assert.equal(receipt.outcome,'BUDGET_EXHAUSTED');
 assert.deepEqual(receipt.explorationBudget,budget);
});

import {recentProgress} from '../src/analysis-diagnosis.mjs';
test('verified replays keep evidence identity across transport sequences without merging pages',()=>{
 function round(n,{offset=0,row=1,omitted=0,count=1}={}){
  const tool='market_search',traceId='trace-'+n,rawSha256='a'.repeat(64);
  const original={tool,traceId,rawSha256};
  const result={original,status:'SKIPPED',action:'REUSE_RESULT',upstreamDispatched:false,verifiedSample:[row]};
  const window={omitted,receipts:Array.from({length:count},()=>({...original,sequence:n,javaState:'SKIPPED'}))};
  const content=JSON.stringify(result)+'\n[runtime.resource-receipts.v1] '+JSON.stringify(window);
  return [{role:'assistant',tool_calls:[{id:'id'+n,function:{name:'execute',arguments:{offset}}}]},
   {role:'tool',tool_call_id:'id'+n,content}];
 }
 assert.equal(recentProgress([...round(1),...round(2)]).kind,'duplicate');
 for(const change of [{offset:2},{row:2},{omitted:1},{count:2}])
  assert.equal(recentProgress([...round(1),...round(2,change)]),undefined);
});
