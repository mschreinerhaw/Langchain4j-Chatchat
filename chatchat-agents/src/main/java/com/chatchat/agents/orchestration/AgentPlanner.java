package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.orchestration.planning.validation.PlanValidationFeedback;

import com.chatchat.agents.orchestration.planning.validation.AgentPlanBudgetPolicy;
import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.selection.AgentPlanCandidateScorer;
import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;
import com.chatchat.agents.orchestration.retrieval.ClineSearchInput;
import com.chatchat.agents.runtime.context.AgentRoleAnalysisContext;
import com.chatchat.agents.runtime.plan.AgentWorkflowApprovalPolicy;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanPayloadNormalizer;
import com.chatchat.agents.orchestration.protocol.PlannerEnvelopeDto;
import com.chatchat.agents.orchestration.protocol.PlannerEnvelopeParser;
import com.chatchat.agents.orchestration.tool.AgentToolNameResolver;
import com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy;

import com.chatchat.agents.assessment.RuntimeAnswerCandidate;
import com.chatchat.agents.assessment.TaskContract;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.observation.AgentRuntimeFactGroundingContract;
import com.chatchat.agents.runtime.batch.ToolCallBatchSchema;
import com.chatchat.agents.runtime.plan.DagRepairResult;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.plan.InterpretationExecutionProtocol;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolDataType;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata;
import com.chatchat.agents.runtime.plan.template.PublishedDataAcquisitionPlanner;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowPluginRegistry;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowTool;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.common.mcp.capability.McpCapabilityHierarchy;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Builds planner prompts and parses planner decisions.
 */
@Slf4j
public class AgentPlanner implements AgentPlanningPort {

    private static final String DOCUMENT_SEARCH_TOOL = "document_search";
    private static final String FINAL = "final";
    private static final String TOOL = "tool";
    private static final int MAX_USER_QUERY_PROMPT_CHARS = 32_000;
    private static final Pattern FINAL_ANSWER_STEP_PATTERN = Pattern.compile(
        "(?s)\"action_type\"\\s*:\\s*\"final_answer\".*?\"answer\"\\s*:\\s*\"(.*?)\"\\s*}\\s*,\\s*\"depends_on\""
    );
    private static final Pattern CANDIDATE_ANSWER_PATTERN = Pattern.compile(
        "(?s)\"candidate_answer\"\\s*:\\s*\\{.*?\"content\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"type\""
    );

    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;
    private final McpCapabilityHierarchy capabilityHierarchy;
    private final AgentToolNameResolver toolNames;
    private final InterpretationPlanPayloadNormalizer payloadNormalizer;
    private final AgentPlanCandidateScorer candidateScorer;
    private final PlannerEnvelopeParser envelopeParser;
    private final TemplateWorkflowPluginRegistry templateWorkflowPlugins = TemplateWorkflowPluginRegistry.load();
    private final InterpretationPlanValidator interpretationPlanValidator = new InterpretationPlanValidator(templateWorkflowPlugins);

    AgentPlanner(ToolRegistry toolRegistry, ObjectMapper objectMapper) {
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
        this.capabilityHierarchy = toolRegistry == null
            ? McpCapabilityHierarchy.empty()
            : new RegistryMcpCapabilityHierarchy(toolRegistry);
        this.toolNames = new AgentToolNameResolver(capabilityHierarchy, toolRegistry);
        this.payloadNormalizer = new InterpretationPlanPayloadNormalizer(toolRegistry);
        this.candidateScorer = new AgentPlanCandidateScorer(toolRegistry);
        this.envelopeParser = new PlannerEnvelopeParser(objectMapper);
    }

    private volatile InterpretationPlanEnhancementPort planEnhancement;

    boolean usesUserManagedPlanning() {
        var port = planEnhancement;
        return port != null && port.limits().userManaged();
    }

    void setPlanEnhancement(InterpretationPlanEnhancementPort enhancement) {
        this.planEnhancement = enhancement;
    }

    @Override
    public PlannerExecutionResult plan(AgentPlanningRequest request) {
        var validation = validationContext(request.query(), request.availableTools(), request.mandatoryTools(),
            request.requireToolBeforeFinal(), request.requireDocumentWebVerification(), request.documentSearchTool(),
            request.verificationWebSearchTool(), request.runtimeAttributes());
        AgentDecision decision = generateNativePlan(request, validation);
        return plannerExecutionResult(decision, request.query(), request.mandatoryTools(), request.requireToolBeforeFinal());
    }

    private AgentDecision generateNativePlan(AgentPlanningRequest request, PlannerValidationContext validation) {
        var port = planEnhancement;
        var context = request.enhancement();
        if (context != null && context.cancelled().getAsBoolean())
            throw new java.util.concurrent.CancellationException("Planning cancelled");
        NativePlanningBudget budget = request.budget();
        if (port == null || context == null || budget == null) {
            return planningFailure(validation, "NATIVE_PLANNING_UNAVAILABLE", null, 0);
        }
        var limits = port.limits();
        boolean userManaged = limits.userManaged();
        java.time.Instant governedDeadline = request.runtimeAttributes().get(
            com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE) instanceof java.time.Instant deadline
                ? deadline : null;
        if ((!userManaged || governedDeadline != null) && context.remainingTimeMs().getAsLong() == 0)
            return planningFailure(validation, "PARENT_DEADLINE_EXCEEDED", null, 0);
        var input = objectMapper.createObjectNode();
        var review = com.chatchat.agents.runtime.stage.AgentStageReview.current();
        boolean inputAvailable = review != null && review.supportsPlanningInput() && port.supportsPlanningInput();
        var supplied = inputAvailable ? review.planningInput() : null;
        if (inputAvailable) input.put("planningInputAvailable", true);
        input.put("contractVersion", InterpretationPlanEnhancementPort.INTERPRETATION_CONTRACT);
        String originalQuestion = firstNonBlank(Objects.toString(request.runtimeAttributes().get("originalUserQuery"), ""),
            request.query());
        input.put("query", originalQuestion);
        // Expose evidence constraints without forwarding file references, tool lists or observations.
        Object filePlan = request.runtimeAttributes().get(
            com.chatchat.agents.orchestration.analysis.governance.FileAnalysisDependencies.AUTHORIZED_FILES);
        if (filePlan instanceof com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileAnalysis files)
            input.put("authorizedFileCount", files.inputs().size());
        // Java still needs the authorization context; the worker receives its narrow interpretation projection.
        input.put("systemPrompt", request.systemPrompt());
        var agent = input.putObject("agent");
        var role = AgentRoleAnalysisContext.fromRuntimeAttributes(request.runtimeAttributes());
        for (String key : List.of("roleName", "businessDescription", "businessScenarios", "tags")) {
            if (role.containsKey(key)) agent.set(key, objectMapper.valueToTree(role.get(key)));
        }
        if (request.runtimeAttributes().get("authorizationAgentId") instanceof String agentId) {
            agent.put("agentId", agentId);
        }
        input.set("observations", objectMapper.valueToTree(request.observations()));
        input.set("boundDocumentTags", objectMapper.valueToTree(request.boundDocumentTags()));
        input.set("mandatoryTools", objectMapper.valueToTree(validation.mandatoryTools()));
        input.set("optionalTools", objectMapper.valueToTree(validation.optionalTools()));
        input.set("boundDocumentIds", objectMapper.valueToTree(request.boundDocumentIds()));
        input.put("requiresToolBeforeFinal", request.requireToolBeforeFinal());
        String publishedExecution = com.chatchat.common.tool.TemplateToolNames.REQUIRES_PUBLISHED_EXECUTION;
        if (request.runtimeAttributes() != null && Boolean.TRUE.equals(request.runtimeAttributes().get(publishedExecution))) {
            input.put(publishedExecution, true);
        }
        input.put("requiresDocumentWebVerification", request.requireDocumentWebVerification());
        input.put("documentSearchTool", request.documentSearchTool());
        input.put("verificationWebSearchTool", request.verificationWebSearchTool());
        input.set("planBudget", objectMapper.valueToTree(validation.budgetCaps()));
        Object maxCalls = request.runtimeAttributes() == null ? null : request.runtimeAttributes().get("__agentMaxToolCalls");
        if (maxCalls != null) input.put("javaTemplateCallLimit", maxCalls.toString());
        input.set("workflow", objectMapper.valueToTree(validation.authoritativeWorkflowDag()));
        var tools = input.putArray("authorizedTools");
        for (String name : validation.availableTools()) {
            var entry = tools.addObject().put("name", name);
            var tool = toolRegistry == null ? null : toolRegistry.getToolMetadata(name);
            if (tool == null) continue;
            entry.put("description", tool.getDescription());
            entry.put("role", workflowRole(name).name());
            var purpose = publishedToolPurpose(tool);
            if (purpose != null) entry.put(ToolDataType.METADATA_KEY, purpose);
            var assetType = com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetType(tool);
            if (assetType != null) entry.put("assetType", assetType);
            ToolWorkflowContract.declaredProtocolFamily(tool).ifPresent(family -> entry.put("protocolFamily", family));
            if (tool.getMetadata() != null && tool.getMetadata().get("serviceId") instanceof String service) {
                entry.put("serviceId", service);
            }
        }
        long cap = supplied != null || userManaged ? -1 : budget.reserve(limits.tokens());
        if (cap == 0) return planningFailure(validation, "PARENT_BUDGET_UNAVAILABLE", null, 0);
        long startedAt = System.currentTimeMillis();
        InterpretationPlanEnhancementPort.Result result = null;
        if (supplied != null) {
            result = new InterpretationPlanEnhancementPort.Result("DELIVERED", supplied.taskId(), supplied.sha256(),
                supplied.planJson(), 0, 0);
        } else {
            try {
                long remainingMs = userManaged && governedDeadline == null ? -1 : context.remainingTimeMs().getAsLong();
                if (remainingMs == 0) {
                    reportNode(context, "INTERPRETATION", "TIMED_OUT");
                    return planningFailure(validation, "PARENT_DEADLINE_EXCEEDED", null, 0);
                }
                java.time.Instant deadline;
                if (userManaged) {
                    deadline = governedDeadline == null
                        ? com.chatchat.common.runtime.coding.CodingTaskContract.Budget.USER_MANAGED_DEADLINE : governedDeadline;
                } else {
                    long duration = remainingMs < 0 ? limits.timeoutMs() : Math.min(remainingMs, limits.timeoutMs());
                    deadline = java.time.Instant.ofEpochMilli(startedAt).plusMillis(duration);
                }
                var nativeRequest = new InterpretationPlanEnhancementPort.Request(context.scope(), context.model(), input,
                    deadline, cap, limits, context.cancelled(), context.progress());
                // Older attempts may already have the native receipt in their understanding checkpoint.
                result = com.chatchat.agents.runtime.stage.AgentStageReview.checkpoint(
                    com.chatchat.agents.runtime.stage.AgentStageReview.current(),
                    com.chatchat.agents.runtime.stage.AgentStageReview.Stage.UNDERSTAND, InterpretationPlanEnhancementPort.Result.class,
                    () -> {
                        context.progress().accept(Map.of("plannerGenerationMode", "CLINE_NATIVE", "nodeType", "INTERPRETATION",
                            "eventKind", "WORKFLOW_NODE", "eventState", "RUNNING"));
                        return port.enhance(nativeRequest);
                    }, receipt -> null);
            } catch (com.chatchat.agents.runtime.stage.AgentStageReview.Pending pending) {
                throw pending;
            } catch (java.util.concurrent.CancellationException stopped) {
                throw stopped;
            } catch (SecurityException | com.chatchat.common.runtime.coding.CodingContractException denied) {
                throw denied;
            } catch (RuntimeException unavailable) {
                propagatePlanningBlocker(unavailable);
                log.warn("planEnhancementUnavailable runId={} errorType={}", context.scope().runId(), unavailable.getClass().getSimpleName());
            } finally {
                budget.settle(Math.max(0, cap), result == null ? -1 : result.modelTokens(),
                    result == null ? 0 : result.modelCalls());
            }
        }
        if (context.cancelled().getAsBoolean()) throw new java.util.concurrent.CancellationException("Planning cancelled");
        long elapsedMs = System.currentTimeMillis() - startedAt;
        if (result != null && result.planJson() != null
                && InterpretationPlanEnhancementPort.JAVA_EXECUTION_COMPLETED.equals(result.status())) {
            com.fasterxml.jackson.databind.JsonNode explanation;
            try {
                explanation = envelopeParser.parse(result.planJson()).planningPayload();
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("Unreadable verified explanation", invalid);
            }
            reportNode(context, "INTERPRETATION", "COMPLETED");
            publishInterpretation(explanation);
            var completed = new AgentDecision("analyze", null, Map.of(), null, "java_template_execution",
                Map.of("interpretationPlanValid", true, "interpretationPlanExecutable", true,
                    "plannerEnhancementExecutionOwner", "JAVA",
                    "plannerEnhancementPlannedMcpCalls", (long) explanation.path("tool_calls").size(),
                    "plannerEnhancementUserIntent", firstNonBlank(explanation.path("user_intent").textValue(), validation.query()),
                    "plannerEnhancementAssetSearchKeywords", assetKeywords(explanation, validation.query())), false, null);
            return withEnhancementAudit(completed, "PLAN_ACCEPTED", result, elapsedMs);
        }
        com.fasterxml.jackson.databind.JsonNode interpretation = null;
        String interpretationFailure = result == null ? "NATIVE_UNAVAILABLE" : result.status();
        if (result != null && result.planJson() != null) {
            try {
                interpretation = readInterpretation(result.planJson(), result.legacyInterpretation());
            } catch (java.io.IOException | IllegalArgumentException invalid) {
                if (!result.legacyInterpretation())
                    return planningFailure(validation, "INVALID_INTERPRETATION", result, elapsedMs);
                interpretationFailure = "INVALID_INTERPRETATION";
            }
        }
        boolean recovered = interpretation == null;
        if (recovered) {
            reportNode(context, "INTERPRETATION", "FAILED");
            if (!Set.of("INVALID_INTERPRETATION", "OUTPUT_CONTRACT_VIOLATION", "CONTEXT_TOO_LARGE")
                    .contains(Objects.toString(interpretationFailure, ""))) {
                return planningFailure(validation, interpretationFailure, result, elapsedMs);
            }
            var fromQuestion = objectMapper.createObjectNode().put("user_intent", validation.query());
            fromQuestion.putArray("required_data");
            interpretation = fromQuestion;
        } else {
            context.progress().accept(Map.of("nodeType", "INTERPRETATION", "eventKind", "WORKFLOW_NODE",
                "eventState", "COMPLETED", "taskId", Objects.toString(result.taskId(), ""),
                "modelRequests", result.modelCalls(), "modelTokens", result.modelTokens()));
            publishInterpretation(interpretation);
            if ("TEXT_INPUT".equals(interpretation.path("interaction").path("type").textValue())) {
                if (!inputAvailable) return planningFailure(validation, "INTERPRETATION_INPUT_REQUIRED", result, elapsedMs);
                if (supplied == null) {
                    review.requestPlanningInput(interpretation.path("interaction"),
                        new com.chatchat.agents.runtime.stage.AgentStageReview.PlanningInput(
                            result.planJson(), result.taskId(), result.sha256(), null));
                    throw new IllegalStateException("Expected planning to suspend");
                }
                String supplement = "用户补充的业务要求：\n" + supplied.answer();
                validation = validation.withQuery(validation.query() + "\n\n" + supplement);
                var clarified = (com.fasterxml.jackson.databind.node.ObjectNode) interpretation.deepCopy();
                clarified.remove("interaction");
                clarified.put("user_intent", interpretation.path("user_intent").textValue() + "\n\n" + supplement);
                String objective = InterpretationPlanEnhancementPort.analysisRequirement(interpretation.path("analysis_requirement"));
                clarified.put("analysis_requirement", objective.isBlank() ? clarified.path("user_intent").textValue()
                    : objective + "\n\n" + supplement);
                interpretation = clarified;
                review.applyPlanningInput();
            } else {
                publishInterpretationInteraction(interpretation);
            }
        }

        AgentDecision decision;
        String activeNode = "WORKFLOW_ASSEMBLY";
        try {
            var configured = configuredCatalogTools(validation);
            boolean inputOnly = "INPUT_ONLY".equals(interpretation.path("data_scope").asText());
            boolean inspectOnly = "TEMPLATE_INFO".equals(interpretation.path("data_scope").asText());
            if (inputOnly && (!configured.isEmpty() || requiresExternalEvidence(request, validation))) {
                return planningFailure(validation, "INPUT_ONLY_WORKFLOW_CONFLICT", result, elapsedMs);
            }
            boolean configuredTemplates = configured.stream().anyMatch(this::configuredTemplateCapability);
            boolean leanInterpretation = interpretation.has("asset_keywords") && !interpretation.has("required_data");
            boolean select = recovered ? configured.isEmpty()
                : !configuredTemplates && (leanInterpretation || !interpretation.path("required_data").isEmpty());
            var candidates = inputOnly || !select ? List.<Map<String, Object>>of()
                : validation.availableTools().stream().distinct().filter(name -> !configured.contains(name))
                    .filter(name -> !inspectOnly || workflowRole(name) == ToolWorkflowRole.TEMPLATE_DISCOVERY
                        || workflowRole(name) == ToolWorkflowRole.ASSET_DISCOVERY)
                    .map(this::catalogTool).toList();
            List<String> chosen = List.of();
            if (!candidates.isEmpty()) {
                activeNode = "CATALOG_SELECTION";
                reportNode(context, activeNode, "RUNNING");
                chosen = port.selectCatalogTools(context.scope(), context.model(), validation.query(), interpretation,
                    candidates, authorizedWorkflowCatalog(validation), context.cancelled(), context.progress());
            }
            if (!candidates.stream().map(entry -> entry.get("templateId")).toList().containsAll(chosen)) {
                reportNode(context, activeNode, "FAILED");
                return planningFailure(validation, "CATALOG_SELECTION_UNAUTHORIZED", result, elapsedMs);
            }
            if (!candidates.isEmpty()) {
                reportNode(context, activeNode, "COMPLETED");
                if (!chosen.isEmpty()) {
                    publishPlanMilestone("catalog", "**选定的补充能力**\n\n- "
                        + String.join("\n- ", chosen.stream().map(this::catalogToolTitle).toList()));
                }
            }
            var runtimeTools = catalogExecutionTools(validation, chosen);
            var bindable = runtimeTools.stream().filter(tool -> workflowRole(tool) == ToolWorkflowRole.DIRECT)
                .filter(tool -> !configuredTemplateCapability(tool))
                .map(this::catalogParameterDescriptor).filter(entry -> !entry.isEmpty()).toList();
            Map<String, Map<String, Object>> parameters = Map.of();
            if (!bindable.isEmpty()) {
                activeNode = "PARAMETER_BINDING";
                reportNode(context, activeNode, "RUNNING");
                parameters = bindCatalogParameters(validation.query(), bindable, port.bindCatalogTools(context.scope(),
                    context.model(), validation.query(), interpretation, bindable, context.cancelled(), context.progress()));
                reportNode(context, "PARAMETER_BINDING", parameters.size() == bindable.size() ? "COMPLETED" : "PARTIAL");
                var bindings = parameters.entrySet().stream().map(entry -> catalogToolTitle(entry.getKey())
                    + "：" + (entry.getValue().isEmpty() ? "无需参数"
                        : String.join("、", entry.getValue().keySet()))).toList();
                String presentation = bindings.isEmpty() ? "" : "**已整理的参数字段**\n\n- "
                    + String.join("\n- ", bindings);
                if (parameters.size() < bindable.size()) presentation += "\n\n仍有参数待执行时确认。";
                publishPlanMilestone("parameters", presentation.strip());
            }
            activeNode = "WORKFLOW_ASSEMBLY";
            reportNode(context, activeNode, "RUNNING");
            boolean contextOnly = runtimeTools.isEmpty() && interpretation.path("required_data").isEmpty();
            if (contextOnly && !inputOnly && !canAnswerFromContext(request, validation, recovered)) {
                String reason = recovered ? "INTERPRETATION_INPUT_REQUIRED" : "NO_MATCHING_AUTHORIZED_CAPABILITY";
                decision = invalidPlannerDecision(null, reason,
                    "No authorized Catalog capability matched the required data.", validation);
            } else {
                decision = assembleInterpretation(interpretation, validation, chosen, parameters,
                    assetKeywords(interpretation, originalQuestion));
                if (contextOnly && !plannerPlanInvalid(decision)) {
                    var audit = new LinkedHashMap<>(decision.executionPlan());
                    if (inputOnly) audit.put("plannerEnhancementInputOnly", true);
                    else audit.put("plannerEnhancementContextAnswer", true);
                    decision = planWithAudit(decision, audit);
                }
            }
            reportNode(context, activeNode, decision == null || plannerPlanInvalid(decision) ? "FAILED" : "COMPLETED");
        } catch (java.util.concurrent.CancellationException stopped) {
            throw stopped;
        } catch (IllegalArgumentException invalid) {
            propagatePlanningBlocker(invalid);
            reportNode(context, activeNode, "FAILED");
            return planningFailure(validation, "WORKFLOW_ASSEMBLY".equals(activeNode)
                ? "WORKFLOW_ASSEMBLY_REJECTED" : "INVALID_INTERPRETATION_OR_CATALOG", result, elapsedMs);
        } catch (IllegalStateException unavailable) {
            propagatePlanningBlocker(unavailable);
            reportNode(context, activeNode, "FAILED");
            return planningFailure(validation, "WORKFLOW_ASSEMBLY".equals(activeNode)
                ? "WORKFLOW_ASSEMBLY_REJECTED" : "CATALOG_SELECTION_UNAVAILABLE", result, elapsedMs);
        }
        if (decision == null) return planningFailure(validation, "WORKFLOW_ASSEMBLY_REJECTED", result, elapsedMs);
        if (recovered) {
            var audit = new LinkedHashMap<>(decision.executionPlan());
            audit.put("plannerEnhancementInterpretationFailure", interpretationFailure);
            decision = planWithAudit(decision, audit);
        }
        String outcome = Set.of("NO_MATCHING_AUTHORIZED_CAPABILITY", "INTERPRETATION_INPUT_REQUIRED")
            .contains(Objects.toString(decision.reason(), ""))
            ? decision.reason() : plannerPlanInvalid(decision) ? "WORKFLOW_ASSEMBLY_REJECTED" : "PLAN_ACCEPTED";
        return withEnhancementAudit(decision, outcome,
            result, elapsedMs);
    }

    private void publishInterpretation(com.fasterxml.jackson.databind.JsonNode interpretation) {
        if (com.chatchat.agents.runtime.stage.AgentStageReview.current() != null) {
            publishPlanMilestone("interpretation", interpretationPresentation(interpretation));
        }
    }

    private void publishInterpretationInteraction(com.fasterxml.jackson.databind.JsonNode interpretation) {
        var session = com.chatchat.agents.runtime.stage.AgentStageReview.current();
        var card = interpretation.path("interaction");
        if (session != null && card.isObject()) {
            session.publishInteraction(com.chatchat.agents.runtime.stage.AgentStageReview.Stage.PLAN,
                "interpretation-interaction", card);
        }
    }

    static String interpretationPresentation(com.fasterxml.jackson.databind.JsonNode interpretation) {
        var output = new StringBuilder();
        String intent = interpretation.path("user_intent").asText("");
        if (!intent.isBlank()) output.append("**理解的目标**\n\n").append(intent);
        var data = interpretation.path("required_data");
        if (data.isArray() && !data.isEmpty()) {
            output.append("\n\n**所需资料**\n");
            data.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) output.append("\n- ").append(item.asText());
            });
        }
        String requirement = InterpretationPlanEnhancementPort.analysisRequirement(
            interpretation.path("analysis_requirement"));
        if (!requirement.isBlank()) output.append("\n\n**分析要求**\n\n").append(requirement);
        return output.toString().strip();
    }

    private void publishPlanMilestone(String milestone, String text) {
        com.chatchat.agents.runtime.stage.AgentStageReview.publish(
            com.chatchat.agents.runtime.stage.AgentStageReview.current(),
            com.chatchat.agents.runtime.stage.AgentStageReview.Stage.PLAN, milestone, text);
    }

    private String catalogToolTitle(String name) {
        var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(name);
        return firstNonBlank(metadata == null ? null : metadata.getTitle(), name);
    }

    private boolean canAnswerFromContext(AgentPlanningRequest request, PlannerValidationContext validation,
                                         boolean recovered) {
        if (requiresExternalEvidence(request, validation)) return false;
        if (request.runtimeAttributes().get(
                com.chatchat.agents.orchestration.analysis.governance.FileAnalysisDependencies.AUTHORIZED_FILES)
                instanceof com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileAnalysis) return true;
        Object taskType = request.runtimeAttributes().get("taskType");
        if ("DATA_ANALYSIS".equals(taskType)) return false;
        return !recovered || "QA".equals(taskType) || validation.availableTools().isEmpty();
    }

    private boolean requiresExternalEvidence(AgentPlanningRequest request, PlannerValidationContext validation) {
        if (validation.requireToolBeforeFinal() || validation.requireDocumentWebVerification()
                || Boolean.TRUE.equals(request.runtimeAttributes().get(
                    com.chatchat.common.tool.TemplateToolNames.REQUIRES_PUBLISHED_EXECUTION))) return true;
        var declared = request.runtimeAttributes().get(com.chatchat.common.runtime.capability.ProblemAnalysisPlan.METADATA_KEY);
        if (declared instanceof com.chatchat.common.runtime.capability.ProblemAnalysisPlan plan
                && plan.tasks().stream().anyMatch(task -> !task.dataRequirements().isEmpty()
                    || task.intent() == com.chatchat.common.runtime.capability.ProblemAnalysisPlan.Intent.ACTION_EXECUTION)) return true;
        Object files = request.runtimeAttributes().get(
            com.chatchat.agents.orchestration.analysis.governance.FileAnalysisDependencies.AUTHORIZED_FILES);
        return files instanceof com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileAnalysis filePlan
            && filePlan.toolDataDependency()
                == com.chatchat.common.runtime.capability.ProblemAnalysisPlan.ToolDataDependency.REQUIRED;
    }

    private void reportNode(AgentPlanningRequest.PlanEnhancementContext context, String type, String state) {
        context.progress().accept(Map.of("nodeType", type, "eventKind", "WORKFLOW_NODE", "eventState", state));
    }

    private static void propagatePlanningBlocker(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
            if (cause instanceof java.util.concurrent.CancellationException cancelled) throw cancelled;
            if (cause instanceof SecurityException denied) throw denied;
            if (cause instanceof com.chatchat.common.kernel.KernelViolationException blocked) throw blocked;
            if (cause instanceof com.chatchat.common.runtime.coding.CodingContractException blocked) throw blocked;
        }
        if (Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException("Planning interrupted");
    }

    private AgentDecision planningFailure(PlannerValidationContext validation, String status,
                                          InterpretationPlanEnhancementPort.Result result, long elapsedMs) {
        var rejected = invalidPlannerDecision(null, status, "Native planning did not deliver an accepted plan.", validation);
        return withEnhancementAudit(rejected, status, result, elapsedMs);
    }

    PlanValidationFeedback reviewEnhancementCandidate(String candidate, com.fasterxml.jackson.databind.JsonNode context) {
        String version = context.path("contractVersion").asText();
        boolean legacy = InterpretationPlanEnhancementPort.LEGACY_INTERPRETATION_CONTRACT.equals(version);
        boolean lean = InterpretationPlanEnhancementPort.INTERPRETATION_CONTRACT.equals(version);
        if (legacy || lean || InterpretationPlanEnhancementPort.NARRATIVE_INTERPRETATION_CONTRACT.equals(version)) {
            try {
                var plan = readInterpretation(candidate, legacy);
                boolean leanOutput = !plan.has("required_data");
                if (lean != leanOutput) throw new IllegalArgumentException("Unexpected interpretation version");
                return PlanValidationFeedback.passed();
            } catch (java.io.IOException | IllegalArgumentException invalid) {
                return PlanValidationFeedback.rejected(true, List.of(new PlanValidationFeedback.Issue(
                    "INVALID_INTERPRETATION", "$", lean ? "Supply user_intent, asset_keywords and data_scope (INPUT_ONLY, TEMPLATE_INFO or EXTERNAL)."
                        : legacy
                        ? "Supply user_intent, asset_keywords and required_data, with optional analysis_requirement."
                        : "Supply user_intent and required_data, with optional analysis_requirement.")));
            }
        }
        if (!Set.of("interpretation-plan-enhancement.v1", "interpretation-plan-enhancement.v2").contains(version)) {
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
        if ("interpretation-plan-enhancement.v2".equals(version)) {
            try {
                if (!objectMapper.readTree(candidate).path("tool_calls").isArray())
                    return PlanValidationFeedback.rejected(true, List.of(new PlanValidationFeedback.Issue(
                        "DATA_REQUESTS_REQUIRED", "$.tool_calls", "Supply authorized template IDs and their known parameters, or [] when no external data is needed.")));
            } catch (java.io.IOException invalid) {
                return PlanValidationFeedback.rejected(true, List.of(new PlanValidationFeedback.Issue(
                    "INVALID_JSON", "$", "Submit a single valid explanation JSON object.")));
            }
        }
        var plan = parseDecision(candidate, validation, context.path("clineOwnsExecution").asBoolean());
        if (plan == null) {
            boolean explanation = "interpretation-plan-enhancement.v2".equals(version);
            return PlanValidationFeedback.rejected(true, List.of(new PlanValidationFeedback.Issue(
                explanation ? "INVALID_EXPLANATION" : "INVALID_JSON", "$", explanation
                    ? "Supply valid data requests with exact authorized template IDs and parameter objects."
                    : "Expected a valid InterpretationPlan JSON object.")));
        }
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

    private com.fasterxml.jackson.databind.JsonNode readInterpretation(String content, boolean legacy) throws java.io.IOException {
        var value = ModelProtocolJson.strictTreeReader(objectMapper).readTree(content);
        if (value != null && !legacy && value.has("asset_keywords") && !value.has("required_data")) {
            var terms = value.path("asset_keywords");
            boolean scoped = value.has("data_scope");
            if (scoped && !Set.of("INPUT_ONLY", "EXTERNAL", "TEMPLATE_INFO").contains(value.path("data_scope").asText("")))
                throw new IllegalArgumentException("Invalid data_scope");
            if (value.size() != (scoped ? 3 : 2) || !value.path("user_intent").isTextual()
                    || value.path("user_intent").textValue().isBlank()
                    || !terms.isArray() || terms.size() > ClineSearchInput.MAX_TERMS)
                throw new IllegalArgumentException("Invalid intent and asset keywords");
            for (var term : terms) {
                if (!term.isTextual() || term.textValue().isBlank() || term.textValue().length() > 128)
                    throw new IllegalArgumentException("Invalid asset keyword");
            }
            return value;
        }
        var fields = legacy ? Set.of("user_intent", "asset_keywords", "required_data", "analysis_requirement")
            : Set.of("user_intent", "required_data", "analysis_requirement", "interaction");
        if (value == null || !value.isObject() || !value.path("user_intent").isTextual()
                || value.path("user_intent").textValue().isBlank()) throw new IllegalArgumentException("Invalid interpretation intent");
        var names = value.fieldNames();
        while (names.hasNext()) if (!fields.contains(names.next())) throw new IllegalArgumentException("Unexpected interpretation field");
        for (String name : legacy ? List.of("asset_keywords", "required_data") : List.of("required_data")) {
            var list = value.path(name);
            if (!list.isArray() || list.size() > 64) throw new IllegalArgumentException("Invalid interpretation list");
            for (var item : list) if (!item.isTextual() || item.textValue().isBlank())
                throw new IllegalArgumentException("Invalid interpretation list item");
        }
        if (value.has("analysis_requirement") && InterpretationPlanEnhancementPort.analysisRequirement(
                value.path("analysis_requirement")).isBlank()) throw new IllegalArgumentException("Invalid analysis requirement");
        if (value.has("interaction")) {
            var card = value.path("interaction");
            if (!card.isObject() || !"1.0".equals(card.path("schemaVersion").textValue())
                    || !Set.of("INFORMATION", "TEXT_INPUT").contains(card.path("type").asText())) {
                throw new IllegalArgumentException("Unsupported interpretation interaction");
            }
        }
        return value;
    }

    private Set<String> configuredCatalogTools(PlannerValidationContext context) {
        var configured = new LinkedHashSet<>(context.mandatoryTools());
        for (var node : authoritativeWorkflowNodes(context.authoritativeWorkflowDag())) {
            String tool = firstObject(node, "tool", "toolName").toString();
            if (!Boolean.FALSE.equals(node.get("required"))) configured.add(tool);
        }
        return configured;
    }

    private List<Map<String, Object>> authorizedWorkflowCatalog(PlannerValidationContext context) {
        var workflow = new ArrayList<Map<String, Object>>();
        for (var node : authoritativeWorkflowNodes(context.authoritativeWorkflowDag())) {
            String tool = firstObject(node, "tool", "toolName").toString();
            var dependencies = stringList(node.get("dependsOnTools"));
            if (context.availableTools().contains(tool) && context.availableTools().containsAll(dependencies)) {
                var details = new LinkedHashMap<>(catalogTool(tool));
                details.remove("templateId");
                details.put("tool", tool);
                details.put("dependsOnTools", dependencies);
                details.put("required", !Boolean.FALSE.equals(node.get("required")));
                workflow.add(Map.copyOf(details));
            }
        }
        return List.copyOf(workflow);
    }

    private boolean configuredTemplateCapability(String tool) {
        var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(tool);
        var publication = com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.publisher(metadata);
        return "template-capability.v1".equals(publication.get("schemaVersion"))
                && Boolean.TRUE.equals(publication.get("templateCapability"))
                && publication.get("reviewedTemplateRelease") instanceof String release && !release.isBlank()
            || com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(metadata).isPresent();
    }

    private Map<String, Object> catalogTool(String name) {
        var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(name);
        var descriptor = new LinkedHashMap<String, Object>();
        var role = workflowRole(name);
        descriptor.put("templateId", name);
        descriptor.put("role", role.name());
        descriptor.put("description", metadata == null ? "" : Objects.toString(metadata.getDescription(), ""));
        var publisher = TemplateWorkflowMetadata.publisher(metadata);
        var protocolFamily = ToolWorkflowContract.declaredProtocolFamily(metadata);
        protocolFamily.ifPresent(family -> descriptor.put("protocolFamily", family));
        for (String field : List.of("templateDiscoveryTool", "parentToolName")) {
            if (publisher.get(field) instanceof String reference && !reference.isBlank()) descriptor.put(field, reference);
        }
        if (Boolean.TRUE.equals(publisher.get("authorizedAssetCatalog"))) descriptor.put("authorizedAssetCatalog", true);
        var assetType = TemplateWorkflowMetadata.assetType(metadata);
        if (assetType != null) descriptor.put("assetType", assetType);
        if (role == ToolWorkflowRole.TEMPLATE_EXECUTION) {
            templateWorkflowPlugins.resolve(new TemplateWorkflowTool(name, role, protocolFamily.orElse(null), assetType))
                .ifPresent(plugin -> {
                    descriptor.put("workflowPlugin", plugin.id());
                    descriptor.put("assetDiscoveryRequired", plugin.requiresAssetDiscovery());
                });
        }
        var purpose = publishedToolPurpose(metadata);
        if (purpose != null) descriptor.put(ToolDataType.METADATA_KEY, purpose);
        return Map.copyOf(descriptor);
    }

    private String publishedToolPurpose(ToolMetadata metadata) {
        return ClineSearchInput.directRetrieval(metadata)
            ? ToolDataType.DOCUMENT_SEARCH.name() : ToolDataType.declared(metadata);
    }

    private Map<String, Object> catalogParameterDescriptor(String tool) {
        var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(tool);
        if (metadata == null || metadata.getMetadata() == null || ClineSearchInput.directRetrieval(metadata)) {
            return Map.of();
        }
        var schema = objectMapper.valueToTree(metadata.getMetadata().get("inputSchema"));
        if (!(schema instanceof com.fasterxml.jackson.databind.node.ObjectNode object)
                || !(object.path("properties") instanceof com.fasterxml.jackson.databind.node.ObjectNode properties)) return Map.of();
        var reserved = Set.of(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE, "tenantId", "userId", "agentId");
        properties.remove(reserved);
        if (properties.isEmpty()) return Map.of();
        if (object.path("required") instanceof com.fasterxml.jackson.databind.node.ArrayNode required) {
            for (int i = required.size() - 1; i >= 0; i--) if (reserved.contains(required.get(i).asText())) required.remove(i);
        }
        var descriptor = new LinkedHashMap<>(catalogTool(tool));
        descriptor.put("parameterSchema", objectMapper.convertValue(object, Map.class));
        return descriptor;
    }

    private Map<String, Map<String, Object>> bindCatalogParameters(String query, List<Map<String, Object>> descriptors,
            List<Map<String, Object>> proposals) {
        var descriptorsById = new LinkedHashMap<String, Map<String, Object>>();
        descriptors.forEach(entry -> descriptorsById.put((String) entry.get("templateId"), entry));
        var seen = new LinkedHashSet<String>();
        var values = new LinkedHashMap<String, Map<String, Object>>();
        var bridge = new com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge();
        for (var proposal : proposals) {
            String id = Objects.toString(proposal.get("template_id"), "");
            var descriptor = descriptorsById.get(id);
            if (descriptor == null || !seen.add(id)) throw new IllegalArgumentException("Unauthorized or duplicate parameter proposal");
            try {
                var bound = bridge.prepare(new com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge.BridgeRequest(
                    id, null, id, descriptor, Map.of(), proposal, true, false,
                    new com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge.EvidenceContext(query, Map.of())));
                values.put(id, bound.parameters());
            } catch (com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge.TemplateBridgeException invalid) {
                log.info("Catalog parameter binding remains unresolved: tool={} reason={}", id, invalid.code());
            }
        }
        return values;
    }

    AgentDecision assembleInterpretation(com.fasterxml.jackson.databind.JsonNode interpretation,
            PlannerValidationContext context, List<String> selected) {
        return assembleInterpretation(interpretation, context, selected, Map.of(), assetKeywords(interpretation, context.query()));
    }

    private Set<String> catalogExecutionTools(PlannerValidationContext context, List<String> selected) {
        var tools = new LinkedHashSet<>(configuredCatalogTools(context));
        tools.addAll(selected);
        var workflow = authoritativeWorkflowNodes(context.authoritativeWorkflowDag());
        int previousSize;
        do {
            previousSize = tools.size();
            for (var node : workflow) {
                if (tools.contains(firstObject(node, "tool", "toolName").toString())) {
                    tools.addAll(stringList(node.get("dependsOnTools")));
                }
            }
        } while (tools.size() != previousSize);
        if (!context.availableTools().containsAll(tools)) throw new IllegalArgumentException("Unauthorized workflow tool");
        return tools;
    }

    private AgentDecision assembleInterpretation(com.fasterxml.jackson.databind.JsonNode interpretation,
            PlannerValidationContext context, List<String> selected, Map<String, Map<String, Object>> parameters,
            List<String> keywords) {
        var tools = catalogExecutionTools(context, selected);
        String scope = interpretation.path("data_scope").asText("");
        boolean metadataOnly = "TEMPLATE_INFO".equals(scope);
        boolean needsData = "EXTERNAL".equals(scope) || !interpretation.path("required_data").isEmpty();
        if (metadataOnly && (tools.isEmpty() || tools.stream().anyMatch(name ->
                workflowRole(name) != ToolWorkflowRole.TEMPLATE_DISCOVERY && workflowRole(name) != ToolWorkflowRole.ASSET_DISCOVERY)))
            return invalidPlannerDecision(null, "TEMPLATE_INFO_SCOPE_CONFLICT",
                "Template inspection permits discovery only.", context);
        if (needsData && tools.size() == 1 && toolRegistry != null
                && workflowRole(tools.iterator().next()) == ToolWorkflowRole.TEMPLATE_DISCOVERY
                && com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(
                    toolRegistry.getToolMetadata(tools.iterator().next())).isPresent()) {
            var compiled = new PublishedDataAcquisitionPlanner(toolRegistry)
                .compile(context.query(), context.availableTools(), List.copyOf(tools));
            if (compiled == null)
                return invalidPlannerDecision(null, "NO_AUTHORIZED_DATA_PATH",
                    "业务取数缺少唯一可用且已授权的模板执行器。", context);
            // Pass the compiler's typed graph through the same budget, approval, optimization and validation pipeline.
            var projection = objectMapper.convertValue(compiled,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {});
            var validated = validateAssembledPlan(projection, context, false, true, keywords, true, Set.of(),
                interpretation.has("asset_keywords") && !interpretation.has("required_data"), false, compiled);
            if (plannerPlanInvalid(validated)) return validated;
            if (!validated.interpretationPlan().plan().bindings().containsAll(compiled.plan().bindings()))
                return invalidPlannerDecision(null, "NO_AUTHORIZED_DATA_PATH", "模板与执行器之间的参数绑定未保留。", context);
            return requireAcquisition(validated, context);
        }
        // Compose only selected fixed publications. Other catalog entries remain optional.
        var inherited = new LinkedHashMap<String, InterpretationPlan.Step>();
        var sources = new LinkedHashMap<String,String>();
        var templateBindings = new LinkedHashMap<String,InterpretationPlan.Binding>();
        var inheritedDependencies = new LinkedHashMap<String,String>();
        if (needsData && !metadataOnly && toolRegistry != null) {
            var compiler = new PublishedDataAcquisitionPlanner(toolRegistry);
            var executors = tools.stream().filter(name -> workflowRole(name) == ToolWorkflowRole.TEMPLATE_EXECUTION).toList();
            for (String tool : List.copyOf(tools)) {
                if (workflowRole(tool) != ToolWorkflowRole.TEMPLATE_DISCOVERY
                        || TemplateWorkflowMetadata.fixedScope(toolRegistry.getToolMetadata(tool)).isEmpty()) continue;
                var explicit = executors.stream().filter(name -> compiler.accepts(tool,name)).toList();
                var chain = compiler.compile(context.query(), context.availableTools(),
                    explicit.isEmpty() ? List.of(tool) : List.of(tool,explicit.get(0)));
                if (chain == null || explicit.size() > 1)
                    return invalidPlannerDecision(null,"NO_AUTHORIZED_DATA_PATH","模板缺少唯一的同服务授权执行路径。",context);
                var route = chain.steps().stream().filter(InterpretationPlan.Step::mcpToolAction).toList();
                String target = route.get(route.size()-1).toolName();
                templateBindings.put(target, chain.plan().bindings().get(0));
                if (sources.putIfAbsent(target,tool) != null)
                    return invalidPlannerDecision(null,"NO_AUTHORIZED_DATA_PATH","多个模板来源共享执行器，无法唯一确定参数来源。",context);
                if (!explicit.isEmpty()) {
                    // A declared executor still needs a template identity when no dependency was specified.
                    inheritedDependencies.put(target, tool);
                    continue;
                }
                for (var step : route) {
                    inherited.put(step.toolName(),step);
                    tools.add(step.toolName());
                    for (int predecessor : step.dependsOn()) {
                        var upstream = route.stream().filter(candidate -> candidate.id() == predecessor).findFirst().orElseThrow();
                        inheritedDependencies.put(step.toolName(),upstream.toolName());
                    }
                }
            }
        }
        if (tools.isEmpty() && needsData) {
            return invalidPlannerDecision(null, "NO_MATCHING_AUTHORIZED_CAPABILITY",
                "No authorized Catalog capability matched the required data.", context);
        }
        boolean hasWorkflow = !authoritativeWorkflowNodes(context.authoritativeWorkflowDag()).isEmpty();
        boolean lean = interpretation.has("asset_keywords") && !interpretation.has("required_data");
        var steps = new ArrayList<Map<String, Object>>();
        var evidence = new ArrayList<Integer>();
        var stepIds = new LinkedHashMap<String,Integer>();
        for (String tool : tools) stepIds.put(tool, stepIds.size() + 1);
        Integer previousRequired = null;
        for (String tool : tools) {
            int id = steps.size() + 1;
            var role = workflowRole(tool);
            var arguments = new LinkedHashMap<>(parameters.getOrDefault(tool, Map.of()));
            if ((role == ToolWorkflowRole.ASSET_DISCOVERY && !lean) || role == ToolWorkflowRole.TEMPLATE_DISCOVERY) {
                arguments.put("query", context.query());
            }
            var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(tool);
            if (role == ToolWorkflowRole.DIRECT && ClineSearchInput.directRetrieval(metadata)
                    && ClineSearchInput.declaresQuery(metadata) && context.query() != null && !context.query().isBlank()) {
                arguments.putIfAbsent("query", context.query());
            }
            if (metadata != null && metadata.getMetadata() != null
                    && metadata.getMetadata().get("mcpToolMeta") instanceof Map<?, ?> publication
                    && Boolean.TRUE.equals(publication.get("templateCapability"))
                    && "template-capability.v1".equals(publication.get("schemaVersion"))
                    && publication.get("reviewedTemplateRelease") instanceof String release && !release.isBlank()) {
                arguments.put(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE, release);
            }
            var compiledStep = inherited.get(tool);
            if (compiledStep != null) {
                arguments.remove("query");
                arguments.putAll(compiledStep.input());
            }
            boolean required = context.mandatoryTools().contains(tool);
            List<Integer> predecessors = !hasWorkflow && required && previousRequired != null
                ? List.of(previousRequired) : List.of();
            if (inheritedDependencies.containsKey(tool)) {
                var dependencies = new LinkedHashSet<>(predecessors);
                dependencies.add(stepIds.get(inheritedDependencies.get(tool)));
                predecessors = List.copyOf(dependencies);
            }
            steps.add(Map.of("id", id, "action_type", "mcp_tool", "tool_name", tool,
                "input", arguments, "depends_on", predecessors));
            evidence.add(id);
            if (required) previousRequired = id;
        }
        String intent = interpretation.path("user_intent").textValue();
        String objective = firstNonBlank(InterpretationPlanEnhancementPort.analysisRequirement(
            interpretation.path("analysis_requirement")), intent);
        steps.add(Map.of("id", steps.size() + 1, "action_type", "final_answer", "tool_name", "",
            "input", Map.of("answer", objective), "depends_on", evidence));
        var data = stringList(objectMapper.convertValue(interpretation.path("required_data"), Object.class));
        var payload = Map.<String, Object>of("version", "1.0", "intent", Map.of("type", tools.isEmpty() ? "reasoning" : "mixed", "goal", intent),
            "context", Map.of("key_facts", List.of(), "constraints", data), "plan", Map.of("steps", steps),
            "review", Map.of("self_check", Map.of("tool_sufficiency", tools.isEmpty(), "missing_steps", List.of())));
        var optionalCatalogTools = new LinkedHashSet<>(selected);
        optionalCatalogTools.removeAll(catalogExecutionTools(context, List.of()));
        if (metadataOnly) optionalCatalogTools.clear();
        var assembled = parseInterpretationPlanDecision(payload, context, false, true, keywords, true, optionalCatalogTools, lean);
        if (plannerPlanInvalid(assembled)) return assembled;
        if (!sources.isEmpty()) {
            var graph = assembled.interpretationPlan().plan();
            var ids = graph.steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
                .collect(java.util.stream.Collectors.toMap(InterpretationPlan.Step::id, InterpretationPlan.Step::toolName));
            for (var route : sources.entrySet()) {
                var expected = templateBindings.get(route.getKey());
                var links = graph.bindings().stream().filter(b -> route.getKey().equals(ids.get(b.to())))
                    .filter(b -> expected.inputField().equals(b.inputField())).toList();
                if (links.size() != 1 || !Boolean.TRUE.equals(links.get(0).required())
                        || !expected.outputPath().equals(links.get(0).outputPath())
                        || !route.getValue().equals(ids.get(links.get(0).from())))
                    return invalidPlannerDecision(null,"NO_AUTHORIZED_DATA_PATH","模板执行参数来源缺失或存在歧义。",context);
            }
        }
        if (metadataOnly && assembled.interpretationPlan().steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
                .anyMatch(step -> workflowRole(step.toolName()) != ToolWorkflowRole.TEMPLATE_DISCOVERY
                    && workflowRole(step.toolName()) != ToolWorkflowRole.ASSET_DISCOVERY))
            return invalidPlannerDecision(null, "TEMPLATE_INFO_SCOPE_CONFLICT", "仅查询模板信息时不能执行业务接口。", context);
        if (metadataOnly) {
            var audit = new LinkedHashMap<>(assembled.executionPlan());
            audit.put("plannerEnhancementTemplateInfoOnly",true);
            return planWithAudit(assembled,audit);
        }
        if (needsData && tools.stream().anyMatch(name -> workflowRole(name) == ToolWorkflowRole.TEMPLATE_DISCOVERY)
                && (tools.stream().noneMatch(name -> workflowRole(name) == ToolWorkflowRole.DIRECT)
                    || tools.stream().anyMatch(name -> workflowRole(name) == ToolWorkflowRole.TEMPLATE_EXECUTION)))
            return requireAcquisition(assembled, context);
        return assembled;
    }

    private AgentDecision requireAcquisition(AgentDecision decision, PlannerValidationContext context) {
        var plan = decision.interpretationPlan();
        var executors = plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
            .filter(step -> workflowRole(step.toolName()) == ToolWorkflowRole.TEMPLATE_EXECUTION)
            .map(InterpretationPlan.Step::toolName).distinct().toList();
        if (executors.isEmpty() || !context.availableTools().containsAll(executors))
            return invalidPlannerDecision(null, "NO_AUTHORIZED_DATA_PATH",
                "业务计划只有发现步骤，未找到授权的取数路径。", context);
        var audit = new LinkedHashMap<>(decision.executionPlan());
        audit.put("plannerEnhancementRequiredExecutors", executors);
        return planWithAudit(decision, audit);
    }

    InterpretationPlan pruneUnusedCatalogDiscovery(InterpretationPlan plan, Set<String> optionalCatalogTools) {
        var graph = plan.plan();
        if (graph == null || optionalCatalogTools.isEmpty() || graph.stability() != null
                || graph.diagnosticProfile() != null
                || Stream.ofNullable(graph.conditionalEdges()).flatMap(List::stream).findAny().isPresent()
                || Stream.ofNullable(graph.branchGroups()).flatMap(List::stream).findAny().isPresent()
                || graph.steps().stream().noneMatch(step -> step.mcpToolAction()
                    && workflowRole(step.toolName()) == ToolWorkflowRole.TEMPLATE_EXECUTION)) return plan;

        var referenced = new HashSet<Integer>();
        graph.steps().stream().filter(step -> !step.finalAnswerAction())
            .flatMap(step -> Stream.ofNullable(step.dependsOn()).flatMap(List::stream)).forEach(referenced::add);
        Stream.ofNullable(graph.bindings()).flatMap(List::stream)
            .forEach(link -> { referenced.add(link.from()); referenced.add(link.to()); });
        Stream.ofNullable(graph.edgeContracts()).flatMap(List::stream)
            .forEach(link -> { referenced.add(link.from()); referenced.add(link.to()); });
        Stream.ofNullable(graph.dependencyContracts()).flatMap(List::stream)
            .forEach(link -> { referenced.add(link.from()); referenced.add(link.to()); });
        var skipped = new HashSet<Integer>();
        for (var step : graph.steps()) {
            if (step.mcpToolAction() && optionalCatalogTools.contains(step.toolName()) && !referenced.contains(step.id())
                    && workflowRole(step.toolName()) == ToolWorkflowRole.TEMPLATE_DISCOVERY) {
                skipped.add(step.id());
            }
        }
        if (skipped.isEmpty()) return plan;
        var steps = graph.steps().stream().filter(step -> !skipped.contains(step.id())).map(step ->
            step.finalAnswerAction() ? new InterpretationPlan.Step(step.id(), step.actionType(), step.toolName(),
                step.input(), Stream.ofNullable(step.dependsOn()).flatMap(List::stream)
                    .filter(id -> !skipped.contains(id)).toList(),
                step.outputContract(), step.validation()) : step).toList();
        return new InterpretationPlan(plan.version(), plan.intent(), plan.context(),
            new InterpretationPlan.Plan(steps, graph.edgeContracts(), graph.dependencyContracts(), graph.bindings(),
                graph.stability(), graph.diagnosticProfile(), graph.conditionalEdges(), graph.branchGroups()),
            plan.executionPolicy(), plan.review());
    }

    private AgentDecision withEnhancementAudit(AgentDecision decision, String status,
                                               InterpretationPlanEnhancementPort.Result result, long elapsedMs) {
        var metadata = new LinkedHashMap<>(decision.executionPlan());
        metadata.put("plannerGenerationMode", "CLINE_NATIVE");
        metadata.put("plannerEnhancementStatus", status);
        metadata.put("plannerEnhancementDurationMs", elapsedMs);
        if (result != null) {
            metadata.put("plannerEnhancementModelCalls", result.modelCalls());
            if (result.modelTokens() >= 0) metadata.put("plannerEnhancementModelTokens", result.modelTokens());
        }
        if (result != null && result.taskId() != null) metadata.put("plannerEnhancementTaskId", result.taskId());
        if (result != null && result.sha256() != null) metadata.put("plannerEnhancementSha256", result.sha256());
        if (result != null && result.retainsExecutionSession() && "PLAN_ACCEPTED".equals(status)
                && !metadata.containsKey("plannerEnhancementInterpretationFailure")) {
            metadata.put("plannerEnhancementExecutionOwner", "CLINE");
            metadata.put("plannerEnhancementNativeStage", result.status());
        }
        return planWithAudit(decision, metadata);
    }

    private AgentDecision planWithAudit(AgentDecision decision, Map<String, Object> metadata) {
        return new AgentDecision(decision.action(), decision.toolName(), decision.arguments(), decision.answer(),
            decision.reason(), metadata, decision.sufficient(), decision.interpretationPlan());
    }

    PlannerValidationContext validationContext(String query, List<String> availableTools,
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

    PlannerExecutionResult plannerExecutionResult(AgentDecision decision,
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

    AgentDecision parseDecision(String raw, PlannerValidationContext validationContext) {
        return parseDecision(raw, validationContext, false);
    }

    private AgentDecision parseDecision(String raw, PlannerValidationContext validationContext, boolean clineOwnsExecution) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            PlannerEnvelopeDto envelope = envelopeParser.parse(raw);
            Map<String, Object> payload = objectMapper.convertValue(envelope.planningPayload(), Map.class);
            boolean dataRequests = payload.containsKey("tool_calls");
            List<String> assetKeywords = dataRequests
                ? assetKeywords(envelope.planningPayload(), validationContext.query()) : List.of();
            if (dataRequests) payload = compileExplanation(envelope.planningPayload(), validationContext);
            AgentDecision interpretationPlanDecision = parseInterpretationPlanDecision(
                payload, validationContext, clineOwnsExecution, dataRequests, assetKeywords);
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

    private Map<String, Object> compileExplanation(com.fasterxml.jackson.databind.JsonNode input,
            PlannerValidationContext context) {
        var calls = input.path("tool_calls");
        if (!calls.isArray()) throw new IllegalArgumentException("Invalid data request list");
        var requiredData = new ArrayList<String>();
        if (input.path("required_data").isArray()) {
            input.path("required_data").forEach(field -> {
                if (field.isTextual() && !field.textValue().isBlank()) requiredData.add(field.textValue());
            });
        }
        String intent = firstNonBlank(input.path("user_intent").textValue(),
            firstNonBlank(context.query(), "Answer the user's request."));
        String objective = firstNonBlank(
            InterpretationPlanEnhancementPort.analysisRequirement(input.path("analysis_requirement")), intent);

        var steps = new ArrayList<Map<String, Object>>();
        var evidenceSteps = new ArrayList<Integer>();
        for (var call : calls) {
            String tool = call.path("template_id").asText();
            if (!call.isObject() || !call.path("template_id").isTextual()
                    || !context.availableTools().contains(tool) || !call.path("parameters").isObject())
                throw new IllegalArgumentException("Invalid authorized tool call");
            int step = steps.size() + 1;
            var predecessors = List.copyOf(evidenceSteps);
            steps.add(Map.of("id", step, "action_type", "mcp_tool", "tool_name", tool,
                "input", objectMapper.convertValue(call.path("parameters"), Map.class), "depends_on", predecessors));
            evidenceSteps.add(step);
        }
        steps.add(Map.of("id", steps.size() + 1, "action_type", "final_answer", "tool_name", "",
            "input", Map.of("answer", objective), "depends_on", evidenceSteps));
        return Map.of("version", "1.0", "intent", Map.of("type", calls.isEmpty() ? "reasoning" : "mixed", "goal", intent),
            "context", Map.of("key_facts", List.of(), "constraints", requiredData.isEmpty() ? List.of()
                : List.of("Requested data fields: " + requiredData)),
            "plan", Map.of("steps", steps), "review", Map.of(
                "self_check", Map.of("tool_sufficiency", calls.isEmpty(), "missing_steps", List.of())));
    }

    private List<String> assetKeywords(com.fasterxml.jackson.databind.JsonNode explanation, String query) {
        var terms = explanation.path("asset_keywords");
        if (!terms.isArray() || query == null) return List.of();
        String original = query.toLowerCase(Locale.ROOT);
        var keywords = new LinkedHashSet<String>();
        boolean lean = !explanation.has("required_data");
        for (var term : terms) {
            if (!term.isTextual()) continue;
            String text = term.textValue().strip();
            var normalized = text.toLowerCase(Locale.ROOT);
            if (!text.isEmpty() && text.length() <= 128 && original.contains(normalized)
                    && (!lean || !text.matches("\\p{Nd}+"))) {
                keywords.add(lean ? preserveNamedInstance(query, text) : text);
                if (keywords.size() == 8) break;
            }
        }
        return List.copyOf(keywords);
    }

    private static String preserveNamedInstance(String question, String keyword) {
        var matches = Pattern.compile(Pattern.quote(keyword)
            + "[\\p{L}\\p{N}.-]*_\\p{Nd}+(?![\\p{L}\\p{N}_])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(question);
        String instance = null;
        while (matches.find()) {
            String value = matches.group();
            if (value.length() > 128) continue;
            if (instance != null && !instance.equalsIgnoreCase(value)) return keyword;
            instance = value;
        }
        return instance == null ? keyword : instance;
    }

    private InterpretationPlan bindAssetSearchKeywords(InterpretationPlan plan, List<String> keywords, String inheritedQuestion) {
        var navigator = new com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator();
        var steps = plan.steps().stream().map(step -> {
            if (step == null || !step.mcpToolAction()
                || navigator.discoveryRole(step.input(), workflowRole(step.toolName())) != ToolWorkflowRole.ASSET_DISCOVERY)
                return step;
            var input = new LinkedHashMap<>(step.input());
            var filters = input.get("filters") instanceof Map<?, ?> scope
                ? asStringObjectMap(scope) : new LinkedHashMap<String, Object>();
            if (!stringList(filters.get("queryTerms")).isEmpty() || !stringList(input.get("queryTerms")).isEmpty())
                return step;
            if (keywords.isEmpty()) {
                if (inheritedQuestion == null || !input.remove("query", inheritedQuestion)) return step;
            } else {
                var metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(step.toolName());
                filters.put("queryTerms", keywords.stream().limit(ClineSearchInput.maximumTerms(metadata)).toList());
                input.put("filters", filters);
                input.put("query", keywords.get(0));
            }
            return new InterpretationPlan.Step(step.id(), step.actionType(), step.toolName(), input,
                step.dependsOn(), step.outputContract(), step.validation());
        }).toList();
        var original = plan.plan();
        var bound = new InterpretationPlan.Plan(steps, original.edgeContracts(), original.dependencyContracts(),
            original.bindings(), original.stability(), original.diagnosticProfile(), original.conditionalEdges(),
            original.branchGroups());
        return new InterpretationPlan(plan.version(), plan.intent(), plan.context(), bound, plan.executionPolicy(), plan.review());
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

    AgentDecision parseInterpretationPlanDecision(Map<String, Object> payload,
                                                         PlannerValidationContext validationContext) {
        return parseInterpretationPlanDecision(payload, validationContext, false, false, List.of());
    }

    private AgentDecision parseInterpretationPlanDecision(Map<String, Object> payload,
            PlannerValidationContext validationContext, boolean clineOwnsExecution, boolean dataRequests,
            List<String> assetKeywords) {
        return parseInterpretationPlanDecision(payload, validationContext, clineOwnsExecution, dataRequests,
            assetKeywords, false, Set.of(), false);
    }

    private AgentDecision parseInterpretationPlanDecision(Map<String, Object> payload,
            PlannerValidationContext validationContext, boolean clineOwnsExecution, boolean dataRequests,
            List<String> assetKeywords, boolean runtimeAssembly, Set<String> optionalCatalogTools, boolean lean) {
        if (payload == null || !payload.containsKey("plan") || !payload.containsKey("intent")) {
            return null;
        }
        var normalizedPayload = payloadNormalizer.normalize(payload);
        boolean normalized = !normalizedPayload.equals(payload);
        payload = normalizedPayload;
        InterpretationPlan interpretationPlan = objectMapper.convertValue(payload, InterpretationPlan.class);
        return validateAssembledPlan(payload, validationContext, clineOwnsExecution, dataRequests, assetKeywords,
            runtimeAssembly, optionalCatalogTools, lean, normalized, interpretationPlan);
    }

    private AgentDecision validateAssembledPlan(Map<String,Object> payload, PlannerValidationContext validationContext,
            boolean clineOwnsExecution, boolean dataRequests, List<String> assetKeywords, boolean runtimeAssembly,
            Set<String> optionalCatalogTools, boolean lean, boolean normalized, InterpretationPlan interpretationPlan) {
        AgentPlanBudgetPolicy.ApplyResult budgetResult = AgentPlanBudgetPolicy.apply(
            interpretationPlan,
            validationContext == null ? null : validationContext.budgetCaps()
        );
        interpretationPlan = budgetResult.plan();
        interpretationPlan = AgentWorkflowApprovalPolicy.apply(
            interpretationPlan,
            validationContext == null ? null : validationContext.agentWorkflow());
        InterpretationPlan sourcePlan = interpretationPlan;
        var authoritativeDag = dataRequests && !runtimeAssembly || validationContext == null ? null
            : validationContext.authoritativeWorkflowDag();
        InterpretationPlanOptimizer planOptimizer = clineOwnsExecution ? null
            : new InterpretationPlanOptimizer(toolRegistry, templateWorkflowPlugins);
        InterpretationPlanOptimizer.OptimizationResult optimization = planOptimizer == null
            ? new InterpretationPlanOptimizer.OptimizationResult(sourcePlan, List.of())
            : planOptimizer.optimize(
                interpretationPlan, authoritativeDag
            );
        if (planOptimizer != null && optimization.plan() != null) {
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
        int beforeCatalogPruning = interpretationPlan.steps().size();
        interpretationPlan = pruneUnusedCatalogDiscovery(interpretationPlan, optionalCatalogTools);
        int prunedDiscoveryCount = beforeCatalogPruning - interpretationPlan.steps().size();
        if (lean || !assetKeywords.isEmpty())
            interpretationPlan = bindAssetSearchKeywords(interpretationPlan, assetKeywords, lean ? validationContext.query() : null);
        DagRepairResult dagRepair = DagRepairResult.derive(
            sourcePlan,
            interpretationPlan,
            optimization.appliedPasses(),
            optimization.repairResult().stepIdMappings(),
            optimization.repairResult().passFailures());
        LinkedHashSet<String> validationTools = new LinkedHashSet<>(
            validationContext == null ? List.of() : normalizeList(validationContext.availableTools()));
        if (planOptimizer != null) validationTools.addAll(planOptimizer.runtimeCompanionTools(interpretationPlan));
        InterpretationPlanValidator.ValidationResult validation = clineOwnsExecution
            ? interpretationPlanValidator.validateClinePlan(interpretationPlan, toolRegistry, validationTools, authoritativeDag)
            : interpretationPlanValidator.validate(interpretationPlan, toolRegistry, validationTools, authoritativeDag, null);
        List<String> runtimeIssues = validateRuntimePlanRules(interpretationPlan, validationContext, dataRequests);
        Map<String, Object> validationMetadata = new LinkedHashMap<>(validationMetadata(validation, runtimeIssues));
        if (prunedDiscoveryCount > 0) validationMetadata.put("unusedCatalogDiscoveryCount", prunedDiscoveryCount);
        if (dataRequests) {
            validationMetadata.put(runtimeAssembly ? "runtimeAssembledWorkflow" : "lightweightDataRequests", true);
            if (!runtimeAssembly || !assetKeywords.isEmpty())
                validationMetadata.put("plannerEnhancementAssetSearchKeywords", assetKeywords);
            validationMetadata.put("plannerEnhancementPlannedMcpCalls",
                interpretationPlan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction).count());
            validationMetadata.put("plannerEnhancementUserIntent", interpretationPlan.intent().goal());
        }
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

    private List<String> validateRuntimePlanRules(InterpretationPlan plan, PlannerValidationContext context,
                                                  boolean dataRequests) {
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
                mandatoryStepId = toolStepIds.entrySet().stream()
                    .filter(entry -> toolNames.satisfiesCapability(entry.getKey(), mandatoryTool))
                    .map(entry -> entry.getValue().get(0))
                    .findFirst().orElse(null);
            }
            if (mandatoryStepId == null) {
                issues.add("Mandatory tool is missing from InterpretationPlan: " + mandatoryTool);
                continue;
            }
            if (!authoritativeDagConfigured && previousMandatoryStepId != null
                && !mandatoryStepId.equals(previousMandatoryStepId)) {
                if (mandatoryStepId < previousMandatoryStepId) {
                    issues.add("Mandatory tools must appear in configured order: " + mandatoryTool);
                }
                if (!dependsOnStep(mandatoryStepId, previousMandatoryStepId, stepsById, new LinkedHashSet<>())) {
                    issues.add("Mandatory tool must depend on previous configured workflow step: " + mandatoryTool);
                }
            }
            if (finalStep == null || !dependsOnStep(finalStep.id(), mandatoryStepId, stepsById, new LinkedHashSet<>())) {
                issues.add("final_answer must depend on mandatory tool before answering: " + mandatoryTool);
            }
            previousMandatoryStepId = mandatoryStepId;
        }
        // Authoritative capability coverage and edges have one owner: InterpretationPlanValidator.
        if (!dataRequests) validateOptionalToolDecisions(plan, context, stepsById, toolStepIds, finalStep, issues);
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

    boolean plannerPlanInvalid(AgentDecision decision) {
        return decision == null || decision.interpretationPlan() == null
            || !Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanValid"));
    }

    String plannerFailureClass(AgentDecision decision) {
        Object schema = decision.executionPlan().get("interpretationPlanIssues");
        if (schema instanceof List<?> issues && issues.stream().anyMatch(issue ->
            issue instanceof Map<?, ?> details && "ERROR".equalsIgnoreCase(String.valueOf(details.get("severity")))
                && (String.valueOf(details.get("message")).contains("is not registered or available")
                    || String.valueOf(details.get("message")).contains("is denied by execution_policy")))) {
            return "R5";
        }
        return Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanSchemaValid")) ? "R2" : "R1";
    }

    AgentDecision invalidPlannerDecision(String raw,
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

    boolean toolAvailable(String toolName, PlannerValidationContext validationContext) {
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

    String stringValue(Object value) {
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
