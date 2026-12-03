package com.chatchat.agents.orchestration.presentation;

import com.chatchat.agents.orchestration.planning.model.AgentDecision;
import com.chatchat.common.runtime.capability.WorkflowOutcome;

import java.util.List;

/** Produces stable, non-technical lifecycle descriptions for business-facing progress. */
public final class AgentLifecyclePresentationPolicy {

    private AgentLifecyclePresentationPolicy() {
    }

    public static String planGenerationContent(AgentDecision decision) {
        if (decision != null && decision.executionPlan() != null && "JAVA".equals(decision.executionPlan().get("plannerEnhancementExecutionOwner")))
            return "Cline explained the question and Java collected the authorized data.";
        if (decision != null && decision.executionPlan() != null
            && "WORKFLOW_ASSEMBLY_REJECTED".equals(decision.executionPlan().get("plannerEnhancementStatus"))) {
            return "Java could not assemble the authorized workflow.";
        }
        if (decision == null || decision.interpretationPlan() == null) {
            return "Cline did not deliver an executable InterpretationPlan.";
        }
        if (decision.executionPlan() != null && Boolean.TRUE.equals(decision.executionPlan().get("interpretationPlanValid"))
                && decision.executionPlan().containsKey("plannerEnhancementInterpretationFailure")) {
            return "Java continued from the original request and authorized workflow after interpretation was unavailable.";
        }
        Object valid = decision.executionPlan() == null
            ? null : decision.executionPlan().get("interpretationPlanValid");
        if (decision.executionPlan() != null && Boolean.TRUE.equals(decision.executionPlan().get("runtimeAssembledWorkflow"))) {
            return Boolean.TRUE.equals(valid) ? "Java assembled the authorized workflow."
                : "Java could not assemble the authorized workflow.";
        }
        return Boolean.TRUE.equals(valid)
            ? "Planner generated an executable InterpretationPlan DAG."
            : "Planner generated an InterpretationPlan DAG candidate that failed runtime validation.";
    }

    public static PlanFailure planFailure(String nativeStatus) {
        String status = nativeStatus == null ? "" : nativeStatus;
        String parameterPrefix = "TEMPLATE_PARAMETERS_REQUIRED: ";
        if (status.startsWith(parameterPrefix)) {
            return new PlanFailure(failure(WorkflowOutcome.Type.INPUT_REQUIRED, WorkflowOutcome.TASK_CLASSIFICATION_CLARIFICATION),
                "请补充取数所需参数: " + status.substring(parameterPrefix.length()));
        }
        return switch (status) {
            case "INTERPRETATION_INPUT_REQUIRED" -> new PlanFailure(
                failure(WorkflowOutcome.Type.INPUT_REQUIRED, WorkflowOutcome.TASK_CLASSIFICATION_CLARIFICATION),
                "请补充要分析的数据来源，或说明是否只需要基于现有资料回答。");
            case "NO_MATCHING_AUTHORIZED_CAPABILITY" -> new PlanFailure(
                failure(WorkflowOutcome.Type.FAILED, status), "当前授权目录没有可满足此次数据需求的能力。");
            case "BUDGET_EXCEEDED", "PARENT_BUDGET_UNAVAILABLE" -> new PlanFailure(
                failure(WorkflowOutcome.Type.MODEL_BUDGET_EXHAUSTED, status), "Cline 规划达到预算上限，任务已停止。");
            case "DEADLINE_EXCEEDED", "PARENT_DEADLINE_EXCEEDED", "NATIVE_DEADLINE_EXCEEDED" -> new PlanFailure(
                failure(WorkflowOutcome.Type.TIME_BUDGET_EXHAUSTED, status), "Cline 规划达到时间上限，任务已停止。");
            case "AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE" -> new PlanFailure(
                failure(WorkflowOutcome.Type.FAILED, status),
                "任务需要执行已发布模板，但当前 Agent 没有可用的已审核授权版本。请核对发布状态和 Agent 授权。");
            case "WORKFLOW_ASSEMBLY_REJECTED" -> new PlanFailure(
                failure(WorkflowOutcome.Type.FAILED, status), "系统未能组装当前工作流。请查看工作流组装记录。");
            case "PLAN_REJECTED" -> new PlanFailure(
                failure(WorkflowOutcome.Type.FAILED, "invalid_interpretation_plan"),
                "Cline 提交的执行计划未通过校验。请查看计划校验记录后重试。");
            default -> new PlanFailure(
                failure(WorkflowOutcome.Type.FAILED, status.isBlank() ? "NATIVE_PLAN_UNAVAILABLE" : status),
                "本次运行未取得可执行的 Cline 计划。请查看任务运行记录。");
        };
    }

    private static WorkflowOutcome failure(WorkflowOutcome.Type type, String reason) {
        return new WorkflowOutcome(type, reason, List.of(), List.of(), false);
    }

    public record PlanFailure(WorkflowOutcome outcome, String message) {}
}
