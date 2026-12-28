package com.chatchat.chat.task.event;

import com.chatchat.chat.task.core.AgentTaskService;

import com.chatchat.chat.task.core.AgentTaskLatestRepository;

import com.chatchat.chat.task.core.AgentTaskLatestEntity;

import com.chatchat.agents.runtime.event.AgentRunEvent;
import com.chatchat.agents.runtime.event.AgentRunEventPublisher;
import com.chatchat.agents.runtime.event.AgentRunEventType;
import com.chatchat.common.tool.ToolLogSummarizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class AgentRuntimeTaskEventPublisher implements AgentRunEventPublisher {

    private static final int MAX_PERSISTED_RUNTIME_PAYLOAD_CHARS = 64_000;
    private static final int MAX_ACTIVE_RUN_CACHE_ENTRIES = 4_096;

    private final AgentTaskLatestRepository latestRepository;
    private final AgentEventStore eventStore;
    private final AgentEventBus eventBus;
    private final ObjectMapper objectMapper;
    /**
     * Runtime events for one run share immutable task identity and parent-question data.
     * Keep those values locally while the run is active so audit persistence does not
     * pay two remote reads for every event.
     */
    private final Map<String, AgentTaskLatestEntity> taskByRunId = boundedCache();
    private final Map<String, Optional<String>> parentQuestionIdByTask = boundedCache();
    private final Map<String, CompletableFuture<Void>> appendTailByRunId = new ConcurrentHashMap<>();
    private final ExecutorService appendExecutor = Executors.newFixedThreadPool(4, deferredAppendThreadFactory());

    @Override
    public void publish(AgentRunEvent event) {
        if (event == null || event.runId() == null || event.runId().isBlank()) {
            return;
        }
        Optional<AgentTaskLatestEntity> task = cachedTask(event.runId());
        if (task.isEmpty()) {
            log.debug("Agent runtime event has no matching async task. runId={} eventType={}",
                event.runId(), event.type());
            return;
        }
        AgentTaskLatestEntity latest = task.get();
        if (event.type() == AgentRunEventType.RUN_SUBMITTED || event.type() == AgentRunEventType.RUN_STARTED) {
            log.info("Runtime OS task link taskId={} executionId={} attemptId={} runId={} eventId={}",
                latest.getTaskId(), latest.getExecutionId(), latest.getExecutionAttemptId(), event.runId(), event.eventId());
        }
        AgentEvent taskEvent = AgentEvent.builder()
            .eventId(event.eventId())
            .taskId(latest.getTaskId())
            .runId(event.runId())
            .executionId(latest.getExecutionId())
            .attemptId(latest.getExecutionAttemptId())
            .eventScope("RUNTIME")
            .tenantId(latest.getTenantId())
            .userId(latest.getUserId())
            .agentId(latest.getAgentId())
            .sessionId(latest.getSessionId())
            .parentEventId(parentQuestionEventId(latest))
            .toolName(toolName(event))
            .type(taskEventType(event.type()))
            .status(taskStatus(event))
            .payload(writePayload(event))
            .errorCode(errorCode(event))
            .createTime(event.createdAt())
            .build();
        if (eventStore.supportsDeferredAppend()) {
            // This store backs the live SSE projection, not only end-of-run audit.
            // Queue every event immediately; per-run chaining preserves ordering
            // without blocking the Agent execution thread on database I/O.
            CompletableFuture<Void> tail = enqueueBatch(event.runId(),
                List.of(new PendingEvent(taskEvent, latest, event)));
            if (isTerminal(event.type())) {
                try {
                    tail.join();
                } catch (CompletionException failure) {
                    throw failure.getCause() instanceof RuntimeException runtime
                        ? runtime : failure;
                } finally {
                    appendTailByRunId.remove(event.runId(), tail);
                    evictRun(event.runId(), latest);
                }
            }
            return;
        }
        persistAndPublish(taskEvent, latest, event);
        if (isTerminal(event.type())) {
            evictRun(event.runId(), latest);
        }
    }

    private void persistAndPublish(AgentEvent taskEvent, AgentTaskLatestEntity latest,
                                   AgentRunEvent event) {
        eventStore.append(taskEvent);
        publishPersisted(taskEvent, latest, event);
    }

    private void persistBatch(List<PendingEvent> batch) {
        eventStore.appendAll(batch.stream().map(PendingEvent::taskEvent).toList());
        batch.forEach(pending -> publishPersisted(
            pending.taskEvent(), pending.latest(), pending.runtimeEvent()));
    }

    private void publishPersisted(AgentEvent taskEvent, AgentTaskLatestEntity latest,
                                  AgentRunEvent event) {
        if (latest.getExecutionAttemptId() != null && beginsAcquisitionOrAnalysis(event)) {
            try {
                latestRepository.markRuntimeExecuting(latest.getTaskId(), latest.getExecutionAttemptId(), java.time.Instant.now());
            } catch (org.springframework.dao.DataAccessException projectionUnavailable) {
                log.warn("Runtime phase projection deferred for task {} ({}); publishing the journal event",
                    latest.getTaskId(), projectionUnavailable.getClass().getSimpleName());
            }
        }
        eventBus.publishResult(taskEvent);
        if (event.type() == AgentRunEventType.BUSINESS_TEMPLATE_REQUIREMENT_MATCHING) {
            log.info("Business template selection bridged to task flow. taskId={} candidateCount={} "
                    + "selectedCount={} selectedTemplateIds={} rejectedTemplateIds={} fallbackUsed={}",
                latest.getTaskId(),
                event.payload().get("candidateCount"),
                event.payload().get("selectedCount"),
                event.payload().get("selectedTemplateIds"),
                event.payload().get("rejectedTemplateIds"),
                event.payload().get("fallbackUsed"));
        }
        log.info("Agent runtime event bridged to task flow. taskId={} runId={} runtimeEventType={} taskEventType={} status={} message={}",
            latest.getTaskId(),
            event.runId(),
            event.type(),
            taskEvent.getType(),
            taskEvent.getStatus(),
            event.message());
    }

    private static boolean beginsAcquisitionOrAnalysis(AgentRunEvent event) {
        if (event.type() != AgentRunEventType.OBSERVATION_RECORDED || event.payload() == null
                || !(event.payload().get("metadata") instanceof Map<?, ?> metadata)) return false;
        Object kind = metadata.get("eventKind");
        return "RUNNING".equals(metadata.get("eventState"))
            && ("WORKFLOW_NODE".equals(kind) && "DATA_ACQUISITION".equals(metadata.get("nodeType"))
                || "CODING_TASK_SUBMITTED".equals(kind) && "DATA_ANALYSIS".equals(metadata.get("nodeType")));
    }

    private CompletableFuture<Void> enqueueBatch(String runId, List<PendingEvent> batch) {
        return appendTailByRunId.compute(runId, (ignored, previous) ->
            (previous == null ? CompletableFuture.completedFuture(null) : previous)
                .thenRunAsync(() -> persistBatch(batch), appendExecutor));
    }

    private Optional<AgentTaskLatestEntity> cachedTask(String runId) {
        AgentTaskLatestEntity cached = taskByRunId.get(runId);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<AgentTaskLatestEntity> loaded = latestRepository.findById(runId)
            .or(() -> latestRepository.findByExecutionAttemptId(runId));
        loaded.ifPresent(task -> taskByRunId.put(runId, task));
        return loaded;
    }

    private String parentQuestionEventId(AgentTaskLatestEntity latest) {
        String cacheKey = taskCacheKey(latest);
        return parentQuestionIdByTask.computeIfAbsent(cacheKey, ignored -> eventStore.findFirstByTaskAndType(
                latest.getTenantId(),
                latest.getSessionId(),
                latest.getTaskId(),
                "QUESTION"
            )
            .map(AgentEvent::getEventId))
            .orElse(null);
    }

    private void evictRun(String runId, AgentTaskLatestEntity latest) {
        taskByRunId.remove(runId);
        parentQuestionIdByTask.remove(taskCacheKey(latest));
    }

    private boolean isTerminal(AgentRunEventType type) {
        return type == AgentRunEventType.RUN_COMPLETED
            || type == AgentRunEventType.RUN_CANCELLED
            || type == AgentRunEventType.RUN_FAILED;
    }

    private String taskCacheKey(AgentTaskLatestEntity latest) {
        return String.join("\u001f",
            safeCachePart(latest.getTenantId()),
            safeCachePart(latest.getSessionId()),
            safeCachePart(latest.getTaskId()));
    }

    private String safeCachePart(String value) {
        return value == null ? "" : value;
    }

    private static <K, V> Map<K, V> boundedCache() {
        return Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > MAX_ACTIVE_RUN_CACHE_ENTRIES;
            }
        });
    }

    private static ThreadFactory deferredAppendThreadFactory() {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task,
                "agent-runtime-event-append-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    @PreDestroy
    void flushDeferredAppends() {
        CompletableFuture<?>[] pending = appendTailByRunId.values()
            .toArray(CompletableFuture[]::new);
        try {
            if (pending.length > 0) {
                CompletableFuture.allOf(pending).get(30, TimeUnit.SECONDS);
            }
        } catch (Exception failure) {
            log.warn("Timed out while flushing deferred Agent runtime audit events during shutdown", failure);
        } finally {
            appendExecutor.shutdown();
            try {
                if (!appendExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    appendExecutor.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                appendExecutor.shutdownNow();
            }
        }
    }

    private record PendingEvent(AgentEvent taskEvent, AgentTaskLatestEntity latest,
                                AgentRunEvent runtimeEvent) {
    }

    private String taskEventType(AgentRunEventType type) {
        if (type == null) {
            return "RUNTIME_EVENT";
        }
        return switch (type) {
            case RUN_SUBMITTED -> "RUNTIME_SUBMITTED";
            case RUN_STARTED -> "RUNTIME_STARTED";
            case STEP_RECORDED -> "RUNTIME_STEP";
            case OBSERVATION_RECORDED -> "RUNTIME_OBSERVATION";
            case BUSINESS_TEMPLATE_REQUIREMENT_MATCHING -> "BUSINESS_TEMPLATE_REQUIREMENT_MATCHING";
            case CONFIRMATION_REQUIRED -> "RUNTIME_CONFIRMATION";
            case RUN_COMPLETED -> "RUNTIME_COMPLETED";
            case RUN_CANCELLED -> "RUNTIME_CANCELLED";
            case RUN_FAILED -> "RUNTIME_FAILED";
        };
    }

    private String taskStatus(AgentRunEvent event) {
        AgentRunEventType type = event == null ? null : event.type();
        if (type == null) {
            return "RUNNING";
        }
        if (type == AgentRunEventType.OBSERVATION_RECORDED) {
            if (event.payload() != null
                && java.util.Set.of("tool_failure", "state_update_failed")
                    .contains(java.util.Objects.toString(event.payload().get("type"), ""))) {
                return "FAILED";
            }
            Object rawMetadata = event.payload() == null ? null : event.payload().get("metadata");
            Map<?, ?> metadata = rawMetadata instanceof Map<?, ?> values ? values : Map.of();
            Object rawEventState = metadata.containsKey("eventState")
                ? metadata.get("eventState") : "COMPLETED";
            String eventState = String.valueOf(rawEventState)
                .trim().toUpperCase(java.util.Locale.ROOT);
            return switch (eventState) {
                case "STARTED", "RUNNING", "ACTIVE" -> "RUNNING";
                case "FAILED", "ERROR" -> "FAILED";
                case "CANCELLED", "CANCELED" -> "CANCELLED";
                default -> "SUCCESS";
            };
        }
        return switch (type) {
            case RUN_SUBMITTED -> "PENDING";
            case CONFIRMATION_REQUIRED -> "WAIT_CONFIRMATION";
            // Runtime completion precedes task result adaptation and publication.
            // Keep the task active until AgentTaskService publishes the final ANSWER/RESULT.
            case RUN_COMPLETED -> "RUNNING";
            case RUN_CANCELLED -> "CANCELLED";
            case RUN_FAILED -> "FAILED";
            default -> "RUNNING";
        };
    }

    private String toolName(AgentRunEvent event) {
        Object direct = event.payload().get("toolName");
        if (direct == null) {
            direct = event.payload().get("resolvedToolName");
        }
        if (direct == null) {
            direct = event.payload().get("source");
        }
        return direct == null || String.valueOf(direct).isBlank() ? null : String.valueOf(direct).trim();
    }

    private String errorCode(AgentRunEvent event) {
        if (event.type() == AgentRunEventType.RUN_FAILED) {
            Object code = event.payload() == null ? null : event.payload().get("errorCode");
            return code == null || String.valueOf(code).isBlank()
                ? "AGENT_RUNTIME_FAILED"
                : String.valueOf(code);
        }
        if (event.type() == AgentRunEventType.RUN_CANCELLED) {
            return "AGENT_RUNTIME_CANCELLED";
        }
        return null;
    }

    private String writePayload(AgentRunEvent event) {
        Map<String, Object> runtimePayload = event.payload() == null
            ? Map.of()
            : new LinkedHashMap<>(event.payload());
        if (event.type() == AgentRunEventType.RUN_COMPLETED) {
            // The task layer still has to compile its final result contract. Do not expose
            // a Runtime draft as user-facing content before ANSWER/RESULT is published.
            runtimePayload.remove("answer");
            runtimePayload.remove("uiResponse");
            runtimePayload.remove("executionResult");
        }
        runtimePayload = compactRuntimePayload(event, runtimePayload);
        String status = taskStatus(event);
        String answer = terminalAnswer(event, runtimePayload);
        Map<String, Object> uiResponse = terminalUiResponse(status, answer, runtimePayload);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", displayMessage(event, answer));
        payload.put("runId", event.runId());
        payload.put("runtimeEventId", event.eventId());
        payload.put("runtimeSequence", event.sequence());
        payload.put("runtimeEventType", event.type() == null ? null : event.type().name());
        payload.put("createdAt", event.createdAt());
        payload.put("payload", runtimePayload);
        if (answer != null && !answer.isBlank()) {
            payload.put("contractVersion", "ui_response_v2");
            payload.put("status", status);
            payload.put("answer", answer);
            payload.put("uiResponse", uiResponse);
            payload.put("executionResult", executionResult(status, answer, uiResponse, runtimePayload));
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize agent runtime task event payload", ex);
        }
    }

    private Map<String, Object> compactRuntimePayload(AgentRunEvent event,
                                                       Map<String, Object> runtimePayload) {
        if (runtimePayload.isEmpty()
            || (event.type() != AgentRunEventType.STEP_RECORDED
                && event.type() != AgentRunEventType.OBSERVATION_RECORDED
                && event.type() != AgentRunEventType.RUN_COMPLETED)) {
            return runtimePayload;
        }
        Map<String, Object> summaryInput = runtimePayload;
        if (runtimePayload.get("metadata") instanceof Map<?, ?> metadata
                && metadata.get("payload") instanceof Map<?, ?> worker
                && (isOpenCodeAnalysisOutput(metadata, worker) || isOpenCodeShellReceipt(metadata, worker)
                    || isOpenCodeActivity(metadata, worker))) {
            var metadataWithoutOutput = new LinkedHashMap<>(metadata);
            metadataWithoutOutput.remove("payload");
            summaryInput = new LinkedHashMap<>(runtimePayload);
            summaryInput.put("metadata", metadataWithoutOutput);
        }
        Object summarized = ToolLogSummarizer.summarize(
            summaryInput,
            MAX_PERSISTED_RUNTIME_PAYLOAD_CHARS
        );
        Map<String, Object> compacted = new LinkedHashMap<>();
        if (summarized instanceof Map<?, ?> summarizedMap) {
            summarizedMap.forEach((key, value) -> {
                if (key != null) compacted.put(String.valueOf(key), value);
            });
        } else {
            copyExecutionFacts(compacted, runtimePayload, List.of("type", "source", "contentPreview"));
        }
        compacted.put("eventPayloadCompacted", true);
        // Keep bounded execution facts and explicitly approved previews after generic compaction.
        // Preserve them after generic tool summarization so SSE/replay describe the same actual operations.
        if (runtimePayload.get("metadata") instanceof Map<?, ?> metadata) {
            Map<String,Object> facts = new LinkedHashMap<>();
            if (compacted.get("metadata") instanceof Map<?,?> existing)
                existing.forEach((key,value) -> { if (key instanceof String name) facts.put(name,value); });
            facts.remove("analysisOutput");
            copyExecutionFacts(facts, metadata, List.of("eventKind", "eventState", "stage", "type", "modelPhase",
                "taskId", "runId", "attemptId", "stepId", "eventId", "sequence", "occurredAt", "codingEventType", "operationId", "toolCallId",
                "operationAttempt", "reasonCode", "planningOwner", "requestId", "operationKind", "executorConfirmed",
                "executorStopped", "observedAt", "timeBasis", "modelSource", "providerModel",
                "durationMs", "firstTokenMs", "messageCount", "toolCount", "finishReason",
                "usageSource", "inputTokens", "outputTokens", "totalTokens", "nodeType", "executedSteps", "successfulSteps", "failedSteps",
                "openCode", "openCodeAnalysis", "reviewStage"));
            if (metadata.get("payload") instanceof Map<?,?> worker) {
                Map<String,Object> receipt = new LinkedHashMap<>();
                copyExecutionFacts(receipt, worker, List.of("type", "timestamp", "stage", "tool", "modelCall",
                    "startedAt", "finishedAt", "durationMs", "repairAttempt", "repairAttempts", "scriptVersion",
                    "admissionPending", "operationId", "toolCallId", "codeSha256", "status", "validationStatus", "reasonCode",
                    "resultAvailable", "resultDatasetRef", "validationRecordRef", "evidenceBundleRef",
                    "normalizedType", "nativeEventType", "nativeEventId", "nativeOccurredAt", "requestId", "exitCode",
                    "validationState", "attempt", "terminal", "rowCount", "resultBytes", "analysisAction", "executionState", "sqlComputation"));
                if ((Boolean.TRUE.equals(metadata.get("openCode")) || Boolean.TRUE.equals(metadata.get("openCodeAnalysis")))
                        && ("AGENT_PUBLIC_TEXT".equals(worker.get("normalizedType"))
                            || "AGENT_PUBLIC_TEXT_PREVIEW".equals(worker.get("normalizedType")))
                        && worker.get("publicText") instanceof String text && text.length() <= 8_256) {
                    if (isOpenCodeAnalysisOutput(metadata, worker)) {
                        var output = new LinkedHashMap<String, Object>();
                        output.put("text", text);
                        output.put("pending", "AGENT_PUBLIC_TEXT_PREVIEW".equals(worker.get("normalizedType")));
                        copyExecutionFacts(output, worker, List.of("publicTextPart"));
                        facts.put("analysisOutput", output);
                    } else {
                        receipt.put("publicText", text);
                        copyExecutionFacts(receipt, worker, List.of("publicTextPart"));
                    }
                }
                if (isOpenCodeActivity(metadata, worker)
                        && worker.get("publicActivity") instanceof String detail && detail.length() <= 8256)
                    receipt.put("publicActivity", detail);
                if (isOpenCodeActivity(metadata, worker) && "tool.started".equals(worker.get("nativeEventType"))
                        && worker.get("publicSql") instanceof String sql && sql.length() <= 8256)
                    receipt.put("publicSql",sql);
                if (isOpenCodeShellReceipt(metadata, worker)
                        && worker.get("publicShellOutput") instanceof String output && output.length() <= 2400) {
                    receipt.put("publicShellOutput", output);
                    copyExecutionFacts(receipt, worker, List.of("shellOutputTruncated"));
                }
                if (!receipt.isEmpty()) facts.put("workerActivity", receipt);
            }
            compacted.put("metadata", facts);
        }
        // Classification is a small typed execution decision, not arbitrary tool
        // output. Keep it observable after the generic payload summarizer runs.
        Object taskType = runtimePayload.get("taskType");
        if ("TASK_CLASSIFICATION".equals(runtimePayload.get("stage"))
                && ("QA".equals(taskType) || "DATA_ANALYSIS".equals(taskType))) {
            compacted.put("taskType", taskType);
        }
        return compacted;
    }

    private static boolean isOpenCodeAnalysisOutput(Map<?, ?> metadata, Map<?, ?> worker) {
        return (Boolean.TRUE.equals(metadata.get("openCodeAnalysis"))
                    || Boolean.TRUE.equals(metadata.get("openCode")) && "DATA_ANALYSIS".equals(metadata.get("nodeType")))
            && ("AGENT_PUBLIC_TEXT".equals(worker.get("normalizedType"))
                    || "AGENT_PUBLIC_TEXT_PREVIEW".equals(worker.get("normalizedType")));
    }

    private static boolean isOpenCodeActivity(Map<?, ?> metadata, Map<?, ?> worker) {
        return (Boolean.TRUE.equals(metadata.get("openCode")) || Boolean.TRUE.equals(metadata.get("openCodeAnalysis")))
            && ("AGENT_THOUGHT".equals(worker.get("normalizedType")) || "tool.started".equals(worker.get("nativeEventType")));
    }

    private static boolean isOpenCodeShellReceipt(Map<?, ?> metadata, Map<?, ?> worker) {
        return (Boolean.TRUE.equals(metadata.get("openCodeAnalysis"))
                    || Boolean.TRUE.equals(metadata.get("openCode")) && "DATA_ANALYSIS".equals(metadata.get("nodeType")))
            && ("shell".equals(worker.get("tool")) || "bash".equals(worker.get("tool")))
            && ("tool.completed".equals(worker.get("nativeEventType")) || "tool.failed".equals(worker.get("nativeEventType")));
    }

    private static void copyExecutionFacts(Map<String,Object> target, Map<?,?> source, List<String> keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value instanceof String text && text.length() <= 512
                    || value instanceof Number || value instanceof Boolean) target.put(key,value);
        }
    }

    private String displayMessage(AgentRunEvent event, String answer) {
        if (event != null && event.type() == AgentRunEventType.RUN_FAILED && answer != null && !answer.isBlank()) {
            return answer;
        }
        return event == null ? "" : event.message();
    }

    private String terminalAnswer(AgentRunEvent event, Map<String, Object> payload) {
        if (event == null || (event.type() != AgentRunEventType.RUN_FAILED && event.type() != AgentRunEventType.RUN_CANCELLED)) {
            return null;
        }
        Map<String, Object> uiResponse = asMap(payload.get("uiResponse"));
        String direct = firstText(
            stringValue(uiResponse.get("answer")),
            stringValue(payload.get("answer"))
        );
        if (direct != null && !direct.isBlank() && !"Agent run failed".equalsIgnoreCase(direct)) {
            return direct;
        }
        return event.type() == AgentRunEventType.RUN_CANCELLED ? "当前任务已取消。" : "本次任务未能完成，请稍后再试。";
    }

    private Map<String, Object> terminalUiResponse(String status, String answer, Map<String, Object> payload) {
        Map<String, Object> existing = asMap(payload.get("uiResponse"));
        if (!existing.isEmpty()) {
            return existing;
        }
        if (answer == null || answer.isBlank()) {
            return Map.of();
        }
        Map<String, Object> uiResponse = new LinkedHashMap<>();
        uiResponse.put("contractVersion", "ui_response_v2");
        uiResponse.put("status", firstText(status, "FAILED"));
        uiResponse.put("answer", answer);
        uiResponse.put("citations", List.of());
        uiResponse.put("evidencePremises", List.of());
        uiResponse.put("confidence", null);
        uiResponse.put("evidenceSummary", "");
        uiResponse.put("visualization", Map.of("type", "none"));
        return uiResponse;
    }

    private Map<String, Object> executionResult(String status,
                                                String answer,
                                                Map<String, Object> uiResponse,
                                                Map<String, Object> payload) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", firstText(status, "FAILED"));
        result.put("uiResponse", uiResponse);
        result.put("semanticFlags", Map.of(
            "hasAnswer", answer != null && !answer.isBlank(),
            "hasInsight", false,
            "hasToolOutput", booleanValue(payload.get("toolTraceCount")) || !listValue(payload.get("observations")).isEmpty(),
            "hasSources", false,
            "hasArtifact", true
        ));
        result.put("message", answer);
        result.put("traceSummary", Map.of(
            "sourceCount", 0,
            "toolTraceCount", intValue(payload.get("toolTraceCount"))
        ));
        Map<String, Object> debug = new LinkedHashMap<>();
        debug.put("errorCode", nonNullText(payload.get("errorCode")));
        debug.put("errorMessage", nonNullText(payload.get("errorMessage")));
        result.put("debug", debug);
        return result;
    }

    private String nonNullText(Object value) {
        String text = stringValue(value);
        return text == null ? "" : text.trim();
    }

    private Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            if (key != null) {
                result.put(String.valueOf(key), item);
            }
        });
        return result;
    }

    private List<?> listValue(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue() > 0;
        }
        return value instanceof Boolean bool && bool;
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
