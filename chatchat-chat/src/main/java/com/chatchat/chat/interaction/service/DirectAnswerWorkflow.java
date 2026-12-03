package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import org.springframework.stereotype.Component;

/** Tool-free tasks use Coding too. No Java model fallback. */
@Component
public class DirectAnswerWorkflow {
    private final CodingAnswerPort coding;
    public DirectAnswerWorkflow(CodingAnswerPort coding) { this.coding = coding; }
    public java.util.List<com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileInput> describeFiles(InteractionRequest request) {
        return coding.describeFiles(request);
    }
    public InteractionResponse execute(InteractionRequest request, InteractionContext context, SkillDefinition agent) {
        InteractionExecution.checkCancellation(request);
        var review = AgentStageReview.current();
        AgentStageReview.checkpoint(review, Stage.PLAN, String.class,
            () -> "将依据本轮问题和已授权的会话资料生成回答。", text -> text);
        AgentStageReview.checkpoint(review, Stage.EXPLORE, String.class,
            () -> "此流程未配置外部取数步骤。", text -> text);
        var response = coding.answer(request, context, agent, "");
        InteractionExecution.checkCancellation(request);
        return response;
    }
}
