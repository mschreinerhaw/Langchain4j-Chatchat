package com.chatchat.chat.skills.catalog;

import com.chatchat.chat.contract.ContractRuleRecordCodec;
import com.chatchat.chat.contract.RuntimeContractRuleSchemaMigrator;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.model.SkillToolConfig;
import com.chatchat.chat.skills.persistence.SkillConfigEntity;
import com.chatchat.chat.skills.persistence.SkillConfigRepository;
import com.chatchat.chat.skills.persistence.SkillConfigVersionEntity;
import com.chatchat.chat.skills.persistence.SkillConfigVersionRepository;
import com.chatchat.chat.skills.release.AgentReleaseService;
import com.chatchat.chat.skills.summary.SummaryContractService;
import com.chatchat.chat.skills.summary.SummaryContractEntity;
import com.chatchat.chat.skills.summary.SummaryContractRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkillCatalogServiceTest {
    @Test
    void resolvesGeneralConversationWithoutRegisteredAgentsOrToolBindings() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillCatalogService service = new SkillCatalogService(repository, mock(SkillConfigVersionRepository.class),
            new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition fallback = service.resolve(null);

        assertThat(fallback.id()).isEqualTo("general");
        assertThat(fallback.defaultMode()).isEqualTo("agent_chat");
        assertThat(fallback.boundMcpToolNames()).isEmpty();
        assertThat(fallback.boundMcpServiceIds()).isEmpty();
        assertThat(fallback.toolConfigs()).isEmpty();
        assertThat(service.resolve("general")).isEqualTo(fallback);
        assertThat(service.isPublished("general")).isFalse();
        assertThat(service.list()).isEmpty();
        verify(repository, never()).save(any(SkillConfigEntity.class));
    }

    @Test void resourcePolicySurvivesRealCatalogNormalizationSaveReloadAndRevocationForBothModes() {
        for(String resourceId:List.of("financial_news","internet_search"))for(String mode:List.of("role_chat","agent_chat")) {
            var stored=new java.util.concurrent.atomic.AtomicReference<SkillConfigEntity>();var repository=mock(SkillConfigRepository.class);
            when(repository.findById("resource_agent")).thenAnswer(call->Optional.ofNullable(stored.get()));
            when(repository.existsById("resource_agent")).thenAnswer(call->stored.get()!=null);
            when(repository.save(any(SkillConfigEntity.class))).thenAnswer(call->{stored.set(call.getArgument(0));return stored.get();});
            var versions=mock(SkillConfigVersionRepository.class);when(versions.save(any(SkillConfigVersionEntity.class))).thenAnswer(call->call.getArgument(0));
            var service=new SkillCatalogService(repository,versions,new ObjectMapper(),mock(JdbcTemplate.class),summaryContractService());
            for(boolean enabled:List.of(true,false,true)) {
                var policy=Map.of("selectionStrategy","explicit_request","resourcePermissions",List.of(Map.of("resourceId",resourceId,"enabled",enabled,"access","read")));
                service.upsert(new SkillDefinition("resource_agent","Resource Agent",null,List.of(),List.of(),mode,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),null,
                    Map.of("resourceExploration",policy),List.of(),SkillCatalogService.MARKET_STATUS_DRAFT,false));
                assertThat(stored.get().getWorkflowConfigJson()).contains("resourceExploration","explicit_request");
                var read=com.chatchat.common.retrieval.AgentResourcePolicy.read(service.resolve("resource_agent").workflowConfig());
                assertThat(read.enabled().contains(resourceId)).isEqualTo(enabled);assertThat(read.selectionStrategy()).isEqualTo("explicit_request");
            }
        }
    }

    @Test
    void resolvesCurrentPublishedConfigurationWhenLegacyReleaseIsStale() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        AgentReleaseService releases = mock(AgentReleaseService.class);
        SkillConfigEntity current = new SkillConfigEntity();
        current.setId("finance_agent");
        current.setLabel("Finance Agent");
        current.setDescription("Financial analysis");
        current.setDefaultMode("agent_chat");
        current.setMarketStatus(SkillCatalogService.MARKET_STATUS_PUBLISHED);
        current.setWorkflowConfigJson("{\"boundDomainSkillIds\":[\"skill-market\",\"builtin:python-data-analysis\"],\"disabledBuiltinSkillIds\":[\"builtin:python-data-analysis\"],\"builtinSkillPolicy\":{\"disabledSkillIds\":[\"builtin:python-code-development\"]}}");
        when(repository.findById("finance_agent")).thenReturn(Optional.of(current));
        when(releases.resolvePublished("finance_agent")).thenReturn(Optional.of(mock(SkillDefinition.class)));
        SkillCatalogService service = new SkillCatalogService(repository, mock(SkillConfigVersionRepository.class),
            new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());
        service.setAgentReleaseService(releases);

        SkillDefinition resolved = service.resolve("finance_agent");

        assertThat(resolved.workflowConfig())
            .containsEntry("boundDomainSkillIds", List.of("skill-market"))
            .doesNotContainKeys("disabledBuiltinSkillIds", "builtinSkillPolicy");
        assertThat(current.getWorkflowConfigJson()).contains("disabledBuiltinSkillIds"); // History is not rewritten by a read.
    }

    @Test
    void editingPublishedAgentRefreshesRuntimeReleaseArtifact() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versions = mock(SkillConfigVersionRepository.class);
        AgentReleaseService releases = mock(AgentReleaseService.class);
        SkillConfigEntity existing = new SkillConfigEntity();
        existing.setId("finance_agent");
        existing.setLabel("Finance Agent");
        existing.setDefaultMode("agent_chat");
        existing.setMarketStatus(SkillCatalogService.MARKET_STATUS_PUBLISHED);
        when(repository.findById("finance_agent")).thenReturn(Optional.of(existing));
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versions.save(any(SkillConfigVersionEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentReleaseService.AgentReleaseView release = new AgentReleaseService.AgentReleaseView(
            "release-2", "finance_agent", 2, "APPROVED", "checksum", null, null, null);
        when(releases.prepare(any(SkillDefinition.class))).thenReturn(release);
        SkillCatalogService service = new SkillCatalogService(
            repository, versions, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());
        service.setAgentReleaseService(releases);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        service.setCatalogEvents(events);

        SkillDefinition saved = service.upsert(new SkillDefinition(
            "finance_agent", "Finance Agent", null, List.of(), List.of(), "agent_chat",
            null, null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
            Map.of("boundDomainSkillIds", List.of("skill-market")), null, null, List.of(),
            SkillCatalogService.MARKET_STATUS_PUBLISHED, false));

        assertThat(saved.workflowConfig()).containsEntry("boundDomainSkillIds", List.of("skill-market"));
        verify(releases).prepare(saved);
        verify(releases).markPublished("release-2");
        verify(events).publishEvent(new SkillCatalogChange("finance_agent", false));
    }

    @Test
    void readsBuiltinIdentityFromDatabaseWithoutCreatingBusinessSeedData() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versions = mock(SkillConfigVersionRepository.class);
        SkillConfigEntity builtin = new SkillConfigEntity();
        builtin.setId("securities_market_agent");
        builtin.setLabel("证券市场行情分析 Agent");
        builtin.setBuiltin(true);
        when(repository.findByDefaultAgentTrue()).thenReturn(List.of());
        when(repository.findById("general")).thenReturn(Optional.empty());
        when(repository.findById("securities_market_agent")).thenReturn(Optional.of(builtin));
        when(repository.findById("customer_agent")).thenReturn(Optional.empty());
        when(repository.findAll()).thenReturn(List.of());
        SkillCatalogService service = new SkillCatalogService(
            repository, versions, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        service.initializeDefaults();

        verify(repository, never()).save(any(SkillConfigEntity.class));
        verify(versions, never()).save(any(SkillConfigVersionEntity.class));
        assertThat(service.isBuiltinSkill("securities_market_agent")).isTrue();
        assertThat(service.isBuiltinSkill("customer_agent")).isFalse();
    }

    @Test
    void upsertCannotBypassPublicationQuotaWithPublishedStatus() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versions = mock(SkillConfigVersionRepository.class);
        when(repository.findById("customer_agent")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versions.save(any(SkillConfigVersionEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versions, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(new SkillDefinition(
            "customer_agent", "Customer Agent", null, List.of(), List.of(), "agent_chat",
            null, null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
            Map.of(), null, null, List.of(), SkillCatalogService.MARKET_STATUS_PUBLISHED, false));

        assertThat(saved.marketStatus()).isEqualTo(SkillCatalogService.MARKET_STATUS_DRAFT);
    }

    @Test
    void resolvesExplicitBindingsWhenRemoteMcpCatalogIsTemporarilyEmpty() {
        SkillCatalogService service = new SkillCatalogService(
            mock(SkillConfigRepository.class),
            mock(SkillConfigVersionRepository.class),
            new ObjectMapper(),
            mock(JdbcTemplate.class),
            summaryContractService());
        String discovery = "mcp_chatchat_mcp_server_customer_service_template_query";
        String executor = "mcp_chatchat_mcp_server_api_template_execute";
        SkillDefinition skill = new SkillDefinition(
            "busi_data_query", "Business data query", null, List.of(), List.of(), "agent_chat",
            null, null, null, List.of(), List.of(), List.of(discovery, executor), List.of(), List.of(),
            List.of(new SkillToolConfig(discovery, "Discovery", "mcp", null, List.of(), "read", 5, true)),
            null, Map.of(), null, null, List.of(), SkillCatalogService.MARKET_STATUS_PUBLISHED, false);

        assertThat(service.resolveTools(
            skill,
            List.of("image_understanding", executor, discovery),
            Map.of()))
            .containsExactlyInAnyOrder(discovery, executor);
    }

    @Test
    void roleChatPersistenceRemovesToolAndDatabaseExecutionConfiguration() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("role_advisor")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());
        String toolName = "mcp_customer_position_query";

        SkillDefinition saved = service.upsert(new SkillDefinition(
            "role_advisor", "数据产品顾问", null, List.of(), List.of(), "role_chat",
            "role-model", "直接回答业务问题", null,
            List.of("mcp_"), List.of("customer-service"), List.of(toolName), List.of(), List.of(),
            List.of(new SkillToolConfig(toolName, "客户持仓", "mcp", null, List.of(), "read", 5, true)),
            null, Map.of("enabled", true, "steps", List.of(Map.of("tool", toolName)),
                "boundDomainSkillIds", List.of("skill-risk"),
                "disabledBuiltinSkillIds", List.of("builtin:python-data-analysis")),
            new SkillDefinition.DefaultDataAsset("asset-1", "客户库", "database", null, true),
            null, List.of(), SkillCatalogService.MARKET_STATUS_DRAFT, false));

        assertThat(saved.defaultMode()).isEqualTo("role_chat");
        assertThat(saved.preferredToolPrefixes()).isEmpty();
        assertThat(saved.boundMcpServiceIds()).isEmpty();
        assertThat(saved.boundMcpToolNames()).isEmpty();
        assertThat(saved.toolConfigs()).isEmpty();
        assertThat(saved.workflowConfig())
            .containsOnly(Map.entry("boundDomainSkillIds", List.of("skill-risk")));
        assertThat(saved.defaultDataAsset()).isNull();
    }

    @Test
    void persistsAndReadsBackRuntimeEnvironment() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithEnvironment("dev"));

        ArgumentCaptor<SkillConfigEntity> entityCaptor = ArgumentCaptor.forClass(SkillConfigEntity.class);
        verify(repository).save(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getWorkflowConfigJson())
            .contains("\"runtimeEnvironment\":\"DEV\"");
        assertThat(saved.workflowConfig()).containsEntry("runtimeEnvironment", "DEV");
    }

    @Test
    void persistsMetadataDrivenStrictDocumentScopeMode() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithWorkflow(Map.of(
            "enabled", true, "document_scope_mode", "STRICT")));

        assertThat(saved.workflowConfig()).containsEntry("documentScopeMode", "strict");
    }

    @Test
    void persistsSelectedDomainSkillsForAgentAnalysisRuntime() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithWorkflow(Map.of(
            "enabled", true,
            "boundDomainSkillIds", List.of("skill-risk", "builtin:python-data-analysis", "skill-market", "skill-risk"),
            "disabledBuiltinSkillIds", List.of("builtin:python-data-analysis")
        )));

        assertThat(saved.workflowConfig().get("boundDomainSkillIds"))
            .isEqualTo(List.of("skill-risk", "skill-market"));
        assertThat(saved.workflowConfig()).doesNotContainKeys("disabledBuiltinSkillIds","builtinSkillPolicy");
        ArgumentCaptor<SkillConfigEntity> entityCaptor = ArgumentCaptor.forClass(SkillConfigEntity.class);
        verify(repository).save(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getWorkflowConfigJson())
            .contains("\"boundDomainSkillIds\":[\"skill-risk\",\"skill-market\"]");
    }

    @Test
    void persistsRequiredToolParametersAsGenericRuntimeContract() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithWorkflow(Map.of(
            "enabled", true,
            "required_tool_parameters", Map.of("search_tool", Map.of("strict_mode", true))
        )));

        ArgumentCaptor<SkillConfigEntity> entityCaptor = ArgumentCaptor.forClass(SkillConfigEntity.class);
        verify(repository).save(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getWorkflowConfigJson())
            .contains("\"requiredToolParameters\"")
            .contains("\"strict_mode\":true");
        assertThat(saved.workflowConfig()).containsKey("requiredToolParameters");
    }

    @Test
    void rejectsUnknownRuntimeEnvironment() {
        SkillCatalogService service = new SkillCatalogService(
            mock(SkillConfigRepository.class),
            mock(SkillConfigVersionRepository.class),
            new ObjectMapper(),
            mock(JdbcTemplate.class),
            summaryContractService());

        assertThatThrownBy(() -> service.upsert(draftWithEnvironment("sandbox")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("DEV, TEST, UAT, PROD");
    }

    @Test
    void discardsRetiredAgentLimitsWhileKeepingWorkflowControls() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithWorkflow(Map.of(
            "enabled", true,
            "mcpWorkflow", Map.of("execution_strategy", Map.of("max_steps", 1, "mode", "parallel")),
            "executionStrategy", Map.of(
                "max_steps", 6,
                "cost_budget", 12.5,
                "latency_budget_ms", 180000, "maxSteps", 1, "costBudget", 10,
                "latencyBudgetMs", 1000, "toolRetryAttempts", 2
            )
        )));

        @SuppressWarnings("unchecked")
        Map<String, Object> strategy = (Map<String, Object>) saved.workflowConfig().get("executionStrategy");
        assertThat(saved.workflowConfig().get("mcpWorkflow"))
            .isEqualTo(Map.of("execution_strategy", Map.of("mode", "parallel")));
        assertThat(strategy)
            .containsEntry("toolRetryAttempts", 2)
            .doesNotContainKeys("maxSteps", "costBudget", "latencyBudgetMs", "max_steps", "cost_budget", "latency_budget_ms");
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistsLockedSummarizeAvailablePolicyByDefault() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition saved = service.upsert(draftWithWorkflow(Map.of()));

        ArgumentCaptor<SkillConfigEntity> entityCaptor = ArgumentCaptor.forClass(SkillConfigEntity.class);
        verify(repository).save(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getWorkflowConfigJson())
            .contains("\"resultHandlingPolicy\"")
            .contains("\"mode\":\"SUMMARIZE_AVAILABLE\"")
            .contains("\"overrideAllowed\":false");
        Map<String, Object> policy = (Map<String, Object>) saved.workflowConfig()
            .get(SkillCatalogService.RESULT_HANDLING_POLICY);
        assertThat(policy)
            .containsEntry("mode", "SUMMARIZE_AVAILABLE")
            .containsEntry("continueOnPartialSuccess", true)
            .containsEntry("summarizeSuccessfulResults", true)
            .containsEntry("includeFailedResultReasons", true)
            .containsEntry("failRunWhenAnyChildFails", false)
            .containsEntry("overrideAllowed", false);
        Map<String, Object> recordPolicy = (Map<String, Object>) policy.get("recordAnalysisPolicy");
        assertThat(recordPolicy)
            .containsEntry("contractVersion", "record_grounded_analysis.v1")
            .containsEntry("requireRecordGroundedAnalysis", true)
            .containsEntry("requireCompleteRecordCoverage", true)
            .containsEntry("iterativeSummarizationWhenOversized", true)
            .containsEntry("allowExecutionMetadataOnlyAnswer", false)
            .containsEntry("completionCondition", "PROCESSED_RECORD_COUNT_EQUALS_RETURNED_RECORD_COUNT")
            .containsEntry("immutable", true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void ignoresResultPolicyMutationUnlessOverrideIsExplicitlyEnabled() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());

        SkillDefinition locked = service.upsert(draftWithWorkflow(Map.of(
            "resultHandlingPolicy", Map.of(
                "mode", "STRICT_BATCH_SUCCESS",
                "failRunWhenAnyChildFails", true
            )
        )));
        Map<String, Object> lockedPolicy = (Map<String, Object>) locked.workflowConfig()
            .get(SkillCatalogService.RESULT_HANDLING_POLICY);
        assertThat(lockedPolicy)
            .containsEntry("mode", "SUMMARIZE_AVAILABLE")
            .containsEntry("failRunWhenAnyChildFails", false)
            .containsEntry("overrideAllowed", false);

        SkillDefinition overridden = service.upsert(draftWithWorkflow(Map.of(
            "resultHandlingPolicy", Map.of(
                "overrideAllowed", true,
                "mode", "STRICT_BATCH_SUCCESS",
                "continueOnPartialSuccess", false,
                "failRunWhenAnyChildFails", true
            )
        )));
        Map<String, Object> overridePolicy = (Map<String, Object>) overridden.workflowConfig()
            .get(SkillCatalogService.RESULT_HANDLING_POLICY);
        assertThat(overridePolicy)
            .containsEntry("mode", "STRICT_BATCH_SUCCESS")
            .containsEntry("continueOnPartialSuccess", false)
            .containsEntry("failRunWhenAnyChildFails", true)
            .containsEntry("overrideAllowed", true);
        Map<String, Object> recordPolicy = (Map<String, Object>) overridePolicy.get("recordAnalysisPolicy");
        assertThat(recordPolicy)
            .containsEntry("requireRecordGroundedAnalysis", true)
            .containsEntry("requireCompleteRecordCoverage", true)
            .containsEntry("iterativeSummarizationWhenOversized", true)
            .containsEntry("allowExecutionMetadataOnlyAnswer", false)
            .containsEntry("immutable", true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void startupBackfillPreservesUnknownWorkflowFields() throws Exception {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigEntity entity = new SkillConfigEntity();
        entity.setId("existing_agent");
        entity.setWorkflowConfigJson("{\"customExtension\":{\"keep\":\"value\"},\"enabled\":true}");
        when(repository.findAll()).thenReturn(List.of(entity));
        SkillCatalogService service = new SkillCatalogService(
            repository, mock(SkillConfigVersionRepository.class), new ObjectMapper(), mock(JdbcTemplate.class),
            summaryContractService());

        service.ensureResultHandlingPolicyPersisted();

        verify(repository).saveAll(List.of(entity));
        Map<String, Object> persisted = new ObjectMapper().readValue(entity.getWorkflowConfigJson(), Map.class);
        assertThat((Map<String, Object>) persisted.get("customExtension"))
            .containsEntry("keep", "value");
        assertThat(persisted).containsEntry("enabled", true);
        assertThat((Map<String, Object>) persisted.get(SkillCatalogService.RESULT_HANDLING_POLICY))
            .containsEntry("mode", "SUMMARIZE_AVAILABLE")
            .containsEntry("overrideAllowed", false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void migratesLegacySqlScriptBindingToUnifiedQueryGateway() {
        SkillConfigRepository repository = mock(SkillConfigRepository.class);
        SkillConfigVersionRepository versionRepository = mock(SkillConfigVersionRepository.class);
        when(repository.findById("db_ops_assistant")).thenReturn(Optional.empty());
        when(repository.save(any(SkillConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versionRepository.save(any(SkillConfigVersionEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        SkillCatalogService service = new SkillCatalogService(
            repository, versionRepository, new ObjectMapper(), mock(JdbcTemplate.class), summaryContractService());
        String queryTool = "mcp_chatchat_mcp_server_sql_query_execute";
        String scriptTool = "mcp_chatchat_mcp_server_sql_script_execute";
        SkillDefinition draft = new SkillDefinition(
            "db_ops_assistant", "Database operations", null, List.of(), List.of(), "agent_chat",
            null, null, null, List.of(), List.of(), List.of(queryTool, scriptTool),
            List.of(), List.of(),
            List.of(
                new SkillToolConfig(queryTool, "SQL query", "mcp", null, List.of(), "read", 5, true),
                new SkillToolConfig(scriptTool, "SQL script", "mcp", null, List.of(), "read", 5, true)
            ),
            null,
            Map.of("steps", List.of(
                Map.of("step", 1, "tool", "asset_search", "required", true),
                Map.of("step", 2, "tool", queryTool, "required", true,
                    "dependsOn", List.of("asset_search")),
                Map.of("step", 3, "tool", scriptTool, "required", true,
                    "dependsOn", List.of(queryTool),
                    "templateId", "risk_sql_script_execute")
            )),
            null, null, List.of(), SkillCatalogService.MARKET_STATUS_DRAFT, false
        );

        SkillDefinition saved = service.upsert(draft);

        assertThat(saved.boundMcpToolNames()).containsExactly(queryTool);
        assertThat(saved.toolConfigs()).extracting(SkillToolConfig::toolName).containsExactly(queryTool);
        List<Map<String, Object>> steps = (List<Map<String, Object>>) saved.workflowConfig().get("steps");
        assertThat(steps).extracting(step -> step.get("tool"))
            .containsExactly("asset_search", queryTool);
        assertThat(steps.get(1).get("dependsOn")).isEqualTo(List.of("asset_search"));
        assertThat(steps.get(1).get("templateId")).isEqualTo("risk_sql_script_execute");
        assertThat(saved.workflowConfig().toString())
            .doesNotContain("mcp_chatchat_mcp_server_sql_script_execute");
    }

    private SkillDefinition draftWithEnvironment(String environment) {
        return draftWithWorkflow(Map.of("enabled", true, "runtimeEnvironment", environment));
    }

    private SummaryContractService summaryContractService() {
        SummaryContractRepository repository = mock(SummaryContractRepository.class);
        when(repository.findByContractKeyAndEnabledTrueOrderByCreatedAtDesc(
            SummaryContractService.RECORD_ANALYSIS_CONTRACT_KEY)).thenReturn(List.of());
        when(repository.saveAndFlush(any(SummaryContractEntity.class)))
            .thenAnswer(invocation -> invocation.getArgument(0));
        return new SummaryContractService(
            repository, new ObjectMapper(), new ContractRuleRecordCodec(),
            mock(RuntimeContractRuleSchemaMigrator.class)
        );
    }

    private SkillDefinition draftWithWorkflow(Map<String, Object> workflowConfig) {
        return new SkillDefinition(
            "db_ops_assistant",
            "数据库运维助手",
            null,
            List.of(),
            List.of(),
            "agent_chat",
            null,
            null,
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            null,
            workflowConfig,
            null,
            null,
            List.of(),
            SkillCatalogService.MARKET_STATUS_DRAFT,
            false
        );
    }
}
