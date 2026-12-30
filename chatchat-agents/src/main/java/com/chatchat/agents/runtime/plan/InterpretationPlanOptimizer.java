package com.chatchat.agents.runtime.plan;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.tool.RegistryMcpCapabilityHierarchy;
import com.chatchat.agents.runtime.plan.transformation.BuiltInInterpretationPlanPasses;
import com.chatchat.agents.runtime.plan.transformation.BuiltInPlanPassOperations;
import com.chatchat.agents.runtime.plan.transformation.InterpretationPlanTransformationPipeline;
import com.chatchat.agents.runtime.plan.transformation.PlanTransformationContext;
import com.chatchat.agents.runtime.plan.transformation.PlanTransformationWorkspace;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowPlugin;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowPluginRegistry;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowTool;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.mcp.capability.McpCapabilityHierarchy;
import com.chatchat.common.mcp.capability.McpTemplateSelectionScope;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lightweight optimization passes for InterpretationPlan before DAG execution.
 */
public class InterpretationPlanOptimizer implements BuiltInPlanPassOperations {

    private final ToolRegistry toolRegistry;
    private final RuntimeSemanticPolicy runtimeSemanticPolicy;
    private final McpCapabilityHierarchy capabilityHierarchy;
    private final Map<String, ToolWorkflowRole> workflowRoles;
    private final Map<String, TemplateWorkflowTool> workflowTools;
    private final TemplateWorkflowPluginRegistry templateWorkflowPlugins;

    public InterpretationPlanOptimizer() {
        this(null);
    }

    public InterpretationPlanOptimizer(ToolRegistry toolRegistry) {
        this(toolRegistry, TemplateWorkflowPluginRegistry.load());
    }

    /** Runtime injection seam for application and third-party asset workflow plugins. */
    public InterpretationPlanOptimizer(ToolRegistry toolRegistry,
                                       TemplateWorkflowPluginRegistry templateWorkflowPlugins) {
        this.toolRegistry = toolRegistry;
        RuntimeSemanticPolicy configured = toolRegistry == null ? null : toolRegistry.runtimeSemanticPolicy();
        this.runtimeSemanticPolicy = configured != null && configured != RuntimeSemanticPolicy.empty()
            ? configured
            : java.util.ServiceLoader.load(RuntimeSemanticPolicySource.class).findFirst()
                .map(RuntimeSemanticPolicySource::snapshot).orElse(RuntimeSemanticPolicy.empty());
        this.templateWorkflowPlugins = templateWorkflowPlugins == null
            ? TemplateWorkflowPluginRegistry.load() : templateWorkflowPlugins;
        this.capabilityHierarchy = toolRegistry == null
            ? McpCapabilityHierarchy.empty() : new RegistryMcpCapabilityHierarchy(toolRegistry);
        Map<String, ToolWorkflowRole> snapshot = new LinkedHashMap<>();
        Map<String, TemplateWorkflowTool> toolSnapshot = new LinkedHashMap<>();
        if (toolRegistry != null) {
            try {
                Set<String> names = toolRegistry.getAllToolNames();
                if (names != null) {
                    names.stream().filter(Objects::nonNull).forEach(name -> {
                        ToolWorkflowRole role = toolRegistry.getWorkflowRole(name);
                        if (role != null) {
                            snapshot.put(name, role);
                            toolSnapshot.put(name, workflowTool(name, role));
                        }
                    });
                }
            } catch (RuntimeException ignored) {
                // A registry being refreshed must not create a partially live role view.
            }
        }
        this.workflowRoles = Map.copyOf(snapshot);
        this.workflowTools = Map.copyOf(toolSnapshot);
    }

    public OptimizationResult optimize(InterpretationPlan plan) {
        return optimize(plan, null);
    }

    public OptimizationResult optimize(InterpretationPlan plan, Object authoritativeWorkflowDag) {
        if (plan == null || plan.plan() == null || plan.steps().isEmpty()) {
            return OptimizationResult.derived(plan, plan, List.of());
        }
        PlanTransformationWorkspace workspace = new PlanTransformationWorkspace(plan);
        PlanTransformationContext context = new PlanTransformationContext(toolRegistry, authoritativeWorkflowDag);
        new InterpretationPlanTransformationPipeline(
            BuiltInInterpretationPlanPasses.create(this)).optimize(workspace, context);
        List<InterpretationPlan.Step> steps = workspace.steps();
        List<InterpretationPlan.DependencyContract> executableDependencyContracts =
            executableDependencyContracts(steps, workspace.dependencyContracts());
        Map<Integer, Integer> stepIdMappings = renumberMap(steps);
        InterpretationPlan optimized = new InterpretationPlan(
            plan.version(),
            plan.intent(),
            plan.context(),
            new InterpretationPlan.Plan(
                renumber(steps),
                remapContractsForRenumber(steps, workspace.edgeContracts()),
                remapDependencyContractsForRenumber(steps, executableDependencyContracts),
                remapBindingsForRenumber(steps, workspace.bindings()),
                remapStabilityForRenumber(steps, plan.plan().stability()),
                remapDiagnosticProfileForRenumber(steps, plan.plan().diagnosticProfile()),
                remapConditionalEdgesForRenumber(steps, plan.plan().conditionalEdges()),
                remapBranchGroupsForRenumber(steps, plan.plan().branchGroups())
            ),
            workspace.executionPolicy(),
            plan.review()
        );
        return OptimizationResult.derived(
            plan, optimized, workspace.appliedPasses(), stepIdMappings, workspace.passFailures());
    }

    /**
     * Keeps graph contracts aligned with the executable step set after structural passes.
     * A pass may prune or deduplicate a node and redirect the concrete {@code depends_on}
     * edges. Contracts that still reference the removed node are descriptive leftovers,
     * not executable dependencies, and must not invalidate the repaired DAG.
     */
    private List<InterpretationPlan.DependencyContract> executableDependencyContracts(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.DependencyContract> contracts
    ) {
        Map<Integer, Set<Integer>> dependenciesByTarget = new LinkedHashMap<>();
        Set<Integer> stepIds = new LinkedHashSet<>();
        for (InterpretationPlan.Step step : steps == null ? List.<InterpretationPlan.Step>of() : steps) {
            if (step == null || step.id() == null) {
                continue;
            }
            stepIds.add(step.id());
            dependenciesByTarget.put(step.id(), new LinkedHashSet<>(
                step.dependsOn() == null ? List.of() : step.dependsOn()));
        }
        LinkedHashSet<InterpretationPlan.DependencyContract> executable = new LinkedHashSet<>();
        for (InterpretationPlan.DependencyContract contract :
            contracts == null ? List.<InterpretationPlan.DependencyContract>of() : contracts) {
            if (contract == null || !stepIds.contains(contract.from()) || !stepIds.contains(contract.to())) {
                continue;
            }
            if (Boolean.TRUE.equals(contract.required())
                && !dependenciesByTarget.getOrDefault(contract.to(), Set.of()).contains(contract.from())) {
                continue;
            }
            executable.add(contract);
        }
        return List.copyOf(executable);
    }

    @Override
    public boolean unlocked(PlanTransformationWorkspace workspace, PlanTransformationContext context) {
        return !lockedEdges(workspace.sourcePlan());
    }

    @Override
    public void sanitizeDocumentSearchInput(PlanTransformationWorkspace workspace,
                                            PlanTransformationContext context) {
        StepInputSanitizeResult result = sanitizeDocumentSearchInputs(workspace.steps());
        workspace.steps(result.steps());
        markChanged(workspace, "DocumentSearchInputSanitizerPass", result.changed());
    }

    @Override
    public void pruneNoop(PlanTransformationWorkspace workspace, PlanTransformationContext context) {
        RewriteState result = pruneNoopSteps(workspace.sourcePlan(), workspace.steps(),
            workspace.edgeContracts(), workspace.bindings());
        applyRewrite(workspace, result, "PruneNoopPass");
    }

    @Override
    public void dedupeToolCalls(PlanTransformationWorkspace workspace, PlanTransformationContext context) {
        RewriteState result = dedupeToolCalls(workspace.sourcePlan(), workspace.steps(),
            workspace.edgeContracts(), workspace.bindings());
        applyRewrite(workspace, result, "DedupeToolCallPass");
    }

    @Override
    public void constrainBusinessCapabilityScope(PlanTransformationWorkspace workspace,
                                                 PlanTransformationContext context) {
        // Expand staged publishers before narrowing template authority. Otherwise a
        // planner's omitted/default template stage can take asset discovery with it.
        List<InterpretationPlan.Step> staged = new ArrayList<>(workspace.steps());
        List<InterpretationPlan.DependencyContract> stagedDependencies =
            new ArrayList<>(workspace.dependencyContracts());
        boolean expanded = materializePublishedAssetStages(staged, stagedDependencies);
        CapabilityScopeRewrite result = constrainBusinessCapabilityScope(
            staged, workspace.edgeContracts(), stagedDependencies, workspace.bindings());
        workspace.steps(result.steps());
        workspace.edgeContracts(result.edgeContracts());
        workspace.dependencyContracts(result.dependencyContracts());
        workspace.bindings(result.bindings());
        if (expanded) workspace.executionPolicy(expandPolicyForMaterializedSteps(
            workspace.executionPolicy(), result.steps()));
        markChanged(workspace, "BusinessCapabilityScopePass", result.changed() || expanded);
    }

    @Override
    public void repairAuthoritativeWorkflowDag(PlanTransformationWorkspace workspace,
                                               PlanTransformationContext context) {
        ConfiguredDagRepairResult result = repairConfiguredWorkflowDag(
            workspace.steps(), workspace.dependencyContracts(), context.authoritativeWorkflowDag());
        workspace.steps(result.steps());
        workspace.dependencyContracts(result.dependencyContracts());
        markChanged(workspace, "AuthoritativeWorkflowDagPass", result.changed());
    }

    @Override
    public void repairTemplateExecutionDag(PlanTransformationWorkspace workspace,
                                           PlanTransformationContext context) {
        TemplateDiscoveryMaterialization materialized = materializeTemplateDiscoverySteps(
            workspace.steps(), workspace.dependencyContracts(), workspace.executionPolicy());
        workspace.steps(materialized.steps());
        workspace.dependencyContracts(materialized.dependencyContracts());
        workspace.executionPolicy(materialized.executionPolicy());
        boolean mayRepairWorkflowEdges = configuredWorkflowNodes(context.authoritativeWorkflowDag()).isEmpty();
        TemplateDagRepairResult result = repairTemplateExecutionDag(
            workspace.steps(), workspace.edgeContracts(), workspace.dependencyContracts(),
            workspace.bindings(), mayRepairWorkflowEdges);
        workspace.steps(result.steps());
        workspace.edgeContracts(result.edgeContracts());
        workspace.dependencyContracts(result.dependencyContracts());
        workspace.bindings(result.bindings());
        markChanged(workspace, "TemplateExecutionDagRepairPass",
            materialized.changed() || result.changed());
    }

    /** Tools authorized by an executor's publisher contract and materialized into this plan. */
    public Set<String> runtimeCompanionTools(InterpretationPlan plan) {
        if (plan == null || plan.steps() == null) return Set.of();
        Set<String> companions = new LinkedHashSet<>();
        for (InterpretationPlan.Step executor : plan.steps()) {
            if (!isTemplateExecutionStep(executor)) continue;
            TemplateWorkflowTool executorTool = workflowTool(executor.toolName());
            TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executorTool).orElse(null);
            String declared = declaredTemplateDiscoveryTool(executor.toolName());
            if (plugin == null || declared == null) continue;
            plan.steps().stream()
                .filter(this::isTemplateDiscoveryStep)
                .filter(step -> plugin.acceptsDiscoveryRelation(
                    workflowTool(step.toolName()), executorTool, declared))
                .map(InterpretationPlan.Step::toolName)
                .forEach(companions::add);
        }
        return Set.copyOf(companions);
    }

    private TemplateDiscoveryMaterialization materializeTemplateDiscoverySteps(
        List<InterpretationPlan.Step> sourceSteps,
        List<InterpretationPlan.DependencyContract> sourceDependencies,
        InterpretationPlan.ExecutionPolicy sourcePolicy
    ) {
        List<InterpretationPlan.Step> steps = new ArrayList<>(sourceSteps);
        List<InterpretationPlan.DependencyContract> dependencies = new ArrayList<>(sourceDependencies);
        boolean changed = materializePublishedAssetStages(steps, dependencies);
        int nextId = steps.stream().filter(Objects::nonNull).map(InterpretationPlan.Step::id)
            .filter(Objects::nonNull).max(Integer::compareTo).orElse(0) + 1;
        for (InterpretationPlan.Step originalExecutor : List.copyOf(steps)) {
            if (!isTemplateExecutionStep(originalExecutor)) continue;
            TemplateWorkflowTool executorTool = workflowTool(originalExecutor.toolName());
            TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executorTool).orElse(null);
            if (plugin == null) continue;
            boolean alreadyGoverned = steps.stream().filter(this::isTemplateDiscoveryStep)
                .filter(step -> plugin.accepts(workflowTool(step.toolName()), executorTool))
                .anyMatch(step -> dependsOnTransitively(
                    originalExecutor.id(), step.id(), steps, new LinkedHashSet<>()));
            if (alreadyGoverned) continue;

            InterpretationPlan.Step companion = compatibleTemplateDiscoveryTool(
                executorTool, plugin, steps);
            if (companion == null) continue;
            InterpretationPlan.Step asset = steps.stream().filter(this::isAssetDiscoveryStep)
                .filter(step -> plugin.accepts(workflowTool(step.toolName()), executorTool))
                .filter(step -> dependsOnTransitively(
                    originalExecutor.id(), step.id(), steps, new LinkedHashSet<>()))
                .max(Comparator.comparingInt(step -> step.id() == null ? Integer.MIN_VALUE : step.id()))
                .orElse(null);
            if (plugin.requiresAssetDiscovery() && asset == null) continue;

            InterpretationPlan.Step existing = steps.stream()
                .filter(this::isTemplateDiscoveryStep)
                .filter(step -> sameProtocolTool(step.toolName(), companion.toolName()))
                .findFirst().orElse(null);
            Integer templateId;
            if (existing == null) {
                templateId = nextId++;
                InterpretationPlan.Step injected = new InterpretationPlan.Step(
                    templateId, "mcp_tool", companion.toolName(),
                    plugin.templateDiscoveryInput(asset == null ? Map.of() : asset.input()),
                    asset == null ? List.of() : List.of(asset.id()), null, null);
                int executorIndex = indexOfStep(steps, originalExecutor.id());
                steps.add(executorIndex < 0 ? steps.size() : executorIndex, injected);
                changed = true;
            } else {
                templateId = existing.id();
                if (asset != null) changed |= addDependency(steps, templateId, asset.id());
            }
            if (asset != null) {
                changed |= addRequiredDependencyContract(dependencies, asset.id(), templateId,
                    "Materialized by template workflow plugin " + plugin.id() + ".");
            }
            // Preserve configured executor dependencies and add the plugin-owned invariant.
            changed |= addDependency(steps, originalExecutor.id(), templateId);
            changed |= addRequiredDependencyContract(dependencies, templateId, originalExecutor.id(),
                "Materialized by template workflow plugin " + plugin.id() + ".");
        }
        InterpretationPlan.ExecutionPolicy policy = expandPolicyForMaterializedSteps(sourcePolicy, steps);
        changed |= !Objects.equals(policy, sourcePolicy);
        return new TemplateDiscoveryMaterialization(steps, dependencies, policy, changed);
    }

    private InterpretationPlan.Step compatibleTemplateDiscoveryTool(
        TemplateWorkflowTool executorTool,
        TemplateWorkflowPlugin plugin,
        List<InterpretationPlan.Step> planSteps
    ) {
        String declared = declaredTemplateDiscoveryTool(executorTool.toolName());
        if (declared == null) return null;
        Set<String> materializedTools = (planSteps == null ? List.<InterpretationPlan.Step>of() : planSteps)
            .stream().filter(this::isTemplateDiscoveryStep)
            .map(InterpretationPlan.Step::toolName).filter(Objects::nonNull)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        return workflowTools.values().stream()
            .filter(tool -> tool.role() == ToolWorkflowRole.TEMPLATE_DISCOVERY)
            .filter(tool -> plugin.acceptsDiscoveryRelation(tool, executorTool, declared))
            // A planner-selected fixed group is authoritative. Otherwise retain
            // the stable parent as the non-ambiguous fallback.
            .sorted(Comparator
                .comparing((TemplateWorkflowTool tool) -> !materializedTools.contains(tool.toolName()))
                .thenComparing(tool -> tool.groupedTemplateDiscovery() ? 0 : 1)
                .thenComparing(TemplateWorkflowTool::toolName))
            .map(tool -> new InterpretationPlan.Step(
                null, "mcp_tool", tool.toolName(), Map.of(), List.of(), null, null))
            .findFirst().orElse(null);
    }

    private String declaredTemplateDiscoveryTool(String executorName) {
        ToolMetadata metadata = toolRegistry == null || executorName == null
            ? null : toolRegistry.getToolMetadata(executorName);
        Map<String, Object> extra = metadata == null || metadata.getMetadata() == null
            ? Map.of() : metadata.getMetadata();
        String declared = mapValue(extra, "templateDiscoveryTool", "template_discovery_tool");
        if (declared == null) {
            declared = mapValue(metadataMap(extra.get("mcpToolMeta")),
                "templateDiscoveryTool", "template_discovery_tool");
        }
        if (declared == null) {
            // Publishers may declare the relation on the discovery side. Only a unique,
            // protocol-compatible relation is authoritative; never guess from a name.
            String remoteExecutor = mapValue(extra, "remoteToolName", "remote_tool_name");
            TemplateWorkflowTool executor = workflowTool(executorName);
            TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executor).orElse(null);
            List<String> candidates = workflowTools.values().stream()
                .filter(tool -> tool.role() == ToolWorkflowRole.TEMPLATE_DISCOVERY)
                .filter(tool -> !tool.groupedTemplateDiscovery())
                .filter(tool -> plugin != null && plugin.accepts(tool, executor))
                .filter(tool -> {
                    ToolMetadata candidate = toolRegistry.getToolMetadata(tool.toolName());
                    Map<String, Object> attributes = candidate == null || candidate.getMetadata() == null
                        ? Map.of() : candidate.getMetadata();
                    String target = mapValue(attributes, "executionTool", "execution_tool");
                    if (target == null) target = mapValue(metadataMap(attributes.get("mcpToolMeta")),
                        "executionTool", "execution_tool");
                    return target != null && (target.equals(executorName) || target.equals(remoteExecutor));
                }).map(TemplateWorkflowTool::toolName).toList();
            return candidates.size() == 1 ? candidates.get(0) : null;
        }
        if (declared == null || workflowTools.containsKey(declared)) return declared;
        String requested = declared;
        List<String> matches = workflowTools.values().stream()
            .filter(tool -> tool.role() == ToolWorkflowRole.TEMPLATE_DISCOVERY)
            .map(TemplateWorkflowTool::toolName)
            .filter(name -> {
                ToolMetadata candidate = toolRegistry.getToolMetadata(name);
                Map<String, Object> attributes = candidate == null || candidate.getMetadata() == null
                    ? Map.of() : candidate.getMetadata();
                return requested.equals(mapValue(attributes, "remoteToolName", "remote_tool_name"));
            })
            .toList();
        return matches.size() == 1 ? matches.get(0) : declared;
    }

    /** Expand the publisher's staged bridge into the fixed asset -> template workflow. */
    private boolean materializePublishedAssetStages(List<InterpretationPlan.Step> steps,
                                                     List<InterpretationPlan.DependencyContract> dependencies) {
        boolean changed = false;
        int nextId = steps.stream().map(InterpretationPlan.Step::id).filter(Objects::nonNull)
            .max(Integer::compareTo).orElse(0) + 1;
        for (int index = 0; index < steps.size(); index++) {
            InterpretationPlan.Step asset = steps.get(index);
            if (isAssetDiscoveryStep(asset) && publishesAssetAndTemplateStages(asset.toolName())
                && "asset_selection".equals(asset.input().get("stage"))) {
                Map<String, Object> input = new LinkedHashMap<>(asset.input());
                input.put("stage", "asset");
                steps.set(index, new InterpretationPlan.Step(asset.id(), asset.actionType(), asset.toolName(),
                    input, asset.dependsOn(), asset.outputContract(), asset.validation()));
                changed = true;
            }
        }
        for (InterpretationPlan.Step template : List.copyOf(steps)) {
            if (!isTemplateDiscoveryStep(template) || !publishesAssetAndTemplateStages(template.toolName())) continue;
            boolean hasAssetPredecessor = steps.stream().filter(this::isAssetDiscoveryStep)
                .filter(asset -> sameProtocolTool(asset.toolName(), template.toolName()))
                .anyMatch(asset -> dependsOnTransitively(template.id(), asset.id(), steps, new LinkedHashSet<>()));
            if (hasAssetPredecessor) continue;
            // Do not invent an asset lookup for a redundant, unscoped generic query
            // that the single fixed authority below will replace. Preserve explicit stages and filters.
            String family = templateDiscoveryAssetType(template.toolName());
            if (family != null && fixedTemplateSelectionScope(template.toolName()).isEmpty()
                    && (template.input() == null || template.input().keySet().stream().allMatch("query"::equals))
                    && steps.stream().filter(this::isTemplateDiscoveryStep)
                        .filter(s -> fixedTemplateSelectionScope(s.toolName()).isPresent())
                        .filter(s -> family.equals(templateDiscoveryAssetType(s.toolName()))).count() == 1)
                continue;
            Map<String, Object> assetInput = new LinkedHashMap<>(template.input() == null ? Map.of() : template.input());
            assetInput.put("stage", "asset");
            // Template identifiers cannot narrow or authorize an asset discovery request.
            assetInput.remove("templateIds");
            assetInput.remove("template_ids");
            assetInput.remove("cursor");
            int assetId = nextId++;
            int index = indexOfStep(steps, template.id());
            steps.add(index, new InterpretationPlan.Step(assetId, "mcp_tool", template.toolName(),
                assetInput, template.dependsOn(), null, null));
            Map<String, Object> templateInput = new LinkedHashMap<>(template.input() == null ? Map.of() : template.input());
            templateInput.put("stage", "template");
            int templateIndex = indexOfStep(steps, template.id());
            steps.set(templateIndex, new InterpretationPlan.Step(template.id(), template.actionType(),
                template.toolName(), templateInput, template.dependsOn(), template.outputContract(), template.validation()));
            addDependency(steps, template.id(), assetId);
            addRequiredDependencyContract(dependencies, assetId, template.id(),
                "Required by the publisher's staged asset/template discovery contract.");
            changed = true;
        }
        return changed;
    }

    private boolean publishesAssetAndTemplateStages(String toolName) {
        return com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetStages(
            toolRegistry == null ? null : toolRegistry.getToolMetadata(toolName));
    }

    private InterpretationPlan.ExecutionPolicy expandPolicyForMaterializedSteps(
        InterpretationPlan.ExecutionPolicy policy, List<InterpretationPlan.Step> steps
    ) {
        if (policy == null) return null;
        LinkedHashSet<String> allowed = new LinkedHashSet<>(
            policy.allowTool() == null ? List.of() : policy.allowTool());
        steps.stream().filter(this::isTemplateDiscoveryStep)
            .map(InterpretationPlan.Step::toolName).filter(Objects::nonNull).forEach(allowed::add);
        int maxSteps = Math.max(policy.maxSteps() == null ? 0 : policy.maxSteps(), steps.size());
        if (maxSteps == (policy.maxSteps() == null ? 0 : policy.maxSteps())
            && allowed.equals(new LinkedHashSet<>(policy.allowTool() == null ? List.of() : policy.allowTool()))) {
            return policy;
        }
        return new InterpretationPlan.ExecutionPolicy(
            maxSteps, policy.allowParallel(),
            policy.allowTool() == null && allowed.isEmpty() ? null : List.copyOf(allowed),
            policy.denyTool(), policy.timeoutMs(),
            policy.maxRewriteTimes(), policy.fallbackMode(), policy.toolPriority(), policy.costBudget(),
            policy.latencyBudgetMs(), policy.accuracyVsSpeed());
    }

    @Override
    public void repairLockedBindingEdges(PlanTransformationWorkspace workspace,
                                         PlanTransformationContext context) {
        EdgeContractRepairResult result = repairLockedBindingEdgeContracts(
            workspace.edgeContracts(), workspace.bindings(), lockedEdges(workspace.sourcePlan()));
        workspace.edgeContracts(result.edgeContracts());
        markChanged(workspace, "LockedBindingEdgeContractRepairPass", result.changed());
    }

    @Override
    public void applyPolicyAwareOrdering(PlanTransformationWorkspace workspace,
                                         PlanTransformationContext context) {
        OrderingResult result = policyAwareOrdering(workspace.sourcePlan(), workspace.steps());
        workspace.steps(result.steps());
        markChanged(workspace, "PolicyAwareOrderingPass", result.changed());
    }

    @Override
    public void applyParallelHint(PlanTransformationWorkspace workspace,
                                  PlanTransformationContext context) {
        ParallelResult result = parallelHint(workspace.executionPolicy(), workspace.steps());
        workspace.executionPolicy(result.executionPolicy());
        markChanged(workspace, "ParallelHintPass", result.changed());
    }

    @Override
    public void guardRetrievalPolicy(PlanTransformationWorkspace workspace,
                                     PlanTransformationContext context) {
        PolicyResult result = retrievalPolicyGuard(
            workspace.sourcePlan(), workspace.steps(), workspace.executionPolicy());
        workspace.executionPolicy(result.executionPolicy());
        markChanged(workspace, "RetrievalPolicyGuardPass", result.changed());
    }

    private void applyRewrite(PlanTransformationWorkspace workspace, RewriteState result, String passId) {
        workspace.steps(result.steps());
        workspace.edgeContracts(result.edgeContracts());
        workspace.bindings(result.bindings());
        markChanged(workspace, passId, result.changed());
    }

    private void markChanged(PlanTransformationWorkspace workspace, String passId, boolean changed) {
        if (changed) {
            workspace.markApplied(passId);
        }
    }

    private boolean lockedEdges(InterpretationPlan plan) {
        InterpretationPlan.Stability stability = plan == null || plan.plan() == null
            ? null : plan.plan().stability();
        return stability != null && Boolean.TRUE.equals(stability.lockedEdges());
    }

    /** Applies only user-configured workflow-to-workflow edges; model edges are not authoritative. */
    private ConfiguredDagRepairResult repairConfiguredWorkflowDag(
        List<InterpretationPlan.Step> sourceSteps,
        List<InterpretationPlan.DependencyContract> sourceDependencies,
        Object rawDag
    ) {
        List<ConfiguredWorkflowNode> nodes = configuredWorkflowNodes(rawDag);
        if (nodes.isEmpty()) {
            return new ConfiguredDagRepairResult(
                new ArrayList<>(sourceSteps), new ArrayList<>(sourceDependencies), false);
        }
        List<InterpretationPlan.Step> steps = new ArrayList<>(sourceSteps);
        List<InterpretationPlan.DependencyContract> contracts = new ArrayList<>(sourceDependencies);
        Map<String, InterpretationPlan.Step> planStepsByTool = new LinkedHashMap<>();
        for (ConfiguredWorkflowNode node : nodes) {
            List<InterpretationPlan.Step> matches = steps.stream()
                .filter(step -> sameProtocolTool(step == null ? null : step.toolName(), node.toolName()))
                .toList();
            if (matches.size() == 1) {
                planStepsByTool.put(semanticToolName(node.toolName()), matches.get(0));
            }
        }
        Set<Integer> configuredStepIds = new LinkedHashSet<>();
        planStepsByTool.values().stream()
            .map(InterpretationPlan.Step::id)
            .filter(Objects::nonNull)
            .forEach(configuredStepIds::add);
        boolean changed = false;
        for (ConfiguredWorkflowNode node : nodes) {
            InterpretationPlan.Step target = planStepsByTool.get(semanticToolName(node.toolName()));
            if (target == null || target.id() == null) {
                continue;
            }
            Set<Integer> requiredIds = new LinkedHashSet<>();
            for (String tool : node.dependsOnTools()) {
                var source = planStepsByTool.get(semanticToolName(tool));
                // A fixed publication can have replaced the configured directory during scope narrowing.
                if (source == null && toolRegistry != null) {
                    var replacements = steps.stream().filter(InterpretationPlan.Step::mcpToolAction)
                        .filter(s -> TemplateWorkflowMetadata.suppliesBoundDiscovery(
                            toolRegistry.getToolMetadata(s.toolName()), toolRegistry.getToolMetadata(tool))).toList();
                    if (replacements.size() == 1) source = replacements.get(0);
                }
                if (source != null && source.id() != null && !target.id().equals(source.id()))
                    requiredIds.add(source.id());
            }
            List<Integer> repaired = new ArrayList<>();
            for (Integer dependency : target.dependsOn() == null ? List.<Integer>of() : target.dependsOn()) {
                InterpretationPlan.Step predecessor = steps.stream()
                    .filter(step -> Objects.equals(step.id(), dependency)).findFirst().orElse(null);
                if (!configuredStepIds.contains(dependency) || requiredIds.contains(dependency)
                    || publishedSupplyDependency(predecessor, target)) {
                    repaired.add(dependency);
                }
            }
            requiredIds.forEach(dependency -> {
                if (!repaired.contains(dependency)) {
                    repaired.add(dependency);
                }
            });
            if (!repaired.equals(target.dependsOn() == null ? List.of() : target.dependsOn())) {
                int index = indexOfStep(steps, target.id());
                steps.set(index, withDependencies(target, List.copyOf(repaired)));
                target = steps.get(index);
                planStepsByTool.put(semanticToolName(node.toolName()), target);
                changed = true;
            }
            for (Integer requiredId : requiredIds) {
                changed |= addRequiredDependencyContract(
                    contracts, requiredId, target.id(),
                    "Required by the user-defined task workflow DAG.");
            }
        }
        Set<String> configuredEdges = nodes.stream()
            .flatMap(node -> node.dependsOnTools().stream()
                .map(source -> semanticToolName(source) + "->" + semanticToolName(node.toolName())))
            .collect(java.util.stream.Collectors.toSet());
        int before = contracts.size();
        contracts.removeIf(contract -> {
            if (contract == null || contract.from() == null || contract.to() == null
                || !configuredStepIds.contains(contract.from()) || !configuredStepIds.contains(contract.to())) {
                return false;
            }
            InterpretationPlan.Step from = steps.stream()
                .filter(step -> Objects.equals(step.id(), contract.from())).findFirst().orElse(null);
            InterpretationPlan.Step to = steps.stream()
                .filter(step -> Objects.equals(step.id(), contract.to())).findFirst().orElse(null);
            return from != null && to != null && !publishedSupplyDependency(from, to) && !configuredEdges.contains(
                semanticToolName(from.toolName()) + "->" + semanticToolName(to.toolName()));
        });
        changed |= before != contracts.size();
        Set<String> dependencyTools = nodes.stream()
            .flatMap(node -> node.dependsOnTools().stream())
            .map(this::semanticToolName)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<Integer> terminalWorkflowStepIds = nodes.stream()
            .filter(node -> !dependencyTools.contains(semanticToolName(node.toolName())))
            .map(node -> planStepsByTool.get(semanticToolName(node.toolName())))
            .filter(Objects::nonNull)
            .map(InterpretationPlan.Step::id)
            .filter(Objects::nonNull)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        for (int index = 0; index < steps.size(); index++) {
            InterpretationPlan.Step finalStep = steps.get(index);
            if (finalStep == null || !finalStep.finalAnswerAction() || finalStep.id() == null) {
                continue;
            }
            List<Integer> finalDependencies = new ArrayList<>(
                finalStep.dependsOn() == null ? List.of() : finalStep.dependsOn());
            for (Integer terminalStepId : terminalWorkflowStepIds) {
                if (!finalDependencies.contains(terminalStepId)) {
                    finalDependencies.add(terminalStepId);
                    changed = true;
                }
                changed |= addRequiredDependencyContract(
                    contracts,
                    terminalStepId,
                    finalStep.id(),
                    "Required by the authoritative workflow final barrier."
                );
            }
            if (!finalDependencies.equals(finalStep.dependsOn() == null ? List.of() : finalStep.dependsOn())) {
                steps.set(index, withDependencies(finalStep, List.copyOf(finalDependencies)));
            }
        }
        return new ConfiguredDagRepairResult(steps, contracts, changed);
    }

    /** Selected publisher invariants complement the user's general tool dependencies. */
    private boolean publishedSupplyDependency(InterpretationPlan.Step from, InterpretationPlan.Step to) {
        if (from == null || to == null) return false;
        if (toolRegistry != null && !TemplateWorkflowMetadata.sameService(
                toolRegistry.getToolMetadata(from.toolName()), toolRegistry.getToolMetadata(to.toolName()))) return false;
        if (isAssetDiscoveryStep(from) && isTemplateDiscoveryStep(to)
            && fixedTemplateSelectionScope(to.toolName()).isPresent()) {
            String family = templateDiscoveryAssetType(from.toolName());
            return family != null && family.equals(templateDiscoveryAssetType(to.toolName()));
        }
        if (!isTemplateDiscoveryStep(from) || fixedTemplateSelectionScope(from.toolName()).isEmpty()
            || !isTemplateExecutionStep(to)) return false;
        TemplateWorkflowTool executor = workflowTool(to.toolName());
        TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executor).orElse(null);
        return plugin != null && plugin.accepts(workflowTool(from.toolName()), executor);
    }

    private List<ConfiguredWorkflowNode> configuredWorkflowNodes(Object rawDag) {
        if (!(rawDag instanceof Collection<?> collection)) {
            return List.of();
        }
        List<ConfiguredWorkflowNode> nodes = new ArrayList<>();
        for (Object value : collection) {
            if (!(value instanceof Map<?, ?> map)) {
                continue;
            }
            String tool = mapValue(map, "tool", "toolName");
            if (tool == null || tool.isBlank()) {
                continue;
            }
            Object dependencies = map.get("dependsOnTools");
            List<String> dependsOnTools = dependencies instanceof Collection<?> values
                ? values.stream().filter(Objects::nonNull).map(String::valueOf).filter(text -> !text.isBlank()).toList()
                : List.of();
            nodes.add(new ConfiguredWorkflowNode(tool.trim(), dependsOnTools));
        }
        return nodes;
    }

    private String mapValue(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).trim();
            }
        }
        return null;
    }

    private boolean sameProtocolTool(String left, String right) {
        return !semanticToolName(left).isBlank() && semanticToolName(left).equals(semanticToolName(right));
    }

    private TemplateDagRepairResult repairTemplateExecutionDag(
        List<InterpretationPlan.Step> sourceSteps,
        List<InterpretationPlan.EdgeContract> sourceEdges,
        List<InterpretationPlan.DependencyContract> sourceDependencies,
        List<InterpretationPlan.Binding> sourceBindings,
        boolean mayRepairWorkflowEdges
    ) {
        List<InterpretationPlan.Step> steps = new ArrayList<>(sourceSteps);
        List<InterpretationPlan.EdgeContract> edges = new ArrayList<>(sourceEdges);
        List<InterpretationPlan.DependencyContract> dependencies = new ArrayList<>(sourceDependencies);
        List<InterpretationPlan.Binding> bindings = new ArrayList<>(sourceBindings);
        List<InterpretationPlan.Step> assets = steps.stream()
            .filter(this::isAssetDiscoveryStep)
            .toList();
        List<InterpretationPlan.Step> templates = steps.stream()
            .filter(this::isTemplateDiscoveryStep)
            .toList();
        List<InterpretationPlan.Step> executors = steps.stream()
            .filter(this::isTemplateExecutionStep)
            .toList();
        if (templates.isEmpty() || executors.isEmpty()) {
            return new TemplateDagRepairResult(steps, edges, dependencies, bindings, false);
        }

        // Rewritten plans can retain the old bridge-role misbinding. An asset-stage
        // result is never template-id provenance, even when both stages share a tool.
        boolean changed = bindings.removeIf(binding -> binding != null
            && assets.stream().anyMatch(asset -> Objects.equals(asset.id(), binding.from()))
            && executors.stream().anyMatch(executor -> {
                var plugin = templateWorkflowPlugins.resolve(workflowTool(executor.toolName())).orElse(null);
                return Objects.equals(executor.id(), binding.to()) && plugin != null
                    && plugin.acceptsTemplateIdBinding(binding.outputPath(), binding.inputField());
            }));
        changed |= edges.removeIf(edge -> edge != null
            && assets.stream().anyMatch(asset -> Objects.equals(asset.id(), edge.from()))
            && executors.stream().anyMatch(executor -> {
                var plugin = templateWorkflowPlugins.resolve(workflowTool(executor.toolName())).orElse(null);
                return Objects.equals(executor.id(), edge.to()) && plugin != null
                    && Objects.equals(plugin.templateIdOutputPath(), edge.field());
            }));
        for (InterpretationPlan.Step template : templates) {
            int templateIndex = indexOfStep(steps, template.id());
            if (templateIndex >= 0) {
                InterpretationPlan.Step current = steps.get(templateIndex);
                Map<String, Object> input = new LinkedHashMap<>(
                    current.input() == null ? Map.of() : current.input());
                boolean removedLiteral = input.remove("templateIds") != null
                    | input.remove("template_ids") != null;
                if (removedLiteral) {
                    steps.set(templateIndex, new InterpretationPlan.Step(
                        current.id(), current.actionType(), current.toolName(), input,
                        current.dependsOn(), current.outputContract(), current.validation()));
                    changed = true;
                }
            }
        }
        for (InterpretationPlan.Step executor : executors) {
            TemplateWorkflowTool executorTool = workflowTool(executor.toolName());
            TemplateWorkflowPlugin plugin = templateWorkflowPlugins.resolve(executorTool).orElse(null);
            if (plugin == null) {
                continue;
            }
            int executorIndex = indexOfStep(steps, executor.id());
            if (executorIndex >= 0) {
                InterpretationPlan.Step current = steps.get(executorIndex);
                Map<String, Object> input = new LinkedHashMap<>(
                    current.input() == null ? Map.of() : current.input());
                boolean removedLiteral = input.remove("templateId") != null
                    | input.remove("template_id") != null
                    | input.remove("template") != null
                    | input.remove("runtimeTemplateBinding") != null;
                if (removedLiteral) {
                    steps.set(executorIndex, new InterpretationPlan.Step(
                        current.id(), current.actionType(), current.toolName(), input,
                        current.dependsOn(), current.outputContract(), current.validation()));
                    changed = true;
                }
            }
            List<InterpretationPlan.Step> compatibleTemplates = templates.stream()
                .filter(template -> toolRegistry == null
                    // Role-only legacy plans can retain an explicit edge, never infer a new remote route.
                    || (toolRegistry.getToolMetadata(executor.toolName()) == null
                        && executor.dependsOn() != null && executor.dependsOn().contains(template.id()))
                    || TemplateWorkflowMetadata.matchesPublisher(toolRegistry.getToolMetadata(template.toolName()),
                        toolRegistry.getToolMetadata(executor.toolName())))
                .filter(template -> plugin.accepts(workflowTool(template.toolName()), executorTool))
                .toList();
            List<InterpretationPlan.Step> branchPredecessors = compatibleTemplates.stream()
                .filter(template -> dependsOnTransitively(
                    executor.id(), template.id(), steps, new LinkedHashSet<>()))
                .toList();
            // An existing dependency is a branch boundary, even when this pass is allowed
            // to repair missing workflow edges. Falling back to every discovery node here
            // can bind a SQL executor to an unrelated host/API discovery merely because
            // that sibling has a later step id.
            List<InterpretationPlan.Step> configuredPredecessors = branchPredecessors.isEmpty()
                && mayRepairWorkflowEdges ? compatibleTemplates : branchPredecessors;
            InterpretationPlan.Step template = bestProtocolPredecessor(executor, configuredPredecessors);
            if (template == null) {
                continue;
            }
            List<InterpretationPlan.Step> compatibleAssets = assets.stream()
                .filter(asset -> toolRegistry == null || TemplateWorkflowMetadata.sameService(
                    toolRegistry.getToolMetadata(asset.toolName()), toolRegistry.getToolMetadata(executor.toolName())))
                .filter(asset -> plugin.accepts(workflowTool(asset.toolName()), executorTool))
                .toList();
            InterpretationPlan.Step asset = bestProtocolPredecessor(template, compatibleAssets);
            if (plugin.requiresAssetDiscovery() && asset == null) {
                continue;
            }
            if (asset != null && mayRepairWorkflowEdges) {
                changed |= addDependency(steps, template.id(), asset.id());
                changed |= addRequiredDependencyContract(
                    dependencies, asset.id(), template.id(),
                    "Required by template workflow plugin " + plugin.id() + ".");
            }
            if (mayRepairWorkflowEdges) {
                changed |= addDependency(steps, executor.id(), template.id());
                changed |= addRequiredDependencyContract(
                    dependencies, template.id(), executor.id(),
                    "Required by template workflow plugin " + plugin.id() + ".");
            }
            if (!hasTemplateIdBinding(bindings, template.id(), executor.id())) {
                bindings.add(new InterpretationPlan.Binding(
                    template.id(), plugin.templateIdOutputPath(), executor.id(),
                    plugin.templateIdInputPath(), "jsonpath", true));
                changed = true;
            }
            if (!hasEdgeContract(edges, template.id(), executor.id(), plugin.templateIdOutputPath())) {
                edges.add(new InterpretationPlan.EdgeContract(
                    template.id(), executor.id(), plugin.templateIdOutputPath(), "string", true));
                changed = true;
            }
        }
        return new TemplateDagRepairResult(steps, edges, dependencies, bindings, changed);
    }

    private boolean dependsOnTransitively(Integer stepId,
                                          Integer dependencyId,
                                          List<InterpretationPlan.Step> steps,
                                          Set<Integer> visited) {
        if (stepId == null || dependencyId == null || !visited.add(stepId)) {
            return false;
        }
        InterpretationPlan.Step step = steps.stream()
            .filter(candidate -> candidate != null && Objects.equals(candidate.id(), stepId))
            .findFirst().orElse(null);
        if (step == null || step.dependsOn() == null) {
            return false;
        }
        return step.dependsOn().contains(dependencyId)
            || step.dependsOn().stream().anyMatch(parent ->
                dependsOnTransitively(parent, dependencyId, steps, visited));
    }

    private boolean addDependency(List<InterpretationPlan.Step> steps, Integer targetId, Integer dependencyId) {
        int index = indexOfStep(steps, targetId);
        if (index < 0 || dependencyId == null) {
            return false;
        }
        InterpretationPlan.Step step = steps.get(index);
        List<Integer> values = new ArrayList<>(step.dependsOn() == null ? List.of() : step.dependsOn());
        if (values.contains(dependencyId)) {
            return false;
        }
        values.add(dependencyId);
        steps.set(index, withDependencies(step, List.copyOf(values)));
        return true;
    }

    private int indexOfStep(List<InterpretationPlan.Step> steps, Integer stepId) {
        for (int index = 0; index < steps.size(); index++) {
            if (steps.get(index) != null && Objects.equals(stepId, steps.get(index).id())) {
                return index;
            }
        }
        return -1;
    }

    private boolean addRequiredDependencyContract(List<InterpretationPlan.DependencyContract> contracts,
                                                  Integer from,
                                                  Integer to,
                                                  String reason) {
        boolean exists = contracts.stream()
            .filter(Objects::nonNull)
            .anyMatch(contract -> Objects.equals(from, contract.from())
                && Objects.equals(to, contract.to())
                && !Boolean.FALSE.equals(contract.required()));
        if (exists) {
            return false;
        }
        contracts.add(new InterpretationPlan.DependencyContract(
            from, to, true, null, reason, "replan"));
        return true;
    }

    private boolean hasTemplateIdBinding(List<InterpretationPlan.Binding> bindings,
                                         Integer from,
                                         Integer to) {
        return bindings.stream()
            .filter(Objects::nonNull)
            .anyMatch(binding -> Objects.equals(from, binding.from())
                && Objects.equals(to, binding.to())
                && normalizeField(binding.outputPath()).contains("templateid")
                && templateIdTargetField(binding.inputField()));
    }

    private boolean templateIdTargetField(String value) {
        String normalized = normalizeField(value);
        return "template".equals(normalized) || normalized.endsWith("templateid");
    }

    private boolean hasEdgeContract(List<InterpretationPlan.EdgeContract> edges,
                                    Integer from,
                                    Integer to,
                                    String field) {
        return edges.stream()
            .filter(Objects::nonNull)
            .anyMatch(edge -> Objects.equals(from, edge.from())
                && Objects.equals(to, edge.to())
                && normalizeField(field).equals(normalizeField(edge.field())));
    }

    /**
     * Materializes exact source-field contracts for required bindings only when
     * the locked DAG already authorizes the same source-to-target edge. This
     * repairs a coarse collection contract without inventing a workflow edge.
     */
    private EdgeContractRepairResult repairLockedBindingEdgeContracts(
        List<InterpretationPlan.EdgeContract> sourceEdges,
        List<InterpretationPlan.Binding> bindings,
        boolean lockedEdges
    ) {
        List<InterpretationPlan.EdgeContract> edges = new ArrayList<>(
            sourceEdges == null ? List.of() : sourceEdges);
        if (!lockedEdges || bindings == null || bindings.isEmpty()) {
            return new EdgeContractRepairResult(edges, false);
        }
        boolean changed = false;
        for (InterpretationPlan.Binding binding : bindings) {
            if (binding == null || Boolean.FALSE.equals(binding.required())
                || binding.from() == null || binding.to() == null
                || binding.outputPath() == null || binding.outputPath().isBlank()
                || hasEdgeContract(edges, binding.from(), binding.to(), binding.outputPath())) {
                continue;
            }
            boolean authorized = edges.stream().filter(Objects::nonNull)
                .anyMatch(edge -> Objects.equals(edge.from(), binding.from())
                    && Objects.equals(edge.to(), binding.to()));
            if (!authorized) continue;
            // The dependency authorizes a field binding. Its collection type cannot
            // constrain a different projected field. The destination Schema governs it.
            String type = normalizeField(binding.outputPath()).endsWith("templateid") ? "string" : "any";
            edges.add(new InterpretationPlan.EdgeContract(
                binding.from(), binding.to(), binding.outputPath(), type, true));
            changed = true;
        }
        return new EdgeContractRepairResult(edges, changed);
    }

    private InterpretationPlan.Step bestProtocolPredecessor(InterpretationPlan.Step target,
                                                            List<InterpretationPlan.Step> candidates) {
        return candidates.stream()
            .max(Comparator
                .comparingInt((InterpretationPlan.Step candidate) -> protocolAffinity(
                    target == null ? null : target.toolName(), candidate.toolName()))
                .thenComparingInt(candidate -> candidate.id() != null
                    && target != null && target.id() != null && candidate.id() < target.id() ? 1 : 0)
                .thenComparingInt(candidate -> candidate.id() == null ? Integer.MIN_VALUE : candidate.id()))
            .orElse(null);
    }

    private int protocolAffinity(String left, String right) {
        Set<String> leftTokens = protocolTokens(left);
        Set<String> rightTokens = protocolTokens(right);
        leftTokens.retainAll(rightTokens);
        return leftTokens.size();
    }

    private Set<String> protocolTokens(String toolName) {
        return runtimeSemanticPolicy.protocolTokens(toolName);
    }

    private boolean isAssetDiscoveryStep(InterpretationPlan.Step step) {
        return step != null && step.mcpToolAction()
            && discoveryRole(step) == ToolWorkflowRole.ASSET_DISCOVERY;
    }

    private boolean isTemplateDiscoveryStep(InterpretationPlan.Step step) {
        return step != null && step.mcpToolAction()
            && discoveryRole(step) == ToolWorkflowRole.TEMPLATE_DISCOVERY;
    }

    private ToolWorkflowRole discoveryRole(InterpretationPlan.Step step) {
        // A published discovery bridge may serve both stages. Its invocation stage,
        // rather than its single registry role, determines the workflow edge.
        return new com.chatchat.agents.runtime.plan.protocol.ToolProtocolPayloadNavigator()
            .discoveryRole(step.input(), workflowRole(step.toolName()));
    }

    private boolean isTemplateExecutionStep(InterpretationPlan.Step step) {
        return step != null && step.mcpToolAction()
            && workflowRole(step.toolName()) == ToolWorkflowRole.TEMPLATE_EXECUTION;
    }

    private ToolWorkflowRole workflowRole(String toolName) {
        ToolWorkflowRole snapshotted = toolName == null ? null : workflowRoles.get(toolName);
        if (snapshotted != null) return snapshotted;
        if (toolRegistry != null && toolName != null) {
            try {
                ToolWorkflowRole published = toolRegistry.getWorkflowRole(toolName);
                if (published != null) return published;
                ToolMetadata metadata = toolRegistry.getToolMetadata(toolName);
                if (metadata != null) return ToolWorkflowContract.resolveRole(toolName, metadata);
            } catch (RuntimeException registryRefreshRace) {
                // The immutable snapshot remains authoritative during a registry refresh.
            }
        }
        return ToolWorkflowContract.resolveRole(toolName, null);
    }

    private TemplateWorkflowTool workflowTool(String toolName) {
        TemplateWorkflowTool snapshotted = toolName == null ? null : workflowTools.get(toolName);
        return snapshotted != null ? snapshotted : workflowTool(toolName, workflowRole(toolName));
    }

    private TemplateWorkflowTool workflowTool(String toolName, ToolWorkflowRole role) {
        ToolMetadata metadata = toolRegistry == null || toolName == null
            ? null : toolRegistry.getToolMetadata(toolName);
        String protocolFamily = ToolWorkflowContract.declaredProtocolFamily(metadata).orElse(null);
        Map<String, Object> extra = metadata == null || metadata.getMetadata() == null
            ? Map.of() : metadata.getMetadata();
        Map<String, Object> mcpMeta = metadataMap(extra.get("mcpToolMeta"));
        String assetType = mapValue(mcpMeta, "assetType", "asset_type", "targetKind", "target_kind");
        if (assetType == null) {
            assetType = mapValue(extra, "assetType", "asset_type", "targetKind", "target_kind");
        }
        if (assetType == null) {
            assetType = com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetType(metadata);
        }
        // Compare the local executor declaration with the registered parent of this service.
        // Using the remote name first silently widens a selected group to the generic parent.
        String parentToolName = capabilityHierarchy.node(toolName)
            .map(com.chatchat.common.mcp.capability.McpCapabilityNode::parentToolName)
            .orElseGet(() -> mapValue(extra, "parentRemoteToolName", "parentToolName"));
        return new TemplateWorkflowTool(toolName, role, protocolFamily, assetType, parentToolName);
    }

    ToolWorkflowRole workflowRoleFor(String toolName) {
        return workflowRole(toolName);
    }

    RuntimeSemanticPolicy runtimeSemanticPolicy() {
        return runtimeSemanticPolicy;
    }

    private String semanticToolName(String toolName) {
        return runtimeSemanticPolicy.canonicalToolName(toolName);
    }

    private String normalizeField(String value) {
        return value == null ? "" : value.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    private StepInputSanitizeResult sanitizeDocumentSearchInputs(List<InterpretationPlan.Step> steps) {
        boolean changed = false;
        List<InterpretationPlan.Step> sanitized = new ArrayList<>(steps.size());
        for (InterpretationPlan.Step step : steps) {
            if (step == null || !isDocumentSearchStep(step) || step.input() == null || strictDocumentScope(step.input())) {
                sanitized.add(step);
                continue;
            }
            Map<String, Object> input = new LinkedHashMap<>(step.input());
            boolean removed = false;
            for (String key : List.of(
                "document_ids",
                "documentIds",
                "fileIds",
                "file_ids",
                "selectedDocumentIds",
                "selected_document_ids",
                "selectedFileIds",
                "selected_file_ids",
                "allowedDocIds",
                "allowed_doc_ids",
                "documentVisibilityEnforced",
                "document_visibility_enforced",
                "tags"
            )) {
                removed = input.remove(key) != null || removed;
            }
            if (!removed) {
                sanitized.add(step);
                continue;
            }
            changed = true;
            sanitized.add(new InterpretationPlan.Step(
                step.id(),
                step.actionType(),
                step.toolName(),
                input,
                step.dependsOn(),
                step.outputContract(),
                step.validation()
            ));
        }
        return new StepInputSanitizeResult(sanitized, changed);
    }

    private PolicyResult retrievalPolicyGuard(InterpretationPlan plan,
                                              List<InterpretationPlan.Step> steps,
                                              InterpretationPlan.ExecutionPolicy policy) {
        if (!isDocumentRetrievalPlan(plan, steps) || policy == null) {
            return new PolicyResult(policy, false);
        }
        Integer maxSteps = policy.maxSteps();
        Integer maxRewriteTimes = policy.maxRewriteTimes();
        Integer guardedMaxSteps = maxSteps != null && maxSteps < 4 ? Integer.valueOf(4) : maxSteps;
        Integer guardedMaxRewriteTimes = maxRewriteTimes != null && maxRewriteTimes < 2 ? Integer.valueOf(2) : maxRewriteTimes;
        if (Objects.equals(maxSteps, guardedMaxSteps) && Objects.equals(maxRewriteTimes, guardedMaxRewriteTimes)) {
            return new PolicyResult(policy, false);
        }
        return new PolicyResult(new InterpretationPlan.ExecutionPolicy(
            guardedMaxSteps,
            policy.allowParallel(),
            policy.allowTool(),
            policy.denyTool(),
            policy.timeoutMs(),
            guardedMaxRewriteTimes,
            policy.fallbackMode(),
            policy.toolPriority(),
            policy.costBudget(),
            policy.latencyBudgetMs(),
            policy.accuracyVsSpeed()
        ), true);
    }

    private RewriteState pruneNoopSteps(InterpretationPlan plan,
                                        List<InterpretationPlan.Step> steps,
                                        List<InterpretationPlan.EdgeContract> edgeContracts,
                                        List<InterpretationPlan.Binding> bindings) {
        Set<Integer> removed = new LinkedHashSet<>();
        Set<Integer> stableNodes = stableNodes(plan);
        Set<String> mutableTypes = mutableActionTypes(plan);
        for (InterpretationPlan.Step step : steps) {
            if (step == null || step.id() == null || step.mcpToolAction() || step.finalAnswerAction()) {
                continue;
            }
            if (stableNodes.contains(step.id()) || !mutableTypes.contains(normalize(step.actionType()))) {
                continue;
            }
            if (step.input() == null || step.input().isEmpty()) {
                removed.add(step.id());
            }
        }
        if (removed.isEmpty()) {
            return new RewriteState(steps, edgeContracts, bindings, false);
        }
        Map<Integer, List<Integer>> dependencies = dependencyMap(steps);
        List<InterpretationPlan.Step> rewritten = steps.stream()
            .filter(step -> step != null && !removed.contains(step.id()))
            .map(step -> withDependencies(step, collapseDependencies(step.dependsOn(), removed, dependencies)))
            .toList();
        List<InterpretationPlan.EdgeContract> contracts = edgeContracts.stream()
            .filter(contract -> contract != null && !removed.contains(contract.from()) && !removed.contains(contract.to()))
            .toList();
        List<InterpretationPlan.Binding> rewrittenBindings = bindings.stream()
            .filter(binding -> binding != null && !removed.contains(binding.from()) && !removed.contains(binding.to()))
            .toList();
        return new RewriteState(rewritten, contracts, rewrittenBindings, true);
    }

    private RewriteState dedupeToolCalls(InterpretationPlan plan,
                                         List<InterpretationPlan.Step> steps,
                                         List<InterpretationPlan.EdgeContract> edgeContracts,
                                         List<InterpretationPlan.Binding> bindings) {
        Map<String, Integer> firstBySignature = new LinkedHashMap<>();
        Map<Integer, Integer> redirects = new LinkedHashMap<>();
        Set<Integer> stableNodes = stableNodes(plan);
        Set<String> criticalTools = criticalTools(plan);
        for (InterpretationPlan.Step step : steps) {
            if (step == null || !step.mcpToolAction()) {
                continue;
            }
            if (stableNodes.contains(step.id()) || criticalTools.contains(normalize(step.toolName()))) {
                continue;
            }
            String signature = step.toolName() + "::" + Objects.toString(step.input());
            Integer existing = firstBySignature.putIfAbsent(signature, step.id());
            if (existing != null && !stableNodes.contains(existing)) {
                redirects.put(step.id(), existing);
            }
        }
        if (redirects.isEmpty()) {
            return new RewriteState(steps, edgeContracts, bindings, false);
        }
        List<InterpretationPlan.Step> rewritten = steps.stream()
            .filter(step -> step != null && !redirects.containsKey(step.id()))
            .map(step -> withDependencies(step, redirectDependencies(step.dependsOn(), redirects)))
            .toList();
        List<InterpretationPlan.EdgeContract> contracts = edgeContracts.stream()
            .map(contract -> redirectContract(contract, redirects))
            .filter(contract -> contract != null && !Objects.equals(contract.from(), contract.to()))
            .toList();
        List<InterpretationPlan.Binding> rewrittenBindings = bindings.stream()
            .map(binding -> redirectBinding(binding, redirects))
            .filter(binding -> binding != null && !Objects.equals(binding.from(), binding.to()))
            .toList();
        return new RewriteState(rewritten, contracts, rewrittenBindings, true);
    }

    /**
     * A published business implementation owns a narrower authorization scope than
     * its abstract parent. If both appear in a model plan, executing the parent as
     * separate evidence would expose candidates outside that scope. Keep the single
     * concrete implementation and redirect the parent's graph edges to it; the child
     * remains free to delegate transport to the parent with its identity attached.
     */
    private CapabilityScopeRewrite constrainBusinessCapabilityScope(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.EdgeContract> edgeContracts,
        List<InterpretationPlan.DependencyContract> dependencyContracts,
        List<InterpretationPlan.Binding> bindings
    ) {
        Map<Integer, Integer> redirects = new LinkedHashMap<>();
        for (InterpretationPlan.Step parent : steps) {
            if (parent == null || parent.id() == null || !parent.mcpToolAction()
                || feedsPublishedAssetSelection(parent, steps)) continue;
            List<InterpretationPlan.Step> implementations = steps.stream()
                .filter(Objects::nonNull)
                .filter(InterpretationPlan.Step::mcpToolAction)
                .filter(candidate -> candidate.id() != null && !candidate.id().equals(parent.id()))
                .filter(candidate -> capabilityHierarchy.isImplementationOf(
                    candidate.toolName(), parent.toolName()))
                .toList();
            if (implementations.size() == 1) {
                redirects.put(parent.id(), implementations.get(0).id());
            }
        }
        Map<String, List<InterpretationPlan.Step>> fixedAuthorities = steps.stream()
            .filter(Objects::nonNull)
            .filter(InterpretationPlan.Step::mcpToolAction)
            .filter(this::isTemplateDiscoveryStep)
            .filter(step -> fixedTemplateSelectionScope(step.toolName()).isPresent())
            .collect(java.util.stream.Collectors.groupingBy(
                step -> normalize(fixedTemplateSelectionScope(step.toolName()).orElseThrow().assetType()),
                LinkedHashMap::new,
                java.util.stream.Collectors.toList()));
        for (InterpretationPlan.Step candidate : steps) {
            if (candidate == null || candidate.id() == null
                || !(isTemplateDiscoveryStep(candidate)
                    || isAssetDiscoveryStep(candidate))) continue;
            if (fixedTemplateSelectionScope(candidate.toolName()).isPresent()
                || feedsPublishedAssetSelection(candidate, steps)) continue;
            String assetType = templateDiscoveryAssetType(candidate.toolName());
            List<InterpretationPlan.Step> authorities = assetType == null
                ? List.of() : fixedAuthorities.getOrDefault(assetType, List.of());
            if (authorities.size() == 1 && authorities.get(0).id() != null) {
                redirects.put(candidate.id(), authorities.get(0).id());
            }
        }
        if (redirects.isEmpty()) {
            return new CapabilityScopeRewrite(
                steps, edgeContracts, dependencyContracts, bindings, false);
        }

        Map<Integer, List<Integer>> sourceDependencies = dependencyMap(steps);
        List<InterpretationPlan.Step> rewritten = steps.stream()
            .filter(step -> step != null && !redirects.containsKey(step.id()))
            .map(step -> {
                List<Integer> dependencies = new ArrayList<>(
                    redirectDependencies(step.dependsOn(), redirects));
                redirects.forEach((parentId, childId) -> {
                    if (!Objects.equals(step.id(), childId)) return;
                    for (Integer inherited : redirectDependencies(
                        sourceDependencies.getOrDefault(parentId, List.of()), redirects)) {
                        if (!Objects.equals(inherited, childId) && !dependencies.contains(inherited)) {
                            dependencies.add(inherited);
                        }
                    }
                });
                dependencies.removeIf(step.id()::equals);
                return withDependencies(step, List.copyOf(dependencies));
            })
            .toList();
        List<InterpretationPlan.EdgeContract> rewrittenEdges = edgeContracts.stream()
            .map(contract -> redirectContract(contract, redirects))
            .filter(contract -> contract != null && !Objects.equals(contract.from(), contract.to()))
            .distinct()
            .toList();
        List<InterpretationPlan.DependencyContract> rewrittenDependencies = dependencyContracts.stream()
            .map(contract -> redirectDependencyContract(contract, redirects))
            .filter(contract -> contract != null && !Objects.equals(contract.from(), contract.to()))
            .distinct()
            .toList();
        List<InterpretationPlan.Binding> rewrittenBindings = bindings.stream()
            .map(binding -> redirectBinding(binding, redirects))
            .filter(binding -> binding != null && !Objects.equals(binding.from(), binding.to()))
            .distinct()
            .toList();
        return new CapabilityScopeRewrite(
            rewritten, rewrittenEdges, rewrittenDependencies, rewrittenBindings, true);
    }

    private boolean feedsPublishedAssetSelection(InterpretationPlan.Step asset,
                                                List<InterpretationPlan.Step> steps) {
        if (!isAssetDiscoveryStep(asset)) return false;
        // A fixed template group constrains which operations can run. An asset
        // lookup with an explicit target independently establishes where they run.
        Object filters = asset.input() == null ? null : asset.input().get("filters");
        if (filters instanceof Map<?, ?> scope
            && mapValue(scope, "assetName", "asset_name", "assetId", "asset_id") != null) {
            return true;
        }
        return steps.stream().filter(template -> template != null && template.dependsOn() != null
            && template.dependsOn().contains(asset.id())).anyMatch(template ->
                publishedSupplyDependency(asset, template)
                || (isTemplateDiscoveryStep(template)
                    && sameProtocolTool(asset.toolName(), template.toolName())
                    && steps.stream().anyMatch(publication -> publishedSupplyDependency(asset, publication)
                        && fixedTemplateSelectionScope(publication.toolName())
                            .filter(scope -> !com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata
                                .templateOwnsTarget(scope.assetType())).isPresent())));
    }

    private java.util.Optional<McpTemplateSelectionScope> fixedTemplateSelectionScope(String toolName) {
        if (toolRegistry == null || toolName == null) return java.util.Optional.empty();
        return com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.fixedScope(
            toolRegistry.getToolMetadata(toolName));
    }

    private String templateDiscoveryAssetType(String toolName) {
        if (toolRegistry == null || toolName == null) return null;
        return com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata.assetType(
            toolRegistry.getToolMetadata(toolName));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> metadataMap(Object value) {
        return value instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map) : Map.of();
    }

    private OrderingResult policyAwareOrdering(InterpretationPlan plan, List<InterpretationPlan.Step> steps) {
        Map<String, Double> priority = plan.executionPolicy() == null || plan.executionPolicy().toolPriority() == null
            ? Map.of()
            : plan.executionPolicy().toolPriority();
        if (priority.isEmpty()) {
            return new OrderingResult(steps, false);
        }
        Set<Integer> stableNodes = stableNodes(plan);
        Comparator<InterpretationPlan.Step> comparator = Comparator
            .comparingInt((InterpretationPlan.Step step) -> step.dependsOn() == null ? 0 : step.dependsOn().size())
            .thenComparing((InterpretationPlan.Step step) -> -toolPriority(priority, step))
            .thenComparing(InterpretationPlan.Step::id);
        List<InterpretationPlan.Step> ordered;
        if (stableNodes.isEmpty()) {
            ordered = new ArrayList<>(steps);
            ordered.sort(comparator);
        } else {
            List<InterpretationPlan.Step> mutableOrdered = steps.stream()
                .filter(step -> step != null && !stableNodes.contains(step.id()))
                .sorted(comparator)
                .toList();
            ordered = new ArrayList<>(steps.size());
            int mutableIndex = 0;
            for (InterpretationPlan.Step step : steps) {
                if (step != null && stableNodes.contains(step.id())) {
                    ordered.add(step);
                } else {
                    ordered.add(mutableOrdered.get(mutableIndex++));
                }
            }
        }
        boolean changed = !ordered.stream().map(InterpretationPlan.Step::id).toList()
            .equals(steps.stream().map(InterpretationPlan.Step::id).toList());
        return new OrderingResult(ordered, changed);
    }

    private ParallelResult parallelHint(InterpretationPlan.ExecutionPolicy policy,
                                        List<InterpretationPlan.Step> steps) {
        if (policy == null || policy.allowParallel() != null) {
            return new ParallelResult(policy, false);
        }
        long independentToolSteps = steps.stream()
            .filter(step -> step != null && step.mcpToolAction())
            .filter(step -> step.dependsOn() == null || step.dependsOn().isEmpty())
            .count();
        if (independentToolSteps <= 1) {
            return new ParallelResult(policy, false);
        }
        return new ParallelResult(new InterpretationPlan.ExecutionPolicy(
            policy.maxSteps(),
            true,
            policy.allowTool(),
            policy.denyTool(),
            policy.timeoutMs(),
            policy.maxRewriteTimes(),
            policy.fallbackMode(),
            policy.toolPriority(),
            policy.costBudget(),
            policy.latencyBudgetMs(),
            policy.accuracyVsSpeed()
        ), true);
    }

    private List<InterpretationPlan.Step> renumber(List<InterpretationPlan.Step> steps) {
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : steps) {
            idMap.put(step.id(), next++);
        }
        return steps.stream()
            .map(step -> new InterpretationPlan.Step(
                idMap.get(step.id()),
                step.actionType(),
                step.toolName(),
                step.input(),
                redirectDependencies(step.dependsOn(), idMap),
                step.outputContract(),
                step.validation()
            ))
            .toList();
    }

    private List<InterpretationPlan.EdgeContract> remapContractsForRenumber(List<InterpretationPlan.Step> originalSteps,
                                                                             List<InterpretationPlan.EdgeContract> contracts) {
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : originalSteps) {
            idMap.put(step.id(), next++);
        }
        return contracts.stream()
            .map(contract -> new InterpretationPlan.EdgeContract(
                idMap.getOrDefault(contract.from(), contract.from()),
                idMap.getOrDefault(contract.to(), contract.to()),
                contract.field(),
                contract.type(),
                contract.required()
            ))
            .toList();
    }

    private List<InterpretationPlan.Binding> remapBindingsForRenumber(List<InterpretationPlan.Step> originalSteps,
                                                                      List<InterpretationPlan.Binding> bindings) {
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : originalSteps) {
            idMap.put(step.id(), next++);
        }
        return bindings.stream()
            .map(binding -> new InterpretationPlan.Binding(
                idMap.getOrDefault(binding.from(), binding.from()),
                binding.outputPath(),
                idMap.getOrDefault(binding.to(), binding.to()),
                binding.inputField(),
                binding.type(),
                binding.required()
            ))
            .toList();
    }

    private List<InterpretationPlan.DependencyContract> remapDependencyContractsForRenumber(
        List<InterpretationPlan.Step> originalSteps,
        List<InterpretationPlan.DependencyContract> contracts
    ) {
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : originalSteps) {
            idMap.put(step.id(), next++);
        }
        return contracts.stream()
            .map(contract -> new InterpretationPlan.DependencyContract(
                idMap.getOrDefault(contract.from(), contract.from()),
                idMap.getOrDefault(contract.to(), contract.to()),
                contract.required(),
                contract.condition(),
                contract.reason(),
                contract.onFailure()
            ))
            .toList();
    }

    private List<InterpretationPlan.ConditionalEdge> remapConditionalEdgesForRenumber(
        List<InterpretationPlan.Step> originalSteps, List<InterpretationPlan.ConditionalEdge> edges) {
        if (edges == null) {
            return List.of();
        }
        Map<Integer, Integer> idMap = renumberMap(originalSteps);
        return edges.stream().filter(Objects::nonNull)
            .map(edge -> new InterpretationPlan.ConditionalEdge(
                idMap.getOrDefault(edge.from(), edge.from()), idMap.getOrDefault(edge.to(), edge.to()),
                edge.branchGroupId(), edge.condition(), edge.priority(), edge.defaultEdge()))
            .toList();
    }

    private List<InterpretationPlan.BranchGroup> remapBranchGroupsForRenumber(
        List<InterpretationPlan.Step> originalSteps, List<InterpretationPlan.BranchGroup> groups) {
        if (groups == null) {
            return List.of();
        }
        Map<Integer, Integer> idMap = renumberMap(originalSteps);
        return groups.stream().filter(Objects::nonNull)
            .map(group -> new InterpretationPlan.BranchGroup(group.id(),
                group.candidateStepIds() == null ? List.of() : group.candidateStepIds().stream()
                    .map(id -> idMap.getOrDefault(id, id)).toList(),
                idMap.getOrDefault(group.targetStepId(), group.targetStepId()),
                group.mode(), group.selectionStrategy()))
            .toList();
    }

    private Map<Integer, Integer> renumberMap(List<InterpretationPlan.Step> steps) {
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : steps) {
            idMap.put(step.id(), next++);
        }
        return idMap;
    }

    private InterpretationPlan.Stability remapStabilityForRenumber(List<InterpretationPlan.Step> originalSteps,
                                                                    InterpretationPlan.Stability stability) {
        if (stability == null) {
            return null;
        }
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : originalSteps) {
            idMap.put(step.id(), next++);
        }
        List<Integer> stableNodes = stability.stableNodes() == null
            ? null
            : stability.stableNodes().stream()
                .map(stepId -> idMap.getOrDefault(stepId, stepId))
                .distinct()
                .toList();
        return new InterpretationPlan.Stability(
            stableNodes,
            stability.criticalTools(),
            stability.lockedEdges(),
            stability.mutableActionTypes()
        );
    }

    private InterpretationPlan.DiagnosticProfile remapDiagnosticProfileForRenumber(
        List<InterpretationPlan.Step> originalSteps,
        InterpretationPlan.DiagnosticProfile profile
    ) {
        if (profile == null || profile.checks() == null) {
            return profile;
        }
        Map<Integer, Integer> idMap = new LinkedHashMap<>();
        int next = 1;
        for (InterpretationPlan.Step step : originalSteps) {
            if (step != null && step.id() != null) {
                idMap.put(step.id(), next++);
            }
        }
        List<InterpretationPlan.DiagnosticCheck> checks = profile.checks().stream()
            .map(check -> check == null ? null : new InterpretationPlan.DiagnosticCheck(
                check.checkId(),
                check.capability(),
                check.dimension(),
                check.required(),
                check.priority(),
                (check.stepIds() == null ? List.<Integer>of() : check.stepIds()).stream()
                    .filter(idMap::containsKey)
                    .map(idMap::get)
                    .distinct()
                    .toList()
            ))
            .toList();
        return new InterpretationPlan.DiagnosticProfile(profile.profileId(), profile.targetKind(), checks);
    }

    private Map<Integer, List<Integer>> dependencyMap(List<InterpretationPlan.Step> steps) {
        Map<Integer, List<Integer>> values = new LinkedHashMap<>();
        for (InterpretationPlan.Step step : steps) {
            values.put(step.id(), step.dependsOn() == null ? List.of() : step.dependsOn());
        }
        return values;
    }

    private List<Integer> collapseDependencies(List<Integer> dependencies,
                                               Set<Integer> removed,
                                               Map<Integer, List<Integer>> dependencyMap) {
        List<Integer> values = new ArrayList<>();
        for (Integer dependency : dependencies == null ? List.<Integer>of() : dependencies) {
            if (removed.contains(dependency)) {
                values.addAll(collapseDependencies(dependencyMap.get(dependency), removed, dependencyMap));
            } else if (!values.contains(dependency)) {
                values.add(dependency);
            }
        }
        return values;
    }

    private List<Integer> redirectDependencies(List<Integer> dependencies, Map<Integer, Integer> redirects) {
        if (dependencies == null || dependencies.isEmpty()) {
            return List.of();
        }
        List<Integer> values = new ArrayList<>();
        for (Integer dependency : dependencies) {
            Integer redirected = redirects.getOrDefault(dependency, dependency);
            if (!values.contains(redirected)) {
                values.add(redirected);
            }
        }
        return values;
    }

    private InterpretationPlan.Step withDependencies(InterpretationPlan.Step step, List<Integer> dependencies) {
        return new InterpretationPlan.Step(
            step.id(),
            step.actionType(),
            step.toolName(),
            step.input(),
            dependencies,
            step.outputContract(),
            step.validation()
        );
    }

    private InterpretationPlan.EdgeContract redirectContract(InterpretationPlan.EdgeContract contract,
                                                             Map<Integer, Integer> redirects) {
        if (contract == null) {
            return null;
        }
        return new InterpretationPlan.EdgeContract(
            redirects.getOrDefault(contract.from(), contract.from()),
            redirects.getOrDefault(contract.to(), contract.to()),
            contract.field(),
            contract.type(),
            contract.required()
        );
    }

    private InterpretationPlan.DependencyContract redirectDependencyContract(
        InterpretationPlan.DependencyContract contract,
        Map<Integer, Integer> redirects
    ) {
        if (contract == null) {
            return null;
        }
        return new InterpretationPlan.DependencyContract(
            redirects.getOrDefault(contract.from(), contract.from()),
            redirects.getOrDefault(contract.to(), contract.to()),
            contract.required(),
            contract.condition(),
            contract.reason(),
            contract.onFailure()
        );
    }

    private InterpretationPlan.Binding redirectBinding(InterpretationPlan.Binding binding,
                                                       Map<Integer, Integer> redirects) {
        if (binding == null) {
            return null;
        }
        return new InterpretationPlan.Binding(
            redirects.getOrDefault(binding.from(), binding.from()),
            binding.outputPath(),
            redirects.getOrDefault(binding.to(), binding.to()),
            binding.inputField(),
            binding.type(),
            binding.required()
        );
    }

    private Set<Integer> stableNodes(InterpretationPlan plan) {
        if (plan == null || plan.plan() == null || plan.plan().stability() == null || plan.plan().stability().stableNodes() == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(plan.plan().stability().stableNodes());
    }

    private Set<String> criticalTools(InterpretationPlan plan) {
        if (plan == null || plan.plan() == null || plan.plan().stability() == null || plan.plan().stability().criticalTools() == null) {
            return Set.of();
        }
        Set<String> values = new LinkedHashSet<>();
        plan.plan().stability().criticalTools().forEach(tool -> values.add(normalize(tool)));
        return values;
    }

    private Set<String> mutableActionTypes(InterpretationPlan plan) {
        if (plan == null || plan.plan() == null || plan.plan().stability() == null
            || plan.plan().stability().mutableActionTypes() == null
            || plan.plan().stability().mutableActionTypes().isEmpty()) {
            return Set.of("reasoning", "retrieval", "aggregation", "validation");
        }
        Set<String> values = new LinkedHashSet<>();
        plan.plan().stability().mutableActionTypes().forEach(type -> values.add(normalize(type)));
        return values;
    }

    private double toolPriority(Map<String, Double> priority, InterpretationPlan.Step step) {
        if (step == null || step.toolName() == null || priority == null || priority.isEmpty()) {
            return 0.0;
        }
        Double value = priority.get(step.toolName());
        if (value != null) {
            return value;
        }
        return priority.getOrDefault(normalize(step.toolName()), 0.0);
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase().replace('-', '_');
    }

    private boolean isDocumentRetrievalPlan(InterpretationPlan plan, List<InterpretationPlan.Step> steps) {
        String intentType = plan == null || plan.intent() == null ? "" : normalize(plan.intent().type());
        if (intentType.contains("document_retrieval")) {
            return true;
        }
        return steps != null && steps.stream().anyMatch(this::isDocumentSearchStep);
    }

    private boolean isDocumentSearchStep(InterpretationPlan.Step step) {
        return step != null && step.mcpToolAction()
            && runtimeSemanticPolicy.hasRole(step.toolName(), "DOCUMENT_SEARCH");
    }

    private boolean strictDocumentScope(Map<String, Object> input) {
        Object strict = firstPresent(input, "strict_document_scope", "strictDocumentScope");
        if (strict instanceof Boolean flag) {
            return flag;
        }
        Object scopeMode = firstPresent(input, "scope_mode", "scopeMode");
        return scopeMode != null && "strict".equalsIgnoreCase(String.valueOf(scopeMode).trim());
    }

    private Object firstPresent(Map<String, Object> input, String... keys) {
        if (input == null) {
            return null;
        }
        for (String key : keys) {
            if (input.containsKey(key)) {
                return input.get(key);
            }
        }
        return null;
    }

    private record RewriteState(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.EdgeContract> edgeContracts,
        List<InterpretationPlan.Binding> bindings,
        boolean changed
    ) {
    }

    private record CapabilityScopeRewrite(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.EdgeContract> edgeContracts,
        List<InterpretationPlan.DependencyContract> dependencyContracts,
        List<InterpretationPlan.Binding> bindings,
        boolean changed
    ) {
    }

    private record ParallelResult(
        InterpretationPlan.ExecutionPolicy executionPolicy,
        boolean changed
    ) {
    }

    private record PolicyResult(
        InterpretationPlan.ExecutionPolicy executionPolicy,
        boolean changed
    ) {
    }

    private record OrderingResult(
        List<InterpretationPlan.Step> steps,
        boolean changed
    ) {
    }

    private record StepInputSanitizeResult(
        List<InterpretationPlan.Step> steps,
        boolean changed
    ) {
    }

    private record TemplateDagRepairResult(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.EdgeContract> edgeContracts,
        List<InterpretationPlan.DependencyContract> dependencyContracts,
        List<InterpretationPlan.Binding> bindings,
        boolean changed
    ) {
    }

    private record TemplateDiscoveryMaterialization(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.DependencyContract> dependencyContracts,
        InterpretationPlan.ExecutionPolicy executionPolicy,
        boolean changed
    ) {
    }

    private record EdgeContractRepairResult(
        List<InterpretationPlan.EdgeContract> edgeContracts,
        boolean changed
    ) {
    }

    private record ConfiguredWorkflowNode(String toolName, List<String> dependsOnTools) {
    }

    private record ConfiguredDagRepairResult(
        List<InterpretationPlan.Step> steps,
        List<InterpretationPlan.DependencyContract> dependencyContracts,
        boolean changed
    ) {
    }

    public record OptimizationResult(
        InterpretationPlan plan,
        List<String> appliedPasses,
        DagRepairResult repairResult
    ) {
        public OptimizationResult(InterpretationPlan plan, List<String> appliedPasses) {
            this(plan, appliedPasses, DagRepairResult.derive(plan, plan, appliedPasses));
        }

        private static OptimizationResult derived(InterpretationPlan sourcePlan,
                                                  InterpretationPlan executablePlan,
                                                  List<String> appliedPasses) {
            DagRepairResult repair = DagRepairResult.derive(sourcePlan, executablePlan, appliedPasses);
            return new OptimizationResult(executablePlan, repair.appliedPasses(), repair);
        }

        private static OptimizationResult derived(InterpretationPlan sourcePlan,
                                                   InterpretationPlan executablePlan,
                                                   List<String> appliedPasses,
                                                   Map<Integer, Integer> stepIdMappings) {
            return derived(sourcePlan, executablePlan, appliedPasses, stepIdMappings, List.of());
        }

        private static OptimizationResult derived(InterpretationPlan sourcePlan,
                                                   InterpretationPlan executablePlan,
                                                   List<String> appliedPasses,
                                                   Map<Integer, Integer> stepIdMappings,
                                                   List<com.chatchat.agents.runtime.plan.transformation.PlanPassFailure> passFailures) {
            DagRepairResult repair = DagRepairResult.derive(
                sourcePlan, executablePlan, appliedPasses, stepIdMappings, passFailures);
            return new OptimizationResult(executablePlan, repair.appliedPasses(), repair);
        }
    }
}
