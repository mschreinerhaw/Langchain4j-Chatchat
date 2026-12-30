package com.chatchat.agents.orchestration;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;

class NativeBusinessDeliveryTest {
    private final String id = "a".repeat(64);
    private Map<String,Object> report(String status,int count,String body) {
        return new HashMap<>(Map.of("terminal", true, "status","COMPLETED",
            "workflowDatasets",List.of(Map.of("executionId",id,"datasetReference","workflow:"+id,
                "sha256","b".repeat(64),"inputStatus",status,"rowCount",count)),
            "results", List.of(Map.of("reportMarkdown",body))));
    }

    @Test void missingReceiptOrUnsettledCannotBecomeAnAnswer() {
        for (var key : List.of("terminal","workflowDatasets","results","status")) {
            var record = report("DELIVERED_SNAPSHOT",1,"workflow:"+id);
            record.remove(key);
            var audit = new HashMap<String,Object>();
            assertThat(NativeBusinessDelivery.finish(record,audit)).doesNotContain(id);
            assertThat(audit).containsEntry("executionStatus","FAILED");
        }
    }

    @Test void incompleteAndUncitedAreBlocked() {
        for (var record : List.of(report("SOURCE_INCOMPLETE",1,"workflow:"+id),
                report("DELIVERED_SNAPSHOT",1,"unverified"))) {
            var audit = new HashMap<String,Object>();
            NativeBusinessDelivery.finish(record,audit);
            assertThat(audit).containsEntry("executionStatus","FAILED");
        }
    }

    @Test void partialReportAndPartialReceiptNeverBecomeSuccess() {
        var record = report("DELIVERED_SNAPSHOT",3,"workflow:"+id);
        record.put("businessCompletionStatus","PARTIAL");
        var audit = new HashMap<String,Object>();
        assertThat(NativeBusinessDelivery.finish(record,audit)).doesNotContain(id);
        assertThat(audit).containsEntry("executionStatus","FAILED");
    }

    @Test void emptyResultDoesNotPublishModelClaims() {
        var audit = new HashMap<String,Object>();
        assertThat(NativeBusinessDelivery.finish(report("VERIFIED_EMPTY_SNAPSHOT",0,"invented"),audit))
            .contains("未返回记录").doesNotContain("invented");
        assertThat(audit).containsEntry("executionStatus","SUCCESS");
    }

    @Test void authorizedNativeBranchSkipsJavaPlanning() {
        var mapper = new ObjectMapper();
        var registry = mock(ToolRegistry.class);
        var model = mock(ChatModel.class);
        var engine = new AgentOrchestrationEngine(model,registry,
            new ToolRuntimeService(registry,mapper,new ToolRuntimeProperties(),List.of(),List.of()),mapper,new ModelsConfig());
        var resolver = mock(com.chatchat.agents.orchestration.model.AgentChatModelResolver.class);
        when(resolver.resolveChatModel("model")).thenReturn(model);
        engine.setChatModelResolver(resolver);
        var port = mock(InterpretationPlanEnhancementPort.class);
        when(port.limits()).thenReturn(new InterpretationPlanEnhancementPort.Limits(5,50000,30000,4096));
        engine.setInterpretationPlanEnhancementPort(port);
        when(port.autonomousBusiness(any(),any(),any(),any(),any(),any()))
            .thenReturn(report("DELIVERED_SNAPSHOT",1,"workflow:"+id));
        try (var modes = mockStatic(BusinessExecutionMode.class, CALLS_REAL_METHODS)) {
            modes.when(BusinessExecutionMode::configured).thenReturn(BusinessExecutionMode.OPENCODE);
            var parent = java.time.Instant.now().plusSeconds(20).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            var result = engine.executeAgent("analysis","tenant",List.of("catalog"),"system","model",List.of(),
                List.of(),"agent","request","conversation","user",0,List.of(),false,
                Map.of(BusinessExecutionMode.OWNER,BusinessExecutionMode.OPENCODE,"__agentRunId","run",
                    "__agentDeadlineAt",new java.util.concurrent.atomic.AtomicLong(parent.toEpochMilli()),"__agentMaxModelCalls",4,"__agentTokenBudget",20000L,
                    com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE,java.time.Instant.now().plusSeconds(30)));
            assertThat(result.metadata()).containsEntry("executionStatus","SUCCESS")
                .containsEntry("nativeBusinessModelCallsLimit",4L).containsEntry("nativeBusinessTokenLimit",20000L)
                .containsEntry("orchestrationExecutionMode","OPENCODE_BUSINESS")
                .containsEntry("businessExecutionSelected","OPENCODE")
                .containsEntry("businessExecutionReason","NATIVE_ELIGIBLE");
            assertThat(result.answer()).contains("workflow:"+id);
            verify(port).autonomousBusiness(any(),any(),argThat(attrs -> parent.equals(attrs.get(
                com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE))),any(),any(),any());
            verifyNoInteractions(model);
        }
    }

    @Test void shortestParentLimitWinsEvenWhenAbsoluteAndRelativeAreBothSet() {
        var start = java.time.Instant.ofEpochMilli(10000);
        assertThat(BusinessExecutionMode.earliestDeadline(start.plusSeconds(30), 30000, 1000, start))
            .isEqualTo(start.plusSeconds(1));
        assertThat(BusinessExecutionMode.earliestDeadline(null, 9999, 1000, start)).isBefore(start);
        assertThat(BusinessExecutionMode.earliestDeadline(start, 20000, 1000, start)).isEqualTo(start);
        assertThat(BusinessExecutionMode.earliestDeadline(null, 0, 0, start)).isNull();
    }

    @Test void explicitLimitsAndWorkflowsKeepTheirGovernedOwner() {
        var candidate = BusinessExecutionMode.OPENCODE;
        try (var modes = mockStatic(BusinessExecutionMode.class, CALLS_REAL_METHODS)) {
            modes.when(BusinessExecutionMode::configured).thenReturn(candidate);
            assertThat(BusinessExecutionMode.route(candidate,false,false,false,true,false,false))
                .isEqualTo(BusinessExecutionMode.Reason.TOOL_BUDGET);
            assertThat(BusinessExecutionMode.route(candidate,false,false,false,false,true,false))
                .isEqualTo(BusinessExecutionMode.Reason.STEP_BUDGET);
            assertThat(BusinessExecutionMode.route(candidate,false,false,false,false,false,true))
                .isEqualTo(BusinessExecutionMode.Reason.COST_BUDGET);
            assertThat(BusinessExecutionMode.route(candidate,true,false,false,false,false,false))
                .isEqualTo(BusinessExecutionMode.Reason.FIXED_WORKFLOW);
            assertThat(BusinessExecutionMode.route(candidate,false,true,false,false,false,false))
                .isEqualTo(BusinessExecutionMode.Reason.PENDING_APPROVAL);
            assertThat(BusinessExecutionMode.route("OPENCODE",false,false,false,false,false,false))
                .isEqualTo(BusinessExecutionMode.Reason.NO_AUTHORIZED_CATALOG);
            var alias = BusinessExecutionMode.parse("PUBLISHED_DAG");
            modes.when(BusinessExecutionMode::configured).thenReturn(alias);
            assertThat(BusinessExecutionMode.route(candidate,false,false,false,false,false,false))
                .isEqualTo(BusinessExecutionMode.Reason.DEFAULT_DAG);
        }
    }
}
