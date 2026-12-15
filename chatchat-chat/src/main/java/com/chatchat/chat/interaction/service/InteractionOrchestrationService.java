package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionMode;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.image.ImageUnderstandingService;
import com.chatchat.common.interaction.UserFacingAnswerSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Enterprise interaction orchestration entry.
 *
 * Responsibilities:
 * - Resolve interaction mode
 * - Maintain request/conversation context
 * - Route execution to mode-specific handlers
 * - Apply unified response envelope metadata
 */
@Slf4j
@Service
public class InteractionOrchestrationService {

    private final Map<InteractionMode, InteractionModeHandler> handlers;
    private final ConversationMemoryService memoryService;
    private final ImageUnderstandingService imageUnderstandingService;
    private final ConversationContextProperties contextProperties;
    private final AnalysisAnswerFallback analysisFallback;

    /**
     * Creates a new InteractionOrchestrationService instance.
     *
     * @param modeHandlers the mode handlers value
     * @param memoryService the memory service value
     */
    @Autowired
    public InteractionOrchestrationService(List<InteractionModeHandler> modeHandlers,
                                           ConversationMemoryService memoryService,
                                           ImageUnderstandingService imageUnderstandingService,
                                           ConversationContextProperties contextProperties,
                                           AnalysisAnswerFallback analysisFallback) {
        this.handlers = modeHandlers.stream()
            .collect(Collectors.toMap(InteractionModeHandler::mode, Function.identity()));
        this.memoryService = memoryService;
        this.analysisFallback = analysisFallback;
        this.imageUnderstandingService = imageUnderstandingService;
        this.contextProperties = contextProperties == null ? new ConversationContextProperties() : contextProperties;
    }

    public InteractionOrchestrationService(List<InteractionModeHandler> modeHandlers,
                                           ConversationMemoryService memoryService,
                                           ImageUnderstandingService imageUnderstandingService,
                                           ConversationContextProperties contextProperties) {
        this(modeHandlers, memoryService, imageUnderstandingService, contextProperties, null);
    }

    public InteractionOrchestrationService(List<InteractionModeHandler> modeHandlers,
                                           ConversationMemoryService memoryService,
                                           ImageUnderstandingService imageUnderstandingService) {
        this(modeHandlers, memoryService, imageUnderstandingService, new ConversationContextProperties());
    }

    /**
     * Creates a new InteractionOrchestrationService instance.
     *
     * @param modeHandlers the mode handlers value
     * @param memoryService the memory service value
     */
    public InteractionOrchestrationService(List<InteractionModeHandler> modeHandlers,
                                           ConversationMemoryService memoryService) {
        this(modeHandlers, memoryService, null, new ConversationContextProperties());
    }

    /**
     * Performs the chat operation.
     *
     * @param request the request value
     * @return the operation result
     */
    public InteractionResponse chat(InteractionRequest request) {
        InteractionRequestGuard.validate(request, contextProperties);

        InteractionMode configuredMode = InteractionMode.from(request.getMode());
        InteractionMode mode = configuredMode == InteractionMode.ROLE_CHAT && skills != null
            && AgentToolPolicyResolver.hasMcpBinding(skills.resolve(request.getSkillId()))
                ? InteractionMode.AGENT_CHAT : configuredMode;
        InteractionModeHandler handler = handlers.get(mode);
        if (handler == null) {
            throw new IllegalArgumentException("No handler configured for mode: " + mode.code());
        }

        var review = com.chatchat.agents.runtime.stage.AgentStageReview.current();
        String requestId = review == null ? UUID.randomUUID().toString()
            : String.valueOf(request.getToolInput().get("__executionAttemptId"));
        String agentTaskId = agentTaskId(request);
        String tenantId = normalizeTenantId(request.getTenantId());
        String conversationId = InteractionExecution.measure(request,"CONVERSATION_INITIALIZATION",()->memoryService.ensureConversationId(
            tenantId, request.getConversationId(), request.getUserId(), request.getRequestSource()));
        int historyWindow = request.getHistoryWindow() == null
            ? contextProperties.getRecentMessageLimit()
            : request.getHistoryWindow();
        long startedAt = System.currentTimeMillis();

        InteractionContext context = InteractionExecution.measure(request,"HISTORY_AND_EVIDENCE_PREPARATION",()->InteractionContext.builder()
            .requestId(requestId)
            .conversationId(conversationId)
            .mode(mode)
            .startedAtMs(startedAt)
            .conversationSummary(memoryService.summary(tenantId, conversationId).map(summary -> summary.summary()).orElse(""))
            .conversationEvidence(memoryService.conversationEvidenceProjection(
                tenantId,
                conversationId,
                contextProperties.getEvidenceLedgerMessageLimit(),
                contextProperties.getEvidenceProjectionMaxEntries()))
            .explorationParentContext(request.getConversationId() != null
                && request.getConversationId().startsWith("exploration-")
                && request.getToolInput() != null
                && request.getToolInput().get(InteractionContext.EXPLORATION_PARENT_CONTEXT) instanceof String parentContext
                    ? parentContext : null)
            .history(memoryService.recent(tenantId, conversationId, historyWindow))
            .build());

        String originalQuery = request.getQuery();
        request.setQuery(appendImageContext(originalQuery, buildImageContext(request)));
        if (!latestMessageIsSameUserQuestion(context.history(), originalQuery)) {
            memoryService.append(conversationId, "user", request.getQuery());
        }
        InteractionResponse response = com.chatchat.agents.runtime.stage.AgentStageReview.checkpoint(review,
            com.chatchat.agents.runtime.stage.AgentStageReview.Stage.ANALYZE, InteractionResponse.class,
            () -> InteractionExecution.measure(request, "HANDLER_EXECUTION",
                () -> handle(request, context, handler, originalQuery)),
            this::reviewableAnswer);

        if (response == null) {
            response = InteractionResponse.builder()
                .answer("No response generated")
                .build();
        }

        CapabilityWorkflowRuntime.projectOutcome(response);
        boolean modelNativeV2 = response.getMetadata() != null
            && response.getMetadata().get("agent") instanceof Map<?,?> agentMetadata
            && com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.VERSION.equals(agentMetadata.get("modelAnalysisProtocol"));
        if (!modelNativeV2) response.setAnswer(UserFacingAnswerSanitizer.sanitize(response.getAnswer()));
        if (review != null && reviewableAnswer(response) != null) {
            com.chatchat.agents.runtime.stage.AgentStageReview.checkpoint(review,
                com.chatchat.agents.runtime.stage.AgentStageReview.Stage.DELIVER, String.class, () -> "ready",
                ready -> "分析成果已就绪，请确认交付。");
        }

        if (response.getAnswer() != null && !response.getAnswer().isBlank()) {
            if (response.getMetadata() != null && response.getMetadata().containsKey(AnalysisAnswerFallback.RECEIPT)) {
                InteractionExecution.checkCancellation(request);
            }
            memoryService.append(
                conversationId,
                "assistant",
                response.getAnswer(),
                response.getSources(),
                response.getToolTraces(),
                memoryService.responseMemoryContext(response, tenantId, conversationId, requestId),
                agentTaskId
            );
            memoryService.maybeRefreshSummary(tenantId, conversationId);
        }

        response.setConversationId(conversationId);
        response.setRequestId(requestId);
        response.setMode(mode.code());
        response.setTimestamp(System.currentTimeMillis());
        response.setLatencyMs(System.currentTimeMillis() - startedAt);

        log.info("[{}] Interaction completed. mode={}, conversationId={}",
            requestId, mode.code(), conversationId);
        return response;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.chatchat.chat.skills.catalog.SkillCatalogService skills;

    private InteractionResponse handle(InteractionRequest request, InteractionContext context,
                                       InteractionModeHandler handler, String question) {
        boolean agentMode = context.mode() == InteractionMode.AGENT_CHAT;
        if (analysisFallback == null || (!agentMode && !context.mode().isRoleConversation())) {
            return handler.handle(request, context);
        }
        var sink = InteractionExecution.answerDelta(request);
        var emitted = new java.util.concurrent.atomic.AtomicBoolean();
        if (sink != null) request.getToolInput().put(InteractionExecution.ANSWER_DELTA,
            (java.util.function.Consumer<String>) text -> { if (text != null && !text.isBlank()) emitted.set(true); sink.accept(text); });
        InteractionResponse response;
        try {
            response = handler.handle(request, context);
        } catch (RuntimeException failure) {
            if (!agentMode || emitted.get()) throw failure;
            if (sink != null) request.getToolInput().put(InteractionExecution.ANSWER_DELTA, sink);
            return analysisFallback.recover(request, context, question, null, failure);
        } finally {
            if (sink != null) request.getToolInput().put(InteractionExecution.ANSWER_DELTA, sink);
        }
        if (emitted.get()) return response;
        if (!agentMode && (response == null || response.getMetadata() == null
                || !(response.getMetadata().get("agent") instanceof Map<?, ?> agent)
                || !Boolean.TRUE.equals(agent.get("nativeAnalysisSettled")))) return response;
        return analysisFallback.recover(request, context, question, response, null);
    }

    private String reviewableAnswer(InteractionResponse response) {
        if (response == null || response.getAnswer() == null || response.getAnswer().isBlank()
            || response.getMetadata() == null) return null;
        if (response.getMetadata().containsKey(AnalysisAnswerFallback.RECEIPT)) return publicStageAnswer(response);
        Object raw = response.getMetadata().get("workflowOutcome");
        Object type = raw instanceof com.chatchat.common.runtime.capability.WorkflowOutcome outcome ? outcome.type().name()
            : raw instanceof Map<?, ?> values ? values.get("type") : null;
        return "READY_TO_ANSWER".equals(type) || "PARTIAL_RESULT".equals(type) ? publicStageAnswer(response) : null;
    }

    private String publicStageAnswer(InteractionResponse response) {
        return com.chatchat.chat.presentation.UserFacingContentSanitizer.removeInternalEvidenceMarkers(
            response.getAnswer(), response.getMetadata());
    }

    private String agentTaskId(InteractionRequest request) {
        Object value = request == null || request.getToolInput() == null
            ? null
            : request.getToolInput().get("__agentTaskId");
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        return String.valueOf(value).trim();
    }

    static boolean latestMessageIsSameUserQuestion(List<ConversationMemoryService.MessageSnapshot> history,
                                                   String query) {
        if (history == null || history.isEmpty() || query == null || query.isBlank()) {
            return false;
        }
        for (int index = history.size() - 1; index >= 0; index--) {
            ConversationMemoryService.MessageSnapshot message = history.get(index);
            if (message == null || message.content() == null || message.content().isBlank()) {
                continue;
            }
            return "user".equalsIgnoreCase(message.role())
                && message.content().trim().equals(query.trim());
        }
        return false;
    }

    private String appendImageContext(String query, String imageContext) {
        if (imageContext == null || imageContext.isBlank()) {
            return query;
        }
        StringBuilder builder = new StringBuilder();
        builder.append(query == null ? "" : query.trim());
        builder.append("\n\n");
        builder.append(imageContext);
        return builder.toString();
    }

    private String normalizeTenantId(String value) {
        return value == null || value.isBlank() ? "default" : value.trim();
    }

    private String buildImageContext(InteractionRequest request) {
        if (imageUnderstandingService == null) {
            return "";
        }
        return imageUnderstandingService.buildContext(request.getImageAnalysisIds());
    }
}
