package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.analysis.context.ContextTokenEstimator;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanPayloadNormalizer;
import com.chatchat.agents.orchestration.planning.generation.LegacyPlannerPromptFixture;
import com.chatchat.agents.orchestration.planning.generation.NativeToolCallingPlanner;
import com.chatchat.agents.orchestration.planning.generation.RuntimeDesignatedFunctionCallingAdapter;
import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.model.PlanCandidate;
import com.chatchat.agents.orchestration.planning.model.PlanRewriteContext;
import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;
import com.chatchat.agents.orchestration.planning.selection.AgentPlanAttributionPolicy;
import com.chatchat.agents.orchestration.planning.selection.AgentPlanCandidateScorer;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.config.AgentRuntimeProperties;
import com.chatchat.agents.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

// Archived generation fixture. Existing protocol tests exercise production validation.
@Slf4j
final class LegacyPlannerFixture extends AgentPlanner {
    private static final int DEFAULT_PLAN_REPAIR_ATTEMPTS = 3;
    private static final int MAX_PLAN_REPAIR_ATTEMPTS = 3;
    private static final ContextTokenEstimator TOKEN_ESTIMATOR = new ContextTokenEstimator();
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final LegacyPlannerPromptFixture prompt;
    private final NativeToolCallingPlanner nativeToolCallingPlanner;
    private final AgentPlanCandidateScorer candidateScorer;
    private final AgentPlanAttributionPolicy attributionPolicy = new AgentPlanAttributionPolicy(MAX_PLAN_REPAIR_ATTEMPTS);

    LegacyPlannerFixture(ToolRegistry registry, ObjectMapper mapper) {
        this(registry, mapper, Clock.systemDefaultZone(), false);
    }

    LegacyPlannerFixture(ToolRegistry registry, ObjectMapper mapper, Clock clock) {
        this(registry, mapper, clock, false);
    }

    LegacyPlannerFixture(ToolRegistry registry, ObjectMapper mapper, AgentRuntimeProperties properties) {
        this(registry, mapper, Clock.systemDefaultZone(), properties != null && properties.isNativeToolCallingEnabled());
    }

    private LegacyPlannerFixture(ToolRegistry registry, ObjectMapper mapper, Clock clock, boolean nativeCalling) {
        super(registry, mapper);
        this.prompt = new LegacyPlannerPromptFixture(registry, mapper, clock == null ? Clock.systemDefaultZone() : clock);
        this.objectMapper = mapper;
        this.toolRegistry = registry;
        this.candidateScorer = new AgentPlanCandidateScorer(registry);
        this.nativeToolCallingPlanner = new NativeToolCallingPlanner(registry, mapper, nativeCalling);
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
        String prompt = this.prompt.build(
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

}
