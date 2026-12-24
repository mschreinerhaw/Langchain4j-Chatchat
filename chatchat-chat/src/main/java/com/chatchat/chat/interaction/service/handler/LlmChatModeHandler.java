package com.chatchat.chat.interaction.service.handler;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.interaction.service.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Plain model sessions use the published model gateway. */
@Component
@RequiredArgsConstructor
public class LlmChatModeHandler implements InteractionModeHandler {
    private final DirectAnswerWorkflow direct;
    private SqlMetadataAnswerPort sqlMetadata;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setSqlMetadata(@org.springframework.context.annotation.Lazy SqlMetadataAnswerPort value) { this.sqlMetadata=value; }
    static boolean currentFileReport(InteractionRequest request, InteractionContext context) {
        if (!TaskRouter.hasAttachments(request) || !TaskRouter.reportRequested(request)
                || TaskRouter.explicitTool(request) || context.problemAnalysisPlan() != null) return false;
        var input = request.getToolInput();
        return !Boolean.TRUE.equals(input.get("webSearch"))
            && !Boolean.TRUE.equals(input.get("documentWorkflow"))
            && (request.getAvailableTools() == null || request.getAvailableTools().isEmpty());
    }

    @Override public InteractionMode mode() { return InteractionMode.LLM_CHAT; }
    @Override public InteractionResponse handle(InteractionRequest request,InteractionContext context) {
        InteractionExecution.checkCancellation(request);
        InteractionResponse response;
        if (sqlMetadata != null && sqlMetadata.supports(request)) {
            response = sqlMetadata.answer(request,context);
        } else if (currentFileReport(request, context)) {
            // Plain model sessions have no assistant-bound business capability. The file
            // workflow still verifies access and controls which assets enter the workspace.
            var route = new TaskRouter.Route(TaskRouter.Type.FILE_ANALYSIS, true, false, true,
                true, "CURRENT_UPLOAD_REPORT", 0, 0);
            if (request.getRouteObserver() != null) request.getRouteObserver().accept(route);
            response = DirectAnswerWorkflow.record(request, direct.analyzeFiles(request, context, null, route),
                route, Map.of());
        } else {
            var reply = direct.route(request, context, null);
            var route = reply.route();
            response = switch (route.type()) {
                case CHAT -> reply.response();
                case FILE_ANALYSIS -> direct.analyzeFiles(request, context, null, route);
                case CODING -> direct.executeCoding(request, context, null, route);
                case MCP_ANALYSIS -> InteractionResponse.builder()
                    .answer("本轮需要访问业务数据。请选择已授权的业务助手或工具。").metadata(Map.of()).build();
            };
            response = DirectAnswerWorkflow.record(request, response, route, reply.modelReceipt());
        }
        InteractionExecution.checkCancellation(request);
        var metadata = new LinkedHashMap<String,Object>(response.getMetadata() == null ? Map.of() : response.getMetadata());
        metadata.put("handler","LlmChatModeHandler");
        metadata.put("historyUsed",context.history() == null ? 0 : context.history().size());
        metadata.put("summaryUsed",context.conversationSummary() != null && !context.conversationSummary().isBlank());
        metadata.put("conversationEvidenceUsed",context.conversationEvidence() != null && !context.conversationEvidence().isBlank());
        response.setMetadata(metadata);
        return response;
    }
}
