package com.chatchat.chat.task.core;

import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import com.chatchat.agents.runtime.stage.StageQueryResult;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.ConversationContextProperties;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.event.AgentEventStore;
import com.chatchat.chat.task.event.DatabaseAgentEventStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@ContextConfiguration(classes = AgentStageReviewServiceTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AgentStageReviewServiceTest {
    @Autowired private AgentStageReviewService reviews;
    @Autowired private AgentTaskLatestRepository tasks;
    @Autowired private AgentEventStore events;

    @Test
    void earlyStageMilestonesReplayOnceAndDoNotPauseTheWorker() {
        var job = task();
        var session = reviews.session(job, "claim");
        session.publish(Stage.PLAN, "interpretation", "所需资料");
        session.publish(Stage.PLAN, "interpretation", "重复投递".repeat(500));
        session.publish(Stage.PLAN, "catalog", "已选定授权能力");
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
        assertThatThrownBy(() -> session.checkpoint(Stage.PLAN, String.class,
            () -> "data", body -> "计划已通过校验")).isInstanceOf(AgentStageReview.Pending.class);
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).extracting(AgentEvent::getType)
            .containsExactly("STAGE_OUTPUT", "STAGE_OUTPUT", "STAGE_OUTPUT", "STAGE_REVIEW");
        assertThat(journal).noneMatch(event -> event.getPayload().contains("重复投递"));
    }

    @Test
    void smartCollaborationPublishesAndRestoresWithoutWaiting() throws Exception {
        var job = task();
        var mode = AgentStageReview.CollaborationMode.SMART;
        var session = reviews.session(job, "claim", mode);
        var interaction = new ObjectMapper().readTree("""
            {"schemaVersion":"1.0","type":"INFORMATION","title":"Analysis directions"}
            """);
        session.publishInteraction(Stage.PLAN, "interpretation-interaction", interaction);
        session.publishInteraction(Stage.PLAN, "interpretation-interaction", interaction);
        assertThat(session.checkpoint(Stage.PLAN, String.class, () -> "plan", text -> text)).isEqualTo("plan");
        assertThat(reviews.session(job, "claim", mode)
            .checkpoint(Stage.PLAN, String.class, () -> "discarded", text -> text)).isEqualTo("plan");
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).extracting(AgentEvent::getType).containsExactly("STAGE_OUTPUT", "STAGE_OUTPUT");
        assertThat(new ObjectMapper().readTree(journal.get(0).getPayload()).path("interaction")).isEqualTo(interaction);
    }

    @Test
    void blocksForRequiredInputAndResumesSameAttemptFromPersistedPlan() throws Exception {
        var job = task();
        var mode = AgentStageReview.CollaborationMode.SMART;
        var session = reviews.session(job, "claim", mode);
        var mapper = new ObjectMapper();
        var card = mapper.readTree("""
            {"schemaVersion":"1.0","type":"TEXT_INPUT","title":"Which time range?"}
            """);
        var planning = new AgentStageReview.PlanningInput("frozen-plan", "native", "sha", null);
        assertThatThrownBy(() -> session.requestPlanningInput(card, planning)).isInstanceOf(AgentStageReview.Pending.class);
        assertThatThrownBy(session::planningInput).isInstanceOf(AgentStageReview.Pending.class);
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo(AgentStageReview.WAITING);
        var opened = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10).get(0);
        String id = mapper.readTree(opened.getPayload()).path("interaction").path("interactionId").asText();
        String requestId = "0123456789abcdef0123456789abcdef";
        assertThatThrownBy(() -> reviews.answerPlanningInput("tenant", "other", job.getTaskId(), job.getAttemptId(),
            id, 1, requestId, "This month")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reviews.answerPlanningInput("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            id, 2, requestId, "This month")).isInstanceOf(IllegalArgumentException.class);
        var resumed = reviews.answerPlanningInput("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            id, 1, requestId, "This month");
        assertThat(resumed.attemptId()).isEqualTo(job.getAttemptId());
        assertThat(resumed.status()).isEqualTo("PENDING");
        assertThat(reviews.answerPlanningInput("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            id, 1, requestId, "This month").attemptId()).isEqualTo(job.getAttemptId());
        assertThatThrownBy(() -> reviews.answerPlanningInput("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            id, 1, requestId, "Another value")).isInstanceOf(IllegalArgumentException.class);
        var restored = reviews.session(job, "claim", mode);
        assertThat(restored.planningInput()).isEqualTo(new AgentStageReview.PlanningInput("frozen-plan", "native", "sha", "This month"));
        restored.applyPlanningInput();
        restored.applyPlanningInput();
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).hasSize(3);
        assertThat(journal.get(2).getPayload()).contains("APPLIED");
    }

    @Test
    void automaticDeliveryDoesNotRepeatTheAnalysisPreview() throws Exception {
        var job = task();
        var session = reviews.session(job, "claim", AgentStageReview.CollaborationMode.AUTOMATIC);
        var result = InteractionResponse.builder().answer("已核对三条记录。").build();
        session.checkpoint(Stage.ANALYZE, InteractionResponse.class, () -> result, InteractionResponse::getAnswer);
        assertThat(session.checkpoint(Stage.DELIVER, String.class, result::getAnswer, text -> text))
            .isEqualTo(result.getAnswer());
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).hasSize(1);
        var output = new ObjectMapper().readTree(journal.get(0).getPayload());
        assertThat(output.path("section").asText()).isEqualTo("answer-preview");
        assertThat(output.path("text").asText()).isEqualTo(result.getAnswer());
    }

    @Test
    void streamsTheDeliveryBodyBeforeItsReviewEvent() throws Exception {
        var job = task();
        String answer = "结果内容\n".repeat(400);
        assertThatThrownBy(() -> reviews.session(job, "claim").checkpoint(
            Stage.DELIVER, String.class, () -> answer, text -> text))
            .isInstanceOf(AgentStageReview.Pending.class);
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 30);
        var json = new ObjectMapper();
        var reconstructed = new StringBuilder();
        for (var event : journal.subList(0, journal.size() - 1)) {
            assertThat(event.getType()).isEqualTo("STAGE_OUTPUT");
            reconstructed.append(json.readTree(event.getPayload()).path("text").asText());
        }
        assertThat(reconstructed.toString()).isEqualTo(answer);
        assertThat(journal.get(journal.size() - 1).getType()).isEqualTo("STAGE_REVIEW");
    }

    @Test
    void streamsCompleteMilestonesAndAnalysisAcrossManyFragmentsBeforeReview() throws Exception {
        var job = task();
        var session = reviews.session(job, "claim");
        String milestone = "字".repeat(599) + "📊" + "数据来源".repeat(1100);
        String reference = "runtime-evidence:knowledge:" + "a".repeat(64);
        String analysis = "字".repeat(290) + reference + "\n分析结论\n".repeat(1000) + "最后一条结论";
        session.publish(Stage.ANALYZE, "analysis-input", milestone);
        assertThatThrownBy(() -> session.checkpoint(Stage.ANALYZE, String.class,
            () -> analysis, text -> text)).isInstanceOf(AgentStageReview.Pending.class);
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 100);
        var json = new ObjectMapper();
        var input = new StringBuilder();
        var body = new StringBuilder();
        for (var fragment : journal.subList(0, journal.size() - 1)) {
            assertThat(fragment.getType()).isEqualTo("STAGE_OUTPUT");
            var payload = json.readTree(fragment.getPayload());
            (payload.has("section") ? input : body).append(payload.path("text").asText());
        }
        assertThat(input.toString()).isEqualTo(milestone);
        assertThat(body.toString()).isEqualTo(analysis);
        assertThat(journal).anyMatch(event -> event.getPayload().contains(reference));
        assertThat(journal.get(journal.size() - 1).getType()).isEqualTo("STAGE_REVIEW");
    }

    @Test
    void publishesFragmentsAndRestoresCheckpointAfterAnIdempotentApproval() {
        var job = task();
        var counter = new AtomicInteger();
        var session = reviews.session(job, "claim");
        assertThatThrownBy(() -> session.checkpoint(Stage.PLAN, String.class,
            () -> "private-result-" + counter.incrementAndGet(), result -> "阶段成果".repeat(150)))
            .isInstanceOf(AgentStageReview.Pending.class);
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo("WAIT_STAGE_REVIEW");
        var journal = events.listByTask(job.getTenantId(), job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).extracting(AgentEvent::getType).containsExactly("STAGE_OUTPUT", "STAGE_OUTPUT", "STAGE_REVIEW");
        assertThat(journal).noneMatch(event -> event.getPayload().contains("private-result"));

        assertThatThrownBy(() -> reviews.decide("tenant", "other-user", job.getTaskId(),
            job.getAttemptId(), Stage.PLAN, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reviews.decide("tenant", "owner", job.getTaskId(),
            "stale-attempt", Stage.PLAN, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(reviews.decide("tenant", "owner", job.getTaskId(),
            job.getAttemptId(), Stage.PLAN, true).status()).isEqualTo("PENDING");
        reviews.decide("tenant", "owner", job.getTaskId(), job.getAttemptId(), Stage.PLAN, true);

        var reloaded = reviews.session(job, "new-worker");
        assertThat(reloaded.checkpoint(Stage.PLAN, String.class,
            () -> "unexpected-" + counter.incrementAndGet(), String::toString)).isEqualTo("private-result-1");
        assertThat(counter).hasValue(1);
        assertThat(events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 20))
            .filteredOn(event -> "APPROVED".equals(event.getStatus())).hasSize(1);
    }

    @Test
    void stopsTheSameAttemptWithoutSchedulingAnotherStage() {
        var job = task();
        assertThatThrownBy(() -> reviews.session(job, "claim").checkpoint(
            Stage.EXPLORE, String.class, () -> "data", value -> "来源已返回"))
            .isInstanceOf(AgentStageReview.Pending.class);
        assertThat(reviews.decide("tenant", "owner", job.getTaskId(),
            job.getAttemptId(), Stage.EXPLORE, false).status()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> reviews.decide("tenant", "owner", job.getTaskId(),
            job.getAttemptId(), Stage.EXPLORE, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 20).get(3).getStatus())
            .isEqualTo("CANCELLED");
    }

    @Test
    void persistsTypedQueryRowsBeforeALaterQueryFails() throws Exception {
        var job = task();
        var session = reviews.session(job, "claim");
        var result = new StageQueryResult("检查结果", List.of("状态"), List.of(List.of("等待")),
            List.of(), 1, false);
        session.publishQueryResult("query-1", result);
        session.publishQueryResult("query-1", result);
        session.publish(Stage.EXPLORE, "query-2-failed", "后续查询未返回可用结果。");

        var journal = events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).hasSize(2);
        var preview = new ObjectMapper().readTree(journal.get(0).getPayload()).path("queryResult");
        assertThat(preview.path("rows").get(0).get(0).asText()).isEqualTo("等待");
        assertThat(journal.get(1).getPayload()).contains("后续查询未返回可用结果。");
    }

    @Test
    void persistsAnalysisEvidenceUnderItsOwnStageAndDeduplicatesOnReplay() throws Exception {
        var job = task();
        var session = reviews.session(job, "claim");
        var result = new StageQueryResult("分析所用文档证据", List.of(), List.of(),
            List.of(new StageQueryResult.Source("Setup manual", "Verified passage", null, "manual")), 1, false);

        session.publishQueryResult("documents", result);
        session.publishQueryResult(Stage.ANALYZE, "documents", result);
        session.publishQueryResult(Stage.ANALYZE, "documents", result);

        var journal = events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 10);
        assertThat(journal).hasSize(2);
        var json = new ObjectMapper();
        assertThat(json.readTree(journal.get(0).getPayload()).path("stage").asText()).isEqualTo("EXPLORE");
        var analysis = json.readTree(journal.get(1).getPayload());
        assertThat(analysis.path("stage").asText()).isEqualTo("ANALYZE");
        assertThat(analysis.at("/queryResult/sources/0/excerpt").asText()).isEqualTo("Verified passage");
    }

    @Test
    void persistsRevisedQuestionAndQueuesOneNewAttemptWithoutReusingEarlierStages() throws Exception {
        var job = task();
        var json = new ObjectMapper();
        var request = new AgentTaskSubmitRequest();
        request.setQuery("原需求");
        request.setRequestSource("interactive_chat");
        request.setTenantId("tenant");
        request.setUserId("owner");
        request.setAgentId("agent");
        request.setSessionId(job.getSessionId());
        var original = tasks.findById(job.getTaskId()).orElseThrow();
        original.setQuestion(request.getQuery());
        original.setRequestPayloadJson(json.writeValueAsString(new AgentTaskPayload(request)));
        tasks.saveAndFlush(original);
        events.append(job.toBuilder().eventId(UUID.randomUUID().toString()).eventScope("TASK")
            .type("QUESTION").status("PENDING").payload(original.getRequestPayloadJson()).build());
        assertThatThrownBy(() -> reviews.session(job, "claim").checkpoint(
            Stage.PLAN, String.class, () -> "旧计划", value -> value)).isInstanceOf(AgentStageReview.Pending.class);

        assertThatThrownBy(() -> reviews.revise("tenant", "other", job.getTaskId(), job.getAttemptId(),
            Stage.PLAN, "新版需求")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reviews.revise("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            Stage.PLAN, "新版需求".repeat(17_000))).isInstanceOf(IllegalArgumentException.class);
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo("WAIT_STAGE_REVIEW");

        var revised = reviews.revise("tenant", "owner", job.getTaskId(), job.getAttemptId(), Stage.PLAN, "新版需求\n补充限制");
        assertThat(revised.taskId()).isEqualTo(job.getTaskId());
        assertThat(revised.parentAttemptId()).isEqualTo(job.getAttemptId());
        assertThat(revised.attemptId()).isNotEqualTo(job.getAttemptId());
        assertThat(revised.status()).isEqualTo("PENDING");
        assertThat(revised.question()).isEqualTo("新版需求\n补充限制");
        assertThat(reviews.revise("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            Stage.PLAN, revised.question()).attemptId()).isEqualTo(revised.attemptId());
        assertThatThrownBy(() -> reviews.decide("tenant", "owner", job.getTaskId(), job.getAttemptId(),
            Stage.PLAN, true)).isInstanceOf(IllegalArgumentException.class);

        var saved = tasks.findById(job.getTaskId()).orElseThrow();
        assertThat(json.readValue(saved.getRequestPayloadJson(), AgentTaskPayload.class).getRequest().getQuery())
            .isEqualTo(revised.question());
        var journal = events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 20);
        assertThat(journal).filteredOn(event -> "QUESTION".equals(event.getType())).hasSize(2);
        assertThat(events.findQuestionForAttempt("tenant", job.getSessionId(), job.getTaskId(), revised.attemptId()))
            .hasValueSatisfying(question -> assertThat(question.getPayload()).contains("新版需求"));
        events.append(job.toBuilder().eventId(UUID.randomUUID().toString()).eventScope("TASK")
            .type("STATUS").status("CANCELLED").payload("{}").build());
        assertThat(tasks.findById(job.getTaskId()).orElseThrow().getStatus()).isEqualTo("PENDING");

        var current = job.toBuilder().attemptId(revised.attemptId()).runId(revised.attemptId()).build();
        assertThatThrownBy(() -> reviews.session(current, "claim").checkpoint(Stage.UNDERSTAND,
            String.class, revised::question, value -> value)).isInstanceOf(AgentStageReview.Pending.class);
        assertThat(events.listByTask("tenant", job.getSessionId(), job.getTaskId(), 20))
            .anyMatch(event -> revised.attemptId().equals(event.getAttemptId())
                && "STAGE_OUTPUT".equals(event.getType()) && event.getPayload().contains("新版需求"));
    }

    private AgentEvent task() {
        String id = UUID.randomUUID().toString();
        String attempt = "att-" + id;
        var row = new AgentTaskLatestEntity();
        row.setTaskId(id);
        row.setExecutionAttemptId(attempt);
        row.setExecutionId(id);
        row.setTenantId("tenant");
        row.setUserId("owner");
        row.setSessionId(id);
        row.setStatus("RUNNING");
        row.setClaimToken("claim");
        row.setLeaseExpiresAt(Instant.now().plusSeconds(60));
        row.setAttemptCount(1);
        tasks.saveAndFlush(row);
        return AgentEvent.builder().taskId(id).executionId(id).runId(attempt).attemptId(attempt)
            .tenantId("tenant").userId("owner").sessionId(id).build();
    }

    @SpringBootConfiguration
    @EnableJpaRepositories(basePackageClasses = {AgentTaskLatestRepository.class, DatabaseAgentEventStore.class})
    @EntityScan(basePackageClasses = {AgentTaskLatestEntity.class, DatabaseAgentEventStore.class})
    @Import({AgentStageReviewService.class, DatabaseAgentEventStore.class, ConversationContextProperties.class})
    static class Config {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
