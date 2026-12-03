package com.chatchat.agents.orchestration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.tool.ToolRuntimeProperties;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import java.util.*;
import org.junit.jupiter.api.Test;

class ToolReviewerOptimizationTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=ToolWorkflowRole.class,names={"ASSET_DISCOVERY","TEMPLATE_DISCOVERY"},mode=org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE)
    void codingAdmissionNeverCallsAModelAndNeverGuessesDiscovery(ToolWorkflowRole role) {
        ChatModel model=mock(ChatModel.class);
        ToolRegistry registry=mock(ToolRegistry.class);
        when(registry.getToolMetadata(TOOL)).thenReturn(ToolMetadata.builder().metadata(Map.of(
            ToolWorkflowContract.METADATA_KEY,ToolWorkflowContract.declaration(role,"fixture","result.v1"))).build());
        var engine=new AgentOrchestrationEngine(model,registry,
            new ToolRuntimeService(registry,mapper,new ToolRuntimeProperties(),List.of(),List.of()),mapper,new ModelsConfig());
        for (boolean success : List.of(true,false)) {
            var execution=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool",TOOL,success,
                Map.of("rows",List.of(Map.of("amount","153.17"))),null,null,null,1L);
            var review=engine.reviewNativeDiscovery("analyze",Map.of("workflowFamily","DATA_ANALYSIS"),
                null,null,()->false,new InterpretationPlanRuntime.StepReviewRequest(null,null,execution,Map.of(),1,1));
            assertThat(review.metadata()).containsEntry("completionRequiresCline",true);
            assertThat(review.satisfied()).isFalse();
        }
        verifyNoInteractions(model);
    }
    @Test void ordinaryQaDoesNotGuessAnAuthorizedTemplate() {
        ChatModel model=mock(ChatModel.class);
        var review=engine(model).reviewNativeDiscovery("question",Map.of("taskType","QA"),
            null,null,()->false,fixture());
        assertThat(review.metadata()).containsEntry("completionRequiresCline",true).doesNotContainKey("selectedTemplateIds");
        verifyNoInteractions(model);
    }
    @Test void stagedBridgeResolvesAnExplicitCanonicalUserReferenceWithoutModelReview() {
        ChatModel model=mock(ChatModel.class);ToolRegistry registry=mock(ToolRegistry.class);
        when(registry.getToolMetadata(TOOL)).thenReturn(ToolMetadata.builder().metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY,"fixture","asset_query_result.v1"))).build());
        var engine=new AgentOrchestrationEngine(model,registry,new ToolRuntimeService(registry,mapper,new ToolRuntimeProperties(),List.of(),List.of()),mapper,new ModelsConfig());
        var output=Map.<String,Object>of("schemaVersion","asset_query_result.v1","stage","asset","success",true,"possiblyTruncated",false,"returnedCount",1,
            "assets",List.of(Map.of("asset",Map.of("id","canonical-target","name","node-alpha 集群","enabled",true))));
        var execution=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool",TOOL,true,output,null,null,null,1L,
            Map.of("localFactCheckEvidenceType","asset_discovery"));
        var review=engine.reviewNativeDiscovery("分析 node-alpha 集群 的状态",Map.of(),null,null,()->false,
            new InterpretationPlanRuntime.StepReviewRequest(null,null,execution,Map.of(),1,1));
        assertThat(review.metadata()).containsEntry("toolResultReviewMode",com.chatchat.agents.runtime.plan.review.CanonicalAssetReferenceReviewer.MODE);
        assertThat(new com.chatchat.agents.runtime.plan.selection.EvidenceBasedAssetCandidateEvaluator().evaluate(output,review.metadata()).selectedIds())
            .containsExactly("canonical-target");verifyNoInteractions(model);
    }
    @Test void explicitCanonicalAssetSelectionAvoidsModelReviewButSoleUnselectedAssetDoesNot() {
        ChatModel model=mock(ChatModel.class);ToolRegistry registry=mock(ToolRegistry.class);
        when(registry.getToolMetadata(TOOL)).thenReturn(ToolMetadata.builder().metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.ASSET_DISCOVERY,"fixture","asset_query_result.v1"))).build());
        var engine=new AgentOrchestrationEngine(model,registry,new ToolRuntimeService(registry,mapper,new ToolRuntimeProperties(),List.of(),List.of()),mapper,new ModelsConfig());
        var output=Map.<String,Object>of("schemaVersion","asset_query_result.v1","success",true,"possiblyTruncated",false,
            "returnedCount",1,"assets",List.of(Map.of("asset",Map.of("id","canonical-target","name","node-alpha","enabled",true))));
        var execution=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool",TOOL,true,output,null,null,null,1L,
            Map.of("resolvedInput",Map.of("filters",Map.of("assetName","node-alpha"))));
        var review=engine.reviewNativeDiscovery("inspect the configured target",Map.of(),null,null,()->false,
            new InterpretationPlanRuntime.StepReviewRequest(null,null,execution,Map.of(),1,1));
        assertThat(review.metadata()).containsEntry("toolResultReviewMode",com.chatchat.agents.runtime.plan.review.CanonicalAssetReferenceReviewer.MODE);
        var projected=new com.chatchat.agents.runtime.plan.selection.EvidenceBasedAssetCandidateEvaluator().evaluate(output,review.metadata());
        assertThat(projected.selectedIds()).containsExactly("canonical-target");verifyNoInteractions(model);
        var ambiguous=new InterpretationPlanRuntime.StepExecution(1,"mcp_tool",TOOL,true,
            Map.of("assets",List.of(Map.of("assetId","canonical-target"))),null,null,null,1L);
        var needsReview=engine.reviewNativeDiscovery("inspect another target",Map.of(),null,null,()->false,
            new InterpretationPlanRuntime.StepReviewRequest(null,null,ambiguous,Map.of(),1,1));
        assertThat(needsReview.metadata()).containsEntry("toolResultReviewUnavailable",true);
        verifyNoInteractions(model);
    }
    static final String TOOL="publisher_declared_discovery";
    final ObjectMapper mapper=new ObjectMapper();
    AgentOrchestrationEngine engine(ChatModel model) {
        ToolRegistry registry=mock(ToolRegistry.class);
        when(registry.getToolMetadata(TOOL)).thenReturn(ToolMetadata.builder().metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
            ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY,"fixture","template_query.v1"))).build());
        return new AgentOrchestrationEngine(model,registry,new ToolRuntimeService(registry,mapper,new ToolRuntimeProperties(),List.of(),List.of()),mapper,new ModelsConfig());
    }
    InterpretationPlanRuntime.StepReviewRequest fixture() {
        List<Map<String,Object>> candidates=new ArrayList<>();
        for(int i=1;i<=30;i++)candidates.add(Map.of("templateId","candidate-"+i,"name","Candidate "+i,
            "description","declared-shared-capability ".repeat(35),"capabilitySpec",Map.of("measure","distinct-measure-"+i),
            "parameterSchema",Map.of("description","shared-parameter-schema ".repeat(45)),
            "templateConfig",Map.of("privateExecutor","DO_NOT_SEND_EXECUTOR".repeat(500))));
        var execution=new InterpretationPlanRuntime.StepExecution(20,"mcp_tool",TOOL,true,Map.of("templates",candidates,"hasMore",false),null,null,null,1L);
        return new InterpretationPlanRuntime.StepReviewRequest(null,null,execution,Map.of(),1,1,"fixture-run");
    }
}
