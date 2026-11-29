package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.agents.orchestration.planning.model.PlannerValidationContext;

import com.chatchat.agents.orchestration.AgentPlanner;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.runtime.plan.InterpretationPlan;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.ToolParameter;
import com.chatchat.common.tool.ToolProtocolDriverContract;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AgentPlannerTest {

    @Test
    void admitsPublisherDeclaredTemplateDiscoveryMaterializedOutsidePlannerVisibleTools() {
        String asset = "mcp_chatchat_mcp_server_api_service_query";
        String template = "mcp_chatchat_mcp_server_api_template_query";
        String execute = "mcp_chatchat_mcp_server_api_template_execute";
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"mixed","goal":"query customer trading and assets","risk_level":"low"},
              "context":{"key_facts":["customer: 070200046604"],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_api_service_query",
                 "input":{"query":"customer trading and assets"},"depends_on":[]},
                {"id":2,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_api_template_execute",
                 "input":{"templateId":"{{step1.templateId}}","parameters":{"customer_id":"070200046604"}},
                 "depends_on":[1]},
                {"id":3,"action_type":"final_answer","tool_name":"","input":{"answer":"pending evidence"},
                 "depends_on":[2]}
              ]},
              "execution_policy":{"max_steps":3,"allow_parallel":true,
                "allow_tool":["mcp_chatchat_mcp_server_api_service_query","mcp_chatchat_mcp_server_api_template_execute"],
                "deny_tool":[],"max_rewrite_times":1,"fallback_mode":"partial_result"},
              "review":{"self_check":{"completeness_score":1.0,"hallucination_risk":0.0,
                "tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", asset, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(asset)));

        PlannerExecutionResult result = planner.decideNextAction(
            model, "query customer 070200046604", "", List.of(asset, execute),
            List.of(), List.of(), List.of(), List.of(asset, execute), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1, "authoritativeWorkflowDag", authoritativeDag));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().reason()).isNotEqualTo("invalid_interpretation_plan");
        assertThat(result.decision().interpretationPlan().steps())
            .extracting(InterpretationPlan.Step::toolName).contains(template);
        assertThat(result.decision().interpretationPlan().executionPolicy().maxSteps()).isEqualTo(4);
        assertThat(result.decision().interpretationPlan().executionPolicy().allowTool()).contains(template);
        assertThat(result.decision().interpretationPlan().executionPolicy().maxRewriteTimes()).isEqualTo(1);
    }

    @Test
    void rejectsConflictingOptionalToolFieldsAndStopsAfterSameError() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return """
                    {"version":"1.0","intent":{"type":"mixed","goal":"test"},"plan":{"steps":[]},
                     "review":{"optional_tool_decisions":[
                       {"tool":"workflow_schema_lookup","tool_name":"workflow_standard_lookup","decision":"SKIP"}]}}
                    """ + "\n".repeat(calls.incrementAndGet());
            }
        };
        var result = planner.decideNextAction(model, "test", "", List.of("workflow_standard_lookup"),
            List.of(), List.of(), List.of(), List.of(), false, false, null, null,
            Map.of("plannerMaxRepairAttempts", 3, "plannerOptionalTools", List.of("workflow_standard_lookup")));
        assertThat(calls).hasValue(2);
        assertThat(result.plan().valid()).isFalse();
        assertThat(result.plan().issues()).contains("Conflicting fields: tool_name and tool");
        assertThat(result.decision().executionPlan()).containsEntry("plannerFailureClass", "R1")
            .containsEntry("plannerRepairStopReason", "repeated_validation_failure");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsItemLevelEvidenceContractFromPlannerSemantics() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        InterpretationPlan plan = new InterpretationPlan("1.0", null, null,
            new InterpretationPlan.Plan(List.of(
                new InterpretationPlan.Step(1, "mcp_tool", "source-a", Map.of(), List.of(), null,
                    new InterpretationPlan.Validation(null, "non_empty", null,
                        com.chatchat.agents.assessment.TaskContract.EvidenceImportance.REQUIRED)),
                new InterpretationPlan.Step(2, "mcp_tool", "source-b", Map.of(), List.of(), null,
                    new InterpretationPlan.Validation(null, "non_empty", null,
                        com.chatchat.agents.assessment.TaskContract.EvidenceImportance.OPTIONAL)),
                new InterpretationPlan.Step(3, "final_answer", "", Map.of(), List.of(1), null, null))),
            null, null);
        Method method = AgentPlanner.class.getDeclaredMethod(
            "evidenceItems", InterpretationPlan.class, List.class);
        method.setAccessible(true);

        List<com.chatchat.agents.assessment.TaskContract.EvidenceItem> items =
            (List<com.chatchat.agents.assessment.TaskContract.EvidenceItem>) method.invoke(
                planner, plan, List.of("source-b"));

        assertThat(items).extracting(
            com.chatchat.agents.assessment.TaskContract.EvidenceItem::importance)
            .containsExactly(
                com.chatchat.agents.assessment.TaskContract.EvidenceImportance.REQUIRED,
                com.chatchat.agents.assessment.TaskContract.EvidenceImportance.OPTIONAL);
        assertThat(items).extracting(
            com.chatchat.agents.assessment.TaskContract.EvidenceItem::sourceTool)
            .containsExactly("source-a", "source-b");
    }

    @Test
    void plainMarkdownCannotBecomeAnAdmittedPlanAfterBoundedRepair() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        AtomicInteger calls = new AtomicInteger();
        String report = """
            # 持仓分析报告

            ## 当前结论

            | 证券代码 | 数量 | 累计盈亏 |
            |---|---:|---:|
            | 600839 | 15,900 | 2,088.42 |

            ## 下一步观察

            1. 核对当日盈亏。
            2. 核对成本口径和费用。
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                calls.incrementAndGet();
                return report;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "分析持仓", "", List.of("asset_query"), List.of(), List.of(), List.of(),
            List.of(), true, false, null, null, Map.of("plannerMaxRepairAttempts", 3)
        );

        assertThat(calls).hasValue(2);
        assertThat(result.decision().reason()).isEqualTo("non_json_response");
        assertThat(result.decision().executionPlan())
            .containsEntry("plannerRepairStopReason", "repeated_validation_failure");
        assertThat(result.candidateAnswer()).isNull();
        assertThat(result.plan().valid()).isFalse();

    }

    @Test
    void authoritativeWorkflowDagAllowsIndependentMandatoryBranchAndRepairsModelEdge() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String assetTool = "workflow_asset_lookup";
        String schemaTool = "workflow_schema_lookup";
        String standardTool = "workflow_standard_lookup";
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"validate design","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{
                "steps":[
                  {"id":1,"action_type":"mcp_tool","tool_name":"workflow_asset_lookup","input":{},"depends_on":[]},
                  {"id":2,"action_type":"mcp_tool","tool_name":"workflow_schema_lookup","input":{},"depends_on":[1]},
                  {"id":3,"action_type":"mcp_tool","tool_name":"workflow_standard_lookup","input":{},"depends_on":[2]},
                  {"id":4,"action_type":"final_answer","tool_name":"","input":{"answer":"done"},"depends_on":[1,2,3]}
                ],
                "dependency_contracts":[
                  {"from":1,"to":2,"required":true},
                  {"from":2,"to":3,"required":true}
                ],
                "edge_contracts":[],
                "bindings":[]
              },
              "execution_policy":{"max_steps":4,"allow_parallel":false,
                "allow_tool":["workflow_asset_lookup","workflow_schema_lookup","workflow_standard_lookup"],
                "deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.9,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", assetTool, "dependsOnTools", List.of()),
            Map.of("tool", schemaTool, "dependsOnTools", List.of(assetTool)),
            Map.of("tool", standardTool, "dependsOnTools", List.of())
        );

        PlannerExecutionResult result = planner.decideNextAction(
            model, "validate table", "",
            List.of(assetTool, schemaTool, standardTool), List.of(), List.of(), List.of(),
            List.of(assetTool, schemaTool, standardTool), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1, "authoritativeWorkflowDag", authoritativeDag));

        assertThat(result.plan().valid()).isTrue();
        InterpretationPlan.Step standardStep = result.decision().interpretationPlan().steps().stream()
            .filter(step -> standardTool.equals(step.toolName()))
            .findFirst().orElseThrow();
        assertThat(standardStep.dependsOn()).isEmpty();
        assertThat(result.decision().executionPlan())
            .containsKey("planTransformation")
            .containsEntry("planTransformationValidationState", "ACCEPTED")
            .doesNotContainKeys("eventKind", "eventState", "repairEvent");
    }

    @Test
    void authoritativeFinalBarrierRepairsMissingIndependentMandatoryBranch() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String firstTool = "workflow_first_lookup";
        String secondTool = "workflow_second_lookup";
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"run configured workflow","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{
                "steps":[
                  {"id":1,"action_type":"mcp_tool","tool_name":"workflow_first_lookup","input":{},"depends_on":[]},
                  {"id":2,"action_type":"mcp_tool","tool_name":"workflow_second_lookup","input":{},"depends_on":[1]},
                  {"id":3,"action_type":"final_answer","tool_name":"","input":{"answer":"done"},"depends_on":[1]}
                ],
                "dependency_contracts":[{"from":1,"to":2,"required":true}],
                "edge_contracts":[],
                "bindings":[]
              },
              "execution_policy":{"max_steps":3,"allow_parallel":false,
                "allow_tool":["workflow_first_lookup","workflow_second_lookup"],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.4,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":["workflow_second_lookup"]},"fallback_plan":[]}
            }
            """;
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                calls.incrementAndGet();
                return response;
            }
        };
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", firstTool, "dependsOnTools", List.of()),
            Map.of("tool", secondTool, "dependsOnTools", List.of())
        );

        PlannerExecutionResult result = planner.decideNextAction(
            model, "run workflow", "",
            List.of(firstTool, secondTool), List.of(), List.of(), List.of(),
            List.of(firstTool, secondTool), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 3, "authoritativeWorkflowDag", authoritativeDag));

        assertThat(calls).hasValue(1);
        assertThat(result.plan().valid()).isTrue();
        InterpretationPlan.Step finalStep = result.decision().interpretationPlan().steps().stream()
            .filter(InterpretationPlan.Step::finalAnswerAction)
            .findFirst()
            .orElseThrow();
        assertThat(finalStep.dependsOn()).containsExactlyInAnyOrder(1, 2);
        assertThat(result.decision().executionPlan())
            .containsKey("planTransformation")
            .containsEntry("planTransformationValidationState", "ACCEPTED")
            .containsEntry("plannerGenerationCount", 1)
            .doesNotContainKeys("eventKind", "eventState", "repairEvent");
    }

    @Test
    void repairsUnescapedQuotesInsideInterpretationPlanMarkdownAnswer() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "data_query", "goal": "render observed data", "risk_level": "low"},
              "context": {"key_facts": [], "assumptions": [], "missing_info": [], "constraints": []},
              "plan": {
                "steps": [{
                  "id": 1,
                  "action_type": "final_answer",
                  "tool_name": "",
                  "input": {"answer": "## 查询结果\\n\\n若无记录则标注"无委托数据记录"，不得填充占位数据。"},
                  "depends_on": []
                }],
                "edge_contracts": [],
                "dependency_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 1,
                "allow_parallel": false,
                "allow_tool": [],
                "deny_tool": [],
                "timeout_ms": 30000,
                "fallback_mode": "partial_result"
              },
              "review": {
                "self_check": {"tool_sufficiency": true, "missing_steps": []},
                "fallback_plan": []
              }
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod(
            "parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, null);

        assertThat(decision).isNotNull();
        assertThat(decision.interpretationPlan()).isNotNull();
        assertThat(decision.answer()).contains("无委托数据记录", "## 查询结果");
    }

    @Test
    void repairsUnescapedNewlinesInsideInterpretationPlanMarkdownAnswer() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "data_query", "goal": "render observed data", "risk_level": "low"},
              "context": {"key_facts": [], "assumptions": [], "missing_info": [], "constraints": []},
              "plan": {
                "steps": [{
                  "id": 1,
                  "action_type": "final_answer",
                  "tool_name": "final_answer",
                  "input": {"answer": "## Query result

            No verified business data is available."},
                  "depends_on": []
                }],
                "edge_contracts": [],
                "dependency_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 1,
                "allow_parallel": false,
                "allow_tool": [],
                "deny_tool": [],
                "timeout_ms": 30000,
                "fallback_mode": "partial_result"
              },
              "review": {
                "self_check": {"tool_sufficiency": true, "missing_steps": []},
                "fallback_plan": []
              }
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod(
            "parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, null);

        assertThat(decision).isNotNull();
        assertThat(decision.interpretationPlan()).isNotNull();
        assertThat(decision.answer()).isEqualTo("## Query result\n\nNo verified business data is available.");
    }

    @Test
    void parsesInterpretationPlanWhoseFinalAnswerContainsMarkdownCodeFence() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "design", "goal": "design a table", "risk_level": "low"},
              "context": {"key_facts": [], "assumptions": [], "missing_info": [], "constraints": []},
              "plan": {
                "steps": [{
                  "id": 1,
                  "action_type": "final_answer",
                  "tool_name": "",
                  "input": {"answer": "## Draft\\n\\n```sql\\nCREATE TABLE position (id BIGINT);\\n```"},
                  "depends_on": []
                }],
                "edge_contracts": [],
                "dependency_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 1,
                "allow_parallel": false,
                "allow_tool": [],
                "deny_tool": [],
                "timeout_ms": 30000
              },
              "review": {
                "self_check": {"tool_sufficiency": true, "missing_steps": []},
                "fallback_plan": []
              }
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod(
            "parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, null);

        assertThat(decision).isNotNull();
        assertThat(decision.interpretationPlan()).isNotNull();
        assertThat(decision.reason()).isEqualTo("interpretation_plan_final_answer");
        assertThat(decision.answer()).contains("```sql", "CREATE TABLE position");
    }

    @Test
    void quoteRepairDoesNotHideMissingJsonPropertyComma() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method parseDecision = AgentPlanner.class.getDeclaredMethod(
            "parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);

        AgentDecision decision = (AgentDecision) parseDecision.invoke(
            planner, "{\"action\":\"final\",\"answer\":\"ok\" \"reason\":\"missing comma\"}", null);

        assertThat(decision).isNull();
    }

    @Test
    void propagatesStructuredDraftArtifactContractWithoutKeywordInference() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"reasoning","goal":"produce governed artifact","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[{
                "id":1,
                "action_type":"final_answer",
                "tool_name":"",
                "input":{
                  "answer":"artifact body",
                  "artifact_contract":{
                    "artifact_type":"DDL",
                    "delivery_mode":"DRAFT",
                    "execution_status":"NOT_EXECUTED",
                    "authorization_status":"NOT_APPLICABLE_TO_DRAFT",
                    "human_review_required":true,
                    "assumptions":[],
                    "disclosure":"> review required"
                  }
                },
                "depends_on":[]
              }]},
              "execution_policy":{"max_steps":1,"allow_parallel":false,"allow_tool":[],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":1.0,"hallucination_risk":0.0,"tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "opaque request", "", List.of(), List.of(), List.of(), List.of(),
            List.of(), false, false, null, null, Map.of("plannerMaxRepairAttempts", 1));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().executionPlan())
            .containsKey("artifactContract");
        assertThat((Map<String, Object>) result.decision().executionPlan().get("artifactContract"))
            .containsEntry("artifact_type", "DDL")
            .containsEntry("delivery_mode", "DRAFT")
            .containsEntry("execution_status", "NOT_EXECUTED");
    }

    @Test
    void parsesPlanningAndCandidateAnswerAsIndependentProducts() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String envelope = """
            {
              "planning":{
                "version":"1.0",
                "intent":{"type":"design","goal":"设计通用表","risk_level":"low"},
                "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
                "plan":{"steps":[{
                  "id":1,
                  "action_type":"final_answer",
                  "tool_name":"",
                  "input":{"answer":""},
                  "depends_on":[]
                }]},
                "execution_policy":{"max_steps":1,"allow_parallel":false,"allow_tool":[],"deny_tool":[],"max_rewrite_times":0,"fallback_mode":"safe_answer"},
                "review":{"self_check":{"completeness_score":0.8,"hallucination_risk":0.1,"tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[]}
              },
              "candidate_answer":{
                "content":"# 通用表设计\\n\\n这是独立的业务成果。",
                "type":"design_advice"
              }
            }
            """;
        var modelCalls = new java.util.concurrent.atomic.AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                modelCalls.incrementAndGet();
                return envelope;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "设计通用表", "", List.of(), List.of(), List.of(), List.of(),
            List.of(), false, false, null, null, Map.of("plannerMaxRepairAttempts", 3, "experiencePrior", Map.of("failedCount", 2)));

        assertThat(result.plan().valid()).isTrue();
        assertThat(modelCalls).hasValue(1);
        assertThat(result.candidateAnswer().content()).contains("独立的业务成果");
        assertThat(result.candidateAnswer().type()).isEqualTo("design_advice");
        assertThat(result.decision().answer()).contains("独立的业务成果");
    }

    @Test
    void invalidPlanRetainsRepairTextWithoutPublishableCandidate() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String malformedPlan = """
            {
              "intent":{"type":"reasoning","goal":"设计通用客户信息表" "risk_level":"low"},
              "plan":{"steps":[{
                "id":1,
                "action_type":"final_answer",
                "tool_name":"",
                "input":{"answer":"# 客户信息表设计\\n\\n| 字段 | 类型 |\\n|---|---|\\n| cust_id | BIGINT |"},
                "depends_on":[],
                "output_contract":{"type":"text"}
              }]}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return malformedPlan;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model,
            "请设计一张通用客户信息表",
            "",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            false,
            false,
            null,
            null,
            Map.of("plannerMaxRepairAttempts", 1)
        );

        assertThat(result.plan().valid()).isFalse();
        assertThat(result.plan().executable()).isFalse();
        assertThat(result.candidateAnswer()).isNull();
        assertThat(result.decision().answer()).contains("cust_id");
        assertThat(result.taskContract().evidenceRequirement())
            .isEqualTo(com.chatchat.agents.assessment.TaskContract.EvidenceRequirement.OPTIONAL);
        assertThat(result.decision().executionPlan())
            .containsEntry("plannerCandidateAnswerPreserved", true)
            .containsEntry("protectedCandidateAnswer", true);
    }

    @Test
    void malformedEnvelopeCannotPublishRecoveredAnswer() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String malformedEnvelope = """
            {
              "planning":{
                "intent":{"type":"design","goal":"design customer table" "risk_level":"low"},
                "plan":{"steps":[{
                  "id":1,
                  "action_type":"final_answer",
                  "tool_name":"",
                  "input":{"answer":"# Customer table\\n\\n```sql\\nCREATE TABLE dim_customer (customer_id BIGINT);\\n```"},
                  "depends_on":[],
                  "output_contract":{"type":"text"}
                }]}
              },
              "candidate_answer":{"content":"","type":"answer"}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return malformedEnvelope;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model,
            "design customer table",
            "",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            false,
            false,
            null,
            null,
            Map.of("plannerMaxRepairAttempts", 1)
        );

        assertThat(result.plan().valid()).isFalse();
        assertThat(result.decision().reason()).isEqualTo("non_json_response");
        assertThat(result.decision().answer())
            .contains("# Customer table")
            .contains("CREATE TABLE dim_customer")
            .doesNotContain("\"planning\"");
        assertThat(result.candidateAnswer()).isNull();
    }

    @Test
    void plannerPromptPublishesAgentConfiguredBudgetAsHardCeilings() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt", String.class, String.class, List.class, List.class, List.class,
            List.class, List.class, boolean.class, boolean.class, String.class, String.class, Map.class);
        method.setAccessible(true);

        String prompt = (String) method.invoke(
            planner,
            "检查数据库状态",
            "",
            List.of("database_asset_search"),
            List.of(), List.of(), List.of(), List.of(),
            false, false, null, null,
            Map.of("mcpWorkflow", Map.of(
                "executionStrategy", Map.of(
                    "maxSteps", 3,
                    "costBudget", 7.5,
                    "latencyBudgetMs", 60000
                )
            ))
        );

        assertThat(prompt)
            .contains("single source of truth")
            .contains("Do not emit candidate_answer")
            .doesNotContain("Planner Response envelope")
            .contains("authoritative hard ceilings")
            .contains("execution_policy.max_steps MUST be <= 3")
            .contains("no more than 3 steps")
            .contains("execution_policy.cost_budget MUST be <= 7.5")
            .contains("execution_policy.latency_budget_ms MUST be <= 60000")
            .contains("never raise or ignore an Agent-configured ceiling");
    }

    @Test
    void plannerPromptAlwaysIncludesAuthoritativeRuntimeDateEvenWithoutWebCrawlerTools() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt", String.class, String.class, List.class, List.class, List.class,
            List.class, List.class, boolean.class, boolean.class, String.class, String.class, Map.class);
        method.setAccessible(true);
        String prompt = (String) method.invoke(
            planner,
            "\u8bf7\u6839\u636e\u4eca\u65e5\u8d22\u7ecf\u8d44\u8baf\u751f\u6210\u590d\u76d8",
            "",
            List.of("mcp_chatchat_mcp_server_news_search"),
            List.of(), List.of(), List.of(),
            List.of("mcp_chatchat_mcp_server_news_search"),
            true, false, null, null,
            Map.of("timezone", "Asia/Shanghai")
        );

        assertThat(prompt)
            .contains("Authoritative Runtime temporal context")
            .contains("Current date is " + java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")))
            .contains("timezone Asia/Shanghai")
            .contains("Never infer a different current date from model memory");
    }

    @Test
    void plannerLoadsProtocolRulesPublishedByAnUnknownAvailableTool() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt", String.class, String.class, List.class, List.class, List.class,
            List.class, List.class, boolean.class, boolean.class, String.class, String.class, Map.class);
        method.setAccessible(true);

        String prompt = (String) method.invoke(
            planner, "run tenant protocol", "", List.of("tenant_semantic_gateway"),
            List.of(), List.of(), List.of(), List.of(), false, false, null, null, Map.of());

        assertThat(prompt)
            .contains("Tool-published Protocol Driver contracts")
            .contains("tenant.semantic.v1 via tenant_semantic_gateway")
            .contains("Use the signed semantic selector")
            .doesNotContain("SQL template repair rules", "HTTP/API/SSH template repair rules");
    }

    @Test
    void plannerDescribesGenericRuntimeRequiredToolParameters() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt", String.class, String.class, List.class, List.class, List.class,
            List.class, List.class, boolean.class, boolean.class, String.class, String.class, Map.class);
        method.setAccessible(true);
        String tool = "mcp_chatchat_mcp_server_financial_data_search";

        String prompt = (String) method.invoke(planner,
            "analyze current market with local observations and news", "",
            List.of(tool, "mcp_chatchat_mcp_server_web_search"),
            List.of(), List.of(), List.of(), List.of(tool), true, false, null, null,
            Map.of("requiredToolParameters", Map.of("web_search", Map.of("strict_mode", true))));

        assertThat(prompt)
            .contains("Runtime-required tool parameters")
            .contains("strict_mode=true")
            .contains("Internal source routing is owned by the tool implementation")
            .doesNotContain("The plan MUST include " + tool)
            .doesNotContain("financial_data_required");
    }

    @Test
    void describesPublisherApplicabilityWithoutTurningItIntoToolSelectionPolicy() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(true), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod("describeTools", List.class, Map.class);
        method.setAccessible(true);

        String description = (String) method.invoke(
            planner,
            List.of("mcp_chatchat_mcp_server_sql_query_execute"),
            Map.of()
        );

        assertThat(description)
            .contains("Governed SQL query execution")
            .contains("Use when: A registered template and logical target are available")
            .contains("Not for: Ad-hoc SQL; Selecting or replacing Agent-bound tools")
            .contains("descriptive metadata only; never authorizes adding, selecting, or replacing tools");
    }

    @Test
    void mcpControlPlanePromptDoesNotTeachInventedDockerServiceLabels() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "appendMcpControlPlaneToolContracts",
            StringBuilder.class,
            List.class
        );
        method.setAccessible(true);
        StringBuilder prompt = new StringBuilder();

        method.invoke(planner, prompt, List.of(
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_template_query",
            "mcp_chatchat_mcp_server_linux_command_execute"
        ));

        assertThat(prompt.toString())
            .doesNotContain("service:docker", "docker_service")
            .contains("Do not invent service labels such as service:<topic>")
            .contains("{\"filters\":{},\"limit\":10}")
            .contains("<kind-from-tool-metadata>")
            .contains("tool-published targetKind")
            .contains("Never concatenate an assetName with descriptive text")
            .contains("Model intent recognition is required before asset discovery")
            .contains("filters.queryTerms")
            .contains("filters.intentCandidates")
            .contains("score >= 0.75")
            .contains("if none reaches 0.75, use the top two candidates")
            .contains("semantic retrieval filters")
            .contains("never treat a same-environment or top-ranked asset from another asset family")
            .contains("explicit relation/canonical mapping")
            .doesNotContain("mysqld process", "systemctl status mysql")
            .contains("templates[] is ranked by relevanceScore")
            .contains("filters.intentAliases")
            .contains("filters.keywords")
            .contains("filters.bilingualIntent")
            .contains("filters.intentZh")
            .contains("filters.intentEn")
            .contains("abbreviation-aware retrieval terms")
            .contains("sjfwzx")
            .contains("example_metric_service -> ems")
            .contains("at most 4 lowercase aliases")
            .contains("weak retrieval signals only")
            .contains("never put them in assetName")
            .contains("Apply the same abbreviation-aware expansion used by asset discovery")
            .contains("Do not rely on Chinese-only or English-only intent")
            .contains("not as semantic ranking")
            .doesNotContain("Linux command gateway contract")
            .doesNotContain("HTTP request gateway contract")
            .doesNotContain("Required execution flow for live host analysis");
    }

    @Test
    void plannerPromptIncludesAgentRuntimeOsWorkflowGraph() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt",
            String.class,
            String.class,
            List.class,
            List.class,
            List.class,
            List.class,
            List.class,
            boolean.class,
            boolean.class,
            String.class,
            String.class,
            Map.class
        );
        method.setAccessible(true);
        List<Map<String, Object>> workflow = List.of(
            Map.of("step", "asset_discovery", "tool", "mcp_chatchat_mcp_server_asset_query", "required", true),
            Map.of(
                "step", "template_retrieval",
                "tool", "mcp_chatchat_mcp_server_template_query",
                "required", true,
                "dependsOn", List.of("asset_discovery"),
                "confirmation", "required_for_write"
            )
        );

        String prompt = (String) method.invoke(
            planner,
            "分析本地MySQL测试服务InnoDB状态",
            "",
            List.of("mcp_chatchat_mcp_server_asset_query", "mcp_chatchat_mcp_server_template_query"),
            List.of(),
            List.of(),
            List.of(),
            List.of("mcp_chatchat_mcp_server_asset_query", "mcp_chatchat_mcp_server_template_query"),
            true,
            false,
            null,
            null,
            Map.of("mcpWorkflow", workflow)
        );

        assertThat(prompt)
            .contains("MCP tool orchestration contract from current Agent Runtime OS")
            .contains("mandatory reasoning and execution graph")
            .contains("tool=mcp_chatchat_mcp_server_asset_query")
            .contains("tool=mcp_chatchat_mcp_server_template_query")
            .contains("step asset_discovery")
            .contains("dependsOn=[asset_discovery]")
            .contains("confirmation=required_for_write")
            .contains("NEVER create a binding from templates[i].parameterSchema")
            .contains("keep input.parameters={}")
            .contains("DAG controller emits template_parameter_protocol_v2")
            .contains("MUST use exactly $.assets[0].asset.name")
            .contains("never use $.assets[0].assetName");
    }

    @Test
    void plannerPromptUsesLeafCapabilityDagInsteadOfRawParentWorkflow() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt",
            String.class, String.class, List.class, List.class, List.class, List.class,
            List.class, boolean.class, boolean.class, String.class, String.class, Map.class
        );
        method.setAccessible(true);
        String parent = "mcp_chatchat_mcp_server_api_service_query";
        String customer = "mcp_chatchat_mcp_server_customer_service_template_query";
        String account = "mcp_chatchat_mcp_server_account_service_template_query";
        List<Map<String, Object>> rawWorkflow = List.of(
            Map.of("step", "parent", "tool", parent, "required", true),
            Map.of("step", "customer", "tool", customer, "required", true),
            Map.of("step", "account", "tool", account, "required", true)
        );
        List<Map<String, Object>> leafDag = List.of(
            Map.of("id", "customer", "tool", customer, "dependsOnTools", List.of()),
            Map.of("id", "account", "tool", account, "dependsOnTools", List.of())
        );

        String prompt = (String) method.invoke(
            planner,
            "analyze customer and account data", "",
            List.of(customer, account), List.of(), List.of(), List.of(),
            List.of(customer, account), true, false, null, null,
            Map.of("mcpWorkflow", rawWorkflow, "authoritativeWorkflowDag", leafDag)
        );

        assertThat(prompt)
            .contains("model-facing leaf-capability projection")
            .contains("tool=" + customer)
            .contains("tool=" + account)
            .doesNotContain(parent);
    }

    @Test
    void plannerPromptTreatsConfiguredAgentEnvironmentAsAuthoritative() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        Method method = AgentPlanner.class.getDeclaredMethod(
            "buildPlannerPrompt",
            String.class,
            String.class,
            List.class,
            List.class,
            List.class,
            List.class,
            List.class,
            boolean.class,
            boolean.class,
            String.class,
            String.class,
            Map.class
        );
        method.setAccessible(true);

        String prompt = (String) method.invoke(
            planner,
            "分析测试数据库",
            "",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            false,
            false,
            null,
            null,
            Map.of("agentRuntimeEnvironment", "DEV")
        );

        assertThat(prompt)
            .contains("Agent runtime environment contract")
            .contains("configured runtime environment is DEV")
            .contains("authoritative for MCP discovery filters and executionContext.env")
            .contains("keep DEV and do not guess or override it");
    }

    @Test
    void normalizesRecoverableInterpretationPlanBeforeValidation() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_linux_command_execute"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "Analyze Docker host load"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {
                "type": "system_operation",
                "goal": "Analyze Docker host load",
                "riskLevel": "medium"
              },
              "context": {
                "keyFacts": ["Need asset discovery and read-only command template execution"],
                "constraints": ["Do not pass concrete host address"]
              },
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "actionType": "mcp_tool",
                    "toolName": "mcp_chatchat_mcp_server_asset_query",
                    "input": {"context": "docker"},
                    "dependsOn": [],
                    "outputContract": {"type": "json", "schemaHint": "asset list"}
                  },
                  {
                    "id": 2,
                    "actionType": "mcp_tool",
                    "toolName": "mcp_chatchat_mcp_server_linux_command_execute",
                    "input": {
                      "command_template": "CHECK_SYSTEM_OVERVIEW",
                      "executionContext": {"service": "docker"}
                    },
                    "dependsOn": [1],
                    "outputContract": {"type": "json", "schemaHint": "ssh steps"}
                  },
                  {
                    "id": 3,
                    "actionType": "final_answer",
                    "toolName": "",
                    "input": {"answer": "待工具输出后生成报告"},
                    "dependsOn": [2]
                  }
                ],
                "edgeContracts": [],
                "bindings": [],
                "stability": {
                  "stableNodes": [1, 2, 3],
                  "criticalTools": [
                    "mcp_chatchat_mcp_server_asset_query",
                    "mcp_chatchat_mcp_server_linux_command_execute"
                  ],
                  "lockedEdges": true,
                  "mutableActionTypes": []
                }
              },
              "executionPolicy": {
                "maxSteps": 3,
                "allowParallel": false,
                "allowTool": [
                  "mcp_chatchat_mcp_server_asset_query",
                  "mcp_chatchat_mcp_server_linux_command_execute"
                ],
                "denyTool": [],
                "maxRewriteTimes": 1,
                "fallbackMode": "safe_answer",
                "toolPriority": {
                  "mcp_chatchat_mcp_server_asset_query": 1.0,
                  "mcp_chatchat_mcp_server_linux_command_execute": 2.0
                },
                "accuracyVsSpeed": 1.2
              },
              "review": {
                "selfCheck": {
                  "completenessScore": 0.8,
                  "hallucinationRisk": 0.1,
                  "toolSufficiency": false,
                  "missingSteps": []
                },
                "fallbackPlan": []
              }
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat(decision).isNotNull();
        assertThat(decision.action()).isEqualTo("tool");
        assertThat(decision.reason()).isEqualTo("Analyze Docker host load");
        assertThat(decision.toolName()).isEqualTo("mcp_chatchat_mcp_server_asset_query");
        Map<?, ?> filters = (Map<?, ?>) decision.arguments().get("filters");
        assertThat(filters.get("service")).isEqualTo("docker");
        assertThat(decision.executionPlan()).containsEntry("interpretationPlanValid", true);
        assertThat(decision.interpretationPlan().executionPolicy().toolPriority())
            .containsEntry("mcp_chatchat_mcp_server_linux_command_execute", 1.0);
        assertThat(decision.interpretationPlan().executionPolicy().accuracyVsSpeed()).isEqualTo(1.0);
        assertThat(decision.interpretationPlan().steps().get(1).input()).containsEntry("template", "CHECK_SYSTEM_OVERVIEW");
    }

    @Test
    void rejectsInterpretationPlanThatSkipsConfiguredAssetDiscoveryOrder() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_template_query"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "分析本地MySQL测试服务InnoDB状态"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "sql_query", "goal": "分析本地MySQL测试服务InnoDB状态", "risk_level": "medium"},
              "context": {"key_facts": [], "constraints": []},
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_template_query",
                    "input": {
                      "candidates": [{"targetKind": "database", "confidence": 0.95}],
                      "finalDecision": "database",
                      "filters": {"intent": "分析本地MySQL测试服务InnoDB状态"},
                      "limit": 10
                    },
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_asset_query",
                    "input": {
                      "candidates": [{"targetKind": "database", "confidence": 0.95}],
                      "finalDecision": "database",
                      "filters": {},
                      "limit": 10
                    },
                    "depends_on": []
                  },
                  {
                    "id": 3,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "待工具返回后生成报告"},
                    "depends_on": [1, 2]
                  }
                ],
                "edge_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 3,
                "allow_tool": [
                  "mcp_chatchat_mcp_server_asset_query",
                  "mcp_chatchat_mcp_server_template_query"
                ],
                "fallback_mode": "safe_answer"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat(decision.action()).isEqualTo("final");
        assertThat(decision.reason()).isEqualTo("invalid_interpretation_plan");
        assertThat((List<?>) decision.executionPlan().get("interpretationPlanRuntimeIssues"))
            .anySatisfy(issue -> assertThat(String.valueOf(issue)).contains("Mandatory tools must appear in configured order"));
    }

    @Test
    void rejectsReasoningStepThatGuessesAssetRoutingContext() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_linux_command_execute"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "Analyze Docker host load"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "system_operation", "goal": "Analyze Docker host load", "risk_level": "medium"},
              "context": {
                "key_facts": ["Need asset discovery"],
                "constraints": ["Do not pass concrete host address"]
              },
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "reasoning",
                    "tool_name": "",
                    "input": {
                      "decision": "asset_discovery was rejected by confirmation, so assume env prod and service docker",
                      "output": {"env": "prod", "service": "docker"}
                    },
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_linux_command_execute",
                    "input": {"template": "CHECK_SYSTEM_OVERVIEW", "executionContext": {"env": "prod", "service": "docker"}},
                    "depends_on": [1]
                  },
                  {
                    "id": 3,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "after tool"},
                    "depends_on": [2]
                  }
                ],
                "edge_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 3,
                "allow_tool": [
                  "mcp_chatchat_mcp_server_asset_query",
                  "mcp_chatchat_mcp_server_linux_command_execute"
                ],
                "fallback_mode": "safe_answer"
              },
              "review": {
                "self_check": {"tool_sufficiency": false, "missing_steps": []},
                "fallback_plan": []
              }
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat(decision.action()).isEqualTo("final");
        assertThat(decision.reason()).isEqualTo("invalid_interpretation_plan");
        assertThat((List<?>) decision.executionPlan().get("interpretationPlanRuntimeIssues"))
            .anySatisfy(issue -> assertThat(String.valueOf(issue)).contains("Do not use a reasoning step to replace typed asset discovery"));
    }

    @Test
    void rejectsTemplateToSqlPlanThatAssumesAssetRoutingContext() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_template_query",
            "mcp_chatchat_mcp_server_sql_query_execute"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "Analyze local MySQL test InnoDB status"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "data_query", "goal": "Analyze local MySQL test InnoDB status", "risk_level": "low"},
              "context": {
                "key_facts": ["Target asset name and env are known by assumption."],
                "assumptions": ["Asset local MySQL test service is already registered as env test datasource."],
                "constraints": ["Read only SQL."]
              },
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_template_query",
                    "input": {"filters": {"assetName": "local MySQL test service", "env": "test"}, "limit": 10},
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_sql_query_execute",
                    "input": {"templateId": "PLACEHOLDER", "parameters": {}},
                    "depends_on": [1]
                  },
                  {
                    "id": 3,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "after tools"},
                    "depends_on": [2]
                  }
                ],
                "edge_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 3,
                "allow_tool": [
                  "mcp_chatchat_mcp_server_template_query",
                  "mcp_chatchat_mcp_server_sql_query_execute"
                ],
                "fallback_mode": "safe_answer"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat(decision.action()).isEqualTo("final");
        assertThat(decision.reason()).isEqualTo("invalid_interpretation_plan");
        assertThat((List<?>) decision.executionPlan().get("interpretationPlanRuntimeIssues"))
            .anySatisfy(issue -> assertThat(String.valueOf(issue)).contains("Mandatory tool is missing"))
            .anySatisfy(issue -> assertThat(String.valueOf(issue)).contains("plan context must not assume assetName/env/datasource"));
    }

    @Test
    void acceptsDomainPrefixedAssetQueryAsTypedAssetDiscovery() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_sql_datasource_asset_query",
            "mcp_chatchat_mcp_server_sql_datasource_template_query",
            "mcp_chatchat_mcp_server_sql_query_execute"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "分析248测试数据库中表t_ad_dict_entr_supn"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "sql_query", "goal": "分析248测试数据库中表t_ad_dict_entr_supn", "risk_level": "low"},
              "context": {
                "key_facts": ["用户指定环境为248测试数据库"],
                "assumptions": ["248测试数据库已注册为SQL数据源资产"],
                "constraints": ["必须依次执行asset_query → template_query → query_execute三个工具"]
              },
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_sql_datasource_asset_query",
                    "input": {"candidates": [{"targetKind": "database", "confidence": 0.9}], "finalDecision": "database", "filters": {}, "limit": 10},
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_sql_datasource_template_query",
                    "input": {"candidates": [{"targetKind": "database", "confidence": 0.9}], "finalDecision": "database", "filters": {"intent": "分析表 t_ad_dict_entr_supn"}, "limit": 10},
                    "depends_on": [1]
                  },
                  {
                    "id": 3,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_sql_query_execute",
                    "input": {"parameters": {"tableName": "t_ad_dict_entr_supn"}},
                    "depends_on": [2]
                  },
                  {
                    "id": 4,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "after tools"},
                    "depends_on": [3]
                  }
                ],
                "edge_contracts": [
                  {"from": 1, "to": 2, "field": "assets[0].asset.name", "type": "string", "required": false},
                  {"from": 2, "to": 3, "field": "templates[0].templateId", "type": "string", "required": true}
                ],
                "bindings": [
                  {"from": 1, "output_path": "$.assets[0].asset.name", "to": 2, "input_field": "filters.assetName", "type": "jsonpath", "required": false},
                  {"from": 2, "output_path": "$.templates[0].templateId", "to": 3, "input_field": "templateId", "type": "jsonpath", "required": true}
                ]
              },
              "execution_policy": {
                "max_steps": 6,
                "allow_tool": [
                  "mcp_chatchat_mcp_server_sql_datasource_asset_query",
                  "mcp_chatchat_mcp_server_sql_datasource_template_query",
                  "mcp_chatchat_mcp_server_sql_query_execute"
                ],
                "fallback_mode": "safe_answer"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat((List<?>) decision.executionPlan().get("interpretationPlanRuntimeIssues"))
            .noneSatisfy(issue -> assertThat(String.valueOf(issue)).contains("plan context must not assume assetName/env/datasource"));
    }

    @Test
    void acceptsDatabaseAssetSearchAsTypedAssetDiscovery() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of(
            "mcp_chatchat_mcp_server_database_asset_search",
            "mcp_chatchat_mcp_server_database_ops_template_search",
            "mcp_chatchat_mcp_server_sql_query_execute"
        );
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "分析 DEV 环境风控 Oracle 数据库健康状态"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "tool_chain", "goal": "分析 DEV 环境风控 Oracle 数据库健康状态", "risk_level": "low"},
              "context": {
                "key_facts": ["目标环境：DEV"],
                "assumptions": ["DEV 环境中存在已注册的 Oracle 风控数据库资产"],
                "missing_info": ["具体资产名称尚待发现"],
                "constraints": ["只能使用已注册的只读模板"]
              },
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_database_asset_search",
                    "input": {"filters": {"env": "DEV", "intent": "风控 Oracle"}, "limit": 10},
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_database_ops_template_search",
                    "input": {"filters": {"env": "DEV", "intent": "Oracle health check"}, "limit": 10},
                    "depends_on": [1]
                  },
                  {
                    "id": 3,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_sql_query_execute",
                    "input": {"parameters": {}},
                    "depends_on": [1, 2]
                  },
                  {
                    "id": 4,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "after tools"},
                    "depends_on": [3]
                  }
                ],
                "edge_contracts": [
                  {"from": 1, "to": 2, "field": "assets[0].asset.name", "type": "string", "required": true},
                  {"from": 1, "to": 3, "field": "assets[0].asset.name", "type": "string", "required": true},
                  {"from": 2, "to": 3, "field": "templates[0].templateId", "type": "string", "required": true}
                ],
                "bindings": [
                  {"from": 1, "output_path": "$.assets[0].asset.name", "to": 2, "input_field": "filters.assetName", "type": "jsonpath", "required": true},
                  {"from": 1, "output_path": "$.assets[0].asset.name", "to": 3, "input_field": "executionContext.assetName", "type": "jsonpath", "required": true},
                  {"from": 2, "output_path": "$.templates[0].templateId", "to": 3, "input_field": "template", "type": "jsonpath", "required": true}
                ]
              },
              "execution_policy": {
                "max_steps": 4,
                "allow_tool": [
                  "mcp_chatchat_mcp_server_database_asset_search",
                  "mcp_chatchat_mcp_server_database_ops_template_search",
                  "mcp_chatchat_mcp_server_sql_query_execute"
                ],
                "fallback_mode": "partial_result"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod(
            "parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        assertThat(decision.action()).isEqualTo("tool");
        assertThat((List<?>) decision.executionPlan().get("interpretationPlanRuntimeIssues"))
            .noneSatisfy(issue -> assertThat(String.valueOf(issue))
                .contains("plan context must not assume assetName/env/datasource"));
    }

    @Test
    void normalizesCompoundContextStringAsExactAssetName() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of("mcp_chatchat_mcp_server_asset_query");
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "Find docker_service"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "system_operation", "goal": "Find docker_service", "risk_level": "low"},
              "context": {"key_facts": [], "constraints": []},
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_asset_query",
                    "input": {"context": "docker_service", "limit": 10},
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "done"},
                    "depends_on": [1]
                  }
                ],
                "edge_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 2,
                "allow_tool": ["mcp_chatchat_mcp_server_asset_query"],
                "fallback_mode": "safe_answer"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        Map<?, ?> filters = (Map<?, ?>) decision.arguments().get("filters");
        assertThat(filters.get("assetName")).isEqualTo("docker_service");
        assertThat(filters.containsKey("service")).isFalse();
    }

    @Test
    void normalizesTemplateQueryContextStringAsExactAssetName() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        List<String> requiredTools = List.of("mcp_chatchat_mcp_server_template_query");
        PlannerValidationContext context = new PlannerValidationContext(
            requiredTools,
            true,
            false,
            null,
            null,
            requiredTools,
            "Find templates for docker_service"
        );
        String raw = """
            {
              "version": "1.0",
              "intent": {"type": "system_operation", "goal": "Find templates for docker_service", "risk_level": "low"},
              "context": {"key_facts": [], "constraints": []},
              "plan": {
                "steps": [
                  {
                    "id": 1,
                    "action_type": "mcp_tool",
                    "tool_name": "mcp_chatchat_mcp_server_template_query",
                    "input": {"assetType": "ssh_host", "context": "docker_service", "limit": 10},
                    "depends_on": []
                  },
                  {
                    "id": 2,
                    "action_type": "final_answer",
                    "tool_name": "",
                    "input": {"answer": "done"},
                    "depends_on": [1]
                  }
                ],
                "edge_contracts": [],
                "bindings": []
              },
              "execution_policy": {
                "max_steps": 2,
                "allow_tool": ["mcp_chatchat_mcp_server_template_query"],
                "fallback_mode": "safe_answer"
              },
              "review": {"self_check": {"tool_sufficiency": false, "missing_steps": []}, "fallback_plan": []}
            }
            """;

        Method parseDecision = AgentPlanner.class.getDeclaredMethod("parseDecision", String.class, PlannerValidationContext.class);
        parseDecision.setAccessible(true);
        AgentDecision decision = (AgentDecision) parseDecision.invoke(planner, raw, context);

        Map<?, ?> filters = (Map<?, ?>) decision.arguments().get("filters");
        assertThat(filters.get("assetName")).isEqualTo("docker_service");
        assertThat(filters.containsKey("service")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void experiencePriorRewardsResilienceWithoutChangingWorkflowTools() throws Exception {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String tool = "mcp_chatchat_mcp_server_asset_query";
        List<InterpretationPlan.Step> steps = List.of(
            new InterpretationPlan.Step(1, "mcp_tool", tool, Map.of(), List.of(), null, null),
            new InterpretationPlan.Step(2, "final_answer", "", Map.of("answer", "done"), List.of(1), null, null)
        );
        InterpretationPlan resilientPlan = new InterpretationPlan(
            "1.0", null, null, new InterpretationPlan.Plan(steps),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(tool), List.of(), null, 1, "partial_result"),
            null
        );
        InterpretationPlan barePlan = new InterpretationPlan(
            "1.0", null, null, new InterpretationPlan.Plan(steps),
            new InterpretationPlan.ExecutionPolicy(2, false, List.of(tool), List.of(), null, 0, null),
            null
        );
        Map<String, Object> prior = Map.of(
            "matchedExperienceIds", List.of("exp-1"),
            "preferredToolChains", List.of("asset_query"),
            "failedCount", 2,
            "confidence", 0.7,
            "workflowMutationAllowed", false
        );
        PlannerValidationContext context = new PlannerValidationContext(
            List.of(tool), true, false, null, null, List.of(tool), "discover assets", prior
        );
        Method scoreMethod = AgentPlanner.class.getDeclaredMethod(
            "deterministicPlanScoreDetails", AgentDecision.class, PlannerValidationContext.class);
        scoreMethod.setAccessible(true);
        AgentDecision resilientDecision = new AgentDecision("plan", null, Map.of(), null, null, Map.of(), true, resilientPlan);
        AgentDecision bareDecision = new AgentDecision("plan", null, Map.of(), null, null, Map.of(), true, barePlan);
        Map<String, Object> resilientScore = (Map<String, Object>) scoreMethod.invoke(planner, resilientDecision, context);
        Map<String, Object> bareScore = (Map<String, Object>) scoreMethod.invoke(planner, bareDecision, context);

        assertThat((Integer) resilientScore.get("experienceFit")).isGreaterThan((Integer) bareScore.get("experienceFit"));
        assertThat((Integer) resilientScore.get("total")).isGreaterThan((Integer) bareScore.get("total"));
        Map<String, Object> experience = (Map<String, Object>) resilientScore.get("experience");
        assertThat(experience.get("matchedExperienceIds")).isEqualTo(List.of("exp-1"));
        assertThat(experience.get("workflowMutationAllowed")).isEqualTo(false);
        assertThat(experience.get("candidateToolChain")).isEqualTo("asset_query");

    }

    @Test
    void doesNotPublishDagRepairForAuthoritativeContractEnrichmentWithoutTopologyChange() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String firstTool = "workflow_first_lookup";
        String secondTool = "workflow_second_lookup";
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"run configured workflow","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"mcp_tool","tool_name":"workflow_first_lookup","input":{},"depends_on":[]},
                {"id":2,"action_type":"mcp_tool","tool_name":"workflow_second_lookup","input":{},"depends_on":[1]},
                {"id":3,"action_type":"final_answer","tool_name":"","input":{"answer":"done"},"depends_on":[2]}
              ],"dependency_contracts":[],"edge_contracts":[],"bindings":[]},
              "execution_policy":{"max_steps":3,"allow_parallel":false,
                "allow_tool":["workflow_first_lookup","workflow_second_lookup"],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.8,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", firstTool, "dependsOnTools", List.of()),
            Map.of("tool", secondTool, "dependsOnTools", List.of(firstTool)));

        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };
        PlannerExecutionResult result = planner.decideNextAction(
            model, "run workflow", "",
            List.of(firstTool, secondTool), List.of(), List.of(), List.of(),
            List.of(firstTool, secondTool), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1, "authoritativeWorkflowDag", authoritativeDag));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().executionPlan())
            .doesNotContainKeys("eventKind", "eventState", "repairEvent");
        Map<?, ?> audit = (Map<?, ?>) result.decision().executionPlan().get("planTransformation");
        assertThat(audit.get("status")).isEqualTo("NORMALIZED");
        assertThat(audit.get("changeKind")).isEqualTo("CONTRACT_ENRICHMENT");
        assertThat(audit.get("materialTopologyChanged")).isEqualTo(false);
    }

    @Test
    void authoritativeDagKeepsConcreteTemplateDiscoveryDependenciesDistinct() {
        String firstDiscovery = "mcp_chatchat_mcp_server_template_query";
        String secondDiscovery = "mcp_chatchat_mcp_server_sql_datasource_template_query";
        String execute = "mcp_chatchat_mcp_server_sql_query_execute";
        TestToolRegistry registry = new TestToolRegistry() {
            @Override
            public ToolWorkflowRole getWorkflowRole(String toolName) {
                if (firstDiscovery.equals(toolName) || secondDiscovery.equals(toolName)) {
                    return ToolWorkflowRole.TEMPLATE_DISCOVERY;
                }
                if (execute.equals(toolName)) {
                    return ToolWorkflowRole.TEMPLATE_EXECUTION;
                }
                return super.getWorkflowRole(toolName);
            }

            @Override
            public ToolMetadata getToolMetadata(String toolName) {
                ToolWorkflowRole role = firstDiscovery.equals(toolName) || secondDiscovery.equals(toolName)
                    ? ToolWorkflowRole.TEMPLATE_DISCOVERY
                    : execute.equals(toolName) ? ToolWorkflowRole.TEMPLATE_EXECUTION : null;
                if (role != null) {
                    return ToolMetadata.builder().id(toolName).riskLevel("low")
                        .metadata(Map.of(ToolWorkflowContract.METADATA_KEY,
                            ToolWorkflowContract.declaration(
                                role, "mcp.sql-template.v1", "parameters")))
                        .build();
                }
                return super.getToolMetadata(toolName);
            }
        };
        LegacyPlannerFixture planner = new LegacyPlannerFixture(registry, new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"query governed data","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_template_query","input":{},"depends_on":[]},
                {"id":2,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_sql_datasource_template_query","input":{},"depends_on":[]},
                {"id":3,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_sql_query_execute","input":{"parameters":{}},"depends_on":[2]},
                {"id":4,"action_type":"final_answer","tool_name":"","input":{"answer":"done"},"depends_on":[1,3]}
              ],"edge_contracts":[],"dependency_contracts":[],"bindings":[
                {"from":2,"output_path":"$.templates[0].templateId","to":3,"input_field":"$.templateId","type":"jsonpath","required":true}
              ]},
              "execution_policy":{"max_steps":4,"allow_parallel":false,
                "allow_tool":["mcp_chatchat_mcp_server_template_query","mcp_chatchat_mcp_server_sql_datasource_template_query","mcp_chatchat_mcp_server_sql_query_execute"],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.8,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        List<Map<String, Object>> authoritativeDag = List.of(
            Map.of("tool", firstDiscovery, "dependsOnTools", List.of()),
            Map.of("tool", secondDiscovery, "dependsOnTools", List.of()),
            Map.of("tool", execute, "dependsOnTools", List.of(secondDiscovery)));

        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };
        PlannerExecutionResult result = planner.decideNextAction(
            model, "query governed data", "",
            List.of(firstDiscovery, secondDiscovery, execute), List.of(), List.of(), List.of(),
            List.of(firstDiscovery, secondDiscovery, execute), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1, "authoritativeWorkflowDag", authoritativeDag));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().executionPlan().get("interpretationPlanRuntimeIssues"))
            .isEqualTo(List.of());
    }

    @Test
    void optionalToolsRequireExplicitApplicabilityDecisionsEvenWithoutMandatoryTools() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"analyze customer","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"final_answer","tool_name":"","input":{"answer":"done"},"depends_on":[]}
              ]},
              "execution_policy":{"max_steps":1,"allow_parallel":false,"allow_tool":[],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.2,"hallucination_risk":0.8,
                "tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[]}
            }
            """;
        String[] capturedPrompt = new String[1];
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                capturedPrompt[0] = message;
                return response;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "analyze customer", "", List.of("workflow_standard_lookup"),
            List.of(), List.of(), List.of(), List.of(), false,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1,
                "plannerOptionalTools", List.of("workflow_standard_lookup")));

        assertThat(result.plan().valid()).isFalse();
        assertThat(result.plan().issues())
            .contains("Optional tool must have exactly one applicability decision: workflow_standard_lookup");
        assertThat(capturedPrompt[0])
            .contains("The absence of mandatory tools means only that no tool is forced")
            .contains("Use tool_name for the exact name from the list")
            .contains("Cross-domain tool applicability does not prove that independently discovered assets are related")
            .contains("A shared environment, generic role, retrieval rank, or similar name is insufficient")
            .contains("does not impose a top-k selection limit")
            .contains("workflow_standard_lookup");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tool_name", "toolName", "tool"})
    void selectedOptionalToolMustEnterDagAndCanCoexistWithMandatoryWorkflow(String decisionToolField) {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"mixed","goal":"cross-domain analysis","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"mcp_tool","tool_name":"workflow_asset_lookup","input":{},"depends_on":[]},
                {"id":2,"action_type":"mcp_tool","tool_name":"workflow_standard_lookup","input":{},"depends_on":[]},
                {"id":3,"action_type":"final_answer","tool_name":"","input":{"answer":"pending evidence"},"depends_on":[1,2]}
              ]},
              "execution_policy":{"max_steps":3,"allow_parallel":true,
                "allow_tool":["workflow_asset_lookup","workflow_standard_lookup"],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.8,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":[]},"fallback_plan":[],
                "optional_tool_decisions":[{
                  "%s":"workflow_standard_lookup","decision":"SELECT",
                  "reason":"supplies an independent standards perspective",
                  "question_aspects":["standards validation"]
                }]}
            }
            """.formatted(decisionToolField);
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "cross-domain analysis", "",
            List.of("workflow_asset_lookup", "workflow_standard_lookup"),
            List.of(), List.of(), List.of(), List.of("workflow_asset_lookup"), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1,
                "authoritativeWorkflowDag", List.of(
                    Map.of("tool", "workflow_asset_lookup", "dependsOnTools", List.of())),
                "plannerOptionalTools", List.of("workflow_standard_lookup")));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().interpretationPlan().review().optionalToolDecisions())
            .singleElement().satisfies(decision -> {
                assertThat(decision.toolName()).isEqualTo("workflow_standard_lookup");
                assertThat(decision.decision()).isEqualTo("SELECT");
            });
    }

    @ParameterizedTest
    @ValueSource(strings = {"tool_name", "toolName", "tool"})
    void optionalToolMayBeSkippedByModelWithAnExplicitReason(String decisionToolField) {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"conversation","goal":"acknowledge greeting","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"final_answer","tool_name":"","input":{"answer":"你好"},"depends_on":[]}
              ]},
              "execution_policy":{"max_steps":1,"allow_parallel":false,"allow_tool":[],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":1.0,"hallucination_risk":0.0,
                "tool_sufficiency":true,"missing_steps":[]},"fallback_plan":[],
                "optional_tool_decisions":[{
                  "%s":"workflow_standard_lookup","decision":"SKIP",
                  "reason":"the greeting requests no standards evidence","question_aspects":[]
                }]}
            }
            """.formatted(decisionToolField);
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "你好", "", List.of("workflow_standard_lookup"),
            List.of(), List.of(), List.of(), List.of(), false,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1,
                "plannerOptionalTools", List.of("workflow_standard_lookup")));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.decision().action()).isEqualTo("final");
        assertThat(result.decision().interpretationPlan().review().optionalToolDecisions())
            .singleElement().extracting(InterpretationPlan.OptionalToolDecision::decision)
            .isEqualTo("SKIP");
    }

    @Test
    void optionalToolValidationDoesNotConfuseCrossDomainToolsWithTheSameWorkflowRole() {
        LegacyPlannerFixture planner = new LegacyPlannerFixture(new TestToolRegistry(), new ObjectMapper());
        String databaseDiscovery = "mcp_chatchat_mcp_server_database_capability_query";
        String serverDiscovery = "mcp_chatchat_mcp_server_server_capability_query";
        String response = """
            {
              "version":"1.0",
              "intent":{"type":"data_query","goal":"check Oracle health","risk_level":"low"},
              "context":{"key_facts":[],"assumptions":[],"missing_info":[],"constraints":[]},
              "plan":{"steps":[
                {"id":1,"action_type":"mcp_tool","tool_name":"mcp_chatchat_mcp_server_database_capability_query","input":{},"depends_on":[]},
                {"id":2,"action_type":"final_answer","tool_name":"","input":{"answer":"pending evidence"},"depends_on":[1]}
              ]},
              "execution_policy":{"max_steps":2,"allow_parallel":false,
                "allow_tool":["mcp_chatchat_mcp_server_database_capability_query"],"deny_tool":[]},
              "review":{"self_check":{"completeness_score":0.8,"hallucination_risk":0.1,
                "tool_sufficiency":false,"missing_steps":[]},"fallback_plan":[],
                "optional_tool_decisions":[{
                  "tool_name":"mcp_chatchat_mcp_server_server_capability_query","decision":"SKIP",
                  "reason":"the request asks for database diagnostics only","question_aspects":[]
                }]}
            }
            """;
        ChatModel model = new ChatModel() {
            @Override
            public String chat(String message) {
                return response;
            }
        };

        PlannerExecutionResult result = planner.decideNextAction(
            model, "check Oracle health", "", List.of(databaseDiscovery, serverDiscovery),
            List.of(), List.of(), List.of(), List.of(databaseDiscovery), true,
            false, null, null,
            Map.of("plannerMaxRepairAttempts", 1,
                "plannerOptionalTools", List.of(serverDiscovery)));

        assertThat(result.plan().valid()).isTrue();
        assertThat(result.plan().issues()).isEmpty();
    }

    private static class TestToolRegistry implements ToolRegistry {
        private final boolean includeApplicability;
        private final Set<String> tools = Set.of(
            "workflow_asset_lookup",
            "workflow_schema_lookup",
            "workflow_standard_lookup",
            "mcp_chatchat_mcp_server_asset_query",
            "mcp_chatchat_mcp_server_template_query",
            "mcp_chatchat_mcp_server_sql_datasource_asset_query",
            "mcp_chatchat_mcp_server_sql_datasource_template_query",
            "mcp_chatchat_mcp_server_sql_query_execute",
            "mcp_chatchat_mcp_server_linux_command_execute",
            "tenant_semantic_gateway",
            "mcp_chatchat_mcp_server_api_service_query",
            "mcp_chatchat_mcp_server_api_template_query",
            "mcp_chatchat_mcp_server_api_template_execute"
        );

        private TestToolRegistry() {
            this(false);
        }

        private TestToolRegistry(boolean includeApplicability) {
            this.includeApplicability = includeApplicability;
        }

        @Override
        public void registerTool(String toolName, Tool tool) {
        }

        @Override
        public void registerTool(String toolName, ToolMetadata metadata, EnhancedTool tool) {
        }

        @Override
        public Tool getTool(String toolName) {
            return null;
        }

        @Override
        public EnhancedTool getEnhancedTool(String toolName) {
            return null;
        }

        @Override
        public ToolMetadata getToolMetadata(String toolName) {
            if (!hasTool(toolName)) {
                return null;
            }
            ToolMetadata.ToolMetadataBuilder builder = ToolMetadata.builder()
                .id(toolName)
                .riskLevel("low")
                .parameters(parameters(toolName));
            if ("tenant_semantic_gateway".equals(toolName)) {
                builder.metadata(Map.of(ToolProtocolDriverContract.METADATA_KEY,
                    ToolProtocolDriverContract.of(
                        "tenant.semantic.v1",
                        List.of("Use the signed semantic selector."),
                        List.of("Preserve the signed semantic selector."))));
            }
            if (toolName.startsWith("mcp_chatchat_mcp_server_api_")) {
                ToolWorkflowRole role = getWorkflowRole(toolName);
                String remoteName = toolName.substring("mcp_chatchat_mcp_server_".length());
                String protocol = role == ToolWorkflowRole.ASSET_DISCOVERY
                    ? "mcp.api-service-asset.v1"
                    : role == ToolWorkflowRole.TEMPLATE_DISCOVERY
                        ? "mcp.api-template-discovery.v1" : "mcp.api-template.v1";
                Map<String, Object> workflowMetadata = new java.util.LinkedHashMap<>();
                workflowMetadata.put("remoteToolName", remoteName);
                workflowMetadata.put("assetType", "api_service");
                workflowMetadata.put(ToolWorkflowContract.METADATA_KEY,
                    ToolWorkflowContract.declaration(role, protocol, "parameters"));
                if (role == ToolWorkflowRole.TEMPLATE_EXECUTION) {
                    workflowMetadata.put("templateDiscoveryTool", "api_template_query");
                }
                builder.metadata(workflowMetadata);
            }
            if (includeApplicability && "mcp_chatchat_mcp_server_sql_query_execute".equals(toolName)) {
                builder.description("SQL execution gateway").metadata(Map.of(
                    "mcpToolMeta", Map.of(
                        "applicability", Map.of(
                            "scopeLabel", "Governed SQL query execution",
                            "useWhen", List.of("A registered template and logical target are available"),
                            "notFor", List.of("Ad-hoc SQL", "Selecting or replacing Agent-bound tools")
                        )
                    )
                ));
            }
            return builder.build();
        }

        @Override
        public ToolWorkflowRole getWorkflowRole(String toolName) {
            if ("mcp_chatchat_mcp_server_api_service_query".equals(toolName)) {
                return ToolWorkflowRole.ASSET_DISCOVERY;
            }
            if ("mcp_chatchat_mcp_server_api_template_query".equals(toolName)) {
                return ToolWorkflowRole.TEMPLATE_DISCOVERY;
            }
            if ("mcp_chatchat_mcp_server_api_template_execute".equals(toolName)) {
                return ToolWorkflowRole.TEMPLATE_EXECUTION;
            }
            if (toolName != null && (toolName.endsWith("database_capability_query")
                || toolName.endsWith("server_capability_query"))) {
                return ToolWorkflowRole.ASSET_DISCOVERY;
            }
            return ToolRegistry.super.getWorkflowRole(toolName);
        }

        @Override
        public String executeTool(ToolExecutionRequest request) {
            return null;
        }

        @Override
        public ToolOutput executeEnhancedTool(String toolName, ToolInput toolInput) {
            return null;
        }

        @Override
        public List<Tool> getAllTools() {
            return List.of();
        }

        @Override
        public List<EnhancedTool> getAllEnhancedTools() {
            return List.of();
        }

        @Override
        public boolean hasTool(String toolName) {
            return tools.contains(toolName);
        }

        @Override
        public Set<String> getAllToolNames() {
            return tools;
        }

        @Override
        public void unregisterTool(String toolName) {
        }

        private List<ToolParameter> parameters(String toolName) {
            if ((toolName != null && toolName.startsWith("workflow_"))
                || "mcp_chatchat_mcp_server_asset_query".equals(toolName)
                || "mcp_chatchat_mcp_server_template_query".equals(toolName)
                || "mcp_chatchat_mcp_server_sql_datasource_asset_query".equals(toolName)
                || "mcp_chatchat_mcp_server_sql_datasource_template_query".equals(toolName)
                || "mcp_chatchat_mcp_server_api_service_query".equals(toolName)
                || "mcp_chatchat_mcp_server_api_template_query".equals(toolName)) {
                return List.of();
            }
            return List.of(ToolParameter.builder().name("template").type("string").required(true).build());
        }
    }
}
