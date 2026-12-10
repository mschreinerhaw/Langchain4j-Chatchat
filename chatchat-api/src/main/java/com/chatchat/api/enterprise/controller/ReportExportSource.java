package com.chatchat.api.enterprise.controller;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.nativecline.NativeHtmlReport;
import com.chatchat.api.runtime.coding.nativecline.NativeMarkdownReport;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.conversation.service.ConversationService;
import com.chatchat.chat.task.core.AgentExecutionState;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.event.AgentEventStore;
import com.chatchat.chat.uiartifact.UiArtifactService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class ReportExportSource {
    record ChartView(Integer chartIndex, Double start, Double end, List<Integer> hidden, String transaction) {
        boolean valid() {
            return chartIndex != null && chartIndex >= 0 && chartIndex < 64
                && (start == null && end == null || start != null && end != null && start >= 0 && end <= 100 && start < end)
                && (hidden == null || hidden.size() <= 120 && hidden.stream().allMatch(i -> i != null && i >= 0 && i < 120))
                && (transaction == null || transaction.matches("T-[0-9]{3}"));
        }
    }
    record Reference(String reportId, String conversationId, String messageId, List<ChartView> viewState) {
        Reference(String reportId, String conversationId, String messageId) {
            this(reportId, conversationId, messageId, null);
        }
        boolean hasViewState() { return viewState != null && !viewState.isEmpty(); }
        boolean validViewState() {
            return !hasViewState() || isArchive() && viewState.size() <= 64
                && viewState.stream().allMatch(view -> view != null && view.valid())
                && viewState.stream().map(ChartView::chartIndex).distinct().count() == viewState.size();
        }
        boolean isArchive() { return reportId != null; }
        String auditId() { return isArchive() ? reportId : messageId; }
    }
    record Document(String entry, List<NativeHtmlReport.Resource> files, List<ChartView> viewState) {
        Document(String entry, List<NativeHtmlReport.Resource> files) {
            this(entry, files, null);
        }
    }

    private final ObjectProvider<UserAssetService> assets;
    private final ObjectAccessService access;
    private final ConversationService conversations;
    private final AgentTaskLatestRepository tasks;
    private final AgentEventStore events;
    private final UiArtifactService uiArtifacts;
    private final ObjectMapper json;
    private final Parser markdownParser = Parser.builder().extensions(List.of(TablesExtension.create())).build();
    private final HtmlRenderer markdownRenderer = HtmlRenderer.builder()
        .extensions(List.of(TablesExtension.create())).escapeHtml(true).sanitizeUrls(true).build();

    ReportExportSource(ObjectProvider<UserAssetService> assets, ObjectAccessService access, ConversationService conversations,
                       AgentTaskLatestRepository tasks, AgentEventStore events, UiArtifactService uiArtifacts, ObjectMapper json) {
        this.assets = assets;
        this.access = access;
        this.conversations = conversations;
        this.tasks = tasks;
        this.events = events;
        this.uiArtifacts = uiArtifacts;
        this.json = json;
    }

    Document load(HttpServletRequest request, Reference reference) {
        if (reference.isArchive()) {
            var service = assets.getIfAvailable();
            if (service == null) throw missing();
            var owner = new UserAssetService.Owner(access.tenant(request), access.user(request));
            var bundle = NativeHtmlReport.load(service, owner, reference.reportId());
            return new Document(NativeHtmlReport.path(bundle.entry()), bundle.files(), reference.viewState());
        }
        access.requireConversation(request, reference.conversationId(), false);
        var conversation = conversations.getConversation(access.tenant(request), reference.conversationId()).orElseThrow(ReportExportSource::missing);
        if (conversation.getMessages() == null) throw missing();
        var message = conversation.getMessages().stream()
            .filter(row -> reference.messageId().equals(row.getId()) && "assistant".equals(row.getRole())
                && !Boolean.TRUE.equals(row.getStreaming())).findFirst().orElseThrow(ReportExportSource::missing);
        if (message.getTaskId() == null || message.getTaskId().isBlank()) throw missing();
        String tenant = access.tenant(request);
        var task = tasks.findById(message.getTaskId()).filter(value ->
            tenant.equals(value.getTenantId()) && reference.conversationId().equals(value.getSessionId())
            && access.ownerAliases(request).contains(value.getUserId())
            && AgentExecutionState.fromWire(value.getCanonicalState()).terminal()).orElseThrow(ReportExportSource::missing);
        var latest = events.findLatestByTask(tenant, task.getSessionId(), task.getTaskId())
            .filter(event -> matchesAttempt(event, task.getExecutionAttemptId()));
        var answerEvent = events.findFirstByTaskAndType(tenant, task.getSessionId(), task.getTaskId(), "ANSWER")
            .filter(event -> matchesAttempt(event, task.getExecutionAttemptId()));
        String archive = latest.map(event -> markdownArchive(tenant, event)).filter(id -> !id.isBlank())
            .or(() -> answerEvent.map(event -> markdownArchive(tenant, event)).filter(id -> !id.isBlank()))
            .orElseGet(() -> events.findFirstByTaskAndType(tenant, task.getSessionId(), task.getTaskId(), "RESULT")
                .filter(event -> matchesAttempt(event, task.getExecutionAttemptId()))
                .map(event -> markdownArchive(tenant, event)).orElse(""));
        if (!archive.isBlank()) {
            var service = assets.getIfAvailable();
            if (service == null) throw missing();
            var owner = new UserAssetService.Owner(tenant, access.user(request));
            var bundle = NativeMarkdownReport.load(service, owner, service.get(owner, archive));
            return markdownDocument(new String(bundle.markdown(), StandardCharsets.UTF_8), bundle.images());
        }
        String markdown = latest.map(this::answer).orElse("");
        if (markdown.isBlank()) {
            markdown = answerEvent.map(this::answer).orElse("");
        }
        if (markdown == null || markdown.isBlank()) throw missing();
        return markdownDocument(markdown, List.of());
    }

    private Document markdownDocument(String markdown, List<NativeMarkdownReport.ImageFile> images) {
        if (markdown.length() > 500_000) throw new IllegalArgumentException("Report exceeds text limit");
        String html = """
            <!DOCTYPE html><html lang="zh-CN"><head><meta charset="UTF-8"><title>分析报告</title>
            <style>body{color:#233249;font:14px/1.65 sans-serif} h1,h2,h3{break-after:avoid}
            table{width:100%;border-collapse:collapse} th,td{border:1px solid #cbd5e1;padding:.35em .55em;overflow-wrap:anywhere}
            th{background:#eef3f9} tr{break-inside:avoid} img{max-width:100%;height:auto} pre{background:#f3f6f9;padding:8px;white-space:pre-wrap}</style>
            </head><body>""" + markdownRenderer.render(markdownParser.parse(markdown)) + "</body></html>";
        var resources = new ArrayList<NativeHtmlReport.Resource>();
        resources.add(NativeHtmlReport.Resource.of("report.html", html.getBytes(StandardCharsets.UTF_8)));
        for (var image : images) resources.add(NativeHtmlReport.Resource.of(image.path(), image.bytes()));
        return new Document("report.html", List.copyOf(resources));
    }

    private String markdownArchive(String tenant, AgentEvent event) {
        if (event.getPayload() == null || !List.of("COMPLETE", "ANSWER", "RESULT").contains(event.getType())) return "";
        try {
            var payload = json.readTree(event.getPayload());
            for (String pointer : List.of("/uiResponse/visualReport", "/executionResult/uiResponse/visualReport", "/visualReport")) {
                String id = payload.at(pointer + "/markdownReport/entryFileId").asText("");
                if (id.matches("[a-f0-9]{64}")) return id;
            }
            String artifact = payload.at("/uiArtifact/artifactId").asText(
                payload.at("/uiResponse/uiArtifact/artifactId").asText(""));
            if (artifact.matches("ui_[a-f0-9]{32}")) {
                return uiArtifacts.resource(tenant, artifact, "visual-report")
                    .map(report -> json.valueToTree(report).at("/markdownReport/entryFileId").asText(""))
                    .filter(id -> id.matches("[a-f0-9]{64}")).orElse("");
            }
            return "";
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalArgumentException("Stored report has invalid JSON", malformed);
        }
    }

    private static boolean matchesAttempt(AgentEvent event, String attempt) {
        return attempt == null || Objects.equals(attempt, event.getAttemptId());
    }

    private String answer(AgentEvent event) {
        if (!List.of("COMPLETE", "ANSWER", "RESULT").contains(event.getType()) || event.getPayload() == null) return "";
        try {
            var payload = json.readTree(event.getPayload());
            for (String pointer : List.of("/uiResponse/answer", "/executionResult/uiResponse/answer", "/answer")) {
                String value = payload.at(pointer).asText("");
                if (!value.isBlank()) return value;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalArgumentException("Stored answer has invalid JSON", malformed);
        }
        return "";
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "归档报告不存在或不可访问");
    }
}
