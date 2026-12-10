package com.chatchat.api.enterprise.controller;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.exception.RuntimeScopeAccessDeniedException;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.chat.conversation.model.Conversation;
import com.chatchat.chat.conversation.service.ConversationService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.event.AgentEventStore;
import com.chatchat.chat.uiartifact.UiArtifactService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReportExportSourceTest {
    @Test
    void onlyTheOwnerCanRenderAnArchivedAssistantAnswerWithTheMatchingConversationId() throws Exception {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:report-source;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("create table chat_session(session_id varchar(64),tenant_id varchar(64),user_id varchar(64))");
        jdbc.update("insert into chat_session values ('conversation','tenant-a','owner')");
        var access = new ObjectAccessService(jdbc, mock(com.chatchat.enterprise.service.EnterpriseAdminService.class));
        var conversations = mock(ConversationService.class);
        @SuppressWarnings("unchecked")
        var provider = (ObjectProvider<UserAssetService>) mock(ObjectProvider.class);
        var tasks = mock(AgentTaskLatestRepository.class);
        var events = mock(AgentEventStore.class);
        var json = new ObjectMapper();
        var uiArtifacts = mock(UiArtifactService.class);
        var sources = new ReportExportSource(provider, access, conversations, tasks, events, uiArtifacts, json);
        var answer = new Conversation.Message();
        answer.setId("answer-1");
        answer.setRole("assistant");
        answer.setContent("# Browser substituted answer");
        answer.setTaskId("task");
        var prompt = new Conversation.Message();
        prompt.setId("prompt-1");
        prompt.setRole("user");
        var conversation = new Conversation();
        conversation.setMessages(List.of(answer, prompt));
        when(conversations.getConversation("tenant-a", "conversation")).thenReturn(Optional.of(conversation));
        var task = new AgentTaskLatestEntity();
        task.setTaskId("task");
        task.setTenantId("tenant-a");
        task.setUserId("owner");
        task.setSessionId("conversation");
        task.setCanonicalState("SUCCEEDED");
        task.setExecutionAttemptId("attempt");
        when(tasks.findById("task")).thenReturn(Optional.of(task));
        when(events.findLatestByTask("tenant-a", "conversation", "task")).thenReturn(Optional.of(AgentEvent.builder()
            .type("ANSWER").attemptId("attempt")
            .payload("{\"uiResponse\":{\"answer\":\"# Verified answer\\n\\n<script>alert(1)</script>\"}}").build()));
        var reference = new ReportExportSource.Reference(null, "conversation", "answer-1");
        assertThatThrownBy(() -> sources.load(request("tenant-b", "owner"), reference))
            .isInstanceOf(RuntimeScopeAccessDeniedException.class);
        assertThatThrownBy(() -> sources.load(request("tenant-a", "another"), reference))
            .isInstanceOf(RuntimeScopeAccessDeniedException.class);
        verifyNoInteractions(conversations);
        var document = sources.load(request("tenant-a", "owner"), reference);
        assertThat(document.files()).hasSize(1);
        String html = new String(Base64.getDecoder().decode(document.files().get(0).content()), StandardCharsets.UTF_8);
        assertThat(html).contains("<h1>Verified answer</h1>", "&lt;script&gt;")
            .doesNotContain("<script>", "Browser substituted answer");
        assertThatThrownBy(() -> sources.load(request("tenant-a", "owner"),
            new ReportExportSource.Reference(null, "conversation", "prompt-1"))).isInstanceOf(ResponseStatusException.class);

        var service = mock(UserAssetService.class);
        var owner = new UserAssetService.Owner("tenant-a", "owner");
        var entryId = "a".repeat(64);
        var markdown = "# Archived report\n\n![Quarterly sales](charts/sales.png)".getBytes(StandardCharsets.UTF_8);
        var pngOutput = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(20, 20,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", pngOutput);
        byte[] png = pngOutput.toByteArray();
        var entry = new UserAssetService.File(entryId, "ARTIFACT", "report.md", "text/markdown",
            UserAssetService.hash(markdown), markdown.length, "AVAILABLE", "native-task", "run",
            "coding-node:version:output/report/report.md", 1);
        var chart = new UserAssetService.File("chart", "ARTIFACT", "sales.png", "image/png",
            UserAssetService.hash(png), png.length, "AVAILABLE", "native-task", "run",
            "coding-node:version:output/report/charts/sales.png", 1);
        when(provider.getIfAvailable()).thenReturn(service);
        when(service.get(owner, entryId)).thenReturn(entry);
        when(service.read(owner, entryId)).thenReturn(markdown);
        when(service.read(owner, "chart")).thenReturn(png);
        when(service.listPage(owner, null, "native-task", 100, 0)).thenReturn(List.of(entry, chart));
        String reportPayload = """
            {"uiResponse":{"visualReport":{"markdownReport":{"entryFileId":"%s"}}}}
            """.formatted(entryId);
        when(events.findFirstByTaskAndType("tenant-a", "conversation", "task", "ANSWER")).thenReturn(Optional.of(
            AgentEvent.builder().type("ANSWER").attemptId("attempt").payload(reportPayload).build()));
        var report = sources.load(request("tenant-a", "owner"), reference);
        assertThat(report.files()).extracting(file -> file.path()).containsExactly("report.html", "charts/sales.png");
        assertThat(new String(Base64.getDecoder().decode(report.files().get(0).content()), StandardCharsets.UTF_8))
            .contains("<h1>Archived report</h1>", "src=\"charts/sales.png\"");
        assertThat(Base64.getDecoder().decode(report.files().get(1).content())).isEqualTo(png);
        when(events.findFirstByTaskAndType("tenant-a", "conversation", "task", "ANSWER")).thenReturn(Optional.empty());
        when(events.findFirstByTaskAndType("tenant-a", "conversation", "task", "RESULT")).thenReturn(Optional.of(
            AgentEvent.builder().type("RESULT").attemptId("attempt").payload(reportPayload).build()));
        assertThat(sources.load(request("tenant-a", "owner"), reference)).isEqualTo(report);
        var artifactId = "ui_" + "a".repeat(32);
        when(events.findLatestByTask("tenant-a", "conversation", "task")).thenReturn(Optional.of(
            AgentEvent.builder().type("COMPLETE").attemptId("attempt").payload("""
                {"uiArtifact":{"artifactId":"%s"}}
                """.formatted(artifactId)).build()));
        when(uiArtifacts.resource("tenant-a", artifactId, "visual-report")).thenReturn(Optional.of(
            java.util.Map.of("markdownReport", java.util.Map.of("entryFileId", entryId))));
        assertThat(sources.load(request("tenant-a", "owner"), reference)).isEqualTo(report);
        verify(uiArtifacts).resource("tenant-a", artifactId, "visual-report");
    }

    private static MockHttpServletRequest request(String tenant, String owner) {
        var request = new MockHttpServletRequest();
        request.setAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID, tenant);
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USER_ID, owner);
        return request;
    }
}
