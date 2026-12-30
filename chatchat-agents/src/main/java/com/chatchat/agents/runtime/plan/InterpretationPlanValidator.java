package com.chatchat.agents.runtime.plan;

import com.chatchat.agents.runtime.batch.ToolCallBatchSchema;
import com.chatchat.agents.orchestration.retrieval.McpArgumentBindingFieldPolicy;
import com.chatchat.agents.orchestration.retrieval.McpBindingPolicyRegistry;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowPlugin;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowPluginRegistry;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowTool;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolParameter;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Runtime validator for planner-produced InterpretationPlan JSON.
 */
public class InterpretationPlanValidator {

    private static final RuntimeSemanticPolicy FALLBACK_SEMANTIC_POLICY =
        java.util.ServiceLoader.load(RuntimeSemanticPolicySource.class).findFirst()
            .map(RuntimeSemanticPolicySource::snapshot).orElse(RuntimeSemanticPolicy.empty());

    private final TemplateWorkflowPluginRegistry templateWorkflowPlugins;
    private final McpBindingPolicyRegistry bindingPolicies = new McpBindingPolicyRegistry();

    public InterpretationPlanValidator() {
        this(TemplateWorkflowPluginRegistry.load());
    }

    public InterpretationPlanValidator(TemplateWorkflowPluginRegistry templateWorkflowPlugins) {
        this.templateWorkflowPlugins = templateWorkflowPlugins == null
            ? TemplateWorkflowPluginRegistry.load() : templateWorkflowPlugins;
    }

    /** Analysis outlines use the existing plan value type, but never grant or execute tool authority. */
    public ValidationResult validateAnalysisPlan(InterpretationPlan plan) {
        ValidationState state = new ValidationState();
        if (plan == null) { state.error("plan", "InterpretationPlan is required"); return state.result(List.of()); }
        if (blank(plan.version())) state.error("version", "Plan version is required");
        if (plan.intent() == null || blank(plan.intent().type()) || blank(plan.intent().goal()))
            state.error("intent", "Intent type and goal are required");
        if (plan.context() == null) state.error("context", "Known facts, unknowns and constraints belong in context");
        if (plan.steps().isEmpty()) state.error("plan.steps", "At least one step is required");
        if (plan.executionPolicy() != null) state.error("execution_policy", "Analysis updates cannot amend execution policy");
        if (plan.plan() != null && (plan.plan().diagnosticProfile() != null
            || java.util.stream.Stream.of(plan.plan().bindings(), plan.plan().edgeContracts(),
                plan.plan().dependencyContracts(), plan.plan().conditionalEdges(), plan.plan().branchGroups())
                .anyMatch(items -> items != null && !items.isEmpty())))
            state.error("plan", "Analysis outlines cannot redefine acquisition bindings or execution control contracts");
        Map<Integer, InterpretationPlan.Step> steps = new LinkedHashMap<>();
        for (InterpretationPlan.Step step : plan.steps()) {
            if (step == null || step.id() == null || step.id() < 1) { state.error("plan.steps.id", "Positive step id required"); continue; }
            if (steps.putIfAbsent(step.id(), step) != null) state.error("plan.steps.id", "Duplicate step id");
            if (step.actionType() == null || !ACTION_TYPES.contains(step.actionType()) || step.mcpToolAction())
                state.error("plan.steps.action_type", "Use analysis actions only; external workflow tools are unavailable");
        }
        for (InterpretationPlan.Step step : steps.values()) for (Integer dependency : step.dependsOn() == null ? List.<Integer>of() : step.dependsOn())
            if (dependency == null || !steps.containsKey(dependency)) state.error("plan.steps.depends_on", "Unknown dependency");
        var ordered = validateDag(steps, state);
        return state.result(ordered);
    }

    private static final String HIGH = "high";
    private static final Set<String> ACTION_TYPES = Set.of(
        "mcp_tool", "reasoning", "retrieval", "aggregation", "validation", "final_answer"
    );
    private static final Set<String> RUNTIME_OWNED_DISCOVERY_INPUT_KEYS = Set.of(
        "filters", "filtersschemaversion", "trace"
    );

    /**
     * Validates a plan against the current tool registry.
     *
     * @param plan the interpretation plan
     * @param toolRegistry the tool registry
     * @return validation result
     */
    public ValidationResult validate(InterpretationPlan plan, ToolRegistry toolRegistry) {
        return validate(plan, toolRegistry, Set.of());
    }

    /**
     * Validates a plan against the current tool registry and request-scoped allowed tools.
     *
     * @param plan the interpretation plan
     * @param toolRegistry the tool registry
     * @param availableTools request-scoped tools visible to the agent
     * @return validation result
     */
    public ValidationResult validate(InterpretationPlan plan, ToolRegistry toolRegistry, Set<String> availableTools) {
        return validate(plan, toolRegistry, availableTools, null, null);
    }

    public ValidationResult validate(InterpretationPlan plan,
                                     ToolRegistry toolRegistry,
                                     Set<String> availableTools,
                                     Object authoritativeWorkflowDag,
                                     String taskId) {
        return validate(plan, toolRegistry, availableTools, authoritativeWorkflowDag, taskId, true);
    }

    /** A native proposal describes dependencies. Concrete template binding occurs on the active native tool call. */
    public ValidationResult validateClinePlan(InterpretationPlan plan, ToolRegistry toolRegistry,
                                              Set<String> availableTools, Object authoritativeWorkflowDag) {
        return validate(plan, toolRegistry, availableTools, authoritativeWorkflowDag, null, false);
    }

    private ValidationResult validate(InterpretationPlan plan, ToolRegistry toolRegistry, Set<String> availableTools,
                                      Object authoritativeWorkflowDag, String taskId, boolean requireExecutableBinding) {
        ValidationState state = new ValidationState();
        if (plan == null) {
            state.error("plan", "InterpretationPlan is required");
            return state.result(List.of());
        }

        validateRequiredSections(plan, state);
        List<InterpretationPlan.Step> steps = plan.steps();
        if (steps.isEmpty()) {
            state.error("plan.steps", "At least one plan step is required");
            return state.result(List.of());
        }

        Map<Integer, InterpretationPlan.Step> stepsById = validateSteps(plan, toolRegistry, availableTools, state);
        validateFinalAnswer(steps, state);
        validateExecutionPolicy(plan, steps, toolRegistry, state);
        validateDiagnosticProfile(plan, stepsById, state);
        validateStability(plan, stepsById, toolRegistry, availableTools, state);
        validateDependencyContracts(plan, stepsById, state);
        validateConditionalRouting(plan, stepsById, state);
        validateEdgeContracts(plan, stepsById, state);
        validateBindings(plan, stepsById, toolRegistry, state);
        validateTemplateExecutionEvidenceChains(
            plan, stepsById, authoritativeWorkflowDag, toolRegistry, state, requireExecutableBinding);
        validateAuthoritativeWorkflowDag(
            stepsById, authoritativeWorkflowDag, taskId, toolRegistry, state);
        List<InterpretationPlan.Step> orderedSteps = validateDag(stepsById, state);
        return state.result(orderedSteps);
    }

    /** The task's user-defined workflow is the sole authority for MCP tool coverage and edges. */
    private void validateAuthoritativeWorkflowDag(
        Map<Integer, InterpretationPlan.Step> stepsById,
        Object rawDag,
        String taskId,
        ToolRegistry toolRegistry,
        ValidationState state
    ) {
        if (!(rawDag instanceof Collection<?> nodes) || nodes.isEmpty()) {
            return;
        }
        com.chatchat.common.mcp.capability.McpCapabilityHierarchy capabilityHierarchy =
            toolRegistry == null
                ? com.chatchat.common.mcp.capability.McpCapabilityHierarchy.empty()
                : new com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy(toolRegistry);
        Map<String, List<InterpretationPlan.Step>> planByTool = new LinkedHashMap<>();
        for (Object rawNode : nodes) {
            if (!(rawNode instanceof Map<?, ?> node)) {
                continue;
            }
            String tool = mapText(node, "tool", "toolName");
            if (blank(tool)) {
                state.error("authoritativeWorkflowDag", "Configured task workflow node must declare a tool.");
                continue;
            }
            List<InterpretationPlan.Step> matches = stepsById.values().stream()
                .filter(step -> semanticToolName(tool, toolRegistry)
                    .equals(semanticToolName(step.toolName(), toolRegistry)))
                .toList();
            if (matches.isEmpty()) {
                // An abstract configured node is a logical capability boundary, not a second
                // business query. Its unique concrete implementation satisfies that node while
                // retaining the child's narrower authorization scope.
                matches = stepsById.values().stream()
                    .filter(InterpretationPlan.Step::mcpToolAction)
                    .filter(step -> capabilityHierarchy.isImplementationOf(step.toolName(), tool))
                    .toList();
            }
            if (matches.isEmpty() && toolRegistry != null) {
                matches = stepsById.values().stream().filter(InterpretationPlan.Step::mcpToolAction)
                    .filter(step -> com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata
                        .suppliesBoundDiscovery(toolRegistry.getToolMetadata(step.toolName()),
                            toolRegistry.getToolMetadata(tool))).toList();
            }
            // A dependency on an omitted optional node is still checked in the edge pass below.
            if (matches.isEmpty() && Boolean.FALSE.equals(node.get("required"))) continue;
            if (matches.isEmpty()) {
                state.error("authoritativeWorkflowDag",
                    "Task " + workflowTaskLabel(taskId) + " requires at least one plan step for configured MCP tool "
                        + tool + "; found 0.");
                continue;
            }
            // A configured workflow node represents a required capability boundary, not a
            // singleton invocation. Retrieval planners may legitimately split one search
            // capability into several focused calls; rejecting that plan discards all of
            // the more precise queries and forces a low-quality broad fallback call.
            planByTool.put(semanticToolName(tool, toolRegistry), matches);
        }
        for (Object rawNode : nodes) {
            if (!(rawNode instanceof Map<?, ?> node)) {
                continue;
            }
            String tool = mapText(node, "tool", "toolName");
            List<InterpretationPlan.Step> targets = planByTool.get(semanticToolName(tool, toolRegistry));
            if (targets == null || targets.isEmpty()) {
                continue;
            }
            Object rawDependencies = node.get("dependsOnTools");
            if (!(rawDependencies instanceof Collection<?> dependencies)) {
                continue;
            }
            for (Object rawDependency : dependencies) {
                String dependencyTool = rawDependency == null ? null : String.valueOf(rawDependency).trim();
                List<InterpretationPlan.Step> sources = planByTool.get(
                    semanticToolName(dependencyTool, toolRegistry));
                if (sources == null || sources.isEmpty()) {
                    state.error("authoritativeWorkflowDag",
                        "Task " + workflowTaskLabel(taskId) + " configured dependency " + dependencyTool
                            + " is missing from the executable plan.");
                } else {
                    for (InterpretationPlan.Step target : targets) {
                        boolean dependencySatisfied = sources.stream().anyMatch(source ->
                            Objects.equals(target.id(), source.id())
                                || target.dependsOn() != null && target.dependsOn().contains(source.id()));
                        if (!dependencySatisfied) {
                            state.error("plan.steps[" + target.id() + "].depends_on",
                                "Task " + workflowTaskLabel(taskId) + " requires configured MCP edge "
                                    + dependencyTool + " -> " + tool + ".");
                        }
                    }
                }
            }
        }
    }

    private String mapText(Map<?, ?> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).trim();
            }
        }
        return null;
    }

    private String workflowTaskLabel(String taskId) {
        return taskId == null || taskId.isBlank() ? "<unknown>" : taskId;
    }

    private void validateRequiredSections(InterpretationPlan plan, ValidationState state) {
        if (blank(plan.version())) {
            state.error("version", "Plan version is required");
        }
        if (plan.intent() == null) {
            state.error("intent", "Intent is required");
        } else {
            if (blank(plan.intent().type())) {
                state.error("intent.type", "Intent type is required");
            }
            if (blank(plan.intent().goal())) {
                state.error("intent.goal", "Intent goal is required");
            }
        }
        if (plan.context() == null) {
            state.error("context", "Context is required");
        }
        if (plan.plan() == null) {
            state.error("plan", "Plan body is required");
        }
        if (plan.review() == null) {
            state.error("review", "Review is required");
        } else if (plan.review().selfCheck() == null) {
            state.error("review.self_check", "Review self_check is required");
        }
    }

    private Map<Integer, InterpretationPlan.Step> validateSteps(InterpretationPlan plan,
                                                                ToolRegistry toolRegistry,
                                                                Set<String> availableTools,
                                                                ValidationState state) {
        Map<Integer, InterpretationPlan.Step> stepsById = new LinkedHashMap<>();
        Set<Integer> duplicateIds = new LinkedHashSet<>();
        Set<String> denyTools = normalizedSet(plan.executionPolicy() == null ? null : plan.executionPolicy().denyTool());
        Set<String> allowTools = normalizedSet(plan.executionPolicy() == null ? null : plan.executionPolicy().allowTool());

        for (int index = 0; index < plan.steps().size(); index++) {
            InterpretationPlan.Step step = plan.steps().get(index);
            String path = "plan.steps[" + index + "]";
            if (step == null) {
                state.error(path, "Plan step cannot be null");
                continue;
            }
            if (step.id() == null) {
                state.error(path + ".id", "Step id is required");
            } else if (stepsById.containsKey(step.id())) {
                duplicateIds.add(step.id());
            } else {
                stepsById.put(step.id(), step);
            }
            if (blank(step.actionType())) {
                state.error(path + ".action_type", "Step action_type is required");
            }
            if (step.dependsOn() == null) {
                state.error(path + ".depends_on", "Step depends_on is required");
            }
            validateToolStep(plan, step, path, toolRegistry, availableTools, denyTools, allowTools, state);
        }

        for (Integer duplicateId : duplicateIds) {
            state.error("plan.steps.id", "Step id must be unique: " + duplicateId);
        }
        for (InterpretationPlan.Step step : stepsById.values()) {
            if (step.dependsOn() == null) {
                continue;
            }
            for (Integer dependency : step.dependsOn()) {
                if (dependency == null) {
                    state.error("plan.steps[" + step.id() + "].depends_on", "Dependency id cannot be null");
                } else if (step.id() != null && dependency.equals(step.id())) {
                    state.error("plan.steps[" + step.id() + "].depends_on", "Step cannot depend on itself: " + step.id());
                } else if (!stepsById.containsKey(dependency)) {
                    state.error("plan.steps[" + step.id() + "].depends_on", "Dependency step does not exist: " + dependency);
                }
            }
        }
        return stepsById;
    }

    private void validateToolStep(InterpretationPlan plan,
                                  InterpretationPlan.Step step,
                                  String path,
                                  ToolRegistry toolRegistry,
                                  Set<String> availableTools,
                                  Set<String> denyTools,
                                  Set<String> allowTools,
                                  ValidationState state) {
        if (!step.mcpToolAction()) {
            return;
        }
        if (blank(step.toolName())) {
            state.error(path + ".tool_name", "MCP tool step requires tool_name");
            return;
        }
        if (containsTool(denyTools, step.toolName())) {
            state.error(path + ".tool_name", "Tool is denied by execution_policy.deny_tool: " + step.toolName());
        }
        if (!toolExists(step.toolName(), toolRegistry, availableTools)
            && !templatePlaceholderStep(plan, step, availableTools, toolRegistry)) {
            state.error(path + ".tool_name", "Tool is not registered or available: " + step.toolName());
        }
        if (batchToolInput(step.input())) {
            validateBatchToolInput(step, path, toolRegistry, availableTools, allowTools, state);
        } else {
            validateToolInput(plan, step, path, toolRegistry, state);
            ToolMetadata metadata = toolRegistry == null ? null : toolRegistry.getToolMetadata(step.toolName());
            McpBindingPolicyRegistry.Policy binding = bindingPolicies.resolve(metadata);
            McpArgumentBindingFieldPolicy fieldPolicy = McpArgumentBindingFieldPolicy.from(metadata);
            if (binding == McpBindingPolicyRegistry.Policy.REJECTED) {
                state.error(path + ".tool_name", "MCP executor has no published argument binding policy.");
            }
            if (fieldPolicy != null) {
                switch (binding) {
                    case SQL_EXECUTION -> validateSqlTemplateExecutionContract(plan, step, path, toolRegistry,
                        fieldPolicy, state);
                    case HTTP_EXECUTION -> validateHttpTemplateExecutionContract(step, path,
                        fieldPolicy.validationFields(binding.name()), state);
                    case SHELL_EXECUTION -> validateProgramTemplateExecutionContract(step, path,
                        fieldPolicy.validationFields(binding.name()), state);
                    case PARAMETER_EXECUTION -> validateProgramTemplateExecutionContract(step, path,
                        fieldPolicy.validationFields(binding.name()), state);
                    default -> { }
                }
            }
            if (binding == McpBindingPolicyRegistry.Policy.SQL_EXECUTION
                || binding == McpBindingPolicyRegistry.Policy.HTTP_EXECUTION
                || binding == McpBindingPolicyRegistry.Policy.SHELL_EXECUTION
                || binding == McpBindingPolicyRegistry.Policy.PARAMETER_EXECUTION) {
                validateTemplateArgumentShape(plan, step, path, state);
            }
        }
        if (isHighRisk(plan, step, toolRegistry) && !containsTool(allowTools, step.toolName())) {
            state.approval(path + ".tool_name", "High-risk tool requires explicit allow_tool approval: " + step.toolName());
        }
    }

    private void validateToolInput(InterpretationPlan plan,
                                   InterpretationPlan.Step step,
                                   String path,
                                   ToolRegistry toolRegistry,
                                   ValidationState state) {
        ToolMetadata metadata = toolMetadata(step.toolName(), toolRegistry);
        if (metadata == null || metadata.getParameters() == null || metadata.getParameters().isEmpty()) {
            return;
        }
        Map<String, Object> input = step.input() == null ? Map.of() : step.input();
        for (ToolParameter parameter : metadata.getParameters()) {
            if (parameter == null || !parameter.isRequired() || blank(parameter.getName())) {
                continue;
            }
            Object value = input.get(parameter.getName());
            if (missingRequiredValue(value)
                && missingRequiredValue(toolCallParameter(input, parameter))
                && !hasBindingForInput(plan, step.id(), parameter.getName())
                && !runtimeBindableRequiredInput(plan, step, parameter.getName(), toolRegistry)) {
                state.error(
                    path + ".input." + parameter.getName(),
                    "Required tool input is missing for " + step.toolName() + ": " + parameter.getName()
                );
            }
        }
    }

    private void validateSqlTemplateExecutionContract(InterpretationPlan plan,
                                                      InterpretationPlan.Step step,
                                                      String path,
                                                      ToolRegistry toolRegistry,
                                                      McpArgumentBindingFieldPolicy fieldPolicy,
                                                      ValidationState state) {
        if (step == null || step.input() == null || step.input().isEmpty()) {
            return;
        }
        Map<String, Object> input = step.input();
        Set<String> rawFields = fieldPolicy.validationFields(McpBindingPolicyRegistry.Policy.SQL_EXECUTION.name());
        boolean templateMode = hasNonBlank(input, "template", "templateId", "template_id")
            || invocationValue(input, "templateRef", "template_ref", "templateId", "template") != null;
        if (templateMode && hasRawKeys(input, rawFields)) {
            state.error(path + ".input", "Template execution cannot mix a template id with raw execution fields.");
        }
        Object executionContext = firstPresent(input, "executionContext", "mcpExecutionContext");
        if (executionContext == null) {
            executionContext = invocationValue(input, "target", "executionContext", "execution_context");
        }
        if (!hasConcreteExecutionContext(executionContext,
                fieldPolicy.requiredExecutionContextFields(McpBindingPolicyRegistry.Policy.SQL_EXECUTION.name()),
                fieldPolicy)
            && !hasBindingForInput(plan, step.id(), "executionContext")
            && !hasBindingForInput(plan, step.id(), "mcpExecutionContext")
            && !dependsOnAssetDiscovery(plan, step, toolRegistry)
            && !dependsOnTemplateDiscovery(plan, step, toolRegistry)) {
            state.error(path + ".input.executionContext",
                "Template executor requires logical executionContext fields declared by its binding policy.");
        }
        Object parameters = firstPresent(input, "parameters", "params");
        if (parameters == null) {
            parameters = invocationValue(input, "arguments", "parameters", "params");
        }
        List<String> requiredParameters = fieldPolicy.requiredParametersForTemplate(
            firstPresent(input, "templateId", "template", "template_id"));
        Map<?, ?> map = parameters instanceof Map<?, ?> parameterMap ? parameterMap : Map.of();
        for (String required : requiredParameters) {
            boolean supplied = map.entrySet().stream().anyMatch(entry ->
                sameField(String.valueOf(entry.getKey()), required)
                    && entry.getValue() != null && !String.valueOf(entry.getValue()).isBlank());
            boolean bound = plan != null && plan.plan() != null && plan.plan().bindings() != null
                && plan.plan().bindings().stream().anyMatch(binding -> binding != null
                    && step.id().equals(binding.to())
                    && sameField(binding.inputField(), "parameters." + required));
            if (!supplied && !bound) {
                state.error(path + ".input.parameters." + required,
                    "Selected template requires parameters." + required + " from the request or a governed binding.");
            }
        }
        if (!(parameters instanceof Map<?, ?>)) return;
        for (Object key : map.keySet()) {
            String normalized = normalizeRawSqlKey(key);
            if (rawFields.contains(normalized)) {
                state.error(path + ".input.parameters." + key,
                    "Raw execution fields are not template parameters; pass only schema-declared values.");
            }
        }
    }

    private void validateHttpTemplateExecutionContract(InterpretationPlan.Step step,
                                                       String path,
                                                       Set<String> rawFields,
                                                       ValidationState state) {
        if (step == null || step.input() == null || step.input().isEmpty()) {
            return;
        }
        Map<String, Object> input = step.input();
        if (hasRawKeys(input, rawFields)) {
            state.error(path + ".input",
                "Template execution cannot contain raw request fields.");
        }
        Object parameters = firstPresent(input, "parameters", "params");
        if (parameters instanceof Map<?, ?> map && hasRawKeys(map, rawFields)) {
            state.error(path + ".input.parameters",
                "Raw request fields are not template parameters; pass only schema-declared values.");
        }
    }

    private void validateProgramTemplateExecutionContract(InterpretationPlan.Step step,
                                                      String path,
                                                      Set<String> rawFields,
                                                      ValidationState state) {
        if (step == null || step.input() == null || step.input().isEmpty()) {
            return;
        }
        Map<String, Object> input = step.input();
        if (hasRawKeys(input, rawFields)) {
            state.error(path + ".input",
                "Template execution cannot contain raw command or target fields.");
        }
        Object parameters = firstPresent(input, "parameters", "params");
        if (parameters instanceof Map<?, ?> map && hasRawKeys(map, rawFields)) {
            state.error(path + ".input.parameters",
                "Raw command or target fields are not template parameters; pass only schema-declared values.");
        }
    }

    private void validateTemplateArgumentShape(InterpretationPlan plan,
                                               InterpretationPlan.Step step,
                                               String path,
                                               ValidationState state) {
        if (step == null || step.input() == null
            || step.input().isEmpty()) {
            return;
        }
        Object template = firstPresent(step.input(), "templateId", "template", "template_id");
        boolean templateBound = hasBindingForInput(plan, step.id(), "templateId")
            || hasBindingForInput(plan, step.id(), "template")
            || hasBindingForInput(plan, step.id(), "template_id");
        if (template != null && (!(template instanceof CharSequence) || String.valueOf(template).isBlank())
            && !templateBound) {
            state.error(path + ".input.templateId",
                "template/templateId must be one scalar string. Do not pass templates[i], selectedTemplate, or another object as the template id.");
        }
        Object parameters = firstPresent(step.input(), "parameters", "params");
        if (parameters != null && !(parameters instanceof Map<?, ?>)) {
            state.error(path + ".input.parameters",
                "parameters must be an object containing execution values only.");
        } else if (parameters instanceof Map<?, ?> map
            && (map.containsKey("properties") || map.containsKey("$schema")) && map.containsKey("type")) {
            state.error(path + ".input.parameters",
                "parameterSchema is read-only discovery metadata; construct parameter values from it instead of passing the schema to the executor.");
        }
        Object context = firstPresent(step.input(), "executionContext", "mcpExecutionContext");
        if (context != null && !(context instanceof Map<?, ?>)) {
            state.error(path + ".input.executionContext", "executionContext must be an object.");
        }
    }

    private boolean hasRawKeys(Map<?, ?> input, Set<String> forbidden) {
        if (input == null || input.isEmpty() || forbidden == null || forbidden.isEmpty()) {
            return false;
        }
        return input.keySet().stream()
            .map(this::normalizeRawSqlKey)
            .anyMatch(forbidden::contains);
    }

    private Object invocationValue(Map<String, Object> input, String... keys) {
        Object toolCallValue = firstPresent(input, "toolCall", "tool_call");
        if (toolCallValue instanceof Map<?, ?> toolCall) {
            for (String key : keys) {
                if (toolCall.containsKey(key)) {
                    return toolCall.get(key);
                }
                if (Set.of("templateRef", "template_ref", "templateId", "template").contains(key)
                    && toolCall.containsKey("action")) {
                    return toolCall.get("action");
                }
                if (Set.of("arguments", "parameters", "params").contains(key)
                    && toolCall.containsKey("parameters")) {
                    return toolCall.get("parameters");
                }
                if (Set.of("target", "executionContext", "execution_context").contains(key)
                    && toolCall.get("context") instanceof Map<?, ?> context && context.containsKey("target")) {
                    return context.get("target");
                }
            }
        }
        Object envelope = firstPresent(input, "invocation", "modelInvocation", "model_invocation");
        if (!(envelope instanceof Map<?, ?> map)) {
            return null;
        }
        for (String key : keys) {
            if (map.containsKey(key)) {
                return map.get(key);
            }
        }
        return null;
    }

    private Object toolCallParameter(Map<String, Object> input, ToolParameter parameter) {
        String parameterName = parameter == null ? null : parameter.getName();
        if (input == null || parameterName == null) {
            return null;
        }
        Object value = firstPresent(input, "toolCall", "tool_call");
        if (!(value instanceof Map<?, ?> toolCall)) {
            return null;
        }
        if ("action".equalsIgnoreCase(parameterName) && toolCall.containsKey("action")) {
            return toolCall.get("action");
        }
        Object parameters = toolCall.get("parameters");
        if (!(parameters instanceof Map<?, ?> map)) {
            return null;
        }
        Set<String> expected = new LinkedHashSet<>();
        expected.add(normalizeField(parameterName));
        if (parameter.getMetadata() != null) {
            for (String key : List.of("aliases", "acceptedSources")) {
                Object aliases = parameter.getMetadata().get(key);
                if (aliases instanceof Iterable<?> iterable) {
                    for (Object alias : iterable) {
                        expected.add(normalizeField(String.valueOf(alias)));
                    }
                }
            }
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (expected.contains(normalizeField(String.valueOf(entry.getKey())))) {
                return entry.getValue();
            }
        }
        return null;
    }

    private McpBindingPolicyRegistry.Policy executionBinding(String toolName, ToolRegistry registry) {
        if (registry == null || toolName == null) return McpBindingPolicyRegistry.Policy.PASSTHROUGH;
        return bindingPolicies.resolve(registry.getToolMetadata(toolName));
    }

    private boolean hasNonBlank(Map<?, ?> input, String... keys) {
        if (input == null || input.isEmpty() || keys == null) {
            return false;
        }
        for (String key : keys) {
            Object value = input.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return true;
            }
        }
        return false;
    }

    private Object firstPresent(Map<String, Object> input, String... keys) {
        if (input == null || input.isEmpty() || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (input.containsKey(key)) {
                return input.get(key);
            }
        }
        return null;
    }

    private String normalizeRawSqlKey(Object key) {
        return key == null ? "" : String.valueOf(key).trim().toLowerCase(Locale.ROOT);
    }

    private boolean hasBindingForInput(InterpretationPlan plan, Integer stepId, String inputField) {
        if (plan == null || plan.plan() == null || plan.plan().bindings() == null
            || stepId == null || blank(inputField)) {
            return false;
        }
        return plan.plan().bindings().stream()
            .filter(binding -> binding != null && stepId.equals(binding.to()))
            .map(InterpretationPlan.Binding::inputField)
            .filter(field -> field != null && !field.isBlank())
            .anyMatch(field -> inputField.equals(field) || inputField.equals(field.split("\\.")[0]));
    }

    private boolean hasConcreteExecutionContext(Object executionContext,
                                                List<String> requiredFields,
                                                McpArgumentBindingFieldPolicy policy) {
        if (!(executionContext instanceof Map<?, ?> map) || map.isEmpty()) {
            return false;
        }
        return requiredFields.stream().allMatch(required -> map.entrySet().stream().anyMatch(entry ->
            required.equals(policy.canonicalFilterField(String.valueOf(entry.getKey())))
                && entry.getValue() != null && !String.valueOf(entry.getValue()).isBlank()
                && !isJsonPathPlaceholder(entry.getValue())));
    }

    private boolean isJsonPathPlaceholder(Object value) {
        if (!(value instanceof String text)) {
            return false;
        }
        String trimmed = text.trim();
        return trimmed.startsWith("$.") || trimmed.startsWith("$[");
    }

    private boolean dependsOnAssetDiscovery(InterpretationPlan plan,
                                            InterpretationPlan.Step step,
                                            ToolRegistry toolRegistry) {
        if (plan == null || step == null || step.dependsOn() == null || step.dependsOn().isEmpty()) {
            return false;
        }
        return plan.steps().stream()
            .filter(candidate -> candidate != null && step.dependsOn().contains(candidate.id()))
            .anyMatch(candidate -> isAssetDiscoveryTool(candidate.toolName(), toolRegistry));
    }

    private boolean missingRequiredValue(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String text) {
            return text.isBlank();
        }
        if (value instanceof List<?> list) {
            return list.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        return false;
    }

    private void validateFinalAnswer(List<InterpretationPlan.Step> steps, ValidationState state) {
        long finalAnswerCount = steps.stream()
            .filter(step -> step != null && step.finalAnswerAction())
            .count();
        if (finalAnswerCount != 1) {
            state.error("plan.steps", "Exactly one final_answer step is required, found: " + finalAnswerCount);
        }
    }

    private void validateBatchToolInput(InterpretationPlan.Step step,
                                        String path,
                                        ToolRegistry toolRegistry,
                                        Set<String> availableTools,
                                        Set<String> allowTools,
                                        ValidationState state) {
        if (step == null || !batchCapable(step.toolName(), toolRegistry)) {
            state.error(path + ".tool_name",
                "Only registered batch-capable executors may carry a tool call batch.");
            return;
        }
        Object mode = firstPresent(step.input(), "executionMode", "execution_mode");
        if (mode != null && !"SEQUENTIAL".equalsIgnoreCase(String.valueOf(mode))) {
            state.error(path + ".input.executionMode", "Only SEQUENTIAL tool call batches are supported.");
        }
        Object rawCalls = firstPresent(step.input(), "calls", "toolCalls", "tool_calls");
        if (!(rawCalls instanceof List<?> calls) || calls.isEmpty()) {
            state.error(path + ".input.calls", "Tool call batch calls must be a non-empty array.");
            return;
        }
        if (calls.size() > ToolCallBatchSchema.DEFAULT_MAX_CALLS) {
            state.error(path + ".input.calls",
                "Tool call batch exceeds the formal schema maximum of "
                    + ToolCallBatchSchema.DEFAULT_MAX_CALLS + " calls.");
        }
        Set<String> callIds = new LinkedHashSet<>();
        for (int index = 0; index < calls.size(); index++) {
            String callPath = path + ".input.calls[" + index + "]";
            if (!(calls.get(index) instanceof Map<?, ?> call)) {
                state.error(callPath, "Batch call must be an object.");
                continue;
            }
            Object rawId = batchValue(call, "callId", "call_id", "id");
            String callId = rawId == null ? "call-" + (index + 1) : String.valueOf(rawId).trim();
            if (callId.isEmpty() || callId.length() > 128 || !callIds.add(callId)) {
                state.error(callPath + ".callId",
                    "Batch callId must be unique and at most 128 characters.");
            }
            Object rawTool = batchValue(call, "toolName", "tool_name");
            String toolName = rawTool == null ? step.toolName() : String.valueOf(rawTool);
            if (!batchCapable(toolName, toolRegistry)) {
                state.error(callPath + ".toolName",
                    "Batch child tool must declare the batch_execution capability.");
            } else if (!toolExists(toolName, toolRegistry, availableTools)) {
                state.error(callPath + ".toolName",
                    "Batch child tool is not registered or available: " + toolName);
            }
            Object arguments = batchValue(call, "arguments", "input", "parameters");
            if (!(arguments instanceof Map<?, ?> map)) {
                state.error(callPath + ".arguments",
                    "Batch child arguments must be an object.");
            } else if (map.containsKey("calls") || map.containsKey("toolCalls") || map.containsKey("tool_calls")) {
                state.error(callPath + ".arguments",
                    "Nested tool call batches are not allowed.");
            }
        }
    }

    private boolean batchToolInput(Map<String, Object> input) {
        if (input == null) {
            return false;
        }
        Object rawCalls = firstPresent(input, "calls", "toolCalls", "tool_calls");
        return rawCalls instanceof List<?> calls && !calls.isEmpty();
    }

    private Object batchValue(Map<?, ?> values, String... keys) {
        if (values == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (values.containsKey(key)) {
                return values.get(key);
            }
        }
        return null;
    }

    private void validateDiagnosticProfile(InterpretationPlan plan,
                                           Map<Integer, InterpretationPlan.Step> stepsById,
                                           ValidationState state) {
        InterpretationPlan.DiagnosticProfile profile = plan.plan() == null
            ? null
            : plan.plan().diagnosticProfile();
        if (profile == null) {
            return;
        }
        if (blank(profile.profileId())) {
            state.error("plan.diagnostic_profile.profile_id", "Diagnostic profile_id is required");
        }
        if (profile.checks() == null || profile.checks().isEmpty()) {
            state.error("plan.diagnostic_profile.checks", "At least one diagnostic check is required");
            return;
        }
        Set<String> checkIds = new LinkedHashSet<>();
        for (int index = 0; index < profile.checks().size(); index++) {
            InterpretationPlan.DiagnosticCheck check = profile.checks().get(index);
            String path = "plan.diagnostic_profile.checks[" + index + "]";
            if (check == null) {
                state.error(path, "Diagnostic check cannot be null");
                continue;
            }
            if (blank(check.checkId())) {
                state.error(path + ".check_id", "Diagnostic check_id is required");
            } else if (!checkIds.add(normalize(check.checkId()))) {
                state.error(path + ".check_id", "Diagnostic check_id must be unique: " + check.checkId());
            }
            if (blank(check.capability())) {
                state.error(path + ".capability", "Diagnostic capability is required");
            }
            if (check.weight() != null
                && (!Double.isFinite(check.weight()) || check.weight() <= 0.0D)) {
                state.error(path + ".weight", "Diagnostic check weight must be a positive finite number.");
            }
            if (blank(check.dimension())) {
                state.error(path + ".dimension", "Diagnostic dimension is required");
            }
            if (check.priority() == null || check.priority() < 1) {
                state.error(path + ".priority", "Diagnostic priority must be a positive integer");
            }
            for (Integer stepId : check.stepIds() == null ? List.<Integer>of() : check.stepIds()) {
                InterpretationPlan.Step step = stepsById.get(stepId);
                if (step == null) {
                    state.error(path + ".step_ids", "Diagnostic check references unknown step: " + stepId);
                } else if (step.finalAnswerAction()) {
                    state.error(path + ".step_ids", "Diagnostic evidence cannot map to a final_answer step: " + stepId);
                }
            }
        }
        InterpretationPlan.DiagnosticCompletionPolicy completionPolicy = profile.completionPolicy();
        if (completionPolicy != null) {
            if (completionPolicy.retryBudget() != null && completionPolicy.retryBudget() < 0) {
                state.error("plan.diagnostic_profile.completion_policy.retry_budget",
                    "Diagnostic retry_budget cannot be negative.");
            }
            if (completionPolicy.maxAttempts() != null && completionPolicy.maxAttempts() < 1) {
                state.error("plan.diagnostic_profile.completion_policy.max_attempts",
                    "Diagnostic max_attempts must be at least 1.");
            }
            Double high = completionPolicy.highConfidenceThreshold();
            Double partial = completionPolicy.partialEvidenceThreshold();
            if (high != null && (!Double.isFinite(high) || high < 0.0D || high > 1.0D)) {
                state.error("plan.diagnostic_profile.completion_policy.high_confidence_threshold",
                    "high_confidence_threshold must be between 0 and 1.");
            }
            if (partial != null && (!Double.isFinite(partial) || partial < 0.0D || partial > 1.0D)) {
                state.error("plan.diagnostic_profile.completion_policy.partial_evidence_threshold",
                    "partial_evidence_threshold must be between 0 and 1.");
            }
            if (high != null && partial != null && partial > high) {
                state.error("plan.diagnostic_profile.completion_policy",
                    "partial_evidence_threshold cannot exceed high_confidence_threshold.");
            }
        }
    }

    private void validateExecutionPolicy(InterpretationPlan plan,
                                         List<InterpretationPlan.Step> steps,
                                         ToolRegistry toolRegistry,
                                         ValidationState state) {
        InterpretationPlan.ExecutionPolicy policy = plan.executionPolicy();
        if (policy == null) {
            return;
        }
        if (policy.maxSteps() != null && steps.size() > policy.maxSteps()) {
            state.error("execution_policy.max_steps", "Plan has more steps than max_steps: " + steps.size());
        }
        if (policy.timeoutMs() != null && policy.timeoutMs() <= 0) {
            state.error("execution_policy.timeout_ms", "timeout_ms must be positive when provided");
        }
        if (policy.maxRewriteTimes() != null && policy.maxRewriteTimes() < 0) {
            state.error("execution_policy.max_rewrite_times", "max_rewrite_times must be zero or positive");
        }
        if (policy.fallbackMode() != null
            && !policy.fallbackMode().isBlank()
            && !"safe_answer".equals(policy.fallbackMode())
            && !"partial_result".equals(policy.fallbackMode())) {
            state.error("execution_policy.fallback_mode", "fallback_mode must be safe_answer or partial_result");
        }
        if (policy.costBudget() != null && policy.costBudget() < 0) {
            state.error("execution_policy.cost_budget", "cost_budget must be zero or positive");
        }
        if (policy.latencyBudgetMs() != null && policy.latencyBudgetMs() <= 0) {
            state.error("execution_policy.latency_budget_ms", "latency_budget_ms must be positive");
        }
        if (policy.accuracyVsSpeed() != null && (policy.accuracyVsSpeed() < 0 || policy.accuracyVsSpeed() > 1)) {
            state.error("execution_policy.accuracy_vs_speed", "accuracy_vs_speed must be between 0 and 1");
        }
        if (policy.toolPriority() != null) {
            for (Map.Entry<String, Double> entry : policy.toolPriority().entrySet()) {
                if (blank(entry.getKey())) {
                    state.error("execution_policy.tool_priority", "tool_priority tool name cannot be blank");
                    continue;
                }
                if (entry.getValue() == null || entry.getValue() < 0 || entry.getValue() > 1) {
                    state.error("execution_policy.tool_priority." + entry.getKey(), "tool priority must be between 0 and 1");
                }
                if (toolRegistry != null && !toolExists(entry.getKey(), toolRegistry, Set.of())) {
                    state.warning("execution_policy.tool_priority." + entry.getKey(), "Priority references an unregistered tool: " + entry.getKey());
                }
            }
        }
        validateKnownToolNames("execution_policy.allow_tool", policy.allowTool(), toolRegistry, state);
        validateKnownToolNames("execution_policy.deny_tool", policy.denyTool(), toolRegistry, state);
    }

    private void validateStability(InterpretationPlan plan,
                                   Map<Integer, InterpretationPlan.Step> stepsById,
                                   ToolRegistry toolRegistry,
                                   Set<String> availableTools,
                                   ValidationState state) {
        InterpretationPlan.Stability stability = plan == null || plan.plan() == null ? null : plan.plan().stability();
        if (stability == null) {
            return;
        }
        if (stability.stableNodes() != null) {
            for (Integer stepId : stability.stableNodes()) {
                if (stepId == null || !stepsById.containsKey(stepId)) {
                    state.error("plan.stability.stable_nodes", "Stable node does not exist: " + stepId);
                }
            }
        }
        if (stability.criticalTools() != null) {
            for (String toolName : stability.criticalTools()) {
                if (blank(toolName)) {
                    state.error("plan.stability.critical_tools", "Critical tool name cannot be blank");
                } else if (!toolExists(toolName, toolRegistry, availableTools)) {
                    state.warning("plan.stability.critical_tools", "Critical tool is not registered or available: " + toolName);
                }
            }
        }
        if (stability.mutableActionTypes() != null) {
            for (String actionType : stability.mutableActionTypes()) {
                if (!ACTION_TYPES.contains(normalize(actionType))) {
                    state.error("plan.stability.mutable_action_types", "Unsupported mutable action_type: " + actionType);
                }
            }
        }
    }

    private void validateEdgeContracts(InterpretationPlan plan,
                                       Map<Integer, InterpretationPlan.Step> stepsById,
                                       ValidationState state) {
        if (plan == null || plan.plan() == null || plan.plan().edgeContracts() == null) {
            return;
        }
        var payloads = new com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator();
        for (int index = 0; index < plan.plan().edgeContracts().size(); index++) {
            InterpretationPlan.EdgeContract contract = plan.plan().edgeContracts().get(index);
            String path = "plan.edge_contracts[" + index + "]";
            if (contract == null) {
                state.error(path, "Edge contract cannot be null");
                continue;
            }
            if (contract.from() == null || !stepsById.containsKey(contract.from())) {
                state.error(path + ".from", "Edge contract source step does not exist: " + contract.from());
            }
            if (contract.to() == null || !stepsById.containsKey(contract.to())) {
                state.error(path + ".to", "Edge contract target step does not exist: " + contract.to());
            }
            if (blank(contract.field())) {
                state.error(path + ".field", "Edge contract field is required");
            } else {
                var source = stepsById.get(contract.from());
                if (source != null && !source.mcpToolAction() && !Boolean.FALSE.equals(contract.required())
                    && payloads.valueAtPath(source.input(), contract.field()) == null) {
                    state.error(path + ".field", "A local step only returns its declared input. "
                        + "Keep the dependencies on the actual evidence steps and delegate computation to Native analysis. "
                        + "This source does not produce " + contract.field() + ".");
                }
            }
            if (blank(contract.type())) {
                state.error(path + ".type", "Edge contract type is required");
            } else if (!Set.of("array", "object", "string", "number", "boolean", "any").contains(normalize(contract.type()))) {
                state.error(path + ".type", "Unsupported edge contract type: " + contract.type());
            }
            InterpretationPlan.Step target = stepsById.get(contract.to());
            if (target != null
                && contract.from() != null
                && (target.dependsOn() == null || !target.dependsOn().contains(contract.from()))) {
                state.warning(path, "Edge contract target should depend on source step: " + contract.from() + " -> " + contract.to());
            }
        }
    }

    private void validateDependencyContracts(InterpretationPlan plan,
                                             Map<Integer, InterpretationPlan.Step> stepsById,
                                             ValidationState state) {
        if (plan == null || plan.plan() == null || plan.plan().dependencyContracts() == null) {
            return;
        }
        for (int index = 0; index < plan.plan().dependencyContracts().size(); index++) {
            InterpretationPlan.DependencyContract contract = plan.plan().dependencyContracts().get(index);
            String path = "plan.dependency_contracts[" + index + "]";
            if (contract == null) {
                state.error(path, "Dependency contract cannot be null");
                continue;
            }
            if (contract.from() == null || !stepsById.containsKey(contract.from())) {
                state.error(path + ".from", "Dependency contract source step does not exist: " + contract.from());
            }
            if (contract.to() == null || !stepsById.containsKey(contract.to())) {
                state.error(path + ".to", "Dependency contract target step does not exist: " + contract.to());
            }
            boolean required = contract.required() == null || contract.required();
            InterpretationPlan.Step target = stepsById.get(contract.to());
            if (required
                && target != null
                && contract.from() != null
                && (target.dependsOn() == null || !target.dependsOn().contains(contract.from()))) {
                state.error(path + ".required",
                    "Required dependency contract must also appear in target depends_on: " + contract.from() + " -> " + contract.to());
            }
            if (!required && blank(contract.condition()) && blank(contract.reason())) {
                state.error(path + ".condition",
                    "Optional dependency contract requires condition or reason so planner can decide when to include it.");
            }
            if (!blank(contract.onFailure())
                && !Set.of("stop", "skip", "continue_with_partial_evidence", "replan").contains(normalize(contract.onFailure()))) {
                state.error(path + ".on_failure", "Unsupported dependency failure policy: " + contract.onFailure());
            }
        }
    }

    private boolean batchCapable(String toolName, ToolRegistry toolRegistry) {
        ToolMetadata metadata = toolName == null || toolRegistry == null
            ? null : toolRegistry.getToolMetadata(toolName);
        return ToolCallBatchSchema.supports(toolName, metadata);
    }

    private void validateConditionalRouting(InterpretationPlan plan,
                                            Map<Integer, InterpretationPlan.Step> stepsById,
                                            ValidationState state) {
        if (plan == null || plan.plan() == null) {
            return;
        }
        Map<String, InterpretationPlan.BranchGroup> groups = new LinkedHashMap<>();
        List<InterpretationPlan.BranchGroup> branchGroups = plan.plan().branchGroups() == null
            ? List.of() : plan.plan().branchGroups();
        for (int index = 0; index < branchGroups.size(); index++) {
            InterpretationPlan.BranchGroup group = branchGroups.get(index);
            String path = "plan.branch_groups[" + index + "]";
            if (group == null) {
                state.error(path, "Branch group cannot be null");
                continue;
            }
            if (blank(group.id())) {
                state.error(path + ".id", "Branch group id is required");
            } else if (groups.putIfAbsent(group.id(), group) != null) {
                state.error(path + ".id", "Branch group id must be unique: " + group.id());
            }
            List<Integer> candidates = group.candidateStepIds() == null ? List.of() : group.candidateStepIds();
            if (candidates.stream().filter(Objects::nonNull).distinct().count() < 2) {
                state.error(path + ".candidate_step_ids", "Branch group requires at least two distinct candidates");
            }
            for (Integer candidate : candidates) {
                if (candidate == null || !stepsById.containsKey(candidate)) {
                    state.error(path + ".candidate_step_ids", "Branch candidate step does not exist: " + candidate);
                } else if (stepsById.get(candidate).finalAnswerAction()) {
                    state.error(path + ".candidate_step_ids", "Final answer cannot be a branch candidate: " + candidate);
                }
            }
            if (group.targetStepId() == null || !stepsById.containsKey(group.targetStepId())) {
                state.error(path + ".target_step_id", "Branch target step does not exist: " + group.targetStepId());
            } else if (candidates.contains(group.targetStepId())) {
                state.error(path + ".target_step_id", "Branch target cannot also be a candidate");
            } else {
                InterpretationPlan.Step target = stepsById.get(group.targetStepId());
                if (target.dependsOn() != null && target.dependsOn().stream().anyMatch(candidates::contains)) {
                    state.error(path + ".target_step_id",
                        "Branch target must not hard-depend on mutually exclusive candidates; the branch group supplies that join contract");
                }
            }
            if (!"exclusive".equals(normalize(group.mode()))) {
                state.error(path + ".mode", "Only exclusive branch mode is currently supported");
            }
            if (!"llm".equals(normalize(group.selectionStrategy()))) {
                state.error(path + ".selection_strategy", "Semantic branch selection_strategy must be llm");
            }
        }
        Map<String, Integer> defaultsByGroup = new LinkedHashMap<>();
        List<InterpretationPlan.ConditionalEdge> edges = plan.plan().conditionalEdges() == null
            ? List.of() : plan.plan().conditionalEdges();
        for (int index = 0; index < edges.size(); index++) {
            InterpretationPlan.ConditionalEdge edge = edges.get(index);
            String path = "plan.conditional_edges[" + index + "]";
            if (edge == null) {
                state.error(path, "Conditional edge cannot be null");
                continue;
            }
            InterpretationPlan.BranchGroup group = groups.get(edge.branchGroupId());
            if (group == null) {
                state.error(path + ".branch_group_id", "Conditional edge references an unknown branch group: " + edge.branchGroupId());
            }
            if (edge.from() == null || !stepsById.containsKey(edge.from())) {
                state.error(path + ".from", "Conditional edge source step does not exist: " + edge.from());
            }
            if (edge.to() == null || !stepsById.containsKey(edge.to())) {
                state.error(path + ".to", "Conditional edge target step does not exist: " + edge.to());
            }
            if (group != null && ((group.candidateStepIds() == null || !group.candidateStepIds().contains(edge.from()))
                || !Objects.equals(group.targetStepId(), edge.to()))) {
                state.error(path, "Conditional edge must connect a declared candidate to its branch target");
            }
            boolean defaultEdge = Boolean.TRUE.equals(edge.defaultEdge());
            if (!defaultEdge && blank(edge.condition())) {
                state.error(path + ".condition", "A non-default conditional edge requires a condition");
            }
            if (defaultEdge && defaultsByGroup.merge(edge.branchGroupId(), 1, Integer::sum) > 1) {
                state.error(path + ".default_edge", "A branch group can declare at most one default edge");
            }
        }
    }

    private void validateBindings(InterpretationPlan plan,
                                  Map<Integer, InterpretationPlan.Step> stepsById,
                                  ToolRegistry toolRegistry,
                                  ValidationState state) {
        if (plan == null || plan.plan() == null || plan.plan().bindings() == null) {
            return;
        }
        for (int index = 0; index < plan.plan().bindings().size(); index++) {
            InterpretationPlan.Binding binding = plan.plan().bindings().get(index);
            String path = "plan.bindings[" + index + "]";
            if (binding == null) {
                state.error(path, "Binding cannot be null");
                continue;
            }
            if (binding.from() == null || !stepsById.containsKey(binding.from())) {
                state.error(path + ".from", "Binding source step does not exist: " + binding.from());
            }
            if (binding.to() == null || !stepsById.containsKey(binding.to())) {
                state.error(path + ".to", "Binding target step does not exist: " + binding.to());
            }
            if (blank(binding.outputPath())) {
                state.error(path + ".output_path", "Binding output_path is required");
            }
            if (blank(binding.inputField())) {
                state.error(path + ".input_field", "Binding input_field is required");
            }
            String type = normalize(binding.type());
            if (type.isBlank()) {
                state.error(path + ".type", "Binding type is required");
            } else if (!Set.of("jsonpath", "jq").contains(type)) {
                state.error(path + ".type", "Unsupported binding type: " + binding.type());
            }
            InterpretationPlan.Step target = stepsById.get(binding.to());
            InterpretationPlan.Step source = stepsById.get(binding.from());
            if ((binding.required() == null || binding.required())
                && lockedEdges(plan)
                && !hasMatchingEdgeContract(plan, binding)) {
                state.error(path,
                    "Required binding on a locked-edge plan must have a matching edge_contract with the same from, to, and canonical source field.");
            }
            if (target != null
                && templateExecutionTool(target.toolName(), toolRegistry)
                && targetsExecutionParameters(binding.inputField())
                && schemaMetadataOutputPath(binding.outputPath())) {
                state.error(path,
                    "Template parameterSchema/requiredParameters/parameterContract/invocationExample are read-only discovery metadata and must not be bound to executor parameters. Bind concrete parameter values only, or keep parameters={} when the selected template declares no required parameters.");
            }
            if (target != null
                && source != null
                && isAssetDiscoveryTool(source.toolName(), toolRegistry)
                && targetsAssetName(binding.inputField())
                && !canonicalAssetNameOutputPath(binding.outputPath())) {
                state.error(path + ".output_path",
                    "Asset-name bindings must use the canonical asset discovery path $.assets[0].asset.name.");
            }
            if (target != null
                && (executionBinding(target.toolName(), toolRegistry) == McpBindingPolicyRegistry.Policy.SQL_EXECUTION
                || executionBinding(target.toolName(), toolRegistry) == McpBindingPolicyRegistry.Policy.HTTP_EXECUTION
                || executionBinding(target.toolName(), toolRegistry) == McpBindingPolicyRegistry.Policy.SHELL_EXECUTION
                || executionBinding(target.toolName(), toolRegistry) == McpBindingPolicyRegistry.Policy.PARAMETER_EXECUTION)
                && (sameField(binding.inputField(), "template")
                || sameField(binding.inputField(), "templateId")
                || sameField(binding.inputField(), "template_id"))
                && !templateIdentifierLeaf(binding.outputPath())) {
                state.warning(path + ".output_path",
                    "Template-id bindings should select the scalar templates[i].templateId leaf. Runtime will project a recognized template object, but objects are never sent to MCP executors.");
            }
            if (target != null
                && source != null
                && executionBinding(target.toolName(), toolRegistry) == McpBindingPolicyRegistry.Policy.SQL_EXECUTION
                && isAssetDiscoveryTool(source.toolName(), toolRegistry)
                && forbiddenAssetIdentityParameter(binding.inputField(), target.toolName(), toolRegistry)
                && containsNormalized(binding.outputPath(), "asset.name")) {
                state.error(path + ".input_field",
                    "Asset identity cannot be bound into this executor parameter; use the governed routing context.");
            }
            if (target != null
                && binding.from() != null
                && (target.dependsOn() == null || !target.dependsOn().contains(binding.from()))) {
                state.warning(path, "Binding target should depend on source step: " + binding.from() + " -> " + binding.to());
            }
        }
    }

    private boolean forbiddenAssetIdentityParameter(String inputField, String toolName, ToolRegistry registry) {
        if (registry == null || toolName == null) return false;
        McpArgumentBindingFieldPolicy policy = McpArgumentBindingFieldPolicy.from(registry.getToolMetadata(toolName));
        return policy != null && policy.assetIdentityForbiddenParameterFields().stream()
            .anyMatch(field -> sameField(inputField, field));
    }

    /** Every governed executor must prove governed discovery -> template -> execution provenance. */
    private void validateTemplateExecutionEvidenceChains(InterpretationPlan plan,
                                                         Map<Integer, InterpretationPlan.Step> stepsById,
                                                         Object authoritativeWorkflowDag,
                                                         ToolRegistry toolRegistry,
                                                         ValidationState state,
                                                         boolean requireExecutableBinding) {
        List<InterpretationPlan.Step> assetSteps = stepsById.values().stream()
            .filter(step -> discoveryRole(step, toolRegistry) == ToolWorkflowRole.ASSET_DISCOVERY)
            .toList();
        List<InterpretationPlan.Step> templateSteps = stepsById.values().stream()
            .filter(step -> discoveryRole(step, toolRegistry) == ToolWorkflowRole.TEMPLATE_DISCOVERY)
            .toList();
        List<InterpretationPlan.Step> executeSteps = stepsById.values().stream()
            .filter(step -> templateExecutionTool(step.toolName(), toolRegistry))
            .toList();
        if (executeSteps.isEmpty()) {
            return;
        }
        boolean authoritativeWorkflow = authoritativeWorkflowDag instanceof Collection<?> nodes
            && !nodes.isEmpty();
        // A task-configured workflow is the authority for its required nodes and edges.
        // Do not overlay the legacy asset -> template topology on a bridge workflow: a
        // domain bridge can perform governed asset/template discovery itself, and a
        // published custom query can be an independent workflow node. Runtime still
        // requires the executor to depend on discovery and receive templateId via a
        // Runtime-owned binding, so this does not permit model-authored template ids.
        if (!authoritativeWorkflow && (assetSteps.isEmpty() || templateSteps.isEmpty())) {
            return;
        }
        if (templateSteps.isEmpty()) {
            state.error("plan.steps",
                "Template-governed execution requires a template-discovery step in the current DAG.");
            return;
        }

        if (!authoritativeWorkflow) {
            for (InterpretationPlan.Step templateStep : templateSteps) {
                boolean dependsOnAsset = assetSteps.stream()
                    .anyMatch(asset -> dependsOnTransitively(templateStep.id(), asset.id(), stepsById, new HashSet<>()));
                if (!dependsOnAsset) {
                    state.error("plan.steps[" + templateStep.id() + "].depends_on",
                        "Template discovery must depend on asset discovery in the current task execution scope.");
                }
            }
        }
        for (InterpretationPlan.Step executeStep : executeSteps) {
            TemplateWorkflowTool executionTool = workflowTool(executeStep.toolName(), toolRegistry);
            TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executionTool).orElse(null);
            if (plugin == null) {
                state.error("plan.steps[" + executeStep.id() + "]",
                    "No template workflow plugin accepts execution protocol: "
                        + executionTool.protocolFamily());
                continue;
            }
            List<InterpretationPlan.Step> compatibleTemplates = templateSteps.stream()
                .filter(template -> plugin.accepts(
                    workflowTool(template.toolName(), toolRegistry), executionTool))
                .toList();
            boolean dependsOnTemplate = compatibleTemplates.stream()
                .anyMatch(template -> dependsOnTransitively(
                    executeStep.id(), template.id(), stepsById, new HashSet<>()));
            if (!requireExecutableBinding) {
                if (!dependsOnTemplate) {
                    state.error("plan.steps[" + executeStep.id() + "].depends_on",
                        "The planned template execution must depend on compatible template discovery.");
                }
                continue;
            }
            boolean selectedTemplateBinding = plan.plan().bindings() != null
                && plan.plan().bindings().stream()
                    .filter(java.util.Objects::nonNull)
                    .anyMatch(binding -> compatibleTemplates.stream().anyMatch(step -> step.id().equals(binding.from()))
                        && executeStep.id().equals(binding.to())
                        && plugin.acceptsTemplateIdBinding(
                            binding.outputPath(), binding.inputField()));
            boolean runtimeOwnedDiagnosticBatch = runtimeOwnedDiagnosticBatch(
                plan, executeStep, toolRegistry);
            if (!dependsOnTemplate || (!selectedTemplateBinding && !runtimeOwnedDiagnosticBatch)) {
                state.error("plan.steps[" + executeStep.id() + "]",
                    "Template-governed execution requires a dependency and Runtime-owned scalar templateId binding from template discovery; a model literal is not provenance.");
            }
        }
    }

    private TemplateWorkflowTool workflowTool(String toolName, ToolRegistry registry) {
        ToolMetadata metadata = registry == null || toolName == null
            ? null : registry.getToolMetadata(toolName);
        ToolWorkflowRole role = workflowRole(toolName, registry);
        String family = ToolWorkflowContract.declaredProtocolFamily(metadata).orElse(null);
        Map<String, Object> extra = metadata == null || metadata.getMetadata() == null
            ? Map.of() : metadata.getMetadata();
        Map<String, Object> mcpMeta = stringMap(extra.get("mcpToolMeta"));
        String assetType = textValue(mcpMeta, "assetType", "asset_type", "targetKind", "target_kind");
        if (assetType == null) {
            assetType = textValue(extra, "assetType", "asset_type", "targetKind", "target_kind");
        }
        String parentToolName = textValue(extra, "parentRemoteToolName", "parentToolName");
        if (parentToolName == null && registry != null) {
            parentToolName = new com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy(registry)
                .node(toolName)
                .map(com.chatchat.common.mcp.capability.McpCapabilityNode::parentToolName)
                .orElse(null);
        }
        return new TemplateWorkflowTool(toolName, role, family, assetType, parentToolName);
    }

    private Map<String, Object> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> { if (key != null) result.put(String.valueOf(key), item); });
        return result;
    }

    private String textValue(Map<String, Object> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value).trim();
        }
        return null;
    }

    /**
     * A diagnostic profile assigning multiple required checks to one batch-capable executor is
     * an explicit Runtime-owned compilation contract. In that shape the model must not choose a
     * template id: Runtime maps the reviewed discovery metadata to checks and creates every child
     * invocation after discovery. Requiring a model-authored scalar binding here would contradict
     * that contract and can also collapse distinct checks onto {@code templates[0]}.
     */
    private boolean runtimeOwnedDiagnosticBatch(InterpretationPlan plan,
                                                InterpretationPlan.Step executeStep,
                                                ToolRegistry toolRegistry) {
        if (plan == null || plan.plan() == null || executeStep == null
            || executeStep.id() == null || !batchCapable(executeStep.toolName(), toolRegistry)
            || plan.plan().diagnosticProfile() == null
            || plan.plan().diagnosticProfile().checks() == null) {
            return false;
        }
        long requiredChecks = plan.plan().diagnosticProfile().checks().stream()
            .filter(java.util.Objects::nonNull)
            .filter(check -> !Boolean.FALSE.equals(check.required()))
            .filter(check -> check.stepIds() != null && check.stepIds().contains(executeStep.id()))
            .count();
        return requiredChecks >= 2;
    }

    private boolean dependsOnTransitively(Integer stepId,
                                          Integer requiredDependencyId,
                                          Map<Integer, InterpretationPlan.Step> stepsById,
                                          Set<Integer> visited) {
        if (stepId == null || requiredDependencyId == null || stepsById == null
            || visited == null || !visited.add(stepId)) {
            return false;
        }
        InterpretationPlan.Step step = stepsById.get(stepId);
        if (step == null || step.dependsOn() == null) {
            return false;
        }
        if (step.dependsOn().contains(requiredDependencyId)) {
            return true;
        }
        return step.dependsOn().stream()
            .anyMatch(dependency -> dependsOnTransitively(
                dependency, requiredDependencyId, stepsById, visited));
    }

    private boolean isAssetDiscoveryTool(String toolName, ToolRegistry registry) {
        return workflowRole(toolName, registry) == ToolWorkflowRole.ASSET_DISCOVERY;
    }

    private ToolWorkflowRole discoveryRole(InterpretationPlan.Step step, ToolRegistry registry) {
        return new com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator()
            .discoveryRole(step.input(), workflowRole(step.toolName(), registry));
    }

    private boolean targetsExecutionParameters(String inputField) {
        String normalized = normalizeField(inputField);
        return "parameters".equals(normalized) || "params".equals(normalized);
    }

    private boolean lockedEdges(InterpretationPlan plan) {
        return plan != null && plan.plan() != null && plan.plan().stability() != null
            && Boolean.TRUE.equals(plan.plan().stability().lockedEdges());
    }

    private boolean hasMatchingEdgeContract(InterpretationPlan plan, InterpretationPlan.Binding binding) {
        if (plan == null || plan.plan() == null || plan.plan().edgeContracts() == null || binding == null) {
            return false;
        }
        String bindingField = normalizeField(binding.outputPath());
        return plan.plan().edgeContracts().stream()
            .filter(java.util.Objects::nonNull)
            .anyMatch(contract -> java.util.Objects.equals(contract.from(), binding.from())
                && java.util.Objects.equals(contract.to(), binding.to())
                && normalizeField(contract.field()).equals(bindingField));
    }

    private boolean targetsAssetName(String inputField) {
        String normalized = normalizeField(inputField);
        return normalized.endsWith("assetname");
    }

    private boolean schemaMetadataOutputPath(String outputPath) {
        String normalized = normalizeField(outputPath);
        return normalized.contains("parameterschema")
            || normalized.contains("requiredparameters")
            || normalized.contains("parametercontract")
            || normalized.contains("invocationexample");
    }

    private boolean canonicalAssetNameOutputPath(String outputPath) {
        if (outputPath == null || outputPath.isBlank()) {
            return false;
        }
        String normalized = outputPath.trim().replace("['", ".").replace("']", "")
            .replace("[\"", ".").replace("\"]", "").toLowerCase(Locale.ROOT);
        return normalized.endsWith("assets[0].asset.name");
    }

    private boolean sameField(String value, String expected) {
        return normalizeField(value).equals(normalizeField(expected));
    }

    private boolean templateIdentifierLeaf(String outputPath) {
        if (outputPath == null || outputPath.isBlank()) {
            return false;
        }
        String normalized = outputPath.trim().replace("['", ".").replace("']", "")
            .replace("[\"", ".").replace("\"]", "").toLowerCase(Locale.ROOT);
        return normalized.endsWith(".templateid") || normalized.endsWith(".template_id")
            || normalized.endsWith(".id") || normalized.endsWith(".code")
            || normalized.equals("$.templateid") || normalized.equals("$.id") || normalized.equals("$.code");
    }

    private boolean containsNormalized(String value, String token) {
        return normalizeField(value).contains(normalizeField(token));
    }

    private String normalizeField(String value) {
        return value == null ? "" : value.replace("_", "").replace("-", "").replace("$", "")
            .replace("[", "").replace("]", "").replace(".", "").trim().toLowerCase(Locale.ROOT);
    }

    private void validateKnownToolNames(String path,
                                        List<String> toolNames,
                                        ToolRegistry toolRegistry,
                                        ValidationState state) {
        if (toolNames == null || toolNames.isEmpty()) {
            return;
        }
        for (String toolName : toolNames) {
            if (blank(toolName)) {
                state.error(path, "Tool name cannot be blank");
            } else if (toolRegistry != null && !toolExists(toolName, toolRegistry, Set.of())) {
                state.warning(path, "Tool is not currently registered: " + toolName);
            }
        }
    }

    private List<InterpretationPlan.Step> validateDag(Map<Integer, InterpretationPlan.Step> stepsById, ValidationState state) {
        if (stepsById.isEmpty()) {
            return List.of();
        }
        Map<Integer, VisitState> visitStates = new HashMap<>();
        List<InterpretationPlan.Step> ordered = new ArrayList<>();
        for (Integer id : stepsById.keySet()) {
            visitStep(id, stepsById, visitStates, ordered, state);
        }
        return state.hasErrors() ? List.of() : ordered;
    }

    private void visitStep(Integer stepId,
                           Map<Integer, InterpretationPlan.Step> stepsById,
                           Map<Integer, VisitState> visitStates,
                           List<InterpretationPlan.Step> ordered,
                           ValidationState state) {
        VisitState visitState = visitStates.get(stepId);
        if (visitState == VisitState.DONE) {
            return;
        }
        if (visitState == VisitState.VISITING) {
            state.error("plan.steps.depends_on", "Plan must be a DAG; cycle detected at step: " + stepId);
            return;
        }
        InterpretationPlan.Step step = stepsById.get(stepId);
        if (step == null) {
            return;
        }
        visitStates.put(stepId, VisitState.VISITING);
        if (step.dependsOn() != null) {
            for (Integer dependency : step.dependsOn()) {
                if (stepsById.containsKey(dependency)) {
                    visitStep(dependency, stepsById, visitStates, ordered, state);
                }
            }
        }
        visitStates.put(stepId, VisitState.DONE);
        ordered.add(step);
    }

    private boolean isHighRisk(InterpretationPlan plan,
                               InterpretationPlan.Step step,
                               ToolRegistry toolRegistry) {
        if (plan.intent() != null && HIGH.equals(normalize(plan.intent().riskLevel()))) {
            return true;
        }
        ToolMetadata metadata = toolMetadata(step.toolName(), toolRegistry);
        return metadata != null && HIGH.equals(normalize(metadata.getRiskLevel()));
    }

    private boolean toolExists(String toolName, ToolRegistry toolRegistry, Set<String> availableTools) {
        if (availableTools != null && !availableTools.isEmpty()) {
            return availableTools.stream().anyMatch(available ->
                sameSemanticTool(available, toolName, toolRegistry));
        }
        if (toolRegistry == null || blank(toolName)) {
            return false;
        }
        try {
            if (toolRegistry.hasTool(toolName)) {
                return true;
            }
            Set<String> registeredTools = toolRegistry.getAllToolNames();
            if (registeredTools != null
                && registeredTools.stream().anyMatch(registered ->
                    sameSemanticTool(registered, toolName, toolRegistry))) {
                return true;
            }
        } catch (RuntimeException ignored) {
            // Fall through to metadata-based resolution.
        }
        return toolMetadata(toolName, toolRegistry) != null;
    }

    private boolean sameSemanticTool(String left, String right, ToolRegistry registry) {
        String leftSemantic = semanticToolName(left, registry);
        String rightSemantic = semanticToolName(right, registry);
        return !leftSemantic.isBlank() && leftSemantic.equals(rightSemantic);
    }

    private boolean templatePlaceholderStep(InterpretationPlan plan,
                                            InterpretationPlan.Step step,
                                            Set<String> availableTools,
                                            ToolRegistry toolRegistry) {
        if (plan == null || plan.plan() == null || step == null || step.dependsOn() == null
            || step.dependsOn().isEmpty() || availableTools == null || availableTools.isEmpty()) {
            return false;
        }
        return dependsOnTemplateDiscovery(plan, step, toolRegistry)
            && availableTools.stream().anyMatch(tool -> templateExecutionTool(tool, toolRegistry));
    }

    private boolean runtimeBindableRequiredInput(InterpretationPlan plan,
                                                 InterpretationPlan.Step step,
                                                 String parameterName,
                                                 ToolRegistry toolRegistry) {
        if (plan == null || step == null || blank(parameterName)) {
            return false;
        }
        String key = normalizeField(parameterName);
        // Discovery routing envelopes are protocol state owned by the Runtime, not semantic
        // arguments owned by the planner. InterpretationPlanRuntime always materializes these
        // fields before published-schema compilation and MCP invocation. Treating them as model
        // requirements here makes the preflight validator reject a plan that the executor can
        // deterministically compile (most visibly for the required routing trace).
        if (routingDiscoveryTool(step.toolName(), toolRegistry)
            && RUNTIME_OWNED_DISCOVERY_INPUT_KEYS.contains(key)) {
            return true;
        }
        if (!templateExecutionTool(step.toolName(), toolRegistry)) {
            return false;
        }
        // Publisher policy declares which executor fields Runtime can compile after compatible
        // discovery. A missing planner value is admissible only for those declared fields.
        TemplateWorkflowTool executionTool = workflowTool(step.toolName(), toolRegistry);
        TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executionTool).orElse(null);
        ToolMetadata metadata = toolMetadata(step.toolName(), toolRegistry);
        McpArgumentBindingFieldPolicy fieldPolicy = McpArgumentBindingFieldPolicy.from(metadata);
        if (plugin != null && fieldPolicy != null
            && fieldPolicy.runtimeOwnsExecutionInput(executionTool.protocolFamily(), parameterName)
            && dependsOnCompatibleTemplateDiscovery(plan, step, executionTool, plugin, toolRegistry)) {
            return true;
        }
        if (!"template".equals(key) && !"templateid".equals(key) && !"templatecode".equals(key)) {
            return invocationValue(step.input(), "arguments", "parameters", "params", "target", "executionContext") != null;
        }
        return dependsOnTemplateDiscovery(plan, step, toolRegistry)
            || invocationValue(step.input(), "templateRef", "template_ref", "templateId", "template") != null;
    }

    private boolean dependsOnTemplateDiscovery(InterpretationPlan plan,
                                               InterpretationPlan.Step step,
                                               ToolRegistry toolRegistry) {
        if (plan == null || step == null || step.dependsOn() == null || step.dependsOn().isEmpty()) {
            return false;
        }
        return plan.steps().stream()
            .filter(candidate -> candidate != null && candidate.id() != null && step.dependsOn().contains(candidate.id()))
            .anyMatch(candidate -> candidate.mcpToolAction()
                && templateDiscoveryTool(candidate.toolName(), toolRegistry));
    }

    private boolean dependsOnCompatibleTemplateDiscovery(InterpretationPlan plan,
                                                          InterpretationPlan.Step step,
                                                          TemplateWorkflowTool executionTool,
                                                          TemplateWorkflowPlugin plugin,
                                                          ToolRegistry toolRegistry) {
        if (plan == null || step == null || plugin == null || executionTool == null) {
            return false;
        }
        Map<Integer, InterpretationPlan.Step> stepsById = new LinkedHashMap<>();
        for (InterpretationPlan.Step candidate : plan.steps()) {
            if (candidate != null && candidate.id() != null) {
                stepsById.put(candidate.id(), candidate);
            }
        }
        return plan.steps().stream()
            .filter(Objects::nonNull)
            .filter(candidate -> candidate.mcpToolAction()
                && templateDiscoveryTool(candidate.toolName(), toolRegistry))
            .filter(candidate -> plugin.accepts(
                workflowTool(candidate.toolName(), toolRegistry), executionTool))
            .anyMatch(candidate -> dependsOnTransitively(
                step.id(), candidate.id(), stepsById, new HashSet<>()));
    }

    private boolean templateDiscoveryTool(String toolName, ToolRegistry registry) {
        return workflowRole(toolName, registry) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private boolean routingDiscoveryTool(String toolName, ToolRegistry registry) {
        ToolWorkflowRole role = workflowRole(toolName, registry);
        return role == ToolWorkflowRole.ASSET_DISCOVERY || role == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private boolean templateExecutionTool(String toolName, ToolRegistry registry) {
        return workflowRole(toolName, registry) == ToolWorkflowRole.TEMPLATE_EXECUTION;
    }

    private ToolWorkflowRole workflowRole(String toolName, ToolRegistry registry) {
        ToolWorkflowRole resolved;
        if (registry != null) {
            ToolWorkflowRole role = registry.getWorkflowRole(toolName);
            if (role != null) return role;
            resolved = com.chatchat.common.tool.ToolWorkflowContract.resolveRole(
                toolName, registry.getToolMetadata(toolName));
        } else {
            resolved = com.chatchat.common.tool.ToolWorkflowContract.resolveRole(toolName, null);
        }
        if (resolved != ToolWorkflowRole.DIRECT) return resolved;
        RuntimeSemanticPolicy policy = semanticPolicy(registry);
        if (policy.hasRole(toolName, "ASSET_DISCOVERY")) return ToolWorkflowRole.ASSET_DISCOVERY;
        if (policy.hasRole(toolName, "TEMPLATE_DISCOVERY")) return ToolWorkflowRole.TEMPLATE_DISCOVERY;
        if (policy.hasRole(toolName, "SQL_EXECUTE") || policy.hasRole(toolName, "SHELL_EXECUTE")
            || policy.hasRole(toolName, "HTTP_EXECUTE") || policy.hasRole(toolName, "API_EXECUTE")
            || policy.hasRole(toolName, "PYTHON_EXECUTE")) return ToolWorkflowRole.TEMPLATE_EXECUTION;
        return resolved;
    }

    private RuntimeSemanticPolicy semanticPolicy(ToolRegistry registry) {
        RuntimeSemanticPolicy published = registry == null ? null : registry.runtimeSemanticPolicy();
        return published == null || published == RuntimeSemanticPolicy.empty()
            ? FALLBACK_SEMANTIC_POLICY : published;
    }

    private String semanticToolName(String toolName, ToolRegistry registry) {
        return semanticPolicy(registry).canonicalToolName(toolName);
    }

    private ToolMetadata toolMetadata(String toolName, ToolRegistry toolRegistry) {
        if (toolRegistry == null || blank(toolName)) {
            return null;
        }
        try {
            return toolRegistry.getToolMetadata(toolName);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private Set<String> normalizedSet(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new HashSet<>();
        for (String value : values) {
            String key = normalize(value);
            if (!key.isBlank()) {
                normalized.add(key);
            }
        }
        return normalized;
    }

    private boolean containsTool(Set<String> toolNames, String toolName) {
        if (toolNames == null || toolNames.isEmpty() || blank(toolName)) {
            return false;
        }
        return toolNames.contains(normalize(toolName));
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private enum VisitState {
        VISITING,
        DONE
    }

    private static final class ValidationState {
        private final List<ValidationIssue> errors = new ArrayList<>();
        private final List<ValidationIssue> warnings = new ArrayList<>();
        private final List<ValidationIssue> approvalRequests = new ArrayList<>();

        private void error(String path, String message) {
            errors.add(new ValidationIssue("error", path, message));
        }

        private void warning(String path, String message) {
            warnings.add(new ValidationIssue("warning", path, message));
        }

        private void approval(String path, String message) {
            approvalRequests.add(new ValidationIssue("approval_required", path, message));
        }

        private boolean hasErrors() {
            return !errors.isEmpty();
        }

        private ValidationResult result(List<InterpretationPlan.Step> orderedSteps) {
            return new ValidationResult(
                errors.isEmpty(),
                errors.isEmpty() && approvalRequests.isEmpty(),
                !approvalRequests.isEmpty(),
                List.copyOf(errors),
                List.copyOf(warnings),
                List.copyOf(approvalRequests),
                orderedSteps == null ? List.of() : List.copyOf(orderedSteps)
            );
        }
    }

    public record ValidationIssue(
        String severity,
        String path,
        String message
    ) {
    }

    public record ValidationResult(
        boolean valid,
        boolean executable,
        boolean approvalRequired,
        List<ValidationIssue> errors,
        List<ValidationIssue> warnings,
        List<ValidationIssue> approvalRequests,
        List<InterpretationPlan.Step> orderedSteps
    ) {
        public List<ValidationIssue> issues() {
            List<ValidationIssue> issues = new ArrayList<>();
            issues.addAll(errors == null ? List.of() : errors);
            issues.addAll(warnings == null ? List.of() : warnings);
            issues.addAll(approvalRequests == null ? List.of() : approvalRequests);
            return Collections.unmodifiableList(issues);
        }
    }
}
