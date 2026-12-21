package com.chatchat.chat.task.core;

import com.chatchat.chat.task.learning.AgentLearningService;

import com.chatchat.chat.task.learning.AgentEffectAnalytics;

import com.chatchat.chat.task.event.AgentEventStore;

import com.chatchat.chat.task.event.AgentEventBus;

import com.chatchat.chat.task.event.AgentEvent;

import com.chatchat.chat.task.queue.AgentTaskQueueCoordinator;

import com.chatchat.agents.runtime.AgentRuntime;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanRecord;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanStore;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.InteractionOrchestrationService;
import com.chatchat.chat.interaction.service.TaskRouter;
import com.chatchat.chat.presentation.UserFacingContentSanitizer;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.uiartifact.UiArtifactService;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.chatchat.common.interaction.UserFacingToolTraceProjector;
import com.chatchat.common.tool.ToolLogSummarizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Page;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentTaskService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.chatchat.agents.orchestration.model.ModelBillingRoleBinding modelBillingRole;

    private static final int LATEST_STATE_OPTIMISTIC_RETRIES = 5;

    /** Prevents a shared database worker from claiming tasks owned by this in-process queue. */
    private static final String IN_PROCESS_WORKER_VERSION = "in-process-" + UUID.randomUUID();

    private static final List<String> ACTIVE_STATUSES = List.of("PENDING", "RUNNING", "WAIT_TOOL", "WAIT_MODEL", "WAIT_CONFIRMATION", "WAITING_CONFIRM", AgentStageReview.WAITING);
    private static final List<String> RECOVERABLE_STATUSES = List.of(
        "PENDING", "RUNNING", "WAIT_TOOL", "WAIT_MODEL", "WAIT_CONFIRMATION", "WAITING_CONFIRM");
    private static final List<String> TERMINAL_STATUSES = List.of(
        "SUCCESS", "PARTIAL", "PARTIAL_SUCCESS", "EMPTY", "NO_PRESENTABLE_RESULT", "INPUT_REQUIRED",
        "FAILED", "TIME_BUDGET_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED",
        "CANCELLED", "REJECTED", "TIMEOUT_CANCELLED", "KILLED", "DLQ"
    );
    private static final int MAX_IDLE_POLLS = 3;
    private static final int MAX_CONFIRMATION_ROUNDS = 20;
    private static final int UI_CITATION_PREMISE_LIMIT = 900;
    private static final Pattern JSON_FENCE_PATTERN = Pattern.compile("```json\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private final AgentEventBus eventBus;
    private final AgentEventStore eventStore;
    private final AgentTaskLatestRepository latestRepository;
    private final InteractionOrchestrationService orchestrationService;
    private final ObjectMapper objectMapper;
    private final AgentTaskProperties properties;
    private final ToolRuntimeService toolRuntimeService;
    private final AgentRuntime agentRuntime;
    private final AgentTaskCancellationRegistry cancellationRegistry;
    private final AgentLearningService learningService;
    private final TaskConfirmRepository taskConfirmRepository;
    private final InterpretationPlanStore interpretationPlanStore;

    @Autowired(required = false)
    private SkillCatalogService skillCatalogService;

    @Autowired(required = false)
    private UiArtifactService uiArtifactService;

    @Autowired(required = false)
    private AgentTaskQueueCoordinator queueCoordinator;

    @Autowired(required = false)
    private AgentStageReviewService stageReviews;

    @Qualifier("agentTaskExecutor")
    private final ThreadPoolTaskExecutor taskExecutor;

    private final Map<String, AtomicInteger> tenantWorkerCounts = new ConcurrentHashMap<>();
    private final AtomicInteger databaseWorkersInFlight = new AtomicInteger();
    private final Map<String, Thread> runningTaskThreads = new ConcurrentHashMap<>();
    private final ThreadLocal<AgentTaskQueueCoordinator.ClaimedTask> activeDatabaseClaim = new ThreadLocal<>();
    private final ThreadLocal<java.util.concurrent.atomic.AtomicBoolean> revokedDatabaseClaim = new ThreadLocal<>();
    /**
     * Database queue polling starts before {@code ApplicationReadyEvent}. Keep durable tasks
     * unclaimed until MCP tools and the published Agent catalog have finished bootstrapping;
     * otherwise a recovered task can be planned against a transiently empty tool registry.
     */
    private volatile boolean persistentTaskDispatchReady;
    private volatile boolean stopping;
    private static final String DATABASE_WORKER_ID = "agent-worker-" + UUID.randomUUID();
    private static final ScheduledExecutorService DATABASE_HEARTBEATS = Executors.newScheduledThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "agent-database-queue-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Performs the submit operation.
     *
     * @param request the request value
     * @return the operation result
     */
    public AgentTaskResponse submit(AgentTaskSubmitRequest request) {
        return submit(request, null);
    }

    private AgentTaskResponse submit(AgentTaskSubmitRequest request,
                                     AgentExecutionIdentity retryIdentity) {
        validate(request);
        com.chatchat.common.runtime.coding.VisualReportMode.read(request.getToolInput());
        com.chatchat.common.runtime.coding.CodingReasoning.requested(request.getToolInput());
        AgentTaskSubmitRequest normalized = normalize(request);
        if (normalized.getResumeTaskId() != null && !normalized.getResumeTaskId().isBlank()) {
            return confirm(normalized.getTenantId(), normalized.getResumeTaskId(), normalized);
        }
        String idempotencyKey = normalized.getIdempotencyKey();
        if (idempotencyKey != null) {
            Optional<AgentTaskLatestEntity> existing = latestRepository
                .findByTenantIdAndIdempotencyKey(normalized.getTenantId(), idempotencyKey);
            if (existing.isPresent()) {
                assertSameIdempotentRequest(existing.get(), normalized);
                return AgentTaskResponse.from(existing.get());
            }
        }
        String taskId = idempotencyKey == null
            ? UUID.randomUUID().toString()
            : idempotentTaskId(normalized.getTenantId(), idempotencyKey);
        AgentExecutionIdentity identity = retryIdentity == null
            ? AgentExecutionIdentity.initial(taskId) : retryIdentity;
        snapshotUserDefinedWorkflow(normalized, taskId);
        AgentTaskLatestEntity latest = new AgentTaskLatestEntity();
        latest.setTaskId(taskId);
        applyExecutionIdentity(latest, identity);
        latest.setTenantId(normalized.getTenantId());
        latest.setIdempotencyKey(idempotencyKey);
        latest.setUserId(normalized.getUserId());
        latest.setAgentId(normalized.getAgentId());
        latest.setSessionId(normalized.getSessionId());
        // A task must not become visible to database workers until its durable
        // request snapshot and QUESTION event are both ready.
        latest.setStatus("SUBMITTING");
        latest.setQuestion(normalized.getQuery());
        latest.setRequestPayloadJson(writePayload(new AgentTaskPayload(normalized)));
        latest.setCreateTime(Instant.now());
        latest.setUpdateTime(Instant.now());
        latest.setAvailableAt(Instant.now());
        latest.setAttemptCount(0);
        latest.setMaxAttempts(Math.max(1, properties.getTaskMaxAttempts()));
        applyWorkerRequirements(latest, normalized);
        if (modelBillingRole != null) {
            modelBillingRole.freezeBillingRole(new com.chatchat.common.kernel.KernelDataScope(latest.getTenantId(),
                latest.getUserId(), null, latest.getSessionId(), identity.attemptId(), null, Map.of()));
        }
        try {
            latest = saveTask(latest);
        } catch (DataIntegrityViolationException duplicate) {
            AgentTaskLatestEntity existing = latestRepository
                .findByTenantIdAndIdempotencyKey(normalized.getTenantId(), idempotencyKey)
                .orElseThrow(() -> duplicate);
            assertSameIdempotentRequest(existing, normalized);
            return AgentTaskResponse.from(existing);
        }

        AgentTaskLatestEntity queued = queueQuestion(latest, normalized);
        return AgentTaskResponse.from(queued);
    }

    /** Freezes the user-defined MCP workflow against the task id before the task is persisted. */
    private void snapshotUserDefinedWorkflow(AgentTaskSubmitRequest request, String taskId) {
        if (request == null || skillCatalogService == null) {
            return;
        }
        String skillId = firstText(request.getSkillId(), request.getAgentId());
        SkillDefinition skill = skillCatalogService.resolve(skillId);
        if (skill == null || skill.workflowConfig() == null || skill.workflowConfig().isEmpty()) {
            return;
        }
        Object configured = skill.workflowConfig().get("mcpWorkflow");
        Object workflow = configured == null ? skill.workflowConfig() : configured;
        if (!(workflow instanceof Map<?, ?>) && !(workflow instanceof List<?>)) {
            return;
        }
        if (!containsExecutableWorkflow(workflow)) {
            return;
        }
        Map<String, Object> toolInput = new LinkedHashMap<>(
            request.getToolInput() == null ? Map.of() : request.getToolInput());
        toolInput.put("__taskWorkflowDefinition", objectMapper.convertValue(workflow, Object.class));
        toolInput.put("__taskWorkflowTaskId", taskId);
        toolInput.put("__taskWorkflowSource", "user_defined_mcp_workflow");
        request.setToolInput(toolInput);
    }

    private boolean containsExecutableWorkflow(Object workflow) {
        if (workflow instanceof List<?> steps) {
            return steps.stream().anyMatch(Map.class::isInstance);
        }
        if (!(workflow instanceof Map<?, ?> map)) {
            return false;
        }
        Object steps = map.get("steps");
        if (steps instanceof List<?> list && list.stream().anyMatch(Map.class::isInstance)) {
            return true;
        }
        Object nested = map.get("mcpWorkflow");
        return nested != workflow && containsExecutableWorkflow(nested);
    }

    public Optional<String> finalAnswer(String tenantId, String taskId) {
        return finalNotificationContent(tenantId, taskId).map(AgentNotificationContent::answer).filter(answer -> !answer.isBlank());
    }

    public boolean publishedAgentReportEnabled(String tenantId, String taskId) {
        String payload = getTaskForTenant(tenantId, taskId).getRequestPayloadJson();
        if (payload == null || payload.isBlank()) return false;
        try {
            JsonNode request = objectMapper.readTree(payload).path("request");
            return "AGENT_API".equals(request.path("requestSource").asText())
                && "visual".equals(request.path("toolInput").path("reportMode").asText());
        } catch (JsonProcessingException invalid) {
            return false;
        }
    }

    public Optional<AgentNotificationContent> finalNotificationContent(String tenantId, String taskId) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        List<AgentEvent> events = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE);
        for (int index = events.size() - 1; index >= 0; index--) {
            AgentEvent event = events.get(index);
            String type = event == null ? "" : firstText(event.getType(), "");
            if (!"COMPLETE".equalsIgnoreCase(type)
                && !"ANSWER".equalsIgnoreCase(type)
                && !"RESULT".equalsIgnoreCase(type)) {
                continue;
            }
            AgentNotificationContent content = extractNotificationContent(event);
            if (content != null && content.reportArchive() != null
                    && !Objects.equals(task.getExecutionAttemptId(), event.getAttemptId())) continue;
            if (content != null && (!content.answer().isBlank() || content.reportArchive() != null)) {
                return Optional.of(content);
            }
        }
        AgentNotificationContent persistedContent = extractNotificationContent(
            task.getFinalNotificationJson(), task.getTenantId(), task.getTaskId());
        if (persistedContent != null) {
            return Optional.of(persistedContent);
        }
        return Optional.ofNullable(task.getAnswerSummary())
            .filter(answer -> !answer.isBlank())
            .map(answer -> new AgentNotificationContent(answer, List.of()));
    }

    private AgentNotificationContent extractNotificationContent(AgentEvent event) {
        if (event == null || event.getPayload() == null || event.getPayload().isBlank()) {
            return null;
        }
        return extractNotificationContent(event.getPayload(), event.getTenantId(), event.getTaskId());
    }

    private AgentNotificationContent extractNotificationContent(String payload,
                                                                String tenantId,
                                                                String taskId) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            String answer = firstTextValue(
                root.path("uiResponse").path("answer").asText(null),
                root.path("executionResult").path("uiResponse").path("answer").asText(null),
                root.path("answer").asText(null)
            );
            List<Map<String, Object>> references = new ArrayList<>();
            addReferenceMaps(references, root.path("citations"));
            addReferenceMaps(references, root.path("uiResponse").path("citations"));
            addReferenceMaps(references, root.path("executionResult").path("citations"));
            addReferenceMaps(references, root.path("executionResult").path("uiResponse").path("citations"));
            addReferenceMaps(references, root.path("executionResult").path("sources"));
            addReferenceMaps(references, root.path("references"));
            String artifactId = firstTextValue(
                root.path("uiArtifact").path("artifactId").asText(null),
                root.path("uiResponse").path("uiArtifact").path("artifactId").asText(null),
                root.path("executionResult").path("uiResponse")
                    .path("uiArtifact").path("artifactId").asText(null)
            );
            if (uiArtifactService != null && artifactId != null && !artifactId.isBlank()) {
                answer = uiArtifactService.resource(tenantId, artifactId, "answer")
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .filter(value -> !value.isBlank())
                    .orElse(answer);
                if (references.isEmpty()) {
                    uiArtifactService.resource(tenantId, artifactId, "citations")
                        .ifPresent(value -> addReferenceMaps(references, value));
                }
            }
            JsonNode visual = root.path("uiResponse").path("visualReport");
            if (!visual.isObject()) visual = root.path("executionResult").path("uiResponse").path("visualReport");
            if (!visual.isObject()) visual = root.path("visualReport");
            JsonNode html = visual.path("htmlReport");
            if (!html.isObject()) html = root.path("reportArchive");
            if (!html.isObject() && uiArtifactService != null && artifactId != null && !artifactId.isBlank()) {
                html = uiArtifactService.resource(tenantId, artifactId, "visual-report")
                    .map(resource -> objectMapper.valueToTree(resource).path("htmlReport"))
                    .orElse(html);
            }
            AgentReportArchive archive = "runtime_html_report.v1".equals(html.path("schemaVersion").asText())
                && html.path("entryFileId").isTextual() && html.path("taskId").isTextual() && html.path("runId").isTextual()
                ? new AgentReportArchive(html.get("entryFileId").asText(), html.get("taskId").asText(),
                    html.get("runId").asText(), html.path("entryPath").asText(null))
                : null;
            return answer == null && archive == null ? null : new AgentNotificationContent(answer, references, archive);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to read final notification content: taskId={} error={}", taskId, ex.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void addReferenceMaps(List<Map<String, Object>> target, JsonNode node) {
        if (node == null || !node.isArray()) {
            return;
        }
        for (JsonNode item : node) {
            if (item != null && item.isObject()) {
                target.add(new LinkedHashMap<>(objectMapper.convertValue(item, Map.class)));
            }
        }
    }

    private void addReferenceMaps(List<Map<String, Object>> target, Object value) {
        if (!(value instanceof Collection<?> items)) {
            return;
        }
        for (Object item : items) {
            Map<String, Object> reference = asStringMap(item);
            if (!reference.isEmpty()) {
                target.add(new LinkedHashMap<>(reference));
            }
        }
    }

    public record AgentReportArchive(String fileId, String taskId, String runId, String entryPath) {}

    public record AgentNotificationContent(String answer, List<Map<String, Object>> references, AgentReportArchive reportArchive) {
        public AgentNotificationContent(String answer, List<Map<String, Object>> references) {
            this(answer, references, null);
        }
        public AgentNotificationContent {
            answer = answer == null ? "" : answer;
            references = references == null ? List.of() : List.copyOf(references);
        }
    }

    /**
     * Returns the get.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return the get
     */
    public Optional<AgentTaskResponse> get(String tenantId, String taskId) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        List<AgentEvent> events = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), 100_000);
        long lastEventSequence = events.stream()
            .map(AgentEvent::getSequence)
            .filter(Objects::nonNull)
            .max(Long::compareTo)
            .orElse(0L);
        List<AgentEvent> attemptEvents = task.getParentAttemptId() == null ? events
            : events.stream().filter(event -> belongsToAttempt(event, task)).toList();
        Instant finishedAt = attemptEvents.stream()
            .filter(this::isTerminalSnapshotEvent)
            .map(AgentEvent::getCreateTime)
            .filter(timestamp -> timestamp > 0)
            .max(Long::compareTo)
            .map(Instant::ofEpochMilli)
            .orElse(task.getUpdateTime());
        return Optional.of(AgentTaskResponse.from(task, lastEventSequence, finishedAt)
            .withDatasets(datasetSnapshot(attemptEvents)));
    }

    private List<Map<String, Object>> datasetSnapshot(List<AgentEvent> events) {
        if (events == null) return List.of();
        for (int index = events.size() - 1; index >= 0; index--) {
            String payload = events.get(index).getPayload();
            if (payload == null || payload.isBlank()) continue;
            try {
                com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(payload);
                com.fasterxml.jackson.databind.JsonNode datasets = root.path("payload").path("datasets");
                if (!datasets.isArray()) datasets = root.path("datasets");
                if (!datasets.isArray()) continue;
                return objectMapper.convertValue(datasets,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // A malformed observational event must not make the authoritative task snapshot unavailable.
            }
        }
        return List.of();
    }

    private boolean isTerminalSnapshotEvent(AgentEvent event) {
        if (event == null) return false;
        String type = normalizeStatus(event.getType());
        if (List.of("ANSWER", "RESULT", "ERROR", "COMPLETE", "RUNTIME_FAILED", "RUNTIME_CANCELLED")
            .contains(type)) return true;
        try {
            return AgentExecutionState.fromWire(event.getStatus()).terminal();
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * Lists the list.
     *
     * @param tenantId the tenant id value
     * @param sessionId the session id value
     * @param page the page value
     * @param pageSize the page size value
     * @return the list list
     */
    public List<AgentTaskResponse> list(String tenantId, String sessionId, int page, int pageSize) {
        String normalizedTenant = requireTenant(tenantId);
        int normalizedPage = Math.max(0, page - 1);
        int normalizedSize = Math.max(1, Math.min(100, pageSize));
        PageRequest pageable = PageRequest.of(normalizedPage, normalizedSize);
        if (sessionId != null && !sessionId.isBlank()) {
            return latestRepository.findByTenantIdAndSessionIdOrderByCreateTimeDesc(normalizedTenant, sessionId.trim(), pageable)
                .stream().map(AgentTaskResponse::from).toList();
        }
        return latestRepository.findByTenantIdOrderByCreateTimeDesc(normalizedTenant, pageable).stream()
            .map(AgentTaskResponse::from)
            .toList();
    }

    public AgentTaskPage listPage(String tenantId, String keyword, String status, int page, int pageSize) {
        String normalizedTenant = requireTenant(tenantId);
        int normalizedPage = Math.max(1, page);
        int normalizedSize = Math.max(1, Math.min(100, pageSize));
        Page<AgentTaskLatestEntity> result = latestRepository.searchPage(
            normalizedTenant,
            keyword == null ? "" : keyword.trim(),
            status == null ? "" : status.trim(),
            PageRequest.of(normalizedPage - 1, normalizedSize)
        );
        return new AgentTaskPage(
            result.getContent().stream().map(AgentTaskResponse::from).toList(),
            result.getTotalElements(),
            normalizedPage,
            normalizedSize,
            result.getTotalPages()
        );
    }

    public AgentTaskPage listOwned(String tenantId, java.util.Set<String> owners, String sessionId,
                                   String keyword, String status, int page, int pageSize) {
        int size = Math.max(1, Math.min(100, pageSize));
        int number = Math.max(1, page);
        Page<AgentTaskLatestEntity> result = latestRepository.searchOwned(requireTenant(tenantId), owners,
            sessionId == null ? "" : sessionId.trim(), keyword == null ? "" : keyword.trim(),
            status == null ? "" : status.trim(), PageRequest.of(number - 1, size));
        return new AgentTaskPage(result.stream().map(AgentTaskResponse::from).toList(),
            result.getTotalElements(), number, size, result.getTotalPages());
    }

    public record AgentTaskPage(
        List<AgentTaskResponse> items,
        long total,
        int page,
        int pageSize,
        int totalPages
    ) {
    }

    /**
     * Lists the events.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param limit the limit value
     * @return the events list
     */
    public List<AgentEvent> listEvents(String tenantId, String taskId, int limit) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        int normalizedLimit = limit <= 0 ? properties.getListLimit() : Math.min(limit, 500);
        return eventStore.listByTask(task.getTenantId(), task.getSessionId(), taskId, normalizedLimit);
    }

    /** Lists an incremental page of events after the supplied sequence cursor. */
    public List<AgentEvent> listEventsAfter(String tenantId, String taskId, long afterSequence, int limit) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        int normalizedLimit = limit <= 0 ? properties.getListLimit() : Math.min(limit, 500);
        return eventStore.listByTaskAfter(
            task.getTenantId(), task.getSessionId(), taskId, Math.max(0L, afterSequence), normalizedLimit);
    }

    /**
     * Performs the summarize runtime operation.
     *
     * @param tenantId the tenant id value
     * @param latestLimit the latest limit value
     * @return the operation result
     */
    public AgentRuntimeSummary summarizeRuntime(String tenantId, int latestLimit) {
        String normalizedTenant = requireTenant(tenantId);
        Map<String, Long> statusCounts = new LinkedHashMap<>();
        List<AgentTaskLatestRepository.StatusCount> statusRows = latestRepository.countByTenantIdGroupByStatus(normalizedTenant);
        statusRows.forEach(row -> statusCounts.put(normalizeStatus(row.getStatus()), row.getTotal()));

        long totalTasks = sum(statusCounts.values());
        long pendingTasks = statusCounts.getOrDefault("PENDING", 0L);
        long waitToolTasks = statusCounts.getOrDefault("WAIT_TOOL", 0L);
        long waitModelTasks = statusCounts.getOrDefault("WAIT_MODEL", 0L);
        long waitConfirmationTasks = statusCounts.getOrDefault("WAIT_CONFIRMATION", 0L)
            + statusCounts.getOrDefault("WAITING_CONFIRM", 0L);
        long runningTasks = statusCounts.getOrDefault("RUNNING", 0L);
        long waitingTasks = waitToolTasks + waitModelTasks;
        long successTasks = statusCounts.getOrDefault("SUCCESS", 0L);
        long failedTasks = statusCounts.getOrDefault("FAILED", 0L);
        long cancelledTasks = statusCounts.getOrDefault("CANCELLED", 0L);
        long activeTasks = pendingTasks + runningTasks + waitingTasks + waitConfirmationTasks;
        long queueDepth = pendingTasks + waitToolTasks;
        long tenantCount = totalTasks > 0 ? 1 : 0;
        long activeWorkerCount = tenantWorkerCounts.values().stream().mapToLong(AtomicInteger::get).sum();
        int normalizedLimit = Math.max(1, Math.min(latestLimit <= 0 ? 10 : latestLimit, 50));

        List<AgentRuntimeSummary.StatusMetric> statuses = statusCounts.entrySet().stream()
            .map(entry -> new AgentRuntimeSummary.StatusMetric(entry.getKey(), entry.getValue()))
            .toList();
        List<AgentRuntimeSummary.TenantMetric> tenants = List.of(new AgentRuntimeSummary.TenantMetric(normalizedTenant, totalTasks));

        return new AgentRuntimeSummary(
            "Agent Runtime",
            normalizedTenant,
            totalTasks,
            activeTasks,
            pendingTasks,
            waitingTasks,
            successTasks,
            failedTasks,
            cancelledTasks,
            tenantCount,
            activeWorkerCount,
            queueDepth,
            toolRuntimeService.snapshot(),
            statuses,
            tenants,
            list(normalizedTenant, null, 1, normalizedLimit)
        );
    }

    /**
     * Summarizes product-discovery feedback and adoption signals.
     *
     * @param tenantId the tenant id value
     * @param lowScoreLimit the low score task limit value
     * @return the operation result
     */
    public AgentEffectAnalytics summarizeEffectAnalytics(String tenantId, int lowScoreLimit) {
        String normalizedTenant = requireTenant(tenantId);
        AgentTaskLatestRepository.DiscoveryAggregate aggregate =
            latestRepository.summarizeDiscoveryByTenant(normalizedTenant);
        long totalTasks = longValue(aggregate == null ? null : aggregate.getTotalTasks());
        long successTasks = longValue(aggregate == null ? null : aggregate.getSuccessTasks());
        long failedTasks = longValue(aggregate == null ? null : aggregate.getFailedTasks());
        long cancelledTasks = longValue(aggregate == null ? null : aggregate.getCancelledTasks());
        long feedbackTasks = longValue(aggregate == null ? null : aggregate.getFeedbackTasks());
        long usefulTasks = longValue(aggregate == null ? null : aggregate.getUsefulTasks());
        long adoptedTasks = longValue(aggregate == null ? null : aggregate.getAdoptedTasks());
        long resolvedTasks = longValue(aggregate == null ? null : aggregate.getResolvedTasks());
        int normalizedLimit = Math.max(1, Math.min(lowScoreLimit <= 0 ? 10 : lowScoreLimit, 50));

        List<AgentEffectAnalytics.AgentMetric> agents = latestRepository
            .summarizeDiscoveryByAgent(normalizedTenant, PageRequest.of(0, 12))
            .stream()
            .map(this::toAgentMetric)
            .toList();
        List<AgentEffectAnalytics.ReasonMetric> reasonMetrics = latestRepository
            .countFeedbackReasonsByTenant(normalizedTenant)
            .stream()
            .map(row -> new AgentEffectAnalytics.ReasonMetric(
                row.getReasonCategory(),
                feedbackReasonLabel(row.getReasonCategory()),
                row.getTotal(),
                percentage(row.getTotal(), feedbackTasks)
            ))
            .toList();
        List<AgentTaskResponse> lowScoreTasks = latestRepository
            .findLowScoreFeedbackTasks(normalizedTenant, PageRequest.of(0, normalizedLimit))
            .stream()
            .map(AgentTaskResponse::from)
            .toList();

        return new AgentEffectAnalytics(
            normalizedTenant,
            totalTasks,
            successTasks,
            failedTasks,
            cancelledTasks,
            feedbackTasks,
            usefulTasks,
            adoptedTasks,
            resolvedTasks,
            percentage(usefulTasks, feedbackTasks),
            percentage(adoptedTasks, feedbackTasks),
            percentage(resolvedTasks, feedbackTasks),
            percentage(failedTasks, totalTasks),
            reasonMetrics,
            agents,
            lowScoreTasks
        );
    }

    /**
     * Performs the poll result operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param timeoutMs the timeout ms value
     * @return the operation result
     */
    public Optional<AgentEvent> pollResult(String tenantId, String taskId, long timeoutMs) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        try {
            long normalizedTimeout = Math.max(0, Math.min(timeoutMs, 5000));
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(normalizedTimeout);
            do {
                long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
                AgentEvent event = eventBus.pollResult(
                    taskId, TimeUnit.NANOSECONDS.toMillis(remainingNanos), TimeUnit.MILLISECONDS);
                if (event == null) {
                    break;
                }
                if (isResultEvent(event) && belongsToAttempt(event, latestRepository.findById(taskId).orElse(task))) {
                    return Optional.of(event);
                }
            } while (System.nanoTime() < deadlineNanos);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        AgentTaskLatestEntity latestTask = latestRepository.findById(taskId).orElse(task);
        String latestStatus = normalizeStatus(latestTask.getStatus());
        if (!TERMINAL_STATUSES.contains(latestStatus)) {
            if ("WAIT_CONFIRMATION".equals(latestStatus) || "WAITING_CONFIRM".equals(latestStatus)) {
                return eventStore.listByTask(latestTask.getTenantId(), latestTask.getSessionId(), taskId, properties.getListLimit()).stream()
                    .filter(event -> belongsToAttempt(event, latestTask))
                    .filter(event -> "NEEDS_CONFIRMATION".equalsIgnoreCase(event.getType())
                        || "WAIT_CONFIRMATION".equalsIgnoreCase(event.getStatus()))
                    .reduce((previous, current) -> current);
            }
            return Optional.empty();
        }
        List<AgentEvent> events = eventStore.listByTask(latestTask.getTenantId(), latestTask.getSessionId(), taskId,
            properties.getListLimit()).stream().filter(event -> belongsToAttempt(event, latestTask)).toList();
        Optional<AgentEvent> resultEvent = events.stream()
            .filter(event -> "ANSWER".equalsIgnoreCase(event.getType())
                || "RESULT".equalsIgnoreCase(event.getType())
                || "ERROR".equalsIgnoreCase(event.getType()))
            .reduce((previous, current) -> current);
        if (resultEvent.isPresent()) {
            return resultEvent;
        }
        return events.stream()
            .filter(event -> "COMPLETE".equalsIgnoreCase(event.getType())
                || ("STATUS".equalsIgnoreCase(event.getType()) && TERMINAL_STATUSES.contains(normalizeStatus(event.getStatus()))))
            .reduce((previous, current) -> current);
    }

    private boolean belongsToAttempt(AgentEvent event, AgentTaskLatestEntity task) {
        return event.getAttemptId() == null ? task.getParentAttemptId() == null
            : Objects.equals(event.getAttemptId(), task.getExecutionAttemptId());
    }

    private boolean isResultEvent(AgentEvent event) {
        if (event == null || event.getType() == null) {
            return false;
        }
        return "ANSWER".equalsIgnoreCase(event.getType())
            || "RESULT".equalsIgnoreCase(event.getType())
            || "ERROR".equalsIgnoreCase(event.getType())
            || "NEEDS_CONFIRMATION".equalsIgnoreCase(event.getType());
    }

    /**
     * Returns whether cancel.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return whether the condition is satisfied
     */
    public AgentTaskResponse cancel(String tenantId, String taskId) {
        return stopTask(tenantId, taskId, "CANCELLED", "Task cancelled by tenant request", "Agent task cancelled");
    }

    public AgentTaskResponse kill(String tenantId, String taskId) {
        return stopTask(tenantId, taskId, "KILLED", "Task killed by runtime request", "Agent task killed");
    }

    public AgentTaskResponse reject(String tenantId, String taskId, String userId) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        markLatestConfirmation(task.getTaskId(), "REJECTED", userId);
        return stopTask(tenantId, taskId, "REJECTED", "MCP confirmation rejected", "Agent task rejected");
    }

    public AgentTaskResponse confirm(String tenantId, String taskId, AgentTaskSubmitRequest request) {
        String normalizedTaskId = requireText(taskId, "Task ID cannot be empty");
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, normalizedTaskId);
        Optional<TaskConfirmEntity> latestConfirmation = taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(normalizedTaskId);
        if (latestConfirmation.isPresent()
            && "CONFIRMED".equals(normalizeStatus(latestConfirmation.get().getStatus()))
            && ACTIVE_STATUSES.contains(normalizeStatus(task.getStatus()))) {
            return AgentTaskResponse.from(task);
        }
        validateConfirmationBeforeResume(normalizedTaskId, request == null ? null : request.getUserId());
        if (request == null) {
            request = new AgentTaskSubmitRequest();
        }
        request.setTenantId(task.getTenantId());
        request.setResumeTaskId(normalizedTaskId);
        request.setUserId(firstText(request.getUserId(), task.getUserId()));
        request.setAgentId(firstText(request.getAgentId(), task.getAgentId()));
        request.setSessionId(firstText(request.getSessionId(), task.getSessionId()));
        request.setQuery(firstText(request.getQuery(), task.getQuestion()));
        AgentEvent confirmationEvent = AgentEvent.builder()
            .taskId(task.getTaskId())
            .runId(task.getExecutionAttemptId())
            .executionId(task.getExecutionId())
            .attemptId(task.getExecutionAttemptId())
            .eventScope("TASK")
            .tenantId(task.getTenantId())
            .userId(request.getUserId())
            .agentId(request.getAgentId())
            .sessionId(task.getSessionId())
            .type("CONFIRMATION")
            .status("PENDING")
            .payload(writePayload(request))
            .build();
        confirmationEvent.setSequence(nextSequence(task));
        eventStore.save(confirmationEvent);
        eventBus.publishConfirmation(confirmationEvent);
        return AgentTaskResponse.from(task);
    }

    /**
     * Consumes one persisted confirmation command and resumes the task through the normal question queue.
     *
     * @param confirmationEvent persisted confirmation command
     * @return current task state
     */
    public AgentTaskResponse consumeConfirmationEvent(AgentEvent confirmationEvent) {
        if (confirmationEvent == null || !"CONFIRMATION".equalsIgnoreCase(confirmationEvent.getType())) {
            throw new IllegalArgumentException("Only CONFIRMATION events can resume a waiting task");
        }
        AgentTaskLatestEntity task = getTaskForTenant(
            confirmationEvent.getTenantId(), requireText(confirmationEvent.getTaskId(), "Task ID cannot be empty"));
        String currentStatus = normalizeStatus(task.getStatus());
        Optional<TaskConfirmEntity> latestConfirmation =
            taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(task.getTaskId());
        if (!"WAIT_CONFIRMATION".equals(currentStatus) && !"WAITING_CONFIRM".equals(currentStatus)) {
            if (latestConfirmation
                .map(TaskConfirmEntity::getStatus)
                .map(this::normalizeStatus)
                .filter("CONFIRMED"::equals)
                .isPresent()) {
                return AgentTaskResponse.from(task);
            }
            throw new IllegalStateException("Confirmation event cannot resume task in status: " + currentStatus);
        }
        AgentTaskSubmitRequest request;
        try {
            request = objectMapper.readValue(confirmationEvent.getPayload(), AgentTaskSubmitRequest.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize confirmation event payload", ex);
        }
        validateConfirmationBeforeResume(task.getTaskId(), request.getUserId());
        return resumeWaitingTask(task.getTenantId(), task.getTaskId(), request);
    }

    @Transactional
    public int cancelExpiredConfirmations() {
        List<TaskConfirmEntity> expiredConfirmations = taskConfirmRepository
            .findByStatusAndExpiredAtBeforeOrderByExpiredAtAsc("WAITING_CONFIRM", Instant.now())
            .stream()
            .limit(properties.getRecoveryBatchSize())
            .toList();
        int cancelled = 0;
        for (TaskConfirmEntity confirmation : expiredConfirmations) {
            Optional<AgentTaskLatestEntity> task = latestRepository.findById(confirmation.getTaskId());
            if (task.isEmpty()) {
                markConfirmation(confirmation, "TIMEOUT_CANCELLED", null);
                continue;
            }
            String currentStatus = normalizeStatus(task.get().getStatus());
            if (!"WAIT_CONFIRMATION".equals(currentStatus) && !"WAITING_CONFIRM".equals(currentStatus)) {
                markConfirmation(confirmation, terminalConfirmStatus(currentStatus), null);
                continue;
            }
            markConfirmation(confirmation, "TIMEOUT_CANCELLED", null);
            stopTask(task.get(), "TIMEOUT_CANCELLED", "MCP confirmation timed out", "Agent task timed out waiting for confirmation");
            cancelled++;
        }
        return cancelled;
    }

    /**
     * Performs the retry operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return the operation result
     */
    public AgentTaskResponse retry(String tenantId, String taskId) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        String currentStatus = normalizeStatus(task.getStatus());
        if (!List.of("FAILED", "CANCELLED", "DLQ", "TIME_BUDGET_EXHAUSTED",
            "MODEL_BUDGET_EXHAUSTED", "TIMEOUT_CANCELLED", "KILLED").contains(currentStatus)) {
            throw new IllegalArgumentException("Only failed or cancelled tasks can be retried");
        }
        AgentTaskPayload payload = loadQuestionPayload(task);
        AgentTaskSubmitRequest retryRequest = payload.toSubmitRequest();
        retryRequest.setTenantId(task.getTenantId());
        retryRequest.setUserId(task.getUserId());
        retryRequest.setAgentId(task.getAgentId());
        retryRequest.setSessionId(task.getSessionId());
        retryRequest.setQuery(task.getQuestion());
        // A retry is a new attempt and must not resolve to the original idempotent submission.
        retryRequest.setIdempotencyKey(null);
        AgentExecutionIdentity nextIdentity = AgentExecutionIdentity.from(task).retry();
        // A retry creates a new attempt; the predecessor's terminal outcome is immutable.
        saveStatusEvent(task, currentStatus, Map.of(
            "message", "Task retried and superseded",
            "executionId", nextIdentity.executionId(),
            "supersededByAttemptId", nextIdentity.attemptId(),
            "retryReason", firstText(task.getErrorMessage(), "manual_retry")
        ));
        return submit(retryRequest, nextIdentity);
    }

    /**
     * Records user feedback for one completed Agent task.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param request the feedback request value
     * @return the updated task
     */
    @Transactional
    public AgentTaskResponse recordFeedback(String tenantId, String taskId, AgentTaskFeedbackRequest request) {
        AgentTaskResponse response = persistFeedback(tenantId, taskId, request);
        recordFeedbackExperience(tenantId, taskId, request);
        return response;
    }

    @Transactional
    public AgentTaskResponse persistFeedback(String tenantId, String taskId, AgentTaskFeedbackRequest request) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId);
        String currentStatus = normalizeStatus(task.getStatus());
        if (!TERMINAL_STATUSES.contains(currentStatus)) {
            throw new IllegalArgumentException("Only completed tasks can receive feedback");
        }
        if (request == null || (request.getUseful() == null
            && request.getAdopted() == null
            && request.getResolved() == null
            && (request.getComment() == null || request.getComment().isBlank())
            && (request.getReasonCategory() == null || request.getReasonCategory().isBlank()))) {
            throw new IllegalArgumentException("Feedback cannot be empty");
        }

        task.setFeedbackUseful(request.getUseful());
        task.setFeedbackAdopted(request.getAdopted());
        task.setFeedbackResolved(request.getResolved());
        task.setFeedbackComment(truncate(request.getComment(), 1000));
        task.setFeedbackReasonCategory(normalizeFeedbackReason(request.getReasonCategory()));
        task.setFeedbackTime(Instant.now());
        AgentTaskLatestEntity saved = latestRepository.save(task);
        saveFeedbackEvent(saved, firstText(request.getUserId(), saved.getUserId()));
        return AgentTaskResponse.from(saved);
    }

    @Transactional
    public void recordFeedbackExperience(String tenantId, String taskId, AgentTaskFeedbackRequest request) {
        AgentTaskLatestEntity saved = getTaskForTenant(tenantId, taskId);
        try {
            learningService.recordExperience(saved, request);
        } catch (Exception ex) {
            log.warn("Failed to record Agent experience for taskId={}: {}", saved.getTaskId(), ex.getMessage());
        }
    }

    /**
     * Performs the resume waiting task operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param request the request value
     * @return the operation result
     */
    private AgentTaskResponse resumeWaitingTask(String tenantId, String taskId, AgentTaskSubmitRequest request) {
        AgentTaskLatestEntity task = getTaskForTenant(tenantId, taskId.trim());
        String currentStatus = normalizeStatus(task.getStatus());
        if (!"WAIT_CONFIRMATION".equals(currentStatus) && !"WAITING_CONFIRM".equals(currentStatus)) {
            throw new IllegalArgumentException("Only WAIT_CONFIRMATION tasks can be resumed");
        }
        validateConfirmationBeforeResume(task.getTaskId(), request.getUserId());
        request.setTenantId(task.getTenantId());
        request.setSessionId(task.getSessionId());
        request.setResumeTaskId(task.getTaskId());
        if (request.getUserId() == null || request.getUserId().isBlank()) {
            request.setUserId(task.getUserId());
        }
        if (request.getAgentId() == null || request.getAgentId().isBlank()) {
            request.setAgentId(task.getAgentId());
        }
        if (request.getQuery() == null || request.getQuery().isBlank()) {
            request.setQuery(task.getQuestion());
        }
        return resumePersistedConfirmation(task, request);
    }

    private AgentTaskResponse resumePersistedConfirmation(AgentTaskLatestEntity task,
                                                          AgentTaskSubmitRequest confirmationRequest) {
        AgentTaskSubmitRequest resumed = loadQuestionPayload(task).toSubmitRequest();
        Map<String, Object> toolInput = new LinkedHashMap<>(resumed.getToolInput() == null
            ? Map.of()
            : resumed.getToolInput());
        if (confirmationRequest != null && confirmationRequest.getToolInput() != null) {
            Object confirmation = confirmationRequest.getToolInput().get("mcpConfirmation");
            if (confirmation != null) {
                toolInput.put("mcpConfirmation", confirmation);
            }
        }
        Map<String, Object> pending = persistedPendingToolExecution(task);
        if (pending.isEmpty()) {
            throw new IllegalStateException("Pending MCP tool execution is unavailable for confirmation resume: " + task.getTaskId());
        }
        toolInput.put("mcpPendingToolExecution", pending);
        resumed.setToolInput(toolInput);
        resumed.setTenantId(task.getTenantId());
        resumed.setSessionId(task.getSessionId());
        resumed.setUserId(firstText(confirmationRequest == null ? null : confirmationRequest.getUserId(), task.getUserId()));
        resumed.setAgentId(firstText(confirmationRequest == null ? null : confirmationRequest.getAgentId(), task.getAgentId()));
        resumed.setQuery(firstText(confirmationRequest == null ? null : confirmationRequest.getQuery(), task.getQuestion()));

        task.setStatus("SUBMITTING");
        task.setErrorMessage(null);
        task.setUpdateTime(Instant.now());
        task = saveTask(task);
        markLatestConfirmation(task.getTaskId(), "CONFIRMED", resumed.getUserId());
        eventBus.clearResults(task.getTaskId());
        saveStatusEvent(task, "PENDING", Map.of("message", "Confirmed MCP execution queued for durable resume"));
        AgentTaskLatestEntity queued = queueQuestion(task, resumed, false);
        return AgentTaskResponse.from(queued);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> persistedPendingToolExecution(AgentTaskLatestEntity task) {
        List<AgentEvent> events = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), properties.getListLimit());
        for (int index = events.size() - 1; index >= 0; index--) {
            AgentEvent event = events.get(index);
            if (event == null || !"TOOL_CALL".equalsIgnoreCase(event.getType()) || event.getPayload() == null) {
                continue;
            }
            try {
                Map<String, Object> payload = objectMapper.readValue(event.getPayload(), Map.class);
                Object runtimeValue = payload.get("runtime");
                if (!(runtimeValue instanceof Map<?, ?> runtime)
                    || !"confirmation_required".equalsIgnoreCase(String.valueOf(runtime.get("outcome")))) {
                    continue;
                }
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("toolName", payload.get("toolName"));
                pending.put("input", payload.get("input") instanceof Map<?, ?> ? payload.get("input") : Map.of());
                Object executionPlan = runtime.get("executionPlan");
                if (executionPlan instanceof Map<?, ?>) {
                    pending.put("executionPlan", executionPlan);
                }
                Object confirmation = runtime.get("confirmation");
                if (confirmation instanceof Map<?, ?>) {
                    pending.put("confirmation", confirmation);
                }
                return pending;
            } catch (JsonProcessingException ex) {
                log.warn("Failed to restore pending MCP confirmation from task event: taskId={}, eventId={}, error={}",
                    task.getTaskId(), event.getEventId(), ex.getMessage());
            }
        }
        return Map.of();
    }

    /**
     * Performs the reconcile latest state from events operation.
     *
     * @return the operation result
     */
    public int reconcileLatestStateFromEvents() {
        List<AgentTaskLatestEntity> tasks = latestRepository.findByStatusInOrderByCreateTimeAsc(RECOVERABLE_STATUSES);
        if (tasks.isEmpty()) {
            return 0;
        }
        int repaired = 0;
        for (AgentTaskLatestEntity task : tasks.stream().limit(properties.getRecoveryBatchSize()).toList()) {
            if (reconcileLatestTaskState(task)) {
                repaired++;
            }
        }
        return repaired;
    }

    /**
     * Performs the recover active tasks operation.
     *
     * @return the operation result
     */
    public int recoverActiveTasks() {
        if (databaseQueueEnabled()) {
            int recovered = queueCoordinator.recoverExpiredClaims()
                + queueCoordinator.recoverOrphanedActiveTasks();
            dispatchPersistentTasks();
            return recovered;
        }
        List<AgentTaskLatestEntity> tasks = latestRepository.findByStatusInOrderByCreateTimeAsc(ACTIVE_STATUSES);
        if (tasks.isEmpty()) {
            return 0;
        }
        int recovered = 0;
        for (AgentTaskLatestEntity task : tasks.stream().limit(properties.getRecoveryBatchSize()).toList()) {
            // A worker with the database dispatcher disabled must not recover
            // tasks owned by the API's durable queue during its own startup.
            String requiredVersion = task.getRequiredWorkerVersion();
            if (task.getClaimToken() != null || (requiredVersion != null && !requiredVersion.isBlank()
                && !requiredVersion.startsWith("in-process-"))) continue;
            String status = normalizeStatus(task.getStatus());
            if ("WAIT_CONFIRMATION".equals(status) || "WAITING_CONFIRM".equals(status)) {
                pendingConfirmationCommand(task).ifPresent(eventBus::publishConfirmation);
                continue;
            }
            AgentEvent questionEvent;
            try {
                questionEvent = loadQuestionEvent(task);
                readPayload(questionEvent);
            } catch (IllegalStateException ex) {
                failUnrecoverableTask(task, ex);
                continue;
            }
            updateLatest(task.getTaskId(), "PENDING", null, null);
            saveStatusEvent(task, "PENDING", Map.of("message", "Task recovered after runtime restart"));
            eventBus.publish(questionEvent);
            startWorkers(task.getTenantId());
            recovered++;
        }
        return recovered;
    }

    private Optional<AgentEvent> pendingConfirmationCommand(AgentTaskLatestEntity task) {
        Optional<TaskConfirmEntity> confirmation =
            taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(task.getTaskId());
        if (confirmation.isEmpty()
            || !"WAITING_CONFIRM".equals(normalizeStatus(confirmation.get().getStatus()))) {
            return Optional.empty();
        }
        List<AgentEvent> events = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE);
        for (int index = events.size() - 1; index >= 0; index--) {
            AgentEvent event = events.get(index);
            if (event != null && "CONFIRMATION".equalsIgnoreCase(event.getType())) {
                return Optional.of(event);
            }
        }
        return Optional.empty();
    }

    private void failUnrecoverableTask(AgentTaskLatestEntity task, IllegalStateException cause) {
        String taskId = task == null ? "unknown" : task.getTaskId();
        String detail = cause == null || cause.getMessage() == null
            ? "Question payload is unavailable" : cause.getMessage();
        String message = "Agent task cannot be recovered after runtime restart: " + detail;
        log.error("Agent task recovery payload is missing or invalid: taskId={}, tenantId={}, sessionId={}, error={}",
            taskId,
            task == null ? null : task.getTenantId(),
            task == null ? null : task.getSessionId(),
            detail);
        updateLatest(taskId, "FAILED", null, message);
        saveStatusEvent(task, "FAILED", Map.of(
            "message", message,
            "errorCode", "TASK_RECOVERY_PAYLOAD_INVALID",
            "recoveryStage", "load_question_payload"
        ));
    }

    /**
     * Performs the shutdown operation.
     */
    @PreDestroy
    public void shutdown() {
        stopping = true;
    }

    /**
     * Performs the on context closed operation.
     */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        stopping = true;
    }

    /**
     * Performs the start worker operation.
     *
     * @param tenantId the tenant id value
     */
    private void startWorkers(String tenantId) {
        String normalizedTenantId = normalizeTenant(tenantId);
        AtomicInteger activeWorkers = tenantWorkerCounts.computeIfAbsent(
            normalizedTenantId, ignored -> new AtomicInteger());
        int tenantLimit = Math.max(1, properties.getMaxConcurrentTasksPerTenant());
        while (!stopping && eventBus.pendingQuestionCount(normalizedTenantId) > 0) {
            int active = activeWorkers.get();
            if (active >= tenantLimit || !activeWorkers.compareAndSet(active, active + 1)) {
                if (active >= tenantLimit) {
                    return;
                }
                continue;
            }
            try {
                taskExecutor.submit(() -> consumeTenantQueue(normalizedTenantId, activeWorkers));
            } catch (RuntimeException ex) {
                activeWorkers.decrementAndGet();
                log.error("Agent worker submission failed for tenant={} activeWorkers={} pendingTasks={}",
                    normalizedTenantId,
                    activeWorkers.get(),
                    eventBus.pendingQuestionCount(normalizedTenantId),
                    ex);
                return;
            }
        }
    }

    /**
     * Performs the consume tenant queue operation.
     *
     * @param tenantId the tenant id value
     * @param activeWorkers active workers for this tenant
     */
    private void consumeTenantQueue(String tenantId, AtomicInteger activeWorkers) {
        log.info("Agent worker started for tenant={}", tenantId);
        int idlePolls = 0;
        try {
            while (!stopping) {
                AgentEvent event = eventBus.poll(tenantId, 1, TimeUnit.SECONDS);
                if (event == null) {
                    idlePolls++;
                    if (idlePolls >= MAX_IDLE_POLLS) {
                        break;
                    }
                    continue;
                }
                idlePolls = 0;
                if ("QUESTION".equalsIgnoreCase(event.getType())) {
                    handleQuestion(event);
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.error("Agent worker failed for tenant={}", tenantId, ex);
        } finally {
            int remainingWorkers = Math.max(0, activeWorkers.decrementAndGet());
            log.info("Agent worker stopped for tenant={} remainingWorkers={} pendingTasks={}",
                tenantId, remainingWorkers, eventBus.pendingQuestionCount(tenantId));
            if (!stopping && eventBus.pendingQuestionCount(tenantId) > 0) {
                startWorkers(tenantId);
            }
        }
    }

    /**
     * Handles the question.
     *
     * @param question the question value
     */
    private void handleQuestion(AgentEvent question) {
        if (isCancelled(question.getTaskId())) {
            return;
        }
        runningTaskThreads.put(question.getTaskId(), Thread.currentThread());
        updateLatest(question.getTaskId(), "RUNNING", null, null);
        saveStatusEvent(question, "RUNNING", Map.of("message", "Agent task is running"));

        try {
            AgentTaskPayload payload = objectMapper.readValue(question.getPayload(), AgentTaskPayload.class);
            InteractionRequest interactionRequest = payload.toInteractionRequest();
            int confirmationRounds = 0;
            while (!stopping) {
                if (isCancelled(question.getTaskId())) {
                    return;
                }
                updateLatest(question.getTaskId(), "WAIT_MODEL", null, null);
                saveStatusEvent(question, "WAIT_MODEL", Map.of("message", "正在准备上下文或执行已授权任务"));
                long modelStartedAt = System.currentTimeMillis();
                log.info("Agent task interaction started. taskId={} tenantId={} agentId={} sessionId={} mode={}",
                    question.getTaskId(),
                    question.getTenantId(),
                    question.getAgentId(),
                    question.getSessionId(),
                    interactionRequest.getMode());

                attachExecutionContext(interactionRequest, question.getTaskId());
                interactionRequest.setRouteObserver(route -> {
                    var event = copyEvent(question, ROUTE_SELECTED, "RUNNING", writePayload(Map.of("taskRoute", route)));
                    event.setParentEventId(question.getEventId());
                    try {
                        eventStore.appendAll(List.of(event));
                    } catch (RuntimeException unavailable) {
                        log.debug("Live route telemetry unavailable for taskId={}", question.getTaskId(), unavailable);
                    }
                });
                interactionRequest.setNativeProgressObserver(receipt -> {
                    if (isCancelled(question.getTaskId())) return;
                    var event = copyEvent(question, "RUNTIME_OBSERVATION", "RUNNING",
                        writePayload(Map.of("metadata", receipt)));
                    event.setParentEventId(question.getEventId());
                    try {
                        eventStore.appendAll(List.of(event));
                    } catch (RuntimeException unavailable) {
                        log.debug("Native progress unavailable for taskId={}", question.getTaskId(), unavailable);
                    }
                });
                var chatDeltas = new StringBuilder();
                var lastDeltaAt = new long[]{0L};
                if (interactionRequest.getCollaborationMode() != AgentStageReview.CollaborationMode.STEP_BY_STEP) {
                    interactionRequest.setModelProgressObserver(value -> {
                        if (!isCancelled(question.getTaskId())) {
                            var event = copyEvent(question, "MODEL_PROGRESS", "RUNNING", writePayload(value));
                            event.setParentEventId(question.getEventId());
                            try {
                                eventStore.appendAll(List.of(event));
                            } catch (RuntimeException unavailable) {
                                log.debug("Model progress unavailable for taskId={}", question.getTaskId(), unavailable);
                            }
                        }
                    });
                    interactionRequest.getToolInput().put(com.chatchat.chat.interaction.service.InteractionExecution.ANSWER_DELTA,
                        (java.util.function.Consumer<String>) value -> {
                            chatDeltas.append(value);
                            long now = System.nanoTime();
                            if (now - lastDeltaAt[0] >= TimeUnit.MILLISECONDS.toNanos(150) || chatDeltas.length() >= 2048) {
                                emitAnswerDelta(question, chatDeltas);
                                lastDeltaAt[0] = now;
                            }
                        });
                }
                InteractionResponse response = runInteraction(question, interactionRequest);
                emitAnswerDelta(question, chatDeltas);
                long modelFinishedAt = System.currentTimeMillis();
                log.info("Agent task interaction finished. taskId={} tenantId={} durationMs={} answerPresent={} toolTraceCount={} responseMode={}",
                    question.getTaskId(),
                    question.getTenantId(),
                    modelFinishedAt - modelStartedAt,
                    response != null && response.getAnswer() != null && !response.getAnswer().isBlank(),
                    response == null || response.getToolTraces() == null ? 0 : response.getToolTraces().size(),
                    response == null ? null : response.getMode());
                if (isCancelled(question.getTaskId())) {
                    return;
                }
                updateLatest(question.getTaskId(), "RUNNING", null, null);
                emitRuntimeEvents(question, response, modelStartedAt, modelFinishedAt);
                if (requiresConfirmation(response)) {
                    confirmationRounds++;
                    if (confirmationRounds > MAX_CONFIRMATION_ROUNDS) {
                        throw new IllegalStateException("MCP confirmation loop exceeded " + MAX_CONFIRMATION_ROUNDS + " rounds");
                    }
                    Map<String, Object> pendingToolExecution = pendingToolExecution(response);
                    TaskConfirmEntity confirmation = createPendingConfirmation(question, response, pendingToolExecution);
                    AgentEvent confirmationEvent = copyEvent(
                        question,
                        "NEEDS_CONFIRMATION",
                        "WAIT_CONFIRMATION",
                        writePayload(confirmationResponsePayload(response, confirmation))
                    );
                    confirmationEvent.setSequence(nextSequence(question));
                    confirmationEvent.setParentEventId(question.getEventId());
                    confirmationEvent.setLatencyMs(response.getLatencyMs());
                    confirmationEvent.setCreateTime(resolveAnswerTime(response, modelFinishedAt));
                    eventStore.save(confirmationEvent);
                    logAgentTaskEvent("confirmation", confirmationEvent);
                    updateLatest(question.getTaskId(), "WAIT_CONFIRMATION", null, "Agent task is waiting for MCP confirmation");
                    eventBus.publishResult(confirmationEvent);
                    return;
                }

                ExecutionResultContract resultContract = compileExecutionResult(response);
                var responseMetadata = asStringMap(response.getMetadata());
                var fallbackReceipt = asStringMap(responseMetadata.get("analysisFallback"));
                boolean inlineAnswer = "MODEL_GATEWAY".equals(responseMetadata.get("executionEngine"))
                    || !fallbackReceipt.isEmpty() && !"RECOVERED".equals(fallbackReceipt.get("state"));
                UiArtifactService.Presentation artifactPresentation = inlineAnswer
                    ? new UiArtifactService.Presentation(resultContract.uiResponseView(), null, false)
                    : uiArtifactPresentation(question, resultContract);
                Map<String, Object> resultPayload = new LinkedHashMap<>(resultContract.payload(response));
                applyArtifactPresentation(resultPayload, artifactPresentation);
                AgentEvent resultEvent = copyEvent(question, resultContract.eventType(), resultContract.status(), writePayload(resultPayload));
                resultEvent.setParentEventId(question.getEventId());
                resultEvent.setLatencyMs(response.getLatencyMs());
                resultEvent.setCreateTime(resolveAnswerTime(response, modelFinishedAt));
                Map<String, Object> completePayload = new LinkedHashMap<>();
                completePayload.put("message", resultContract.completeMessage());
                completePayload.put("mode", response.getMode());
                completePayload.put("handler", metadataValue(response.getMetadata(), "handler"));
                completePayload.put("toolTraceCount", response.getToolTraces() == null ? 0 : response.getToolTraces().size());
                completePayload.put("contractVersion", resultContract.contractVersion());
                completePayload.put("status", resultContract.status());
                completePayload.put("answer", presentedAnswer(resultContract, artifactPresentation));
                completePayload.put("citations", artifactPresentation.externalized() ? List.of() : resultContract.citations());
                completePayload.put("evidencePremises", artifactPresentation.externalized() ? List.of() : resultContract.evidencePremises());
                completePayload.put("confidence", resultContract.confidence());
                completePayload.put("evidenceSummary", resultContract.evidenceSummary());
                completePayload.put("visualization", artifactPresentation.externalized()
                    ? Map.of("type", "artifact") : resultContract.visualization());
                completePayload.put("uiResponse", artifactPresentation.uiResponse());
                if (artifactPresentation.externalized()) {
                    completePayload.put("uiArtifact", artifactPresentation.reference());
                }
                completePayload.put("debug", resultContract.debugView());
                Map<String, Object> completeExecutionResult = new LinkedHashMap<>(resultContract.asMap(response));
                if (artifactPresentation.externalized()) {
                    completeExecutionResult.put("uiResponse", artifactPresentation.uiResponse());
                }
                completePayload.put("executionResult", completeExecutionResult);
                completePayload.put("answerSummary", resultContract.answerSummary());
                completePayload.put("finalNotificationJson", finalNotificationPayload(resultContract, response));
                var telemetry = routingTelemetry(response);
                if (!telemetry.isEmpty()) completePayload.put("runtimeTaskRouting", telemetry);
                AgentEvent completeEvent = copyEvent(question, "COMPLETE", resultContract.status(), writePayload(completePayload));
                completeEvent.setParentEventId(resultEvent.getEventId());
                completeEvent.setLatencyMs(response.getLatencyMs());
                completeEvent.setCreateTime(Math.max(resultEvent.getCreateTime(), System.currentTimeMillis()));
                // Persist the two terminal events under one stream lock/flush. They remain
                // individually addressable and ordered, while remote database latency is paid once.
                resultEvent.setSequence(null);
                completeEvent.setSequence(null);
                eventStore.appendAll(List.of(resultEvent, completeEvent));
                logAgentTaskEvent("result", resultEvent);
                logAgentTaskEvent("complete", completeEvent);
                updateLatest(
                    question.getTaskId(),
                    resultContract.status(),
                    resultContract.answerSummary(),
                    null,
                    finalNotificationPayload(resultContract, response)
                );
                eventBus.publishResult(resultEvent);
                return;
            }
            throw new CancellationException("Agent task stopped");
        } catch (AgentStageReview.Pending pending) {
            log.debug("Agent task paused for stage review. taskId={}", question.getTaskId());
        } catch (CancellationException ex) {
            if (!databaseClaimStillOwned(question.getTaskId())) {
                return;
            }
            if (!isCancelled(question.getTaskId())) {
                String status = ex instanceof AgentTaskStoppedException stopped ? stopped.status : "CANCELLED";
                AgentEvent cancelledEvent = copyEvent(question, "STATUS", status, writePayload(Map.of(
                    "message", firstText(ex.getMessage(), "Agent task cancelled")
                )));
                cancelledEvent.setSequence(nextSequence(question));
                cancelledEvent.setParentEventId(question.getEventId());
                eventStore.save(cancelledEvent);
                updateLatest(question.getTaskId(), status, null, firstText(ex.getMessage(), "Task cancelled"));
                logAgentTaskEvent("cancelled", cancelledEvent);
                eventBus.publishResult(cancelledEvent);
            }
        } catch (Exception ex) {
            if (!databaseClaimStillOwned(question.getTaskId())) {
                log.warn("Discarded stale Agent worker result after claim loss. taskId={}", question.getTaskId());
                return;
            }
            if (isCancelled(question.getTaskId())) {
                return;
            }
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            String errorCode = ex.getClass().getSimpleName();
            ExecutionResultContract resultContract = compileFailureResult(message, errorCode);
            Map<String, Object> errorPayload = new LinkedHashMap<>(resultContract.payload(null));
            errorPayload.put("error", message);
            errorPayload.put("errorCode", errorCode);
            AgentEvent errorEvent = copyEvent(question, "ERROR", "FAILED", writePayload(errorPayload));
            errorEvent.setSequence(nextSequence(question));
            errorEvent.setParentEventId(question.getEventId());
            errorEvent.setErrorCode(errorCode);
            Map<String, Object> completePayload = new LinkedHashMap<>(resultContract.asMap(null));
            completePayload.put("message", resultContract.completeMessage());
            completePayload.put("error", message);
            completePayload.put("errorCode", errorCode);
            completePayload.put("answer", resultContract.answerSummary());
            completePayload.put("uiResponse", resultContract.uiResponseView());
            completePayload.put("answerSummary", resultContract.answerSummary());
            completePayload.put("finalNotificationJson", finalNotificationPayload(resultContract));
            AgentEvent completeEvent = copyEvent(question, "COMPLETE", "FAILED", writePayload(completePayload));
            completeEvent.setSequence(nextSequence(question));
            completeEvent.setParentEventId(errorEvent.getEventId());
            completeEvent.setErrorCode(errorCode);
            completeEvent.setCreateTime(Math.max(errorEvent.getCreateTime(), System.currentTimeMillis()));
            errorEvent.setSequence(null);
            completeEvent.setSequence(null);
            eventStore.appendAll(List.of(errorEvent, completeEvent));
            logAgentTaskEvent("error", errorEvent);
            logAgentTaskEvent("complete", completeEvent);
            updateLatest(
                question.getTaskId(),
                "FAILED",
                resultContract.answerSummary(),
                message,
                finalNotificationPayload(resultContract)
            );
            eventBus.publishResult(errorEvent);
        } finally {
            runningTaskThreads.remove(question.getTaskId());
            eventBus.clearConfirmations(question.getTaskId());
            if (TERMINAL_STATUSES.contains(latestRepository.findById(question.getTaskId())
                .map(AgentTaskLatestEntity::getStatus)
                .map(this::normalizeStatus)
                .orElse("UNKNOWN"))) {
                cancellationRegistry.clear(question.getTaskId());
            }
        }
    }

    private InteractionResponse runInteraction(AgentEvent question, InteractionRequest request) {
        var claim = activeDatabaseClaim.get();
        if (stageReviews == null || claim == null || !"interactive_chat".equals(request.getRequestSource())) {
            return orchestrationService.chat(request);
        }
        var review = stageReviews.session(question, claim.claimToken(), request.getCollaborationMode());
        return AgentStageReview.withSession(review, () -> {
            AgentStageReview.checkpoint(review, Stage.UNDERSTAND, String.class, request::getQuery,
                query -> "本轮要处理的问题\n" + query);
            return orchestrationService.chat(request);
        });
    }

    public AgentTaskResponse decideStage(String tenantId, String userId, String taskId, String attemptId,
                                         Stage stage, boolean proceed) {
        if (stageReviews == null || !databaseQueueEnabled()) throw new IllegalArgumentException("Stage reviews are unavailable");
        AgentTaskResponse response = stageReviews.decide(tenantId, userId, taskId, attemptId, stage, proceed);
        if (!proceed) cancelRuntimeAttempt(response.taskId(), response.attemptId());
        return response;
    }

    public AgentTaskResponse answerPlanningInput(String tenantId, String userId, String taskId, String attemptId,
            String interactionId, int revision, String requestId, String answer) {
        if (stageReviews == null || !databaseQueueEnabled()) throw new IllegalArgumentException("Planning interactions are unavailable");
        return stageReviews.answerPlanningInput(tenantId, userId, taskId, attemptId, interactionId, revision, requestId, answer);
    }

    public AgentTaskResponse reviseStage(String tenantId, String userId, String taskId, String attemptId,
                                         Stage stage, String correctedQuestion) {
        if (stageReviews == null || !databaseQueueEnabled()) throw new IllegalArgumentException("Stage reviews are unavailable");
        var revised = stageReviews.revise(tenantId, userId, taskId, attemptId, stage, correctedQuestion);
        cancelRuntimeAttempt(taskId, attemptId);
        return revised;
    }

    /**
     * Performs the attach cancellation check operation.
     *
     * @param request the request value
     * @param taskId the task id value
     */
    private void attachExecutionContext(InteractionRequest request, String taskId) {
        if (request == null) {
            return;
        }
        AgentTaskLatestEntity task = latestRepository.findById(taskId).orElse(null);
        AgentExecutionIdentity identity = task == null
            ? AgentExecutionIdentity.initial(taskId) : AgentExecutionIdentity.from(task);
        Map<String, Object> toolInput = new LinkedHashMap<>(request.getToolInput() == null ? Map.of() : request.getToolInput());
        var revoked = revokedDatabaseClaim.get();
        BooleanSupplier cancellationCheck = () -> (revoked != null && revoked.get()) || isCancelled(taskId);
        toolInput.put("__agentTaskId", taskId);
        toolInput.put("__agentRunId", identity.attemptId());
        toolInput.put("__executionId", identity.executionId());
        toolInput.put("__rootExecutionId", identity.rootExecutionId());
        toolInput.put("__executionAttemptId", identity.attemptId());
        toolInput.put("__parentAttemptId", identity.parentAttemptId());
        toolInput.put("__executionAttemptNumber", identity.attemptNumber());
        toolInput.put("__agentCancellation", cancellationCheck);
        request.setToolInput(toolInput);
        if (task != null && (com.chatchat.chat.interaction.model.InteractionMode.from(request.getMode())
            == com.chatchat.chat.interaction.model.InteractionMode.AGENT_CHAT || TaskRouter.hasAttachments(request))) {
            Instant deadline = task.getAnalysisDeadlineAt();
            // Legacy queue records predate the first-claim clock. Their original admission bounds recovery.
            if (deadline == null && task.getCreateTime() != null) deadline = task.getCreateTime().plus(properties.analysisMaxDuration());
            request.setAnalysisDeadline(deadline);
        }
    }

    /**
     * Retained for binary/reflection compatibility with callers from before execution identity
     * was added. Cancellation is now one part of the complete execution context.
     */
    @SuppressWarnings("unused")
    private void attachCancellationCheck(InteractionRequest request, String taskId) {
        attachExecutionContext(request, taskId);
        if (request != null && request.getToolInput() != null) {
            // Preserve the legacy contract for reflective/older in-process callers only.
            request.getToolInput().put("__agentRunId", taskId);
        }
    }

    private TaskConfirmEntity createPendingConfirmation(AgentEvent question,
                                                        InteractionResponse response,
                                                        Map<String, Object> pendingToolExecution) {
        taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(question.getTaskId())
            .filter(confirm -> "WAITING_CONFIRM".equals(normalizeStatus(confirm.getStatus())))
            .ifPresent(confirm -> markConfirmation(confirm, "EXPIRED", null));
        TaskConfirmEntity confirmation = new TaskConfirmEntity();
        confirmation.setTaskId(question.getTaskId());
        confirmation.setToolName(truncate(resolveToolName(response, pendingToolExecution), 200));
        confirmation.setConfirmMessage(truncate(resolveConfirmationMessage(response, pendingToolExecution), 2000));
        confirmation.setStatus("WAITING_CONFIRM");
        confirmation.setExpiredAt(Instant.now().plusSeconds(Math.max(1L, properties.getConfirmationWaitSeconds())));
        return taskConfirmRepository.save(confirmation);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> confirmationResponsePayload(InteractionResponse response, TaskConfirmEntity confirmation) {
        Map<String, Object> payload = response == null
            ? new LinkedHashMap<>()
            : new LinkedHashMap<>(objectMapper.convertValue(response, Map.class));
        payload.put("confirmId", confirmation.getId());
        payload.put("confirmStatus", confirmation.getStatus());
        payload.put("expiredAt", confirmation.getExpiredAt());
        payload.put("confirmExpiredAt", confirmation.getExpiredAt());
        payload.put("confirmMessage", confirmation.getConfirmMessage());
        payload.put("toolName", confirmation.getToolName());
        return payload;
    }

    private void validateConfirmationBeforeResume(String taskId, String userId) {
        TaskConfirmEntity confirmation = taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(taskId)
            .orElseThrow(() -> new IllegalStateException("Confirmation node not found for task: " + taskId));
        String status = normalizeStatus(confirmation.getStatus());
        if (!"WAITING_CONFIRM".equals(status)) {
            throw new IllegalStateException("Confirmation node is not pending: " + status);
        }
        if (confirmation.getExpiredAt() != null && confirmation.getExpiredAt().isBefore(Instant.now())) {
            markConfirmation(confirmation, "TIMEOUT_CANCELLED", userId);
            throw new IllegalStateException("Confirmation node expired for task: " + taskId);
        }
    }

    private void markLatestConfirmation(String taskId, String status, String userId) {
        taskConfirmRepository.findTopByTaskIdOrderByCreatedAtDesc(taskId)
            .ifPresent(confirmation -> markConfirmation(confirmation, status, userId));
    }

    private void markConfirmation(TaskConfirmEntity confirmation, String status, String userId) {
        confirmation.setStatus(status);
        confirmation.setConfirmedBy(firstText(userId, confirmation.getConfirmedBy()));
        confirmation.setConfirmedAt(Instant.now());
        taskConfirmRepository.save(confirmation);
    }

    private AgentTaskResponse stopTask(String tenantId,
                                       String taskId,
                                       String status,
                                       String errorMessage,
                                       String eventMessage) {
        return stopTask(getTaskForTenant(tenantId, taskId), status, errorMessage, eventMessage);
    }

    private AgentTaskResponse stopTask(AgentTaskLatestEntity task,
                                       String status,
                                       String errorMessage,
                                       String eventMessage) {
        String currentStatus = normalizeStatus(task.getStatus());
        if (TERMINAL_STATUSES.contains(currentStatus)) {
            return AgentTaskResponse.from(task);
        }
        cancellationRegistry.cancelTask(task.getTaskId());
        cancelRuntimeAttempt(task.getTaskId(), AgentExecutionIdentity.from(task).attemptId());
        // Cooperative cancellation must not interrupt shared database file I/O.
        // The registry and Runtime token stop execution at guarded boundaries.
        AgentEvent stoppedEvent = saveStatusEvent(task, status, Map.of("message", eventMessage));
        updateLatest(task.getTaskId(), status, null, errorMessage);
        eventBus.publishResult(stoppedEvent);
        return get(task.getTenantId(), task.getTaskId())
            .orElseThrow(() -> new IllegalArgumentException("Task not found: " + task.getTaskId()));
    }

    private void cancelRuntimeAttempt(String taskId, String attemptId) {
        try {
            agentRuntime.cancel(attemptId);
        } catch (RuntimeException ex) {
            log.debug("Agent runtime cancel skipped for taskId={}: {}", taskId, ex.getMessage());
        }
    }

    private String terminalConfirmStatus(String taskStatus) {
        return switch (normalizeStatus(taskStatus)) {
            case "SUCCESS" -> "CONFIRMED";
            case "FAILED" -> "FAILED";
            case "REJECTED" -> "REJECTED";
            case "TIMEOUT_CANCELLED" -> "TIMEOUT_CANCELLED";
            case "KILLED" -> "KILLED";
            case "CANCELLED" -> "CANCELLED";
            default -> "EXPIRED";
        };
    }

    private String resolveToolName(InteractionResponse response, Map<String, Object> pendingToolExecution) {
        Object pendingToolName = pendingToolExecution == null ? null : pendingToolExecution.get("toolName");
        if (pendingToolName != null) {
            return String.valueOf(pendingToolName);
        }
        return response == null || response.getToolTraces() == null || response.getToolTraces().isEmpty()
            ? "unknown_tool"
            : firstText(response.getToolTraces().get(0).getToolName(), "unknown_tool");
    }

    @SuppressWarnings("unchecked")
    private String resolveConfirmationMessage(InteractionResponse response, Map<String, Object> pendingToolExecution) {
        Object confirmation = pendingToolExecution == null ? null : pendingToolExecution.get("confirmation");
        if (confirmation instanceof Map<?, ?> map) {
            Object purpose = firstPresent(map.get("purpose"), map.get("message"));
            if (purpose != null) {
                return String.valueOf(purpose);
            }
        }
        Object executionPlan = pendingToolExecution == null ? null : pendingToolExecution.get("executionPlan");
        if (executionPlan instanceof Map<?, ?> map) {
            Object purpose = firstPresent(map.get("purpose"), map.get("summary"));
            if (purpose != null) {
                return String.valueOf(purpose);
            }
        }
        String answer = response == null ? null : response.getAnswer();
        return firstText(answer, "Tool execution requires confirmation");
    }

    /**
     * Performs the pending tool execution operation.
     *
     * @param response the response value
     * @return the operation result
     */
    private Map<String, Object> pendingToolExecution(InteractionResponse response) {
        if (response == null || response.getToolTraces() == null || response.getToolTraces().isEmpty()) {
            return Map.of();
        }
        return response.getToolTraces().stream()
            .filter(trace -> {
                Map<String, Object> runtime = trace.getRuntimeMetadata();
                Object outcome = runtime == null ? null : runtime.get("outcome");
                return "confirmation_required".equalsIgnoreCase(String.valueOf(outcome));
            })
            .findFirst()
            .map(trace -> {
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("toolName", trace.getToolName());
                pending.put("input", trace.getInput() == null ? Map.of() : trace.getInput());
                Map<String, Object> runtime = trace.getRuntimeMetadata() == null ? Map.of() : trace.getRuntimeMetadata();
                Object executionPlan = runtime.get("executionPlan");
                if (executionPlan instanceof Map<?, ?>) {
                    pending.put("executionPlan", executionPlan);
                }
                Object confirmation = runtime.get("confirmation");
                if (confirmation instanceof Map<?, ?>) {
                    pending.put("confirmation", confirmation);
                }
                return pending;
            })
            .orElse(Map.of());
    }

    /**
     * Saves the status event.
     *
     * @param source the source value
     * @param status the status value
     * @param payload the payload value
     * @return the saved status event
     */
    private AgentEvent saveStatusEvent(AgentEvent source, String status, Map<String, Object> payload) {
        AgentEvent statusEvent = copyEvent(source, "STATUS", status, writePayload(payload));
        statusEvent.setParentEventId(source.getEventId());
        statusEvent.setSequence(nextSequence(source));
        eventStore.save(statusEvent);
        return statusEvent;
    }

    /**
     * Saves the status event.
     *
     * @param source the source value
     * @param status the status value
     * @param payload the payload value
     * @return the saved status event
     */
    private AgentEvent saveStatusEvent(AgentTaskLatestEntity source, String status, Map<String, Object> payload) {
        AgentEvent statusEvent = AgentEvent.builder()
            .taskId(source.getTaskId())
            .runId(source.getExecutionAttemptId())
            .executionId(source.getExecutionId())
            .attemptId(source.getExecutionAttemptId())
            .eventScope("TASK")
            .tenantId(source.getTenantId())
            .userId(source.getUserId())
            .agentId(source.getAgentId())
            .sessionId(source.getSessionId())
            .type("STATUS")
            .status(status)
            .payload(writePayload(payload))
            .build();
        statusEvent.setSequence(nextSequence(source));
        eventStore.save(statusEvent);
        return statusEvent;
    }

    private AgentEvent saveFeedbackEvent(AgentTaskLatestEntity source, String userId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", "Agent task feedback recorded");
        payload.put("useful", source.getFeedbackUseful());
        payload.put("adopted", source.getFeedbackAdopted());
        payload.put("resolved", source.getFeedbackResolved());
        payload.put("comment", source.getFeedbackComment());
        payload.put("reasonCategory", source.getFeedbackReasonCategory());
        payload.put("feedbackTime", source.getFeedbackTime());
        payload.putAll(planAttributionPayload(source));
        AgentEvent feedbackEvent = AgentEvent.builder()
            .taskId(source.getTaskId())
            .runId(source.getExecutionAttemptId())
            .executionId(source.getExecutionId())
            .attemptId(source.getExecutionAttemptId())
            .eventScope("TASK")
            .tenantId(source.getTenantId())
            .userId(firstText(userId, source.getUserId()))
            .agentId(source.getAgentId())
            .sessionId(source.getSessionId())
            .type("FEEDBACK")
            .status("RECORDED")
            .payload(writePayload(payload))
            .build();
        feedbackEvent.setSequence(nextSequence(source));
        eventStore.save(feedbackEvent);
        return feedbackEvent;
    }

    private Map<String, Object> planAttributionPayload(AgentTaskLatestEntity source) {
        if (source == null || source.getTaskId() == null || source.getTaskId().isBlank()) {
            return Map.of();
        }
        try {
            Optional<InterpretationPlanRecord> snapshot = interpretationPlanStore.getSnapshot(
                source.getTenantId(),
                source.getTaskId()
            );
            if (snapshot.isEmpty()) {
                return Map.of();
            }
            InterpretationPlanRecord record = snapshot.get();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("interpretationPlanId", record.planId());
            payload.put("interpretationPlanVersion", record.version());
            payload.put("interpretationPlanStatus", record.status());
            payload.put("interpretationPlanUpdatedAt", record.updatedAt());
            payload.put("interpretationPlanDagAvailable", record.dagJson() != null && !record.dagJson().isBlank());
            return payload;
        } catch (RuntimeException ex) {
            log.warn("Failed to attach InterpretationPlan attribution to feedback. taskId={} error={}",
                source.getTaskId(), ex.getMessage());
            return Map.of();
        }
    }

    /**
     * Performs the emit runtime events operation.
     *
     * @param question the question value
     * @param response the response value
     * @param modelStartedAt the model started at value
     * @param modelFinishedAt the model finished at value
     */
    private void emitAnswerDelta(AgentEvent question, StringBuilder pending) {
        if (pending.isEmpty() || isCancelled(question.getTaskId())) return;
        var event = copyEvent(question, "ANSWER_DELTA", "RUNNING", writePayload(Map.of("content", pending.toString())));
        event.setParentEventId(question.getEventId());
        event.setSequence(null);
        eventStore.appendAll(List.of(event));
        pending.setLength(0);
    }

    private Map<String, Object> routingTelemetry(InteractionResponse response) {
        if (response.getMetadata() == null) return Map.of();
        var telemetry = new LinkedHashMap<String,Object>();
        for (String key : List.of("taskRoute", "executionEngine", "modelReceipt", "routingModelReceipt", "codingTask", "sessionArtifactRefs",
                "mcpCalls", "dataSupplyFiles", "dataSupplyBytes", "sandboxStarts", "duplicateAssetRegistrations", "analysisFallback")) {
            var value = response.getMetadata().get(key);
            if (value != null) telemetry.put(key, value);
        }
        return telemetry;
    }

    private static final String ROUTE_SELECTED = "ROUTE_SELECTED";
    private static final List<String> ACTIVE_ROUTING_STATES = java.util.Arrays.stream(AgentExecutionState.values())
        .filter(state -> !state.terminal()).map(Enum::name).toList();

    public List<Map<String,Object>> activeOwnedRouting(String tenant, Set<String> owners) {
        if (owners.isEmpty()) return List.of();
        return latestRepository.findActiveOwned(requireTenant(tenant), owners, ACTIVE_ROUTING_STATES, PageRequest.of(0, 8))
            .stream().map(AgentTaskResponse::from).<Map<String,Object>>map(item -> {
                var row = new LinkedHashMap<String,Object>();
                row.put("taskId", item.taskId());
                row.put("question", Objects.toString(item.question(), ""));
                row.put("status", item.canonicalState());
                row.put("createdAt", item.createTime());
                eventStore.findFirstByTaskAndType(tenant, item.sessionId(), item.taskId(), ROUTE_SELECTED)
                    .filter(event -> Objects.equals(event.getAttemptId(), item.attemptId()))
                    .ifPresent(event -> {
                        try {
                            var routing = objectMapper.readTree(event.getPayload());
                            if (routing != null && routing.path("taskRoute").isObject()) row.put("routing", routing);
                        } catch (JsonProcessingException invalid) {
                            log.debug("Malformed active routing telemetry taskId={}", item.taskId());
                        }
                    });
                return row;
            }).toList();
    }

    public List<Map<String,Object>> recentOwnedRouting(String tenant, Set<String> owners) {
        var rows = new ArrayList<Map<String,Object>>();
        for (var item : listOwned(tenant, owners, null, null, null, 1, 24).items()) {
            if (!AgentExecutionState.fromWire(item.canonicalState()).terminal()) continue;
            var events = eventStore.listByTask(tenant, item.sessionId(), item.taskId(), properties.getListLimit());
            for (int i = events.size()-1; i >= 0; i--) {
                var event = events.get(i);
                if (!"COMPLETE".equals(event.getType()) || !Objects.equals(event.getAttemptId(), item.attemptId())) continue;
                try {
                    var telemetry = objectMapper.readTree(event.getPayload()).path("runtimeTaskRouting");
                    if (telemetry.isObject()) rows.add(Map.of("taskId", item.taskId(),
                        "question", Objects.toString(item.question(), ""), "status", item.canonicalState(),
                        "createdAt", item.createTime(), "latencyMs", event.getLatencyMs() == null ? 0
                            : event.getLatencyMs(), "routing", telemetry));
                } catch (JsonProcessingException invalid) {
                    log.debug("Malformed routing telemetry taskId={}", item.taskId());
                }
                break;
            }
        }
        return List.copyOf(rows);
    }

    private void emitRuntimeEvents(AgentEvent question,
                                   InteractionResponse response,
                                   long modelStartedAt,
                                   long modelFinishedAt) {
        List<AgentEvent> events = new ArrayList<>();
        emitRoleChatDomainSkillEvents(question, response, modelStartedAt, events);
        emitThinkEvent(question, response, modelStartedAt, modelFinishedAt, events);
        emitPlannerEvents(question, response, events);
        emitToolEvents(question, response, events);
        // These events describe work that has already completed inside InteractionResponse.
        // Persist them under one stream lock/flush instead of paying one remote database
        // transaction (and one sequence lookup) per timeline item. Audit detail, ordering,
        // parent links and payloads remain unchanged.
        eventStore.appendAll(events);
        events.forEach(event -> logAgentTaskEvent(eventLogPhase(event, question), event));
    }

    /**
     * ROLE_CHAT bypasses Agent Runtime, so mirror its governed Skill lifecycle into
     * the same typed observation protocol used by the full Agent path.
     */
    private void emitRoleChatDomainSkillEvents(AgentEvent question,
                                               InteractionResponse response,
                                               long startedAt,
                                               List<AgentEvent> events) {
        if (response == null || response.getMetadata() == null
            || !"RoleChatModeHandler".equals(response.getMetadata().get("handler"))) return;
        Map<String, Object> projection = asStringMap(
            response.getMetadata().get(com.chatchat.common.skills.DomainSkillRuntimePort.PLANNING_CONTEXT_ATTRIBUTE));
        int configuredCount = (int) longValue(projection.get("configuredCount"), 0L);
        if (configuredCount <= 0) return;
        int selectedCount = (int) longValue(projection.get("selectedCount"), 0L);
        int activatedCount = (int) longValue(projection.get("activatedCount"), 0L);
        int loadedCount = (int) longValue(projection.get("loadedCount"), 0L);
        List<?> activatedSkills = projection.get("activatedSkills") instanceof List<?> values
            ? values : List.of();

        Map<String, Object> extractedMetadata = new LinkedHashMap<>();
        extractedMetadata.put("type", "knowledge_skill_lifecycle");
        extractedMetadata.put("eventKind", "KNOWLEDGE_SKILLS");
        extractedMetadata.put("eventState", "COMPLETED");
        extractedMetadata.put("stage", "SKILLS_EXTRACTED");
        extractedMetadata.put("schemaVersion", projection.get("schemaVersion"));
        extractedMetadata.put("status", projection.get("status"));
        extractedMetadata.put("configuredSkillCount", configuredCount);
        extractedMetadata.put("domainSkillCount", selectedCount);
        extractedMetadata.put("activatedDomainSkillCount", activatedCount);
        extractedMetadata.put("activatedSkills", activatedSkills);
        events.add(roleChatSkillEvent(question, startedAt,
            "Role Chat extracted " + selectedCount + " authorized Skill(s)", extractedMetadata));

        boolean applied = activatedCount > 0 && loadedCount > 0;
        Map<String, Object> appliedMetadata = new LinkedHashMap<>(extractedMetadata);
        appliedMetadata.put("eventState", applied ? "APPLIED" : "NOT_APPLIED");
        appliedMetadata.put("stage", "CONTEXT_APPLIED");
        appliedMetadata.put("applied", applied);
        appliedMetadata.put("loadedCount", loadedCount);
        events.add(roleChatSkillEvent(question, startedAt + 1,
            applied ? "Role Chat applied " + activatedCount + " Skill(s)"
                : "Role Chat did not apply a relevant Skill", appliedMetadata));
    }

    private AgentEvent roleChatSkillEvent(AgentEvent question, long createTime,
                                          String contentPreview, Map<String, Object> metadata) {
        Map<String, Object> runtimePayload = new LinkedHashMap<>();
        runtimePayload.put("source", "knowledge_skills");
        runtimePayload.put("contentPreview", contentPreview);
        runtimePayload.put("metadata", metadata);
        AgentEvent event = copyEvent(question, "RUNTIME_OBSERVATION", "RUNNING",
            writePayload(Map.of("payload", runtimePayload)));
        event.setParentEventId(question.getEventId());
        event.setToolName("knowledge_skills");
        event.setCreateTime(createTime);
        return event;
    }

    /**
     * Performs the emit think event operation.
     *
     * @param question the question value
     * @param response the response value
     * @param modelStartedAt the model started at value
     * @param modelFinishedAt the model finished at value
     */
    private void emitThinkEvent(AgentEvent question,
                                InteractionResponse response,
                                long modelStartedAt,
                                long modelFinishedAt,
                                List<AgentEvent> events) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", response.getMode());
        payload.put("handler", metadataValue(response.getMetadata(), "handler"));
        payload.put("historyUsed", metadataValue(response.getMetadata(), "historyUsed"));
        payload.put("latencyMs", response.getLatencyMs());
        AgentEvent thinkEvent = copyEvent(question, "THINK", "RUNNING", writePayload(payload));
        thinkEvent.setParentEventId(question.getEventId());
        thinkEvent.setLatencyMs(Math.max(0L, modelFinishedAt - modelStartedAt));
        thinkEvent.setCreateTime(modelStartedAt);
        events.add(thinkEvent);
    }

    /**
     * Performs the emit planner events operation.
     *
     * @param question the question value
     * @param response the response value
     */
    @SuppressWarnings("unchecked")
    private void emitPlannerEvents(AgentEvent question, InteractionResponse response,
                                   List<AgentEvent> events) {
        List<Map<String, Object>> plannerSteps = plannerSteps(response);
        for (Map<String, Object> step : plannerSteps) {
            long plannedAt = longValue(step.get("plannedAt"), System.currentTimeMillis());
            Map<String, Object> planPayload = new LinkedHashMap<>();
            planPayload.put("step", step.get("step"));
            planPayload.put("action", step.get("action"));
            planPayload.put("toolName", step.get("toolName"));
            planPayload.put("reason", step.get("reason"));
            planPayload.put("answerPreview", step.get("answerPreview"));
            planPayload.put("observationCount", step.get("observationCount"));

            AgentEvent planEvent = copyEvent(question, "PLAN", "RUNNING", writePayload(planPayload));
            planEvent.setParentEventId(question.getEventId());
            planEvent.setToolName(stringValue(step.get("toolName")));
            planEvent.setCreateTime(plannedAt);
            events.add(planEvent);

            String reason = stringValue(step.get("reason"));
            String preview = stringValue(step.get("answerPreview"));
            if ((reason != null && !reason.isBlank()) || (preview != null && !preview.isBlank())) {
                Map<String, Object> thinkPayload = new LinkedHashMap<>();
                thinkPayload.put("step", step.get("step"));
                thinkPayload.put("reason", reason);
                thinkPayload.put("answerPreview", preview);
                thinkPayload.put("action", step.get("action"));
                AgentEvent thinkEvent = copyEvent(question, "THINK", "RUNNING", writePayload(thinkPayload));
                thinkEvent.setParentEventId(planEvent.getEventId());
                thinkEvent.setToolName(stringValue(step.get("toolName")));
                thinkEvent.setCreateTime(plannedAt);
                events.add(thinkEvent);
            }
        }
    }

    /**
     * Performs the emit tool events operation.
     *
     * @param question the question value
     * @param response the response value
     */
    private void emitToolEvents(AgentEvent question, InteractionResponse response,
                                List<AgentEvent> events) {
        List<InteractionToolTrace> traces = response.getToolTraces() == null ? List.of() : response.getToolTraces();
        for (InteractionToolTrace trace : traces) {
            long startedAt = trace.getStartedAt() == null ? System.currentTimeMillis() : trace.getStartedAt();
            long finishedAt = trace.getFinishedAt() == null ? startedAt : trace.getFinishedAt();

            AgentEvent waitToolEvent = copyEvent(question, "STATUS", "WAIT_TOOL", writePayload(Map.of(
                "message", "Agent task is waiting for tool execution",
                "toolName", trace.getToolName()
            )));
            waitToolEvent.setParentEventId(question.getEventId());
            waitToolEvent.setToolName(trace.getToolName());
            waitToolEvent.setCreateTime(startedAt);
            events.add(waitToolEvent);

            Map<String, Object> toolCallPayload = new LinkedHashMap<>();
            toolCallPayload.put("toolName", trace.getToolName());
            toolCallPayload.put("displayName", trace.getDisplayName());
            toolCallPayload.put("serviceId", trace.getServiceId());
            toolCallPayload.put("serviceName", trace.getServiceName());
            toolCallPayload.put("input", trace.getInput());
            toolCallPayload.put("runtime", trace.getRuntimeMetadata());
            AgentEvent toolCallEvent = copyEvent(question, "TOOL_CALL", "WAIT_TOOL", writePayload(toolCallPayload));
            toolCallEvent.setParentEventId(waitToolEvent.getEventId());
            toolCallEvent.setToolName(trace.getToolName());
            toolCallEvent.setCreateTime(startedAt);
            events.add(toolCallEvent);

            Map<String, Object> toolResultPayload = new LinkedHashMap<>();
            toolResultPayload.put("toolName", trace.getToolName());
            toolResultPayload.put("success", trace.isSuccess());
            toolResultPayload.put("output", trace.getOutput());
            toolResultPayload.put("errorMessage", trace.getErrorMessage());
            toolResultPayload.put("durationMs", trace.getDurationMs());
            toolResultPayload.put("runtime", trace.getRuntimeMetadata());
            AgentEvent toolResultEvent = copyEvent(
                question,
                "TOOL_RESULT",
                trace.isSuccess() ? "RUNNING" : "FAILED",
                writePayload(toolResultPayload)
            );
            toolResultEvent.setParentEventId(toolCallEvent.getEventId());
            toolResultEvent.setToolName(trace.getToolName());
            toolResultEvent.setLatencyMs(trace.getDurationMs());
            toolResultEvent.setErrorCode(trace.isSuccess() ? null : "TOOL_EXECUTION_FAILED");
            toolResultEvent.setCreateTime(finishedAt);
            events.add(toolResultEvent);
        }
    }

    private String eventLogPhase(AgentEvent event, AgentEvent question) {
        if (event == null || event.getType() == null) return "runtime";
        if ("PLAN".equalsIgnoreCase(event.getType())) return "plan";
        if ("TOOL_CALL".equalsIgnoreCase(event.getType())) return "tool_call";
        if ("TOOL_RESULT".equalsIgnoreCase(event.getType())) return "tool_result";
        if ("STATUS".equalsIgnoreCase(event.getType())
            && "WAIT_TOOL".equalsIgnoreCase(event.getStatus())) return "wait_tool";
        if ("THINK".equalsIgnoreCase(event.getType())
            && event.getParentEventId() != null
            && question != null
            && !event.getParentEventId().equals(question.getEventId())) return "planner_think";
        return "think";
    }

    /**
     * Performs the planner steps operation.
     *
     * @param response the response value
     * @return the operation result
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> plannerSteps(InteractionResponse response) {
        if (response == null || response.getMetadata() == null) {
            return List.of();
        }
        Object direct = response.getMetadata().get("plannerSteps");
        if (direct instanceof List<?> list) {
            return list.stream().filter(Map.class::isInstance).map(item -> (Map<String, Object>) item).toList();
        }
        Object agent = response.getMetadata().get("agent");
        if (agent instanceof Map<?, ?> agentMap) {
            Object nested = agentMap.get("plannerSteps");
            if (nested instanceof List<?> list) {
                return list.stream().filter(Map.class::isInstance).map(item -> (Map<String, Object>) item).toList();
            }
        }
        return List.of();
    }

    /**
     * Copies the event.
     *
     * @param source the source value
     * @param type the type value
     * @param status the status value
     * @param payload the payload value
     * @return the operation result
     */
    private AgentEvent copyEvent(AgentEvent source, String type, String status, String payload) {
        return AgentEvent.builder()
            .taskId(source.getTaskId())
            .runId(source.getRunId())
            .executionId(source.getExecutionId())
            .attemptId(source.getAttemptId())
            .eventScope(firstText(source.getEventScope(), "TASK"))
            .tenantId(source.getTenantId())
            .userId(source.getUserId())
            .agentId(source.getAgentId())
            .sessionId(source.getSessionId())
            .type(type)
            .status(status)
            .payload(payload)
            .build();
    }

    /**
     * Updates the latest.
     *
     * @param taskId the task id value
     * @param status the status value
     * @param answerSummary the answer summary value
     * @param errorMessage the error message value
     */
    @Transactional
    protected void updateLatest(String taskId, String status, String answerSummary, String errorMessage) {
        updateLatest(taskId, status, answerSummary, errorMessage, null);
    }

    @Transactional
    protected void updateLatest(String taskId, String status, String answerSummary, String errorMessage,
                                String finalNotificationJson) {
        for (int attempt = 1; attempt <= LATEST_STATE_OPTIMISTIC_RETRIES; attempt++) {
            Optional<AgentTaskLatestEntity> latest = latestRepository.findById(taskId);
            if (latest.isEmpty()) {
                return;
            }
            AgentTaskLatestEntity entity = latest.get();
            String currentStatus = normalizeStatus(entity.getStatus());
            if (TERMINAL_STATUSES.contains(currentStatus) && !currentStatus.equals(normalizeStatus(status))) {
                log.debug("Ignoring late Agent state after terminal outcome. taskId={} current={} requested={}",
                    taskId, currentStatus, status);
                return;
            }
            AgentTaskQueueCoordinator.ClaimedTask claim = activeDatabaseClaim.get();
            if (claim != null && claim.taskId().equals(taskId)
                && !claim.claimToken().equals(entity.getClaimToken())) {
                throw new StaleTaskClaimException(taskId);
            }
            entity.setStatus(status);
            entity.setCanonicalState(AgentExecutionState.fromWire(status).name());
            if (answerSummary != null) {
                entity.setAnswerSummary(answerSummary);
            }
            if (errorMessage != null) {
                entity.setErrorMessage(errorMessage);
            }
            if (finalNotificationJson != null) {
                entity.setFinalNotificationJson(finalNotificationJson);
            }
            entity.setUpdateTime(Instant.now());
            try {
                latestRepository.save(entity);
                return;
            } catch (ObjectOptimisticLockingFailureException conflict) {
                if (attempt == LATEST_STATE_OPTIMISTIC_RETRIES) {
                    throw conflict;
                }
                log.debug("Retrying Agent latest-state update after concurrent lease heartbeat. taskId={} status={} attempt={}",
                    taskId, status, attempt + 1);
            }
        }
    }

    private String finalNotificationPayload(ExecutionResultContract resultContract) {
        return finalNotificationPayload(resultContract, null);
    }

    private String finalNotificationPayload(ExecutionResultContract resultContract, InteractionResponse response) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", resultContract == null ? "" : resultContract.answerSummary());
        if (response != null && response.getMetadata() != null
                && response.getMetadata().get("sessionDelivery") instanceof Map<?,?> delivery
                && delivery.get("runId") instanceof String run && delivery.get("taskId") instanceof String task) {
            payload.put("sessionDelivery", Map.of("runId", run, "taskId", task));
        }
        payload.put("references", resultContract == null ? List.of() : resultContract.citations());
        if (resultContract != null && resultContract.uiResponse() != null
                && resultContract.uiResponse().visualReport() instanceof Map<?, ?> visual
                && visual.get("htmlReport") instanceof Map<?, ?> archive
                && "runtime_html_report.v1".equals(archive.get("schemaVersion"))
                && archive.get("entryFileId") instanceof String fileId
                && archive.get("taskId") instanceof String archiveTask
                && archive.get("runId") instanceof String archiveRun
                && archive.get("entryPath") instanceof String entryPath) {
            payload.put("reportArchive", Map.of("schemaVersion", "runtime_html_report.v1",
                "entryFileId", fileId, "taskId", archiveTask, "runId", archiveRun, "entryPath", entryPath));
        }
        return writePayload(payload);
    }

    /**
     * Performs the queue question operation.
     *
     * @param latest the latest value
     * @param request the request value
     */
    private AgentTaskLatestEntity queueQuestion(AgentTaskLatestEntity latest, AgentTaskSubmitRequest request) {
        return queueQuestion(latest, request, true);
    }

    /**
     * Performs the queue question operation.
     *
     * @param latest the latest value
     * @param request the request value
     * @param persistQuestionEvent the persist question event value
     */
    private AgentTaskLatestEntity queueQuestion(AgentTaskLatestEntity latest,
                                                AgentTaskSubmitRequest request,
                                                boolean persistQuestionEvent) {
        String requestPayload = writePayload(new AgentTaskPayload(request));
        latest.setRequestPayloadJson(requestPayload);
        AgentEvent question = AgentEvent.builder()
            .taskId(latest.getTaskId())
            .runId(latest.getExecutionAttemptId())
            .executionId(latest.getExecutionId())
            .attemptId(latest.getExecutionAttemptId())
            .eventScope("TASK")
            .tenantId(latest.getTenantId())
            .userId(latest.getUserId())
            .agentId(latest.getAgentId())
            .sessionId(latest.getSessionId())
            .type("QUESTION")
            .status("PENDING")
            .payload(requestPayload)
            .build();
        question.setSequence(nextSequence(question));
        if (persistQuestionEvent) {
            eventStore.save(question);
        }
        latest.setStatus("PENDING");
        latest.setCanonicalState(AgentExecutionState.SUBMITTED.name());
        latest.setAvailableAt(Instant.now());
        latest.setClaimWorkerId(null);
        latest.setClaimToken(null);
        latest.setHeartbeatAt(null);
        latest.setLeaseExpiresAt(null);
        if (!databaseQueueEnabled()) {
            // PENDING rows remain durable in local-queue mode, but must not be visible to
            // database workers belonging to another deployment that shares the database.
            latest.setRequiredWorkerVersion(IN_PROCESS_WORKER_VERSION);
        } else if (latest.getRequiredWorkerVersion() == null || latest.getRequiredWorkerVersion().isBlank()) {
            String version = properties.getWorkerVersion();
            latest.setRequiredWorkerVersion(version == null || version.isBlank() ? "1.0" : version.trim());
        }
        AgentTaskLatestEntity queued = saveTask(latest);
        if (databaseQueueEnabled()) {
            try {
                dispatchPersistentTasks();
            } catch (RuntimeException ex) {
                // The durable PENDING row is authoritative. The scheduled poller
                // will retry dispatch, so a transient dispatch failure must not
                // turn a successfully accepted submission into a client error.
                log.warn("Deferred database Agent dispatch after submission. taskId={} error={}",
                    latest.getTaskId(), ex.getMessage());
            }
            return queued;
        }
        eventBus.publish(question);
        startWorkers(latest.getTenantId());
        return queued;
    }

    private AgentTaskLatestEntity saveTask(AgentTaskLatestEntity task) {
        AgentTaskLatestEntity saved = latestRepository.save(task);
        return saved == null ? task : saved;
    }

    public synchronized int dispatchPersistentTasks() {
        if (!databaseQueueEnabled() || stopping || !persistentTaskDispatchReady) {
            return 0;
        }
        // A queued Runnable cannot renew its lease. Leave excess work in the durable queue
        // until a local worker is free, rather than consuming retries before execution starts.
        int availableWorkers = Math.max(1, taskExecutor.getCorePoolSize()) - databaseWorkersInFlight.get();
        if (availableWorkers <= 0) {
            return 0;
        }
        List<AgentTaskQueueCoordinator.ClaimedTask> claims =
            queueCoordinator.claimAvailable(DATABASE_WORKER_ID, availableWorkers);
        int submitted = 0;
        for (AgentTaskQueueCoordinator.ClaimedTask claim : claims) {
            databaseWorkersInFlight.incrementAndGet();
            try {
                taskExecutor.submit(() -> {
                    try {
                        executeDatabaseClaim(claim);
                    } finally {
                        databaseWorkersInFlight.decrementAndGet();
                    }
                });
                submitted++;
            } catch (RuntimeException rejected) {
                databaseWorkersInFlight.decrementAndGet();
                queueCoordinator.requeueRejectedClaim(claim, "local worker executor rejected database claim");
                log.warn("Requeued database Agent claim after local executor rejection. taskId={} error={}",
                    claim.taskId(), rejected.getMessage());
            }
        }
        return submitted;
    }

    /** Opens durable task dispatch after runtime capabilities have been fully registered. */
    public void activatePersistentTaskDispatch() {
        persistentTaskDispatchReady = true;
        log.info("Agent persistent task dispatch activated after runtime capability bootstrap");
    }

    public int recoverExpiredDatabaseClaims() {
        return databaseQueueEnabled() ? queueCoordinator.recoverExpiredClaims() : 0;
    }

    public int reconcileDatabaseQueueQuotas() {
        return databaseQueueEnabled() ? queueCoordinator.reconcileQuotaCounters() : 0;
    }

    private void executeDatabaseClaim(AgentTaskQueueCoordinator.ClaimedTask claim) {
        var revoked = new java.util.concurrent.atomic.AtomicBoolean();
        long heartbeatMs = databaseHeartbeatIntervalMs(properties);
        ScheduledFuture<?> heartbeat = DATABASE_HEARTBEATS.scheduleAtFixedRate(() -> {
            try {
                if (!queueCoordinator.heartbeat(claim)) {
                    // Revoke this lease only: a newer owner may have the same task id.
                    revoked.set(true);
                }
            } catch (RuntimeException ex) {
                log.warn("Agent database claim heartbeat failed. taskId={} workerId={} error={}",
                    claim.taskId(), claim.workerId(), ex.getMessage());
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        activeDatabaseClaim.set(claim);
        revokedDatabaseClaim.set(revoked);
        try {
            AgentTaskLatestEntity task = latestRepository.findById(claim.taskId())
                .orElseThrow(() -> new IllegalStateException("Claimed Agent task not found: " + claim.taskId()));
            AgentEvent question = loadQuestionEvent(task);
            handleQuestion(question);
        } finally {
            heartbeat.cancel(false);
            try {
                queueCoordinator.finish(claim);
            } finally {
                activeDatabaseClaim.remove();
                revokedDatabaseClaim.remove();
            }
        }
    }

    static long databaseHeartbeatIntervalMs(AgentTaskProperties properties) {
        long leaseMs = Math.max(1_000L, properties.getWorkerLeaseMs());
        long configuredHeartbeatMs = Math.max(250L, properties.getWorkerHeartbeatMs());
        // Keep at least four renewal opportunities inside one lease. This absorbs scheduler,
        // database and JVM pauses without falsely recovering a worker blocked on model I/O.
        return Math.min(configuredHeartbeatMs, Math.max(250L, leaseMs / 4L));
    }

    private boolean databaseClaimStillOwned(String taskId) {
        AgentTaskQueueCoordinator.ClaimedTask claim = activeDatabaseClaim.get();
        if (claim == null || !claim.taskId().equals(taskId)) {
            return true;
        }
        return latestRepository.findById(taskId)
            .map(task -> claim.claimToken().equals(task.getClaimToken()))
            .orElse(false);
    }

    private static final class StaleTaskClaimException extends CancellationException {
        private StaleTaskClaimException(String taskId) {
            super("Database claim is no longer owned for task " + taskId);
        }
    }

    private boolean databaseQueueEnabled() {
        return properties.isDatabaseQueueEnabled() && queueCoordinator != null;
    }

    private void applyWorkerRequirements(AgentTaskLatestEntity latest, AgentTaskSubmitRequest request) {
        if (request == null || request.getToolInput() == null) {
            return;
        }
        Object version = request.getToolInput().get("requiredWorkerVersion");
        Object capabilities = request.getToolInput().get("requiredWorkerCapabilities");
        if (version != null && !String.valueOf(version).isBlank()) {
            latest.setRequiredWorkerVersion(String.valueOf(version).trim());
        }
        if (capabilities instanceof Collection<?> values) {
            latest.setRequiredWorkerCapabilities(values.stream().map(String::valueOf)
                .map(String::trim).filter(value -> !value.isBlank()).distinct()
                .collect(java.util.stream.Collectors.joining(",")));
        } else if (capabilities != null && !String.valueOf(capabilities).isBlank()) {
            latest.setRequiredWorkerCapabilities(String.valueOf(capabilities).trim());
        }
    }

    /**
     * Loads the question payload.
     *
     * @param task the task value
     * @return the operation result
     */
    private AgentTaskPayload loadQuestionPayload(AgentTaskLatestEntity task) {
        return readPayload(loadQuestionEvent(task));
    }

    /**
     * Loads the question event.
     *
     * @param task the task value
     * @return the operation result
     */
    private AgentEvent loadQuestionEvent(AgentTaskLatestEntity task) {
        if (task.getParentAttemptId() != null) {
            var question = eventStore.findQuestionForAttempt(task.getTenantId(), task.getSessionId(),
                task.getTaskId(), task.getExecutionAttemptId());
            if (question.isPresent()) return currentQuestionEvent(task, question.get());
        }
        return eventStore.findFirstByTaskAndType(task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION")
            .map(original -> currentQuestionEvent(task, original))
            .orElseGet(() -> restoreQuestionEvent(task));
    }

    private AgentEvent currentQuestionEvent(AgentTaskLatestEntity task, AgentEvent original) {
        String payload = task.getRequestPayloadJson();
        if (payload == null || payload.isBlank()) {
            return original;
        }
        return AgentEvent.builder()
            .eventId(original.getEventId())
            .taskId(original.getTaskId())
            .runId(task.getExecutionAttemptId())
            .executionId(task.getExecutionId())
            .attemptId(task.getExecutionAttemptId())
            .eventScope(firstText(original.getEventScope(), "TASK"))
            .tenantId(original.getTenantId())
            .userId(original.getUserId())
            .agentId(original.getAgentId())
            .sessionId(original.getSessionId())
            .parentEventId(original.getParentEventId())
            .sequence(original.getSequence())
            .type(original.getType())
            .status(original.getStatus())
            .payload(payload)
            .createTime(original.getCreateTime())
            .build();
    }

    private AgentEvent restoreQuestionEvent(AgentTaskLatestEntity task) {
        String payload = task.getRequestPayloadJson();
        if (payload == null || payload.isBlank()) {
            payload = legacyRecoveryPayload(task);
            task.setRequestPayloadJson(payload);
            latestRepository.save(task);
        }
        AgentEvent restored = AgentEvent.builder()
            .taskId(task.getTaskId())
            .runId(task.getExecutionAttemptId())
            .executionId(task.getExecutionId())
            .attemptId(task.getExecutionAttemptId())
            .eventScope("TASK")
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("QUESTION")
            .status("PENDING")
            .payload(payload)
            .build();
        restored.setSequence(nextSequence(restored));
        eventStore.save(restored);
        log.warn("Restored missing QUESTION event from relational task snapshot: taskId={} tenantId={} sessionId={}",
            task.getTaskId(), task.getTenantId(), task.getSessionId());
        return restored;
    }

    private String legacyRecoveryPayload(AgentTaskLatestEntity task) {
        if (task.getQuestion() == null || task.getQuestion().isBlank()) {
            throw new IllegalStateException("Question payload not found for task: " + task.getTaskId());
        }
        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setTenantId(task.getTenantId());
        request.setUserId(task.getUserId());
        request.setAgentId(task.getAgentId());
        request.setSkillId(task.getAgentId());
        request.setSessionId(task.getSessionId());
        request.setQuery(task.getQuestion());
        request.setMode("agent_chat");
        return writePayload(new AgentTaskPayload(request));
    }

    /**
     * Reads the payload.
     *
     * @param event the event value
     * @return the operation result
     */
    private AgentTaskPayload readPayload(AgentEvent event) {
        try {
            return objectMapper.readValue(event.getPayload(), AgentTaskPayload.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize agent task payload", ex);
        }
    }

    /**
     * Returns the task for tenant.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return the task for tenant
     */
    private AgentTaskLatestEntity getTaskForTenant(String tenantId, String taskId) {
        String normalizedTenant = requireTenant(tenantId);
        AgentTaskLatestEntity task = latestRepository.findById(taskId)
            .orElseThrow(() -> new IllegalArgumentException("Task not found: " + taskId));
        if (!normalizedTenant.equals(task.getTenantId())) {
            throw new IllegalArgumentException("Task not found for tenant: " + taskId);
        }
        return task;
    }

    /**
     * Performs the next sequence operation.
     *
     * @param event the event value
     * @return the operation result
     */
    private long nextSequence(AgentEvent event) {
        return eventStore.nextSequence(event.getTenantId(), event.getSessionId(), event.getTaskId());
    }

    /**
     * Performs the next sequence operation.
     *
     * @param task the task value
     * @return the operation result
     */
    private long nextSequence(AgentTaskLatestEntity task) {
        return eventStore.nextSequence(task.getTenantId(), task.getSessionId(), task.getTaskId());
    }

    /**
     * Returns whether reconcile latest task state.
     *
     * @param task the task value
     * @return whether the condition is satisfied
     */
    private boolean reconcileLatestTaskState(AgentTaskLatestEntity task) {
        if (TERMINAL_STATUSES.contains(normalizeStatus(task.getStatus()))) return false;
        List<AgentEvent> events = eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE);
        if (events.isEmpty()) {
            return false;
        }
        AgentEvent terminalEvent = findLatestTerminalEvent(events);
        if (terminalEvent == null) {
            return false;
        }
        String derivedStatus = normalizeStatus(terminalEvent.getStatus());
        if (!TERMINAL_STATUSES.contains(derivedStatus)) {
            return false;
        }
        if (Objects.equals(derivedStatus, normalizeStatus(task.getStatus()))) {
            return false;
        }

        String answerSummary = null;
        String errorMessage = null;
        if ("SUCCESS".equals(derivedStatus)) {
            answerSummary = findLatestEvent(events, "ANSWER")
                .map(this::extractAnswerSummary)
                .orElse(task.getAnswerSummary());
            errorMessage = "";
        } else if ("FAILED".equals(derivedStatus)) {
            errorMessage = extractErrorMessage(terminalEvent);
        } else if (List.of("CANCELLED", "REJECTED", "TIMEOUT_CANCELLED", "KILLED").contains(derivedStatus)) {
            errorMessage = extractErrorMessage(terminalEvent);
            if (errorMessage == null || errorMessage.isBlank()) {
                errorMessage = "Task " + derivedStatus.toLowerCase().replace('_', ' ');
            }
        }

        updateLatest(task.getTaskId(), derivedStatus, answerSummary, errorMessage);
        return true;
    }

    /**
     * Finds the latest terminal event.
     *
     * @param events the events value
     * @return the matching latest terminal event
     */
    private AgentEvent findLatestTerminalEvent(List<AgentEvent> events) {
        return events.stream()
            .filter(this::isTerminalTaskEvent)
            .reduce((previous, current) -> current)
            .orElse(null);
    }

    /**
     * Tool failures remain step-level evidence. They must not become task terminal
     * events merely because their status is FAILED.
     */
    private boolean isTerminalTaskEvent(AgentEvent event) {
        if (event == null) {
            return false;
        }
        String type = normalizeStatus(event.getType());
        if (List.of("ANSWER", "RESULT", "ERROR", "COMPLETE", "RUNTIME_FAILED", "RUNTIME_CANCELLED")
            .contains(type)) {
            return true;
        }
        return "STATUS".equals(type)
            && TERMINAL_STATUSES.contains(normalizeStatus(event.getStatus()));
    }

    /**
     * Finds the latest event.
     *
     * @param events the events value
     * @param type the type value
     * @return the matching latest event
     */
    private Optional<AgentEvent> findLatestEvent(List<AgentEvent> events, String type) {
        if (type == null || type.isBlank()) {
            return Optional.empty();
        }
        return events.stream()
            .filter(event -> type.equalsIgnoreCase(event.getType()))
            .reduce((previous, current) -> current);
    }

    /**
     * Performs the extract answer summary operation.
     *
     * @param event the event value
     * @return the operation result
     */
    private String extractAnswerSummary(AgentEvent event) {
        if (event == null || event.getPayload() == null || event.getPayload().isBlank()) {
            return "";
        }
        try {
            return objectMapper.readTree(event.getPayload()).path("answer").asText("");
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize answer payload", ex);
        }
    }

    /**
     * Performs the extract error message operation.
     *
     * @param event the event value
     * @return the operation result
     */
    private String extractErrorMessage(AgentEvent event) {
        if (event == null) {
            return "";
        }
        String payload = event.getPayload();
        if (payload == null || payload.isBlank()) {
            return firstText(event.getErrorCode(), "");
        }
        try {
            String message = objectMapper.readTree(payload).path("message").asText("");
            if (!message.isBlank()) {
                return message;
            }
            return objectMapper.readTree(payload).path("error").asText(firstText(event.getErrorCode(), ""));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize error payload", ex);
        }
    }

    /**
     * Resolves the answer time.
     *
     * @param response the response value
     * @param fallbackTime the fallback time value
     * @return the resolved answer time
     */
    private long resolveAnswerTime(InteractionResponse response, long fallbackTime) {
        if (response != null && response.getTimestamp() != null && response.getTimestamp() > 0) {
            return response.getTimestamp();
        }
        return fallbackTime;
    }

    /**
     * Performs the metadata value operation.
     *
     * @param metadata the metadata value
     * @param key the key value
     * @return the operation result
     */
    private Object metadataValue(Map<String, Object> metadata, String key) {
        if (metadata == null || key == null || key.isBlank()) {
            return null;
        }
        if (metadata.containsKey(key)) {
            return metadata.get(key);
        }
        Object agent = metadata.get("agent");
        if (agent instanceof Map<?, ?> agentMap) {
            return agentMap.get(key);
        }
        return null;
    }

    /**
     * Performs the long value operation.
     *
     * @param value the value value
     * @param fallback the fallback value
     * @return the operation result
     */
    private long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private long longValue(Long value) {
        return value == null ? 0L : value;
    }

    private double percentage(long numerator, long denominator) {
        if (denominator <= 0) {
            return 0D;
        }
        return Math.round(((double) numerator * 10000D) / (double) denominator) / 100D;
    }

    private AgentEffectAnalytics.AgentMetric toAgentMetric(AgentTaskLatestRepository.AgentDiscoveryAggregate aggregate) {
        long totalTasks = longValue(aggregate.getTotalTasks());
        long failedTasks = longValue(aggregate.getFailedTasks());
        long feedbackTasks = longValue(aggregate.getFeedbackTasks());
        long usefulTasks = longValue(aggregate.getUsefulTasks());
        long adoptedTasks = longValue(aggregate.getAdoptedTasks());
        long resolvedTasks = longValue(aggregate.getResolvedTasks());
        return new AgentEffectAnalytics.AgentMetric(
            firstText(aggregate.getAgentId(), "default-agent"),
            totalTasks,
            longValue(aggregate.getSuccessTasks()),
            failedTasks,
            feedbackTasks,
            usefulTasks,
            adoptedTasks,
            resolvedTasks,
            percentage(usefulTasks, feedbackTasks),
            percentage(adoptedTasks, feedbackTasks),
            percentage(resolvedTasks, feedbackTasks),
            percentage(failedTasks, totalTasks)
        );
    }

    private String normalizeFeedbackReason(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase().replace('-', '_');
        return switch (normalized) {
            case "answer_correct",
                 "steps_clear",
                 "tool_result_accurate",
                 "environment_mismatch",
                 "answer_incomplete",
                 "tool_call_error",
                 "knowledge_outdated",
                 "other" -> normalized;
            default -> "other";
        };
    }

    private String feedbackReasonLabel(String value) {
        String normalized = normalizeFeedbackReason(value);
        if (normalized == null) {
            return "其他";
        }
        return switch (normalized) {
            case "answer_correct" -> "答案正确";
            case "steps_clear" -> "步骤清晰";
            case "tool_result_accurate" -> "工具结果准确";
            case "environment_mismatch" -> "环境不匹配";
            case "answer_incomplete" -> "回答不完整";
            case "tool_call_error" -> "工具调用错误";
            case "knowledge_outdated" -> "知识库内容过期";
            default -> "其他";
        };
    }

    /**
     * Performs the string value operation.
     *
     * @param value the value value
     * @return the operation result
     */
    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private void logAgentTaskEvent(String phase, AgentEvent event) {
        if (event == null) {
            return;
        }
        log.info("agentTaskStepLog phase={} taskId={} tenantId={} sessionId={} sequence={} type={} status={} toolName={} latencyMs={} payload=\n{}",
            phase,
            event.getTaskId(),
            event.getTenantId(),
            event.getSessionId(),
            event.getSequence(),
            event.getType(),
            event.getStatus(),
            event.getToolName(),
            event.getLatencyMs(),
            ToolLogSummarizer.summarize(event.getPayload()));
    }

    /**
     * Returns whether is cancelled.
     *
     * @param taskId the task id value
     * @return whether the condition is satisfied
     */
    private boolean isCancelled(String taskId) {
        var revoked = revokedDatabaseClaim.get();
        return (revoked != null && revoked.get()) || cancellationRegistry.isCancelled(taskId) || latestRepository.findById(taskId)
            .map(AgentTaskLatestEntity::getStatus)
            .map(this::normalizeStatus)
            .filter(TERMINAL_STATUSES::contains)
            .isPresent();
    }

    /**
     * Returns whether requires confirmation.
     *
     * @param response the response value
     * @return whether the condition is satisfied
     */
    private boolean requiresConfirmation(InteractionResponse response) {
        if (response == null) {
            return false;
        }
        if (Boolean.TRUE.equals(metadataValue(response.getMetadata(), "confirmationRequired"))) {
            return true;
        }
        List<InteractionToolTrace> traces = response.getToolTraces() == null ? List.of() : response.getToolTraces();
        return traces.stream().anyMatch(trace -> {
            Map<String, Object> runtime = trace.getRuntimeMetadata();
            Object outcome = runtime == null ? null : runtime.get("outcome");
            return "confirmation_required".equalsIgnoreCase(String.valueOf(outcome));
        });
    }

    /**
     * Normalizes the normalize.
     *
     * @param request the request value
     * @return the operation result
     */
    private AgentTaskSubmitRequest normalize(AgentTaskSubmitRequest request) {
        request.setTenantId(requireTenant(request.getTenantId()));
        request.setIdempotencyKey(normalizeIdempotencyKey(request.getIdempotencyKey()));
        request.setUserId(firstText(request.getUserId(), "anonymous"));
        request.setSessionId(firstText(request.getSessionId(), AgentTaskIds.sessionId(
            request.getTenantId(), request.getIdempotencyKey())));
        request.setRequestSource("AGENT_API".equalsIgnoreCase(request.getRequestSource())
            ? "AGENT_API" : "interactive_chat".equals(request.getRequestSource()) ? "interactive_chat" : "PLATFORM_UI");
        request.setMode(firstText(request.getMode(), "agent_chat"));
        if (request.getSkillId() == null || request.getSkillId().isBlank()) {
            request.setSkillId(request.getAgentId());
        }
        return request;
    }

    private String normalizeIdempotencyKey(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.length() > 128) {
            throw new IllegalArgumentException("Idempotency key must not exceed 128 characters");
        }
        return normalized;
    }

    private String idempotentTaskId(String tenantId, String idempotencyKey) {
        return AgentTaskIds.taskId(tenantId, idempotencyKey);
    }

    private void assertSameIdempotentRequest(AgentTaskLatestEntity existing,
                                             AgentTaskSubmitRequest request) {
        String initialQuestion = existing.getParentAttemptId() == null ? existing.getQuestion()
            : eventStore.findFirstByTaskAndType(existing.getTenantId(), existing.getSessionId(), existing.getTaskId(), "QUESTION")
                .map(event -> readPayload(event).getRequest().getQuery()).orElse(existing.getQuestion());
        boolean sameRequest = Objects.equals(existing.getTenantId(), request.getTenantId())
            && Objects.equals(existing.getUserId(), request.getUserId())
            && Objects.equals(existing.getAgentId(), request.getAgentId())
            && Objects.equals(existing.getSessionId(), request.getSessionId())
            && Objects.equals(initialQuestion, request.getQuery());
        if (!sameRequest) {
            throw new IllegalArgumentException(
                "Idempotency key is already bound to a different Agent task request");
        }
    }

    /**
     * Validates the validate.
     *
     * @param request the request value
     */
    private void validate(AgentTaskSubmitRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Task request cannot be null");
        }
        if (request.getQuery() == null || request.getQuery().isBlank()) {
            throw new IllegalArgumentException("Query cannot be empty");
        }
    }

    /**
     * Writes the payload.
     *
     * @param value the value value
     * @return the operation result
     */
    private String writePayload(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize agent event payload", ex);
        }
    }

    private ExecutionResultContract compileExecutionResult(InteractionResponse response) {
        String answer = response == null ? "" : firstText(response.getAnswer(), "");
        Map<String, Object> metadata = response == null ? Map.of() : asStringMap(response.getMetadata());
        Map<String, Object> agentMetadata = asStringMap(metadata.get("agent"));
        boolean modelNativeV2 = com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(agentMetadata);
        boolean unpublishedV2 = modelNativeV2 && !("DELIVERED".equals(agentMetadata.get("publicationState"))
            && com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.finalDeclared(agentMetadata));
        Map<String, Object> fallback = asStringMap(metadata.get("analysisFallback"));
        boolean recoveredAnswer = "DELIVERED".equals(fallback.get("userAnswerStatus"));
        if (unpublishedV2 && fallback.isEmpty()) answer = "";
        boolean fatalExecutionBlocked = booleanValue(firstPresent(
            agentMetadata.get("fatalExecutionBlocked"),
            agentMetadata.get("mandatoryWorkflowBlocked")
        ));
        boolean hasAnswer = !answer.isBlank();
        boolean hasSources = response != null && response.getSources() != null && !response.getSources().isEmpty();
        boolean hasToolOutput = response != null && response.getToolTraces() != null && !response.getToolTraces().isEmpty();
        boolean hasFailedToolOutput = response != null && response.getToolTraces() != null
            && response.getToolTraces().stream().anyMatch(trace -> trace != null && !trace.isSuccess());
        boolean hasObservations = metadataList(response == null ? null : response.getMetadata(), "observations");
        boolean hasSuccessfulTool = hasToolOutput && response.getToolTraces().stream()
            .anyMatch(trace -> trace != null && trace.isSuccess());
        boolean hasArtifact = hasAnswer || hasSources || hasSuccessfulTool || hasObservations;
        String explicitTerminalStatus = explicitExecutionTerminalStatus(response, agentMetadata);
        String workflowStatus = workflowOutcomeStatus(metadata);
        String projectedPublicStatus = normalizeStatus(firstTextValue(
            agentMetadata.get("publicStatus"),
            valueAt(agentMetadata, "outcomeProjection", "publicStatus")
        ));
        boolean budgetExhausted = "TIME_BUDGET_EXHAUSTED".equals(explicitTerminalStatus)
            || "MODEL_BUDGET_EXHAUSTED".equals(explicitTerminalStatus);
        boolean nativeDeliveryFailed = "NATIVE_ANALYSIS_DELIVERY_FAILED".equals(
            normalizeStatus(firstTextValue(agentMetadata.get("stopReason"))));
        String status = recoveredAnswer ? "PARTIAL_SUCCESS" : !fallback.isEmpty() || nativeDeliveryFailed ? "FAILED" : budgetExhausted
            ? explicitTerminalStatus
            : workflowStatus != null ? workflowStatus
            : explicitTerminalStatus != null ? explicitTerminalStatus
            : (TERMINAL_STATUSES.contains(projectedPublicStatus)
                ? projectedPublicStatus
                : ((fatalExecutionBlocked || hasFailedToolOutput) && hasArtifact
                ? "PARTIAL_SUCCESS"
                : (fatalExecutionBlocked ? "FAILED"
                    : (hasAnswer ? "SUCCESS" : (hasArtifact ? "PARTIAL" : "NO_PRESENTABLE_RESULT")))));
        if (budgetExhausted && hasArtifact && !unpublishedV2 && fallback.isEmpty() && !nativeDeliveryFailed
                && !fatalExecutionBlocked && !"FAILED".equals(workflowStatus)
                && !"NO_PRESENTABLE_RESULT".equals(projectedPublicStatus) && !"EMPTY".equals(projectedPublicStatus)) {
            status = "PARTIAL_SUCCESS";
        }
        String message = switch (status) {
            case "SUCCESS" -> "Agent task completed";
            case "FAILED" -> "Agent task failed before required tool workflow completed";
            case "PARTIAL", "PARTIAL_SUCCESS" -> "Agent task completed with partial result";
            case "INPUT_REQUIRED" -> "Agent task requires clarification";
            case "TIME_BUDGET_EXHAUSTED" -> "Agent diagnostic execution time budget exhausted";
            case "MODEL_BUDGET_EXHAUSTED" -> "Agent model invocation budget exhausted";
            case "EMPTY", "NO_PRESENTABLE_RESULT" -> "Agent task completed without displayable result";
            default -> "Agent task completed";
        };
        String displayAnswer = switch (status) {
            case "SUCCESS" -> answer;
            case "FAILED" -> answer.isBlank() || answer.equals(agentMetadata.get("errorMessage"))
                || "Analysis report delivery failed.".equals(answer) ? FAILURE_NOTICE : answer;
            case "PARTIAL", "PARTIAL_SUCCESS" -> firstText(answer, "本次诊断已获得部分工具结果；已保留成功证据和失败记录。");
            case "TIME_BUDGET_EXHAUSTED" -> firstText(answer, "诊断总执行时间已达到上限；已完成的工具证据和失败记录均已保留。");
            case "MODEL_BUDGET_EXHAUSTED" -> firstText(answer, "模型调用预算已耗尽；已返回运行时根据工具证据生成的确定性执行清单。");
            case "EMPTY", "NO_PRESENTABLE_RESULT" -> firstText(answer, "执行已结束，但结果整理失败。请查看已保留的工具轨迹和结构化证据。");
            default -> answer;
        };
        // Keep legacy public status consumers compatible; show execution facts rather than
        // treating the model's intentional non-publication as a report assembly failure.
        if (unpublishedV2 && fallback.isEmpty()) {
            String reason = String.valueOf(agentMetadata.getOrDefault("executionStopReason", ""));
            String action = String.valueOf(asStringMap(agentMetadata.get("modelDecision")).getOrDefault("action", ""));
            displayAnswer = "MODEL_DECISION".equals(reason) && List.of("COMPLETE", "PARTIAL_COMPLETE").contains(action)
                ? "模型已完成" + ("PARTIAL_COMPLETE".equals(action) ? "限定范围" : "") + "分析；内容及模型声明已保留，模型未声明最终回答。"
                : "WAIT_UNSUPPORTED".equals(reason) ? "模型请求等待；当前执行器尚不支持自动等待恢复，内容和执行记录已保留。"
                : "分析执行已停止；内容、模型声明和停止原因已保留。";
            message = "Model analysis execution ended without publication: " + reason;
        }
        Map<String, Object> flags = new LinkedHashMap<>();
        if (!fallback.isEmpty()) flags.put("analysisFallback", fallback);
        if (budgetExhausted) flags.put("stopReason", explicitTerminalStatus);
        flags.put("hasAnswer", hasAnswer);
        flags.put("hasInsight", hasAnswer && !fatalExecutionBlocked
            && List.of("SUCCESS", "PARTIAL", "PARTIAL_SUCCESS").contains(status));
        flags.put("hasToolOutput", hasToolOutput);
        flags.put("hasSources", hasSources);
        flags.put("hasArtifact", hasArtifact);
        if (modelNativeV2) {
            for (String key : List.of("modelAnalysisProtocol", "modelDecision", "executionState", "executionStopReason", "publicationState",
                "modelPublicationRequest", "modelEvidenceSnapshotRef", "modelOutput"))
                if (agentMetadata.containsKey(key)) flags.put(key, agentMetadata.get(key));
        }
        Map<String, Object> reasoningPayload = evidenceReasoningPayload(response, answer);
        UiResponseContract uiResponse = uiResponse(status, displayAnswer, response, reasoningPayload);
        Map<String, Object> debug = debugPayload(response, reasoningPayload);
        return new ExecutionResultContract(status, message, flags, uiResponse, debug);
    }

    private String workflowOutcomeStatus(Map<String, Object> metadata) {
        Object raw = metadata.get(com.chatchat.common.runtime.capability.WorkflowOutcome.METADATA_KEY);
        if (raw == null) return null;
        try {
            var outcome = raw instanceof com.chatchat.common.runtime.capability.WorkflowOutcome value ? value
                : objectMapper.convertValue(raw, com.chatchat.common.runtime.capability.WorkflowOutcome.class);
            return outcome.publicStatus();
        } catch (IllegalArgumentException invalid) {
            // A malformed runtime result must never fall through to answer-text success.
            return "FAILED";
        }
    }

    private String explicitExecutionTerminalStatus(InteractionResponse response,
                                                   Map<String, Object> agentMetadata) {
        String stopReason = normalizeStatus(firstTextValue(
            agentMetadata == null ? null : agentMetadata.get("stopReason"),
            agentMetadata == null ? null : agentMetadata.get("executionStatus")
        ));
        if (stopReason.contains("TIME_BUDGET") || stopReason.contains("TIMED_OUT") || "DEADLINE_EXCEEDED".equals(stopReason)) {
            return "TIME_BUDGET_EXHAUSTED";
        }
        if (stopReason.contains("MODEL_BUDGET")) {
            return "MODEL_BUDGET_EXHAUSTED";
        }
        List<InteractionToolTrace> traces = response == null || response.getToolTraces() == null
            ? List.of()
            : response.getToolTraces();
        for (int index = traces.size() - 1; index >= 0; index--) {
            InteractionToolTrace trace = traces.get(index);
            Map<String, Object> runtime = trace == null || trace.getRuntimeMetadata() == null
                ? Map.of()
                : trace.getRuntimeMetadata();
            String status = normalizeStatus(firstTextValue(
                runtime.get("executionStatus"),
                runtime.get("outcome")
            ));
            if (List.of(
                "PARTIAL_SUCCESS", "TIME_BUDGET_EXHAUSTED",
                "MODEL_BUDGET_EXHAUSTED", "NO_PRESENTABLE_RESULT"
            ).contains(status)) {
                return status;
            }
        }
        return null;
    }

    private static final String FAILURE_NOTICE = "本次任务未能完成，请稍后再试。";

    private ExecutionResultContract compileFailureResult(String message, String errorCode) {
        String normalizedError = firstText(message, "Agent task failed");
        String normalizedCode = firstText(errorCode, "AGENT_TASK_FAILED");
        String answer = FAILURE_NOTICE;
        Map<String, Object> flags = new LinkedHashMap<>();
        flags.put("hasAnswer", true);
        flags.put("hasInsight", false);
        flags.put("hasToolOutput", false);
        flags.put("hasSources", false);
        flags.put("hasArtifact", false);
        UiResponseContract uiResponse = new UiResponseContract(
            "ui_response_v2",
            "FAILED",
            answer,
            "",
            List.of(),
            List.of(),
            null,
            "",
            Map.of("type", "none"),
            null,
            null,
            null
        );
        Map<String, Object> debug = new LinkedHashMap<>();
        debug.put("errorCode", normalizedCode);
        debug.put("errorMessage", normalizedError);
        return new ExecutionResultContract(
            "FAILED",
            FAILURE_NOTICE,
            flags,
            uiResponse,
            debug
        );
    }

    private UiResponseContract uiResponse(String status,
                                          String fallbackAnswer,
                                          InteractionResponse response,
                                          Map<String, Object> reasoningPayload) {
        Map<String, Object> result = asStringMap(reasoningPayload.get("result"));
        Map<String, Object> responseMetadata = response == null
            ? Map.of() : asStringMap(response.getMetadata());
        Object visualizationSpec = ExecutionResultContract.visualizationSpec(response == null ? null : response.getMetadata());
        String evidenceSummary = firstTextValue(
            result.get("evidenceSummary"),
            reasoningPayload.get("evidenceSummary"),
            ""
        );
        List<Map<String, Object>> citations = citations(response, reasoningPayload);
        List<Map<String, Object>> evidencePremises = evidencePremises(citations);
        Double confidence = firstDouble(
            result.get("confidence"),
            valueAt(reasoningPayload, "reasoningTrace", "pathDecision", "pathCoherence")
        );
        String answer = firstTextValue(
            structuredUiAnswer(fallbackAnswer),
            plainAnswer(fallbackAnswer),
            fallbackAnswer,
            result.get("answer"),
            result.get("conclusion")
        );
        String reportHtml = firstTextValue(
            result.get("reportHtml"),
            result.get("answerHtml"),
            result.get("htmlContent"),
            responseMetadata.get("reportHtml"),
            responseMetadata.get("answerHtml"),
            responseMetadata.get("htmlContent")
        );
        Map<String, Object> visualization = visualization(visualizationSpec, reasoningPayload);
        boolean nativeContent = UserFacingContentSanitizer.modelNativeContent(responseMetadata);
        return new UiResponseContract(
            "ui_response_v2",
            status,
            nativeContent ? (fallbackAnswer == null ? "" : fallbackAnswer) : firstText(cleanDisplayAnswer(answer), ""),
            UserFacingContentSanitizer.removeInternalEvidenceMarkers(reportHtml, responseMetadata),
            citations,
            evidencePremises,
            confidence,
            evidenceSummary == null ? "" : evidenceSummary,
            visualization,
            visualizationSpec,
            responseMetadata.get("analyticalReport") != null ? responseMetadata.get("analyticalReport")
                : asStringMap(responseMetadata.get("agent")).get("analyticalReport"),
            responseMetadata.get("visualReport") != null ? responseMetadata.get("visualReport")
                : asStringMap(responseMetadata.get("agent")).get("visualReport")
        );
    }

    private UiArtifactService.Presentation uiArtifactPresentation(AgentEvent question,
                                                                  ExecutionResultContract resultContract) {
        Map<String, Object> uiResponse = resultContract.uiResponseView();
        if (uiArtifactService == null) {
            return new UiArtifactService.Presentation(uiResponse, null, false);
        }
        return uiArtifactService.externalizeIfNeeded(
            question == null ? "default" : question.getTenantId(),
            question == null ? "" : question.getTaskId(),
            uiResponse
        );
    }

    private void applyArtifactPresentation(Map<String, Object> payload,
                                           UiArtifactService.Presentation presentation) {
        if (payload == null || presentation == null || !presentation.externalized()) {
            return;
        }
        Map<String, Object> uiResponse = presentation.uiResponse();
        payload.put("contractVersion", "ui_response_v2");
        payload.put("answer", stringValue(uiResponse.get("answer")));
        payload.put("citations", List.of());
        payload.put("evidencePremises", List.of());
        payload.put("evidenceSummary", "");
        payload.put("visualization", Map.of("type", "artifact"));
        payload.remove("visualizationSpec");
        payload.put("uiResponse", uiResponse);
        payload.put("uiArtifact", presentation.reference());
        Map<String, Object> executionResult = asStringMap(payload.get("executionResult"));
        if (!executionResult.isEmpty()) {
            executionResult.put("uiResponse", uiResponse);
            payload.put("executionResult", executionResult);
        }
    }

    private String presentedAnswer(ExecutionResultContract resultContract,
                                   UiArtifactService.Presentation presentation) {
        if (presentation == null || !presentation.externalized()) {
            return resultContract.answerSummary();
        }
        return stringValue(presentation.uiResponse().get("answer"));
    }

    private List<Map<String, Object>> evidencePremises(List<Map<String, Object>> citations) {
        if (citations == null || citations.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> premises = new ArrayList<>();
        for (Map<String, Object> citation : citations) {
            String text = compactCitationText(firstTextValue(citation.get("text"), ""));
            if (text.isBlank()) {
                continue;
            }
            Map<String, Object> premise = new LinkedHashMap<>();
            premise.put("rank", premises.size() + 1);
            premise.put("text", text);
            premises.add(premise);
            if (premises.size() >= 6) {
                break;
            }
        }
        return List.copyOf(premises);
    }

    private String compactCitationText(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String text = value.replaceAll("\\s+", " ").trim();
        return text.length() <= UI_CITATION_PREMISE_LIMIT ? text : text.substring(0, UI_CITATION_PREMISE_LIMIT) + "...";
    }

    private boolean isProtocolLikeAnswer(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String text = value.trim();
        String lower = text.toLowerCase();
        return ((text.startsWith("{") || text.startsWith("[") || lower.startsWith("```json"))
            && (lower.contains("\"uiresponse\"")
            || lower.contains("\"executionresult\"")
            || lower.contains("\"finalanswer\"")
            || lower.contains("\"reasoningtrace\"")
            || lower.contains("\"trustedsql\"")
            || lower.contains("\"deterministicfacts\"")))
            || lower.contains("evidence_reasoning_v2")
            || lower.contains("reasoningpayload:")
            || lower.contains("lockedanswer:")
            || lower.contains("deterministic answer lock")
            || lower.contains("evidence_execution_contract");
    }

    private String structuredUiAnswer(String rawAnswer) {
        if (rawAnswer == null || rawAnswer.isBlank() || !isProtocolLikeAnswer(rawAnswer)) {
            return "";
        }
        String json = extractJsonObject(rawAnswer);
        if (json.isBlank()) {
            return "";
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> root = objectMapper.readValue(json, Map.class);
            Map<String, Object> uiResponse = asStringMap(root.get("uiResponse"));
            Map<String, Object> nestedExecution = asStringMap(root.get("executionResult"));
            Map<String, Object> nestedUiResponse = asStringMap(nestedExecution.get("uiResponse"));
            return firstTextValue(
                uiResponse.get("answer"),
                nestedUiResponse.get("answer"),
                root.get("answer"),
                ""
            );
        } catch (Exception ex) {
            log.debug("Failed to extract structured ui answer", ex);
            return "";
        }
    }

    private String extractJsonObject(String rawAnswer) {
        String text = rawAnswer == null ? "" : rawAnswer.trim();
        Matcher fenceMatcher = JSON_FENCE_PATTERN.matcher(text);
        while (fenceMatcher.find()) {
            String body = fenceMatcher.group(1);
            if (body != null && (body.contains("uiResponse") || body.contains("executionResult"))) {
                return body.trim();
            }
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1).trim();
        }
        return "";
    }

    static String cleanDisplayAnswer(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String text = JSON_FENCE_PATTERN.matcher(value).replaceAll("").trim();
        text = text.replaceAll("(?is)reasoningPayload:\\s*```json\\s*.*?\\s*```", "").trim();
        // Evidence bindings remain available in the runtime claim ledger and citation metadata.
        // This internal protocol must not leak into user-facing Markdown or HTML.
        text = removeInternalEvidenceMarkers(text);
        return text;
    }

    private void applyExecutionIdentity(AgentTaskLatestEntity task, AgentExecutionIdentity identity) {
        task.setExecutionId(identity.executionId());
        task.setRootExecutionId(identity.rootExecutionId());
        task.setExecutionAttemptId(identity.attemptId());
        task.setParentAttemptId(identity.parentAttemptId());
        task.setExecutionAttemptNumber(identity.attemptNumber());
        task.setCanonicalState(AgentExecutionState.SUBMITTED.name());
    }

    private static String removeInternalEvidenceMarkers(String value) {
        return UserFacingContentSanitizer.removeInternalEvidenceMarkers(value);
    }

    private Map<String, Object> debugPayload(InteractionResponse response, Map<String, Object> reasoningPayload) {
        Map<String, Object> debug = new LinkedHashMap<>();
        if (reasoningPayload != null && !reasoningPayload.isEmpty()) {
            putIfPresent(debug, "executionSpec", reasoningPayload.get("executionSpec"));
            putIfPresent(debug, "evidence", reasoningPayload.get("evidence"));
            putIfPresent(debug, "executionDag", reasoningPayload.get("executionDag"));
            putIfPresent(debug, "reasoningTrace", reasoningPayload.get("reasoningTrace"));
            putIfPresent(debug, "trustedSql", reasoningPayload.get("trustedSql"));
            putIfPresent(debug, "deterministicFacts", reasoningPayload.get("deterministicFacts"));
            putIfPresent(debug, "result", reasoningPayload.get("result"));
            putIfPresent(debug, "contractHash", reasoningPayload.get("contractHash"));
            putIfPresent(debug, "graphViewHash", reasoningPayload.get("graphViewHash"));
            putIfPresent(debug, "pathState", reasoningPayload.get("pathState"));
            putIfPresent(debug, "decision", reasoningPayload.get("decision"));
        }
        Map<String, Object> metadata = response == null ? Map.of() : response.getMetadata();
        Object agent = metadata == null ? null : metadata.get("agent");
        if (agent instanceof Map<?, ?> agentMap) {
            Map<String, Object> agentDebug = new LinkedHashMap<>();
            putIfPresent(agentDebug, "plannerSteps", agentMap.get("plannerSteps"));
            putIfPresent(agentDebug, "observations", agentMap.get("observations"));
            putIfPresent(agentDebug, "events", agentMap.get("events"));
            putIfPresent(agentDebug, "claimLedger", agentMap.get("claimLedger"));
            putIfPresent(agentDebug, "evidenceManifest", agentMap.get("evidenceManifest"));
            putIfPresent(agentDebug, "claimCoverage", agentMap.get("claimCoverage"));
            putIfPresent(agentDebug, "claimCoverageStatus", agentMap.get("claimCoverageStatus"));
            if (!agentDebug.isEmpty()) {
                debug.put("agent", agentDebug);
            }
        }
        return debug;
    }

    private Map<String, Object> evidenceReasoningPayload(InteractionResponse response, String answer) {
        Map<String, Object> fromAnswer = evidenceReasoningPayload(answer);
        if (!fromAnswer.isEmpty()) {
            return fromAnswer;
        }
        Map<String, Object> metadata = response == null ? Map.of() : response.getMetadata();
        Map<String, Object> fromObservations = evidenceReasoningPayloadFromObservations(metadata == null ? null : metadata.get("observations"));
        if (!fromObservations.isEmpty()) {
            return fromObservations;
        }
        Object agent = metadata == null ? null : metadata.get("agent");
        if (agent instanceof Map<?, ?> agentMap) {
            return evidenceReasoningPayloadFromObservations(agentMap.get("observations"));
        }
        return Map.of();
    }

    private Map<String, Object> evidenceReasoningPayloadFromObservations(Object observations) {
        if (!(observations instanceof List<?> values)) {
            return Map.of();
        }
        for (Object value : values) {
            Map<String, Object> payload = evidenceReasoningPayload(value == null ? "" : String.valueOf(value));
            if (!payload.isEmpty()) {
                return payload;
            }
        }
        return Map.of();
    }

    private Map<String, Object> evidenceReasoningPayload(String answer) {
        if (answer == null || answer.isBlank()) {
            return Map.of();
        }
        for (String candidate : jsonCandidates(answer)) {
            if (!candidate.contains("evidence_reasoning_v2")
                && !candidate.contains("\"executionDag\"")
                && !candidate.contains("\"reasoningTrace\"")) {
                continue;
            }
            try {
                Object parsed = objectMapper.readValue(candidate, Object.class);
                Map<String, Object> map = asStringMap(parsed);
                if (!map.isEmpty()) {
                    return map;
                }
            } catch (Exception ignored) {
                // Keep scanning other candidates.
            }
        }
        return Map.of();
    }

    private List<String> jsonCandidates(String answer) {
        List<String> candidates = new ArrayList<>();
        Matcher matcher = JSON_FENCE_PATTERN.matcher(answer);
        while (matcher.find()) {
            String body = matcher.group(1);
            if (body != null && !body.isBlank()) {
                candidates.add(body.trim());
            }
        }
        String balanced = balancedJson(answer);
        if (balanced != null && !balanced.isBlank()) {
            candidates.add(balanced);
        }
        String trimmed = answer.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            candidates.add(trimmed);
        }
        return candidates.stream().distinct().toList();
    }

    private String balancedJson(String text) {
        int marker = text.indexOf("\"type\"");
        int typeMarker = text.indexOf("evidence_reasoning_v2");
        int anchor = marker >= 0 ? marker : typeMarker;
        if (anchor < 0) {
            return null;
        }
        int start = text.lastIndexOf('{', anchor);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int index = start; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = inString;
                continue;
            }
            if (ch == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, index + 1).trim();
                }
            }
        }
        return null;
    }

    private String plainAnswer(String answer) {
        if (answer == null || answer.isBlank()) {
            return "";
        }
        String stripped = JSON_FENCE_PATTERN.matcher(answer).replaceAll("").trim();
        if (stripped.isBlank()) {
            return "";
        }
        // This is user-facing report content, not debug output. Truncating here
        // permanently loses the tail before UiArtifactService can persist it.
        return stripped;
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> citations(InteractionResponse response, Map<String, Object> reasoningPayload) {
        List<Map<String, Object>> values = new ArrayList<>();
        addWebSearchCitations(values, response == null ? null : response.getToolTraces());
        addToolTraceCitations(values, response == null ? null : response.getToolTraces());
        addEvidenceCitations(values, asStringMap(reasoningPayload.get("evidence")).get("direct"), "direct");
        addEvidenceCitations(values, asStringMap(reasoningPayload.get("evidence")).get("supporting"), "supporting");
        addEvidenceCitations(values, asStringMap(reasoningPayload.get("evidence")).get("context"), "context");
        if (response != null && response.getSources() != null) {
            int rank = values.size() + 1;
            for (Object source : response.getSources()) {
                Map<String, Object> map = objectMapper.convertValue(source, Map.class);
                Map<String, Object> citation = new LinkedHashMap<>();
                citation.put("rank", rank++);
                citation.put("sourceRef", firstTextValue(map.get("source"), map.get("docId"), map.get("url"), ""));
                citation.put("title", firstTextValue(map.get("title"), map.get("source"), ""));
                citation.put("text", firstTextValue(map.get("snippet"), map.get("content"), ""));
                putIfPresent(citation, "url", firstTextValue(
                    map.get("url"), map.get("link"), map.get("href"), map.get("sourceUrl"), map.get("source_url")));
                putIfPresent(citation, "publisher", firstTextValue(
                    map.get("publisher"), map.get("siteName"), map.get("sourceName"), map.get("organization")));
                putIfPresent(citation, "publishDate", firstTextValue(
                    map.get("publishDate"), map.get("publishedAt"), map.get("publish_time"), map.get("date")));
                values.add(citation);
            }
        }
        addDomainKnowledgeCitations(values, response == null ? Map.of() : response.getMetadata());
        return dedupeCitations(values).stream().limit(12).toList();
    }

    /**
     * Runtime metadata is the durable fallback for domain-document provenance. This prevents
     * task/event envelope conversion from making attached Agent knowledge disappear even when
     * an intermediate response projection omits InteractionSource objects.
     */
    private void addDomainKnowledgeCitations(List<Map<String, Object>> values,
                                             Map<String, Object> responseMetadata) {
        Map<String, Object> metadata = asStringMap(responseMetadata);
        Map<String, Object> knowledge = asStringMap(metadata.get("domainKnowledgeContext"));
        Object rawSources = knowledge.get("sources");
        if (!(rawSources instanceof List<?> sources)) return;
        for (Object rawSource : sources) {
            Map<String, Object> source = asStringMap(rawSource);
            if (source.isEmpty()) continue;
            Map<String, Object> citation = new LinkedHashMap<>();
            citation.put("rank", values.size() + 1);
            citation.put("sourceRef", firstTextValue(
                source.get("documentId"), source.get("sourceId"), source.get("chunkId"), ""));
            citation.put("title", firstTextValue(
                source.get("documentName"), source.get("section"), source.get("documentId"), "领域知识文档"));
            citation.put("text", compactCitationText(firstTextValue(
                source.get("citation"), source.get("section"), "")));
            putIfPresent(citation, "section", firstTextValue(source.get("section"), ""));
            putIfPresent(citation, "version", firstTextValue(source.get("version"), ""));
            values.add(citation);
        }
    }

    private void addToolTraceCitations(List<Map<String, Object>> values,
                                       List<InteractionToolTrace> traces) {
        if (traces == null || traces.isEmpty()) return;
        for (InteractionToolTrace trace : traces) {
            if (trace == null || !trace.isSuccess() || isWebSearchTrace(trace)) continue;
            String toolName = firstTextValue(trace.getToolName(), trace.getDisplayName(), "");
            if (toolName.isBlank()) continue;
            Map<String, Object> citation = new LinkedHashMap<>();
            citation.put("rank", values.size() + 1);
            citation.put("sourceRef", toolName);
            citation.put("title", firstTextValue(trace.getDisplayName(), trace.getServiceName(), toolName));
            citation.put("text", compactCitationText(String.valueOf(
                ToolLogSummarizer.summarize(trace.getOutput()))));
            putIfPresent(citation, "serviceId", trace.getServiceId());
            values.add(citation);
            if (values.size() >= 12) return;
        }
    }

    private void addWebSearchCitations(List<Map<String, Object>> values, List<InteractionToolTrace> traces) {
        if (traces == null || traces.isEmpty()) {
            return;
        }
        for (InteractionToolTrace trace : traces) {
            if (trace == null || !trace.isSuccess() || !isWebSearchTrace(trace)) {
                continue;
            }
            Map<String, Object> root = parseJsonObject(trace.getOutput());
            if (root.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> containers = webCitationContainers(root);
            List<Map<String, Object>> candidates = new ArrayList<>();
            for (Map<String, Object> container : containers) {
                addMapItems(candidates, container.get("results"));
                addMapItems(candidates, container.get("items"));
                addMapItems(candidates, container.get("organic_results"));
                addMapItems(candidates, container.get("webPages"));
                addMapItems(candidates, container.get("pageExcerpts"));
                addMapItems(candidates, container.get("evidenceSnippets"));
                addMapItems(candidates, container.get("evidence_chunks"));
                addMapItems(candidates, container.get("evidenceChunks"));
            }

            Map<String, Map<String, Object>> byUrl = new LinkedHashMap<>();
            for (Map<String, Object> item : candidates) {
                Map<String, Object> evidence = asStringMap(item.get("evidence"));
                Map<String, Object> citationData = asStringMap(item.get("citation"));
                String url = firstTextValue(
                    item.get("url"), item.get("link"), item.get("href"), item.get("sourceUrl"), item.get("source_url"),
                    evidence.get("url"), evidence.get("sourceUrl"), evidence.get("source_url"),
                    citationData.get("url"), citationData.get("sourceUrl"), citationData.get("source_url"));
                if (!isHttpUrl(url) || byUrl.containsKey(url)) {
                    continue;
                }
                Map<String, Object> citation = new LinkedHashMap<>();
                citation.put("sourceRef", url);
                citation.put("url", url);
                citation.put("title", firstTextValue(
                    item.get("title"), item.get("name"), evidence.get("title"), citationData.get("title"),
                    item.get("sourceName"), url));
                citation.put("text", compactCitationText(firstTextValue(
                    item.get("snippet"), item.get("excerpt"), item.get("pageExcerpt"), item.get("contentExcerpt"),
                    item.get("summary"), evidence.get("snippet"), evidence.get("summary"),
                    citationData.get("snippet"), citationData.get("text"), item.get("content"), "")));
                putIfPresent(citation, "publisher", firstTextValue(
                    item.get("publisher"), item.get("siteName"), item.get("sourceName"), item.get("organization"),
                    evidence.get("publisher"), evidence.get("siteName"), evidence.get("sourceName"),
                    citationData.get("publisher"), citationData.get("siteName"), citationData.get("sourceName")));
                putIfPresent(citation, "publishDate", firstTextValue(
                    item.get("publishDate"), item.get("publishedAt"), item.get("publishTime"), item.get("publish_time"),
                    item.get("date"), evidence.get("publishDate"), evidence.get("publishedAt"),
                    evidence.get("publishTime"), evidence.get("publish_time"), citationData.get("publishDate"),
                    citationData.get("publishedAt")));
                byUrl.put(url, citation);
            }

            List<Map<String, Object>> ordered = orderWebCitations(containers, byUrl);
            for (Map<String, Object> citation : ordered) {
                citation.put("rank", values.size() + 1);
                values.add(citation);
                if (values.size() >= 12) {
                    return;
                }
            }
        }
    }

    private List<Map<String, Object>> orderWebCitations(List<Map<String, Object>> containers,
                                                         Map<String, Map<String, Object>> byUrl) {
        List<Object> referenceUrls = new ArrayList<>();
        for (Map<String, Object> container : containers) {
            Object references = container.containsKey("reference_urls")
                ? container.get("reference_urls") : container.get("referenceUrls");
            if (references instanceof List<?> list) {
                for (Object value : list) {
                    if (!referenceUrls.contains(value)) {
                        referenceUrls.add(value);
                    }
                }
            }
        }
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (Object value : referenceUrls) {
            String url = firstTextValue(value);
            Map<String, Object> citation = byUrl.remove(url);
            if (citation != null) {
                ordered.add(citation);
            } else if (isHttpUrl(url)) {
                Map<String, Object> fallback = new LinkedHashMap<>();
                fallback.put("sourceRef", url);
                fallback.put("url", url);
                fallback.put("title", url);
                fallback.put("text", "");
                ordered.add(fallback);
            }
        }
        ordered.addAll(byUrl.values());
        return ordered;
    }

    private List<Map<String, Object>> webCitationContainers(Map<String, Object> root) {
        List<Map<String, Object>> containers = new ArrayList<>();
        addWebCitationContainer(containers, root, 0);
        return containers;
    }

    private void addWebCitationContainer(List<Map<String, Object>> containers, Object value, int depth) {
        if (value == null || depth > 5 || containers.size() >= 32) {
            return;
        }
        Map<String, Object> container = asStringMap(value);
        if (container.isEmpty()) {
            return;
        }
        containers.add(container);
        for (String key : List.of("data", "structuredContent", "structured_content", "payload", "result", "output")) {
            addWebCitationContainer(containers, container.get(key), depth + 1);
        }
        Object content = container.get("content");
        if (content instanceof Collection<?> blocks) {
            for (Object block : blocks) {
                addWebCitationContainer(containers, block, depth + 1);
                Map<String, Object> blockMap = asStringMap(block);
                Map<String, Object> parsedText = parseJsonObject(firstTextValue(blockMap.get("text"), ""));
                addWebCitationContainer(containers, parsedText, depth + 2);
            }
        } else if (content instanceof String text) {
            addWebCitationContainer(containers, parseJsonObject(text), depth + 1);
        }
    }

    private Map<String, Object> parseJsonObject(String value) {
        if (value == null || value.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.convertValue(objectMapper.readTree(value), Map.class);
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private void addMapItems(List<Map<String, Object>> target, Object value) {
        if (!(value instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            Map<String, Object> map = asStringMap(item);
            if (!map.isEmpty()) {
                target.add(map);
            }
        }
    }

    private boolean isWebSearchTrace(InteractionToolTrace trace) {
        String identity = String.join(" ",
            Objects.toString(trace.getToolName(), ""),
            Objects.toString(trace.getDisplayName(), ""),
            Objects.toString(trace.getServiceName(), ""),
            Objects.toString(trace.getServiceId(), "")
        ).toLowerCase();
        return identity.contains("web_search") || identity.contains("web-search") || identity.contains("websearch")
            || identity.contains("search_web") || identity.contains("网页搜索") || identity.contains("网络搜索");
    }

    private boolean isHttpUrl(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase();
        return normalized.startsWith("https://") || normalized.startsWith("http://");
    }

    private void addEvidenceCitations(List<Map<String, Object>> values, Object rawItems, String tier) {
        if (!(rawItems instanceof List<?> items)) {
            return;
        }
        for (Object raw : items) {
            Map<String, Object> item = asStringMap(raw);
            if (item.isEmpty()) {
                continue;
            }
            Map<String, Object> citation = new LinkedHashMap<>();
            citation.put("rank", values.size() + 1);
            citation.put("sourceRef", firstTextValue(item.get("refId"), item.get("source"), ""));
            citation.put("title", firstTextValue(item.get("title"), item.get("type"), tier));
            citation.put("text", firstTextValue(item.get("text"), item.get("content"), item.get("summary"), ""));
            citation.put("confidence", firstDouble(item.get("confidence")));
            citation.put("tier", tier);
            putIfPresent(citation, "url", firstTextValue(
                item.get("url"), item.get("link"), item.get("href"), item.get("sourceUrl"), item.get("source_url")));
            putIfPresent(citation, "publisher", firstTextValue(
                item.get("publisher"), item.get("siteName"), item.get("sourceName"), item.get("organization")));
            putIfPresent(citation, "publishDate", firstTextValue(
                item.get("publishDate"), item.get("publishedAt"), item.get("publish_time"), item.get("date")));
            values.add(citation);
        }
    }

    private List<Map<String, Object>> dedupeCitations(List<Map<String, Object>> citations) {
        List<Map<String, Object>> values = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (Map<String, Object> citation : citations) {
            String url = firstTextValue(citation.get("url"), citation.get("sourceRef"), "");
            String key = isHttpUrl(url)
                ? "url|" + url.trim().toLowerCase()
                : firstTextValue(citation.get("sourceRef"), "") + "|" + firstTextValue(citation.get("text"), "");
            if (!seen.contains(key)) {
                seen.add(key);
                values.add(citation);
            }
        }
        return values;
    }

    private Map<String, Object> visualization(Object visualizationSpec, Map<String, Object> reasoningPayload) {
        Map<String, Object> visualization = new LinkedHashMap<>();
        if (visualizationSpec instanceof Map<?, ?> spec) {
            visualization.put("type", firstTextValue(spec.get("type"), "table"));
            visualization.put("spec", visualizationSpec);
            return visualization;
        }
        Map<String, Object> dag = asStringMap(reasoningPayload.get("executionDag"));
        if (dag.get("nodes") instanceof List<?> nodes && !nodes.isEmpty()) {
            visualization.put("type", "graph");
            visualization.put("available", true);
            return visualization;
        }
        visualization.put("type", "none");
        return visualization;
    }

    private void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof String text && text.isBlank()) {
            return;
        }
        if (value instanceof Collection<?> collection && collection.isEmpty()) {
            return;
        }
        if (value instanceof Map<?, ?> map && map.isEmpty()) {
            return;
        }
        target.put(key, value);
    }

    private Object valueAt(Map<String, Object> source, String... path) {
        Object current = source;
        for (String key : path) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return current;
    }

    private Map<String, Object> asStringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> values = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            if (key != null) {
                values.put(String.valueOf(key), item);
            }
        });
        return values;
    }

    private Double firstDouble(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
                return number.doubleValue();
            }
            if (value != null) {
                try {
                    double parsed = Double.parseDouble(String.valueOf(value));
                    if (Double.isFinite(parsed)) {
                        return parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // Try the next candidate.
                }
            }
        }
        return null;
    }

    private String firstTextValue(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value).trim();
            if (!text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private boolean metadataList(Map<String, Object> metadata, String key) {
        if (metadata == null || key == null || key.isBlank()) {
            return false;
        }
        Object value = metadata.get(key);
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        Object agent = metadata.get("agent");
        if (agent instanceof Map<?, ?> agentMap) {
            Object nested = agentMap.get(key);
            return nested instanceof List<?> list && !list.isEmpty();
        }
        return false;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength);
    }

    /**
     * Normalizes the tenant.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    private String normalizeTenant(String tenantId) {
        return requireTenant(tenantId);
    }

    /**
     * Performs the require tenant operation.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    private String requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("Tenant ID cannot be empty");
        }
        return tenantId.trim();
    }

    private String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    /**
     * Normalizes the status.
     *
     * @param status the status value
     * @return the operation result
     */
    private String normalizeStatus(String status) {
        return firstText(status, "UNKNOWN").toUpperCase();
    }

    /**
     * Performs the sum operation.
     *
     * @param values the values value
     * @return the operation result
     */
    private long sum(Collection<Long> values) {
        return values.stream().mapToLong(Long::longValue).sum();
    }

    /**
     * Performs the first text operation.
     *
     * @param value the value value
     * @param fallback the fallback value
     * @return the operation result
     */
    private String firstText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private Object firstPresent(Object first, Object second) {
        return first == null ? second : first;
    }

    private record ExecutionResultContract(
        String status,
        String completeMessage,
        Map<String, Object> semanticFlags,
        UiResponseContract uiResponse,
        Map<String, Object> debug
    ) {

        private static final int MAX_VISUALIZATION_BLOCKS = 6;

        private String eventType() {
            return "SUCCESS".equals(status) ? "ANSWER" : "RESULT";
        }

        private String answerSummary() {
            return uiResponse == null ? "" : uiResponse.answer();
        }

        private String contractVersion() {
            return uiResponse == null ? "ui_response_v1" : uiResponse.contractVersion();
        }

        private List<Map<String, Object>> citations() {
            return uiResponse == null ? List.of() : uiResponse.citations();
        }

        private List<Map<String, Object>> evidencePremises() {
            return uiResponse == null ? List.of() : uiResponse.evidencePremises();
        }

        private Double confidence() {
            return uiResponse == null ? null : uiResponse.confidence();
        }

        private String evidenceSummary() {
            return uiResponse == null ? "" : uiResponse.evidenceSummary();
        }

        private Map<String, Object> visualization() {
            return uiResponse == null ? Map.of("type", "none") : uiResponse.visualization();
        }

        private Map<String, Object> debugView() {
            return debug == null ? Map.of() : debug;
        }

        private Map<String, Object> uiResponseView() {
            var view = new LinkedHashMap<String,Object>(uiResponse == null ? Map.of() : uiResponse.asMap());
            if (semanticFlags != null && com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(semanticFlags)) {
                view.put("modelAnalysisProtocol", semanticFlags.get("modelAnalysisProtocol"));
                if (semanticFlags.containsKey("modelOutput")) view.put("modelOutput", semanticFlags.get("modelOutput"));
            }
            return view;
        }

        private Map<String, Object> payload(InteractionResponse response) {
            Map<String, Object> metadata = safeMetadata(response == null ? null : response.getMetadata());
            Map<String, Object> result = asMap(response);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contractVersion", contractVersion());
            payload.put("conversationId", response == null ? "" : response.getConversationId());
            payload.put("requestId", response == null ? "" : response.getRequestId());
            payload.put("mode", response == null ? "" : response.getMode());
            payload.put("status", status);
            payload.put("answer", answerSummary());
            payload.put("citations", citations());
            payload.put("evidencePremises", evidencePremises());
            payload.put("confidence", confidence());
            payload.put("evidenceSummary", evidenceSummary());
            payload.put("visualization", visualization());
            Object visualizationSpec = uiResponse == null ? null : uiResponse.visualizationSpec();
            if (visualizationSpec != null) {
                payload.put("visualizationSpec", visualizationSpec);
            }
            payload.put("sources", response == null || response.getSources() == null ? List.of() : response.getSources());
            payload.put("toolTraces", response == null
                ? List.of()
                : UserFacingToolTraceProjector.project(response.getToolTraces()));
            payload.put("metadata", metadata);
            Object agent = metadata.get("agent");
            if (agent instanceof Map<?, ?> agentMetadata) {
                putNonNull(payload, "claimLedger", agentMetadata.get("claimLedger"));
                putNonNull(payload, "evidenceManifest", agentMetadata.get("evidenceManifest"));
                putNonNull(payload, "claimCoverage", agentMetadata.get("claimCoverage"));
                putNonNull(payload, "claimCoverageStatus", agentMetadata.get("claimCoverageStatus"));
            }
            payload.put("latencyMs", response == null ? null : response.getLatencyMs());
            payload.put("timestamp", response == null || response.getTimestamp() == null ? System.currentTimeMillis() : response.getTimestamp());
            payload.put("uiResponse", uiResponseView());
            payload.put("executionResult", result);
            payload.put("debug", debugView());
            return payload;
        }

        private Map<String, Object> asMap() {
            return asMap(null);
        }

        private Map<String, Object> asMap(InteractionResponse response) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", status);
            result.put("uiResponse", uiResponseView());
            result.put("semanticFlags", semanticFlags == null ? Map.of() : semanticFlags);
            result.put("message", completeMessage);
            result.put("traceSummary", Map.of(
                "sourceCount", response == null || response.getSources() == null ? 0 : response.getSources().size(),
                "toolTraceCount", response == null || response.getToolTraces() == null ? 0 : response.getToolTraces().size()
            ));
            result.put("debug", debugView());
            return result;
        }

        private static Map<String, Object> safeMetadata(Map<String, Object> metadata) {
            if (metadata == null || metadata.isEmpty()) {
                return Map.of();
            }
            Map<String, Object> safe = new LinkedHashMap<>();
            copyMetadataValue(safe, metadata, "availableTools");
            copyMetadataValue(safe, metadata, "requiredTools");
            copyMetadataValue(safe, metadata, "toolIntents");
            copyMetadataValue(safe, metadata, "handler");
            copyMetadataValue(safe, metadata, "skillId");
            copyMetadataValue(safe, metadata, "modelName");
            copyMetadataValue(safe, metadata, "historyUsed");
            copyMetadataValue(safe, metadata, "summaryUsed");
            copyMetadataValue(safe, metadata, "workflowOutcome");
            copyMetadataValue(safe, metadata, "sqlIntent");
            copyMetadataValue(safe, metadata, "codingRequestId");
            copyMetadataValue(safe, metadata, "experienceHintsUsed");
            copyMetadataValue(safe, metadata, "knowledgeRetrieval");
            copyMetadataValue(safe, metadata, "domainKnowledgeUsed");
            copyMetadataValue(safe, metadata, "domainKnowledgeSourceCount");
            copyMetadataValue(safe, metadata, "domainKnowledgeTokens");
            copyMetadataValue(safe, metadata, "domainKnowledgeTokenBudget");
            copyMetadataValue(safe, metadata, "domainKnowledgeTruncated");
            copyMetadataValue(safe, metadata, "domainKnowledgeSkillCount");
            copyMetadataValue(safe, metadata, "configuredDomainSkillCount");
            copyMetadataValue(safe, metadata, "selectedDomainSkillCount");
            copyMetadataValue(safe, metadata, "activatedDomainSkillCount");
            copyMetadataValue(safe, metadata, "domainSkillStatus");
            var skillAnalysis = com.chatchat.agents.runtime.context.SkillAnalysisContext.validate(metadata.get("skillAnalysisContext"));
            if (!skillAnalysis.isEmpty()) {
                var provenance = new LinkedHashMap<String, Object>();
                for (String key : List.of("schemaVersion", "status", "fingerprint", "skills", "authority"))
                    provenance.put(key, skillAnalysis.get(key));
                safe.put("skillAnalysisContext", provenance);
            }
            Object domainKnowledge = metadata.get("domainKnowledgeContext");
            if (domainKnowledge instanceof Map<?, ?> knowledgeMetadata) {
                Map<String, Object> knowledge = new LinkedHashMap<>();
                copyRawMetadataValue(knowledge, knowledgeMetadata, "schemaVersion");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "status");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "used");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "estimatedTokens");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "maxTokens");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "truncated");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "skillTypes");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "activatedSkills");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "sources");
                copyRawMetadataValue(knowledge, knowledgeMetadata, "usageContract");
                if (!knowledge.isEmpty()) {
                    // Do not persist the compiled prompt body in the user-facing task envelope.
                    // Its bounded provenance and usage statistics are sufficient for inspection.
                    safe.put("domainKnowledgeContext", knowledge);
                }
            }
            Object agent = metadata.get("agent");
            if (agent instanceof Map<?, ?> agentMetadata) {
                Map<String, Object> governance = new LinkedHashMap<>();
                copyRawMetadataValue(governance, agentMetadata, "claimLedger");
                copyRawMetadataValue(governance, agentMetadata, "evidenceManifest");
                copyRawMetadataValue(governance, agentMetadata, "claimCoverage");
                copyRawMetadataValue(governance, agentMetadata, "claimCoverageStatus");
                copyRawMetadataValue(governance, agentMetadata, "answerClaimAuditPassed");
                if (com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.VERSION.equals(agentMetadata.get("modelAnalysisProtocol"))) {
                    for (String key : List.of("modelAnalysisProtocol", "modelDecision", "executionState", "executionStopReason", "publicationState",
                        "modelPublicationRequest", "modelEvidenceSnapshotRef", "modelOutput"))
                        copyRawMetadataValue(governance, agentMetadata, key);
                }
                if (!governance.isEmpty()) {
                    safe.put("agent", governance);
                }
            }
            return safe;
        }

        private static void putNonNull(Map<String, Object> target, String key, Object value) {
            if (value != null) {
                target.put(key, value);
            }
        }

        private static void copyMetadataValue(Map<String, Object> target, Map<String, Object> metadata, String key) {
            if (metadata.containsKey(key)) {
                target.put(key, metadata.get(key));
            }
        }

        private static void copyRawMetadataValue(Map<String, Object> target, Map<?, ?> metadata, String key) {
            if (metadata.containsKey(key)) {
                target.put(key, metadata.get(key));
            }
        }

        private static Object visualizationSpec(Map<String, Object> metadata) {
            if (metadata == null || metadata.isEmpty()) {
                return null;
            }
            Object direct = metadata.get("visualizationSpec");
            if (direct != null) {
                return normalizeVisualizationSpec(direct);
            }
            direct = metadata.get("dataVisualization");
            if (direct != null) {
                return normalizeVisualizationSpec(direct);
            }
            Object agent = metadata.get("agent");
            if (agent instanceof Map<?, ?> agentMap) {
                Object nested = agentMap.get("visualizationSpec");
                return normalizeVisualizationSpec(nested == null ? agentMap.get("dataVisualization") : nested);
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private static Object normalizeVisualizationSpec(Object raw) {
            if (!(raw instanceof Map<?, ?> rawMap)) {
                return null;
            }
            Object nested = firstPresent(rawMap.get("visualizationSpec"), rawMap.get("dataVisualization"));
            if (nested instanceof Map<?, ?>) {
                return normalizeVisualizationSpec(nested);
            }
            Map<String, Object> spec = new LinkedHashMap<>();
            rawMap.forEach((key, value) -> {
                if (key != null) {
                    spec.put(String.valueOf(key), value);
                }
            });

            String requestedType = firstTextValue(spec.get("type"), "").toLowerCase();
            if (spec.get("blocks") instanceof List<?> || "panel".equals(requestedType) || "dashboard".equals(requestedType)) {
                return normalizeVisualizationPanel(spec);
            }

            List<Map<String, Object>> rows = rows(spec);
            if (rows.isEmpty()) {
                rows = metricRows(spec);
            }
            if (rows.isEmpty()) {
                return null;
            }

            List<String> columns = columns(rows);
            Map<String, Object> dataset = spec.get("dataset") instanceof Map<?, ?> map
                ? (Map<String, Object>) map
                : Map.of();
            String xKey = firstTextValue(dataset.get("xKey"), spec.get("xKey"), spec.get("x"), firstNonNumericColumn(columns, rows), columns.isEmpty() ? "name" : columns.get(0));
            List<Map<String, Object>> series = series(spec, dataset, columns, rows, xKey);
            String type = normalizeVisualizationType(String.valueOf(spec.getOrDefault("type", "")), rows, series);
            String chartType = "chart".equals(type) ? chooseChartType(spec, rows, xKey, series) : "";

            Map<String, Object> nextDataset = new LinkedHashMap<>();
            nextDataset.put("columns", dataset.get("columns") instanceof List<?> declaredColumns
                ? declaredColumns : columns);
            if (dataset.get("sourceRef") != null) nextDataset.put("sourceRef", dataset.get("sourceRef"));
            nextDataset.put("xKey", xKey);
            nextDataset.put("series", series);
            nextDataset.put("rows", rows);

            Map<String, Object> ui = new LinkedHashMap<>();
            Object rawUi = spec.get("ui");
            if (rawUi instanceof Map<?, ?> uiMap) {
                ui.put("allowSwitch", !Boolean.FALSE.equals(uiMap.get("allowSwitch")));
                ui.put("allowChartTypeSelection", !Boolean.FALSE.equals(uiMap.get("allowChartTypeSelection")));
                ui.put("defaultView", firstTextValue(uiMap.get("defaultView"), "table".equals(type) ? "table" : "chart"));
            } else {
                ui.put("allowSwitch", true);
                ui.put("allowChartTypeSelection", true);
                ui.put("defaultView", "table".equals(type) ? "table" : "chart");
            }

            Map<String, Object> insight = new LinkedHashMap<>();
            Object rawInsight = spec.get("insight");
            if (rawInsight instanceof Map<?, ?> insightMap) {
                insight.put("summary", firstTextValue(insightMap.get("summary"), ""));
                insight.put("anomaly", firstTextValue(insightMap.get("anomaly"), ""));
                insight.put("trend", firstTextValue(insightMap.get("trend"), ""));
                insight.put("drivers", insightMap.get("drivers") instanceof List<?> drivers ? drivers : List.of());
            } else {
                insight.put("summary", firstTextValue(spec.get("summary"), ""));
                insight.put("anomaly", firstTextValue(spec.get("anomaly"), ""));
                insight.put("trend", firstTextValue(spec.get("trend"), ""));
                insight.put("drivers", List.of());
            }

            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("version", "v1");
            normalized.put("type", type);
            normalized.put("chartType", chartType);
            normalized.put("title", firstTextValue(spec.get("title"), spec.get("name"), "metric".equals(type) ? "Key Metrics" : "Auto Visualization"));
            normalized.put("analysisType", firstTextValue(spec.get("analysisType"), ""));
            normalized.put("dataset", nextDataset);
            normalized.put("ui", ui);
            normalized.put("insight", insight);
            normalized.put("analysisResult", analysisResult(spec, insight));
            normalized.put("insightSpec", insight);
            if (spec.get("recommendation") instanceof Map<?, ?> recommendation) {
                normalized.put("recommendation", recommendation);
            }
            if (spec.get("scope") != null) normalized.put("scope", spec.get("scope"));
            return normalized;
        }

        @SuppressWarnings("unchecked")
        private static Object normalizeVisualizationPanel(Map<String, Object> spec) {
            List<Map<String, Object>> blocks = new ArrayList<>();
            Object rawBlocks = spec.get("blocks");
            if (rawBlocks instanceof List<?> list) {
                int index = 1;
                for (Object item : list) {
                    if (blocks.size() >= MAX_VISUALIZATION_BLOCKS) {
                        break;
                    }
                    if (item instanceof Map<?, ?> blockMap) {
                        Map<String, Object> block = new LinkedHashMap<>();
                        blockMap.forEach((key, value) -> {
                            if (key != null) {
                                block.put(String.valueOf(key), value);
                            }
                        });
                        Object rawSpec = firstPresent(block.get("spec"), firstPresent(block.get("data"), block.get("visualizationSpec")));
                        if (!(rawSpec instanceof Map<?, ?>)) {
                            rawSpec = block;
                        }
                        Map<String, Object> rawBlockSpec = new LinkedHashMap<>();
                        ((Map<?, ?>) rawSpec).forEach((key, value) -> {
                            if (key != null) {
                                rawBlockSpec.put(String.valueOf(key), value);
                            }
                        });
                        rawBlockSpec.putIfAbsent("type", block.get("type"));
                        rawBlockSpec.putIfAbsent("title", block.get("title"));
                        Object normalizedSpec = normalizeVisualizationSpec(rawBlockSpec);
                        if (normalizedSpec instanceof Map<?, ?> normalizedMap && !"panel".equals(String.valueOf(normalizedMap.get("type")))) {
                            Map<String, Object> normalizedBlock = new LinkedHashMap<>();
                            normalizedBlock.put("id", firstTextValue(block.get("id"), "block-" + index));
                            normalizedBlock.put("type", firstTextValue(block.get("type"), normalizedMap.get("type"), "chart"));
                            normalizedBlock.put("title", firstTextValue(block.get("title"), normalizedMap.get("title"), "Block " + index));
                            normalizedBlock.put("spec", normalizedSpec);
                            blocks.add(normalizedBlock);
                        }
                    }
                    index++;
                }
            }
            if (blocks.isEmpty()) {
                Map<String, Object> fallbackSource = new LinkedHashMap<>(spec);
                fallbackSource.remove("blocks");
                fallbackSource.put("type", firstTextValue(spec.get("blockType"), "chart"));
                Object fallback = normalizeVisualizationSpec(fallbackSource);
                if (fallback instanceof Map<?, ?> fallbackMap && !"panel".equals(String.valueOf(fallbackMap.get("type")))) {
                    Map<String, Object> block = new LinkedHashMap<>();
                    block.put("id", "primary");
                    block.put("type", fallbackMap.get("type"));
                    block.put("title", fallbackMap.get("title"));
                    block.put("spec", fallback);
                    blocks.add(block);
                }
            }
            if (blocks.isEmpty()) {
                return null;
            }

            Map<String, Object> insight = new LinkedHashMap<>();
            Object rawInsight = spec.get("insight");
            if (rawInsight instanceof Map<?, ?> insightMap) {
                insight.put("summary", firstTextValue(insightMap.get("summary"), ""));
                insight.put("anomaly", firstTextValue(insightMap.get("anomaly"), ""));
                insight.put("trend", firstTextValue(insightMap.get("trend"), ""));
                insight.put("drivers", insightMap.get("drivers") instanceof List<?> drivers ? drivers : List.of());
            } else {
                insight.put("summary", firstTextValue(spec.get("summary"), ""));
                insight.put("anomaly", firstTextValue(spec.get("anomaly"), ""));
                insight.put("trend", firstTextValue(spec.get("trend"), ""));
                insight.put("drivers", List.of());
            }

            String layout = firstTextValue(spec.get("layout"), "stack").toLowerCase();
            if (!List.of("grid", "stack").contains(layout)) {
                layout = "stack";
            }
            Map<String, Object> ui = new LinkedHashMap<>();
            Object rawUi = spec.get("ui");
            if (rawUi instanceof Map<?, ?> uiMap) {
                ui.put("allowSwitch", !Boolean.FALSE.equals(uiMap.get("allowSwitch")));
                ui.put("allowChartTypeSelection", !Boolean.FALSE.equals(uiMap.get("allowChartTypeSelection")));
                ui.put("defaultView", firstTextValue(uiMap.get("defaultView"), "panel"));
            } else {
                ui.put("allowSwitch", true);
                ui.put("allowChartTypeSelection", true);
                ui.put("defaultView", "panel");
            }

            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("version", "v2");
            normalized.put("type", "panel");
            normalized.put("title", firstTextValue(spec.get("title"), spec.get("name"), "BI Panel"));
            normalized.put("analysisType", firstTextValue(spec.get("analysisType"), ""));
            normalized.put("layout", layout);
            normalized.put("blocks", blocks);
            normalized.put("ui", ui);
            normalized.put("insight", insight);
            normalized.put("analysisResult", analysisResult(spec, insight));
            normalized.put("insightSpec", insight);
            return normalized;
        }

        private static Map<String, Object> analysisResult(Map<String, Object> spec, Map<String, Object> insight) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", firstTextValue(spec.get("analysisType"), ""));
            result.put("summary", firstTextValue(insight.get("summary"), ""));
            result.put("drivers", insight.get("drivers") instanceof List<?> drivers ? drivers : List.of());
            return result;
        }

        private static List<Map<String, Object>> rows(Map<String, Object> spec) {
            Object dataset = spec.get("dataset");
            if (dataset instanceof Map<?, ?> datasetMap && datasetMap.get("rows") instanceof List<?> datasetRows) {
                return rowMaps(datasetRows, datasetMap.get("columns"));
            }
            Object data = spec.get("data");
            return data instanceof List<?> list ? rowMaps(list, null) : List.of();
        }

        private static List<Map<String, Object>> metricRows(Map<String, Object> spec) {
            Object metrics = firstPresent(spec.get("metrics"), firstPresent(spec.get("values"), spec.get("kpis")));
            if (metrics instanceof Map<?, ?> map) {
                List<Map<String, Object>> rows = new ArrayList<>();
                map.forEach((key, value) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("metric", String.valueOf(key));
                    row.put("value", value);
                    rows.add(row);
                });
                return rows;
            }
            if (metrics instanceof List<?> list) {
                List<Map<String, Object>> rows = new ArrayList<>();
                int index = 1;
                for (Object item : list) {
                    if (item instanceof Map<?, ?> metric) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("metric", firstTextValue(metric.get("label"), metric.get("name"), metric.get("key"), "Metric " + index));
                        row.put("value", firstPresent(metric.get("value"), metric.get("amount")));
                        row.put("unit", firstTextValue(metric.get("unit"), ""));
                        rows.add(row);
                    }
                    index++;
                }
                return rows;
            }
            return List.of();
        }

        private static List<Map<String, Object>> rowMaps(List<?> values, Object columnsValue) {
            List<String> columns = columnsValue instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object value : values) {
                if (value instanceof Map<?, ?> map) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    map.forEach((key, item) -> {
                        if (key != null) {
                            row.put(String.valueOf(key), item);
                        }
                    });
                    rows.add(row);
                } else if (value instanceof List<?> rowValues && !columns.isEmpty()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < columns.size() && i < rowValues.size(); i++) {
                        row.put(columns.get(i), rowValues.get(i));
                    }
                    rows.add(row);
                }
            }
            return rows;
        }

        private static List<String> columns(List<Map<String, Object>> rows) {
            List<String> columns = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                for (String key : row.keySet()) {
                    if (!columns.contains(key)) {
                        columns.add(key);
                    }
                }
            }
            return columns;
        }

        private static List<Map<String, Object>> series(Map<String, Object> spec,
                                                 Map<String, Object> dataset,
                                                 List<String> columns,
                                                 List<Map<String, Object>> rows,
                                                 String xKey) {
            Object datasetSeries = dataset.get("series");
            List<Map<String, Object>> values = new ArrayList<>();
            if (datasetSeries instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        String yKey = firstTextValue(map.get("yKey"), "");
                        if (!yKey.isBlank() && hasNumeric(rows, yKey)) {
                            values.add(Map.of("name", firstTextValue(map.get("name"), yKey), "yKey", yKey));
                        }
                    }
                }
            }
            if (values.isEmpty()) {
                Object y = spec.get("y");
                List<?> yKeys = y instanceof List<?> list ? list : (y == null ? List.of() : List.of(y));
                for (Object item : yKeys) {
                    String yKey = String.valueOf(item);
                    if (!yKey.isBlank() && hasNumeric(rows, yKey)) {
                        values.add(Map.of("name", yKey, "yKey", yKey));
                    }
                }
            }
            if (values.isEmpty()) {
                for (String column : columns) {
                    if (!column.equals(xKey) && hasNumeric(rows, column)) {
                        values.add(Map.of("name", column, "yKey", column));
                    }
                    if (values.size() >= 4) {
                        break;
                    }
                }
            }
            return values;
        }

        private static String normalizeVisualizationType(String type, List<Map<String, Object>> rows, List<Map<String, Object>> series) {
            String normalized = type == null ? "" : type.toLowerCase();
            if ("metrics".equals(normalized)) {
                return "metric";
            }
            if ("metric".equals(normalized) || "table".equals(normalized)) {
                return normalized;
            }
            return series.isEmpty() ? (rows.isEmpty() ? "metric" : "table") : "chart";
        }

        private static String chooseChartType(Map<String, Object> spec,
                                       List<Map<String, Object>> rows,
                                       String xKey,
                                       List<Map<String, Object>> series) {
            String requested = firstTextValue(spec.get("chartType"), spec.get("chart"), "").toLowerCase();
            if (List.of("line", "bar", "pie", "scatter").contains(requested)) {
                return requested;
            }
            if (series.size() >= 2 && rows.size() > 2 && !isTimeKey(xKey, rows)) {
                return "scatter";
            }
            String label = (firstTextValue(spec.get("title"), "") + " " + firstTextValue(series.isEmpty() ? null : series.get(0).get("name"), "")).toLowerCase();
            if (rows.size() > 1 && rows.size() <= 8 && (label.contains("share") || label.contains("ratio") || label.contains("percent") || label.contains("鍗犳瘮") || label.contains("姣斾緥"))) {
                return "pie";
            }
            return isTimeKey(xKey, rows) ? "line" : "bar";
        }

        private static String firstNonNumericColumn(List<String> columns, List<Map<String, Object>> rows) {
            return columns.stream()
                .filter(column -> !hasNumeric(rows, column))
                .findFirst()
                .orElse(null);
        }

        private static boolean hasNumeric(List<Map<String, Object>> rows, String key) {
            return rows.stream().anyMatch(row -> number(row.get(key)) != null);
        }

        private static boolean isTimeKey(String key, List<Map<String, Object>> rows) {
            String normalized = key == null ? "" : key.toLowerCase();
            if (normalized.contains("date") || normalized.contains("time") || normalized.contains("month") || normalized.contains("year") || normalized.contains("day") || normalized.contains("week") || normalized.contains("quarter")) {
                return true;
            }
            return rows.stream().anyMatch(row -> {
                Object value = row.get(key);
                if (value == null) {
                    return false;
                }
                try {
                    Instant.parse(String.valueOf(value));
                    return true;
                } catch (Exception ignored) {
                    return false;
                }
            });
        }

        private static Double number(Object value) {
            if (value instanceof Number number) {
                return number.doubleValue();
            }
            if (value == null) {
                return null;
            }
            try {
                return Double.parseDouble(String.valueOf(value).replace(",", ""));
            } catch (NumberFormatException ex) {
                return null;
            }
        }

        private static String firstTextValue(Object... values) {
            for (Object value : values) {
                if (value != null && !String.valueOf(value).isBlank()) {
                    return String.valueOf(value).trim();
                }
            }
            return "";
        }

        private static Object firstPresent(Object first, Object second) {
            return first == null ? second : first;
        }
    }

    private record UiResponseContract(
        String contractVersion,
        String status,
        String answer,
        String reportHtml,
        List<Map<String, Object>> citations,
        List<Map<String, Object>> evidencePremises,
        Double confidence,
        String evidenceSummary,
        Map<String, Object> visualization,
        Object visualizationSpec,
        Object analyticalReport,
        Object visualReport
    ) {

        private Map<String, Object> asMap() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("contractVersion", firstText(contractVersion, "ui_response_v1"));
            values.put("status", firstText(status, "UNKNOWN"));
            values.put("answer", firstText(answer, ""));
            if (reportHtml != null && !reportHtml.isBlank()) {
                values.put("reportHtml", reportHtml);
            }
            values.put("citations", citations == null ? List.of() : citations);
            values.put("evidencePremises", evidencePremises == null ? List.of() : evidencePremises);
            values.put("confidence", confidence);
            values.put("evidenceSummary", firstText(evidenceSummary, ""));
            values.put("visualization", visualization == null ? Map.of("type", "none") : visualization);
            if (visualizationSpec != null) {
                values.put("visualizationSpec", visualizationSpec);
            }
            if (analyticalReport instanceof Map<?, ?> report
                && "analytical_report.v1".equals(report.get("schemaVersion"))) {
                values.put("analyticalReport", report);
            }
            if(visualReport instanceof Map<?,?> report && com.chatchat.common.runtime.coding.VisualReportMode.SCHEMA.equals(report.get("schemaVersion")))values.put("visualReport",report);
            return values;
        }

        private static String firstText(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value.trim();
        }
    }

    private static class AgentTaskStoppedException extends CancellationException {

        private final String status;

        private AgentTaskStoppedException(String status, String message) {
            super(message);
            this.status = status;
        }
    }
}
