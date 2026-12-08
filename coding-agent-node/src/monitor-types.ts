/** Public, read-only component contract. No SDK checkpoints or provider credentials. */
export type TaskState = 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'INTERRUPTED';
export interface MonitorEvent {
  cursor: number; timestamp: string; type: string; stage?: string; status?: string;
  operationId?: string; modelCall?: number; tool?: string; [key: string]: unknown;
}
export interface ModelCall {
  receiptReplayed?: boolean;
  contextSkillsBytes?: number | null; skillContextRatio?: number | null; runtimeAdmissionMs?:number|null;
  callbackRequestWriteMs?:number|null;callbackResponseProcessingMs?:number|null;
  purpose?: string; finishReason?: string; providerFinishReason?: string; actualTools?: string[]; diagnosticCode?: string;
  estimatedInputTokens?: number | null; repeatedContextBytes?: number | null;
  duplicateContextBytes?: number | null; avoidableRepeatedContextBytes?: number | null; newContextBytes?: number | null;
  contextSizeBefore?: number | null; contextSizeAfter?: number | null; compactionCount?: number | null;
  callbackConnectMs?: number | null; callbackHeadersMs?: number | null; callbackBodyMs?: number | null;
  callbackHttpDurationMs?: number | null; contextChangeReason?: string; errorCategory?: string;
  queueTimeMs?: number | null; firstTokenMs?: number | null; generationTimeMs?: number | null;
  retryTimeMs?: number | null; responseMode?: string | null;
  callbackDurationMs?: number | null; callbackFirstEventMs?: number | null;
  requestBytes?: number | null; responseBytes?: number | null; messageCount?: number | null; toolCount?: number | null;
  ordinal: number; status: 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'UNKNOWN';
  startedAt: string; finishedAt: string | null; durationMs: number | null;
  selectedModel?: string; providerModel?: string; protocol?: string;
  usage: { inputTokens: number | null; outputTokens: number | null; totalCost: number | null;
    cacheReadTokens?: number | null; cacheWriteTokens?: number | null; reasoningTokens?: number | null };
}
export interface CodeVersion {
  scriptPath?: string; scriptVersion?: number | null;
  id: string; operationId: string; fileName: string; sha256: string; sourceBytes: number;
  createdAt: string; sourceRetained: boolean; source?: string;
}
export interface SkillInfo { skillId: string; name?: string; version?: string }
export interface TaskSummary {
  observedStatus?: TaskState;
  runtimeCheckedAt?: string;
  runtimeUnavailable?: boolean;
  authority?: 'RUNTIME_CONFIRMED' | 'NODE_OBSERVATION_ONLY';
  runtimeOutcome?: { status: string; terminal: boolean; revision: number; updatedAt: string;
    endedAt: string | null; reasonCode: string | null; summary: string; limitations: string[] };
  id: string; taskId: string; runId: string; tenantId: string; userId: string; fencingToken: number;
  status: TaskState; stage: string; objective: string; createdAt: string; updatedAt: string;
  finishedAt: string | null; deadlineAt: string | null; elapsedMs: number;
  engineType?: string; engineVersion?: string; nativeSessionId?: string;
  recoveryMode: string; reconciliationRequired: boolean; error: string | null;
  eventCount: number; retainedEvents: number; codeCount: number; modelCalls: number;
  inputTokens: number; outputTokens: number; usageKnownCalls: number;
}
export interface TaskDetail extends TaskSummary {
  progress?: CodingProgress;
  configuredModel: { selectedModel?: string; providerModel?: string; protocol?: string };
  skills: { status: string; fingerprint: string | null; configured: SkillInfo[];
    stages: string[]; loadedAt: string | null; applications: number; lastAppliedAt: string | null };
  budget: { maxModelCalls: number | 'unlimited' | null; deadlineAt: string | null };
  events: MonitorEvent[]; models: ModelCall[]; codes: CodeVersion[];
  eventsTruncated: boolean; codesTruncated: boolean;
}
/** Observed in the current SDK run; unknown values remain null. */
export interface CodingProgress {
  [key: string]: number | string | null;
  modelCall: number; phase: string; waitingFor: string; lastTool: string;
}
export interface NodeSnapshot {
  schemaVersion: 'coding_agent.monitor.v1'; instanceId: string; observedAt: string;
  status: 'READY' | 'DRAINING'; sdk: string; build: string; nodeVersion: string;
  platform: string; arch: string; hostname: string; uptimeSeconds: number; startedAt: string;
  memory: { rssBytes: number; heapUsedBytes: number; heapTotalBytes: number };
  cpu: { userMicros: number; systemMicros: number; cores: number; loadAverage: number[] };
  sessions: { active: number; capacity: number; retained: number };
  tasks: Record<TaskState, number>; callbackTimeoutMs: number;
  history: { persistence: 'MEMORY' | 'HEALTHY' | 'DEGRADED'; error: string | null;
    maxTasks: number; maxEventsPerTask: number; maxSourceBytes: number; retainedSourceBytes: number };
  authority: 'NODE_OBSERVATION_ONLY';
}
export interface TaskPage { schemaVersion: 'coding_agent.monitor.v1'; observedAt: string;
  total: number; offset: number; limit: number; items: TaskSummary[] }
