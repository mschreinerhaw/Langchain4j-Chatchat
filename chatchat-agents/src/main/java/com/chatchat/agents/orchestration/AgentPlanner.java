package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.orchestration.planning.validation.PlanValidationFeedback;

import com.chatchat.agents.orchestration.planning.validation.AgentPlanBudgetPolicy;
import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.selection.AgentPlanCandidateScorer;
import com.chatchat.agents.orchestration.planning.selection.AgentPlanAttributionPolicy;
import com.chatchat.agents.orchestration.planning.model.PlanCandidate;
import com.chatchat.agents.orchestration.planning.model.PlanRewriteContext;
import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;
import com.chatchat.agents.runtime.plan.AgentWorkflowApprovalPolicy;
import com.chatchat.agents.orchestration.planning.generation.AgentPlannerPromptBuilder;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanPayloadNormalizer;
import com.chatchat.agents.orchestration.planning.generation.NativeToolCallingPlanner;
import com.chatchat.agents.orchestration.planning.generation.RuntimeDesignatedFunctionCallingAdapter;
import com.chatchat.agents.orchestration.analysis.context.ContextTokenEstimator;
import com.chatchat.agents.orchestration.protocol.PlannerEnvelopeDto;
import com.chatchat.agents.orchestration.protocol.PlannerEnvelopeParser;
import com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy;

import com.chatchat.agents.assessment.RuntimeAnswerCandidate;
import com.chatchat.agents.assessment.TaskContract;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.protocol.ToolProtocolContractResolver;
import com.chatchat.agents.runtime.observation.AgentRuntimeFactGroundingContract;
import com.chatchat.agents.runtime.config.AgentRuntimeProperties;
import com.chatchat.agents.runtime.batch.ToolCallBatchSchema;
import com.chatchat.agents.runtime.plan.DagRepairResult;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationExecutionProtocol;
import com.chatchat.agents.runtime.plan.InterpretationPlanJsonSchema;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.common.mcp.capability.McpCapabilityHierarchy;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds planner prompts and parses planner decisions.
 */
@Slf4j
public class AgentPlanner implements AgentPlanningPort {

    private static final String DOCUMENT_SEARCH_TOOL = "document_search";
    private static final String FINAL = "final";
    private static final String TOOL = "tool";
    private static final int DEFAULT_PLAN_REPAIR_ATTEMPTS = 3;
    private static final int MAX_PLAN_REPAIR_ATTEMPTS = 3;
    private static final int MAX_USER_QUERY_PROMPT_CHARS = 32_000;
    private static final ContextTokenEstimator TOKEN_ESTIMATOR = new ContextTokenEstimator();
    private static final Pattern FINAL_ANSWER_STEP_PATTERN = Pattern.compile(
        "(?s)\"action_type\"\\s*:\\s*\"final_answer\".*?\"answer\"\\s*:\\s*\"(.*?)\"\\s*}\\s*,\\s*\"depends_on\""
    );
    private static final Pattern CANDIDATE_ANSWER_PATTERN = Pattern.compile(
        "(?s)\"candidate_answer\"\\s*:\\s*\\{.*?\"content\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"type\""
    );

    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final McpCapabilityHierarchy capabilityHierarchy;
    private final AgentPlannerPromptBuilder promptBuilder;
    private final InterpretationPlanPayloadNormalizer payloadNormalizer;
    private final AgentPlanCandidateScorer candidateScorer;
    private final AgentPlanAttributionPolicy attributionPolicy;
    private final PlannerEnvelopeParser envelopeParser;
    private final NativeToolCallingPlanner nativeToolCallingPlanner;
    private final InterpretationPlanValidator interpretationPlanValidator = new InterpretationPlanValidator();
    private final ToolProtocolContractResolver toolProtocolContracts = new ToolProtocolContractResolver();

    AgentPlanner(ToolRegistry toolRegistry, ObjectMapper objectMapper) {
        this(toolRegistry, objectMapper, Clock.systemDefaultZone(),
            new NativeToolCallingPlanner(toolRegistry, objectMapper, false));
    }

    AgentPlanner(ToolRegistry toolRegistry, ObjectMapper objectMapper, Clock clock) {
        this(toolRegistry, objectMapper, clock,
            new NativeToolCallingPlanner(toolRegistry, objectMapper, false));
    }

    AgentPlanner(ToolRegistry toolRegistry, ObjectMapper objectMapper,
                 AgentRuntimeProperties runtimeProperties) {
        this(toolRegistry, objectMapper, Clock.systemDefaultZone(),
            new NativeToolCallingPlanner(
                toolRegistry,
                objectMapper,
                runtimeProperties != null && runtimeProperties.isNativeToolCallingEnabled()
            ));
    }

    AgentPlanner(ToolRegistry toolRegistry, ObjectMapper objectMapper, Clock clock,
                 NativeToolCallingPlanner nativeToolCallingPlanner) {
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.capabilityHierarchy = toolRegistry == null
            ? McpCapabilityHierarchy.empty()
            : new RegistryMcpCapabilityHierarchy(toolRegistry);
        this.promptBuilder = new AgentPlannerPromptBuilder(toolRegistry, objectMapper, this.clock);
        this.payloadNormalizer = new InterpretationPlanPayloadNormalizer(toolRegistry);
        this.candidateScorer = new AgentPlanCandidateScorer(toolRegistry);
        this.attributionPolicy = new AgentPlanAttributionPolicy(MAX_PLAN_REPAIR_ATTEMPTS);
        this.envelopeParser = new PlannerEnvelopeParser(objectMapper);
        this.nativeToolCallingPlanner = nativeToolCallingPlanner;
    }

    private volatile InterpretationPlanEnhancementPort planEnhancement;

    void setPlanEnhancement(InterpretationPlanEnhancementPort enhancement) {
        this.planEnhancement = enhancement;
    }

    @Override
    public PlannerExecutionResult plan(AgentPlanningRequest request) {
        var validation = validationContext(request.query(), request.availableTools(), request.mandatoryTools(),
            request.requireToolBeforeFinal(), request.requireDocumentWebVerification(), request.documentSearchTool(),
            request.verificationWebSearchTool(), request.runtimeAttributes());
        String prompt = buildPlannerPrompt(request.query(), request.systemPrompt(), request.availableTools(),
            request.observations(), request.boundDocumentIds(), request.boundDocumentTags(), request.mandatoryTools(),
            request.requireToolBeforeFinal(), request.requireDocumentWebVerification(), request.documentSearchTool(),
            request.verificationWebSearchTool(), request.runtimeAttributes());
        String runId = stringValue(request.runtimeAttributes().get("__agentRunId"));
        long startedAt = System.currentTimeMillis();
        log.info("agentModelRequest phase=planner runId={} attempt=1/1 promptChars={} toolCount={}",
            runId, prompt.length(), request.availableTools().size());
        String raw = request.chatModel().chat(prompt);
        long directDurationMs = System.currentTimeMillis() - startedAt;
        log.info("agentModelResponse phase=planner runId={} attempt=1/1 durationMs={} responseChars={}",
            runId, directDurationMs, raw == null ? 0 : raw.length());
        logPlannerRawOutput(runId, 1, 1, raw);
        var decision = parseDecision(raw, validation);
        if (decision == null) {
            decision = invalidPlannerDecision(raw, "non_json_response", "Planner did not return valid JSON.", validation);
        }
        logPlannerDecision(runId, 1, 1, decision);
        boolean directValid = !plannerPlanInvalid(decision);
        String directFailure = directValid ? "" : decision.reason();
        if (!directValid) decision = enhancePlan(request, validation, decision, raw);
        var audit = new LinkedHashMap<>(decision.executionPlan());
        audit.putIfAbsent("plannerGenerationMode", "FAST_PATH");
        audit.put("directPlanValid", directValid);
        audit.put("directPlanningDurationMs", directDurationMs);
        if (!directValid) audit.put("directPlanFailure", directFailure);
        decision = planWithAudit(decision, audit);
        return plannerExecutionResult(decision, request.query(), request.mandatoryTools(), request.requireToolBeforeFinal());
    }

    private AgentDecision enhancePlan(AgentPlanningRequest request, PlannerValidationContext validation,
                                      AgentDecision initial, String raw) {
        var port = planEnhancement;
        var context = request.enhancement();
        if (port == null || context == null || "R5".equals(plannerFailureClass(initial))
                || !(request.chatModel() instanceof com.chatchat.agents.orchestration.model.MeteredChatModel meter)) {
            return initial;
        }
        if (context.cancelled().getAsBoolean()) throw new java.util.concurrent.CancellationException("Planning cancelled");
        long remainingMs = context.remainingTimeMs().getAsLong();
        if (remainingMs == 0) return initial;
        var input = objectMapper.createObjectNode();
        input.put("contractVersion", "interpretation-plan-enhancement.v1");
        input.put("query", request.query());
        input.put("initialOutput", raw == null ? "" : raw.substring(0, Math.min(raw.length(), 16000)));
        if (initial.interpretationPlan() != null) input.set("normalizedPlan", objectMapper.valueToTree(initial.interpretationPlan()));
        input.set("validationIssues", objectMapper.valueToTree(initial.executionPlan().getOrDefault("interpretationPlanIssues", List.of())));
        input.set("runtimeIssues", objectMapper.valueToTree(initial.executionPlan().getOrDefault("interpretationPlanRuntimeIssues", List.of())));
        input.set("mandatoryTools", objectMapper.valueToTree(validation.mandatoryTools()));
        input.set("optionalTools", objectMapper.valueToTree(validation.optionalTools()));
        input.set("boundDocumentIds", objectMapper.valueToTree(request.boundDocumentIds()));
        input.put("requiresToolBeforeFinal", request.requireToolBeforeFinal());
        input.put("requiresDocumentWebVerification", request.requireDocumentWebVerification());
        input.put("documentSearchTool", request.documentSearchTool());
        input.put("verificationWebSearchTool", request.verificationWebSearchTool());
        input.set("planBudget", objectMapper.valueToTree(validation.budgetCaps()));
        input.set("workflow", objectMapper.valueToTree(validation.authoritativeWorkflowDag()));
        var tools = input.putArray("authorizedTools");
        for (String name : validation.availableTools()) {
            var entry = tools.addObject().put("name", name);
            var tool = toolRegistry.getToolMetadata(name);
            if (tool == null) continue;
            entry.put("description", tool.getDescription());
            if (tool.getMetadata() != null && tool.getMetadata().get("inputSchema") instanceof Map<?, ?> schema) {
                entry.set("inputSchema", objectMapper.valueToTree(schema));
            }
        }
        try {
            input.set("schema", objectMapper.readTree(com.chatchat.agents.runtime.plan.InterpretationPlanJsonSchema.SCHEMA));
        } catch (com.fasterxml.jackson.core.JsonProcessingException brokenContract) {
            throw new IllegalStateException("Invalid Runtime InterpretationPlan schema", brokenContract);
        }

        var limits = port.limits();
        long cap = meter.reservePlanEnhancementTokens(limits.tokens());
        if (cap == 0) return withEnhancementAudit(initial, "PARENT_BUDGET_UNAVAILABLE", null, 0);
        long startedAt = System.currentTimeMillis();
        InterpretationPlanEnhancementPort.Result result = null;
        try {
            context.progress().accept(Map.of("plannerGenerationMode", "CLINE_SKILL_FALLBACK",
                "directPlanValid", false, "directPlanFailure", initial.reason()));
            remainingMs = context.remainingTimeMs().getAsLong();
            long duration = remainingMs < 0 ? limits.timeoutMs() : Math.min(remainingMs, limits.timeoutMs());
            result = port.enhance(new InterpretationPlanEnhancementPort.Request(context.scope(), context.model(), input,
                java.time.Instant.ofEpochMilli(startedAt).plusMillis(duration), cap, limits, context.cancelled()));
        } catch (java.util.concurrent.CancellationException stopped) {
            throw stopped;
        } catch (RuntimeException unavailable) {
            log.warn("planEnhancementUnavailable runId={} errorType={}", context.scope().runId(), unavailable.getClass().getSimpleName());
        } finally {
            meter.settlePlanEnhancementTokens(cap, result == null ? -1 : result.modelTokens(),
                result == null ? 0 : result.modelCalls());
        }
        if (context.cancelled().getAsBoolean()) throw new java.util.concurrent.CancellationException("Planning cancelled");
        long elapsedMs = System.currentTimeMillis() - startedAt;
        if (result == null) return withEnhancementAudit(initial, "NATIVE_UNAVAILABLE", null, elapsedMs);
        if (result.planJson() == null) return withEnhancementAudit(initial, result.status(), result, elapsedMs);
        AgentDecision enhanced = parseDecision(result.planJson(), validation);
        return plannerPlanInvalid(enhanced)
            ? withEnhancementAudit(initial, "PLAN_REJECTED", result, elapsedMs)
            : withEnhancementAudit(enhanced, "PLAN_ACCEPTED", result, elapsedMs);
    }

    PlanValidationFeedback reviewEnhancementCandidate(String candidate, com.fasterxml.jackson.databind.JsonNode context) {
        if (!"interpretation-plan-enhancement.v1".equals(context.path("contractVersion").asText())) {
            throw new IllegalArgumentException("Unknown frozen planning context");
        }
        List<String> available = new ArrayList<>();
        context.path("authorizedTools").forEach(tool -> available.add(tool.path("name").asText()));
        var caps = objectMapper.convertValue(context.path("planBudget"), AgentPlanBudgetPolicy.BudgetCaps.class);
        var validation = new PlannerValidationContext(
            objectMapper.convertValue(context.path("mandatoryTools"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
            context.path("requiresToolBeforeFinal").asBoolean(),
            context.path("requiresDocumentWebVerification").asBoolean(),
            context.path("documentSearchTool").asText(null), context.path("verificationWebSearchTool").asText(null),
            available, context.path("query").asText(), Map.of(), caps,
            objectMapper.convertValue(context.path("workflow"), Object.class), null,
            objectMapper.convertValue(context.path("optionalTools"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}));
        var plan = parseDecision(candidate, validation);
        if (plan == null) return PlanValidationFeedback.rejected(true, List.of(
            new PlanValidationFeedback.Issue("INVALID_JSON", "$", "Expected a valid InterpretationPlan JSON object.")));
        if (!plannerPlanInvalid(plan)) return PlanValidationFeedback.passed();

        boolean authorized = !"R5".equals(plannerFailureClass(plan));
        List<PlanValidationFeedback.Issue> diagnostics = new ArrayList<>();
        if (plan.executionPlan().get("interpretationPlanIssues") instanceof List<?> issues) {
            for (Object issue : issues) {
                if (issue instanceof Map<?, ?> details && "ERROR".equalsIgnoreCase(String.valueOf(details.get("severity")))) {
                    diagnostics.add(new PlanValidationFeedback.Issue("PLAN_CONTRACT_INVALID",
                        String.valueOf(details.get("path")), String.valueOf(details.get("message"))));
                }
            }
        }
        if (plan.executionPlan().get("interpretationPlanRuntimeIssues") instanceof List<?> issues) {
            issues.forEach(issue -> diagnostics.add(new PlanValidationFeedback.Issue(
                "PLAN_RUNTIME_CONSTRAINT", "$", String.valueOf(issue))));
        }
        if (diagnostics.isEmpty()) diagnostics.add(new PlanValidationFeedback.Issue(
            "PLAN_CONTRACT_INVALID", "$", "The proposal does not satisfy the Runtime InterpretationPlan contract."));
        return PlanValidationFeedback.rejected(authorized, diagnostics);
    }

    private AgentDecision withEnhancementAudit(AgentDecision decision, String status,
                                               InterpretationPlanEnhancementPort.Result result, long elapsedMs) {
        var metadata = new LinkedHashMap<>(decision.executionPlan());
        metadata.put("plannerGenerationMode", "CLINE_SKILL_FALLBACK");
        metadata.put("plannerEnhancementStatus", status);
        metadata.put("plannerEnhancementDurationMs", elapsedMs);
        if (result != null) {
            metadata.put("plannerEnhancementModelCalls", result.modelCalls());
            if (result.modelTokens() >= 0) metadata.put("plannerEnhancementModelTokens", result.modelTokens());
        }
        if (result != null && result.taskId() != null) metadata.put("plannerEnhancementTaskId", result.taskId());
        if (result != null && result.sha256() != null) metadata.put("plannerEnhancementSha256", result.sha256());
        return planWithAudit(decision, metadata);
    }

    private AgentDecision planWithAudit(AgentDecision decision, Map<String, Object> metadata) {
        return new AgentDecision(decision.action(), decision.toolName(), decision.arguments(), decision.answer(),
            decision.reason(), metadata, decision.sufficient(), decision.interpretationPlan());
    }

    private PlannerValidationContext validationContext(String query, List<String> availableTools,
            List<String> mandatoryTools, boolean requireToolBeforeFinal, boolean requireDocumentWebVerification,
            String documentSearchTool, String verificationWebSearchTool, Map<String, Object> runtimeAttributes) {
        return new PlannerValidationContext(
            normalizeList(mandatoryTools),
            requireToolBeforeFinal,
            requireDocumentWebVerification,
            documentSearchTool,
            verificationWebSearchTool,
            normalizeList(availableTools),
            query,
            candidateScorer.experiencePrior(runtimeAttributes),
            AgentPlanBudgetPolicy.fromRuntimeAttributes(runtimeAttributes),
            authoritativeWorkflowDagForPlanning(runtimeAttributes),
            runtimeAttributes == null ? null : runtimeAttributes.get("mcpWorkflow"),
            stringList(runtimeAttributes == null ? null : runtimeAttributes.get("plannerOptionalTools"))
        );
    }

    PlannerExecutionResult decideNextAction(ChatModel activeChatModel,
                                            String query,
                                            String systemPrompt,
                                            List<String> availableTools,
                                            List<String> observations,
                                            List<String> boundDocumentIds,
                                            List<String> boundDocumentTags,
                                            List<String> mandatoryTools,
                                            boolean requireToolBeforeFinal,
                                            boolean requireDocumentWebVerification,
                                            String documentSearchTool,
                                            String verificationWebSearchTool,
                                            Map<String, Object> runtimeAttributes) {
        AgentDecision decision = decideNextDecision(
            activeChatModel, query, systemPrompt, availableTools, observations,
            boundDocumentIds, boundDocumentTags, mandatoryTools, requireToolBeforeFinal,
            requireDocumentWebVerification, documentSearchTool, verificationWebSearchTool,
            runtimeAttributes
        );
        return plannerExecutionResult(decision, query, mandatoryTools, requireToolBeforeFinal);
    }

    private AgentDecision decideNextDecision(ChatModel activeChatModel,
                                             String query,
                                             String systemPrompt,
                                             List<String> availableTools,
                                             List<String> observations,
                                             List<String> boundDocumentIds,
                                             List<String> boundDocumentTags,
                                             List<String> mandatoryTools,
                                             boolean requireToolBeforeFinal,
                                             boolean requireDocumentWebVerification,
                                             String documentSearchTool,
                                             String verificationWebSearchTool,
                                             Map<String, Object> runtimeAttributes) {
        String prompt = buildPlannerPrompt(
            query,
            systemPrompt,
            availableTools,
            observations,
            boundDocumentIds,
            boundDocumentTags,
            mandatoryTools,
            requireToolBeforeFinal,
            requireDocumentWebVerification,
            documentSearchTool,
            verificationWebSearchTool,
            runtimeAttributes
        );
        PlannerValidationContext validationContext = validationContext(query, availableTools, mandatoryTools,
            requireToolBeforeFinal, requireDocumentWebVerification, documentSearchTool, verificationWebSearchTool,
            runtimeAttributes);
        List<String> optionalTools = validationContext.optionalTools();
        // Native function calling selects a single call and therefore cannot express the
        // Runtime OS applicability ledger for a cross-domain optional tool set. Route such
        // requests through InterpretationPlan generation so the model evaluates every
        // authorized candidate before constructing the execution DAG.
        var nativeDecision = optionalTools.isEmpty()
            ? RuntimeDesignatedFunctionCallingAdapter.decide(nativeToolCallingPlanner,
                toolRegistry, activeChatModel, query, systemPrompt, availableTools, observations,
                requireDocumentWebVerification, runtimeAttributes)
            : java.util.Optional.<AgentDecision>empty();
        if (nativeDecision.isPresent()) {
            AgentDecision call = nativeDecision.get();
            Map<String, Object> payload = Map.of(
                "version", "1.0",
                "intent", Map.of("type", "tool_execution", "goal", query, "risk_level", "low"),
                "context", Map.of("key_facts", List.of(), "assumptions", List.of(),
                    "missing_info", List.of(), "constraints", List.of()),
                "plan", Map.of("steps", List.of(
                    Map.of("id", 1, "action_type", "mcp_tool", "tool_name", call.toolName(),
                        "input", call.arguments(), "depends_on", List.of()),
                    Map.of("id", 2, "action_type", "final_answer", "tool_name", "",
                        "input", Map.of(), "depends_on", List.of(1)))),
                "execution_policy", Map.of("max_steps", 2, "allow_parallel", false,
                    "allow_tool", List.of(call.toolName()), "deny_tool", List.of(), "timeout_ms", 30000),
                "review", Map.of("self_check", Map.of("tool_sufficiency", false,
                    "missing_steps", List.of()), "fallback_plan", List.of()));
            AgentDecision compiled = parseInterpretationPlanDecision(payload, validationContext);
            if (compiled != null) {
                Map<String, Object> provenance = new LinkedHashMap<>(compiled.executionPlan());
                provenance.putAll(call.executionPlan());
                return new AgentDecision(compiled.action(), compiled.toolName(), compiled.arguments(),
                    compiled.answer(), compiled.reason(), provenance, compiled.sufficient(), compiled.interpretationPlan());
            }
        }
        String runId = stringValue(runtimeAttributes == null ? null : runtimeAttributes.get("__agentRunId"));
        int maxAttempts = plannerRepairAttempts(runtimeAttributes);
        String currentPrompt = prompt;
        AgentDecision lastDecision = null;
        String lastRaw = null;
        String logRunId = runId == null ? "" : runId;
        List<PlanCandidate> candidates = new ArrayList<>();
        String previousFailure = null;
        int occurrences = 0;
        int identicalFailureLimit = plannerAttemptSetting(runtimeAttributes, "plannerIdenticalFailureLimit", 2);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startedAt = System.currentTimeMillis();
            log.info("agentModelRequest phase=planner runId={} attempt={}/{} modelClass={} promptChars={} estimatedTokens={} toolCount={} observationCount={}",
                logRunId,
                attempt,
                maxAttempts,
                activeChatModel == null ? null : activeChatModel.getClass().getName(),
                currentPrompt.length(),
                TOKEN_ESTIMATOR.estimate(currentPrompt).tokens(),
                availableTools == null ? 0 : availableTools.size(),
                observations == null ? 0 : observations.size());
            String raw;
            try {
                raw = activeChatModel.chat(currentPrompt);
            } catch (RuntimeException failure) {
                log.warn("agentModelFailure phase=planner runId={} attempt={} errorType={}",
                    logRunId, attempt, failure.getClass().getSimpleName());
                throw failure;
            }
            lastRaw = raw;
            log.info("agentModelResponse phase=planner runId={} attempt={}/{} durationMs={} responseChars={}",
                logRunId,
                attempt,
                maxAttempts,
                System.currentTimeMillis() - startedAt,
                raw == null ? 0 : raw.length());
            logPlannerRawOutput(logRunId, attempt, maxAttempts, raw);
            AgentDecision decision = parseDecision(raw, validationContext);
            if (decision == null) {
                lastDecision = invalidPlannerDecision(
                    raw, "non_json_response", "Planner did not return valid JSON.", validationContext);
                logPlannerDecision(logRunId, attempt, maxAttempts, lastDecision);
            } else {
                logPlannerDecision(logRunId, attempt, maxAttempts, decision);
            }
            if (decision != null) {
                lastDecision = decision;
            }
            candidates.add(candidateScorer.score(attempt, raw, lastDecision, validationContext));
            if (decision != null && !plannerPlanInvalid(decision)) {
                PlanCandidate currentCandidate = candidates.get(candidates.size() - 1);
                PlanRewriteContext rewriteContext = candidateScorer.rewriteContext(candidates);
                return attributionPolicy.attribute(
                    decision,
                    currentCandidate,
                    rewriteContext,
                    "Selected the first runtime-valid plan candidate.",
                    false,
                    List.of()
                );
            }
            String failureClass = plannerFailureClass(lastDecision);
            if ("R5".equals(failureClass)) {
                return withRepairAudit(lastDecision, failureClass, attempt, "authorization_rejected");
            }
            String fingerprint = failureFingerprint(lastDecision);
            occurrences = fingerprint.equals(previousFailure) ? occurrences + 1 : 1;
            previousFailure = fingerprint;
            if (occurrences >= identicalFailureLimit) {
                return withRepairAudit(lastDecision, failureClass, attempt, "repeated_validation_failure");
            }
            if (attempt < maxAttempts) {
                currentPrompt = buildPlannerRepairPrompt(prompt, raw, lastDecision, validationContext, attempt + 1, maxAttempts);
                continue;
            }
            break;
        }
        PlanRewriteContext rewriteContext = candidateScorer.rewriteContext(candidates);
        AgentDecision attributionDecision = attributeAndSelectBestPlan(rewriteContext, validationContext, logRunId);
        if (attributionDecision != null) {
            return attributionDecision;
        }
        return lastDecision == null
            ? invalidPlannerDecision(
                lastRaw, "non_json_response", "Planner did not return valid JSON.", validationContext)
            : lastDecision;
    }

    private PlannerExecutionResult plannerExecutionResult(AgentDecision decision,
                                                          String query,
                                                          List<String> mandatoryTools,
                                                          boolean requireToolBeforeFinal) {
        Map<String, Object> executionPlan = decision == null || decision.executionPlan() == null
            ? Map.of() : decision.executionPlan();
        boolean planValid = Boolean.TRUE.equals(executionPlan.get("interpretationPlanValid"));
        boolean planExecutable = Boolean.TRUE.equals(executionPlan.get("interpretationPlanExecutable"));
        List<String> issues = stringList(executionPlan.get("interpretationPlanRuntimeIssues"));
        PlannerPlanProduct planProduct = new PlannerPlanProduct(
            decision == null ? null : decision.interpretationPlan(),
            planValid,
            planExecutable,
            issues
        );

        String answer = candidateAnswer(decision);
        RuntimeAnswerCandidate candidate = null;
        if (answer != null && !answer.isBlank()
            && planValid) {
            candidate = new RuntimeAnswerCandidate(
                RuntimeAnswerCandidate.CONTRACT_VERSION,
                answer,
                firstNonBlank(stringValue(executionPlan.get("generationType")), "generated_artifact"),
                firstNonBlank(stringValue(executionPlan.get("answerOrigin")), "planner_generated"),
                RuntimeAnswerCandidate.Status.GENERATED,
                Map.of(
                    "planSyntaxValid", planValid,
                    "planExecutable", planExecutable,
                    "contentPreservedIndependently", true
                )
            );
        }

        boolean evidenceRequired = requireToolBeforeFinal
            || (mandatoryTools != null && !mandatoryTools.isEmpty());
        String taskType = decision != null
            && decision.interpretationPlan() != null
            && decision.interpretationPlan().intent() != null
            ? decision.interpretationPlan().intent().type()
            : "generation";
        String userGoal = decision != null
            && decision.interpretationPlan() != null
            && decision.interpretationPlan().intent() != null
            ? firstNonBlank(decision.interpretationPlan().intent().goal(), query)
            : query;
        TaskContract taskContract = new TaskContract(
            TaskContract.CONTRACT_VERSION,
            taskType,
            userGoal,
            evidenceRequired
                ? TaskContract.EvidenceRequirement.REQUIRED
                : TaskContract.EvidenceRequirement.OPTIONAL,
            !evidenceRequired,
            candidate == null ? "answer" : candidate.type(),
            normalizeList(mandatoryTools),
            evidenceItems(decision == null ? null : decision.interpretationPlan(), mandatoryTools)
        );
        return new PlannerExecutionResult(planProduct, candidate, taskContract, decision);
    }

    private String candidateAnswer(AgentDecision decision) {
        if (decision == null) {
            return null;
        }
        String independent = stringValue(
            decision.executionPlan() == null
                ? null : decision.executionPlan().get("candidateAnswerContent"));
        if (independent != null && !independent.isBlank()) {
            return independent;
        }
        if (decision.answer() != null && !decision.answer().isBlank()) {
            return decision.answer();
        }
        InterpretationPlan plan = decision.interpretationPlan();
        if (plan == null || plan.steps() == null) {
            return null;
        }
        return plan.steps().stream()
            .filter(step -> step != null && step.finalAnswerAction())
            .map(step -> answerFromFinalStep(plan, step))
            .filter(value -> value != null && !value.isBlank())
            .findFirst()
            .orElse(null);
    }

    private String buildPlannerPrompt(String query,
                                      String systemPrompt,
                                      List<String> availableTools,
                                      List<String> observations,
                                      List<String> boundDocumentIds,
                                      List<String> boundDocumentTags,
                                      List<String> mandatoryTools,
                                      boolean requireToolBeforeFinal,
                                      boolean requireDocumentWebVerification,
                                      String documentSearchTool,
                                      String verificationWebSearchTool,
                                      Map<String, Object> runtimeAttributes) {
        return promptBuilder.build(
            query, systemPrompt, availableTools, observations, boundDocumentIds, boundDocumentTags,
            mandatoryTools, requireToolBeforeFinal, requireDocumentWebVerification,
            documentSearchTool, verificationWebSearchTool, runtimeAttributes
        );
    }

    private void appendMcpControlPlaneToolContracts(StringBuilder prompt, List<String> availableTools) {
        promptBuilder.appendMcpControlPlaneToolContracts(prompt, availableTools);
    }

    private String describeTools(List<String> availableTools, Map<String, Object> runtimeAttributes) {
        return promptBuilder.describeTools(availableTools, runtimeAttributes);
    }
    private AgentDecision parseDecision(String raw, PlannerValidationContext validationContext) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            PlannerEnvelopeDto envelope = envelopeParser.parse(raw);
            Map<String, Object> payload = objectMapper.convertValue(envelope.planningPayload(), Map.class);
            AgentDecision interpretationPlanDecision = parseInterpretationPlanDecision(payload, validationContext);
            if (interpretationPlanDecision != null) {
                return attachCandidateAnswer(interpretationPlanDecision, envelope.candidateAnswer());
            }
            return invalidPlannerDecision(raw, "legacy_action_not_allowed",
                "Runtime requires an InterpretationPlan; legacy action JSON is not allowed.", validationContext);
        } catch (IllegalArgumentException ex) {
            String message = ex.getMessage();
            if (message != null && (message.startsWith("Conflicting fields:") || message.startsWith("Expected a lossless integer:")
                || message.startsWith("Expected exactly one JSON object"))) {
                return invalidPlannerDecision(null, "structured_contract_error", message, validationContext);
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    private AgentDecision attachCandidateAnswer(AgentDecision decision,
                                                PlannerEnvelopeDto.CandidateAnswerDto candidatePayload) {
        if (decision == null || candidatePayload == null) {
            return decision;
        }
        String content = candidatePayload.content();
        if (content == null || content.isBlank()) {
            return decision;
        }
        Map<String, Object> executionPlan = new LinkedHashMap<>(
            decision.executionPlan() == null ? Map.of() : decision.executionPlan());
        executionPlan.put("plannerCandidateAnswerPreserved", true);
        executionPlan.put("protectedCandidateAnswer", true);
        executionPlan.put("candidateAnswerContent", content);
        executionPlan.put("answerOrigin", "planner_generated");
        executionPlan.put("generationType", firstNonBlank(
            candidatePayload.type(),
            "generated_artifact"
        ));
        return new AgentDecision(
            decision.action(),
            decision.toolName(),
            decision.arguments(),
            FINAL.equals(decision.action()) ? content : decision.answer(),
            decision.reason(),
            executionPlan,
            decision.sufficient(),
            decision.interpretationPlan()
        );
    }

    private AgentDecision parseInterpretationPlanDecision(Map<String, Object> payload,
                                                         PlannerValidationContext validationContext) {
        if (payload == null || !payload.containsKey("plan") || !payload.containsKey("intent")) {
            return null;
        }
        var normalizedPayload = payloadNormalizer.normalize(payload);
        boolean normalized = !normalizedPayload.equals(payload);
        payload = normalizedPayload;
        InterpretationPlan interpretationPlan = objectMapper.convertValue(payload, InterpretationPlan.class);
        AgentPlanBudgetPolicy.ApplyResult budgetResult = AgentPlanBudgetPolicy.apply(
            interpretationPlan,
            validationContext == null ? null : validationContext.budgetCaps()
        );
        interpretationPlan = budgetResult.plan();
        interpretationPlan = AgentWorkflowApprovalPolicy.apply(
            interpretationPlan,
            validationContext == null ? null : validationContext.agentWorkflow());
        InterpretationPlan sourcePlan = interpretationPlan;
        InterpretationPlanOptimizer planOptimizer = new InterpretationPlanOptimizer(toolRegistry);
        InterpretationPlanOptimizer.OptimizationResult optimization =
            planOptimizer.optimize(
                interpretationPlan,
                validationContext == null ? null : validationContext.authoritativeWorkflowDag()
            );
        if (optimization.plan() != null) {
            InterpretationPlan optimized = optimization.plan();
            // Planning-time optimization repairs the graph before validation. Preserve the
            // request/model rewrite budget while retaining optimizer-owned graph capacity
            // and companion-tool authorization required by materialized workflow nodes.
            interpretationPlan = new InterpretationPlan(
                optimized.version(),
                optimized.intent(),
                optimized.context(),
                optimized.plan(),
                mergePlanningOptimizationPolicy(
                    interpretationPlan.executionPolicy(), optimized.executionPolicy()),
                optimized.review()
            );
        }
        DagRepairResult dagRepair = DagRepairResult.derive(
            sourcePlan,
            interpretationPlan,
            optimization.appliedPasses(),
            optimization.repairResult().stepIdMappings(),
            optimization.repairResult().passFailures());
        LinkedHashSet<String> validationTools = new LinkedHashSet<>(
            validationContext == null ? List.of() : normalizeList(validationContext.availableTools()));
        validationTools.addAll(planOptimizer.runtimeCompanionTools(interpretationPlan));
        InterpretationPlanValidator.ValidationResult validation =
            interpretationPlanValidator.validate(
                interpretationPlan,
                toolRegistry,
                validationTools,
                validationContext == null ? null : validationContext.authoritativeWorkflowDag(),
                null
            );
        List<String> runtimeIssues = validateRuntimePlanRules(interpretationPlan, validationContext);
        Map<String, Object> validationMetadata = new LinkedHashMap<>(validationMetadata(validation, runtimeIssues));
        validationMetadata.put("structuredContractVersion", InterpretationPlanPayloadNormalizer.CONTRACT_VERSION);
        validationMetadata.put("structuredNormalizationApplied", normalized);
        validationMetadata.put("structuredNormalizedSha256", ModelProtocolJson.sha256Hex(payload));
        // The optimizer deterministically compiles a model-authored plan into the
        // executable workflow (ordering, companion discovery steps and contracts).
        // That is normal planning, not a runtime recovery. Keep the audit details
        // without publishing a DAG_REPAIR event; genuine repairs are emitted only
        // after an INVALID_PLAN execution result enters the bounded rewrite path.
        validationMetadata.put("planTransformation", dagRepair.auditMetadata());
        validationMetadata.put("planTransformationValidationState",
            validation.valid() && runtimeIssues.isEmpty() ? "ACCEPTED" : "REJECTED");
        if (!optimization.appliedPasses().isEmpty()) {
            validationMetadata.put("interpretationPlanOptimizationPasses", optimization.appliedPasses());
        }
        if (validationContext != null && validationContext.budgetCaps() != null
            && validationContext.budgetCaps().configured()) {
            validationMetadata.put("agentBudgetCaps", validationContext.budgetCaps().metadata());
            validationMetadata.put("agentBudgetAdjusted", budgetResult.adjusted());
        }
        if (!validation.valid() || !runtimeIssues.isEmpty()) {
            return new AgentDecision(
                FINAL,
                null,
                Map.of(),
                "Planner produced an invalid InterpretationPlan.",
                "invalid_interpretation_plan",
                validationMetadata,
                false,
                interpretationPlan
            );
        }
        InterpretationPlan.Step nextStep = nextExecutableStep(interpretationPlan);
        if (nextStep == null) {
            return new AgentDecision(
                FINAL,
                null,
                Map.of(),
                answerFromFinalStep(interpretationPlan, null),
                "interpretation_plan_without_actionable_step",
                validationMetadata,
                null,
                interpretationPlan
            );
        }
        Map<String, Object> executionPlan = new LinkedHashMap<>(validationMetadata);
        executionPlan.put("plan_step_id", nextStep.id());
        executionPlan.put("action_type", nextStep.actionType());
        executionPlan.put("intent", interpretationPlan.intent() == null ? null : interpretationPlan.intent().goal());
        executionPlan.put("risk_level", interpretationPlan.intent() == null ? null : interpretationPlan.intent().riskLevel());
        executionPlan.put("tool", nextStep.toolName());
        if (nextStep.finalAnswerAction() && nextStep.input() != null) {
            Object artifactContract = firstObject(
                nextStep.input(), "artifact_contract", "artifactContract");
            if (artifactContract instanceof Map<?, ?>) {
                executionPlan.put("artifactContract", artifactContract);
            }
        }

        if (nextStep.mcpToolAction()) {
            return new AgentDecision(
                TOOL,
                nextStep.toolName(),
                nextStep.input() == null ? Map.of() : nextStep.input(),
                null,
                interpretationPlan.intent() == null ? null : interpretationPlan.intent().goal(),
                executionPlan,
                false,
                interpretationPlan
            );
        }
        if (nextStep.finalAnswerAction()) {
            return new AgentDecision(
                FINAL,
                null,
                Map.of(),
                answerFromFinalStep(interpretationPlan, nextStep),
                "interpretation_plan_final_answer",
                executionPlan,
                interpretationPlan.review() != null
                    && interpretationPlan.review().selfCheck() != null
                    && Boolean.TRUE.equals(interpretationPlan.review().selfCheck().toolSufficiency()),
                interpretationPlan
            );
        }
        return new AgentDecision(
            FINAL,
            null,
            Map.of(),
            answerFromFinalStep(interpretationPlan, nextStep),
            "interpretation_plan_reasoning_step",
            executionPlan,
            null,
            interpretationPlan
        );
    }

    @SuppressWarnings("unchecked")

    private InterpretationPlan.Step nextExecutableStep(InterpretationPlan interpretationPlan) {
        if (interpretationPlan == null || interpretationPlan.steps().isEmpty()) {
            return null;
        }
        return interpretationPlan.steps().stream()
            .filter(step -> step != null && (step.mcpToolAction() || step.finalAnswerAction()))
            .findFirst()
            .orElse(interpretationPlan.steps().get(0));
    }

    private String answerFromFinalStep(InterpretationPlan interpretationPlan, InterpretationPlan.Step finalStep) {
        Map<String, Object> input = finalStep == null ? Map.of() : finalStep.input();
        String answer = firstNonBlank(
            stringValue(firstObject(input, "answer", "response", "text", "result")),
            null
        );
        if (answer != null) {
            return answer;
        }
        return interpretationPlan == null || interpretationPlan.intent() == null
            ? ""
            : firstNonBlank(interpretationPlan.intent().goal(), "");
    }

    private Map<String, Object> validationMetadata(InterpretationPlanValidator.ValidationResult validation,
                                                   List<String> runtimeIssues) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("plannerProtocol", "interpretation_plan");
        boolean runtimeValid = runtimeIssues == null || runtimeIssues.isEmpty();
        metadata.put("interpretationPlanValid", validation.valid() && runtimeValid);
        metadata.put("interpretationPlanSchemaValid", validation.valid());
        metadata.put("interpretationPlanRuntimeRulesValid", runtimeValid);
        metadata.put("interpretationPlanExecutable", validation.executable() && runtimeValid);
        metadata.put("interpretationPlanApprovalRequired", validation.approvalRequired());
        metadata.put("interpretationPlanIssues", validation.issues().stream()
            .map(issue -> Map.of(
                "severity", issue.severity(),
                "path", issue.path(),
                "message", issue.message()
            ))
            .toList());
        metadata.put("interpretationPlanRuntimeIssues", runtimeIssues == null ? List.of() : runtimeIssues);
        metadata.put("orderedStepIds", validation.orderedSteps().stream()
            .map(InterpretationPlan.Step::id)
            .toList());
        return metadata;
    }

    private List<String> validateRuntimePlanRules(InterpretationPlan plan, PlannerValidationContext context) {
        if (context == null || plan == null) {
            return List.of();
        }
        List<String> issues = new ArrayList<>();
        List<String> mandatoryTools = normalizeList(context.mandatoryTools());
        if (context.requireToolBeforeFinal() && mandatoryTools.isEmpty()) {
            issues.add("Runtime policy requires a tool before final answer, but no mandatory tool was provided.");
        }
        Map<Integer, InterpretationPlan.Step> stepsById = new LinkedHashMap<>();
        Map<String, List<Integer>> toolStepIds = new LinkedHashMap<>();
        InterpretationPlan.Step finalStep = null;
        for (InterpretationPlan.Step step : plan.steps()) {
            if (step == null || step.id() == null) {
                continue;
            }
            stepsById.put(step.id(), step);
            if (step.finalAnswerAction()) {
                finalStep = step;
            }
            if (step.mcpToolAction() && step.toolName() != null && !step.toolName().isBlank()) {
                toolStepIds.computeIfAbsent(step.toolName(), ignored -> new ArrayList<>()).add(step.id());
            }
        }
        Integer previousMandatoryStepId = null;
        boolean authoritativeDagConfigured = !authoritativeWorkflowNodes(context.authoritativeWorkflowDag()).isEmpty();
        for (String mandatoryTool : mandatoryTools) {
            Integer mandatoryStepId = firstToolStepId(toolStepIds, mandatoryTool);
            if (mandatoryStepId == null) {
                issues.add("Mandatory tool is missing from InterpretationPlan: " + mandatoryTool);
                continue;
            }
            if (!authoritativeDagConfigured
                && previousMandatoryStepId != null && mandatoryStepId <= previousMandatoryStepId) {
                issues.add("Mandatory tools must appear in configured order: " + mandatoryTool);
            }
            if (!authoritativeDagConfigured && previousMandatoryStepId != null
                && !dependsOnStep(mandatoryStepId, previousMandatoryStepId, stepsById, new LinkedHashSet<>())) {
                issues.add("Mandatory tool must depend on previous configured workflow step: " + mandatoryTool);
            }
            if (finalStep == null || !dependsOnStep(finalStep.id(), mandatoryStepId, stepsById, new LinkedHashSet<>())) {
                issues.add("final_answer must depend on mandatory tool before answering: " + mandatoryTool);
            }
            previousMandatoryStepId = mandatoryStepId;
        }
        // Authoritative capability coverage and edges have one owner: InterpretationPlanValidator.
        validateOptionalToolDecisions(plan, context, stepsById, toolStepIds, finalStep, issues);
        if (context.requireDocumentWebVerification()) {
            Integer documentStepId = firstToolStepId(toolStepIds, context.documentSearchTool());
            Integer webStepId = firstToolStepId(toolStepIds, context.verificationWebSearchTool());
            boolean documentRequiredInPlan = containsTool(mandatoryTools, context.documentSearchTool());
            boolean webRequiredInPlan = containsTool(mandatoryTools, context.verificationWebSearchTool());
            if (documentRequiredInPlan && documentStepId == null) {
                issues.add("Document-web verification requires document tool in plan: " + context.documentSearchTool());
            }
            if (webRequiredInPlan && webStepId == null) {
                issues.add("Document-web verification requires web verification tool in plan: " + context.verificationWebSearchTool());
            }
            if (documentStepId != null && webStepId != null && webStepId <= documentStepId) {
                issues.add("Document-web verification must plan document search before web verification.");
            }
            if (documentRequiredInPlan && finalStep != null && documentStepId != null
                && !dependsOnStep(finalStep.id(), documentStepId, stepsById, new LinkedHashSet<>())) {
                issues.add("final_answer must depend on document verification evidence.");
            }
            if (webRequiredInPlan && finalStep != null && webStepId != null
                && !dependsOnStep(finalStep.id(), webStepId, stepsById, new LinkedHashSet<>())) {
                issues.add("final_answer must depend on web verification evidence.");
            }
        }
        com.chatchat.agents.orchestration.planning.validation.DeclarativeStepOutputContract.validate(plan, issues);
        validateAssetDiscoveryIsNotGuessed(plan, context, toolStepIds, issues);
        validateWebSearchCrawlerSplit(plan, context, stepsById, toolStepIds, finalStep, issues);
        return issues;
    }

    private List<TaskContract.EvidenceItem> evidenceItems(
        InterpretationPlan plan, List<String> mandatoryTools
    ) {
        if (plan == null || plan.steps() == null) return List.of();
        java.util.Set<String> mandatory = new java.util.LinkedHashSet<>(normalizeList(mandatoryTools));
        List<TaskContract.EvidenceItem> items = new ArrayList<>();
        for (InterpretationPlan.Step step : plan.steps()) {
            if (step == null || !step.mcpToolAction()) continue;
            InterpretationPlan.Validation validation = step.validation();
            TaskContract.EvidenceImportance importance = validation == null
                ? null : validation.evidenceRequirement();
            if (importance == null && validation != null && validation.required() != null) {
                importance = validation.required()
                    ? TaskContract.EvidenceImportance.REQUIRED
                    : TaskContract.EvidenceImportance.OPTIONAL;
            }
            if (importance == null) {
                importance = mandatory.contains(step.toolName())
                    ? TaskContract.EvidenceImportance.REQUIRED
                    : TaskContract.EvidenceImportance.IMPORTANT;
            }
            items.add(new TaskContract.EvidenceItem(
                "step:" + step.id(), step.id(), step.toolName(), importance));
        }
        return List.copyOf(items);
    }

    private InterpretationPlan.ExecutionPolicy mergePlanningOptimizationPolicy(
        InterpretationPlan.ExecutionPolicy source,
        InterpretationPlan.ExecutionPolicy optimized
    ) {
        if (source == null) {
            return optimized;
        }
        if (optimized == null) {
            return source;
        }
        LinkedHashSet<String> allowedTools = new LinkedHashSet<>(
            source.allowTool() == null ? List.of() : source.allowTool());
        if (optimized.allowTool() != null) {
            allowedTools.addAll(optimized.allowTool());
        }
        Integer maxSteps = source.maxSteps();
        if (optimized.maxSteps() != null && (maxSteps == null || optimized.maxSteps() > maxSteps)) {
            maxSteps = optimized.maxSteps();
        }
        return new InterpretationPlan.ExecutionPolicy(
            maxSteps,
            optimized.allowParallel() == null ? source.allowParallel() : optimized.allowParallel(),
            source.allowTool() == null && optimized.allowTool() == null && allowedTools.isEmpty()
                ? null : List.copyOf(allowedTools),
            source.denyTool(),
            source.timeoutMs(),
            source.maxRewriteTimes(),
            source.fallbackMode(),
            source.toolPriority(),
            source.costBudget(),
            source.latencyBudgetMs(),
            source.accuracyVsSpeed()
        );
    }

    private void validateOptionalToolDecisions(InterpretationPlan plan,
                                               PlannerValidationContext context,
                                               Map<Integer, InterpretationPlan.Step> stepsById,
                                               Map<String, List<Integer>> toolStepIds,
                                               InterpretationPlan.Step finalStep,
                                               List<String> issues) {
        List<String> optionalTools = normalizeList(context.optionalTools());
        if (optionalTools.isEmpty()) {
            return;
        }
        List<InterpretationPlan.OptionalToolDecision> decisions = plan.review() == null
            || plan.review().optionalToolDecisions() == null
            ? List.of() : plan.review().optionalToolDecisions();
        Map<String, List<InterpretationPlan.OptionalToolDecision>> byTool = decisions.stream()
            .filter(Objects::nonNull)
            .filter(decision -> decision.toolName() != null && !decision.toolName().isBlank())
            .collect(java.util.stream.Collectors.groupingBy(
                decision -> decision.toolName().trim().toLowerCase(Locale.ROOT),
                LinkedHashMap::new,
                java.util.stream.Collectors.toList()));

        for (String optionalTool : optionalTools) {
            List<InterpretationPlan.OptionalToolDecision> matches = byTool.getOrDefault(
                optionalTool.toLowerCase(Locale.ROOT), List.of());
            if (matches.size() != 1) {
                issues.add("Optional tool must have exactly one applicability decision: " + optionalTool);
                continue;
            }
            InterpretationPlan.OptionalToolDecision decision = matches.get(0);
            String disposition = decision.decision() == null
                ? "" : decision.decision().trim().toUpperCase(Locale.ROOT);
            if (!Set.of("SELECT", "SKIP").contains(disposition)) {
                issues.add("Optional tool decision must be SELECT or SKIP: " + optionalTool);
                continue;
            }
            if (decision.reason() == null || decision.reason().isBlank()) {
                issues.add("Optional tool decision requires a request-specific reason: " + optionalTool);
            }
            // Optional applicability is decided for one concrete authorized tool. Do not use
            // workflow-role aliases here: database_capability_query and
            // server_capability_query are both asset-discovery tools, but selecting one must
            // never make the other appear selected in a cross-domain plan.
            Integer toolStepId = firstConcreteToolStepId(toolStepIds, optionalTool);
            if ("SELECT".equals(disposition)) {
                if (decision.questionAspects() == null || decision.questionAspects().isEmpty()) {
                    issues.add("Selected optional tool must identify supported question aspects: " + optionalTool);
                }
                if (toolStepId == null) {
                    issues.add("Selected optional tool is missing from InterpretationPlan: " + optionalTool);
                } else if (finalStep == null
                    || !dependsOnStep(finalStep.id(), toolStepId, stepsById, new LinkedHashSet<>())) {
                    issues.add("final_answer must depend on selected optional tool evidence: " + optionalTool);
                }
            } else if (toolStepId != null) {
                issues.add("Skipped optional tool must not appear in InterpretationPlan: " + optionalTool);
            }
        }
        for (String decidedTool : byTool.keySet()) {
            if (optionalTools.stream().noneMatch(tool -> tool.equalsIgnoreCase(decidedTool))) {
                issues.add("Optional tool decision references a non-candidate tool: " + decidedTool);
            }
        }
    }

    private List<Map<String, Object>> authoritativeWorkflowNodes(Object rawDag) {
        if (!(rawDag instanceof Collection<?> nodes)) {
            return List.of();
        }
        return nodes.stream()
            .filter(Map.class::isInstance)
            .map(Map.class::cast)
            .map(this::asStringObjectMap)
            .filter(node -> firstObject(node, "tool", "toolName") != null)
            .toList();
    }

    private Map<String, Object> asStringObjectMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key != null) {
                result.put(String.valueOf(key), value);
            }
        });
        return result;
    }

    private void validateAssetDiscoveryIsNotGuessed(InterpretationPlan plan,
                                                    PlannerValidationContext context,
                                                    Map<String, List<Integer>> toolStepIds,
                                                    List<String> issues) {
        if (plan == null || context == null || issues == null
            || matchingAvailableTool(context.availableTools(), "asset_discovery") == null) {
            return;
        }
        boolean hasAssetQueryStep = toolStepIds.keySet().stream()
            .anyMatch(tool -> workflowRole(tool) == ToolWorkflowRole.ASSET_DISCOVERY);
        if (!hasAssetQueryStep && contextClaimsGuessedAssetRouting(plan.context())) {
            issues.add("Asset routing context must come from typed asset discovery, user-provided executionContext, or observations; plan context must not assume assetName/env/datasource registration.");
            return;
        }
        for (InterpretationPlan.Step step : plan.steps()) {
            if (step == null || !"reasoning".equals(step.actionType())) {
                continue;
            }
            String text = normalize(step.input() == null ? "" : step.input().toString());
            boolean mentionsAssetQueryFailure = (text.contains("asset_query") || text.contains("asset_discovery"))
                && (text.contains("reject") || text.contains("rejected") || text.contains("refuse")
                    || text.contains("denied") || text.contains("confirmation") || text.contains("failed")
                    || text.contains("失败") || text.contains("拒绝") || text.contains("确认"));
            boolean guessesTargetContext = text.contains("assume") || text.contains("default")
                || text.contains("env") || text.contains("service") || text.contains("cluster") || text.contains("target")
                || text.contains("假设") || text.contains("默认");
            if (mentionsAssetQueryFailure && guessesTargetContext) {
                issues.add("Do not use a reasoning step to replace typed asset discovery or guess env/service after discovery failure; call the typed asset discovery tool or ask the user for logical executionContext.");
                return;
            }
            if (!hasAssetQueryStep && guessesTargetContext && text.contains("service") && text.contains("env")) {
                issues.add("Asset routing context must come from typed asset discovery, user-provided executionContext, or observations; reasoning steps must not invent env/service defaults.");
                return;
            }
        }
    }

    private boolean contextClaimsGuessedAssetRouting(InterpretationPlan.Context context) {
        if (context == null) {
            return false;
        }
        String text = normalize(String.join(" ",
            safeTextList(context.keyFacts()),
            safeTextList(context.assumptions()),
            safeTextList(context.constraints())
        ));
        if (text.isBlank()) {
            return false;
        }
        boolean assetRouting = containsAny(text,
            "asset", "assetname", "datasource", "data source", "env", "environment", "service", "cluster",
            "资产", "数据源", "环境", "服务", "集群"
        );
        boolean guessed = containsAny(text,
            "assume", "assumption", "default", "registered", "known", "already known",
            "假设", "默认", "已注册", "已知", "当前工具链不包含", "工具缺失", "不可用", "直接通过"
        );
        return assetRouting && guessed;
    }

    private String safeTextList(List<String> values) {
        return values == null ? "" : String.join(" ", values);
    }

    private void validateWebSearchCrawlerSplit(InterpretationPlan plan,
                                               PlannerValidationContext context,
                                               Map<Integer, InterpretationPlan.Step> stepsById,
                                               Map<String, List<Integer>> toolStepIds,
                                               InterpretationPlan.Step finalStep,
                                               List<String> issues) {
        if (plan == null || context == null || issues == null) {
            return;
        }
        String crawlerTool = preferredCrawlerTool(context.availableTools());
        if (crawlerTool == null) {
            return;
        }
        List<Integer> webDiscoverySteps = new ArrayList<>();
        List<Integer> crawlerSteps = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> entry : toolStepIds.entrySet()) {
            if (isWebDiscoveryTool(entry.getKey())) {
                webDiscoverySteps.addAll(entry.getValue());
            } else if (sameToolName(entry.getKey(), crawlerTool) || isCrawlerTool(entry.getKey())) {
                crawlerSteps.addAll(entry.getValue());
            }
        }
        if (webDiscoverySteps.isEmpty()) {
            return;
        }
        if (crawlerSteps.isEmpty()) {
            issues.add("web discovery must be followed by a crawler/content tool before final_answer: " + crawlerTool);
            return;
        }
        for (Integer webStepId : webDiscoverySteps) {
            boolean hasCrawlerAfterDiscovery = crawlerSteps.stream()
                .anyMatch(crawlerStepId -> crawlerStepId > webStepId
                    && dependsOnStep(crawlerStepId, webStepId, stepsById, new LinkedHashSet<>()));
            if (!hasCrawlerAfterDiscovery) {
                issues.add("crawler/content step must depend on each web discovery step before analysis.");
            }
        }
        if (finalStep != null) {
            boolean finalDependsOnCrawler = crawlerSteps.stream()
                .anyMatch(crawlerStepId -> dependsOnStep(finalStep.id(), crawlerStepId, stepsById, new LinkedHashSet<>()));
            if (!finalDependsOnCrawler) {
                issues.add("final_answer must depend on crawler/content evidence, not only on web discovery snippets.");
            }
        }
    }

    private String preferredWebSearchTool(List<String> availableTools) {
        List<String> tools = normalizeList(availableTools);
        return tools.stream()
            .filter(this::isWebSearchTool)
            .findFirst()
            .orElse(null);
    }

    private String preferredCrawlerTool(List<String> availableTools) {
        List<String> tools = normalizeList(availableTools);
        String crawlUrl = tools.stream()
            .filter(tool -> "crawl_url".equals(toolSemanticKey(tool)) || toolSemanticKey(tool).endsWith("_crawl_url"))
            .findFirst()
            .orElse(null);
        if (crawlUrl != null) {
            return crawlUrl;
        }
        return tools.stream()
            .filter(this::isCrawlerTool)
            .findFirst()
            .orElse(null);
    }

    private boolean isWebSearchTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return semantic.equals("web_search") || semantic.endsWith("_web_search") || semantic.contains("web_search");
    }

    private boolean isWebDiscoveryTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return isWebSearchTool(toolName)
            || semantic.equals("web_page_analyze")
            || semantic.contains("web_page_analyze")
            || semantic.equals("site_intelligence_resolver")
            || semantic.contains("site_intelligence")
            || semantic.equals("generic_web_site_search")
            || semantic.contains("generic_web_site_search")
            || semantic.equals("web_site_search")
            || (semantic.contains("site_search") && !semantic.contains("search_and_extract"));
    }

    private boolean isCrawlerTool(String toolName) {
        String semantic = toolSemanticKey(toolName);
        return !isWebDiscoveryTool(toolName)
            && (semantic.equals("crawl_url")
            || semantic.contains("crawl")
            || semantic.contains("crawler")
            || semantic.contains("fetch_page")
            || semantic.contains("page_content")
            || semantic.contains("download")
            || semantic.contains("extract"));
    }

    private boolean containsTool(List<String> tools, String toolName) {
        if (toolName == null || toolName.isBlank() || tools == null || tools.isEmpty()) {
            return false;
        }
        return tools.stream().anyMatch(tool -> sameToolName(tool, toolName));
    }

    private Integer firstToolStepId(Map<String, List<Integer>> toolStepIds, String toolName) {
        if (toolName == null || toolName.isBlank() || toolStepIds == null || toolStepIds.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, List<Integer>> entry : toolStepIds.entrySet()) {
            if (sameToolName(entry.getKey(), toolName) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private Integer firstConcreteToolStepId(Map<String, List<Integer>> toolStepIds, String toolName) {
        if (toolName == null || toolName.isBlank() || toolStepIds == null || toolStepIds.isEmpty()) {
            return null;
        }
        String expectedSemanticKey = toolSemanticKey(toolName);
        for (Map.Entry<String, List<Integer>> entry : toolStepIds.entrySet()) {
            String plannedTool = entry.getKey();
            boolean sameConcreteTool = plannedTool != null
                && (plannedTool.equalsIgnoreCase(toolName)
                    || toolSemanticKey(plannedTool).equals(expectedSemanticKey));
            if (sameConcreteTool && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private boolean dependsOnStep(Integer fromStepId,
                                  Integer requiredDependencyId,
                                  Map<Integer, InterpretationPlan.Step> stepsById,
                                  Set<Integer> visited) {
        if (fromStepId == null || requiredDependencyId == null) {
            return false;
        }
        if (fromStepId.equals(requiredDependencyId)) {
            return true;
        }
        if (visited == null) {
            visited = new LinkedHashSet<>();
        }
        if (!visited.add(fromStepId)) {
            return false;
        }
        InterpretationPlan.Step from = stepsById.get(fromStepId);
        if (from == null || from.dependsOn() == null || from.dependsOn().isEmpty()) {
            return false;
        }
        if (from.dependsOn().contains(requiredDependencyId)) {
            return true;
        }
        for (Integer dependency : from.dependsOn()) {
            if (dependsOnStep(dependency, requiredDependencyId, stepsById, visited)) {
                return true;
            }
        }
        return false;
    }

    private boolean plannerPlanInvalid(AgentDecision decision) {
        return decision == null || decision.interpretationPlan() == null
            || !Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanValid"));
    }

    private String plannerFailureClass(AgentDecision decision) {
        Object schema = decision.executionPlan().get("interpretationPlanIssues");
        if (schema instanceof List<?> issues && issues.stream().anyMatch(issue ->
            issue instanceof Map<?, ?> details && "ERROR".equalsIgnoreCase(String.valueOf(details.get("severity")))
                && (String.valueOf(details.get("message")).contains("is not registered or available")
                    || String.valueOf(details.get("message")).contains("is denied by execution_policy")))) {
            return "R5";
        }
        return Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanSchemaValid")) ? "R2" : "R1";
    }

    private String failureFingerprint(AgentDecision decision) {
        Map<String, Object> plan = decision.executionPlan();
        return ModelProtocolJson.sha256Hex(List.of(decision.reason(),
            plan.getOrDefault("interpretationPlanIssues", List.of()),
            plan.getOrDefault("interpretationPlanRuntimeIssues", List.of())));
    }

    private AgentDecision withRepairAudit(AgentDecision decision, String failureClass, int attempts, String stop) {
        Map<String, Object> metadata = new LinkedHashMap<>(decision.executionPlan());
        metadata.put("plannerFailureClass", failureClass);
        metadata.put("plannerRepairAttempts", attempts - 1);
        metadata.put("plannerRepairStopReason", stop);
        metadata.put("plannerFailureFingerprint", failureFingerprint(decision));
        return new AgentDecision(decision.action(), decision.toolName(), decision.arguments(),
            decision.answer(), decision.reason(), metadata, decision.sufficient(), decision.interpretationPlan());
    }

    private void logPlannerRawOutput(String runId, int attempt, int maxAttempts, String raw) {
        log.info("agentPlannerRawOutput phase=planner runId={} attempt={}/{} chars={} sha256={}",
            runId,
            attempt,
            maxAttempts,
            raw == null ? 0 : raw.length(),
            ModelProtocolJson.sha256Hex(raw));
    }

    private void logPlannerDecision(String runId, int attempt, int maxAttempts, AgentDecision decision) {
        if (decision == null) {
            log.warn("agentPlannerDecision phase=planner_parse runId={} attempt={}/{} status=null_decision",
                runId, attempt, maxAttempts);
            return;
        }
        Map<String, Object> executionPlan = decision.executionPlan() == null ? Map.of() : decision.executionPlan();
        Object protocol = executionPlan.get("plannerProtocol");
        Object valid = executionPlan.get("interpretationPlanValid");
        Object executable = executionPlan.get("interpretationPlanExecutable");
        int runtimeIssueCount = executionPlan.get("interpretationPlanRuntimeIssues") instanceof List<?> issues
            ? issues.size() : 0;
        log.info(
            "agentPlannerDecision phase=planner_parse runId={} attempt={}/{} action={} protocol={} planPresent={} valid={} executable={} sufficient={} runtimeIssueCount={} contract={} normalized={} normalizedSha256={}",
            runId,
            attempt,
            maxAttempts,
            decision.action(),
            protocol,
            decision.interpretationPlan() != null,
            valid,
            executable,
            decision.sufficient(),
            runtimeIssueCount,
            executionPlan.get("structuredContractVersion"),
            executionPlan.get("structuredNormalizationApplied"),
            executionPlan.get("structuredNormalizedSha256")
        );
        if (decision.interpretationPlan() == null) {
            log.warn("agentPlannerNoInterpretationPlan phase=planner_parse runId={} attempt={}/{} action={} reason={}",
                runId,
                attempt,
                maxAttempts,
                decision.action(),
                decision.reason());
        }
    }

    private AgentDecision invalidPlannerDecision(String raw,
                                                 String reason,
                                                 String issue,
                                                 PlannerValidationContext validationContext) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("plannerProtocol", "interpretation_plan");
        metadata.put("interpretationPlanValid", false);
        metadata.put("interpretationPlanSchemaValid", false);
        metadata.put("interpretationPlanRuntimeRulesValid", false);
        metadata.put("interpretationPlanExecutable", false);
        metadata.put("interpretationPlanRuntimeIssues", issue == null || issue.isBlank() ? List.of() : List.of(issue));
        String recoveredAnswer = recoverFinalAnswerCandidate(raw);
        if ((recoveredAnswer == null || recoveredAnswer.isBlank())
            && "non_json_response".equals(reason)) {
            recoveredAnswer = recoverPresentableNonJsonAnswer(raw);
        }
        if (recoveredAnswer != null && !recoveredAnswer.isBlank()) {
            boolean requiredEvidence = validationContext != null
                && (validationContext.requireToolBeforeFinal()
                || !normalizeList(validationContext.mandatoryTools()).isEmpty());
            metadata.put("plannerCandidateAnswerPreserved", true);
            metadata.put("protectedCandidateAnswer", true);
            metadata.put("answerOrigin", "planner_generated_recovered");
            metadata.put("generationType", "generated_artifact");
            metadata.put("planningStatus", "PROTOCOL_INVALID");
            metadata.put("requiredEvidence", requiredEvidence);
            metadata.put("taskBoundary", Map.of(
                "userIntent", validationContext == null
                    ? "" : firstNonBlank(validationContext.query(), ""),
                "requiredEvidence", requiredEvidence,
                "mandatoryTools", validationContext == null
                    ? List.of() : normalizeList(validationContext.mandatoryTools()),
                "reviewerMayChangeTaskType", false
            ));
        }
        return new AgentDecision(
            FINAL,
            null,
            Map.of(),
            recoveredAnswer == null || recoveredAnswer.isBlank() ? raw : recoveredAnswer,
            reason,
            metadata,
            false
        );
    }

    /**
     * Keeps a generated user artifact independent from the executable planning channel.
     * No recovered step is ever executed; only final_answer.input.answer is retained.
     */
    private String recoverFinalAnswerCandidate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher matcher = CANDIDATE_ANSWER_PATTERN.matcher(raw);
        boolean matched = matcher.find();
        if (!matched || matcher.group(1) == null || matcher.group(1).isBlank()) {
            matcher = FINAL_ANSWER_STEP_PATTERN.matcher(raw);
            matched = matcher.find();
        }
        if (!matched) {
            return null;
        }
        String encoded = matcher.group(1);
        try {
            return objectMapper.readValue("\"" + encoded + "\"", String.class).trim();
        } catch (Exception ignored) {
            return encoded
                .replace("\\r\\n", "\n")
                .replace("\\n", "\n")
                .replace("\\r", "\n")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .trim();
        }
    }

    private static String plannerRepairExcerpt(String output) {
        if (output == null) return "";
        int limit = 8_000;
        if (output.length() <= limit) return output;
        return output.substring(0, limit / 2) + "\n[Planner output truncated]\n"
            + output.substring(output.length() - limit / 2);
    }

    private String buildPlannerRepairPrompt(String originalPrompt,
                                            String previousOutput,
                                            AgentDecision invalidDecision,
                                            PlannerValidationContext context,
                                            int nextAttempt,
                                            int maxAttempts) {
        StringBuilder prompt = new StringBuilder();
        if (invalidDecision.interpretationPlan() == null) {
            prompt.append(originalPrompt).append("\n\n");
        } else {
            prompt.append("Repair the rejected InterpretationPlan. Preserve valid fields and dependencies.\n")
                .append("Contract: ").append(InterpretationPlanPayloadNormalizer.CONTRACT_VERSION).append('\n')
                .append("Available tools: ").append(context.availableTools()).append('\n')
                .append("Mandatory tools: ").append(context.mandatoryTools()).append('\n')
                .append("Optional tools: ").append(context.optionalTools()).append('\n');
        }
        prompt.append("Previous planner output was rejected by runtime validation.\n");
        prompt.append("Repair attempt: ").append(nextAttempt).append('/').append(maxAttempts).append("\n");
        prompt.append("Validation issues:\n");
        Object runtimeIssues = invalidDecision == null || invalidDecision.executionPlan() == null
            ? null
            : invalidDecision.executionPlan().get("interpretationPlanRuntimeIssues");
        Object schemaIssues = invalidDecision == null || invalidDecision.executionPlan() == null
            ? null
            : invalidDecision.executionPlan().get("interpretationPlanIssues");
        boolean issueWritten = false;
        if (schemaIssues instanceof List<?> issues && !issues.isEmpty()) {
            for (Object issue : issues) {
                prompt.append("- ").append(issue).append("\n");
                issueWritten = true;
            }
        }
        if (runtimeIssues instanceof List<?> issues && !issues.isEmpty()) {
            for (Object issue : issues) {
                prompt.append("- ").append(issue).append("\n");
                issueWritten = true;
            }
        }
        if (!issueWritten) {
            prompt.append("- ").append(invalidDecision == null ? "Invalid planner output" : invalidDecision.reason()).append("\n");
        }
        prompt.append("Rejected output:\n").append(plannerRepairExcerpt(previousOutput)).append("\n\n");
        prompt.append("Regenerate the entire response as strict InterpretationPlan JSON only. ");
        prompt.append("Do not omit any mandatory MCP tool and do not return legacy action JSON. ");
        prompt.append("Keep tool_priority and accuracy_vs_speed values within 0.0 to 1.0.");
        return prompt.toString();
    }

    private ZoneId runtimeZoneId(Map<String, Object> runtimeAttributes) {
        Object configured = null;
        if (runtimeAttributes != null) {
            for (String key : List.of("timezone", "timeZone", "zoneId")) {
                Object candidate = runtimeAttributes.get(key);
                if (candidate != null && !String.valueOf(candidate).isBlank()) {
                    configured = candidate;
                    break;
                }
            }
        }
        if (configured != null) {
            try {
                return ZoneId.of(String.valueOf(configured).trim());
            } catch (Exception ignored) {
                // Invalid model/request values cannot replace the server's Runtime timezone.
            }
        }
        return ZoneId.systemDefault();
    }

    private AgentDecision attributeAndSelectBestPlan(PlanRewriteContext rewriteContext,
                                                     PlannerValidationContext validationContext,
                                                     String runId) {
        AgentDecision attributed = attributionPolicy.selectAndAttribute(
            rewriteContext,
            validationContext,
            repairedPlan -> parseInterpretationPlanDecision(
                objectMapper.convertValue(repairedPlan, Map.class), validationContext),
            tool -> toolAvailable(tool, validationContext)
        );
        if (attributed == null) {
            return null;
        }
        Map<String, Object> attribution = attributed.executionPlan() == null
            ? Map.of() : attributed.executionPlan();
        log.info("agentPlannerAttribution phase=planner_attribution runId={} source=deterministic selected={} score={} repairApplied={} candidateCount={}",
            runId == null ? "" : runId,
            attribution.get("plannerAttributionSelected"),
            attribution.get("plannerAttributionScores"),
            attribution.get("plannerAttributionRepairApplied"),
            rewriteContext == null ? 0 : rewriteContext.candidates().size());
        logPlannerDecision(runId == null ? "" : runId, rewriteContext.rewriteCount(), rewriteContext.rewriteCount(), attributed);
        return attributed;
    }

    private int plannerRepairAttempts(Map<String, Object> runtimeAttributes) {
        return plannerAttemptSetting(runtimeAttributes, "plannerMaxRepairAttempts", DEFAULT_PLAN_REPAIR_ATTEMPTS);
    }

    private int plannerAttemptSetting(Map<String, Object> runtimeAttributes, String key, int defaultValue) {
        Object configured = runtimeAttributes == null ? null : runtimeAttributes.get(key);
        if (configured instanceof Number number) {
            return Math.max(1, Math.min(MAX_PLAN_REPAIR_ATTEMPTS, number.intValue()));
        }
        if (configured != null) {
            try {
                return Math.max(1, Math.min(MAX_PLAN_REPAIR_ATTEMPTS, Integer.parseInt(String.valueOf(configured))));
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream()
            .filter(value -> value != null && !value.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    private boolean sameToolName(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        String left = first.trim();
        String right = second.trim();
        String leftAlias = normalizeKnownToolAlias(left);
        String rightAlias = normalizeKnownToolAlias(right);
        return left.equals(right)
            || left.equals(rightAlias)
            || leftAlias.equals(right)
            || leftAlias.equals(rightAlias)
            || toolSemanticKey(left).equals(toolSemanticKey(right));
    }

    private String normalizeKnownToolAlias(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return toolName;
        }
        String semantic = toolSemanticKey(toolName);
        if (semantic.contains("document") && semantic.contains("search")) {
            return DOCUMENT_SEARCH_TOOL;
        }
        if (semantic.equals("web_search") || semantic.endsWith("_web_search") || semantic.contains("web_search")) {
            return "web_search";
        }
        if (semantic.contains("search_and_extract")) {
            return "search_and_extract";
        }
        if (workflowRole(toolName) == ToolWorkflowRole.ASSET_DISCOVERY) {
            return "asset_discovery";
        }
        if ("asset_query".equals(semantic)
            || "asset_search".equals(semantic)
            || "asset_discovery".equals(semantic)) {
            return "asset_discovery";
        }
        if (workflowRole(toolName) == ToolWorkflowRole.TEMPLATE_DISCOVERY) {
            return "template_discovery";
        }
        if (semantic.endsWith("_asset_query") || semantic.endsWith("_asset_search")) {
            return "asset_discovery";
        }
        return toolName.trim();
    }

    private String matchingAvailableTool(List<String> availableTools, String semanticToolName) {
        if (availableTools == null || semanticToolName == null) {
            return null;
        }
        List<String> matches = new ArrayList<>();
        for (String availableTool : availableTools) {
            String semantic = toolSemanticKey(availableTool);
            ToolWorkflowRole role = workflowRole(availableTool);
            if (("asset_discovery".equals(semanticToolName) && role == ToolWorkflowRole.ASSET_DISCOVERY)
                || (("template_discovery".equals(semanticToolName) || "template_query".equals(semanticToolName))
                    && role == ToolWorkflowRole.TEMPLATE_DISCOVERY)
                || semanticToolName.equals(semantic)
                || ("asset_discovery".equals(semanticToolName) && "asset_query".equals(semantic))
                || ("asset_discovery".equals(semanticToolName) && "asset_search".equals(semantic))
                || ("template_discovery".equals(semanticToolName) && "template_query".equals(semantic))
                || ("asset_discovery".equals(semanticToolName) && semantic.endsWith("_asset_query"))
                || ("asset_discovery".equals(semanticToolName) && semantic.endsWith("_asset_search"))
                || ("template_discovery".equals(semanticToolName) && semantic.endsWith("_template_query"))
                || ("template_discovery".equals(semanticToolName) && semantic.endsWith("_template_search"))
                || ("asset_query".equals(semanticToolName) && semantic.endsWith("_asset_query"))
                || ("asset_query".equals(semanticToolName) && semantic.endsWith("_asset_search"))
                || ("template_query".equals(semanticToolName) && semantic.endsWith("_template_query"))
                || ("template_query".equals(semanticToolName) && semantic.endsWith("_template_search"))
                || (("template_discovery".equals(semanticToolName) || "template_query".equals(semanticToolName))
                    && workflowRole(availableTool) == ToolWorkflowRole.TEMPLATE_DISCOVERY)) {
                matches.add(availableTool);
            }
        }
        if (matches.isEmpty()) return null;
        List<String> mostSpecific = capabilityHierarchy.mostSpecific(matches);
        if (mostSpecific.size() == 1) {
            String selected = mostSpecific.get(0);
            return capabilityHierarchy.directlyInvocable(selected) ? selected : null;
        }
        // Multiple business implementations require intent/governance selection;
        // never pick an arbitrary leaf merely because of registry order.
        return matches.stream()
            .filter(tool -> capabilityHierarchy.node(tool)
                .map(node -> node.abstractCapability() || !node.businessImplementation())
                .orElse(true))
            .filter(capabilityHierarchy::directlyInvocable)
            .findFirst()
            .orElse(null);
    }

    private String toolSemanticKey(String toolName) {
        if (toolName == null) {
            return "";
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        while (normalized.startsWith("mcp_")) {
            normalized = normalized.substring(4);
        }
        String[] prefixes = {
            "chatchat_mcp_server_",
            "chatchat_",
            "xxx_"
        };
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String prefix : prefixes) {
                if (normalized.startsWith(prefix)) {
                    normalized = normalized.substring(prefix.length());
                    changed = true;
                }
            }
        }
        return normalized;
    }

    private ToolWorkflowRole workflowRole(String toolName) {
        if (toolRegistry != null) {
            ToolWorkflowRole role = toolRegistry.getWorkflowRole(toolName);
            if (role != null) return role;
            return ToolWorkflowContract.resolveRole(toolName, toolRegistry.getToolMetadata(toolName));
        }
        return ToolWorkflowContract.resolveRole(toolName, null);
    }

    /** Compatibility seam retained for focused reflective tests during the migration. */
    private Map<String, Object> deterministicPlanScoreDetails(
        AgentDecision decision,
        PlannerValidationContext validationContext
    ) {
        return candidateScorer.deterministicPlanScoreDetails(decision, validationContext);
    }

    private boolean containsAny(String text, String... tokens) {
        if (text == null || tokens == null) {
            return false;
        }
        String normalized = text.toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (token != null && !token.isBlank()
                && normalized.contains(token.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private String canonicalToolName(String toolName) {
        if (toolName == null) {
            return "";
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT);
        int marker = normalized.lastIndexOf("_mcp_server_");
        return marker >= 0 ? normalized.substring(marker + "_mcp_server_".length()) : normalized;
    }

    private boolean toolAvailable(String toolName, PlannerValidationContext validationContext) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        List<String> available = validationContext == null
            ? List.of() : normalizeList(validationContext.availableTools());
        if (!available.isEmpty()) {
            return available.stream().anyMatch(tool -> sameToolName(tool, toolName));
        }
        return toolRegistry != null && toolRegistry.hasTool(toolName);
    }

    private Double doubleValue(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Map<String, Object> asMap(Object data) {
        if (data instanceof Map<?, ?> map) {
            Map<String, Object> values = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (key != null) {
                    values.put(String.valueOf(key), value);
                }
            });
            return values;
        }
        return Map.of();
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Boolean booleanObject(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null) {
            return null;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private Map<String, Object> workflowConfigMap(Object rawWorkflow) {
        if (rawWorkflow instanceof List<?> list) {
            Map<String, Object> workflow = new LinkedHashMap<>();
            workflow.put("enabled", true);
            workflow.put("steps", list);
            return workflow;
        }
        return asMap(rawWorkflow);
    }

    private List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return list.stream()
                .map(this::stringValue)
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        }
        if (value == null) {
            return List.of();
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? List.of() : List.of(text);
    }

    private Object firstObject(Map<String, Object> values, String... keys) {
        if (values == null || values.isEmpty() || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }

    private Object authoritativeWorkflowDagForPlanning(Map<String, Object> runtimeAttributes) {
        Object rawDag = runtimeAttributes == null ? null : runtimeAttributes.get("authoritativeWorkflowDag");
        if (!(rawDag instanceof Collection<?> nodes) || nodes.isEmpty()) {
            return null;
        }
        return rawDag;
    }

    private String recoverPresentableNonJsonAnswer(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim();
        if (candidate.length() < 80 || candidate.startsWith("{") || candidate.startsWith("[")) {
            return null;
        }
        boolean hasMarkdownHeading = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s+\\S+")
            .matcher(candidate).find();
        boolean hasMarkdownTable = Pattern.compile("(?m)^\\s*\\|.+\\|\\s*$")
            .matcher(candidate).find();
        boolean hasStructuredList = Pattern.compile("(?m)^\\s*(?:[-*+]\\s+|\\d+[.)]\\s+)\\S+")
            .matcher(candidate).find();
        return hasMarkdownHeading && (hasMarkdownTable || hasStructuredList) ? candidate : null;
    }


}

record PlannerPlanProduct(
    InterpretationPlan plan,
    boolean valid,
    boolean executable,
    List<String> issues
) {
    PlannerPlanProduct {
        issues = issues == null ? List.of() : List.copyOf(issues);
    }
}
