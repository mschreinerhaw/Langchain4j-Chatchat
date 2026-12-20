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
console.log('PASS: same check, changed steps, viewport, session, task, cache, delivery and Python script isolation');
