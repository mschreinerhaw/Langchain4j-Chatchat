package com.chatchat.chat.interaction.service;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.model.SkillRoutingSettings;
import com.chatchat.common.mcp.catalog.McpToolCatalogQueryPort;
import com.chatchat.common.tool.ToolMetadata;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentToolPolicyResolverTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"python_runtime","database_query"})
    void addsOnlyTheAuthorizedExecutorDeclaredByASameServiceFixedPublication(String assetType){
        String parent="database_query".equals(assetType)?"database_query_template_query":"analysis_gateway";
        String protocol="database_query".equals(assetType)?"mcp.sql-template.v1":"mcp.python-template.v1";
        var registry=mock(ToolRegistry.class);var catalog=mock(McpToolCatalogQueryPort.class);var skills=mock(SkillCatalogService.class);
        var retriever=mock(McpToolCandidateRetriever.class);String child="mcp_bound_analysis",executor="mcp_calculate";
        when(catalog.registeredTools()).thenReturn(List.of(registered(child,"bound_analysis"),registered(executor,"calculate"),
            new McpToolCatalogQueryPort.RegisteredTool("mcp_other_server","another-server","Other","calculate","Other service")));
        when(registry.hasTool(executor)).thenReturn(true);
        when(registry.getToolMetadata(child)).thenReturn(ToolMetadata.builder().id(child).metadata(Map.of(
            "workflowContract",com.chatchat.common.tool.ToolWorkflowContract.declaration(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY,"mcp.authorized-template-query.v1","filters","template"),
            "assetType",assetType,"templateSelectionScope",com.chatchat.common.mcp.capability.McpTemplateSelectionScope.fixedBinding(assetType).toMetadata(),
            "mcpDynamicCapabilityRoute",com.chatchat.common.mcp.capability.McpDynamicCapabilityRoute.parentDelegation(parent,"_child").toMetadata())).build());
        when(registry.getToolMetadata(executor)).thenReturn(ToolMetadata.builder().id(executor).metadata(Map.of(
            "workflowContract",com.chatchat.common.tool.ToolWorkflowContract.declaration(com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION,protocol,"templateId+parameters"),
            "assetType",assetType,"templateDiscoveryTool",parent)).build());
        when(registry.hasTool("mcp_other_server")).thenReturn(true);
        var sameProtocol=registry.getToolMetadata(executor);
        when(registry.getToolMetadata("mcp_other_server")).thenReturn(sameProtocol);
        when(retriever.retrieve(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyInt()))
            .thenAnswer(i->{List<String> names=i.getArgument(1);return new McpToolCandidateRetriever.Selection(java.util.Set.copyOf(names),java.util.Set.copyOf(names),names);});
        var resolver=new AgentToolPolicyResolver(registry,skills,catalog,retriever);
        var request=InteractionRequest.builder().query("calculate").availableTools(List.of(child)).build();
        var policy=resolver.resolve(request,null);assertThat(policy.availableTools()).containsExactly(child,executor);assertThat(policy.workflowAutoAddedTools()).contains(executor);
        when(retriever.retrieve(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.eq(List.of(executor)),org.mockito.ArgumentMatchers.eq(1)))
            .thenReturn(new McpToolCandidateRetriever.Selection(java.util.Set.of(executor),java.util.Set.of(),List.of()));
        assertThat(resolver.resolve(request,null).availableTools()).containsExactly(child);
        // A stale or unrelated parent declaration cannot expand the Agent scope.
        when(registry.getToolMetadata(executor)).thenReturn(ToolMetadata.builder().id(executor).metadata(Map.of("templateDiscoveryTool","other_gateway")).build());
        assertThat(resolver.resolve(request,null).availableTools()).containsExactly(child);
    }
    @Test void registrationDuringAuthorizationDoesNotLeaveStaleRequiredCapabilityGaps() {
        ToolRegistry registry=mock(ToolRegistry.class);
        var ready=new java.util.concurrent.atomic.AtomicBoolean();
        when(registry.getRevision()).thenAnswer(invocation->ready.get()?1L:0L);
        when(registry.hasTool("mcp_required")).thenAnswer(invocation->ready.get());
        var skills=mock(SkillCatalogService.class);
        var catalog=mock(McpToolCatalogQueryPort.class);
        when(catalog.registeredTools()).thenReturn(List.of(registered("mcp_required","required")));
        var retriever=mock(McpToolCandidateRetriever.class);
        when(retriever.retrieve(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyInt()))
            .thenAnswer(invocation->{ready.set(true);return new McpToolCandidateRetriever.Selection(
                java.util.Set.of("mcp_required"),java.util.Set.of("mcp_required"),List.of("mcp_required"));});
        var agent=skillWithWorkflow(List.of(Map.of("tool","mcp_required","required",true)));
        var policy=new AgentToolPolicyResolver(registry,skills,catalog,retriever).resolve(
            InteractionRequest.builder().query("inspect the selected target").availableTools(List.of("mcp_required")).build(),agent);
        assertThat(policy.requiredCapabilityGaps()).isEmpty();
        assertThat(policy.requiredTools()).containsExactly("mcp_required");
        org.mockito.Mockito.verify(retriever,org.mockito.Mockito.times(2)).retrieve(
            org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyInt());
    }
    @Test
    void activatesLocalToolIntentFromDatabaseBinding() {
        ToolRegistry registry = mock(ToolRegistry.class);
        SkillCatalogService skills = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        AgentToolIntentBindingRepository bindings = mock(AgentToolIntentBindingRepository.class);
        SkillDefinition agent = mock(SkillDefinition.class);
        AgentToolIntentBinding binding = new AgentToolIntentBinding();
        binding.setInputKey("documentWorkflow");
        binding.setRequestedToolName("document_search");
        binding.setRemoteToolName("");
        binding.setLocalToolNameSuffix("");
        binding.setEnabled(true);
        when(bindings.findByEnabledTrueOrderByInputKeyAsc()).thenReturn(List.of(binding));
        when(registry.hasTool("document_search")).thenReturn(true);
        when(registry.getAllToolNames()).thenReturn(java.util.Set.of("document_search"));

        var policy = new AgentToolPolicyResolver(registry, skills, catalog, null, bindings)
            .resolve(InteractionRequest.builder().toolInput(Map.of("documentWorkflow", true)).build(), agent);

        assertThat(policy.activatedIntents()).contains("documentWorkflow");
        assertThat(policy.requiredTools()).contains("document_search");
    }

    @Test
    void activatesToolIntentFromDatabaseBinding() {
        ToolRegistry registry = mock(ToolRegistry.class);
        SkillCatalogService skills = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        AgentToolIntentBindingRepository bindings = mock(AgentToolIntentBindingRepository.class);
        SkillDefinition agent = mock(SkillDefinition.class);
        AgentToolIntentBinding binding = new AgentToolIntentBinding();
        binding.setInputKey("graphLookup");
        binding.setRequestedToolName("graph_search");
        binding.setRemoteToolName("graph_search");
        binding.setLocalToolNameSuffix("_graph_search");
        binding.setEnabled(true);
        when(bindings.findByEnabledTrueOrderByInputKeyAsc()).thenReturn(List.of(binding));
        when(catalog.registeredTools()).thenReturn(List.of(registered("mcp_graph_search", "graph_search")));
        when(registry.hasTool("mcp_graph_search")).thenReturn(true);
        when(registry.getAllToolNames()).thenReturn(java.util.Set.of("mcp_graph_search"));
        when(agent.boundMcpToolNames()).thenReturn(List.of("mcp_graph_search"));

        var policy = new AgentToolPolicyResolver(registry, skills, catalog, null, bindings)
            .resolve(InteractionRequest.builder().toolInput(Map.of("graphLookup", true)).build(), agent);

        assertThat(policy.activatedIntents()).contains("graphLookup");
        assertThat(policy.requiredTools()).contains("mcp_graph_search");
    }

    @Test void selectedButUnavailableCapabilitiesDoNotBecomeAnUnboundConversation() {
        var registry = mock(ToolRegistry.class);
        var skills = mock(SkillCatalogService.class);
        var catalog = mock(McpToolCatalogQueryPort.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("not-published"));
        var snapshot = new AgentToolPolicyResolver(registry, skills, catalog)
            .planningSnapshot(InteractionRequest.builder().build(), agent);
        assertThat(snapshot.owner()).isEqualTo(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS);
        assertThat(snapshot.toolPurposes()).isEmpty();
        org.mockito.Mockito.verify(catalog, org.mockito.Mockito.times(1)).registeredTools();
    }

    @Test void entrySnapshotCannotDriftWhenSourceMapsAreMutated() {
        Map<String, Object> source = new java.util.LinkedHashMap<>(Map.of("data_type", "ASSET_QUERY"));
        var snapshot = new WorkflowEntryPlan(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS, "test", List.of(source));
        source.put("data_type", "DATA_FETCH");
        assertThat(snapshot.toolPurposes()).containsExactly(Map.of("data_type", "ASSET_QUERY"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> snapshot.toolPurposes().get(0).put("data_type", "DATA_FETCH"))
            .isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void templateDiscoveryOwnsPlanningWithoutAnyDataFetchPublication() {
        var registry = mock(ToolRegistry.class);
        var skills = mock(SkillCatalogService.class);
        var catalog = mock(McpToolCatalogQueryPort.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        when(catalog.registeredTools()).thenReturn(List.of());
        when(registry.getAllToolNames()).thenReturn(java.util.Set.of("opaque"));
        when(skills.resolveTools(org.mockito.ArgumentMatchers.eq(agent), org.mockito.ArgumentMatchers.anyCollection(),
            org.mockito.ArgumentMatchers.anyMap())).thenReturn(List.of("opaque"));
        when(registry.getToolMetadata("opaque")).thenReturn(ToolMetadata.builder().id("opaque")
            .metadata(Map.of("workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY, "test-template", "query"))).build());
        var resolver = new AgentToolPolicyResolver(registry, skills, catalog);
        assertThat(resolver.planningSnapshot(InteractionRequest.builder().build(), agent).owner()).isEqualTo(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME);
        assertThat(resolver.planningSnapshot(InteractionRequest.builder().availableTools(List.of("unselected")).build(), agent).owner()).isEqualTo(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS);
        when(registry.getToolMetadata("opaque")).thenReturn(ToolMetadata.builder().id("opaque").dataType("ASSET_QUERY").build());
        assertThat(resolver.planningSnapshot(InteractionRequest.builder().build(), agent).owner()).isEqualTo(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS);
        when(agent.workflowConfig()).thenReturn(Map.of("mcpWorkflow", List.of(Map.of("tool", "opaque"))));
        assertThat(resolver.planningSnapshot(InteractionRequest.builder().build(), agent).owner()).isEqualTo(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={1,4})
    void historicalWorkflowShapesStayFixedUntilClonedWithoutSteps(int size) {
        var registry = mock(ToolRegistry.class);
        var agent = mock(SkillDefinition.class);
        var resolver = new AgentToolPolicyResolver(registry,mock(SkillCatalogService.class),mock(McpToolCatalogQueryPort.class));
        // Sanitized v9/v83 projection. In v83 the executor precedes its prerequisite in storage.
        var names = size==1 ? List.of("catalog") : List.of("directory","executor","catalog","search");
        var steps = java.util.stream.IntStream.range(0,size).mapToObj(i -> {
            var step = new java.util.LinkedHashMap<String,Object>(Map.of(
                "step",i+1,"tool",names.get(i),"required",i<3,"condition","","confirmation","auto_execute"));
            if (i==1) step.put("dependsOn",List.of("catalog"));
            if (i==2) step.put("dependsOn",List.of("directory"));
            return step;
        }).toList();
        when(agent.boundMcpToolNames()).thenReturn(names);
        when(registry.getToolMetadata("catalog")).thenReturn(ToolMetadata.builder().id("catalog")
            .metadata(Map.of("workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY,"test-template","query"))).build());
        var policy = new AgentToolPolicyResolver.ToolPolicy(names,List.of(),names,true,false,List.of(),names,
            Map.of(),List.of(),Map.of());
        var request = InteractionRequest.builder().build();
        when(agent.workflowConfig()).thenReturn(Map.of("enabled",true,"steps",steps,
            "executionStrategy",Map.of("mode","sequential","stopOnError",true,"allowParallel",false,"toolRetryAttempts",3)));
        assertThat(resolver.autonomousCatalog(request,agent,policy)).isFalse();
        when(agent.workflowConfig()).thenReturn(Map.of());
        assertThat(resolver.autonomousCatalog(request,agent,policy)).isTrue();
        assertThat(resolver.autonomousCatalog(request,agent,new AgentToolPolicyResolver.ToolPolicy(
            names,List.of(),names,true,false,List.of(),names,Map.of(),List.of(),Map.of("catalog","denied")))).isFalse();
    }

    @Test void autonomousCatalogRequiresUnrestrictedRequestAndNoFixedSteps() {
        var registry = mock(ToolRegistry.class);
        var agent = mock(SkillDefinition.class);
        when(registry.getToolMetadata("opaque")).thenReturn(ToolMetadata.builder().id("opaque")
            .metadata(Map.of("workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY, "test-template", "query"))).build());
        var resolver = new AgentToolPolicyResolver(registry, mock(SkillCatalogService.class), mock(McpToolCatalogQueryPort.class));
        var policy = new AgentToolPolicyResolver.ToolPolicy(List.of("opaque"),List.of(),List.of("opaque"),
            true,false,List.of(),List.of(),Map.of(),List.of(),Map.of());
        var request = InteractionRequest.builder().build();
        assertThat(resolver.autonomousCatalog(request,agent,policy)).isTrue();
        assertThat(resolver.autonomousCatalog(InteractionRequest.builder().availableTools(List.of("opaque")).build(),
            agent,policy)).isFalse();
        when(agent.workflowConfig()).thenReturn(Map.of("steps",List.of(),"enabled",false));
        assertThat(resolver.catalogDecision(request,agent,policy).name()).isEqualTo("NATIVE_ELIGIBLE");
        when(agent.workflowConfig()).thenReturn(Map.of("steps",List.of(Map.of("tool","opaque"))));
        assertThat(resolver.catalogDecision(request,agent,policy).name()).isEqualTo("FIXED_WORKFLOW");
        assertThat(resolver.autonomousCatalog(request,agent,policy)).isFalse();
    }

    @Test void selectionIsBasedOnConfigurationNotRegistryAvailability() {
        var request = InteractionRequest.builder().build();
        var agent = mock(SkillDefinition.class);
        assertThat(AgentToolPolicyResolver.hasSelectedCapabilities(request, agent)).isFalse();
        when(agent.boundMcpToolNames()).thenReturn(List.of("selected_tool"));
        assertThat(AgentToolPolicyResolver.hasSelectedCapabilities(request, agent)).isTrue();
        when(agent.boundMcpToolNames()).thenReturn(List.of());
        when(agent.toolConfigs()).thenReturn(List.of(new com.chatchat.chat.skills.model.SkillToolConfig(
            "disabled_tool", "", "", "", List.of(), "", 1, false)));
        assertThat(AgentToolPolicyResolver.hasSelectedCapabilities(request, agent)).isFalse();
        request.setAvailableTools(List.of("requested_tool"));
        assertThat(AgentToolPolicyResolver.hasSelectedCapabilities(request, agent)).isTrue();
        request.setAvailableTools(List.of());
        when(agent.boundDocumentIds()).thenReturn(List.of("document-1"));
        assertThat(AgentToolPolicyResolver.hasSelectedCapabilities(request, agent)).isTrue();
    }
    @Test
    void planningPurposesUseOnlySelectedActiveBindingsAndNeverGuessFromNames() {
        var registry = mock(ToolRegistry.class);
        var skills = mock(SkillCatalogService.class);
        var catalog = mock(McpToolCatalogQueryPort.class);
        var retriever = mock(McpToolCandidateRetriever.class);
        var agent = mock(SkillDefinition.class);
        when(agent.id()).thenReturn("agent");
        var names = List.of("opaque", "document_search", "disabled", "unbound");
        when(registry.getAllToolNames()).thenReturn(java.util.Set.copyOf(names));
        when(catalog.registeredTools()).thenReturn(List.of());
        when(skills.resolveTools(org.mockito.ArgumentMatchers.eq(agent), org.mockito.ArgumentMatchers.anyCollection(),
            org.mockito.ArgumentMatchers.anyMap())).thenReturn(List.of("opaque", "document_search", "disabled"));
        when(registry.getToolMetadata("opaque")).thenReturn(ToolMetadata.builder().id("opaque")
            .metadata(Map.of("mcpToolMeta", Map.of("data_type", "TEMPLATE_QUERY"))).build());
        when(registry.getToolMetadata("document_search")).thenReturn(ToolMetadata.builder().id("document_search").build());
        when(registry.getToolMetadata("disabled")).thenReturn(ToolMetadata.builder().id("disabled").publicationStatus("disabled").build());
        var resolver = new AgentToolPolicyResolver(registry, skills, catalog, retriever);
        var purposes = resolver.planningSnapshot(InteractionRequest.builder().availableTools(names).build(), agent).toolPurposes();
        assertThat(purposes).containsExactly(
            Map.of("tool", "opaque", "data_type", "TEMPLATE_QUERY", "description", ""),
            Map.of("tool", "document_search", "data_type", "UNKNOWN", "description", ""));
        assertThat(resolver.planningSnapshot(InteractionRequest.builder().availableTools(List.of("opaque")).build(), agent).toolPurposes())
            .hasSize(1);
        org.mockito.Mockito.verifyNoInteractions(retriever);
    }

    @Test
    void discoveryRespectsGeneralTopKAndDoesNotRestoreUnselectedTools() {
        ToolRegistry registry = mock(ToolRegistry.class);
        SkillCatalogService skills = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        McpToolCandidateRetriever retriever = mock(McpToolCandidateRetriever.class);
        SkillDefinition agent = mock(SkillDefinition.class);
        when(agent.id()).thenReturn("asset");
        var names = List.of("discover", "denied", "execute", "unbound");
        when(catalog.registeredTools()).thenReturn(names.stream().map(name -> registered(name, name)).toList());
        when(registry.getAllToolNames()).thenReturn(java.util.Set.copyOf(names));
        for (String name : names) {
            var role = name.equals("execute") ? com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION
                : com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY;
            when(registry.getToolMetadata(name)).thenReturn(ToolMetadata.builder().agentCompatible(true)
                .metadata(Map.of("workflowContract", com.chatchat.common.tool.ToolWorkflowContract.declaration(role, "templates", "query"))).build());
        }
        when(skills.resolveTools(org.mockito.ArgumentMatchers.eq("asset"), org.mockito.ArgumentMatchers.anyCollection(),
            org.mockito.ArgumentMatchers.anyMap())).thenReturn(List.of("discover", "denied", "execute"));
        var request = InteractionRequest.builder().skillId("asset").tenantId("t").userId("u").query("净值比对的用途").build();
        when(retriever.retrieve(request, List.of("discover", "denied", "execute"), 3))
            .thenReturn(new McpToolCandidateRetriever.Selection(java.util.Set.of("discover", "denied"),
                java.util.Set.of("discover", "execute"), List.of("execute")));
        var result = new AgentToolPolicyResolver(registry, skills, catalog, retriever).resolveTemplateDiscovery(request, agent);
        assertThat(result.availableTools()).isEmpty();
        assertThat(result.boundToolCount()).isEqualTo(1);
        assertThat(result.eligibleToolCount()).isEqualTo(0);
        org.mockito.Mockito.verify(retriever).retrieve(request, List.of("discover", "denied", "execute"), 3);
    }

    @Test
    void presentsOnlyAuthorizedRankedMcpToolsWhenDatabaseScopeIsAvailable() {
        ToolRegistry registry = mock(ToolRegistry.class);
        SkillCatalogService skills = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        McpToolCandidateRetriever retriever = mock(McpToolCandidateRetriever.class);
        List<String> names = List.of("mcp_assets", "mcp_trades", "mcp_forbidden");
        when(catalog.registeredTools()).thenReturn(List.of(
            registered("mcp_assets", "assets"), registered("mcp_trades", "trades"),
            registered("mcp_forbidden", "forbidden")));
        when(retriever.retrieve(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
            org.mockito.ArgumentMatchers.eq(3))).thenReturn(new McpToolCandidateRetriever.Selection(
                java.util.Set.copyOf(names), java.util.Set.of("mcp_assets", "mcp_trades"),
                List.of("mcp_assets")));
        AgentToolPolicyResolver resolver = new AgentToolPolicyResolver(registry, skills, catalog, retriever);

        AgentToolPolicyResolver.ToolPolicy policy = resolver.resolve(InteractionRequest.builder()
            .tenantId("tenant-1").userId("user-1").query("customer assets")
            .availableTools(names).build(), null);

        assertThat(policy.availableTools()).containsExactly("mcp_assets");
        assertThat(policy.skippedToolReasons()).containsKeys("mcp_trades", "mcp_forbidden");
    }

    @Test
    void excludesRequiredMcpToolMissingFromDatabase() {
        ToolRegistry registry = mock(ToolRegistry.class);
        SkillCatalogService skills = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        McpToolCandidateRetriever retriever = mock(McpToolCandidateRetriever.class);
        String missing = "mcp_missing";
        when(catalog.registeredTools()).thenReturn(List.of(registered(missing, "missing")));
        when(retriever.retrieve(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
            org.mockito.ArgumentMatchers.anyInt())).thenReturn(new McpToolCandidateRetriever.Selection(
                java.util.Set.of(), java.util.Set.of(), List.of()));
        AgentToolPolicyResolver resolver = new AgentToolPolicyResolver(registry, skills, catalog, retriever);
        SkillDefinition skill = skillWithWorkflow(List.of(Map.of("step", "lookup", "tool", missing,
            "required", true)));

        AgentToolPolicyResolver.ToolPolicy policy = resolver.resolve(InteractionRequest.builder()
            .tenantId("tenant-1").userId("user-1").query("lookup")
            .availableTools(List.of(missing)).build(), skill);

        assertThat(policy.availableTools()).doesNotContain(missing);
        assertThat(policy.requiredTools()).doesNotContain(missing);
        assertThat(policy.requiredCapabilityGaps()).containsKey(missing);
    }

    @Test
    void doesNotAutoAddRegisteredWorkflowToolThatUserDidNotBind() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SkillCatalogService skillCatalogService = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort mcpToolRegistryBridge = mock(McpToolCatalogQueryPort.class);
        AgentToolPolicyResolver resolver = new AgentToolPolicyResolver(
            toolRegistry,
            skillCatalogService,
            mcpToolRegistryBridge
        );
        String assetTool = "mcp_chatchat_mcp_server_asset_query";
        String templateTool = "mcp_chatchat_mcp_server_template_query";
        when(toolRegistry.hasTool(assetTool)).thenReturn(true);
        when(toolRegistry.hasTool(templateTool)).thenReturn(true);
        when(mcpToolRegistryBridge.registeredTools()).thenReturn(List.of(
            registered(assetTool, "asset_query"),
            registered(templateTool, "template_query")
        ));

        AgentToolPolicyResolver.ToolPolicy policy = resolver.resolve(
            InteractionRequest.builder()
                .query("分析本地MySQL测试服务InnoDB状态")
                .availableTools(List.of(templateTool))
                .build(),
            skillWithWorkflow(List.of(
                Map.of("step", "asset_discovery", "tool", "asset_query", "required", true),
                Map.of("step", "template_retrieval", "tool", "template_query", "required", true,
                    "dependsOn", List.of("asset_discovery"))
            ))
        );

        assertThat(policy.availableTools()).containsExactly(templateTool);
        assertThat(policy.requiredTools()).containsExactly(templateTool);
        assertThat(policy.workflowAutoAddedTools()).isEmpty();
        assertThat(policy.requiredCapabilityGaps()).containsKey("asset_query");
        assertThat(policy.skippedToolReasons())
            .containsEntry("asset_query", "required workflow tool is not bound/available for this Agent");
    }

    @Test
    void doesNotAutoAddUnregisteredRequiredWorkflowToolAndReportsReason() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SkillCatalogService skillCatalogService = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort mcpToolRegistryBridge = mock(McpToolCatalogQueryPort.class);
        AgentToolPolicyResolver resolver = new AgentToolPolicyResolver(
            toolRegistry,
            skillCatalogService,
            mcpToolRegistryBridge
        );
        String templateTool = "mcp_chatchat_mcp_server_template_query";
        when(toolRegistry.hasTool(templateTool)).thenReturn(true);
        when(mcpToolRegistryBridge.registeredTools()).thenReturn(List.of(
            registered(templateTool, "template_query")
        ));

        AgentToolPolicyResolver.ToolPolicy policy = resolver.resolve(
            InteractionRequest.builder()
                .query("分析本地MySQL测试服务InnoDB状态")
                .availableTools(List.of(templateTool))
                .build(),
            skillWithWorkflow(List.of(
                Map.of("step", "asset_discovery", "tool", "asset_query", "required", true),
                Map.of("step", "template_retrieval", "tool", "template_query", "required", true)
            ))
        );

        assertThat(policy.availableTools()).containsExactly(templateTool);
        assertThat(policy.requiredTools()).containsExactly(templateTool);
        assertThat(policy.workflowAutoAddedTools()).isEmpty();
        assertThat(policy.skippedToolReasons())
            .containsEntry("asset_query", "required workflow tool is not registered in MCP registry");
    }

    @Test
    void keepsCompleteOptionalToolSetVisibleForModelPlanning() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SkillCatalogService skillCatalogService = mock(SkillCatalogService.class);
        McpToolCatalogQueryPort catalog = mock(McpToolCatalogQueryPort.class);
        AgentToolPolicyResolver resolver = new AgentToolPolicyResolver(
            toolRegistry, skillCatalogService, catalog);
        List<String> tools = List.of("mcp_assets", "mcp_trades", "mcp_risk", "mcp_news");
        when(catalog.registeredTools()).thenReturn(List.of(
            registered("mcp_assets", "assets"), registered("mcp_trades", "trades"),
            registered("mcp_risk", "risk"), registered("mcp_news", "news")));
        for (String tool : tools) {
            when(toolRegistry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder()
                .id(tool).title("客户交易资产风险分析").description("客户跨领域分析数据").build());
        }

        SkillDefinition skill = skillWithWorkflow(List.of(),
            new SkillRoutingSettings(true, true, 2, 2));
        AgentToolPolicyResolver.ToolPolicy policy = resolver.resolve(
            InteractionRequest.builder().query("分析客户交易资产和风险").availableTools(tools).build(), skill);

        assertThat(policy.availableTools()).containsExactlyInAnyOrderElementsOf(tools);
        assertThat(policy.optionalTools()).containsExactlyInAnyOrderElementsOf(tools);
        assertThat(policy.selectedCandidateTools()).hasSize(2);
        assertThat(policy.skippedToolReasons()).isEmpty();
    }

    private McpToolCatalogQueryPort.RegisteredTool registered(String localName, String remoteName) {
        return new McpToolCatalogQueryPort.RegisteredTool(
            localName,
            "chatchat-mcp-server",
            "chatchat_mcp_server",
            remoteName,
            remoteName
        );
    }

    private SkillDefinition skillWithWorkflow(List<Map<String, Object>> workflow) {
        return skillWithWorkflow(workflow, null);
    }

    private SkillDefinition skillWithWorkflow(List<Map<String, Object>> workflow,
                                               SkillRoutingSettings routingSettings) {
        return new SkillDefinition(
            "ops",
            "Ops",
            "",
            List.of(),
            List.of(),
            "agent_chat",
            null,
            "system",
            "",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            routingSettings,
            Map.of("mcpWorkflow", workflow),
            List.of(),
            "published",
            false
        );
    }
}
