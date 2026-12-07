import { apiRequest } from './api';
import type { ExecutionFeedback } from '../../../../coding-agent-node/src/execution-feedback';

export interface CodingEvent {
  eventId: string; taskId: string; sequence: number; occurredAt: string; type: string;
  operationId?: string; attempt?: number; status: string; summary: string;
  payload?: Record<string, any>; evidenceRefs?: string[];
}
export interface CodingTask {
  executions?: ExecutionFeedback[];
  modelReceipts?: CodingModelCallTelemetry[];
  taskId: string; attemptId: string; objective: string; canCancel: boolean; canRetry: boolean; canResume?: boolean;
  nodeType?: string; sessionId?: string; inputTokens?: number; outputTokens?: number;
  modelWait?: { reason: string; waitingSince: string; resumeRequestedAt?: string };
  configuration: { model?: Record<string, any>; skills?: Record<string, any>; configuredSkillIds?: string[] };
  allowedTools: string[];
  outcome: { status: string; createdAt: string; updatedAt: string; endedAt?: string;
    cancellationRequested: boolean; reasonCode?: string; summary?: string; lastEventSequence: number; validationStatus?: string;
    usage?: { consumed?: { modelCalls?: number } };
    executionControl?: { reconciliationRequired?: boolean; stopReason?: string } };
}
export interface WorkflowNode {
  nodeType: string; status: string; durationMs?: number; taskIds: string[];
  executedSteps?: number; successfulSteps?: number; failedSteps?: number;
}
export const workflowNodeLabels: Record<string,string> = {
  INTERPRETATION: '解释计划', CATALOG_SELECTION: 'Catalog 选择', PARAMETER_BINDING: '参数绑定',
  WORKFLOW_ASSEMBLY: '工作流组装', DATA_ACQUISITION: '数据获取', DATA_ANALYSIS: '数据分析与报告',
};
export const stageLabels: Record<string, string> = {
  QUEUED: '排队', CONTEXT_READY: '上下文已就绪', CODING: 'Cline 生成 / 修正代码',
  CODE_READY: '代码已返回', CODE_ARCHIVED: '代码已归档，等待执行',
  EXECUTED: '进程执行成功', RESULT_READY: '结果文件已验收', RESULT_VALIDATION_FAILED: '结果文件验收失败',
  VALIDATING: 'Java 校验代码', EXECUTING: 'Sandbox 执行',
  RESULT_VALIDATING: '验证和登记结果', COMPLETED: '完成', FAILED: '失败',
  DISPATCHED: '已请求执行，等待执行器回执',
  CANCELLED: '已取消', TIMED_OUT: '已超时', CANCELLING: '正在取消', RECONCILING: '等待异常恢复核对',
  WAITING_CONTEXT: '等待 Java 补充上下文', BUDGET_EXCEEDED: '预算耗尽', PARTIAL: '部分完成',
  NOT_STARTED: '尚未开始', RUNNING: '运行中', CREATED: '已创建', AWAITING_CONFIRMATION: '等待确认',
  WAITING_MODEL: '等待模型恢复', RECOVERING_MODEL: '正在接续任务', PAUSED_BUDGET: '等待授权继续',
};
export function mergeCodingEvents(previous: CodingEvent[], incoming: CodingEvent[]): CodingEvent[] {
  const events = new Map(previous.map(event => [event.eventId, event]));
  for (const event of incoming) events.set(event.eventId, event);
  return [...events.values()].sort((a, b) => a.sequence - b.sequence || a.eventId.localeCompare(b.eventId));
}
export function codingStage(task: CodingTask, events: CodingEvent[]): string {
  const outcome = task.outcome;
  if (outcome.status === 'COMPLETED' && outcome.validationStatus === 'FAILED') return 'FAILED';
  if (outcome.reasonCode === 'DEADLINE_EXCEEDED' || outcome.executionControl?.stopReason === 'DEADLINE_EXCEEDED') return 'TIMED_OUT';
  if (!['CREATED', 'RUNNING'].includes(outcome.status)) return outcome.status;
  if (outcome.cancellationRequested) return 'CANCELLING';
  if (task.modelWait) {
    if (task.modelWait.resumeRequestedAt) return 'RECOVERING_MODEL';
    return task.modelWait.reason === 'RUNTIME_CODING_STAGE_BUDGET_EXHAUSTED' ? 'PAUSED_BUDGET' : 'WAITING_MODEL';
  }
  if (outcome.executionControl?.reconciliationRequired) return 'RECONCILING';
  for (const event of [...events].reverse()) {
    const payload = event.payload ?? {};
    if (payload.type === 'TOOL_STARTED' && payload.tool === 'data_request') return 'WAITING_CONTEXT';
    if (payload.type === 'TOOL_FINISHED' && payload.tool === 'data_request') return 'CONTEXT_READY';
    if (['CODE_READY', 'CONTEXT_READY', 'CODING', 'VALIDATING', 'EXECUTING', 'RESULT_VALIDATING'].includes(payload.stage)) return payload.stage;
    if (payload.type?.startsWith('MODEL_')) return 'CODING';
    if (event.type === 'CODE_COMMITTED') return 'CODE_ARCHIVED';
    if (event.type === 'VALIDATION_RECORDED') return 'RESULT_VALIDATING';
    if (event.type === 'EXECUTION_FINISHED' && event.operationId?.startsWith('cline-')) return 'RESULT_VALIDATING';
    if (event.type === 'EXECUTION_STARTED' && event.operationId?.startsWith('cline-')) return 'EXECUTING';
    if (payload.type === 'TOOL_STARTED' && payload.tool === 'python_execute') return 'VALIDATING';
  }
  return outcome.status === 'CREATED' ? 'QUEUED' : 'CONTEXT_READY';
}
export function codeVersions(events: CodingEvent[], executions: PythonExecution[] = []) {
  const versions = new Map<string, Record<string, any>>();
  for (const event of events) {
    const p = event.payload ?? {};
    const operation = p.proposedOperationId ?? p.operationId ?? event.operationId;
    if (!operation?.startsWith('cline-')) continue;
    if (p.type === 'CODE_READY') versions.set(operation, {
      operationId: operation, hash: p.codeSha256, fileName: p.fileName, scriptPath:p.scriptPath, scriptVersion:p.scriptVersion, generatedAt: event.occurredAt, state: 'CODE_READY',
    });
    const version = versions.get(operation);
    if (version && ['VALIDATING', 'EXECUTING', 'RESULT_VALIDATING'].includes(p.stage)) version.state = p.stage;
    if (version && event.type === 'EXECUTION_STARTED') version.state = 'EXECUTING';
    if (version && event.type === 'CODE_COMMITTED') version.state = 'CODE_ARCHIVED';
    if (version && p.type === 'TOOL_FINISHED') {
      version.validationStatus = p.validationStatus;
      version.outputStatus = p.outputStatus;
      version.state = p.validationStatus === 'FAILED' || ['INVALID_RESULT_SCHEMA', 'RESULT_VALIDATION_FAILED', 'SOURCE_COPY_REJECTED', 'REQUIRED_OUTPUT_MISSING'].includes(p.outputStatus)
        ? 'RESULT_VALIDATION_FAILED' : p.status === 'SUCCEEDED' ? p.resultAvailable === true ? 'RESULT_READY' : 'EXECUTED' : 'FAILED';
    }
  }
  for (const execution of executions) {
    const version = versions.get(execution.executionId) ?? { operationId: execution.executionId };
    if (execution.script) Object.assign(version, execution.script);
    Object.assign(version, { hash: execution.codeHash ?? version.hash, state: execution.state,
      validationStatus: execution.feedback?.validationStatus ?? version.validationStatus,
      outputStatus: execution.feedback?.outputStatus ?? version.outputStatus });
    versions.set(execution.executionId, version);
  }
  return [...versions.values()].sort((a,b) => (a.scriptVersion ?? Number.MAX_SAFE_INTEGER) - (b.scriptVersion ?? Number.MAX_SAFE_INTEGER));
}

export interface PythonExecution {
  executionId: string; ordinal: number; startSequence?: number; requestedAt?: string; startedAt?: string; feedbackRecordedAt?: string;
  script?: ExecutionFeedback['script']; codeHash?: string; feedback?: ExecutionFeedback; state: string;
}
/** Reconstruct only existing journal facts. A model/tool observation is never a process receipt. */
export function pythonExecutions(task: CodingTask, events: CodingEvent[]): PythonExecution[] {
  const rows = new Map<string, PythonExecution>();
  const feedback = new Map<string, ExecutionFeedback>();
  for (const event of mergeCodingEvents([], events)) {
    const p = event.payload ?? {};
    if (p.type === 'EXECUTION_FEEDBACK' && p.feedback?.schemaVersion === 'runtime_os.execution_feedback.v1') {
      feedback.set(p.feedback.executionId, p.feedback);
    }
    if (pythonDispatch(event)) {
      rows.set(event.operationId, { executionId: event.operationId, ordinal: 0, startSequence: event.sequence,
        requestedAt: event.occurredAt, ...(event.type === 'EXECUTION_STARTED' ? { startedAt: event.occurredAt } : {}),
        state: event.type === 'EXECUTION_STARTED' ? 'EXECUTING' : 'DISPATCHED' });
    }
  }
  // The durable API is authoritative over an old or duplicate event projection.
  for (const item of task.executions ?? []) feedback.set(item.executionId, item);
  for (const item of feedback.values()) {
    const row = rows.get(item.executionId) ?? { executionId: item.executionId, ordinal: 0, state: 'UNKNOWN' };
    row.feedback = item; row.script = item.script; row.codeHash = item.codeHash;
    const recorded = events.find(e => e.payload?.type === 'EXECUTION_FEEDBACK' && e.payload.feedback?.executionId === item.executionId);
    row.feedbackRecordedAt = recorded?.occurredAt;
    row.ordinal = Number(item.attemptId?.match(/:execution-(\d+)$/)?.[1] ?? 0);
    row.state = item.resultAvailable === true ? 'RESULT_READY' : item.status === 'SUCCEEDED'
      ? item.resultAvailable === false ? 'RESULT_VALIDATION_FAILED' : 'EXECUTED' : item.status;
    rows.set(item.executionId, row);
  }
  const result = [...rows.values()].sort((a,b) => a.startSequence && b.startSequence
    ? a.startSequence - b.startSequence : (a.ordinal || Number.MAX_SAFE_INTEGER) - (b.ordinal || Number.MAX_SAFE_INTEGER));
  result.forEach((row, index) => { if (!row.ordinal) row.ordinal = index + 1; });
  return result;
}
function pythonDispatch(event: CodingEvent): event is CodingEvent & { operationId: string } {
  return !!event.operationId?.startsWith('cline-') && (event.type === 'EXECUTION_STARTED'
    || event.type === 'RECOVERY_RECONCILED' && event.summary === 'Start intent committed; execution result is not yet known');
}
export interface PythonRepair {
  from: PythonExecution; to: PythonExecution; status: string;
}
export function pythonRepairs(executions: PythonExecution[], events: CodingEvent[]): PythonRepair[] {
  const result: PythonRepair[] = [];
  for (let index = 1; index < executions.length; index++) {
    const from = executions[index - 1], to = executions[index];
    if (!from.feedback || from.feedback.resultAvailable !== false || !from.feedback.repair?.allowed) continue;
    const parent = events.find(e => e.payload?.type === 'CODE_READY' && e.payload.proposedOperationId === to.executionId)?.payload;
    const counted = to.feedback?.repair && to.feedback.repair.attemptsUsed > from.feedback.repair.attemptsUsed;
    const bound = parent?.parentCodeHash && parent.parentCodeHash === from.codeHash;
    // Mere neighbouring versions are not evidence of a repair, especially in legacy records.
    if (!counted && !bound) continue;
    result.push({ from, to, status: !to.feedback ? '执行中' : to.feedback.resultAvailable === true ? '修复后产物已归档'
      : to.feedback.resultAvailable === false ? '修复后仍失败' : '修复后验证未记录' });
  }
  return result;
}
export function pythonSummary(executions: PythonExecution[], repairs: PythonRepair[]) {
  const stopped = executions.filter(e => e.feedback);
  return { total: executions.length,
    processSucceeded: stopped.filter(e => e.feedback?.status === 'SUCCEEDED').length,
    processFailed: stopped.filter(e => ['FAILED','TIMED_OUT'].includes(e.feedback!.status)).length,
    cancelled: stopped.filter(e => e.feedback?.status === 'CANCELLED').length,
    outputFailed: stopped.filter(e => e.feedback?.status === 'SUCCEEDED' && e.feedback.resultAvailable === false).length,
    repairs: Math.max(repairs.length, 0, ...stopped.map(e => e.feedback?.repair?.attemptsUsed ?? 0)),
    repairFailed: repairs.filter(e => e.to.feedback?.resultAvailable === false).length,
    lastError: [...stopped].reverse().find(e => e.feedback?.error)?.feedback?.error,
    lastValidation: stopped.at(-1)?.feedback?.validationStatus,
    latestVersion: executions.at(-1)?.script?.scriptVersion };
}
export function pythonTimeline(executions: PythonExecution[], repairs: PythonRepair[], events: CodingEvent[]) {
  const result: { id: string; sequence: number; occurredAt: string; label: string; executionId: string }[] = [];
  const codeSeen = new Set<string>();
  for (const event of mergeCodingEvents([], events)) {
    const p = event.payload ?? {}, operation = p.proposedOperationId ?? p.operationId ?? event.operationId;
    const row = executions.find(e => e.executionId === operation);
    if (!row) continue;
    let label = '';
    if ((p.type === 'CODE_READY' || event.type === 'CODE_COMMITTED') && !codeSeen.has(operation)) {
      codeSeen.add(operation);
      label = `${repairs.some(r => r.to.executionId === operation) ? '提交修复版本' : '代码已提交'}${row.script ? ' v' + row.script.scriptVersion : ''}`;
    } else if (pythonDispatch(event)) label = `已请求第 ${row.ordinal} 次 Python 执行（Java 派发意图，不是启动证明）`;
    else if (p.type === 'EXECUTION_FEEDBACK' && row.feedback) {
      const f = row.feedback;
      label = f.resultAvailable === true ? '进程执行成功，产物已归档；业务校验见回执'
        : f.status === 'SUCCEEDED' ? f.resultAvailable === false
          ? `进程退出成功，产物校验失败：${f.error?.diagnosticCode ?? 'OUTPUT_CONTRACT'}` : '进程退出成功，产物验证未记录'
        : `执行${f.status === 'TIMED_OUT' ? '超时' : f.status === 'CANCELLED' ? '取消' : '失败'}：${f.error?.exceptionType || f.error?.diagnosticCode || '历史任务未记录原因'}`;
    }
    if (label) result.push({ id: event.eventId, sequence: event.sequence, occurredAt: event.occurredAt, label, executionId: operation });
  }
  return result;
}
export interface CodingModelCallTelemetry {
  operationId: string; attemptId?: string; modelCall: number; state: string;
  selectedModel?: string; providerModel?: string; protocol?: string; startedAt?: string; finishedAt?: string;
  durationMs?: number; usage: { inputTokens?: number; outputTokens?: number }; source: 'JAVA_MODEL_RECEIPT';
}
export function modelCalls(events: CodingEvent[], receipts: CodingModelCallTelemetry[] = []) {
  const calls = new Map<string, Record<string, any>>();
  for (const event of events) {
    const p = event.payload ?? {};
    if (!p.type?.startsWith('MODEL_')) continue;
    const key = `${p.attemptId ?? ''}:${p.modelCall}`;
    const call = calls.get(key) ?? { id: key, ordinal: p.modelCall, state: 'RUNNING' };
    if (p.type === 'MODEL_STARTED') call.startedAt = event.occurredAt;
    if (p.type === 'MODEL_RESOLVED') Object.assign(call, p);
    if (p.type === 'MODEL_USAGE') Object.assign(call, { finishedAt: event.occurredAt, usage: p.usage, state: 'SUCCEEDED' });
    calls.set(key, call);
  }
  for (const receipt of receipts) {
    const key = `${receipt.attemptId ?? ''}:${receipt.modelCall}`;
    const call = calls.get(key) ?? { id: key, ordinal: receipt.modelCall };
    const usage = { ...(call.usage ?? {}), ...receipt.usage };
    Object.assign(call, Object.fromEntries(Object.entries(receipt).filter(([, value]) => value != null)), { usage });
    calls.set(key, call);
  }
  return [...calls.values()].sort((left, right) => left.ordinal - right.ordinal);
}
const root = (run: string) => `/agent/runtime/runs/${encodeURIComponent(run)}/coding`;
export interface CodingInputVersion {
  reference: string; fileId: string; fileName: string; sha256: string; rowCount?: number; size: number; format: string;
  chunks?: { fileId: string; fileName: string; sha256: string; rowCount: number; size: number }[];
  schemaJson?: string; qualitySummary?: Record<string, unknown>;
  inputManifest?: { schemaVersion: string; schemaFileId: string; columns: Record<string, unknown>[] };
}
export const fetchCodingInputs = (run: string, task: string, operation?: string): Promise<{ binding: string; snapshots: CodingInputVersion[] }> =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/inputs${operation ? `?operationId=${encodeURIComponent(operation)}` : ''}`);
export const fetchCodingTasks = (run: string): Promise<{ tasks: CodingTask[]; workflowNodes?: WorkflowNode[] }> => apiRequest(root(run));
export interface CodingOperationalTask {
  taskId: string; status: string; validationStatus?: string; reasonCode?: string;
  createdAt: string; updatedAt: string; startedAt?: string; endedAt?: string;
  cancellationRequested: boolean; lastEventSequence: number;
  consumed?: { modelCalls: number; modelTokens: number; toolCalls: number; codeExecutions: number };
  executionControl?: { executorStopped: boolean; reconciliationRequired: boolean };
}
export const fetchCodingStatus = (run: string): Promise<{ runId: string; detailOwner: boolean; tasks: CodingOperationalTask[] }> =>
  apiRequest(`${root(run)}/status`);
export const fetchCodingEvents = (run: string, task: string, cursor = 0): Promise<{ events: CodingEvent[]; nextSequence: number; hasMore: boolean }> =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/events?afterSequence=${cursor}&limit=128`);
export const fetchCodingCode = (run: string, task: string, operation: string): Promise<Record<string, any>> =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/${encodeURIComponent(operation)}/code`);
export interface CodingExecutionTiming { operationId: string; codeHash: string; startedAt: string | null; finishedAt: string | null; source: string }
export const fetchCodingTiming = (run: string, task: string, operation: string): Promise<CodingExecutionTiming> =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/${encodeURIComponent(operation)}/timing`);
export const cancelCodingTask = (run: string, task: string) =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/cancel`, { method: 'POST' });
export const resumeCodingTask = (run: string, task: string) =>
  apiRequest(`${root(run)}/${encodeURIComponent(task)}/resume`, { method: 'POST' });
