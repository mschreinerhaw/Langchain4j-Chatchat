import { afterEach, describe, expect, it, vi } from "vitest";
import { apiRequest, submitAgentTask, fetchAgentTaskEvents, streamAgentTaskEvents } from "../../services/api";

vi.mock("../../services/api", async (importOriginal) => ({
  ...await importOriginal(), apiRequest: vi.fn(), submitAgentTask: vi.fn(),
  fetchAgentTaskEvents: vi.fn(), streamAgentTaskEvents: vi.fn()
}));
afterEach(() => {vi.useRealTimers();vi.resetAllMocks();vi.unstubAllGlobals();});

it.each([
  {draft: '', expected: '原始需求'},
  {draft: '已有草稿', expected: '已有草稿'}
])('returns to the composer after a negative stage decision with $expected', async ({draft, expected}) => {
  const message = {id: 'assistant', taskId: 'task'};
  const stage = {stage: 'PLAN', attemptId: 'attempt'};
  const focusComposer = vi.fn();
  const context = {question: draft, messages: [{role: 'user', content: '原始需求'}, message],
    composerBusy: true, effectiveTenantId: () => 'tenant', $refs: {promptComposer: {focusComposer}},
    lastUserQuestion: ChatAssistantView.methods.lastUserQuestion,
    focusStageCorrection: ChatAssistantView.methods.focusStageCorrection};
  apiRequest.mockResolvedValue({status: 'CANCELLED'});

  await ChatAssistantView.methods.handleStageReview.call(context, {message, stage, choice: 'STOP'});
  expect(apiRequest).toHaveBeenCalledWith('/agent/tasks/task/stage-review?tenantId=tenant', {
    method: 'POST', body: JSON.stringify({attemptId: 'attempt', stage: 'PLAN', choice: 'STOP'})
  });
  expect(context.question).toBe(expected);
  expect(focusComposer).not.toHaveBeenCalled();
  context.composerBusy = false;
  context.focusStageCorrection();
  expect(focusComposer).toHaveBeenCalledOnce();
});

it('submits the corrected requirement to the backend and switches the same task to the new attempt', async () => {
  const message = {id: 'assistant', taskId: 'task', executionSnapshot: {attemptId: 'old', attemptNumber: 1}};
  const stage = {stage: 'UNDERSTAND', attemptId: 'old'};
  const run = {taskId: 'task', question: '原始需求', taskEventSequence: 30};
  const context = {runningContexts: {session: run}, effectiveTenantId: () => 'tenant'};
  apiRequest.mockResolvedValue({taskId: 'task', parentAttemptId: 'old', attemptId: 'new',
    attemptNumber: 2, status: 'PENDING', question: '已更正需求'});

  await ChatAssistantView.methods.handleStageReview.call(context, {
    message, stage, choice: 'REVISE', correctedQuestion: '已更正需求'
  });

  expect(apiRequest).toHaveBeenCalledWith('/agent/tasks/task/stage-review?tenantId=tenant', {
    method: 'POST', body: JSON.stringify({attemptId: 'old', stage: 'UNDERSTAND',
      choice: 'REVISE', correctedQuestion: '已更正需求'})
  });
  expect(message.executionSnapshot.attemptId).toBe('new');
  expect(message.taskTitle).toBe('已更正需求');
  expect(message.stageReviewSubmitting).toBe('');
  expect(run.question).toBe('已更正需求');
  expect(run.taskEventSequence).toBe(30);
});

describe('Zhice contextual question suggestions',()=>{
 it('uses the chat endpoint with the current owned conversation and ready attachment ids',async()=>{
  apiRequest.mockResolvedValue({ideas:[{title:'确认范围',prompt:'请确认影响范围'}]});
  const context={workspaceContext:{workspaceId:'zhice'},conversationId:'owned',composerAttachments:[{state:'ready',asset:{id:'file'}}]};
  const signal=new AbortController().signal;
  await ChatAssistantView.methods.suggestChatIdeas.call(context,{draft:'登录超时',agentId:'ops',signal});
  expect(apiRequest).toHaveBeenCalledWith('/interactions/ideas',expect.objectContaining({method:'POST',workspaceContext:context.workspaceContext,signal}));
  expect(JSON.parse(apiRequest.mock.calls[0][1].body)).toEqual({draft:'登录超时',agentId:'ops',conversationId:'owned',fileIds:['file']});
 });
 it('blocks suggestion generation while an attachment is incomplete',async()=>{
  await expect(ChatAssistantView.methods.suggestChatIdeas.call({composerAttachments:[{state:'failed'}]},{draft:'draft'})).rejects.toThrow('附件');expect(apiRequest).not.toHaveBeenCalled();
 });
});

describe('task completion reconciles with the backend lifecycle', () => {
  it('closes nested execution steps before saving a manually stopped conversation', async () => {
    apiRequest.mockResolvedValue({ status: 'KILLED' });
    const assistant = {
      role: 'assistant', content: 'Partial result', streaming: false, status: 'running',
      steps: [{ status: 'active', children: [{ status: 'waiting' }, { status: 'done' }] }]
    };
    const run = { taskId: 'task', question: 'question', messages: [assistant] };
    const ctx = {
      activeRunContext: run, effectiveTenantId: () => 'tenant', isActiveRun: () => true,
      markContextCancelled: ChatAssistantView.methods.markContextCancelled,
      emitActiveConversationSnapshot: vi.fn(), saveHistory: vi.fn(), removeRunContext: vi.fn(),
      cancelMcpConfirmation: vi.fn(), scrollMessages: vi.fn()
    };

    await ChatAssistantView.methods.killActiveRun.call(ctx);

    expect(apiRequest).toHaveBeenCalledWith('/agent/tasks/runtime/tasks/task/kill?tenantId=tenant', { method: 'POST' });
    expect(ctx.saveHistory).toHaveBeenCalledWith('question', 'cancelled', run);
    expect(assistant).toMatchObject({
      content: 'Partial result', executionTerminal: true, streaming: false, status: 'cancelled',
      steps: [{ status: 'cancelled', children: [{ status: 'cancelled' }, { status: 'done' }] }]
    });
    expect(ctx.messages).toEqual([assistant]);
    expect(ctx.conversationStatus).toBe('cancelled');
  });

  it('recovers an already completed report when the user presses stop after delivery', async () => {
    const snapshot = {status: 'SUCCESS', canonicalState: 'SUCCEEDED'};
    apiRequest.mockResolvedValue(snapshot);
    const message = {role: 'assistant', taskId: 'task', steps: [{status: 'active'}],
      status: 'running', streaming: true};
    const run = {taskId: 'task', question: 'question', messages: [message]};
    const ctx = {activeRunContext: run, effectiveTenantId: () => 'tenant', isActiveRun: () => true,
      refreshAgentTaskSteps: vi.fn().mockResolvedValue({type: 'ANSWER', status: 'SUCCESS',
        payload: {uiResponse: {answer: 'Published report'}}}),
      markContextCancelled: vi.fn(), emitActiveConversationSnapshot: vi.fn(), saveHistory: vi.fn(),
      removeRunContext: vi.fn(), cancelMcpConfirmation: vi.fn(), scrollMessages: vi.fn()};

    await ChatAssistantView.methods.killActiveRun.call(ctx);

    expect(ctx.markContextCancelled).not.toHaveBeenCalled();
    expect(ctx.saveHistory).toHaveBeenCalledWith('question', 'completed', run);
    expect(message).toMatchObject({content: 'Published report', status: 'completed', streaming: false});
    expect(message.steps[0].status).toBe('done');
  });

  it('keeps streaming after a failed round and a result while the task is repairing, then accepts final success', async () => {
    let handlers;
    streamAgentTaskEvents.mockImplementation((_id, _filters, value) => {
      handlers = value;
      return new Promise(resolve => value.signal.addEventListener('abort', resolve));
    });
    apiRequest.mockResolvedValue({canonicalState:'REPAIRING',attemptId:'current',lastEventSequence:2});
    const ctx={isActiveRun:()=>true,emitActiveConversationSnapshot:vi.fn(),scrollMessages:vi.fn()};
    const message={steps:[],status:'running',streaming:true},run={messages:[message]};
    const result=ChatAssistantView.methods.waitForAgentTaskEventStream.call(ctx,'task','tenant',run,message);
    handlers.event({type:'ERROR',status:'FAILED',attemptId:'current',sequence:1});
    await vi.waitFor(()=>expect(apiRequest).toHaveBeenCalledTimes(1));
    expect(message.status).toBe('running');expect(message.executionTerminal).toBe(false);
    expect(run.taskEventStreamController.signal.aborted).toBe(false);
    handlers.event({type:'RESULT',status:'SUCCESS',attemptId:'current',sequence:2});
    await vi.waitFor(()=>expect(apiRequest).toHaveBeenCalledTimes(2));
    expect(message.status).toBe('running');expect(run.taskEventSequence).toBe(2);
    apiRequest.mockResolvedValue({canonicalState:'SUCCEEDED',status:'SUCCESS',attemptId:'current',lastEventSequence:4});
    handlers.event({type:'RUNTIME_OBSERVATION',status:'RUNNING',attemptId:'current',sequence:3});
    handlers.event({type:'ANSWER',status:'SUCCESS',attemptId:'current',sequence:4});
    await expect(result).resolves.toMatchObject({type:'ANSWER',sequence:4});
    expect(message.status).toBe('completed');expect(message.executionTerminal).toBe(true);
  });

  it('recovers the published answer when the stream stays open without sending progress', async () => {
    vi.useFakeTimers();
    vi.stubGlobal('window', {setTimeout});
    const answer = {type: 'ANSWER', status: 'SUCCESS', attemptId: 'current', sequence: 6,
      payload: {answer: 'Published report'}};
    const ctx = {isActiveRun: () => true, emitActiveConversationSnapshot: vi.fn(), scrollMessages: vi.fn()};
    const message = {steps: [{id: 'explore', status: 'active'}], status: 'running', streaming: true};
    const run = {messages: [message], taskEventSequence: 3};
    const methods = ChatAssistantView.methods;
    streamAgentTaskEvents.mockImplementation((_id, _filters, {signal}) =>
      new Promise(resolve => signal.addEventListener('abort', resolve)));
    fetchAgentTaskEvents.mockResolvedValue([answer]);
    apiRequest.mockResolvedValue({status: 'SUCCESS', canonicalState: 'SUCCEEDED',
      attemptId: 'current', lastEventSequence: 6});

    const result = methods.waitForAgentTaskEventStream.call(ctx, 'task', 'tenant', run, message)
      .catch(() => methods.waitForAgentTaskResult.call(ctx, 'task', 'tenant',
        () => methods.refreshAgentTaskSteps.call(ctx, 'task', 'tenant', run, message)));
    await vi.advanceTimersByTimeAsync(15_000);

    await expect(result).resolves.toEqual(answer);
    expect(fetchAgentTaskEvents).toHaveBeenCalledWith('task', expect.any(Number), 'tenant', 3);
    expect(run.taskEventStreamController).toBeNull();
    expect(message).toMatchObject({status: 'completed', streaming: false, executionTerminal: true});
    expect(message.steps[0].status).toBe('done');
  });

  it('hands off to result polling when the stream ends without a done notification', async () => {
    streamAgentTaskEvents.mockResolvedValue({type: 'stream'});
    apiRequest.mockResolvedValue({status: 'RUNNING', canonicalState: 'EXECUTING'});
    const message = {steps: []};
    const run = {messages: [message]};
    const result = ChatAssistantView.methods.waitForAgentTaskEventStream.call({}, 'task', 'tenant', run, message);

    await expect(result).rejects.toThrow('continuing snapshot and event polling');
    expect(run.taskEventStreamController).toBeNull();
  });

  it("recovers current-attempt deltas after a disconnected failure without duplicating the saved prefix", async () => {
    apiRequest.mockResolvedValue({ canonicalState: "FAILED", attemptId: "current", lastEventSequence: 4 });
    fetchAgentTaskEvents.mockResolvedValue([
      { type: "ANSWER_DELTA", attemptId: "old", sequence: 1, payload: { content: "过期" } },
      { type: "ANSWER_DELTA", attemptId: "current", sequence: 2, payload: { content: "已核对" } },
      { type: "ANSWER_DELTA", attemptId: "current", sequence: 3, payload: { content: "42 行" } },
      { type: "ERROR", attemptId: "current", sequence: 4, status: "FAILED", payload: { message: "IllegalStateException" } }
    ]);
    const message = { status: "running", content: "已核对", steps: [] };
    await ChatAssistantView.methods.refreshAgentTaskSteps.call({ isActiveRun: () => false },
      "task", "tenant", { replayFromStart: true, historyReplayOnly: true }, message);
    expect(message.content).toBe("已核对42 行");
    expect(message.status).toBe("failed");
    expect(JSON.stringify(message.steps)).not.toContain("IllegalStateException");
  });

  it('corrects a persisted UI failure from a running snapshot without closing open steps', async () => {
    apiRequest.mockResolvedValue({canonicalState:'EXECUTING',attemptId:'current',lastEventSequence:2});
    fetchAgentTaskEvents.mockResolvedValue([{type:'ERROR',status:'FAILED',sequence:1},
      {type:'MODEL_REQUEST_STARTED',status:'RUNNING',sequence:2}]);
    const message={status:'failed',executionTerminal:true,steps:[]},run={replayFromStart:true};
    const result=await ChatAssistantView.methods.refreshAgentTaskSteps.call(
      {isActiveRun:()=>false,emitActiveConversationSnapshot:vi.fn()},'task','tenant',run,message);
    expect(result).toBeNull();expect(message.status).toBe('running');
    expect(message.executionTerminal).toBe(false);expect(message.streaming).toBe(true);
  });

  it('continues result polling when the returned error belongs to a retryable execution round', async () => {
    vi.stubGlobal('window',{setTimeout});
    let tracked=true;
    apiRequest.mockImplementation(async path => path.includes('/result?')
      ? {type:'ERROR',status:'FAILED',sequence:1} : {canonicalState:'RETRY_WAIT',lastEventSequence:1});
    const result=ChatAssistantView.methods.waitForAgentTaskResult.call({},'task','tenant',null,()=>tracked);
    await vi.waitFor(()=>expect(apiRequest).toHaveBeenCalledTimes(2));
    tracked=false;
    await expect(result).rejects.toMatchObject({code:'AGENT_TASK_POLLING_STOPPED'});
  });
});

describe('read-only full event replay', () => {
  function context() {
    return { isActiveRun:()=>false, emitActiveConversationSnapshot:vi.fn() };
  }
  it('keeps task-backed empty history messages available for result recovery', () => {
    const stored = {id:'pending-artifact',role:'assistant',taskId:'archived-task',status:'completed',content:''};
    expect(normalizeMessages([stored,{...stored,id:'no-task',taskId:''}], 'completed')).toEqual([
      expect.objectContaining({id:'pending-artifact',taskId:'archived-task',executionTerminal:true,content:''})
    ]);
  });
  it('drains every page of a staged result before showing its review during polling', async () => {
    const attemptId = 'current';
    const output = Array.from({length: 95}, (_, index) => ({
      sequence: index + 1, eventId: `e${index}`, attemptId, type: 'STAGE_OUTPUT',
      payload: {stage: 'ANALYZE', index, text: `片段${index}\n`}
    }));
    const review = {sequence: 96, eventId: 'review', attemptId, type: 'STAGE_REVIEW',
      payload: {stage: 'ANALYZE', state: 'PENDING'}};
    const events = [...output, review];
    apiRequest.mockResolvedValue({attemptId, canonicalState: 'WAITING_APPROVAL', lastEventSequence: 96});
    fetchAgentTaskEvents.mockImplementation(async (_id, limit, _tenant, cursor) =>
      events.filter(event => event.sequence > cursor).slice(0, limit));
    const message = {steps: []}, run = {};

    await ChatAssistantView.methods.refreshAgentTaskSteps.call(context(), 'task', 'tenant', run, message);

    expect(message.steps.map(step => step.stageReview)).toEqual(events.map(event => ({attemptId, ...event.payload})));
    expect(run.taskEventSequence).toBe(96);
    expect(fetchAgentTaskEvents.mock.calls.map(([, , , cursor]) => cursor)).toEqual([0, 80]);
  });
  it('reads all pages before replacing trimmed persisted receipts without submitting a task', async () => {
    const events=Array.from({length:1200},(_,i)=>({sequence:i+1,eventId:`e${i}`,type:'TASK_STARTED'}));
    apiRequest.mockResolvedValue({attemptId:'new',canonicalState:'RUNNING'});
    fetchAgentTaskEvents.mockImplementation(async (_id,limit,_tenant,cursor)=>events.filter(e=>e.sequence>cursor).slice(0,limit));
    const message={steps:[{id:'trimmed'}]},run={replayFromStart:true};
    await ChatAssistantView.methods.refreshAgentTaskSteps.call(context(),'task','tenant',run,message);
    expect(message.steps).toHaveLength(1200); expect(message.historyIncomplete).toBe(false);
    expect(run.taskEventSequence).toBe(1200); expect(run.replayFromStart).toBe(false);
    expect(fetchAgentTaskEvents.mock.calls.length).toBeGreaterThan(1);
    expect(submitAgentTask).not.toHaveBeenCalled();
    expect(apiRequest.mock.calls.every(([,options])=>!options?.method || options.method==='GET')).toBe(true);
  });
  it('preserves the previous projection if a replay cursor stops advancing', async () => {
    apiRequest.mockResolvedValue({canonicalState:'RUNNING'});
    fetchAgentTaskEvents.mockImplementation(async (_id,limit)=>Array.from({length:limit},(_,i)=>({sequence:i+1})));
    const previous=[{id:'previous'}],message={steps:previous},run={replayFromStart:true};
    await ChatAssistantView.methods.refreshAgentTaskSteps.call(context(),'task','tenant',run,message);
    expect(message.steps).toBe(previous); expect(message.historyIncomplete).toBe(true);
    expect(message.progressHydrating).toBe(false); expect(run.replayFromStart).toBe(true);
    expect(submitAgentTask).not.toHaveBeenCalled();
  });
  it('never republishes completed history as a running conversation', async () => {
    apiRequest.mockResolvedValue({canonicalState:'SUCCEEDED'});
    fetchAgentTaskEvents.mockResolvedValue([{sequence:1,eventId:'old',type:'TASK_STARTED'}]);
    const message={id:'history-answer',taskId:'task',steps:[],status:'completed'};
    const visible=[message],ctx={...context(),messages:visible};
    await ChatAssistantView.methods.refreshAgentTaskSteps.call(ctx,'task','tenant',
      {replayFromStart:true,historyReplayOnly:true},message);
    expect(ctx.emitActiveConversationSnapshot).not.toHaveBeenCalled();
    expect(ctx.messages).not.toBe(visible);
    expect(ctx.messages[0]).toBe(message);
  });
  it.each([
    {status: 'completed', content: ''},
    {status: 'cancelled', content: '当前会话已停止。'}
  ])('restores the original final answer and citations into a $status history message', async ({status, content}) => {
    const attemptId = 'current';
    const citation = {title:'Authorized source'};
    apiRequest.mockResolvedValue({canonicalState:'SUCCEEDED', status:'SUCCESS', attemptId, lastEventSequence:2,
      answerSummary:'Short summary'});
    fetchAgentTaskEvents.mockResolvedValue([
      {type:'ANSWER', status:'SUCCESS', attemptId:'old', sequence:1, payload:{answer:'Stale answer'}},
      {type:'COMPLETE', status:'SUCCESS', attemptId, sequence:2,
        payload:{uiResponse:{answer:'## Full native answer',citations:[citation]}}}
    ]);
    const message = {id:'history-answer',taskId:'task',steps:[],status,content};
    const ctx = {...context(),messages:[message]};
    await ChatAssistantView.methods.refreshAgentTaskSteps.call(ctx,'task','tenant',
      {replayFromStart:true,historyReplayOnly:true},message);
    expect(message).toMatchObject({content:'## Full native answer', status: 'completed', sources:[citation], executionTerminal:true});
    expect(ctx.messages).toHaveLength(1);
    expect(submitAgentTask).not.toHaveBeenCalled();
  });
});

function composerContext(){
  const context={...ChatAssistantView.data(),workspaceContext:{workspaceId:'analysis'},selectedAgent:null};
  for(const [name,method] of Object.entries(ChatAssistantView.methods))context[name]=method.bind(context);
  return context;
}

describe('user-space chat attachments',()=>{
  it('passes visual attachments through the Agent API with the report preference and owned file references',async()=>{
    apiRequest.mockRejectedValue(new Error('submission boundary'));
    const context={createAssistantMessage:values=>({...values}),reuseWaitingAssistantMessage:()=>null,
      isActiveRun:()=>false,effectiveTenantId:()=> 'tenant'};
    const run={messages:[],assetFileIds:['owned-file'],submissionQuery:'analyze\n\n附件：rows.csv'};
    await expect(ChatAssistantView.methods.requestAssistantAnswer.call(context,'analyze',
      {mode:'llm_chat',toolInput:{reportMode:'visual',webSearch:false}},run)).rejects.toThrow('submission boundary');
    expect(apiRequest.mock.calls[0][0]).toBe('/agent/tasks');
    expect(JSON.parse(apiRequest.mock.calls[0][1].body).toolInput).toEqual({reportMode:'visual',webSearch:false,clientTimeZone:Intl.DateTimeFormat().resolvedOptions().timeZone,__userAssetIds:['owned-file']});
    expect(JSON.parse(apiRequest.mock.calls[0][1].body).query).toBe(run.submissionQuery);
    expect(apiRequest).toHaveBeenCalledTimes(1);
  });
  it('releases the composer after history callbacks replay a stale running state',async()=>{
    const context=composerContext();const file={clientId:'ready',name:'data.csv',state:'ready',asset:{id:'file-id'}};
    context.composerAttachments=[file];context.effectiveTenantId=()=> 'tenant';
    context.refreshSelectedAgentForSend=async()=>true;
    context.prepareComposerSubmission=async()=>({query:'analyze',files:[file],documentIds:['file-id'],imageAnalyses:[]});
    context.createAnalysisNode=()=>({id:'node'});context.scrollMessages=vi.fn();context.emitActiveConversationSnapshot=vi.fn();
    context.requestAssistantAnswer=vi.fn(async()=>({}));
    context.saveHistory=async(_query,status)=>{if(status==='completed')context.conversationStatus='running';};
    await context.handleSend({query:'analyze',codingReasoningEffort:'high'});
    expect(context.requestAssistantAnswer.mock.calls[0][1].toolInput.codingReasoningEffort).toBe('high');
    expect(context.conversationStatus).toBe('completed');expect(context.loading).toBe(false);expect(context.composerAttachments).toEqual([]);
  });
  it('keeps image interpretations scoped to the owned original and passes the derived file to analysis',async()=>{
    apiRequest.mockResolvedValueOnce({summary:'visible image observations',extractedText:'text in image',confidence:0.8,analysisSource:'multimodal_llm'})
      .mockResolvedValueOnce({id:'derived-file',contentType:'text/plain'});
    const context=composerContext();context.composerAttachments=[{clientId:'image',name:'pasted.png',state:'ready',workspaceContext:{workspaceId:'analysis'},
      asset:{id:'owned-image',sha256:'source-hash',contentType:'image/png'}}];
    const prepared=await context.prepareComposerSubmission('read image');
    expect(apiRequest.mock.calls[0][0]).toBe('/interactions/user-assets/owned-image/image-analysis');
    expect(prepared.documentIds).toEqual(['derived-file']);expect(prepared.imageAnalyses).toEqual([]);
    const derived=await apiRequest.mock.calls[1][1].body.get('file').text();
    expect(derived).toContain('owned-image');expect(derived).toContain('source-hash');expect(derived).toContain('模型输出，需核对原图');
  });
  it('uploads long text as a complete Markdown file and submits only its stable reference',async()=>{
    const original='  # 完整原文\n'+('原始资料😀\n'.repeat(2000))+'\n  ';
    apiRequest.mockResolvedValue({id:'file-id',sha256:'hash',contentType:'text/plain'});
    const context=composerContext();const prepared=await context.prepareComposerSubmission(original);
    expect(prepared.documentIds).toEqual(['file-id']);expect(prepared.query).not.toContain(original);
    const body=apiRequest.mock.calls[0][1].body;const file=body.get('file');
    const stored=await file.text();
    expect(stored).toBe(original);expect(file.name).toMatch(/\.md$/);
    await context.prepareComposerSubmission(original);expect(apiRequest).toHaveBeenCalledTimes(1);
  });
  it('keeps failed files and blocks analysis until upload is retried',async()=>{
    apiRequest.mockRejectedValueOnce(new Error('network unavailable')).mockResolvedValue({id:'file-id',contentType:'text/plain'});
    const context=composerContext();await context.handleComposerFiles([new File(['data'],'rows.csv')]);
    expect(context.composerAttachments[0].state).toBe('failed');
    await expect(context.prepareComposerSubmission('analyze')).rejects.toThrow('重试');
    await context.retryComposerFile(context.composerAttachments[0].clientId);
    expect(context.composerAttachments[0].state).toBe('ready');
    expect((await context.prepareComposerSubmission('analyze')).documentIds).toEqual(['file-id']);
  });
  it.each(['off', 'visual'])('submits attachments once and renders the real asynchronous report (%s)', async(reportMode)=>{
    apiRequest.mockResolvedValue({taskId:'analysis-task'});
    const run={messages:[],assetFileIds:['file-id'],lastResponse:{},submissionQuery:'objective with registered filenames'};
    const context={reuseWaitingAssistantMessage:()=>null,createAssistantMessage:values=>({...values,id:'answer'}),
      isActiveRun:()=>true,scrollMessages:vi.fn(),effectiveTenantId:()=> 'tenant',
      emitActiveConversationSnapshot:vi.fn(),saveHistory:vi.fn(),refreshAgentTaskSteps:vi.fn(),
      applyResponseMetadata:vi.fn(),captureMcpConfirmation:vi.fn(),bufferResultPresentation:vi.fn(),waitForAgentTaskEventStream:vi.fn().mockResolvedValue({
        type:'COMPLETE',status:'SUCCESS',payload:JSON.stringify({answer:'actual computed report',status:'SUCCESS'})})};
    await ChatAssistantView.methods.requestAssistantAnswer.call(context,'objective',{mode:'agent_chat',skillId:'published',toolInput:{reportMode}},run);
    expect(apiRequest).toHaveBeenCalledTimes(1);
    expect(apiRequest.mock.calls[0][0]).toBe('/agent/tasks');
    const submitted=JSON.parse(apiRequest.mock.calls[0][1].body);
    expect(submitted.toolInput.__userAssetIds).toEqual(['file-id']);expect(submitted.skillId).toBe('published');
    expect(run.taskId).toBe('analysis-task');expect(run.messages[0].content).toBe('actual computed report');
    expect(run.messages[0].streaming).toBe(false);
    expect(context.refreshAgentTaskSteps).toHaveBeenCalled();
  });
  it('terminates an attachment task on a real backend failure',async()=>{
    apiRequest.mockResolvedValue({taskId:'failed-task'});
    const run={messages:[],assetFileIds:['file-id'],lastResponse:{}};
    const context={reuseWaitingAssistantMessage:()=>null,createAssistantMessage:values=>({...values,id:'answer'}),
      isActiveRun:()=>true,scrollMessages:vi.fn(),effectiveTenantId:()=> 'tenant',
      emitActiveConversationSnapshot:vi.fn(),saveHistory:vi.fn(),refreshAgentTaskSteps:vi.fn(),applyResponseMetadata:vi.fn(),
      waitForAgentTaskEventStream:vi.fn().mockResolvedValue({type:'ERROR',status:'FAILED',payload:JSON.stringify({status:'FAILED',answer:'object read failed'})})};
    await expect(ChatAssistantView.methods.requestAssistantAnswer.call(context,'objective',{},run)).rejects.toThrow('本次任务未能完成');
    expect(run.messages[0].status).toBe('failed');expect(run.messages[0].streaming).toBe(false);
    expect(apiRequest).toHaveBeenCalledTimes(1);
  });
});

it('does not resume a Studio Coding history item through the Agent task endpoint', () => {
  const context={loading:false,runningContexts:{}};
  ChatAssistantView.methods.resumeRestoredConversationRun.call(context,{id:'session'},[
    {role:'assistant',taskId:'coding-task',status:'running',memoryContext:{taskOrigin:'studio-coding'}}]);
  expect(context.loading).toBe(false);
  expect(context.runningContexts).toEqual({});
  expect(apiRequest).not.toHaveBeenCalled();
});

it('restores a running conversation only after its persisted messages load', () => {
  const view = {restoreConversation: vi.fn()};
  const select = ChatAssistantView.watch.selectedConversation.handler.bind(view);
  const summary = {id: 'session', status: 'running'};
  select({...summary, detailsLoading: true});
  select({...summary, detailLoadError: 'History temporarily unavailable'});
  expect(view.restoreConversation).not.toHaveBeenCalled();

  const detail = {...summary, messages: [
    {id: 'question', role: 'user', content: 'Review these files'},
    {id: 'response', role: 'assistant', taskId: 'task', status: 'running'}
  ]};
  select(detail);
  expect(view.restoreConversation).toHaveBeenCalledExactlyOnceWith(detail);
});

import ChatAssistantView, {
  collapseDuplicateAssistantResults,
  finalizeExecutionUi,
  mergeExecutionSteps,
  normalizeMessages,
  normalizeVisualizationSpec
} from "./ChatAssistantView";

describe("restored assistant result deduplication", () => {
  it('retains chart editor preferences for Markdown reports without a visualization attachment', () => {
    const preferences = { 'table:sample': { view: 'graph', chartType: 'line', yKey: 'value', selectedColumns: ['value'] } };
    const [message] = normalizeMessages([{ id: 'answer', role: 'assistant', content: 'Report',
      visualizationSpec: { ui: { userPreferences: preferences } } }], 'completed');
    expect(message.visualizationSpec.ui.userPreferences).toEqual(preferences);
  });
  it.each(["agent_chat", "role_chat"])("refreshes the actual Agent mode before sending: %s", async (mode) => {
    const agent = { id: "asset", defaultMode: mode, marketStatus: "published" };
    apiRequest.mockResolvedValue(agent);
    const context = { selectedAgentId: "asset", historyId: "old-history", loading: false,
      agents: [{ id: "asset", defaultMode: mode === "role_chat" ? "agent_chat" : "role_chat" }] };
    expect(await ChatAssistantView.methods.refreshSelectedAgentForSend.call(context)).toBe(true);
    expect(apiRequest).toHaveBeenCalledWith("/interactions/resources/agents/asset");
    expect(context.agents).toEqual([agent]);
    expect(ChatAssistantView.methods.agentInteractionMode.call({}, context.agents[0])).toBe(mode);
    expect(context.loading).toBe(false);
  });

  it("does not send using stale configuration when refresh fails", async () => {
    apiRequest.mockRejectedValue(new Error("配置不可用"));
    const context = { selectedAgentId: "asset", historyId: "history", agents: [], loading: false };
    expect(await ChatAssistantView.methods.refreshSelectedAgentForSend.call(context)).toBe(false);
    expect(context.errorMessage).toBe("配置不可用");
    expect(context.loading).toBe(false);
  });

  it("discards configuration if the user changes Agent while loading", async () => {
    let finish;
    apiRequest.mockReturnValue(new Promise(resolve => { finish = resolve; }));
    const context = { selectedAgentId: "asset", historyId: "history", agents: [], loading: false };
    const pending = ChatAssistantView.methods.refreshSelectedAgentForSend.call(context);
    context.selectedAgentId = "another";
    finish({ id: "asset", defaultMode: "agent_chat", marketStatus: "published" });
    expect(await pending).toBe(false);
    expect(context.agents).toEqual([]);
  });

  it("rejects unpublished Agents instead of executing the cached configuration", async () => {
    apiRequest.mockResolvedValue({ id: "asset", defaultMode: "agent_chat", marketStatus: "draft" });
    const context = { selectedAgentId: "asset", historyId: "history", agents: [] };
    expect(await ChatAssistantView.methods.refreshSelectedAgentForSend.call(context)).toBe(false);
  });

  it("restores a failed response as failed even when error text was persisted as partial", () => {
    const [message] = normalizeMessages([{ id: "failed", role: "assistant", status: "partial",
      content: "Agent is configured for tool-agent execution, not role_chat",
      uiResponse: { status: "FAILED", answer: "执行失败" } }], "partial");
    expect(message.status).toBe("failed");
    expect(message.streaming).toBe(false);
    expect(message.content).toBe("执行失败");
  });

  it("keeps streamed findings and visual results after failure and history reload", async () => {
    const legacy = "本次执行失败，但失败信息已被捕获并返回。\n失败类型：IllegalStateException\n失败原因：Native Worker stopped";
    const message = { role: "assistant", content: "已核对 42 行", sources: [{ title: "原表" }],
      uiResponse: { visualReport: { schemaVersion: "python_visual_report.v1" }, citations: [{ id: "c1" }] } };
    const run = { messages: [message], lastResponse: {} };
    const context = { applyResponseMetadata: vi.fn(), isActiveRun: () => false };
    await ChatAssistantView.methods.applyRestoredAgentTaskEvent.call(context,
      { type: "ERROR", status: "FAILED", payload: JSON.stringify({
        uiResponse: { status: "FAILED", answer: legacy, citations: [], visualReport: null } }) }, run, message, "question");
    const [restored] = normalizeMessages([message], "failed");
    expect(restored.content).toBe("已核对 42 行");
    expect(restored.uiResponse).toMatchObject({ answer: restored.content, status: "FAILED",
      visualReport: { schemaVersion: "python_visual_report.v1" }, citations: [{ id: "c1" }] });
    expect(restored.sources).toHaveLength(1);
    const [old] = normalizeMessages([{ role: "assistant", content: legacy,
      uiResponse: { status: "FAILED", answer: legacy } }], "failed");
    expect(old.content).toBe("本次任务未能完成，请稍后再试。");
    expect(old.uiResponse.answer).toBe(old.content);
  });

  it("retains streamed results and sources when stage review stops delivery", async () => {
    const message = {role:"assistant", content:"区域合计 42", sources:[{title:"表格"}]};
    const context = {isActiveRun: () => false};
    const status = await ChatAssistantView.methods.applyRestoredAgentTaskEvent.call(context,
      {type:"COMPLETE",status:"CANCELLED",payload:{answer:"当前任务已取消。"}},
      {messages:[message],lastResponse:{}}, message, "question");
    expect(status).toBe("cancelled");
    expect(message.content).toBe("区域合计 42");
    expect(message.sources).toEqual([{title:"表格"}]);
  });

  it("keeps a restored FAILED task failed even when its payload contains an answer", async () => {
    const message = { role: "assistant" };
    const run = { messages: [message], lastResponse: {} };
    const context = { applyResponseMetadata: vi.fn(), isActiveRun: () => true,
      emitActiveConversationSnapshot: vi.fn(), scrollMessages: vi.fn() };
    const status = await ChatAssistantView.methods.applyRestoredAgentTaskEvent.call(context,
      { type: "COMPLETE", status: "FAILED", payload: JSON.stringify({
        status: "FAILED", answer: "运行模式不一致" }) }, run, message, "question");
    expect(status).toBe("failed");
    expect(message.status).toBe("failed");
    expect(message.content).toBe("运行模式不一致");
    expect(context.emitActiveConversationSnapshot).toHaveBeenCalledWith("question", "failed", run);
  });

  it("restores a successful delivery even when the terminal message uses RESULT", async () => {
    const message = { role: "assistant", status: "failed" };
    const run = { messages: [message], lastResponse: {} };
    const context = { applyResponseMetadata: vi.fn(), isActiveRun: () => true,
      emitActiveConversationSnapshot: vi.fn(), scrollMessages: vi.fn() };
    const status = await ChatAssistantView.methods.applyRestoredAgentTaskEvent.call(context,
      { type: "RESULT", status: "SUCCESS", payload: JSON.stringify({ answer: "已归档图表" }) },
      run, message, "question");
    expect(status).toBe("completed");
    expect(message.status).toBe("completed");
    expect(message.content).toBe("已归档图表");
  });

  it("propagates live task failures without treating error explanations as partial results", async () => {
    submitAgentTask.mockResolvedValue({ taskId: "failed-task" });
    const message = { id: "answer", role: "assistant" };
    const run = { messages: [], lastResponse: {} };
    const context = {
      reuseWaitingAssistantMessage: () => null, createAssistantMessage: () => message,
      isActiveRun: () => true, scrollMessages: vi.fn(), effectiveTenantId: () => "tenant",
      emitActiveConversationSnapshot: vi.fn(), saveHistory: vi.fn(), refreshAgentTaskSteps: vi.fn(),
      applyResponseMetadata: vi.fn(), waitForAgentTaskEventStream: vi.fn().mockResolvedValue({
        type: "ERROR", status: "FAILED", payload: JSON.stringify({ status: "FAILED", answer: "模式冲突" })
      })
    };
    await expect(ChatAssistantView.methods.requestAssistantAnswer.call(context,
      "question", { skillId: "asset", mode: "role_chat" }, run)).rejects.toThrow("模式冲突");
    expect(message.status).toBe("failed");
    expect(message.content).toBe("模式冲突");
    expect(message.streaming).toBe(false);
    expect(context.emitActiveConversationSnapshot).not.toHaveBeenCalledWith("question", "partial", run);
  });
  it("restores model chart recommendations and persisted user presentation choices", () => {
    const spec = normalizeVisualizationSpec({
      type: "chart",
      chartType: "bar",
      recommendation: { source: "MODEL", reason: "Compare categories" },
      dataset: {
        columns: ["category", "amount"],
        xKey: "category",
        series: [{ name: "amount", yKey: "amount" }],
        rows: [{ category: "A", amount: 10 }, { category: "B", amount: 20 }]
      },
      ui: {
        allowSwitch: true,
        allowChartTypeSelection: true,
        userPreferences: { attachment: { view: "table", chartType: "line" } }
      }
    });

    expect(spec.recommendation).toEqual({ source: "MODEL", reason: "Compare categories" });
    expect(spec.dataset.columns).toEqual(["category", "amount"]);
    expect(spec.ui.userPreferences.attachment).toEqual({ view: "table", chartType: "line" });
  });

  it("merges separately persisted choices into an inline report visualization", () => {
    const [message] = normalizeMessages([{
      id: "assistant-inline-chart",
      role: "assistant",
      content: `\`\`\`json
{"type":"chart","chartType":"bar","dataset":{"xKey":"category","series":[{"name":"amount","yKey":"amount"}],"rows":[{"category":"A","amount":10}]}}
\`\`\``,
      visualizationSpec: {
        ui: { userPreferences: { "report:0": { view: "table", chartType: "pie" } } }
      }
    }]);

    expect(message.visualizationSpec.ui.userPreferences["report:0"])
      .toEqual({ view: "table", chartType: "pie" });
  });

  it("routes a role Agent to the tool-free role-chat mode", () => {
    expect(ChatAssistantView.methods.agentInteractionMode.call({}, { defaultMode: "role_chat" }))
      .toBe("role_chat");
    expect(ChatAssistantView.methods.agentInteractionMode.call({}, { defaultMode: "llm_chat" }))
      .toBe("role_chat");
  });

  it("keeps tool Agents on the agent Runtime", () => {
    expect(ChatAssistantView.methods.agentInteractionMode.call({}, { defaultMode: "agent_chat" }))
      .toBe("agent_chat");
  });

  it("opens the product confirmation dialog before deleting an answer", () => {
    const message = { id: "answer-1", role: "assistant", content: "回答内容" };
    const context = {
      conversationId: "conversation-1",
      loading: false,
      deleteMessageCandidate: null,
      $refs: {},
      $nextTick: (callback) => callback()
    };

    ChatAssistantView.methods.deleteMessage.call(context, message);

    expect(context.deleteMessageCandidate).toBe(message);
  });

  it("keeps one rich result when two restored messages share a task id", () => {
    const plain = {
      id: "assistant-history",
      role: "assistant",
      content: "Plain persisted answer",
      taskId: "task-1"
    };
    const rich = {
      id: "assistant-runtime",
      role: "assistant",
      content: "Rich runtime answer",
      taskId: "task-1",
      steps: [{ type: "TOOL_RESULT" }]
    };

    expect(collapseDuplicateAssistantResults([plain, rich])).toEqual([
      expect.objectContaining({
        id: "assistant-history",
        content: "Rich runtime answer",
        taskId: "task-1"
      })
    ]);
  });

  it("removes an empty running placeholder when the same restored task has a final result", () => {
    const placeholder = {
      id: "assistant-running",
      role: "assistant",
      content: "",
      taskId: "task-restored",
      streaming: true,
      status: "running",
      timestamp: 1_000,
      steps: [
        { id: "submitted", status: "done" },
        { id: "syncing", status: "active" }
      ]
    };
    const result = {
      id: "assistant-result",
      role: "assistant",
      content: "Restored final answer",
      taskId: "task-restored",
      streaming: false,
      status: "partial",
      executionTerminal: true,
      timestamp: 2_000,
      steps: [{ id: "question", status: "done" }]
    };

    expect(normalizeMessages([placeholder, result], "partial")).toEqual([
      expect.objectContaining({
        id: "assistant-running",
        content: "Restored final answer",
        taskId: "task-restored",
        streaming: false,
        status: "partial",
        timestamp: 2_000
      })
    ]);
  });

  it("does not let a stale same-task placeholder replace an already restored result", () => {
    const result = {
      id: "assistant-result",
      role: "assistant",
      content: "Restored final answer",
      taskId: "task-restored",
      streaming: false,
      status: "completed",
      executionTerminal: true
    };
    const placeholder = {
      id: "assistant-running",
      role: "assistant",
      content: "",
      taskId: "task-restored",
      streaming: true,
      status: "running",
      steps: [{ id: "syncing", status: "active" }]
    };

    expect(collapseDuplicateAssistantResults([result, placeholder])).toEqual([result]);
  });

  it("compares raw content when artifact answers are different", () => {
    const artifact = {
      id: "assistant-artifact",
      role: "assistant",
      content: "## Customer analysis\n\nThe complete answer",
      uiResponse: { answer: "Artifact preview" }
    };
    const runtime = {
      id: "assistant-runtime",
      role: "assistant",
      content: "## Customer analysis The complete answer",
      uiResponse: { answer: "Runtime presentation" },
      steps: [{ type: "MODEL_RESULT" }]
    };

    expect(collapseDuplicateAssistantResults([artifact, runtime])).toHaveLength(1);
    expect(collapseDuplicateAssistantResults([artifact, runtime])[0].content)
      .toBe("## Customer analysis The complete answer");
  });

  it("keeps adjacent results from different tasks", () => {
    const first = { role: "assistant", content: "First", taskId: "task-1" };
    const second = { role: "assistant", content: "Second", taskId: "task-2" };

    expect(collapseDuplicateAssistantResults([first, second])).toHaveLength(2);
  });

  it("appends ordered runtime events incrementally without dropping earlier rows", () => {
    const first = mergeExecutionSteps([], [{
      eventId: "event-1",
      sequence: 1,
      type: "QUESTION",
      status: "RUNNING",
      payload: "{}"
    }]);
    const second = mergeExecutionSteps(first, [{
      eventId: "event-2",
      sequence: 2,
      type: "PLAN",
      status: "RUNNING",
      payload: "{}"
    }]);

    expect(second).toHaveLength(2);
    expect(second.map((step) => step.id)).toEqual(["event:event-1", "event:event-2"]);
  });

  it("keeps distinct backend status events as distinct timeline rows", () => {
    const waiting = mergeExecutionSteps([], [{
      eventId: "event-wait-model",
      sequence: 3,
      type: "STATUS",
      status: "WAIT_MODEL",
      createTime: 1_000,
      payload: JSON.stringify({ message: "Agent task is waiting for model inference" })
    }]);
    const refreshed = mergeExecutionSteps(waiting, [{
      eventId: "event-wait-model-again",
      sequence: 4,
      type: "STATUS",
      status: "WAIT_MODEL",
      createTime: 3_000,
      payload: JSON.stringify({ message: "second backend model status" })
    }]);

    expect(refreshed).toHaveLength(2);
    expect(refreshed[0]).toEqual(expect.objectContaining({
      id: "event:event-wait-model",
      status: "done",
      timestamp: 1_000
    }));
    expect(refreshed.map((step) => step.id)).toEqual([
      "event:event-wait-model",
      "event:event-wait-model-again"
    ]);
  });

  it("keeps a runtime tool call and its observation as separate backend events", () => {
    const running = mergeExecutionSteps([], [{
      eventId: "runtime-step-1", sequence: 10, type: "RUNTIME_STEP", status: "RUNNING",
      payload: JSON.stringify({ payload: { stepId: "step-1", toolName: "template_query", action: "execute" } })
    }]);
    const completed = mergeExecutionSteps(running, [{
      eventId: "runtime-observation-1", sequence: 11, type: "RUNTIME_OBSERVATION", status: "RUNNING",
      payload: JSON.stringify({ payload: { source: "template_query", contentPreview: "completed" } })
    }]);

    expect(completed).toHaveLength(2);
    expect(completed.map((step) => step.id)).toEqual([
      "event:runtime-step-1",
      "event:runtime-observation-1"
    ]);
    expect(completed[1]).toEqual(expect.objectContaining({
      toolName: "template_query", status: "done"
    }));
  });

  it("shows model inference start and completion as separate backend events", () => {
    const event = (eventId, sequence, eventState) => ({
      eventId, sequence, type: "RUNTIME_OBSERVATION", status: "RUNNING",
      payload: JSON.stringify({ payload: { metadata: {
        eventKind: "MODEL_INFERENCE", eventState,
        modelPhase: "tool_result_review", stepId: "step-1"
      } } })
    });
    const started = mergeExecutionSteps([], [event("review-started", 20, "STARTED")]);
    const completed = mergeExecutionSteps(started, [event("review-completed", 21, "COMPLETED")]);

    expect(completed).toHaveLength(2);
    expect(completed[0]).toEqual(expect.objectContaining({
      id: "event:review-started", status: "done"
    }));
    expect(completed[1]).toEqual(expect.objectContaining({
      id: "event:review-completed",
      title: "模型审查工具结果", status: "done"
    }));
  });

  it("closes every unfinished child when the authoritative task state completes", () => {
    const running = mergeExecutionSteps([], [{
      eventId: "tool-call-running", sequence: 30, type: "TOOL_CALL", status: "RUNNING",
      payload: JSON.stringify({ toolName: "template_execute" })
    }]);
    const terminal = mergeExecutionSteps(running, [{
      eventId: "task-complete", sequence: 31, type: "COMPLETE", status: "SUCCESS",
      payload: JSON.stringify({ message: "parent completed" })
    }]);

    expect(terminal.find((step) => step.id === "event:tool-call-running"))
      .toEqual(expect.objectContaining({ status: "done", blocksParent: true }));
  });

  it("ignores replayed sequences and never appends stale running state", () => {
    const completed = mergeExecutionSteps([], [{
      eventId: "tool-call", sequence: 90, type: "TOOL_CALL", status: "SUCCESS",
      payload: JSON.stringify({ toolName: "template_execute" })
    }]);
    const replayed = mergeExecutionSteps(completed, [{
      eventId: "older-running", sequence: 89, type: "TOOL_CALL", status: "RUNNING",
      payload: JSON.stringify({ toolName: "template_execute" })
    }]);
    expect(replayed).toEqual(completed);
  });

  it("finalizes message state and recursively closes open timeline rows", () => {
    const finalized = finalizeExecutionUi({
      role: "assistant", streaming: true, status: "running",
      steps: [{ status: "active", children: [{ status: "pending" }] }]
    }, "failed");
    expect(finalized).toEqual(expect.objectContaining({
      streaming: false, status: "failed", executionTerminal: true
    }));
    expect(finalized.steps[0].status).toBe("error");
    expect(finalized.steps[0].children[0].status).toBe("error");
  });

  it("closes stale active rows when a completed conversation is restored", () => {
    const [restored] = normalizeMessages([{
      id: "completed-message",
      role: "assistant",
      content: "分析报告",
      status: "running",
      streaming: true,
      steps: [{ id: "analysis-progress", status: "active", title: "处理业务数据" }]
    }], "completed");

    expect(restored).toEqual(expect.objectContaining({
      status: "completed", streaming: false, executionTerminal: true
    }));
    expect(restored.steps[0]).toEqual(expect.objectContaining({ status: "done" }));
  });

  it("closes a tool call when its result references the call event", () => {
    const steps = mergeExecutionSteps([], [{
      eventId: "wait-tool", sequence: 40, type: "STATUS", status: "WAIT_TOOL",
      payload: JSON.stringify({ toolName: "api_template_execute" })
    }, {
      eventId: "tool-call", parentEventId: "wait-tool", sequence: 41,
      type: "TOOL_CALL", status: "WAIT_TOOL",
      payload: JSON.stringify({ toolName: "api_template_execute" })
    }, {
      eventId: "tool-result", parentEventId: "tool-call", sequence: 42,
      type: "TOOL_RESULT", status: "RUNNING",
      payload: JSON.stringify({ toolName: "api_template_execute", success: true })
    }]);

    expect(steps.find((step) => step.id === "event:tool-call"))
      .toEqual(expect.objectContaining({ status: "done", stateKey: "tool-call:tool-call" }));
    expect(steps.find((step) => step.id === "event:tool-result"))
      .toEqual(expect.objectContaining({ status: "done", stateKey: "tool-call:tool-call" }));
  });

  it("closes point-in-time analysis stages when later progress arrives", () => {
    const steps = mergeExecutionSteps([], [{
      eventId: "thinking", sequence: 50, type: "THINK", status: "RUNNING",
      payload: JSON.stringify({ action: "analyze evidence" })
    }, {
      eventId: "answer", sequence: 51, type: "ANSWER", status: "SUCCESS",
      payload: JSON.stringify({ message: "report generated" })
    }, {
      eventId: "complete", sequence: 52, type: "COMPLETE", status: "SUCCESS",
      payload: JSON.stringify({ message: "task completed" })
    }]);

    expect(steps.find((step) => step.id === "event:thinking"))
      .toEqual(expect.objectContaining({ status: "done", blocksParent: false }));
    expect(steps.every((step) => step.status !== "active")).toBe(true);
  });

  it("keeps Skill extraction and application visible as separate timeline events", () => {
    const event = (eventId, sequence, stage, eventState) => ({
      eventId, sequence, type: "RUNTIME_OBSERVATION", status: "RUNNING",
      payload: JSON.stringify({ payload: { contentPreview: stage, metadata: {
        eventKind: "KNOWLEDGE_SKILLS", eventState, stage
      } } })
    });
    const steps = mergeExecutionSteps([], [
      event("skills-extracted", 60, "SKILLS_EXTRACTED", "COMPLETED"),
      event("skills-applied", 61, "CONTEXT_APPLIED", "APPLIED")
    ]);

    expect(steps.map((step) => step.title)).toEqual([
      "\u63d0\u53d6 Knowledge Skills", "\u5e94\u7528 Knowledge Skills"
    ]);
    expect(steps.map((step) => step.stateKey)).toEqual([
      "runtime-observation:knowledge-skills:SKILLS_EXTRACTED",
      "runtime-observation:knowledge-skills:CONTEXT_APPLIED"
    ]);
  });

  it("does not close the analysis graph before its matching completion event", () => {
    const observation = (eventId, sequence, eventState, type) => ({
      eventId, sequence, type: "RUNTIME_OBSERVATION", status: "RUNNING",
      payload: JSON.stringify({ payload: { metadata: {
        eventKind: "ANALYSIS_GRAPH", eventState, type,
        graphId: "run-1:unified-question-analysis"
      } } })
    });
    const running = mergeExecutionSteps([], [
      observation("graph-start", 70, "STARTED", "unified_question_analysis_started"),
      { eventId: "model-progress", sequence: 71, type: "THINK", status: "RUNNING",
        payload: JSON.stringify({ action: "repair missing datasets" }) }
    ]);

    expect(running.find((step) => step.id === "event:graph-start"))
      .toEqual(expect.objectContaining({ status: "active", blocksParent: true }));

    const completed = mergeExecutionSteps(running, [
      observation("graph-complete", 72, "COMPLETED", "unified_question_analysis_completed")
    ]);
    expect(completed.find((step) => step.id === "event:graph-start"))
      .toEqual(expect.objectContaining({ status: "done" }));
    expect(completed.find((step) => step.id === "event:graph-complete"))
      .toEqual(expect.objectContaining({ status: "done" }));
  });

  it("closes stale wait-tool status when the final answer arrives", () => {
    const steps = mergeExecutionSteps([], [{
      eventId: "wait-tool", sequence: 80, type: "STATUS", status: "WAIT_TOOL",
      payload: JSON.stringify({ toolName: "api_template_execute" })
    }, {
      eventId: "answer", sequence: 81, type: "ANSWER", status: "SUCCESS",
      payload: JSON.stringify({ answer: "report" })
    }]);

    expect(steps.find((step) => step.id === "event:wait-tool"))
      .toEqual(expect.objectContaining({ status: "done" }));
  });
});


describe('Native illustrated-report response admission',()=>{
 it('preserves the backend report through actual chat normalization and history payloads',()=>{
  const report={schemaVersion:'python_visual_report.v1',charts:[{id:'native',kind:'png',artifact:{fileId:'owned-asset'}}]};
  const context={conversationId:'current',historyId:'current',lastResponse:{}};
  ChatAssistantView.methods.applyResponseMetadata.call(context,{answer:'real report',metadata:{visualReport:report}});
  expect(context.lastResponse.uiResponse.visualReport).toEqual(report);
  ChatAssistantView.methods.applyResponseMetadata.call(context,{answer:'wrapped',metadata:{agent:{visualReport:report},uiResponse:{answer:'kept',other:'preserved'}}});
  expect(context.lastResponse.uiResponse).toEqual({answer:'kept',other:'preserved',visualReport:report});
  ChatAssistantView.methods.applyResponseMetadata.call(context,{answer:'plain',metadata:{}});
  expect(context.lastResponse.uiResponse?.visualReport).toBeUndefined();
 });
});

it("enables stop for attached tasks only while the backend task is active", () => {
  const context = { activeRunContext: { status: "running", assetFileIds: ["workbook"] },
    stoppingTaskIds: [], composerAttachments: [], conversationStatus: "running", loading: true };
  const computed = ChatAssistantView.computed;
  const available = () => {
    context.activeTaskId = computed.activeTaskId.call(context);
    context.stopPending = computed.stopPending.call(context);
    return computed.canKillActiveRun.call(context);
  };
  expect(available()).toBe(false);
  context.activeRunContext.taskId = "task";
  expect(available()).toBe(true);
  context.loading = false;
  expect(computed.composerBusy.call(context)).toBe(true);
  expect(available()).toBe(true);
  context.stoppingTaskIds.push("task");
  expect(available()).toBe(false);
  context.stoppingTaskIds = [];
  context.activeRunContext.status = "completed";
  expect(available()).toBe(false);
});

it("waits for stop confirmation once without clearing another conversation", async () => {
  let resolve;
  apiRequest.mockReturnValueOnce(new Promise(done => { resolve = done; }));
  const run = { historyId: "old", runId: "first", taskId: "task", question: "q", messages: [] };
  const ctx = { activeRunContext: run, historyId: "old", loading: true, effectiveTenantId: () => "tenant",
    markContextCancelled: vi.fn(), emitActiveConversationSnapshot: vi.fn(), saveHistory: vi.fn(),
    removeRunContext: vi.fn(), cancelMcpConfirmation: vi.fn(), scrollMessages: vi.fn() };
  const stop = ChatAssistantView.methods.killActiveRun;
  const first = stop.call(ctx);
  await stop.call(ctx);
  expect(apiRequest).toHaveBeenCalledOnce();
  ctx.activeRunContext = { historyId: "new", runId: "second" };
  ctx.historyId = "new";
  resolve({ status: "CANCELLED" });
  await first;
  expect(ctx.loading).toBe(true);
  expect(ctx.cancelMcpConfirmation).not.toHaveBeenCalled();
  expect(ctx.stoppingTaskIds).toEqual([]);
});
