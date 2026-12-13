package com.chatchat.agents.orchestration.analysis.governance;

import com.chatchat.agents.orchestration.analysis.nodes.synthesis.FinalSynthesisNode;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.orchestration.analysis.graph.AnalysisCodingPort;
import com.chatchat.agents.orchestration.analysis.insight.DeterministicInsightEngine;
import com.chatchat.agents.orchestration.analysis.model.AnalysisSummaryResult;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.StageQueryResult;
import com.chatchat.common.runtime.summary.analysis.spi.DataAnalysisSummaryProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnalysisCoverageCoordinatorTest {
    @Test
    void publishesBoundedDocumentEvidenceDuringAnalysisEvenIfCodingLaterFails() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var records = java.util.stream.IntStream.range(0, 12)
            .mapToObj(index -> Map.<String, Object>of("fileId", "manual", "fileName", "Setup manual",
                "content", "Verified passage " + index, "internal", "diagnostic")).toList();
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source", Map.of("projectionMode", "DOCUMENT_EVIDENCE"), records)),
            List.of()));
        var review = mock(AgentStageReview.Session.class);
        var coding = mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            var preview = org.mockito.ArgumentCaptor.forClass(StageQueryResult.class);
            org.mockito.Mockito.verify(review).publishQueryResult(org.mockito.ArgumentMatchers.eq(AgentStageReview.Stage.ANALYZE),
                org.mockito.ArgumentMatchers.eq("analysis-documents-0"), preview.capture());
            assertThat(preview.getValue().count()).isEqualTo(12);
            assertThat(preview.getValue().truncated()).isTrue();
            assertThat(preview.getValue().sources()).hasSize(10)
                .first().isEqualTo(new StageQueryResult.Source("Setup manual", "Verified passage 0", null, "manual"));
            return Map.of("resultAvailable", false, "status", "FAILED");
        });
        var coordinator = coordinator(evidence);
        coordinator.setCodingPort(coding);
        var base = request(new LinkedHashMap<>());
        var request = new AnalysisCoverageCoordinator.Request(null, "Analyze", base.result(), Map.of("taskType", "DATA_ANALYSIS"),
            base.metadata(), base.cancellationCheck(), base.cancellationGuard(), base.isolationScope(), base.summaryProtocol());

        assertThatThrownBy(() -> AgentStageReview.withSession(review, () -> coordinator.analyze(request)))
            .hasMessageContaining("PRIMARY_CODING_ANALYSIS_FAILED");
        assertThat(base.metadata()).doesNotContainKey("modelNativeReportDraft");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="CODING_REPORT_CITATION_REPLAY",matches=".+")
    void publishesTheUnmodifiedArchivedReportWithItsLiveVerifiedCitationReceipt() throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var fixture=json.readTree(java.nio.file.Path.of(System.getenv("CODING_REPORT_CITATION_REPLAY")).toFile());
        var row=json.convertValue(fixture.path("reportRow"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var datasetReferences=json.convertValue(fixture.path("authorizedDatasetReferences"),new com.fasterxml.jackson.core.type.TypeReference<List<String>>(){});
        var verified=json.convertValue(fixture.path("verifiedKnowledgeReferences"),new com.fasterxml.jackson.core.type.TypeReference<List<String>>(){});
        var authorized=new java.util.ArrayList<>(datasetReferences);authorized.addAll(verified);
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(datasetReferences.stream()
            .map(ref->new AnalysisEvidenceCoordinator.Dataset(ref,Map.of(),List.of(Map.<String,Object>of("value",1)))).toList(),List.of()));
        var coding=mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
            Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
            sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(row)));
            return Map.of("resultAvailable",true,"datasetReference","result","authorizedDatasetReferences",datasetReferences,
                "authorizedEvidenceReferences",authorized);
        });
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        var base=request(new LinkedHashMap<>());
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",base.result(),Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol()));
        assertThat(base.metadata()).containsEntry("modelNativeReportDraft",row.get("reportMarkdown").toString().trim())
            .containsEntry("codingOwnedReportEvidenceReferences",row.get("evidenceReferences"));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"verified","unknown","empty-authority","missing","malformed"})
    void deliversReportAndPromotesOnlyRuntimeVerifiedReferences(String mode) {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",1)))),List.of()));
        String document="runtime-evidence:knowledge:"+"a".repeat(64);
        var coding=mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
            Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
            var cited = switch (mode) {
                case "unknown" -> List.of("source", document, "unverified");
                case "missing" -> List.of();
                case "malformed" -> List.of("source", Map.of("reference", document));
                default -> List.of("source", document);
            };
            sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(Map.of(
                "reportMarkdown","# Report\nSupported by the dataset and scoped document.","evidenceReferences",cited,"limitations",List.of()))));
            return Map.of("resultAvailable",true,"datasetReference","result","authorizedDatasetReferences",List.of("source"),
                "authorizedEvidenceReferences","empty-authority".equals(mode)?List.of():List.of("source",document),
                "runtimeSnapshotCitations",List.of(Map.of("datasetReference","source"),Map.of("datasetReference","unverified")));
        });
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        var base=request(new LinkedHashMap<>());
        var request=new AnalysisCoverageCoordinator.Request(null,"Analyze",base.result(),Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol());
        var coverage = coordinator.analyze(request);
        var expectedReferences = switch (mode) {
            case "missing", "empty-authority" -> List.of();
            case "malformed" -> List.of("source");
            default -> List.of("source", document);
        };
        assertThat(base.metadata()).containsEntry("modelNativeReportDraft", "# Report\nSupported by the dataset and scoped document.")
            .containsEntry("codingOwnedReportEvidenceReferences", expectedReferences)
            .containsEntry("runtimeSnapshotCitations", expectedReferences.isEmpty() ? List.of()
                : List.of(Map.of("datasetReference", "source")));
        assertThat(coverage.summaryResults()).singleElement().satisfies(summary ->
            assertThat(summary.evidence()).containsEntry("datasetReferences", expectedReferences));
        if (!"verified".equals(mode)) {
            assertThat(coverage.evidenceTraceComplete()).isFalse();
            assertThat(base.metadata()).containsEntry("codingOwnedReportLimitations",
                List.of("报告引用未能全部核对，相关结论未经独立验证。"));
        }
    }
    @Test void deliversDistinctDuplicateReferencesToCodingWithoutOverwritingEitherSource() {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",1))),
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",2)))),List.of()));
        var coding=mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
            Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
            assertThat(sources).containsOnlyKeys("source","source#occurrence-2");
            assertThat(sources.values()).flatExtracting(AnalysisEvidenceCoordinator.Dataset::records)
                .containsExactly(Map.of("value",1),Map.of("value",2));
            sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(Map.of(
                "reportMarkdown","# Report\nBoth source occurrences were delivered.",
                "evidenceReferences",List.of("source","source#occurrence-2"),"limitations",List.of()))));
            return Map.of("resultAvailable",true,"datasetReference","result");
        });
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        var base=request(new LinkedHashMap<>());
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",base.result(),Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol()));
        org.mockito.Mockito.verify(coding,org.mockito.Mockito.times(1)).executePrimaryAnalysis(any(),any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"visual","off"})
    void forwardsArchivedVisualReceiptForEnabledPreferenceWithoutRequiringDataAnalysisClassification(String mode) {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",1)))),List.of()));
        var coding=mock(AnalysisCodingPort.class);
        var report=Map.of("schemaVersion","python_visual_report.v1","status","PARTIAL","artifactValidationStatus","PASSED");
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
            Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
            sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(Map.of(
                "reportMarkdown","# Market report\nSupported partial findings.","analysisStatus","PARTIAL",
                "evidenceReferences",List.of("source"),"limitations",List.of("Target security unavailable")))));
            return Map.of("resultAvailable",true,"datasetReference","result","visualReport",report);
        });
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        var metadata=new LinkedHashMap<String,Object>();metadata.put("visualReport",Map.of("stale",true));
        var base=request(metadata);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(mock(dev.langchain4j.model.chat.ChatModel.class),
            "Market analysis",base.result(),Map.of("workflowFamily","DOCUMENT","reportMode",mode),metadata,
            ()->false,()->{},base.isolationScope(),base.summaryProtocol()));
        if("visual".equals(mode))assertThat(metadata.get("visualReport")).isEqualTo(report);
        else assertThat(metadata).doesNotContainKey("visualReport");
        assertThat(metadata).containsEntry("codingOwnedAnalysisStatus","PARTIAL");
    }

    @Test void unresolvedPythonIsReportedAsReconciliationWithoutReplacementDispatch() {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",1)))),List.of()));
        var coding=mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenReturn(Map.of("taskId","existing-coding",
            "status","RUNNING","reconciliationRequired",true,"resultAvailable",false));
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        var base=request(new LinkedHashMap<>());
        assertThatThrownBy(()->coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",base.result(),
            Map.of("taskType","DATA_ANALYSIS"),base.metadata(),base.cancellationCheck(),base.cancellationGuard(),
            base.isolationScope(),base.summaryProtocol())))
            .hasMessageContaining("CODING_RECONCILIATION_REQUIRED").hasMessageContaining("existing-coding")
            .hasMessageNotContaining("PRIMARY_CODING_ANALYSIS_FAILED");
        org.mockito.Mockito.verify(coding,org.mockito.Mockito.times(1)).executePrimaryAnalysis(any(),any(),any());
    }
    @Test void noAcquisitionAnswerIsPreservedWithoutStartingPython() {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(),List.of()));
        var base=request(new LinkedHashMap<>());var coding=mock(AnalysisCodingPort.class);
        String answer="No authorized capability matches; please provide an appropriate data source.";
        var step=new InterpretationPlanRuntime.StepExecution(1,"final_answer","final_answer",true,Map.of("answer",answer),null,null,answer,1);
        var result=new InterpretationPlanRuntime.ExecutionResult("completed",true,false,null,answer,List.of(step),Map.of(),1);
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",result,Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol()));
        assertThat(base.metadata()).containsEntry("modelNativeReportDraft",answer)
            .containsEntry("analysisNoAcquisitionAnswer",true).containsEntry("analysisExecutionPolicy","NOT_REQUESTED")
            .containsEntry("primaryCodingDispatchCount",0).containsEntry("businessDataAvailable",false);
        assertThat(base.metadata()).doesNotContainKey("codingOwnedAnalysisStatus");
        org.mockito.Mockito.verify(coding).canExploreAuthorizedResources(any());
        org.mockito.Mockito.verify(coding,org.mockito.Mockito.never()).executePrimaryAnalysis(any(),any(),any());
    }
    @Test void unavailableSupplyWithoutExplorationToolsStopsBeforeNativeAnalysis() {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(),List.of()));
        var base=request(new LinkedHashMap<>());var coding=mock(AnalysisCodingPort.class);
        var result=new InterpretationPlanRuntime.ExecutionResult("failed",false,false,"MODEL_SELECTION_UNAVAILABLE",null,
            List.of(new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","query",false,null,
                "MODEL_SELECTION_UNAVAILABLE",null,null,1,Map.of("candidateSelectionErrorCode","MODEL_UNAVAILABLE",
                    "mcpDiscoverySucceeded",true))),Map.of(),1);
        var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",result,Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol()));
        assertThat(base.metadata()).containsKey("dataSupplyStatus").containsEntry("businessDataAvailable",false);
        org.mockito.Mockito.verify(coding).canExploreAuthorizedResources(any());
        assertThat(base.metadata()).containsEntry("analysisDataAcquisitionBlocked",true)
            .containsEntry("primaryCodingDispatchCount",0);
        org.mockito.Mockito.verify(coding,org.mockito.Mockito.never()).executePrimaryAnalysis(any(),any(),any());
    }
    @Test void emptyInitialSupplyRetainsAuthorizedExplorationAndNeverPretendsStatusIsBusinessData() {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(),List.of()));
        var coding=mock(AnalysisCodingPort.class);when(coding.canExploreAuthorizedResources(any())).thenReturn(true);
        when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
            Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
            assertThat(sources).hasSize(1);var status=sources.values().iterator().next();
            assertThat(status.analysisContext()).containsEntry("recordType","DATA_SUPPLY_STATUS");
            assertThat(status.records().get(0)).containsEntry("businessDataAvailable",false);
            sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(Map.of(
                "reportMarkdown","# Scoped report\nInitial query returned no business observations; authorized exploration remains available.",
                "analysisStatus","INPUT_REQUIRED","evidenceReferences",List.of(status.reference()),"limitations",List.of("No verified observations in the initial slice")))));
            return Map.of("resultAvailable",true,"datasetReference","result");
        });
        var base=request(new LinkedHashMap<>());var coordinator=coordinator(evidence);coordinator.setCodingPort(coding);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(null,"Analyze",base.result(),Map.of("taskType","DATA_ANALYSIS"),
            base.metadata(),base.cancellationCheck(),base.cancellationGuard(),base.isolationScope(),base.summaryProtocol()));
        assertThat(base.metadata()).containsEntry("initialBusinessDataAvailable",false).containsEntry("resourceExplorationAfterEmptySupply",true)
            .containsEntry("primaryCodingDispatchCount",1).containsEntry("codingOwnedAnalysisStatus","INPUT_REQUIRED");
        org.mockito.Mockito.verify(coding,org.mockito.Mockito.times(1)).executePrimaryAnalysis(any(),any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"OPTIONAL,true,false,true", "REQUIRED,true,false,false", "OPTIONAL,false,false,false", "REQUIRED,false,false,false",
        "REQUIRED,true,true,true", "OPTIONAL,true,true,true"})
    void businessSourceDependencyControlsFileAnalysis(String dependency, boolean success, boolean hasData, boolean continues) {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        var businessRows=hasData?List.<Map<String,Object>>of(Map.of("id",1)):List.<Map<String,Object>>of();
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(hasData?
            List.of(new AnalysisEvidenceCoordinator.Dataset("mcp-data",Map.of(),businessRows)):List.of(),List.of()));
        var coordinator=coordinator(evidence);var coding=mock(AnalysisCodingPort.class);coordinator.setCodingPort(coding);
        var file=new com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileInput("one.xlsx","user-asset:"+"a".repeat(64)+":"+"b".repeat(64),"application/xlsx",42,"b".repeat(64));
        var plan=new com.chatchat.common.runtime.capability.ProblemAnalysisPlan(com.chatchat.common.runtime.capability.ProblemAnalysisPlan.Status.READY,
            "analyze", "files", "data", "file evidence", List.of(new com.chatchat.common.runtime.capability.ProblemAnalysisPlan.Task("analyze",
                com.chatchat.common.runtime.capability.ProblemAnalysisPlan.Intent.DATA_ANALYSIS,List.of("original"),"report")),"",
            new com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileAnalysis(List.of(file),
                com.chatchat.common.runtime.capability.ProblemAnalysisPlan.ToolDataDependency.valueOf(dependency)));
        var step=new InterpretationPlanRuntime.StepExecution(1,"tool_call","opaque",success,Map.of("rows",businessRows),
            success?null:"read failed",null,null,1);
        var result=new InterpretationPlanRuntime.ExecutionResult(success?"completed":"failed",success,false,null,null,List.of(step),Map.of(),1);
        var metadata=new LinkedHashMap<String,Object>();var base=request(metadata);
        var request=new AnalysisCoverageCoordinator.Request(null,"compare originals",result,Map.of("taskType","DATA_ANALYSIS","problemAnalysisPlan",plan),
            metadata,()->false,()->{},base.isolationScope(),base.summaryProtocol());
            when(coding.prepareFileSources(any())).thenReturn(Map.of(file.reference(),new AnalysisEvidenceCoordinator.Dataset(file.reference(),Map.of(),List.of(Map.of("fileName","one.xlsx")))));
            when(coding.executePrimaryAnalysis(any(),any(),any())).thenAnswer(call->{
                Map<String,AnalysisEvidenceCoordinator.Dataset> sources=call.getArgument(1);
                assertThat(sources).containsKey(file.reference());
                if (hasData) assertThat(sources).containsKey("mcp-data");
                sources.put("result",new AnalysisEvidenceCoordinator.Dataset("result",Map.of(),List.of(Map.of("reportMarkdown","computed quality report",
                    "evidenceReferences",List.of(file.reference()),"limitations",List.of("Optional MCP returned no rows")))));
                return Map.of("resultAvailable",true,"datasetReference","result");
            });
            coordinator.analyze(request);
            assertThat(metadata).containsEntry("optionalToolDataEmpty",!hasData&&success&&"OPTIONAL".equals(dependency)).containsEntry("modelNativeReportDraft","computed quality report");
            org.mockito.Mockito.verify(coding,org.mockito.Mockito.times(1)).executePrimaryAnalysis(any(),any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings={"DATA_ANALYSIS","DOCUMENT","DIRECT_ANSWER","ASSET_GUIDANCE","ACTION"})
    void dataAnalysisDelegatesTheWholeAnalysisToCodingWithoutCallingTheJavaModel(String family) {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var datasets = List.of(
            new AnalysisEvidenceCoordinator.Dataset("source-1", Map.of(), List.of(Map.of("key", "A", "value", 1))),
            new AnalysisEvidenceCoordinator.Dataset("source-2", Map.of(), List.of(Map.of("key", "A", "value", 2))));
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(datasets, List.of()));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var coding = new AnalysisCodingPort() {
            public Map<String,String> capabilities() { return Map.of(); }
            public Map<String,Object> execute(AnalysisCoverageCoordinator.Request context, Map<String,Object> request,
                    Map<String,AnalysisEvidenceCoordinator.Dataset> sources) { throw new AssertionError("legacy coding loop used"); }
            public Map<String,Object> executePrimaryAnalysis(AnalysisCoverageCoordinator.Request context,
                    Map<String,AnalysisEvidenceCoordinator.Dataset> sources,
                    java.util.function.Consumer<Map<String,Object>> observer) {
                calls.incrementAndGet();
                sources.put("coding-result", new AnalysisEvidenceCoordinator.Dataset("coding-result", Map.of(), List.of(Map.of(
                    "reportMarkdown", "# Result\nComputed by Coding.",
                    "analysisStatus", "PARTIAL",
                    "evidenceReferences", List.of("source-1", "source-2"),
                    "limitations", List.of("None declared")))));
                return Map.of("status", "COMPLETED", "resultAvailable", true,
                    "datasetReference", "coding-result", "authorizedDatasetReferences", List.of("source-1", "source-2"),
                    "evidenceRefs", List.of("runtime-evidence:receipt"));
            }
        };
        var coordinator = coordinator(evidence);
        coordinator.setCodingPort(coding);
        var model = mock(dev.langchain4j.model.chat.ChatModel.class);
        var metadata = new LinkedHashMap<String,Object>();
        var base = request(metadata);

        var attributes = new LinkedHashMap<String, Object>();
        if (family != null) attributes.put("workflowFamily", family);
        attributes.put("modelAnalysisProtocol", "model_native_analysis.v2");
        var coverage = coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Question", base.result(),
            attributes, metadata,
            () -> false, () -> {}, base.isolationScope(), base.summaryProtocol()));

        assertThat(calls).hasValue(1);
        assertThat(metadata).containsEntry("datasetAnalysisMode", "CODING_OWNED_DATA_ANALYSIS")
            .containsEntry("modelNativeReportDraft", "# Result\nComputed by Coding.")
            .containsEntry("codingOwnedAnalysisStatus", "PARTIAL")
            .containsEntry("javaDataExplorationSkipped", true)
            .doesNotContainKey("modelAnalysisProtocol");
        assertThat(coverage.returnedRecordCount()).isEqualTo(2);
        assertThat(coverage.iterations()).isEqualTo(1);
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"workflowFamily","taskType"})
    void modelClassifiedDataAnalysisRequiresPythonBeforeAnyRawDataPrompt(String classificationKey) {
        var evidence=mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(),any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("source",Map.of(),List.of(Map.of("value",1)))),List.of()));
        var model=mock(dev.langchain4j.model.chat.ChatModel.class);
        var metadata=new LinkedHashMap<String,Object>();var base=request(metadata);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->coordinator(evidence).analyze(
            new AnalysisCoverageCoordinator.Request(model,"Question",base.result(),Map.of(classificationKey,"DATA_ANALYSIS"),
                metadata,()->false,()->{},base.isolationScope(),base.summaryProtocol())))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("PYTHON_ANALYSIS_UNAVAILABLE");
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @Test void dataAnalysisDeliversReportWithOnlyOutOfScopeReferencesWithoutPublishingEvidence() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(
            new AnalysisEvidenceCoordinator.Dataset("authorized-source", Map.of(), List.of(Map.of("value", 1)))), List.of()));
        var coding = new AnalysisCodingPort() {
            public Map<String,String> capabilities() { return Map.of(); }
            public Map<String,Object> execute(AnalysisCoverageCoordinator.Request context, Map<String,Object> request,
                    Map<String,AnalysisEvidenceCoordinator.Dataset> sources) { throw new AssertionError("legacy coding loop used"); }
            public Map<String,Object> executePrimaryAnalysis(AnalysisCoverageCoordinator.Request context,
                    Map<String,AnalysisEvidenceCoordinator.Dataset> sources,
                    java.util.function.Consumer<Map<String,Object>> observer) {
                sources.put("coding-result", new AnalysisEvidenceCoordinator.Dataset("coding-result", Map.of(), List.of(Map.of(
                    "reportMarkdown", "Unsupported conclusion",
                    "evidenceReferences", List.of("unauthorized-source"),
                    "limitations", List.of()))));
                return Map.of("status", "COMPLETED", "resultAvailable", true,
                    "datasetReference", "coding-result", "authorizedDatasetReferences", List.of("authorized-source"));
            }
        };
        var coordinator = coordinator(evidence);
        coordinator.setCodingPort(coding);
        var metadata = new LinkedHashMap<String,Object>();
        var base = request(metadata);

        var coverage = coordinator.analyze(new AnalysisCoverageCoordinator.Request(null, "Question", base.result(),
            Map.of("workflowFamily", "DATA_ANALYSIS"), metadata, () -> false, () -> {},
            base.isolationScope(), base.summaryProtocol()));
        assertThat(coverage.evidenceTraceComplete()).isFalse();
        assertThat(metadata).containsEntry("modelNativeReportDraft", "Unsupported conclusion")
            .containsEntry("codingOwnedReportEvidenceReferences", List.of());
    }
    @Test void legacyModeCannotBypassNativeCodingWhenThereAreNoInitialDatasets() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(), List.of()));
        var model = mock(dev.langchain4j.model.chat.ChatModel.class);
        var coordinator = coordinator(evidence); var metadata = new LinkedHashMap<String,Object>();
        var base = request(metadata);
        assertThatThrownBy(() -> coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Question",
            base.result(), Map.of("modelAnalysisProtocol", "model_native_analysis.v2"), metadata, () -> false,
            () -> {}, base.isolationScope(), base.summaryProtocol())))
            .hasMessage("EVIDENCE_ANALYSIS_REQUIRED");
        assertThat(metadata).doesNotContainKeys("publicationState", "modelAnalysisOutput", "modelDecision");
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @Test void legacyAnalysisWithNoDataHandsOffOnlyTheSupplyStatusToNativeCoding() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(), List.of()));
        var coding = mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            Map<String, AnalysisEvidenceCoordinator.Dataset> sources = call.getArgument(1);
            assertThat(sources.values()).singleElement().satisfies(source ->
                assertThat(source.analysisContext()).containsEntry("recordType", "DATA_SUPPLY_STATUS"));
            return Map.of("status", "PARTIAL", "archivedExecutionOutput", "No authorized data was available.");
        });
        var model = mock(dev.langchain4j.model.chat.ChatModel.class);
        var coordinator = coordinator(evidence);
        coordinator.setCodingPort(coding);
        var metadata = new LinkedHashMap<String, Object>();
        var base = request(metadata);
        var result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1L);

        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Question", result,
            Map.of("modelAnalysisProtocol", "model_native_analysis.v2"), metadata, () -> false,
            () -> {}, base.isolationScope(), base.summaryProtocol()));

        assertThat(metadata).containsEntry("businessDataAvailable", false)
            .containsEntry("archivedExecutionOutput", "No authorized data was available.");
        org.mockito.Mockito.verify(coding).executePrimaryAnalysis(any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(model);
    }

    @Test
    @SuppressWarnings("unchecked")
    void nativeCodingOwnsAnalysisWhileSourceFailuresRemainObservable() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        var datasets = java.util.stream.IntStream.range(0, 3).mapToObj(index ->
            new AnalysisEvidenceCoordinator.Dataset("source-" + index, Map.of(),
                List.of(Map.<String,Object>of("value", index, "sourceComplete", false)))).toList();
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(datasets,
            List.of(Map.of("datasetReference", "failed-source", "accountingStatus", "FAILED", "reason", "SOURCE_EXECUTION_FAILED"))));
        var insight = mock(DeterministicInsightEngine.class);
        var protocol = mock(DataAnalysisSummaryProtocol.class);
        var model = mock(dev.langchain4j.model.chat.ChatModel.class);
        var coding = mock(AnalysisCodingPort.class);
        when(coding.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            Map<String, AnalysisEvidenceCoordinator.Dataset> sources = call.getArgument(1);
            assertThat(sources).containsOnlyKeys("source-0", "source-1", "source-2");
            sources.put("result", new AnalysisEvidenceCoordinator.Dataset("result", Map.of(), List.of(Map.of(
                "reportMarkdown", "Model-selected final analysis.", "analysisStatus", "PARTIAL",
                "evidenceReferences", List.of("source-0"), "limitations", List.of("One source failed")))));
            return Map.of("resultAvailable", true, "datasetReference", "result");
        });
        var coordinator = coordinator(evidence);
        coordinator.setCodingPort(coding);
        var metadata = new LinkedHashMap<String,Object>();
        var execution = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null, List.of(), Map.of(), 1);
        var result = coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Question", execution,
            Map.of("taskType", "DATA_ANALYSIS"), metadata,
            () -> false, () -> {}, GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation"), protocol));
        assertThat(metadata).containsEntry("codingOwnedAnalysisActive", true)
            .containsEntry("modelNativeReportDraft", "Model-selected final analysis.")
            .containsEntry("codingOwnedAnalysisStatus", "PARTIAL");
        assertThat((List<?>) metadata.get("recordAnalysisExcludedDatasets")).hasSize(1);
        assertThat(result.sourceContentComplete()).isFalse();
        assertThat(result.evidenceTraceComplete()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(insight, protocol, model);
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsCompleteEmptyCoverageWithoutDispatchWhenNoEvidenceDatasetsExist() {
        AnalysisEvidenceCoordinator evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(
            new AnalysisEvidenceCoordinator.Projection(List.of(), List.of()));
        AnalysisCoverageCoordinator coordinator = new AnalysisCoverageCoordinator(
            mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            AnalysisEvidenceSpillStore.disabled(),
            new AnalysisCoverageCoordinator.Configuration(8));
        InterpretationPlanRuntime.ExecutionResult result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1);

        AnalysisCoverageCoordinator.CoverageBundle coverage = coordinator.analyze(
            new AnalysisCoverageCoordinator.Request(null, "question", result, Map.of(),
                new java.util.LinkedHashMap<>(), () -> false, () -> {},
                GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation"),
                mock(DataAnalysisSummaryProtocol.class)));

        assertThat(coverage.returnedRecordCount()).isZero();
        assertThat(coverage.coverageComplete()).isTrue();
        assertThat(coverage.evidenceTraceComplete()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptySourceIsPresentInCompletionAccounting() {
        Map<String, Object> exclusion = Map.of(
            "datasetReference", "empty-source",
            "accountingStatus", "EXCLUDED",
            "reason", "NO_PROJECTED_CONTENT");
        AnalysisEvidenceCoordinator evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(
            new AnalysisEvidenceCoordinator.Projection(List.of(), List.of(exclusion)));
        AnalysisCoverageCoordinator coordinator = coordinator(evidence);
        Map<String, Object> metadata = new LinkedHashMap<>();

        AnalysisCoverageCoordinator.CoverageBundle coverage = coordinator.analyze(
            request(metadata));

        assertThat(coverage.coverageComplete()).isTrue();
        assertThat((Map<String, Object>) metadata.get("datasetCompletionSnapshot"))
            .containsEntry("expectedDatasetCount", 1)
            .containsEntry("excludedDatasetCount", 1)
            .containsEntry("allRequiredDatasetsProcessed", true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedSourceBlocksTraceCompletenessAndIsPresentInAccounting() {
        Map<String, Object> failure = Map.of(
            "datasetReference", "failed-source",
            "accountingStatus", "FAILED",
            "reason", "SOURCE_EXECUTION_FAILED");
        AnalysisEvidenceCoordinator evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(
            new AnalysisEvidenceCoordinator.Projection(List.of(), List.of(failure)));
        AnalysisCoverageCoordinator coordinator = coordinator(evidence);
        Map<String, Object> metadata = new LinkedHashMap<>();

        AnalysisCoverageCoordinator.CoverageBundle coverage = coordinator.analyze(
            request(metadata));

        assertThat(coverage.evidenceTraceComplete()).isFalse();
        assertThat(metadata).containsEntry("recordAnalysisAllSourcesFailed", true);
        assertThat((Map<String, Object>) metadata.get("datasetCompletionSnapshot"))
            .containsEntry("expectedDatasetCount", 1)
            .containsEntry("failedDatasetCount", 1)
            .containsEntry("allRequiredDatasetsProcessed", true);
    }

    private AnalysisCoverageCoordinator coordinator(AnalysisEvidenceCoordinator evidence) {
        return new AnalysisCoverageCoordinator(
            mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            AnalysisEvidenceSpillStore.disabled(),
            new AnalysisCoverageCoordinator.Configuration(8));
    }

    @Test
    void failureObservationDescribesExecutionFailureRatherThanContentFormat() {
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(),
            List.of(Map.of("datasetReference", "opaque", "accountingStatus", "FAILED",
                "reason", "SOURCE_EXECUTION_FAILED", "executionStatus", "FAILED", "error", "SSH timeout"))));
        var adapter = mock(AgentRunResultAdapter.class);
        new AnalysisCoverageCoordinator(adapter, "agentRunId", evidence, AnalysisEvidenceSpillStore.disabled(),
            new AnalysisCoverageCoordinator.Configuration(8)).analyze(request(new LinkedHashMap<>()));
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(adapter).recordRuntimeObservation(any(), org.mockito.ArgumentMatchers.eq("agentRunId"),
            text.capture(), org.mockito.ArgumentMatchers.eq("analysis_summary_governance"), any());
        assertThat(text.getValue()).contains("SOURCE_EXECUTION_FAILED", "FAILED", "SSH timeout")
            .doesNotContain("结构化", "未返回");
    }

    private AnalysisCoverageCoordinator.Request request(Map<String, Object> metadata) {
        InterpretationPlanRuntime.ExecutionResult result = new InterpretationPlanRuntime.ExecutionResult(
            "completed", true, false, null, null, List.of(), Map.of(), 1);
        return new AnalysisCoverageCoordinator.Request(null, "question", result, Map.of(),
            metadata, () -> false, () -> {},
            GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation"),
            mock(DataAnalysisSummaryProtocol.class));
    }
}
