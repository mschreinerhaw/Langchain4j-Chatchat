package com.chatchat.api.agent.task;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.event.AgentEventStore;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.InteractionOrchestrationService;
import com.chatchat.chat.task.schedule.AgentScheduledTaskService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.chat.task.core.AgentTaskPayload;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.chatchat.enterprise.entity.audit.SysAuditLog;
import com.chatchat.enterprise.repository.audit.SysAuditLogRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = "chatchat.test.context=agent-task-controller")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AgentTaskControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentTaskService agentTaskService;

    @Autowired
    private AgentScheduledTaskService scheduledTaskService;

    @Autowired
    private AgentTaskLatestRepository latestRepository;

    @Autowired
    private AgentEventStore eventStore;

    @Autowired
    private SysAuditLogRepository auditLogRepository;

    @MockBean
    private InteractionOrchestrationService orchestrationService;

    @MockBean
    private ChatModel chatModel;

    @MockBean
    private SkillCatalogService skillCatalogService;

    @MockBean
    private EnterpriseAdminService enterpriseAdminService;

    @BeforeEach
    void allowPublishedAgentsForSchedulerScenarios() {
        when(skillCatalogService.isPublished(any())).thenReturn(true);
        when(enterpriseAdminService.canAccessAgent(any(), any())).thenReturn(true);
    }

    @Test
    void openPageCanSubmitDefaultModelChatWithoutAnAgentGrant() throws Exception {
        when(skillCatalogService.isPublished("general")).thenReturn(false);
        var owner = "open-04301393-c556-41d3-9378-811c866e847b";
        var user = new EnterpriseAdminService.UserView(owner, "tenant-a", null, null, null, owner,
            "Portal user", null, null, "enabled", null, List.of(), List.of("workspace:chat:interact"),
            null, null, false);
        var portal = new OpenPageService.Access("portal", null, user, null);
        var request = post("/api/v1/agent/tasks")
            .requestAttr(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a")
            .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, owner)
            .requestAttr(OpenPageService.REQUEST_SCOPE, portal)
            .contentType(MediaType.APPLICATION_JSON);
        mockMvc.perform(request.content("""
            {"agentId":"general","mode":"llm_chat","query":"1+1?","availableTools":["ungranted"]}
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        mockMvc.perform(request.content("""
            {"agentId":"general","mode":"agent_chat","query":"1+1?"}
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void submitTaskAndReadEvents() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-001")
            .requestId("request-001")
            .mode("agent_chat")
            .answer("????")
            .toolTraces(java.util.List.of(InteractionToolTrace.builder()
                .toolName("document_search")
                .displayName("Document Search")
                .success(true)
                .input(Map.of("query", "????????"))
                .output("{\"hits\":1}")
                .durationMs(32L)
                .startedAt(System.currentTimeMillis())
                .finishedAt(System.currentTimeMillis() + 32L)
                .build()))
            .metadata(Map.of("source", "mock"))
            .build());

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-001",
            "userId", "user-001",
            "agentId", "general",
            "sessionId", "session-001",
            "query", "????????"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.taskId").exists())
            .andExpect(jsonPath("$.data.status").value("PENDING"))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        JsonNode task = waitForTaskStatus("tenant-001", taskId, "SUCCESS");

        org.assertj.core.api.Assertions.assertThat(task.path("data").path("answerSummary").asText())
            .contains("????");
        org.assertj.core.api.Assertions.assertThat(task.path("data").path("finishedAt").asText())
            .isNotBlank();
        org.assertj.core.api.Assertions.assertThat(task.path("data").path("lastEventSequence").asLong())
            .isGreaterThanOrEqualTo(3L);

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-001")
                .param("timeoutMs", "1000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("ANSWER"))
            .andExpect(jsonPath("$.data.status").value("SUCCESS"));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.length()").value(greaterThanOrEqualTo(3)))
            .andExpect(jsonPath("$.data[*].type", hasItem("TOOL_CALL")))
            .andExpect(jsonPath("$.data[*].type", hasItem("TOOL_RESULT")))
            .andExpect(jsonPath("$.data[*].type", hasItem("COMPLETE")));

        long lastEventSequence = task.path("data").path("lastEventSequence").asLong();
        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-001")
                .param("afterSequence", String.valueOf(lastEventSequence - 1L))
                .param("limit", "10"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].sequence").value(lastEventSequence))
            .andExpect(jsonPath("$.data[0].type").value("COMPLETE"));

        mockMvc.perform(get("/api/v1/agent/tasks/runtime")
                .param("tenantId", "tenant-001")
                .param("latestLimit", "5"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.runtimeName").value("Agent Runtime"))
            .andExpect(jsonPath("$.data.tenantId").value("tenant-001"))
            .andExpect(jsonPath("$.data.totalTasks").value(greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$.data.successTasks").value(greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$.data.latestTasks.length()").value(greaterThanOrEqualTo(1)));
    }

    @Test
    void recordsFeedbackForCompletedTaskAndAppendsFeedbackEvent() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-feedback-001")
            .requestId("request-feedback-001")
            .mode("agent_chat")
            .answer("check the slow query index")
            .metadata(Map.of("source", "mock"))
            .build());

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-feedback-001",
            "userId", "user-feedback-001",
            "agentId", "data-dev",
            "sessionId", "session-feedback-001",
            "query", "why is this SQL slow"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-feedback-001", taskId, "SUCCESS");

        String feedbackBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-feedback-001",
            "userId", "user-feedback-001",
            "useful", true,
            "adopted", true,
            "resolved", false,
            "comment", "need one more index check",
            "reasonCategory", "answer_incomplete"
        ));

        mockMvc.perform(post("/api/v1/agent/tasks/" + taskId + "/feedback")
                .param("tenantId", "tenant-feedback-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content(feedbackBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.feedbackUseful").value(true))
            .andExpect(jsonPath("$.data.feedbackAdopted").value(true))
            .andExpect(jsonPath("$.data.feedbackResolved").value(false))
            .andExpect(jsonPath("$.data.feedbackComment").value("need one more index check"))
            .andExpect(jsonPath("$.data.feedbackReasonCategory").value("answer_incomplete"));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-feedback-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data[*].type", hasItem("FEEDBACK")));

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/effects")
                .param("tenantId", "tenant-feedback-001")
                .param("lowScoreLimit", "5"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.feedbackTasks").value(1))
            .andExpect(jsonPath("$.data.usefulRate").value(100.0))
            .andExpect(jsonPath("$.data.adoptedRate").value(100.0))
            .andExpect(jsonPath("$.data.resolvedRate").value(0.0))
            .andExpect(jsonPath("$.data.reasonMetrics[0].reasonCategory").value("answer_incomplete"))
            .andExpect(jsonPath("$.data.reasonMetrics[0].label").value("回答不完整"))
            .andExpect(jsonPath("$.data.lowScoreTasks[0].taskId").value(taskId));

        waitForExperienceCount("tenant-feedback-001", 1);
        mockMvc.perform(get("/api/v1/agent/tasks/runtime/experiences")
                .param("tenantId", "tenant-feedback-001")
                .param("limit", "5"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.totalExperiences").value(1))
            .andExpect(jsonPath("$.data.totalIndexes").value(1))
            .andExpect(jsonPath("$.data.indexes[0].sampleCount").value(1))
            .andExpect(jsonPath("$.data.indexes[0].successRate").value(org.hamcrest.Matchers.greaterThan(60.0)))
            .andExpect(jsonPath("$.data.experiences[0].taskId").value(taskId))
            .andExpect(jsonPath("$.data.experiences[0].attributionSource").value("rule"))
            .andExpect(jsonPath("$.data.experiences[0].feedbackScore").value(67))
            .andExpect(jsonPath("$.data.experiences[0].improvementSuggestions").isArray());
    }

    @Test
    void confirmationResumeContinuesWaitingWorkerWithoutNewQuestionEvent() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(
            InteractionResponse.builder()
                .conversationId("session-confirm-001")
                .requestId("request-confirm-001")
                .mode("agent_chat")
                .answer("waiting confirmation")
                .toolTraces(List.of(InteractionToolTrace.builder()
                    .toolName("document_search")
                    .displayName("Document Search")
                    .success(false)
                    .runtimeMetadata(Map.of(
                        "outcome", "confirmation_required",
                        "confirmation", Map.of(
                            "token", "token-confirm-001",
                            "toolName", "document_search"
                        )
                    ))
                    .build()))
                .metadata(Map.of("confirmationRequired", true))
                .build(),
            InteractionResponse.builder()
                .conversationId("session-confirm-001")
                .requestId("request-confirm-002")
                .mode("agent_chat")
                .answer("confirmed answer")
                .metadata(Map.of("source", "mock"))
                .build()
        );

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-confirm-001",
            "userId", "user-confirm-001",
            "agentId", "general",
            "sessionId", "session-confirm-001",
            "query", "needs confirmation"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-confirm-001")
                .param("timeoutMs", "3000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("NEEDS_CONFIRMATION"))
            .andExpect(jsonPath("$.data.status").value("WAIT_CONFIRMATION"));

        String confirmationBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-confirm-001",
            "userId", "user-confirm-001",
            "agentId", "general",
            "sessionId", "session-confirm-001",
            "resumeTaskId", taskId,
            "query", "needs confirmation",
            "toolInput", Map.of(
                "mcpConfirmation", Map.of(
                    "token", "token-confirm-001",
                    "approved", true,
                    "decision", "allow_once"
                )
            )
        ));

        mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(confirmationBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.taskId").value(taskId));

        JsonNode finalTask = waitForTaskStatus("tenant-confirm-001", taskId, "SUCCESS");
        org.assertj.core.api.Assertions.assertThat(finalTask.path("data").path("answerSummary").asText())
            .contains("confirmed answer");

        List<AgentEvent> events = eventStore.listByTask("tenant-confirm-001", "session-confirm-001", taskId, 100);
        org.assertj.core.api.Assertions.assertThat(events.stream()
                .filter(event -> "QUESTION".equalsIgnoreCase(event.getType()))
                .count())
            .as("durable event types: %s", events.stream().map(AgentEvent::getType).toList())
            .isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(events.stream()
                .filter(event -> "CONFIRMATION".equalsIgnoreCase(event.getType()))
                .count())
            .isEqualTo(1);

        ArgumentCaptor<com.chatchat.chat.interaction.model.InteractionRequest> requestCaptor =
            ArgumentCaptor.forClass(com.chatchat.chat.interaction.model.InteractionRequest.class);
        verify(orchestrationService, times(2)).chat(requestCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(requestCaptor.getAllValues().get(1).getToolInput())
            .containsKey("mcpConfirmation");
    }

    @Test
    void modelErrorIsWrittenAsErrorEvent() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenThrow(new IllegalStateException("model unavailable"));

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-002",
            "userId", "user-002",
            "agentId", "general",
            "sessionId", "session-002",
            "query", "??????"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-002", taskId, "FAILED");

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-002")
                .param("timeoutMs", "1000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("ERROR"))
            .andExpect(jsonPath("$.data.status").value("FAILED"))
            .andExpect(jsonPath("$.data.payload").value(org.hamcrest.Matchers.containsString("model unavailable")));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-002"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data[?(@.type == 'ERROR')]").isNotEmpty());
    }

    @Test
    void emptyFinalAnswerPublishesNoPresentableResultInsteadOfSuccessAnswer() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-empty-answer-001")
            .requestId("request-empty-answer-001")
            .mode("agent_chat")
            .answer("")
            .metadata(Map.of("source", "mock"))
            .build());

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-empty-answer-001",
            "userId", "user-empty-answer-001",
            "agentId", "general",
            "sessionId", "session-empty-answer-001",
            "query", "produce empty answer"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-empty-answer-001", taskId, "NO_PRESENTABLE_RESULT");

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-empty-answer-001")
                .param("timeoutMs", "1000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("RESULT"))
            .andExpect(jsonPath("$.data.status").value("NO_PRESENTABLE_RESULT"))
            .andExpect(jsonPath("$.data.payload").value(org.hamcrest.Matchers.containsString("executionResult")));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-empty-answer-001")
                .param("timeoutMs", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("RESULT"))
            .andExpect(jsonPath("$.data.status").value("NO_PRESENTABLE_RESULT"));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-empty-answer-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data[?(@.type == 'ANSWER')]").isEmpty())
            .andExpect(jsonPath("$.data[?(@.type == 'RESULT' && @.status == 'NO_PRESENTABLE_RESULT')]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.type == 'COMPLETE' && @.status == 'NO_PRESENTABLE_RESULT')]").isNotEmpty());
    }

    @Test
    void toolOutputWithoutFinalAnswerPublishesPartialResult() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-partial-answer-001")
            .requestId("request-partial-answer-001")
            .mode("agent_chat")
            .answer("")
            .toolTraces(List.of(InteractionToolTrace.builder()
                .toolName("web_search")
                .displayName("Web Search")
                .success(true)
                .output("{\"items\":1}")
                .durationMs(18L)
                .build()))
            .metadata(Map.of("source", "mock"))
            .build());

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-partial-answer-001",
            "userId", "user-partial-answer-001",
            "agentId", "general",
            "sessionId", "session-partial-answer-001",
            "query", "produce partial answer"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-partial-answer-001", taskId, "PARTIAL");

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-partial-answer-001")
                .param("timeoutMs", "1000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("RESULT"))
            .andExpect(jsonPath("$.data.status").value("PARTIAL"))
            .andExpect(jsonPath("$.data.payload").value(org.hamcrest.Matchers.containsString("hasToolOutput")));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/result")
                .param("tenantId", "tenant-partial-answer-001")
                .param("timeoutMs", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.type").value("RESULT"))
            .andExpect(jsonPath("$.data.status").value("PARTIAL"));

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId + "/events")
                .param("tenantId", "tenant-partial-answer-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data[?(@.type == 'ANSWER')]").isEmpty())
            .andExpect(jsonPath("$.data[?(@.type == 'RESULT' && @.status == 'PARTIAL')]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.type == 'COMPLETE' && @.status == 'PARTIAL')]").isNotEmpty());
    }

    @Test
    void rejectEmptyQuery() throws Exception {
        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-001",
            "query", ""
        ));

        mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void rejectMissingTenantAndCrossTenantAccess() throws Exception {
        String requestBody = objectMapper.writeValueAsString(Map.of(
            "userId", "user-001",
            "agentId", "general",
            "sessionId", "session-001",
            "query", "missing tenant"
        ));

        mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(400));

        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-003")
            .requestId("request-003")
            .mode("agent_chat")
            .answer("ok")
            .build());

        String validBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-003",
            "userId", "user-003",
            "agentId", "general",
            "sessionId", "session-003",
            "query", "tenant scoped"
        ));
        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validBody))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-003", taskId, "SUCCESS");

        mockMvc.perform(get("/api/v1/agent/tasks/" + taskId)
                .param("tenantId", "tenant-other"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void cancelAndRetryTaskWithinTenantBoundary() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenThrow(new IllegalStateException("retry me"));

        String requestBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-004",
            "userId", "user-004",
            "agentId", "general",
            "sessionId", "session-004",
            "query", "cancel then retry"
        ));

        String submitResponse = mockMvc.perform(post("/api/v1/agent/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        String taskId = objectMapper.readTree(submitResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-004", taskId, "FAILED");

        mockMvc.perform(post("/api/v1/agent/tasks/" + taskId + "/cancel")
                .param("tenantId", "tenant-004"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.taskId").value(taskId));

        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-004")
            .requestId("request-004")
            .mode("agent_chat")
            .answer("retried")
            .build());

        String retryResponse = mockMvc.perform(post("/api/v1/agent/tasks/" + taskId + "/retry")
                .param("tenantId", "tenant-004"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.taskId").exists())
            .andReturn()
            .getResponse()
            .getContentAsString();

        String retryTaskId = objectMapper.readTree(retryResponse).path("data").path("taskId").asText();
        waitForTaskStatus("tenant-004", retryTaskId, "SUCCESS");
    }

    @Test
    void onceScheduleTriggersAgentTaskAndCompletes() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-schedule-001")
            .requestId("request-schedule-001")
            .mode("agent_chat")
            .answer("scheduled market brief")
            .metadata(Map.of("source", "mock"))
            .build());

        String scheduleBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-schedule-001",
            "triggerType", "ONCE",
            "delaySeconds", 0,
            "maxRetries", 0,
            "payload", Map.of(
                "tenantId", "tenant-schedule-001",
                "userId", "user-schedule-001",
                "agentId", "market-agent",
                "sessionId", "session-schedule-001",
                "query", "generate today's market brief"
            )
        ));

        String createResponse = mockMvc.perform(post("/api/v1/agent/tasks/runtime/schedules")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-schedule-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content(scheduleBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.taskId").exists())
            .andExpect(jsonPath("$.data.status").value("ACTIVE"))
            .andReturn()
            .getResponse()
            .getContentAsString();

        String scheduledTaskId = objectMapper.readTree(createResponse).path("data").path("taskId").asText();
        scheduledTaskService.scanDueTasks();
        JsonNode runningSchedule = getSchedule(
            "tenant-schedule-001", "user-schedule-001", scheduledTaskId);
        String agentTaskId = runningSchedule.path("data").path("lastTaskId").asText();
        waitForTaskStatus("tenant-schedule-001", agentTaskId, "SUCCESS");
        scheduledTaskService.scanDueTasks();

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/schedules/" + scheduledTaskId)
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-schedule-001")
                .param("tenantId", "tenant-schedule-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.status").value("COMPLETED"))
            .andExpect(jsonPath("$.data.lastTaskStatus").value("SUCCESS"));
    }

    @Test
    void scheduledTaskRetriesFailedAgentRunOnce() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any()))
            .thenThrow(new IllegalStateException("temporary model failure"))
            .thenReturn(InteractionResponse.builder()
                .conversationId("session-schedule-retry-001")
                .requestId("request-schedule-retry-002")
                .mode("agent_chat")
                .answer("retry succeeded")
                .metadata(Map.of("source", "mock"))
                .build());

        String scheduleBody = objectMapper.writeValueAsString(Map.of(
            "tenantId", "tenant-schedule-retry-001",
            "triggerType", "ONCE",
            "delaySeconds", 0,
            "maxRetries", 1,
            "retryDelaySeconds", 1,
            "payload", Map.of(
                "tenantId", "tenant-schedule-retry-001",
                "userId", "user-schedule-retry-001",
                "agentId", "ops-agent",
                "sessionId", "session-schedule-retry-001",
                "query", "run server inspection"
            )
        ));

        String createResponse = mockMvc.perform(post("/api/v1/agent/tasks/runtime/schedules")
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-schedule-retry-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content(scheduleBody))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

        String scheduledTaskId = objectMapper.readTree(createResponse).path("data").path("taskId").asText();
        scheduledTaskService.scanDueTasks();
        JsonNode firstRun = getSchedule(
            "tenant-schedule-retry-001", "user-schedule-retry-001", scheduledTaskId);
        waitForTaskStatus("tenant-schedule-retry-001", firstRun.path("data").path("lastTaskId").asText(), "FAILED");
        scheduledTaskService.scanDueTasks();

        JsonNode waitingRetry = getSchedule(
            "tenant-schedule-retry-001", "user-schedule-retry-001", scheduledTaskId);
        org.assertj.core.api.Assertions.assertThat(waitingRetry.path("data").path("status").asText()).isEqualTo("ACTIVE");
        org.assertj.core.api.Assertions.assertThat(waitingRetry.path("data").path("retryCount").asInt()).isEqualTo(1);

        Thread.sleep(1100);
        scheduledTaskService.scanDueTasks();
        JsonNode retryRun = getSchedule(
            "tenant-schedule-retry-001", "user-schedule-retry-001", scheduledTaskId);
        String retryTaskId = retryRun.path("data").path("lastTaskId").asText();
        waitForTaskStatus("tenant-schedule-retry-001", retryTaskId, "SUCCESS");
        scheduledTaskService.scanDueTasks();

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/schedules/" + scheduledTaskId)
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, "user-schedule-retry-001")
                .param("tenantId", "tenant-schedule-retry-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.status").value("COMPLETED"))
            .andExpect(jsonPath("$.data.lastTaskStatus").value("SUCCESS"))
            .andExpect(jsonPath("$.data.retryCount").value(0));

        verify(orchestrationService, times(2)).chat(any());
    }

    @Test
    void listToolRuntimeAuditsWithinTenantBoundary() throws Exception {
        SysAuditLog success = new SysAuditLog();
        success.setTenantId("tenant-007");
        success.setActorId("user-007");
        success.setModuleName("tool_runtime");
        success.setActionName("success");
        success.setResourceType("tool");
        success.setResourceId("mcp_demo_web_search");
        success.setResult("success");
        success.setDetail(writeJson(Map.of(
            "toolName", "mcp_demo_web_search",
            "tenantId", "tenant-007",
            "userId", "user-007",
            "mode", "tool_direct",
            "requestId", "req-007",
            "conversationId", "conv-007",
            "serviceId", "svc-demo",
            "durationMs", 28,
            "outcome", "success"
        )));
        auditLogRepository.save(success);

        SysAuditLog denied = new SysAuditLog();
        denied.setTenantId("tenant-007");
        denied.setActorId("user-007");
        denied.setModuleName("tool_runtime");
        denied.setActionName("denied");
        denied.setResourceType("tool");
        denied.setResourceId("mcp_demo_blocked_tool");
        denied.setResult("denied");
        denied.setDetail(writeJson(Map.of(
            "toolName", "mcp_demo_blocked_tool",
            "tenantId", "tenant-007",
            "userId", "user-007",
            "mode", "tool_direct",
            "errorCode", "TOOL_TENANT_POLICY_DENIED",
            "errorMessage", "blocked by tenant policy",
            "outcome", "denied"
        )));
        auditLogRepository.save(denied);

        SysAuditLog otherTenant = new SysAuditLog();
        otherTenant.setTenantId("tenant-other");
        otherTenant.setActorId("user-other");
        otherTenant.setModuleName("tool_runtime");
        otherTenant.setActionName("failed");
        otherTenant.setResourceType("tool");
        otherTenant.setResourceId("mcp_other_tool");
        otherTenant.setResult("failed");
        otherTenant.setDetail(writeJson(Map.of("toolName", "mcp_other_tool", "outcome", "failed")));
        auditLogRepository.save(otherTenant);

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/tool-audits")
                .param("tenantId", "tenant-007")
                .param("limit", "10"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.length()").value(greaterThanOrEqualTo(2)))
            .andExpect(jsonPath("$.data[*].tenantId", hasItem("tenant-007")))
            .andExpect(jsonPath("$.data[*].toolName", hasItem("mcp_demo_web_search")))
            .andExpect(jsonPath("$.data[*].toolName", hasItem("mcp_demo_blocked_tool")));

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/tool-audits")
                .param("tenantId", "tenant-007")
                .param("outcome", "denied"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].toolName").value("mcp_demo_blocked_tool"))
            .andExpect(jsonPath("$.data[0].errorCode").value("TOOL_TENANT_POLICY_DENIED"));

        mockMvc.perform(get("/api/v1/agent/tasks/runtime/tool-governance")
                .param("tenantId", "tenant-007"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.tenantId").value("tenant-007"))
            .andExpect(jsonPath("$.data.totalTools").exists())
            .andExpect(jsonPath("$.data.tools").isArray());
    }

    @Test
    void reconcileLatestStateFromEventStoreRepairsTerminalSnapshot() {
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-reconcile-001");
        task.setTenantId("tenant-005");
        task.setUserId("user-005");
        task.setAgentId("general");
        task.setSessionId("session-005");
        task.setStatus("RUNNING");
        task.setQuestion("repair latest state");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        latestRepository.save(task);

        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setTenantId(task.getTenantId());
        request.setUserId(task.getUserId());
        request.setAgentId(task.getAgentId());
        request.setSessionId(task.getSessionId());
        request.setQuery(task.getQuestion());

        eventStore.save(AgentEvent.builder()
            .eventId("evt-question-001")
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("QUESTION")
            .status("PENDING")
            .sequence(1L)
            .payload(writeJson(new AgentTaskPayload(request)))
            .createTime(System.currentTimeMillis())
            .build());
        eventStore.save(AgentEvent.builder()
            .eventId("evt-answer-001")
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("ANSWER")
            .status("SUCCESS")
            .sequence(2L)
            .payload(writeJson(InteractionResponse.builder().answer("recovered answer").mode("agent_chat").build()))
            .createTime(System.currentTimeMillis() + 1L)
            .build());
        eventStore.save(AgentEvent.builder()
            .eventId("evt-complete-001")
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("COMPLETE")
            .status("SUCCESS")
            .sequence(3L)
            .payload(writeJson(Map.of("message", "Agent task completed")))
            .createTime(System.currentTimeMillis() + 2L)
            .build());

        int repaired = agentTaskService.reconcileLatestStateFromEvents();
        AgentTaskLatestEntity refreshed = latestRepository.findById(task.getTaskId()).orElseThrow();

        assertEquals(1, repaired);
        assertEquals("SUCCESS", refreshed.getStatus());
        org.assertj.core.api.Assertions.assertThat(refreshed.getAnswerSummary()).contains("recovered answer");
    }

    @Test
    void recoverActiveTaskReusesPersistedQuestionEvent() throws Exception {
        reset(orchestrationService);
        when(orchestrationService.chat(any())).thenReturn(InteractionResponse.builder()
            .conversationId("session-006")
            .requestId("request-006")
            .mode("agent_chat")
            .answer("recovered by replay")
            .build());

        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-recover-001");
        task.setTenantId("tenant-006");
        task.setUserId("user-006");
        task.setAgentId("general");
        task.setSessionId("session-006");
        task.setStatus("WAIT_MODEL");
        task.setQuestion("resume me");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        latestRepository.save(task);

        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setTenantId(task.getTenantId());
        request.setUserId(task.getUserId());
        request.setAgentId(task.getAgentId());
        request.setSessionId(task.getSessionId());
        request.setQuery(task.getQuestion());

        eventStore.save(AgentEvent.builder()
            .eventId("evt-question-recover")
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("QUESTION")
            .status("PENDING")
            .sequence(1L)
            .payload(writeJson(new AgentTaskPayload(request)))
            .createTime(System.currentTimeMillis())
            .build());

        int recovered = agentTaskService.recoverActiveTasks();
        assertEquals(1, recovered);
        waitForTaskStatus("tenant-006", task.getTaskId(), "SUCCESS");

        List<AgentEvent> events = eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 50);
        AgentEvent runningEvent = events.stream()
            .filter(event -> "STATUS".equalsIgnoreCase(event.getType()))
            .filter(event -> "RUNNING".equalsIgnoreCase(event.getStatus()))
            .findFirst()
            .orElseThrow();

        assertEquals("evt-question-recover", runningEvent.getParentEventId());
    }

    private JsonNode waitForTaskStatus(String tenantId, String taskId, String expectedStatus) throws Exception {
        JsonNode lastResponse = null;
        for (int attempt = 0; attempt < 60; attempt++) {
            String response = mockMvc.perform(get("/api/v1/agent/tasks/" + taskId)
                    .param("tenantId", tenantId))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
            lastResponse = objectMapper.readTree(response);
            if (expectedStatus.equals(lastResponse.path("data").path("status").asText())) {
                return lastResponse;
            }
            Thread.sleep(100);
        }
        return lastResponse;
    }

    private void waitForExperienceCount(String tenantId, int expectedCount) throws Exception {
        JsonNode lastResponse = null;
        for (int attempt = 0; attempt < 60; attempt++) {
            String response = mockMvc.perform(get("/api/v1/agent/tasks/runtime/experiences")
                    .param("tenantId", tenantId)
                    .param("limit", "5"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
            lastResponse = objectMapper.readTree(response);
            if (lastResponse.path("data").path("totalExperiences").asInt() >= expectedCount) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for Agent experience attribution: " + lastResponse);
    }

    private JsonNode getSchedule(String tenantId, String userId, String scheduledTaskId) throws Exception {
        String response = mockMvc.perform(get("/api/v1/agent/tasks/runtime/schedules/" + scheduledTaskId)
                .requestAttr(ApiAuthenticationFilter.CURRENT_USER_ID, userId)
                .param("tenantId", tenantId))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
        return objectMapper.readTree(response);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
