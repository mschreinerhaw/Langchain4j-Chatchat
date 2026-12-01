package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class InterpretationPlanEnhancementTest {
    private static final String VALID_PLAN = """
        {"version":"1.0","intent":{"type":"reasoning","goal":"Explain the principle","risk_level":"low"},
         "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
         "plan":{"steps":[{"id":1,"action_type":"final_answer","tool_name":"",
             "input":{"answer":"Explanation"},"depends_on":[]}]},
         "execution_policy":{"max_steps":1,"allow_parallel":false,"allow_tool":[],"deny_tool":[]},
         "review":{"self_check":{"tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[]}}
        """;
    private static final String EXPLANATION = """
        {"user_intent":"Explain the principle","analysis_requirement":"Explain the principle",
         "tool_calls":[],"required_data":[]}
        """;
    private final Map<String,Object> usage = new HashMap<>();
    private final AgentPlanner planner = new AgentPlanner(mock(ToolRegistry.class), new ObjectMapper());

    @Test void formalPlanningStartsNativeBeforeAnyJavaModelCall() {
        var nativeCalls = new AtomicInteger();
        planner.setPlanEnhancement(request -> {
            nativeCalls.incrementAndGet();
            assertThat(request.context().path("query").asText()).isEqualTo("Explain the principle");
            assertThat(request.context().has("initialOutput")).isFalse();
            return new InterpretationPlanEnhancementPort.Result("DELIVERED","native-test","digest",VALID_PLAN,1,100);
        });
        var result = planner.plan(request(false));
        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().executionPlan()).containsEntry("plannerGenerationMode","CLINE_NATIVE");
        assertThat(nativeCalls).hasValue(1);
        assertThat(usage).containsEntry("invocations", 0);
    }

    @Test void aCheckpointKeepsExecutionWithClineWhereasACompletedDeliveryPermitsRuntimeExecution() {
        planner.setPlanEnhancement(ignored -> new InterpretationPlanEnhancementPort.Result(
            InterpretationPlanEnhancementPort.PLAN_COMPLETED, "native-test", "digest", VALID_PLAN, 1, 100));
        var checkpoint = planner.plan(request(false)).decision().executionPlan();
        assertThat(checkpoint).containsEntry("plannerEnhancementStatus", "PLAN_ACCEPTED")
            .containsEntry("plannerEnhancementExecutionOwner", "CLINE");
        assertThatThrownBy(() -> AgentOrchestrationEngine.requireRuntimePlanExecutionAuthority(checkpoint))
            .isInstanceOf(IllegalStateException.class).hasMessage("CLINE_NATIVE_EXECUTION_HANDOFF_REQUIRED");

        planner.setPlanEnhancement(ignored -> new InterpretationPlanEnhancementPort.Result(
            "DELIVERED", "native-test", "digest", VALID_PLAN, 1, 100));
        var delivered = planner.plan(request(false)).decision().executionPlan();
        assertThat(delivered).doesNotContainKey("plannerEnhancementExecutionOwner");
        assertThatCode(() -> AgentOrchestrationEngine.requireRuntimePlanExecutionAuthority(delivered))
            .doesNotThrowAnyException();
    }

    @Test void nativePlanningReusesAuthorityValidationAndSettlement() {
        var nativeCalls = new AtomicInteger();
        planner.setPlanEnhancement(request -> {
            nativeCalls.incrementAndGet();
            assertThat(request.context().has("initialOutput")).isFalse();
            assertThat(request.context().has("schema")).isFalse();
            assertThat(request.maxTokens()).isBetween(1L, 80000L);
            assertThat(planner.reviewEnhancementCandidate(EXPLANATION, request.context()).status()).isEqualTo("PASSED");
            assertThat(planner.reviewEnhancementCandidate(VALID_PLAN, request.context()).status()).isEqualTo("REJECTED");
            var rejected = planner.reviewEnhancementCandidate("{}", request.context());
            assertThat(rejected.status()).isEqualTo("REJECTED");
            assertThat(rejected.contractVersion()).isEqualTo("1.0");
            assertThat(rejected.issues()).anySatisfy(issue -> assertThat(issue.field()).isEqualTo("$"));
            return new InterpretationPlanEnhancementPort.Result("DELIVERED","native-test","digest",EXPLANATION,2,4000);
        });
        var result = planner.plan(request(false));
        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().executionPlan()).containsEntry("plannerEnhancementStatus","PLAN_ACCEPTED");
        assertThat(usage).containsEntry("nativePlanningTokensCharged",4000L);
        assertThat(nativeCalls).hasValue(1);
        assertThat(usage).containsEntry("invocations", 0);
    }

    @Test void liveClineCheckpointKeepsNativeStepIdentitiesAndRejectsNativeCycles() {
        String nativePlan = VALID_PLAN.replace("\"id\":1", "\"id\":17");
        planner.setPlanEnhancement(request -> {
            var context = (com.fasterxml.jackson.databind.node.ObjectNode) request.context();
            context.put("contractVersion", "interpretation-plan-enhancement.v1");
            context.put("clineOwnsExecution", true);
            assertThat(planner.reviewEnhancementCandidate(nativePlan, context).status()).isEqualTo("PASSED");
            String cycle = nativePlan.replace("\"depends_on\":[]", "\"depends_on\":[17]");
            assertThat(planner.reviewEnhancementCandidate(cycle, context).status()).isEqualTo("REJECTED");
            return new InterpretationPlanEnhancementPort.Result(
                InterpretationPlanEnhancementPort.PLAN_COMPLETED, "native-test", "digest", nativePlan, 1, 100);
        });
        var result = planner.plan(request(false));
        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().interpretationPlan().steps())
            .extracting(com.chatchat.agents.runtime.plan.InterpretationPlan.Step::id).containsExactly(17);
    }

    @Test void userManagedPlanningIgnoresParentModelBudgetButStillSettlesUsageAndCancels() {
        planner.setPlanEnhancement(new InterpretationPlanEnhancementPort() {
            @Override public Limits limits() { return new Limits(-1, -1, -1, MAX_PLAN_BYTES); }
            @Override public Result enhance(Request request) {
                assertThat(request.maxTokens()).isEqualTo(-1);
                assertThat(request.deadline()).isEqualTo(
                    com.chatchat.common.runtime.coding.CodingTaskContract.Budget.USER_MANAGED_DEADLINE);
                return new Result("DELIVERED", "native-test", "digest", VALID_PLAN, 101, 2_000_000);
            }
        });
        assertThat(planner.plan(request(false)).plan().valid()).isTrue();
        assertThat(usage).containsEntry("nativePlanningTokensCharged", 2_000_000L);
        assertThatThrownBy(() -> planner.plan(request(true))).isInstanceOf(CancellationException.class);
    }

    @Test void rejectsAClaimedDeliveryWithAnInvalidPlanWithoutRedispatching() {
        var nativeCalls = new AtomicInteger();
        planner.setPlanEnhancement(ignored -> {
            nativeCalls.incrementAndGet();
            return new InterpretationPlanEnhancementPort.Result("DELIVERED","native-test","digest","{}",2,4000);
        });
        var result = planner.plan(request(false));
        assertThat(result.plan().valid()).isFalse();
        assertThat(result.decision().executionPlan()).containsEntry("plannerEnhancementStatus","PLAN_REJECTED");
        assertThat(nativeCalls).hasValue(1);
        assertThat(usage).containsEntry("invocations", 0);
    }

    @Test void refusesAnUnauthorizedNativePlanAndDoesNotDispatchCancelledWork() {
        var nativeCalls = new AtomicInteger();
        String unauthorized = VALID_PLAN.replace("\"action_type\":\"final_answer\",\"tool_name\":\"\"",
            "\"action_type\":\"mcp_tool\",\"tool_name\":\"unpublished\"");
        planner.setPlanEnhancement(request -> {
            nativeCalls.incrementAndGet();
            return new InterpretationPlanEnhancementPort.Result("DELIVERED","native-test","digest",unauthorized,1,100);
        });
        assertThat(planner.plan(request(false)).plan().valid()).isFalse();
        assertThatThrownBy(() -> planner.plan(request(true))).isInstanceOf(CancellationException.class);
        assertThat(nativeCalls).hasValue(1);
        assertThat(usage).containsEntry("invocations", 0);
    }

    @Test void unconfiguredNativePlannerFailsClosed() {
        var result = planner.plan(request(false));
        assertThat(result.plan().valid()).isFalse();
        assertThat(result.decision().executionPlan()).containsEntry("plannerEnhancementStatus","NATIVE_PLANNING_UNAVAILABLE");
        assertThat(usage).containsEntry("invocations", 0);
    }

    @Test void incompleteNativeUsageRetainsTheReservation() {
        var budget = new NativePlanningBudget(usage, 100, 0);
        long reservation = budget.reserve(80);
        assertThat(reservation).isEqualTo(80);
        budget.settle(reservation, -1, 2);
        assertThat(usage).containsEntry("nativePlanningTokensCharged", 80L)
            .containsEntry("nativePlanningModelCalls", 2L);
        assertThat(budget.reserve(80)).isEqualTo(20);
        assertThat(budget.reserve(1)).isZero();
    }

    @Test void nativePlanningDoesNotDispatchWithoutVerifiablePriceWhenCostIsCapped() {
        var budget = new NativePlanningBudget(usage, 100, 0.01);
        assertThat(budget.reserve(100)).isZero();
    }

    @Test void budgetStopAndContractRejectionHaveDifferentPublicOutcomes() {
        var budget = com.chatchat.agents.orchestration.presentation.AgentLifecyclePresentationPolicy
            .planFailure("BUDGET_EXCEEDED").outcome();
        var deadline = com.chatchat.agents.orchestration.presentation.AgentLifecyclePresentationPolicy
            .planFailure("DEADLINE_EXCEEDED").outcome();
        var rejected = com.chatchat.agents.orchestration.presentation.AgentLifecyclePresentationPolicy
            .planFailure("PLAN_REJECTED").outcome();
        assertThat(budget.publicStatus()).isEqualTo("MODEL_BUDGET_EXHAUSTED");
        assertThat(deadline.publicStatus()).isEqualTo("TIME_BUDGET_EXHAUSTED");
        assertThat(rejected.reason()).isEqualTo("invalid_interpretation_plan");
        assertThat(rejected.usableResult()).isFalse();
    }

    private AgentPlanningRequest request(boolean cancelled) {
        var scope = new KernelDataScope("tenant","user","request","conversation","run",null,Map.of());
        return new AgentPlanningRequest(new NativePlanningBudget(usage, 80000, 0),"Explain the principle","",List.of(),List.of(),
            List.of(),List.of(),List.of(),false,false,null,null,Map.of("__agentRunId","run"),
            new AgentPlanningRequest.PlanEnhancementContext(scope, "logical-model", () -> 30000, () -> cancelled));
    }
}
