import { shallowReactive } from "vue";
import {requestWithNativeActivity} from '../../services/nativeActivityApi';
﻿import ChatMessageList from "../../components/ChatMessageList.vue";
import PromptComposer from "../../components/PromptComposer.vue";
import {userFacingTaskError} from '../utils/runtimeObservationPresentation.js';
import { visualizationCapabilities } from '../utils/visualizationCapabilities.js';
import { Trash2 } from "@lucide/vue";
import { saveWorkspaceDraft, readWorkspaceDraft } from "../utils/workspaceDrafts";
import {
  analyzeChatImage,
  apiRequest,
  cancelSearchDocumentUpload,
  deleteConversationMessage,
  fetchAgentTaskEvents,
  fetchAgentRuntimeSummary,
  fetchResearchLibrary,
  fetchAuthorizedAgents,
  recordUserActivity,
  saveConversationHistory,
  saveVisualizationPreference,
  sendInteractionMessage,
  sendInteractionMessageStream,
  streamAgentTaskEvents,
  submitAgentTaskFeedback,
  updateWorkshopAgent,
  uploadChatImage,
  uploadSearchDocument,
  uploadSearchDocumentsInBatches
} from "../../services/api";
import "../../styles/pages/chat-assistant.css";
import { onAgentTaskCancelled } from "../utils/agentTaskEvents";
import {
  clearChatRuntimeState,
  isRuntimeStateActiveStatus,
  mergeChatRuntimeState,
  upsertChatRuntimeState
} from "../utils/chatRuntimeState";
import { withoutStopNotice, isTerminalAgentEvent, terminalEventFromEvents, terminalEventForSnapshot,
  isTerminalAgentTaskSnapshot } from "../utils/agentTaskTerminalEvents";
import { reportPresentation } from '../utils/reportLayout';
import { runtimeObservationIdentity, runtimeObservationPresentation, businessEventPresentation, openCodeReceipt } from "../utils/runtimeObservationPresentation";
import { validateDocumentUploadSelection } from "../utils/documentUploadPolicy";
import { exceedsChatTextLimit, chatTextFile, validateChatFiles, CHAT_FILE_ANALYSIS_OBJECTIVE } from '../utils/chatUserAssets';
import {
  boundMessagesForPersistence,
  boundQuestionForPersistence,
  compactAnalysisTreeForPersistence
} from "../utils/conversationPersistenceBudget";

const EMPTY_RESPONSE = {
  sources: [],
  toolTraces: [],
  visualizationSpec: null,
  uiResponse: null,
  evidencePremises: [],
  debug: null
};
const MESSAGE_FEEDBACK_PAYLOADS = {
  useful: { useful: true },
  adopted: { adopted: true },
  resolved: { resolved: true },
  unresolved: { resolved: false }
};
const AGENT_TASK_POLL_TIMEOUT_MS = 5000;
const AGENT_TASK_STREAM_IDLE_MS = 15_000;
const AGENT_TASK_EVENT_LIMIT = 80;
const AGENT_TASK_POLLING_STOPPED_CODE = "AGENT_TASK_POLLING_STOPPED";
const RESTORE_RUNNING_WINDOW_MS = 10 * 60 * 1000;
const MAX_VISUALIZATION_BLOCKS = 6;
const MAX_IMAGE_UPLOAD_SIZE = 10 * 1024 * 1024;
const RESPONSE_RENDER_CONTRACT = {
  version: "response-contract-v2",
  prompt: [
    "RESPONSE FORMAT RULE:",
    "- Use explicit language tags for code blocks only; write explanations as normal Markdown.",
    "- Never wrap the entire answer in a ```markdown or ```md code block.",
    "- Do not display executed SQL statement text in user-facing analysis answers unless the user explicitly asks to write or review SQL.",
    "- Always wrap JSON/configuration examples in ```json fenced code blocks.",
    "- Use markdown headings for explanation sections.",
    "- Separate mixed output sections clearly.",
    "- Never output plain code without a language tag.",
    "",
    "STRUCTURED DATA DISPLAY RULE:",
    "- Prefer markdown tables for structured query rows.",
    "- For explicit detail/list requests, preserve the requested returned rows and fields, including partial results; label quality issues and missing fields separately.",
    "- For analysis and report requests, select relevant evidence, deduplicate it, and synthesize findings or computed summaries. Preserve source detail in existing evidence and artifacts; do not enumerate every retrieved row in the report.",
    "- Explain what available data supports before describing gaps; do not replace supported findings with only a data-gap explanation.",
    "- For metadata/table discovery answers, always show the exact physical table identifier returned by the tool (database/schema/tableName when available); a Chinese business description must be a separate description and must never replace the physical identifier.",
    "- When the metadata tool returns columns for a table, display those exact physical column names together with that table, including type/key/comment when available. Never rename, translate, or invent physical table or column identifiers.",
    "- If a matched table has no returned column metadata, explicitly state that its fields were not returned by the tool; do not provide illustrative or guessed fields as facts.",
    "- For every meaningful result table, assess whether a chart improves interpretation. When it does, emit visualizationSpec/dataVisualization with chartType, xKey/xLabel, series[{name,yKey,unit?}], insight.summary, and recommendation{source:'MODEL',reason,alternativeChartTypes}.",
    "- Recommend only fields and values present in the returned rows. Do not guess chart axes or metrics from column order; if semantics are uncertain, keep the table and explain that no automatic chart is recommended."
  ].join("\n"),
  blocks: {
    sql: "```sql",
    config: "```json",
    explanation: "markdown headings"
  }
};

function uid() {
  return `${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

function normalizeStatus(value, messages = []) {
  if (value) {
    return String(value).toLowerCase();
  }
  if (messages.some((message) => message.streaming || message.status === "streaming" || message.status === "running")) {
    return "running";
  }
  const lastMessage = messages[messages.length - 1];
  return lastMessage?.role === "user" ? "pending" : "completed";
}

function isConfirmationTrace(trace) {
  const runtime = trace?.runtimeMetadata || {};
  const outcome = String(runtime.outcome || trace?.outcome || "").toLowerCase();
  const errorCode = String(trace?.errorCode || trace?.exceptionType || "").toUpperCase();
  return outcome === "confirmation_required" || errorCode === "MCP_CONFIRMATION_REQUIRED";
}

function isWaitingConfirmationMessage(message, conversationStatus = "") {
  if (message?.status === "waiting") {
    return true;
  }
  if (message?.role !== "assistant") {
    return false;
  }
  const content = String(message?.content || "");
  const traces = Array.isArray(message?.traces) ? message.traces : [];
  return (conversationStatus === "pending" && content.includes("等待权限确认"))
    || traces.some(isConfirmationTrace);
}

export function normalizeMessages(messages, status = "") {
  if (!Array.isArray(messages)) {
    return [];
  }
  const allowEmptyAssistant = status === "running" || status === "pending";
  const terminalStatuses = [
    "completed", "success", "partial", "empty", "failed", "cancelled",
    "killed", "rejected", "timeout_cancelled", "no_presentable_result"
  ];
  const conversationTerminal = terminalStatuses.includes(String(status).toLowerCase());
  return collapseDuplicateAssistantResults(collapseDuplicateRestoredTurns(dedupeAdjacentUserMessages(messages
    .filter((message) => {
      if (!message || !message.role) {
        return false;
      }
      return !!message.content || !!message.streaming
        || (message.role === "assistant" && (allowEmptyAssistant || !!message.taskId));
    })
    .map((message) => {
      const waitingConfirmation = isWaitingConfirmationMessage(message, status);
      const rawMessageStatus = String(message.status || "").toLowerCase();
      const staleActiveMessage = [
        "running", "streaming", "processing", "executing", "finalizing"
      ].includes(rawMessageStatus);
      const responseFailed = message.role === "assistant"
        && String((message.uiResponse || message.metadata?.uiResponse)?.status || "").toUpperCase() === "FAILED";
      const streaming = message.memoryContext?.taskOrigin !== 'studio-coding' && !responseFailed && !waitingConfirmation && !conversationTerminal
        && (!!message.streaming || message.status === "streaming" || message.status === "running");
      const messageStatus = responseFailed ? "failed" : waitingConfirmation
        ? "waiting"
        : conversationTerminal && (staleActiveMessage || message.streaming)
          ? status
          : (message.status || (streaming ? "streaming" : "completed"));
      const terminal = terminalStatuses.includes(String(messageStatus).toLowerCase());
      if (message.role === "assistant" && messageStatus === "failed") {
        message = { ...message, uiResponse: message.uiResponse || message.metadata?.uiResponse };
        retainTaskResults(message, {}, "failed");
      }
      const normalizedSteps = normalizeMessageSteps(message);
      return {
        id: message.id || uid(),
        role: message.role,
        content: message.content || "",
        timestamp: message.timestamp || Date.now(),
        sources: waitingConfirmation ? [] : normalizeMessageSources(message),
        traces: waitingConfirmation ? [] : normalizeMessageTraces(message),
        steps: terminal ? closeOpenExecutionSteps(normalizedSteps, messageStatus) : normalizedSteps,
        visualizationSpec: waitingConfirmation ? null : normalizeMessageVisualization(message),
        uiResponse: waitingConfirmation ? null : (message.uiResponse || message.metadata?.uiResponse || null),
        evidencePremises: waitingConfirmation ? [] : firstArray(message.evidencePremises, message.metadata?.evidencePremises),
        memoryContext: message.memoryContext || null,
        agentName: message.agentName || message.metadata?.agentName || "",
        modelName: message.modelName || message.model || message.metadata?.modelName || "",
        analysisNodeId: message.analysisNodeId || message.metadata?.analysisNodeId || "",
        analysisParentNodeId: message.analysisParentNodeId || message.metadata?.analysisParentNodeId || "",
        analysisSourceMessageId: message.analysisSourceMessageId || message.metadata?.analysisSourceMessageId || "",
        analysisSelection: message.analysisSelection || message.metadata?.analysisSelection || null,
        streaming,
        status: messageStatus,
        executionTerminal: message.executionTerminal === true || terminal,
        taskId: message.taskId || "",
        taskTitle: message.taskTitle || "",
        executionSnapshot: message.executionSnapshot || null,
        runtimeHeartbeat: message.runtimeHeartbeat || null,
        statusReceivedAt: message.statusReceivedAt || 0,
        feedbackTime: message.feedbackTime || "",
        feedbackAction: message.feedbackAction || "",
        feedbackUseful: message.feedbackUseful,
        feedbackAdopted: message.feedbackAdopted,
        feedbackResolved: message.feedbackResolved,
        feedbackComment: message.feedbackComment || "",
        feedbackReasonCategory: message.feedbackReasonCategory || "",
        feedbackSubmitting: false,
        feedbackError: ""
      };
    }))));
}

function normalizedAnswerContent(message = {}) {
  return String(message?.uiResponse?.answer || message?.content || "")
    .replace(/\s+/g, " ")
    .trim();
}

function normalizedRawContent(message = {}) {
  return String(message?.content || "")
    .replace(/\s+/g, " ")
    .trim();
}

function sameAssistantTask(first = {}, second = {}) {
  const firstTaskId = String(first?.taskId || "").trim();
  const secondTaskId = String(second?.taskId || "").trim();
  return !!firstTaskId && firstTaskId === secondTaskId;
}

function assistantPresentationScore(message = {}) {
  return (Array.isArray(message.steps) ? message.steps.length * 4 : 0)
    + (Array.isArray(message.traces) ? message.traces.length * 3 : 0)
    + (message.visualizationSpec ? 6 : 0)
    + (message.uiResponse ? 2 : 0)
    + (message.taskId ? 2 : 0);
}

function hasAssistantPresentation(message = {}) {
  return !!normalizedAnswerContent(message)
    || !!message.visualizationSpec;
}

function isTerminalAssistantMessage(message = {}) {
  return message.executionTerminal === true
    || [
      "completed", "success", "partial", "empty", "failed", "cancelled",
      "killed", "rejected", "timeout_cancelled", "no_presentable_result"
    ].includes(String(message.status || "").toLowerCase());
}

function preferNextAssistantResult(previous = {}, next = {}) {
  const previousHasPresentation = hasAssistantPresentation(previous);
  const nextHasPresentation = hasAssistantPresentation(next);
  if (previousHasPresentation !== nextHasPresentation) {
    return nextHasPresentation;
  }
  const previousTerminal = isTerminalAssistantMessage(previous);
  const nextTerminal = isTerminalAssistantMessage(next);
  if (previousTerminal !== nextTerminal) {
    return nextTerminal;
  }
  if (!!next.taskId !== !!previous.taskId) {
    return !!next.taskId;
  }
  return assistantPresentationScore(next) > assistantPresentationScore(previous);
}

export function collapseDuplicateAssistantResults(messages = []) {
  const collapsed = [];
  for (const message of messages) {
    const previous = collapsed[collapsed.length - 1];
    const answer = normalizedAnswerContent(message);
    const duplicateTask = previous?.role === "assistant"
      && message?.role === "assistant"
      && sameAssistantTask(previous, message);
    const duplicateAssistant = previous?.role === "assistant"
      && message?.role === "assistant"
      && (duplicateTask
        || (!!answer
          && !!normalizedAnswerContent(previous)
          && (normalizedAnswerContent(previous) === answer
        || (!!normalizedRawContent(previous)
          && normalizedRawContent(previous) === normalizedRawContent(message))
        || (!!previous.taskId !== !!message.taskId))));
    if (!duplicateAssistant) {
      collapsed.push(message);
      continue;
    }
    const preferMessage = preferNextAssistantResult(previous, message);
    if (preferMessage) {
      collapsed[collapsed.length - 1] = {
        ...message,
        id: previous.id || message.id,
        timestamp: duplicateTask
          ? (message.timestamp || previous.timestamp)
          : (previous.timestamp || message.timestamp)
      };
    }
  }
  return collapsed;
}

function dedupeAdjacentUserMessages(messages = []) {
  const deduped = [];
  for (const message of messages) {
    const previous = deduped[deduped.length - 1];
    const duplicateUser = previous?.role === "user"
      && message?.role === "user"
      && String(previous.content || "").trim() === String(message.content || "").trim()
      && Math.abs(Number(previous.timestamp || 0) - Number(message.timestamp || 0)) <= 3000;
    if (duplicateUser) {
      continue;
    }
    deduped.push(message);
  }
  return deduped;
}

function isNonAnswerRestoredAssistant(message = {}) {
  const uiAnswer = String(message?.uiResponse?.answer || "").trim();
  return message?.role === "assistant"
    && !String(message.content || "").trim()
    && !uiAnswer
    && !message.visualizationSpec;
}

function collapseDuplicateRestoredTurns(messages = []) {
  const collapsed = [];
  for (const message of messages) {
    const previousUserIndex = [...collapsed]
      .reverse()
      .findIndex((item) => item?.role === "user" && String(item.content || "").trim() === String(message.content || "").trim());
    const realPreviousUserIndex = previousUserIndex < 0 ? -1 : collapsed.length - 1 - previousUserIndex;
    const duplicateUser = message?.role === "user"
      && realPreviousUserIndex >= 0
      && collapsed.slice(realPreviousUserIndex + 1).every(isNonAnswerRestoredAssistant);
    if (duplicateUser) {
      const previous = collapsed[realPreviousUserIndex];
      collapsed[realPreviousUserIndex] = {
        ...message,
        id: previous.id || message.id,
        timestamp: previous.timestamp || message.timestamp
      };
      continue;
    }
    collapsed.push(message);
  }
  return collapsed;
}

function isRunningStatus(status) {
  return status === "running" || status === "pending" || status === "streaming";
}

function restorableTaskId(messages = []) {
  return [...(Array.isArray(messages) ? messages : [])]
    .reverse()
    .find((message) => message?.role === "assistant" && message.taskId)
    ?.taskId || "";
}

function isRecentConversationTimestamp(timestamp) {
  const value = Number(timestamp || 0);
  return Number.isFinite(value) && value > 0 && Date.now() - value <= RESTORE_RUNNING_WINDOW_MS;
}

function isActiveAgentTaskStatus(status = "") {
  return ["PENDING", "RUNNING", "WAIT_TOOL", "WAIT_MODEL", "WAIT_CONFIRMATION", "WAITING_CONFIRM", "CONFIRMED",
    "RETRY_WAIT", "CLAIMED", "SUBMITTED", "AUTHORIZING", "PLANNING", "PLAN_VALIDATING",
    "WAITING_APPROVAL", "EXECUTING", "EVALUATING", "REPAIRING", "DELIVERING"]
    .includes(String(status || "").toUpperCase());
}

function stripStaleRunningMessages(messages = []) {
  return messages
    .filter((message) => {
      const staleEmptyAssistant = message?.role === "assistant"
        && !message.taskId
        && !String(message.content || "").trim()
        && (message.streaming || message.status === "running" || message.status === "streaming" || message.restored);
      return !staleEmptyAssistant;
    })
    .map((message) => {
      if (message?.role !== "assistant") {
        return message;
      }
      if (message.streaming || message.status === "running" || message.status === "streaming") {
        return {
          ...message,
          streaming: false,
          status: String(message.content || "").trim() ? "completed" : "empty",
          steps: message.taskId ? message.steps : []
        };
      }
      return message;
    });
}

function resolvedRestoreStatus(status, messages = [], hasRunningContext = false, recentConversation = false) {
  if (!isRunningStatus(status) || hasRunningContext) {
    return status;
  }
  return restorableTaskId(messages) || recentConversation ? status : "completed";
}

function shouldFallbackToDirect(error) {
  return /请求失败：(404|405)|Request failed:\s*(404|405)/.test(error?.message || "");
}

function sleep(ms) {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

function agentTaskPollingStoppedError() {
  const error = new Error("Agent task polling stopped");
  error.code = AGENT_TASK_POLLING_STOPPED_CODE;
  return error;
}

function isAgentTaskPollingStopped(error) {
  return error?.code === AGENT_TASK_POLLING_STOPPED_CODE;
}

function todayString() {
  return new Date().toISOString().slice(0, 10);
}

function compactText(value, maxLength = 96) {
  const text = String(value || "").replace(/\s+/g, " ").trim();
  if (!text) {
    return "";
  }
  return text.length <= maxLength ? text : `${text.slice(0, Math.max(0, maxLength - 1))}…`;
}

function inferDocumentType(fileName = "") {
  const extension = fileName.includes(".") ? fileName.split(".").pop().toLowerCase() : "";
  if (extension === "pdf") {
    return "pdf";
  }
  if (["doc", "docx"].includes(extension)) {
    return "word";
  }
  if (["xls", "xlsx", "csv"].includes(extension)) {
    return "excel";
  }
  if (extension === "md") {
    return "markdown";
  }
  if (extension === "sql") {
    return "sql";
  }
  return "text";
}

function defaultUploadForm() {
  return {
    file: null,
    files: [],
    title: "",
    source: "智能对话",
    date: todayString(),
    categoryMode: "existing",
    category: "",
    newCategory: "",
    tags: "",
    documentType: "auto",
    enableForAgent: true
  };
}

function defaultImageForm() {
  return {
    file: null,
    mode: "auto",
    question: ""
  };
}

function uniqueList(values) {
  return [...new Set(values.map((value) => String(value || "").trim()).filter(Boolean))];
}

function emptyAnalysisTree() {
  return {
    version: "analysis-tree-v1",
    rootNodeIds: [],
    activeNodeId: "",
    nodes: []
  };
}

function normalizeAnalysisTree(value) {
  if (!value || typeof value !== "object") {
    return emptyAnalysisTree();
  }
  const nodes = Array.isArray(value.nodes)
    ? value.nodes
        .filter((node) => node && typeof node === "object" && node.id)
        .map((node) => ({
          id: String(node.id),
          parentId: node.parentId ? String(node.parentId) : "",
          query: String(node.query || ""),
          sourceMessageId: String(node.sourceMessageId || ""),
          responseMessageId: String(node.responseMessageId || ""),
          title: String(node.title || node.query || ""),
          status: String(node.status || "completed"),
          createdAt: Number(node.createdAt || Date.now()),
          updatedAt: Number(node.updatedAt || node.createdAt || Date.now()),
          selection: node.selection && typeof node.selection === "object" ? node.selection : null
        }))
    : [];
  const nodeIds = new Set(nodes.map((node) => node.id));
  const rootNodeIds = Array.isArray(value.rootNodeIds)
    ? value.rootNodeIds.map(String).filter((id) => nodeIds.has(id))
    : nodes.filter((node) => !node.parentId).map((node) => node.id);
  const activeNodeId = nodeIds.has(String(value.activeNodeId || "")) ? String(value.activeNodeId) : (nodes.at(-1)?.id || "");
  return {
    version: "analysis-tree-v1",
    rootNodeIds,
    activeNodeId,
    nodes
  };
}

function analysisTreeFromMessages(messages = []) {
  const nodes = [];
  const seen = new Set();
  messages.forEach((message) => {
    const nodeId = message?.analysisNodeId || message?.metadata?.analysisNodeId;
    if (!nodeId || seen.has(nodeId)) {
      return;
    }
    seen.add(nodeId);
    const response = messages.find((item) => item.role === "assistant" && item.analysisNodeId === nodeId);
    nodes.push({
      id: String(nodeId),
      parentId: String(message.analysisParentNodeId || message.metadata?.analysisParentNodeId || ""),
      query: message.role === "user" ? String(message.content || "") : "",
      sourceMessageId: String(message.analysisSourceMessageId || message.metadata?.analysisSourceMessageId || ""),
      responseMessageId: response?.id || "",
      title: message.role === "user" ? compactText(message.content || "", 64) : "Analysis",
      status: response?.status || message.status || "completed",
      createdAt: Number(message.timestamp || Date.now()),
      updatedAt: Number(response?.timestamp || message.timestamp || Date.now()),
      selection: message.analysisSelection || message.metadata?.analysisSelection || null
    });
  });
  return normalizeAnalysisTree({ nodes });
}

function parseJsonPayload(value) {
  if (!value) {
    return {};
  }
  if (typeof value === "object") {
    return value;
  }
  try {
    return JSON.parse(value);
  } catch (error) {
    return { message: String(value) };
  }
}

function firstArray(...values) {
  return values.find(Array.isArray) || [];
}

function firstNonEmptyArray(...values) {
  return values.find((value) => Array.isArray(value) && value.length > 0)
    || values.find(Array.isArray)
    || [];
}

function firstObject(...values) {
  return values.find((value) => value && typeof value === "object" && !Array.isArray(value)) || null;
}

function numericValue(value) {
  if (typeof value === "number") {
    return Number.isFinite(value) ? value : null;
  }
  const parsed = Number(String(value ?? "").replace(/,/g, ""));
  return Number.isFinite(parsed) ? parsed : null;
}

function normalizeVisualizationRows(spec = {}) {
  if (Array.isArray(spec.dataset?.rows)) {
    const columns = Array.isArray(spec.dataset?.columns) ? spec.dataset.columns : [];
    return spec.dataset.rows
      .map((row) => {
        if (row && typeof row === "object" && !Array.isArray(row)) {
          return row;
        }
        if (Array.isArray(row)) {
          return Object.fromEntries(columns.map((column, index) => [column, row[index]]));
        }
        return null;
      })
      .filter(Boolean);
  }
  return Array.isArray(spec.data)
    ? spec.data.filter((row) => row && typeof row === "object" && !Array.isArray(row))
    : [];
}

function normalizeMetricRows(spec = {}) {
  const metrics = spec.metrics || spec.values || spec.kpis;
  if (Array.isArray(metrics)) {
    return metrics.map((item, index) => ({
      metric: item?.label || item?.name || item?.key || `Metric ${index + 1}`,
      value: item?.value ?? item?.amount ?? "",
      unit: item?.unit || ""
    })).filter((item) => item.value !== "");
  }
  if (metrics && typeof metrics === "object") {
    return Object.entries(metrics).map(([metric, value]) => ({ metric, value, unit: "" }));
  }
  return [];
}

function isTimeKey(key, rows = []) {
  const normalized = String(key || "").toLowerCase();
  if (/date|time|month|year|day|week|quarter/.test(normalized)) {
    return true;
  }
  return rows.some((row) => !Number.isNaN(Date.parse(String(row?.[key] || ""))));
}

function chooseVisualizationChartType(spec = {}, rows = [], xKey = "", series = []) {
  const requested = String(spec.chartType || spec.chart || "").toLowerCase();
  if (["line", "bar", "pie", "scatter"].includes(requested)) {
    return requested;
  }
  if (series.length >= 2 && rows.length > 2 && !isTimeKey(xKey, rows)) {
    return "scatter";
  }
  const values = series.length ? rows.map((row) => numericValue(row[series[0].yKey])) : [];
  const total = values.reduce((sum, value) => sum + Math.max(0, value || 0), 0);
  if (rows.length > 1 && rows.length <= 8 && total > 0 && /share|ratio|percent|占比|比例/.test(`${spec.title || ""} ${series[0]?.name || ""}`.toLowerCase())) {
    return "pie";
  }
  return isTimeKey(xKey, rows) ? "line" : "bar";
}

function hasExplicitVisualizationSemantics(spec = {}) {
  const requested = String(spec.chartType || spec.chart || "").toLowerCase();
  const xKey = spec.dataset?.xKey || spec.xKey || spec.x;
  const series = Array.isArray(spec.dataset?.series) ? spec.dataset.series : [];
  const legacyY = Array.isArray(spec.y) ? spec.y : (spec.y ? [spec.y] : []);
  return ["line", "bar", "pie", "scatter"].includes(requested) && !!xKey && (series.some((item) => item?.yKey) || legacyY.length > 0);
}

function normalizeVisualizationType(spec = {}, rows = [], series = []) {
  const type = String(spec.type || "").toLowerCase();
  if (type === "metric" || type === "metrics") {
    return "metric";
  }
  if (type === "table") {
    return "table";
  }
  if (type === "chart" && hasExplicitVisualizationSemantics(spec) && series.length) {
    return "chart";
  }
  return rows.length ? "table" : "metric";
}

function firstVisualizationSpec(...values) {
  for (const value of values) {
    const spec = normalizeVisualizationSpec(value);
    if (spec) {
      return spec;
    }
  }
  return null;
}

export function normalizeVisualizationSpec(value) {
  if (!value) {
    return null;
  }
  if (typeof value === "string") {
    try {
      return normalizeVisualizationSpec(JSON.parse(value));
    } catch (error) {
      return null;
    }
  }
  if (typeof value !== "object" || Array.isArray(value)) {
    return null;
  }
  const spec = value.visualizationSpec || value.dataVisualization || value;
  if (!spec || typeof spec !== "object" || Array.isArray(spec)) {
    return null;
  }
  const panelType = String(spec.type || "").toLowerCase();
  if (Array.isArray(spec.blocks) || panelType === "panel" || panelType === "dashboard") {
    const blocks = (Array.isArray(spec.blocks) ? spec.blocks.slice(0, MAX_VISUALIZATION_BLOCKS) : [])
      .map((block, index) => normalizeVisualizationBlock(block, index))
      .filter(Boolean);
    if (!blocks.length) {
      const fallback = normalizeSingleVisualizationSpec(spec);
      if (fallback) {
        blocks.push({
          id: "primary",
          type: fallback.type,
          title: fallback.title,
          spec: fallback
        });
      }
    }
    if (!blocks.length) {
      return null;
    }
    const layout = ["grid", "stack"].includes(String(spec.layout || "").toLowerCase())
      ? String(spec.layout).toLowerCase()
      : "stack";
    const insight = spec.insight || {};
    return {
      version: "v2",
      type: "panel",
      title: String(spec.title || spec.name || "BI Panel"),
      analysisType: String(spec.analysisType || ""),
      layout,
      blocks,
      ui: {
        ...(spec.ui || {}),
        allowSwitch: spec.ui?.allowSwitch !== false,
        defaultView: spec.ui?.defaultView || "panel"
      },
      recommendation: spec.recommendation || null,
      insight: {
        summary: insight.summary || spec.summary || "",
        anomaly: insight.anomaly || spec.anomaly || "",
        trend: insight.trend || spec.trend || "",
        drivers: Array.isArray(insight.drivers) ? insight.drivers : []
      },
      analysisResult: {
        type: String(spec.analysisType || ""),
        summary: insight.summary || spec.summary || "",
        drivers: Array.isArray(insight.drivers) ? insight.drivers : []
      },
      insightSpec: {
        summary: insight.summary || spec.summary || "",
        anomaly: insight.anomaly || spec.anomaly || "",
        trend: insight.trend || spec.trend || "",
        drivers: Array.isArray(insight.drivers) ? insight.drivers : []
      }
    };
  }
  return normalizeSingleVisualizationSpec(spec);
}

function normalizeVisualizationBlock(block = {}, index = 0) {
  const raw = block?.spec || block?.data || block?.visualizationSpec || block;
  const normalized = normalizeSingleVisualizationSpec({
    ...(raw || {}),
    type: block?.type || raw?.type,
    title: block?.title || raw?.title
  });
  if (!normalized) {
    return null;
  }
  return {
    id: block.id || `block-${index + 1}`,
    type: block.type || normalized.type,
    title: block.title || normalized.title,
    spec: normalized
  };
}

function normalizeSingleVisualizationSpec(value) {
  if (!value) {
    return null;
  }
  if (typeof value === "string") {
    try {
      return normalizeVisualizationSpec(JSON.parse(value));
    } catch (error) {
      return null;
    }
  }
  if (typeof value !== "object" || Array.isArray(value)) {
    return null;
  }
  const spec = value.visualizationSpec || value.dataVisualization || value;
  if (!spec || typeof spec !== "object" || Array.isArray(spec)) {
    return null;
  }
  const metricRows = normalizeMetricRows(spec);
  const rows = normalizeVisualizationRows(spec);
  const workingRows = rows.length ? rows : metricRows;
  if (!workingRows.length) {
    return null;
  }
  const columns = [...new Set(workingRows.flatMap((row) => Object.keys(row || {})))];
  const explicitChart = hasExplicitVisualizationSemantics(spec);
  const xKey = spec.dataset?.xKey || spec.xKey || spec.x || (explicitChart ? "" : columns.find((column) => numericValue(workingRows[0]?.[column]) === null) || columns[0] || "name");
  const explicitSeries = Array.isArray(spec.dataset?.series) ? spec.dataset.series : [];
  const legacyY = Array.isArray(spec.y) ? spec.y : (spec.y ? [spec.y] : []);
  const numericColumns = columns.filter((column) => column !== xKey && workingRows.some((row) => numericValue(row[column]) !== null));
  const seriesCandidates = explicitChart
    ? (explicitSeries.length ? explicitSeries : legacyY.map((yKey) => ({ name: yKey, yKey })))
    : (explicitSeries.length
    ? explicitSeries
    : (legacyY.length ? legacyY.map((yKey) => ({ name: yKey, yKey })) : numericColumns.map((yKey) => ({ name: yKey, yKey }))));
  const series = seriesCandidates.filter((item) => item?.yKey && workingRows.some((row) => numericValue(row[item.yKey]) !== null)).slice(0, 4);
  const type = normalizeVisualizationType(spec, workingRows, series);
  const chartType = type === "chart" ? chooseVisualizationChartType(spec, workingRows, xKey, series) : "";
  return {
    version: "v1",
    type,
    chartType,
    title: String(spec.title || spec.name || (type === "metric" ? "Key Metrics" : "Auto Visualization")),
    analysisType: String(spec.analysisType || ""),
    dataset: {
      ...(spec.dataset || {}),
      columns: Array.isArray(spec.dataset?.columns) ? spec.dataset.columns : columns,
      xKey,
      series,
      rows: workingRows
    },
    ui: {
      ...(spec.ui || {}),
      allowSwitch: spec.ui?.allowSwitch !== false,
      defaultView: spec.ui?.defaultView || (type === "table" ? "table" : "chart")
    },
    recommendation: spec.recommendation || null,
    scope: spec.scope || "",
    insight: {
      summary: spec.insight?.summary || spec.summary || "",
      anomaly: spec.insight?.anomaly || spec.anomaly || "",
      trend: spec.insight?.trend || spec.trend || "",
      drivers: Array.isArray(spec.insight?.drivers) ? spec.insight.drivers : []
    },
    analysisResult: {
      type: String(spec.analysisType || ""),
      summary: spec.insight?.summary || spec.summary || "",
      drivers: Array.isArray(spec.insight?.drivers) ? spec.insight.drivers : []
    },
    insightSpec: {
      summary: spec.insight?.summary || spec.summary || "",
      anomaly: spec.insight?.anomaly || spec.anomaly || "",
      trend: spec.insight?.trend || spec.trend || "",
      drivers: Array.isArray(spec.insight?.drivers) ? spec.insight.drivers : []
    }
  };
}

function visualizationSpecFromAnswer(answer = "") {
  const content = String(answer || "").trim();
  if (!content) {
    return null;
  }
  const direct = normalizeVisualizationSpec(content);
  if (direct) {
    return direct;
  }
  const fencedJson = content.match(/```json\s*([\s\S]*?)```/gi) || [];
  for (const block of fencedJson) {
    const json = block.replace(/^```json\s*/i, "").replace(/```\s*$/i, "").trim();
    const spec = normalizeVisualizationSpec(json);
    if (spec) {
      return spec;
    }
  }
  return null;
}

function normalizeMessageVisualization(message = {}) {
  const visualization = firstVisualizationSpec(
    message.visualizationSpec,
    message.dataVisualization,
    message.uiResponse?.visualizationSpec,
    message.metadata?.visualizationSpec,
    message.metadata?.dataVisualization,
    visualizationSpecFromAnswer(message.content || message.answer || "")
  );
  const storedPreferences = message.visualizationSpec?.ui?.userPreferences;
  if (!visualization) {
    return storedPreferences && typeof storedPreferences === 'object' && !Array.isArray(storedPreferences)
      ? { ui: { userPreferences: storedPreferences } } : null;
  }
  if (!storedPreferences || typeof storedPreferences !== "object" || Array.isArray(storedPreferences)) {
    return visualization;
  }
  return {
    ...visualization,
    ui: {
      ...(visualization.ui || {}),
      userPreferences: storedPreferences
    }
  };
}

function normalizeMessageSources(message = {}) {
  return firstNonEmptyArray(
    message.sources,
    message.references,
    message.citations,
    message.uiResponse?.citations,
    message.metadata?.sources,
    message.extra?.sources
  );
}

function normalizeMessageTraces(message = {}) {
  return firstArray(
    message.traces,
    message.toolTraces,
    message.tool_traces,
    message.metadata?.toolTraces,
    message.metadata?.traces,
    message.extra?.toolTraces,
    message.extra?.traces
  );
}

function normalizeMessageSteps(message = {}) {
  return firstArray(
    message.steps,
    message.executionSteps,
    message.backendSteps,
    message.metadata?.steps,
    message.metadata?.executionSteps,
    message.extra?.steps
  ).map((step, index) => normalizeExecutionStep(step, index));
}

function normalizeExecutionStep(step = {}, index = 0) {
  const status = String(step.status || "pending").toLowerCase();
  return {
    ...(Object.prototype.hasOwnProperty.call(step, 'businessProgress') ? { businessProgress: step.businessProgress } : {}),
    ...(step.openCodeActivity ? {openCodeActivity: step.openCodeActivity} : {}),
    ...(step.stageReview ? { stageReview: step.stageReview } : {}),
    ...(step.modelProgress ? { modelProgress: step.modelProgress } : {}),
    id: step.id || step.eventId || `step-${index}`,
    title: step.title || step.label || "\u6267\u884c\u6b65\u9aa4",
    detail: step.detail || step.description || step.message || "",
    status: ["pending", "active", "done", "partial", "empty", "error", "cancelled", "warning", "repairing", "repaired"].includes(status) ? status : "pending",
    type: step.type || "",
    toolName: step.toolName || "",
    stateKey: step.stateKey || "",
    blocksParent: step.blocksParent === true,
    timestamp: step.timestamp || step.createTime || Date.now(),
    order: step.order,
    phaseOrder: step.phaseOrder,
    latencyMs: step.latencyMs
  };
}

function normalizeEventType(event = {}) {
  return String((event || {}).type || "").toUpperCase();
}

function normalizeEventStatus(event = {}) {
  return String((event || {}).status || "").toUpperCase();
}

function deliveryTone(status) {
  if (["SUCCESS", "COMPLETED", "SUCCEEDED"].includes(status)) return "done";
  if (["PARTIAL", "PARTIAL_SUCCESS"].includes(status)) return "partial";
  if (["CANCELLED", "KILLED"].includes(status)) return "cancelled";
  if (["FAILED", "DLQ", "REJECTED", "EMPTY", "NO_PRESENTABLE_RESULT", "TIMEOUT_CANCELLED",
    "BUDGET_EXCEEDED", "TIME_BUDGET_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED"].includes(status)) return "error";
  return null;
}

function statusTitle(status) {
  switch (status) {
    case "PENDING":
      return "\u6392\u961f\u7b49\u5f85";
    case "RUNNING":
      return "\u540e\u7aef\u6267\u884c\u4e2d";
    case "WAIT_MODEL":
      return "\u6a21\u578b\u63a8\u7406\u4e2d";
    case "WAIT_TOOL":
      return "\u7b49\u5f85\u5de5\u5177\u6267\u884c";
    case "WAIT_CONFIRMATION":
      return "\u7b49\u5f85\u6743\u9650\u786e\u8ba4";
    case "COMPLETED":
    case "SUCCEEDED":
    case "SUCCESS":
      return "✔ 已完成";
    case "TIMEOUT_CANCELLED":
    case "BUDGET_EXCEEDED":
      return "执行失败（超时或资源限制）";
    case "INPUT_REQUIRED":
      return "\u9700\u8981\u786e\u8ba4\u4efb\u52a1\u76ee\u6807";
    case "PARTIAL":
    case "PARTIAL_SUCCESS":
      return "\u83b7\u5f97\u90e8\u5206\u7ed3\u679c";
    case "EMPTY":
    case "NO_PRESENTABLE_RESULT":
      return "\u672a\u4ea7\u751f\u6709\u6548\u7ed3\u679c";
    case "TIME_BUDGET_EXHAUSTED":
      return "\u6267\u884c\u8d85\u65f6";
    case "MODEL_BUDGET_EXHAUSTED":
      return "\u6a21\u578b\u8c03\u7528\u9884\u7b97\u8017\u5c3d";
    case "FAILED":
      return "\u6267\u884c\u5931\u8d25";
    case "CANCELLED":
    case "KILLED":
      return "\u5df2\u505c\u6b62";
    default:
      return "\u540e\u7aef\u5904\u7406\u4e2d";
  }
}

const STEP_PHASE_ORDER = {
  "receive-question": 10,
  "backend-running": 20,
  "model-inference": 30,
  planning: 40,
  "tool-execution": 50,
  analysis: 60,
  "final-answer": 70,
  confirmation: 80,
  "final-result": 90
};

function stepPhaseOrder(step = {}) {
  return step.order || step.timestamp || step.phaseOrder || STEP_PHASE_ORDER[step.id] || 999;
}

function runtimePayloadOf(payload = {}) {
  return payload.payload && typeof payload.payload === "object" ? payload.payload : {};
}

function runtimeActionOf(runtimePayload = {}) {
  return String(runtimePayload.action || runtimePayload.step || runtimePayload.name || runtimePayload.reason || "").toLowerCase();
}

function isFinalAnswerRuntimeStep(runtimePayload = {}) {
  const action = runtimeActionOf(runtimePayload);
  return action.includes("final_answer") || action.includes("final answer") || action.includes("answer");
}

function runtimeToolNameOf(runtimePayload = {}) {
  return runtimePayload.resolvedToolName || runtimePayload.toolName || runtimePayload.source || "";
}

function eventOrderValue(event = {}) {
  const sequence = Number(event?.sequence);
  if (Number.isFinite(sequence) && sequence > 0) {
    return sequence;
  }
  return Number(event?.createTime || event?.timestamp || Date.now());
}

function eventStepId(event = {}, payload = {}) {
  // Preserve the backend event stream one-to-one. The stable event id also
  // de-duplicates the same event received from SSE and a polling refresh.
  if (event?.eventId) {
    return `event:${event.eventId}`;
  }
  const type = normalizeEventType(event);
  const status = normalizeEventStatus(event);
  if (type === "QUESTION") {
    return "receive-question";
  }
  if (type === "STATUS") {
    if (status === "RUNNING") {
      return "backend-running";
    }
    if (status === "WAIT_MODEL") {
      return "model-inference";
    }
    if (status === "WAIT_TOOL") {
      return "tool-execution";
    }
    if (["FAILED", "CANCELLED", "KILLED", "TIME_BUDGET_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED", "NO_PRESENTABLE_RESULT"].includes(status)) {
      return "final-result";
    }
    return `status:${status || "runtime"}`;
  }
  if (type === "HEARTBEAT") {
    if (status === "WAIT_MODEL") {
      return "model-inference";
    }
    if (status === "WAIT_TOOL") {
      return "tool-execution";
    }
    return "backend-running";
  }
  if (type === "PLAN") {
    return "planning";
  }
  if (type === "RUNTIME_STEP") {
    const runtimePayload = runtimePayloadOf(payload);
    if (isFinalAnswerRuntimeStep(runtimePayload)) {
      return "final-answer";
    }
    const runtimeToolName = runtimeToolNameOf(runtimePayload);
    if (runtimeToolName) {
      const runtimeStep = runtimePayload.step || runtimePayload.stepId || runtimePayload.action || eventOrderValue(event);
      return `runtime-tool:${runtimeStep}:${runtimeToolName}`;
    }
    return "planning";
  }
  if (type === "RUNTIME_OBSERVATION") {
    const runtimePayload = runtimePayloadOf(payload);
    const runtimeToolName = runtimeToolNameOf(runtimePayload);
    const observationIdentity = runtimeObservationIdentity(runtimePayload);
    if (observationIdentity) {
      return `runtime-observation:${observationIdentity}`;
    }
    return runtimeToolName ? `runtime-observation:${runtimeToolName}:${eventOrderValue(event)}` : "analysis";
  }
  if (type === "THINK") {
    return "analysis";
  }
  if (type === "TOOL_CALL") {
    return `tool-call:${event.eventId || eventOrderValue(event)}`;
  }
  if (type === "TOOL_RESULT") {
    return `tool-call:${event.parentEventId || event.eventId || eventOrderValue(event)}`;
  }
  if (type === "ANSWER" || type === "RESULT") {
    return "final-answer";
  }
  if (type === "ERROR" || type === "COMPLETE") {
    return "final-result";
  }
  if (type === "NEEDS_CONFIRMATION") {
    return "confirmation";
  }
  return event?.eventId || `${type || "event"}-${eventOrderValue(event)}`;
}

function eventStateKey(event = {}, payload = {}) {
  const type = normalizeEventType(event);
  if (type === "TOOL_CALL") {
    return `tool-call:${event.eventId || eventOrderValue(event)}`;
  }
  if (type === "TOOL_RESULT") {
    return `tool-call:${event.parentEventId || event.eventId || eventOrderValue(event)}`;
  }
  if (type === "RUNTIME_OBSERVATION") {
    const identity = runtimeObservationIdentity(runtimePayloadOf(payload));
    return identity ? `runtime-observation:${identity}` : "";
  }
  if (["STATUS", "ANSWER", "RESULT", "COMPLETE", "ERROR", "RUNTIME_FAILED", "RUNTIME_CANCELLED"].includes(type)) {
    return "task-runtime-state";
  }
  if (["NEEDS_CONFIRMATION", "RUNTIME_CONFIRMATION"].includes(type)) {
    return "runtime-confirmation";
  }
  return "";
}

function eventBlocksParent(event = {}, payload = {}) {
  const type = normalizeEventType(event);
  if (["TOOL_CALL", "TOOL_RESULT", "STATUS", "ANSWER", "RESULT", "COMPLETE", "ERROR", "RUNTIME_FAILED",
    "RUNTIME_CANCELLED", "NEEDS_CONFIRMATION", "RUNTIME_CONFIRMATION"].includes(type)) {
    return true;
  }
  if (type !== "RUNTIME_OBSERVATION") {
    return false;
  }
  const metadata = runtimePayloadOf(payload).metadata || {};
  const eventKind = String(metadata.eventKind || "").toUpperCase();
  const metadataType = String(metadata.type || "").toUpperCase();
  return ["MODEL_INFERENCE", "DAG_REPAIR", "ANALYSIS_GRAPH"].includes(eventKind)
    || metadataType === "BUSINESS_ANALYSIS_PROGRESS"
    || metadataType.startsWith("UNIFIED_QUESTION_ANALYSIS_");
}

function agentEventToExecutionStep(event = {}) {
  if (!event) {
    return null;
  }
  const payload = parseJsonPayload(event.payload);
  const type = normalizeEventType(event);
  const status = normalizeEventStatus(event);
  const toolName = event.toolName || payload.toolName || "";
  const displayToolName = payload.displayName || payload.serviceName || toolName;
  const stepId = eventStepId(event, payload);
  const base = {
    businessProgress: businessEventPresentation(event),
    id: stepId,
    type,
    toolName,
    stateKey: eventStateKey(event, payload),
    blocksParent: eventBlocksParent(event, payload),
    timestamp: event.createTime || Date.now(),
    order: eventOrderValue(event),
    phaseOrder: eventOrderValue(event),
    latencyMs: event.latencyMs
  };

  if (type === 'MODEL_PROGRESS' && ['REQUEST_SENT', 'GENERATING', 'PUBLIC_SUMMARY', 'NATIVE_PREPARING',
    'NATIVE_TOOL', 'NATIVE_WRITING', 'NATIVE_DELIVERY'].includes(payload.phase)) {
    return {...base, title: '模型输出', status: 'active', modelProgress: {
      phase: payload.phase,
      text: payload.phase === 'PUBLIC_SUMMARY' && typeof payload.text === 'string' ? payload.text.slice(0, 8192) : ''
    }};
  }

  if (type === 'STAGE_OUTPUT' || type === 'STAGE_REVIEW') {
    return {...base, title: '', status: 'done', stageReview: {
      stage: payload.stage, section: payload.section, index: payload.index, text: payload.text,
      ...(payload.queryResult ? {queryResult: payload.queryResult} : {}),
      ...(payload.interaction ? {interaction: payload.interaction} : {}),
      state: payload.state, attemptId: event.attemptId || event.runId
    }};
  }

  if (type === "QUESTION") {
    return {
      ...base,
      title: "\u63a5\u6536\u95ee\u9898",
      detail: "\u5df2\u5efa\u7acb\u672c\u6b21\u4f1a\u8bdd\u4efb\u52a1",
      status: "done"
    };
  }
  if (type === "PLAN") {
    return {
      ...base,
      title: "\u751f\u6210\u6267\u884c\u8ba1\u5212",
      detail: compactText([payload.action, displayToolName].filter(Boolean).join(" - "), 72),
      status: "done"
    };
  }
  if (type === "RUNTIME_STEP") {
    const runtimePayload = runtimePayloadOf(payload);
    const runtimeToolName = runtimeToolNameOf(runtimePayload);
    if (isFinalAnswerRuntimeStep(runtimePayload)) {
      return {
        ...base,
        title: "\u751f\u6210\u56de\u7b54",
        detail: compactText([
          runtimePayload.action,
          runtimePayload.reason || "\u6b63\u5728\u7ec4\u7ec7\u6700\u7ec8\u7ed3\u8bba"
        ].filter(Boolean).join(" - "), 96),
        status: "active"
      };
    }
    return {
      ...base,
      title: runtimeToolName ? "\u8c03\u7528\u5de5\u5177" : "\u751f\u6210\u6267\u884c\u8ba1\u5212",
      toolName: runtimeToolName,
      detail: compactText([
        runtimePayload.action,
        runtimeToolName,
        runtimePayload.reason
      ].filter(Boolean).join(" - "), 96),
      status: "active"
    };
  }
  if (type === "RUNTIME_OBSERVATION") {
    const runtimePayload = runtimePayloadOf(payload);
    const source = runtimeToolNameOf(runtimePayload);
    const presentation = runtimeObservationPresentation(runtimePayload);
    return {
      ...base,
      openCodeActivity: openCodeReceipt(event),
      title: presentation?.title || (source ? "\u5de5\u5177\u8fd4\u56de\u7ed3\u679c" : "\u5206\u6790\u4e2d"),
      toolName: presentation?.toolName || source,
      detail: compactText([
        presentation ? "" : source,
        runtimePayload.contentPreview
      ].filter(Boolean).join(" - "), 120),
      status: presentation?.status || "done"
    };
  }
  if (type === "RUNTIME_STARTED") {
    return {
      ...base,
      title: "\u540e\u7aef\u6267\u884c\u4e2d",
      detail: compactText(payload.message || "\u5df2\u8fdb\u5165\u7075\u52a8\u667a\u7b56", 72),
      status: "done"
    };
  }
  if (type === "RUNTIME_FAILED" || type === "RUNTIME_CANCELLED") {
    return {
      ...base,
      title: type === "RUNTIME_CANCELLED" ? "\u8fd0\u884c\u5df2\u53d6\u6d88" : "\u8fd0\u884c\u5931\u8d25",
      detail: type === "RUNTIME_CANCELLED" ? "当前任务已取消。" : TASK_FAILURE_NOTICE,
      status: type === "RUNTIME_CANCELLED" ? "cancelled" : "error"
    };
  }
  if (type === "RUNTIME_CONFIRMATION") {
    return {
      ...base,
      title: "\u7b49\u5f85\u6743\u9650\u786e\u8ba4",
      detail: compactText(payload.message || "", 96),
      status: "active"
    };
  }
  if (type === "THINK") {
    return {
      ...base,
      title: "\u5206\u6790\u4e2d",
      detail: compactText(payload.action || "\u6b63\u5728\u6574\u7406\u53ef\u6267\u884c\u7684\u4e0b\u4e00\u6b65", 72),
      status: "active"
    };
  }
  if (type === "TOOL_CALL") {
    return {
      ...base,
      title: "\u8c03\u7528\u5de5\u5177",
      detail: compactText(displayToolName || "\u540e\u7aef\u5de5\u5177", 72),
      status: "active"
    };
  }
  if (type === "TOOL_RESULT") {
    const success = payload.success !== false && status !== "FAILED";
    const duration = payload.durationMs || event.latencyMs;
    return {
      ...base,
      title: success ? "\u5de5\u5177\u8fd4\u56de\u7ed3\u679c" : "\u5de5\u5177\u6267\u884c\u5931\u8d25",
      detail: compactText([
        displayToolName,
        duration ? `${duration}ms` : "",
        success ? "" : (payload.errorMessage || event.errorCode || "")
      ].filter(Boolean).join(" - "), 96),
      status: success ? "done" : "error"
    };
  }
  if (type === "ANSWER") {
    return {
      ...base,
      title: "\u751f\u6210\u56de\u7b54",
      detail: "\u5df2\u7ec4\u7ec7\u6700\u7ec8\u7ed3\u8bba",
      status: "done"
    };
  }
  if (type === "RESULT") {
    return {
      ...base,
      title: statusTitle(status),
      detail: compactText(payload.executionResult?.message || payload.message || "", 96),
      status: deliveryTone(status) || "partial"
    };
  }
  if (type === "RUNTIME_SUBMITTED") {
    return {
      ...base,
      title: "Runtime \u4efb\u52a1\u5df2\u63d0\u4ea4",
      detail: compactText(payload.message || "", 96),
      status: "done"
    };
  }
  if (type === "RUNTIME_COMPLETED" || type === "COMPLETE") {
    return {
      ...base,
      title: type === "RUNTIME_COMPLETED" ? "Runtime \u6267\u884c\u5b8c\u6210" : "\u4efb\u52a1\u4e8b\u4ef6\u6d41\u5b8c\u6210",
      detail: status === "FAILED" ? TASK_FAILURE_NOTICE : compactText(payload.message || "", 96),
      status: deliveryTone(status) || "done"
    };
  }
  if (type === "ERROR") {
    return {
      ...base,
      title: "\u6267\u884c\u5931\u8d25",
      detail: TASK_FAILURE_NOTICE,
      status: "error"
    };
  }
  if (type === "STATUS") {
    return {
      ...base,
      title: statusTitle(status),
      detail: status === "FAILED" ? TASK_FAILURE_NOTICE : compactText(payload.message || displayToolName || "", 96),
      status: deliveryTone(status) || "active"
    };
  }
  if (type === "HEARTBEAT") {
    const detail = status === "WAIT_MODEL"
      ? "模型正在生成可执行计划，返回后将立即展示后续步骤"
      : status === "WAIT_TOOL"
        ? "工具仍在执行，结果返回后将自动继续"
        : "任务连接正常，新的执行事件将实时显示";
    return {
      ...base,
      title: statusTitle(status),
      detail,
      status: "active"
    };
  }
  if (type === "NEEDS_CONFIRMATION") {
    return {
      ...base,
      title: "\u7b49\u5f85\u6743\u9650\u786e\u8ba4",
      detail: compactText(displayToolName || payload.message || "", 96),
      status: "active"
    };
  }
  return {
    ...base,
    title: type || "\u540e\u7aef\u4e8b\u4ef6",
    detail: compactText(payload.message || payload.action || displayToolName || "", 120),
    status: ["FAILED", "ERROR"].includes(status) ? "error" : "done"
  };
}

function mergeStepState(previous = {}, next = {}) {
  const previousStatus = String(previous.status || "").toLowerCase();
  const nextStatus = String(next.status || "").toLowerCase();
  const terminalStatuses = new Set(["done", "error", "cancelled"]);
  const openStatuses = new Set(["active", "running", "repairing", "pending"]);
  const previousOrder = Number(previous.order || 0);
  const nextOrder = Number(next.order || 0);
  if (previousOrder > 0 && nextOrder > 0 && nextOrder <= previousOrder) {
    return previous;
  }
  const guardedStatus = terminalStatuses.has(previousStatus) && openStatuses.has(nextStatus)
    ? previous.status
    : next.status || previous.status || "pending";
  return {
    ...previous,
    ...next,
    title: next.title || previous.title || "\u6267\u884c\u6b65\u9aa4",
    detail: next.detail || previous.detail || "",
    status: guardedStatus,
    timestamp: next.timestamp || previous.timestamp || Date.now(),
    order: next.order || previous.order || 0,
    phaseOrder: next.phaseOrder || previous.phaseOrder || 999,
    latencyMs: next.latencyMs ?? previous.latencyMs
  };
}

function closeOpenExecutionSteps(steps = [], terminalStatus = "completed") {
  const openStatuses = new Set([
    "active", "pending", "running", "repairing", "streaming",
    "processing", "executing", "finalizing", "wait", "waiting"
  ]);
  const normalizedTerminal = String(terminalStatus || "completed").toLowerCase();
  const closedStatus = ["cancelled", "killed", "rejected"].includes(normalizedTerminal)
    ? "cancelled"
    : normalizedTerminal === "failed" ? "error" : "done";
  return (Array.isArray(steps) ? steps : []).map((step) => ({
    ...step,
    status: openStatuses.has(String(step?.status || "").toLowerCase()) ? closedStatus : step.status,
    children: Array.isArray(step?.children)
      ? closeOpenExecutionSteps(step.children, normalizedTerminal)
      : step?.children
  }));
}

function terminalUiStatus(event = {}) {
  const status = String(event?.status || "").toLowerCase();
  const type = String(event?.type || "").toUpperCase();
  if (["success", "succeeded", "completed"].includes(status)) return "completed";
  if (["cancelled", "killed", "rejected", "timeout_cancelled"].includes(status)
      || type === "RUNTIME_CANCELLED") return "cancelled";
  if (["failed", "dlq", "time_budget_exhausted", "model_budget_exhausted"].includes(status)) return "failed";
  if (["partial", "partial_success", "input_required"].includes(status)) return "partial";
  if (["empty", "no_presentable_result"].includes(status)) return "empty";
  if (status === "wait_confirmation" || type === "NEEDS_CONFIRMATION") return "waiting";
  if (["ERROR", "RUNTIME_FAILED"].includes(type)) return "failed";
  if (type === "RESULT") return "partial";
  return "completed";
}

export function finalizeExecutionUi(message = {}, terminalStatus = "completed") {
  const status = String(terminalStatus || "completed").toLowerCase();
  return {
    ...message,
    streaming: false,
    status,
    executionTerminal: true,
    steps: closeOpenExecutionSteps(message.steps, status)
  };
}

function initialExecutionSteps(agentName = "") {
  return [
    normalizeExecutionStep({
      id: "submitted",
      title: "\u63d0\u4ea4\u4efb\u52a1",
      detail: agentName ? `Agent: ${agentName}` : "\u5df2\u8fdb\u5165\u540e\u7aef\u6267\u884c\u961f\u5217",
      status: "done",
      timestamp: Date.now()
    }),
    normalizeExecutionStep({
      id: "waiting-events",
      title: "\u83b7\u53d6\u6267\u884c\u6b65\u9aa4",
      detail: "\u6b63\u5728\u540c\u6b65\u540e\u7aef\u8fd0\u884c\u8f68\u8ff9",
      status: "active",
      timestamp: Date.now()
    })
  ];
}

export function mergeExecutionSteps(previousSteps = [], events = [], snapshot = null) {
  const previousSequence = previousSteps.reduce(
    (maximum, step) => Math.max(maximum, Number(step?.order || 0)), 0);
  const acceptedEvents = events.filter((event) => {
    const sequence = Number(event?.sequence || 0);
    return sequence <= 0 || sequence > previousSequence;
  });
  const eventSteps = acceptedEvents
    .filter(Boolean)
    .sort((left, right) => eventOrderValue(left) - eventOrderValue(right))
    .map((event) => agentEventToExecutionStep(event))
    .filter(Boolean);
  if (!eventSteps.length) {
    return previousSteps.length ? previousSteps : initialExecutionSteps();
  }
  const byId = new Map();
  previousSteps
    .filter((step) => !["submitted", "waiting-events"].includes(String(step?.id || "")))
    .forEach((step, index) => {
      const normalized = normalizeExecutionStep(step, index);
      byId.set(normalized.id, normalized);
    });
  eventSteps.forEach((step, index) => {
    const normalized = normalizeExecutionStep(step, index);
    byId.set(normalized.id, mergeStepState(byId.get(normalized.id), normalized));
  });
  const steps = [...byId.values()]
    .sort((left, right) => stepPhaseOrder(left) - stepPhaseOrder(right));
  const latestByStateKey = new Map();
  steps.forEach((step, index) => {
    if (step.blocksParent && step.stateKey) {
      latestByStateKey.set(step.stateKey, index);
    }
  });
  // While execution remains active, only a newer event from the same backend state chain closes
  // a blocking child. The authoritative parent terminal state is applied to every open row below.
  const merged = steps.map((step, index) => {
    const isOpen = ["active", "running", "repairing", "pending"]
      .includes(String(step.status || "").toLowerCase());
    // THINK, heartbeat and runtime phase events are point-in-time progress markers
    // without a paired completion event. Once later backend progress exists, they
    // cannot still be the currently running phase.
    if (!step.blocksParent && index < steps.length - 1 && isOpen) {
      return { ...step, status: "done" };
    }
    if (!step.blocksParent || !step.stateKey || latestByStateKey.get(step.stateKey) === index) {
      return step;
    }
    return isOpen ? { ...step, status: "done" } : step;
  });
  const terminalEvent = snapshot == null ? terminalEventFromEvents(acceptedEvents)
    : terminalEventForSnapshot(acceptedEvents, snapshot);
  return terminalEvent
    ? closeOpenExecutionSteps(merged, terminalUiStatus(terminalEvent))
    : merged;
}

function normalizeResponsePayload(response = {}) {
  const payload = response?.data && typeof response.data === "object" ? response.data : response;
  const runtimePayload = firstObject(
    payload?.payload,
    payload?.metadata?.payload,
    payload?.executionResult,
    payload?.metadata?.executionResult
  );
  const directUiResponse = /^ui_response(?:_|$)/i.test(String(payload?.contractVersion || ""))
    ? payload
    : null;
  const directRuntimeUiResponse = /^ui_response(?:_|$)/i.test(String(runtimePayload?.contractVersion || ""))
    ? runtimePayload
    : null;
  const baseUiResponse = firstObject(
    payload?.uiResponse,
    runtimePayload?.uiResponse,
    payload?.metadata?.uiResponse,
    payload?.executionResult?.uiResponse,
    payload?.metadata?.executionResult?.uiResponse,
    runtimePayload?.executionResult?.uiResponse,
    directUiResponse,
    directRuntimeUiResponse
  );
  const report = firstObject(baseUiResponse?.visualReport, payload?.metadata?.visualReport,
    payload?.metadata?.agent?.visualReport, runtimePayload?.metadata?.visualReport,
    runtimePayload?.metadata?.agent?.visualReport);
  const uiResponse = report?.schemaVersion === 'python_visual_report.v1'
    ? { ...(baseUiResponse || {}), visualReport: report } : baseUiResponse;
  const visualizationSpec = firstVisualizationSpec(
    uiResponse?.visualizationSpec,
    uiResponse?.dataVisualization,
    payload?.visualizationSpec,
    payload?.dataVisualization,
    runtimePayload?.visualizationSpec,
    runtimePayload?.dataVisualization,
    payload?.metadata?.visualizationSpec,
    runtimePayload?.metadata?.visualizationSpec
  );
  return {
    ...payload,
    answer: uiResponse?.answer || payload?.answer || runtimePayload?.answer || runtimePayload?.message || "",
    confidence: uiResponse?.confidence ?? payload?.confidence ?? runtimePayload?.confidence ?? null,
    evidenceSummary: uiResponse?.evidenceSummary || payload?.evidenceSummary || runtimePayload?.evidenceSummary || "",
    evidencePremises: firstArray(
      uiResponse?.evidencePremises,
      payload?.evidencePremises,
      runtimePayload?.evidencePremises,
      payload?.metadata?.evidencePremises,
      runtimePayload?.metadata?.evidencePremises
    ),
    citations: firstArray(
      uiResponse?.citations,
      payload?.citations,
      runtimePayload?.citations,
      payload?.references,
      runtimePayload?.references
    ),
    uiResponse,
    debug: firstObject(payload?.debug, runtimePayload?.debug, payload?.metadata?.debug, payload?.executionResult?.debug),
    knowledgeContext: firstObject(
      payload?.metadata?.domainKnowledgeContext,
      runtimePayload?.metadata?.domainKnowledgeContext,
      payload?.domainKnowledgeContext,
      runtimePayload?.domainKnowledgeContext
    ),
    visualizationSpec,
    sources: firstNonEmptyArray(
      payload?.sources,
      runtimePayload?.sources,
      payload?.references,
      runtimePayload?.references,
      uiResponse?.citations,
      payload?.citations,
      runtimePayload?.citations,
      payload?.metadata?.sources,
      runtimePayload?.metadata?.sources
    ),
    toolTraces: firstArray(
      payload?.toolTraces,
      runtimePayload?.toolTraces,
      payload?.traces,
      runtimePayload?.traces,
      payload?.tool_traces,
      runtimePayload?.tool_traces,
      payload?.metadata?.toolTraces,
      payload?.metadata?.traces,
      payload?.metadata?.agent?.toolTraces,
      payload?.metadata?.agent?.traces,
      runtimePayload?.metadata?.toolTraces,
      runtimePayload?.metadata?.agent?.toolTraces
    )
  };
}

function submitAgentTask(payload) {
  return apiRequest("/agent/tasks", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

function pollAgentTaskResult(taskId, timeoutMs = AGENT_TASK_POLL_TIMEOUT_MS, tenantId = "") {
  const params = new URLSearchParams();
  params.set("timeoutMs", String(timeoutMs));
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/result?${params.toString()}`);
}

function fetchAgentTaskSnapshot(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) params.set("tenantId", tenantId);
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}${query ? `?${query}` : ""}`);
}

function taskExecutionSnapshot(task = {}) {
  return Object.fromEntries(['attemptId','attemptNumber','status','canonicalState','createTime','updateTime','finishedAt','lastEventSequence']
    .map(key=>[key,task[key]??null]));
}

const TASK_FAILURE_NOTICE = "本次任务未能完成，请稍后再试。";

function visibleTaskText(value) {
  if (typeof value !== "string" || !value.trim()) return "";
  const text = value.split(/本次执行失败，(?:但失败信息已被捕获并返回|运行时已记录失败信息)/)[0];
  if (/^\s*(?:失败类型[：:]|失败原因[：:]|(?:[\w$.]+)?Exception\b|Native Worker stopped|OpenCode failed|compaction\.failed|Agent (?:is configured for|(?:task|run) failed)|object read failed)/i.test(text)) return "";
  return text.trimEnd();
}

// A terminal event may omit results already published during analysis.
function retainTaskResults(message, response, status, fallback = "") {
  const failed = status === "failed";
  const stopped = status === "cancelled";
  const clean = value => stopped ? withoutStopNotice(visibleTaskText(value)) : failed ? visibleTaskText(value) : value;
  const published = clean(message.content) || clean(message.uiResponse?.answer);
  const answer = clean(response.uiResponse?.answer || response.answer);
  const notice = stopped ? "当前任务已取消。" : failed ? TASK_FAILURE_NOTICE : "";
  message.content = (failed || stopped ? published || answer : answer || published) || fallback || notice;
  if (message.uiResponse || response.uiResponse) {
    const ui = { ...message.uiResponse };
    for (const [key, value] of Object.entries(response.uiResponse || {})) {
      if (value == null || value === "" || (Array.isArray(value) && !value.length)
          || (key === "visualization" && value.type === "none")) continue;
      ui[key] = value;
    }
    ui.answer = message.content;
    if (failed) ui.status = "FAILED";
    if (stopped) ui.status = "CANCELLED";
    message.uiResponse = ui;
  }
  if (response.sources?.length) message.sources = response.sources;
  if (response.toolTraces?.length) message.traces = response.toolTraces;
  if (response.evidencePremises?.length) message.evidencePremises = response.evidencePremises;
  if (response.visualizationSpec && response.visualizationSpec.type !== "none") message.visualizationSpec = response.visualizationSpec;
  if (response.knowledgeContext) message.knowledgeContext = response.knowledgeContext;
}

function restorePublishedAnswer(message, event, snapshot) {
  const recoveredStatus = terminalUiStatus(event || {status: snapshot.status || snapshot.canonicalState});
  const replaceStaleContent = recoveredStatus !== message.status;
  if (recoveredStatus !== "failed" && recoveredStatus !== "cancelled" && !replaceStaleContent && String(message.content || "").trim() && message.uiResponse) return;
  const response = normalizeResponsePayload(parseJsonPayload(event?.payload));
  if (recoveredStatus === "cancelled") {
    retainTaskResults(message, response, recoveredStatus);
    return;
  }
  if (recoveredStatus === "failed" || recoveredStatus === "partial") {
    retainTaskResults(message, response, recoveredStatus, visibleTaskText(snapshot.answerSummary));
    return;
  }
  const answer = [response.answer, snapshot.answerSummary, message.uiResponse?.answer]
    .find(value => typeof value === "string" && value.trim());
  if (answer && (replaceStaleContent || !String(message.content || "").trim())) message.content = answer;
  if (replaceStaleContent && response.uiResponse) message.uiResponse = response.uiResponse;
  else message.uiResponse ??= response.uiResponse;
  if (response.sources.length) message.sources = response.sources;
  if (response.evidencePremises.length) message.evidencePremises = response.evidencePremises;
  if (response.visualizationSpec) message.visualizationSpec = response.visualizationSpec;
}

function applyTaskSnapshot(message, task, runContext) {
  const previous = message.executionSnapshot;
  if (task.attemptNumber && previous?.attemptNumber > task.attemptNumber) return;
  if (previous?.attemptId && task.attemptId && previous.attemptId !== task.attemptId) {
    message.stageReviewSubmitting = "";
    message.stageReviewError = "";
    message.interactionSubmitting = false;
    message.interactionError = "";
    message.executionTerminal = false;
  }
  message.executionSnapshot = taskExecutionSnapshot(task);
  if (task.parentAttemptId && task.question) {
    message.taskTitle = task.question;
    if (runContext) runContext.question = task.question;
  }
}

function cancelAgentTask(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/cancel${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

function killRuntimeTask(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/tasks/${encodeURIComponent(taskId)}/kill${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export default {
  name: "ChatAssistantView",
  components: {
    ChatMessageList,
    PromptComposer,
    Trash2
  },
  props: {
    workspaceContext: { type: Object, default: null },
    preferredAgentId: { type: String, default: '' },
    slashSkillPicker: { type: Boolean, default: false },
    businessMode: { type: Boolean, default: false },
    selectedConversation: {
      type: Object,
      default: null
    },
    userId: {
      type: String,
      default: "mx_48991534"
    },
    tenantId: {
      type: String,
      default: ""
    },
    pendingDraft: {
      type: Object,
      default: null
    }
  },
  emits: ["conversation-active", "history-saved", "pick-skill"],
  data() {
    return {
      question: "",
      collaborationMode: "SMART",
      stageCorrectionMessageId: "",
      loading: false,
      composerAttachments: [],
      preparingComposer: false,
      composerGeneration: 0,
      errorMessage: "",
      historyId: "",
      conversationId: "",
      conversationStatus: "completed",
      messages: [],
      deleteMessageCandidate: null,
      deleteMessagePending: false,
      analysisTree: emptyAnalysisTree(),
      lastResponse: { ...EMPTY_RESPONSE },
      suggestions: [],
      agents: [],
      defaultModelName: "",
      codingModelOptions: [],
      appliedDraftId: "",
      agentsLoading: false,
      selectedAgentId: "",
      activeRunId: "",
      runningContexts: {},
      stoppingTaskIds: [],
      restoredRunning: false,
      uploadDialogOpen: false,
      uploadingDocument: false,
      documentUploadController: null,
      documentUploadRequestId: "",
      uploadError: "",
      uploadNotice: "",
      uploadCategories: [],
      uploadCategoriesLoading: false,
      imageDialogOpen: false,
      uploadingImage: false,
      imageUploadError: "",
      imageForm: defaultImageForm(),
      pendingImageAnalysis: null,
      contextImageAnalyses: [],
      pendingMcpConfirmation: null,
      pendingMcpRequest: null,
      pendingMcpTaskId: "",
      pendingMcpExpiredAt: "",
      confirmationNow: Date.now(),
      confirmationTimerId: null,
      stopAgentTaskCancelledListener: null,
      confirmationRemember: "",
      uploadForm: defaultUploadForm(),
      imageModeOptions: [
        { value: "auto", label: "自动识别" },
        { value: "screenshot", label: "截图理解" },
        { value: "document", label: "表格/文档图片" },
        { value: "chart", label: "图表分析" }
      ],
      documentTypeOptions: [
        { value: "auto", label: "自动识别" },
        { value: "pdf", label: "PDF" },
        { value: "word", label: "Word" },
        { value: "excel", label: "Excel" },
        { value: "markdown", label: "Markdown" },
        { value: "sql", label: "SQL" },
        { value: "text", label: "文本" }
      ]
    };
  },
  computed: {
    userFacingErrorMessage() { return userFacingTaskError(this.errorMessage); },
    historyDetailsLoading() {
      return this.selectedConversation?.detailsLoading === true;
    },
    historyDetailError() {
      return this.selectedConversation?.detailLoadError || "";
    },
    hasConversation() {
      return this.messages.length > 0 || this.loading;
    },
    chatIdeaContext(){
      const last=this.messages.at(-1);
      return {conversationId:this.conversationId,generation:this.composerGeneration,messageCount:this.messages.length,lastMessage:last?.id,lastContent:last?.content};
    },
    statusNotice() {
      if (!this.hasConversation || this.loading) {
        return "";
      }
      if (isRunningStatus(this.conversationStatus)) {
        return "";
      }
      if (this.conversationStatus === "failed") {
        return "该历史会话上次请求失败，可继续输入或重新提问。";
      }
      return "";
    },
    selectedAgent() {
      return this.agents.find((agent) => agent.id === this.selectedAgentId) || null;
    },
    heroGreeting() {
      return this.selectedAgent?.firstUseGreeting || `下午好，${this.userId}`;
    },
    heroDescription() {
      if (this.selectedAgent) {
        return `${this.selectedAgent.name}已就绪，可基于配置的业务场景开展分析。`;
      }
      return "AI文档助手已就绪，可基于文档内容进行检索、分析并提供建议。";
    },
    heroQuickQuestions() {
      return Array.isArray(this.selectedAgent?.quickQuestions)
        ? this.selectedAgent.quickQuestions.filter(Boolean).slice(0, 6)
        : [];
    },
    agentResponsibilities() {
      if (!this.selectedAgent) {
        return [];
      }
      const scenarios = Array.isArray(this.selectedAgent.usageScenarios) ? this.selectedAgent.usageScenarios : [];
      const tags = Array.isArray(this.selectedAgent.skillTags) ? this.selectedAgent.skillTags : [];
      return [...scenarios, ...tags].filter(Boolean).slice(0, 3);
    },
    heroTitle() {
      if (this.selectedAgent) {
        return compactText(this.selectedAgent.name || "Agent", 32);
      }
      return compactText(this.heroGreeting, 32);
    },
    heroIntro() {
      if (this.selectedAgent) {
        return compactText(this.selectedAgent.firstUseGreeting || this.heroDescription, 108);
      }
      return compactText(this.heroDescription, 108);
    },
    heroDemoPrompt() {
      const quickQuestion = this.heroQuickQuestions[0];
      const scenario = Array.isArray(this.selectedAgent?.usageScenarios)
        ? this.selectedAgent.usageScenarios.find(Boolean)
        : "";
      return compactText(
        quickQuestion || scenario || `请${this.heroTitle}协助分析当前业务问题`,
        38
      );
    },
    heroCoreName() {
      return compactText(this.selectedAgent?.name || "业务助手", 8);
    },
    heroDemoCapabilities() {
      const configured = this.agentResponsibilities
        .filter(Boolean)
        .map((item) => compactText(item, 12));
      const fallbacks = ["理解业务目标", "调用授权能力", "校验证据链路", "交付可用结果"];
      return [...configured, ...fallbacks]
        .filter((item, index, values) => values.indexOf(item) === index)
        .slice(0, 4);
    },
    heroDemoSteps() {
      const capabilities = this.heroDemoCapabilities;
      return [
        "识别目标与约束",
        capabilities[0] || "组织业务上下文",
        capabilities[1] || "执行授权能力",
        "校验并生成结论"
      ];
    },
    displayAgentResponsibilities() {
      return this.agentResponsibilities
        .filter(Boolean)
        .slice(0, 4)
        .map((item) => compactText(item, 14));
    },
    activeSuggestions() {
      return this.heroQuickQuestions.length ? this.heroQuickQuestions : this.suggestions;
    },
    composerBusy() {
      return this.loading || this.preparingComposer || this.composerAttachments.some(file => file.state === 'uploading')
        || isRunningStatus(this.conversationStatus) || isRunningStatus(this.activeRunContext?.status)
        || this.stopPending;
    },
    activeTaskId() {
      return this.activeRunContext?.taskId || this.pendingMcpTaskId || this.pendingMcpRequest?.taskId || "";
    },
    stopPending() {
      return this.stoppingTaskIds.includes(this.activeTaskId);
    },
    composerBusyLabel() {
      if (this.stopPending) return "正在停止任务";
      if (this.resultPresentationActive) return "正在整理结果";
      if (this.composerAttachments.some(file => file.state === "uploading")) return "正在上传附件";
      if (this.preparingComposer) return "正在准备任务";
      return this.activeTaskId ? "正在更新任务状态" : "正在连接任务";
    },
    activeRunContext() {
      return this.runningContexts[this.historyId] || null;
    },
    resultPresentationActive() {
      const currentMessages = this.activeRunContext?.messages || this.messages;
      const latestAssistantMessage = [...(currentMessages || [])]
        .reverse()
        .find((message) => message?.role === "assistant");
      return String(latestAssistantMessage?.status || "").toLowerCase() === "finalizing";
    },
    canKillActiveRun() {
      return !!this.activeTaskId && !this.stopPending && !this.resultPresentationActive
        && (isRunningStatus(this.activeRunContext?.status) || !!this.pendingMcpTaskId || !!this.pendingMcpRequest?.taskId);
    },
    pendingMcpRemainingMs() {
      if (!this.pendingMcpExpiredAt) {
        return 0;
      }
      return Math.max(0, new Date(this.pendingMcpExpiredAt).getTime() - this.confirmationNow);
    },
    pendingMcpCountdownText() {
      const totalSeconds = Math.ceil(this.pendingMcpRemainingMs / 1000);
      const minutes = Math.floor(totalSeconds / 60);
      const seconds = totalSeconds % 60;
      return `${minutes}:${String(seconds).padStart(2, "0")}`;
    },
    uploadCategoryOptions() {
      return this.uploadCategories.filter((category) =>
        category?.name && category.name !== "all" && category.name !== "uncategorized"
      );
    }
  },
  mounted() {
    const draft = this.slashSkillPicker ? null : readWorkspaceDraft("chatchat.composerDraft.v1", this.workspaceContext);
    if (!this.question && typeof draft?.question === "string") this.question = draft.question.slice(0, 200000);
    this.loadAgents();
    this.stopAgentTaskCancelledListener = onAgentTaskCancelled(this.handleAgentTaskCancelled);
  },
  beforeUnmount() {
    if (this.stopAgentTaskCancelledListener) {
      this.stopAgentTaskCancelledListener();
      this.stopAgentTaskCancelledListener = null;
    }
    this.clearConfirmationTimer();
    Object.values(this.runningContexts).forEach((context) => {
      context?.taskEventStreamController?.abort();
    });
  },
  watch: {
    composerBusy(busy) {
      if (!busy) this.focusStageCorrection();
    },
    question(value) {
      if (this.slashSkillPicker && value === "/") {
        this.question = "";
        this.$emit("pick-skill");
        return;
      }
      if (!this.slashSkillPicker) saveWorkspaceDraft("chatchat.composerDraft.v1", this.workspaceContext, { question: String(value || "").slice(0, 200000) });
    },
    selectedConversation: {
      immediate: true,
      handler(conversation) {
        if (conversation && !conversation.detailsLoading && !conversation.detailLoadError) {
          this.restoreConversation(conversation);
        }
      }
    },
    pendingDraft: {
      immediate: true,
      handler(draft) {
        this.applyPendingDraft(draft);
      }
    }
  },
  methods: {
    selectFollowUp(question) {
      if (this.composerBusy) return;
      const draft = this.question.trimEnd();
      if (!draft.endsWith(question)) this.question = draft ? draft + '\n' + question : question;
      this.$nextTick(() => this.$refs.promptComposer?.focusComposer?.());
    },
    async suggestChatIdeas({draft,agentId,signal,onActivity}){
      if(this.composerAttachments.some(file=>file.state!=='ready'))throw new Error('请先完成附件上传，或移除失败的附件。');
      return requestWithNativeActivity('/interactions/ideas',
        {draft,agentId:agentId||undefined,conversationId:this.conversationId||undefined,fileIds:this.composerAttachments.map(file=>file.asset.id)},
        {workspaceContext:this.workspaceContext,signal,onActivity});
    },
    async uploadComposerAttachment(item) {
      item.state='uploading';item.error='';
      try {
        const body=new FormData();body.append('file',item.file);
        item.asset=await apiRequest('/interactions/user-assets',{method:'POST',body,workspaceContext:item.workspaceContext});
        item.state='ready';
      } catch(error){item.state='failed';item.error=error.message||'上传失败，原文件仍保留，可重试。';}
    },
    async handleComposerFiles(files) {
      if(this.loading)return false;
      try {
        validateChatFiles(files,this.composerAttachments.map(item=>item.file));
        const items=files.map(file=>({clientId:uid(),name:file.name,file,state:'uploading',asset:null,error:'',workspaceContext:this.workspaceContext?{...this.workspaceContext}:null}));
        this.composerAttachments.push(...items);
        const activeItems=this.composerAttachments.filter(item=>items.some(added=>added.clientId===item.clientId));
        for(const item of activeItems)await this.uploadComposerAttachment(item);
        return activeItems;
      }catch(error){this.errorMessage=error.message;return false;}
    },
    async retryComposerFile(id){const item=this.composerAttachments.find(file=>file.clientId===id);if(item&&!this.loading&&item.state==='failed')await this.uploadComposerAttachment(item);},
    removeComposerFile(id){if(!this.loading)this.composerAttachments=this.composerAttachments.filter(file=>file.clientId!==id);},
    async prepareComposerSubmission(raw) {
      let query=raw.trim();
      if(exceedsChatTextLimit(raw)) {
        let item=this.composerAttachments.find(file=>file.originalText===raw);
        if(!item){const items=await this.handleComposerFiles([chatTextFile(raw)]);if(!items)throw new Error(this.errorMessage);item=items[0];item.originalText=raw;}
        query=CHAT_FILE_ANALYSIS_OBJECTIVE;
      }
      if(this.composerAttachments.some(file=>file.state!=='ready'))throw new Error('请先重试或移除上传失败的附件，完整资料尚未保存。');
      const files=[...new Map(this.composerAttachments.map(file=>[file.asset.id,file])).values()];
      const images=[],documentIds=[];
      for(const item of files){
        if(item.asset.contentType.startsWith('image/')) {
          const analysis=await apiRequest(`/interactions/user-assets/${item.asset.id}/image-analysis`,{method:'POST',
            workspaceContext:item.workspaceContext,body:JSON.stringify({question:(query||'请识别并分析这张图片。').slice(0,2000),modelName:this.selectedAgent?.modelName||this.defaultModelName||undefined})});
          images.push({asset:item.asset,analysis});
        }else documentIds.push(item.asset.id);
      }
      if(images.length){
        const content=images.map(({asset,analysis})=>`# 图片解析（模型输出，需核对原图）\n来源文件 ID：${asset.id}\nSHA-256：${asset.sha256}\n解析来源：${analysis.analysisSource||'unknown'}\n置信度：${analysis.confidence??'unknown'}\n\n${analysis.summary||''}\n\n${analysis.extractedText||''}`).join('\n\n');
        const body=new FormData();body.append('file',new File([content],`图片解析-${Date.now()}.md`,{type:'text/markdown'}));
        const derived=await apiRequest('/interactions/user-assets',{method:'POST',body,workspaceContext:this.workspaceContext});
        documentIds.push(derived.id);
      }
      return {query:query||'请分析所附文件，说明主要内容、发现和需要进一步验证的问题。',files,documentIds,imageAnalyses:[]};
    },
    effectiveTenantId() {
      return this.tenantId || this.userId;
    },
    applyPendingDraft(draft) {
      if (!draft || draft.id === this.appliedDraftId) {
        return;
      }
      this.appliedDraftId = draft.id;
      if (draft.newSession) {
        this.clearChat();
      }
      if (draft.agentId) {
        this.selectedAgentId = draft.agentId;
        this.uploadNotice = draft.title
          ? `已切换到 Agent：${draft.title}。`
          : `已切换到 Agent：${draft.agentId}。`;
        this.recordAgentUse(draft.agentId, draft.title || draft.agentId);
      }
      if (!draft.prompt) {
        return;
      }
      this.question = draft.prompt;
      if (!draft.agentId) {
        this.uploadNotice = draft.title
          ? `已从搜索结果《${draft.title}》生成提问草稿。`
          : "已从搜索结果生成提问草稿。";
      }
      this.$nextTick(() => {
        this.$refs.promptComposer?.focusComposer?.();
      });
    },
    handleVisualizationDrillDown(payload = {}) {
      if (this.loading) {
        return;
      }
      const event = payload.event || {};
      const selection = event.selection || {};
      const row = selection.row && typeof selection.row === "object" ? selection.row : null;
      const label = selection.label
        || (row && event.xKey ? row[event.xKey] : "")
        || (row ? Object.values(row).find((value) => value !== null && value !== undefined && value !== "") : "")
        || "";
      const value = selection.value ?? selection.height ?? "";
      const title = event.blockTitle || event.title || "当前图表";
      const selectedColumns = Array.isArray(event.selectedColumns) ? event.selectedColumns.filter(Boolean) : [];
      const selectedRows = Array.isArray(event.selectedRows) ? event.selectedRows : [];
      const details = [
        event.panelTitle ? `面板：${event.panelTitle}` : "",
        event.analysisType ? `分析类型：${event.analysisType}` : "",
        label ? `选中项：${label}` : "",
        value !== "" ? `数值：${value}` : "",
        selectedColumns.length ? `已选数据列：${selectedColumns.join(", ")}` : "",
        row ? `数据行：${JSON.stringify(row)}` : "",
        selectedRows.length ? `下钻数据：${JSON.stringify(selectedRows)}` : ""
      ].filter(Boolean).join("；");
      const query = [
        `请基于刚才的可视化结果继续下钻分析「${title}」。`,
        details,
        "请解释该维度或数据点的原因、影响和下一步观察点，并在有结构化数据时继续输出符合 visualizationSpec v2 的 BI Panel。",
        "如果下钻对象是图片或图像类结果，不要要求上传或发送图片，只基于当前展示的数据列、元数据和可见结构化数据继续分析。"
      ].filter(Boolean).join("\n");
      this.handleSend({ query, drillDown: { event, sourceMessageId: payload.message?.id || "" } });
    },
    createAnalysisNode(query, drillDown = null) {
      const tree = normalizeAnalysisTree(this.analysisTree);
      const event = drillDown?.event || null;
      const parentId = event?.blockId || drillDown?.sourceMessageId
        ? tree.activeNodeId || ""
        : "";
      const node = {
        id: uid(),
        parentId,
        query,
        sourceMessageId: drillDown?.sourceMessageId || "",
        responseMessageId: "",
        title: compactText(event?.blockTitle || event?.title || query, 64),
        status: "running",
        createdAt: Date.now(),
        updatedAt: Date.now(),
        selection: event?.selection || null
      };
      tree.nodes.push(node);
      if (!node.parentId) {
        tree.rootNodeIds = [...new Set([...tree.rootNodeIds, node.id])];
      }
      tree.activeNodeId = node.id;
      this.analysisTree = tree;
      return node;
    },
    syncAnalysisNode(runContext = null, status = this.conversationStatus) {
      const nodeId = runContext?.analysisNodeId;
      if (!nodeId) {
        return;
      }
      const tree = normalizeAnalysisTree(this.analysisTree);
      const node = tree.nodes.find((item) => item.id === nodeId);
      if (!node) {
        return;
      }
      const responseMessage = [...(runContext.messages || [])]
        .reverse()
        .find((message) => message.role === "assistant" && message.analysisNodeId === nodeId);
      node.status = status || node.status;
      node.updatedAt = Date.now();
      node.responseMessageId = responseMessage?.id || node.responseMessageId || "";
      tree.activeNodeId = nodeId;
      this.analysisTree = tree;
      runContext.analysisTree = tree;
    },
    async handleSend(payload) {
      const raw = typeof payload === "string" ? payload : payload?.query || '';
      if ((!raw.trim() && !this.composerAttachments.length) || this.composerBusy || this.loading || this.preparingComposer) {
        return;
      }
      let prepared;
      const composerGeneration=this.composerGeneration;
      this.preparingComposer=true;
      try {
        if(!await this.refreshSelectedAgentForSend())return;
        prepared=await this.prepareComposerSubmission(raw);
        if(composerGeneration!==this.composerGeneration)return;
      }catch(error){this.errorMessage=error.message;return;}
      finally{this.preparingComposer=false;}
      const query=prepared.query;
      const attachedImageAnalyses = [...this.contextImageAnalyses,...prepared.imageAnalyses];
      const imageAnalysisIds = attachedImageAnalyses
        .map((item) => item?.id)
        .filter(Boolean);

      if (!this.historyId) {
        this.historyId = uid();
      }
      if (!this.conversationId) {
        this.conversationId = this.historyId;
      }

      this.errorMessage = "";
      this.conversationStatus = "running";
      const analysisNode = this.createAnalysisNode(query, payload?.drillDown || null);
      const displayedQuery=query+(prepared.files.length?'\n\n附件：'+prepared.files.map(file=>file.name).join('、'):'');
      if (!this.isDuplicatePendingUserQuestion(query)) {
        this.messages.push({
          id: uid(),
          role: "user",
          content: displayedQuery,
          memoryContext: {userAssetFiles:prepared.files.map(file=>({
            id:file.asset.id,name:file.name,sha256:file.asset.sha256,size:file.asset.size
          }))},
          timestamp: Date.now(),
          status: "completed",
          streaming: false,
          analysisNodeId: analysisNode.id,
          analysisParentNodeId: analysisNode.parentId,
          analysisSourceMessageId: analysisNode.sourceMessageId,
          analysisSelection: analysisNode.selection
        });
      }
      const runContext = shallowReactive(this.createRunContext(query, analysisNode));
      runContext.reportMode = payload?.reportMode === 'visual' ? 'visual' : 'off';
      runContext.assetFileIds=prepared.documentIds;
      runContext.submissionQuery=displayedQuery;
      this.runningContexts[runContext.historyId] = runContext;
      this.question = "";
      this.loading = true;
      this.activeRunId = runContext.runId;
      this.emitActiveConversationSnapshot(query, "completed", runContext);
      this.scrollMessages();
      await this.saveHistory(query, "running", runContext);

      const requestPayload = {
        conversationId: this.conversationId || undefined,
        tenantId: this.effectiveTenantId(),
        userId: this.userId,
        mode: runContext.selectedAgentId ? runContext.mode : "llm_chat",
        skillId: runContext.selectedAgentId || undefined,
        modelName: runContext.modelName || undefined,
        query,
        maxResults: 10,
        historyWindow: 8,
        stream: true,
        imageAnalysisIds,
        availableTools: [],
        toolInput: {
          openCodeQuestions: true,
          clientTimeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
          agentName: payload?.agentName || "",
          ...(this.businessMode && payload?.businessReferences ? { businessReferences: payload.businessReferences } : {}),
          documentWorkflow: !!payload?.documentWorkflow,
          webSearch: false,
          resourceExplorationApproved: payload?.resourceExplorationApproved === true,
          ...(payload?.codingReasoningEffort ? {codingReasoningEffort:payload.codingReasoningEffort} : {}),
          reportMode: runContext.reportMode,
          ...(runContext.reportMode === 'visual' ? {reportPresentation:reportPresentation(payload?.reportPresentation)} : {}),
          imageAnalysisIds,
          responseContract: RESPONSE_RENDER_CONTRACT,
          visualizationSupportedTypes: visualizationCapabilities.map(capability => capability.type),
          analysisTree: this.analysisTree,
          analysisNodeId: analysisNode.id,
          analysisParentNodeId: analysisNode.parentId,
          drillDown: payload?.drillDown || null
        }
      };
      if (this.selectedAgentId) {
        this.recordAgentUse(this.selectedAgentId, this.selectedAgent?.name || this.selectedAgentId, query);
      }
      if (imageAnalysisIds.length) {
        this.contextImageAnalyses = [];
        this.uploadNotice = `已加入 ${imageAnalysisIds.length} 张图片解析上下文，本次任务将使用这些内容。`;
      }

      try {
        const answerState = await this.requestAssistantAnswer(query, requestPayload, runContext);
        if (answerState?.waitingConfirmation) {
          runContext.status = "pending";
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = "pending";
          }
          this.emitActiveConversationSnapshot(query, "pending", runContext);
          await this.saveHistory(query, "pending", runContext);
          return;
        }
        if (answerState?.cancelled) {
          runContext.status = "cancelled";
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = "cancelled";
          }
          this.emitActiveConversationSnapshot(query, "cancelled", runContext);
          await this.saveHistory(query, "cancelled", runContext);
          return;
        }
        if (answerState?.partial || answerState?.empty) {
          const resultStatus = answerState.empty ? "empty" : "partial";
          runContext.status = resultStatus;
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = resultStatus;
          }
          this.emitActiveConversationSnapshot(query, resultStatus, runContext);
          await this.saveHistory(query, resultStatus, runContext);
          return;
        }
        runContext.status = "completed";
        if (this.isActiveRun(runContext)) {
          this.conversationStatus = "completed";
        }
        this.emitActiveConversationSnapshot(query, "completed", runContext);
        await this.saveHistory(query, "completed", runContext);
      } catch (error) {
        if (isAgentTaskPollingStopped(error)) {
          return;
        }
        const message = error.message || "请求后端失败";
        runContext.status = "failed";
        if (this.isActiveRun(runContext)) {
          this.errorMessage = error.taskFailureDisplayed ? "" : message;
          this.conversationStatus = "failed";
        }
        this.emitActiveConversationSnapshot(query, "failed", runContext);
        await this.saveHistory(query, "failed", runContext);
      } finally {
        if (!this.pendingMcpConfirmation) {
          this.removeRunContext(runContext);
        }
        if (this.isActiveRun(runContext)) {
          // History restoration can replay RUNNING while the terminal file receipt is being saved.
          if(runContext.assetFileIds?.length)this.conversationStatus=runContext.status;
          if(runContext.status==='completed')this.composerAttachments=this.composerAttachments.filter(file=>!prepared.files.some(sent=>sent.asset.id===file.asset?.id));
          this.loading = false;
          this.activeRunId = "";
          this.scrollMessages();
        }
      }
    },
    isDuplicatePendingUserQuestion(query = "") {
      const lastMessage = this.messages[this.messages.length - 1];
      return lastMessage?.role === "user"
        && String(lastMessage.content || "").trim() === String(query || "").trim()
        && Date.now() - Number(lastMessage.timestamp || 0) <= 5000;
    },
    async recordAgentUse(agentId, title, summary = "") {
      if (!agentId) {
        return;
      }
      try {
        await recordUserActivity({
          tenantId: this.effectiveTenantId(),
          userId: this.userId,
          targetType: "AGENT",
          targetId: agentId,
          actionType: "USE",
          title: title || agentId,
          summary,
          extra: {
            conversationId: this.conversationId || "",
            historyId: this.historyId || ""
          }
        });
      } catch (error) {
        // Shortcut memory is best-effort and should not block chat.
      }
    },
    async requestAssistantAnswerLegacy(query, requestPayload, runContext) {
      let assistantMessage = null;

      const ensureStreamingMessage = () => {
        if (assistantMessage) {
          return assistantMessage;
        }
        assistantMessage = this.createAssistantMessage({
          content: "",
          streaming: true,
          status: "streaming",
          agentName: runContext.agentName || "",
          modelName: runContext.modelName || "",
          analysisNodeId: runContext.analysisNodeId,
          analysisParentNodeId: runContext.analysisParentNodeId,
          analysisSourceMessageId: runContext.analysisSourceMessageId,
          analysisSelection: runContext.analysisSelection
        });
        runContext.messages.push(assistantMessage);
        if (this.isActiveRun(runContext)) {
          this.messages = runContext.messages;
          this.scrollMessages();
        }
        return assistantMessage;
      };

      try {
        const result = await sendInteractionMessageStream(requestPayload, {
          start: () => {
            ensureStreamingMessage();
          },
          activity: (event) => {
            const message = ensureStreamingMessage();
            message.steps = mergeExecutionSteps(message.steps, [event], message.executionSnapshot);
          },
          meta: (metadata) => {
            this.applyResponseMetadata(metadata, runContext);
            if (assistantMessage) {
              assistantMessage.timestamp = metadata.timestamp || Date.now();
              assistantMessage.latencyMs = metadata.latencyMs;
              assistantMessage.sources = runContext.lastResponse.sources;
              assistantMessage.traces = runContext.lastResponse.toolTraces;
              assistantMessage.visualizationSpec = runContext.lastResponse.visualizationSpec;
              assistantMessage.uiResponse = runContext.lastResponse.uiResponse;
              assistantMessage.evidencePremises = runContext.lastResponse.evidencePremises;
              assistantMessage.knowledgeContext = runContext.lastResponse.knowledgeContext;
            }
            this.emitActiveConversationSnapshot(query, "running", runContext);
          },
          delta: (payload) => {
            const message = ensureStreamingMessage();
            message.content += typeof payload === "string" ? payload : payload?.content || "";
            message.streaming = true;
            message.status = "streaming";
            this.emitActiveConversationSnapshot(query, "running", runContext);
            if (this.isActiveRun(runContext)) {
              this.scrollMessages();
            }
          },
          direct: (response) => {
            this.appendDirectAssistantMessage(response, runContext);
          },
          error: (payload) => {
            throw new Error(payload?.message || "流式请求失败");
          }
        });

        if (result?.type === "stream" && assistantMessage) {
          assistantMessage.streaming = false;
          assistantMessage.status = "completed";
        }
      } catch (error) {
        if (assistantMessage) {
          assistantMessage.streaming = false;
          assistantMessage.status = "failed";
        }
        if (!shouldFallbackToDirect(error)) {
          throw error;
        }
        const response = await sendInteractionMessage({
          ...requestPayload,
          stream: false
        });
        this.appendDirectAssistantMessage(response, runContext);
      }
    },
    async requestAssistantAnswer(query, requestPayload, runContext) {
      const assistantMessage = this.reuseWaitingAssistantMessage(runContext) || this.createAssistantMessage({
        content: "",
        streaming: true,
        status: "streaming",
        steps: initialExecutionSteps(runContext.agentName),
        agentName: runContext.agentName || "",
        modelName: runContext.modelName || "",
        analysisNodeId: runContext.analysisNodeId,
        analysisParentNodeId: runContext.analysisParentNodeId,
        analysisSourceMessageId: runContext.analysisSourceMessageId,
        analysisSelection: runContext.analysisSelection
      });
      if (!runContext.messages.some((message) => message.id === assistantMessage.id)) {
        runContext.messages.push(assistantMessage);
      }
      if (this.isActiveRun(runContext)) {
        this.messages = runContext.messages;
        this.scrollMessages();
      }

      const task = await submitAgentTask({
        tenantId: this.effectiveTenantId(),
        requestSource: "interactive_chat",
        collaborationMode: this.collaborationMode,
        resumeTaskId: requestPayload.resumeTaskId || "",
        userId: requestPayload.userId,
        agentId: requestPayload.skillId || "general",
        sessionId: requestPayload.conversationId,
        query: runContext.assetFileIds?.length ? runContext.submissionQuery || query : query,
        mode: requestPayload.mode,
        skillId: requestPayload.skillId,
        modelName: requestPayload.modelName,
        maxResults: requestPayload.maxResults,
        historyWindow: requestPayload.historyWindow,
        stream: false,
        availableTools: requestPayload.availableTools || [],
        imageAnalysisIds: requestPayload.imageAnalysisIds || [],
        toolInput: {...requestPayload.toolInput,
          clientTimeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
          ...(runContext.assetFileIds?.length ? {__userAssetIds:runContext.assetFileIds} : {})}
      });
      runContext.taskId = task?.taskId || "";
      assistantMessage.taskId = runContext.taskId;
      assistantMessage.taskTitle = query;
      assistantMessage.executionSnapshot = taskExecutionSnapshot(task);
      assistantMessage.statusReceivedAt = Date.now();
      assistantMessage.steps = initialExecutionSteps(runContext.agentName);
      this.emitActiveConversationSnapshot(query, "running", runContext);
      await this.saveHistory(query, "running", runContext);

      const refreshSteps = () => this.refreshAgentTaskSteps(runContext.taskId, this.effectiveTenantId(), runContext, assistantMessage, query);
      let event = await refreshSteps();
      try {
        event ??= await this.waitForAgentTaskEventStream(
          runContext.taskId, this.effectiveTenantId(), runContext, assistantMessage, query);
      } catch (streamError) {
        if (isAgentTaskPollingStopped(streamError)) throw streamError;
        event = await this.waitForAgentTaskResult(
          runContext.taskId,
          this.effectiveTenantId(),
          refreshSteps,
          () => this.isRunTracked(runContext)
        );
      }
      await refreshSteps();
      const eventPayload = parseJsonPayload(event?.payload);
      const eventType = String(event?.type || "").toUpperCase();
      const eventStatus = String(event?.status || "").toUpperCase();

      if (eventType === "NEEDS_CONFIRMATION" || eventStatus === "WAIT_CONFIRMATION") {
        const response = eventPayload || {};
        this.applyResponseMetadata(response, runContext);
        this.captureMcpConfirmation(response, query, requestPayload, runContext.taskId);
        assistantMessage.content = "已完成执行计划，等待权限确认后继续。";
        assistantMessage.timestamp = response.timestamp || event?.createTime || Date.now();
        assistantMessage.latencyMs = response.latencyMs;
        assistantMessage.sources = runContext.lastResponse.sources;
        assistantMessage.traces = [];
        assistantMessage.visualizationSpec = null;
        await refreshSteps();
        assistantMessage.streaming = false;
        assistantMessage.status = "waiting";
        if (this.isActiveRun(runContext)) {
          this.messages = runContext.messages;
          this.scrollMessages();
        }
        this.emitActiveConversationSnapshot(query, "pending", runContext);
        return { waitingConfirmation: true };
      }

      const terminalStatus = terminalUiStatus(event);
      if (terminalStatus === "cancelled") {
        await refreshSteps();
        retainTaskResults(assistantMessage, normalizeResponsePayload(eventPayload || {}), "cancelled");
        assistantMessage.streaming = false;
        assistantMessage.status = "cancelled";
        if (this.isActiveRun(runContext)) {
          this.messages = runContext.messages;
          this.scrollMessages();
        }
        return { cancelled: true };
      }

      if (terminalStatus === "failed") {
        const response = eventPayload || {};
        const normalizedResponse = normalizeResponsePayload(eventPayload || {});
        this.applyResponseMetadata(response, runContext);
        await refreshSteps();
        retainTaskResults(assistantMessage, normalizedResponse, "failed");
        assistantMessage.streaming = false;
        assistantMessage.status = "failed";
        assistantMessage.timestamp = response.timestamp || event?.createTime || Date.now();
        assistantMessage.latencyMs = response.latencyMs || event?.latencyMs;
        if (this.isActiveRun(runContext)) {
          this.messages = runContext.messages;
          this.scrollMessages();
        }
        throw Object.assign(new Error(visibleTaskText(normalizedResponse.answer) || TASK_FAILURE_NOTICE),
          { taskFailureDisplayed: true });
      }

      if (terminalStatus === "partial" || terminalStatus === "empty") {
        const response = eventPayload || {};
        const normalizedResponse = normalizeResponsePayload(response);
        const resultStatus = terminalStatus;
        const finalContent = normalizedResponse.answer || (resultStatus === "empty"
          ? "\u672c\u6b21\u6267\u884c\u5df2\u7ed3\u675f\uff0c\u4f46\u6ca1\u6709\u4ea7\u751f\u53ef\u5c55\u793a\u7684\u56de\u7b54\u6216\u7ed3\u679c\u4ea7\u7269\u3002"
          : "\u672c\u6b21\u6267\u884c\u5df2\u5b8c\u6210\uff0c\u5e76\u83b7\u53d6\u5230\u90e8\u5206\u5de5\u5177\u7ed3\u679c\u6216\u4e2d\u95f4\u4ea7\u7269\uff0c\u4f46\u6ca1\u6709\u751f\u6210\u6700\u7ec8\u56de\u7b54\u3002");
        this.applyResponseMetadata(response, runContext);
        assistantMessage.timestamp = response.timestamp || event?.createTime || Date.now();
        assistantMessage.latencyMs = response.latencyMs || event?.latencyMs;
        await refreshSteps();
        retainTaskResults(assistantMessage, normalizedResponse, resultStatus, finalContent);
        assistantMessage.streaming = false;
        assistantMessage.status = resultStatus;
        if (this.isActiveRun(runContext)) {
          this.messages = runContext.messages;
          this.scrollMessages();
        }
        this.emitActiveConversationSnapshot(query, resultStatus, runContext);
        return { [resultStatus]: true };
      }

      const response = eventPayload || {};
      const normalizedResponse = normalizeResponsePayload(response);
      const finalContent = normalizedResponse.answer || "\u540e\u7aef\u6ca1\u6709\u8fd4\u56de\u6709\u6548\u56de\u7b54\uff0c\u8bf7\u68c0\u67e5\u6a21\u578b\u670d\u52a1\u6216 Agent \u914d\u7f6e\u540e\u91cd\u8bd5\u3002";
      this.applyResponseMetadata(response, runContext);
      this.captureMcpConfirmation(response, query, requestPayload, runContext.taskId);
      assistantMessage.timestamp = response.timestamp || event?.createTime || Date.now();
      assistantMessage.latencyMs = response.latencyMs;
      assistantMessage.sources = runContext.lastResponse.sources;
      assistantMessage.traces = runContext.lastResponse.toolTraces;
      assistantMessage.visualizationSpec = runContext.lastResponse.visualizationSpec;
      assistantMessage.uiResponse = runContext.lastResponse.uiResponse;
      assistantMessage.evidencePremises = runContext.lastResponse.evidencePremises;
      assistantMessage.knowledgeContext = runContext.lastResponse.knowledgeContext;
      await refreshSteps();
      assistantMessage.content = finalContent;
      assistantMessage.streaming = false;
      assistantMessage.status = "completed";
      if (this.isActiveRun(runContext)) {
        this.messages = runContext.messages;
        this.scrollMessages();
      }
      this.emitActiveConversationSnapshot(query, "completed", runContext);
    },
    async waitForAgentTaskResult(taskId, tenantId = "", onProgress = null, shouldContinue = null) {
      if (!taskId) {
        throw new Error("Agent task was not created");
      }
      while (shouldContinue ? shouldContinue() : true) {
        try {
          const leadingProgressEvent = onProgress ? await onProgress() : null;
          const event = isTerminalAgentEvent(leadingProgressEvent) ? leadingProgressEvent
            : await pollAgentTaskResult(taskId, AGENT_TASK_POLL_TIMEOUT_MS, tenantId);
          const progressEvent = onProgress ? await onProgress() : null;
          const snapshot = await fetchAgentTaskSnapshot(taskId, tenantId);
          const confirmed = terminalEventForSnapshot([leadingProgressEvent, event, progressEvent].filter(Boolean), snapshot);
          if (confirmed) return confirmed;
        } catch (error) {
          // A dropped stream/request says nothing about task completion. Keep
          // reconciling the same task and cursor until it ends or tracking stops.
          if (isAgentTaskPollingStopped(error)) throw error;
          await sleep(1_000);
        }
        await sleep(300);
      }
      throw agentTaskPollingStoppedError();
    },
    waitForAgentTaskEventStream(taskId, tenantId, runContext, assistantMessage, query = "") {
      if (!taskId) {
        return Promise.reject(new Error("Agent task was not created"));
      }
      const controller = new AbortController();
      runContext.taskEventStreamController?.abort();
      runContext.taskEventStreamController = controller;
      let settled = false;
      let cursor = Math.max(0, Number(runContext.taskEventSequence || 0));
      return new Promise((resolve, reject) => {
        const candidates = [];
        let reconciliation = Promise.resolve();
        let reconcileQueued = false;
        let streamEnded = false;
        let idleTimer;
        const finish = (callback, value) => {
          if (settled) return;
          settled = true;
          clearTimeout(idleTimer);
          runContext.taskEventSequence = cursor;
          if (runContext.taskEventStreamController === controller) runContext.taskEventStreamController = null;
          callback(value);
          controller.abort();
        };
        const markActivity = () => {
          if (settled) return;
          clearTimeout(idleTimer);
          idleTimer = setTimeout(() => finish(reject, new Error("Agent task event stream stopped receiving data")),
            AGENT_TASK_STREAM_IDLE_MS);
        };
        controller.signal.addEventListener("abort", () => finish(reject, agentTaskPollingStoppedError()), { once: true });
        markActivity();
        const reconcile = (ended = false) => {
          streamEnded ||= ended;
          if (settled || reconcileQueued) return;
          reconcileQueued = true;
          reconciliation = reconciliation.then(async () => {
            if (settled) return;
            reconcileQueued = false;
            const snapshot = await fetchAgentTaskSnapshot(taskId, tenantId);
            if (settled) return;
            applyTaskSnapshot(assistantMessage, snapshot, runContext);
            assistantMessage.statusReceivedAt = Date.now();
            const terminal = terminalEventForSnapshot(candidates, snapshot);
            if (terminal && candidates.includes(terminal) && cursor >= Number(snapshot?.lastEventSequence || 0)) {
              Object.assign(assistantMessage, finalizeExecutionUi(assistantMessage, terminalUiStatus(terminal)));
              runContext.status = assistantMessage.status;
              if (this.isActiveRun(runContext)) {
                this.loading = false;
                this.conversationStatus = assistantMessage.status;
              }
              finish(resolve, terminal);
            } else if (streamEnded || (terminal && !candidates.includes(terminal))) {
              finish(reject, new Error('Task stream closed; continuing snapshot and event polling'));
            } else {
              assistantMessage.executionTerminal = false;
              assistantMessage.status = 'running';
              assistantMessage.streaming = true;
            }
          }).catch(error => {
            if (!settled) finish(reject, error);
          });
        };
        streamAgentTaskEvents(taskId, {
          tenantId,
          afterSequence: cursor,
          limit: AGENT_TASK_EVENT_LIMIT,
          pollIntervalMs: 250,
          timeoutMs: 1_800_000
        }, {
          signal: controller.signal,
          start: markActivity,
          event: (event) => {
            if (settled) return;
            markActivity();
            const eventSequence = Number(event?.sequence || 0);
            if (eventSequence > 0 && eventSequence <= cursor) {
              return;
            }
            cursor = Math.max(cursor, eventSequence);
            runContext.taskEventSequence = cursor;
            if (normalizeEventType(event) === 'ANSWER_DELTA') {
              const {content} = parseJsonPayload(event.payload);
              if (typeof content === 'string') {
                assistantMessage.content = (assistantMessage.content || '') + content;
                assistantMessage.streaming = true;
                assistantMessage.status = 'streaming';
                if (this.isActiveRun(runContext)) this.scrollMessages({follow: true});
              }
              return;
            }
            assistantMessage.steps = mergeExecutionSteps(assistantMessage.steps || [], [event], assistantMessage.executionSnapshot || {});
            if (this.isActiveRun(runContext)) {
              this.messages = [...runContext.messages];
              this.scrollMessages({follow: true});
            }
            if (!isTerminalAgentEvent(event)) {
              if (normalizeEventType(event) === 'STAGE_REVIEW' && parseJsonPayload(event.payload).state === 'REVISED') {
                reconcile();
              }
              this.emitActiveConversationSnapshot(runContext.question || query || "", "running", runContext);
              return;
            }
            candidates.push(event);
            if (candidates.length > 32) candidates.shift();
            reconcile();
          },
          heartbeat: (heartbeat) => {
            if (settled) return;
            markActivity();
            // A heartbeat proves that the stream is alive, but its task status is
            // deliberately coarse. Keep it separate from the semantic timeline so
            // WAIT_MODEL cannot reactivate an older phase after Runtime has already
            // published a tool or analysis event.
            assistantMessage.runtimeHeartbeat = {
              status: heartbeat?.status || "RUNNING",
              receivedAt: Date.now(),
              heartbeatIntervalMs: heartbeat?.heartbeatIntervalMs,
              timestamp: Number(heartbeat?.timestamp || Date.now()),
              cursor: heartbeat?.cursor || cursor
            };
            if (heartbeat?.snapshot) applyTaskSnapshot(assistantMessage, heartbeat.snapshot, runContext);
            if (isTerminalAgentTaskSnapshot(heartbeat?.snapshot)) reconcile(true);
            if (this.isActiveRun(runContext)) {
              this.messages = [...runContext.messages];
            }
          },
          done: () => {
            if (!settled) reconcile(true);
          },
          timeout: () => finish(reject, new Error("Agent task event stream timed out")),
          error: (payload) => finish(reject, new Error(payload?.message || "Agent task event stream failed"))
        }).then(() => reconcile(true)).catch((error) => {
          if (!settled && !controller.signal.aborted) finish(reject, error);
        });
      });
    },
    async refreshAgentTaskSteps(taskId, tenantId, runContext, assistantMessage, query = "") {
      if (!taskId || !assistantMessage) {
        return;
      }
      try {
        const replay = runContext?.replayFromStart === true;
        const afterSequence = replay ? 0 : Math.max(0, Number(runContext?.taskEventSequence || 0));
        let page = await fetchAgentTaskEvents(taskId, AGENT_TASK_EVENT_LIMIT, tenantId, afterSequence);
        const snapshot = await fetchAgentTaskSnapshot(taskId, tenantId);
        applyTaskSnapshot(assistantMessage, snapshot, runContext);
        const events = [...(Array.isArray(page) ? page : [])];
        if (replay) {
          assistantMessage.progressHydrating = true;
          assistantMessage.statusReceivedAt = Date.now();
        }
        for (let pages = 0; Array.isArray(page) && page.length === AGENT_TASK_EVENT_LIMIT; pages++) {
          const cursor = Number(page.at(-1)?.sequence || 0);
          if (!replay && cursor >= Number(snapshot?.lastEventSequence || 0)) break;
          if (pages >= 200) throw new Error('Execution history exceeds the bounded replay limit');
          page = await fetchAgentTaskEvents(taskId, AGENT_TASK_EVENT_LIMIT, tenantId, cursor);
          if (page.length && Number(page.at(-1)?.sequence || 0) <= cursor) {
            throw new Error('Execution history cursor did not advance');
          }
          events.push(...page);
        }
        assistantMessage.steps = mergeExecutionSteps(replay ? [] : assistantMessage.steps || [], events, snapshot);
        if (replay) {
          assistantMessage.historyIncomplete = false;
          runContext.replayFromStart = false;
        }
        const latestSequence = events.reduce(
          (maximum, event) => Math.max(maximum, Number(event?.sequence || 0)), afterSequence);
        if (runContext) runContext.taskEventSequence = latestSequence;
        assistantMessage.statusReceivedAt = Date.now();
        const drained = latestSequence >= Number(snapshot?.lastEventSequence || 0);
        const terminalEvent = drained ? terminalEventForSnapshot(events, snapshot) : null;
        if (terminalEvent) {
          if (["failed", "cancelled"].includes(terminalUiStatus(terminalEvent))) {
            // A reconnect can miss deltas between the last saved message and the terminal event.
            const streamed = events.filter(event => normalizeEventType(event) === "ANSWER_DELTA"
              && (!snapshot.attemptId || event.attemptId === snapshot.attemptId))
              .map(event => parseJsonPayload(event.payload)?.content || "").join("");
            const prior = withoutStopNotice(assistantMessage.content) || "";
            if (streamed && (prior === TASK_FAILURE_NOTICE || !visibleTaskText(prior) || streamed.startsWith(prior))) {
              assistantMessage.content = streamed;
            } else if (streamed && afterSequence > 0 && !prior.endsWith(streamed)) {
              assistantMessage.content = prior + streamed;
            }
          }
          if (runContext?.historyReplayOnly && isTerminalAgentTaskSnapshot(snapshot)) {
            restorePublishedAnswer(assistantMessage, terminalEvent, snapshot);
          }
          Object.assign(assistantMessage, finalizeExecutionUi(assistantMessage, terminalUiStatus(terminalEvent)));
          if (runContext) runContext.status = assistantMessage.status;
          if (this.isActiveRun(runContext)) {
            this.loading = false;
            this.conversationStatus = assistantMessage.status;
          }
        } else if (isActiveAgentTaskStatus(snapshot?.canonicalState || snapshot?.status)) {
          assistantMessage.executionTerminal = false;
          assistantMessage.status = 'running';
          assistantMessage.streaming = true;
          if (runContext) runContext.status = 'running';
        }
        if (this.isActiveRun(runContext)) {
          this.messages = [...runContext.messages];
          this.scrollMessages({follow: true});
        }
        if (!terminalEvent && !runContext?.historyReplayOnly) {
          this.emitActiveConversationSnapshot(runContext?.question || query || "", "running", runContext);
        }
        return terminalEvent;
      } catch (error) {
        if(runContext?.replayFromStart)assistantMessage.historyIncomplete=true;
        if (!assistantMessage.steps?.length) {
          assistantMessage.steps = initialExecutionSteps(runContext?.agentName || "");
        }
      }
      finally {
        assistantMessage.progressHydrating=false;
        if (runContext?.historyReplayOnly && this.messages?.some(message =>
          message.id === assistantMessage.id && message.taskId === taskId)) {
          // Replayed history can be a raw object retained across a Vue proxy.
          // Repaint completion and incomplete-history warnings without a clock tick.
          this.messages = [...this.messages];
        }
      }
      return null;
    },
    appendDirectAssistantMessage(response, runContext = null) {
      const targetContext = runContext || this.createRunContext("");
      const normalizedResponse = normalizeResponsePayload(response);
      this.applyResponseMetadata(response, targetContext);
      this.captureMcpConfirmation(response, targetContext.question || "", null, targetContext.taskId || "");
      targetContext.messages.push(
        this.createAssistantMessage({
          content: normalizedResponse.answer || "服务端没有返回内容。",
          timestamp: response?.timestamp || Date.now(),
          latencyMs: response?.latencyMs,
          sources: targetContext.lastResponse.sources,
          traces: targetContext.lastResponse.toolTraces,
          visualizationSpec: targetContext.lastResponse.visualizationSpec,
          uiResponse: targetContext.lastResponse.uiResponse,
          evidencePremises: targetContext.lastResponse.evidencePremises,
          knowledgeContext: targetContext.lastResponse.knowledgeContext,
          agentName: targetContext.agentName || "",
          modelName: targetContext.modelName || "",
          analysisNodeId: targetContext.analysisNodeId,
          analysisParentNodeId: targetContext.analysisParentNodeId,
          analysisSourceMessageId: targetContext.analysisSourceMessageId,
          analysisSelection: targetContext.analysisSelection,
          streaming: false,
          status: "completed",
          taskId: targetContext.taskId || ""
        })
      );
      if (this.isActiveRun(targetContext)) {
        this.messages = targetContext.messages;
        this.scrollMessages();
      }
    },
    createAssistantMessage(overrides = {}) {
      return {
        id: uid(),
        role: "assistant",
        content: "",
        timestamp: Date.now(),
        latencyMs: undefined,
        sources: [],
        traces: [],
        steps: [],
        visualizationSpec: null,
        uiResponse: null,
        evidencePremises: [],
        agentName: "",
        modelName: "",
        analysisNodeId: "",
        analysisParentNodeId: "",
        analysisSourceMessageId: "",
        analysisSelection: null,
        streaming: false,
        status: "completed",
        taskId: "",
        feedbackTime: "",
        feedbackAction: "",
        feedbackUseful: undefined,
        feedbackAdopted: undefined,
        feedbackResolved: undefined,
        feedbackComment: "",
        feedbackReasonCategory: "",
        feedbackSubmitting: false,
        feedbackError: "",
        ...overrides
      };
    },
    reuseWaitingAssistantMessage(runContext) {
      const message = [...(runContext?.messages || [])].reverse()
        .find((item) => item?.role === "assistant" && item.status === "waiting");
      if (!message) {
        return null;
      }
      message.content = "";
      message.streaming = true;
      message.status = "streaming";
      message.sources = [];
      message.traces = [];
      message.steps = initialExecutionSteps(runContext?.agentName || "");
      message.visualizationSpec = null;
      message.uiResponse = null;
      message.evidencePremises = [];
      message.analysisNodeId = runContext?.analysisNodeId || "";
      message.analysisParentNodeId = runContext?.analysisParentNodeId || "";
      message.analysisSourceMessageId = runContext?.analysisSourceMessageId || "";
      message.analysisSelection = runContext?.analysisSelection || null;
      message.latencyMs = undefined;
      message.timestamp = Date.now();
      message.feedbackTime = "";
      message.feedbackAction = "";
      message.feedbackUseful = undefined;
      message.feedbackAdopted = undefined;
      message.feedbackResolved = undefined;
      message.feedbackComment = "";
      message.feedbackReasonCategory = "";
      message.feedbackSubmitting = false;
      message.feedbackError = "";
      return message;
    },
    createRunContext(question, analysisNode = null) {
      return {
        workspaceContext: this.workspaceContext ? { ...this.workspaceContext } : null,
        runId: uid(),
        historyId: this.historyId,
        question,
        conversationId: this.conversationId,
        selectedAgentId: this.selectedAgentId || "",
        agentName: this.selectedAgent?.name || "",
        modelName: this.selectedAgent?.modelName || this.defaultModelName || "",
        mode: this.selectedAgentId ? this.agentInteractionMode() : "llm_chat",
        status: this.conversationStatus,
        messages: [...this.messages],
        analysisNodeId: analysisNode?.id || "",
        analysisParentNodeId: analysisNode?.parentId || "",
        analysisSourceMessageId: analysisNode?.sourceMessageId || "",
        analysisSelection: analysisNode?.selection || null,
        analysisTree: this.analysisTree,
        lastResponse: { ...EMPTY_RESPONSE }
      };
    },
    isActiveRun(context) {
      return !!context && this.activeRunId === context.runId && this.historyId === context.historyId;
    },
    async refreshSelectedAgentForSend() {
      const agentId = this.selectedAgentId;
      if (!agentId) return true;
      const historyId = this.historyId;
      this.loading = true;
      try {
        // Use the same exact-Agent resolver as execution, not a persisted conversation mode
        // or a potentially stale workshop list. Never retry by escalating role_chat to tools.
        const agent = await apiRequest(`/interactions/resources/agents/${encodeURIComponent(agentId)}`);
        if (this.selectedAgentId !== agentId || this.historyId !== historyId) return false;
        if (agent?.id !== agentId || agent.marketStatus !== "published") {
          throw new Error("当前 Agent 不可用或尚未发布，请重新选择。");
        }
        if (!["role_chat", "llm_chat", "agent_chat", "tool_agent"].includes(
          String(agent.defaultMode || "agent_chat").trim().toLowerCase())) {
          throw new Error("Agent 运行模式无效，请检查 Agent 配置。");
        }
        this.agents = [...this.agents.filter(item => item.id !== agentId), agent];
        return true;
      } catch (error) {
        this.errorMessage = error.message || "无法读取 Agent 当前配置，请稍后重试。";
        return false;
      } finally {
        this.loading = false;
      }
    },
    agentInteractionMode(agent = this.selectedAgent) {
      return ["role_chat", "llm_chat"].includes(String(agent?.defaultMode || "").trim().toLowerCase())
        ? "role_chat"
        : "agent_chat";
    },
    isRunTracked(context) {
      return !!context?.runId && Object.values(this.runningContexts).some((candidate) => candidate?.runId === context.runId);
    },
    removeRunContext(context) {
      if (!context?.runId) {
        return;
      }
      Object.entries(this.runningContexts).forEach(([historyId, candidate]) => {
        if (candidate?.runId === context.runId) {
          delete this.runningContexts[historyId];
        }
      });
    },
    findRunContextForTask(task = {}) {
      const taskId = task?.taskId || "";
      const sessionId = task?.sessionId || task?.conversationId || "";
      return Object.values(this.runningContexts).find((context) =>
        (taskId && context.taskId === taskId)
        || (sessionId && (context.historyId === sessionId || context.conversationId === sessionId))
      ) || null;
    },
    taskMatchesVisibleConversation(task = {}) {
      const sessionId = task?.sessionId || task?.conversationId || "";
      return !!sessionId && (sessionId === this.historyId || sessionId === this.conversationId);
    },
    lastUserQuestion(messages = this.messages) {
      return [...messages].reverse().find((message) => message.role === "user")?.content || "";
    },
    markContextCancelled(context, message) {
      const lastAssistantMessage = [...context.messages].reverse()
        .find((item) => item.role === "assistant" && (item.streaming || ["waiting", "running", "streaming"].includes(item.status)));
      if (lastAssistantMessage) {
        Object.assign(lastAssistantMessage, finalizeExecutionUi(lastAssistantMessage, "cancelled"));
        lastAssistantMessage.content = lastAssistantMessage.content || lastAssistantMessage.uiResponse?.answer || message;
      } else {
        context.messages.push(this.createAssistantMessage({
          content: message,
          taskId: context.taskId,
          streaming: false,
          status: "cancelled",
          analysisNodeId: context.analysisNodeId,
          analysisParentNodeId: context.analysisParentNodeId,
          analysisSourceMessageId: context.analysisSourceMessageId,
          analysisSelection: context.analysisSelection
        }));
      }
      context.status = "cancelled";
      context.question = context.question || this.lastUserQuestion(context.messages);
    },
    async handleAgentTaskCancelled(task = {}) {
      const taskId = task?.taskId || "";
      const sessionId = task?.sessionId || task?.conversationId || "";
      clearChatRuntimeState({
        conversationId: sessionId,
        taskId
      });
      const context = this.findRunContextForTask(task);
      const pendingMatches = taskId && (this.pendingMcpTaskId === taskId || this.pendingMcpRequest?.taskId === taskId);
      if (!context && !pendingMatches && !this.taskMatchesVisibleConversation(task)) {
        return;
      }

      const targetContext = context || this.createRunContext(this.pendingMcpRequest?.query || task.question || this.lastUserQuestion());
      targetContext.taskId = taskId || targetContext.taskId || "";
      targetContext.conversationId = sessionId || targetContext.conversationId || this.conversationId;
      targetContext.historyId = sessionId || targetContext.historyId || this.historyId;
      targetContext.question = targetContext.question || task.question || this.lastUserQuestion(targetContext.messages);

      const activeBeforeCancel = this.isActiveRun(targetContext) || this.taskMatchesVisibleConversation(task);
      this.markContextCancelled(targetContext, task.message || "Agent task cancelled");
      if (activeBeforeCancel) {
        this.messages = targetContext.messages;
        this.conversationStatus = "cancelled";
        this.errorMessage = "";
      }
      this.emitActiveConversationSnapshot(targetContext.question || task.question || "", "cancelled", targetContext);
      await this.saveHistory(targetContext.question || task.question || "", "cancelled", targetContext);

      this.removeRunContext(targetContext);
      if (pendingMatches) {
        this.cancelMcpConfirmation();
      }
      if (activeBeforeCancel) {
        this.loading = false;
        this.activeRunId = "";
        this.scrollMessages();
      }
    },
    serializeMessages(messages = []) {
      return boundMessagesForPersistence(collapseDuplicateAssistantResults(messages));
    },
    async handleInteractionResponse({message, stage, interaction, value, requestId}) {
      if (!message?.taskId || !stage?.attemptId || message.interactionSubmitting) return;
      message.interactionError = "";
      message.interactionSubmitting = true;
      try {
        const tenant = new URLSearchParams({tenantId: this.effectiveTenantId()});
        const path = `/agent/tasks/${encodeURIComponent(message.taskId)}/interactions/${encodeURIComponent(interaction.interactionId)}/response?${tenant}`;
        const task = await apiRequest(path, {method: "POST", body: JSON.stringify({
          attemptId: stage.attemptId, revision: interaction.revision, requestId, value
        })});
        if (task?.attemptId !== stage.attemptId) throw new Error("后端未确认接收本次补充要求。");
      } catch (error) {
        message.interactionError = error?.message || "补充要求未能保存，请重试。";
        message.interactionSubmitting = false;
      }
    },
    async handleStageReview({ message, stage, choice, correctedQuestion }) {
      if (!message?.taskId || !stage?.attemptId || message.stageReviewSubmitting === stage.stage) return;
      message.stageReviewError = "";
      message.stageReviewSubmitting = stage.stage;
      try {
        const tenant = new URLSearchParams({tenantId: this.effectiveTenantId()});
        const task = await apiRequest(`/agent/tasks/${encodeURIComponent(message.taskId)}/stage-review?${tenant}`, {
          method: "POST",
          body: JSON.stringify({attemptId: stage.attemptId, stage: stage.stage, choice,
            ...(choice === 'REVISE' ? {correctedQuestion} : {})})
        });
        if (choice === 'REVISE') {
          if (task?.parentAttemptId !== stage.attemptId || !task?.attemptId || !task?.question) {
            throw new Error('后端没有确认接收更正后的需求。');
          }
          const run = Object.values(this.runningContexts || {}).find(context => context.taskId === message.taskId);
          applyTaskSnapshot(message, task, run);
        }
        if (choice === "STOP") {
          const index = this.messages.findIndex(item => item.id === message.id && item.taskId === message.taskId);
          if (index >= 0) {
            if (!this.question.trim()) {
              this.question = message.taskTitle || this.lastUserQuestion(this.messages.slice(0, index));
            }
            this.stageCorrectionMessageId = message.id;
            this.focusStageCorrection();
          }
        }
      } catch (error) {
        message.stageReviewError = error?.message || "阶段确认未能保存，请重试。";
        message.stageReviewSubmitting = "";
      }
    },
    focusStageCorrection() {
      const messageId = this.stageCorrectionMessageId;
      if (!messageId || this.composerBusy) return;
      this.stageCorrectionMessageId = "";
      if (this.messages.some(message => message.id === messageId)) {
        this.$refs.promptComposer?.focusComposer?.();
      }
    },
    handleMessageFeedback({ message, action } = {}) {
      const targetMessage = this.messages.find((item) => item.id === message?.id);
      const feedbackPayload = MESSAGE_FEEDBACK_PAYLOADS[action];
      if (!targetMessage?.taskId || !feedbackPayload || targetMessage.feedbackSubmitting || targetMessage.feedbackTime) {
        return;
      }

      const tenantId = this.effectiveTenantId();
      targetMessage.feedbackSubmitting = true;
      targetMessage.feedbackError = "";
      this.applyFeedbackToMessage(targetMessage, action, { feedbackTime: new Date().toISOString() }, feedbackPayload);
      targetMessage.feedbackSubmitting = false;
      this.messages = [...this.messages];

      const question = this.lastUserQuestion();
      this.emitActiveConversationSnapshot(question, this.conversationStatus || "completed");
      this.saveHistory(question, this.conversationStatus || "completed").catch((error) => {
        console.warn("Failed to persist feedback history snapshot", error);
      });

      submitAgentTaskFeedback(targetMessage.taskId, tenantId, {
        tenantId,
        userId: this.userId,
        ...feedbackPayload
      })
        .then((updatedTask) => {
          this.applyFeedbackToMessage(targetMessage, action, updatedTask, feedbackPayload);
          this.messages = [...this.messages];
        })
        .catch((error) => {
          targetMessage.feedbackError = error.message || "评价已记录，后台同步暂时失败";
          this.messages = [...this.messages];
        });
    },
    applyFeedbackToMessage(message, action, updatedTask = {}, fallback = {}) {
      message.feedbackAction = action || "";
      message.feedbackTime = updatedTask?.feedbackTime || new Date().toISOString();
      message.feedbackUseful = updatedTask?.feedbackUseful ?? fallback.useful;
      message.feedbackAdopted = updatedTask?.feedbackAdopted ?? fallback.adopted;
      message.feedbackResolved = updatedTask?.feedbackResolved ?? fallback.resolved;
      message.feedbackComment = updatedTask?.feedbackComment || fallback.comment || "";
      message.feedbackReasonCategory = updatedTask?.feedbackReasonCategory || fallback.reasonCategory || "";
      message.feedbackError = "";
    },
    ensureRunningAssistantMessage(messages, status) {
      if (!isRunningStatus(status)) {
        return messages;
      }
      if (messages.some((message) => message.role === "assistant" && message.streaming)) {
        return messages.map((message) => {
          if (message.role !== "assistant" || !message.streaming || message.steps?.length) {
            return message;
          }
          return {
            ...message,
            steps: initialExecutionSteps(this.selectedAgent?.name || "")
          };
        });
      }
      return [
        ...messages,
        this.createAssistantMessage({
          content: "",
          streaming: true,
          status: "running",
          steps: initialExecutionSteps(this.selectedAgent?.name || ""),
          restored: true
        })
      ];
    },
    applyResponseMetadata(response = {}, runContext = null) {
      const normalizedResponse = normalizeResponsePayload(response);
      const nextResponse = {
        sources: normalizedResponse.sources,
        toolTraces: normalizedResponse.toolTraces,
        visualizationSpec: normalizedResponse.visualizationSpec,
        uiResponse: normalizedResponse.uiResponse,
        evidencePremises: normalizedResponse.evidencePremises,
        knowledgeContext: normalizedResponse.knowledgeContext,
        debug: normalizedResponse.debug
      };
      if (runContext) {
        const previousHistoryId = runContext.historyId;
        const activeRun = this.isActiveRun(runContext);
        runContext.conversationId = normalizedResponse.conversationId || runContext.conversationId;
        if (normalizedResponse.conversationId && runContext.historyId !== normalizedResponse.conversationId) {
          runContext.historyId = normalizedResponse.conversationId;
          if (this.runningContexts[previousHistoryId]?.runId === runContext.runId) {
            delete this.runningContexts[previousHistoryId];
            this.runningContexts[runContext.historyId] = runContext;
          }
        }
        runContext.lastResponse = nextResponse;
        if (activeRun) {
          this.conversationId = runContext.conversationId || this.conversationId;
          this.historyId = runContext.historyId || this.historyId;
          this.lastResponse = nextResponse;
        }
        return;
      }
      this.conversationId = normalizedResponse.conversationId || this.conversationId;
      this.historyId = this.conversationId || this.historyId;
      this.lastResponse = nextResponse;
    },
    clearChat() {
      this.composerGeneration=(this.composerGeneration||0)+1;
      if (this.loading) {
        const lastUserMessage = [...this.messages].reverse().find((message) => message.role === "user");
        const backgroundContext = this.runningContexts[this.historyId];
        if (backgroundContext) {
          this.emitActiveConversationSnapshot(backgroundContext.question || lastUserMessage?.content || "", "running", backgroundContext);
        }
        this.activeRunId = "";
        this.loading = false;
      }
      this.question = "";
      this.composerAttachments=[];
      this.messages = [];
      this.analysisTree = emptyAnalysisTree();
      this.historyId = "";
      this.conversationId = "";
      this.conversationStatus = "completed";
      this.errorMessage = "";
      this.uploadNotice = "";
      this.contextImageAnalyses = [];
      this.pendingImageAnalysis = null;
      this.lastResponse = { ...EMPTY_RESPONSE };
      this.pendingMcpConfirmation = null;
      this.pendingMcpRequest = null;
      this.pendingMcpTaskId = "";
      this.confirmationRemember = "";
      this.restoredRunning = false;
      this.$emit("conversation-active", null);
    },
    async loadAgents() {
      this.agentsLoading = true;
      try {
        const payload = await fetchAuthorizedAgents();
        const models = Array.isArray(payload?.models) ? payload.models : [];
        this.codingModelOptions = models;
        this.defaultModelName = this.defaultModelFromOptions(models);
        const agents = Array.isArray(payload?.agents) ? payload.agents : [];
        this.agents = agents
          .filter((agent) => agent?.id && agent.marketStatus === "published")
          .sort((left, right) => {
            return String(left.name || left.id).localeCompare(String(right.name || right.id), "zh-CN");
          });
        if (this.selectedAgentId && !this.agents.some((agent) => agent.id === this.selectedAgentId)) {
          this.selectedAgentId = "";
        }
        this.selectDefaultAgentForNewConversation();
      } catch (error) {
        this.errorMessage = error.message || "Agent列表加载失败";
      } finally {
        this.agentsLoading = false;
      }
    },
    defaultModelFromOptions(models) {
      const first = models.find((model) => {
        const value = typeof model === "string" ? model : model?.value;
        return value && String(value).trim();
      });
      return String(typeof first === "string" ? first : first?.value || "").trim();
    },
    selectDefaultAgentForNewConversation() {
      if (this.selectedAgentId || this.historyId || this.hasConversation) {
        return;
      }
      const defaultAgent = this.agents.find((agent) => agent.id === this.preferredAgentId)
        || this.agents.find((agent) => agent?.defaultAgent);
      if (defaultAgent?.id) {
        this.selectedAgentId = defaultAgent.id;
      }
    },
    async handleUpload() {
      this.uploadError = "";
      this.uploadNotice = "";
      this.uploadForm = {
        ...this.uploadForm,
        date: this.uploadForm.date || todayString(),
        enableForAgent: !!this.selectedAgentId
      };
      this.uploadDialogOpen = true;
      await this.loadUploadCategories();
    },
    async loadUploadCategories() {
      this.uploadCategoriesLoading = true;
      try {
        const payload = await fetchResearchLibrary({ page: 1, pageSize: 1 });
        this.uploadCategories = payload?.categories || [];
        const options = this.uploadCategoryOptions;
        if (options.length && this.uploadForm.categoryMode !== "custom") {
          this.uploadForm.categoryMode = "existing";
          if (!this.uploadForm.category || !options.some((category) => category.name === this.uploadForm.category)) {
            this.uploadForm.category = options[0].name;
          }
        } else if (!options.length) {
          this.uploadForm.categoryMode = "custom";
          this.uploadForm.category = "";
        }
      } catch (error) {
        this.uploadCategories = [];
        this.uploadForm.categoryMode = "custom";
      } finally {
        this.uploadCategoriesLoading = false;
      }
    },
    resolveUploadCategory() {
      return String(
        this.uploadForm.categoryMode === "custom"
          ? this.uploadForm.newCategory
          : this.uploadForm.category
      ).trim();
    },
    openImageDialog() {
      this.imageUploadError = "";
      this.pendingImageAnalysis = null;
      this.imageForm = {
        ...defaultImageForm(),
        question: this.question || ""
      };
      this.imageDialogOpen = true;
    },
    closeImageDialog() {
      if (this.uploadingImage) {
        return;
      }
      this.imageDialogOpen = false;
      this.imageUploadError = "";
      this.pendingImageAnalysis = null;
      this.resetImagePicker();
    },
    triggerImageFilePicker() {
      this.$refs.chatImageFile?.click();
    },
    handleImageFileChange(event) {
      const file = event.target.files?.[0] || null;
      this.imageUploadError = "";
      this.pendingImageAnalysis = null;
      if (file && file.size > MAX_IMAGE_UPLOAD_SIZE) {
        this.imageForm.file = null;
        event.target.value = "";
        this.imageUploadError = "图片文件不能超过 10MB";
        return;
      }
      if (file && !String(file.type || "").startsWith("image/")) {
        this.imageForm.file = null;
        event.target.value = "";
        this.imageUploadError = "仅支持 png、jpg、jpeg、webp、gif 图片";
        return;
      }
      this.imageForm.file = file;
    },
    async uploadAndAnalyzeImage() {
      if (!this.imageForm.file) {
        this.imageUploadError = "请选择要解析的图片";
        return;
      }
      this.uploadingImage = true;
      this.imageUploadError = "";
      this.pendingImageAnalysis = null;
      try {
        const formData = new FormData();
        formData.append("file", this.imageForm.file);
        formData.append("tenantId", this.effectiveTenantId());
        const asset = await uploadChatImage(formData);
        const analysis = await analyzeChatImage({
          fileId: asset?.fileId,
          question: this.imageForm.question || this.question || "",
          mode: this.imageForm.mode || "auto",
          tenantId: this.effectiveTenantId(),
          modelName: this.selectedAgent?.modelName || this.defaultModelName || undefined
        });
        this.pendingImageAnalysis = analysis;
      } catch (error) {
        this.imageUploadError = error.message || "图片解析失败";
      } finally {
        this.uploadingImage = false;
      }
    },
    confirmImageContext() {
      if (!this.pendingImageAnalysis?.id) {
        return;
      }
      const exists = this.contextImageAnalyses.some((item) => item.id === this.pendingImageAnalysis.id);
      if (!exists) {
        this.contextImageAnalyses.push(this.pendingImageAnalysis);
      }
      this.uploadNotice = "图片分析已加入上下文，将随下一次提问进入当前 Agent。";
      this.imageDialogOpen = false;
      this.imageUploadError = "";
      this.pendingImageAnalysis = null;
      this.imageForm = defaultImageForm();
      this.resetImagePicker();
    },
    removeImageContext(analysisId) {
      this.contextImageAnalyses = this.contextImageAnalyses.filter((item) => item.id !== analysisId);
    },
    resetImagePicker() {
      const input = this.$refs.chatImageFile;
      if (input) {
        input.value = "";
      }
    },
    formatImageType(value) {
      const labels = {
        screenshot: "截图理解",
        document: "表格/文档图片",
        chart: "图表分析"
      };
      return labels[value] || value || "未知类型";
    },
    formatConfidence(value) {
      if (typeof value !== "number") {
        return "未知";
      }
      return `${Math.round(value * 100)}%`;
    },
    formatImageAnalysisSource(value) {
      const labels = {
        multimodal_llm: "当前多模态模型",
        tika_ocr_fallback: "OCR 回退"
      };
      return labels[value] || value || "未知来源";
    },
    closeUploadDialog() {
      if (this.uploadingDocument) {
        return;
      }
      this.uploadDialogOpen = false;
      this.uploadError = "";
    },
    triggerUploadFilePicker() {
      this.$refs.chatUploadFile?.click();
    },
    handleUploadFileChange(event) {
      const files = Array.from(event.target.files || []);
      const file = files[0] || null;
      this.uploadError = "";
      const validation = validateDocumentUploadSelection(files);
      if (!validation.valid) {
        this.uploadForm.file = null;
        this.uploadForm.files = [];
        event.target.value = "";
        this.uploadError = validation.message;
        return;
      }
      this.uploadForm.file = file;
      this.uploadForm.files = files;
      if (file && !this.uploadForm.title) {
        this.uploadForm.title = file.name.replace(/\.[^.]+$/, "");
      }
      if (file && files.length === 1) {
        this.uploadForm.documentType = inferDocumentType(file.name);
      } else if (files.length > 1) {
        this.uploadForm.title = "";
        this.uploadForm.documentType = "auto";
      }
    },
    async uploadChatDocument() {
      const files = this.uploadForm.files?.length ? this.uploadForm.files : (this.uploadForm.file ? [this.uploadForm.file] : []);
      const category = this.resolveUploadCategory();
      if (!files.length) {
        this.uploadError = "请选择要上传的文件";
        return;
      }
      const validation = validateDocumentUploadSelection(files);
      if (!validation.valid) {
        this.uploadError = validation.message;
        return;
      }
      if (!category) {
        this.uploadError = this.uploadForm.categoryMode === "custom" ? "请输入新分类名称" : "请选择文档分类";
        return;
      }
      this.uploadingDocument = true;
      this.uploadError = "";
      this.uploadNotice = "";
      const uploadRequestId = `upload-${uid()}`;
      const uploadController = new AbortController();
      this.documentUploadRequestId = uploadRequestId;
      this.documentUploadController = uploadController;
      try {
        const formData = new FormData();
        formData.append("source", this.uploadForm.source);
        formData.append("date", this.uploadForm.date);
        formData.append("tags", this.uploadForm.tags);
        formData.append("category", category);
        formData.append("documentType", this.uploadForm.documentType);
        let uploadedDocuments = [];
        if (files.length > 1) {
          uploadedDocuments = await uploadSearchDocumentsInBatches(formData, files, {
            signal: uploadController.signal,
            uploadRequestId
          });
        } else {
          formData.append("file", files[0]);
          formData.append("title", this.uploadForm.title);
          formData.set("tags", [category, this.uploadForm.tags].filter(Boolean).join(","));
          uploadedDocuments = [await uploadSearchDocument(formData, {
            signal: uploadController.signal,
            uploadRequestId
          })];
        }
        const documents = Array.isArray(uploadedDocuments) ? uploadedDocuments : [uploadedDocuments];
        const docIds = documents.map((document) => this.extractUploadedDocId(document)).filter(Boolean);
        const shouldBindAgent = this.uploadForm.enableForAgent && this.selectedAgentId;
        if (shouldBindAgent && docIds.length) {
          try {
            await Promise.all(docIds.map((docId) => this.enableDocumentForSelectedAgent(docId)));
            this.uploadNotice = `文档已上传 ${docIds.length} 个，并已启用到当前 Agent：${this.selectedAgent?.name || this.selectedAgentId}`;
          } catch (bindError) {
            this.uploadNotice = `文档已上传到文档库，但启用到当前 Agent 失败：${bindError.message || "绑定失败"}`;
          }
        } else {
          this.uploadNotice = docIds.length
            ? `文档已上传到文档库，共 ${docIds.length} 个。`
            : "文档已上传，但未能识别返回的文档 ID。";
        }
        this.resetUploadAfterSuccess();
      } catch (error) {
        this.uploadError = error?.name === "AbortError" ? "上传已终止。" : (error.message || "上传失败");
      } finally {
        if (this.documentUploadController === uploadController) {
          this.documentUploadController = null;
          this.documentUploadRequestId = "";
        }
        this.uploadingDocument = false;
      }
    },
    async terminateDocumentUpload() {
      if (!this.uploadingDocument || !this.documentUploadController) {
        return;
      }
      const uploadRequestId = this.documentUploadRequestId;
      const cancellation = cancelSearchDocumentUpload(uploadRequestId).catch(() => false);
      this.documentUploadController.abort();
      this.uploadError = "正在终止上传...";
      await cancellation;
    },
    resetUploadAfterSuccess() {
      this.uploadError = "";
      this.uploadForm = defaultUploadForm();
      const input = this.$refs.chatUploadFile;
      if (input) {
        input.value = "";
      }
    },
    extractUploadedDocId(document) {
      return document?.docId || document?.id || document?.documentId || "";
    },
    async enableDocumentForSelectedAgent(docId) {
      const agent = this.selectedAgent;
      if (!agent?.id || !docId) {
        return;
      }
      const nextDocumentIds = uniqueList([...(agent.boundDocumentIds || []), docId]);
      const updatedAgent = await updateWorkshopAgent(agent.id, this.agentToUpdatePayload(agent, nextDocumentIds));
      if (updatedAgent?.id) {
        this.agents = this.agents.map((item) => (item.id === updatedAgent.id ? updatedAgent : item));
      } else {
        this.agents = this.agents.map((item) =>
          item.id === agent.id
            ? {
                ...item,
                boundDocumentIds: nextDocumentIds,
                boundDocumentCount: nextDocumentIds.length
              }
            : item
        );
      }
      await this.loadAgents();
    },
    agentToUpdatePayload(agent, boundDocumentIds) {
      return {
        id: agent.id,
        name: agent.name,
        description: agent.description || "",
        usageScenarios: agent.usageScenarios || [],
        skillTags: agent.skillTags || [],
        defaultMode: agent.defaultMode || "agent_chat",
        modelName: agent.modelName || "",
        systemPrompt: agent.systemPrompt || "",
        firstUseGreeting: agent.firstUseGreeting || "",
        preferredToolPrefixes: agent.preferredToolPrefixes || [],
        boundMcpServiceIds: agent.boundMcpServiceIds || [],
        boundMcpToolNames: agent.boundMcpToolNames || [],
        boundDocumentIds,
        boundDocumentTags: agent.boundDocumentTags || [],
        toolConfigs: agent.toolConfigs || [],
        routingSettings: agent.routingSettings || {},
        quickQuestions: agent.quickQuestions || [],
        marketStatus: agent.marketStatus || "published"
      };
    },
    emitActiveConversationSnapshot(question, status = this.conversationStatus, runContext = null) {
      const context = runContext || this.createRunContext(question);
      question = runContext?.question || question;
      this.syncAnalysisNode(context, status);
      const active = !runContext || this.isActiveRun(runContext);
      const messages = this.serializeMessages(context.messages);
      this.syncChatRuntimeState(context, question, status, messages);
      this.$emit("conversation-active", {
        id: context.historyId,
        workspaceId: context.workspaceContext?.workspaceId,
        question,
        conversationId: context.conversationId,
        mode: context.mode,
        skillId: context.selectedAgentId || "",
        modelName: context.modelName || "",
        agentName: context.agentName || "",
        status,
        analysisTree: this.analysisTree,
        active,
        timestamp: Date.now(),
        messages
      });
    },
    syncChatRuntimeState(context = {}, question = "", status = "", messages = []) {
      const conversationId = context.conversationId || context.historyId || "";
      const assistantMessage = [...(Array.isArray(messages) ? messages : [])].reverse()
        .find((message) => message?.role === "assistant" && (message.taskId || message.streaming || isRuntimeStateActiveStatus(message.status)));
      const taskId = context.taskId || assistantMessage?.taskId || "";
      if (!conversationId && !taskId && !assistantMessage?.id) {
        return;
      }
      const entry = {
        conversationId,
        workspaceContext: context.workspaceContext || this.workspaceContext,
        messageId: assistantMessage?.id || "",
        taskId,
        question,
        agentName: context.agentName || assistantMessage?.agentName || "",
        modelName: context.modelName || assistantMessage?.modelName || "",
        status,
        streaming: !!assistantMessage?.streaming || isRuntimeStateActiveStatus(status),
        lastEventSequence: Number(context.lastSequence || assistantMessage?.lastEventSequence || 0),
        executionSnapshot: assistantMessage?.executionSnapshot,
        runtimeHeartbeat: assistantMessage?.runtimeHeartbeat,
        taskTitle: assistantMessage?.taskTitle,
        steps: Array.isArray(assistantMessage?.steps) ? assistantMessage.steps : []
      };
      if (isRuntimeStateActiveStatus(status)) {
        upsertChatRuntimeState(entry);
        return;
      }
      clearChatRuntimeState(entry);
    },
    async saveHistory(question, status = this.conversationStatus, runContext = null) {
      const context = runContext || this.createRunContext(question);
      question = runContext?.question || question;
      if (!context.historyId || !question) {
        return;
      }
      this.syncAnalysisNode(context, status);
      const active = !runContext || this.isActiveRun(runContext);
      const messages = this.serializeMessages(context.messages);
      this.syncChatRuntimeState(context, question, status, messages);
      try {
        const history = await saveConversationHistory({
          historyId: context.conversationId || context.historyId,
          workspaceContext: context.workspaceContext || this.workspaceContext,
          tenantId: this.effectiveTenantId(),
          userId: this.userId,
          question: boundQuestionForPersistence(question),
          conversationId: context.conversationId,
          mode: context.mode,
          skillId: context.selectedAgentId || "",
          modelName: context.modelName || "",
          agentName: context.agentName || "",
          status,
          analysisTree: compactAnalysisTreeForPersistence(this.analysisTree),
          messages
        });
        this.$emit("history-saved", {
          history,
          workspaceId: context.workspaceContext?.workspaceId,
          activeHistoryId: active ? context.conversationId || context.historyId : "",
          activeStatus: active ? status : ""
        });
      } catch (error) {
        this.$emit("history-saved", {
          history: null,
          workspaceId: context.workspaceContext?.workspaceId,
          activeHistoryId: active ? context.conversationId || context.historyId : "",
          activeStatus: active ? status : ""
        });
      }
    },
    deleteMessage(message) {
      if (!this.conversationId || !message?.id || message.streaming || this.loading) return;
      this.deleteMessageCandidate = message;
      this.$nextTick(() => this.$refs.deleteMessageCancel?.focus());
    },
    async handleVisualizationPreference({ message, slot, preference } = {}) {
      if (!this.conversationId || !message?.id || !preference) return;
      const normalizedSlot = slot || "attachment";
      const spec = message.visualizationSpec || {};
      const ui = { ...(spec.ui || {}) };
      ui.userPreferences = {
        ...(ui.userPreferences || {}),
        [normalizedSlot]: { ...(ui.userPreferences?.[normalizedSlot] || {}), ...(preference || {}) }
      };
      preference = ui.userPreferences[normalizedSlot];
      message.visualizationSpec = { ...spec, ui };
      try {
        this._visualizationPreferenceSaves ||= new Map();
        const key = `${this.conversationId}:${message.id}`;
        const conversationId = this.conversationId;
        const tenantId = this.effectiveTenantId();
        const previous = this._visualizationPreferenceSaves.get(key) || Promise.resolve();
        const saved = previous.catch(() => {}).then(() => saveVisualizationPreference(conversationId, message.id, {
          slot: normalizedSlot,
          view: preference.view,
          chartType: preference.chartType || "",
          settings: Object.fromEntries(['xKey', 'yKey', 'groupKey', 'selectedColumns']
            .filter(key => key in preference).map(key => [key, preference[key]]))
        }, tenantId));
        this._visualizationPreferenceSaves.set(key, saved);
        await saved;
        if (this._visualizationPreferenceSaves.get(key) === saved) this._visualizationPreferenceSaves.delete(key);
      } catch (error) {
        this.errorMessage = error?.message || "图表显示偏好保存失败";
      }
    },
    closeDeleteMessageDialog() {
      if (!this.deleteMessagePending) {
        this.deleteMessageCandidate = null;
      }
    },
    async confirmDeleteMessage() {
      const message = this.deleteMessageCandidate;
      if (!this.conversationId || !message?.id || message.streaming || this.loading || this.deleteMessagePending) return;
      this.errorMessage = "";
      this.deleteMessagePending = true;
      try {
        await deleteConversationMessage(this.conversationId, message.id, this.effectiveTenantId());
        this.messages = this.messages.filter((item) => item.id !== message.id);
        const context = this.runningContexts[this.historyId];
        if (context) context.messages = context.messages.filter((item) => item.id !== message.id);
        this.deleteMessageCandidate = null;
        this.emitActiveConversationSnapshot(
          this.lastUserQuestion(this.messages), this.conversationStatus || "completed");
      } catch (error) {
        this.errorMessage = error.message || "回答删除失败";
      } finally {
        this.deleteMessagePending = false;
      }
    },
    restoreConversation(conversation) {
      this.composerGeneration=(this.composerGeneration||0)+1;
      this.composerAttachments=[];
      conversation = mergeChatRuntimeState(conversation || {}, this.workspaceContext);
      const runningContext = conversation?.id ? this.runningContexts[conversation.id] : null;
      if (runningContext) {
        this.question = "";
        this.historyId = runningContext.historyId;
        this.conversationId = runningContext.conversationId || "";
        this.selectedAgentId = runningContext.selectedAgentId || "";
        this.conversationStatus = "running";
        this.messages = runningContext.messages;
        this.analysisTree = normalizeAnalysisTree(runningContext.analysisTree || this.analysisTree);
        this.lastResponse = runningContext.lastResponse || { ...EMPTY_RESPONSE };
        this.errorMessage = "";
        this.loading = true;
        this.activeRunId = runningContext.runId;
        this.restoredRunning = false;
        this.emitActiveConversationSnapshot(runningContext.question || conversation.question || "", "running", runningContext);
        this.scrollMessages();
        return;
      }

      if (this.loading && conversation.id === this.historyId) {
        const lastUserMessage = [...this.messages].reverse().find((message) => message.role === "user");
        this.emitActiveConversationSnapshot(lastUserMessage?.content || conversation.question || "", "running");
        this.$emit("conversation-active", { id: this.historyId, workspaceId: this.workspaceContext?.workspaceId });
        this.scrollMessages();
        return;
      }

      if (this.loading && conversation.id !== this.historyId) {
        const lastUserMessage = [...this.messages].reverse().find((message) => message.role === "user");
        const backgroundContext = this.runningContexts[this.historyId];
        if (backgroundContext) {
          this.emitActiveConversationSnapshot(backgroundContext.question || lastUserMessage?.content || "", "running", backgroundContext);
        }
        this.activeRunId = "";
        this.loading = false;
      }

      const rawStatus = normalizeStatus(conversation.status, Array.isArray(conversation.messages) ? conversation.messages : []);
      const normalizedMessages = normalizeMessages(conversation.messages, rawStatus);
      const status = resolvedRestoreStatus(rawStatus, normalizedMessages, false, isRecentConversationTimestamp(conversation.timestamp));
      const messages = isRunningStatus(status)
        ? this.ensureRunningAssistantMessage(normalizedMessages, status)
        : stripStaleRunningMessages(normalizedMessages);
      this.question = "";
      this.historyId = conversation.id || "";
      this.conversationId = conversation.conversationId || "";
      this.selectedAgentId = conversation.skillId || "";
      this.conversationStatus = normalizeStatus(status, messages);
      this.messages = messages;
      const savedTree = normalizeAnalysisTree(conversation.analysisTree);
      this.analysisTree = savedTree.nodes.length ? savedTree : analysisTreeFromMessages(messages);
      this.errorMessage = "";
      this.loading = false;
      this.activeRunId = "";
      this.restoredRunning = false;
      const lastAssistantMessage = [...messages].reverse().find((message) => message.role === "assistant");
      this.lastResponse = {
        sources: Array.isArray(lastAssistantMessage?.sources) ? lastAssistantMessage.sources : [],
        toolTraces: Array.isArray(lastAssistantMessage?.traces) ? lastAssistantMessage.traces : []
      };
      const restoredQuestion = conversation.question || this.lastUserQuestion(messages);
      this.$emit("conversation-active", {
        id: this.historyId,
        question: restoredQuestion,
        workspaceId: this.workspaceContext?.workspaceId,
        conversationId: this.conversationId,
        mode: this.selectedAgentId ? this.agentInteractionMode() : "llm_chat",
        skillId: this.selectedAgentId || "",
        modelName: conversation.modelName || lastAssistantMessage?.modelName || "",
        agentName: lastAssistantMessage?.agentName || "",
        status: this.conversationStatus,
        analysisTree: this.analysisTree,
        active: true,
        timestamp: Date.now(),
        messages: this.serializeMessages(messages)
      });
      if (isRunningStatus(status)) {
        this.resumeRestoredConversationRun(conversation, messages, restoredQuestion);
      } else {
        // Finished conversations may contain a persistence-trimmed event list too.
        // Read receipts only; do not register or resume a running task.
        for (const message of messages.filter(item => item.role === 'assistant' && item.taskId
          && item.memoryContext?.taskOrigin !== 'studio-coding')) {
          this.refreshAgentTaskSteps(message.taskId, this.effectiveTenantId(),
            { replayFromStart: true, historyReplayOnly: true, messages, status: message.status, question: restoredQuestion }, message, restoredQuestion)
            .then(terminalEvent => {
              if (message !== lastAssistantMessage || this.historyId !== conversation.id || this.loading) return;
              if (terminalEvent && isTerminalAgentTaskSnapshot(message.executionSnapshot)
                  && this.conversationStatus !== message.status) {
                this.conversationStatus = message.status;
                this.emitActiveConversationSnapshot(restoredQuestion, message.status);
                return this.saveHistory(restoredQuestion, message.status);
              }
              // Persisted UI failures may predate a backend retry. Reattach to
              // the existing task after reconciliation; never submit a new task.
              if (isActiveAgentTaskStatus(message.executionSnapshot?.canonicalState)) {
                this.resumeRestoredConversationRun(conversation, messages, restoredQuestion);
              }
            });
        }
      }
      this.scrollMessages();
    },
    resumeRestoredConversationRun(conversation = {}, messages = [], question = "") {
      const assistantMessage = [...messages].reverse().find((message) => message.role === "assistant" && (message.taskId || message.streaming || message.status === "running" || message.status === "streaming"));
      if (!assistantMessage) {
        return;
      }
      // Studio history is a projection of its own durable Coding task. The Agent
      // task polling endpoint cannot resume it or create a second generation.
      if (assistantMessage.memoryContext?.taskOrigin === 'studio-coding') return;
      const runContext = shallowReactive({
        runId: uid(),
        historyId: conversation.id || this.historyId,
        question: question || conversation.question || this.lastUserQuestion(messages),
        conversationId: conversation.conversationId || conversation.id || this.conversationId,
        selectedAgentId: conversation.skillId || this.selectedAgentId || "",
        agentName: assistantMessage.agentName || conversation.agentName || "",
        modelName: assistantMessage.modelName || conversation.modelName || "",
        mode: conversation.mode || (conversation.skillId ? "agent_chat" : "llm_chat"),
        status: "running",
        messages,
        analysisNodeId: assistantMessage.analysisNodeId || "",
        analysisParentNodeId: assistantMessage.analysisParentNodeId || "",
        analysisSourceMessageId: assistantMessage.analysisSourceMessageId || "",
        analysisSelection: assistantMessage.analysisSelection || null,
        analysisTree: this.analysisTree,
        lastResponse: {
          sources: Array.isArray(assistantMessage.sources) ? assistantMessage.sources : [],
          toolTraces: Array.isArray(assistantMessage.traces) ? assistantMessage.traces : [],
          visualizationSpec: assistantMessage.visualizationSpec || null,
          uiResponse: assistantMessage.uiResponse || null,
          evidencePremises: Array.isArray(assistantMessage.evidencePremises) ? assistantMessage.evidencePremises : [],
          debug: assistantMessage.debug || null
        },
        taskId: assistantMessage.taskId || restorableTaskId(messages)
      });
      runContext.replayFromStart = true;
      this.runningContexts[runContext.historyId] = runContext;
      this.loading = true;
      this.activeRunId = runContext.runId;
      this.conversationStatus = "running";
      assistantMessage.streaming = true;
      assistantMessage.status = "running";
      assistantMessage.steps = assistantMessage.steps?.length ? assistantMessage.steps : initialExecutionSteps(runContext.agentName);
      this.messages = [...messages];
      this.resumeRestoredAgentTask(runContext, assistantMessage);
    },
    async findActiveTaskIdForRestoredRun(runContext = {}) {
      try {
        const summary = await fetchAgentRuntimeSummary({
          tenantId: this.effectiveTenantId(),
          latestLimit: 50
        });
        const tasks = Array.isArray(summary?.latestTasks) ? summary.latestTasks : [];
        const sessionIds = new Set([runContext.conversationId, runContext.historyId].filter(Boolean));
        const question = String(runContext.question || "").trim();
        const sessionTask = tasks.find((item) =>
          item?.taskId
          && isActiveAgentTaskStatus(item.status)
          && sessionIds.has(item.sessionId)
        );
        const task = sessionTask || tasks.find((item) =>
          item?.taskId
          && isActiveAgentTaskStatus(item.status)
          && question
          && String(item.question || "").trim() === question
        );
        return task?.taskId || "";
      } catch (error) {
        return "";
      }
    },
    async resumeRestoredAgentTask(runContext, assistantMessage) {
      const query = runContext.question || this.lastUserQuestion(runContext.messages);
      let taskId = runContext.taskId || assistantMessage.taskId || "";
      if (!taskId) {
        taskId = await this.findActiveTaskIdForRestoredRun(runContext);
      }
      if (!taskId) {
        assistantMessage.streaming = false;
        assistantMessage.status = String(assistantMessage.content || "").trim() ? "completed" : "empty";
        if (this.isActiveRun(runContext)) {
          this.loading = false;
          this.activeRunId = "";
          this.conversationStatus = "completed";
          this.messages = [...runContext.messages];
        }
        this.removeRunContext(runContext);
        await this.saveHistory(query, "completed", runContext);
        return;
      }
      runContext.taskId = taskId;
      assistantMessage.taskId = taskId;
      try {
        const snapshot = await fetchAgentTaskSnapshot(taskId, this.effectiveTenantId());
        if (isTerminalAgentTaskSnapshot(snapshot)) {
          const terminalEvent = await this.refreshAgentTaskSteps(
            taskId, this.effectiveTenantId(), runContext, assistantMessage, query);
          const terminalStatus = terminalUiStatus({ type: "STATUS", status: snapshot.status || snapshot.canonicalState });
          restorePublishedAnswer(assistantMessage, terminalEvent, snapshot);
          Object.assign(assistantMessage, finalizeExecutionUi(assistantMessage, terminalStatus));
          runContext.status = terminalStatus;
          if (this.isActiveRun(runContext)) {
            this.loading = false;
            this.activeRunId = "";
            this.conversationStatus = terminalStatus;
            this.messages = [...runContext.messages];
          }
          this.removeRunContext(runContext);
          await this.saveHistory(query, terminalStatus, runContext);
          return;
        }
        // The snapshot is a high-water mark. History and the event cursor are
        // restored together by refreshAgentTaskSteps before the stream opens.
        applyTaskSnapshot(assistantMessage, snapshot, runContext);
      } catch (error) {
        // Snapshot reconciliation is best-effort; the ordered event stream remains available.
      }
      this.emitActiveConversationSnapshot(query, "running", runContext);
      await this.saveHistory(query, "running", runContext);
      const refreshSteps = () => this.refreshAgentTaskSteps(taskId, this.effectiveTenantId(), runContext, assistantMessage, query);
      try {
        let event = await refreshSteps();
        try {
          event ??= await this.waitForAgentTaskEventStream(
            taskId, this.effectiveTenantId(), runContext, assistantMessage, query);
        } catch (streamError) {
          if (isAgentTaskPollingStopped(streamError)) throw streamError;
          event = await this.waitForAgentTaskResult(
            taskId,
            this.effectiveTenantId(),
            refreshSteps,
            () => this.isRunTracked(runContext)
          );
        }
        await refreshSteps();
        const finalStatus = await this.applyRestoredAgentTaskEvent(event, runContext, assistantMessage, query);
        await this.saveHistory(query, finalStatus, runContext);
      } catch (error) {
        if (isAgentTaskPollingStopped(error)) {
          return;
        }
        if (this.isActiveRun(runContext)) {
          this.errorMessage = error.message || "恢复运行状态失败";
        }
      } finally {
        if (!this.pendingMcpConfirmation) {
          this.removeRunContext(runContext);
        }
        if (this.isActiveRun(runContext)) {
          this.loading = false;
          this.activeRunId = "";
          this.scrollMessages();
        }
      }
    },
    async applyRestoredAgentTaskEvent(event, runContext, assistantMessage, query = "") {
      const eventPayload = parseJsonPayload(event?.payload);
      const eventType = String(event?.type || "").toUpperCase();
      const eventStatus = String(event?.status || "").toUpperCase();
      const response = eventPayload || {};
      const normalizedResponse = normalizeResponsePayload(response);
      let finalStatus = "completed";
      let finalContent = "";
      const terminalStatus = terminalUiStatus(event);

      if (eventType === "NEEDS_CONFIRMATION" || eventStatus === "WAIT_CONFIRMATION") {
        this.applyResponseMetadata(response, runContext);
        this.captureMcpConfirmation(response, query, null, runContext.taskId || "");
        finalContent = "已完成执行计划，等待权限确认后继续。";
        assistantMessage.status = "waiting";
        finalStatus = "pending";
      } else if (terminalStatus === "cancelled") {
        finalContent = "";
        assistantMessage.status = "cancelled";
        finalStatus = "cancelled";
      } else if (terminalStatus === "failed") {
        this.applyResponseMetadata(response, runContext);
        finalContent = TASK_FAILURE_NOTICE;
        assistantMessage.status = "failed";
        finalStatus = "failed";
      } else if (terminalStatus === "partial" || terminalStatus === "empty") {
        const resultStatus = terminalStatus;
        this.applyResponseMetadata(response, runContext);
        finalContent = normalizedResponse.answer || (resultStatus === "empty"
          ? "本次执行已结束，但没有产生可展示的回答或结果产物。"
          : "本次执行已完成，并获取到部分工具结果或中间产物，但没有生成最终回答。");
        assistantMessage.status = resultStatus;
        finalStatus = resultStatus;
      } else {
        this.applyResponseMetadata(response, runContext);
        finalContent = normalizedResponse.answer || response.answer || response.message || "后端没有返回有效回答，请检查模型服务或 Agent 配置后重试。";
        assistantMessage.status = "completed";
      }

      assistantMessage.timestamp = response.timestamp || event?.createTime || Date.now();
      assistantMessage.latencyMs = response.latencyMs || event?.latencyMs;
      if (["failed", "partial", "empty", "cancelled"].includes(finalStatus)) {
        retainTaskResults(assistantMessage, normalizedResponse, finalStatus, finalContent);
      } else {
        assistantMessage.sources = runContext.lastResponse.sources;
        assistantMessage.traces = runContext.lastResponse.toolTraces;
        assistantMessage.visualizationSpec = runContext.lastResponse.visualizationSpec;
        assistantMessage.uiResponse = runContext.lastResponse.uiResponse;
        assistantMessage.evidencePremises = runContext.lastResponse.evidencePremises;
        assistantMessage.knowledgeContext = runContext.lastResponse.knowledgeContext;
        assistantMessage.content = finalContent;
      }
      assistantMessage.streaming = false;
      if (this.isActiveRun(runContext)) {
        this.conversationStatus = finalStatus;
        this.messages = [...runContext.messages];
        this.emitActiveConversationSnapshot(query, finalStatus, runContext);
        this.scrollMessages();
      }
      return finalStatus;
    },
    scrollMessages({follow = false} = {}) {
      const currentPanel = this.$refs?.messageList?.$el;
      if (follow && currentPanel && currentPanel.scrollHeight - currentPanel.scrollTop - currentPanel.clientHeight >= 48) return;
      this.$nextTick(() => {
        const panel = this.$refs.messageList?.$el;
        if (panel) {
          panel.scrollTop = panel.scrollHeight;
        }
      });
    },
    captureMcpConfirmation(response = {}, query = "", requestPayload = null, taskId = "") {
      const confirmation = this.findMcpConfirmation(response);
      if (!confirmation?.token) {
        return;
      }
      const expiredAt = this.resolveConfirmationExpiredAt(response, confirmation);
      this.pendingMcpConfirmation = confirmation;
      this.pendingMcpRequest = {
        query,
        requestPayload: requestPayload ? JSON.parse(JSON.stringify(requestPayload)) : null,
        taskId
      };
      this.pendingMcpTaskId = taskId || "";
      this.pendingMcpExpiredAt = expiredAt;
      this.confirmationRemember = "";
      this.startConfirmationTimer();
    },
    findMcpConfirmation(response = {}) {
      const normalizedResponse = normalizeResponsePayload(response);
      const traces = normalizedResponse.toolTraces;
      for (const trace of traces) {
        const runtime = trace?.runtimeMetadata || {};
        if (runtime.outcome === "confirmation_required" && runtime.confirmation) {
          return runtime.confirmation;
        }
      }
      const agentSteps = response?.metadata?.agent?.plannerSteps || response?.metadata?.plannerSteps || [];
      for (const step of Array.isArray(agentSteps) ? agentSteps : []) {
        const confirmation = step?.runtime?.confirmation || step?.confirmation;
        if (confirmation?.token) {
          return confirmation;
        }
      }
      return null;
    },
    resolveConfirmationExpiredAt(response = {}, confirmation = {}) {
      const value = confirmation.expiredAt || response.expiredAt || response.confirmExpiredAt;
      const timestamp = value ? new Date(value).getTime() : NaN;
      if (Number.isFinite(timestamp) && timestamp > Date.now()) {
        return new Date(timestamp).toISOString();
      }
      return new Date(Date.now() + 600000).toISOString();
    },
    startConfirmationTimer() {
      this.clearConfirmationTimer();
      this.confirmationNow = Date.now();
      this.confirmationTimerId = window.setInterval(() => {
        this.confirmationNow = Date.now();
        if (this.pendingMcpConfirmation && this.pendingMcpRemainingMs <= 0) {
          this.handleMcpConfirmationTimeout();
        }
      }, 1000);
    },
    clearConfirmationTimer() {
      if (this.confirmationTimerId) {
        window.clearInterval(this.confirmationTimerId);
        this.confirmationTimerId = null;
      }
    },
    formatConfirmationParameters(parameters = {}) {
      try {
        return JSON.stringify(parameters || {}, null, 2);
      } catch (error) {
        return String(parameters || "");
      }
    },
    cancelMcpConfirmation() {
      this.clearConfirmationTimer();
      this.pendingMcpConfirmation = null;
      this.pendingMcpRequest = null;
      this.pendingMcpTaskId = "";
      this.pendingMcpExpiredAt = "";
      this.confirmationRemember = "";
    },
    async handleMcpConfirmationTimeout() {
      const taskId = this.pendingMcpTaskId || this.pendingMcpRequest?.taskId || "";
      if (!taskId || this.loading) {
        this.cancelMcpConfirmation();
        return;
      }
      try {
        await killRuntimeTask(taskId, this.effectiveTenantId());
        await this.handleAgentTaskCancelled({
          taskId,
          tenantId: this.effectiveTenantId(),
          message: "该操作超过 3 分钟未确认，任务已自动取消。",
          status: "KILLED"
        });
      } catch (error) {
        this.errorMessage = error.message || "确认超时取消任务失败";
      } finally {
        this.cancelMcpConfirmation();
      }
    },
    async denyMcpConfirmation() {
      const taskId = this.pendingMcpTaskId || this.pendingMcpRequest?.taskId || "";
      if (taskId) {
        try {
          await apiRequest(`/agent/tasks/runtime/tasks/${encodeURIComponent(taskId)}/reject?tenantId=${encodeURIComponent(this.userId)}`, {
            method: "POST",
            body: JSON.stringify({ userId: this.userId })
          });
        } catch (error) {
          this.errorMessage = error.message || "取消任务失败";
        }
      }
      this.cancelMcpConfirmation();
    },
    async confirmMcpExecution() {
      if (!this.pendingMcpConfirmation?.token || !this.pendingMcpRequest?.requestPayload || this.loading) {
        return;
      }
      const query = this.pendingMcpRequest.query;
      const requestPayload = JSON.parse(JSON.stringify(this.pendingMcpRequest.requestPayload));
      requestPayload.resumeTaskId = this.pendingMcpTaskId || this.pendingMcpRequest.taskId || "";
      requestPayload.toolInput = {
        ...(requestPayload.toolInput || {}),
        mcpConfirmation: {
          token: this.pendingMcpConfirmation.token,
          approved: true,
          decision: this.confirmationRemember === "tool_deny" ? "deny" : "allow_once",
          remember: this.confirmationRemember || undefined
        }
      };
      const confirmingToken = this.pendingMcpConfirmation.token;
      this.clearConfirmationTimer();

      const runContext = shallowReactive(this.createRunContext(query));
      runContext.messages = this.messages;
      this.runningContexts[runContext.historyId] = runContext;
      this.loading = true;
      this.activeRunId = runContext.runId;
      this.conversationStatus = "running";
      try {
        const answerState = await this.requestAssistantAnswer(query, requestPayload, runContext);
        if (answerState?.waitingConfirmation) {
          runContext.status = "pending";
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = "pending";
          }
          this.emitActiveConversationSnapshot(query, "pending", runContext);
          await this.saveHistory(query, "pending", runContext);
          return;
        }
        if (this.pendingMcpConfirmation?.token === confirmingToken) {
          this.cancelMcpConfirmation();
        }
        if (answerState?.cancelled) {
          runContext.status = "cancelled";
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = "cancelled";
          }
          this.emitActiveConversationSnapshot(query, "cancelled", runContext);
          await this.saveHistory(query, "cancelled", runContext);
          return;
        }
        if (answerState?.partial || answerState?.empty) {
          const resultStatus = answerState.empty ? "empty" : "partial";
          runContext.status = resultStatus;
          if (this.isActiveRun(runContext)) {
            this.conversationStatus = resultStatus;
          }
          this.emitActiveConversationSnapshot(query, resultStatus, runContext);
          await this.saveHistory(query, resultStatus, runContext);
          return;
        }
        runContext.status = "completed";
        if (this.isActiveRun(runContext)) {
          this.conversationStatus = "completed";
        }
        this.emitActiveConversationSnapshot(query, "completed", runContext);
        await this.saveHistory(query, "completed", runContext);
      } catch (error) {
        if (isAgentTaskPollingStopped(error)) {
          return;
        }
        runContext.status = "failed";
        if (this.pendingMcpConfirmation?.token === confirmingToken) {
          this.startConfirmationTimer();
        }
        if (this.isActiveRun(runContext)) {
          this.errorMessage = `${error.message || "MCP confirmation execution failed"}，待确认操作仍保留，可重试。`;
          this.conversationStatus = "pending";
        }
      } finally {
        if (!this.pendingMcpConfirmation) {
          this.removeRunContext(runContext);
        }
        if (this.isActiveRun(runContext)) {
          this.loading = false;
          this.activeRunId = "";
          this.scrollMessages();
        }
      }
    },
    async killActiveRun() {
      const runContext = this.activeRunContext;
      const taskId = runContext?.taskId || this.pendingMcpTaskId || this.pendingMcpRequest?.taskId || "";
      if (!taskId || this.stoppingTaskIds?.includes(taskId)) return;
      this.stoppingTaskIds = [...(this.stoppingTaskIds || []), taskId];
      const targetContext = runContext || this.createRunContext(this.pendingMcpRequest?.query || "");
      const stillVisible = () => this.historyId === targetContext.historyId
        && (!this.activeRunContext || this.activeRunContext.runId === targetContext.runId);
      let terminalConfirmed = false;
      try {
        const tenantId = this.effectiveTenantId();
        const snapshot = await killRuntimeTask(taskId, tenantId);
        if (!isTerminalAgentTaskSnapshot(snapshot)) throw new Error("后端尚未确认任务停止。");
        terminalConfirmed = true;
        targetContext.taskEventStreamController?.abort();
        const status = terminalUiStatus({status: snapshot.status || snapshot.canonicalState});
        if (status === "cancelled") {
          this.markContextCancelled(targetContext, "当前会话已停止。");
        } else {
          const message = [...targetContext.messages].reverse()
            .find(item => item.role === "assistant" && item.taskId === taskId);
          if (message) {
            const replay = { ...targetContext, replayFromStart: true, historyReplayOnly: true };
            const event = await this.refreshAgentTaskSteps(taskId, tenantId, replay, message, targetContext.question);
            restorePublishedAnswer(message, event, snapshot);
            Object.assign(message, finalizeExecutionUi(message, status));
          }
          targetContext.status = status;
        }
        if (stillVisible()) {
          this.messages = targetContext.messages;
          this.conversationStatus = status;
          this.errorMessage = "";
        }
        this.emitActiveConversationSnapshot(targetContext.question || "", status, targetContext);
        await this.saveHistory(targetContext.question || "", status, targetContext);
      } catch (error) {
        if (stillVisible()) this.errorMessage = "暂未确认任务停止，请稍后重试。";
      } finally {
        this.stoppingTaskIds = this.stoppingTaskIds.filter(id => id !== taskId);
        if (terminalConfirmed && runContext) this.removeRunContext(runContext);
        if (terminalConfirmed && stillVisible()) {
          this.cancelMcpConfirmation();
          this.loading = false;
          this.activeRunId = "";
          this.scrollMessages();
        }
      }
    }
  }
};
