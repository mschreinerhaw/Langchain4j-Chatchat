package com.chatchat.agents.orchestration.analysis.dataset;

import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.batch.ToolCallResult;
import com.chatchat.agents.runtime.evidence.DiagnosticEvidenceNormalizer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class DataSupplyStatusTest {
    @Test void singleReceiptMustMatchTemplateExecutorAndCompleteDataset() {
        var discovery=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","discovery",true,
            null,null,null,null,1L,Map.of("publishedSupplyCounts",Map.of("requiredTemplateCount",1),
                "selectedTemplateIds",List.of("selected")));
        var execute=new InterpretationPlanRuntime.StepExecution(2,"mcp_tool","execute",true,
            Map.of("records",List.of(1)),null,null,null,1L,Map.of("resolvedInput",Map.of(
                com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge.BINDING_AUDIT,Map.of("templateId","selected"))));
        var run=new InterpretationPlanRuntime.ExecutionResult("completed",true,false,null,null,List.of(discovery,execute),Map.of(),1);
        for(var id:List.of("selected","another")) for(var executor:List.of("execute","other")) for(boolean complete:List.of(true,false)) {
            var data=new AnalysisEvidenceCoordinator.Dataset("ref",Map.of("sourceComplete",complete,
                "sourceTemplateId",id,"executionTool",executor),List.of(Map.of("value",1)));
            assertThat(DataSupplyStatus.describe(run,List.of(data),List.of())).containsEntry("deliveryComplete",
                complete && id.equals("selected") && executor.equals("execute"));
        }
    }

    @Test void accountsForNormalizedReceiptsWithoutWeakeningIncompleteSupply() {
        var dataset = new AnalysisEvidenceCoordinator.Dataset("required", Map.of("sourceComplete", true),
            List.of(Map.of("value", 1)));
        for (String status : List.of("SUCCESS", "BLOCKED")) {
            boolean success = "SUCCESS".equals(status);
            var child = new ToolCallResult("call-1", "template-execution", "required", null,
                status, 1, null, Map.of("value", 1), null);
            var batch = new ToolCallBatchResult("batch-1", "SEQUENTIAL", null, null, status,
                new ToolCallBatchResult.Summary(1, success ? 1 : 0, 0, success ? 0 : 1, 0, success ? 1 : 0),
                List.of(child));
            var normalized = new DiagnosticEvidenceNormalizer().normalize(batch);
            var discovery = new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "template-discovery",
                true, null, null, null, null, 1L,
                Map.of("publishedSupplyCounts", Map.of("requiredTemplateCount", 1, "publishedTemplateCount", 1),
                    "selectedTemplateIds", List.of("required")));
            var acquired = new InterpretationPlanRuntime.StepExecution(2, "mcp_tool", "template-execution",
                true, normalized, null, null, null, 1L, Map.of("diagnosticEvidenceNormalized", true));
            var execution = new InterpretationPlanRuntime.ExecutionResult("run", true, false, null, null,
                List.of(discovery, acquired), Map.of(), 2);
            var supply = DataSupplyStatus.describe(execution, List.of(dataset), List.of());
            assertThat(supply).containsEntry("deliveryComplete", success);
            assertThat(supply.get("supplyMetrics").toString())
                .contains("requiredTemplateCompletedCount=" + (success ? 1 : 0),
                    "requiredTemplateExecutedCount=" + (success ? 1 : 0));
        }
    }

    @Test void finalAnswerWithoutAcquisitionIsNotADatabaseFailure() {
        var step=new InterpretationPlanRuntime.StepExecution(1,"final_answer","final_answer",true,
            Map.of("answer","No authorized capability matches this request"),null,null,"No matching capability",1);
        var execution=new InterpretationPlanRuntime.ExecutionResult("completed",true,false,null,"No matching capability",List.of(step),Map.of(),1);
        assertThat(DataSupplyStatus.describe(execution,List.of(),List.of()))
            .containsEntry("status","NOT_REQUESTED").containsEntry("businessDataAvailable",false).containsEntry("deliveryComplete",false);
        var actualQuery=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","query",true,Map.of(),null,null,null,1);
        var missingProjection=new InterpretationPlanRuntime.ExecutionResult("completed",true,false,null,"done",List.of(actualQuery),Map.of(),1);
        assertThat(DataSupplyStatus.describe(missingProjection,List.of(),List.of()))
            .containsEntry("status","EXECUTION_FAILED").containsEntry("code","NO_VERIFIED_DATASET");
    }
    @Test void actualMcpSuccessSurvivesMissingProjectionFlags() {
        var tool=org.mockito.Mockito.mock(com.chatchat.agents.runtime.tool.ToolRuntimeExecution.class);
        org.mockito.Mockito.when(tool.output()).thenReturn(com.chatchat.common.tool.ToolOutput.success(Map.of("assets",List.of())));
        var step=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","discovery",false,null,
            "selection incomplete",tool,null,1L,Map.of("candidateSelectionErrorCode","MODEL_SELECTION_INCOMPLETE"));
        var execution=new InterpretationPlanRuntime.ExecutionResult("run",false,false,null,"failed",List.of(step),Map.of(),1);
        assertThat(DataSupplyStatus.describe(execution,List.of(),List.of()).get("failures").toString())
            .contains("mcpDiscoverySucceeded=true","stage=SELECTION");
    }
    @Test void selectionFailureIsNotAnMcpExecutionFailureOrRetryPermission() {
        for (String code : List.of("MODEL_UNAVAILABLE", "TARGET_NOT_FOUND", "AMBIGUOUS_TARGET",
                "NO_MATCHING_AUTHORIZED_TEMPLATE")) {
            var status = DataSupplyStatus.describe(failed(code), List.of(), List.of());
            assertThat(status).containsEntry("status", "SELECTION_FAILED")
                .containsEntry("automaticRetryAuthorized", false).containsEntry("businessDataAvailable", false);
            assertThat(status.get("failures").toString()).contains("mcpDiscoverySucceeded=true", "stage=SELECTION");
        }
    }

    @Test void bindingTimeoutRetainsItsCauseAndDoesNotAssertEmptyBusinessData() {
        var step = new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","discovery",false,null,
            "selection timed out",null,null,1L,Map.of("candidateSelectionErrorCode","MODEL_UNAVAILABLE",
                "mcpDiscoverySucceeded",true,"selectionModelFailureCategory","MODEL_FIRST_TOKEN_TIMEOUT"));
        var execution = new InterpretationPlanRuntime.ExecutionResult("run",false,false,null,"failed",List.of(step),Map.of(),1);
        var result = DataSupplyStatus.describe(execution,List.of(),List.of());
        assertThat(result).containsEntry("status","SELECTION_FAILED");
        assertThat(result.get("failures").toString()).contains("modelFailureCategory=MODEL_FIRST_TOKEN_TIMEOUT");
        assertThat(result.get("dataObservation").toString()).contains("status=UNKNOWN","returnedRowCount=null");
    }

    @Test void invalidParametersRemainSeparateFromSelectionAndExecutionFailures() {
        assertThat(DataSupplyStatus.describe(failed("PARAMETERS_REQUIRED"),List.of(),List.of()))
            .containsEntry("status","PARAMETER_INVALID");
        assertThat(DataSupplyStatus.describe(failed("INVALID_TEMPLATE_ID"),List.of(),List.of()))
            .containsEntry("status","SELECTION_FAILED");
        assertThat(DataSupplyStatus.describe(failed(null),List.of(),List.of()))
            .containsEntry("status","EXECUTION_FAILED");
    }

    @Test void onlyVerifiedZeroRowsAreACompletedEmptyDelivery() {
        var verified=new AnalysisEvidenceCoordinator.Dataset("empty",Map.of("sourceVerifiedEmpty",true),List.of());
        assertThat(DataSupplyStatus.describe(null,List.of(verified),List.of()))
            .containsEntry("status","EMPTY_RESULT").containsEntry("rowCount",0L)
            .containsEntry("deliveryComplete",true).containsEntry("businessDataAvailable",false);
        var unknown=new AnalysisEvidenceCoordinator.Dataset("unknown",Map.of(),List.of());
        assertThat(DataSupplyStatus.describe(null,List.of(unknown),List.of()))
            .doesNotContainEntry("status","EMPTY_RESULT").containsEntry("deliveryComplete",false);
    }

    @Test void partialDeliveryRetainsUsableDataAndTheFailureWithoutClaimingCompleteness() {
        var dataset=new AnalysisEvidenceCoordinator.Dataset("real",Map.of(),List.of(Map.of("value",1)));
        assertThat(DataSupplyStatus.describe(failed("MODEL_UNAVAILABLE"),List.of(dataset),List.of()))
            .containsEntry("status","DATASET_READY").containsEntry("deliveryComplete",false)
            .containsEntry("businessDataAvailable",true).containsEntry("datasetReferences",List.of("real"));
    }

    @Test void missingPublishedTemplateParametersDoNotDiscardDirectDataOrProveEmptyResults() {
        var direct = new InterpretationPlanRuntime.StepExecution(1, "mcp_tool", "direct_query", true,
            Map.of(), null, null, null, 1);
        var dataset = new AnalysisEvidenceCoordinator.Dataset("direct", Map.of(), List.of(Map.of("value", 1)));
        var directOnly = new InterpretationPlanRuntime.ExecutionResult("completed", true, false, null,
            "", List.of(direct), Map.of(), 1);
        assertThat(DataSupplyStatus.describe(directOnly, List.of(dataset), List.of()))
            .containsEntry("status", "DATASET_READY").containsEntry("deliveryComplete", true);

        var missing = new InterpretationPlanRuntime.StepExecution(2, "mcp_tool", "published_template", true,
            null, null, null, null, 1, Map.of("missingTemplateData", List.of(Map.of(
                "templateId", "holdings", "reasonCode", "TEMPLATE_PARAMETERS_UNAVAILABLE",
                "missingParameters", List.of("account")))));
        var mixed = new InterpretationPlanRuntime.ExecutionResult("completed_with_partial_evidence", true, false,
            null, "", List.of(direct, missing), Map.of(), 1);
        var partial = DataSupplyStatus.describe(mixed, List.of(dataset), List.of());
        assertThat(partial).containsEntry("status", "DATASET_READY").containsEntry("deliveryComplete", false)
            .containsEntry("datasetReferences", List.of("direct"));
        assertThat(partial.get("failures").toString()).contains(
            "code=TEMPLATE_PARAMETERS_UNAVAILABLE", "templateId=holdings", "missingParameters=[account]");

        var verifiedEmpty = new AnalysisEvidenceCoordinator.Dataset("direct", Map.of("sourceVerifiedEmpty", true),
            List.of());
        var unavailable = DataSupplyStatus.describe(mixed, List.of(verifiedEmpty), List.of());
        assertThat(unavailable).containsEntry("status", "PARAMETER_INVALID").containsEntry("deliveryComplete", false);
        assertThat(unavailable.get("dataObservation").toString()).contains("status=UNKNOWN", "returnedRowCount=null");
    }

    private InterpretationPlanRuntime.ExecutionResult failed(String code) {
        var metadata=code==null?Map.<String,Object>of():Map.<String,Object>of(
            "candidateSelectionErrorCode",code,"mcpDiscoverySucceeded",true);
        var step=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool","opaque",false,null,
            "failed",null,null,1L,metadata);
        return new InterpretationPlanRuntime.ExecutionResult("run",false,false,null,"failed",List.of(step),Map.of(),1);
    }
}
