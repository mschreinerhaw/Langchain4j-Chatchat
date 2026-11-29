package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.common.runtime.capability.CapabilityWorkflowRouter;
import com.chatchat.common.runtime.capability.ProblemAnalysisPlan;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deterministic checks and response projection for an existing plan. */
public final class ProblemAnalysisContracts {
    private ProblemAnalysisContracts() {}

    /** Source syntax detection only. The model decides explain/validate/execute intent. */
    public static String sqlSource(String question) {
        if (question == null) return null;
        var fenced = java.util.regex.Pattern.compile("(?is)```sql[^\\S\\r\\n]*\\R(.*?)```").matcher(question);
        if (fenced.find()) return fenced.group(1);
        String syntax = question.replaceFirst("(?s)^\\s*(?:(?:--[^\\r\\n]*(?:\\R|$)|/\\*.*?\\*/)\\s*)*", "").strip();
        if (syntax.matches("(?is)^(?:EXPLAIN\\s+)?(?:SELECT\\s+(?:[0-9*'\"(].*|.*\\bFROM\\b.*)|WITH\\s+.+\\bAS\\s*\\(.*|INSERT\\s+INTO\\b.*|DELETE\\s+FROM\\b.*|UPDATE\\s+\\S+\\s+SET\\b.*|(?:CREATE|ALTER|DROP)\\s+(?:TABLE|VIEW|INDEX|SCHEMA|DATABASE)\\b.*)"))
            return question;
        return null;
    }
    public static InteractionResponse blockedResponse(ProblemAnalysisPlan plan) {
        boolean failed = plan.status() == ProblemAnalysisPlan.Status.PLANNING_FAILED;
        String answer = failed ? "暂时无法生成问题分析计划，本次未选择或执行工作流，请稍后重试。"
            : plan.status() == ProblemAnalysisPlan.Status.NEEDS_CLARIFICATION ? plan.clarificationQuestion()
            : "问题分析计划包含多个工作流目标，当前尚不支持安全编排执行。请确认本次优先处理哪个目标："
                + String.join("；", plan.tasks().stream().map(ProblemAnalysisPlan.Task::objective).toList());
        return attach(InteractionResponse.builder().answer(answer).metadata(Map.of(WorkflowOutcome.METADATA_KEY,
            new WorkflowOutcome(failed ? WorkflowOutcome.Type.FAILED : WorkflowOutcome.Type.INPUT_REQUIRED,
                failed ? "PROBLEM_ANALYSIS_FAILED" : "PROBLEM_ANALYSIS_CLARIFICATION_REQUIRED", List.of(), List.of(), false))).build(), plan);
    }
    public static InteractionResponse sqlDataRequired(ProblemAnalysisPlan plan) {
        return attach(InteractionResponse.builder()
            .answer("SQL 文本不是查询结果。请上传真实数据文件，或选择具备查询权限的数据源；本次未执行 SQL，也未生成数据分析结果。")
            .metadata(Map.of(WorkflowOutcome.METADATA_KEY,
                new WorkflowOutcome(WorkflowOutcome.Type.INPUT_REQUIRED, "SQL_DATA_SOURCE_REQUIRED",
                    List.of(), List.of(), false))).build(), plan);
    }
    public static boolean executable(ProblemAnalysisPlan plan) {
        return plan.status() == ProblemAnalysisPlan.Status.READY
            && new CapabilityWorkflowRouter().requiredWorkflows(plan).size() == 1;
    }
    public static InteractionResponse attach(InteractionResponse response, ProblemAnalysisPlan plan) {
        var metadata = new LinkedHashMap<String, Object>(response.getMetadata() == null ? Map.of() : response.getMetadata());
        metadata.put(ProblemAnalysisPlan.METADATA_KEY, plan);
        response.setMetadata(metadata);
        CapabilityWorkflowRuntime.projectOutcome(response);
        return response;
    }
}
