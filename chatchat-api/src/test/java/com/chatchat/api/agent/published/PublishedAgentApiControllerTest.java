package com.chatchat.api.agent.published;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.task.core.AgentExecutionState;
import com.chatchat.chat.task.core.AgentTaskResponse;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.util.zip.ZipInputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class PublishedAgentApiControllerTest {

    private final AgentTaskService taskService = mock(AgentTaskService.class);
    private final SkillCatalogService skillCatalogService = mock(SkillCatalogService.class);
    private final EnterpriseAdminService enterpriseAdminService = mock(EnterpriseAdminService.class);
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private MockMvc mockMvc;
    private com.chatchat.api.assets.AssetAnalysisInputs inputs;
    private com.chatchat.api.assets.UserAssetController assets;
    private UserAssetService reportAssets;

    @BeforeEach
    void setUp() {
        PublishedAgentApiController controller = new PublishedAgentApiController(
            taskService, skillCatalogService, enterpriseAdminService, objectMapper);
        inputs=mock(com.chatchat.api.assets.AssetAnalysisInputs.class);
        assets=mock(com.chatchat.api.assets.UserAssetController.class);
        reportAssets = mock(UserAssetService.class);
        var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("inputs",inputs);beans.registerSingleton("assets",assets);
        beans.registerSingleton("reportAssets", reportAssets);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"attachmentInputs",beans.getBeanProvider(com.chatchat.api.assets.AssetAnalysisInputs.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"assetControllers",beans.getBeanProvider(com.chatchat.api.assets.UserAssetController.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "reportAssets", beans.getBeanProvider(UserAssetService.class));
        mockMvc = standaloneSetup(controller)
            .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON)).build();
        when(skillCatalogService.isPublished("finance-agent")).thenReturn(true);
        when(skillCatalogService.resolve("finance-agent")).thenReturn(publishedAgent());
        when(enterpriseAdminService.canAccessAgent(anyString(), anyString())).thenReturn(true);
        when(taskService.listEventsAfter(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt()))
            .thenReturn(List.of());
    }

    @Test void explicitlySelectedAttachmentsAreOwnerCheckedAndStoredWithTheQuestion() throws Exception {
        when(taskService.submit(org.mockito.ArgumentMatchers.any())).thenReturn(task("user-a","RUNNING","EXECUTING"));
        String id="a".repeat(64);
        mockMvc.perform(post("/api/v1/published-agents/finance-agent/questions")
            .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID,"tenant-a")
            .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID,"user-a")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"question\":\"sum amounts\",\"attachmentIds\":[\""+id+"\"],\"parameters\":{\"__userAssetIds\":[\"forged\"]}}"))
            .andExpect(status().isAccepted());
        verify(inputs).validate(new com.chatchat.api.assets.UserAssetService.Owner("tenant-a","user-a"),List.of(id));
        verify(taskService).submit(org.mockito.ArgumentMatchers.argThat(request->
            request.getToolInput().get("__userAssetIds").equals(List.of(id))));
    }

    @Test void foreignAttachmentCannotStartAnAgentTask() throws Exception {
        org.mockito.Mockito.doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND))
            .when(inputs).validate(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyList());
        mockMvc.perform(post("/api/v1/published-agents/finance-agent/questions")
            .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID,"tenant-a")
            .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID,"user-a")
            .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"sum\",\"attachmentIds\":[\""+"b".repeat(64)+"\"]}"))
            .andExpect(status().isNotFound());
        org.mockito.Mockito.verifyNoInteractions(taskService);
    }

    @Test void attachmentUploadRequiresPublishedAgentAuthorizationBeforeStorage() throws Exception {
        when(enterpriseAdminService.canAccessAgent("user-a","finance-agent")).thenReturn(false);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api/v1/published-agents/finance-agent/attachments")
            .file(new org.springframework.mock.web.MockMultipartFile("file","input.csv","text/csv","a\n1".getBytes()))
            .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID,"tenant-a")
            .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID,"user-a"))
            .andExpect(status().isForbidden());
        org.mockito.Mockito.verifyNoInteractions(assets,taskService);
    }

    @Test
    void submitsWithAuthenticatedIdentityAndImmutablePublishedAgentContract() throws Exception {
        when(taskService.submit(org.mockito.ArgumentMatchers.any())).thenReturn(task("user-a", "RUNNING", "EXECUTING"));

        mockMvc.perform(post("/api/v1/published-agents/finance-agent/questions")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USERNAME, "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "question":"How is revenue?",
                      "sessionId":"conversation-1",
                      "idempotencyKey":"request-1",
                      "parameters":{"region":"east","__agentRunId":"forged"}
                    }
                    """))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.code").value(202))
            .andExpect(jsonPath("$.data.taskId").value("task-1"))
            .andExpect(jsonPath("$.data.statusUrl").value("/api/v1/published-agents/finance-agent/questions/task-1/status"))
            .andExpect(jsonPath("$.data.cancelUrl").value("/api/v1/published-agents/finance-agent/questions/task-1"))
            .andExpect(jsonPath("$.data.answerUrl").value("/api/v1/published-agents/finance-agent/questions/task-1/answer"));

        ArgumentCaptor<AgentTaskSubmitRequest> captor = ArgumentCaptor.forClass(AgentTaskSubmitRequest.class);
        verify(taskService).submit(captor.capture());
        AgentTaskSubmitRequest submitted = captor.getValue();
        assertThat(submitted.getTenantId()).isEqualTo("tenant-a");
        assertThat(submitted.getUserId()).isEqualTo("user-a");
        assertThat(submitted.getAgentId()).isEqualTo("finance-agent");
        assertThat(submitted.getSkillId()).isEqualTo("finance-agent");
        assertThat(submitted.getMode()).isEqualTo("agent_chat");
        assertThat(submitted.getRequestSource()).isEqualTo("AGENT_API");
        assertThat(submitted.getToolInput()).containsEntry("region", "east").doesNotContainKey("__agentRunId");
        assertThat(submitted.getToolInput()).containsEntry("reportMode", "visual");
        assertThat(submitted.getIdempotencyKey()).startsWith("published-api:").hasSize(78);
    }

    @Test
    void reportSwitchOverridesLegacyParametersAndRejectsUnknownModes() throws Exception {
        when(taskService.submit(org.mockito.ArgumentMatchers.any())).thenReturn(task("user-a", "RUNNING", "EXECUTING"));
        String path = "/api/v1/published-agents/finance-agent/questions";
        mockMvc.perform(post(path).requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"sum\",\"reportMode\":\"off\",\"parameters\":{\"reportMode\":\"visual\"}}"))
            .andExpect(status().isAccepted());
        mockMvc.perform(post(path).requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"sum\",\"reportMode\":\"pdf\"}"))
            .andExpect(status().isBadRequest());
        verify(taskService).submit(org.mockito.ArgumentMatchers.argThat(request -> "off".equals(request.getToolInput().get("reportMode"))));
    }

    @Test
    void downloadsMarkdownGuideForTheSpecificAgentAsAnAdministrator() throws Exception {
        when(enterpriseAdminService.hasAllAgentAccess("user-a")).thenReturn(true);
        var response = mockMvc.perform(get("/api/v1/published-agents/finance-agent/curl-example").param("format", "markdown")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getHeader("Content-Disposition")).contains("attachment", "finance-agent-api.md");
        String guide = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(guide)
            .contains("finance-agent", "reportMode", "bundle=true", "data.report.downloadUrl", "<paste-agent-api-token>",
                "export AGENT_BASE_URL=\"http://localhost\"")
            .doesNotContain("{{AGENT_ID}}", "{{BASE_URL}}", "SUBMIT_RESPONSE=");
        var endpoints = List.of(
            "POST /api/v1/published-agents/{agentId}/attachments",
            "POST /api/v1/published-agents/{agentId}/questions",
            "GET /api/v1/published-agents/{agentId}/questions/{taskId}/status",
            "GET /api/v1/published-agents/{agentId}/questions/{taskId}/answer",
            "GET /api/v1/published-agents/{agentId}/questions/{taskId}/report",
            "DELETE /api/v1/published-agents/{agentId}/questions/{taskId}"
        );
        String[] sections = guide.split("(?m)^## ");
        assertThat(sections).hasSize(8);
        for (int index = 0; index < endpoints.size(); index++) {
            String section = sections[index + 2];
            assertThat(section).contains("`" + endpoints.get(index) + "`",
                "### 输入参数", "### 返回参数", "### 请求示例", "### 响应示例");
        }
        var jsonExamples = java.util.regex.Pattern.compile("```json\\R(.*?)\\R```", java.util.regex.Pattern.DOTALL).matcher(guide);
        int examples = 0;
        while (jsonExamples.find()) {
            assertThat(objectMapper.readTree(jsonExamples.group(1)).has("data")).isTrue();
            examples++;
        }
        assertThat(examples).isEqualTo(5);
    }

    @Test
    void servesEscapedHtmlAndZipOnlyToTheAuthorizedTaskOwnerUsingAnApiToken() throws Exception {
        when(taskService.get("tenant-a", "task-1")).thenReturn(Optional.of(task("user-a", "SUCCESS", "SUCCEEDED")));
        when(taskService.finalNotificationContent("tenant-a", "task-1")).thenReturn(Optional.of(
            new AgentTaskService.AgentNotificationContent("# Verified\n\n<script>alert(1)</script>", List.of())));
        when(taskService.publishedAgentReportEnabled("tenant-a", "task-1")).thenReturn(true);
        String path = "/api/v1/published-agents/finance-agent/questions/task-1/";
        mockMvc.perform(get(path + "answer").requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a")
                .requestAttr(ApiAuthenticationFilter.AGENT_API_TOKEN_ID, "test-token"))
            .andExpect(jsonPath("$.data.report.downloadUrl").value(path + "report"));
        mockMvc.perform(get(path + "report").requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isForbidden());
        mockMvc.perform(get(path + "report").requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-b").requestAttr(ApiAuthenticationFilter.AGENT_API_TOKEN_ID, "test-token"))
            .andExpect(status().isForbidden());
        var html = mockMvc.perform(get(path + "report").requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a").requestAttr(ApiAuthenticationFilter.AGENT_API_TOKEN_ID, "test-token"))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(html.getContentType()).startsWith("text/html");
        assertThat(html.getContentAsString(StandardCharsets.UTF_8)).contains("<h1>Verified</h1>").doesNotContain("<script>");
        var bundle = mockMvc.perform(get(path + "report").param("bundle", "true")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a").requestAttr(ApiAuthenticationFilter.AGENT_API_TOKEN_ID, "test-token"))
            .andExpect(status().isOk()).andReturn().getResponse();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bundle.getContentAsByteArray()))) {
            assertThat(zip.getNextEntry().getName()).isEqualTo("report.html");
            assertThat(zip.readAllBytes()).isEqualTo(html.getContentAsByteArray());
        }
    }

    @Test
    void deliversTheBoundNativeHtmlAndPreservesRelativeAssetsInThePackage() throws Exception {
        var owner = new UserAssetService.Owner("tenant-a", "user-a");
        byte[] source = "<html><link rel=\"stylesheet\" href=\"theme.css\"><h1>Report</h1></html>".getBytes(StandardCharsets.UTF_8);
        byte[] css = "h1{color:blue}".getBytes(StandardCharsets.UTF_8);
        var entry = new UserAssetService.File("html", "ARTIFACT", "main.html", "text/html", UserAssetService.hash(source),
            source.length, "AVAILABLE", "native-task", "native-run", "coding-node:session:output/main.html", 1);
        var asset = new UserAssetService.File("css", "ARTIFACT", "theme.css", "text/css", UserAssetService.hash(css),
            css.length, "AVAILABLE", "native-task", "native-run", "coding-node:session:output/theme.css", 1);
        when(taskService.get("tenant-a", "task-1")).thenReturn(Optional.of(task("user-a", "SUCCESS", "SUCCEEDED")));
        when(taskService.publishedAgentReportEnabled("tenant-a", "task-1")).thenReturn(true);
        when(taskService.finalNotificationContent("tenant-a", "task-1")).thenReturn(Optional.of(
            new AgentTaskService.AgentNotificationContent("Fallback", List.of(),
                new AgentTaskService.AgentReportArchive("html", "native-task", "native-run", "output/main.html"))));
        when(reportAssets.get(owner, "html")).thenReturn(entry);
        when(reportAssets.listPage(owner, null, "native-task", 100, 0)).thenReturn(List.of(entry, asset));
        when(reportAssets.read(owner, "html")).thenReturn(source);
        when(reportAssets.read(owner, "css")).thenReturn(css);
        String path = "/api/v1/published-agents/finance-agent/questions/task-1/report";
        String answerPath = "/api/v1/published-agents/finance-agent/questions/task-1/answer";
        mockMvc.perform(get(answerPath).requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.report.viewUrl").value("/api/v1/interactions/user-assets/html/report-bundle"))
            .andExpect(jsonPath("$.data.report.downloadUrl").doesNotExist())
            .andExpect(jsonPath("$.data.report.bundleUrl").doesNotExist());
        var request = get(path).requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
            .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a").requestAttr(ApiAuthenticationFilter.AGENT_API_TOKEN_ID, "test-token");
        assertThat(mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
            .isEqualTo(source);
        var response = mockMvc.perform(request.param("bundle", "true")).andExpect(status().isOk()).andReturn().getResponse();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            assertThat(zip.getNextEntry().getName()).isEqualTo("output/main.html");
            assertThat(zip.readAllBytes()).isEqualTo(source);
            assertThat(zip.getNextEntry().getName()).isEqualTo("output/theme.css");
            assertThat(zip.readAllBytes()).isEqualTo(css);
        }
        when(taskService.publishedAgentReportEnabled("tenant-a", "task-1")).thenReturn(false);
        mockMvc.perform(request).andExpect(status().isNotFound());
    }

    @Test
    void deniesReadingAnotherUsersTaskInsideTheSameTenant() throws Exception {
        when(taskService.get("tenant-a", "task-1")).thenReturn(Optional.of(task("user-b", "RUNNING", "EXECUTING")));

        mockMvc.perform(get("/api/v1/published-agents/finance-agent/questions/task-1/status")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USERNAME, "alice"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void returnsRunStatusAndFullFinalAnswerForTheOwner() throws Exception {
        AgentTaskResponse completed = task("user-a", "SUCCESS", "SUCCEEDED");
        when(taskService.get("tenant-a", "task-1")).thenReturn(Optional.of(completed));
        when(taskService.finalNotificationContent("tenant-a", "task-1")).thenReturn(Optional.of(
            new AgentTaskService.AgentNotificationContent("Revenue grew 12%.", List.of(Map.of("title", "Q2 report")))));

        mockMvc.perform(get("/api/v1/published-agents/finance-agent/questions/task-1/status")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.terminal").value(true))
            .andExpect(jsonPath("$.data.answerAvailable").value(true))
            .andExpect(jsonPath("$.data.cancelUrl").value("/api/v1/published-agents/finance-agent/questions/task-1"))
            .andExpect(jsonPath("$.data.events").isArray())
            .andExpect(jsonPath("$.data.eventCursor").value(0))
            .andExpect(jsonPath("$.data.hasMoreEvents").value(false));

        mockMvc.perform(get("/api/v1/published-agents/finance-agent/questions/task-1/answer")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.ready").value(true))
            .andExpect(jsonPath("$.data.answer").value("Revenue grew 12%."))
            .andExpect(jsonPath("$.data.references[0].title").value("Q2 report"));
    }

    @Test
    void cancelsOnlyTheAuthenticatedOwnersNonTerminalTask() throws Exception {
        AgentTaskResponse running = task("user-a", "RUNNING", "EXECUTING");
        AgentTaskResponse cancelled = task("user-a", "CANCELLED", "CANCELLED");
        when(taskService.get("tenant-a", "task-1")).thenReturn(Optional.of(running));
        when(taskService.cancel("tenant-a", "task-1")).thenReturn(cancelled);

        mockMvc.perform(delete("/api/v1/published-agents/finance-agent/questions/task-1")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.taskId").value("task-1"))
            .andExpect(jsonPath("$.data.status").value("CANCELLED"))
            .andExpect(jsonPath("$.data.terminal").value(true));

        verify(taskService).cancel("tenant-a", "task-1");
    }

    @Test
    void deniesCancellingAnotherUsersTask() throws Exception {
        when(taskService.get("tenant-a", "task-1"))
            .thenReturn(Optional.of(task("user-b", "RUNNING", "EXECUTING")));

        mockMvc.perform(delete("/api/v1/published-agents/finance-agent/questions/task-1")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value(403));

        org.mockito.Mockito.verify(taskService, org.mockito.Mockito.never())
            .cancel(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void returnsIncrementalSanitizedEventsWithCursor() throws Exception {
        when(taskService.get("tenant-a", "task-1"))
            .thenReturn(Optional.of(task("user-a", "RUNNING", "EXECUTING")));
        when(taskService.listEventsAfter("tenant-a", "task-1", 7L, 3)).thenReturn(List.of(
            AgentEvent.builder()
                .eventId("event-8")
                .sequence(8L)
                .type("TOOL_CALL")
                .status("WAIT_TOOL")
                .eventScope("TASK")
                .toolName("finance_lookup")
                .payload("{\"message\":\"Calling finance lookup\",\"toolName\":\"finance_lookup\",\"authorization\":\"Bearer secret\",\"tenantId\":\"private\",\"answer\":\"must only be returned by the answer endpoint\",\"debug\":{\"trace\":\"private\"},\"metadata\":{\"taskId\":\"tenant:run:tool\",\"stage\":\"TOOL_STARTED\"},\"__runtime\":{\"secret\":\"private\"}}")
                .createTime(1_787_932_800_000L)
                .build(),
            AgentEvent.builder().eventId("event-9").sequence(9L).type("STATUS")
                .status("RUNNING").payload("{\"message\":\"working\"}").createTime(1_787_932_801_000L).build(),
            AgentEvent.builder().eventId("event-10").sequence(10L).type("THINK")
                .status("RUNNING").payload("{}").createTime(1_787_932_802_000L).build()
        ));

        mockMvc.perform(get("/api/v1/published-agents/finance-agent/questions/task-1/status")
                .param("afterSequence", "7")
                .param("eventLimit", "2")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.events.length()").value(2))
            .andExpect(jsonPath("$.data.events[0].eventId").value("event-8"))
            .andExpect(jsonPath("$.data.events[0].sequence").value(8))
            .andExpect(jsonPath("$.data.events[0].payload.message").value("Calling finance lookup"))
            .andExpect(jsonPath("$.data.events[0].payload.toolName").value("finance_lookup"))
            .andExpect(jsonPath("$.data.events[0].payload.metadata.stage").value("TOOL_STARTED"))
            .andExpect(jsonPath("$.data.events[0].payload.authorization").doesNotExist())
            .andExpect(jsonPath("$.data.events[0].payload.tenantId").doesNotExist())
            .andExpect(jsonPath("$.data.events[0].payload.metadata.taskId").doesNotExist())
            .andExpect(jsonPath("$.data.events[0].payload.__runtime").doesNotExist())
            .andExpect(jsonPath("$.data.events[0].payload.answer").doesNotExist())
            .andExpect(jsonPath("$.data.events[0].payload.debug").doesNotExist())
            .andExpect(jsonPath("$.data.eventCursor").value(9))
            .andExpect(jsonPath("$.data.hasMoreEvents").value(true));
    }

    @Test
    void publishesOnlyTypedTaskClassificationWithoutLeakingPrivateMetadata() throws Exception {
        when(taskService.get("tenant-a", "task-1"))
            .thenReturn(Optional.of(task("user-a", "RUNNING", "EXECUTING")));
        for (String type : List.of("QA", "DATA_ANALYSIS")) {
            when(taskService.listEventsAfter("tenant-a", "task-1", 7L, 3)).thenReturn(List.of(
                AgentEvent.builder().eventId("event-8").sequence(8L).type("RUNTIME_OBSERVATION")
                    .payload(objectMapper.writeValueAsString(Map.of("payload", Map.of("stage", "TASK_CLASSIFICATION",
                        "taskType", type, "password", "private-classification-secret")))).build(),
                AgentEvent.builder().eventId("event-9").sequence(9L).type("RUNTIME_OBSERVATION")
                    .payload(objectMapper.writeValueAsString(Map.of("payload", Map.of("stage", "TASK_CLASSIFICATION",
                        "taskType", "private-classification-secret")))).build()));
            mockMvc.perform(get("/api/v1/published-agents/finance-agent/questions/task-1/status")
                    .param("afterSequence", "7").param("eventLimit", "2")
                    .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                    .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.events[0].payload.payload.taskType").value(type))
                .andExpect(jsonPath("$.data.events[0].payload.payload.password").doesNotExist())
                .andExpect(jsonPath("$.data.events[1].payload.payload.taskType").doesNotExist());
        }
    }

    @Test
    void exposesCurlExamplesOnlyToPlatformAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/published-agents/finance-agent/curl-example")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USERNAME, "alice"))
            .andExpect(status().isForbidden());

        when(enterpriseAdminService.hasAllAgentAccess("admin-id")).thenReturn(true);
        mockMvc.perform(get("/api/v1/published-agents/finance-agent/curl-example")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "platform")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "admin-id")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USERNAME, "admin"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.submitCurl").value(org.hamcrest.Matchers.containsString("/questions")))
            .andExpect(jsonPath("$.data.statusCurl").value(org.hamcrest.Matchers.containsString("/status")))
            .andExpect(jsonPath("$.data.cancelCurl").value(org.hamcrest.Matchers.containsString("--request DELETE")))
            .andExpect(jsonPath("$.data.cancelCurl").value(org.hamcrest.Matchers.containsString("/questions/${TASK_ID}")))
            .andExpect(jsonPath("$.data.answerCurl").value(org.hamcrest.Matchers.containsString("/answer")))
            .andExpect(jsonPath("$.data.tokenEnvironmentVariable").value("AGENT_TOKEN"))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("AGENT_BASE_URL")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("AGENT_TOKEN")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("TASK_ID=$(")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("while true")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString(".data.terminal")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString(".data.eventCursor")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString(".data.hasMoreEvents")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("Accept: application/json")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("POLL_TIMEOUT_SECONDS=900")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("exit 124")))
            .andExpect(jsonPath("$.data.submitCurl").value(org.hamcrest.Matchers.containsString("--connect-timeout 10 --max-time 30")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.not(
                org.hamcrest.Matchers.containsString("--fail-with-body"))))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("--fail --connect-timeout")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("if ! SUBMIT_RESPONSE=$(")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("if ! STATUS_RESPONSE=$(")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("STOP_AGENT_RUN")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("if ! CANCEL_RESPONSE=$(")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString("if ! ANSWER_RESPONSE=$(")))
            .andExpect(jsonPath("$.data.statusCurl").value(org.hamcrest.Matchers.containsString("afterSequence=")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.containsString(".data.answerAvailable")))
            .andExpect(jsonPath("$.data.completeExample").value(org.hamcrest.Matchers.not(
                org.hamcrest.Matchers.containsString("export TASK_ID"))));
    }

    @Test
    void rejectsAnUnpublishedAgentBeforeTaskSubmission() throws Exception {
        when(skillCatalogService.isPublished("finance-agent")).thenReturn(false);

        mockMvc.perform(post("/api/v1/published-agents/finance-agent/questions")
                .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-a")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"hello\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value(404));
    }

    private AgentTaskResponse task(String userId, String status, String canonicalState) {
        Instant now = Instant.parse("2026-08-28T10:00:00Z");
        return new AgentTaskResponse(
            "task-1", "execution-1", "execution-1", "attempt-1", null, 1, canonicalState,
            "tenant-a", userId, "finance-agent", "conversation-1", status, "How is revenue?",
            "Revenue grew 12%.", null, null, null, null, null, null, null, now, now,
            AgentExecutionState.fromWire(canonicalState).terminal() ? now : null, 0L, List.of()
        );
    }

    private SkillDefinition publishedAgent() {
        return new SkillDefinition(
            "finance-agent", "Finance Agent", "Finance", List.of(), List.of(), "agent_chat", null,
            "system", null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
            Map.of(), List.of(), "published", false
        );
    }
}
