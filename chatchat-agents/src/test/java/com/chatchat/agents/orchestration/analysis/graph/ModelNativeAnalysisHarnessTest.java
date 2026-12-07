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
import com.chatchat.agents.runtime.coding.CodingCompletionBudget;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.common.runtime.analysis.execution.ModelAnalysisIntent;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelNativeAnalysisHarnessTest {
    private final AnalysisEvidenceSpillStore noSpill = AnalysisEvidenceSpillStore.disabled();
    private final GovernanceIsolationScope scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");
    private final BoundedAnalysisEvidence reader = new BoundedAnalysisEvidence();

    private Dataset source(Map<String, Object> row) {
        return new Dataset("source", Map.of("origin", "authorized"), List.of(row));
    }

    private BoundedAnalysisEvidence.Prepared bound(Dataset source) {
        return new BoundedAnalysisEvidence.Prepared(List.of(), "fixture", Map.of("source", source), false);
    }

    private Map<String, Object> recordRead(String reference) {
        return Map.of("operation", "READ_RECORDS", "datasetReference", reference, "fromRecord", 1, "limit", 1);
    }

    private Map<String, Object> textRead(int start, int maximum) {
        return Map.of("operation", "READ_TEXT", "datasetReference", "source", "record", 1,
            "field", "text", "fromChar", start, "maxChars", maximum);
    }

    private FinalSynthesisNode.FinalSynthesisResult publish(Map<String, Object> metadata) {
        var adapter = mock(AgentRunResultAdapter.class);
        var node = new FinalSynthesisNode(adapter, "agentRunId",
            new AnalysisSummaryGovernanceCoordinator(adapter, "agentRunId"), new AnswerCandidateCollector());
        return node.synthesizeFinal(new FinalSynthesisNode.FinalModelSynthesisRequest("completed", "run", 0, 0,
            true, true, true, 0, 0, List.of(), List.of(), Map.of("agentRunId", "run"), metadata));
    }

    private Map<String, Object> authored(String type, String action, String content, String state) {
        return new LinkedHashMap<>(Map.of("modelAnalysisProtocol", ModelAnalysisIntent.VERSION,
            "modelDecision", Map.of("action", action), "modelOutput", Map.of("author", "MODEL", "type", type),
            "modelAnalysisOutput", content, "publicationState", state));
    }

    private Map<String, Object> boundFinal(String content) {
        var value = authored("FINAL", "COMPLETE", content, "REQUESTED");
        value.put("modelEvidenceSnapshotRef", "authorized-snapshot");
        value.put("modelPublicationRequest", Map.of("authority", "RUNTIME", "target", "CURRENT_SESSION",
            "reportSha256", ModelProtocolJson.sha256Hex(content), "evidenceSnapshotRef", "authorized-snapshot"));
        return value;
    }

    @Test void modelReceivesRuntimeAdmissionStateAndExactMissingParameterReason() {
        var dataset = source(Map.of("value", 42));
        var exclusion = Map.<String, Object>of("datasetReference", "blocked-check", "accountingStatus", "EXCLUDED",
            "executionStatus", "BLOCKED", "invoked", false, "reason", "SOURCE_EXECUTION_BLOCKED",
            "error", Map.of("code", "TEMPLATE_REQUIRED_PARAMETERS_MISSING", "message", "container missing"));
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(dataset), List.of(exclusion)));
        var port = mock(AnalysisCodingPort.class);
        var model = mock(ChatModel.class);
        when(port.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            AnalysisCoverageCoordinator.Request request = call.getArgument(0);
            assertThat(request.metadata()).containsEntry("recordAnalysisExcludedDatasets", List.of(exclusion));
            Map<String, Dataset> inputs = call.getArgument(1);
            assertThat(inputs).containsOnlyKeys("source");
            inputs.put("result", new Dataset("result", Map.of(), List.of(Map.of(
                "reportMarkdown", "One check was blocked before invocation because container was missing.",
                "analysisStatus", "PARTIAL", "evidenceReferences", List.of("source"), "limitations", List.of("Missing parameter")))));
            return Map.of("resultAvailable", true, "datasetReference", "result");
        });
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            noSpill, new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(port);
        var state = new LinkedHashMap<String, Object>();
        var acquisition = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(), Map.of(), 1);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Assess evidence", acquisition,
            Map.of("taskType", "DATA_ANALYSIS"), state, () -> false, () -> {}, scope, null));
        assertThat(state).containsEntry("codingOwnedAnalysisStatus", "PARTIAL");
        verifyNoInteractions(model);
    }

    @Test void omittedStringPreviewHasAnExecutableOriginalValueLocator() {
        String original = "start-" + "x".repeat(7000) + "-end";
        var prepared = bound(source(Map.of("text", original)));
        var receipt = reader.read(prepared, List.of(recordRead("source")), () -> {}).get(0);
        var row = (Map<?, ?>) ((List<?>) receipt.get("rows")).get(0);
        var hint = (Map<?, ?>) ((List<?>) row.get("readHints")).get(0);
        assertThat(hint.get("totalChars")).isEqualTo(original.length());
        var next = reader.read(prepared, List.of(hint.get("request")), () -> {}).get(0);
        assertThat(next).containsEntry("text", original.substring(0, 3000)).containsEntry("nextChar", 3000);
    }

    @Test void absentProjectionFieldIsNotReportedAsMissingSourceData() {
        var request = new LinkedHashMap<>(recordRead("source"));
        request.put("fields", List.of("absent"));
        var receipt = reader.read(bound(source(Map.of("value", 42))), List.of(request), () -> {});
        assertThat(ModelProtocolJson.compact(receipt)).contains("availableFields", "absentInReturnedItems", "absent", "value");
    }

    @Test void codingProfileRemainsBoundedAndDoesNotPackRawRowsIntoTheNativeTask() {
        var prepared = reader.prepare(List.of(source(Map.of("text", "LEGITIMATE_RAW_ROW_SENTINEL"))), noSpill,
            scope, new LinkedHashMap<>(), () -> {}, true);
        assertThat(ModelProtocolJson.compact(reader.fitViews(prepared.views(), 48_000))).contains("source", "recordCount")
            .doesNotContain("LEGITIMATE_RAW_ROW_SENTINEL");
    }

    @Test void aReportCannotBeSynthesizedBeforeCodingDeliversContent() {
        assertThatThrownBy(() -> publish(new LinkedHashMap<>()))
            .hasMessageContaining("CLINE_REPORT_SUBMISSION_REQUIRED");
    }

    @Test void anInvalidReadDoesNotInvalidateACommittedEvidenceLocator() {
        var prepared = bound(source(Map.of("text", "retained authorized text")));
        var prior = reader.read(prepared, List.of(textRead(0, 100)), () -> {});
        assertThatThrownBy(() -> reader.read(prepared, List.of(textRead(-1, 100)), () -> {}))
            .hasMessageContaining("Invalid text window");
        assertThat(reader.read(prepared, List.of(textRead(0, 100)), () -> {})).isEqualTo(prior);
    }

    @Test void requiredSchemaFieldsReturnARepairableDiagnostic() {
        var schema = Map.<String, Object>of("type", "object", "required", List.of("schemaVersion"),
            "properties", Map.of("schemaVersion", Map.of("type", "string")));
        WorkspaceResultSchema.checkContract(schema);
        assertThatThrownBy(() -> WorkspaceResultSchema.validate(Map.of(), schema))
            .hasMessageContaining("MISSING_REQUIRED_FIELDS").hasMessageContaining("/schemaVersion");
        assertThatCode(() -> WorkspaceResultSchema.validate(Map.of("schemaVersion", "fixture.v1"), schema))
            .doesNotThrowAnyException();
    }

    @Test void optionalVisualizationDoesNotRemoveRequestedJsonFromProse() {
        String text = "# Findings\n```json\n{\"example\":42}\n```\n";
        assertThat(publish(boundFinal(text)).content()).isEqualTo(text);
    }

    @Test void cancellationBeforeAReadLeavesItsInputAndAuthorityUnchanged() {
        var source = source(Map.of("text", "retained"));
        var prepared = bound(source);
        assertThatThrownBy(() -> reader.read(prepared, List.of(recordRead("source")), () -> {
            throw new CancellationException("stopped");
        })).isInstanceOf(CancellationException.class);
        assertThat(prepared.sources()).containsEntry("source", source);
    }

    @Test void profileBeforeReadsDoesNotDecideWhichToolTheAgentUses() {
        var prepared = reader.prepare(List.of(source(Map.of("text", "Authorized data"))), noSpill,
            scope, new LinkedHashMap<>(), () -> {}, true);
        assertThat(prepared.views()).isNotEmpty();
        assertThat(reader.read(prepared, List.of(textRead(0, 100)), () -> {}).get(0))
            .containsEntry("text", "Authorized data");
    }

    @Test void publishesModelChosenProseWithoutMandatoryFindingsOrQualityRepair() {
        var metadata = boundFinal("Plain model-authored prose.");
        assertThat(publish(metadata).content()).isEqualTo("Plain model-authored prose.");
        assertThat(metadata).containsEntry("analysisSemanticReviewPolicy", "NONE_USER_JUDGES");
    }

    @Test void partialConclusionCanBePublishedWithoutAnAutomaticReanalysis() {
        var metadata = boundFinal("Only the supplied scope can be assessed.");
        metadata.put("modelDecision", Map.of("action", "PARTIAL_COMPLETE"));
        assertThat(publish(metadata).generated()).isTrue();
        assertThat(metadata).containsEntry("publicationState", "DELIVERED");
    }

    @Test void earlierDraftAssessmentDoesNotReplaceALaterBoundReport() {
        var metadata = boundFinal("Final text from the current version");
        metadata.put("modelNativeReportDraft", "Prior draft");
        metadata.put("modelEvidenceAssessment", Map.of("notes", "Earlier assessment"));
        assertThat(publish(metadata).content()).isEqualTo("Final text from the current version");
    }

    @Test void mechanicalAssessmentDoesNotGainPublicationAuthority() {
        var audit = new ModelEvidenceAssessmentAudit().record(Map.of("claims", List.of(
            Map.of("claimId", "claim", "references", List.of(Map.of("datasetReference", "unknown", "record", 1,
                "fieldPath", List.of("value")))))), Map.of(), () -> {});
        assertThat(audit).containsEntry("authority", "MODEL").containsEntry("publicationEffect", "NONE");
        assertThat(audit.get("referenceObservations").toString()).contains("SOURCE_NOT_IN_CURRENT_WORKSPACE");
    }

    @Test void readsOriginalTextAcrossWindowsWithoutReplacingModelNotes() {
        var prepared = bound(source(Map.of("text", "start and finish")));
        var first = reader.read(prepared, List.of(textRead(0, 5)), () -> {}).get(0);
        var second = reader.read(prepared, List.of(textRead(((Number) first.get("nextChar")).intValue(), 100)), () -> {}).get(0);
        var state = authored("INTERMEDIATE", "CONTINUE", "My note", "NOT_REQUESTED");
        assertThat(first.get("text").toString() + second.get("text")).isEqualTo("start and finish");
        assertThat(state).containsEntry("modelAnalysisOutput", "My note");
    }

    @Test void rejectedCrossRunReadDoesNotBecomeMissingEvidenceOrDiscardProse() {
        var prepared = bound(source(Map.of("value", 42)));
        var prose = boundFinal("My scoped result.");
        assertThatThrownBy(() -> reader.read(prepared, List.of(recordRead("another-run")), () -> {}))
            .hasMessageContaining("unbound dataset");
        assertThat(publish(prose).content()).isEqualTo("My scoped result.");
    }

    @Test void resourceBudgetPreservesIntermediateOutputWithoutPublishingIt() {
        var state = authored("INTERMEDIATE", "CONTINUE", "Progress", "NOT_REQUESTED");
        state.put("executionStopReason", "RESOURCE_BUDGET_EXHAUSTED");
        assertThat(publish(state).generated()).isFalse();
        assertThat(state).containsEntry("modelAnalysisOutput", "Progress");
        assertThat(ModelAnalysisIntent.continuing(state)).isFalse();
    }

    @Test void completionAllocationUsesTheAuthorizedCallBudgetWithoutAThreeTurnCap() {
        var allocation = new CodingCompletionBudget(0.10, 0.20).allocate(1000, 12, 9000, 800, 10, 7000, 100, 1, 0, false);
        assertThat(allocation).containsEntry("phase", "EXPLORATION").containsEntry("allocationOnly", true);
        assertThat(((Number) allocation.get("explorationCalls")).longValue()).isGreaterThan(3).isLessThanOrEqualTo(10);
    }

    @Test void changedEvidenceSnapshotCannotReuseAnEarlierPublicationBinding() {
        var state = boundFinal("Preserved report");
        state.put("modelEvidenceSnapshotRef", "different-snapshot");
        assertThatThrownBy(() -> publish(state)).hasMessageContaining("version binding");
    }

    @Test void rejectsUnregisteredExtractorWithoutModelInference() {
        assertThatThrownBy(() -> reader.read(bound(source(Map.of("field", "value"))),
            List.of(Map.of("operation", "UNREGISTERED_EXTRACTOR", "datasetReference", "source")), () -> {}))
            .hasMessageContaining("Unsupported evidence operation");
    }

    @Test void continuingWithoutNewEvidenceDoesNotAutomaticallyPublish() {
        var state = authored("INTERMEDIATE", "CONTINUE", "Continue deriving a result", "NOT_REQUESTED");
        assertThat(ModelAnalysisIntent.continuing(state)).isTrue();
        assertThat(publish(state).generated()).isFalse();
    }

    @Test void observationsExposeOnlyDeclaredSourceContextWithinTheRequestedPath() {
        var dataset = new Dataset("source", Map.of("public", List.of("CURRENT"), "private", "PRIVATE_NOTE_SENTINEL"),
            List.of(Map.of("value", 1)));
        var requested = Map.of("operation", "READ_CONTEXT", "datasetReference", "source", "path", List.of("public"));
        var receipt = reader.read(bound(dataset), List.of(requested), () -> {});
        assertThat(ModelProtocolJson.compact(receipt)).contains("CURRENT").doesNotContain("PRIVATE_NOTE_SENTINEL");
    }

    @Test void completionPublishesFinalContentAndWaitDoesNotPublish() {
        var waiting = authored("INTERMEDIATE", "WAIT", "Waiting on evidence", "NOT_REQUESTED");
        assertThat(publish(waiting).generated()).isFalse();
        assertThat(publish(boundFinal("Final content")).content()).isEqualTo("Final content");
    }

    @Test void budgetExhaustionDoesNotTurnContinueIntoFinalContent() {
        var state = authored("INTERMEDIATE", "CONTINUE", "Draft", "REQUESTED");
        state.put("executionStopReason", "RESOURCE_BUDGET_EXHAUSTED");
        assertThat(publish(state).generated()).isFalse();
        assertThat(state).containsEntry("modelDecision", Map.of("action", "CONTINUE"))
            .containsEntry("modelAnalysisOutput", "Draft");
    }

    @Test void legacyMarkdownDoesNotImplicitlyAuthorizeV2Publication() {
        var metadata = new LinkedHashMap<String, Object>(Map.of("modelAnalysisProtocol", ModelAnalysisIntent.VERSION,
            "modelNativeReportDraft", "Legacy markdown", "publicationState", "REQUESTED"));
        assertThat(publish(metadata).generated()).isFalse();
    }

    @Test void boundPublicationCanDeclareEvidenceGapsWithoutRuntimeRepair() {
        var state = boundFinal("The data do not support a complete answer.");
        state.put("modelDecision", Map.of("action", "PARTIAL_COMPLETE"));
        assertThat(publish(state).content()).isEqualTo("The data do not support a complete answer.");
        assertThat(state).containsEntry("analysisSemanticReviewPolicy", "NONE_USER_JUDGES");
    }

    @Test void cancellationAndTimeoutDoNotPromoteOrEraseTheLastDraft() {
        for (String reason : List.of("CANCELLED", "DEADLINE_EXCEEDED")) {
            var state = authored("INTERMEDIATE", "CONTINUE", "Last draft", "NOT_REQUESTED");
            state.put("executionStopReason", reason);
            assertThat(publish(state).generated()).isFalse();
            assertThat(state).containsEntry("executionStopReason", reason).containsEntry("modelAnalysisOutput", "Last draft");
        }
    }

    @Test void finalHashIsCheckedAgainstActualRetainedContent() {
        var state = boundFinal("Fresh report");
        state.put("modelAnalysisOutput", "This content was not bound");
        assertThatThrownBy(() -> publish(state)).hasMessageContaining("version binding");
    }

    @Test void typedCompletionRequiresFinalContentDeclaredByTheModel() {
        var state = authored("INTERMEDIATE", "COMPLETE", "Intermediate report", "REQUESTED");
        assertThat(publish(state).generated()).isFalse();
        state.put("modelOutput", Map.of("type", "FINAL", "author", "RUNTIME"));
        state.put("publicationState", "REQUESTED");
        assertThat(publish(state).generated()).isFalse();
    }

    @Test void budgetStopRetainsAnUnpublishedIntermediateOutput() {
        var state = authored("INTERMEDIATE", "CONTINUE", "A partial investigation", "NOT_REQUESTED");
        var reservation = new CodingCompletionBudget(0.10, 0.20).allocate(1000, 12, 9000, 0, 0, 0, 60, 1, 1, false);
        assertThat(reservation).containsEntry("phase", "COMPLETION").containsEntry("explorationCalls", 0L);
        assertThat(publish(state).generated()).isFalse();
        assertThat(state).containsEntry("modelAnalysisOutput", "A partial investigation");
    }
}
