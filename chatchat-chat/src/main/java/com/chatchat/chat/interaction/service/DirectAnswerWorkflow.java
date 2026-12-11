package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    @Autowired(required = false)
    private PublicWebSearchPort publicSearch;
    @Autowired
    private ObjectMapper json;

    public DirectAnswerWorkflow(CodingAnswerPort coding) { this.coding = coding; }

    public List<com.chatchat.common.runtime.capability.ProblemAnalysisPlan.FileInput> describeFiles(InteractionRequest request) {
        return coding.describeFiles(request);
    }

    public DirectModelGateway.Reply route(InteractionRequest request, InteractionContext context, SkillDefinition skill) {
        var reply = gateway.submit(request, context, skill, TaskRouter.publicWebSearchRequested(request, context)
            || TaskRouter.needsClassification(request, context, skill));
        TaskRouter.reportRoute(request, reply.route());
        return reply;
    }

    public InteractionResponse executePublicSearch(InteractionRequest request, InteractionContext context, SkillDefinition skill,
                                                   String query) {
        InteractionExecution.checkCancellation(request);
        if (!safePublicQuery(query))
            return unavailableSearch("请提供可以公开检索的主题或关键词。", "PUBLIC_SEARCH_QUERY_REQUIRED");
        if (publicSearch == null)
            return unavailableSearch("联网搜索暂不可用，无法核实实时信息。", "PUBLIC_SEARCH_UNAVAILABLE");
        long started = System.currentTimeMillis();
        var receipt = publicSearch.search(request, context, skill, query);
        long finished = System.currentTimeMillis();
        InteractionExecution.checkCancellation(request);
        var evidence = json.valueToTree(receipt).toString();
        boolean ok = "OK".equals(receipt.get("status"));
        var trace = InteractionToolTrace.builder().toolName("web_search").displayName("公开网页搜索")
            .success(ok).startedAt(started).finishedAt(finished).durationMs(finished - started)
            .output(evidence).errorMessage(ok ? null : "Search unavailable").build();
        var sources = new java.util.ArrayList<InteractionSource>();
        for (var item : json.valueToTree(receipt).path("items")) {
            String url = item.path("url").asText();
            if (url.startsWith("https://") || url.startsWith("http://"))
                sources.add(InteractionSource.builder().rank(sources.size() + 1).source(url)
                    .snippet(item.path("snippet").asText()).build());
        }
        InteractionResponse response;
        if (!ok || sources.isEmpty()) {
            response = unavailableSearch(ok ? "本次联网搜索没有返回可用来源。" : "联网搜索暂不可用，无法核实实时信息。",
                ok ? "PUBLIC_SEARCH_NO_SOURCES" : "PUBLIC_SEARCH_UNAVAILABLE");
        } else {
            try {
                response = gateway.submitPublicSearch(request, context, skill, evidence).response();
                var modelMetadata = new LinkedHashMap<>(response.getMetadata());
                modelMetadata.put(WorkflowOutcome.METADATA_KEY, new WorkflowOutcome(WorkflowOutcome.Type.READY_TO_ANSWER,
                    "PUBLIC_SEARCH_RESULTS_SUMMARIZED", List.of(), List.of(), true));
                response.setMetadata(modelMetadata);
            } catch (DirectModelGateway.Unavailable unavailable) {
                var links = sources.stream().map(InteractionSource::getSource).toList();
                response = unavailableSearch("已获得以下公开搜索来源，可打开核实详情。\n\n"
                    + String.join("\n\n", links), "PUBLIC_SEARCH_SUMMARY_UNAVAILABLE");
            }
            response.setSources(sources);
        }
        response.setToolTraces(List.of(trace));
        var metadata = new LinkedHashMap<>(response.getMetadata());
        metadata.put("mcpCalls", receipt.containsKey("request_id") ? 1 : 0);
        response.setMetadata(metadata);
        return response;
    }

    private static InteractionResponse unavailableSearch(String answer, String reason) {
        return InteractionResponse.builder().answer(answer).metadata(Map.of(WorkflowOutcome.METADATA_KEY,
            new WorkflowOutcome(WorkflowOutcome.Type.PARTIAL_RESULT, reason, List.of(), List.of(), true))).build();
    }

    static boolean safePublicQuery(String query) {
        return query != null && !query.isBlank() && query.length() <= 300
            && !query.matches("(?s).*[\\p{Cntrl}@].*")
            && !query.matches("(?is).*(?:https?://|password\\s*[:=]|api[_ -]?key\\s*[:=]|token\\s*[:=]|\\d{8,}).*");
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
