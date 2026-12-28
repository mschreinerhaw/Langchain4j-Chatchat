import { reportNumbers } from '../utils/reportNumbers.js';
import { withoutStopNotice } from "../utils/agentTaskTerminalEvents";
import StageReviewCard from "../../components/StageReviewCard.vue";
import NativeQuestionForm from '../../components/NativeQuestionForm.vue';
import OpenCodeActivityLog from '../../components/OpenCodeActivityLog.vue';
import LiveAnalysisPreview from '../../components/LiveAnalysisPreview.vue';
import ChatAttachmentCards from '../../components/ChatAttachmentCards.vue';
import JsonResultPreview from '../../components/JsonResultPreview.vue';
import { parseAnalysisResult } from './JsonResultPreview.js';
import MarkdownIt from "markdown-it";
import { linkKnowledgeCitations, knowledgeCitationId } from "../utils/knowledgeCitations.js";
import { Check, ChevronDown, ChevronRight, CircleCheck, CircleX, Copy, FileDown, Trash2, X } from "@lucide/vue";
import ResponseReferences from "../../components/ResponseReferences.vue";
import ReportMarkdown from "../../components/ReportMarkdown.vue";
import HtmlReportFrame from "../../components/HtmlReportFrame.vue";
import ExplorationDataTable from "../../components/ExplorationDataTable.vue";
import { computed, defineAsyncComponent } from "vue";
import chartAnalysisMixin from "./ChatMessageListChartAnalysis.js";
import {
  extractDocumentSearchPagesFromTraces,
  extractWebCitationPages,
  extractWebSearchPagesFromTraces,
  inlineWebCitationLinks,
  stripWebCitationMarkersFromHtml
} from "../utils/webReferences.js";
import { selectCompleteMessageContent } from "../utils/messageContentSelection.js";
import { answerPdfFileName, exportRenderedAnswerToPdf } from "../utils/answerPdfExport.js";
import { apiRequest, getStoredAuthSession } from "../../services/api.js";
import { requestedOpenPage } from "../../services/portalLogin.js";
import ReportFiles from "../../components/ReportFiles.vue";
import AssetDataPreview from "../../components/AssetDataPreview.vue";
import { enhanceResultTables as enhanceSharedResultTables } from "../utils/resultTableEnhancer.js";
import { stripInternalDocumentRefs as stripInternalDisplayMetadata } from "../utils/internalDocumentRefs.js";
import { normalizeMarkdownTables } from "../utils/markdownTableNormalizer.js";
import { unwrapMarkdownDocument } from "../utils/markdownDocument.js";
import { collapseRecordCoverageEvidenceHtml } from "../utils/recordCoverageEvidence.js";
import { archivePath, chatReportImageScope, imagePath, nativeReportImages, reportImagePlaceholder } from "../utils/chatReportImages.js";
import { BUSINESS_STEPS, REVIEW_STAGES, businessEventPresentation, businessTaskProgress,
  executionWorkbench as projectExecutionWorkbench, executionStatusLabel, stageReviewCards, userEventTimeline,
  latestOpenCodeAnalysisOutput, openCodeActivity, openCodeReceipt, publicAnalysisPreviewText, publicPlanningError, userFacingTimelineActivity } from "../utils/runtimeObservationPresentation.js";

const markdown = new MarkdownIt({
  html: false,
  linkify: true,
  typographer: true,
  breaks: true
});
markdown.use(reportNumbers);
const defaultMarkdownImage = markdown.renderer.rules.image;
markdown.renderer.rules.image = (tokens, index, options, env, renderer) => env.nativeReportImages
  ? reportImagePlaceholder(tokens, index) : defaultMarkdownImage(tokens, index, options, env, renderer);
const liveReportMarkdown = new MarkdownIt({html: false, linkify: false}).disable(['link', 'autolink']);
liveReportMarkdown.use(reportNumbers);
liveReportMarkdown.renderer.rules.image = reportImagePlaceholder;
const PythonVisualReport=defineAsyncComponent(()=>import("../../components/PythonVisualReport.vue"));
const KnowledgeCitationDialog=defineAsyncComponent(()=>import("../../components/KnowledgeCitationDialog.vue"));
const EnterpriseUiArtifactRenderer = defineAsyncComponent(() => import("../../components/EnterpriseUiArtifactRenderer.vue"));
const FENCE_RE = /^(\s*)(`{3,}|~{3,})(\s*)([A-Za-z0-9_-]*)\s*$/;
const STAGE_REPLAY_INTERVAL_MS = 32;
const STAGE_REPLAY_MIN_CHARS = 48;

function stageSectionLength(section) {
  return section.text.length + (section.queryResult || section.interaction ? STAGE_REPLAY_MIN_CHARS : 0);
}
const SQL_START_RE = /^\s*(CREATE|WITH|SELECT|INSERT|UPDATE|DELETE|MERGE|ALTER|DROP|TRUNCATE|SET)\b/i;
const SQL_CONTINUATION_RE = /^\s*(USING|OPTIONS\s*\(|PARTITIONED\s+BY|TBLPROPERTIES\s*\(|LOCATION\b|COMMENT\b|AS\b|FROM\b|WHERE\b|JOIN\b|LEFT\b|RIGHT\b|INNER\b|OUTER\b|ON\b|GROUP\b|ORDER\b|HAVING\b|LIMIT\b|VALUES\b|URL\b|DBTABLE\b|USER\b|PASSWORD\b|DRIVER\b|PARTITIONCOLUMN\b|LOWERBOUND\b|UPPERBOUND\b|NUMPARTITIONS\b|FETCHSIZE\b|SESSIONINITSTATEMENT\b|\)|;|,)/i;
const SECTION_BOUNDARY_RE = /^\s*(#{1,6}\s+|[-*]\s+\d+[.)]\s+|\d+[.)]\s+|[\[(].+[\])]\s*$)/;
const JSON_START_RE = /^\s*[{[]\s*$/;
const EXECUTED_SQL_CONTEXT_RE = /(database_query_template_query|sql_query_execute|sql_script_execute|\u6267\u884c\u7684?\s*SQL|\u5b9e\u9645\u6267\u884c\u8bed\u53e5|\u67e5\u8be2\u8bed\u53e5|\u5177\u4f53\u8bed\u53e5|operation\.statement|Executed\s+SQL|SQL\s+Statement)/i;

function renderNormalizedMarkdown(source = "", env = {}) {
  const document = env.preserveMarkdownSource ? String(source || "") : unwrapMarkdownDocument(source);
  return markdown.render(normalizeMarkdownTables(document), env);
}

function escapeHtml(value) {
  return String(value || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

const defaultLinkOpen =
  markdown.renderer.rules.link_open ||
  ((tokens, idx, options, env, self) => self.renderToken(tokens, idx, options));

markdown.renderer.rules.link_open = (tokens, idx, options, env, self) => {
  const token = tokens[idx];
  const href = token.attrGet("href") || "";
  const targetIndex = token.attrIndex("target");
  const relIndex = token.attrIndex("rel");
  const classIndex = token.attrIndex("class");

  if (env?.webCitationUrls?.has(href)) {
    const currentClass = classIndex >= 0 ? token.attrs[classIndex][1] : "";
    const nextClass = `${currentClass} web-citation-link`.trim();
    if (classIndex < 0) {
      token.attrPush(["class", nextClass]);
    } else {
      token.attrs[classIndex][1] = nextClass;
    }
  }

  if (targetIndex < 0) {
    token.attrPush(["target", "_blank"]);
  } else {
    token.attrs[targetIndex][1] = "_blank";
  }

  if (relIndex < 0) {
    token.attrPush(["rel", "noopener noreferrer"]);
  } else {
    token.attrs[relIndex][1] = "noopener noreferrer";
  }

  return defaultLinkOpen(tokens, idx, options, env, self);
};

markdown.renderer.rules.fence = (tokens, idx) => {
  const token = tokens[idx];
  const language = String(token.info || "").trim().split(/\s+/)[0] || "";
  const languageLabel = language
    ? `<span class="markdown-code-language">${escapeHtml(language)}</span>`
    : "";
  const languageAttr = language ? ` class="language-${escapeHtml(language)}"` : "";
  return [
    '<div class="markdown-code-block" data-code-block>',
    '<div class="markdown-code-toolbar">',
    languageLabel,
    '<button type="button" class="markdown-code-copy" data-code-copy title="Copy code" aria-label="Copy code"></button>',
    "</div>",
    `<pre><code${languageAttr}>${escapeHtml(token.content)}</code></pre>`,
    "</div>\n"
  ].join("");
};

// The authorized live-results endpoint must have supplied a valid HTML entry.
// Every switch still opens the selected asset via its own report-bundle request.
function htmlVersions(result, target) {
  const primary = result.archivedHtmlReport;
  if (!result.terminal || !primary?.entryFileId || primary.taskId !== target.taskId || primary.runId !== target.runId) return [];
  const candidates = (result.archivedFiles || []).filter(file => file.kind === 'ARTIFACT' && file.state === 'AVAILABLE'
    && file.taskId === target.taskId && file.runId === target.runId && /^[a-f0-9]{64}$/.test(file.id)
    && file.size > 0 && file.size <= 8 * 1024 * 1024 && /\.html$/i.test(archivePath(file)))
    .sort((a,b) => Number(b.sourceRef.startsWith('coding-node:')) - Number(a.sourceRef.startsWith('coding-node:'))
      || b.createdAt - a.createdAt || a.id.localeCompare(b.id));
  const versions = [], seen = new Set();
  if (!candidates.some(file => file.id === primary.entryFileId)) versions.push(primary);
  for (const file of candidates) {
    const path = archivePath(file);
    // Identical HTML in different directories may depend on different relative assets.
    const key = /^[a-f0-9]{64}$/.test(file.sha256) ? path.slice(0,path.lastIndexOf('/')) + '/' + file.sha256 : file.id;
    if (seen.has(key)) continue;
    seen.add(key);
    versions.push({...primary,entryFileId:file.id,entryPath:path});
  }
  return versions;
}

// Only consume a complete trailing list. Preserve malformed answers and fenced examples verbatim.
export function splitNextAnalysis(value) {
  const body = String(value || '');
  const unchanged = { body, questions: [] };
  const marker = /(?:^|\n)## (?:Next analysis|下一步分析建议|下一步分析)[ \t]*\r?\n((?:[ \t]*[-*] [^\r\n]{1,140}(?:\r?\n|$)){1,3})\s*$/i.exec(body.slice(-540));
  if (!marker) return unchanged;
  const prefix = body.slice(0, body.length - marker[0].length).trimEnd();
  if (!prefix || (prefix.match(/^[ \t]*(?:\x60{3,}|~{3,})/gm) || []).length % 2) return unchanged;
  const questions = [...new Set(marker[1].trim().split(/\r?\n/).map(line => line.trim().slice(2).trim()))];
  if (questions.some(q => !q || /[<>\x60]|https?:|^\//i.test(q))) return unchanged;
  return {body: prefix, questions};
}

export default {
  name: "ChatMessageList",
  provide() {
    return { businessCanvasReport: computed(() => this.businessCanvas) };
  },
  mixins: [chartAnalysisMixin],
  directives: {
    nativeReportImages,
    followActivity: {
      mounted(el) {
        el._followActivity = true;
        el._activityScroll = () => {
          el._followActivity = el.scrollHeight - el.scrollTop - el.clientHeight < 32;
        };
        el.addEventListener('scroll', el._activityScroll, { passive: true });
        el.scrollTop = el.scrollHeight;
      },
      updated(el, binding) {
        if (binding.value !== binding.oldValue && el._followActivity) el.scrollTop = el.scrollHeight;
      },
      beforeUnmount(el) {
        el.removeEventListener('scroll', el._activityScroll);
      }
    }
  },
  components: {
    NativeQuestionForm,
    OpenCodeActivityLog,
    LiveAnalysisPreview,
    ChatAttachmentCards,
    JsonResultPreview,
    AssetDataPreview,
    ReportFiles,
    KnowledgeCitationDialog,
    PythonVisualReport,
    ReportMarkdown,
    HtmlReportFrame,
    ExplorationDataTable,
    Check,
    ChevronDown,
    ChevronRight,
    CircleCheck,
    CircleX,
    Copy,
    StageReviewCard,
    X,
    FileDown,
    Trash2,
    ResponseReferences,
    EnterpriseUiArtifactRenderer
  },
  emits: ["select-follow-up", "delete-message", "feedback", "visualization-drill-down", "visualization-preference", "stage-review", "interaction-response"],
  props: {
    workspaceContext: { type: Object, default: null },
    businessCanvas: Boolean,
    conversationId: { type: String, default: "" },
    messages: {
      type: Array,
      default: () => []
    },
    loading: {
      type: Boolean,
      default: false
    },
    allowMessageDelete: {
      type: Boolean,
      default: false
    },
    userId: {
      type: String,
      default: ""
    },
    activeAgent: {
      type: Object,
      default: null
    }
  },
  data() {
    return {
      copiedMessageId: "",
      rawLogLimits: {},
      copiedResetTimer: null,
      exportingPdfMessageId: "",
      pdfExportAllowed: false,
      pdfExportErrorMessageId: "",
      codeCopyResetTimers: new Set(),
      collapsedToolCallMessageIds: new Set(),
      expandedCompletedToolCallMessageIds: new Set(),
      expandedExecutionMessageIds: new Set(),
      expandedMetadataCatalogMessageIds: new Set(),
      reasoningModal: null,
      knowledgeCitation: '',
      runtimeClock: Date.now(),
      runtimeClockTimer: null,
      liveResultsTimer: null,
      liveResultsRequest: null,
      liveResults: new Map(),
      archivedJsonPreviews: new Map(),
      archivedHtmlImages: new Map(),
      archivedJsonLoads: new Map(),
      archivedResultError: null,
      stageReplayOffsets: new Map(),
      stageReplayTimer: null,
      openedSnapshots: new Set(),
      feedbackOptions: [
        { value: "useful", label: "\u6709\u7528" },
        { value: "adopted", label: "\u91c7\u7eb3" },
        { value: "resolved", label: "\u89e3\u51b3" },
        { value: "unresolved", label: "\u672a\u89e3\u51b3" }
      ]
    };
  },
  computed: {
    conversationFiles() {
      const seen = new Set();
      return [...this.messages].reverse().flatMap(message => {
        if (!this.liveResults.has(message.id)) return [];
        const versions = this.liveResults.get(message.id).htmlVersions || [];
        return this.archivedResultFiles(message).filter(file => {
          if (seen.has(file.id)) return false;
          seen.add(file.id);
          return true;
        }).map(file => ({...file, message, report: versions.find(v => v.entryFileId === file.id)}));
      });
    },
    displayUserId() {
      if (requestedOpenPage()) return getStoredAuthSession()?.user?.displayName || "门户用户";
      return this.userId || "default-user";
    },
    userAvatarLabel() {
      return this.displayUserId.slice(0, 2).toUpperCase();
    },
    assistantDisplayName() {
      return this.activeAgent?.name || "\u52a9\u624b";
    },
    hasStreamingMessage() {
      return this.messages.some((message) => message.streaming || this.isExecutionRunning(message));
    },
    hasTaskProgressMessage() {
      const message = this.messages.at(-1);
      return message?.role === 'assistant' && Boolean(message.taskId || message.steps?.length);
    },
    stageActivityTargets() {
      const targets = new Map();
      for (const message of this.messages) {
        if (message.role !== 'assistant' || !message.steps?.length) continue;
        const receipts = message.steps.map(step => ({step, attemptId: step.attemptId
          || step.stageReview?.attemptId || step.openCodeActivity?.attemptId || businessEventPresentation(step)?.attemptId}));
        const latestAttemptId = receipts.findLast(receipt => receipt.attemptId)?.attemptId;
        const attemptId = message.executionSnapshot?.attemptId || message.attemptId
          || latestAttemptId;
        const events = receipts.filter(receipt => !latestAttemptId || receipt.attemptId === attemptId)
          .map(receipt => receipt.step);
        const rows = userEventTimeline(events, {includePhaseEvents: true});
        const progress = this.businessProgress(message);
        const running = this.isExecutionRunning(message);
        const terminal = message.executionTerminal || (!running && progress.terminal);
        const liveActivity = openCodeActivity(events, {history: true, separatePreview: running});
        const actions = new Map(liveActivity.filter(item => item.currentAction && item.order)
          .map(item => [item.order, item.currentAction]));
        const liveOutput = running || this.isStoppedMessage(message) ? latestOpenCodeAnalysisOutput(events) : '';
        if (!rows.length && !liveActivity.length && !liveOutput) continue;
        const stages = new Map();
        for (const row of rows) {
          const stage = REVIEW_STAGES[row.phase];
          if (!stages.has(stage)) {
            stages.set(stage, {stage, attemptId, title: BUSINESS_STEPS[row.phase], order: row.order,
              occurredAt: row.startedAt, rows: [], sections: [], current: !terminal && progress.current === row.phase + 1});
          }
          const group = stages.get(stage);
          const activity = userFacingTimelineActivity(row, terminal);
          if (stage === 'ANALYZE' && !activity.critical && actions.has(activity.sequence))
            activity.title = actions.get(activity.sequence);
          group.rows.push(activity);
          if (row.startedAt && (!group.startedAt || row.startedAt < group.startedAt)) group.startedAt = row.startedAt;
          group.lastActivityAt = Math.max(group.lastActivityAt || 0, row.lastObservedAt);
          if (!group.latestActivity || activity.sequence >= group.latestActivity.sequence) group.latestActivity = activity;
        }
        for (const receipt of liveActivity) {
          const stage = receipt.stage;
          if (!stages.has(stage)) {
            const index = REVIEW_STAGES.indexOf(stage);
            stages.set(stage, {stage, attemptId, title: BUSINESS_STEPS[index] || 'Agent执行',
              order: receipt.order, current: !terminal && (index < 0 || progress.current === index + 1),
              rows: [], sections: []});
          }
          const group = stages.get(stage);
          (group.liveActivity ||= []).push(receipt);
        }
        targets.set(message.id, {stages, liveOutput});
      }
      return targets;
    },
    stageReplayTargets() {
      const targets = new Map();
      let question = '';
      for (const message of this.messages) {
        if (message.role === 'user') {
          question = String(message.content || '');
          continue;
        }
        if (message.role !== 'assistant') continue;
        const finalText = (this.messageDisplayText(message)
          || this.archivedResultMarkdown(message) || this.recoveredNativeAnswer(message)).trim();
        const finalVisible = !message.streaming && (finalText || this.hasDeliveryContent(message));
        const taskQuestion = message.taskTitle || question;
        const cards = stageReviewCards(message.steps, message.executionSnapshot?.attemptId, taskQuestion)
          .filter(stage => stage.stage !== 'DELIVER' || !finalVisible)
          .map(stage => {
            const answerPreview = publicAnalysisPreviewText(stage.sections.find(section => section.key === 'answer-preview')?.text);
            const sections = stage.sections.filter(section => section.key !== 'answer-preview'
              && !(finalVisible && finalText && stage.stage === 'ANALYZE' && !section.key
                && section.text.trim() === finalText));
            return {...stage, sections, answerPreview};
          });
        if (cards.length) targets.set(message.id, {message, cards, question: taskQuestion,
          current: this.businessProgress(message).current});
      }
      return targets;
    }
  },
  watch: {
    conversationId() {
      this.liveResultsRequest?.abort();
      this.liveResults.clear();
      this.archivedHtmlImages.clear();
    },
    stageReplayTargets: {
      immediate: true,
      handler() { this.advanceStageReplay(); }
    }
  },
  mounted() {
    apiRequest("/report-exports/capability").then(policy => {
      this.pdfExportAllowed = policy.allowed === true;
    }).catch(() => { this.pdfExportAllowed = false; });
    this.runtimeClockTimer = window.setInterval(() => {
        if (this.messages.some(message => message.streaming || this.isExecutionRunning(message))) {
          this.runtimeClock = Date.now();
        }
    }, 1_000);
    this.liveResultsTimer = window.setInterval(() => this.refreshLiveResults(), 2_500);
  },
  beforeUnmount() {
    window.clearInterval(this.liveResultsTimer);
    this.liveResultsRequest?.abort();
    this.archivedJsonLoads.clear();
    if (this.copiedResetTimer) {
      window.clearTimeout(this.copiedResetTimer);
    }
    this.codeCopyResetTimers.forEach((timer) => window.clearTimeout(timer));
    this.codeCopyResetTimers.clear();
    if (this.runtimeClockTimer) {
      window.clearInterval(this.runtimeClockTimer);
    }
    if (this.stageReplayTimer !== null) clearTimeout(this.stageReplayTimer);
  },
  methods: {
    reportImageScope(message, path) {
      const result = this.liveResults.get(message.id);
      return chatReportImageScope(result, this.liveResultsTarget(message, true),
        this.workspaceContext, path || result?.archivedReportPath);
    },
    liveResultsTarget(message, includeArchived = false) {
      if (message.role !== 'assistant') return null;
      if (message.executionTerminal || !this.isExecutionRunning(message)) {
        const status = String(message.status || '').toLowerCase();
        const recoverable = ['failed', 'error', 'partial', 'partial_success', 'cancelled', 'canceled', 'stopped',
          'killed', 'timeout', 'timed_out', 'timeout_cancelled', 'time_budget_exhausted', 'budget_exceeded',
          'model_budget_exhausted', 'no_presentable_result', 'empty'].includes(status);
        if (!includeArchived || (!message.executionTerminal && !recoverable && !message.cancelled
          && !this.hasCompletedDelivery(message))) return null;
      }
      const attempt = message.executionSnapshot?.attemptId || message.attemptId
        || message.steps?.findLast(step => step.attemptId)?.attemptId;
      const step = message.steps?.findLast(step => {
        const receipt = step.openCodeActivity || openCodeReceipt(step);
        return receipt && ['ANALYZE', 'EXECUTE'].includes(receipt.stage)
          && (!attempt || (step.attemptId || receipt.attemptId) === attempt)
          && /^(?:temporal-)?native-[a-f0-9]{64}$/.test(receipt.taskId || '')
          && /^[A-Za-z0-9_-]{1,128}$/.test(receipt.runId || '');
      });
      return step ? step.openCodeActivity || openCodeReceipt(step) : null;
    },
    async refreshLiveResults() {
      if (this.liveResultsRequest) return;
      const candidates = this.messages.flatMap(message => {
        const target = this.liveResultsTarget(message, true);
        return target ? [{message, target}] : [];
      });
      const visible = new Set(candidates.map(({message}) => message.id));
      for (const message of this.messages) {
        if (!this.hasDeliveryContent(message) && !this.isStoppedMessage(message)) {
          visible.add(message.id);
        }
      }
      for (const id of this.liveResults.keys()) if (!visible.has(id)) this.liveResults.delete(id);
      for (const id of this.archivedHtmlImages.keys()) if (!visible.has(id)) this.archivedHtmlImages.delete(id);
      for (const id of this.archivedJsonPreviews.keys()) {
        if (!this.liveResults.has(id)) this.archivedJsonPreviews.delete(id);
      }
      for (const id of this.archivedJsonLoads.keys()) {
        if (!this.liveResults.has(id)) this.archivedJsonLoads.delete(id);
      }
      if (!candidates.length) return;
      const request = new AbortController();
      this.liveResultsRequest = request;
      try {
        await Promise.all(candidates.map(async ({message, target}) => {
          const cached = this.liveResults.get(message.id);
          const current = cached?.taskId === target.taskId && cached.runId === target.runId ? cached : null;
          if (cached && !current) this.liveResults.delete(message.id);
          if (current?.terminal) return;
          try {
            const result = await apiRequest(`/coding/tasks/runs/${target.runId}/${target.taskId}/live-results`,
              {signal: request.signal, workspaceContext: this.workspaceContext, cache: 'no-store'});
            const latest = this.messages.find(item => item.id === message.id);
            const active = latest && this.liveResultsTarget(latest, true);
            if (!request.signal.aborted && active?.taskId === target.taskId && active.runId === target.runId) {
              const stopped = this.isStoppedMessage(latest);
              const versions = htmlVersions(result, target);
              this.liveResults.set(message.id, {...result, htmlVersions: versions, archivedHtmlReport: versions[0], taskId: target.taskId,
                runId: target.runId,
                questions: result.questions ?? (current?.taskId === target.taskId ? current.questions : []),
                stdout: stopped && !result.stdout?.length ? current?.stdout || [] : result.stdout,
                files: current && (result.filesAvailable === false || (stopped && !result.files?.length))
                  ? current.files || [] : result.files});
              if (result.terminal && !this.recoveredHtmlReport(latest)) this.loadReportJson(latest);
            }
          } catch (error) {
            if (!request.signal.aborted && [401, 403, 404].includes(error.status)) this.liveResults.delete(message.id);
          }
        }));
      } finally {
        if (this.liveResultsRequest === request) this.liveResultsRequest = null;
      }
    },
    nativeQuestions(message) {
      const target = this.liveResultsTarget(message);
      const result = this.liveResults.get(message.id);
      return target && result?.taskId === target.taskId && !result.terminal ? result.questions || [] : [];
    },
    async answerNativeQuestion(message, reply) {
      const target = this.liveResultsTarget(message);
      if (!target || !this.nativeQuestions(message).some(question => question.id === reply.id))
        throw Object.assign(new Error('Question no longer active'), {status:409});
      const acknowledged = await apiRequest(`/coding/tasks/runs/${target.runId}/${target.taskId}/questions`, {
        method:'POST',body:JSON.stringify(reply),workspaceContext:this.workspaceContext,
      });
      if (acknowledged?.id !== reply.id || acknowledged.status !== (reply.dismiss ? 'DISMISSED' : 'ANSWERED'))
        throw new Error('Question response acknowledgement unavailable');
      void this.refreshLiveResults();
    },
    isStoppedMessage(message) {
      return message.role === 'assistant' && (message.cancelled ||
        ['cancelled', 'canceled', 'stopped', 'killed'].includes(String(message.status || '').toLowerCase()));
    },
    liveResultItems(message) {
      const running = this.isExecutionRunning(message);
      const stopped = this.isStoppedMessage(message);
      if (!stopped && ((!running && this.hasDeliveryContent(message))
          || this.messageUiArtifact(message) || this.messageVisualReport(message)
          || this.archivedResultItems(message).length || this.recoveredNativeAnswer(message))) return null;
      const result = this.liveResults.get(message.id);
      if (running || stopped) {
        const target = this.liveResultsTarget(message, stopped);
        if (!target || result?.taskId !== target.taskId || result.runId !== target.runId) return null;
      }
      return result?.stdout?.length || result?.files?.length ? result : null;
    },
    archivedResultItems(message) {
      if (this.isExecutionRunning(message)) return [];
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      if (!target || !result?.terminal || result.taskId !== target.taskId || result.runId !== target.runId) return [];
      const existingReport = (this.hasCompletedDelivery(message) && this.messageHasRenderableContent(message))
        || this.messageVisualReport(message) || this.messageUiArtifact(message);
      return (result.archivedFiles || []).filter(file => file.state === 'AVAILABLE' && file.kind === 'ARTIFACT'
        && (!existingReport || this.isArchivedJson(file) || archivePath(file))
        && file.taskId === target.taskId && file.runId === target.runId && /^[a-f0-9]{64}$/.test(file.id || ''));
    },
    archivedResultFiles(message) {
      const versions = this.liveResults.get(message.id)?.htmlVersions || [];
      return this.archivedResultItems(message).filter(file => {
        if (/\.html$/i.test(file.fileName)) return versions.some(v => v.entryFileId === file.id);
        return /\.(md|xlsx|xls|docx?|pdf|pptx?|png|jpe?g|webp|csv|txt|zip)$/i.test(file.fileName)
          || (this.isArchivedJson(file) && archivePath(file));
      }).sort((a,b) => Number(/\.html$/i.test(b.fileName)) - Number(/\.html$/i.test(a.fileName))
        || b.createdAt - a.createdAt);
    },
    hasCompletedDelivery(message) {
      return ['completed', 'success', 'succeeded'].includes(String(message.status || '').toLowerCase());
    },
    canRecoverReport(message) {
      const reportError = message.role === 'assistant'
        && /^(?:Primary Coding report is empty|Primary Coding report row is unavailable|Primary Coding analysis must produce exactly one report row)$/
          .test(this.messageDisplayText(message).trim());
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      const missingRegisteredReport = target && result?.terminal && result.taskId === target.taskId
        && result.runId === target.runId && result.archivedPresentationFallback === true;
      return !this.isExecutionRunning(message) && (reportError || missingRegisteredReport || !!this.recoveredHtmlReport(message) || !this.hasDeliveryContent(message));
    },
    reportImages(message, paths, displayed) {
      const html = this.recoveredHtmlReport(message);
      if (!html) return;
      this.archivedHtmlImages.set(message.id, {id: html.entryFileId, paths, displayed});
      if (!displayed) this.loadReportJson(message);
    },
    loadReportJson(message) {
      const result = this.liveResults.get(message.id);
      if (result?.archivedReportMarkdown || this.archivedJsonPreviews.has(message.id)
          || this.archivedJsonLoads.has(message.id)) return;
      const candidates = this.archivedResultItems(message).filter(file =>
        this.isArchivedJson(file) && this.canPreviewArchivedResult(file));
      const json = candidates.find(file => file.id === result?.archivedJsonFileId)
        || candidates.find(file => file.fileName.toLowerCase() === 'result.json')
        || (!this.hasDeliveryContent(message) && !this.recoveredNativeAnswer(message) ? candidates[0] : null);
      if (json) void this.openArchivedResult(message, json, true);
    },
    selectReportVersion(message, id) {
      const result = this.liveResults.get(message.id);
      const version = result?.htmlVersions?.find(report => report.entryFileId === id);
      if (!version || !this.recoveredHtmlReport(message)) return;
      result.archivedHtmlReport = version;
    },
    recoveredHtmlReport(message) {
      if (this.isExecutionRunning(message)) return null;
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      const html = result?.archivedHtmlReport;
      return target && result?.terminal && result.taskId === target.taskId && result.runId === target.runId
        && html?.taskId === target.taskId && html.runId === target.runId ? html : null;
    },
    recoveredJsonReport(message) {
      if (!this.canRecoverReport(message)) return null;
      const result = this.liveResults.get(message.id);
      const parsed = this.parsedArchivedResult(message);
      return result?.archivedJsonFileId && result.archivedJsonFileId === parsed?.fileId
        && (parsed.markdown || parsed.node && !parsed.unavailable) ? parsed : null;
    },
    recoveredNativeAnswer(message) {
      if (!this.canRecoverReport(message)) return '';
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      if (!target || !result?.terminal || result.taskId !== target.taskId || result.runId !== target.runId) return '';
      if (result.archivedReportMarkdown) return result.archivedReportMarkdown;
      if (this.archivedJsonLoads.has(message.id)) return '';
      if (this.messageVisualReport(message)?.htmlReport && !this.recoveredHtmlReport(message)) return '';
      return this.recoveredJsonReport(message) || this.archivedResultMarkdown(message) ? '' : this.followUpQuestions(message).length ? splitNextAnalysis(result.finalText).body : result.finalText || '';
    },
    isArchivedJson(artifact) {
      return /\.json$/i.test(artifact.fileName || '');
    },
    canPreviewArchivedResult(artifact) {
      if (/\.png$/i.test(artifact.fileName || '')) return !artifact.size || artifact.size <= 8 * 1024 * 1024;
      return (/\.md$/i.test(artifact.fileName) || this.isArchivedJson(artifact))
        && (!artifact.size || artifact.size <= 256 * 1024);
    },
    parsedArchivedResult(message) {
      const preview = this.archivedJsonPreviews.get(message.id);
      return preview && this.archivedResultItems(message).some(file => file.id === preview.fileId) ? preview : null;
    },
    archivedJsonPreview(message) {
      const result = this.parsedArchivedResult(message);
      return result?.node || result?.unavailable && !result.markdown ? result : null;
    },
    archivedResultMarkdown(message) {
      if (this.hasDeliveryContent(message)) return '';
      return this.parsedArchivedResult(message)?.markdown || '';
    },
    browserViews(message) {
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      if (!target || !result?.browserView || target.runId !== result.runId || target.taskId !== result.taskId) return [];
      const actions = { open:'打开系统', login:'托管登录', snapshot:'查看页面', click:'点击控件', double_click:'双击控件',
        type:'填写条件', press:'按键', exports:'查看下载', export_xlsx:'交付 Excel', download:'下载文件', export_text:'导出文本',
        copy_text:'读取文本', close:'关闭浏览器', diagnostics:'检查运行状态', answer:'提交验证', captcha:'请求验证' };
      actions.hover = '悬停查看';
      actions.context_menu = '查看快捷菜单';
      const statuses = { RUNNING:'进行中', LOGIN_REQUIRED:'需要登录', LOGIN_FAILED:'登录失败', LOGIN_UNAVAILABLE:'无法登录',
        OPEN_REQUIRED:'需要先打开系统', CLOSED:'已关闭', ACTION_FAILED:'未完成', BUSY:'浏览器忙', LIMIT:'已达上限',
        FOCUS_EDITOR_REQUIRED:'需要定位编辑器', NO_SAFE_TEXT:'没有可安全导出的文本', UNAVAILABLE:'浏览器暂不可用',
        UNSAFE_OR_TOO_LARGE:'文件不符合导出要求', PASSED:'验证通过',
        HUMAN_REQUIRED:'需要人工验证', AUTHENTICATED:'已登录', READY:'页面已打开', DENIED:'访问被拒绝',
        OK:'完成', FAILED:'操作失败', SNAPSHOT_UNAVAILABLE:'暂时无法读取页面', TEXT_CAPTURED:'已读取文本' };
      const reasons = {
        VERIFICATION_EXPIRED:'验证码已过期', VERIFICATION_NOT_ACCEPTED:'验证码未通过',
        ACCOUNT_NOT_ACCEPTED:'账号或密码未通过验证', LOGIN_NETWORK_ERROR:'登录请求网络异常',
        LOGIN_POLICY_BLOCKED:'登录期间有请求被访问策略拦截，请联系管理员核对登录步骤',
        LOGIN_SERVICE_ERROR:'登录服务异常', LOGIN_HTTP_ERROR:'登录接口返回异常状态',
        LOGIN_FORM_ERROR:'登录表单填写或提交失败', VERIFICATION_LIMIT:'已达到验证次数上限',
        VERIFICATION_NOT_VISIBLE:'验证码输入框未显示', IMAGE_UNCHANGED:'验证码图片未更新',
        PAGE_POLICY_BLOCKED:'页面请求被访问策略拦截，请管理员核对只读接口',
        PAGE_NETWORK_ERROR:'页面请求网络异常', PAGE_HTTP_ERROR:'页面接口返回异常状态',
        NO_LOGIN_FORM:'未找到登录表单', REDIRECT_REVIEW_REQUIRED:'登录跳转未获授权',
        SIGN_IN_REVIEW_REQUIRED:'需要确认登录入口', NOT_CONFIRMED:'未收到明确的登录结果'
      };
      const view = result.browserView;
      return [{ ...view, terminal:result.terminal, history:view.history.map(item => ({
        action:(actions[item.action] || '浏览操作') + (item.target ? '「' + item.target + '」' : ''), status:(statuses[item.status] || item.status) +
          (Object.hasOwn(reasons,item.reason) ? ' · ' + reasons[item.reason] : ''),
        time:new Date(item.at).toLocaleTimeString()
      })) }];
    },
    browserExports(message) {
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      if (!target || !result?.terminal || target.runId !== result.runId || target.taskId !== result.taskId) return [];
      return (result.browserExports || []).filter(file => file.taskId === target.taskId && file.runId === target.runId
        && /^[a-f0-9]{64}$/.test(file.id) && /^[a-f0-9]{64}$/.test(file.sha256)
        && ((['browser-export:selection', 'browser-export:download'].includes(file.sourceRef)
          && /^[\p{L}0-9_-]{1,110}\.(sql|txt)$/u.test(file.fileName))
          || (/^browser-export:xlsx:[a-f0-9]{64}$/.test(file.sourceRef)
            && /^[\p{L}0-9_-]{1,110}\.xlsx$/u.test(file.fileName))));
    },
    async downloadScript(message, file) {
      if (!this.browserExports(message).some(item => item.id === file.id)) return;
      this.archivedResultError = null;
      try {
        const blob = await apiRequest('/interactions/user-assets/' + file.id + '/content',
          { responseType: 'blob', cache: 'no-store', workspaceContext: this.workspaceContext });
        const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', await blob.arrayBuffer()));
        if (blob.size !== file.size || Array.from(digest, x => x.toString(16).padStart(2, '0')).join('') !== file.sha256)
          throw new Error('附件完整性校验失败');
        const link = document.createElement('a');
        link.href = URL.createObjectURL(blob);
        link.download = file.fileName;
        link.click();
        window.setTimeout(() => URL.revokeObjectURL(link.href), 1000);
      } catch {
        this.archivedResultError = message.id;
      }
    },
    async openArchivedResult(message, artifact, preview = false) {
      if (preview ? !this.isArchivedJson(artifact) : !this.pdfExportAllowed) return;
      if (!this.archivedResultItems(message).some(file => file.id === artifact.id)) return;
      const load = preview ? Symbol() : null;
      if (load) this.archivedJsonLoads.set(message.id, load);
      this.archivedResultError = null;
      try {
        const blob = await apiRequest(
          `/coding/tasks/runs/${artifact.runId}/${artifact.taskId}/delivery/${artifact.id}/content${preview ? '?preview=true' : ''}`,
          {responseType: preview ? 'reportPreview' : 'blob', workspaceContext: this.workspaceContext, cache: 'no-store'}
        );
        const latest = this.messages.find(item => item.id === message.id);
        if (!latest || !this.archivedResultItems(latest).some(file => file.id === artifact.id)) return;
        if (preview) {
          if (blob.size > 256 * 1024) throw new Error('Archived result exceeds preview limits');
          const source = await blob.text();
          if (this.archivedJsonLoads.get(message.id) === load) {
            this.archivedJsonPreviews.set(message.id, {fileId: artifact.id, ...parseAnalysisResult(source)});
          }
          return;
        }
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = url;
        link.download = artifact.fileName;
        link.click();
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
      } catch (error) {
        if (!preview && error.status === 403) this.pdfExportAllowed = false;
        if (!load || this.archivedJsonLoads.get(message.id) === load) this.archivedResultError = message.id;
      } finally {
        if (load && this.archivedJsonLoads.get(message.id) === load) this.archivedJsonLoads.delete(message.id);
      }
    },
    renderLiveReport(content) {
      return liveReportMarkdown.render(content);
    },
    standaloneReportImages(message) {
      const target = this.liveResultsTarget(message, true);
      const result = this.liveResults.get(message.id);
      if (!target || !result?.terminal) return [];
      const scope = this.reportImageScope(message);
      if (!scope) return [];
      const html = this.recoveredHtmlReport(message);
      const htmlImages = this.archivedHtmlImages.get(message.id);
      if (html && htmlImages?.id !== html.entryFileId) return [];
      const visual = this.messageVisualReport(message);
      const recovered = this.recoveredNativeAnswer(message);
      const text = html && htmlImages.displayed ? '' : recovered || visual?.markdown
        || this.archivedResultMarkdown(message) || this.messageDisplayText(message);
      const embedded = new Set(html ? htmlImages.paths : []);
      for (const token of liveReportMarkdown.parse(unwrapMarkdownDocument(text), {})) {
        for (const child of token.children || []) {
          if (child.type === 'image') embedded.add(imagePath(child.attrGet('src'), scope.entry, scope.files));
        }
      }
      const displayedIds = new Set(!recovered && (!visual?.markdownReport || visual?.htmlReport)
        ? (visual?.charts || []).map(chart => chart.artifact?.fileId) : []);
      return [...scope.files].filter(([path, file]) => file.id && !embedded.has(path) && !displayedIds.has(file.id))
        .map(([path, file]) => ({path, name: file.fileName}));
    },
    liveReportFiles(message) {
      const files = this.liveResultItems(message)?.files || [];
      const scope = this.reportImageScope(message);
      if (!scope) return files;
      const inlineImages = new Set();
      const previews = new Map();
      for (const file of files) {
        if (file.kind === 'html') {
          previews.set(file, this.renderLiveHtml(file, files, inlineImages));
          continue;
        }
        if (file.kind !== 'md') continue;
        for (const token of liveReportMarkdown.parse(file.content, {})) {
          for (const child of token.children || []) {
            if (child.type === 'image') inlineImages.add(imagePath(child.attrGet('src'), file.path, scope.files));
          }
        }
      }
      const shown = new Set(files.filter(file => file.kind === 'png' && inlineImages.has(file.path))
        .map(file => file.content));
      return files.filter(file => {
        if (file.kind !== 'png') return true;
        if (shown.has(file.content)) return false;
        shown.add(file.content);
        return true;
      }).map(file => previews.has(file) ? {...file, preview: previews.get(file)} : file);
    },
    renderLiveHtml(file, files, inlineImages) {
      const template = document.createElement('template');
      template.innerHTML = file.content;
      const images = new Map(files.filter(item => item.kind === 'png').map(item => [item.path, item.content]));
      template.content.querySelectorAll('base,meta,script,link,iframe,frame,object,embed,form,svg,math,template')
        .forEach(element => element.remove());
      for (const element of template.content.querySelectorAll('*')) {
        const source = element.localName === 'img' ? element.getAttribute('src') : null;
        for (const {name} of [...element.attributes]) {
          if (name.startsWith('on') || ['src','srcset','href','ping','background','poster'].includes(name)) {
            element.removeAttribute(name);
          }
        }
        if (!source) continue;
        try {
          const resolved = new URL(source, `https://report.invalid/${file.path}`);
          const image = resolved.origin === 'https://report.invalid'
            && images.get(decodeURIComponent(resolved.pathname.slice(1)));
          if (image) {
            element.src = 'data:image/png;base64,' + image;
            inlineImages.add(decodeURIComponent(resolved.pathname.slice(1)));
          }
        } catch { /* Unresolved images can still appear in the formal report. */ }
      }
      return `<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy"
        content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">${template.innerHTML}`;
    },
    downloadLiveReport(file) {
      if (!this.pdfExportAllowed) return;
      const url = URL.createObjectURL(new Blob([file.content], {type: 'application/octet-stream'}));
      const link = document.createElement('a');
      link.href = url;
      link.download = file.path.split('/').at(-1);
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 0);
    },
    submitInteraction(message, stage, interaction, form) {
      const value = String(new FormData(form).get('value') || '').trim();
      if (!value || message.executionTerminal || message.interactionSubmitting) return;
      form.dataset.requestId ||= Array.from(globalThis.crypto.getRandomValues(new Uint8Array(16)),
        byte => byte.toString(16).padStart(2, '0')).join('');
      this.$emit('interaction-response', {message, stage, interaction, value, requestId: form.dataset.requestId});
    },
    workbenchIsRunning(workbench) {
      return !workbench.terminal && ['active', 'waiting', 'retrying', 'long_running', 'unconfirmed'].includes(workbench.status);
    },
    chronologicalActivities(workbench) {
      return workbench.visibleActivities.slice(-100);
    },
    activityRevision(workbench) {
      return workbench.visibleActivities.slice(-100).map(operation => `${operation.id}:${operation.sequence}:${operation.state}:${operation.count}`).join('|');
    },
    toggleRawLogs(message,event) {
      if(event.target.open && !this.rawLogLimits[message.id])this.rawLogLimits[message.id]=100;
    },
    formatRawLog(event) { return JSON.stringify(event,null,2); },
    visualizationPreferences(message = {}) {
      return message?.visualizationSpec?.ui?.userPreferences || {};
    },
    visualizationPreference(message = {}, slot = "attachment") {
      return this.visualizationPreferences(message)?.[slot] || null;
    },
    handleVisualizationPreference(message, event = {}) {
      const slot = event.slot || "attachment";
      const preference = event.preference || event;
      this.$emit("visualization-preference", { message, slot, preference });
    },
    isSupportingDatasetVisualization(spec = {}) {
      return spec?.presentationChannel === "supporting_dataset"
        || spec?.ui?.channel === "supporting_dataset"
        || spec?.ui?.role === "evidence_attachment";
    },
    isCollapsibleRawDataVisualization(spec = {}) {
      if (this.isSupportingDatasetVisualization(spec)) {
        return true;
      }
      const type = String(spec?.type || "").toLowerCase();
      return spec?.ui?.role === "raw_data"
        || (type === "table" && spec?.ui?.defaultCollapsed !== false);
    },
    messageVisualizationSpec(message = {}) {
      const spec = message.visualizationSpec;
      if (!spec || (!spec.type && !spec.chartType && !spec.schemaVersion)) return null;
      if (spec.type === 'panel' && spec.analysisType === 'tool_result_visualization') {
        const table = (spec.blocks || []).find(block => block.spec?.type === 'table');
        return table ? { ...table.spec, ui: { ...table.spec.ui, userPreferences: spec.ui?.userPreferences } } : null;
      }
      return spec;
    },
    rawDataVisualizationToggleLabel(spec = {}) {
      const title = this.isSupportingDatasetVisualization(spec) ? "查看支撑数据" : "查看原始数据";
      const declared = Number(spec?.dataset?.rowCount);
      const count = Number.isFinite(declared) && declared >= 0
        ? declared
        : (Array.isArray(spec?.dataset?.rows) ? spec.dataset.rows.length : 0);
      return count > 0 ? `${title}（${count} 行）` : title;
    },
    toolCallMessageKey(message = {}) {
      return String(message.id || message.taskId || message.runId || "");
    },
    toolCallsExpanded(message = {}) {
      const key = this.toolCallMessageKey(message);
      if (key && this.expandedCompletedToolCallMessageIds.has(key)) {
        return true;
      }
      if (key && this.collapsedToolCallMessageIds.has(key)) {
        return false;
      }
      return this.runtimeToolStatusClass(message) === "running";
    },
    toggleToolCalls(message = {}) {
      const key = this.toolCallMessageKey(message);
      if (!key) {
        return;
      }
      if (this.toolCallsExpanded(message)) {
        this.expandedCompletedToolCallMessageIds.delete(key);
        this.collapsedToolCallMessageIds.add(key);
      } else {
        this.collapsedToolCallMessageIds.delete(key);
        if (this.runtimeToolStatusClass(message) !== "running") {
          this.expandedCompletedToolCallMessageIds.add(key);
        }
      }
    },
    metadataCatalogExpanded(message = {}) {
      const key = this.toolCallMessageKey(message);
      return !!key && this.expandedMetadataCatalogMessageIds.has(key);
    },
    toggleMetadataCatalog(message = {}) {
      const key = this.toolCallMessageKey(message);
      if (!key) {
        return;
      }
      if (this.expandedMetadataCatalogMessageIds.has(key)) {
        this.expandedMetadataCatalogMessageIds.delete(key);
      } else {
        this.expandedMetadataCatalogMessageIds.add(key);
      }
    },
    shouldShowSteps(message = {}) {
      if (this.businessCanvas) {
        return message.role === "assistant"
          && (message.streaming || !!message.taskId || Boolean(message.steps?.length))
          && !message.executionTerminal && !this.businessProgress(message).terminal;
      }
      return message.role === "assistant"
        && !["completed", "success", "succeeded", "partial", "partial_success"].includes(String(message.status || "").toLowerCase())
        && (!!message.taskId || (Array.isArray(message.steps) && message.steps.length > 0));
    },
    stageReplayKey(message, stage) {
      return JSON.stringify([message.id, message.taskId, stage.attemptId, stage.stage]);
    },
    advanceStageReplay() {
      if (this.stageReplayTimer !== null) return;
      const reducedMotion = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches;
      const offsets = new Map();
      let more = false;
      let advanced = false;
      for (const {message, cards} of this.stageReplayTargets.values()) {
        for (const stage of cards) {
          const key = this.stageReplayKey(message, stage);
          const length = stage.sections.reduce((sum, section) => sum + stageSectionLength(section), 0);
          const previous = this.stageReplayOffsets.get(key) || 0;
          const settled = message.executionTerminal || ['APPROVED', 'STOPPED'].includes(stage.state)
            || !(message.streaming || this.isExecutionRunning(message));
          const visible = reducedMotion || settled ? length
            : Math.min(length, previous + Math.max(STAGE_REPLAY_MIN_CHARS, Math.ceil(length / 40)));
          offsets.set(key, visible);
          more ||= visible < length;
          advanced ||= !settled && visible > previous;
        }
      }
      const panel = this.$el;
      const follow = advanced && panel && panel.scrollHeight - panel.scrollTop - panel.clientHeight < 48;
      this.stageReplayOffsets = offsets;
      if (follow) this.$nextTick(() => { panel.scrollTop = panel.scrollHeight; });
      if (more) {
        this.stageReplayTimer = setTimeout(() => {
          this.stageReplayTimer = null;
          this.advanceStageReplay();
        }, STAGE_REPLAY_INTERVAL_MS);
      }
    },
    stageReviewCards(message) {
      return (this.stageReplayTargets.get(message.id)?.cards || []).map(stage => {
        let remaining = this.stageReplayOffsets.get(this.stageReplayKey(message, stage)) || 0;
        let replayComplete = true;
        const sections = [];
        for (const section of stage.sections) {
          const length = stageSectionLength(section);
          if (remaining >= length) {
            if (length) sections.push(section);
            remaining -= length;
            continue;
          }
          const text = section.text.slice(0, remaining).replace(/[\uD800-\uDBFF]$/, '');
          if (text) sections.push({...section, text, queryResult: undefined, interaction: undefined});
          replayComplete = false;
          break;
        }
        return {...stage, sections, replayComplete};
      });
    },
    conversationStages(message) {
      const stages = new Map(this.stageActivityTargets.get(message.id)?.stages);
      const current = this.stageReplayTargets.get(message.id)?.current;
      for (const card of this.stageReviewCards(message)) {
        const activity = stages.get(card.stage);
        stages.set(card.stage, {...activity, ...card, order: Math.min(activity?.order ?? card.order, card.order),
          occurredAt: activity?.startedAt || card.occurredAt,
          current: activity?.current ?? (current === REVIEW_STAGES.indexOf(card.stage) + 1)});
      }
      const running = this.isExecutionRunning(message);
      const waitingForNextStage = running && stages.size === 1 && !this.messageHasRenderableContent(message);
      const ordered = [...stages.values()].sort((left, right) => left.order - right.order);
      const activeStage = ordered.findLast(stage => stage.current) || ordered.at(-1);
      const finishedAt = new Date(message.executionSnapshot?.finishedAt || message.finishedAt || 0).getTime();
      return ordered.map((stage, index) => {
        const activityRunning = running && stage === activeStage && !stage.interactionOpen
          && (!stage.state || stage.state === 'APPROVED');
        const understandingThinking = waitingForNextStage && stage.stage === 'UNDERSTAND'
          && !stage.interactionOpen && (!stage.state || stage.state === 'APPROVED');
        const startedAt = stage.startedAt || new Date(stage.occurredAt || 0).getTime();
        const next = ordered[index + 1];
        const nextStartedAt = next?.startedAt || new Date(next?.occurredAt || 0).getTime();
        const stoppedAt = (stage.stage !== 'EXPLORE' && stage.reviewAt) || stage.interactionOpenedAt || nextStartedAt
          || (!running && finishedAt) || stage.lastActivityAt;
        const end = activityRunning ? this.runtimeClock : stoppedAt;
        return {...stage, activityRunning, understandingThinking,
          elapsed: startedAt > 0 && (activityRunning || end > startedAt)
            ? this.stageElapsedLabel(Math.max(0, end - startedAt)) : ''};
      });
    },
    stageElapsedLabel(milliseconds) {
      const seconds = Math.floor(milliseconds / 1000);
      if (seconds < 60) return `${seconds} 秒`;
      return `${Math.floor(seconds / 60)} 分 ${String(seconds % 60).padStart(2, '0')} 秒`;
    },
    executionMessageKey(message = {}) {
      return String(message.id || message.taskId || message.runId || "");
    },
    executionStepsCollapsible(message = {}) {
      const status = String(message.status || "").toLowerCase();
      return !this.isExecutionRunning(message)
        && !message.streaming
        && !this.isResultFinalizing(message)
        && !["failed", "cancelled", "error", "timeout", "timed_out", "time_budget_exhausted", "model_budget_exhausted", "timeout_cancelled"].includes(status);
    },
    executionStepsExpanded(message = {}) {
      if (!this.executionStepsCollapsible(message)) {
        return true;
      }
      const key = this.executionMessageKey(message);
      return !!key && this.expandedExecutionMessageIds.has(key);
    },
    toggleExecutionSteps(message = {}) {
      if (!this.executionStepsCollapsible(message)) {
        return;
      }
      const key = this.executionMessageKey(message);
      if (!key) {
        return;
      }
      if (this.expandedExecutionMessageIds.has(key)) {
        this.expandedExecutionMessageIds.delete(key);
      } else {
        this.expandedExecutionMessageIds.add(key);
      }
    },
    executionStepSummary(message = {}) {
      return this.businessProgress(message).label;
    },
    businessProgress(message = {}) {
      return businessTaskProgress(message.steps || [], message);
    },
    executionWorkbench(message = {}) {
      return projectExecutionWorkbench(message.steps || [],message,Number(this.runtimeClock || Date.now()));
    },
    executionStatusLabel,
    workbenchTitle(message = {}) {
      return String(message.taskTitle || message.agentName || this.activeAgent?.name || '任务执行工作台').slice(0,120);
    },
    messageHasRenderableContent(message = {}) {
      return !!this.messageDisplayText(message).trim();
    },
    followUpQuestions(message) {
      if (message.role !== 'assistant' || message.streaming || message.cancelled ||
          !['completed','succeeded','success','partial','partial_success','done'].includes(String(message.status || (message.executionTerminal ? 'completed' : '')).toLowerCase())) return [];
      const direct = splitNextAnalysis(message.content || this.extractUiResponse(message)?.answer).questions;
      if (direct.length) return direct;
      const result = this.liveResults?.get(message.id);
      if (!result?.terminal || !result.finalText) return [];
      const target = this.liveResultsTarget(message, true);
      return target && target.taskId === result.taskId && target.runId === result.runId
        ? splitNextAnalysis(result.finalText).questions : [];
    },
    messageDisplayText(message = {}) {
      const answer = this.extractUiResponse(message)?.answer;
      const text = this.isStoppedMessage(message)
        ? String(withoutStopNotice(message.content) || withoutStopNotice(answer) || "")
        : String(message.content || answer || "");
      const files = this.messageAttachments(message);
      if (!files.length) return message.role === 'assistant' && this.followUpQuestions(message).length
        ? splitNextAnalysis(text).body : text;
      const suffix = '\n\n附件：' + files.map(file => file.name).join('、');
      return text.endsWith(suffix) ? text.slice(0, -suffix.length) : text;
    },
    messageAttachments(message = {}) {
      const files = message.memoryContext?.userAssetFiles;
      return message.role === 'user' && Array.isArray(files)
        ? files.filter(file => typeof file?.id === 'string' && typeof file.name === 'string') : [];
    },
    analysisPreview(message) {
      if (message.role !== 'assistant' || this.hasDeliveryContent(message)
          || (!this.isStoppedMessage(message) && (message.executionTerminal || !this.isExecutionRunning(message)))) return '';
      return this.stageReplayTargets.get(message.id)?.cards.find(stage => stage.answerPreview)?.answerPreview
        || this.stageActivityTargets.get(message.id)?.liveOutput || '';
    },
    modelProgress(message) {
      const events = (message.steps || []).map(step => step.modelProgress).filter(Boolean);
      const lastRequest = events.findLastIndex(event => ['REQUEST_SENT', 'NATIVE_PREPARING'].includes(event.phase));
      const current = events.slice(Math.max(0, lastRequest));
      const phase = current.at(-1)?.phase;
      const thinkingInStage = ['REQUEST_SENT', 'GENERATING', 'PUBLIC_SUMMARY'].includes(phase)
        && this.conversationStages(message).some(stage => stage.understandingThinking);
      const liveStages = this.stageActivityTargets.get(message.id)?.stages;
      const liveActivity = liveStages && [...liveStages.values()].some(stage => stage.liveActivity?.length);
      return {
        present: current.length > 0,
        active: current.length > 0 && message.streaming && !message.content && !message.executionTerminal
          && !thinkingInStage && !liveActivity && !this.analysisPreview(message),
        label: {
          REQUEST_SENT: '等待模型开始输出…',
          GENERATING: '模型正在生成答复…',
          NATIVE_PREPARING: '正在准备执行环境…',
          NATIVE_TOOL: '正在执行任务步骤…',
          NATIVE_WRITING: '正在写入文件…',
          NATIVE_DELIVERY: '正在校验并归档文件…'
        }[phase] || '模型正在生成答复…',
        summary: !this.isExecutionRunning(message) || liveActivity || this.analysisPreview(message) ? ''
          : current.filter(event => event.phase === 'PUBLIC_SUMMARY').map(event => event.text).join('').slice(0, 8192)
      };
    },
    hasDeliveryContent(message) {
      return this.messageHasRenderableContent(message) || this.messageUiArtifact(message) || this.messageVisualReport(message);
    },
    messageUiArtifact(message = {}) {
      const uiResponse = this.extractUiResponse(message) || {};
      const artifact = uiResponse.uiArtifact || message.uiArtifact || message.metadata?.uiArtifact;
      return artifact && typeof artifact === "object" && artifact.artifactId ? artifact : null;
    },
    messageRenderArtifact(message) {
      const artifact = this.messageUiArtifact(message);
      return artifact?.renderMode === 'markdown' && this.messageHasRenderableContent(message) ? null : artifact;
    },
    isExecutionRunning(message = {}) {
      const status = String(message.status || "").toLowerCase();
      const terminalStatus = [
        "completed", "success", "partial", "empty", "failed", "cancelled",
        "killed", "rejected", "budget_exceeded", "timeout_cancelled", "no_presentable_result", "error", "timeout", "timed_out", "time_budget_exhausted", "model_budget_exhausted", "succeeded", "partial_success"
      ].includes(status);
      if (message.executionTerminal || terminalStatus || this.isStoppedMessage(message)) {
        return false;
      }
      const runningStatus = ["running", "streaming", "processing", "executing", "finalizing"].includes(status);
      const unfinishedChildren = this.hasUnfinishedExecutionSteps(message);
      return message.role === "assistant"
        && (!!message.streaming || unfinishedChildren
          || (this.loading && runningStatus) || (runningStatus && !message.content))
        && !["failed", "cancelled", "empty", "partial", "waiting"].includes(status);
    },
    hasUnfinishedExecutionSteps(message = {}) {
      const parentStatus = String(message.status || "").toLowerCase();
      if (message.executionTerminal || [
        "completed", "success", "partial", "empty", "failed", "cancelled",
        "killed", "rejected", "budget_exceeded", "timeout_cancelled", "no_presentable_result", "error", "timeout", "timed_out", "time_budget_exhausted", "model_budget_exhausted", "succeeded", "partial_success"
      ].includes(parentStatus)) {
        return false;
      }
      const unfinished = new Set([
        "pending", "active", "running", "repairing", "streaming",
        "processing", "executing", "finalizing", "wait", "waiting"
      ]);
      const visit = (steps) => (Array.isArray(steps) ? steps : []).some((step) =>
        unfinished.has(String(step?.status || "").toLowerCase()) || visit(step?.children));
      return visit(message.steps);
    },
    isResultFinalizing(message = {}) {
      return message.role === "assistant"
        && String(message.status || "").toLowerCase() === "finalizing";
    },
    visibleExecutionSteps(message = {}) {
      const steps = Array.isArray(message.steps) ? message.steps : [];
      const running = this.isExecutionRunning(message);
      const visible = running && !steps.length ? this.defaultRunningSteps(message) : steps;
      const parentStatus = String(message.status || "").toLowerCase();
      const terminal = message.executionTerminal || [
        "completed", "success", "partial", "empty", "failed", "cancelled",
        "killed", "rejected", "budget_exceeded", "timeout_cancelled", "no_presentable_result", "error", "timeout", "timed_out", "time_budget_exhausted", "model_budget_exhausted", "succeeded", "partial_success"
      ].includes(parentStatus);
      const terminalStepStatus = ["cancelled", "killed"].includes(parentStatus) ? "cancelled"
        : ["partial", "partial_success"].includes(parentStatus) ? "partial"
          : ["completed", "success", "succeeded"].includes(parentStatus) ? "done" : "error";
      const openStatuses = new Set([
        "active", "pending", "running", "repairing", "streaming",
        "processing", "executing", "finalizing", "wait", "waiting"
      ]);
      const normalized = visible.map((step, index) => {
        const stepStatus = String(step.status || "pending").toLowerCase();
        return {
          id: step.id || `${message.id || "message"}-step-${index}`,
          title: step.title || "\u6267\u884c\u6b65\u9aa4",
          detail: step.detail || "",
          status: terminal && openStatuses.has(stepStatus) ? terminalStepStatus : (step.status || "pending"),
          type: step.type || "",
          toolName: step.toolName || "",
          sequence: Number(step.order) || null,
          timestamp: step.timestamp || message.timestamp || Date.now(),
          latencyMs: step.latencyMs
        };
      });
      if (!running || normalized.some((step) => String(step.status || "").toLowerCase() === "active")) {
        return normalized;
      }
      const activeIndex = [...normalized]
        .reverse()
        .findIndex((step) => !["error", "cancelled", "empty"].includes(String(step.status || "").toLowerCase()));
      if (activeIndex < 0) {
        return normalized;
      }
      const targetIndex = normalized.length - 1 - activeIndex;
      return normalized.map((step, index) => ({
        ...step,
        status: index === targetIndex ? "active" : step.status
      }));
    },
    stepStatusClass(step = {}) {
      const status = String(step.status || "pending").toLowerCase();
      if (["done", "active", "partial", "empty", "error", "cancelled", "timeout", "waiting", "stopped", "unrecorded"].includes(status)) {
        return status;
      }
      return "pending";
    },
    executionTitle(message = {}) {
      if (message.status === "waiting") {
        return "\u7b49\u5f85\u6743\u9650\u786e\u8ba4";
      }
      if (message.status === "failed") {
        return "\u540e\u7aef\u6267\u884c\u672a\u5b8c\u6210";
      }
      if (message.status === "partial") {
        return "\u90e8\u5206\u7ed3\u679c";
      }
      if (message.status === "empty") {
        return "\u672a\u4ea7\u751f\u53ef\u5c55\u793a\u7ed3\u679c";
      }
      if (message.status === "cancelled") {
        return "\u5df2\u505c\u6b62\u672c\u6b21\u6267\u884c";
      }
      if (message.streaming || this.isExecutionRunning(message)) {
        const name = message.agentName || this.activeAgent?.name || "";
        return `\u6b63\u5728\u6267\u884c${name ? `: ${name}` : ""}`;
      }
      return "\u6267\u884c\u6b65\u9aa4";
    },
    canShowEvaluation(message = {}) {
      const status = String(message.status || "").toLowerCase();
      return message.role === "assistant"
        && (!!message.content || !!this.extractUiResponse(message)?.answer)
        && !!message.taskId
        && !message.streaming
        && !message.feedbackTime
        && !["waiting", "cancelled", "failed", "streaming", "running"].includes(status);
    },
    canExportMessagePdf(message = {}) {
      const status = String(message.status || "").toLowerCase();
      return this.pdfExportAllowed === true && message.role === "assistant"
        && (!!this.messageVisualReport(message)?.htmlReport?.entryFileId || (!!this.conversationId && !!message.id && !!message.taskId))
        && (this.messageHasRenderableContent(message) || this.messageVisualReport(message) || this.messageUiArtifact(message))
        && !message.streaming
        && !["waiting", "streaming", "running"].includes(status);
    },
    assistantName(message = {}) {
      return String(message.agentName || this.assistantDisplayName || "\u52a9\u624b").trim() || "\u52a9\u624b";
    },
    assistantAvatarLabel(message = {}) {
      const name = this.assistantName(message);
      const characters = Array.from(name);
      if (/[\u3400-\u9fff]/u.test(name)) {
        return characters.slice(0, 2).join("");
      }
      const words = name.split(/[\s_-]+/u).filter(Boolean);
      if (words.length > 1) {
        return words.slice(0, 2).map((word) => Array.from(word)[0]).join("").toUpperCase();
      }
      return characters.slice(0, 2).join("").toUpperCase() || "\u52a9\u624b";
    },
    runtimeAvatarLabel(message = {}) {
      return this.isExecutionRunning(message) || message.streaming ? "RUN" : this.assistantAvatarLabel(message);
    },
    runtimeRunId(message = {}) {
      const raw = message.taskId || message.runId || message.id || "";
      const text = String(raw || "").replace(/[^A-Za-z0-9-]/g, "");
      return text ? `Run #${text.slice(-12)}` : "Run #pending";
    },
    runtimeElapsed(message = {}) {
      const started = Number(message.startedAt || message.timestamp || Date.now());
      const running = this.isExecutionRunning(message) || message.streaming;
      const recorded = Number(message.latencyMs || (message.finishedAt ? Number(message.finishedAt) - started : 0));
      if (!running && !(recorded > 0)) {
        return "";
      }
      const elapsed = Math.max(0, running ? Number(this.runtimeClock || Date.now()) - started : recorded);
      if (elapsed < 1000) {
        return "0.0s";
      }
      if (elapsed < 60_000) {
        return `${(elapsed / 1000).toFixed(1)}s`;
      }
      const minutes = Math.floor(elapsed / 60_000);
      const seconds = Math.floor((elapsed % 60_000) / 1000);
      return `${minutes}m ${seconds}s`;
    },
    runtimeStageCards(message = {}) {
      const steps = this.visibleExecutionSteps(message);
      return steps
        .filter((step) => String(step.status || "").toLowerCase() !== "pending")
        .map((step, index) => ({
          ...step,
          id: step.id || `${message.id || "message"}-runtime-step-${index}`,
          order: index
        }));
    },
    runtimeProcessSteps(message = {}) {
      return this.businessProgress(message).steps;
    },
    isPrimaryRuntimeStage(step = {}) {
      const type = String(step.type || "").toUpperCase();
      const toolName = String(step.toolName || "").toLowerCase();
      if (["TOOL_CALL", "TOOL_RESULT"].includes(type)) return false;
      if (String(step.id || "").startsWith("runtime-tool:")) return true;
      if (["agent_lifecycle", "model_inference", "dag_validation", "dag_repair", "业务分析"].includes(toolName)) return true;
      return type !== "RUNTIME_OBSERVATION";
    },
    runtimePrimaryStageKey(step = {}) {
      const title = String(step.title || "");
      if (title.includes("生成回答")) return "business:final-answer";
      if (title.includes("生成执行计划")) return "business:planning";
      if (title.includes("DAG") || title.includes("校验执行计划")) return "business:plan-validation";
      if (title.includes("模型审查")) return `business:model-review:${step.id || "run"}`;
      return String(step.id || `${title}:${step.timestamp || 0}`);
    },
    runtimePrimaryPresentation(step = {}) {
      return {
        ...step,
        displayTime: this.formatTime(Number(step.timestamp || Date.now()))
      };
    },
    runtimeChildPresentation(step = {}) {
      return {
        ...step,
        displayTime: this.formatTime(Number(step.timestamp || Date.now()))
      };
    },
    runtimeStepMatchesStage(step = {}, stage = {}) {
      const text = `${step.title || ""} ${step.detail || ""} ${step.type || ""} ${step.toolName || ""}`.toLowerCase();
      const hasAny = (terms) => terms.some((term) => text.includes(String(term).toLowerCase()));
      const key = stage.key;
      if (key === "planner") {
        return hasAny(["plan", "planner", "problem_identification", "tool_discovery"]);
      }
      if (key === "memory") {
        return hasAny(["memory", "context", "history", "summary"]);
      }
      if (key === "asset") {
        return hasAny(["asset", "metadata", "table", "database_asset", "sql_metadata"]);
      }
      if (key === "knowledge") {
        return hasAny(["knowledge", "document", "web", "search"])
          && !hasAny(["asset", "metadata", "database_asset", "sql_metadata"]);
      }
      if (key === "sql_generate") {
        return hasAny(["sql generate", "generate sql"]);
      }
      if (key === "sql_execute") {
        return hasAny(["sql execute", "execute sql", "sql_query", "query"]);
      }
      if (key === "analysis") {
        return hasAny(["python", "analysis", "calculate", "compute"]);
      }
      if (key === "answer") {
        return hasAny(["answer", "assembly", "response", "final"]);
      }
      return false;
    },
    runtimeProgress(message = {}) {
      const progress = this.businessProgress(message);
      if (progress.status === 'done') return 100;
      return progress.completed / progress.total * 100;
    },
    runtimeStatusLabel(message = {}) {
      return { active: '进行中', waiting: '等待确认', done: '已完成', partial: '部分完成', empty: '需要补充输入',
        error: '执行失败', cancelled: '已取消', timeout: '已超时' }[this.businessProgress(message).status] || '等待中';
    },
    runtimeStageStatusText(step = {}, message = {}) {
      const status = String(step.status || "pending").toLowerCase();
      if (status === 'timeout') return '已超时';
      if (status === 'unrecorded') return '未单独记录';
      if (status === 'stopped') return '已终止';
      if (status === 'waiting') return '等待确认';
      if (status === "done") {
        return "已完成";
      }
      if (status === "active") {
        const elapsed = this.runtimeElapsed(message);
        return elapsed ? `进行中 · ${elapsed}` : "进行中";
      }
      if (status === "partial") {
        return "部分完成";
      }
      if (status === "empty") {
        return "需要补充输入";
      }
      if (status === "error") {
        return "失败";
      }
      if (status === "cancelled") {
        return "已取消";
      }
      if (status === "warning") {
        return "检测到问题";
      }
      if (status === "repairing") {
        return "修复中";
      }
      if (status === "repaired") {
        return "已修复";
      }
      return "等待中";
    },
    runtimeEvents(message = {}) {
      const cards = this.runtimeStageCards(message)
        .filter((step) => !["pending"].includes(String(step.status || "").toLowerCase()))
        .slice(-20);
      return cards.map((step) => ({
        id: `${step.id}-event`,
        time: this.formatTime(Number(step.timestamp || message.timestamp || Date.now())),
        title: step.title,
        detail: step.detail || "",
        toolName: step.toolName || "",
        status: String(step.status || "pending").toLowerCase(),
        statusText: this.runtimeStageStatusText(step, message),
        label: `${step.title} · ${this.runtimeStageStatusText(step, message)}`
      }));
    },
    runtimeEventGroups(message = {}) {
      const groups = [];
      const toolGroups = new Map();
      this.runtimeEvents(message).forEach((event) => {
        const toolName = String(event.toolName || "").trim();
        if (!toolName) {
          groups.push({
            ...event,
            grouped: false,
            children: [event],
            active: event.status === "active"
          });
          return;
        }
        const key = `tool:${toolName}`;
        let group = toolGroups.get(key);
        if (!group) {
          group = {
            id: key,
            grouped: true,
            toolName,
            label: toolName,
            time: event.time,
            children: [],
            active: false
          };
          toolGroups.set(key, group);
          groups.push(group);
        }
        group.children.push(event);
        group.time = event.time;
        group.active = group.active || ["active", "repairing"].includes(event.status);
        group.statusText = group.active
          ? "进行中"
          : event.status === "error" ? "失败" : event.status === "repaired" ? "已修复" : "已完成";
      });
      return groups.slice(-12);
    },
    runtimeToolCalls(message = {}) {
      const steps = this.visibleExecutionSteps(message)
        .filter((step) => step.toolName && ["TOOL_CALL", "TOOL_RESULT", "RUNTIME_STEP", "RUNTIME_OBSERVATION"].includes(String(step.type || "").toUpperCase()));
      const explicit = steps.filter((step) => ["TOOL_CALL", "TOOL_RESULT"].includes(String(step.type || "").toUpperCase()));
      const governance = steps.filter((step) => String(step.type || "").toUpperCase() === "RUNTIME_OBSERVATION"
        && ["warning", "repairing", "repaired"].includes(String(step.status || "").toLowerCase()));
      // Runtime lifecycle observations describe backend progress; they are not tool calls.
      // Only explicit tool events (plus tool-governance warnings) belong in this panel.
      const selected = [...governance, ...explicit]
        .sort((left, right) => Number(left.timestamp || 0) - Number(right.timestamp || 0));
      if (selected.length) {
        return selected.map((step, index) => {
          const status = !this.isExecutionRunning(message) && !message.streaming && step.status === "active"
            ? "done"
            : step.status;
          return {
            id: step.id || `${message.id || "message"}-tool-${index}`,
            name: step.toolName,
            detail: step.detail || step.title || "",
            status,
            latencyMs: step.latencyMs,
            timestamp: step.timestamp
          };
        });
      }
      return (Array.isArray(message.traces) ? message.traces : [])
        .filter((trace) => trace?.toolName || trace?.displayName)
        .map((trace, index) => ({
          id: `trace:${trace.toolName || trace.displayName}:${trace.startedAt || index}`,
          name: trace.displayName || trace.toolName,
          detail: trace.displayName && trace.toolName && trace.displayName !== trace.toolName ? trace.toolName : "",
          status: trace.success === false ? "error" : "done",
          latencyMs: trace.durationMs,
          timestamp: trace.startedAt || message.timestamp
        }));
    },
    toolCallDone(call = {}) {
      return ["done", "partial", "empty"].includes(String(call.status || "").toLowerCase());
    },
    toolCallFailed(call = {}) {
      return ["error", "failed", "cancelled"].includes(String(call.status || "").toLowerCase());
    },
    toolCallWarning(call = {}) {
      return String(call.status || "").toLowerCase() === "warning";
    },
    toolCallRepairing(call = {}) {
      return String(call.status || "").toLowerCase() === "repairing";
    },
    toolCallRepaired(call = {}) {
      return String(call.status || "").toLowerCase() === "repaired";
    },
    toolCallStateClass(call = {}) {
      return {
        done: this.toolCallDone(call),
        failed: this.toolCallFailed(call),
        warning: this.toolCallWarning(call),
        repairing: this.toolCallRepairing(call),
        repaired: this.toolCallRepaired(call),
        active: !this.toolCallDone(call)
          && !this.toolCallFailed(call)
          && !this.toolCallWarning(call)
          && !this.toolCallRepairing(call)
          && !this.toolCallRepaired(call)
      };
    },
    toolCallStatusLabel(call = {}) {
      if (this.toolCallRepairing(call)) return "修复中";
      if (this.toolCallRepaired(call)) return "已修复";
      if (this.toolCallWarning(call)) return "检测到问题";
      if (this.toolCallFailed(call)) return call.latencyMs ? `失败 · ${call.latencyMs}ms` : "失败";
      if (this.toolCallDone(call)) return call.latencyMs ? `完成 · ${call.latencyMs}ms` : "完成";
      return "运行中";
    },
    runtimeToolStatusClass(message = {}) {
      const calls = this.runtimeToolCalls(message);
      const messageStatus = String(message.status || "").toLowerCase();
      if (["failed", "cancelled"].includes(messageStatus)) {
        return "failed";
      }
      if (calls.some((call) => this.toolCallRepairing(call))) {
        return "repairing";
      }
      const hasFailedCall = calls.some((call) => this.toolCallFailed(call));
      if (
        this.isExecutionRunning(message)
        || message.streaming
        || calls.some((call) => !this.toolCallDone(call)
          && !this.toolCallFailed(call)
          && !this.toolCallWarning(call)
          && !this.toolCallRepaired(call))
      ) {
        return hasFailedCall ? "degraded" : "running";
      }
      if (hasFailedCall) return "degraded";
      if (calls.some((call) => this.toolCallRepaired(call))) {
        return "repaired";
      }
      return "completed";
    },
    runtimeToolStatusLabel(message = {}) {
      const status = this.runtimeToolStatusClass(message);
      if (status === "failed") {
        return "失败";
      }
      if (status === "running") {
        return "正在内部运行";
      }
      if (status === "repairing") {
        return "正在自动修复";
      }
      if (status === "repaired") {
        const repaired = this.runtimeToolCalls(message).filter((call) => this.toolCallRepaired(call)).length;
        return `已自动修复（${repaired}）`;
      }
      if (status === "degraded") {
        if (this.isExecutionRunning(message) || message.streaming) return "局部失败，继续运行";
        const repaired = this.runtimeToolCalls(message).some((call) => this.toolCallRepaired(call));
        return repaired ? "已修复，存在局部失败" : "部分调用失败";
      }
      return `完成（${this.runtimeToolCalls(message).length} 项）`;
    },
    renderMarkdown(content, message = {}, fragment = false) {
      const sourceContext=message.memoryContext || {};
      const nativeReportImages = !!this.liveResultsTarget?.(message, true);
      if(sourceContext.codingTaskProtocol==='runtime_os.coding.v2' && sourceContext.codingResultFormat==='WORKSPACE_FILES') {
        // Literal artifacts must retain indentation, parameters, and string values.
        // MarkdownIt still escapes HTML and rejects unsafe link protocols.
        return markdown.render(String(content ?? ''), { nativeReportImages });
      }
      const display = message.role === "user" ? String(content ?? "") : publicPlanningError(content);
      const prepared = this.prepareMarkdownContent(display, message);
      const uiContract = fragment ? null : this.uiRenderContract(message, prepared.content);
      if (uiContract) {
        const rendered = stripWebCitationMarkersFromHtml(
          this.renderUiRenderContract(uiContract, new Set(prepared.citationUrls), prepared.pages, nativeReportImages)
        );
        return collapseRecordCoverageEvidenceHtml(
          this.collapseToolEvidenceHtml(this.enhanceResultTables(rendered))
        );
      }
      const rendered = stripWebCitationMarkersFromHtml(renderNormalizedMarkdown(prepared.content, {
        preserveMarkdownSource: message.role === "user",
        nativeReportImages,
        webCitationUrls: new Set(prepared.citationUrls)
      }));
      return collapseRecordCoverageEvidenceHtml(
        this.collapseToolEvidenceHtml(this.enhanceResultTables(rendered))
      );
    },
    messageVisualReport(message = {}) {const report=this.extractUiResponse(message)?.visualReport || message.metadata?.visualReport || message.metadata?.agent?.visualReport;return report?.schemaVersion==='python_visual_report.v1'?report:null;},
    messageAnalyticalReport(message = {}) {
      const report = this.extractUiResponse(message)?.analyticalReport || message.metadata?.analyticalReport
        || message.metadata?.agent?.analyticalReport;
      return report?.schemaVersion === 'analytical_report.v1' && report.blocks?.length ? report : null;
    },
    hasComposedAnalysisReport(message = {}) {
      return this.messageUiArtifact(message)?.renderMode === 'analytical';
    },
    enhanceResultTables(html = "") {
      return enhanceSharedResultTables(html);
    },
    collapseToolEvidenceHtml(html = "") {
      let source = String(html || "");
      const headingPattern = /<h([1-4])(?:\s[^>]*)?>([\s\S]*?)<\/h\1>/gi;
      const headings = [...source.matchAll(headingPattern)];
      const targets = headings.map((match, index) => ({
        match,
        bodyEnd: headings
          .slice(index + 1)
          .find((candidate) => Number(candidate[1]) <= Number(match[1]))?.index ?? source.length
      })).filter(({ match }) => {
        if (Number(match[1]) < 2) {
          return false;
        }
        const title = this.decodeHtml(String(match[2] || "").replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim());
        return /工具(?:执行|调用|运行)?(?:证据|证明|链路|结果)|Tool\s+(?:execution\s+)?(?:evidence|trace|calls?)/i.test(title);
      });
      if (!targets.length) {
        return source;
      }
      const sections = targets.map(({ match: target, bodyEnd }) => {
        const bodyStart = target.index + target[0].length;
        const body = source.slice(bodyStart, bodyEnd).trim();
        return {
          start: target.index,
          end: bodyEnd,
          body,
          items: body ? this.extractToolEvidenceItems(body) : []
        };
      }).filter((section) => section.body);
      if (!sections.length) {
        return source;
      }
      const items = sections.flatMap((section) => section.items);
      const mergedBody = items.length
        ? `<div class="tool-evidence-list">${items.map((item) => this.renderToolEvidenceItem(item)).join("")}</div>`
        : sections.map((section) => section.body).join("");
      const collapsed = [
        '<details class="tool-evidence-details">',
        `<summary><span>证据 · 工具执行证据</span><small>${items.length ? `${items.length} 条` : "点击查看"}</small></summary>`,
        `<div class="tool-evidence-body">${mergedBody}</div>`,
        '</details>'
      ].join("");
      [...sections].reverse().forEach((section) => {
        source = `${source.slice(0, section.start)}${source.slice(section.end)}`;
      });
      const insertAt = sections[0].start;
      source = `${source.slice(0, insertAt)}${collapsed}${source.slice(insertAt)}`;
      return source;
    },    formatToolEvidenceBody(body = "") {
      const items = this.extractToolEvidenceItems(body);
      if (!items.length) {
        return body;
      }
      return `<div class="tool-evidence-list">${items.map((item) => this.renderToolEvidenceItem(item)).join("")}</div>`;
    },
    extractToolEvidenceItems(body = "") {
      const source = String(body || "");
      const liMatches = [...source.matchAll(/<li[^>]*>([\s\S]*?)<\/li>/gi)];
      const candidates = liMatches.length ? liMatches.map((match) => match[1]) : [source];
      return candidates
        .map((candidate) => this.parseToolEvidenceItem(candidate))
        .filter(Boolean);
    },
    parseToolEvidenceItem(fragment = "") {
      const codeMatch = /<code[^>]*>([\s\S]*?)<\/code>/i.exec(fragment);
      const text = this.decodeHtml(fragment.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim());
      const toolName = this.decodeHtml(codeMatch?.[1] || "").trim() || this.firstToolEvidenceToken(text);
      const semantic = this.matchToolEvidenceText(text, /[\[\u3010]\s*([^\]\u3011]+)\s*[\]\u3011]\s*[:\uFF1A]/);
      const status = /\b(success|succeeded|ok)\b/i.test(text) || text.includes("\u6210\u529f")
        ? "success"
        : /\b(failed|failure|error)\b/i.test(text) || text.includes("\u5931\u8d25")
          ? "failed"
          : this.matchToolEvidenceText(text, /\b(success|failed|error)\b/i);
      const evidenceType = this.matchToolEvidenceText(text, /(?:\u8bc1\u636e\u7c7b\u578b|evidence\s*type)\s*[=:\uFF1A]?\s*([A-Za-z0-9_-]+)/i);
      const durationMs = this.matchToolEvidenceText(text, /(?:\u8017\u65f6\s*ms|duration\s*ms)\s*[=:\uFF1A]?\s*(\d+)/i);
      const outputKeyText = this.matchToolEvidenceText(text, /(?:\u8f93\u51fa\u952e|output\s*keys?)\s*[=:\uFF1A]\s*(.*?)(?:\s*(?:\u7b49\s*\d+\s*\u9879|summary|\u6458\u8981)\s*[=:\uFF1A]|$)/i);
      const outputKeyTotal = this.matchToolEvidenceText(text, /(?:\u8f93\u51fa\u952e|output\s*keys?)\s*[=:\uFF1A].*?\u7b49\s*(\d+)\s*\u9879/i);
      const summary = this.matchToolEvidenceText(text, /(?:\u6458\u8981|summary)\s*[=:\uFF1A]\s*(.+)$/i);
      const outputKeys = String(outputKeyText || "")
        .split(/[,\uFF0C]\s*/)
        .map((item) => item.trim())
        .filter(Boolean);
      if (!toolName && !semantic && !status && !evidenceType && !durationMs && !outputKeys.length && !summary) {
        return null;
      }
      return {
        toolName,
        semantic,
        status: status || "-",
        statusClass: /fail|error/i.test(status || "") ? "failed" : "success",
        evidenceType: evidenceType || "-",
        durationMs: durationMs || "",
        outputKeys,
        outputKeyTotal: outputKeyTotal || "",
        summary: summary || ""
      };
    },
    renderToolEvidenceItem(item = {}) {
      const duration = item.durationMs
        ? `${escapeHtml(item.durationMs)} ms${Number(item.durationMs) >= 1000 ? ` / ${(Number(item.durationMs) / 1000).toFixed(1)} s` : ""}`
        : "-";
      const outputKeys = item.outputKeys.slice(0, 14);
      const keyChips = outputKeys.length
        ? outputKeys.map((key) => `<code>${escapeHtml(key)}</code>`).join("")
        : '<span class="tool-evidence-muted">-</span>';
      const total = item.outputKeyTotal || item.outputKeys.length;
      const more = Number(total) > outputKeys.length
        ? `<span class="tool-evidence-more">${escapeHtml(total)} total</span>`
        : "";
      return [
        `<article class="tool-evidence-item ${escapeHtml(item.statusClass)}">`,
        '<header>',
        '<div>',
        `<strong><code>${escapeHtml(item.toolName || "-")}</code></strong>`,
        item.semantic ? `<small>${escapeHtml(item.semantic)}</small>` : "",
        '</div>',
        `<span class="tool-evidence-status">${escapeHtml(item.status || "-")}</span>`,
        '</header>',
        '<dl class="tool-evidence-meta">',
        `<div><dt>Evidence</dt><dd>${escapeHtml(item.evidenceType || "-")}</dd></div>`,
        `<div><dt>Duration</dt><dd>${duration}</dd></div>`,
        '</dl>',
        '<section class="tool-evidence-keys">',
        `<strong>Output keys</strong><div>${keyChips}${more}</div>`,
        '</section>',
        item.summary ? `<p class="tool-evidence-summary"><strong>Summary</strong>${escapeHtml(item.summary)}</p>` : "",
        '</article>'
      ].join("");
    },
    matchToolEvidenceText(text = "", pattern) {
      const match = pattern.exec(String(text || ""));
      return match?.[1] ? String(match[1]).trim() : "";
    },
    firstToolEvidenceToken(text = "") {
      const match = /^\s*([^\s:]+)/.exec(String(text || ""));
      return match?.[1] || "";
    },
    decodeHtml(value = "") {
      const entities = {
        amp: "&",
        lt: "<",
        gt: ">",
        quot: '"',
        "#039": "'",
        nbsp: " "
      };
      return String(value || "").replace(/&([^;]+);/g, (match, entity) => entities[entity] || match);
    },
    metadataColumnSections(message = {}) {
      const traces = Array.isArray(message.traces) ? message.traces : [];
      if (!traces.length) {
        return [];
      }
      const sections = [];
      const sectionIndex = new Map();
      traces.forEach((trace) => {
        [
          trace?.output,
          trace?.structuredContent,
          trace?.data,
          trace?.result,
          trace?.toolOutput,
          trace?.response,
          trace
        ].forEach((candidate) => {
          this.collectMetadataColumnSections(
            this.parseMetadataTracePayload(candidate),
            sections,
            sectionIndex,
            new WeakSet()
          );
        });
      });
      return sections;
    },
    parseMetadataTracePayload(value) {
      if (!value || typeof value !== "string") {
        return value;
      }
      const text = value.trim();
      if (!text || !/^[{\[]/.test(text)) {
        return value;
      }
      try {
        return JSON.parse(text);
      } catch (error) {
        return value;
      }
    },
    collectMetadataColumnSections(value, sections, sectionIndex, visited) {
      const current = this.parseMetadataTracePayload(value);
      if (typeof current === "string") {
        this.collectMetadataColumnSectionsFromText(current, sections, sectionIndex);
        return;
      }
      if (!current || typeof current !== "object") {
        return;
      }
      if (visited.has(current)) {
        return;
      }
      visited.add(current);
      if (Array.isArray(current)) {
        current.forEach((item) => this.collectMetadataColumnSections(item, sections, sectionIndex, visited));
        return;
      }
      if (this.looksLikeMetadataColumns(current.columns)) {
        this.addMetadataColumnSection(current, sections, sectionIndex);
      }
      Object.entries(current).forEach(([key, child]) => {
        if (key === "columns") {
          return;
        }
        this.collectMetadataColumnSections(child, sections, sectionIndex, visited);
      });
    },
    collectMetadataColumnSectionsFromText(text = "", sections, sectionIndex) {
      const source = String(text || "");
      const tablePattern = /###\s+Table\s+\d+\s*:\s*`([^`]+)`([\s\S]*?)(?=\n###\s+Table\s+\d+\s*:|\n##\s+|$)/gi;
      for (const match of source.matchAll(tablePattern)) {
        const qualifiedName = this.stripMetadataMarkdownCell(match[1]);
        const body = match[2] || "";
        const lines = body.split(/\r?\n/).filter((line) => /^\s*\|/.test(line));
        const headerIndex = lines.findIndex((line) => /\|\s*(?:Column|Field|字段)/i.test(line));
        if (!qualifiedName || headerIndex < 0) {
          continue;
        }
        const columns = lines.slice(headerIndex + 2)
          .map((line) => this.metadataMarkdownCells(line))
          .filter((cells) => cells.length >= 6 && /^\d+$/.test(cells[0]))
          .map((cells, index) => ({
            ordinalPosition: Number(cells[0]) - 1 || index,
            name: cells[1],
            columnType: cells[2],
            columnKey: cells[3],
            nullable: cells[4],
            comment: cells[5]
          }));
        if (columns.length) {
          this.addMetadataColumnSection({ tableName: qualifiedName, columns }, sections, sectionIndex);
        }
      }
    },
    metadataMarkdownCells(line = "") {
      const protectedPipes = String(line || "").replace(/\\\|/g, "\u0000");
      return protectedPipes
        .replace(/^\s*\|/, "")
        .replace(/\|\s*$/, "")
        .split("|")
        .map((cell) => this.stripMetadataMarkdownCell(cell.replace(/\u0000/g, "|")));
    },
    stripMetadataMarkdownCell(value = "") {
      return String(value || "")
        .trim()
        .replace(/^`+|`+$/g, "")
        .replace(/\\([|`])/g, "$1")
        .trim();
    },
    looksLikeMetadataColumns(columns) {
      if (!Array.isArray(columns) || !columns.length) {
        return false;
      }
      const first = columns.find((item) => item && typeof item === "object");
      if (!first) {
        return false;
      }
      return !!(first.name || first.columnName || first.fieldName)
        && !!(first.dataType || first.columnType || first.type || first.table || first.schema || first.ordinalPosition !== undefined);
    },
    addMetadataColumnSection(result = {}, sections, sectionIndex) {
      const rawColumns = Array.isArray(result.columns) ? result.columns : [];
      const firstColumn = rawColumns.find((item) => item && typeof item === "object") || {};
      const location = result.location && typeof result.location === "object" ? result.location : {};
      const tableName = this.metadataText(result.tableName || result.table || location.tableName || location.table || result.name || firstColumn.table);
      const schemaName = this.metadataText(result.schemaName || result.schema || location.schemaName || location.schema || firstColumn.schema);
      const databaseName = this.metadataText(result.databaseName || result.database || location.databaseName || location.database || firstColumn.database);
      const datasourceId = this.metadataText(result.datasourceId || result.assetId || location.datasourceId || location.assetId || firstColumn.datasourceId);
      const identity = [
        datasourceId,
        databaseName,
        schemaName,
        tableName || `metadata-${sections.length + 1}`
      ].join(".");
      let section = sectionIndex.get(identity);
      if (!section) {
        const titleParts = [databaseName, schemaName, tableName].filter(Boolean);
        section = {
          id: identity,
          title: titleParts.length ? titleParts.join(".") : `元数据字段组 ${sections.length + 1}`,
          comment: this.metadataText(result.comment || result.tableComment || location.tableComment || location.comment || result.description || result.summary),
          columns: [],
          columnIndex: new Set()
        };
        sectionIndex.set(identity, section);
        sections.push(section);
      }
      rawColumns
        .map((column, index) => this.normalizeMetadataColumn(column, index, section))
        .filter(Boolean)
        .forEach((column) => {
          if (section.columnIndex.has(column.id)) {
            return;
          }
          section.columnIndex.add(column.id);
          section.columns.push(column);
        });
      section.columns.sort((left, right) => left.sortOrdinal - right.sortOrdinal || left.name.localeCompare(right.name));
    },
    normalizeMetadataColumn(column = {}, index = 0, section = {}) {
      if (!column || typeof column !== "object") {
        return null;
      }
      const name = this.metadataText(column.name || column.columnName || column.fieldName || column.COLUMN_NAME);
      if (!name) {
        return null;
      }
      const ordinalValue = Number(column.ordinalPosition ?? column.position ?? column.ordinal ?? index);
      const sortOrdinal = Number.isFinite(ordinalValue) ? ordinalValue : index;
      const ordinal = sortOrdinal >= 0 ? sortOrdinal + 1 : index + 1;
      const nullable = column.nullable === true
        ? "Yes"
        : column.nullable === false
          ? "No"
          : this.metadataText(column.nullable || column.isNullable || "");
      return {
        id: `${section.id || "metadata"}:${name}`,
        name,
        type: this.metadataText(column.dataType || column.columnType || column.type || column.COLUMN_TYPE || column.DATA_TYPE),
        key: this.metadataText(column.columnKey || column.key || column.primaryKey || column.COLUMN_KEY),
        nullable: nullable || "-",
        comment: this.metadataText(column.comment || column.description || column.remark || column.remarks || column.COLUMN_COMMENT),
        ordinal,
        sortOrdinal
      };
    },
    metadataText(value) {
      if (value === null || value === undefined) {
        return "";
      }
      if (typeof value === "object") {
        return "";
      }
      return String(value).trim();
    },
    metadataTableCatalog(message = {}) {
      const traces = Array.isArray(message.traces) ? message.traces : [];
      const catalog = {
        totalMatched: 0,
        catalogTruncated: false,
        rows: []
      };
      if (!traces.length) {
        return catalog;
      }
      const seen = new Set();
      traces.forEach((trace) => {
        [
          trace?.output,
          trace?.structuredContent,
          trace?.data,
          trace?.result,
          trace?.toolOutput,
          trace?.response,
          trace
        ].forEach((candidate) => {
          this.collectMetadataTableCatalog(
            this.parseMetadataTracePayload(candidate),
            catalog,
            seen,
            new WeakSet()
          );
        });
      });
      if (!catalog.totalMatched) {
        catalog.totalMatched = catalog.rows.length;
      }
      catalog.rows = catalog.rows.map((row, index) => ({
        ...row,
        index: index + 1
      }));
      return catalog;
    },
    collectMetadataTableCatalog(value, catalog, seen, visited) {
      const current = this.parseMetadataTracePayload(value);
      if (typeof current === "string") {
        this.collectMetadataTableCatalogFromText(current, catalog, seen);
        return;
      }
      if (!current || typeof current !== "object") {
        return;
      }
      if (visited.has(current)) {
        return;
      }
      visited.add(current);
      if (Array.isArray(current)) {
        current.forEach((item) => this.collectMetadataTableCatalog(item, catalog, seen, visited));
        return;
      }
      if (Array.isArray(current.tableCatalog)) {
        const totalMatched = Number(current.totalMatched);
        if (Number.isFinite(totalMatched) && totalMatched > catalog.totalMatched) {
          catalog.totalMatched = totalMatched;
        }
        catalog.catalogTruncated = catalog.catalogTruncated || current.catalogTruncated === true;
        current.tableCatalog
          .map((item) => this.normalizeMetadataCatalogRow(item))
          .filter(Boolean)
          .forEach((row) => {
            if (seen.has(row.id)) {
              return;
            }
            seen.add(row.id);
            catalog.rows.push(row);
          });
      }
      if (current.location && Array.isArray(current.columns)) {
        const row = this.normalizeMetadataCatalogRow({
          ...current.location,
          assetId: current.assetId || current.datasourceId || current.location.assetId || current.location.datasourceId,
          score: current.score,
          tableComment: current.tableComment || current.comment || current.location.tableComment || current.location.comment
        });
        if (row && !seen.has(row.id)) {
          seen.add(row.id);
          catalog.rows.push(row);
        }
      }
      Object.entries(current).forEach(([key, child]) => {
        if (key === "tableCatalog") {
          return;
        }
        this.collectMetadataTableCatalog(child, catalog, seen, visited);
      });
    },
    collectMetadataTableCatalogFromText(text = "", catalog, seen) {
      const source = String(text || "");
      const totalMatch = /totalMatched\s*=\s*(\d+)/i.exec(source);
      if (totalMatch) {
        catalog.totalMatched = Math.max(catalog.totalMatched, Number(totalMatch[1]) || 0);
      }
      catalog.catalogTruncated = catalog.catalogTruncated || /catalogTruncated\s*=\s*true/i.test(source);
      const catalogSection = /##\s+Matched table catalog([\s\S]*?)(?=\n##\s+|$)/i.exec(source)?.[1] || "";
      const lines = catalogSection.split(/\r?\n/).filter((line) => /^\s*\|/.test(line));
      const headerIndex = lines.findIndex((line) => /\|\s*Table\s*\|/i.test(line));
      if (headerIndex >= 0) {
        lines.slice(headerIndex + 2)
          .map((line) => this.metadataMarkdownCells(line))
          .filter((cells) => cells.length >= 5 && /^\d+$/.test(cells[0]))
          .map((cells) => this.normalizeMetadataCatalogRow({
            database: cells[1],
            schema: cells[2],
            tableName: cells[3],
            tableComment: cells[4]
          }))
          .filter(Boolean)
          .forEach((row) => {
            if (!seen.has(row.id)) {
              seen.add(row.id);
              catalog.rows.push(row);
            }
          });
      }
      const detailPattern = /###\s+Table\s+\d+\s*:\s*`([^`]+)`/gi;
      for (const match of source.matchAll(detailPattern)) {
        const qualifiedName = this.stripMetadataMarkdownCell(match[1]);
        const row = this.normalizeMetadataCatalogRow({ tableName: qualifiedName });
        if (row && !seen.has(row.id)) {
          seen.add(row.id);
          catalog.rows.push(row);
        }
      }
    },
    normalizeMetadataCatalogRow(item = {}) {
      if (!item || typeof item !== "object") {
        return null;
      }
      const tableName = this.metadataText(item.tableName || item.table || item.name);
      if (!tableName) {
        return null;
      }
      const database = this.metadataText(item.database || item.databaseName);
      const schema = this.metadataText(item.schema || item.schemaName);
      const assetId = this.metadataText(item.assetId || item.datasourceId);
      return {
        id: [assetId, database, schema, tableName].join("."),
        database,
        schema,
        tableName,
        tableComment: this.metadataText(item.tableComment || item.comment || item.description),
        score: this.metadataText(item.score)
      };
    },
    extractUiResponse(message = {}) {
      const candidates = [
        message.uiResponse,
        message.metadata?.uiResponse,
        message.executionResult?.uiResponse,
        message.metadata?.executionResult?.uiResponse
      ];
      const explicit = candidates.find((candidate) => candidate && typeof candidate === "object");
      if (explicit) {
        return explicit;
      }
      const citations = message.citations || message.sources || [];
      const evidencePremises = message.evidencePremises || [];
      const hasProtocolMetadata = message.confidence !== undefined
        || (Array.isArray(citations) && citations.length > 0)
        || (Array.isArray(evidencePremises) && evidencePremises.length > 0);
      if (!hasProtocolMetadata) {
        return null;
      }
      return {
        contractVersion: "ui_response_v1",
        status: message.status || "",
        answer: message.content || "",
        citations,
        evidencePremises,
        confidence: message.confidence ?? null,
        evidenceSummary: message.evidenceSummary || ""
      };
    },
    uiRenderContract(message = {}, fallbackContent = "") {
      const uiResponse = this.extractUiResponse(message);
      if (!uiResponse) {
        return null;
      }
      const answerBlocks = this.normalizeUiAnswerBlocks(uiResponse, fallbackContent);
      if (String(uiResponse.status || message.status).toUpperCase() === "FAILED") {
        for (const block of answerBlocks) block.text = publicPlanningError(block.text);
      }
      const citations = this.normalizeUiCitations(uiResponse.citations || message.sources || []);
      const steps = [];
      const warnings = this.normalizeUiWarnings(uiResponse);
      const evidenceSummary = this.cleanUiProtocolText(uiResponse.evidenceSummary || "");
      const confidence = this.normalizeUiConfidence(uiResponse.confidence);
      const hasRenderableContent = answerBlocks.length || citations.length || warnings.length || evidenceSummary || confidence !== null;
      if (!hasRenderableContent) {
        return null;
      }
      return {
        contractVersion: uiResponse.uiRenderContractVersion || "ui_render_contract_v1",
        sourceContractVersion: uiResponse.contractVersion || "",
        status: String(uiResponse.status || message.status || "").trim(),
        answerBlocks,
        citations,
        steps,
        confidence,
        warnings,
        evidenceSummary
      };
    },
    normalizeUiAnswerBlocks(uiResponse = {}, fallbackContent = "") {
      const rawBlocks = Array.isArray(uiResponse.answerBlocks) ? uiResponse.answerBlocks : [];
      const blocks = rawBlocks
        .map((block) => {
          if (typeof block === "string") {
            return { type: "markdown", text: this.cleanUiProtocolText(block) };
          }
          if (!block || typeof block !== "object") {
            return null;
          }
          return {
            type: String(block.type || "markdown").trim().toLowerCase(),
            text: this.cleanUiProtocolText(block.text || block.content || block.answer || "")
          };
        })
        .filter((block) => block?.text);
      if (blocks.length) {
        return blocks;
      }
      const answer = this.cleanUiProtocolText(
        selectCompleteMessageContent(uiResponse.answer, fallbackContent)
      );
      return answer ? [{ type: "markdown", text: answer }] : [];
    },
    normalizeUiCitations(citations = []) {
      if (!Array.isArray(citations)) {
        return [];
      }
      return citations
        .map((citation, index) => {
          if (!citation || typeof citation !== "object") {
            return null;
          }
          const sourceRef = String(citation.sourceRef || citation.refId || citation.docId || citation.source || "").trim();
          const rawTitle = String(citation.title || citation.name || citation.sourceTitle || citation.documentName || "").trim();
          const title = this.cleanUiCitationTitle(rawTitle || sourceRef, index);
          const text = this.cleanUiProtocolText(citation.text || citation.snippet || citation.content || citation.summary || "");
          const urlCandidate = citation.url || citation.link || citation.href || citation.sourceUrl
            || (/^https?:\/\//i.test(sourceRef) ? sourceRef : "");
          const url = String(urlCandidate || "").trim();
          const publisher = this.cleanUiProtocolText(
            citation.publisher || citation.siteName || citation.sourceName || citation.organization || ""
          );
          const publishDate = String(citation.publishDate || citation.publishedAt || citation.publish_time || "").trim();
          return { title, text, url, sourceRef, publisher, publishDate };
        })
        .filter(Boolean);
    },
    cleanUiCitationTitle(value, index = 0) {
      const text = String(value || "").trim();
      if (!text || /^doc:\/\//i.test(text) || /^\d{8}_[a-f0-9]{6,}$/i.test(text)) {
        return `\u6587\u6863 ${index + 1}`;
      }
      return this.cleanUiProtocolText(text) || `\u6587\u6863 ${index + 1}`;
    },
    normalizeUiSteps(steps = []) {
      if (!Array.isArray(steps)) {
        return [];
      }
      return steps
        .map((step, index) => {
          if (typeof step === "string") {
            const text = this.cleanUiProtocolText(step);
            return text ? { title: `\u6b65\u9aa4 ${index + 1}`, text } : null;
          }
          if (!step || typeof step !== "object") {
            return null;
          }
          const title = this.cleanUiProtocolText(step.title || step.name || step.label || `\u6b65\u9aa4 ${index + 1}`);
          const text = this.cleanUiProtocolText(step.text || step.content || step.summary || step.action || step.claim || "");
          return title || text ? { title, text } : null;
        })
        .filter(Boolean);
    },
    normalizeUiWarnings(uiResponse = {}) {
      const rawWarnings = Array.isArray(uiResponse.warnings) ? uiResponse.warnings : [];
      const warnings = rawWarnings
        .map((warning) => this.cleanUiProtocolText(warning?.message || warning?.text || warning))
        .filter(Boolean);
      const status = String(uiResponse.status || "").trim().toUpperCase();
      if (["FAILED", "PARTIAL", "PARTIAL_SUCCESS", "EMPTY", "NO_PRESENTABLE_RESULT", "TIME_BUDGET_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED", "CONFLICTED"].includes(status) && !warnings.length) {
        warnings.push(this.uiStatusWarning(status));
      }
      return warnings.filter(Boolean);
    },
    uiStatusWarning(status) {
      if (status === "FAILED") {
        return "\u672c\u6b21\u6267\u884c\u672a\u5b8c\u6210\uff0c\u7ed3\u679c\u53ef\u80fd\u4e0d\u5b8c\u6574\u3002";
      }
      if (status === "EMPTY") {
        return "\u672a\u627e\u5230\u53ef\u76f4\u63a5\u5c55\u793a\u7684\u7ed3\u679c\u3002";
      }
      if (status === "NO_PRESENTABLE_RESULT") {
        return "\u6267\u884c\u5df2\u7ed3\u675f\uff0c\u4f46\u7ed3\u679c\u6574\u7406\u5931\u8d25\uff1b\u5df2\u4fdd\u7559\u5de5\u5177\u8f68\u8ff9\u548c\u7ed3\u6784\u5316\u8bc1\u636e\u3002";
      }
      if (status === "TIME_BUDGET_EXHAUSTED") {
        return "\u8bca\u65ad\u603b\u6267\u884c\u65f6\u95f4\u5df2\u8fbe\u4e0a\u9650\uff1b\u5df2\u5b8c\u6210\u7684\u8bc1\u636e\u4ecd\u7136\u4fdd\u7559\u3002";
      }
      if (status === "MODEL_BUDGET_EXHAUSTED") {
        return "\u6a21\u578b\u8c03\u7528\u9884\u7b97\u5df2\u8017\u5c3d\uff1b\u9875\u9762\u5c55\u793a\u7684\u662f\u8fd0\u884c\u65f6\u751f\u6210\u7684\u786e\u5b9a\u6027\u6267\u884c\u6e05\u5355\u3002";
      }
      if (status === "CONFLICTED") {
        return "\u8bc1\u636e\u4e4b\u95f4\u5b58\u5728\u51b2\u7a81\uff0c\u5df2\u4fdd\u7559\u8fb9\u754c\u8bf4\u660e\u3002";
      }
      return "\u4ec5\u90e8\u5206\u8bc1\u636e\u53ef\u7528\uff0c\u7ed3\u679c\u9700\u7ed3\u5408\u4e0b\u65b9\u5f15\u7528\u6838\u5bf9\u3002";
    },
    normalizeUiConfidence(value) {
      const confidence = Number(value);
      return Number.isFinite(confidence) ? confidence : null;
    },
    cleanUiProtocolText(value) {
      return this.stripResidualUncertaintyBlocks(this.stripInternalDocumentRefs(String(value || ""))).trim();
    },
    stripResidualUncertaintyBlocks(content) {
      return String(content || "")
        .replace(/(?:^|\n)\s*#{1,6}\s*(?:\u4e0d\u786e\u5b9a\u6027\u8bf4\u660e|uncertainty)\s*\n*(?=(?:\n\s*#{1,6}\s)|$)/gi, "\n")
        .replace(/(?:^|\n)\s*(?:\u4e0d\u786e\u5b9a\u6027\u8bf4\u660e|uncertainty)\s*[:\uFF1A]?\s*(?=\n|$)/gi, "\n");
    },
    renderUiRenderContract(contract = {}, citationUrls = new Set(), pages = [], nativeReportImages = false) {
      const env = { webCitationUrls: citationUrls, nativeReportImages };
      const answerHtml = (contract.answerBlocks || [])
        .map((block) => {
          const text = this.cleanUiProtocolText(block?.text || "");
          if (!text) {
            return "";
          }
          const linked = inlineWebCitationLinks(text, pages);
          linked.citationUrls.forEach((url) => citationUrls.add(url));
          return `<section class="ui-render-answer-block">${renderNormalizedMarkdown(linked.content, env)}</section>`;
        })
        .join("");
      const confidence = this.formatConfidencePercent(contract.confidence);
      const metrics = [
        confidence ? `<span>${escapeHtml("\u53ef\u4fe1\u5ea6")} <b>${escapeHtml(confidence)}</b></span>` : "",
        contract.citations?.length ? `<span>${escapeHtml("\u5f15\u7528")} <b>${escapeHtml(`${contract.citations.length} \u6761`)}</b></span>` : ""
      ].filter(Boolean).join("");
      const summary = contract.evidenceSummary
        ? `<p class="ui-render-evidence-summary">${markdown.renderInline(contract.evidenceSummary, env)}</p>`
        : "";
      const warnings = this.renderUiContractWarnings(contract.warnings || []);

      return [
        '<section class="evidence-reasoning-card ui-render-contract-card">',
        answerHtml || summary || `<p>${escapeHtml("\u6682\u65e0\u53ef\u5c55\u793a\u7ed3\u679c\u3002")}</p>`,
        metrics ? `<section class="answer-result-summary">${metrics}</section>` : "",
        warnings,
        '</section>'
      ].filter(Boolean).join("");
    },
    renderUiContractSteps(steps = []) {
      const items = steps
        .map((step) => {
          const title = this.cleanUiProtocolText(step?.title || "");
          const text = this.cleanUiProtocolText(step?.text || "");
          if (!title && !text) {
            return "";
          }
          const body = text ? `<p>${markdown.renderInline(text)}</p>` : "";
          return `<li><strong>${escapeHtml(title || "\u6b65\u9aa4")}</strong>${body}</li>`;
        })
        .filter(Boolean)
        .join("");
      if (!items) {
        return "";
      }
      return [
        '<section class="ui-render-steps">',
        `<h4>${escapeHtml("\u6267\u884c\u6b65\u9aa4")}</h4>`,
        `<ol>${items}</ol>`,
        '</section>'
      ].join("");
    },
    renderUiContractWarnings(warnings = []) {
      const items = warnings
        .map((warning) => this.cleanUiProtocolText(warning))
        .filter(Boolean)
        .map((warning) => `<li>${markdown.renderInline(warning)}</li>`)
        .join("");
      if (!items) {
        return "";
      }
      return [
        '<section class="ui-render-warnings">',
        `<h4>${escapeHtml("\u8fb9\u754c\u8bf4\u660e")}</h4>`,
        `<ul>${items}</ul>`,
        '</section>'
      ].join("");
    },
    handleVisualizationDrillDown(message, event = {}) {
      this.$emit("visualization-drill-down", {
        message,
        event
      });
    },
    defaultRunningSteps(message = {}) {
      return [
        {
          id: `${message.id || "message"}-runtime-start`,
          title: "Starting run",
          detail: "Waiting for the first execution event",
          status: "active"
        }
      ];
    },
    prepareMarkdownContent(content, message = {}) {
      const document = message.role === "user" ? content : unwrapMarkdownDocument(content);
      const displayContent = this.stripInternalDocumentRefs(
        this.stripExecutedSqlContent(this.stripInternalProtocolBlocks(this.stripVisualizationSpecBlocks(document)))
      );
      const pages = this.webReferencePages(message);
      const normalizedContent = this.stripTrailingWebReferenceSection(
        this.stripExecutedSqlContent(this.normalizeRenderContractBlocks(displayContent)),
        pages
      );
      const linked = inlineWebCitationLinks(linkKnowledgeCitations(normalizedContent), pages);
      return { content: linked.content, citationUrls: linked.citationUrls, pages };
    },
    stripTrailingWebReferenceSection(content, pages = []) {
      const text = String(content || "");
      if (!pages.length || !text.trim()) {
        return text;
      }
      const heading = /(?:^|\n)\s{0,3}#{1,6}\s*(?:引用来源|参考来源|查询来源|来源链接|sources?|references?)\s*[:：]?\s*(?=\n|$)/ig;
      let match;
      let lastMatch = null;
      while ((match = heading.exec(text)) !== null) {
        lastMatch = match;
      }
      if (!lastMatch) {
        return text;
      }
      const trailingSection = text.slice(lastMatch.index);
      const hasLinkOrList = /https?:\/\/|(?:^|\n)\s*(?:[-*+]\s+|\d+[.)]\s+)/i.test(trailingSection);
      return hasLinkOrList ? text.slice(0, lastMatch.index).trimEnd() : text;
    },
    webReferencePages(message = {}) {
      const uiResponse = this.extractUiResponse(message) || {};
      const citations = [
        ...(Array.isArray(uiResponse.citations) ? uiResponse.citations : []),
        ...(Array.isArray(message.citations) ? message.citations : []),
        ...(Array.isArray(message.sources)
          ? message.sources.filter((source) => /^(?:https?:\/\/|web:\/\/)/i.test(String(
            source?.url || source?.link || source?.href || source?.sourceUrl || source?.sourceRef || source?.source || ""
          )))
          : [])
      ];
      const tracePages = extractWebSearchPagesFromTraces(message.traces || []);
      const citationPages = extractWebCitationPages(citations);
      const byRank = new Map();
      [...tracePages, ...citationPages].forEach((page, index) => {
        const rank = Number(page?.rank) || index + 1;
        const current = byRank.get(rank) || {};
        byRank.set(rank, {
          ...current,
          ...page,
          rank,
          title: page?.title || current.title || "",
          publisher: page?.publisher || current.publisher || "",
          url: page?.url || current.url || "",
          snippet: page?.snippet || current.snippet || "",
          publishDate: page?.publishDate || current.publishDate || "",
          accessedAt: page?.accessedAt || current.accessedAt || ""
        });
      });
      return [...byRank.values()].sort((left, right) => left.rank - right.rank);
    },
    stripExecutedSqlContent(content) {
      return String(content || "")
        .replace(/```sql\s*[\s\S]*?```/gi, (match, offset, source) => {
          const before = source.slice(Math.max(0, offset - 360), offset);
          return EXECUTED_SQL_CONTEXT_RE.test(before) ? "" : match;
        })
        .replace(/(^|\n)\s*(?:\u6267\u884c\u7684?\s*SQL|\u5b9e\u9645\u6267\u884c\u8bed\u53e5|\u67e5\u8be2\u8bed\u53e5|\u5177\u4f53\u8bed\u53e5|Executed\s+SQL|SQL\s+Statement)\s*[:\uFF1A]\s*[^\n]*(?=\n|$)/gi, "$1")
        .replace(/\n{3,}/g, "\n\n")
        .trim();
    },
    stripInternalDocumentRefs(content) {
      return stripInternalDisplayMetadata(content)
        .replace(/[ \t]*[\(\uFF08]\s*(?:confidence|missingInfo)\s*[\)\uFF09]/gi, "")
        .replace(/[ \t]*[\[\uFF3B][ \t]*[\]\uFF3D][ \t]*/g, " ")
        .replace(/[ \t]+([,.;:!?\uFF0C\u3002\uFF1B\uFF1A])/g, "$1")
        .replace(/([,.;:!?\uFF0C\u3002\uFF1B\uFF1A])[ \t]*[\[\uFF3B][ \t]*[\]\uFF3D]/g, "$1")
        .replace(/^[ \t]*[:\uFF1A][ \t]*$/gm, "")
        .replace(/[ \t]{2,}/g, " ")
        .replace(/\n[ \t]+\n/g, "\n\n")
        .replace(/\n{3,}/g, "\n\n")
        .trim();
    },
    stripInternalProtocolBlocks(content) {
      let text = String(content || "");
      const lockedMatch = text.match(/---BEGIN_LOCKED_ANSWER---([\s\S]*?)---END_LOCKED_ANSWER---/i);
      if (lockedMatch?.[1]) {
        text = lockedMatch[1];
      }
      text = text.replace(/reasoningPayload:\s*```json\s*[\s\S]*?```/gi, "");
      text = text.replace(/```json\s*([\s\S]*?)```/gi, (match, body) => {
        return /"?(uiResponse|executionResult|reasoningTrace|trustedSql|deterministicFacts|contractVersion)"?\s*:/i.test(body || "")
          ? ""
          : match;
      });
      return text
        .replace(/Deterministic answer lock\s*\([^)]+\):[\s\S]*?lockedAnswer:\s*/i, "")
        .replace(/---BEGIN_LOCKED_ANSWER---|---END_LOCKED_ANSWER---/gi, "")
        .trim();
    },
    stripVisualizationSpecBlocks(content) {
      return String(content || "").replace(/```json\s*([\s\S]*?)```/gi, (match, body) => {
        if (/"?(visualizationSpec|dataVisualization)"?\s*:/i.test(body || "")) {
          return "";
        }
        return match;
      }).trim();
    },
    normalizeRenderContractBlocks(content) {
      const lines = String(content || "").replace(/\r\n/g, "\n").split("\n");
      const output = [];
      const pending = [];
      let inFence = false;
      let fenceMarker = "";

      const emitPendingSql = () => {
        if (!pending.length) {
          return;
        }
        if (!this.isConfidentSqlBlock(pending)) {
          output.push(...pending);
          pending.length = 0;
          return;
        }
        if (output.length && output[output.length - 1].trim()) {
          output.push("");
        }
        output.push("```sql", ...pending, "```");
        pending.length = 0;
      };

      lines.forEach((line, index) => {
        const fence = line.match(FENCE_RE);
        if (fence) {
          emitPendingSql();
          const marker = fence[2];
          const language = fence[4] || "";
          if (!inFence) {
            const nextLine = lines[index + 1] || "";
            if (!language && SQL_START_RE.test(nextLine)) {
              output.push(`${fence[1]}${marker}${fence[3]}sql`);
            } else if (!language && JSON_START_RE.test(nextLine)) {
              output.push(`${fence[1]}${marker}${fence[3]}json`);
            } else {
              output.push(line);
            }
            inFence = true;
            fenceMarker = marker;
            return;
          }
          output.push(line);
          if (marker[0] === fenceMarker[0] && marker.length >= fenceMarker.length) {
            inFence = false;
            fenceMarker = "";
          }
          return;
        }

        if (inFence) {
          output.push(line);
          return;
        }

        if (pending.length) {
          if (this.shouldContinueSqlBlock(line)) {
            pending.push(line);
            return;
          }
          emitPendingSql();
        }

        if (this.isSqlBlockStart(line)) {
          pending.push(line);
          return;
        }

        output.push(line);
      });
      emitPendingSql();
      return output.join("\n");
    },
    isSqlBlockStart(line) {
      return SQL_START_RE.test(line);
    },
    shouldContinueSqlBlock(line) {
      if (!line.trim()) {
        return false;
      }
      if (SECTION_BOUNDARY_RE.test(line) && !SQL_CONTINUATION_RE.test(line)) {
        return false;
      }
      return SQL_START_RE.test(line)
        || SQL_CONTINUATION_RE.test(line)
        || /^[\s\w."'`[\]-]+\s+'.*'[,]?\s*$/i.test(line)
        || /^[\s\w."'`[\]-]+\s+\d+[,]?\s*$/i.test(line)
        || /^\s*[),;]+\s*$/.test(line);
    },
    isConfidentSqlBlock(lines) {
      const text = lines.join("\n");
      if (/;\s*$/.test(text.trim())) {
        return true;
      }
      return lines.length > 1
        && /\b(CREATE|SELECT|INSERT|UPDATE|DELETE|MERGE|USING|OPTIONS|FROM|WHERE|JOIN)\b/i.test(text)
        && /[()]/.test(text);
    },
    parseEvidenceReasoning(content) {
      const text = String(content || "");
      const candidates = this.extractEvidenceReasoningCandidates(text);
      let sawV2Shape = false;
      for (const candidate of candidates) {
        if (!/evidence_reasoning_v2|executionSpec|executionDag|contractHash|graphViewHash/.test(candidate || "")) {
          continue;
        }
        sawV2Shape = true;
        try {
          const parsed = JSON.parse(candidate);
          const normalized = this.normalizeEvidenceReasoning(parsed);
          if (!normalized) {
            continue;
          }
          const validation = this.validateEvidenceReasoning(normalized);
          return validation.valid
            ? normalized
            : {
                fallback: true,
                errors: validation.errors,
                parsed: normalized
              };
        } catch (error) {
          // Keep scanning other candidates; a markdown answer can contain unrelated JSON first.
        }
      }
      if (sawV2Shape) {
        return { fallback: true, errors: ["v2 JSON parse failed"] };
      }
      return null;
    },
    extractEvidenceReasoningCandidates(content) {
      const text = String(content || "").trim();
      const candidates = [];
      const fencePattern = /```(?:json)?\s*([\s\S]*?)```/gi;
      let match;
      while ((match = fencePattern.exec(text)) !== null) {
        candidates.push(String(match[1] || "").trim());
      }
      const lockedMatch = text.match(/---BEGIN_LOCKED_ANSWER---([\s\S]*?)---END_LOCKED_ANSWER---/i);
      if (lockedMatch?.[1]) {
        candidates.push(...this.extractEvidenceReasoningCandidates(lockedMatch[1]));
      }
      if (text.startsWith("{") && text.endsWith("}")) {
        candidates.push(text);
      }
      const inlineJson = this.extractBalancedEvidenceJson(text);
      if (inlineJson) {
        candidates.push(inlineJson);
      }
      return [...new Set(candidates.filter(Boolean))];
    },
    extractBalancedEvidenceJson(content) {
      const text = String(content || "");
      const marker = text.indexOf('"type"');
      const typeMarker = text.indexOf("evidence_reasoning_v2");
      const anchor = marker >= 0 ? marker : typeMarker;
      if (anchor < 0) {
        return "";
      }
      const start = text.lastIndexOf("{", anchor);
      if (start < 0) {
        return "";
      }
      let depth = 0;
      let inString = false;
      let escaped = false;
      for (let index = start; index < text.length; index += 1) {
        const char = text[index];
        if (escaped) {
          escaped = false;
          continue;
        }
        if (char === "\\") {
          escaped = inString;
          continue;
        }
        if (char === '"') {
          inString = !inString;
          continue;
        }
        if (inString) {
          continue;
        }
        if (char === "{") {
          depth += 1;
        } else if (char === "}") {
          depth -= 1;
          if (depth === 0) {
            return text.slice(start, index + 1).trim();
          }
        }
      }
      return "";
    },
    normalizeEvidenceReasoning(value) {
      if (!value || typeof value !== "object") {
        return null;
      }
      const hasReasoningShape = value.type === "evidence_reasoning_v2"
        || (value.executionSpec && value.evidence && value.executionDag);
      if (!hasReasoningShape) {
        return null;
      }
      const evidence = value.evidence || {};
      const dag = value.executionDag || {};
      return {
        ...value,
        type: value.type || "evidence_reasoning_v2",
        contractHash: String(value.contractHash || "").trim(),
        graphViewHash: String(value.graphViewHash || value.graphHash || "").trim(),
        pathState: String(value.pathState || "").trim(),
        decision: String(value.decision || "").trim(),
        fromGraphOnly: value.fromGraphOnly === true,
        executable: value.executable === true,
        executionSpec: {
          type: value.executionSpec?.type || "execution_spec",
          steps: Array.isArray(value.executionSpec?.steps) ? value.executionSpec.steps : []
        },
        evidence: {
          direct: Array.isArray(evidence.direct) ? evidence.direct : [],
          supporting: Array.isArray(evidence.supporting) ? evidence.supporting : [],
          context: Array.isArray(evidence.context) ? evidence.context : []
        },
        executionDag: {
          nodes: Array.isArray(dag.nodes) ? dag.nodes : [],
          edges: Array.isArray(dag.edges) ? dag.edges : []
        },
        trustedSql: Array.isArray(value.trustedSql) ? value.trustedSql : [],
        deterministicFacts: Array.isArray(value.deterministicFacts) ? value.deterministicFacts : [],
        result: value.result && typeof value.result === "object" ? value.result : null,
        reasoningTrace: value.reasoningTrace && typeof value.reasoningTrace === "object" ? value.reasoningTrace : null
      };
    },
    validateEvidenceReasoning(reasoning = {}) {
      const errors = [];
      const steps = Array.isArray(reasoning.executionSpec?.steps) ? reasoning.executionSpec.steps : [];
      const nodes = Array.isArray(reasoning.executionDag?.nodes) ? reasoning.executionDag.nodes : [];
      const evidence = reasoning.evidence || {};
      const evidenceItems = [
        ...(Array.isArray(evidence.direct) ? evidence.direct : []),
        ...(Array.isArray(evidence.supporting) ? evidence.supporting : []),
        ...(Array.isArray(evidence.context) ? evidence.context : [])
      ];
      const nodeIds = new Set(nodes.map((node) => String(node?.id || "").trim()).filter(Boolean));
      const refs = new Set(evidenceItems.map((item) => String(item?.refId || item?.source || "").trim()).filter(Boolean));

      if (!reasoning.contractHash) {
        errors.push("missing contractHash");
      }
      if (!reasoning.graphViewHash) {
        errors.push("missing graphViewHash");
      }
      steps.forEach((step, index) => {
        const label = `step ${step?.id || index + 1}`;
        const nodeId = String(step?.nodeId || "").trim();
        const source = String(step?.source || step?.refId || "").trim();
        const confidence = Number(step?.confidence);
        if (!nodeId || !nodeIds.has(nodeId)) {
          errors.push(`${label} missing DAG node`);
        }
        if (!source || !refs.has(source)) {
          errors.push(`${label} missing evidence binding`);
        }
        if (!Number.isFinite(confidence) || confidence < 0 || confidence > 1) {
          errors.push(`${label} confidence out of 0..1`);
        }
      });
      return {
        valid: errors.length === 0,
        errors
      };
    },
    renderEvidenceReasoningFallback(content, citationUrls, errors = []) {
      const env = { webCitationUrls: citationUrls };
      const cleaned = this.stripEvidenceReasoningJson(content);
      const fallback = this.parseEvidenceExecutionAnswer(cleaned);
      const body = fallback
        ? this.renderEvidenceExecutionAnswer(fallback, citationUrls)
        : renderNormalizedMarkdown(cleaned, env);
      const reason = Array.isArray(errors) && errors.length
        ? `<span>${escapeHtml(errors.slice(0, 3).join("; "))}</span>`
        : "";
      return [
        `<p class="evidence-structure-fallback">v2 structure fallback${reason}</p>`,
        body
      ].join("");
    },
    stripEvidenceReasoningJson(content) {
      const withoutFences = String(content || "").replace(/```(?:json)?\s*([\s\S]*?)```/gi, (match, body) => (
        /evidence_reasoning_v2|executionSpec|executionDag/.test(body || "") ? "" : match
      ));
      const withoutLocks = withoutFences
        .replace(/---BEGIN_LOCKED_ANSWER---/gi, "")
        .replace(/---END_LOCKED_ANSWER---/gi, "");
      const inlineJson = this.extractBalancedEvidenceJson(withoutLocks);
      const cleaned = inlineJson && /evidence_reasoning_v2|executionSpec|executionDag/.test(inlineJson)
        ? withoutLocks.replace(inlineJson, "")
        : withoutLocks;
      return cleaned.trim() || "\u7ed3\u6784\u5316\u534f\u8bae\u672a\u901a\u8fc7\u524d\u7aef\u6821\u9a8c\uff0c\u5df2\u9690\u85cf\u539f\u59cb JSON\u3002";
    },
    renderEvidenceReasoning(reasoning, citationUrls) {
      const env = { webCitationUrls: citationUrls };
      const evidence = reasoning?.evidence || {};
      const topEvidence = this.topEvidenceItems(evidence);
      const evidenceCount = this.evidenceCount(evidence);
      const confidence = this.reasoningConfidence(reasoning);
      const topEvidenceItems = topEvidence.length
        ? topEvidence.map((item, index) => this.renderTopEvidenceItem(item, env, index)).join("")
        : `<li class="empty">${escapeHtml("\u6682\u65e0\u53ef\u5c55\u793a\u8bc1\u636e")}</li>`;
      const pathState = this.reasoningPathState(reasoning);
      const decisionClass = pathState === "STRONG_PATH" ? "locked" : (pathState === "NO_PATH" ? "blocked" : "warning");
      const answer = this.reasoningResultText(reasoning);

      return [
        '<section class="evidence-reasoning-card">',
        '<header class="evidence-reasoning-header">',
        '<div>',
        `<span>${escapeHtml("\u5206\u6790\u7ed3\u679c")}</span>`,
        `<p>${markdown.renderInline(answer, env)}</p>`,
        '</div>',
        `<strong class="${decisionClass}">${escapeHtml(this.reasoningPathStateLabel(pathState))}</strong>`,
        '</header>',
        '<section class="answer-result-summary">',
        `<span>${escapeHtml("\u53ef\u4fe1\u5ea6")} <b>${escapeHtml(confidence || "\u5f85\u786e\u8ba4")}</b></span>`,
        `<span>${escapeHtml("\u4f9d\u636e\u5145\u8db3\u5ea6")} <b>${escapeHtml(this.reasoningEvidenceLevel(reasoning))}</b></span>`,
        '</section>',
        '</section>',
        '<section class="response-references compact answer-evidence-reference-group">',
        '<details class="answer-evidence-details">',
        `<summary><span>${escapeHtml("\u67e5\u770b\u8bc1\u636e\u6765\u6e90")}</span><small>${escapeHtml(`${evidenceCount} \u6761`)}</small></summary>`,
        '<div>',
        '<section class="answer-top-evidence">',
        `<ul>${topEvidenceItems}</ul>`,
        '</section>',
        '</div>',
        '</details>',
        '</section>'
      ].filter(Boolean).join("");
    },
    topEvidenceItems(evidence = {}) {
      return [
        ...(Array.isArray(evidence.direct) ? evidence.direct : []),
        ...(Array.isArray(evidence.supporting) ? evidence.supporting : []),
        ...(Array.isArray(evidence.context) ? evidence.context : [])
      ].slice(0, 3);
    },
    evidenceCount(evidence = {}) {
      return ["direct", "supporting", "context"]
        .map((key) => Array.isArray(evidence[key]) ? evidence[key].length : 0)
        .reduce((sum, value) => sum + value, 0);
    },
    reasoningConfidence(reasoning = {}) {
      const formatted = this.formatConfidencePercent(this.reasoningConfidenceValue(reasoning));
      if (formatted) {
        return formatted;
      }
      return "";
    },
    reasoningConfidenceValue(reasoning = {}) {
      const resultConfidence = Number(reasoning?.result?.confidence);
      if (Number.isFinite(resultConfidence) && resultConfidence > 0) {
        return resultConfidence;
      }
      const coherence = Number(reasoning?.reasoningTrace?.pathDecision?.pathCoherence);
      if (Number.isFinite(coherence) && coherence > 0) {
        return coherence;
      }
      const steps = Array.isArray(reasoning?.executionSpec?.steps) ? reasoning.executionSpec.steps : [];
      return steps.length
        ? steps.reduce((sum, step) => sum + Number(step.confidence || 0), 0) / steps.length
        : 0;
    },
    reasoningEvidenceLevel(reasoning = {}) {
      const evidence = reasoning.evidence || {};
      const direct = Array.isArray(evidence.direct) ? evidence.direct.length : 0;
      const supporting = Array.isArray(evidence.supporting) ? evidence.supporting.length : 0;
      const context = Array.isArray(evidence.context) ? evidence.context.length : 0;
      if (reasoning.executable && direct >= 2 && supporting + context >= 2) {
        return "\u8f83\u5145\u5206";
      }
      if (direct > 0 && supporting + context > 0) {
        return "\u6709\u9650\u652f\u6301";
      }
      if (direct > 0) {
        return "\u5355\u4e00\u4f9d\u636e";
      }
      return "\u4e0d\u8db3";
    },
    reasoningResultText(reasoning = {}) {
      if (reasoning?.result?.exists === true && String(reasoning.result.answer || "").trim()) {
        return this.shortUiText(this.stripInternalDocumentRefs(reasoning.result.answer), 220);
      }
      const pathState = this.reasoningPathState(reasoning);
      if (pathState === "WEAK_PATH") {
        return "\u5df2\u8bc6\u522b\u8bc1\u636e\u8def\u5f84\uff0c\u4f46\u8def\u5f84\u7a33\u5b9a\u6027\u4e0d\u8db3\uff0c\u5f53\u524d\u672a\u8fbe\u5230\u751f\u6210\u786e\u5b9a\u7ed3\u8bba\u7684\u9608\u503c\u3002";
      }
      if (pathState === "CONFLICTED_PATH") {
        return "\u5df2\u8bc6\u522b\u5019\u9009\u8bc1\u636e\u8def\u5f84\uff0c\u4f46\u8bc1\u636e\u4e4b\u95f4\u5b58\u5728\u51b2\u7a81\uff0c\u5f53\u524d\u65e0\u6cd5\u751f\u6210\u786e\u5b9a\u7ed3\u8bba\u3002";
      }
      if (pathState === "NO_PATH") {
        return "\u5f53\u524d\u672a\u627e\u5230\u8db3\u591f\u8bc1\u636e\u6765\u6e90\uff0c\u6682\u65e0\u6cd5\u751f\u6210\u53ef\u9760\u7ed3\u8bba\u3002";
      }
      const fact = Array.isArray(reasoning.deterministicFacts) ? reasoning.deterministicFacts[0] : null;
      if (fact?.content) {
        return this.shortUiText(this.stripInternalDocumentRefs(fact.content), 180);
      }
      return "\u5df2\u57fa\u4e8e\u53ef\u8ffd\u6eaf\u8bc1\u636e\u8def\u5f84\u751f\u6210\u9501\u5b9a\u5206\u6790\u7ed3\u679c\u3002";
    },
    reasoningPathState(reasoning = {}) {
      const protocolState = String(reasoning.pathState || "").trim().toUpperCase();
      if (["STRONG_PATH", "WEAK_PATH", "CONFLICTED_PATH", "NO_PATH"].includes(protocolState)) {
        return protocolState;
      }
      if (reasoning.executable) {
        return "STRONG_PATH";
      }
      const trace = reasoning.reasoningTrace || {};
      const dag = reasoning.executionDag || {};
      const nodes = Array.isArray(dag.nodes) ? dag.nodes : [];
      const edges = Array.isArray(dag.edges) ? dag.edges : [];
      const selectedPath = Array.isArray(trace.pathDecision?.selectedPath) ? trace.pathDecision.selectedPath : [];
      const conflicts = Array.isArray(trace.conflictResolutions) ? trace.conflictResolutions : [];
      const hasEvidence = this.evidenceCount(reasoning.evidence || {}) > 0;
      const hasCandidatePath = selectedPath.length > 0
        || edges.length > 0
        || nodes.length > 0
        || this.reasoningConfidenceValue(reasoning) > 0
        || hasEvidence;
      if (conflicts.length && hasCandidatePath) {
        return "CONFLICTED_PATH";
      }
      if (hasCandidatePath) {
        return "WEAK_PATH";
      }
      return "NO_PATH";
    },
    reasoningPathStateLabel(state) {
      if (state === "STRONG_PATH") {
        return "\u5df2\u6821\u9a8c";
      }
      if (state === "WEAK_PATH") {
        return "\u9700\u590d\u6838";
      }
      if (state === "CONFLICTED_PATH") {
        return "\u5b58\u5728\u51b2\u7a81";
      }
      return "\u65e0\u6cd5\u786e\u8ba4";
    },
    reasoningModalPayload(reasoning = {}) {
      const trace = reasoning.reasoningTrace || {};
      const decision = trace.pathDecision || {};
      const dag = reasoning.executionDag || {};
      const nodes = Array.isArray(dag.nodes) ? dag.nodes : [];
      const edges = Array.isArray(dag.edges) ? dag.edges : [];
      const selectedPath = Array.isArray(decision.selectedPath) ? decision.selectedPath : [];
      const nodeById = new Map(nodes.map((node) => [node.id, node]));
      const selectedPairs = new Set();
      selectedPath.forEach((nodeId, index) => {
        if (index < selectedPath.length - 1) {
          selectedPairs.add(`${nodeId}->${selectedPath[index + 1]}`);
        }
      });
      return {
        title: reasoning.executable ? "Selected evidence path" : "Evidence path unavailable",
        metrics: [
          { label: "coherence", value: this.formatTraceNumber(decision.pathCoherence) },
          { label: "weakest link", value: this.formatTraceNumber(decision.weakestLink) },
          { label: "bottleneck", value: this.formatTraceNumber(decision.bottleneckPenalty) }
        ].filter((item) => item.value),
        pathNodes: selectedPath.map((nodeId) => {
          const node = nodeById.get(nodeId) || {};
          return {
            id: nodeId,
            confidence: this.formatTraceNumber(node.confidence),
            type: node.type || "",
            source: node.source || ""
          };
        }),
        pathEdges: edges
          .filter((edge) => selectedPairs.has(`${edge.from}->${edge.to}`))
          .map((edge) => ({
            from: edge.from || "",
            to: edge.to || "",
            type: edge.type || "",
            confidence: this.formatTraceNumber(edge.confidence),
            reasoning: edge.reasoning || ""
          })),
        conflicts: (Array.isArray(trace.conflictResolutions) ? trace.conflictResolutions : []).map((item) => ({
          edge: item.edge || "",
          confidence: this.formatTraceNumber(item.confidence),
          decision: item.decision || "",
          reason: item.reason || ""
        })),
        explanation: Array.isArray(trace.explanation) ? trace.explanation : []
      };
    },
    renderTopEvidenceItem(item = {}, env, index = 0) {
      const text = this.semanticEvidenceText(item);
      return [
        '<li>',
        '<div>',
        `<small>${escapeHtml(`\u6765\u6e90 ${index + 1}`)}</small>`,
        '</div>',
        text ? `<p>${markdown.renderInline(text, env)}</p>` : "",
        '</li>'
      ].join("");
    },
    semanticEvidenceText(item = {}) {
      const raw = String(item.text || item.content || item.action || "")
        .replace(/doc:\/\/\S+/g, "")
        .replace(/chunk[-=]\d+/gi, "")
        .replace(/DOC_CHUNK/gi, "")
        .replace(/[@#*_`]/g, " ")
        .replace(/\s+/g, " ")
        .trim();
      return this.shortUiText(raw, 160);
    },
    reasoningConclusion(reasoning = {}) {
      return this.reasoningResultText(reasoning);
    },
    renderReasoningStep(step = {}, env) {
      const action = step.action || step.text || step.nodeId || "";
      const rawSource = step.source || step.refId || "";
      const source = /^doc:\/\//i.test(String(rawSource).trim()) ? "" : rawSource;
      const confidence = this.formatConfidencePercent(step.confidence);
      return [
        '<li>',
        `<span>${markdown.renderInline(String(action || "\u672a\u547d\u540d\u6b65\u9aa4"), env)}</span>`,
        '<small>',
        step.nodeId ? `<i>${escapeHtml(step.nodeId)}</i>` : "",
        source ? `<b class="doc-link">${escapeHtml(source)}</b>` : "",
        confidence ? `<em>${escapeHtml(confidence)}</em>` : "",
        '</small>',
        '</li>'
      ].join("");
    },
    renderReasoningFacts(facts, env) {
      const rows = facts.slice(0, 6).map((fact) => {
        const rawSource = fact.sourceRef || fact.source || "";
        const source = /^doc:\/\//i.test(String(rawSource).trim()) ? "" : rawSource;
        const text = this.shortUiText(this.stripInternalDocumentRefs(fact.content || fact.text || ""), 220);
        return [
          '<li>',
          '<div>',
          fact.nodeId ? `<small>${escapeHtml(fact.nodeId)}</small>` : "",
          source ? `<span class="doc-link">${escapeHtml(source)}</span>` : "",
          fact.nodeType ? `<small>${escapeHtml(fact.nodeType)}</small>` : "",
          this.formatConfidencePercent(fact.confidence) ? `<small>${escapeHtml(this.formatConfidencePercent(fact.confidence))}</small>` : "",
          '</div>',
          text ? `<p>${markdown.renderInline(text, env)}</p>` : "",
          '</li>'
        ].join("");
      }).join("");
      return [
        '<section class="reasoning-facts-section">',
        `<strong>${escapeHtml("\u4e8b\u5b9e\u4f9d\u636e")}</strong>`,
        `<ul>${rows}</ul>`,
        '</section>'
      ].join("");
    },
    renderTrustedSqlFacts(items) {
      const rows = items.slice(0, 4).map((item) => [
        '<li>',
        '<div>',
        item.nodeId ? `<small>${escapeHtml(item.nodeId)}</small>` : "",
        item.sourceRef && !/^doc:\/\//i.test(String(item.sourceRef).trim())
          ? `<span class="doc-link">${escapeHtml(item.sourceRef)}</span>` : "",
        item.sqlType ? `<small>${escapeHtml(item.sqlType)}</small>` : "",
        `<small>${escapeHtml(item.executionVerified ? "EXECUTION_VERIFIED" : "NOT_VERIFIED")}</small>`,
        Number.isFinite(Number(item.validationScore)) ? `<small>${escapeHtml(`score ${item.validationScore}`)}</small>` : "",
        '</div>',
        item.normalizedSql ? `<pre>${escapeHtml(this.shortUiText(item.normalizedSql, 360))}</pre>` : "",
        '</li>'
      ].join("")).join("");
      return [
        '<section class="reasoning-facts-section reasoning-sql-section">',
        `<strong>${escapeHtml("\u53ef\u4fe1 SQL")}</strong>`,
        `<ul>${rows}</ul>`,
        '</section>'
      ].join("");
    },
    renderReasoningDag(dag = {}, env) {
      const nodes = Array.isArray(dag.nodes) ? dag.nodes : [];
      const edges = Array.isArray(dag.edges) ? dag.edges : [];
      const nodeRows = nodes.slice(0, 10).map((node) => [
        '<li>',
        '<div>',
        node.id ? `<small>${escapeHtml(node.id)}</small>` : "",
        node.type ? `<small>${escapeHtml(node.type)}</small>` : "",
        this.formatConfidencePercent(node.confidence) ? `<small>${escapeHtml(this.formatConfidencePercent(node.confidence))}</small>` : "",
        '</div>',
        node.text ? `<p>${markdown.renderInline(this.shortUiText(node.text, 120), env)}</p>` : "",
        '</li>'
      ].join("")).join("");
      const edgeRows = edges.slice(0, 12).map((edge) => [
        '<li>',
        `<span>${escapeHtml(`${edge.from || "?"} -> ${edge.to || "?"}`)}</span>`,
        edge.type ? `<small>${escapeHtml(edge.type)}</small>` : "",
        this.formatConfidencePercent(edge.confidence) ? `<small>${escapeHtml(this.formatConfidencePercent(edge.confidence))}</small>` : "",
        edge.reasoning ? `<p>${markdown.renderInline(this.shortUiText(edge.reasoning, 120), env)}</p>` : "",
        '</li>'
      ].join("")).join("");
      return [
        '<details class="reasoning-dag-details">',
        `<summary><span>${escapeHtml("\u6267\u884c DAG")}</span><small>${escapeHtml(`${nodes.length} nodes / ${edges.length} edges`)}</small></summary>`,
        '<div>',
        nodeRows ? `<section><strong>${escapeHtml("Nodes")}</strong><ul>${nodeRows}</ul></section>` : "",
        edgeRows ? `<section><strong>${escapeHtml("Edges")}</strong><ul>${edgeRows}</ul></section>` : "",
        '</div>',
        '</details>'
      ].filter(Boolean).join("");
    },
    renderReasoningTrace(trace = {}, env) {
      const decision = trace.pathDecision || {};
      const conflicts = Array.isArray(trace.conflictResolutions) ? trace.conflictResolutions : [];
      const explanation = Array.isArray(trace.explanation) ? trace.explanation : [];
      const metrics = [
        this.metricChip("coherence", decision.pathCoherence),
        this.metricChip("weakest", decision.weakestLink),
        this.metricChip("bottleneck", decision.bottleneckPenalty)
      ].filter(Boolean).join("");
      const conflictRows = conflicts.length
        ? conflicts.slice(0, 6).map((item) => [
            '<li>',
            `<span>${escapeHtml(item.edge || "")}</span>`,
            item.confidence !== undefined ? `<small>${escapeHtml(this.formatTraceNumber(item.confidence))}</small>` : "",
            item.decision ? `<p>${markdown.renderInline(String(item.decision), env)}</p>` : "",
            item.reason ? `<p>${markdown.renderInline(this.shortUiText(item.reason, 140), env)}</p>` : "",
            '</li>'
          ].join("")).join("")
        : `<li class="empty">${escapeHtml("\u672a\u68c0\u6d4b\u5230\u51b2\u7a81\u8bc1\u636e")}</li>`;
      const explanationRows = explanation.length
        ? explanation.map((item) => `<li>${markdown.renderInline(String(item), env)}</li>`).join("")
        : `<li class="empty">${escapeHtml("\u6682\u65e0\u8def\u5f84\u89e3\u91ca")}</li>`;
      return [
        '<details class="reasoning-trace-details" open>',
        `<summary><span>${escapeHtml("\u8def\u5f84\u89e3\u91ca")}</span><small>${escapeHtml(trace.type || "reasoning_trace")}</small></summary>`,
        '<div>',
        `<section><strong>${escapeHtml("\u51b3\u7b56\u6307\u6807")}</strong><div class="reasoning-trace-metrics">${metrics}</div><p>${markdown.renderInline(String(decision.decision || ""), env)}</p></section>`,
        `<section><strong>${escapeHtml("\u89e3\u91ca")}</strong><ul>${explanationRows}</ul></section>`,
        `<section><strong>${escapeHtml("\u51b2\u7a81\u5904\u7406")}</strong><ul>${conflictRows}</ul></section>`,
        '</div>',
        '</details>'
      ].join("");
    },
    metricChip(label, value) {
      if (value === undefined || value === null || value === "") {
        return "";
      }
      return `<span>${escapeHtml(label)} <b>${escapeHtml(this.formatTraceNumber(value))}</b></span>`;
    },
    formatTraceNumber(value) {
      const number = Number(value);
      return Number.isFinite(number) ? String(Math.round(number * 1000) / 1000) : String(value || "");
    },
    renderEvidenceTier(label, items, open, env) {
      const rows = Array.isArray(items) ? items : [];
      const content = rows.length
        ? rows.map((item) => this.renderEvidenceItem(item, env)).join("")
        : `<li class="empty">${escapeHtml("\u6682\u65e0\u8bc1\u636e")}</li>`;
      return [
        `<details class="reasoning-evidence-tier"${open ? " open" : ""}>`,
        `<summary><span>${escapeHtml(label)}</span><small>${rows.length}</small></summary>`,
        `<ul>${content}</ul>`,
        '</details>'
      ].join("");
    },
    renderEvidenceItem(item = {}, env) {
      const rawRefId = item.refId || item.source || "";
      const refId = /^doc:\/\//i.test(String(rawRefId).trim()) ? "" : rawRefId;
      const text = this.shortUiText(this.stripInternalDocumentRefs(item.text || item.content || item.action || ""), 180);
      const confidence = this.formatConfidencePercent(item.confidence);
      return [
        '<li>',
        '<div>',
        refId ? `<span class="doc-link">${escapeHtml(refId)}</span>` : "",
        item.type ? `<small>${escapeHtml(item.type)}</small>` : "",
        confidence ? `<small>${escapeHtml(confidence)}</small>` : "",
        '</div>',
        text ? `<p>${markdown.renderInline(text, env)}</p>` : "",
        '</li>'
      ].join("");
    },
    formatConfidencePercent(value) {
      const number = Number(value);
      if (!Number.isFinite(number) || number <= 0) {
        return "";
      }
      return `${Math.round(number * 100)}%`;
    },
    shortUiText(value, maxLength = 160) {
      const text = String(value || "").replace(/\s+/g, " ").trim();
      return text.length <= maxLength ? text : `${text.slice(0, maxLength)}...`;
    },
    parseEvidenceExecutionAnswer(content) {
      const text = String(content || "").replace(/\r\n/g, "\n").trim();
      if (!text || !/doc:\/\/|Evidence Execution Contract|\u5f15\u7528\u6765\u6e90|\u4e8b\u5b9e\u4f9d\u636e|\u6267\u884c\u7ea6\u675f/.test(text)) {
        return null;
      }

      const sourceRe = /\u5f15\u7528\u6765\u6e90\s*[:\uff1a]/;
      const factRe = /\u4e8b\u5b9e\u4f9d\u636e\s*[:\uff1a]/;
      const constraintRe = /\u6267\u884c\u7ea6\u675f\s*[:\uff1a]/;
      const sourceMatch = sourceRe.exec(text);
      const factMatch = factRe.exec(text);
      const constraintMatch = constraintRe.exec(text);
      if (!factMatch || (!sourceMatch && !constraintMatch && !text.includes("doc://"))) {
        return null;
      }

      const firstMarker = Math.min(
        ...[sourceMatch?.index, factMatch?.index, constraintMatch?.index]
          .filter((value) => Number.isInteger(value))
      );
      const intro = text.slice(0, firstMarker).trim();
      const sourceText = sourceMatch
        ? text.slice(sourceMatch.index + sourceMatch[0].length, factMatch.index).trim()
        : "";
      const factEnd = constraintMatch?.index ?? text.length;
      const factText = text.slice(factMatch.index + factMatch[0].length, factEnd).trim();
      const constraintText = constraintMatch
        ? text.slice(constraintMatch.index + constraintMatch[0].length).trim()
        : "";
      const refs = this.extractDocRefs([sourceText, factText].join("\n"));
      const steps = this.extractEvidenceSteps(factText);

      if (!factText && !refs.length) {
        return null;
      }

      return {
        conclusion: intro || "\u672c\u7b54\u6848\u5df2\u57fa\u4e8e\u53ef\u8ffd\u6eaf\u8bc1\u636e\u751f\u6210\u3002",
        refs,
        steps,
        evidenceSummary: this.evidenceSummary(factText),
        constraint: constraintText
      };
    },
    extractDocRefs(value) {
      const refs = new Set();
      const matcher = String(value || "").matchAll(/doc:\/\/[^\s)\]\uff09\uff1b;,\uff0c\u3002]+/g);
      for (const match of matcher) {
        refs.add(match[0].replace(/[.\u3002]+$/, ""));
      }
      return [...refs];
    },
    cleanEvidenceText(value) {
      return String(value || "")
        .replace(/\[?doc:\/\/[^\s)\]\uff09\uff1b;,\uff0c\u3002]+\]?/g, " ")
        .replace(/^\s*[-*]\s+/gm, " ")
        .replace(/\s+/g, " ")
        .trim();
    },
    extractEvidenceSteps(value) {
      const text = this.cleanEvidenceText(value);
      const lower = text.toLowerCase();
      const steps = [];
      const add = (condition, label) => {
        if (condition && !steps.includes(label)) {
          steps.push(label);
        }
      };

      add(/livedata.*\u6570\u636e\u7f16\u7ec7\u6a21\u5757|\u6570\u636e\u7f16\u7ec7\u6a21\u5757/.test(lower), "\u8fdb\u5165 livedata \u6570\u636e\u7f16\u7ec7\u6a21\u5757");
      add(/\u7ef4\u62a4.*\u6570\u636e\u6e90|\u9009\u62e9\u6dfb\u52a0\u6570\u636e\u76ee\u5f55|\u6570\u636e\u6e90\u8fde\u63a5/.test(text), "\u7ef4\u62a4\u5e76\u9009\u62e9\u5206\u6790\u6570\u636e\u6e90");
      add(/\u62a5\u8868\s*SQL|SQL\s*\u67e5\u8be2|SQL\s*\u5f00\u53d1/i.test(text), "\u5f00\u53d1\u62a5\u8868 SQL");
      add(/\u4fdd\u5b58\s*SQL\s*\u6570\u636e\u96c6|\u4fdd\u5b58\u6570\u636e\u96c6|\u6570\u636e\u96c6\u914d\u7f6e/.test(text), "\u4fdd\u5b58\u6570\u636e\u96c6\u914d\u7f6e");
      add(/\u6d4b\u8bd5\u8fde\u63a5|\u9884\u89c8\u6570\u636e|\u89c2\u5bdf\u6570\u636e\u6e90/.test(text), "\u6d4b\u8bd5\u8fde\u63a5\u5e76\u9884\u89c8\u6570\u636e");
      add(/\u53ef\u89c6\u5316\u56fe\u8868|\u5c55\u793a\u65b9\u5f0f|\u65b0\u5efa.*\u62a5\u8868\u5f00\u53d1/.test(text), "\u914d\u7f6e\u62a5\u8868\u53ef\u89c6\u5316");
      add(/\u53d1\u5e03\u62a5\u8868|BI\s*\u53d1\u5e03\u7cfb\u7edf|\u76ee\u5f55\u7ba1\u7406|\u6dfb\u52a0\u6a21\u677f/i.test(text), "\u9884\u89c8\u5e76\u53d1\u5e03\u62a5\u8868");

      if (steps.length) {
        return steps;
      }

      return text
        .split(/(?:^|\s)(?:\d+[.)\u3001]|[\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u4e03\u516b\u4e5d\u5341]+[\u3001.])\s*/)
        .map((item) => item.trim())
        .filter((item) => item.length > 8)
        .map((item) => item.length > 72 ? `${item.slice(0, 72)}...` : item)
        .slice(0, 8);
    },
    evidenceSummary(value) {
      const text = this.cleanEvidenceText(value)
        .replace(/(?:^|\s)\d+[.)]\s*/g, " ")
        .replace(/\s+/g, " ")
        .trim();
      if (!text) {
        return "";
      }
      return text.length > 180 ? `${text.slice(0, 180)}...` : text;
    },
    renderEvidenceExecutionAnswer(answer, citationUrls) {
      const env = { webCitationUrls: citationUrls };
      const stepItems = answer.steps.length
        ? answer.steps.map((step) => `<li>${markdown.renderInline(step, env)}</li>`).join("")
        : `<li>${markdown.renderInline(answer.evidenceSummary || "\u8bc1\u636e\u5df2\u6536\u5f55\uff0c\u672a\u62bd\u53d6\u5230\u53ef\u5206\u6b65\u5c55\u793a\u7684\u8def\u5f84\u3002", env)}</li>`;
      const visibleRefs = answer.refs.filter((ref) => !/^doc:\/\//i.test(String(ref).trim()));
      const refItems = visibleRefs.length
        ? visibleRefs.map((ref) => `<li><span class="doc-link">${escapeHtml(ref)}</span></li>`).join("")
        : `<li class="empty">${escapeHtml("\u8bc1\u636e\u5b9a\u4f4d\u4fe1\u606f\u5df2\u9690\u85cf")}</li>`;
      const docCount = visibleRefs.length;
      const constraintTitle = answer.constraint ? ` title="${escapeHtml(answer.constraint)}"` : "";

      return [
        '<section class="evidence-execution-card">',
        '<header class="evidence-execution-header">',
        '<div>',
        `<span>${escapeHtml("\u7ed3\u8bba")}</span>`,
        `<p>${markdown.renderInline(answer.conclusion, env)}</p>`,
        '</div>',
        `<strong${constraintTitle}>Evidence-locked</strong>`,
        '</header>',
        '<section class="evidence-path-section">',
        `<strong>${escapeHtml("\u6267\u884c\u8def\u5f84")}</strong>`,
        `<ol>${stepItems}</ol>`,
        '</section>',
        '<details class="execution-evidence-details">',
        `<summary><span>${escapeHtml("\u67e5\u770b\u8bc1\u636e")}</span><small>${docCount} ${escapeHtml("\u6761")}</small></summary>`,
        '<div class="execution-evidence-body">',
        `<ul>${refItems}</ul>`,
        answer.evidenceSummary ? `<p>${markdown.renderInline(answer.evidenceSummary, env)}</p>` : "",
        '</div>',
        '</details>',
        answer.constraint ? `<footer><span>${escapeHtml("\u2713 Evidence Execution Contract")}</span></footer>` : "",
        '</section>'
      ].filter(Boolean).join("");
    },
    parseEvidenceAnswer(content) {
      const lines = String(content || "").replace(/\r\n/g, "\n").split("\n");
      const titleIndex = lines.findIndex((line) => /^\s*#{0,6}\s*EvidenceAnswer\s*$/i.test(line));
      if (titleIndex < 0) {
        return null;
      }

      const fields = {};
      let activeKey = "";
      for (const rawLine of lines.slice(titleIndex + 1)) {
        const line = String(rawLine || "");
        const fieldMatch = line.match(/^\s*[-*]\s+\*{0,2}(answer|citations|confidence|missingInfo)\*{0,2}\s*:\s*(.*)$/i);
        if (fieldMatch) {
          activeKey = fieldMatch[1].toLowerCase();
          fields[activeKey] = fieldMatch[2].trim();
          continue;
        }
        if (activeKey && line.trim()) {
          fields[activeKey] = `${fields[activeKey] || ""} ${line.trim()}`.trim();
        }
      }

      if (!fields.answer && !fields.citations && !fields.confidence && !fields.missinginfo) {
        return null;
      }

      return {
        answer: fields.answer || "",
        citations: this.splitEvidenceCitationText(fields.citations || ""),
        confidence: fields.confidence || "",
        missingInfo: fields.missinginfo || ""
      };
    },
    splitEvidenceCitationText(value) {
      return String(value || "")
        .split(/[闂?闂?]\s*/)
        .map((item) => item.trim())
        .filter(Boolean);
    },
    renderEvidenceAnswer(evidenceAnswer, citationUrls) {
      const env = { webCitationUrls: citationUrls };
      const confidence = evidenceAnswer.confidence || "";
      const confidenceLabel = confidence.split(/\s+[-|]\s+|:/)[0]?.trim() || confidence.trim();
      const confidenceClass = this.evidenceConfidenceClass(confidenceLabel);
      const citationItems = evidenceAnswer.citations.length
        ? evidenceAnswer.citations
            .map((item) => `<li>${markdown.renderInline(item, env)}</li>`)
            .join("")
        : `<li class="empty">${escapeHtml("\u6682\u65e0\u5f15\u7528")}</li>`;

      return [
        '<section class="evidence-answer-card">',
        '<header class="evidence-answer-header">',
        '<div>',
        '<span class="evidence-answer-kicker">EvidenceAnswer</span>',
        `<strong>${escapeHtml("\u8bc1\u636e\u56de\u7b54")}</strong>`,
        '</div>',
        confidenceLabel ? `<span class="evidence-confidence-badge ${confidenceClass}">${markdown.renderInline(confidenceLabel, env)}</span>` : "",
        '</header>',
        this.renderEvidenceSection("\u56de\u7b54", evidenceAnswer.answer, env),
        `<section class="evidence-answer-section evidence-citations"><strong>${escapeHtml("\u8bc1\u636e\u5f15\u7528")}</strong><ol>${citationItems}</ol></section>`,
        this.renderEvidenceSection("\u53ef\u4fe1\u5ea6", confidence, env),
        this.renderEvidenceSection("\u4fe1\u606f\u7f3a\u53e3", evidenceAnswer.missingInfo, env),
        '</section>'
      ].filter(Boolean).join("");
    },
    renderEvidenceSection(label, value, env) {
      if (!String(value || "").trim()) {
        return "";
      }
      return [
        '<section class="evidence-answer-section">',
        `<strong>${escapeHtml(label)}</strong>`,
        `<p>${markdown.renderInline(String(value || "").trim(), env)}</p>`,
        '</section>'
      ].join("");
    },
    evidenceConfidenceClass(value) {
      const normalized = String(value || "").toLowerCase();
      if (normalized.includes("high") || normalized.includes("\u9ad8")) {
        return "high";
      }
      if (normalized.includes("low") || normalized.includes("\u4f4e")) {
        return "low";
      }
      return "medium";
    },
    async handleMarkdownClick(event, message = null) {
      const knowledgeId = knowledgeCitationId(event.target?.closest?.('a[href]')?.getAttribute('href'));
      if (knowledgeId) {
        event.preventDefault(); event.stopPropagation(); this.knowledgeCitation = knowledgeId; return;
      }
      const sourceToggle = event.target?.closest?.("[data-source-tags-toggle]");
      if (sourceToggle) {
        event.preventDefault();
        event.stopPropagation();
        const cell = sourceToggle.closest("td");
        const hiddenTags = [...(cell?.querySelectorAll("a.source-tag-overflow-hidden") || [])];
        const collapsed = sourceToggle.dataset.sourceTagsToggle === "collapsed";
        hiddenTags.forEach((tag) => tag.classList.toggle("source-tag-overflow-visible", collapsed));
        sourceToggle.dataset.sourceTagsToggle = collapsed ? "expanded" : "collapsed";
        sourceToggle.textContent = collapsed ? "收起" : `+${hiddenTags.length}`;
        return;
      }
      const chartButton = event.target?.closest?.("[data-result-chart-payload]");
      if (chartButton) {
        event.preventDefault();
        event.stopPropagation();
        this.openChartAnalysisModal(chartButton.dataset.resultChartPayload || "", message);
        return;
      }
      const reasoningButton = event.target?.closest?.("[data-reasoning-path]");
      if (reasoningButton) {
        event.preventDefault();
        event.stopPropagation();
        this.openReasoningModal(reasoningButton.dataset.reasoningPayload || "");
        return;
      }
      const button = event.target?.closest?.("[data-code-copy]");
      if (!button) {
        return;
      }
      event.preventDefault();
      event.stopPropagation();
      const block = button.closest("[data-code-block]");
      const code = block?.querySelector("pre code");
      const text = code?.innerText || "";
      if (!text) {
        return;
      }
      try {
        await this.writeClipboard(text);
        const previousTitle = button.getAttribute("title") || "Copy code";
        const previousLabel = button.getAttribute("aria-label") || "Copy code";
        button.dataset.copied = "true";
        button.setAttribute("title", "Copied");
        button.setAttribute("aria-label", "Copied code");
        const timer = window.setTimeout(() => {
          delete button.dataset.copied;
          button.setAttribute("title", previousTitle);
          button.setAttribute("aria-label", previousLabel);
          this.codeCopyResetTimers.delete(timer);
        }, 1400);
        this.codeCopyResetTimers.add(timer);
      } catch (error) {
        console.warn("Copy code block failed", error);
      }
    },
    openReasoningModal(payload) {
      try {
        this.reasoningModal = JSON.parse(decodeURIComponent(payload || ""));
      } catch (error) {
        console.warn("Open reasoning path failed", error);
      }
    },
    closeReasoningModal() {
      this.reasoningModal = null;
    },
    async copyMessage(message) {
      const text = this.buildCopyText(message);
      if (!text) {
        return;
      }
      try {
        await this.writeClipboard(text);
        this.copiedMessageId = message.id;
        if (this.copiedResetTimer) {
          window.clearTimeout(this.copiedResetTimer);
        }
        this.copiedResetTimer = window.setTimeout(() => {
          this.copiedMessageId = "";
          this.copiedResetTimer = null;
        }, 1400);
      } catch (error) {
        console.warn("Copy answer failed", error);
      }
    },
    async exportMessagePdf(message, event) {
      if (!this.canExportMessagePdf(message) || this.exportingPdfMessageId) {
        return;
      }
      const sourceElement = event?.currentTarget
        ?.closest(".chat-message")
        ?.querySelector(".html-report-viewer, .python-visual-report, .enterprise-ui-artifact, .message-markdown");
      this.exportingPdfMessageId = message.id;
      this.pdfExportErrorMessageId = "";
      try {
        await exportRenderedAnswerToPdf({
          sourceElement,
          message,
          conversationId: this.conversationId,
          reference: this.recoveredHtmlReport(message)?.entryFileId || this.messageVisualReport(message)?.htmlReport?.entryFileId,
          fileName: answerPdfFileName(message, sourceElement)
        });
      } catch (error) {
        this.pdfExportErrorMessageId = message.id;
        if (error.status === 403) this.pdfExportAllowed = false;
        console.warn("Export answer PDF failed", error);
      } finally {
        this.exportingPdfMessageId = "";
      }
    },
    buildCopyText(message = {}) {
      const uiContract = this.uiRenderContract(message, String(message.content || ""));
      const content = uiContract
        ? this.copyUiRenderContractText(uiContract)
        : this.stripInternalDocumentRefs(String(message.content || "").trim());
      const sections = content ? [content] : [];
      const sourceLines = this.copySourceLines(message.sources || []);
      const documentLines = this.copyDocumentPageLines(extractDocumentSearchPagesFromTraces(message.traces || []));
      const pageLines = this.copyWebPageLines(extractWebSearchPagesFromTraces(message.traces || []));
      const metadataCatalogLines = this.copyMetadataCatalogLines(this.metadataTableCatalog(message));
      const metadataColumnLines = this.copyMetadataColumnLines(this.metadataColumnSections(message));

      if (sourceLines.length) {
        sections.push(["Internal sources", ...sourceLines].join("\n"));
      }
      if (documentLines.length) {
        sections.push(["Referenced documents", ...documentLines].join("\n"));
      }
      if (pageLines.length) {
        sections.push(["Web search citations", ...pageLines].join("\n"));
      }
      if (metadataCatalogLines.length) {
        sections.push(["Matched table catalog", ...metadataCatalogLines].join("\n"));
      }
      if (metadataColumnLines.length) {
        sections.push(["Metadata fields", ...metadataColumnLines].join("\n"));
      }
      return sections.join("\n\n").trim();
    },
    copyMetadataCatalogLines(catalog = {}) {
      const rows = Array.isArray(catalog.rows) ? catalog.rows : [];
      if (!rows.length) {
        return [];
      }
      const header = `${catalog.totalMatched || rows.length} matched, returned ${rows.length}${catalog.catalogTruncated ? ", truncated" : ""}`;
      const body = rows.map((row, index) => [
        index + 1,
        row.database || "-",
        row.schema || "-",
        row.tableName || "-",
        row.tableComment || "-",
        row.score || "-"
      ].join("\t"));
      return [header, "#\tdatabase\tschema\ttable\tcomment\tscore", ...body];
    },
    copyMetadataColumnLines(sections = []) {
      return sections.flatMap((section) => {
        const header = `${section.title} (${section.columns.length} fields)`;
        const rows = section.columns.map((column) => [
          column.ordinal,
          column.name,
          column.type || "-",
          column.key || "-",
          column.nullable || "-",
          column.comment || "-"
        ].join("\t"));
        return [header, "ordinal\tname\ttype\tkey\tnullable\tcomment", ...rows];
      });
    },
    copyUiRenderContractText(contract = {}) {
      const sections = [];
      const answer = (contract.answerBlocks || [])
        .map((block) => this.cleanUiProtocolText(block?.text || ""))
        .filter(Boolean)
        .join("\n\n")
        .trim();
      if (answer) {
        sections.push(answer);
      }
      const steps = (contract.steps || [])
        .map((step, index) => {
          const title = this.cleanUiProtocolText(step?.title || `\u6b65\u9aa4 ${index + 1}`);
          const text = this.cleanUiProtocolText(step?.text || "");
          return [title, text].filter(Boolean).join(": ");
        })
        .filter(Boolean);
      if (steps.length) {
        sections.push(["\u6267\u884c\u6b65\u9aa4", ...steps.map((step, index) => `${index + 1}. ${step}`)].join("\n"));
      }
      const warnings = (contract.warnings || [])
        .map((warning) => this.cleanUiProtocolText(warning))
        .filter(Boolean);
      if (warnings.length) {
        sections.push(["\u8fb9\u754c\u8bf4\u660e", ...warnings.map((warning) => `- ${warning}`)].join("\n"));
      }
      return sections.join("\n\n").trim();
    },
    copySourceLines(sources = []) {
      return sources
        .map((source, index) => {
          const rank = source?.rank || index + 1;
          const title = this.cleanUiCitationTitle(source?.source || source?.title || "", index);
          const snippet = this.cleanUiProtocolText(source?.snippet || source?.content || "");
          const url = source?.url || source?.link || source?.href || source?.sourceUrl || "";
          return [`${rank}. ${title}`, url, snippet].filter(Boolean).join(" - ");
        })
        .filter(Boolean);
    },
    copyDocumentPageLines(pages = []) {
      return pages
        .map((page, index) => {
          const rank = page?.rank || index + 1;
          const title = this.cleanUiCitationTitle(page?.title || page?.docId || "", index);
          const url = page?.url || "";
          const snippet = this.cleanUiProtocolText(page?.snippet || "");
          return [`文档 ${rank}: ${title}`, url, snippet].filter(Boolean).join(" - ");
        })
        .filter(Boolean);
    },
    copyWebPageLines(pages = []) {
      return pages
        .map((page, index) => {
          const rank = page?.rank || index + 1;
          const title = page?.title || page?.url || "Untitled source";
          const url = page?.url || "";
          const snippet = page?.snippet || "";
          return [`引用 ${rank}: ${title}`, url, snippet].filter(Boolean).join(" - ");
        })
        .filter(Boolean);
    },
    async writeClipboard(text) {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text);
        return;
      }
      const textarea = document.createElement("textarea");
      textarea.value = text;
      textarea.setAttribute("readonly", "");
      textarea.style.position = "fixed";
      textarea.style.left = "-9999px";
      document.body.appendChild(textarea);
      textarea.select();
      document.execCommand("copy");
      document.body.removeChild(textarea);
    },
    formatTime(value) {
      if (!value) {
        return "";
      }
      const date = new Date(value);
      if (Number.isNaN(date.getTime())) {
        return "";
      }
      return date.toLocaleTimeString("zh-CN", {
        hour: "2-digit",
        minute: "2-digit",
        hour12: false
      });
    }
  }
};
