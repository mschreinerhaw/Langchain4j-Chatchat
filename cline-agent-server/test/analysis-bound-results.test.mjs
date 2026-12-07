import assert from 'node:assert/strict';
import {test} from 'node:test';
import {trustedBoundReceipts} from './analysis-bound-results-fixture.mjs';
import {inputHash} from '../src/business/native-context.mjs';

test('binding trusts only hashed host receipts for the authorized call and session',()=>{
 const scope={sessionId:'worker-1',epoch:'lease-1',taskId:'turn-1'};
 const input={questionId:'temperature',candidateSources:[{datasetReference:'readings',fieldName:'temperature'}]};
 const start={...scope,eventId:'1',eventType:'tool.started',payload:{toolName:'analysis__analyze_evidence',toolCallId:'call-1',input}};
 const result={schemaVersion:'analysis.evidence-tool.v1',status:'MATCH',candidates:[{candidate:1,status:'MATCH'}]};
 const receipt={...scope,eventType:'evidence.checked',payload:{sourceEventId:'1',toolName:'analyze_evidence',
  workerSessionId:scope.sessionId,epoch:scope.epoch,roundId:scope.taskId,toolCallId:'call-1',
  argumentsSha256:inputHash(input),receiptSha256:inputHash(result),manifestSha256:'a'.repeat(64),result}};
 const read=(...events)=>trustedBoundReceipts({id:scope.sessionId,epoch:scope.epoch,journal:{readAfter:()=>events}});
 assert.deepEqual(read(start,receipt),[{manifestSha256:'a'.repeat(64),request:input,result}]);
 for(const changes of [
  {workerSessionId:'not-worker-1'}, {epoch:'other-lease'}, {toolCallId:'different'},
  {roundId:'other-turn'}, {argumentsSha256:'wrong'}, {result:{...result,status:'UNKNOWN'}}, {manifestSha256:'wrong'}
 ]) assert.deepEqual(read(start,{...receipt,payload:{...receipt.payload,...changes}}),[]);
 assert.deepEqual(read(start,{...receipt,sessionId:'another-session'}),[]);
 assert.deepEqual(read(receipt,start),[]);
});
