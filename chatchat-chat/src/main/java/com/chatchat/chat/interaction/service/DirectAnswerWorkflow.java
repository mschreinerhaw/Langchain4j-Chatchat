package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Direct model transport and the explicit handoff to file/code execution. */
@Component
public class DirectAnswerWorkflow {
    private final CodingAnswerPort coding;
    @Autowired
    private DirectModelGateway gateway;
    @Autowired(required = false)
    private DirectAttachmentPort attachments;
    @Autowired(required = false)
    private IndependentCodingPort independentCoding;

    public DirectAnswerWorkflow(CodingAnswerPort coding) { this.coding = coding; }

    public List<com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileInput> describeFiles(InteractionRequest request) {
        return coding.describeFiles(request);
    }

    public DirectModelGateway.Reply route(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        var reply = gateway.submit(request, context, skill, TaskRouter.needsClassification(request, context, skill));
        TaskRouter.reportRoute(request, reply.route());
        return reply;
    }

    public InteractionResponse answerText(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        return gateway.submit(request, context, skill, false).response();
    }

    public InteractionResponse execute(InteractionRequest request, InteractionContext context, SkillDefinition agent) {
        InteractionExecution.checkCancellation(request);
        var review = AgentStageReview.current();
        AgentStageReview.checkpoint(review, Stage.PLAN, String.class, () -> "已准备本轮授权输入。", text -> text);
        AgentStageReview.checkpoint(review, Stage.EXPLORE, String.class, () -> "任务使用已授权的本轮输入。", text -> text);
        var response = coding.answer(request, context, agent, "");
        InteractionExecution.checkCancellation(request);
        return response;
    }

    public InteractionResponse executeCoding(InteractionRequest request, InteractionContext context, SkillDefinition skill,
                                             TaskRouter.Route route) {
        if (independentCoding == null) throw new IllegalStateException("代码执行暂不可用。");
        if (route.attachments()) TaskRouter.selectAttachments(request, context);
        else TaskRouter.withoutAttachments(request);
        return independentCoding.execute(request, context, skill);
    }

    public InteractionResponse analyzeFiles(InteractionRequest request, InteractionContext context, SkillDefinition skill,
                                            TaskRouter.Route route) {
        TaskRouter.selectAttachments(request, context);
        InteractionExecution.checkCancellation(request);
        if (!route.execution() && attachments != null) {
            var text = attachments.readText(request);
            if (text.isPresent()) {
                var material = text.get();
                var response = gateway.submit(request, context, skill, false, material.text()).response();
                var metadata = new LinkedHashMap<>(response.getMetadata());
                metadata.put("dataSupplyFiles", material.fileCount());
                metadata.put("dataSupplyBytes", material.bytes());
                response.setMetadata(metadata);
                return response;
            }
        }
        return execute(request, context.toBuilder().taskType(
            com.chatchat.common.runtime.capability.ProblemAnalysisPlan.TaskType.DATA_ANALYSIS).build(), skill);
    }

    public static InteractionResponse record(InteractionRequest request, InteractionResponse response, TaskRouter.Route route,
                                             java.util.Map<String,Object> decisionReceipt) {
        var metadata = new LinkedHashMap<String,Object>(response.getMetadata() == null
            ? java.util.Map.of() : response.getMetadata());
        metadata.put("taskRoute", route);
        if (route.type() == TaskRouter.Type.CHAT) metadata.putIfAbsent("workflowFamily", "DIRECT_ANSWER");
        if (route.routingModelRequests() > 0) metadata.put("routingModelReceipt", decisionReceipt);
        if (TaskRouter.hasAttachments(request)) metadata.put("turnAttachmentIds", TaskRouter.currentAttachments(request));
        response.setMetadata(metadata);
        return response;
    }
}
