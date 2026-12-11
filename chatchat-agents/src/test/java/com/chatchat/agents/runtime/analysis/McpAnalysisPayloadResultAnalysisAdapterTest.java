package com.chatchat.agents.runtime.analysis;

import com.chatchat.agents.runtime.protocol.RuntimeResultAnalysisAdapter.AnalysisRequest;
import com.chatchat.common.mcp.runtime.McpAnalysisPayload;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class McpAnalysisPayloadResultAnalysisAdapterTest {
    @Test void preservesTypedImagesAlongsideGovernedRows() {
        var image = Map.<String,Object>of("type", "image", "mimeType", "image/png", "data", "aW1hZ2U=");
        var row = Map.<String,Object>of("id", 5);
        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("mcp",
            Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION, "status", "SUCCESS",
                "resultKind", "RAW_RECORDS", "data", Map.of("records", List.of(row), "content", List.of(image))), 1000));
        assertThat(result.datasets()).flatExtracting(dataset -> dataset.records())
            .containsExactlyInAnyOrder(row, image);
    }
    @Test void httpJsonTextKeepsLargeIntegersAndDecimalPrecision() {
        String body = "{\"records\":[{\"id\":9007199254740993,\"amount\":0.1234567890123456789}]}";
        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("http",
            Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION, "status", "SUCCESS",
                "resultKind", "RAW_RECORDS", "data", Map.of("body", body)), 1000));
        assertThat(result.datasets()).singleElement().satisfies(dataset ->
            assertThat(dataset.records()).containsExactly(Map.of("id", 9007199254740993L,
                "amount", new java.math.BigDecimal("0.1234567890123456789"))));
    }

    @Test void httpBodyRetainsMixedCollectionsAlongsideOrdinaryRows() {
        var items = java.util.Arrays.asList(Map.of("id", 1), "tail", null, List.of(2, 3));
        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("http",
            Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION, "status", "SUCCESS",
                "resultKind", "RAW_RECORDS", "data", Map.of("body",
                    Map.of("records", List.of(Map.of("amount", 7)), "mixed", items))), 1000));
        assertThat(result.datasets()).hasSize(2);
        assertThat(result.datasets()).filteredOn(dataset -> "$.data.body.mixed".equals(
            dataset.analysisContext().get("canonicalPath"))).singleElement().satisfies(dataset ->
                assertThat(dataset.records()).extracting(row -> row.get("value")).containsExactlyElementsOf(items));
    }

    @Test void successfulSchemaBearingEmptyApiRowsRemainAZeroRowDatasetWithoutRawRecovery() {
        var context=Map.<String,Object>of("schema",Map.of("definition",Map.of("type","object",
            "properties",Map.of("amount",Map.of("type","number")))));
        var payload=new java.util.LinkedHashMap<String,Object>(Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,
            "status","SUCCESS","resultKind","RAW_RECORDS","completeness",Map.of("complete",true),
            "data",Map.of("analysisContext",context,"data",Map.of("body",Map.of("records",List.of(),"upstreamStatus","no rows"))),
            "rawData",Map.of("rows",List.of(Map.of("stale",1)))));
        var adapter=new McpAnalysisPayloadResultAnalysisAdapter();
        var result=adapter.adapt(new AnalysisRequest("empty-api",payload,1000));
        assertThat(result.evidenceRole()).isEqualTo("EMPTY");
        assertThat(result.datasets()).singleElement().satisfies(dataset->{
            assertThat(dataset.records()).isEmpty();
            assertThat(dataset.analysisContext()).containsEntry("sourceVerifiedEmpty",true).containsEntry("schema",context.get("schema"));
        });
        payload.put("completeness",Map.of("complete",false));
        assertThat(adapter.adapt(new AnalysisRequest("incomplete",payload,1000)).datasets()).isEmpty();
    }
    @Test void undeclaredCommandProtocolProjectsOnlyGovernedStreamsAndNeverExecutionNodes() {
        var governed=Map.of("dataSchema","ssh_steps.v1","data",Map.of("stdout","observed-output\n",
            "stderr","observed-warning\n"),"executionGraph",Map.of("nodes",List.of(
                Map.of("id","private-step-id","type","EXECUTION_STEP","durationMs",12))));
        var result=new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,"resultKind","UNDECLARED",
                "data",governed,"rawData",Map.of("dataSchema","ssh_steps.v1","data",Map.of("stdout","stale-mirror")),
                "provenance",Map.of("sourceRef","authorized-source")),1000));
        assertThat(result.evidenceRole()).isEqualTo("COMMAND_EXECUTION_STREAMS");
        assertThat(result.datasets()).extracting(d -> d.datasetReference()).containsExactly("opaque#stdout","opaque#stderr");
        assertThat(result.datasets()).allSatisfy(d -> {
            assertThat(d.analysisContext()).containsEntry("contentType","text/plain")
                .containsEntry("resultRouting","PROTOCOL_SCHEMA_COMPATIBILITY")
                .containsEntry("resultKind","UNDECLARED").containsEntry("provenance",Map.of("sourceRef","authorized-source"));
            assertThat(d.records().toString()).doesNotContain("private-step-id","durationMs","stale-mirror");
        });
        assertThat(result.datasets().get(0).records().get(0)).containsEntry("content","observed-output\n");
        assertThat(result.datasets().get(1).records().get(0)).containsEntry("content","observed-warning\n");
    }

    @Test void emptyGovernedCommandStreamsCannotBecomeMetadataRowsOrRawMirrorData() {
        var result=new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,"data",Map.of(
                "dataSchema","ssh_steps.v1","data",Map.of("stdout","","stderr",""),
                "executionGraph",Map.of("nodes",List.of(Map.of("id","step")))),
                "rawData",Map.of("rows",List.of(Map.of("stale",true)))),1000));
        assertThat(result.evidenceRole()).isEqualTo("COMMAND_EXECUTION_STREAMS");
        assertThat(result.datasets()).isEmpty();
    }

    @Test void commandProtocolProjectionPreservesStreamTruncation() {
        var result=new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,"data",Map.of(
                "dataSchema","ssh_steps.v1","data",Map.of("stdout","partial",
                    "outputLimits",Map.of("stdoutTruncated",true)))),1000));
        assertThat(result.datasets()).singleElement().satisfies(d ->
            assertThat(d.records()).allSatisfy(row -> assertThat(row).containsEntry("sourceComplete",false)));
    }

    @Test void explicitCalculationSemanticsAreNotReplacedByLegacyCommandCompatibility() {
        var result=new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,"resultKind","CALCULATION",
                "data",Map.of("dataSchema","ssh_steps.v1","data",Map.of("stdout","value"))),1000));
        assertThat(result.evidenceRole()).isEqualTo("MCP_DECLARED_CALCULATION");
        assertThat(result.datasets()).singleElement().satisfies(d -> assertThat(d.datasetReference()).isEqualTo("opaque"));
    }

    @Test void rawMirrorCannotAuthorizeCommandProjectionForUnknownGovernedProtocol() {
        var result=new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion",McpAnalysisPayload.SCHEMA_VERSION,"data",Map.of("opaqueField","observed-value"),
                "rawData",Map.of("dataSchema","ssh_steps.v1","data",Map.of("stdout","stale-stream"))),1000));
        assertThat(result.datasets()).singleElement().satisfies(d -> {
            assertThat(d.datasetReference()).doesNotEndWith("#stdout");
            assertThat(d.records().toString()).doesNotContain("stale-stream");
        });
    }

    @Test
    void preservesTextBodyAndItsCanonicalPathWithoutUsingRawMirror() {
        String text = "观测值\n".repeat(700);
        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
            Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
                "completeness", Map.of("complete", false),
                "data", Map.of("body", text), "rawData", Map.of("body", "incorrect mirror")), 1000));
        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.analysisContext()).containsEntry("canonicalPath", "$.data.body")
                .containsEntry("contentType", "text/plain")
                .containsEntry("recordMeaning", "CONTENT_CHUNK_NOT_BUSINESS_ROW")
                .containsEntry("completeness", Map.of("complete", false));
            assertThat(dataset.records().stream().map(row -> (String) row.get("content"))
                .collect(java.util.stream.Collectors.joining())).isEqualTo(text);
            assertThat(dataset.records()).allSatisfy(row -> assertThat(row.get("sourceComplete")).isEqualTo(false));
        });
    }

    @Test
    void emptyCanonicalBodyDoesNotResurrectRawMirror() {
        for (Object body : List.of("", "   ", List.of())) {
            var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(new AnalysisRequest("opaque",
                Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
                    "data", Map.of("body", body), "rawData", Map.of("rows", List.of(Map.of("stale", 1)))), 1000));
            assertThat(result.datasets()).isEmpty();
        }
    }

    @Test
    void undeclaredDocumentEvidenceProjectsChunksInsteadOfTransportJson() {
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "resultKind", "UNDECLARED",
            "data", Map.of("data", Map.of(
                "contractVersion", "document_evidence_v1",
                "results", List.of(Map.of("fileId", "doc-live", "content", "安装 LiveData 第一步")),
                "documents", List.of(Map.of("docId", "doc-live", "title", "LiveData 安装")))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("document_search", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.datasetReference()).endsWith("#results");
            assertThat(dataset.records()).containsExactly(Map.of("fileId", "doc-live",
                "content", "安装 LiveData 第一步"));
            assertThat(dataset.analysisContext()).containsEntry("evidenceBodyPresent", true);
        });
    }

    @Test
    void titleOnlyEvidenceProjectsCandidatesWithoutInventingSourceChunks() {
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", Map.of("contractVersion", "document_evidence_v1",
                "results", List.of(),
                "documents", List.of(Map.of("docId", "doc-live", "title", "LiveData 安装"))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("document_search", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.datasetReference()).endsWith("#documents");
            assertThat(dataset.records()).containsExactly(Map.of("docId", "doc-live", "title", "LiveData 安装"));
            assertThat(dataset.analysisContext()).containsEntry("evidenceBodyPresent", false);
        });
    }

    @Test
    void declaredDocumentEvidenceUsesSourceChunksRatherThanSerializedEnvelope() {
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "resultKind", "DOCUMENT",
            "data", Map.of("contractVersion", "document_evidence_v1",
                "results", List.of(Map.of("fileId", "doc-live", "content", "install step"))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("document_search", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.records()).containsExactly(Map.of("fileId", "doc-live", "content", "install step"));
            assertThat(dataset.analysisContext()).containsEntry("evidenceBodyPresent", true);
        });
    }

    @Test
    void metadataOnlyResultRowsDoNotCountAsDocumentBody() {
        Map<String, Object> payload = Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", Map.of("contractVersion", "document_evidence_v1",
                "results", List.of(Map.of("fileId", "doc-live", "chunkIndex", 1)),
                "documents", List.of(Map.of("docId", "doc-live", "title", "LiveData 安装"))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("document_search", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.datasetReference()).endsWith("#documents");
            assertThat(dataset.analysisContext()).containsEntry("evidenceBodyPresent", false);
        });
    }

    @Test
    void unifiedSearchUsesCanonicalFactRecordsInsteadOfAssetCatalogResults() {
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", Map.of(
                "schemaVersion", "unified_search_fact_result.v1",
                "records", List.of(Map.of("dataset", "market_quote_daily", "quote_code", "000001",
                    "close", 3507.84), Map.of("resultType", "news", "title", "market commentary")),
                "analysisContext", Map.of("financialDataRequired", true, "financialDataSatisfied", true,
                    "financialObservationCount", 1),
                "results", List.of(Map.of("resultType", "financial_data_asset",
                    "dataset", "market_quote_daily", "title", "行情目录"))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("web_search", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.records()).containsExactly(Map.of(
                "dataset", "market_quote_daily", "quote_code", "000001", "close", 3507.84),
                Map.of("resultType", "news", "title", "market commentary"));
            assertThat(dataset.analysisContext()).containsEntry("financialDataRequired", true)
                .containsEntry("financialObservationCount", 1);
        });
    }

    @Test
    void projectsPythonJsonAsRecordsInsteadOfSlicingTransportText() {
        var payload = Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", Map.of("schemaVersion", "python_analysis_bridge_result.v1",
                "stdout", "{\"result\":{\"total\":248,\"errors\":[{\"line\":1},{\"line\":2}]}}"));
        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("logs", payload, 1000));
        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.analysisContext()).containsEntry("projectionMode", "PYTHON_JSON_STDOUT_RECORDS");
            assertThat(dataset.records()).hasSize(3);
            assertThat(dataset.records()).allSatisfy(row ->
                assertThat(row).containsKeys("sourcePath", "values").doesNotContainKeys("content", "fromChar"));
        });
    }

    @Test
    void preservesSqlNullValuesInCanonicalRows() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("fundCode", "510300");
        row.put("latestScale", null);

        Map<String, Object> analysisContext = new LinkedHashMap<>();
        analysisContext.put("observationDate", null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("analysisContext", analysisContext);
        data.put("records", List.of(row));
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", data);

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("sample_etf_latest_scale", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.analysisContext()).doesNotContainKey("observationDate");
            assertThat(dataset.records()).singleElement().satisfies(projectedRow -> {
                assertThat(projectedRow).containsEntry("fundCode", "510300");
                assertThat(projectedRow).containsKey("latestScale");
                assertThat(projectedRow.get("latestScale")).isNull();
            });
        });
    }

    @Test
    void routesDeclaredRecordsAndCarriesSourceVersionCompletenessAndCursorIntoDatasetContext() {
        Map<String, Object> payload = Map.of(
            "schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "resultKind", "RAW_RECORDS",
            "resultSchemaRef", "positions.v2",
            "provenance", Map.of("sourceRef", "ledger/positions", "dataVersion", "close-20260908",
                "inputFingerprint", "sha256:abc", "rowRange", Map.of("from", 1, "to", 2)),
            "pagination", Map.of("nextPageToken", "next-2", "hasMore", true, "pageSize", 2),
            "completeness", Map.of("status", "PARTIAL", "complete", false,
                "missingRequired", List.of("currency")),
            "data", Map.of("records", List.of(Map.of("id", 1), Map.of("id", 2))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("positions", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> {
            assertThat(dataset.records()).hasSize(2);
            assertThat(dataset.analysisContext())
                .containsEntry("resultKind", "RAW_RECORDS")
                .containsEntry("resultSchemaRef", "positions.v2")
                .containsEntry("resultSemanticsDeclared", true)
                .containsEntry("resultRouting", "DECLARED_RESULT_KIND");
            assertThat(dataset.analysisContext().toString())
                .contains("ledger/positions", "close-20260908", "next-2", "missingRequired", "currency");
        });
    }

    @Test
    void marksUndeclaredLegacyProjectionAsCompatibilityRouting() {
        Map<String, Object> payload = Map.of("schemaVersion", McpAnalysisPayload.SCHEMA_VERSION,
            "data", Map.of("records", List.of(Map.of("id", 1))));

        var result = new McpAnalysisPayloadResultAnalysisAdapter().adapt(
            new AnalysisRequest("legacy", payload, 10_000));

        assertThat(result.datasets()).singleElement().satisfies(dataset -> assertThat(dataset.analysisContext())
            .containsEntry("resultSemanticsDeclared", false)
            .containsEntry("resultRouting", "HEURISTIC_COMPATIBILITY"));
    }
}
