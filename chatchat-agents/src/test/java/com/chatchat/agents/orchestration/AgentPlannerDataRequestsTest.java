package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;
import com.chatchat.agents.orchestration.presentation.AgentLifecyclePresentationPolicy;
import com.chatchat.agents.runtime.context.AgentRoleAnalysisContext;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.mcp.capability.McpTemplateSelectionScope;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.plan.InterpretationPlanOptimizer;
import com.chatchat.agents.runtime.plan.InterpretationPlanValidator;
import com.chatchat.agents.runtime.plan.InterpretationExecutionProtocol;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.common.tool.ToolOutput;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentPlannerDataRequestsTest {
    private final AgentPlanner planner = new AgentPlanner(null, new ObjectMapper());
    private final PlannerValidationContext context = new PlannerValidationContext(
        List.of(), false, false, null, null, List.of("approved_diagnostic"), "Check the system",
        Map.of(), null, List.of(Map.of("tool", "legacy_step", "required", true)), null, List.of("approved_diagnostic"));

    @Test
    void presentsTheValidatedInterpretationWithoutExecutionArguments() throws Exception {
        var plan = new ObjectMapper().readTree("""
            {"user_intent":"Explain object creation","required_data":["Object guide","Report samples"],
             "analysis_requirement":"Cite available examples","tool_calls":[{"parameters":{"secret":"internal-value"}}]}
            """);
        assertThat(AgentPlanner.interpretationPresentation(plan))
            .contains("Explain object creation", "- Object guide", "- Report samples", "Cite available examples")
            .doesNotContain("tool_calls", "internal-value");
    }

    @Test
    void resumesPlanningFromTheReviewedClineInterpretationWithoutCallingClineAgain() {
        var port = mock(InterpretationPlanEnhancementPort.class);
        when(port.limits()).thenCallRealMethod();
        var saved = new InterpretationPlanEnhancementPort.Result("PLAN_COMPLETED", "task", null, """
                {"user_intent":"Explain the concept","required_data":[],"analysis_requirement":"Give an example"}
                """, 1, 20);
        planner.setPlanEnhancement(port);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Explain a concept", "", List.of(), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of("taskType", "QA"),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false));
        var plans = new java.util.ArrayList<String>();
        var review = new AgentStageReview.Session() {
            @Override
            public <T> T checkpoint(AgentStageReview.Stage stage, Class<T> type,
                    java.util.function.Supplier<T> work, java.util.function.Function<T, String> presentation) {
                assertThat(stage).isEqualTo(AgentStageReview.Stage.UNDERSTAND);
                T receipt = type.cast(saved);
                assertThat(presentation.apply(receipt)).isNull();
                return receipt;
            }

            @Override
            public void publish(AgentStageReview.Stage stage, String milestone, String text) {
                assertThat(stage).isEqualTo(AgentStageReview.Stage.PLAN);
                plans.add(text);
            }
        };

        assertThat(AgentStageReview.withSession(review, () -> planner.plan(request)).decision().executionPlan())
            .containsEntry("plannerEnhancementStatus", "PLAN_ACCEPTED");
        assertThat(plans).singleElement().asString().contains("Explain the concept", "Give an example");
        verify(port, org.mockito.Mockito.never()).enhance(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void appliesThePersistedBusinessResponseWithoutRegeneratingInterpretation() {
        var port = mock(InterpretationPlanEnhancementPort.class);
        when(port.limits()).thenCallRealMethod();
        when(port.supportsPlanningInput()).thenReturn(true);
        planner.setPlanEnhancement(port);
        var stored = new AgentStageReview.PlanningInput("""
            {"user_intent":"Explain the findings","required_data":[],
             "interaction":{"schemaVersion":"1.0","type":"TEXT_INPUT","title":"Which time range?"}}
            """, "native-task", null, "Previous business day");
        var session = mock(AgentStageReview.Session.class);
        when(session.supportsPlanningInput()).thenReturn(true);
        when(session.planningInput()).thenReturn(stored);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Explain the findings", "", List.of(), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of("taskType", "QA"),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false));

        var result = AgentStageReview.withSession(session, () -> planner.plan(request)).decision().executionPlan();
        assertThat(result).containsEntry("plannerEnhancementStatus", "PLAN_ACCEPTED");
        assertThat(result.get("plannerEnhancementUserIntent").toString()).contains("Previous business day");
        verify(session).applyPlanningInput();
        verify(port, org.mockito.Mockito.never()).enhance(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void newInterpretationContractAllowsNarrativeOnlyAndRejectsToolCalls() {
        var frozen = new ObjectMapper().createObjectNode().put("contractVersion", "interpretation-plan-enhancement.v4");
        String explanation = """
            {"user_intent":"Review account 0001","required_data":["Account positions"]}
            """;
        assertThat(planner.reviewEnhancementCandidate(explanation, frozen).status()).isEqualTo("PASSED");
        String oldExplanation = """
            {"user_intent":"Review account 0001","required_data":["Account positions"],"asset_keywords":["0001"]}
            """;
        assertThat(planner.reviewEnhancementCandidate(oldExplanation, frozen).status()).isEqualTo("REJECTED");
        frozen.put("contractVersion", "interpretation-plan-enhancement.v3");
        assertThat(planner.reviewEnhancementCandidate(oldExplanation, frozen).status()).isEqualTo("PASSED");
        frozen.put("contractVersion", "interpretation-plan-enhancement.v4");
        assertThat(planner.reviewEnhancementCandidate("""
            {"user_intent":"Review status","required_data":[],"tool_calls":[]}
            """, frozen).status()).isEqualTo("REJECTED");
        assertThat(planner.reviewEnhancementCandidate("""
            {"user_intent":"Review status","required_data":[false]}
            """, frozen).status()).isEqualTo("REJECTED");
    }

    @Test
    void javaAssemblyUsesPublishedDependenciesAndOnlyAuthorizedTools() throws Exception {
        var available = List.of("first_source", "dependent_source", "independent_source");
        var query = "Inspect the system";
        var workflow = List.of(Map.of("tool", "first_source", "required", true),
            Map.of("tool", "dependent_source", "required", true, "dependsOnTools", List.of("first_source")));
        var validation = new PlannerValidationContext(List.of("first_source", "dependent_source"), false, false,
            null, null, available, query, Map.of(), null, workflow);
        var interpretation = new ObjectMapper().readTree("""
            {"user_intent":"Review status","required_data":["service health"]}
            """);
        var result = planner.assembleInterpretation(interpretation, validation, List.of("independent_source"));
        assertThat(result.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("runtimeAssembledWorkflow", true).containsEntry("plannerEnhancementPlannedMcpCalls", 3L);
        var steps = result.interpretationPlan().steps();
        assertThat(steps).filteredOn(step -> "dependent_source".equals(step.toolName())).singleElement()
            .satisfies(step -> assertThat(step.dependsOn()).containsExactly(1));
        assertThat(steps).filteredOn(step -> "independent_source".equals(step.toolName())).singleElement()
            .satisfies(step -> assertThat(step.dependsOn()).isEmpty());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> planner.assembleInterpretation(interpretation,
            validation, List.of("unauthorized"))).isInstanceOf(IllegalArgumentException.class);
    }

    private ToolRegistry businessRegistry(String generic, String fixed, String executor) {
        var registry = mock(ToolRegistry.class);
        var tools = List.of(generic, fixed, executor);
        when(registry.getAllToolNames()).thenReturn(Set.copyOf(tools));
        tools.forEach(tool -> when(registry.hasTool(tool)).thenReturn(true));
        for (String discovery : List.of(generic, fixed)) {
            when(registry.getWorkflowRole(discovery)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
            var publication = new java.util.LinkedHashMap<String, Object>();
            publication.put("assetType", "api_service");
            if (fixed.equals(discovery)) {
                publication.put(McpTemplateSelectionScope.METADATA_KEY,
                    McpTemplateSelectionScope.fixedBinding("api_service").toMetadata());
            }
            when(registry.getToolMetadata(discovery)).thenReturn(ToolMetadata.builder().id(discovery).metadata(Map.of(
                "mcpToolMeta", Map.copyOf(publication), ToolWorkflowContract.METADATA_KEY,
                ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.api-template.v1", "parameters")
            )).build());
        }
        when(registry.getWorkflowRole(executor)).thenReturn(ToolWorkflowRole.TEMPLATE_EXECUTION);
        when(registry.getToolMetadata(executor)).thenReturn(ToolMetadata.builder().id(executor).metadata(Map.of(
            "mcpToolMeta", Map.of("assetType", "api_service"), ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.api-template.v1", "parameters"),
            "argumentBindingPolicy", Map.ofEntries(
                Map.entry("logicalContextKeys", List.of("assetName")),
                Map.entry("concreteTargetFields", List.of("endpointId")),
                Map.entry("rawExecutionFields", List.of("body")),
                Map.entry("targetKindFields", List.of("targetKind")),
                Map.entry("filterProtocolFields", List.of("trace")),
                Map.entry("filterFieldAliases", Map.of()),
                Map.entry("logicalFilterFields", List.of("assetName")),
                Map.entry("identityField", "assetName"),
                Map.entry("semanticField", "intent"),
                Map.entry("executionProtocolBindings", Map.of("mcp.api-template.v1", "HTTP_EXECUTION")),
                Map.entry("executionValidationFields", Map.of("HTTP_EXECUTION", List.of("body"))),
                Map.entry("requiredParametersByTemplateSuffix", Map.of()),
                Map.entry("assetIdentityForbiddenParameterFields", List.of("parameters.endpointId")),
                Map.entry("requiredExecutionContextFields", Map.of()))
        )).build());
        return registry;
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void defaultInheritsBindingsEvenForPublishedDiscoveryWorkflow(boolean fixed) throws Exception {
        assertThat(BusinessExecutionMode.parse("PUBLISHED_DAG")).isEqualTo(BusinessExecutionMode.JAVA_DAG);
        var registry = businessRegistry("directory","discovery","execute");
        var mapper = new ObjectMapper();
        var runtime = new AgentPlanner(registry, mapper);
        var dag = fixed ? List.of(Map.of("tool","discovery","required",true)) : List.of();
        var validation = new PlannerValidationContext(List.of("discovery"),true,false,null,null,
            List.of("discovery","execute"),"Review",Map.of(),null,dag);
        var input = mapper.readTree("""
            {"user_intent":"Review","asset_keywords":[],"data_scope":"EXTERNAL"}
            """);
        var decision = runtime.assembleInterpretation(input,validation,List.of());
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid",true);
        var plan = decision.interpretationPlan();
        assertThat(plan.plan().bindings()).anyMatch(b -> b.from()==1 && b.to()==2 && b.required());
        assertThat(plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
            .map(InterpretationPlan.Step::toolName)).containsExactly("discovery","execute");
        var denied = new PlannerValidationContext(List.of("discovery"),true,false,null,null,
            List.of("discovery"),"Review",Map.of(),null,dag);
        assertThat(runtime.assembleInterpretation(input,denied,List.of()).executionPlan())
            .containsEntry("interpretationPlanValid",false);
        ((com.fasterxml.jackson.databind.node.ObjectNode)input).put("data_scope","TEMPLATE_INFO");
        var info = runtime.assembleInterpretation(input,validation,List.of());
        assertThat(info.executionPlan()).containsEntry("interpretationPlanValid",true);
        assertThat(info.interpretationPlan().steps()).noneMatch(step -> "execute".equals(step.toolName()));
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void discoveryOnlyWorkflowReachesBindingAndChecksBeforeFinal(boolean complete) throws Exception {
        var registry = businessRegistry("directory","discovery","execute");
        var mapper = new ObjectMapper();
        var runtime = new AgentPlanner(registry,mapper);
        var dag = List.of(Map.of("tool","discovery","required",true));
        var allowed = List.of("discovery","execute");
        var validation = new PlannerValidationContext(List.of("discovery"),true,false,null,null,
            allowed,"Review",Map.of(),null,dag);
        var input = mapper.readTree("""
            {"user_intent":"Review","asset_keywords":[],"data_scope":"EXTERNAL"}
            """);
        var plan = runtime.assembleInterpretation(input,validation,List.of()).interpretationPlan();
        var service = mock(ToolRuntimeService.class);
        var calls = new java.util.ArrayList<String>();
        when(service.execute(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            ToolRuntimeRequest request = invocation.getArgument(0);
            String name = request.getToolName();
            calls.add(name);
            if ("execute".equals(name)) {
                assertThat(request.getToolInput().getParameters().toString()).contains("year","2025","sample");
            }
            return new ToolRuntimeExecution(ToolOutput.success("discovery".equals(name)
                ? Map.of("period","2025","templates",java.util.stream.IntStream.range(0,10)
                    .mapToObj(i -> Map.of("templateId",i==4?"sample":"other-"+i,"executionTool","execute",
                        "parameterSchema",Map.of("type","object","required",List.of("year"),
                            "properties",Map.of("year",Map.of("type","string"))))).toList())
                : Map.of("records",List.of(Map.of("value",1)),"sourceComplete",complete,"complete",complete)),
                registry.getToolMetadata(name),null,"success",Map.of());
        });
        var engine = new InterpretationPlanRuntime(service,new InterpretationPlanValidator(),
            new InterpretationPlanOptimizer(registry),null,
            review -> new InterpretationPlanRuntime.StepReview(true,"selected",
                "discovery".equals(review.step().toolName())?Map.of("selectedTemplateIds",List.of("sample"),
                    "publishedSupplyCounts",Map.of("requiredTemplateCount",1)):Map.of()),
            request -> {
                calls.add("bind");
                return new InterpretationPlanRuntime.DagDecision(InterpretationExecutionProtocol.VERSION,"execute_step",
                    List.of(2),"bind",null,Map.of("parameterProtocols",List.of(Map.of(
                        "protocol_version",InterpretationExecutionProtocol.TEMPLATE_PARAMETER_PROTOCOL_VERSION,
                        "step_id",2,"template_id","sample","unresolved_parameters",List.of(),
                        "arguments",Map.of("year",Map.of("value","2025","source","tool_result",
                            "evidence",Map.of("step_id",1,"output_path","$.period")))))));
            });
        when(service.resolveOutputForEvidenceReview(org.mockito.ArgumentMatchers.any(ToolOutput.class))).thenCallRealMethod();
        var host = new AgentOrchestrationEngine(mock(dev.langchain4j.model.chat.ChatModel.class),registry,
            service,mapper,new com.chatchat.common.config.ModelsConfig());
        engine.setFinalEvidenceCheck(steps -> {
            calls.add("check");
            var supply = InterpretationAnalysisSession.acquisitionStatus(host,Map.of(),steps,List.of("execute"));
            assertThat(supply).containsEntry("deliveryComplete",complete);
            return supply;
        });
        var result = engine.execute(new InterpretationPlanRuntime.ExecutionRequest(plan,registry,allowed,
            "tenant","request","session","user",Map.of("requireTemplateParameterProtocol",true,"authoritativeWorkflowDag",dag)));
        assertThat(calls).as("%s: %s",result.status(),result.errorMessage()).containsExactly("discovery","bind","execute","check");
        assertThat(result.success()).isEqualTo(complete);
        assertThat(result.steps().stream().anyMatch(s -> "final_answer".equals(s.actionType()))).isEqualTo(complete);
    }

    // Monitor snapshots supply order and dependency topology only. All tools use simulated metadata.
    @ParameterizedTest(name = "{0} ({1} observed)")
    @org.junit.jupiter.params.provider.CsvFileSource(resources="/published-workflow-shapes.csv")
    void replayPublishedTopology(String shape, int count, String ordered, String links) throws Exception {
        var names = List.of(ordered.split("[+]"));
        var registry = businessRegistry("directory","provider","executor");
        var allowed = new java.util.LinkedHashSet<>(names);
        allowed.add("executor");
        var dag = new java.util.ArrayList<Map<String,Object>>();
        for (int i = 0; i < names.size(); i++) {
            var depends = new java.util.ArrayList<String>();
            for (var link : links.split("[+]")) {
                if (link.equals("-")) continue;
                var pair = link.split(">");
                if (Integer.parseInt(pair[0]) == i+1) depends.add(names.get(Integer.parseInt(pair[1])-1));
            }
            var name = names.get(i);
            dag.add(Map.of("tool",name,"required",!name.startsWith("optional"),"dependsOnTools",depends));
        }
        var mandatory = names.stream().filter(name -> !name.startsWith("optional")).toList();
        var ctx = new PlannerValidationContext(mandatory,true,false,null,null,List.copyOf(allowed),"Review",Map.of(),null,dag);
        var mapper = new ObjectMapper();
        var result = new AgentPlanner(registry,mapper).assembleInterpretation(mapper.valueToTree(
            Map.of("user_intent","Review","asset_keywords",List.of(),"data_scope","EXTERNAL")),ctx,List.of());
        assertThat(result.executionPlan()).as("%s",result.executionPlan().get("interpretationPlanRuntimeIssues"))
            .containsEntry("interpretationPlanValid",true);
        var plan = result.interpretationPlan();
        var steps = plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction).toList();
        String provider = mandatory.contains("provider") ? "provider" : "directory";
        assertThat(steps).extracting(InterpretationPlan.Step::toolName).containsExactlyInAnyOrder(provider,"executor");
        var source = steps.stream().filter(s -> provider.equals(s.toolName())).findFirst().orElseThrow();
        var target = steps.stream().filter(s -> "executor".equals(s.toolName())).findFirst().orElseThrow();
        assertThat(target.dependsOn()).contains(source.id());
        assertThat(plan.plan().bindings()).anyMatch(b -> source.id().equals(b.from()) && target.id().equals(b.to()));
    }

    @Test void omittedOptionalToolCannotSatisfyAnExplicitDependency() throws Exception {
        var registry = businessRegistry("directory","provider","executor");
        var ctx = new PlannerValidationContext(List.of("provider"),true,false,null,null,
            List.of("provider","executor"),"Review",Map.of(),null,List.of());
        var mapper = new ObjectMapper();
        var plan = new AgentPlanner(registry,mapper).assembleInterpretation(mapper.valueToTree(
            Map.of("user_intent","Review","asset_keywords",List.of(),"data_scope","EXTERNAL")),ctx,List.of())
            .interpretationPlan();
        var dag = List.of(Map.of("tool","optional","required",false),
            Map.of("tool","executor","required",true,"dependsOnTools",List.of("optional")));
        assertThat(new InterpretationPlanValidator().validate(plan,registry,Set.of("provider","executor","optional"),
            dag,"offline").errors().toString()).contains("configured dependency optional");
    }

    private ToolRegistry simulatedServices() {
        var registry = businessRegistry("directory", "alpha", "runA");
        var other = businessRegistry("catalog", "beta", "runB");
        var names = Set.of("alpha","runA","beta","runB","docs");
        when(registry.getAllToolNames()).thenReturn(names);
        for (String tool : names) {
            when(registry.hasTool(tool)).thenReturn(true);
            if (tool.equals("docs")) {
                when(registry.getWorkflowRole(tool)).thenReturn(ToolWorkflowRole.DIRECT);
                when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool)
                    .dataType("DOCUMENT_SEARCH").metadata(Map.of()).build());
                continue;
            }
            boolean second = tool.equals("beta") || tool.equals("runB");
            var source = second ? other : registry;
            var attrs = new java.util.LinkedHashMap<>(source.getToolMetadata(tool).getMetadata());
            attrs.put("serviceId",second ? "service-b" : "service-a");
            boolean provider = source.getWorkflowRole(tool)==ToolWorkflowRole.TEMPLATE_DISCOVERY;
            attrs.put(provider ? "parentRemoteToolName" : "templateDiscoveryTool", "opaque-parent");
            var role = source.getWorkflowRole(tool);
            when(registry.getWorkflowRole(tool)).thenReturn(role);
            when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().id(tool).metadata(attrs).build());
        }
        return registry;
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "alpha,runA,runA", "alpha+docs,runA,runA", "alpha,runB,deny",
        "alpha,runA+runB,runA", "alpha+beta,runA+runB,runA+runB",
        "alpha+beta,runA,deny", "alpha+docs,runB,deny", "alpha+runA,runA,runA",
        "alpha+runB,runB,deny", "beta+alpha,runA+runB,runB+runA", "alpha+beta+runA,runA+runB,runA+runB"
    })
    void publishedRoutesStayScoped(String chosen, String granted, String expected) throws Exception {
        var registry = simulatedServices();
        var selected = List.of(chosen.split("[+]"));
        var allowed = java.util.stream.Stream.concat(selected.stream(),List.of(granted.split("[+]")).stream()).distinct().toList();
        var workflow = selected.stream().map(tool -> Map.of("tool",tool,"required",true)).toList();
        var ctx = new PlannerValidationContext(selected,true,false,null,null,allowed,"Review",Map.of(),null,workflow);
        var mapper = new ObjectMapper();
        var result = new AgentPlanner(registry,mapper).assembleInterpretation(
            mapper.valueToTree(Map.of("user_intent","Review","asset_keywords",List.of(),"data_scope","EXTERNAL")),ctx,List.of());
        var audit = result.executionPlan();
        if ("deny".equals(expected)) {
            assertThat(audit).containsEntry("interpretationPlanValid",false);
            return;
        }
        assertThat(audit).as("%s",audit.get("interpretationPlanRuntimeIssues")).containsEntry("interpretationPlanValid",true);
        var plan = result.interpretationPlan();
        var executors = List.of(expected.split("[+]"));
        assertThat(audit).containsEntry("plannerEnhancementRequiredExecutors",executors);
        var names = plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction)
            .collect(java.util.stream.Collectors.toMap(InterpretationPlan.Step::id,InterpretationPlan.Step::toolName));
        assertThat(names.values()).containsAll(selected).doesNotHaveDuplicates();
        assertThat(names.values().stream().filter(name -> registry.getWorkflowRole(name)==ToolWorkflowRole.TEMPLATE_EXECUTION))
            .containsExactlyInAnyOrderElementsOf(executors);
        for (var executor : executors) {
            var provider = executor.equals("runA") ? "alpha" : "beta";
            assertThat(plan.plan().bindings().stream().filter(b -> executor.equals(names.get(b.to())))
                .map(b -> names.get(b.from()))).containsExactly(provider);
        }
    }

    @Test void twoSourcesCannotSilentlyShareOneScalarBinding() throws Exception {
        var registry = simulatedServices();
        registry.getToolMetadata("beta").getMetadata().put("serviceId","service-a");
        var ctx = new PlannerValidationContext(List.of("alpha","beta"),true,false,null,null,
            List.of("alpha","beta","runA"),"Review",Map.of(),null,List.of());
        var mapper = new ObjectMapper();
        var decision = new AgentPlanner(registry,mapper).assembleInterpretation(mapper.valueToTree(
            Map.of("user_intent","Review","asset_keywords",List.of(),"data_scope","EXTERNAL")),ctx,List.of());
        assertThat(decision.reason()).isEqualTo("NO_AUTHORIZED_DATA_PATH");
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid",false);
    }

    @Test void sameProtocolAndServiceCannotOverrideParentDeclaration() throws Exception {
        var registry = simulatedServices();
        registry.getToolMetadata("runA").getMetadata().put("templateDiscoveryTool","unrelated");
        var ctx = new PlannerValidationContext(List.of("alpha"),true,false,null,null,List.of("alpha","runA"),
            "Review",Map.of(),null,List.of());
        var mapper = new ObjectMapper();
        assertThat(new AgentPlanner(registry,mapper).assembleInterpretation(mapper.valueToTree(
            Map.of("user_intent","Review","asset_keywords",List.of(),"data_scope","EXTERNAL")),ctx,List.of())
            .executionPlan()).containsEntry("interpretationPlanValid",false);
    }

    @Test void missingOrFailedExecutorCannotBorrowUnrelatedEvidence() {
        var ready = Map.<String,Object>of("deliveryComplete",true,"status","DATASET_READY");
        var required = List.of("execute");
        assertThat(InterpretationAnalysisSession.enforceReceipts(List.of(),required,ready))
            .containsEntry("status","NOT_EXECUTED").containsEntry("deliveryComplete",false);
        var failed = new InterpretationPlanRuntime.StepExecution(2,"mcp_tool","execute",false,null,"failed",null,null,1);
        assertThat(InterpretationAnalysisSession.enforceReceipts(List.of(failed),required,ready))
            .containsEntry("status","EXECUTION_FAILED").containsEntry("deliveryComplete",false);
    }

    @Test void publishedModeInheritsOnlyOneAuthorizedExecutor() throws Exception {
        var registry = businessRegistry("directory","discovery","execute");
        var mapper = new ObjectMapper();
        var planner = new AgentPlanner(registry, mapper);
        var input = mapper.readTree("{\"user_intent\":\"Review\",\"required_data\":[\"positions\"]}");
        assertThat(BusinessExecutionMode.parse("PUBLISHED_DAG")).isEqualTo(BusinessExecutionMode.JAVA_DAG);
        var validation = new PlannerValidationContext(List.of("discovery"),true,false,null,null,
            List.of("discovery","execute"),"Review",Map.of(),null,List.of());
        var decision = planner.assembleInterpretation(input,validation,List.of());
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid",true);
        var steps = decision.interpretationPlan().steps();
        assertThat(steps.stream().filter(InterpretationPlan.Step::mcpToolAction)
            .map(InterpretationPlan.Step::toolName)).containsExactly("discovery","execute");
        assertThat(steps.get(1).dependsOn()).contains(steps.get(0).id());
        var limited = new PlannerValidationContext(List.of("discovery"),true,false,null,null,
            List.of("discovery"),"Review",Map.of(),null,List.of());
        var restricted = planner.assembleInterpretation(input,limited,List.of());
        if (restricted.interpretationPlan()!=null)
            assertThat(restricted.interpretationPlan().steps()).noneMatch(step -> "execute".equals(step.toolName()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fixedBusinessDiscoverySatisfiesMandatoryGenericDiscoveryAfterAssembly(boolean configuredDag) throws Exception {
        String generic = "mcp_chatchat_mcp_server_api_service_query";
        String fixed = "mcp_chatchat_mcp_server_customer_service_template_query";
        String executor = "mcp_chatchat_mcp_server_api_template_execute";
        var registry = businessRegistry(generic, fixed, executor);
        var tools = List.of(generic, fixed, executor);
        var workflow = configuredDag ? List.of(Map.of("tool", generic, "required", true),
            Map.of("tool", fixed, "required", true, "dependsOnTools", List.of(generic)),
            Map.of("tool", executor, "required", true, "dependsOnTools", List.of(fixed))) : List.of();
        var validation = new PlannerValidationContext(tools, true, false, null, null, tools,
            "Review the customer asset position", Map.of(), null, workflow);
        var mapper = new ObjectMapper();

        var decision = new AgentPlanner(registry, mapper).assembleInterpretation(mapper.readTree("""
            {"user_intent":"Review the customer asset position","required_data":["holdings"]}
            """), validation, List.of());

        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("interpretationPlanRuntimeIssues", List.of());
        var steps = decision.interpretationPlan().steps();
        assertThat(steps.stream().filter(InterpretationPlan.Step::mcpToolAction).map(InterpretationPlan.Step::toolName))
            .containsExactly(fixed, executor);
        assertThat(steps.get(1).dependsOn()).contains(steps.get(0).id());
        assertThat(steps.get(2).dependsOn()).contains(steps.get(1).id());
    }

    @Test
    void workflowAssemblyFailureReportsItsOwnReason() {
        var failure = AgentLifecyclePresentationPolicy.planFailure("WORKFLOW_ASSEMBLY_REJECTED");
        assertThat(failure.outcome().reason()).isEqualTo("WORKFLOW_ASSEMBLY_REJECTED");
        assertThat(failure.message()).contains("组装");
    }

    @Test
    void assembledWorkflowKeepsOnlyDiscoveryThatFeedsDataAcquisition() throws Exception {
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        var discovery = com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY;
        org.mockito.Mockito.when(registry.getWorkflowRole("configured_catalog")).thenReturn(discovery);
        org.mockito.Mockito.when(registry.getWorkflowRole("optional_catalog")).thenReturn(discovery);
        org.mockito.Mockito.when(registry.getWorkflowRole("other_platform_catalog")).thenReturn(discovery);
        org.mockito.Mockito.when(registry.getWorkflowRole("executor")).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION);
        var mapper = new ObjectMapper();
        var runtime = new AgentPlanner(registry, mapper);
        var graph = mapper.readValue("""
            {"plan":{"steps":[
              {"id":1,"action_type":"mcp_tool","tool_name":"configured_catalog"},
              {"id":2,"action_type":"mcp_tool","tool_name":"optional_catalog"},
              {"id":3,"action_type":"mcp_tool","tool_name":"executor","depends_on":[1,2]},
              {"id":4,"action_type":"mcp_tool","tool_name":"other_platform_catalog"},
              {"id":5,"action_type":"final_answer","depends_on":[1,2,3,4]}]}}
            """, com.chatchat.agents.runtime.plan.InterpretationPlan.class);

        var optimized = runtime.pruneUnusedCatalogDiscovery(graph,
            java.util.Set.of("optional_catalog", "other_platform_catalog"));
        assertThat(optimized.steps()).extracting(step -> step.id()).containsExactly(1, 2, 3, 5);
        assertThat(optimized.steps().get(2).dependsOn()).containsExactly(1, 2);
        assertThat(optimized.steps().get(3).dependsOn()).containsExactly(1, 2, 3);
        assertThat(runtime.pruneUnusedCatalogDiscovery(graph, java.util.Set.of())).isSameAs(graph);

        var available = List.of("configured_catalog", "executor", "other_platform_catalog");
        available.forEach(tool -> org.mockito.Mockito.when(registry.hasTool(tool)).thenReturn(true));
        var workflow = List.of(Map.of("tool", "configured_catalog", "required", true),
            Map.of("tool", "executor", "required", true, "dependsOnTools", List.of("configured_catalog")));
        var validation = new PlannerValidationContext(List.of("configured_catalog", "executor"), false, false,
            null, null, available, "Check containers", Map.of(), null, workflow);
        var decision = runtime.assembleInterpretation(mapper.readTree("""
            {"user_intent":"Check containers","required_data":["container inventory"]}
            """), validation, List.of("other_platform_catalog"));
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("unusedCatalogDiscoveryCount", 1).containsEntry("plannerEnhancementPlannedMcpCalls", 2L);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void declaredRetrievalUsesOriginalQuestionWithoutTemplateParameters(boolean legacyManifest, boolean required) {
        String retrieval = "opaque_capability";
        String question = "Compare the evidence for the two approaches";
        var registry = mock(ToolRegistry.class);
        when(registry.hasTool(retrieval)).thenReturn(true);
        when(registry.getWorkflowRole(retrieval)).thenReturn(ToolWorkflowRole.DIRECT);
        var extras = new java.util.LinkedHashMap<String, Object>();
        extras.put("inputSchema", Map.of("type", "object", "properties",
            Map.of("query", Map.of("type", "string"), "limit", Map.of("type", "integer", "default", 10)),
            "required", List.of("query")));
        if (legacyManifest) {
            extras.put("mcpToolMeta", Map.of("capabilityManifest", Map.of(
                "version", "capability_manifest.v1", "operations", List.of("search", "describe"))));
        }
        when(registry.getToolMetadata(retrieval)).thenReturn(ToolMetadata.builder().id(retrieval)
            .dataType(legacyManifest ? null : "DOCUMENT_SEARCH").metadata(extras).build());
        var runtime = new AgentPlanner(registry, new ObjectMapper());
        var port = mock(com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.class);
        when(port.limits()).thenCallRealMethod();
        when(port.enhance(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            var input = invocation.<com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Request>
                getArgument(0).context();
            assertThat(input.at("/authorizedTools/0/data_type").asText()).isEqualTo("DOCUMENT_SEARCH");
            return new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Result(
                "DELIVERED", "task", "hash", """
                    {"user_intent":"Compare the approaches","required_data":["Relevant evidence"]}
                    """, 1, 25);
        });
        if (!required) {
            when(port.selectCatalogTools(org.mockito.ArgumentMatchers.any(), eq("model"), eq(question),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
                    assertThat(invocation.<List<Map<String, Object>>>getArgument(4)).singleElement()
                        .satisfies(candidate -> assertThat(candidate).containsEntry("data_type", "DOCUMENT_SEARCH"));
                    return List.of(retrieval);
                });
        }
        runtime.setPlanEnhancement(port);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var nodes = new java.util.ArrayList<Map<String, Object>>();
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            question, "", List.of(retrieval), List.of(), List.of(), List.of(),
            required ? List.of(retrieval) : List.of(), required, false, null, null, Map.of(),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false, nodes::add));

        var decision = runtime.plan(request).decision();

        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true);
        assertThat(decision.interpretationPlan().steps().get(0).input()).isEqualTo(Map.of("query", question));
        assertThat(nodes).extracting(event -> event.get("nodeType")).doesNotContain("PARAMETER_BINDING");
        verify(port, org.mockito.Mockito.never()).bindCatalogTools(
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
        if (required) {
            verify(port, org.mockito.Mockito.never()).selectCatalogTools(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredPublicationSkipsCatalogAndKeepsRequiredParametersForExecution(boolean rejectedInterpretation) {
        String selected = "configured_template";
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        org.mockito.Mockito.when(registry.hasTool(selected)).thenReturn(true);
        org.mockito.Mockito.when(registry.getToolMetadata(selected)).thenReturn(com.chatchat.common.tool.ToolMetadata.builder()
            .metadata(Map.of("inputSchema", Map.of("type", "object", "properties",
                Map.of("account", Map.of("type", "string")), "required", List.of("account")),
                "mcpToolMeta", Map.of("schemaVersion", "template-capability.v1",
                    "templateCapability", true, "reviewedTemplateRelease", "release-1"))).build());
        var runtime = new AgentPlanner(registry, new ObjectMapper());
        var port = org.mockito.Mockito.mock(com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.class);
        org.mockito.Mockito.when(port.limits()).thenCallRealMethod();
        org.mockito.Mockito.when(port.enhance(org.mockito.ArgumentMatchers.any())).thenReturn(
            new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Result(
                rejectedInterpretation ? "OUTPUT_CONTRACT_VIOLATION" : "DELIVERED", "task-1", "hash",
                rejectedInterpretation ? null : """
                    {"user_intent":"Review the account","required_data":["account balance"]}
                    """, 1, 24));
        runtime.setPlanEnhancement(port);
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Read account 0042", "Read-only assistant", List.of(selected, "other_tool"), List.of(),
            List.of(), List.of(), List.of(selected), true, false, null, null, Map.of(),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60000, () -> false));

        var decision = runtime.plan(request).decision();

        org.mockito.Mockito.verify(port).limits();
        org.mockito.Mockito.verify(port).enhance(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verifyNoMoreInteractions(port);
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true);
        if (rejectedInterpretation) assertThat(decision.executionPlan()).containsEntry(
            "plannerEnhancementInterpretationFailure", "OUTPUT_CONTRACT_VIOLATION");
        assertThat(decision.interpretationPlan().steps().get(0).input())
            .containsOnlyKeys(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planningEntrySelectsPublishedToolAndDefersParametersUntilExecution(boolean malformedInterpretation) {
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        String name = "reviewed_status";
        org.mockito.Mockito.when(registry.hasTool(name)).thenReturn(true);
        org.mockito.Mockito.when(registry.getWorkflowRole(name)).thenReturn(com.chatchat.common.tool.ToolWorkflowRole.DIRECT);
        org.mockito.Mockito.when(registry.getToolMetadata(name)).thenReturn(com.chatchat.common.tool.ToolMetadata.builder()
            .description("Read account status")
            .metadata(Map.of("inputSchema", Map.of("type", "object", "properties", Map.of("account", Map.of("type", "string")),
                "required", List.of("account")), "mcpToolMeta", Map.of("templateCapability", true,
                "schemaVersion", "template-capability.v1", "reviewedTemplateRelease", "release-1"))).build());
        var runtime = new AgentPlanner(registry, new ObjectMapper());
        var order = new java.util.ArrayList<String>();
        var observed = new java.util.ArrayList<Map<String, Object>>();
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        runtime.setPlanEnhancement(new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort() {
            @Override public Result enhance(Request request) {
                order.add("interpret");
                var frozen = request.context();
                assertThat(frozen.path("agent").path("agentId").asText()).isEqualTo("finance");
                assertThat(frozen.path("agent").path("businessDescription").asText())
                    .isEqualTo("Analyze authorized account data");
                var tool = frozen.path("authorizedTools").get(0);
                assertThat(frozen.path("authorizedTools").size()).isEqualTo(1);
                assertThat(tool.path("name").asText()).isEqualTo(name);
                assertThat(tool.path("description").asText()).isEqualTo("Read account status");
                assertThat(tool.path("role").asText()).isEqualTo("DIRECT");
                assertThat(tool.has("inputSchema")).isFalse();
                request.progress().accept(Map.of("eventKind", "CODING_TRACE", "nodeType", "INTERPRETATION"));
                return new Result("DELIVERED", "interpretation-task", "hash", malformedInterpretation ? "{}" : """
                    {"user_intent":"Review the account","required_data":["account status"]}
                    """, 2, 101);
            }
            @Override public List<String> selectCatalogTools(com.chatchat.common.kernel.KernelDataScope owner, String model,
                    String query, com.fasterxml.jackson.databind.JsonNode explanation, List<Map<String, Object>> candidates,
                    List<Map<String, Object>> workflow,
                    java.util.function.BooleanSupplier cancelled, java.util.function.Consumer<Map<String, Object>> progress) {
                order.add("select");
                progress.accept(Map.of("eventKind", "CODING_TRACE", "nodeType", "CATALOG_SELECTION"));
                assertThat(owner).isEqualTo(scope);
                assertThat(candidates).extracting(entry -> entry.get("templateId")).containsExactly(name);
                assertThat(explanation.path("required_data").get(0).asText()).isEqualTo("account status");
                return List.of(name);
            }
        });
        var request = new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Read account 0001", "Read-only assistant", List.of(name), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of("authorizationAgentId", "finance",
                AgentRoleAnalysisContext.RUNTIME_ATTRIBUTE,
                AgentRoleAnalysisContext.create("Finance", "Analyze authorized account data", List.of(), List.of())),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model",
                () -> 60_000, () -> false, observed::add));
        var decision = runtime.plan(request).decision();
        if (malformedInterpretation) {
            assertThat(order).containsExactly("interpret");
            assertThat(decision.executionPlan()).containsEntry("plannerEnhancementStatus", "INVALID_INTERPRETATION");
            return;
        }
        assertThat(order).containsExactly("interpret", "select");
        assertThat(observed).extracting(event -> event.get("nodeType") + ":" + event.getOrDefault("eventState", event.get("eventKind")))
            .containsExactly("INTERPRETATION:RUNNING", "INTERPRETATION:CODING_TRACE",
                "INTERPRETATION:COMPLETED",
                "CATALOG_SELECTION:RUNNING", "CATALOG_SELECTION:CODING_TRACE", "CATALOG_SELECTION:COMPLETED",
                "WORKFLOW_ASSEMBLY:RUNNING", "WORKFLOW_ASSEMBLY:COMPLETED");
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true);
        assertThat(decision.interpretationPlan().steps().get(0).input())
            .containsOnlyKeys(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE)
            .containsEntry(com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE, "release-1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void suppliedInputsDoNotTriggerDiscoveryOrOverrideMandatoryWorkflow(boolean mandatory) {
        planner.setPlanEnhancement(request -> {
            assertThat(request.context().has("externalEvidenceRequired")).isFalse();
            return new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Result(
                "DELIVERED", "task", "hash", """
                {"user_intent":"Summarize supplied values","asset_keywords":["lab_42"],"data_scope":"INPUT_ONLY"}
                """, 1, 20);
        });
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        var decision = planner.plan(new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Use supplied values for lab_42 only", "", List.of("external"), List.of(), List.of(), List.of(),
            mandatory ? List.of("external") : List.of(), mandatory, false, null, null, Map.of("taskType", "DATA_ANALYSIS"),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false))).decision();
        if (mandatory) {
            assertThat(decision.executionPlan()).containsEntry("plannerEnhancementStatus", "INPUT_ONLY_WORKFLOW_CONFLICT");
        } else {
            assertThat(decision.executionPlan()).containsEntry("plannerEnhancementInputOnly", true)
                .doesNotContainKey("plannerEnhancementContextAnswer");
            assertThat(decision.interpretationPlan().steps()).allMatch(step -> !step.mcpToolAction());
        }
    }

    @Test
    void interpretationFailureAllowsContextQuestionsButDoesNotInventEvidenceForAnalysis() {
        planner.setPlanEnhancement(request ->
            new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Result(
                "OUTPUT_CONTRACT_VIOLATION", "task", null, null, 1, 20));
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        var enhancement = new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false);

        var knowledge = planner.plan(new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Explain a concept", "", List.of(), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of("taskType", "QA"), enhancement)).decision();
        assertThat(knowledge.executionPlan()).containsEntry("plannerEnhancementContextAnswer", true)
            .containsEntry("plannerEnhancementStatus", "PLAN_ACCEPTED");
        assertThat(knowledge.interpretationPlan().steps()).allMatch(step -> !step.mcpToolAction());

        var evidenceRequired = planner.plan(new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
            "Analyze a dataset", "", List.of(), List.of(), List.of(), List.of(), List.of(),
            false, false, null, null, Map.of("taskType", "DATA_ANALYSIS"), enhancement)).decision();
        assertThat(evidenceRequired.executionPlan()).containsEntry("plannerEnhancementStatus", "INTERPRETATION_INPUT_REQUIRED")
            .doesNotContainKey("plannerEnhancementContextAnswer");
    }

    @Test
    void authorizationAndBudgetFailuresDoNotStartARecoveryWorkflow() {
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        for (String status : List.of("AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE", "BUDGET_EXCEEDED")) {
            planner.setPlanEnhancement(request ->
                new com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort.Result(
                    status, "task", null, null, 0, 0));
            var result = planner.plan(new AgentPlanningRequest(new NativePlanningBudget(new java.util.LinkedHashMap<>(), 0, 0),
                "Analyze a dataset", "", List.of("approved_tool"), List.of(), List.of(), List.of(), List.of("approved_tool"),
                true, false, null, null, Map.of(),
                new AgentPlanningRequest.PlanEnhancementContext(scope, "model", () -> 60_000, () -> false))).decision();
            assertThat(result.executionPlan()).containsEntry("plannerEnhancementStatus", status);
            assertThat(result.interpretationPlan()).isNull();
        }
    }

    @Test
    void dataRequestsCompileWithoutCompatibilityDagOrOptionalAnalysisFields() {
        var decision = planner.parseDecision("""
            {"tool_calls":[{"template_id":"approved_diagnostic","parameters":{"filter":"current"},
                            "purpose":{"notes":[]}}],
             "planning":{"steps":[]},
             "review":{"optional_tool_decisions":[{"tool_name":"approved_diagnostic","decision":"SKIP"}]},
             "authoritativeWorkflowDag":false,
             "analysis_requirement":{"invalid":"optional"},
             "required_data":[false],
             "candidate_answer":[]}
            """, context);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan())
            .containsEntry("interpretationPlanValid", true)
            .containsEntry("lightweightDataRequests", true);
        assertThat(decision.interpretationPlan().steps().get(0).input()).containsEntry("filter", "current");
        assertThat(decision.interpretationPlan().review().optionalToolDecisions()).isNullOrEmpty();
    }

    @Test
    void explicitEmptyDataRequestsCanProceedWithoutToolCalls() {
        var decision = planner.parseDecision("{\"tool_calls\":[]}", context);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("plannerEnhancementPlannedMcpCalls", 0L);
        assertThat(decision.interpretationPlan().steps()).hasSize(1);
        assertThat(decision.interpretationPlan().steps().get(0).finalAnswerAction()).isTrue();
    }

    @Test
    void passesGroundedAssetKeywordsOnlyToAssetLookupAndCountsMcpCalls() {
        var registry = org.mockito.Mockito.mock(com.chatchat.agents.tool.ToolRegistry.class);
        for (String name : List.of("registered_lookup", "published_operation")) {
            org.mockito.Mockito.when(registry.hasTool(name)).thenReturn(true);
        }
        org.mockito.Mockito.when(registry.getWorkflowRole("registered_lookup"))
            .thenReturn(com.chatchat.common.tool.ToolWorkflowRole.ASSET_DISCOVERY);
        var scoped = new PlannerValidationContext(List.of(), false, false, null, null,
            List.of("registered_lookup", "published_operation"), "Check the node alpha service",
            Map.of(), null, null, null, List.of());
        var decision = new AgentPlanner(registry, new ObjectMapper()).parseDecision("""
            {"user_intent":"Review the service status",
             "asset_keywords":["node alpha","invented asset","node alpha"],
             "tool_calls":[
               {"template_id":"registered_lookup","parameters":{"query":"service status"}},
               {"template_id":"published_operation","parameters":{"detail":true}}]}
            """, scoped);

        assertThat(decision).isNotNull();
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("plannerEnhancementUserIntent", "Review the service status")
            .containsEntry("plannerEnhancementAssetSearchKeywords", List.of("node alpha"))
            .containsEntry("plannerEnhancementPlannedMcpCalls", 2L);
        var steps = decision.interpretationPlan().steps();
        assertThat(steps.get(0).input()).containsEntry("query", "node alpha")
            .containsEntry("filters", Map.of("queryTerms", List.of("node alpha")));
        assertThat(steps.get(1).input()).isEqualTo(Map.of("detail", true));
    }

    @Test
    void bindsTheLeanInterpretationsLiteralKeywordsToPublishedAssetDiscovery() throws Exception {
        String bridge = "mcp_chatchat_mcp_server_server_capability_query";
        var registry = mock(ToolRegistry.class);
        when(registry.getAllToolNames()).thenReturn(Set.of(bridge));
        when(registry.hasTool(bridge)).thenReturn(true);
        when(registry.getWorkflowRole(bridge)).thenReturn(ToolWorkflowRole.TEMPLATE_DISCOVERY);
        when(registry.getToolMetadata(bridge)).thenReturn(ToolMetadata.builder().id(bridge).metadata(Map.of(
            "mcpToolMeta", Map.of("assetType", "ssh_host", "authorizedAssetCatalog", true,
                "inputSchema", Map.of("properties", Map.of("stage", Map.of("enum", List.of("asset", "template"))))),
            ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY, "mcp.ssh-template.v1", "intent+filters")
        )).build());
        var validation = new PlannerValidationContext(List.of(bridge), true, false, null, null, List.of(bridge),
            "检查 LiveData测试库_223 的 InnoDB 运行情况和账号 0001", Map.of(), null, List.of());
        var mapper = new ObjectMapper();
        var interpretation = mapper.readTree("""
            {"user_intent":"检查数据库运行情况",
             "asset_keywords":["LiveData","0001","imaginary host","LiveData测试库_223"]}
            """);
        var planner = new AgentPlanner(registry, mapper);
        var frozen = mapper.createObjectNode().put("contractVersion", "interpretation-plan-enhancement.v5");
        assertThat(planner.reviewEnhancementCandidate(interpretation.toString(), frozen).status()).isEqualTo("PASSED");
        assertThat(planner.reviewEnhancementCandidate(
            "{\"user_intent\":\"Inspect\",\"required_data\":[]}", frozen).status()).isEqualTo("REJECTED");

        var plan = planner.assembleInterpretation(interpretation, validation, List.of());
        assertThat(plan.executionPlan()).containsEntry("interpretationPlanValid", true)
            .containsEntry("plannerEnhancementAssetSearchKeywords", List.of("LiveData测试库_223"));
        assertThat(plan.interpretationPlan().steps()).filteredOn(step -> "asset".equals(step.input().get("stage")))
            .singleElement().satisfies(step -> assertThat(step.input()).containsEntry("query", "LiveData测试库_223")
                .containsEntry("filters", Map.of("queryTerms", List.of("LiveData测试库_223"))));
        assertThat(plan.interpretationPlan().steps()).filteredOn(step -> "template".equals(step.input().get("stage")))
            .singleElement().satisfies(step -> assertThat(step.input()).doesNotContainKey("filters"));
        var noKeywords = planner.assembleInterpretation(mapper.readTree("""
            {"user_intent":"Inspect the database engine","asset_keywords":[]}
            """), validation, List.of());
        assertThat(noKeywords.interpretationPlan().steps()).filteredOn(step -> "asset".equals(step.input().get("stage")))
            .singleElement().satisfies(step -> assertThat(step.input()).doesNotContainKey("query"));
        assertThat(noKeywords.interpretationPlan().steps()).filteredOn(step -> "template".equals(step.input().get("stage")))
            .singleElement().satisfies(step -> assertThat(step.input()).containsEntry("query", validation.query()));
    }

    @Test
    void rejectsRequestsOutsideTheAuthorizedTools() {
        assertThat(planner.parseDecision("""
            {"tool_calls":[{"template_id":"unauthorized","parameters":{}}],
             "authoritativeWorkflowDag":[{"tool":"unauthorized"}]}
            """, context)).isNull();
    }
}
