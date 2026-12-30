package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.dataset.DatasetHandle;
import com.chatchat.agents.orchestration.analysis.dataset.PagedDatasetHandle;
import com.chatchat.agents.orchestration.analysis.governance.AnalysisCoverageCoordinator;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.api.runtime.coding.nativecline.NativeTaskCapabilities;
import com.chatchat.api.runtime.coding.nativecline.NativeVisualReport;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.tool.ToolMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeAnalysisBridgeTest {
    @ParameterizedTest
    @CsvSource({"visual,REPORT","off,TEXT","off,NONE","off,RESUME","off,BOUNDED","off,DEADLINE"})
    void autonomousStartsWithoutJavaDatasetAndUsesOnlyObservedReceipts(String mode, String type) {
        var assets = mock(UserAssetService.class);
        var coding = mock(NativeCodingTasks.class);
        var capabilities = mock(NativeTaskCapabilities.class);
        var bridge = new NativeAnalysisBridge(coding, assets, new CodingInvocationContext(), new ObjectMapper(),
            new CodingAnalysisProperties());
        ReflectionTestUtils.setField(bridge, "capabilities", capabilities);
        var scope = new KernelDataScope("tenant","user","request","conversation","run",null,Map.of());
        var metadata = new LinkedHashMap<String,Object>(Map.of("modelName","test-model"));
        String deadlineKey = com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE;
        var limit = java.time.Instant.now().plusSeconds(60);
        Map<String,Object> attributes = new LinkedHashMap<>(Map.of("reportMode",mode,"authorizationAgentId","published"));
        if ("DEADLINE".equals(type)) attributes.put(deadlineKey,limit);
        when(assets.store(any(),any(),anyString(),anyString(),anyString(),anyString(),anyString(),any(byte[].class)))
            .thenAnswer(call -> file(call.getArgument(5), call.getArgument(7)));
        when(coding.taskIdentity(scope,"autonomous-business-v1")).thenReturn("task");
        when(coding.usesOpenCode("test-model")).thenReturn(true);
        when(capabilities.capture(eq(scope),eq("test-model"),eq(attributes),anyMap(),eq(0),eq(0L)))
            .thenReturn(type.equals("NONE") ? Map.of() :
                Map.of("businessResources",Map.of("resources",Map.of("template_workflow:catalog","pin"))));
        if ("NONE".equals(type)) {
            assertThatThrownBy(() -> bridge.autonomousBusiness(scope,"objective",attributes,metadata,
                () -> false, ignored -> {})).isInstanceOf(SecurityException.class);
            verify(coding,never()).submit(any(),any(),any(),any(),any(),any(),any(),any());
            return;
        }
        if ("DEADLINE".equals(type)) {
            when(coding.submitBoundedAnalysis(eq(scope),eq("autonomous-business-v1"),anyList(),anyString(),
                eq("test-model"),eq(List.of("TEXT")),argThat(m -> limit.equals(m.get(deadlineKey))),eq(-1L),eq(-1L)))
                .thenReturn(new NativeCodingTasks.Submitted("task","run",null));
        }
        if ("BOUNDED".equals(type)) {
            metadata.put("nativeBusinessModelCallsLimit",4L);
            metadata.put("nativeBusinessTokenLimit",20000L);
            when(coding.submitBoundedAnalysis(eq(scope),eq("autonomous-business-v1"),anyList(),anyString(),
                eq("test-model"),eq(List.of("TEXT")),anyMap(),eq(4L),eq(20000L)))
                .thenReturn(new NativeCodingTasks.Submitted("task","run",null));
        }
        if ("RESUME".equals(type))
            when(coding.reattachAnalysis(scope,"task")).thenReturn(java.util.Optional.of(
                new NativeCodingTasks.Submitted("task","run",null)));
        when(coding.submit(eq(scope),eq("autonomous-business-v1"),anyList(),anyString(),eq("test-model"),
            eq(List.of(type)),eq(Map.of()),anyMap())).thenReturn(new NativeCodingTasks.Submitted("task","run",null));
        String id = "a".repeat(64), hash = "b".repeat(64), citation = "dataset://"+hash+"#snapshot";
        when(coding.awaitWithBasicReport(eq(scope),eq("task"),any(),any())).thenAnswer(call -> {
            java.util.function.Consumer<Map<String,Object>> emit = call.getArgument(3);
            var payload = Map.<String,Object>of("nativeEventType","template.workflow.delivered",
                "executionId",id,"datasetReference","workflow:"+id,"sha256",hash,"size",21,
                "rowCount",2,"complete",true,"reportCitation",citation);
            emit.accept(Map.of("payload",payload));
            emit.accept(Map.of("payload",payload));
            return new LinkedHashMap<>(Map.of("terminal",true,"status","COMPLETED","answer",citation,
                "results",List.of(Map.of("reportMarkdown",citation)), "workflowDatasets", List.of("forged")));
        });
        var result = bridge.autonomousBusiness(scope,"objective",attributes,metadata,() -> false,ignored -> {});
        if ("BOUNDED".equals(type) || "DEADLINE".equals(type)) verify(coding,never()).reattachAnalysis(any(),any());
        if ("RESUME".equals(type))
            verify(coding,never()).submit(any(),any(),any(),any(),any(),any(),any(),any());
        assertThat(result).containsEntry("deliveredRows",2L);
        assertThat((List<?>)result.get("workflowDatasets")).hasSize(1);
        assertThat(result.get("results").toString()).contains("workflow:"+id);
    }

    @org.junit.jupiter.api.Test
    void liveWorkflowCatalogDependsOnTheTaskGrantOnly() {
        var unrelated = Map.of("businessResources",Map.of("resources",Map.of("python_programs:x","pin")));
        assertThat(com.chatchat.api.runtime.coding.nativecline.TemplateWorkflowDirectory.hasCatalog(unrelated)).isFalse();
        var catalog = Map.of("businessResources",Map.of("resources",Map.of("template_workflow:catalog","pin")));
        assertThat(com.chatchat.api.runtime.coding.nativecline.TemplateWorkflowDirectory.hasCatalog(catalog)).isTrue();
    }

    @org.junit.jupiter.api.Test
    void numericCoverageAndDefinitionsIncludeLateColumns() {
        var stats = new NativeSnapshotStatistics();
        var definitions = new LinkedHashMap<String,Object>();
        for (int i=0;i<400;i++) {
            stats.observe("col"+i,"text");
            definitions.put("col"+i, Map.of("unit","kg"));
        }
        stats.observe("net",12);
        stats.observe("net",-3);
        definitions.put("net",Map.of("unit","kg"));
        var fields = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(stats.snapshot(3));
        assertThat(fields.at("/net/numeric/sum").asText()).isEqualTo("9");
        assertThat(fields.at("/net/numeric/min").asText()).isEqualTo("-3");
        assertThat(fields.at("/net/numeric/max").asText()).isEqualTo("12");
        assertThat(fields.at("/net/nullOrMissing").asInt()).isEqualTo(1);
        assertThat(com.chatchat.api.runtime.coding.data.CodingFieldDefinitions.sanitize(definitions)).containsKey("net");
    }

    @Test void snapshotBindingsOnlyOfferNonemptyDeliveredTablesWithinToolLimits() {
        var inventory = new ArrayList<Map<String,Object>>();
        for (String ref : List.of("runtime-context:abc", "x".repeat(241), "first", "first", "second"))
            inventory.add(Map.of("format","JSON_LINES","rowCount",2,"inputStatus","DELIVERED_SNAPSHOT","datasetReference",ref));
        inventory.add(Map.of("format","JSON_LINES","rowCount",0,"inputStatus","DELIVERED_SNAPSHOT","datasetReference","empty"));
        inventory.add(Map.of("format","JSON_LINES","rowCount",1,"inputStatus","SOURCE_INCOMPLETE","datasetReference","partial"));
        inventory.add(Map.of("format","JSON_LINES","rowCount",1,"inputStatus","DELIVERED_SNAPSHOT",
            "datasetReference","user-asset:id:digest","representation","NATIVE_ATTACHMENT"));
        assertThat(NativeAnalysisBridge.snapshotBindings(inventory)).isEqualTo(Map.of("s1","first","s2","second"));
        for (int i=0;i<40;i++)
            inventory.add(Map.of("format","JSON_LINES","rowCount",1,"inputStatus","DELIVERED_SNAPSHOT","datasetReference","extra"+i));
        assertThat(NativeAnalysisBridge.snapshotBindings(inventory)).hasSize(32).containsEntry("s32","extra29");
    }

    @Test void compactCatalogPreservesValuesAndFieldBreaks() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var catalog = Map.of("datasets",List.of(Map.of("reference","a,\\\"b","fields",List.of(1,2,3))));
        var compact = mapper.writer(NativeAnalysisBridge.catalogPrinter()).writeValueAsString(catalog);
        assertThat(compact).contains("\n\"datasets\":");
        assertThat(compact.length()).isLessThan(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(catalog).length());
        assertThat(mapper.readTree(compact)).isEqualTo(mapper.valueToTree(catalog));
    }
    @Test void onlyLocatesTheCurrentRunsGeneratedObjectiveFile() {
        var rows = java.util.List.of(
            java.util.Map.<String,Object>of("datasetReference","runtime-context:other","path","input/data/1/source-1.jsonl"),
            java.util.Map.<String,Object>of("datasetReference","runtime-context:run","path","input/data/../escape.jsonl"),
            java.util.Map.<String,Object>of("datasetReference","runtime-context:run","path","input/data/3/source-2.jsonl"));
        assertThat(NativeAnalysisBridge.contextLocation("run",rows)).isEqualTo("\nObjective and context file: input/data/3/source-2.jsonl.");
        assertThat(NativeAnalysisBridge.contextLocation("missing",rows)).isEmpty();
    }
    @Test
    void usesCompletedTurnTextForDeliveryWhenStructuredOutputHasNoReport() {
        var receipt = new LinkedHashMap<String, Object>(Map.of(
            "status", "FAILED", "nativeFinalAnswer", "# Analysis\n\nThe snapshot contains 3 rows.",
            "results", List.of(Map.of("rowCount", 3)), "artifacts", List.of("result.json")));

        NativeAnalysisBridge.applyNativeFinalAnswer(receipt, List.of());

        assertThat(receipt).containsEntry("status", "FAILED").containsEntry("resultAvailable", true)
            .containsEntry("businessCompletionStatus", "PARTIAL").containsEntry("artifacts", List.of("result.json"));
        assertThat(receipt.get("results")).isEqualTo(List.of(Map.of("reportMarkdown", receipt.get("nativeFinalAnswer"),
            "analysisStatus", "PARTIAL", "evidenceReferences", List.of())));
    }

    @ParameterizedTest
    @CsvSource({"off, MARKDOWN_PNG, final Markdown reply",
        "visual, MARKDOWN_PNG, Write a UTF-8 Markdown REPORT",
        "visual, HTML_PNG, Write one offline HTML REPORT"})
    void documentAnswersFollowTheSelectedDelivery(String mode, String format, String expected) throws Exception {
        var assets = mock(UserAssetService.class);
        var coding = mock(NativeCodingTasks.class);
        var capabilities = mock(NativeTaskCapabilities.class);
        var bridge = new NativeAnalysisBridge(coding, assets, new CodingInvocationContext(), new ObjectMapper(),
            new CodingAnalysisProperties());
        ReflectionTestUtils.setField(bridge, "capabilities", capabilities);
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var tool = new ToolRuntimeExecution(null, ToolMetadata.builder().dataType("DOCUMENT_SEARCH").build(),
            null, null, Map.of());
        var execution = new InterpretationPlanRuntime.ExecutionResult("COMPLETED", true, false, null, null,
            List.of(new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "docs", true,
                null, null, tool, null, 0)), Map.of(), 0L);
        Map<String, Object> selection = Map.of("reportMode", mode,
            "reportPresentation", Map.of("chartOutputMode", format));
        var context = new AnalysisCoverageCoordinator.Request(null, "Summarize the document", execution, selection,
            Map.of("modelName", "test-model"), null, null, null, null);
        when(assets.storeSnapshot(any(), anyString(), anyString(), anyString(), anyString(), any(Path.class),
            anyLong(), anyString())).thenAnswer(call -> file(call.getArgument(4), Files.readAllBytes(call.getArgument(5))));
        when(assets.store(any(), any(), anyString(), anyString(), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> file(call.getArgument(5), call.getArgument(7)));
        when(coding.taskIdentity(scope, "request")).thenReturn("task");
        when(coding.usesOpenCode("test-model")).thenReturn(true);
        when(capabilities.capture(eq(scope), eq("test-model"), eq(selection), anyMap(), eq(1), eq(1L)))
            .thenReturn(selection);
        boolean visual = "visual".equals(mode);
        when(coding.submit(eq(scope), eq("request"), anyList(), anyString(), eq("test-model"),
            eq(List.of(visual ? "REPORT" : "TEXT")), eq(Map.of()), anyMap())).thenAnswer(call -> {
                Map<String, Object> nativeContext = call.getArgument(7);
                String instruction = call.getArgument(3);
                assertThat(instruction).contains("The supplied snapshots are document excerpts.")
                    .doesNotContain("output/report/answer.html", "output/report/answer.md");
                assertThat(instruction + NativeVisualReport.instruction(nativeContext, true)).contains(expected);
                if (!visual) assertThat(nativeContext).doesNotContainKeys("reportMode", "reportPresentation");
                return new NativeCodingTasks.Submitted("task", "run", null);
            });
        when(coding.awaitWithBasicReport(eq(scope), eq("task"), any(), any()))
            .thenReturn(new LinkedHashMap<>(visual ? Map.of("status", "COMPLETED")
                : Map.of("status", "COMPLETED", "answer", "Document findings.", "datasetReference", "report")));
        var docs = new Dataset("docs", Map.of(), List.of(Map.of("text", "Document content")));
        var sources = new LinkedHashMap<>(Map.of("docs", docs));
        var receipt = bridge.execute(context, scope, "request", context.query(), visual ? Map.of("type","object") : Map.of(), sources,
            ignored -> {}, visual);
        assertThat(receipt).containsEntry("status", "COMPLETED");
        if (!visual)
            assertThat(sources.get("report").handle().readPage(0, 2).rows()).containsExactly(
                Map.of("reportMarkdown", "Document findings.", "evidenceReferences", List.of()));
    }

    @Test void bindsReportOnlyMarkdownToCitedFrozenInputsWithoutReplacingExplicitEvidence() {
        var inventory = List.of(
            Map.<String, Object>of("datasetReference", "source-a", "reportCitation", "[snapshot-a]"),
            Map.<String, Object>of("datasetReference", "source-b", "reportCitation", "[snapshot-b]"));
        var report = new LinkedHashMap<String, Object>(Map.of("reportMarkdown", "Finding [snapshot-a]."));
        NativeAnalysisBridge.bindReportEvidence(report, inventory, false);
        assertThat(report).containsEntry("evidenceReferences", List.of("source-a"));

        var unknown = new LinkedHashMap<String, Object>(Map.of("reportMarkdown", "Finding [outside]."));
        NativeAnalysisBridge.bindReportEvidence(unknown, inventory, false);
        assertThat(unknown).containsEntry("evidenceReferences", List.of());

        report.put("evidenceReferences", List.of("outside"));
        NativeAnalysisBridge.bindReportEvidence(report, inventory, false);
        assertThat(report).containsEntry("evidenceReferences", List.of("outside"));
    }

    @Test void preservesCommandOutputAndDistinguishesVerifiedEmptySqlFromFailureInTheCatalog() throws Exception {
        var assets = mock(UserAssetService.class);
        var coding = mock(NativeCodingTasks.class);
        var capabilities = mock(NativeTaskCapabilities.class);
        var json = new ObjectMapper();
        var bridge = new NativeAnalysisBridge(coding, assets, new CodingInvocationContext(), json,
            new CodingAnalysisProperties());
        ReflectionTestUtils.setField(bridge, "capabilities", capabilities);
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        String output = "name\tstate\nfirst\tready\nsecond\tstopped\n";
        var shell = Map.of("dataSchema", "ssh_steps.v1", "success", true,
            "operation", Map.of("template", "published_status_command"),
            "data", Map.of("exitCode", 0, "commandSuccess", true, "stdout", output,
                "outputLimits", Map.of("fullAggregateAvailable", true)));
        var status = Map.of("dataSchema", "sql_result.v1", "success", true, "data",
            Map.of("complete", true, "rowCount", 1, "rows", List.of(Map.of("Status", "sample"))));
        var trx = Map.of("dataSchema", "sql_result.v1", "success", true,
            "schema", Map.of("definition", Map.of("properties", Map.of("trx_id", Map.of(
                "type", "string", "description", "Identifier in the current snapshot", "statisticKind", "SNAPSHOT",
                "examples", List.of("not-for-catalog"))))),
            "data", Map.of("complete", true, "rowCount", 0, "columns", List.of("trx_id"), "rows", List.of(),
                "columnMetadata", List.of(Map.of("label", "trx_id", "typeName", "VARCHAR", "nullable", false,
                    "comment", "private comment"))));
        var partial = Map.of("dataSchema", "sql_result.v1", "success", true, "data",
            Map.of("complete", false, "possiblyTruncated", true, "rowCount", 1,
                "columns", List.of("sample_id"), "rows", List.of(Map.of("sample_id", "partial-1"))));
        var receipts = new ArrayList<Map<String, Object>>();
        for (var item : List.of(Map.entry("shell", shell), Map.entry("status", status), Map.entry("trx", trx),
                Map.entry("partial", partial))) {
            byte[] raw = json.writeValueAsBytes(Map.of("schemaVersion", "mcp_analysis_payload.v1",
                "data", Map.of("success", true, "data", item.getValue())));
            when(assets.readTask(scope, "planning", item.getKey())).thenReturn(raw);
            receipts.add(Map.of("invocationId", item.getKey(), "template", item.getKey(), "releaseId", "release",
                "response", Map.of("status", "SUCCEEDED", "evidenceRef", item.getKey(),
                    "sha256", UserAssetService.hash(raw), "startedAt", "2026-12-01T00:00:00Z")));
        }
        receipts.add(Map.of("invocationId", "failed", "template", "failed", "releaseId", "release",
            "response", Map.of("status", "TEMPLATE_EXECUTION_REJECTED")));
        var execution = json.valueToTree(Map.of("businessTaskId", "business-task", "receipts", receipts));
        var checkpoint = json.createObjectNode().put("data", java.util.Base64.getEncoder().encodeToString(
            json.writeValueAsBytes(Map.of("user_intent", "Analyze snapshots", "analysis_requirement", "Compare status",
                "required_data", List.of("stdout", "status", "trx_id")))));
        var transferred = new LinkedHashMap<String, byte[]>();
        when(assets.storeSnapshot(any(), anyString(), anyString(), anyString(), anyString(), any(Path.class), anyLong(), anyString()))
            .thenAnswer(call -> {
                String name = call.getArgument(4);
                byte[] content = Files.readAllBytes(call.<Path>getArgument(5));
                transferred.put(name, content);
                return file(name, content);
            });
        when(assets.store(any(), any(), anyString(), anyString(), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] content = call.getArgument(7);
                transferred.put(name, content);
                return file(name, content);
            });
        when(coding.taskIdentity(scope, "java-template-analysis-v1")).thenReturn("analysis");
        when(capabilities.capture(eq(scope), eq("test-model"), anyMap(), anyMap(), eq(5), eq(3L))).thenReturn(Map.of());
        when(coding.submit(eq(scope), eq("java-template-analysis-v1"), anyList(), anyString(), eq("test-model"),
            eq(List.of("REPORT")), eq(Map.of()), anyMap())).thenReturn(new NativeCodingTasks.Submitted("analysis", "run", null));
        when(coding.awaitWithBasicReport(eq(scope), eq("analysis"), any(), any())).thenReturn(
            new LinkedHashMap<>(Map.of("status", "COMPLETED", "results",
                List.of(Map.of("reportMarkdown", "Snapshot report\n\nSource: runtime-template:shell")))));
        var metadata = new LinkedHashMap<String, Object>(Map.of("modelName", "test-model"));
        var presentation = Map.<String, Object>of("reportMode", "visual");

        var stage = mock(com.chatchat.agents.runtime.stage.AgentStageReview.Session.class);
        var report = com.chatchat.agents.runtime.stage.AgentStageReview.withSession(stage, () ->
            bridge.analyzeJavaExecution(scope, "planning", "Analyze", presentation, metadata, () -> false,
                ignored -> {}, execution, checkpoint));
        verify(coding).submit(eq(scope), eq("java-template-analysis-v1"), anyList(),
            argThat((String prompt) -> prompt.contains("/data-supply-manifest.json. Catalog file paths are relative to the workspace root.")
                && prompt.contains("runtime_python_analysis_query") && prompt.contains("queryBindings")),
            eq("test-model"), eq(List.of("REPORT")), eq(Map.of()), anyMap());
        verify(stage).publishQueryResult("template-supply-2-0",
            new com.chatchat.agents.runtime.stage.StageQueryResult("status", List.of("Status"),
                List.of(List.of("sample")), List.of(), 1, false));
        verify(stage).publishQueryResult("template-supply-3-0",
            new com.chatchat.agents.runtime.stage.StageQueryResult("trx", List.of("trx_id"), List.of(), List.of(), 0, false));
        verify(stage).publish(com.chatchat.agents.runtime.stage.AgentStageReview.Stage.EXPLORE,
            "template-supply-5-unavailable", "「failed」未返回可用结果。");
        var manifest = json.readTree(transferred.get("data-supply-manifest.json"));
        assertThat(manifest.path("schemaVersionKind").asText()).isEqualTo("SCHEMA");
        assertThat(manifest.path("queryBindings").size()).isEqualTo(2);
        assertThat(manifest.at("/queryBindings/s1")).isEqualTo(manifest.at("/datasets/0/datasetReference"));
        assertThat(manifest.at("/queryBindings/s2")).isEqualTo(manifest.at("/datasets/1/datasetReference"));
        var catalog = manifest.path("analysisCatalog");
        assertThat(json.readTree(transferred.get("source-1.jsonl")).path("stdout").asText()).isEqualTo(output);
        assertThat(catalog.path("execution_receipts").get(0).path("rowCount").asInt()).isEqualTo(1);
        assertThat(catalog.path("execution_receipts").get(1).path("rowCount").asInt()).isEqualTo(1);
        assertThat(manifest.path("datasetCounts").size()).isEqualTo(manifest.path("datasets").size());
        assertThat(manifest.at("/datasetCounts/0/deliveredRowCount").asInt(-1)).isEqualTo(1);
        assertThat(manifest.at("/datasetCounts/2/inputStatus").asText()).isEqualTo("VERIFIED_EMPTY_SNAPSHOT");
        assertThat(manifest.at("/datasetCounts/2/skipDataRead").asBoolean()).isTrue();
        assertThat(catalog.at("/dataset_refs/2/deliveredRowCount").asLong(-1)).isZero();
        assertThat(catalog.at("/dataset_refs/3/deliveredRowCount").asLong(-1)).isEqualTo(1);
        assertThat(catalog.at("/dataset_refs/3/inputStatus").asText()).isEqualTo("SOURCE_INCOMPLETE");
        assertThat(catalog.at("/dataset_refs/4/deliveredRowCount").asLong(-1)).isZero();
        assertThat(catalog.at("/dataset_refs/4/inputStatus").asText()).isEqualTo("FAILED");
        var empty = catalog.path("execution_receipts").get(2);
        assertThat(empty.path("acquisitionStatus").asText()).isEqualTo("SUCCESS");
        assertThat(empty.path("rowCount").asInt(-1)).isZero();
        var semantics = json.readTree(transferred.get("source-3-context.json")).at("/semantics/fields/trx_id");
        assertThat(semantics.path("semanticStatus").asText()).isEqualTo("DECLARED");
        assertThat(semantics.at("/declaration/statisticKind").asText()).isEqualTo("SNAPSHOT");
        assertThat(semantics.at("/physicalType/typeName").asText()).isEqualTo("VARCHAR");
        assertThat(semantics.toString()).doesNotContain("private comment");
        assertThat(semantics.path("declaration").has("examples")).isFalse();
        var partialReceipt = catalog.path("execution_receipts").get(3);
        assertThat(partialReceipt.path("acquisitionStatus").asText()).isEqualTo("PARTIAL");
        assertThat(partialReceipt.path("deliveredRowCount").asInt(-1)).isEqualTo(1);
        assertThat(partialReceipt.has("rowCount")).isFalse();
        assertThat(json.readTree(transferred.get("source-4.jsonl")).path("sample_id").asText()).isEqualTo("partial-1");
        assertThat(catalog.path("computed_metrics").has("runtime-template:partial")).isFalse();
        var failure = catalog.path("execution_receipts").get(4);
        assertThat(failure.path("acquisitionStatus").asText()).isEqualTo("FAILED");
        assertThat(failure.has("rowCount")).isFalse();
        assertThat(catalog.path("required_data").path("missing").isEmpty()).isTrue();
        assertThat(catalog.path("evidence_hashes").path("runtime-template:shell").asText())
            .isEqualTo(UserAssetService.hash(transferred.get("source-1.jsonl")));
        assertThat(metadata).containsEntry("javaTemplateDataComplete", false);
        assertThat(report).containsEntry("status", "COMPLETED");
        assertThat(json.valueToTree(report.get("results")).get(0)).isEqualTo(json.valueToTree(Map.of(
            "reportMarkdown", "Snapshot report\n\nSource: runtime-template:shell",
            "analysisStatus", "PARTIAL", "evidenceReferences", List.of("runtime-template:shell"))));
        assertThat(manifest.has("resultSchema")).isFalse();
        assertThat(transferred).doesNotContainKey("report-evidence-index.json");
        when(coding.awaitWithBasicReport(eq(scope), eq("analysis"), any(), any()))
            .thenReturn(new LinkedHashMap<>(Map.of("status", "CANCELLED", "terminal", true)));
        assertThatThrownBy(() -> bridge.analyzeJavaExecution(scope, "planning", "Analyze", presentation,
            new LinkedHashMap<>(Map.of("modelName", "test-model")), () -> false, ignored -> {}, execution, checkpoint))
            .isInstanceOf(java.util.concurrent.CancellationException.class);
    }

    @Test void freezesTenThousandRowsAndAllTwentySourcesIntoTheSameTaskInventory() throws Exception {
        var assets = mock(UserAssetService.class);
        var coding = mock(NativeCodingTasks.class);
        var capabilities = mock(NativeTaskCapabilities.class);
        var json = new ObjectMapper();
        var bridge = new NativeAnalysisBridge(coding, assets, new CodingInvocationContext(), json,
            new CodingAnalysisProperties());
        ReflectionTestUtils.setField(bridge, "capabilities", capabilities);
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        long parentDeadline = java.time.Instant.now().minusSeconds(120).toEpochMilli();
        var checkpoint = Map.of("schemaVersion", "runtime-plan-checkpoint.v1", "sessionId", "plan",
            "workflowRevision", 1, "completedStepIds", List.of(1));
        var execution = new InterpretationPlanRuntime.ExecutionResult("COMPLETED", true, false, null, null,
            List.of(new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "query", true,
                null, null, null, null, 0)), Map.of("runtimePlanCheckpoint", checkpoint), 0L);
        var gap = Map.of("status", "PARAMETER_INVALID", "templateId", "holdings",
            "code", "TEMPLATE_PARAMETERS_UNAVAILABLE", "missingParameters", List.of("account"));
        var context = new AnalysisCoverageCoordinator.Request(null, "Analyze", execution, Map.of("__agentDeadlineAt", parentDeadline),
            Map.of("modelName", "test-model", "dataSupply", Map.of("status", "DATASET_READY",
                "deliveryComplete", false, "businessDataAvailable", true, "failures", List.of(gap))),
            null, null, null, null);
        var offsets = new ArrayList<Long>();
        var pageable = new PagedDatasetHandle(10_000, true, (offset, limit) -> {
            offsets.add(offset);
            long end = Math.min(10_000, offset + Math.min(limit, 1_000));
            var rows = LongStream.range(offset, end).mapToObj(i -> i == 9_999
                ? Map.<String, Object>of("n", i, "lateField", "row value stays in snapshot")
                : Map.<String, Object>of("n", i)).toList();
            return new DatasetHandle.Page(offset, rows, end < 10_000);
        }, null, null, Map.of());
        var sources = new LinkedHashMap<String, Dataset>();
        sources.put("range", new Dataset("range", Map.of("sourceComplete", true), pageable));
        for (int i = 1; i < 20; i++) {
            String id = "source-" + i;
            var row = new LinkedHashMap<String, Object>();
            row.put("n", i);
            if (i <= 2) {
                for (int field = 0; field < (i == 1 ? 20 : 260); field++) row.put("field" + field, field);
            }
            sources.put(id, new Dataset(id, Map.of(), List.of(row)));
        }
        var transferred = new LinkedHashMap<String, byte[]>();
        when(assets.storeSnapshot(any(), anyString(), anyString(), anyString(), anyString(),
            any(Path.class), anyLong(), anyString())).thenAnswer(call -> {
                String name = call.getArgument(4);
                byte[] bytes = Files.readAllBytes(call.<Path>getArgument(5));
                assertThat(bytes).hasSize(Math.toIntExact(call.getArgument(6)));
                assertThat(UserAssetService.hash(bytes)).isEqualTo(call.getArgument(7));
                transferred.put(name, bytes);
                return file(name, bytes);
            });
        when(assets.store(any(), any(), anyString(), anyString(), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                transferred.put(name, bytes);
                return file(name, bytes);
            });
        when(coding.taskIdentity(scope, "request")).thenReturn("task");
        when(capabilities.capture(eq(scope), eq("test-model"), anyMap(), anyMap(), eq(20), eq(10_019L)))
            .thenReturn(Map.of());
        when(coding.submit(eq(scope), eq("request"), anyList(), anyString(), eq("test-model"),
            anyList(), anyMap(), anyMap())).thenAnswer(call -> {
                assertThat(call.<List<String>>getArgument(2)).hasSize(41);
                assertThat(call.<Map<String, Object>>getArgument(7))
                    .containsEntry("analysisMetadataPath", "input/data/40/data-supply-manifest.json");
                assertThat(call.<Map<String, Object>>getArgument(7)).doesNotContainKey("reportEvidenceIndex");
                assertThat(json.valueToTree(call.<Map<String, Object>>getArgument(6))
                    .path("properties").path("analysisStatus").path("enum").toString())
                    .isEqualTo("[\"COMPLETE\",\"PARTIAL\",\"INPUT_REQUIRED\"]");
                return new NativeCodingTasks.Submitted("task", "run", null);
            });
        when(coding.awaitWithBasicReport(eq(scope), eq("task"), any(), any()))
            .thenReturn(new LinkedHashMap<>(Map.of("status", "COMPLETED")));

        var result = bridge.execute(context, scope, "request", "Analyze", CodingAnalysisService.primaryReportSchema(), sources, ignored -> {}, false);

        assertThat(offsets).containsExactlyElementsOf(LongStream.range(0, 10).map(i -> i * 1000).boxed().toList());
        var manifest = json.readTree(transferred.get("data-supply-manifest.json"));
        assertThat(manifest.path("datasets").size()).isEqualTo(20);
        assertThat(manifest.path("runtimePlanCheckpoint")).isEqualTo(json.valueToTree(checkpoint));
        assertThat(manifest.path("supplyFacts").path("failures")).isEqualTo(json.valueToTree(List.of(gap)));
        assertThat(manifest.path("datasets").get(0).path("inputStatus").asText()).isEqualTo("DELIVERED_SNAPSHOT");
        assertThat(manifest.path("datasets").get(1).path("inputStatus").asText()).isEqualTo("SOURCE_UNKNOWN");
        String digest = UserAssetService.hash(transferred.get("source-1.jsonl"));
        String citation = "dataset://" + digest + "#snapshot";
        assertThat(manifest.path("datasets").get(0).path("reportCitation").asText()).isEqualTo(citation);
        assertThat(manifest.path("datasets").get(1).has("reportCitation")).isFalse();
        var citations = json.valueToTree(result.get("runtimeSnapshotCitations"));
        assertThat(citations.size()).isEqualTo(1);
        assertThat(citations.path(0).path("citation").asText()).isEqualTo(citation);
        assertThat(citations.path(0).path("content").asText()).contains(
            "Snapshot row count = 10000", "Snapshot field n sum = 49995000");
        assertThat(manifest.path("datasets").get(0).path("verifiedSnapshotFacts").toString())
            .contains("Snapshot field n sum = 49995000");
        assertThat(citations.path(0).path("content").asText().length()).isLessThan(9000);
        assertThat(manifest.path("datasets").get(0).path("rowCount").asLong()).isEqualTo(10_000);
        assertThat(manifest.path("datasets").get(0).path("countAssurance").asText()).isEqualTo("VERIFIED_TOTAL");
        assertThat(manifest.path("datasets").get(0).path("observedFields").toString()).isEqualTo("[\"lateField\",\"n\"]");
        assertThat(manifest.path("datasets").get(0).path("fieldInventoryComplete").asBoolean()).isTrue();
        assertThat(manifest.path("datasets").get(1).path("fieldInventoryComplete").asBoolean()).isTrue();
        assertThat(manifest.path("datasets").get(1).path("observedFields").size()).isEqualTo(21);
        assertThat(manifest.path("datasets").get(2).path("fieldInventoryComplete").asBoolean()).isTrue();
        assertThat(manifest.path("datasets").get(2).path("observedFields").size()).isEqualTo(261);
        assertThat(manifest.path("datasets").get(2).at("/semantics/fields/field259/valueCoverage/nonNull").asInt()).isEqualTo(1);
        assertThat(manifest.toString()).doesNotContain("row value stays in snapshot");
        assertThat(new String(transferred.get("source-1.jsonl"), java.nio.charset.StandardCharsets.UTF_8).lines().count())
            .isEqualTo(10_000);
        assertThat(result).containsEntry("deliveredRows", 10_019L);
    }

    @Test void validatesUnknownTotalsAndRejectsNonProgressOrUnreliableDeclaredTotals() {
        var unknown = new PagedDatasetHandle(0, false, (offset, limit) ->
            new DatasetHandle.Page(offset, List.of(Map.of("n", 1)), false), null, null, Map.of());
        assertThat(unknown.readVerifiedPage(0, 1000, -1).hasMore()).isFalse();
        assertThatThrownBy(() -> unknown.readVerifiedPage(0, 1000, 2))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("declared row count");
        var emptyContinuation = new PagedDatasetHandle(0, false, (offset, limit) ->
            new DatasetHandle.Page(offset, List.of(), true), null, null, Map.of());
        assertThatThrownBy(() -> emptyContinuation.readVerifiedPage(0, 1000, -1))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("non-progressing");
    }

    private UserAssetService.File file(String name, byte[] bytes) {
        return new UserAssetService.File(name, "DATASET", name, "application/json",
            UserAssetService.hash(bytes), bytes.length, "READY", "task", "run", name, 0);
    }
}
