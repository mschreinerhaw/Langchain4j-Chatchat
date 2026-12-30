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
            var result = engine.executeAgent("analysis","tenant",List.of("catalog"),"system","model",List.of(),
                List.of(),"agent","request","conversation","user",0,List.of(),false,
                Map.of(BusinessExecutionMode.OWNER,BusinessExecutionMode.OPENCODE,"__agentRunId","run",
                    "__agentMaxModelCalls",4,"__agentTokenBudget",20000L,
                    com.chatchat.common.runtime.coding.AnalysisExecutionDeadline.ATTRIBUTE,java.time.Instant.now().plusSeconds(30)));
            assertThat(result.metadata()).containsEntry("executionStatus","SUCCESS")
                .containsEntry("nativeBusinessModelCallsLimit",4L).containsEntry("nativeBusinessTokenLimit",20000L)
                .containsEntry("orchestrationExecutionMode","OPENCODE_BUSINESS");
            assertThat(result.answer()).contains("workflow:"+id);
            verify(port).autonomousBusiness(any(),any(),any(),any(),any(),any());
            verifyNoInteractions(model);
        }
    }
}
