package com.chatchat.chat.interaction.service;

import com.chatchat.agents.orchestration.BusinessExecutionMode.Reason;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.common.mcp.catalog.McpToolCatalogQueryPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Resolves runtime tool policy before the agent loop starts.
 */
@Component
public class AgentToolPolicyResolver {


    private final ToolRegistry toolRegistry;
    private final SkillCatalogService skillCatalogService;
    private final McpToolCatalogQueryPort mcpToolCatalog;
    private final McpToolCandidateRetriever candidateRetriever;
    private final AgentToolIntentBindingRepository intentBindings;

    public AgentToolPolicyResolver(ToolRegistry toolRegistry, SkillCatalogService skillCatalogService,
                                   McpToolCatalogQueryPort mcpToolCatalog) {
        this(toolRegistry, skillCatalogService, mcpToolCatalog, (McpToolCandidateRetriever) null, null);
    }

    @Autowired
    public AgentToolPolicyResolver(ToolRegistry toolRegistry, SkillCatalogService skillCatalogService,
                                   McpToolCatalogQueryPort mcpToolCatalog,
                                   ObjectProvider<McpToolCandidateRetriever> retrieverProvider,
                                   ObjectProvider<AgentToolIntentBindingRepository> bindingsProvider) {
        this(toolRegistry, skillCatalogService, mcpToolCatalog,
            retrieverProvider.getIfAvailable(), bindingsProvider.getIfAvailable());
    }

    AgentToolPolicyResolver(ToolRegistry toolRegistry, SkillCatalogService skillCatalogService,
                            McpToolCatalogQueryPort mcpToolCatalog,
                            McpToolCandidateRetriever candidateRetriever) {
        this(toolRegistry, skillCatalogService, mcpToolCatalog, candidateRetriever, null);
    }

    AgentToolPolicyResolver(ToolRegistry toolRegistry, SkillCatalogService skillCatalogService,
                            McpToolCatalogQueryPort mcpToolCatalog,
                            McpToolCandidateRetriever candidateRetriever,
                            AgentToolIntentBindingRepository intentBindings) {
        this.toolRegistry = toolRegistry;
        this.skillCatalogService = skillCatalogService;
        this.mcpToolCatalog = mcpToolCatalog;
        this.candidateRetriever = candidateRetriever;
        this.intentBindings = intentBindings;
    }

    /**
     * Resolves the resolve.
     *
     * @param request the request value
     * @param skill the skill value
     * @return the resolved resolve
     */
    public ToolPolicy resolve(InteractionRequest request, SkillDefinition skill) {
        List<String> availableTools = request.getAvailableTools();
        if (availableTools == null || availableTools.isEmpty()) {
            availableTools = discoverDefaultTools(request.getSkillId());
        }
        availableTools = normalizeToolNames(availableTools);

        long registryRevision = toolRegistry.getRevision();
        WorkflowToolResolution initialWorkflowTools = resolveRequiredWorkflowTools(skill, availableTools);

        List<ToolIntentSpec> requestedIntents = resolveRequestedIntents(request);
        List<ToolActivation> activations = new ArrayList<>();
        activations.addAll(resolveToolActivations(requestedIntents, skill));
        List<String> activatedRequiredTools = activations.stream()
            .map(ToolActivation::localToolName)
            .distinct()
            .toList();
        List<String> initialRequiredTools = mergeToolNames(initialWorkflowTools.requiredTools(), activatedRequiredTools);
        availableTools = mergeRequestedTools(availableTools, initialRequiredTools, requestedIntents);
        ToolSelection initialSelection = selectRelevantTools(request, skill, availableTools, initialRequiredTools);
        // Local registration can complete while the catalog/authorization query is in flight.
        // Reconcile once against the new revision instead of publishing stale missing-tool gaps.
        boolean registrationChanged = registryRevision != toolRegistry.getRevision();
        WorkflowToolResolution workflowTools = registrationChanged
            ? resolveRequiredWorkflowTools(skill, availableTools) : initialWorkflowTools;
        List<String> requiredTools = mergeToolNames(workflowTools.requiredTools(), activatedRequiredTools);
        ToolSelection selected = registrationChanged
            ? selectRelevantTools(request, skill, availableTools, requiredTools) : initialSelection;
        ToolSelection selection = withPublishedExecutors(request, selected);
        List<String> effectiveRequiredTools = requiredTools.stream()
            .filter(selection.availableTools()::contains).toList();
        List<ToolActivation> effectiveActivations = activations.stream()
            .filter(activation -> selection.availableTools().contains(activation.localToolName()))
            .toList();
        boolean hasMcpBinding = hasMcpBinding(skill);
        Map<String, String> skippedToolReasons = new LinkedHashMap<>(workflowTools.skippedToolReasons());
        skippedToolReasons.putAll(selection.skippedToolReasons());
        // Authorization narrows executable tools, not the workflow's obligations.
        // Keep missing required capabilities separate from the permitted execution list.
        Map<String, String> requiredCapabilityGaps = new LinkedHashMap<>(workflowTools.skippedToolReasons());
        requiredTools.stream().filter(tool -> !selection.availableTools().contains(tool))
            .forEach(tool -> requiredCapabilityGaps.put(tool,
                skippedToolReasons.getOrDefault(tool, "required capability is unavailable")));
        List<String> optionalTools = selection.availableTools().stream()
            .filter(tool -> effectiveRequiredTools.stream().noneMatch(required -> required.equalsIgnoreCase(tool)))
            .toList();

        return new ToolPolicy(
            selection.availableTools(),
            effectiveRequiredTools,
            optionalTools,
            hasMcpBinding,
            !effectiveRequiredTools.isEmpty(),
            effectiveActivations.stream().map(ToolActivation::intentName).toList(),
            selection.selectedCandidateTools(),
            skippedToolReasons,
            mergeToolNames(workflowTools.autoAddedTools(),selection.availableTools().stream()
                .filter(name -> !selected.availableTools().contains(name)).toList()),
            requiredCapabilityGaps
        );
    }

    /** A published fixed discovery group carries its declared execution protocol,
     * not permission to execute arbitrary templates. Database authorization and
     * Runtime/MCP candidate admission still apply to the dependency itself. */
    private ToolSelection withPublishedExecutors(InteractionRequest request,ToolSelection selected) {
        var catalog=mcpToolCatalog.registeredTools();
        var byName=new LinkedHashMap<String,McpToolCatalogQueryPort.RegisteredTool>();
        catalog.forEach(tool->byName.put(tool.localToolName(),tool));
        var names=new LinkedHashSet<>(selected.availableTools());
        var skipped=new LinkedHashMap<>(selected.skippedToolReasons());
        var plugins=com.chatchat.agents.runtime.plan.template.TemplateWorkflowPluginRegistry.load();
        for(String name:selected.availableTools()) {
            var provider=byName.get(name);var metadata=toolRegistry.getToolMetadata(name);
            if(provider==null||com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(metadata).isEmpty())continue;
            var attributes=com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.publisher(metadata);
            var route=com.chatchat.common.mcp.capability.McpDynamicCapabilityRoute.fromToolMetadata(attributes).orElse(null);
            if(route==null)continue;
            var discovery=new com.chatchat.agents.runtime.plan.template.TemplateWorkflowTool(name,ToolWorkflowRole.TEMPLATE_DISCOVERY,
                ToolWorkflowContract.declaredProtocolFamily(metadata).orElse(null),
                com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetType(metadata),route.parentToolName());
            for(var candidate:catalog) {
                if(names.contains(candidate.localToolName())||!provider.serviceId().equals(candidate.serviceId())||!toolRegistry.hasTool(candidate.localToolName()))continue;
                var executor=toolRegistry.getToolMetadata(candidate.localToolName());
                if(ToolWorkflowContract.resolveRole(candidate.localToolName(),executor)!=ToolWorkflowRole.TEMPLATE_EXECUTION)continue;
                var extra=com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.publisher(executor);
                if(!route.parentToolName().equals(extra.get("templateDiscoveryTool")))continue;
                var descriptor=new com.chatchat.agents.runtime.plan.template.TemplateWorkflowTool(candidate.localToolName(),ToolWorkflowRole.TEMPLATE_EXECUTION,
                    ToolWorkflowContract.declaredProtocolFamily(executor).orElse(null),
                    com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetType(executor));
                var plugin=plugins.resolve(descriptor).orElse(null);
                if(plugin==null||!plugin.accepts(discovery,descriptor))continue;
                if(candidateRetriever!=null&&!candidateRetriever.retrieve(request,List.of(candidate.localToolName()),1).allowedNames().contains(candidate.localToolName())) {
                    skipped.put(candidate.localToolName(),"Publisher-declared executor is not enabled or authorized in the database");continue;
                }
                names.add(candidate.localToolName());
            }
        }
        return new ToolSelection(List.copyOf(names),mergeToolNames(selected.selectedCandidateTools(),names.stream().filter(name->!selected.availableTools().contains(name)).toList()),skipped);
    }

    /**
     * Performs the discover default tools operation.
     *
     * @param skillId the skill id value
     * @return the operation result
     */
    public DiscoveryToolPolicy resolveTemplateDiscovery(InteractionRequest request, SkillDefinition skill) {
        List<String> bound = normalizeToolNames(resolve(request, skill).availableTools());
        List<String> candidates = bound.stream().filter(name -> {
            ToolMetadata meta = toolRegistry.getToolMetadata(name);
            return meta != null && meta.isUserVisible() && meta.isAgentCompatible()
                && "active".equalsIgnoreCase(meta.getPublicationStatus())
                && "read".equalsIgnoreCase(meta.getOperationType())
                && ToolWorkflowContract.resolveRole(name, meta) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
        }).toList();
        return new DiscoveryToolPolicy(candidates, bound.size(), candidates.size());
    }

    public record DiscoveryToolPolicy(List<String> availableTools, int boundToolCount, int eligibleToolCount) {}

    /** Immutable entry view; execution still resolves and authorizes tools independently. */
    public WorkflowEntryPlan planningSnapshot(InteractionRequest request, SkillDefinition skill) {
        if (!hasSelectedCapabilities(request, skill))
            return WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.DIRECT_ANSWER, "NO_SELECTED_CAPABILITIES");
        List<ToolMetadata> selected = selectedPlanningMetadata(request, skill);
        boolean governed = !workflowSteps(skill).isEmpty()
            || skill != null && skill.defaultDataAsset() != null && Boolean.TRUE.equals(skill.defaultDataAsset().enabled())
            || selected.stream().anyMatch(meta -> {
                var role = ToolWorkflowContract.declaredRole(meta).orElse(ToolWorkflowRole.DIRECT);
                String purpose = com.chatchat.common.tool.ToolDataType.declared(meta);
                return role == ToolWorkflowRole.TEMPLATE_DISCOVERY || role == ToolWorkflowRole.TEMPLATE_EXECUTION
                    || Set.of("TEMPLATE_QUERY", "DATA_FETCH", "ACTION_EXECUTION").contains(purpose == null ? "" : purpose);
            });
        List<Map<String, Object>> purposes = selected.stream().limit(64).map(meta -> {
            String purpose = com.chatchat.common.tool.ToolDataType.declared(meta);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tool", meta.getId() == null ? "" : meta.getId());
            item.put("data_type", purpose == null ? "UNKNOWN" : purpose.substring(0, Math.min(200, purpose.length())));
            String description = meta.getDescription();
            item.put("description", description == null ? "" : description.substring(0, Math.min(500, description.length())));
            return item;
        }).toList();
        if (governed && !normalizeToolNames(request.getAvailableTools()).isEmpty() && selected.stream().anyMatch(meta ->
                com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(meta).isPresent())) {
            ToolPolicy policy = resolve(request, skill);
            if (!policy.requiredTools().isEmpty() && policy.requiredCapabilityGaps().isEmpty()
                && new com.chatchat.agents.runtime.plan.template.PublishedDataAcquisitionPlanner(toolRegistry)
                    .compile(request.getQuery(), policy.availableTools(), policy.requiredTools()) != null) {
                return new WorkflowEntryPlan(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME,
                    "COMPILED_REQUIRED_DATA_WORKFLOW", purposes);
            }
        }
        return new WorkflowEntryPlan(governed ? WorkflowEntryPlan.Owner.GOVERNED_RUNTIME : WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS,
            governed ? "DECLARED_EXECUTION_CONTRACT" : "SEMANTIC_WORKFLOW_SELECTION", purposes);
    }

    private List<ToolMetadata> selectedPlanningMetadata(InteractionRequest request, SkillDefinition skill) {
        Map<String, List<String>> byService = new LinkedHashMap<>();
        mcpToolCatalog.registeredTools().forEach(tool -> byService.computeIfAbsent(tool.serviceId(), ignored -> new ArrayList<>())
            .add(tool.localToolName()));
        List<String> bound = normalizeToolNames(skillCatalogService.resolveTools(skill, agentVisibleToolNames(), byService));
        List<String> requested = normalizeToolNames(request.getAvailableTools());
        return bound.stream().filter(name -> requested.isEmpty() || requested.contains(name))
            .map(toolRegistry::getToolMetadata).filter(java.util.Objects::nonNull)
            .filter(meta -> meta.isAgentCompatible() && meta.isUserVisible()
                && "active".equalsIgnoreCase(meta.getPublicationStatus())).toList();
    }

    private List<String> discoverDefaultTools(String skillId) {
        Map<String, List<String>> mcpToolsByServiceId = new LinkedHashMap<>();
        mcpToolCatalog.registeredTools().forEach(tool ->
            mcpToolsByServiceId.computeIfAbsent(tool.serviceId(), ignored -> new ArrayList<>())
                .add(tool.localToolName())
        );
        return skillCatalogService.resolveTools(skillId, agentVisibleToolNames(), mcpToolsByServiceId);
    }

    /**
     * Performs the agent visible tool names operation.
     *
     * @return the operation result
     */
    private List<String> agentVisibleToolNames() {
        return toolRegistry.getAllToolNames().stream()
            .filter(this::isAgentVisibleTool)
            .sorted()
            .toList();
    }

    /**
     * Returns whether is agent visible tool.
     *
     * @param toolName the tool name value
     * @return whether the condition is satisfied
     */
    private boolean isAgentVisibleTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        ToolMetadata metadata = toolRegistry.getToolMetadata(toolName);
        return metadata == null || (metadata.isAgentCompatible() && metadata.isUserVisible());
    }

    /**
     * Returns whether is document workflow requested.
     *
     * @param request the request value
     * @param skill the skill value
     * @return whether the condition is satisfied
     */
    /**
     * Performs the with available tool operation.
     *
     * @param availableTools the available tools value
     * @param toolName the tool name value
     * @return the operation result
     */
    private WorkflowToolResolution resolveRequiredWorkflowTools(SkillDefinition skill, List<String> availableTools) {
        List<Map<String, Object>> steps = workflowSteps(skill);
        if (steps.isEmpty()) {
            return new WorkflowToolResolution(List.of(), List.of(), Map.of());
        }
        List<McpToolCatalogQueryPort.RegisteredTool> registeredTools = mcpToolCatalog.registeredTools();
        LinkedHashSet<String> requiredTools = new LinkedHashSet<>();
        LinkedHashSet<String> autoAddedTools = new LinkedHashSet<>();
        Map<String, String> skipped = new LinkedHashMap<>();
        List<String> normalizedAvailableTools = normalizeToolNames(availableTools);

        for (Map<String, Object> step : steps) {
            if (step == null || !workflowStepRequired(step)) {
                continue;
            }
            String configuredTool = firstText(step.get("tool"), step.get("toolName"));
            if (configuredTool == null || configuredTool.isBlank()) {
                continue;
            }
            String localTool = resolveWorkflowLocalTool(configuredTool, registeredTools);
            if (localTool == null) {
                skipped.put(configuredTool, "required workflow tool is not registered in MCP registry");
                continue;
            }
            if (!normalizedAvailableTools.contains(localTool)) {
                skipped.put(configuredTool, "required workflow tool is not bound/available for this Agent");
                continue;
            }
            requiredTools.add(localTool);
        }
        return new WorkflowToolResolution(
            new ArrayList<>(requiredTools),
            new ArrayList<>(autoAddedTools),
            skipped
        );
    }

    private List<Map<String, Object>> workflowSteps(SkillDefinition skill) {
        if (skill == null || skill.workflowConfig() == null || skill.workflowConfig().isEmpty()) {
            return List.of();
        }
        Object workflow = skill.workflowConfig().get("mcpWorkflow");
        if (workflow == null) {
            workflow = skill.workflowConfig().get("steps");
        }
        if (workflow == null) {
            workflow = skill.workflowConfig();
        }
        if (workflow instanceof List<?> list) {
            return list.stream()
                .filter(Map.class::isInstance)
                .map(item -> mapOf(item))
                .toList();
        }
        if (workflow instanceof Map<?, ?> map) {
            Object nested = map.get("mcpWorkflow");
            if (nested == null) {
                nested = map.get("steps");
            }
            if (nested instanceof List<?> list) {
                return list.stream()
                    .filter(Map.class::isInstance)
                    .map(item -> mapOf(item))
                    .toList();
            }
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mapOf(Object value) {
        return (Map<String, Object>) value;
    }

    private boolean workflowStepRequired(Map<String, Object> step) {
        Object required = step.get("required");
        if (required == null) {
            return false;
        }
        if (required instanceof Boolean bool) {
            return bool;
        }
        return Boolean.parseBoolean(String.valueOf(required));
    }

    private String resolveWorkflowLocalTool(String configuredTool,
                                            List<McpToolCatalogQueryPort.RegisteredTool> registeredTools) {
        String normalized = normalizeToolName(configuredTool);
        if (normalized.isBlank()) {
            return null;
        }
        if (toolRegistry.hasTool(configuredTool)) {
            return configuredTool.trim();
        }
        if (registeredTools == null || registeredTools.isEmpty()) {
            return null;
        }
        for (McpToolCatalogQueryPort.RegisteredTool registeredTool : registeredTools) {
            if (registeredTool == null || !toolRegistry.hasTool(registeredTool.localToolName())) {
                continue;
            }
            if (normalized.equals(normalizeToolName(registeredTool.localToolName()))
                || normalized.equals(normalizeToolName(registeredTool.remoteToolName()))) {
                return registeredTool.localToolName();
            }
        }
        return null;
    }

    /**
     * Returns whether is available tool.
     *
     * @param availableTools the available tools value
     * @param toolName the tool name value
     * @return whether the condition is satisfied
     */
    private boolean isAvailableTool(List<String> availableTools, String toolName) {
        return availableTools != null && availableTools.contains(toolName);
    }

    /**
     * Resolves the requested intents.
     *
     * @param request the request value
     * @return the resolved requested intents
     */
    private List<ToolIntentSpec> resolveRequestedIntents(InteractionRequest request) {
        if (intentBindings == null) return List.of();
        return intentBindings.findByEnabledTrueOrderByInputKeyAsc().stream()
            .map(binding -> new ToolIntentSpec(binding.getInputKey(), binding.getRequestedToolName(),
                binding.getRemoteToolName(), binding.getLocalToolNameSuffix()))
            .filter(spec -> isIntentRequested(request, spec.inputKey()))
            .toList();
    }

    /**
     * Resolves the tool activations.
     *
     * @param requestedIntents the requested intents value
     * @param skill the skill value
     * @return the resolved tool activations
     */
    private List<ToolActivation> resolveToolActivations(List<ToolIntentSpec> requestedIntents, SkillDefinition skill) {
        if (requestedIntents == null || requestedIntents.isEmpty()) {
            return List.of();
        }
        List<ToolActivation> activations = new ArrayList<>();
        for (ToolIntentSpec spec : requestedIntents) {
            resolveMcpTool(spec).stream()
                .filter(localToolName -> spec.remoteToolName().isBlank()
                    || isToolEnabledForSkill(skill, localToolName))
                .findFirst()
                .ifPresent(localToolName -> activations.add(new ToolActivation(
                    spec.inputKey(),
                    spec.requestedToolName(),
                    localToolName
                )));
        }
        return activations;
    }

    /**
     * Resolves the mcp tool.
     *
     * @param spec the spec value
     * @return the resolved mcp tool
     */
    private List<String> resolveMcpTool(ToolIntentSpec spec) {
        if (spec.remoteToolName().isBlank()) {
            return toolRegistry.hasTool(spec.requestedToolName())
                ? List.of(spec.requestedToolName()) : List.of();
        }
        return mcpToolCatalog.registeredTools().stream()
            .filter(tool -> matchesMcpToolIntent(tool, spec))
            .map(McpToolCatalogQueryPort.RegisteredTool::localToolName)
            .filter(toolRegistry::hasTool)
            .sorted()
            .toList();
    }

    /**
     * Returns whether matches mcp tool intent.
     *
     * @param tool the tool value
     * @param spec the spec value
     * @return whether the condition is satisfied
     */
    private boolean matchesMcpToolIntent(McpToolCatalogQueryPort.RegisteredTool tool, ToolIntentSpec spec) {
        if (tool == null || spec == null) {
            return false;
        }
        String remoteToolName = tool.remoteToolName();
        if (remoteToolName != null && spec.remoteToolName().equalsIgnoreCase(remoteToolName.trim())) {
            return true;
        }
        String localToolName = tool.localToolName();
        return localToolName != null
            && localToolName.toLowerCase(Locale.ROOT).endsWith(spec.localToolNameSuffix());
    }

    /**
     * Returns whether is tool enabled for skill.
     *
     * @param skill the skill value
     * @param toolName the tool name value
     * @return whether the condition is satisfied
     */
    private boolean isToolEnabledForSkill(SkillDefinition skill, String toolName) {
        if (skill == null || toolName == null || toolName.isBlank()) {
            return false;
        }
        if (skill.boundMcpToolNames() != null && skill.boundMcpToolNames().stream()
            .anyMatch(boundToolName -> toolName.equals(boundToolName))) {
            return true;
        }
        return skill.toolConfigs() != null && skill.toolConfigs().stream()
            .anyMatch(config -> config != null
                && (config.enabled() == null || config.enabled())
                && toolName.equals(config.toolName()));
    }

    /**
     * Performs the merge requested tools operation.
     *
     * @param tools the tools value
     * @param requiredTools the required tools value
     * @param requestedIntents the requested intents value
     * @return the operation result
     */
    private List<String> mergeRequestedTools(List<String> tools,
                                             List<String> requiredTools,
                                             List<ToolIntentSpec> requestedIntents) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (requiredTools != null && !requiredTools.isEmpty()) {
            merged.addAll(requiredTools);
        }
        LinkedHashSet<String> requestedToolNames = new LinkedHashSet<>();
        if (requestedIntents != null) {
            requestedIntents.stream()
                .map(ToolIntentSpec::requestedToolName)
                .forEach(requestedToolNames::add);
        }
        if (tools != null) {
            for (String tool : tools) {
                if (requestedToolNames.contains(tool)) {
                    continue;
                }
                merged.add(tool);
            }
        }
        return new ArrayList<>(merged);
    }

    /**
     * Returns whether is intent requested.
     *
     * @param request the request value
     * @param inputKey the input key value
     * @return whether the condition is satisfied
     */
    private boolean isIntentRequested(InteractionRequest request, String inputKey) {
        if (request == null || request.getToolInput() == null) {
            return false;
        }
        Object value = request.getToolInput().get(inputKey);
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    /**
     * Performs the select relevant tools operation.
     *
     * @param request the request value
     * @param skill the skill value
     * @param availableTools the available tools value
     * @param requiredTools the required tools value
     * @return the operation result
     */
    private ToolSelection selectRelevantTools(InteractionRequest request,
                                              SkillDefinition skill,
                                              List<String> availableTools,
                                              List<String> requiredTools) {
        List<String> normalizedTools = normalizeToolNames(availableTools);
        if (normalizedTools.isEmpty()) {
            return new ToolSelection(List.of(), List.of(), Map.of());
        }

        LinkedHashSet<String> required = new LinkedHashSet<>(normalizeToolNames(requiredTools));
        Set<String> registeredMcpToolNames = new LinkedHashSet<>();
        mcpToolCatalog.registeredTools().forEach(tool -> registeredMcpToolNames.add(tool.localToolName()));

        if (candidateRetriever != null && request != null) {
            McpToolCandidateRetriever.Selection db = candidateRetriever.retrieve(
                request, normalizedTools, normalizedTools.size());
            if (normalizedTools.stream().anyMatch(tool -> isMcpToolName(tool, registeredMcpToolNames))) {
                Map<String, String> skipped = new LinkedHashMap<>();
                LinkedHashSet<String> selected = new LinkedHashSet<>();
                required.stream().filter(tool -> !isMcpToolName(tool, registeredMcpToolNames)
                    || db.allowedNames().contains(tool)).forEach(selected::add);
                db.rankedNames().stream().filter(db.allowedNames()::contains)
                    .forEach(selected::add);
                normalizedTools.stream()
                    .filter(tool -> !isMcpToolName(tool, registeredMcpToolNames))
                    .forEach(selected::add);
                normalizedTools.stream()
                    .filter(tool -> isMcpToolName(tool, registeredMcpToolNames))
                    .filter(tool -> !selected.contains(tool))
                    .forEach(tool -> skipped.put(tool, db.managedNames().contains(tool)
                        && !db.allowedNames().contains(tool)
                        ? "MCP tool is not enabled or authorized in the database"
                        : "MCP tool was outside the bounded relevance selection"));
                return new ToolSelection(new ArrayList<>(selected),
                    selected.stream().filter(tool -> isMcpToolName(tool, registeredMcpToolNames)).toList(), skipped);
            }
        }

        List<ScoredTool> scoredMcpTools = normalizedTools.stream()
            .filter(toolName -> isMcpToolName(toolName, registeredMcpToolNames))
            .filter(toolName -> !required.contains(toolName))
            .map(toolName -> new ScoredTool(toolName, scoreToolForQuery(toolName, request == null ? null : request.getQuery())))
            .filter(scored -> scored.score() > 0)
            .sorted(Comparator
                .comparingInt(ScoredTool::score)
                .reversed()
                .thenComparing(ScoredTool::toolName))
            .toList();

        Set<String> selectedMcpTools = scoredMcpTools.stream()
            .map(ScoredTool::toolName)
            .collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll);

        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        required.stream()
            .filter(normalizedTools::contains)
            .forEach(ordered::add);
        selectedMcpTools.forEach(ordered::add);

        // Query scoring is a model-facing ranking hint, not an authorization filter. Keeping the
        // complete bound set visible is essential for cross-domain plans: lexical top-k must not
        // erase an optional capability before the model can assess its semantic contribution.
        normalizedTools.forEach(ordered::add);

        Map<String, String> skipped = new LinkedHashMap<>();

        List<String> selectedCandidates = new ArrayList<>(required);
        // Limit only the ranking hint. Never truncate the authorized set or required tools.
        var routing = skill == null ? null : skill.routingSettings();
        Integer limit = routing == null || !Boolean.TRUE.equals(routing.smartSelectionEnabled())
            ? null : routing.maxRelevantMcpTools();
        selectedMcpTools.stream()
            .filter(toolName -> !selectedCandidates.contains(toolName))
            .limit(limit == null || limit <= 0 ? Long.MAX_VALUE : Math.max(0, limit - required.size()))
            .forEach(selectedCandidates::add);
        return new ToolSelection(new ArrayList<>(ordered), selectedCandidates, skipped);
    }

    /**
     * Performs the score tool for query operation.
     *
     * @param toolName the tool name value
     * @param query the query value
     * @return the operation result
     */
    private int scoreToolForQuery(String toolName, String query) {
        List<String> terms = queryTerms(query);
        if (terms.isEmpty()) {
            return 0;
        }
        String searchable = searchableToolText(toolName);
        if (searchable.isBlank()) {
            return 0;
        }
        int score = 0;
        String normalizedQuery = normalizeSearchText(query);
        if (!normalizedQuery.isBlank() && searchable.contains(normalizedQuery)) {
            score += 8;
        }
        for (String term : terms) {
            if (searchable.contains(term)) {
                score += term.length() >= 4 ? 3 : 2;
            }
        }
        return score;
    }

    /**
     * Searches the able tool text.
     *
     * @param toolName the tool name value
     * @return the operation result
     */
    private String searchableToolText(String toolName) {
        StringBuilder text = new StringBuilder();
        appendSearchText(text, toolName);
        ToolMetadata metadata = toolRegistry.getToolMetadata(toolName);
        if (metadata != null) {
            appendSearchText(text, metadata.getTitle());
            appendSearchText(text, metadata.getDescription());
            appendSearchText(text, metadata.getAuthor());
            appendSearchText(text, metadata.getCategories());
            appendSearchText(text, metadata.getTags());
            if (metadata.getMetadata() != null) {
                appendSearchText(text, metadata.getMetadata().get("remoteToolName"));
                appendSearchText(text, metadata.getMetadata().get("serviceId"));
            }
        }
        return normalizeSearchText(text.toString());
    }

    /**
     * Appends the search text.
     *
     * @param text the text value
     * @param value the value value
     */
    private void appendSearchText(StringBuilder text, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                appendSearchText(text, item);
            }
            return;
        }
        text.append(' ').append(value);
    }

    /**
     * Queries the terms.
     *
     * @param query the query value
     * @return the operation result
     */
    private List<String> queryTerms(String query) {
        String normalized = normalizeSearchText(query);
        if (normalized.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        for (String token : normalized.split("[^a-z0-9\\u4e00-\\u9fa5]+")) {
            if (token.length() >= 2) {
                terms.add(token);
                if (containsCjk(token) && token.length() > 4) {
                    for (int i = 0; i <= token.length() - 2; i++) {
                        terms.add(token.substring(i, i + 2));
                    }
                }
            }
        }
        return new ArrayList<>(terms);
    }

    /**
     * Returns whether contains cjk.
     *
     * @param value the value value
     * @return whether the condition is satisfied
     */
    private boolean containsCjk(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= '\u4e00' && ch <= '\u9fa5') {
                return true;
            }
        }
        return false;
    }

    /**
     * Normalizes the search text.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeSearchText(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    /**
     * Returns whether has text.
     *
     * @param value the value value
     * @return whether the condition is satisfied
     */
    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Normalizes the tool names.
     *
     * @param tools the tools value
     * @return the operation result
     */
    private List<String> normalizeToolNames(List<String> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        return tools.stream()
            .filter(tool -> tool != null && !tool.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
    }

    private List<String> mergeToolNames(List<String> first, List<String> second) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        normalizeToolNames(first).forEach(merged::add);
        normalizeToolNames(second).forEach(merged::add);
        return new ArrayList<>(merged);
    }

    private String normalizeToolName(String toolName) {
        return toolName == null || toolName.isBlank()
            ? ""
            : toolName.trim().toLowerCase(Locale.ROOT);
    }

    private String firstText(Object first, Object second) {
        String firstValue = first == null ? null : String.valueOf(first).trim();
        if (firstValue != null && !firstValue.isBlank()) {
            return firstValue;
        }
        String secondValue = second == null ? null : String.valueOf(second).trim();
        return secondValue == null || secondValue.isBlank() ? null : secondValue;
    }

    /**
     * Returns whether is mcp tool name.
     *
     * @param toolName the tool name value
     * @param registeredMcpToolNames the registered mcp tool names value
     * @return whether the condition is satisfied
     */
    private boolean isMcpToolName(String toolName, Set<String> registeredMcpToolNames) {
        return toolName != null
            && (toolName.startsWith("mcp_")
            || (registeredMcpToolNames != null && registeredMcpToolNames.contains(toolName)));
    }

    /**
     * Returns whether has mcp binding.
     *
     * @param skill the skill value
     * @return whether the condition is satisfied
     */
    public static boolean hasSelectedCapabilities(InteractionRequest request, SkillDefinition skill) {
        if (request != null && hasNames(request.getAvailableTools())) return true;
        if (request != null && request.getToolInput() != null
            && request.getToolInput().values().stream()
                .anyMatch(value -> Boolean.parseBoolean(String.valueOf(value)))) return true;
        return hasMcpBinding(skill) || skill != null && (hasNames(skill.preferredToolPrefixes())
            || hasNames(skill.boundDocumentIds()) || hasNames(skill.boundDocumentTags())
            || skill.workflowConfig() != null && java.util.stream.Stream.of("mcpWorkflow", "steps")
                .anyMatch(key -> skill.workflowConfig().get(key) instanceof List<?> steps && !steps.isEmpty()
                    || skill.workflowConfig().get(key) instanceof Map<?, ?> workflow && !workflow.isEmpty())
            || skill.defaultDataAsset() != null && Boolean.TRUE.equals(skill.defaultDataAsset().enabled()));
    }

    private static boolean hasNames(List<String> names) {
        return names != null && names.stream().anyMatch(name -> name != null && !name.isBlank());
    }

    public static boolean hasMcpBinding(SkillDefinition skill) {
        if (skill == null) {
            return false;
        }
        if (hasNames(skill.boundMcpServiceIds())) {
            return true;
        }
        if (hasNames(skill.boundMcpToolNames())) {
            return true;
        }
        return skill.toolConfigs() != null && skill.toolConfigs().stream()
            .anyMatch(config -> config != null
                && (config.enabled() == null || config.enabled())
                && config.toolName() != null
                && !config.toolName().isBlank());
    }

    public boolean autonomousCatalog(InteractionRequest request, SkillDefinition skill, ToolPolicy policy) {
        return catalogDecision(request,skill,policy) == Reason.NATIVE_ELIGIBLE;
    }

    public Reason catalogDecision(InteractionRequest request, SkillDefinition skill, ToolPolicy policy) {
        if (skill == null || !policy.hasMcpBinding()) return Reason.NO_AUTHORIZED_CATALOG;
        if (!workflowSteps(skill).isEmpty()
                || skill.workflowConfig() != null && Boolean.TRUE.equals(skill.workflowConfig().get("enabled")))
            return Reason.FIXED_WORKFLOW;
        if (!policy.requiredCapabilityGaps().isEmpty()) return Reason.MISSING_CAPABILITY;
        if (!policy.requiredTools().isEmpty()) return Reason.REQUIRED_TOOL;
        if (hasNames(request.getAvailableTools())
                || request.getToolName() != null && !request.getToolName().isBlank()) return Reason.REQUEST_TOOL_SCOPE;
        if (skill.defaultDataAsset() != null && Boolean.TRUE.equals(skill.defaultDataAsset().enabled()))
            return Reason.DEFAULT_ASSET;
        return policy.availableTools().stream().anyMatch(name -> {
            var tool = toolRegistry.getToolMetadata(name);
            return tool != null && ToolWorkflowContract.resolveRole(name, tool) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
        }) ? Reason.NATIVE_ELIGIBLE : Reason.NO_TEMPLATE_DISCOVERY;
    }

    public boolean isInteractiveBrowser(ToolPolicy policy, SkillDefinition skill) {
        if (policy.availableTools().isEmpty() || !policy.hasMcpBinding()
                || skill.boundMcpToolNames() == null || skill.boundMcpToolNames().isEmpty()
                || !policy.availableTools().containsAll(skill.boundMcpToolNames())) return false;
        // Mixed workflows keep their existing planner and confirmation policy.
        if (skill.boundMcpToolNames().size()>1 && !skill.boundMcpToolNames().stream().allMatch(name ->
                "business_system".equals(com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata
                    .assetType(toolRegistry.getToolMetadata(name))))) return false;
        var workflow = skill.workflowConfig();
        if (workflow != null) {
            if (workflow.containsKey("mcpWorkflow")) return false;
            if (workflow.get("steps") instanceof List<?> steps) {
                for (var item : steps) {
                    if (!(item instanceof Map<?,?> step) || !Set.of("auto","auto_execute","none")
                            .contains(String.valueOf(step.get("confirmation")).toLowerCase(Locale.ROOT))
                            || step.get("condition") != null && !step.get("condition").toString().isBlank()) return false;
                }
            }
        }
        return policy.availableTools().stream().anyMatch(name ->
            ToolWorkflowContract.declaredProtocolFamily(toolRegistry.getToolMetadata(name))
                .filter("mcp.business-template.v1"::equals).isPresent());
    }

    public record ToolPolicy(
        List<String> availableTools,
        List<String> requiredTools,
        List<String> optionalTools,
        boolean hasMcpBinding,
        boolean requireBoundToolCall,
        List<String> activatedIntents,
        List<String> selectedCandidateTools,
        Map<String, String> skippedToolReasons,
        List<String> workflowAutoAddedTools,
        Map<String, String> requiredCapabilityGaps
    ) {
        public ToolPolicy {
            requiredCapabilityGaps = Map.copyOf(requiredCapabilityGaps);
        }
    }

    private record ToolIntentSpec(
        String inputKey,
        String requestedToolName,
        String remoteToolName,
        String localToolNameSuffix
    ) {
    }

    private record ToolActivation(
        String intentName,
        String requestedToolName,
        String localToolName
    ) {
    }

    private record ScoredTool(
        String toolName,
        int score
    ) {
    }

    private record ToolSelection(
        List<String> availableTools,
        List<String> selectedCandidateTools,
        Map<String, String> skippedToolReasons
    ) {
    }

    private record WorkflowToolResolution(
        List<String> requiredTools,
        List<String> autoAddedTools,
        Map<String, String> skippedToolReasons
    ) {
    }
}
