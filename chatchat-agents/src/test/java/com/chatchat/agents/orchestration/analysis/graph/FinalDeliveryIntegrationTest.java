package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisSummaryGovernanceCoordinator;
import com.chatchat.agents.orchestration.analysis.nodes.synthesis.FinalSynthesisNode;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.answer.AnswerCandidateCollector;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FinalDeliveryIntegrationTest {
    private static final String REPORT = "Updated final answer";

    private Map<String, Object> admittedCodingReport(Object legacy, List<String> references) {
        var model = mock(ChatModel.class);
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "session");
        var source = new Dataset("source", Map.of(), List.of(Map.of("text", "Bound template result")));
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(source), List.of()));
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("modelAnalysisProtocol", "model_native_analysis.v2");
        metadata.put("modelNativeReportDraft", "Previous draft");
        if (legacy != null) metadata.put("modelPublicationRequest", legacy);
        var coding = mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            AnalysisCoverageCoordinator.Request request = call.getArgument(0);
            assertThat(request.metadata()).doesNotContainKey("modelPublicationRequest");
            assertThat(request.isolationScope()).isEqualTo(scope);
            Map<String, Dataset> sources = call.getArgument(1);
            assertThat(sources).containsOnlyKeys("source");
            sources.put("result", new Dataset("result", Map.of(), List.of(Map.of(
                "reportMarkdown", REPORT, "analysisStatus", "COMPLETE",
                "evidenceReferences", references, "limitations", List.of(),
                "publication", Map.of("target", "EXTERNAL", "authority", "MODEL")))));
            return Map.of("resultAvailable", true, "datasetReference", "result",
                "authorizedEvidenceReferences", List.of("source"));
        });
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(coding);
        var execution = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(), Map.of(), 1);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Analyze authorized data", execution,
            Map.of("taskType", "DATA_ANALYSIS"), metadata, () -> false, () -> {}, scope, null));
        verifyNoInteractions(model);
        return metadata;
    }

    private FinalSynthesisNode.FinalSynthesisResult deliver(Map<String, Object> metadata) {
        var adapter = mock(AgentRunResultAdapter.class);
        var node = new FinalSynthesisNode(adapter, "agentRunId",
            new AnalysisSummaryGovernanceCoordinator(adapter, "agentRunId"), new AnswerCandidateCollector());
        return node.synthesizeFinal(new FinalSynthesisNode.FinalModelSynthesisRequest("completed",
            "run", 0, 0, true, true, true, 0, 0, List.of(), List.of(), Map.of("agentRunId", "run"), metadata));
    }

    @Test void updatedFinalDeliversWithStaleOmittedOrMalformedLegacyReferences() {
        for (Object legacy : Arrays.asList(null, Map.of("reportSha256", ModelProtocolJson.sha256Hex("Previous draft"),
                "evidenceSnapshotRef", "old-snapshot"), Map.of(), "legacy-placeholder")) {
            var admitted = admittedCodingReport(legacy, List.of("source"));
            assertThat(admitted).doesNotContainKey("modelPublicationRequest");
            assertThat(admitted).containsEntry("codingOwnedReportEvidenceReferences", List.of("source"));
            assertThat(deliver(admitted).content()).isEqualTo(REPORT);
        }
    }

    @Test void runtimeBindingStillDetectsContentChangedAfterAcceptance() {
        var admitted = new LinkedHashMap<String, Object>();
        admitted.put("modelAnalysisProtocol", "model_native_analysis.v2");
        admitted.put("modelDecision", Map.of("action", "COMPLETE"));
        admitted.put("modelOutput", Map.of("author", "MODEL", "type", "FINAL", "content", REPORT));
        admitted.put("publicationState", "REQUESTED");
        admitted.put("modelAnalysisOutput", REPORT);
        admitted.put("modelEvidenceSnapshotRef", "authorized-snapshot");
        admitted.put("modelPublicationRequest", Map.of("authority", "RUNTIME", "target", "CURRENT_SESSION",
            "reportSha256", ModelProtocolJson.sha256Hex(REPORT), "evidenceSnapshotRef", "authorized-snapshot"));
        assertThat(deliver(admitted).content()).isEqualTo(REPORT);
        admitted.put("modelAnalysisOutput", "Tampered content");
        admitted.put("modelOutput", Map.of("author", "MODEL", "type", "FINAL", "content", "Tampered content"));
        admitted.put("publicationState", "REQUESTED");
        assertThatThrownBy(() -> deliver(admitted)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("version binding");
    }

    @Test void modelCannotChangeDeliveryTargetOrPromoteAnotherScopesEvidence() {
        var untrustedTarget = Map.of("target", "EXTERNAL", "authority", "MODEL");
        var admitted = admittedCodingReport(untrustedTarget, List.of("source"));
        assertThat(admitted).doesNotContainKey("modelPublicationRequest");
        assertThat(deliver(admitted).generated()).isTrue();
        var unverified = admittedCodingReport(untrustedTarget, List.of("outside-scope"));
        assertThat(unverified).doesNotContainKey("modelPublicationRequest")
            .containsEntry("codingOwnedReportEvidenceReferences", List.of())
            .containsEntry("recordAnalysisEvidenceTraceComplete", false);
        assertThat(deliver(unverified).content()).isEqualTo(REPORT);
    }
}
