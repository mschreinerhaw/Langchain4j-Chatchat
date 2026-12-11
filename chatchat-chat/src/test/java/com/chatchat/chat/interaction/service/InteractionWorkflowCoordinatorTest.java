package com.chatchat.chat.interaction.service;

import com.chatchat.chat.asset.AssetGuidanceInteractionBridge;
import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.runtime.capability.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InteractionWorkflowCoordinatorTest {
    @Test void publicWebSearchUsesTheGovernedResourceAnswer() {
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        var request = InteractionRequest.builder().query("Search the public web for current news")
            .toolInput(Map.of("webSearch", true)).build();
        var context = InteractionContext.builder().build();
        when(direct.route(request, context, agent)).thenReturn(
            new DirectModelGateway.Reply(TaskRouter.publicWebSearch(0, 0), null, Map.of(), "central bank releases"));
        when(direct.executePublicSearch(request, context, agent, "central bank releases")).thenReturn(
            InteractionResponse.builder().answer("Search results").build());
        var result = new InteractionWorkflowCoordinator(mock(AgentToolPolicyResolver.class), direct, null)
            .execute(request, context, agent, governed);
        assertThat(result.getAnswer()).isEqualTo("Search results");
        verify(direct).executePublicSearch(request, context, agent, "central bank releases");
        verifyNoInteractions(governed);
    }

    @Test void publicWebSearchRejectsPrivateSearchTerms() {
        assertThat(DirectAnswerWorkflow.safePublicQuery("人民银行 2026年12月 新闻发布")).isTrue();
        assertThat(DirectAnswerWorkflow.safePublicQuery("client@example.net account 123456789")).isFalse();
        assertThat(DirectAnswerWorkflow.safePublicQuery("token=private-key")).isFalse();
        assertThat(DirectAnswerWorkflow.safePublicQuery("https://internal.local")).isFalse();
    }

    @Test void compiledRequiredWorkflowStartsNativeWithDeterministicTaskType() {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("fixed"));
        var request = InteractionRequest.builder().query("collect metrics").build();
        when(policy.planningSnapshot(request, agent)).thenReturn(
            WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, "COMPILED_REQUIRED_DATA_WORKFLOW"));
        when(governed.execute(any(), isNull())).thenAnswer(call -> {
            InteractionContext context = call.getArgument(0);
            assertThat(context.taskType()).isEqualTo(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS);
            return InteractionResponse.builder().answer("observed data").build();
        });
        var result = new InteractionWorkflowCoordinator(policy, direct, null)
            .execute(request, InteractionContext.builder().build(), agent, governed);
        assertThat(result.getAnswer()).isEqualTo("observed data");
        verify(governed).execute(any(), isNull());
        verifyNoInteractions(direct);
    }
    @Test void readingStructureAndAnalyzingTheSameAuthorizedFileInvokeCodingOnlyOnce() {
        var policy=mock(AgentToolPolicyResolver.class);
        var direct=mock(DirectAnswerWorkflow.class);var governed=mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent=mock(SkillDefinition.class);when(agent.boundMcpToolNames()).thenReturn(List.of());
        var request=InteractionRequest.builder().query("understand and analyze uploaded originals").toolInput(Map.of("__userAssetIds",List.of("a".repeat(64)))).build();
        var context=InteractionContext.builder().build();
        var route = new TaskRouter.Route(TaskRouter.Type.FILE_ANALYSIS, true, false, false, false, "FILE_ANALYSIS", 0, 1);
        when(direct.route(request, context, agent)).thenReturn(new DirectModelGateway.Reply(route, null, Map.of()));
        when(direct.analyzeFiles(request, context, agent, route)).thenCallRealMethod();
        when(direct.execute(eq(request),any(),eq(agent))).thenAnswer(call->{
            InteractionContext planned=call.getArgument(1);
            assertThat(planned.problemAnalysisPlan()).isNull();
            assertThat(planned.taskType()).isEqualTo(ProblemAnalysisPlan.TaskType.DATA_ANALYSIS);
            return InteractionResponse.builder().answer("reviewed report").build();
        });
        new InteractionWorkflowCoordinator(policy,direct,null).execute(request,context,agent,governed);
        verify(direct,times(1)).execute(eq(request),any(),eq(agent));verifyNoInteractions(governed);
    }
    @Test void governedClineReceivesTheCompleteAuthorizedMixedInputManifest() {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        var request = InteractionRequest.builder().query("compare")
            .toolInput(Map.of("__userAssetIds", List.of("a".repeat(64), "c".repeat(64)))).build();
        var context = InteractionContext.builder().build();
        var first = new ProblemAnalysisPlan.FileInput("one.xlsx", "user-asset:"+"a".repeat(64)+":"+"b".repeat(64),
            "application/xlsx", 100, "b".repeat(64));
        var second = new ProblemAnalysisPlan.FileInput("two.xlsx", "user-asset:"+"c".repeat(64)+":"+"d".repeat(64),
            "application/xlsx", 200, "d".repeat(64));
        when(direct.describeFiles(request)).thenReturn(List.of(first, second));
        when(governed.execute(any(), isNull())).thenReturn(InteractionResponse.builder().answer("delivered").build());
        var coordinator = new InteractionWorkflowCoordinator(policy, direct, null);

        var response = coordinator.execute(request, context, agent, governed);

        assertThat(response.getAnswer()).isEqualTo("delivered");
        var calls = inOrder(direct, governed);
        calls.verify(direct).describeFiles(request);
        calls.verify(governed).execute(argThat(planned -> planned.taskType() == ProblemAnalysisPlan.TaskType.DATA_ANALYSIS
            && planned.authorizedFiles().inputs().equals(List.of(first, second))), isNull());
        verifyNoMoreInteractions(direct);
        verifyNoInteractions(policy);
    }

    @Test void unauthorizedMixedInputIsRejectedBeforeAnyWorkflowDispatch() {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        var request = InteractionRequest.builder().query("compare")
            .toolInput(Map.of("__userAssetIds", List.of("a".repeat(64)))).build();
        when(direct.describeFiles(request)).thenThrow(new SecurityException("Input is not authorized"));

        assertThatThrownBy(() -> new InteractionWorkflowCoordinator(policy, direct, null)
            .execute(request, InteractionContext.builder().build(), agent, governed))
            .isInstanceOf(SecurityException.class);
        verify(direct).describeFiles(request);
        verifyNoMoreInteractions(direct);
        verifyNoInteractions(policy, governed);
    }

    @Test void governedQuestionStartsNativeWithoutJavaIntentClassification() {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        var request = InteractionRequest.builder().query("explain the concept").build();
        var context = InteractionContext.builder().build();
        var entry = WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, "DECLARED_EXECUTION_CONTRACT");
        when(policy.planningSnapshot(request, agent)).thenReturn(entry);
        when(governed.execute(context, null)).thenReturn(InteractionResponse.builder().answer("explanation")
            .metadata(Map.of(WorkflowOutcome.METADATA_KEY, new WorkflowOutcome(WorkflowOutcome.Type.READY_TO_ANSWER,
                "DIRECT_ANSWER_COMPLETED", List.of(), List.of(), true))).build());
        var result = new InteractionWorkflowCoordinator(policy, direct, null).execute(request, context, agent, governed);
        assertThat(result.getAnswer()).isEqualTo("explanation");
        verify(governed).execute(context, null);
        verifyNoInteractions(direct);
    }
    @Test @Timeout(10)
    void nativePlannerOwnsItsChildUntilItReturnsAndUsesCommonCompletion() throws Exception {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var assets = mock(AssetGuidanceInteractionBridge.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        var request = InteractionRequest.builder().query("analyze").build();
        var entry = new WorkflowEntryPlan(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, "DECLARED_EXECUTION_CONTRACT",
            List.of(Map.of("tool", "opaque", "data_type", "TEMPLATE_QUERY")));
        when(policy.planningSnapshot(request, agent)).thenReturn(entry);
        var coordinator = new InteractionWorkflowCoordinator(policy, direct, assets);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> coordinator.execute(request, InteractionContext.builder().build(), agent,
                (context, understanding) -> {
                    assertThat(understanding).isNull();
                    assertThat(context.taskType()).isNull();
                    entered.countDown();
                    try { release.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new CancellationException(); }
                    return InteractionResponse.builder().answer("verified report")
                        .metadata(Map.of("agent", Map.of("publicStatus", "SUCCESS"))).build();
                }));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> result.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            verifyNoInteractions(direct, assets);
            release.countDown();
            var response = result.get(3, TimeUnit.SECONDS);
            assertThat(response.getMetadata()).containsEntry("workflowEntryPlan", entry)
                .containsEntry("runtimeLifecycle", List.of("SELECT_PLANNING_OWNER", "GOVERNED_RUNTIME", "EVALUATE", "COMPLETE"))
                .doesNotContainKeys("problemAnalysisPlan", "capabilityPlan");
            assertThat(((WorkflowOutcome) response.getMetadata().get(WorkflowOutcome.METADATA_KEY)).publicStatus()).isEqualTo("SUCCESS");
            verify(policy, times(1)).planningSnapshot(request, agent);
            verifyNoMoreInteractions(policy);
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void nativeClarificationReturnsWithoutStartingAnotherPlanner() {
        assertNativeOutcome(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME,
            WorkflowOutcome.Type.INPUT_REQUIRED, "NO_PRESENTABLE_RESULT");
    }

    @Test void nativePlanningFailureAfterSemanticEntryIsTerminal() {
        assertNativeOutcome(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS, WorkflowOutcome.Type.FAILED, "FAILED");
    }

    @Test void invalidNativeModelConfigurationIsAnOperationalFailure() {
        assertNativeOutcome(WorkflowEntryPlan.Owner.GOVERNED_RUNTIME, WorkflowOutcome.Type.FAILED, "FAILED");
    }

    @Test void mcpToolBindingCannotBeBypassedByTheDirectRouter() {
        var skill = mock(SkillDefinition.class);
        when(skill.boundMcpToolNames()).thenReturn(List.of("catalog_tool"));
        var request = InteractionRequest.builder().query("What can you do?").build();
        var context = InteractionContext.builder().build();
        var policy = mock(AgentToolPolicyResolver.class);
        when(policy.planningSnapshot(request, skill))
            .thenReturn(WorkflowEntryPlan.of(WorkflowEntryPlan.Owner.PROBLEM_ANALYSIS, "MCP_INTERPRETATION"));
        var direct = mock(DirectAnswerWorkflow.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        when(governed.execute(context, null)).thenReturn(InteractionResponse.builder().answer("Interpretation response")
            .metadata(Map.of()).build());
        var response = new InteractionWorkflowCoordinator(policy, direct, null).execute(request, context, skill, governed);
        assertThat(response.getAnswer()).isEqualTo("Interpretation response");
        var route = (TaskRouter.Route) response.getMetadata().get("taskRoute");
        assertThat(route.reason()).isEqualTo("AGENT_MCP_BINDING_REQUIRES_INTERPRETATION");
        org.mockito.Mockito.verifyNoInteractions(direct);
        org.mockito.Mockito.verify(governed).execute(context, null);
    }

    @Test void planningClarificationRemainsInputRequiredThroughWorkflowProjection() {
        var response = InteractionResponse.builder().answer("Supply the database alias")
            .metadata(Map.of("agent", Map.of("planningAdmissionFailed", true,
                "executionStatus", "INPUT_REQUIRED", "stopReason", WorkflowOutcome.TASK_CLASSIFICATION_CLARIFICATION))).build();
        CapabilityWorkflowRuntime.normalizeOutcome(response);
        var outcome = (WorkflowOutcome) response.getMetadata().get(WorkflowOutcome.METADATA_KEY);
        assertThat(outcome.type()).isEqualTo(WorkflowOutcome.Type.INPUT_REQUIRED);
        assertThat(outcome.publicStatus()).isEqualTo("INPUT_REQUIRED");
    }

    @Test void nativePlanningBudgetKeepsItsPublicStateThroughWorkflowProjection() {
        var response = InteractionResponse.builder().answer("Planning budget exhausted")
            .metadata(Map.of("agent", Map.of(
                "planningAdmissionFailed", true,
                "executionStatus", "MODEL_BUDGET_EXHAUSTED",
                "stopReason", "BUDGET_EXCEEDED",
                "publicStatus", "FAILED"))).build();

        CapabilityWorkflowRuntime.normalizeOutcome(response);

        var outcome = (WorkflowOutcome) response.getMetadata().get(WorkflowOutcome.METADATA_KEY);
        assertThat(outcome.publicStatus()).isEqualTo("MODEL_BUDGET_EXHAUSTED");
        assertThat(outcome.reason()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(outcome.usableResult()).isFalse();
    }

    private void assertNativeOutcome(WorkflowEntryPlan.Owner owner, WorkflowOutcome.Type type, String status) {
        var policy = mock(AgentToolPolicyResolver.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var assets = mock(AssetGuidanceInteractionBridge.class);
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var agent = mock(SkillDefinition.class);
        when(agent.boundMcpToolNames()).thenReturn(List.of("opaque"));
        var request = InteractionRequest.builder().query("inspect authorized observations").build();
        var context = InteractionContext.builder().build();
        var entry = WorkflowEntryPlan.of(owner, "DECLARED_EXECUTION_CONTRACT");
        when(policy.planningSnapshot(request, agent)).thenReturn(entry);
        var outcome = new WorkflowOutcome(type, "NATIVE_PLANNING_OUTCOME", List.of(), List.of(), false);
        when(governed.execute(context, null)).thenReturn(InteractionResponse.builder().answer("Native outcome")
            .metadata(Map.of(WorkflowOutcome.METADATA_KEY, outcome)).build());
        var response = new InteractionWorkflowCoordinator(policy, direct, assets)
            .execute(request, context, agent, governed);
        assertThat(((WorkflowOutcome) response.getMetadata().get(WorkflowOutcome.METADATA_KEY)).publicStatus())
            .isEqualTo(status);
        assertThat(response.getMetadata()).containsEntry("runtimeLifecycle",
            List.of("SELECT_PLANNING_OWNER", "GOVERNED_RUNTIME", "EVALUATE", "COMPLETE"));
        verify(policy).planningSnapshot(request, agent);
        verify(governed).execute(context, null);
        verifyNoInteractions(direct, assets);
    }
}
