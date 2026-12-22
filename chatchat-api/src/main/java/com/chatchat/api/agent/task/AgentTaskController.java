package com.chatchat.api.agent.task;

import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.tool.ToolRuntimeSnapshot;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanRecord;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanStore;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.chat.task.learning.AgentEffectAnalytics;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.learning.AgentExperienceSummary;
import com.chatchat.chat.task.learning.AgentLearningService;
import com.chatchat.chat.task.core.AgentTaskFeedbackQueueService;
import com.chatchat.chat.task.core.AgentTaskFeedbackRequest;
import com.chatchat.chat.task.core.AgentRuntimeSummary;
import com.chatchat.chat.task.core.AgentTaskResponse;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.chat.task.todo.AgentTodoService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.enterprise.entity.audit.SysAuditLog;
import com.chatchat.enterprise.repository.audit.SysAuditLogRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.common.mcp.catalog.McpToolCatalogQueryPort;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@RestController
@Slf4j
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/agent/tasks")
@Tag(name = "Agent Tasks", description = "Tenant-isolated async Agent task APIs")
public class AgentTaskController {

    private final AgentTaskService taskService;
    private final TaskSubmitterNames submitters;
    private final SysAuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final ToolRuntimeProperties toolRuntimeProperties;
    private final McpToolCatalogQueryPort mcpCatalog;
    private final AgentLearningService learningService;
    private final EnterpriseAdminService enterpriseAdminService;
    private final com.chatchat.chat.skills.catalog.SkillCatalogService skillCatalogService;
    private final AgentTodoService todoService;
    private final InterpretationPlanStore interpretationPlanStore;
    private final AgentTaskFeedbackQueueService feedbackQueueService;
    private final AgentTaskEventStreamService taskEventStreamService;
    private final com.chatchat.api.security.ObjectAccessService objectAccess;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.workspace.BusinessChatResources businessResources;

    /**
     * Performs the submit operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @PostMapping
    @Operation(summary = "Submit one async Agent task")
    public ApiResponse<AgentTaskResponse> submit(@RequestBody AgentTaskSubmitRequest request,
                                                 HttpServletRequest servletRequest) {
        try {
            String authenticatedTenantId = currentTenantId(servletRequest);
            String authenticatedUserId = currentUserId(servletRequest);
            if (authenticatedTenantId != null) {
                request.setTenantId(authenticatedTenantId);
            }
            if (authenticatedUserId != null) {
                request.setUserId(authenticatedUserId);
            }
            String requestedAgentId = firstText(request.getSkillId(), request.getAgentId());
            String currentUserId = authenticatedUserId;
            var openPage = servletRequest.getAttribute(com.chatchat.api.enterprise.OpenPageService.REQUEST_SCOPE)
                instanceof com.chatchat.api.enterprise.OpenPageService.Access scope ? scope : null;
            boolean openPagePlainChat = openPage != null && isOpenPagePlainChat(request, openPage);
            if (currentUserId != null && !openPagePlainChat
                && (openPage != null || !enterpriseAdminService.hasAllAgentAccess(currentUserId))) {
                if (requestedAgentId == null) return ApiResponse.badRequest("Select an authorized published Agent");
                if (!skillCatalogService.isPublished(requestedAgentId))
                    return ApiResponse.badRequest("Select an authorized published Agent");
            }
            if (!openPagePlainChat && requestedAgentId != null
                && currentUserId != null
                && !(openPage == null ? enterpriseAdminService.canAccessAgent(currentUserId, requestedAgentId)
                    : com.chatchat.api.enterprise.OpenPageService.allowsAgent(enterpriseAdminService, openPage, requestedAgentId))) {
                return ApiResponse.badRequest("Current role is not allowed to use this Agent");
            }
            if ((request.getUserId() == null || request.getUserId().isBlank()) && currentUsername(servletRequest) != null) {
                request.setUserId(currentUsername(servletRequest));
            }
            if (openPagePlainChat) {
                request.setAvailableTools(List.of());
            }
            if (request.getToolInput() != null && request.getToolInput().containsKey("businessReferences")) {
                businessResources.apply(servletRequest, request, requestedAgentId);
            }
            return ApiResponse.success(taskService.submit(request), "Agent task submitted");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Agent task submission failed: " + e.getMessage());
        }
    }

    private static boolean isOpenPagePlainChat(AgentTaskSubmitRequest request,
            com.chatchat.api.enterprise.OpenPageService.Access scope) {
        return "llm_chat".equalsIgnoreCase(request.getMode())
            && generalChatId(request.getAgentId()) && generalChatId(request.getSkillId())
            && scope.user().permissionCodes().contains("workspace:chat:interact");
    }

    private static boolean generalChatId(String id) {
        return id == null || id.isBlank() || "general".equals(id);
    }

    /**
     * Returns the get.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return the get
     */
    @GetMapping("/{taskId}")
    @Operation(summary = "Get latest Agent task status")
    public ApiResponse<TaskSubmitterNames.Task> get(@RequestParam("tenantId") String tenantId,
                                              @PathVariable("taskId") String taskId,
                                              HttpServletRequest servletRequest) {
        try {
            String tenant = scopedTenantId(servletRequest, tenantId);
            return taskService.get(tenant, taskId)
                .map(task -> ApiResponse.success(submitters.task(tenant, task)))
                .orElseGet(() -> ApiResponse.notFound("Task not found: " + taskId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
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
    @GetMapping
    @Operation(summary = "List latest Agent tasks")
    public ApiResponse<List<AgentTaskResponse>> list(@RequestParam("tenantId") String tenantId,
                                                     @RequestParam(value = "sessionId", required = false) String sessionId,
                                                     @RequestParam(value = "page", defaultValue = "1") int page,
                                                     @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
                                                     HttpServletRequest servletRequest) {
        try {
            if (objectAccess.user(servletRequest) != null && !objectAccess.canManageTasks(servletRequest))
                return ApiResponse.success(taskService.listOwned(scopedTenantId(servletRequest, tenantId),
                    objectAccess.ownerAliases(servletRequest), sessionId, null, null, page, pageSize).items());
            return ApiResponse.success(taskService.list(scopedTenantId(servletRequest, tenantId), sessionId, page, pageSize));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @GetMapping("/page")
    @Operation(summary = "Page and search Agent tasks")
    public ApiResponse<TaskSubmitterNames.Page> page(
        @RequestParam("tenantId") String tenantId,
        @RequestParam(value = "keyword", required = false) String keyword,
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "page", defaultValue = "1") int page,
        @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
        HttpServletRequest servletRequest
    ) {
        try {
            String tenant = scopedTenantId(servletRequest, tenantId);
            var visible = objectAccess.user(servletRequest) != null && !objectAccess.canManageTasks(servletRequest)
                ? taskService.listOwned(tenant, objectAccess.ownerAliases(servletRequest), null, keyword, status, page, pageSize)
                : taskService.listPage(tenant, keyword, status, page, pageSize);
            return ApiResponse.success(submitters.page(tenant, visible));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Runs the configured startup logic.
     *
     * @param tenantId the tenant id value
     * @param latestLimit the latest limit value
     * @return the operation result
     */
    @GetMapping("/runtime")
    @Operation(summary = "Get Agent Runtime dashboard summary")
    public ApiResponse<AgentRuntimeSummary> runtime(@RequestParam("tenantId") String tenantId,
                                                    @RequestParam(value = "latestLimit", defaultValue = "10") int latestLimit,
                                                    HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.summarizeRuntime(scopedTenantId(servletRequest, tenantId), latestLimit));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @GetMapping("/runtime/todos")
    @Operation(summary = "List Runtime todos that need human handling")
    public ApiResponse<AgentTodoService.TodoTaskPayload> todos(@RequestParam("tenantId") String tenantId,
                                                               @RequestParam(value = "userId", required = false) String userId,
                                                               @RequestParam(value = "limit", defaultValue = "20") int limit,
                                                               HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(todoService.listTodos(
                scopedTenantId(servletRequest, tenantId),
                scopedUserId(servletRequest, userId),
                limit
            ));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @PostMapping("/runtime/todos/{todoId}/actions")
    @Operation(summary = "Resolve one Runtime todo")
    public ApiResponse<AgentTodoService.TodoActionResult> todoAction(@PathVariable("todoId") String todoId,
                                                                     @RequestParam(value = "tenantId", required = false) String tenantId,
                                                                     @RequestBody AgentTodoService.TodoActionRequest request,
                                                                     HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(todoService.executeAction(
                scopedTenantId(servletRequest, tenantId), todoId, request
            ), "Runtime todo handled");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Runtime todo action failed: " + e.getMessage());
        }
    }

    /**
     * Converts the value to ol audits.
     *
     * @param tenantId the tenant id value
     * @param outcome the outcome value
     * @param limit the limit value
     * @return the converted ol audits
     */
    @GetMapping("/runtime/tool-audits")
    @Operation(summary = "List recent tenant tool runtime audit logs")
    public ApiResponse<List<ToolAuditView>> toolAudits(@RequestParam("tenantId") String tenantId,
                                                       @RequestParam(value = "outcome", required = false) String outcome,
                                                       @RequestParam(value = "limit", defaultValue = "20") int limit,
                                                       HttpServletRequest servletRequest) {
        try {
            String normalizedTenant = scopedTenantId(servletRequest, tenantId);
            String normalizedOutcome = normalizeText(outcome);
            int normalizedLimit = Math.max(1, Math.min(limit, 50));
            List<ToolAuditView> data = auditLogRepository
                .findTop100ByTenantIdAndModuleNameOrderByCreatedAtDesc(normalizedTenant, "tool_runtime")
                .stream()
                .filter(log -> normalizedOutcome == null || normalizedOutcome.equalsIgnoreCase(log.getResult()))
                .limit(normalizedLimit)
                .map(this::toToolAuditView)
                .toList();
            return ApiResponse.success(data);
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Performs the events operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param limit the limit value
     * @param afterSequence optional exclusive event sequence cursor
     * @return the operation result
     */
    @GetMapping("/{taskId}/events")
    @Operation(summary = "List RocksDB Agent event history for one task")
    public ApiResponse<List<AgentEvent>> events(@RequestParam("tenantId") String tenantId,
                                                @PathVariable("taskId") String taskId,
                                                @RequestParam(value = "limit", defaultValue = "50") int limit,
                                                @RequestParam(value = "afterSequence", required = false) Long afterSequence,
                                                HttpServletRequest servletRequest) {
        try {
            String scopedTenant = scopedTenantId(servletRequest, tenantId);
            List<AgentEvent> events = afterSequence == null
                ? taskService.listEvents(scopedTenant, taskId, limit)
                : taskService.listEventsAfter(scopedTenant, taskId, Math.max(0L, afterSequence), limit);
            String viewer = currentUserId(servletRequest);
            return ApiResponse.success(taskEventStreamService.stageHistoryForViewer(events, viewer));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @GetMapping(value = "/{taskId}/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Stream ordered Agent task events")
    public SseEmitter streamEvents(@RequestParam("tenantId") String tenantId,
                                   @PathVariable("taskId") String taskId,
                                   @RequestParam(value = "afterSequence", required = false) Long afterSequence,
                                   @RequestParam(value = "limit", defaultValue = "100") int limit,
                                   @RequestParam(value = "pollIntervalMs", defaultValue = "250") long pollIntervalMs,
                                   @RequestParam(value = "timeoutMs", defaultValue = "1800000") long timeoutMs,
                                   HttpServletRequest servletRequest) {
        return taskEventStreamService.stream(scopedTenantId(servletRequest, tenantId), taskId,
            eventCursor(afterSequence, servletRequest.getHeader("Last-Event-ID")),
            limit, pollIntervalMs, timeoutMs, currentUserId(servletRequest));
    }

    private long eventCursor(Long afterSequence, String lastEventId) {
        if (afterSequence != null) return Math.max(0L, afterSequence);
        if (lastEventId != null && !lastEventId.isBlank()) {
            try { return Math.max(0L, Long.parseLong(lastEventId.trim())); }
            catch (NumberFormatException ignored) { }
        }
        return 0L;
    }

    @GetMapping("/{taskId}/plan")
    @Operation(summary = "Get latest InterpretationPlan snapshot for one task")
    public ApiResponse<InterpretationPlanRecord> plan(@RequestParam("tenantId") String tenantId,
                                                      @PathVariable("taskId") String taskId,
                                                      HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(interpretationPlanStore
                .getSnapshot(scopedTenantId(servletRequest, tenantId), taskId).orElse(null));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @GetMapping("/{taskId}/plan-dag")
    @Operation(summary = "Get latest InterpretationPlan DAG for one task")
    public ApiResponse<Map<String, Object>> planDag(@RequestParam("tenantId") String tenantId,
                                                    @PathVariable("taskId") String taskId,
                                                    HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(interpretationPlanStore
                .getSnapshot(scopedTenantId(servletRequest, tenantId), taskId)
                .map(this::toPlanDagPayload)
                .orElse(null));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    @GetMapping("/{taskId}/plan/versions")
    @Operation(summary = "List InterpretationPlan versions for one task")
    public ApiResponse<List<InterpretationPlanRecord>> planVersions(@RequestParam("tenantId") String tenantId,
                                                                    @PathVariable("taskId") String taskId,
                                                                    HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(interpretationPlanStore
                .listVersions(scopedTenantId(servletRequest, tenantId), taskId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Performs the poll result operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @param timeoutMs the timeout ms value
     * @return the operation result
     */
    @GetMapping("/{taskId}/result")
    @Operation(summary = "Poll Agent task result queue")
    public ApiResponse<AgentEvent> pollResult(@RequestParam("tenantId") String tenantId,
                                              @PathVariable("taskId") String taskId,
                                              @RequestParam(value = "timeoutMs", defaultValue = "1200") long timeoutMs,
                                              HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService
                .pollResult(scopedTenantId(servletRequest, tenantId), taskId, timeoutMs).orElse(null));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Returns whether cancel.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return whether the condition is satisfied
     */
    @PostMapping("/{taskId}/cancel")
    @Operation(summary = "Cancel one active Agent task")
    public ApiResponse<AgentTaskResponse> cancel(@RequestParam("tenantId") String tenantId,
                                                 @PathVariable("taskId") String taskId,
                                                 HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.cancel(
                scopedTenantId(servletRequest, tenantId), taskId
            ), "Agent task cancelled");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Agent task cancellation failed: " + e.getMessage());
        }
    }

    @PostMapping("/{taskId}/stage-review")
    @Operation(summary = "Resolve a completed interactive workflow stage")
    public ApiResponse<AgentTaskResponse> reviewStage(@RequestParam("tenantId") String tenantId,
                                                      @PathVariable("taskId") String taskId,
                                                      @RequestBody StageDecision decision,
                                                      HttpServletRequest request) {
        try {
            if (decision == null || decision.stage() == null || decision.attemptId() == null
                || decision.attemptId().isBlank()) {
                throw new IllegalArgumentException("An attempt, stage and valid choice are required");
            }
            String tenant = scopedTenantId(request, tenantId);
            String user = currentUserId(request);
            if ("REVISE".equals(decision.choice())) {
                return ApiResponse.success(taskService.reviseStage(tenant, user, taskId,
                    decision.attemptId(), decision.stage(), decision.correctedQuestion()));
            }
            if (!("CONTINUE".equals(decision.choice()) || "STOP".equals(decision.choice()))
                    || decision.correctedQuestion() != null) {
                throw new IllegalArgumentException("An attempt, stage and valid choice are required");
            }
            return ApiResponse.success(taskService.decideStage(tenant, user, taskId,
                decision.attemptId(), decision.stage(), "CONTINUE".equals(decision.choice())));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return ApiResponse.badRequest(failure.getMessage());
        }
    }

    public record StageDecision(String attemptId, com.chatchat.agents.runtime.stage.AgentStageReview.Stage stage,
                                String choice, String correctedQuestion) {}

    @PostMapping("/{taskId}/interactions/{interactionId}/response")
    @Operation(summary = "Answer a pending planning interaction")
    public ApiResponse<AgentTaskResponse> answerInteraction(@RequestParam("tenantId") String tenantId,
            @PathVariable("taskId") String taskId, @PathVariable("interactionId") String interactionId,
            @RequestBody InteractionResponseBody response, HttpServletRequest request) {
        try {
            if (response == null) throw new IllegalArgumentException("A planning interaction response is required");
            return ApiResponse.success(taskService.answerPlanningInput(scopedTenantId(request, tenantId),
                currentUserId(request), taskId, response.attemptId(), interactionId,
                response.revision(), response.requestId(), response.value()));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return ApiResponse.badRequest(failure.getMessage());
        }
    }

    public record InteractionResponseBody(String attemptId, int revision, String requestId, String value) {}

    @PostMapping("/runtime/tasks/{taskId}/confirm")
    @Operation(summary = "Confirm one waiting Runtime task")
    public ApiResponse<AgentTaskResponse> confirm(@RequestParam("tenantId") String tenantId,
                                                  @PathVariable("taskId") String taskId,
                                                  @RequestBody(required = false) AgentTaskSubmitRequest request,
                                                  HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.confirm(
                scopedTenantId(servletRequest, tenantId), taskId, request
            ), "Runtime task confirmed");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Runtime task confirmation failed: " + e.getMessage());
        }
    }

    @PostMapping("/runtime/tasks/{taskId}/reject")
    @Operation(summary = "Reject one waiting Runtime task")
    public ApiResponse<AgentTaskResponse> reject(@RequestParam("tenantId") String tenantId,
                                                 @PathVariable("taskId") String taskId,
                                                 @RequestBody(required = false) Map<String, Object> request,
                                                 HttpServletRequest servletRequest) {
        try {
            String userId = scopedUserId(
                servletRequest,
                request == null ? null : stringValue(request.get("userId"))
            );
            return ApiResponse.success(taskService.reject(
                scopedTenantId(servletRequest, tenantId), taskId, userId
            ), "Runtime task rejected");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Runtime task rejection failed: " + e.getMessage());
        }
    }

    @PostMapping("/runtime/tasks/{taskId}/kill")
    @Operation(summary = "Kill one active Runtime task")
    public ApiResponse<AgentTaskResponse> kill(@RequestParam("tenantId") String tenantId,
                                               @PathVariable("taskId") String taskId,
                                               HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.kill(
                scopedTenantId(servletRequest, tenantId), taskId
            ), "Runtime task killed");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Runtime task kill failed: " + e.getMessage());
        }
    }

    /**
     * Performs the retry operation.
     *
     * @param tenantId the tenant id value
     * @param taskId the task id value
     * @return the operation result
     */
    @PostMapping("/{taskId}/retry")
    @Operation(summary = "Retry one failed or cancelled Agent task")
    public ApiResponse<AgentTaskResponse> retry(@RequestParam("tenantId") String tenantId,
                                                @PathVariable("taskId") String taskId,
                                                HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.retry(
                scopedTenantId(servletRequest, tenantId), taskId
            ), "Agent task retried");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Agent task retry failed: " + e.getMessage());
        }
    }

    private String currentUserId(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_ID);
        return value == null ? null : String.valueOf(value);
    }

    private String currentUsername(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(ApiAuthenticationFilter.CURRENT_USERNAME);
        return value == null ? null : String.valueOf(value);
    }

    private String currentTenantId(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID);
        return value == null ? null : normalizeText(String.valueOf(value));
    }

    private String scopedTenantId(HttpServletRequest request, String requestedTenantId) {
        return requireTenant(firstText(currentTenantId(request), requestedTenantId));
    }

    private String scopedUserId(HttpServletRequest request, String requestedUserId) {
        String currentUserId = currentUserId(request);
        if (currentUserId == null
            || enterpriseAdminService.hasPermission(currentUserId, "platform:tasks:all")) {
            return normalizeText(requestedUserId);
        }
        return currentUserId;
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

    /**
     * Performs the effect analytics operation.
     *
     * @param tenantId the tenant id value
     * @param lowScoreLimit the low score limit value
     * @return the operation result
     */
    @GetMapping("/runtime/effects")
    @Operation(summary = "Get Agent effect analytics from user feedback")
    public ApiResponse<AgentEffectAnalytics> effects(@RequestParam(value = "tenantId", required = false) String tenantId,
                                                     @RequestParam(value = "lowScoreLimit", defaultValue = "10") int lowScoreLimit,
                                                     HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(taskService.summarizeEffectAnalytics(
                scopedTenantId(servletRequest, tenantId), lowScoreLimit
            ));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Performs the experiences operation.
     *
     * @param tenantId the tenant id value
     * @param limit the limit value
     * @return the operation result
     */
    @GetMapping("/runtime/experiences")
    @Operation(summary = "Get Agent Experience Store entries and scenario metrics")
    public ApiResponse<AgentExperienceSummary> experiences(@RequestParam("tenantId") String tenantId,
                                                           @RequestParam(value = "limit", defaultValue = "20") int limit,
                                                           HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(learningService.summarize(
                scopedTenantId(servletRequest, tenantId), limit
            ));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    /**
     * Performs the tool governance operation.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    @GetMapping("/runtime/tool-governance")
    @Operation(summary = "List tool governance levels and default runtime actions")
    public ApiResponse<ToolGovernanceSummary> toolGovernance(@RequestParam("tenantId") String tenantId,
                                                             HttpServletRequest servletRequest) {
        try {
            String normalizedTenant = scopedTenantId(servletRequest, tenantId);
            Map<String, McpToolCatalogQueryPort.RegisteredTool> mcpToolsByName = safelyRegisteredMcpTools()
                .stream()
                .collect(Collectors.toMap(
                    McpToolCatalogQueryPort.RegisteredTool::localToolName,
                    Function.identity(),
                    (left, right) -> left,
                    LinkedHashMap::new
                ));
            Map<String, ToolRuntimeSnapshot.ToolMetric> runtimeMetrics = taskService
                .summarizeRuntime(normalizedTenant, 1)
                .toolRuntime()
                .topTools()
                .stream()
                .collect(Collectors.toMap(
                    ToolRuntimeSnapshot.ToolMetric::toolName,
                    Function.identity(),
                    (left, right) -> left,
                    LinkedHashMap::new
                ));
            Set<String> names = new LinkedHashSet<>(toolRegistry.getAllToolNames());
            names.addAll(mcpToolsByName.keySet());
            List<ToolGovernanceView> tools = names.stream()
                .filter(name -> name != null && !name.isBlank())
                .map(name -> toToolGovernanceView(name, mcpToolsByName.get(name), runtimeMetrics.get(name)))
                .sorted(Comparator.comparing(ToolGovernanceView::runtimeLevel).thenComparing(ToolGovernanceView::toolName))
                .toList();
            Map<String, Long> levelCounts = tools.stream()
                .collect(Collectors.groupingBy(ToolGovernanceView::runtimeLevel, LinkedHashMap::new, Collectors.counting()));
            return ApiResponse.success(new ToolGovernanceSummary(normalizedTenant, tools.size(), levelCounts, tools));
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        }
    }

    private List<McpToolCatalogQueryPort.RegisteredTool> safelyRegisteredMcpTools() {
        try {
            return mcpCatalog.registeredTools();
        } catch (RuntimeException ex) {
            log.warn("MCP catalog unavailable while building tool governance view; returning local registry only: {}",
                ex.getMessage());
            return List.of();
        }
    }

    @PostMapping("/{taskId}/feedback")
    @Operation(summary = "Record product discovery feedback for one completed Agent task")
    public ApiResponse<AgentTaskResponse> feedback(@RequestParam("tenantId") String tenantId,
                                                   @PathVariable("taskId") String taskId,
                                                   @Valid @RequestBody AgentTaskFeedbackRequest request,
                                                   HttpServletRequest servletRequest) {
        try {
            return ApiResponse.success(feedbackQueueService.enqueueFeedback(
                scopedTenantId(servletRequest, tenantId), taskId, request
            ), "Agent task feedback queued");
        } catch (IllegalArgumentException e) {
            return ApiResponse.badRequest(e.getMessage());
        } catch (Exception e) {
            return ApiResponse.internalError("Agent task feedback failed: " + e.getMessage());
        }
    }

    /**
     * Converts the value to tool audit view.
     *
     * @param log the log value
     * @return the converted tool audit view
     */
    private ToolAuditView toToolAuditView(SysAuditLog log) {
        JsonNode detail = readJson(log.getDetail());
        return new ToolAuditView(
            log.getId(),
            log.getCreatedAt(),
            log.getTenantId(),
            firstText(textValue(detail, "toolName"), log.getResourceId()),
            firstText(textValue(detail, "outcome"), log.getResult()),
            log.getResult(),
            firstText(textValue(detail, "userId"), log.getActorId()),
            textValue(detail, "mode"),
            textValue(detail, "serviceId"),
            textValue(detail, "requestId"),
            textValue(detail, "conversationId"),
            longValue(detail, "durationMs"),
            textValue(detail, "errorCode"),
            textValue(detail, "errorMessage")
        );
    }

    private Map<String, Object> toPlanDagPayload(InterpretationPlanRecord record) {
        Map<String, Object> dag = record.dag() == null || record.dag().isEmpty()
            ? readJsonMap(record.dagJson())
            : new LinkedHashMap<>(record.dag());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenantId", record.tenantId());
        payload.put("taskId", record.taskId());
        payload.put("planId", record.planId());
        payload.put("version", record.version());
        payload.put("status", record.status());
        payload.put("createdAt", record.createdAt());
        payload.put("updatedAt", record.updatedAt());
        payload.put("nodes", dag.getOrDefault("nodes", List.of()));
        payload.put("edges", dag.getOrDefault("edges", List.of()));
        payload.put("summary", dag.getOrDefault("summary", Map.of()));
        return payload;
    }

    private Map<String, Object> readJsonMap(String value) {
        if (value == null || value.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(value, new TypeReference<>() {
            });
        } catch (Exception ex) {
            return Map.of("raw", value);
        }
    }

    private ToolGovernanceView toToolGovernanceView(String toolName,
                                                    McpToolCatalogQueryPort.RegisteredTool mcpTool,
                                                    ToolRuntimeSnapshot.ToolMetric metric) {
        ToolMetadata metadata = toolRegistry.getToolMetadata(toolName);
        ToolRegistry.Tool simpleTool = toolRegistry.getTool(toolName);
        String runtimeLevel = normalizeRuntimeLevel(firstText(
            configuredRuntimeLevel(toolName),
            metadata == null ? null : metadata.getRuntimeLevel(),
            toolRuntimeProperties.getDefaultRuntimeLevel()
        ));
        String sourceType = mcpTool == null ? "backend" : "mcp";
        return new ToolGovernanceView(
            toolName,
            firstText(metadata == null ? null : metadata.getTitle(), simpleTool == null ? null : simpleTool.getName(), toolName),
            sourceType,
            mcpTool == null ? null : mcpTool.serviceId(),
            mcpTool == null ? null : mcpTool.serviceName(),
            runtimeLevel,
            actionForRuntimeLevel(runtimeLevel),
            "confirm_required".equals(runtimeLevel),
            "forbidden".equals(runtimeLevel),
            mcpTool != null,
            metadata == null ? null : metadata.getRiskLevel(),
            metadata == null ? null : metadata.getOperationType(),
            metadata != null && metadata.isRequiresAuth(),
            metadata != null && metadata.isRateLimited(),
            metric == null ? 0L : metric.totalCalls(),
            metric == null ? 0L : metric.successCalls(),
            metric == null ? 0L : metric.failedCalls(),
            metric == null ? 0L : metric.deniedCalls(),
            metric == null ? 0L : metric.rateLimitedCalls(),
            metric == null ? 0L : metric.circuitOpenRejects()
        );
    }

    /**
     * Reads the json.
     *
     * @param value the value value
     * @return the operation result
     */
    private JsonNode readJson(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(value);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Performs the long value operation.
     *
     * @param node the node value
     * @param field the field value
     * @return the operation result
     */
    private Long longValue(JsonNode node, String field) {
        if (node == null || field == null || field.isBlank()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asLong();
    }

    /**
     * Performs the text value operation.
     *
     * @param node the node value
     * @param field the field value
     * @return the operation result
     */
    private String textValue(JsonNode node, String field) {
        if (node == null || field == null || field.isBlank()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : normalizeText(value.asText());
    }

    /**
     * Performs the require tenant operation.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    private String requireTenant(String tenantId) {
        String value = normalizeText(tenantId);
        if (value == null) {
            throw new IllegalArgumentException("Tenant ID cannot be empty");
        }
        return value;
    }

    /**
     * Normalizes the text.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeText(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String configuredRuntimeLevel(String toolName) {
        if (toolRuntimeProperties.getLevelPolicy() == null || toolName == null) {
            return null;
        }
        return toolRuntimeProperties.getLevelPolicy().get(toolName);
    }

    private String normalizeRuntimeLevel(String value) {
        String normalized = normalizeText(value);
        if (normalized == null) {
            return "readonly";
        }
        normalized = normalized.toLowerCase().replace('-', '_');
        return switch (normalized) {
            case "suggestion", "confirm_required", "forbidden" -> normalized;
            default -> "readonly";
        };
    }

    private String actionForRuntimeLevel(String runtimeLevel) {
        return switch (normalizeRuntimeLevel(runtimeLevel)) {
            case "forbidden" -> "deny";
            case "confirm_required" -> "ask_before_execute";
            default -> "auto_execute";
        };
    }

    /**
     * Performs the first text operation.
     *
     * @param primary the primary value
     * @param fallback the fallback value
     * @return the operation result
     */
    private String firstText(String primary, String fallback) {
        return primary == null || primary.isBlank() ? fallback : primary;
    }

    private String firstText(String first, String second, String third) {
        return firstText(firstText(first, second), third);
    }

    public record ToolAuditView(
        String id,
        Instant createdAt,
        String tenantId,
        String toolName,
        String outcome,
        String result,
        String userId,
        String mode,
        String serviceId,
        String requestId,
        String conversationId,
        Long durationMs,
        String errorCode,
        String errorMessage
    ) {
    }

    public record ToolGovernanceSummary(
        String tenantId,
        int totalTools,
        Map<String, Long> levelCounts,
        List<ToolGovernanceView> tools
    ) {
    }

    public record ToolGovernanceView(
        String toolName,
        String displayName,
        String sourceType,
        String serviceId,
        String serviceName,
        String runtimeLevel,
        String defaultAction,
        boolean confirmationRequired,
        boolean disabled,
        boolean mcpSynchronized,
        String riskLevel,
        String operationType,
        boolean requiresAuth,
        boolean rateLimited,
        long totalCalls,
        long successCalls,
        long failedCalls,
        long deniedCalls,
        long rateLimitedCalls,
        long circuitOpenRejects
    ) {
    }
}
