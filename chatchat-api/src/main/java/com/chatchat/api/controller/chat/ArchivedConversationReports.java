package com.chatchat.api.controller.chat;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.nativecline.NativeHtmlReport;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.conversation.model.Conversation;
import com.chatchat.chat.task.core.AgentExecutionState;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.common.runtime.coding.VisualReportMode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
class ArchivedConversationReports {
    private final ObjectProvider<UserAssetService> assets;
    private final AgentTaskLatestRepository tasks;
    private final ObjectAccessService access;

    Conversation restore(HttpServletRequest request, Conversation conversation) {
        UserAssetService service = assets.getIfAvailable();
        String user = access.user(request);
        String tenant = access.tenant(request);
        if (service == null || user == null || !Objects.equals(tenant, conversation.getTenantId())
            || conversation.getMessages() == null) return conversation;
        var owners = access.ownerAliases(request);
        if (!owners.contains(conversation.getUserId())) return conversation;
        var owner = new UserAssetService.Owner(tenant, user);
        var lastAssistant = conversation.getMessages().stream().filter(message -> "assistant".equals(message.getRole()))
            .reduce((previous, current) -> current).orElse(null);
        for (var message : conversation.getMessages()) {
            if (!"assistant".equals(message.getRole()) || Boolean.TRUE.equals(message.getStreaming())
                || message.getTaskId() == null || message.getTaskId().isBlank()) continue;
            Map<String, Object> ui = message.getUiResponse() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(message.getUiResponse());
            var visual = new LinkedHashMap<String, Object>();
            if (ui.get("visualReport") instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> { if (key instanceof String name) visual.put(name, value); });
            }
            boolean displayedFailure = "failed".equalsIgnoreCase(message.getStatus())
                || "FAILED".equalsIgnoreCase(Objects.toString(ui.get("status"), ""))
                || "FAILED".equalsIgnoreCase(Objects.toString(visual.get("status"), ""));
            boolean staleConversationFailure = message == lastAssistant && "failed".equalsIgnoreCase(conversation.getStatus());
            boolean alreadyPresented = visual.get("htmlReport") instanceof Map<?, ?> || visual.get("markdownReport") instanceof Map<?, ?>;
            if (alreadyPresented && !displayedFailure && !staleConversationFailure) continue;
            try {
                var task = tasks.findById(message.getTaskId()).orElse(null);
                if (task == null || !tenant.equals(task.getTenantId()) || !owners.contains(task.getUserId())
                    || !conversation.getId().equals(task.getSessionId()) || task.getExecutionAttemptId() == null) continue;
                AgentExecutionState state = AgentExecutionState.fromWire(task.getCanonicalState());
                if (!state.terminal()) continue;
                if (state == AgentExecutionState.SUCCEEDED && (displayedFailure || staleConversationFailure)) {
                    message.setStatus("completed");
                    if (staleConversationFailure) conversation.setStatus("completed");
                    ui.put("status", "SUCCESS");
                    if (!visual.isEmpty()) {
                        if ("FAILED".equalsIgnoreCase(Objects.toString(visual.get("status"), ""))) visual.put("status", "SUCCESS");
                        ui.put("visualReport", visual);
                    }
                    if (displayedFailure) {
                        String summary = Objects.toString(visual.get("markdown"), "");
                        if (summary.isBlank()) summary = task.getAnswerSummary();
                        if (summary == null || summary.isBlank()) summary = "任务已完成。";
                        message.setContent(summary);
                        ui.put("answer", summary);
                        ui.remove("answerBlocks");
                    }
                    message.setUiResponse(ui);
                }
                if (alreadyPresented) continue;
                var entry = service.findNativeHtmlEntries(owner, task.getExecutionAttemptId()).stream()
                    .filter(file -> file.size() > 0 && file.size() <= 8L * 1024 * 1024)
                    .findFirst().orElse(null);
                if (entry == null) continue;
                visual.put("htmlReport", NativeHtmlReport.descriptor(entry));
                visual.putIfAbsent("schemaVersion", VisualReportMode.SCHEMA);
                visual.putIfAbsent("title", "分析报告");
                visual.putIfAbsent("status", switch (state) {
                    case SUCCEEDED -> "SUCCESS";
                    case PARTIAL -> "PARTIAL";
                    default -> "FAILED";
                });
                ui.put("visualReport", visual);
                message.setUiResponse(ui);
            } catch (DataAccessException | IllegalArgumentException | SecurityException unavailable) {
                log.debug("Archived HTML could not be restored for task {}", message.getTaskId(), unavailable);
            }
        }
        return conversation;
    }
}
