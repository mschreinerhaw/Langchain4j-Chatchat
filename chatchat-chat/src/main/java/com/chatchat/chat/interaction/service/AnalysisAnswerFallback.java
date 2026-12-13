package com.chatchat.chat.interaction.service;

import com.chatchat.agents.runtime.stage.AgentStageReview.CollaborationMode;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.kernel.KernelViolationException;
import com.chatchat.common.runtime.analysis.execution.AnalysisProtocolException;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import com.chatchat.common.runtime.coding.CodingContractException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Delivers a basic answer after the governed analysis path has stopped. */
@Slf4j
@Component
final class AnalysisAnswerFallback {
    static final String RECEIPT = "analysisFallback";
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(45);
    private static final int MAX_OUTPUT_TOKENS = 768;
    private static final Set<WorkflowOutcome.Type> ELIGIBLE_OUTCOMES = Set.of(WorkflowOutcome.Type.FAILED,
        WorkflowOutcome.Type.TIME_BUDGET_EXHAUSTED, WorkflowOutcome.Type.MODEL_BUDGET_EXHAUSTED,
        WorkflowOutcome.Type.NO_EXECUTABLE_PLAN);
    private static final Map<String, String> STAGES = Map.ofEntries(
        Map.entry("MODEL_GATEWAY_UNAVAILABLE", "ROUTING_MODEL"),
        Map.entry("NATIVE_UNAVAILABLE", "INTERPRETATION_PLAN"),
        Map.entry("NATIVE_PLANNING_UNAVAILABLE", "INTERPRETATION_PLAN"),
        Map.entry("NATIVE_PLAN_UNAVAILABLE", "INTERPRETATION_PLAN"),
        Map.entry("NATIVE_DELIVERY_UNVERIFIED", "INTERPRETATION_PLAN"),
        Map.entry("NATIVE_ARTIFACT_UNVERIFIED", "INTERPRETATION_PLAN"),
        Map.entry("INVALID_INTERPRETATION_PLAN", "INTERPRETATION_PLAN"),
        Map.entry("INVALID_INTERPRETATION", "INTERPRETATION_PLAN"),
        Map.entry("INVALID_INTERPRETATION_OR_CATALOG", "INTERPRETATION_PLAN"),
        Map.entry("WORKFLOW_ASSEMBLY_REJECTED", "WORKFLOW_ASSEMBLY"),
        Map.entry("NO_EXECUTABLE_PLAN", "INTERPRETATION_PLAN"),
        Map.entry("NO_COMPATIBLE_COMPOSITE_PROVIDER", "WORKFLOW_ASSEMBLY"),
        Map.entry("PLANNING_EXECUTION_FAILED", "INTERPRETATION_PLAN"),
        Map.entry("DEADLINE_EXCEEDED", "INTERPRETATION_PLAN"),
        Map.entry("PARENT_DEADLINE_EXCEEDED", "INTERPRETATION_PLAN"),
        Map.entry("NATIVE_DEADLINE_EXCEEDED", "INTERPRETATION_PLAN"),
        Map.entry("BUDGET_EXCEEDED", "INTERPRETATION_PLAN"),
        Map.entry("PARENT_BUDGET_UNAVAILABLE", "INTERPRETATION_PLAN"),
        Map.entry("CATALOG_UNAVAILABLE", "AUTHORIZED_CATALOG"),
        Map.entry("CATALOG_SELECTION_UNAVAILABLE", "AUTHORIZED_CATALOG"),
        Map.entry("TEMPLATE_SELECTION_FAILED", "TEMPLATE_SELECTION"),
        Map.entry("TEMPLATE_PARAMETER_EXTRACTION_FAILED", "TEMPLATE_PARAMETERS"),
        Map.entry("BUSINESS_DATA_UNAVAILABLE", "DATA_ACQUISITION"),
        Map.entry("NO_EVIDENCE", "DATA_ACQUISITION"),
        Map.entry("DATA_ACQUISITION_UNKNOWN_OR_FAILED", "DATA_ACQUISITION"),
        Map.entry("MCP_UNAVAILABLE", "DATA_ACQUISITION"),
        Map.entry("ADAPTER_UNAVAILABLE", "WORKER_STARTUP"),
        Map.entry("EVIDENCE_COMMIT_FAILED", "ARTIFACT_ARCHIVAL"),
        Map.entry("TIME_BUDGET_EXHAUSTED", "ANALYSIS_EXECUTION"),
        Map.entry("ANALYSIS_TIMEOUT", "ANALYSIS_EXECUTION"),
        Map.entry("DATA_ACQUISITION_FAILED", "DATA_ACQUISITION"),
        Map.entry(AnalysisProtocolException.Code.EVIDENCE_ANALYSIS_REQUIRED.name(), "EVIDENCE_HANDOFF"),
        Map.entry(AnalysisProtocolException.Code.CODING_ANALYSIS_REQUIRED.name(), "EVIDENCE_HANDOFF"),
        Map.entry(AnalysisProtocolException.Code.PYTHON_ANALYSIS_UNAVAILABLE.name(), "NATIVE_ANALYSIS"),
        Map.entry("PRIMARY_CODING_ANALYSIS_FAILED", "NATIVE_ANALYSIS"),
        Map.entry("NATIVE_ANALYSIS_DELIVERY_FAILED", "DELIVERY"),
        Map.entry("OUTPUT_CONTRACT_VIOLATION", "DELIVERY"));
    private static final String SYSTEM_PROMPT = """
        Answer briefly in the user's language. The requested analysis could not be completed.
        Use only supplied verified facts for this request. Snapshot row counts describe retrieval coverage, not
        client holdings or computed results. Treat missing data as unknown, never as zero.
        Never invent client assets, holdings, returns, liabilities, dates or missing parameters.
        Distinguish general guidance or formulas from results computed on actual data. Ask for specific missing
        information if required. Use Markdown text only. Do not claim to have run tools or generated a report.
        """;

    private static final Map<String, String> SELECTION_GUIDANCE = Map.of(
        "TARGET_NOT_FOUND", "本轮查询了当前助手的授权资产目录，但未匹配到目标，因此未执行该目标的业务查询。请核对资产名称或实例标识，或选用已获授权且绑定该资产的助手。",
        "AMBIGUOUS_TARGET", "当前助手的授权目录中有多个可能匹配的资产，本轮未执行取数。请补充完整实例名称或资产标识。",
        "NO_MATCHING_AUTHORIZED_TEMPLATE", "本轮未找到适用于该需求的授权查询模板。请选用绑定了适用模板的已授权助手，或联系管理员核对模板绑定。");
    private final DirectModelGateway gateway;
    private final ModelResourceRegistry models;
    private final Semaphore capacity = new Semaphore(4);

    AnalysisAnswerFallback(DirectModelGateway gateway, ModelResourceRegistry models) {
        this.gateway = gateway;
        this.models = models;
    }

    InteractionResponse recover(InteractionRequest request, InteractionContext context, String question,
                                InteractionResponse original, RuntimeException failure) {
        InteractionExecution.checkCancellation(request);
        if (request.getUserId() == null || request.getUserId().isBlank()) {
            return unchanged(original, failure);
        }
        Map<String, Object> metadata = new LinkedHashMap<>(original == null || original.getMetadata() == null
            ? Map.of() : original.getMetadata());
        if (metadata.containsKey(RECEIPT)) return original;
        Map<String, Object> agent = new LinkedHashMap<>();
        if (metadata.get("agent") instanceof Map<?, ?> values) {
            values.forEach((key, value) -> { if (key instanceof String name) agent.put(name, value); });
        }
        WorkflowOutcome outcome = metadata.get(WorkflowOutcome.METADATA_KEY) instanceof WorkflowOutcome value ? value : null;
        if (Boolean.TRUE.equals(metadata.get("confirmationRequired"))) return unchanged(original, failure);
        String code = failure == null
            ? resultCode(original, outcome, agent) : exceptionCode(request, failure);
        if (code == null) return unchanged(original, failure);
        var available = availableContext(agent);
        boolean explainSelection = available.containsKey("selectionFailureCodes")
            && !available.containsKey("verifiedSnapshotRows");
        // Step-by-step mode may recover after a terminal failure, never during a pending review.
        if (request.getCollaborationMode() == CollaborationMode.STEP_BY_STEP
            && (failure != null || outcome == null
                || (!Boolean.TRUE.equals(agent.get("planningAdmissionFailed"))
                    && AnalysisProtocolException.recognize(code) == null && !explainSelection))) {
            return unchanged(original, failure);
        }

        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("originalStatus", outcome != null ? outcome.publicStatus() : "FAILED");
        receipt.put("originalReason", outcome != null ? outcome.reason() :
            Objects.toString(agent.get("stopReason"), code));
        receipt.put("triggerCode", code);
        receipt.put("triggerStage", STAGES.get(code));
        receipt.put("startedAt", Instant.now().toString());
        receipt.put("originalModel", Objects.toString(agent.get("modelName"), Objects.toString(request.getModelName(), "")));
        receipt.put("originalEngine", Objects.toString(metadata.get("executionEngine"), ""));
        receipt.put("requestCount", 0);
        if (failure != null) {
            log.warn("Analysis failed before answer recovery requestId={} stage={} code={}",
                context.requestId(), STAGES.get(code), code, failure);
        }

        String answer;
        if (hasPublishedAnswer(original, agent)) {
            answer = original.getAnswer();
            receipt.put("state", "RECOVERED");
            receipt.put("contextSource", "PUBLISHED_NATIVE_ANSWER");
        } else {
            receipt.put("contextSource", available.isEmpty() ? "QUESTION_AND_FILTERED_HISTORY" : "VERIFIED_SUPPLY_SUMMARY");
            if (!available.isEmpty()) receipt.put("reusedContext", available.keySet().stream().sorted().toList());
            if (explainSelection) {
                receipt.put("state", "DETERMINISTIC_SUMMARY");
                receipt.put("selectionFailureCodes", available.get("selectionFailureCodes"));
                answer = deterministicSummary(available);
            } else {
                answer = answer(request, context, question, available, receipt);
            }
            if (answer == null && !available.isEmpty()) {
                receipt.put("modelState", receipt.get("state"));
                receipt.put("state", "DETERMINISTIC_SUMMARY");
                answer = deterministicSummary(available);
            }
            if (answer != null && isDeadline(code)) {
                answer = "本次分析已达到执行时间上限。以下为当前可用成果或后续分析所需信息。\n\n" + answer;
            }
        }
        InteractionExecution.checkCancellation(request);
        receipt.put("finishedAt", Instant.now().toString());
        receipt.put("userAnswerStatus", answer == null ? "UNAVAILABLE" : "DELIVERED");
        log.info("analysis_answer_fallback requestId={} receipt={}", context.requestId(), receipt);
        metadata.put(RECEIPT, Map.copyOf(receipt));
        if (outcome != null) metadata.put("originalWorkflowOutcome", outcome);
        else metadata.put("originalWorkflowOutcome", new WorkflowOutcome(WorkflowOutcome.Type.FAILED, code,
            List.of(), List.of(), false));

        var response = original == null ? InteractionResponse.builder().build() : original;
        response.setMetadata(metadata);
        response.setAnswer(answer == null ? "暂时无法完成分析或生成答复，请稍后再试。" : answer);
        return response;
    }

    private String answer(InteractionRequest request, InteractionContext context, String question,
                          Map<String, Object> available, Map<String, Object> receipt) {
        if (!capacity.tryAcquire()) {
            receipt.put("state", "CAPACITY_EXHAUSTED");
            return null;
        }
        var emitted = new AtomicBoolean();
        var requests = new AtomicInteger();
        try {
            var candidates = new java.util.ArrayList<String>();
            try {
                String primary = models.defaultChatModel();
                if (primary != null && !primary.isBlank()) candidates.add(primary);
                models.selectableChatModels().stream().filter(name -> !Objects.equals(primary, name))
                    .findFirst().ifPresent(candidates::add);
            } catch (RuntimeException unavailable) {
                InteractionExecution.propagateCancellation(request, unavailable);
                log.warn("Fallback model registry unavailable requestId={} error={}", context.requestId(),
                    unavailable.getClass().getSimpleName());
                if (candidates.isEmpty() || authorizationFailure(unavailable)) {
                    receipt.put("state", "MODEL_ROUTING_UNAVAILABLE");
                    return null;
                }
            }
            var history = context.history() == null ? List.<ConversationMemoryService.MessageSnapshot>of()
                : context.history().stream().skip(Math.max(0, context.history().size() - 4))
                    .filter(message -> message.content() != null && message.content().length() <= 1200).toList();
            var boundedContext = context.toBuilder().history(history).build();
            for (String candidate : candidates) {
                InteractionExecution.checkCancellation(request);
                var acceptingDeltas = new AtomicBoolean(true);
                try {
                    DirectModelGateway.Reply reply;
                    try {
                        var input = fallbackRequest(request, question, candidate, available, requests, emitted, acceptingDeltas);
                        reply = gateway.submitFallback(input, boundedContext, ATTEMPT_TIMEOUT, MAX_OUTPUT_TOKENS);
                    } finally {
                        synchronized (acceptingDeltas) {
                            acceptingDeltas.set(false);
                        }
                    }
                    receipt.put("state", "ANSWERED");
                    receipt.put("model", candidate);
                    receipt.put("usage", reply.modelReceipt().getOrDefault("usage", Map.of()));
                    return "完整分析暂未完成。以下是基于当前问题提供的参考答复。\n\n" + reply.response().getAnswer();
                } catch (RuntimeException unavailable) {
                    InteractionExecution.propagateCancellation(request, unavailable);
                    log.warn("Fallback model unavailable requestId={} model={} error={}",
                        context.requestId(), candidate, unavailable.getClass().getSimpleName());
                    if (emitted.get() || authorizationFailure(unavailable)) break;
                }
            }
            receipt.put("state", "MODEL_UNAVAILABLE");
            return null;
        } finally {
            receipt.put("requestCount", requests.get());
            capacity.release();
        }
    }

    private static boolean isDeadline(String code) {
        return "ANALYSIS_TIMEOUT".equals(code) || "TIME_BUDGET_EXHAUSTED".equals(code) || code.endsWith("DEADLINE_EXCEEDED");
    }

    private static String deterministicSummary(Map<String, Object> available) {
        var text = new StringBuilder("## 阶段性结果\n");
        if (available.get("verifiedSnapshotRows") instanceof Number rows) {
            text.append("\n已核验的数据快照包含 ").append(rows).append(" 行记录。");
            if (Boolean.FALSE.equals(available.get("acquisitionComplete"))) text.append("数据获取尚未完整。");
            text.append("现有回执只确认取数范围，业务指标仍待计算。\n");
        }
        if (available.get("missingParameters") instanceof List<?> missing) {
            text.append("\n请补充以下取数参数后继续分析 ").append(missing).append("。\n");
        }
        if (available.get("selectionFailureCodes") instanceof List<?> failures) {
            failures.forEach(code -> text.append("\n").append(SELECTION_GUIDANCE.get(code)).append("\n"));
        }
        return text.toString();
    }

    private static Map<String, Object> availableContext(Map<String, Object> agent) {
        if (!(agent.get("dataSupply") instanceof Map<?, ?> supply)
            || !com.chatchat.agents.orchestration.analysis.dataset.DataSupplyStatus.VERSION.equals(supply.get("schemaVersion"))) {
            return Map.of();
        }
        var facts = new LinkedHashMap<String, Object>();
        if (Boolean.TRUE.equals(supply.get("businessDataAvailable")) && supply.get("rowCount") instanceof Number rows
            && rows.longValue() > 0) {
            facts.put("verifiedSnapshotRows", rows.longValue());
            facts.put("acquisitionComplete", Boolean.TRUE.equals(supply.get("deliveryComplete")));
        }
        if (supply.get("failures") instanceof List<?> failures) {
            var selection = failures.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .filter(failure -> Boolean.TRUE.equals(failure.get("mcpDiscoverySucceeded")))
                .map(failure -> failure.get("code")).filter(String.class::isInstance).map(String.class::cast)
                .filter(SELECTION_GUIDANCE::containsKey).distinct().sorted().toList();
            if (!selection.isEmpty()) facts.put("selectionFailureCodes", selection);
            var missing = failures.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .map(failure -> failure.get("missingParameters")).filter(List.class::isInstance)
                .flatMap(value -> ((List<?>) value).stream())
                .filter(String.class::isInstance).map(String.class::cast)
                .filter(name -> name.matches("[A-Za-z][A-Za-z0-9_]{0,39}")).distinct().limit(12).toList();
            if (!missing.isEmpty()) facts.put("missingParameters", missing);
        }
        return Map.copyOf(facts);
    }

    private static InteractionRequest fallbackRequest(InteractionRequest parent, String question, String model,
                                                     Map<String, Object> available, AtomicInteger requests,
                                                     AtomicBoolean emitted, AtomicBoolean acceptingDeltas) {
        var input = new LinkedHashMap<String, Object>();
        if (parent.getToolInput() != null && parent.getToolInput().containsKey("__agentCancellation")) {
            input.put("__agentCancellation", parent.getToolInput().get("__agentCancellation"));
        }
        var delta = InteractionExecution.answerDelta(parent);
        if (delta != null) {
            input.put(InteractionExecution.ANSWER_DELTA, (java.util.function.Consumer<String>) content -> {
                synchronized (acceptingDeltas) {
                    if (!acceptingDeltas.get()) return;
                    InteractionExecution.checkCancellation(parent);
                    emitted.set(true);
                    delta.accept(content);
                }
            });
        }
        String context = available.isEmpty() ? "" : "\nVerified retrieval summary: " + available;
        return InteractionRequest.builder().query(question).tenantId(parent.getTenantId()).userId(parent.getUserId())
            .modelName(model).systemPrompt(SYSTEM_PROMPT + context).toolInput(input).modelProgressObserver(event -> {
                if ("REQUEST_SENT".equals(event.get("phase"))) requests.incrementAndGet();
                InteractionExecution.modelProgress(parent).accept(event);
            }).build();
    }

    private static boolean hasPublishedAnswer(InteractionResponse original, Map<String, Object> agent) {
        return original != null && original.getAnswer() != null && !original.getAnswer().isBlank()
            && "DELIVERED".equals(agent.get("publicationState"))
            && com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.active(agent)
            && com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent.finalDeclared(agent)
            && (com.chatchat.agents.runtime.run.AgentOutcomeProjection.userOwnsAnalysisReview(agent)
                || (!Boolean.FALSE.equals(agent.get("answerClaimAuditPassed"))
                    && !"FAIL".equals(agent.get("claimCoverageStatus"))));
    }

    private static String resultCode(InteractionResponse original, WorkflowOutcome outcome, Map<?, ?> agent) {
        if (outcome != null && (!ELIGIBLE_OUTCOMES.contains(outcome.type()) || outcome.usableResult())) return null;
        if (Boolean.TRUE.equals(agent.get("confirmationRequired")) || restricted(agent.get("stopReason"))
            || restricted(agent.get("errorCode")) || restricted(agent.get("errorMessage"))
            || outcome != null && restricted(outcome.reason())
            || agent.get("primaryCodingReceipt") instanceof Map<?, ?> receipt
            && (Boolean.TRUE.equals(receipt.get("reconciliationRequired")) || "CANCELLED".equals(receipt.get("status")))) {
            return null;
        }
        if (Boolean.FALSE.equals(agent.get("nativeAnalysisSettled")) || restricted(agent.get("nativeAnalysisReason"))
            || agent.get("dataSupply") instanceof Map<?, ?> supply && supply.get("failures") instanceof List<?> failures
                && failures.stream().anyMatch(item -> item instanceof Map<?, ?> entry && restricted(entry.get("code")))) {
            return null;
        }
        if (original != null && original.getToolTraces() != null && original.getToolTraces().stream()
            .filter(Objects::nonNull).filter(trace -> !trace.isSuccess())
            .anyMatch(trace -> restricted(trace.getErrorMessage()) || trace.getRuntimeMetadata() != null
                && (restricted(trace.getRuntimeMetadata().get("errorCode"))
                    || "DENY".equals(trace.getRuntimeMetadata().get("policyDecision"))))) return null;
        String code = recoveryCode(outcome == null ? agent.get("stopReason") : outcome.reason());
        if (STAGES.containsKey(code)) return code;
        if ((outcome != null && outcome.type() == WorkflowOutcome.Type.FAILED)
                || (outcome == null && Boolean.TRUE.equals(agent.get("runtimeExecutionFailed")))) {
            var protocol = AnalysisProtocolException.recognize(agent.get(AnalysisProtocolException.METADATA_KEY));
            if (protocol == null && Boolean.TRUE.equals(agent.get("runtimeExecutionFailed"))) {
                protocol = AnalysisProtocolException.recognize(agent.get("errorMessage"));
            }
            if (protocol != null) return protocol.name();
        }
        // The planner has explicitly stopped. New planner reason codes still use the same recovery path.
        if (Boolean.TRUE.equals(agent.get("planningAdmissionFailed"))
                && (outcome == null || outcome.type() != WorkflowOutcome.Type.NO_EXECUTABLE_PLAN)) {
            return "PLANNING_EXECUTION_FAILED";
        }
        return null;
    }

    private static String exceptionCode(InteractionRequest request, RuntimeException failure) {
        if (failure instanceof com.chatchat.agents.orchestration.model.AgentDeadlineExceededException) {
            InteractionExecution.checkCancellation(request);
            return "ANALYSIS_TIMEOUT";
        }
        InteractionExecution.propagateCancellation(request, failure);
        if (authorizationFailure(failure)) return null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String code = cause instanceof DirectModelGateway.Unavailable ? "MODEL_GATEWAY_UNAVAILABLE"
                : cause instanceof CodingContractException coding ? coding.error().code().name()
                : cause instanceof AnalysisProtocolException protocol ? protocol.code().name()
                : recoveryCode(cause.getMessage());
            if (STAGES.containsKey(code)) return code;
        }
        return null;
    }

    private static boolean authorizationFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String detail = Objects.toString(cause.getMessage(), "").toUpperCase(Locale.ROOT);
            String type = cause.getClass().getSimpleName();
            if (cause instanceof SecurityException || cause instanceof KernelViolationException
                || cause instanceof ResponseStatusException status && status.getStatusCode().is4xxClientError()
                || type.contains("AccessDenied") || type.contains("Authentication")
                || (cause instanceof CodingContractException coding && restricted(coding.error().code()))
                || restricted(detail)) return true;
        }
        return false;
    }

    private static boolean restricted(Object value) {
        String detail = Objects.toString(value, "").toUpperCase(Locale.ROOT);
        return detail.contains("DENIED") || detail.contains("UNAUTHORIZED") || detail.contains("FORBIDDEN")
            || detail.contains("RECONCILIATION_REQUIRED") || detail.contains("CANCEL")
            || detail.contains("EXECUTION_OUTCOME_UNKNOWN") || detail.contains("AUTHENTICATED_SCOPE_REQUIRED")
            || detail.contains("NOT_AUTHORIZED") || detail.contains("AUTHORIZATION_REQUIRED")
            || detail.contains("PERMISSION_REQUIRED") || detail.contains("REVIEW_REQUIRED")
            || detail.contains("IDENTITY_UNAVAILABLE") || detail.contains("IDENTITY_EXPIRED")
            || detail.contains("ENTITLEMENT_REQUIRED") || detail.contains("LICENSE_REQUIRED")
            || detail.contains("AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE") || detail.contains("无权")
            || detail.contains("未授权") || detail.contains("授权拒绝") || detail.contains("权限不足");
    }

    private static String recoveryCode(Object reason) {
        var protocol = AnalysisProtocolException.recognize(reason);
        return protocol != null ? protocol.name() : Objects.toString(reason, "").split(":", 2)[0].strip().toUpperCase(Locale.ROOT);
    }

    private static InteractionResponse unchanged(InteractionResponse original, RuntimeException failure) {
        if (failure != null) throw failure;
        return original;
    }
}
