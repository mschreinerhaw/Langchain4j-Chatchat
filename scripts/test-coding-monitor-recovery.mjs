import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
const app=readFileSync(new URL('../chatchat-api/src/main/resources/coding-monitor/app.js',import.meta.url),'utf8');
const diagnose=new Function('receiptRows',app.slice(app.indexOf('function toolRecovery('),
 app.indexOf('function renderDiagnosis('))+';return openCodeDiagnosis;')(rows=>rows??[]);
function check(rows){
 return diagnose({taskId:'task',runId:'run'},rows.map((r,i)=>({sessionId:'session',toolCallId:'id'+i,
  sequence:i+1,tool:'runtime_browser_test',nativeEventType:'tool.completed',...r})));
}
const failed={nativeEventType:'tool.failed'};
const receipt=(options={})=>({workbench:{result:JSON.stringify({entry:'output/a.html',entrySha256:'a'.repeat(64),
 viewport:'phone',status:'PASSED',checkSha256:'b'.repeat(64),...options})}});
const failure={...failed,...receipt({status:'FAILED'})};
assert.equal(check([failure,receipt()]).recovered.get(1),2);
const changed=check([failure,receipt({checkSha256:'c'.repeat(64)})]);
assert.equal(changed.rechecked.get(1),2);
assert.equal(changed.recovered.size,0);
assert.equal(check([failure,{...receipt(),workbench:{...receipt().workbench,nativeSessionId:'child'}}]).recovered.size,0);
for(const next of [receipt({viewport:'desktop'}),receipt({reused:true}),receipt({entry:'output/b.html'}),
 {...receipt(),sessionId:'other'},{...receipt(),taskId:'other'},{...receipt(),runId:'other'},
 {...receipt(),toolCallId:'delivery-browser-check'},receipt({entrySha256:'d'.repeat(64)})]){
 const result=check([failure,next]);
 assert.equal(result.rechecked.size+result.recovered.size,0);
}
const py={tool:'runtime_python_execute',workbench:{paths:['work/test.py'],result:'{"exitCode":0}'}};
assert.equal(check([{...py,...failed},py]).recovered.get(1),2);
assert.equal(check([{...py,...failed},{...py,workbench:{paths:['work/other.py'],result:'{"exitCode":0}'}}]).recovered.size,0);
const audit=new Function(app.slice(app.indexOf('function shellEvidence('),app.indexOf('async function readAuditBatch('))+';return auditRecord;')();
const start={sequence:10,nativeOccurredAt:'2026-12-12T00:00:00Z',detailAssetId:'one'};
const end={sequence:12,nativeOccurredAt:'2026-12-12T00:00:02Z',nativeEventType:'tool.completed'};
const metrics=check([{...py,...failed},py]);
const pending=audit({start},{},metrics);
assert.equal(pending.state,'NO_RESULT');
assert.equal(pending.output.archive,'EVENT_MISSING');
assert.equal(pending.input.archive,'UNAVAILABLE');
const rejected=audit({start,end},{12:{diagnostics:{resultError:true}}},metrics);
assert.equal(rejected.state,'RESULT_ERROR');
assert.equal(rejected.durationMs,2000);
assert.equal(rejected.delivery.confirmed,false);
assert.equal(audit({end:{...end,...failed,sequence:1}},{},metrics).verifiedRetrySequence,2);
console.log('PASS: recovery, isolation, audit pairing, incomplete calls and result errors');

// A model receipt is independent of the native tool stream. Repeated history
// and identical IDs on other sessions must not inflate counts.
{
 const call={sessionId:'s',providerDispatched:true,requestId:'first',startedAt:'2026-01-01T00:00:00Z',
  observedOutput:{toolNames:['execute'],toolCallIds:['a','b']}};
 const receipt={...call,requestId:'next',startedAt:'2026-01-01T00:00:01Z',observedOutput:{},
  requestContext:{toolResults:[{callId:'a',sha256:'4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945'}]}};
 const result=diagnose({modelReceipts:[receipt,call,receipt,{...call,sessionId:'other'}]},[]);
 assert.deepEqual(result.execution,{proposed:4,returned:1,empty:1,missingEvents:4});
 assert.equal(result.evidence.length,0);
}

{
 const shell={tool:'shell',start:{...start,workbench:{command:'curl -sS -m 20 -H "Authorization: PRIVATE"'}},
  end:{...end,nativeEventType:'tool.failed',workbench:{stderr:'curl: (6) Could not resolve host: PRIVATE\nRC:6',exitCode:1}}};
 const row=audit(shell,{10:{archive:'AVAILABLE'},12:{archive:'AVAILABLE'}},metrics);
 assert.deepEqual(row.shell,{program:'curl',maxTimeSeconds:20,curlCode:6,detail:'无法解析目标主机名（DNS）',exitCode:1});
 assert.ok(!JSON.stringify(row).includes('PRIVATE'));
 assert.deepEqual(audit(shell,{},metrics).shell,{});
}

{
 const timing=new Function(app.slice(app.indexOf('function modelTiming('),app.indexOf('function renderModels('))+';return modelTiming;')();
 const span=(a,b)=>({startedAt:new Date(a).toISOString(),finishedAt:new Date(b).toISOString()});
 assert.deepEqual(timing([span(100,150),span(0,120),span(5,20),span(180,200),span(8,0),{}]),
  {count:4,total:170,peak:120});
 assert.equal(timing([{}]).count,0);
}

const eventType=new Function(app.slice(app.indexOf('function timelineEventType('),app.indexOf('function renderTimeline('))+';return timelineEventType;')();
assert.equal(eventType({type:'TASK_FAILED',status:'PARTIAL'}),'TASK_PARTIAL');
assert.equal(eventType({type:'TASK_FAILED',status:'FAILED'}),'TASK_FAILED');
assert.equal(eventType({type:'TOOL_FAILED',status:'PARTIAL'}),'TOOL_FAILED');

const {nativeVerdict,monitorState}=new Function(app.slice(app.indexOf('function timelineEventType('),app.indexOf('function renderTimeline('))+';return {nativeVerdict,monitorState};')();
const openCodeTask={engineType:'OPENCODE'};
const verdictRows=['task.accepted','turn.completed','tool.failed','delivery.selection.invalid','TASK_FINISHED']
 .map((nativeEventType,sequence)=>({nativeEventType,sequence}));
assert.equal(nativeVerdict(openCodeTask,verdictRows.reverse()),'COMPLETED');
assert.equal(monitorState(openCodeTask,'FAILED','COMPLETED'),'DELIVERY_INCOMPLETE');
assert.equal(monitorState(openCodeTask,'FAILED','UNCONFIRMED'),'PLATFORM_STOPPED');
assert.equal(monitorState(openCodeTask,'PARTIAL','FAILED'),'NATIVE_FAILED');
assert.equal(monitorState(openCodeTask,'CANCELLED','COMPLETED'),'CANCELLED');
assert.equal(monitorState(openCodeTask,'BUDGET_EXCEEDED','COMPLETED'),'TASK_LIMIT');
assert.equal(monitorState({engineType:'CLINE'},'FAILED','COMPLETED'),'FAILED');
assert.equal(nativeVerdict(openCodeTask,[...verdictRows,{sequence:10,nativeEventType:'task.failed'}]),'FAILED');
