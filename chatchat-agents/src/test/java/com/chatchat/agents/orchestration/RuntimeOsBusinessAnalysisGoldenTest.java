package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort;
import com.chatchat.agents.orchestration.evidence.EvidenceTrustEvaluator;
import com.chatchat.agents.orchestration.model.AgentChatModelResolver;
import com.chatchat.agents.runtime.config.AgentRuntimeProperties;
import com.chatchat.agents.runtime.observation.DefaultAgentObservationPipeline;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.store.InMemoryAgentRunStore;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Business-level release gates for the complete Runtime OS dataset-analysis path. */
class RuntimeOsBusinessAnalysisGoldenTest {

    @Test
    void rejectedCodingAnalysisIsReportedWithoutAutomaticRetry() {
        var fixture = new Fixture("rejected-report");
        when(fixture.coding.executePrimaryAnalysis(any(), anyMap(), any())).thenReturn(
            Map.of("status", "FAILED", "resultAvailable", false, "reasonCode", "INVALID_REPORT_CONTRACT"));

        assertThatThrownBy(() -> fixture.analyze(execution(List.of(accountAssets()))))
            .hasMessageContaining("PRIMARY_CODING_ANALYSIS_FAILED", "INVALID_REPORT_CONTRACT");
        fixture.verifySingleDispatch();
    }

    @Test
    void preservesGroundedCodingProseWhenReportCitesItsSource() {
        var fixture = new Fixture("grounded-prose");
        String report = "Reported total assets are 847174.25, including 846262.20 of securities and 912.05 of cash.";
        fixture.publish(report, List.of("customer_assets"), List.of("customer_assets"),
            List.of("Only the returned snapshot was checked."));

        var coverage = fixture.analyze(execution(List.of(accountAssets())));

        assertThat(coverage.summaryResults()).singleElement().satisfies(summary -> {
            assertThat(summary.content()).isEqualTo(report);
            assertThat(summary.evidence()).containsEntry("datasetReferences", List.of("customer_assets"))
                .containsEntry("limitations", List.of("Only the returned snapshot was checked."));
        });
        fixture.verifySingleDispatch();
    }

    @Test
    void customerProfilePassesEveryReturnedBusinessDatasetInOneCodingTask() {
        var fixture = new Fixture("customer-analysis");
        var references = List.of("customer_assets", "customer_orders", "customer_positions", "customer_realized_results");
        fixture.publish("Assets 847174.25. Twenty orders, twenty positions and two realized positions.",
            references, references, List.of());

        var coverage = fixture.analyze(execution(List.of(
            accountAssets(),
            dataset(2, "customer_orders", Map.of("ORDER_COUNT", 20, "FILLED_COUNT", 18, "CANCELLED_COUNT", 2)),
            dataset(3, "customer_positions", Map.of("POSITION_COUNT", 20, "MARKET_COUNT", 2)),
            dataset(4, "customer_realized_results", Map.of("CLOSED_POSITION_COUNT", 2,
                "MIN_HOLDING_DAYS", 1, "MAX_HOLDING_DAYS", 2)))));

        assertThat(coverage.returnedRecordCount()).isEqualTo(4);
        assertThat(coverage.processedRecordCount()).isEqualTo(4);
        assertThat(coverage.coverageComplete()).isTrue();
        assertThat(coverage.summaryResults()).singleElement().satisfies(summary -> {
            assertThat(summary.content()).contains("Assets 847174.25", "twenty positions");
            assertThat(summary.evidence()).containsEntry("datasetReferences", references);
        });
        assertThat(fixture.metadata).containsEntry("primaryCodingDispatchCount", 1)
            .containsEntry("recordAnalysisReturnedRecordCount", 4)
            .containsEntry("recordAnalysisProcessedRecordCount", 4)
            .containsEntry("recordAnalysisCoverageComplete", true);
        fixture.verifySingleDispatch();
    }

    @Test
    void publishesReportWithoutPromotingProducerSemanticsAsAuthorizedEvidence() {
        var fixture = new Fixture("etf-analysis");
        fixture.publish("Issued shares increased by 120. The data does not establish cash flow.",
            List.of("etf_scale"), List.of("etf_scale", "fund_flow_producer_semantics"), List.of());
        var data = execution(List.of(dataset(1, "etf_scale", Map.of(
            "FUND_CODE", "512000", "CURRENT_SHARE", 1120, "PREVIOUS_SHARE", 1000))));

        var coverage = fixture.analyze(data);
        assertThat(coverage.evidenceTraceComplete()).isFalse();
        assertThat(coverage.summaryResults()).singleElement().satisfies(summary -> {
            assertThat(summary.content()).contains("Issued shares increased by 120");
            assertThat(summary.evidence()).containsEntry("datasetReferences", List.of("etf_scale"));
        });
        fixture.verifySingleDispatch();
    }

    private InterpretationPlanRuntime.StepExecution accountAssets() {
        return dataset(1, "customer_assets", Map.of("CUSTOMER_ID", "070200046604",
            "TOTAL_ASSET", 847174.25, "SECURITY_VALUE", 846262.20, "CASH", 912.05));
    }

    private final class Fixture {
        private final String runId;
        private final ChatModel model = mock(ChatModel.class);
        private final AnalysisCodingPort coding = mock(AnalysisCodingPort.class);
        private final Map<String, Object> metadata = new LinkedHashMap<>();
        private final AgentOrchestrator orchestrator = orchestrator(model, new InMemoryAgentRunStore());

        Fixture(String runId) {
            this.runId = runId;
            metadata.put("agentRunId", runId);
            orchestrator.setAnalysisCodingPort(coding);
        }

        void publish(String report, List<String> expectedSources, List<String> citations, List<String> limitations) {
            when(coding.executePrimaryAnalysis(any(), anyMap(), any())).thenAnswer(invocation -> {
                Map<String, Dataset> sources = invocation.getArgument(1);
                var authorized = List.copyOf(sources.keySet());
                assertThat(authorized).containsExactlyElementsOf(expectedSources);
                sources.put("coding-report", new Dataset("coding-report", Map.of(), List.of(Map.of(
                    "reportMarkdown", report, "evidenceReferences", citations, "limitations", limitations))));
                return Map.of("status", "COMPLETED", "datasetReference", "coding-report", "resultAvailable", true,
                    "authorizedEvidenceReferences", authorized);
            });
        }

        AgentOrchestrator.RecordCoverageBundle analyze(InterpretationPlanRuntime.ExecutionResult result) {
            return orchestrator.buildRecordCoverageBundle(model, "Analyze the authorized data", result,
                Map.of("__agentRunId", runId, "workflowFamily", "DATA_ANALYSIS"), metadata, () -> false);
        }

        void verifySingleDispatch() {
            verify(coding).executePrimaryAnalysis(any(), anyMap(), any());
            verifyNoMoreInteractions(coding);
            verifyNoInteractions(model);
        }
    }

    private AgentOrchestrator orchestrator(ChatModel model, InMemoryAgentRunStore runStore) {
        ToolRegistry registry = mock(ToolRegistry.class);
        ObjectMapper mapper = new ObjectMapper();
        AgentRuntimeProperties runtime = new AgentRuntimeProperties();
        ModelsConfig models = new ModelsConfig();
        return new AgentOrchestrator(new AgentChatModelResolver(model, models), registry,
            new ToolRuntimeService(registry, mapper, toolRuntimeProperties(), List.of(), List.of()),
            mapper, models, new EvidenceTrustEvaluator(), runStore,
            new DefaultAgentObservationPipeline(), null, runtime);
    }

    private InterpretationPlanRuntime.ExecutionResult execution(
        List<InterpretationPlanRuntime.StepExecution> steps) {
        return new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, steps, Map.of(), 10L);
    }

    private InterpretationPlanRuntime.StepExecution dataset(int stepId, String reference,
        Map<String, Object> record) {
        List<Map<String, Object>> fields = record.keySet().stream()
            .map(name -> Map.<String, Object>of("name", name))
            .toList();
        return new InterpretationPlanRuntime.StepExecution(
            stepId, "mcp_tool", reference, true,
            Map.of("analysisContext", Map.of(
                    "source", Map.of("displayName", reference),
                    "schema", Map.of("fields", fields)),
                "data", Map.of("body", List.of(record))),
            null, null, null, 5L, Map.of());
    }

    private ToolRuntimeProperties toolRuntimeProperties() {
        ToolRuntimeProperties properties = new ToolRuntimeProperties();
        properties.setEnforceAllowedTools(true);
        properties.setDefaultRetryAttempts(0);
        return properties;
    }
}
