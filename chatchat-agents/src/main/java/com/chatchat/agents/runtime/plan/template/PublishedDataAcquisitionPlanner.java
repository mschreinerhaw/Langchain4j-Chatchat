package com.chatchat.agents.runtime.plan.template;

import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.tool.*;
import java.util.*;

/** Compiles an unambiguous published supply chain; semantic candidate admission stays in Runtime. */
public final class PublishedDataAcquisitionPlanner {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(PublishedDataAcquisitionPlanner.class);
    private final ToolRegistry registry;
    public PublishedDataAcquisitionPlanner(ToolRegistry registry) { this.registry=registry; }

    public InterpretationPlan bindDockerInspection(InterpretationPlan proposed, String query, List<String> authorized) {
        if (proposed == null || query == null || authorized == null || registry == null) return proposed;
        String words = query.toLowerCase(Locale.ROOT);
        if (!words.matches("(?s).*\\bdocker\\b.*")
                || !(words.contains("\u5bb9\u5668") || words.contains("\u955c\u50cf")
                    || words.matches("(?s).*\\b(?:containers?|images?)\\b.*"))) return proposed;

        List<String> publications = authorized.stream().distinct()
            .filter(name -> named(name, "container_runtime_supply_template_query")).toList();
        if (publications.size() != 1) return proposed;
        String publication = publications.get(0);
        if (proposed.steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
                .anyMatch(step -> !(named(step.toolName(), "server_capability_query")
                    || named(step.toolName(), "linux_command_execute") || publication.equals(step.toolName())))) {
            return proposed;
        }
        if (proposed.steps().stream().noneMatch(step -> step.mcpToolAction()
                && named(step.toolName(), "linux_command_execute"))) return proposed;

        InterpretationPlan compiled = compile(query, authorized, List.of(publication));
        if (compiled == null || compiled.steps().stream().noneMatch(step ->
                "asset".equals(step.input().get("stage")) && named(step.toolName(), "server_capability_query"))) {
            return proposed;
        }
        InterpretationPlan.ExecutionPolicy policy = proposed.executionPolicy();
        if (policy != null && policy.denyTool() != null
                && compiled.executionPolicy().allowTool().stream().anyMatch(policy.denyTool()::contains)) return proposed;
        if (policy != null) {
            var allow = new LinkedHashSet<>(policy.allowTool() == null ? List.of() : policy.allowTool());
            allow.addAll(compiled.executionPolicy().allowTool());
            int maxSteps = Math.max(policy.maxSteps() == null ? 0 : policy.maxSteps(), compiled.steps().size());
            policy = new InterpretationPlan.ExecutionPolicy(maxSteps, policy.allowParallel(),
                List.copyOf(allow), policy.denyTool(), policy.timeoutMs(), policy.maxRewriteTimes(), policy.fallbackMode(),
                policy.toolPriority(), policy.costBudget(), policy.latencyBudgetMs(), policy.accuracyVsSpeed());
        }
        return new InterpretationPlan(proposed.version(), proposed.intent(), proposed.context(),
            compiled.plan(), policy, proposed.review());
    }

    private boolean named(String name, String publisherName) {
        return name != null && (name.equals(publisherName) || name.endsWith("_" + publisherName));
    }

    public InterpretationPlan compile(String query,List<String> authorized,List<String> required) {
        if(registry==null || query==null || query.isBlank() || authorized==null) return unavailable("MISSING_COMPILATION_CONTEXT");
        boolean configured=required!=null && !required.isEmpty();
        if(configured && !authorized.containsAll(required)) return unavailable("REQUIRED_TOOL_NOT_AUTHORIZED");
        List<String> selected=new ArrayList<>(new LinkedHashSet<>(configured?required:authorized));
        List<String> fixed=selected.stream().filter(n->TemplateWorkflowMetadata.fixedScope(registry.getToolMetadata(n)).isPresent()).toList();
        // The publication is the candidate authority for its asset family. A directory is not
        // a second provider for the same configured supply chain.
        selected.removeIf(n->!fixed.contains(n) && fixed.stream().anyMatch(f->
            TemplateWorkflowMetadata.suppliesBoundDiscovery(registry.getToolMetadata(f),registry.getToolMetadata(n))));
        var plugins = TemplateWorkflowPluginRegistry.load();
        if (configured && selected.size() == 1 && fixed.equals(selected)) {
            TemplateWorkflowTool provider = descriptor(fixed.get(0));
            List<String> compatibleExecutors = authorized.stream().distinct().filter(name -> {
                if (role(name) != ToolWorkflowRole.TEMPLATE_EXECUTION) return false;
                TemplateWorkflowTool executor = descriptor(name);
                return plugins.resolve(executor).filter(plugin -> plugin.accepts(provider, executor)).isPresent();
            }).toList();
            if (compatibleExecutors.size() != 1) return unavailable("MISSING_OR_AMBIGUOUS_AUTHORIZED_TEMPLATE_EXECUTOR");
            selected.add(compatibleExecutors.get(0));
        }
        List<String> discoveries=selected.stream().filter(n->role(n)==ToolWorkflowRole.TEMPLATE_DISCOVERY).toList();
        List<String> executions=selected.stream().filter(n->role(n)==ToolWorkflowRole.TEMPLATE_EXECUTION).toList();
        // Multiple authorities or required operations need semantic planning. Optional unrelated
        // capabilities do not disable a configured, unambiguous data provider.
        if(discoveries.size()!=1 || executions.size()!=1 || selected.size()!=2) return unavailable("AMBIGUOUS_OR_ADDITIONAL_REQUIRED_CAPABILITIES");
        String discovery=discoveries.get(0),execution=executions.get(0);
        ToolMetadata metadata=registry.getToolMetadata(discovery);
        if((configured || authorized.size()>2) && TemplateWorkflowMetadata.fixedScope(metadata).isEmpty()) return unavailable("NO_FIXED_PUBLICATION_AUTHORITY");
        if(metadata!=null && metadata.getParameters()!=null && metadata.getParameters().stream().anyMatch(p->p!=null && "stage".equals(p.getName()) && p.getEnumValues()!=null && Arrays.asList(p.getEnumValues()).contains("asset"))) return unavailable("UNBOUND_STAGED_DISCOVERY");
        TemplateWorkflowTool provider=descriptor(discovery),executor=descriptor(execution);
        var plugin=plugins.resolve(executor).orElse(null);
        if(plugin==null || !plugin.accepts(provider,executor)) return unavailable("INCOMPATIBLE_EXECUTION_PROTOCOL");
        boolean publicationOwnsTargets = TemplateWorkflowMetadata.fixedScope(metadata)
            .filter(scope -> TemplateWorkflowMetadata.templateOwnsTarget(scope.assetType())).isPresent();
        List<String> assetProviders = publicationOwnsTargets ? List.of() : authorized.stream().distinct()
            .filter(name -> TemplateWorkflowMetadata.suppliesBoundDiscovery(metadata, registry.getToolMetadata(name)))
            .filter(name -> TemplateWorkflowMetadata.assetStages(registry.getToolMetadata(name))
                || role(name) == ToolWorkflowRole.ASSET_DISCOVERY)
            .toList();
        if (assetProviders.size() > 1) return unavailable("AMBIGUOUS_ASSET_DISCOVERY_CAPABILITIES");
        String assetProvider = assetProviders.isEmpty() ? null : assetProviders.get(0);
        int templateStep = assetProvider == null ? 1 : 2;
        int executionStep = templateStep + 1;
        int answerStep = executionStep + 1;
        List<InterpretationPlan.Step> steps=new ArrayList<>();
        List<InterpretationPlan.DependencyContract> dependencies=new ArrayList<>();
        List<String> allowed=new ArrayList<>();
        if (assetProvider != null) {
            Map<String, Object> assetInput = new LinkedHashMap<>(Map.of("query", query, "limit", 10));
            if (TemplateWorkflowMetadata.assetStages(registry.getToolMetadata(assetProvider))) {
                assetInput.put("stage", "asset");
            }
            steps.add(new InterpretationPlan.Step(1, "mcp_tool", assetProvider, assetInput, List.of(), null, null));
            dependencies.add(new InterpretationPlan.DependencyContract(1, templateStep, true, null,
                "Confirmed assets must precede published template discovery.", "stop"));
            allowed.add(assetProvider);
        }
        Map<String, Object> discoveryInput = TemplateWorkflowMetadata.fixedScope(metadata).isPresent()
            ? Map.of("filters", Map.of("intent", query)) : Map.of("query", query, "limit", 10);
        steps.add(new InterpretationPlan.Step(templateStep,"mcp_tool",discovery,discoveryInput,
            assetProvider == null ? List.of() : List.of(1),null,null));
        steps.add(new InterpretationPlan.Step(executionStep,"mcp_tool",execution,Map.of(),List.of(templateStep),null,null));
        steps.add(new InterpretationPlan.Step(answerStep,"final_answer","",Map.of("answer","Use the admitted tool evidence to answer the current question."),List.of(executionStep),null,null));
        dependencies.add(new InterpretationPlan.DependencyContract(templateStep,executionStep,true,null,
            "Published template provider must precede execution.","stop"));
        dependencies.add(new InterpretationPlan.DependencyContract(executionStep,answerStep,true,null,
            "Data execution must precede the answer.","stop"));
        allowed.add(discovery);allowed.add(execution);
        return new InterpretationPlan("1.0",new InterpretationPlan.Intent("mixed",query,"low"),
            new InterpretationPlan.Context(List.of("The publisher resolves bound assets and defines the fixed template set; the model extracts parameters."),
                List.of(),List.of(),List.of("Use only canonical asset context and returned template identities.")),
            new InterpretationPlan.Plan(steps,
                List.of(new InterpretationPlan.EdgeContract(templateStep,executionStep,plugin.templateIdOutputPath(),"string",true)),
                dependencies,List.of(new InterpretationPlan.Binding(templateStep,plugin.templateIdOutputPath(),executionStep,
                    plugin.templateIdInputPath(),"jsonpath",true)),null),
            new InterpretationPlan.ExecutionPolicy(steps.size(),true,allowed,List.of(),null,1,"partial_result"),
            new InterpretationPlan.Review(new InterpretationPlan.SelfCheck(1.0,0.0,true,List.of()),List.of()));
    }
    private InterpretationPlan unavailable(String reason) {
        log.info("Published data acquisition compilation deferred to semantic planning: reason={}",reason);
        return null;
    }
    private ToolWorkflowRole role(String name) { return ToolWorkflowContract.resolveRole(name,registry.getToolMetadata(name)); }
    private TemplateWorkflowTool descriptor(String name) {
        ToolMetadata metadata=registry.getToolMetadata(name);
        return new TemplateWorkflowTool(name,role(name),ToolWorkflowContract.declaredProtocolFamily(metadata).orElse(null),TemplateWorkflowMetadata.assetType(metadata));
    }
}
