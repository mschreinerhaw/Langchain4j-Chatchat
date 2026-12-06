package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.AgentRunResultAdapter;
import com.chatchat.agents.orchestration.analysis.dataset.*;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.orchestration.analysis.report.VerifiedReportDataCatalog;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import dev.langchain4j.model.chat.ChatModel;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DataWorkspaceOperationsTest {
    private final GovernanceIsolationScope scope=GovernanceIsolationScope.runtime("tenant","user","run","request","conversation");
    private final Map<String,Dataset> sources=new LinkedHashMap<>();
    private final Store store=new Store();
    private final ChatModel model=mock(ChatModel.class);
    private final Map<String,Object> metadata=new LinkedHashMap<>();
    private DataWorkspaceOperations operations(){return new DataWorkspaceOperations(sources,store,scope,()->{},metadata);}
    private void records(int count){sources.put("source",new Dataset("source",Map.of(),IntStream.rangeClosed(1,count).mapToObj(i -> Map.<String,Object>of("amount",i,"text","Record "+i,"category",i%2==0?"even":"odd")).toList()));}
    private Map<String,Object> query(){return Map.of("operation","QUERY_DATASET","datasetReference","source","groupBy",List.of(),"aggregates",List.of(Map.of("function","COUNT","as","count"),Map.of("function","SUM","field","amount","as","sum"),Map.of("function","AVG","field","amount","as","average")));}
    private Map<String,Object> batch(){return Map.of("operation","BATCH_MODEL_INFERENCE","datasetReference","source","scope",Map.of("mode","all"),"batchSize",100,"concurrency",3,"instruction","Extract the supplied record's explicit text into a typed result.","fields",List.of("text"),"outputSchema",Map.of("type","object","properties",Map.of("label",Map.of("type","string")),"required",List.of("label"),"additionalProperties",false));}
    @Test void computesAllTenThousandRecordsAndKeepsResultHandleOutsideModelContext(){
        records(10_000);var receipt=operations().execute(query());
        assertThat(receipt).containsEntry("scannedRecords",10_000L).containsEntry("matchedRecords",10_000L).containsEntry("truncated",false);
        var result=sources.get(receipt.get("datasetReference")).handle().readPage(0,1).rows().get(0);
        assertThat(((Number)result.get("count")).longValue()).isEqualTo(10_000);
        assertThat(new BigDecimal(result.get("sum").toString())).isEqualByComparingTo("50005000");
        assertThat(new BigDecimal(result.get("average").toString())).isEqualByComparingTo("5000.5");
        verifyNoInteractions(model);
        var incompatible=new LinkedHashMap<>(query());incompatible.put("filters",List.of(Map.of("field","amount","operator","GT","value","2")));
        assertThatThrownBy(()->operations().execute(incompatible)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("compatible");
        assertThat(sources.get("source").recordCount()).isEqualTo(10_000);
    }
    @Test void onlyModelSelectedPredicatesExcludeRows(){
        records(10_000);var request=new LinkedHashMap<>(query());request.put("groupBy",List.of("category"));request.put("filters",List.of(Map.of("field","amount","operator","GT","value",9990)));
        var receipt=operations().execute(request);
        assertThat(receipt).containsEntry("scannedRecords",10_000L).containsEntry("matchedRecords",10L);
        assertThat(sources.get(receipt.get("datasetReference")).recordCount()).isEqualTo(2);
    }
    @Test void failedRowsRemainInTheDerivedDatasetAndOnlyExplicitFiltersExcludeThem() {
        records(10_000);
        var original = sources.get("source");
        var resultRows = IntStream.rangeClosed(1, 10_000).mapToObj(id -> Map.<String, Object>of(
            "status", id <= 37 ? "FAILED" : "COMPLETED", "sourceRef", "source.records[" + id + "]")).toList();
        sources.put("derived", new Dataset("derived", Map.of(), resultRows));

        var receipt = operations().execute(Map.of("operation", "QUERY_DATASET", "datasetReference", "derived",
            "groupBy", List.of("status"), "aggregates", List.of(Map.of("function", "COUNT", "as", "count"))));
        var rows = sources.get(receipt.get("datasetReference")).handle().readPage(0, 10).rows();
        assertThat(receipt).containsEntry("scannedRecords", 10_000L).containsEntry("matchedRecords", 10_000L);
        assertThat(rows).anySatisfy(row -> {
            assertThat(row).containsEntry("status", "FAILED");
            assertThat(((Number) row.get("count")).longValue()).isEqualTo(37);
        });
        assertThat(rows).anySatisfy(row -> {
            assertThat(row).containsEntry("status", "COMPLETED");
            assertThat(((Number) row.get("count")).longValue()).isEqualTo(9963);
        });
        var filtered = operations().execute(Map.of("operation", "QUERY_DATASET", "datasetReference", "derived",
            "filters", List.of(Map.of("field", "status", "operator", "EQ", "value", "COMPLETED")),
            "aggregates", List.of(Map.of("function", "COUNT", "as", "count"))));
        assertThat(filtered).containsEntry("scannedRecords", 10_000L).containsEntry("matchedRecords", 9963L);
        assertThat(sources.get("derived").recordCount()).isEqualTo(10_000);
        assertThat(sources.get("source")).isSameAs(original);
        verifyNoInteractions(model);
    }

    @Test void schemaScopeAndFieldValidationRejectUnsupportedRequestsBeforeInference() {
        records(5);
        var unknown = new LinkedHashMap<>(query());
        unknown.put("datasetReference", "another-run");
        assertThatThrownBy(() -> operations().execute(unknown)).isInstanceOf(IllegalArgumentException.class);
        var invalid = new LinkedHashMap<>(query());
        invalid.put("groupBy", List.of("missing-field"));
        assertThatThrownBy(() -> operations().execute(invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> operations().execute(batch())).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unregistered workspace operation");
        verifyNoInteractions(model);
    }

    @Test void anUnsupportedSemanticRequestLeavesTheSubmittedRecordsIntact() {
        records(2);
        var source = sources.get("source");
        assertThatThrownBy(() -> operations().execute(batch())).isInstanceOf(IllegalArgumentException.class);
        var retry = new LinkedHashMap<>(batch());
        retry.put("retryFailed", true);
        assertThatThrownBy(() -> operations().execute(retry)).isInstanceOf(IllegalArgumentException.class);
        assertThat(sources).containsOnlyKeys("source").containsEntry("source", source);
        assertThat(source.recordCount()).isEqualTo(2);
        verifyNoInteractions(model);
    }
    @Test void catalogHasContinuationAndOriginalHandlesRemainDiscoverable(){
        for(int i=0;i<25;i++)sources.put("source"+i,new Dataset("source"+i,Map.of(),List.of(Map.of("value",i))));
        var receipt=operations().execute(Map.of("operation","CATALOG","offset",20,"limit",10));
        assertThat(receipt).containsEntry("totalDatasets",25).containsEntry("nextOffset",25).containsEntry("hasMore",false);
        assertThat((List<?>)receipt.get("datasets")).hasSize(5);
    }
    @Test void cancellationDoesNotBecomeSuccessfulSemanticCoverage() {
        records(10_000);
        var operation = new DataWorkspaceOperations(sources, store, scope,
            () -> { throw new java.util.concurrent.CancellationException(); }, metadata);
        assertThatThrownBy(() -> operation.execute(query())).isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(sources).containsOnlyKeys("source");
        verifyNoInteractions(model);
    }

    @Test void aDifferentRunCannotQueryAnEarlierRunsDerivedResult() {
        records(2);
        var receipt = operations().execute(query());
        var other = GovernanceIsolationScope.runtime("other-tenant", "user", "other-run", "request", "conversation");
        var isolated = new DataWorkspaceOperations(new LinkedHashMap<>(), store, other, () -> {}, new LinkedHashMap<>());
        var request = new LinkedHashMap<>(query());
        request.put("datasetReference", receipt.get("datasetReference"));
        assertThatThrownBy(() -> isolated.execute(request)).isInstanceOf(IllegalArgumentException.class);
        var disabled = new DataWorkspaceOperations(sources, AnalysisEvidenceSpillStore.disabled(), scope, () -> {}, metadata);
        assertThat(disabled.capabilities()).doesNotContainKey("BATCH_MODEL_INFERENCE");
        verifyNoInteractions(model);
    }
    @Test void nativeCodingReceivesFullSnapshotAndDerivedResultEntersTheReportCatalog() {
        records(10_000);
        var source = sources.get("source");
        var evidence = mock(AnalysisEvidenceCoordinator.class);
        when(evidence.project(any(), any())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(source), List.of()));
        var port = mock(AnalysisCodingPort.class);
        when(port.executePrimaryAnalysis(any(), any(), any())).thenAnswer(call -> {
            AnalysisCoverageCoordinator.Request request = call.getArgument(0);
            assertThat(request.query()).isEqualTo("Compute the total");
            assertThat(request.isolationScope()).isEqualTo(scope);
            Map<String, Dataset> handedOff = call.getArgument(1);
            assertThat(handedOff).containsOnlyKeys("source");
            var delivered = handedOff.get("source");
            assertThat(delivered.handle().contentSha256()).isEqualTo(source.handle().contentSha256());
            assertThat(delivered.recordCount()).isEqualTo(10_000);
            var receipt = operations().execute(query());
            var aggregate = sources.get(receipt.get("datasetReference")).handle().readPage(0, 1).rows().get(0);
            var row = new LinkedHashMap<String, Object>(aggregate);
            row.put("reportMarkdown", "The computed total is 50,005,000 across 10,000 records.");
            row.put("analysisStatus", "COMPLETE");
            row.put("evidenceReferences", List.of("source"));
            row.put("limitations", List.of());
            handedOff.put("coding-result", new Dataset("coding-result", Map.of(), List.of(row)));
            return Map.of("resultAvailable", true, "datasetReference", "coding-result");
        });
        var coordinator = new AnalysisCoverageCoordinator(mock(AgentRunResultAdapter.class), "agentRunId", evidence,
            AnalysisEvidenceSpillStore.disabled(), new AnalysisCoverageCoordinator.Configuration(8));
        coordinator.setCodingPort(port);
        var execution = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null, null,
            List.of(), Map.of(), 1);
        coordinator.analyze(new AnalysisCoverageCoordinator.Request(model, "Compute the total", execution,
            Map.of("taskType", "DATA_ANALYSIS"), metadata, () -> false, () -> {}, scope, null));
        var catalog = VerifiedReportDataCatalog.fromRuntime(metadata);
        assertThat(catalog.datasetReferences()).containsExactly("coding-result");
        assertThat(catalog.dataset("coding-result").rows()).singleElement()
            .satisfies(row -> {
                assertThat(new BigDecimal(row.get("sum").toString())).isEqualByComparingTo("50005000");
                assertThat(new BigDecimal(row.get("average").toString())).isEqualByComparingTo("5000.5");
            });
        assertThat(metadata).containsEntry("modelNativeReportDraft", "The computed total is 50,005,000 across 10,000 records.")
            .doesNotContainKeys("analysisDriverPipelineContext", "analysisAcceptedWorkerCount");
        verifyNoInteractions(model);
    }
    static final class Store implements AnalysisEvidenceSpillStore {
        private final Map<String,String> checkpoints=new ConcurrentHashMap<>();private final Map<String,byte[]> pages=new ConcurrentHashMap<>();
        public boolean isEnabled(){return true;}
        public SpillReference spill(GovernanceIsolationScope scope,String id,String hash,byte[] payload){String key=scope.partitionKey()+":"+id+":"+hash;pages.put(key,payload);return new SpillReference("","",key,id,hash,payload.length,0);}
        public byte[] read(GovernanceIsolationScope scope,SpillReference ref){if(!ref.storageKey().startsWith(scope.partitionKey()+":"))throw new IllegalArgumentException("scope");return pages.get(ref.storageKey());}
        public Optional<String> readCheckpoint(GovernanceIsolationScope scope,String key,String hash){return Optional.ofNullable(checkpoints.get(scope.partitionKey()+":"+key+":"+hash));}
        public void checkpoint(GovernanceIsolationScope scope,String key,String hash,String value){checkpoints.put(scope.partitionKey()+":"+key+":"+hash,value);}
    }
}
