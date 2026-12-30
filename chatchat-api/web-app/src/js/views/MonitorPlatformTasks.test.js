// @vitest-environment node
import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {expect, it, vi} from 'vitest';

const monitorFile = file => readFileSync(
  new URL(`../../../../src/main/resources/coding-monitor/${file}`, import.meta.url), 'utf8');

it('opens historical and failed platform tasks from the monitor and reads authorized details', async () => {
  const finished = {taskId: 'finished', question: '普通问答', canonicalState: 'SUCCEEDED',
    createTime: '2026-12-09T02:00:00Z', finishedAt: '2026-12-09T02:00:01Z'};
  const failed = {...finished, taskId: 'failed', question: '被拒绝的业务任务',
    canonicalState: 'FAILED', errorMessage: '当前账号无权访问所需数据'};
  const dom = new JSDOM(monitorFile('index.html'), {
    url: 'http://localhost/monitor/', runScripts: 'outside-only',
  });
  const {window} = dom;
  const $ = id => window.document.getElementById(id);
  window.sessionStorage.setItem('runtime-coding-monitor-session', 'test-session');
  window.fetch = vi.fn(async value => {
    const url = new URL(value, window.location.origin);
    let data;
    switch (url.pathname) {
      case '/api/v1/enterprise/auth/me':
        data = {tenantId: 'authorized-tenant', username: 'tester'};
        break;
      case '/api/v1/agent/tasks/page':
        expect(url.searchParams.get('tenantId')).toBe('authorized-tenant');
        data = {items: url.searchParams.get('page')==='1' ? [finished] : [failed], total: 2,
          page: Number(url.searchParams.get('page')), totalPages: 2};
        break;
      case '/api/v1/agent/tasks/finished':
        data = {...finished, lastEventSequence: 1, answerSummary: '模型回答'};
        break;
      case '/api/v1/agent/tasks/failed':
        data = {...failed, lastEventSequence: 0};
        break;
      case '/api/v1/agent/tasks/finished/events':
        data = [{sequence: 1, type: 'COMPLETE', payload: JSON.stringify({runtimeTaskRouting: {
          executionEngine: 'MODEL_GATEWAY', taskRoute: {type: 'CHAT', reason: 'DIRECT_MODEL'},
          modelReceipt: {model: 'actual-model', requestCount: 1, usage: {totalTokens: 42}},
        }})}];
        break;
      case '/api/v1/agent/tasks/failed/events':
        data = [];
        break;
      default:
        throw new Error(`Unexpected URL ${url.pathname}`);
    }
    return {ok: true, json: async () => ({code: 200, data})};
  });
  try {
    window.eval(monitorFile('app.js'));
    await vi.waitFor(() => expect($('platform-task-rows').textContent).toContain('普通问答'));
    const stat = name => $('page-stats').querySelector('.' + name);
    expect(stat('all').querySelector('strong').textContent).toBe('1');
    expect($('result-count').textContent).toContain('2');
    expect(stat('success').querySelector('strong').textContent).toBe('1');
    stat('attention').click();
    expect($('platform-task-empty').hidden).toBe(false);
    expect($('platform-task-rows').children).toHaveLength(0);
    stat('all').click();
    expect($('platform-task-rows').querySelector('.state-success').textContent).toBe('执行已结束');
    $('platform-task-rows').querySelector('button').click();
    await vi.waitFor(() => expect($('platform-task-overview').textContent).toContain('直接调用模型'));
    expect($('platform-task-overview').textContent).toContain('actual-model');
    expect($('platform-task-overview').textContent).not.toContain('未记录');
    expect($('platform-task-overview').textContent).toContain('42');
    expect($('platform-task-overview').textContent).toContain('模型回答');
    expect($('platform-task-timeline').open).toBe(false);

    $('platform-task-back').click();
    await vi.waitFor(() => expect($('list').hidden).toBe(false));
    $('platform-task-next').click();
    await vi.waitFor(() => expect($('platform-task-rows').textContent).toContain(failed.question));
    $('platform-task-rows').querySelector('button').click();
    await vi.waitFor(() => expect($('platform-task-overview').textContent).toContain(failed.errorMessage));
  } finally {
    window.close();
  }
});

it('reconciles OpenCode receipts across pages and counts only same-session source reruns', async () => {
  const dom = new JSDOM(monitorFile('index.html'), {url:'http://localhost/monitor/',runScripts:'outside-only'});
  const {window} = dom;
  const tool = (sequence, toolCallId, nativeEventType, path) => ({
    sequence, sessionId:'s', tool:'write', toolCallId, nativeEventType, workbench:path?{paths:[path]}:{},
  });
  const command = (sequence, sessionId) => ({sequence, sessionId, type:'COMMAND_COMPLETED',
    workbench:{arguments:JSON.stringify(['-I','work/check.py'])},exitCode:0});
  const model = (sessionId, callId, providerDispatched=true) => ({
    nativeSessionId:sessionId, providerDispatched, requestId:'req', startedAt:'2026-12-15T00:00:00Z',
    requestContext:{toolResults:[{callId,sha256:'a'.repeat(64)}]}
  });
  const task = {taskId:'t',runId:'r',engineType:'OPENCODE',outcome:{lastEventSequence:9},
    evidenceAcceptance:{observedCalls:0,delivery:{numerator:0}},
    modelReceipts:[model('s','a'),model('s','a'),model('other','b'),model('s','b',false)]};
  const rows = [command(1,'s'),tool(2,'a','tool.started','work/check.py'),tool(3,'a','tool.completed'),
    command(4,'other'),command(5,'s'),command(6,'s'),tool(7,'b','tool.failed','work/check.py'),
    tool(8,'c','tool.started','output/report/report.md'),tool(9,'c','tool.completed')];
  window.fetch=vi.fn(async value=>{
    const before=Number(new URL(value,window.location.origin).searchParams.get('beforeSequence'));
    return {ok:true,json:async()=>({data:{events:rows.filter(row=>row.sequence<before).slice(-3)}})};
  });
  try {
    window.eval(monitorFile('app.js')+
      ';window.redraw=renderDiagnosis;window.appendReceipt=row=>mergeEvents([row]);window.readDiagnosis=async(task,tail)=>{selected=task;events=new Map([[tail.sequence,tail]]);await loadDiagnosisHistory();};');
    await window.readDiagnosis(task,rows.at(-1));
    const pane=window.document.getElementById('pane-diagnosis');
    expect(window.fetch).toHaveBeenCalledTimes(3);
    expect([...pane.querySelectorAll('#judgment dd')].slice(1).map(item=>item.textContent)).toEqual(['—','1','0','0','3','1','1','1','1']);
    expect(pane.querySelectorAll('#evidence-trace details')).toHaveLength(3);
    const list=pane.querySelector('.receipt-list');
    const [expand,collapse]=pane.querySelectorAll('.receipt-controls button');
    const first=list.firstElementChild;
    expect(first.open).toBe(false);
    expand.click();
    expect(list.querySelectorAll(':scope > details[open]')).toHaveLength(3);
    first.open=false;
    list.scrollTop=42;
    window.redraw();
    expect(list.firstElementChild).toBe(first);
    expect(list.scrollTop).toBe(42);
    task.outcome.lastEventSequence=10;
    window.redraw();
    expect(list.firstElementChild).toBe(first);
    task.outcome.lastEventSequence=9;
    window.redraw();
    expect(list.querySelectorAll(':scope > details[open]')).toHaveLength(2);
    task.outcome.lastEventSequence=10;
    window.appendReceipt(tool(10,'d','tool.started','output/new.txt'));
    expect(list.firstElementChild).toBe(first);
    expect(list.children).toHaveLength(4);
    expect(list.lastElementChild.open).toBe(false);
    const pending=list.lastElementChild;
    pending.open=true;
    await vi.waitFor(()=>expect(pending.querySelector('.tool-feedback')?.textContent).toContain('调用 ID'));
    task.outcome.lastEventSequence=11;
    window.appendReceipt(tool(11,'d','tool.completed'));
    expect(list.lastElementChild.open).toBe(true);
    await vi.waitFor(()=>expect(list.lastElementChild.querySelector('.tool-feedback')?.textContent).toContain('调用 ID'));
    expect(list.lastElementChild.querySelector('summary').textContent).toContain('已返回');
    collapse.click();
    expect(list.querySelectorAll(':scope > details[open]')).toHaveLength(0);
    expect(pane.querySelector('#repairs').textContent).toContain('再次执行 #5');
    expect(pane.querySelector('#repairs').textContent).toContain('失败事件 #7');
  } finally { window.close(); }
});

it('keeps the follow-up draft on error, prevents duplicate submissions and resets delivery on reopen', async () => {
  const dom = new JSDOM(monitorFile('index.html'), {url:'http://localhost/monitor/',runScripts:'outside-only'});
  const {window} = dom;
  const dialog=window.document.getElementById('follow-up');
  const form=dialog.querySelector('form');
  const send=form.querySelector('[type=submit]');
  dialog.showModal=vi.fn();
  let finish;
  window.fetch=vi.fn(()=>new Promise(resolve=>{finish=resolve;}));
  try {
    window.eval(monitorFile('app.js')+';window.openTurn=()=>startFollowUp({runId:"run",taskId:"task"});');
    window.openTurn();
    expect(send.disabled).toBe(true);
    form.elements.instruction.value='补充分析';
    form.elements.instruction.dispatchEvent(new window.Event('input'));
    form.querySelector('[value=REPORT]').click();
    expect(send.disabled).toBe(false);
    form.requestSubmit();
    form.requestSubmit();
    expect(window.fetch).toHaveBeenCalledTimes(1);
    expect(JSON.parse(window.fetch.mock.calls[0][1].body)).toMatchObject({instruction:'补充分析',artifactTypes:['REPORT']});
    finish({ok:false,status:409,json:async()=>({message:'暂时无法提交'})});
    await vi.waitFor(()=>expect(send.disabled).toBe(false));
    expect(form.elements.instruction.value).toBe('补充分析');
    expect(form.querySelector('[role=status]').textContent).toBe('暂时无法提交');
    window.openTurn();
    expect(form.elements.delivery.value).toBe('inherit');
    expect(send.disabled).toBe(true);
  } finally {window.close();}
});

it('pairs archived SQL with its own failed receipt and keeps tool text inert', async () => {
 const {window}=new JSDOM(monitorFile('index.html'),{url:'http://localhost/monitor/',runScripts:'outside-only'});
 const row=(sequence,sessionId,nativeEventType)=>({sequence,sessionId,nativeEventType,
   tool:'runtime_python_analysis_query',toolCallId:'same',detailAssetId:'log-'+sequence});
 const rows=[row(1,'a','tool.started'),row(2,'b','tool.started'),row(3,'a','tool.failed'),row(4,'b','tool.completed')];
 window.fetch=vi.fn(async url=>{
  const seq=new URL(url,window.location.origin).searchParams.get('sequences');
  expect(seq).toBe('1,3');
  return {ok:true,json:async()=>({data:{1:{sql:'SELECT "<img src=x>" FROM a'},3:{code:'SQL_EXECUTION_ERROR',detail:'Binder Error: missing name',recovery:'check columns'}}})};
 });
 try{
  window.eval(monitorFile('app.js')+';window.showFailures=rows=>{selected={taskId:"t",runId:"r"}; events=new Map(rows.map(r=>[r.sequence,r]));$("pane-diagnosis").hidden=false;renderRepairs();};');
  window.showFailures(rows);
  const box=window.document.querySelector('#repairs');
  await vi.waitFor(()=>expect(box.textContent).toContain('Binder Error: missing name'));
  expect(box.textContent).toContain('SELECT "<img src=x>" FROM a');
  expect(box.textContent).toContain('check columns');
  expect(box.querySelector('img')).toBeNull();
  expect(window.fetch).toHaveBeenCalledTimes(1);
 }finally{window.close();}
});

it('shows each task failure separately from the final stop reason and keeps redacted identifiers searchable',()=>{
 const {window}=new JSDOM(monitorFile('index.html'),{url:'http://localhost/monitor/',runScripts:'outside-only'});
 try{
  window.eval(monitorFile('app.js')+';window.showFailures=(task,rows)=>{selected=task; events=new Map(rows.map(r=>[r.sequence,r]));renderRepairs();};');
  const task={taskId:'t',runId:'r',outcome:{status:'FAILED',reasonCode:'AGENT_RUNTIME_FAILED',
    summary:'Native Worker stopped without a committed delivery, Worker exit code 0'}};
  const row={nativeEventType:'task.failed',type:'ERROR_OCCURRED',occurredAt:'2026-12-29T10:01:55Z'};
  window.showFailures(task,[
   {...row,sequence:52,sessionId:'first',summary:'OpenCode failed upstream_error HTTP 503 — <img src=x> Bearer hiddenValue'},
   {...row,sequence:108,sessionId:'next',summary:'OpenCode failed empty-response — Response remained empty after two continuations',traceId:'trace-108'}
  ]);
  const pane=window.document.querySelector('#repairs');
  const [final,first,second]=pane.querySelectorAll('article');
  expect(final.textContent).toContain('AGENT_RUNTIME_FAILED');
  expect(final.textContent).toContain('Worker exit code 0');
  expect(first.textContent).toContain('失败事件 #52');
  expect(first.textContent).toContain('HTTP 503');
  expect(first.textContent).not.toContain('empty-response');
  expect(first.textContent).not.toContain('hiddenValue');
  expect(second.textContent).toContain('两次续写');
  expect(second.textContent).toContain('trace-108');
  expect(second.textContent).not.toContain('HTTP 503');
  expect(pane.querySelector('img')).toBeNull();
  expect(pane.textContent).not.toContain('失败—修改');
  window.showFailures({taskId:'another',runId:'r2',outcome:{status:'FAILED'}},[{...row,sequence:2,summary:'task.failed'}]);
  expect(pane.textContent).toContain('该事件未记录具体原因');
  expect(pane.textContent).not.toContain('empty-response');
  expect(pane.textContent).not.toContain('暂无已记录');
  window.showFailures({taskId:'clean',runId:'r3',outcome:{status:'COMPLETED'}},[]);
  expect(pane.textContent).toContain('暂无已记录');
 }finally{window.close();}
});

it('displays terminal failures without event rows and the matching model receipt without exposing credentials',()=>{
 const {window}=new JSDOM(monitorFile('index.html'),{url:'http://localhost/monitor/',runScripts:'outside-only'});
 try{
  window.eval(monitorFile('app.js')+';window.showFailures=task=>{selected=task;renderRepairs();};');
  window.showFailures({taskId:'t',runId:'r',outcome:{status:'BUDGET_EXCEEDED',summary:'Time limit reached'},
   modelReceipts:[{status:'FAILED',requestId:'req-1',gatewayRequestId:'gw-2',httpStatus:502,
    providerErrorMessage:'upstream disconnected api_key=privateValue',providerErrorMessageTruncated:true}]});
  const pane=window.document.querySelector('#repairs');
  for(const expected of ['任务预算耗尽','Time limit reached','req-1','gw-2','HTTP 502','upstream disconnected','消息已截断'])
   expect(pane.textContent).toContain(expected);
  expect(pane.textContent).not.toContain('privateValue');
 }finally{window.close();}
});

it('shows admission and Python causes, while shielding credentials, commands and earlier attempts',()=>{
 const {window}=new JSDOM(monitorFile('index.html'),{url:'http://localhost/monitor/',runScripts:'outside-only'});
 try{
  window.eval(monitorFile('app.js')+`;window.diagnose=(rows,task)=>{
   selected=task;events=new Map(rows.map(r=>[r.sequence,r]));renderTimeline();renderRepairs();
   renderExecutions([{recordId:'py1',exitCode:0,exceptionSummary:'ValueError: bad column password=secret123'}]);
  };window.cause=eventFailureReason;window.platformError=platformError;`);
  const admission={sequence:3,nativeEventType:'model.request.rejected',type:'ERROR_OCCURRED',summary:'INPUT_TOO_LARGE',providerDispatched:false};
  const task={runId:'run',taskId:'task',outcome:{status:'COMPLETED'},formalArtifactDeliveryStatus:'PARTIAL_ARCHIVE_FAILED'};
  window.diagnose([admission,{sequence:4,nativeEventType:'command.completed',type:'ERROR_OCCURRED',summary:'python -c private_script'}],task);
  const read=id=>window.document.getElementById(id).textContent;
  for(const id of ['repairs','timeline']){
   expect(read(id)).toContain('INPUT_TOO_LARGE');
   expect(read(id)).not.toContain('private_script');
  }
  expect(read('repairs')).toContain('交付归档失败');
  expect(read('repairs')).not.toContain('任务停止原因');
  expect(read('executions')).toContain('ValueError: bad column');
  expect(read('executions')).not.toContain('secret123');
  expect(window.platformError({type:'RUNTIME_FAILED'},{payload:{errorMessage:'No delivery'}})).toBe('No delivery');
  expect(window.platformError({type:'COMPLETE'},{message:'private answer'})).toBe('');
  const event={type:'MODEL_REQUEST_COMPLETED',requestId:'request-1',sessionId:'first'};
  const receipt={status:'FAILED',requestId:'request-1',sessionId:'second',providerErrorMessage:'other session'};
  expect(window.cause(event,{...task,modelReceipts:[receipt]})).toBe('');
  expect(window.cause(event,{...task,modelReceipts:[{...receipt,sessionId:'first',providerErrorMessage:'rate limited'}]})).toContain('rate limited');
 }finally{window.close();}
});

it('reports a failed page of history without implying complete diagnosis',async()=>{
 const {window}=new JSDOM(monitorFile('index.html'),{url:'http://localhost/monitor/',runScripts:'outside-only'});
 try{
  window.fetch=vi.fn(async()=>({ok:false,status:503,json:async()=>({message:'history unavailable Bearer abcxyz'})}));
  window.eval(monitorFile('app.js')+';window.loadEvents=()=>{selected={runId:"r",taskId:"t",engineType:"OPENCODE",outcome:{lastEventSequence:12}};return loadDiagnosisHistory();};');
  await window.loadEvents();
  const text=window.document.querySelector('#repairs').textContent;
  expect(text).toContain('history unavailable');
  expect(text).toContain('HTTP 503');
  expect(text).not.toContain('abcxyz');
  expect(text).not.toContain('暂无已记录');
 }finally{window.close();}
});
