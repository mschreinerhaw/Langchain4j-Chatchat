import { describe, expect, it } from "vitest";
import retriedStockTask from './fixtures/retried-stock-task.json';

import {
  runtimeObservationIdentity,
  runtimeObservationPresentation, businessEventPresentation, businessTaskProgress, executionWorkbench, userEventTimeline, taskTimelineRows,
  stageReviewCards, openCodeReceipt
} from "./runtimeObservationPresentation.js";
import { terminalEventForSnapshot } from './agentTaskTerminalEvents.js';

it('labels a completed native turn as Agent in the conversation', () => {
  const event = {eventId:'end', payload:{metadata:{openCode:true, nodeType:'DATA_ANALYSIS',
    workerActivity:{nativeEventType:'turn.completed'}}}};
  expect(openCodeReceipt(event)).toMatchObject({label:'Agent · 原生回合完成'});
});

it('replays streamed phase output and waits for the stage decision without opening MCP confirmation', () => {
  const attemptId = 'interactive-attempt';
  const run = {attemptId, status: 'WAIT_STAGE_REVIEW', canonicalState: 'WAITING_APPROVAL'};
  const event = (sequence, type, payload) => ({sequence, type, attemptId, payload: JSON.stringify(payload)});
  const receipts = [
    event(1, 'STAGE_OUTPUT', {stage: 'PLAN', index: 0, text: '计划已'}),
    event(2, 'STAGE_OUTPUT', {stage: 'PLAN', index: 1, text: '生成'}),
    event(3, 'STAGE_REVIEW', {stage: 'PLAN', state: 'PENDING'})
  ];
  expect(businessTaskProgress(receipts, run)).toMatchObject({current: 2, status: 'waiting', terminal: false});
  expect(terminalEventForSnapshot(receipts, run)).toBeNull();
  const asStep = receipt => ({stageReview: {...JSON.parse(receipt.payload), attemptId}});
  const approved = event(4, 'STAGE_REVIEW', {stage: 'PLAN', state: 'APPROVED'});
  expect(stageReviewCards([receipts[1], receipts[0], ...receipts, approved].map(asStep))).toEqual([
    expect.objectContaining({stage: 'PLAN', title: '计划生成', text: '计划已生成', state: 'APPROVED', attemptId})
  ]);
});

it('orders visible stage results by their receipts, including recovered events', () => {
  const receipt = (order, stage, attemptId = 'current') => ({
    order, timestamp: order * 1000, stageReview: {stage, attemptId, index: 0, text: stage}
  });
  const cards = stageReviewCards([receipt(9, 'PLAN'), receipt(7, 'EXPLORE'), receipt(1, 'UNDERSTAND', 'previous')], 'current');
  expect(cards.map(({stage, occurredAt}) => [stage, occurredAt])).toEqual([['EXPLORE', 7000], ['PLAN', 9000]]);
});

it('shows system workflow and report progress from the compacted task stream before completion', () => {
  const event = (sequence, metadata) => ({
    sequence, type:'RUNTIME_OBSERVATION', payload:JSON.stringify({payload:{metadata}})
  });
  const acquisition = event(1,{eventKind:'WORKFLOW_NODE',nodeType:'DATA_ACQUISITION',eventState:'RUNNING'});
  const analysis = event(2,{eventKind:'CODING_TASK_SUBMITTED',nodeType:'DATA_ANALYSIS',eventState:'RUNNING'});
  const repair = event(3,{eventKind:'CODING_TRACE',workerActivity:{normalizedType:'NODE_STRUCTURE_CHECK',validationState:'FAILED'}});
  const upload = event(4,{eventKind:'CODING_TRACE',workerActivity:{normalizedType:'ARTIFACT_UPLOADED'}});
  const explorationProposal = event(5,{eventKind:'CODING_TRACE',nodeType:'DATA_EXPLORATION',
    workerActivity:{normalizedType:'ARTIFACT_UPLOADED'}});
  const snapshot = {canonicalState:'EXECUTING'};
  const read = event(3,{eventKind:'CODING_TRACE',nodeType:'DATA_ANALYSIS',
    workerActivity:{normalizedType:'TOOL_STARTED',tool:'read_files',toolCallId:'read-analysis'}});
  expect(businessEventPresentation(acquisition)).toMatchObject({index:2,detail:'获取数据'});
  expect(businessTaskProgress([acquisition,analysis],snapshot).steps[3].detail).toBe('分析任务已提交');
  expect(businessEventPresentation(read)).toMatchObject({index:3,activity:{phase:3}});
  expect(businessEventPresentation(repair)).toMatchObject({index:3,status:'retrying',terminal:false});
  const progress = businessTaskProgress([acquisition,analysis,repair,upload],snapshot);
  expect(progress.steps[4]).toMatchObject({status:'active',detail:'成果已上传，等待运行时验收'});
  expect(progress.terminal).toBe(false);
  expect(businessEventPresentation(explorationProposal)).toMatchObject({
    index:2, detail:'取数提案待校验', terminal:false,
  });
});

it('shows knowledge query analysis during data exploration', () => {
  const metadata = state => ({eventKind:'CLINE_DISCOVERY_SEARCH_TERMS',retrievalPurpose:'KNOWLEDGE',eventState:state,stepId:2});
  const event = state => ({type:'RUNTIME_OBSERVATION',payload:{payload:{metadata:metadata(state)}}});
  expect(businessEventPresentation(event('RUNNING'))).toMatchObject({index:2,status:'active',
    detail:expect.any(String),activity:{kind:'KNOWLEDGE',state:'active'}});
  expect(businessEventPresentation(event('COMPLETED'))).toMatchObject({index:2,status:'active',
    detail:expect.any(String),activity:{kind:'KNOWLEDGE',state:'done'}});
  expect(businessEventPresentation(event('FAILED'))).toMatchObject({index:2,status:'error',terminal:false});
  expect(runtimeObservationIdentity({metadata:metadata('RUNNING')}))
    .toBe(runtimeObservationIdentity({metadata:metadata('COMPLETED')}));
});

it('streams and replays planning milestones in the chat workbench without advancing to analysis', () => {
  const nodeType = 'INTERPRETATION';
  const event = (sequence, metadata) => ({
    eventId: 'event-' + sequence, sequence, type:'RUNTIME_OBSERVATION', createTime:1000 * sequence,
    payload:JSON.stringify({payload:{metadata:{nodeType,...metadata}}})
  });
  const node = (sequence, nodeType, eventState) => event(sequence, {eventKind:'WORKFLOW_NODE',nodeType,eventState});
  const worker = (sequence, workerActivity) => event(sequence, {eventKind:'CODING_TRACE',
    taskId:'native-planner', codingEventType:'RECOVERY_RECONCILED',workerActivity});
  const events = [
    node(1,nodeType,'RUNNING'),
    worker(2,{normalizedType:'MODEL_REQUEST_STARTED'}),
    worker(3,{stage:'WAITING_MODEL'}),
    worker(4,{stage:'RECOVERING_MODEL'}),
    worker(5,{normalizedType:'MODEL_REQUEST_COMPLETED'}),
    worker(6,{normalizedType:'NODE_STRUCTURE_CHECK',validationState:'FAILED',terminal:false}),
    worker(7,{normalizedType:'NODE_STRUCTURE_CHECK',validationState:'PASSED'}),
    worker(8,{normalizedType:'ARTIFACT_UPLOADED'}),
    node(9,nodeType,'COMPLETED'),
    node(10,'CATALOG_SELECTION','RUNNING'),
    node(11,'CATALOG_SELECTION','COMPLETED'),
    node(12,'PARAMETER_BINDING','RUNNING'),
    node(13,'PARAMETER_BINDING','PARTIAL'),
    node(14,'WORKFLOW_ASSEMBLY','RUNNING'),
    node(15,'WORKFLOW_ASSEMBLY','COMPLETED'),
  ];
  const task = {canonicalState:'RUNNING'};
  const current = count => executionWorkbench(events.slice(0,count), task, 16000);
  expect(current(1).currentActivity).toBe('正在理解需求并生成解释计划');
  expect(current(3)).toMatchObject({status:'waiting',phaseTitle:'计划生成',currentActivity:'模型暂不可用，正在等待恢复'});
  expect(current(6)).toMatchObject({status:'retrying',phaseTitle:'计划生成',currentActivity:'正在修复计划成果结构'});
  expect(current(8)).toMatchObject({phaseTitle:'计划生成',currentActivity:'计划成果已上传，等待运行时验收',completedOperations:0});
  expect(current(10)).toMatchObject({phaseTitle:'计划生成',currentActivity:'正在选择授权目录',completedOperations:1});
  expect(current(15)).toMatchObject({phaseTitle:'计划生成',currentActivity:'工作流已组装',completedOperations:3});
  const replay = events.map(({eventId,sequence,...event}) => ({
    id:eventId,order:sequence,businessProgress:businessEventPresentation({...event,eventId,sequence})
  }));
  const view = executionWorkbench(replay,task,16000);
  expect(view.visibleActivities.map(row=>row.sequence)).toEqual(events.map(event=>event.sequence));
  expect(view.visibleActivities.map(row=>row.title)).toContain('已记录已知参数，仍有参数待补充');
  expect(view.steps[1].status).toBe('done');
  expect(view.steps[2].status).toBe('pending');
  expect(view.visibleActivities.some(row=>row.state==='active')).toBe(false);
});

it('retains terminal event time when no operation is attached',()=>{
 const rows=userEventTimeline([{sequence:1,eventId:'failed',type:'ERROR',status:'FAILED',createTime:'2026-11-12T01:02:03Z'}]);
 expect(rows).toHaveLength(1);expect(rows[0].observedAt).toBe(Date.parse('2026-11-12T01:02:03Z'));
 expect(rows[0].timeLabel).not.toBe('时间未记录');
});
it('projects committed Native receipts using their real operation identity and clock without counting replays twice',()=>{
  const native=(sequence,normalizedType,receipt)=>({sequence,eventId:`parent-${sequence}`,type:'RUNTIME_OBSERVATION',createTime:1000+sequence*1000,payload:{metadata:{eventKind:'CODING_TRACE',codingEventType:'RECOVERY_RECONCILED',payload:{normalizedType,...receipt}}}});
  const events=[native(1,'MODEL_REQUEST_STARTED',{requestId:'provider-a',startedAt:2000}),native(2,'MODEL_REQUEST_COMPLETED',{requestId:'provider-a',startedAt:2000,finishedAt:4000,durationMs:2000}),native(3,'TOOL_STARTED',{tool:'read_files',toolCallId:'read-a'}),native(4,'TOOL_COMPLETED',{tool:'read_files',toolCallId:'read-a'}),native(5,'COMMAND_STARTED',{operationId:'cmd-native-a',startedAt:6000})];
  const view=executionWorkbench([...events,events[1]],{canonicalState:'RUNNING',executionSnapshot:{createTime:1000}},9000);
  expect(view.status).toBe('active');expect(view.completedOperations).toBe(2);expect(view.phaseTitle).toBe('数据分析');expect(view.elapsedLabel).toBe('00:08');expect(view.phaseElapsedLabel).toBe('00:03');
  expect(view.currentActivity).toBe('分析计算正在执行');expect(view.timings.find(t=>t.kind==='MODEL').durationLabel).toBe('00:02');
});

it('keeps a running parent active while explicitly showing that independent operation receipts have not arrived',()=>{
  const view=executionWorkbench([],{canonicalState:'RUNNING',executionSnapshot:{createTime:1000}},6000);
  expect(view.status).toBe('active');expect(view.completedOperations).toBe(0);expect(view.currentEvidenceLabel).toBe('尚无独立操作确认');expect(view.elapsedLabel).toBe('00:05');
});

it('does not present missing historical Native receipts as zero executed operations',()=>{
  const dispatch={sequence:1,type:'RUNTIME_OBSERVATION',createTime:1000,payload:{metadata:{eventKind:'CODING_TASK_SUBMITTED',taskId:'native-existing'}}};
  const view=executionWorkbench([dispatch],{canonicalState:'RUNNING'},5000);
  expect(view.completedOperations).toBeNull();expect(view.status).toBe('active');expect(view.alerts.join(' ')).toContain('原生执行回执尚未同步');
});

it('reads Native identity from compacted persisted JSON even when workerActivity contains only timing fields',()=>{
  const event={sequence:22,type:'RUNTIME_OBSERVATION',createTime:4000,payload:JSON.stringify({payload:{metadata:{eventKind:'CODING_TRACE',codingEventType:'RECOVERY_RECONCILED',payload:{normalizedType:'MODEL_REQUEST_COMPLETED',requestId:'real-request',status:'SUCCEEDED',startedAt:2000,finishedAt:4000},workerActivity:{status:'SUCCEEDED',durationMs:2000}}}})};
  const view=executionWorkbench([event],{canonicalState:'EXECUTING',executionSnapshot:{createTime:1000}},5000);
  expect(view.completedOperations).toBe(1);expect(view.status).toBe('active');expect(view.allActivities[0].operationId).toBe('real-request');
});

it('returns to data exploration after coding, preserving actual phase duration and raw receipts',()=>{
  const events=[{sequence:1,type:'RUNTIME_OBSERVATION',createTime:1000,payload:{metadata:{eventKind:'CODING_TRACE',
    workerActivity:{type:'CODE_READY',scriptVersion:1}}}},
    {sequence:2,type:'RUNTIME_OBSERVATION',createTime:2000,payload:{metadata:{eventKind:'CODING_TRACE',
      workerActivity:{type:'TOOL_STARTED',tool:'input_read',toolCallId:'read'}}}}];
  const before=JSON.stringify(events),view=executionWorkbench(events,{status:'running'},5000);
  expect(view.phaseTitle).toBe('数据探索');expect(view.current).toBe(3);
  expect(view.phaseElapsedLabel).toBe('00:03');expect(JSON.stringify(events)).toBe(before);
});

it('aggregates only consecutive equivalent events and always exposes permission and confirmation alerts',()=>{
  const event=(sequence,type='TOOL_STARTED',tool='input_read')=>({sequence,type:'RUNTIME_OBSERVATION',payload:{metadata:{
    eventKind:'CODING_TRACE',workerActivity:{type,tool,toolCallId:`read-${sequence}`,status:'RUNNING'}}}});
  const events=[event(1),event(2),{sequence:3,type:'NEEDS_CONFIRMATION'},event(4),
    {sequence:5,type:'PERMISSION_DENIED'},{sequence:6,type:'PERMISSION_DENIED'}];
  const before=JSON.stringify(events),rows=userEventTimeline(events);
  expect(rows.map(row=>row.count)).toEqual([2,1,1,1,1]);
  expect(rows.filter(row=>row.critical)).toHaveLength(3);
  expect(rows.flatMap(row=>row.sourceEvents)).toEqual(events);
  expect(JSON.stringify(events)).toBe(before);
  const error=businessEventPresentation({type:'ERROR',payload:{errorMessage:'Primary Coding report cites data outside its authorized immutable inputs'}});
  expect(error.reason).toContain('执行失败');expect(error.reason).not.toContain('Primary');
});

it('updates a completed operation in place instead of leaving a spinning start row',()=>{
  const event=(sequence,type)=>({sequence,type:'RUNTIME_OBSERVATION',createTime:sequence*1000,payload:{metadata:{
    eventKind:'CODING_TRACE',taskId:'t',workerActivity:{type,tool:'input_read',toolCallId:'same',status:'SUCCEEDED'}}}});
  const events=[event(1,'TOOL_STARTED'),event(2,'TOOL_STARTED'),event(3,'TOOL_FINISHED'),event(4,'TOOL_STARTED')],before=JSON.stringify(events);
  const rows=userEventTimeline(events);
  expect(rows).toHaveLength(1);expect(rows[0].state).toBe('done');expect(rows[0].count).toBe(1);
  expect(rows[0].sourceEvents).toEqual(events);expect(rows[0].durationLabel).toBe('00:02');
  expect(JSON.stringify(events)).toBe(before);
});

it('keeps distinct resource call lifecycles even when the summary uses a shared exploration category',()=>{
  const event=(sequence,type,id,tool)=>({sequence,type:'RUNTIME_OBSERVATION',createTime:sequence*1000,payload:{metadata:{
    eventKind:'CODING_TRACE',taskId:'t',workerActivity:{type,tool,toolCallId:id,status:'SUCCEEDED'}}}});
  const rows=userEventTimeline([event(1,'TOOL_STARTED','first','market_search'),event(2,'TOOL_FINISHED','first','market_search'),
    event(3,'TOOL_STARTED','second','market_get_history'),event(4,'TOOL_FINISHED','second','market_get_history')]);
  expect(rows).toHaveLength(2);expect(rows.map(row=>row.durationLabel)).toEqual(['00:01','00:01']);
  expect(rows.every(row=>row.state==='done'&&row.sourceEvents.length===2)).toBe(true);
});

it('settles model admission rows even when the durable operation identity arrives only on resolution',()=>{
  const event=(sequence,type,operationId)=>({sequence,type:'RUNTIME_OBSERVATION',payload:{metadata:{
    eventKind:'CODING_TRACE',taskId:'t',operationId,workerActivity:{type,modelCall:1,admissionPending:type==='MODEL_STARTED'}}}});
  const rows=userEventTimeline([event(1,'MODEL_STARTED',null),event(2,'MODEL_RESOLVED','model-1')]);
  expect(rows).toHaveLength(1);expect(rows[0].state).toBe('done');expect(rows[0].sourceEvents).toHaveLength(2);
});

describe('business task progress', () => {
  it('groups repeated knowledge search and reads into one live exploration activity',()=>{
    const event=(sequence,type,tool)=>({sequence,type:'RUNTIME_OBSERVATION',payload:{metadata:{eventKind:'CODING_TRACE',
      taskId:'knowledge-task',workerActivity:{type,tool,toolCallId:`call-${sequence}`,status:'SUCCEEDED'}}}});
    const first=[event(1,'TOOL_STARTED','knowledge_search'),event(2,'TOOL_FINISHED','knowledge_search')];
    const reading=executionWorkbench([...first,event(3,'TOOL_STARTED','knowledge_read')],{status:'running'});
    expect(reading.allActivities.filter(row=>row.kind==='KNOWLEDGE')).toHaveLength(1);
    expect(reading.allActivities.find(row=>row.kind==='KNOWLEDGE').state).toBe('active');
  });
  it('replays the 216 real task receipts: failed operations do not defeat the successful parent', () => {
    const {events,snapshot}=retriedStockTask;
    const task={status:'running',executionSnapshot:{...snapshot,canonicalState:'REPAIRING'}};
    const repairing=executionWorkbench(events.filter(e=>e.sequence<=121),task);
    expect(repairing.terminal).toBe(false);expect(repairing.status).toBe('retrying');
    const completed=executionWorkbench(events,{status:'failed',executionSnapshot:snapshot});
    expect(completed.terminal).toBe(true);expect(completed.status).toBe('done');
    expect(completed.current).toBe(5);
    expect(events.filter(e=>[120,121].includes(e.sequence)).every(e=>e.status==='FAILED')).toBe(true);
  });
  it('keeps a failed execution record while reporting ongoing recovery as active', () => {
    const events=[{type:'ERROR',status:'FAILED',sequence:1},
      {type:'RUNTIME_OBSERVATION',status:'RUNNING',sequence:2,
        payload:{metadata:{eventKind:'CODING_TRACE',codingEventType:'TASK_STARTED',eventState:'RUNNING'}}}];
    const progress=businessTaskProgress(events,{canonicalState:'REPAIRING'});
    expect(progress.terminal).toBe(false);expect(progress.status).toBe('retrying');
    expect(progress.steps[3].status).toBe('active');
  });
  const coding = (type, state = 'RUNNING', sequence = 1, extra = {}) => ({ sequence, type: 'RUNTIME_OBSERVATION',
    status: 'RUNNING', payload: JSON.stringify({ payload: { metadata: { eventKind: 'CODING_TRACE',
      codingEventType: type, eventState: state, ...extra } } }) });
  it('keeps five stable numbers while twenty recovery receipts leave the original log intact', () => {
    const initial = [coding('TASK_CREATED'), coding('TASK_STARTED', 'RUNNING', 2)];
    const events = [...initial, ...Array.from({ length: 20 }, (_, i) => coding('RECOVERY_RECONCILED', 'RUNNING', i + 3)),
      coding('BUDGET_UPDATED', 'RUNNING', 23)];
    const before = JSON.stringify(events);
    const result = businessTaskProgress(events);
    expect(result.steps).toEqual(businessTaskProgress(initial).steps);
    expect(result.label).toBe('4/5');
    expect(result.steps.map(step => step.number)).toEqual([1, 2, 3, 4, 5]);
    expect(result.steps.filter(step => step.status === 'active')).toHaveLength(1);
    expect(JSON.stringify(events)).toBe(before); expect(events).toHaveLength(23);
    expect(JSON.stringify(result)).not.toMatch(/Cline|Python|RECOVERY_RECONCILED|BUDGET_UPDATED/);
  });
  it('groups parent task creation and start in the same receiving step', () => {
    const result = businessTaskProgress([{ type: 'TASK_CREATED' }, { type: 'TASK_STARTED' }, { type: 'RUNTIME_STARTED' }]);
    expect(result.label).toBe('1/5'); expect(result.steps.filter(step => step.status === 'done')).toHaveLength(1);
    expect(result.steps[0].title).toBe('需求理解');
  });
  it.each([['FAILED', 'error'], ['CANCELLED', 'cancelled'], ['TIMED_OUT', 'timeout']])(
    'keeps %s on its own step despite ordinary later events and a close notification', (state, expected) => {
      const events = [coding('EXECUTION_STARTED'), coding('EXECUTION_FINISHED', state, 2, { errorMessage: '输入文件不可读' }),
        coding('RECOVERY_RECONCILED', 'RUNNING', 3), coding('TASK_STARTED', 'RUNNING', 4),
        { type: 'COMPLETE', sequence: 5, status: 'SUCCESS' }];
      const result = businessTaskProgress(events, { status: 'completed' });
      expect(result.steps[3]).toMatchObject({ status: expected, detail: '输入文件不可读' });
      expect(result.status).toBe(expected); expect(result.label).toBe('4/5');
      expect(result.steps[4].status).not.toBe('done');
    });
    it('folds repeated news and market calls by resource while retaining their distinct progress',()=>{
      const event=(sequence,type,tool)=>({sequence,type:'RUNTIME_OBSERVATION',payload:{metadata:{eventKind:'CODING_TRACE',taskId:'research',workerActivity:{type,tool,toolCallId:`r-${sequence}`,status:'SUCCEEDED'}}}});
      const view=executionWorkbench([event(1,'TOOL_FINISHED','news_search'),event(2,'TOOL_FINISHED','news_get_article'),
        event(3,'TOOL_FINISHED','market_search'),event(4,'TOOL_STARTED','market_get_history')],{status:'running'});
      expect(view.allActivities.filter(row=>row.kind==='NEWS')).toHaveLength(1);
      expect(view.allActivities.filter(row=>row.kind==='MARKET')).toHaveLength(1);
      expect(view.allActivities.find(row=>row.kind==='NEWS').state).toBe('done');
      expect(view.allActivities.find(row=>row.kind==='MARKET').state).toBe('active');
    });
  it('uses explicit deadlines and parent failure, never event counts, elapsed time or log wording', () => {
    const events = [coding('EXECUTION_STARTED'), { type: 'UNKNOWN', status: 'RUNNING', payload: { message: 'successful Python final result' } }];
    expect(businessTaskProgress(events).label).toBe('4/5');
    const result = businessTaskProgress(events, { status: 'TIME_BUDGET_EXHAUSTED' });
    expect(result.steps[3].status).toBe('timeout'); expect(result.label).toBe('4/5');
    expect(businessEventPresentation(coding('TASK_FINISHED', 'CANCELLED', 4, { reasonCode: 'DEADLINE_EXCEEDED' })).status).toBe('timeout');
  });
  it('does not treat code committed, execution finished or validation as a final report', () => {
    for (const type of ['CODE_COMMITTED', 'EXECUTION_FINISHED', 'VALIDATION_RECORDED']) {
      const result = businessTaskProgress([coding(type, 'COMPLETED')]);
      expect(result.terminal).toBe(false); expect(result.steps[4].status).not.toBe('done');
    }
    const result = businessTaskProgress([coding('TASK_FINISHED', 'COMPLETED')], { status: 'SUCCEEDED' });
    expect(result.status).toBe('done'); expect(result.label).toBe('5/5');
    expect(result.steps[2].status).toBe('unrecorded');
    expect(businessTaskProgress([{type:'RUNTIME_OBSERVATION',payload:{metadata:{eventKind:'FILE_ANALYSIS',stage:'CLINE_SUBMITTING',eventState:'COMPLETED'}}}])
      .steps[3].status).toBe('active');
    expect(businessTaskProgress([{type:'RUNTIME_OBSERVATION',payload:{metadata:{eventKind:'CODING_INPUT_READY'}}}]).steps[2].status).toBe('done');
  });
  it('does not mistake partial or missing input for success and conceals internal names in errors', () => {
    expect(businessTaskProgress([], {status: 'PARTIAL'}).status).toBe('partial');
    const result = businessTaskProgress([coding('EXECUTION_STARTED')], {status: 'FAILED', errorMessage: 'Cline Python RECOVERY_RECONCILED failed'});
    expect(result.reason).not.toMatch(/Cline|Python|RECOVERY_RECONCILED/);
    expect(businessTaskProgress([], {status: 'NO_PRESENTABLE_RESULT'}).status).toBe('empty');
  });
  it('only an explicit new attempt resets the business projection while old failure receipts remain intact', () => {
    const events = [{...coding('TASK_FINISHED','FAILED',1),attemptId:'attempt-1'},
      {...coding('TASK_STARTED','RUNNING',2),attemptId:'attempt-1'},
      {...coding('TASK_CREATED','RUNNING',3),attemptId:'attempt-2'}];
    expect(businessTaskProgress(events.slice(0,2)).status).toBe('error');
    const result = businessTaskProgress(events,{status:'RUNNING',attemptId:'attempt-2'});
    expect(result.status).toBe('active');expect(result.label).toBe('4/5');
    expect(events[0].attemptId).toBe('attempt-1');expect(events).toHaveLength(3);
  });
});

describe("runtime observation presentation", () => {
  it("separates coverage and binding phases without creating a new identity on completion", () => {
    for (const [phase, title] of [["tool_result_review_coverage", "模板覆盖检查"], ["tool_result_review_binding", "受控参数绑定"]]) {
      const metadata = { eventKind: "TOOL_REVIEW_STAGE", modelPhase: phase, stepId: 25, attempt: 2, eventState: "STARTED" };
      expect(runtimeObservationPresentation({ metadata })).toEqual({ title, toolName: "tool_review_stage", status: "active" });
      expect(runtimeObservationPresentation({ metadata: { ...metadata, eventState: "FAILED" } }).status).toBe("error");
      expect(runtimeObservationIdentity({ metadata })).toBe(runtimeObservationIdentity({ metadata: { ...metadata, eventState: "COMPLETED" } }));
      expect(runtimeObservationIdentity({ metadata })).not.toBe(runtimeObservationIdentity({ metadata: { ...metadata, attempt: 3 } }));
    }
  });
  it('shows preparation and submission without claiming Cline has started',()=>{
    for(const stage of ['FILE_REFERENCES_PREPARING','CLINE_SUBMITTING','RESULT_VALIDATING']) {
      const progress=runtimeObservationPresentation({metadata:{eventKind:'FILE_ANALYSIS',stage,eventState:'RUNNING'}});
      expect(progress.status).toBe('active');expect(progress.title).not.toContain('正在分析文件');
      expect(runtimeObservationPresentation({metadata:{eventKind:'FILE_ANALYSIS',stage,eventState:'FAILED'}}).status).toBe('error');
      expect(runtimeObservationPresentation({metadata:{eventKind:'FILE_ANALYSIS',stage,eventState:'COMPLETED'}}).status).toBe('done');
    }
  });
  it('preserves every Coding event identity across replay and distinguishes attempts',()=>{
    const metadata={eventKind:'CODING_TRACE',taskId:'task',eventId:'event-1',sequence:1,
      codingEventType:'EXECUTION_STARTED',eventState:'RUNNING'};
    expect(runtimeObservationPresentation({metadata})).toEqual({title:'执行 Python 程序',toolName:'coding_agent',status:'active'});
    expect(runtimeObservationIdentity({metadata})).toBe(runtimeObservationIdentity({metadata:{...metadata}}));
    expect(runtimeObservationIdentity({metadata})).not.toBe(runtimeObservationIdentity({metadata:{...metadata,eventId:'event-2',sequence:2}}));
  });
  it("keeps request progress active until the whole turn completes", () => {
    const metadata = { eventKind: "HARNESS_TURN", eventState: "RUNNING", stage: "EVIDENCE_REQUEST_FINISHED",
      turn: 1, datasetFingerprint: "sources-a", completedRequestCount: 1, requestCount: 2 };
    expect(runtimeObservationPresentation({ metadata })).toEqual({ title: "取证已返回 1/2",
      toolName: "model_native_harness", status: "active" });
    expect(runtimeObservationIdentity({ metadata })).toBe(runtimeObservationIdentity({ metadata: { ...metadata, eventState: "COMPLETED" } }));
  });
  it("keeps model-directed evidence turns separately observable", () => {
    const first = { metadata: { eventKind: "HARNESS_TURN", turn: 1, datasetFingerprint: "sources-a" } };
    const second = { metadata: { ...first.metadata, turn: 2 } };
    expect(runtimeObservationPresentation(first)).toEqual({ title: "模型分析与证据访问",
      toolName: "model_native_harness", status: "done" });
    expect(runtimeObservationIdentity(first)).not.toBe(runtimeObservationIdentity(second));
    const started = { metadata: { ...first.metadata, eventState: "STARTED" } };
    expect(runtimeObservationPresentation(started).status).toBe("active");
    expect(runtimeObservationIdentity(started)).toBe(runtimeObservationIdentity(first));
  });
  it('presents visualization planning as an independent Runtime step', () => {
    expect(runtimeObservationPresentation({ metadata: { eventKind: 'VISUALIZATION_PLANNING',
      stage: 'VISUALIZATION_PLANNING', planning: { modelCalls: 0, verifiedBlockCount: 1 } } }))
      .toEqual({ title: '图形化规划', toolName: 'visualization_planning', status: 'done' });
  });
  it("keeps the analysis graph active until its matching completion event", () => {
    const started = { metadata: {
      eventKind: "ANALYSIS_GRAPH", eventState: "STARTED",
      type: "unified_question_analysis_started", graphId: "run-1:analysis"
    } };
    const completed = { metadata: {
      ...started.metadata, eventState: "COMPLETED", type: "unified_question_analysis_completed"
    } };

    expect(runtimeObservationPresentation(started)).toEqual({
      title: "分析全部数据", toolName: "analysis_graph", status: "active"
    });
    expect(runtimeObservationPresentation(completed)).toEqual({
      title: "全部数据分析完成", toolName: "analysis_graph", status: "done"
    });
    expect(runtimeObservationIdentity(started)).toBe("analysis-graph:run-1:analysis");
    expect(runtimeObservationIdentity(completed)).toBe(runtimeObservationIdentity(started));
  });

  it("treats legacy graph-start observations as active", () => {
    expect(runtimeObservationPresentation({ metadata: {
      type: "unified_question_analysis_started", datasetCount: 9
    } })).toEqual({ title: "分析全部数据", toolName: "analysis_graph", status: "active" });
  });

  it("shows Knowledge Skill extraction and application as distinct auditable events", () => {
    const extracted = { metadata: {
      eventKind: "KNOWLEDGE_SKILLS", eventState: "COMPLETED",
      stage: "SKILLS_EXTRACTED", skillCount: 2
    } };
    const applied = { metadata: {
      eventKind: "KNOWLEDGE_SKILLS", eventState: "APPLIED",
      stage: "CONTEXT_APPLIED", applied: true, sourceCount: 3
    } };

    expect(runtimeObservationPresentation(extracted)).toEqual({
      title: "\u63d0\u53d6 Knowledge Skills", toolName: "knowledge_skills", status: "done"
    });
    expect(runtimeObservationPresentation(applied)).toEqual({
      title: "\u5e94\u7528 Knowledge Skills", toolName: "knowledge_skills", status: "done"
    });
    expect(runtimeObservationIdentity(extracted)).toBe("knowledge-skills:SKILLS_EXTRACTED");
    expect(runtimeObservationIdentity(applied)).toBe("knowledge-skills:CONTEXT_APPLIED");
  });

  it("shows an explicit warning when Knowledge Skills were not applied", () => {
    const payload = { metadata: {
      eventKind: "KNOWLEDGE_SKILLS", eventState: "NOT_APPLIED",
      stage: "CONTEXT_APPLIED", applied: false, status: "not_configured"
    } };

    expect(runtimeObservationPresentation(payload)).toEqual({
      title: "Knowledge Skills \u672a\u5e94\u7528", toolName: "knowledge_skills", status: "warning"
    });
  });

  it("renders a typed plan validation failure as a visible warning", () => {
    const payload = {
      metadata: {
        type: "lifecycle",
        stage: "initial",
        eventKind: "DAG_VALIDATION",
        eventState: "FAILED",
        valid: false,
        executable: false
      }
    };

    expect(runtimeObservationPresentation(payload)).toEqual({
      title: "检测到 DAG 漂移",
      toolName: "dag_validation",
      status: "warning"
    });
    expect(runtimeObservationIdentity(payload)).toBe("dag-validation:initial");
  });

  it("keeps older typed lifecycle validation failures visible", () => {
    const payload = {
      contentPreview: "localized text is not used for classification",
      metadata: {
        type: "lifecycle",
        stage: "rewrite",
        valid: false,
        executable: false
      }
    };

    expect(runtimeObservationPresentation(payload)).toEqual({
      title: "执行计划校验失败",
      toolName: "dag_validation",
      status: "warning"
    });
    expect(runtimeObservationIdentity(payload)).toBe("dag-validation:rewrite");
  });

  it("maps model tool-result review start and completion to one observable phase", () => {
    const started = { metadata: {
      eventKind: "MODEL_INFERENCE", eventState: "STARTED",
      modelPhase: "tool_result_review", stepId: "step-2"
    } };
    const completed = { metadata: { ...started.metadata, eventState: "COMPLETED" } };

    expect(runtimeObservationIdentity(started)).toBe("model-inference:tool_result_review:step-2");
    expect(runtimeObservationIdentity(completed)).toBe(runtimeObservationIdentity(started));
    expect(runtimeObservationPresentation(started)).toEqual({
      title: "模型审查工具结果", toolName: "model_inference", status: "active"
    });
    expect(runtimeObservationPresentation(completed).status).toBe("done");
  });

  it("renders lifecycle observations as backend phases instead of tool results", () => {
    const payload = { metadata: {
      type: "lifecycle", lifecyclePhase: "final_synthesis", stage: "initial"
    } };

    expect(runtimeObservationPresentation(payload)).toEqual({
      title: "生成回答", toolName: "agent_lifecycle", status: "active"
    });
    expect(runtimeObservationIdentity(payload)).toBe("lifecycle:final_synthesis:initial");
  });
});


it("shows one business analysis row and counts each operation once across updates", () => {
  const trace = (eventId, normalizedType, receipt) => ({
    eventId, toolName: "coding_agent", type: "RUNTIME_OBSERVATION",
    payload: JSON.stringify({ payload: { metadata: {
      eventKind: "CODING_TRACE", taskId: "analysis-task", payload: { normalizedType, ...receipt }
    } } })
  });
  const question = { eventId: "question", type: "QUESTION" };
  const start = { eventId: "analysis-start", toolName: "coding_agent", type: "RUNTIME_OBSERVATION" };
  const modelStart = trace("model-start", "MODEL_REQUEST_STARTED", { requestId: "request" });
  const modelDone = trace("model-done", "MODEL_REQUEST_COMPLETED", { requestId: "request" });
  const tool = trace("tool", "TOOL_STARTED", { toolCallId: "read", tool: "read_files" });
  const heartbeat = trace("heartbeat", "OBSERVATION", {});
  const result = { eventId: "result", type: "RESULT" };
  const initial = taskTimelineRows([question, start, modelStart, modelDone, heartbeat]);
  expect(initial).toEqual([question, {
    eventId: "business-analysis", type: "BUSINESS_ANALYSIS", analysisStepCount: 1
  }]);
  expect(taskTimelineRows([question, start, modelStart, modelDone, heartbeat, tool, result])).toEqual([
    question, { ...initial[1], analysisStepCount: 2 }, result
  ]);
});

it("shows Java workflow assembly rejection in the planning timeline", () => {
  expect(runtimeObservationPresentation({
    metadata: {
      eventKind: "DAG_VALIDATION",
      eventState: "FAILED",
      plannerGenerationMode: "CLINE_NATIVE",
      plannerEnhancementStatus: "WORKFLOW_ASSEMBLY_REJECTED"
    }
  })).toEqual({ title: "工作流组装失败", toolName: "dag_validation", status: "warning" });
});

it('shows native compaction separately from ordinary analysis and retains its latency', () => {
  const activity = { executionStage:'COMPACTION', normalizedType:'MODEL_REQUEST_STARTED' };
  const receipt = () => openCodeReceipt({eventId:'event',payload:{metadata:{openCode:true,
    nodeType:'DATA_ANALYSIS',workerActivity:activity}}});
  expect(receipt().label).toBe('正在压缩上下文');
  Object.assign(activity,{normalizedType:'MODEL_REQUEST_COMPLETED',status:'SUCCEEDED',durationMs:18000});
  expect(receipt().label).toBe('上下文压缩完成');
  expect(receipt().text).toContain('18');
  activity.status='FAILED';
  expect(receipt().label).toBe('上下文压缩未完成');
  activity.executionStage='PRIMARY_ANALYSIS';
  expect(receipt().label).toBe('模型响应已返回');
});

it('distinguishes OpenCode failure from a delivery check or invocation error', () => {
  const label = nativeEventType => openCodeReceipt({eventId:'e',payload:{metadata:{
    openCode:true,workerActivity:{nativeEventType,normalizedType:'ERROR_OCCURRED'}
  }}}).label;
  expect(label('task.failed')).toBe('OpenCode · 执行失败');
  expect(label('delivery.selection.invalid')).toBe('交付文件未通过选择校验');
  expect(label('tool.failed')).toBe('调用异常');
});
