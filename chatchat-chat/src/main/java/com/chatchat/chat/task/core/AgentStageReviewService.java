package com.chatchat.chat.task.core;

import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
import com.chatchat.agents.runtime.stage.AgentStageReview.CollaborationMode;
import com.chatchat.agents.runtime.stage.AgentStageReview.PlanningInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.chatchat.agents.runtime.stage.StageQueryResult;
import com.chatchat.agents.orchestration.model.ModelBillingRoleBinding;
import com.chatchat.chat.interaction.service.ConversationContextProperties;
import com.chatchat.chat.interaction.service.InteractionRequestGuard;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.chat.task.event.AgentEventStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
public class AgentStageReviewService {
    private static final String PENDING = "PENDING";
    private static final String APPROVED = "APPROVED";
    private static final String STOPPED = "STOPPED";
    private static final String REVISED = "REVISED";
    private static final String INPUT_SECTION = "interpretation-interaction";
    private static final int INPUT_REVISION = 1;
    private static final int INPUT_LIMIT = 2000;
    private record InputCheckpoint(JsonNode card, PlanningInput planning, String requestId) {}
    private static final String KNOWLEDGE_REFERENCE_PREFIX = "runtime-evidence:knowledge:";
    private static final int KNOWLEDGE_REFERENCE_LENGTH = KNOWLEDGE_REFERENCE_PREFIX.length() + 64;

    private final AgentTaskLatestRepository tasks;
    private final AgentStageCheckpointRepository checkpoints;
    private final AgentEventStore events;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final ConversationContextProperties contextLimits;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ModelBillingRoleBinding modelBillingRole;

    public AgentStageReviewService(AgentTaskLatestRepository tasks, AgentStageCheckpointRepository checkpoints,
                                   AgentEventStore events, ObjectMapper json, PlatformTransactionManager tx,
                                   ConversationContextProperties contextLimits) {
        this.tasks = tasks;
        this.checkpoints = checkpoints;
        this.events = events;
        this.json = json;
        this.transaction = new TransactionTemplate(tx);
        this.contextLimits = contextLimits;
    }

    AgentStageReview.Session session(AgentEvent question, String claimToken) {
        return session(question, claimToken, CollaborationMode.STEP_BY_STEP);
    }

    AgentStageReview.Session session(AgentEvent question, String claimToken, CollaborationMode mode) {
        if (!events.supportsTransactionalStageReview()) return null;
        boolean pauseForReview = mode == null || mode == CollaborationMode.STEP_BY_STEP;
        return new AgentStageReview.Session() {
            @Override
            public boolean supportsPlanningInput() {
                return true;
            }

            @Override
            public PlanningInput planningInput() {
                var checkpoint = checkpoints.findById(inputId(question.getTaskId(), question.getAttemptId())).orElse(null);
                if (checkpoint == null) return null;
                if (PENDING.equals(checkpoint.getStatus())) throw new AgentStageReview.Pending();
                return read(checkpoint.getResultJson(), InputCheckpoint.class).planning();
            }

            @Override
            public void requestPlanningInput(JsonNode card, PlanningInput planning) {
                transaction.executeWithoutResult(status -> {
                    var task = lockedTask(question.getTaskId());
                    if (!ownsActiveAttempt(task)) throw new java.util.concurrent.CancellationException("Planning claim was lost");
                    String id = inputId(question.getTaskId(), question.getAttemptId());
                    if (checkpoints.existsById(id)) return;
                    var checkpoint = new AgentStageCheckpointEntity();
                    checkpoint.setId(id);
                    checkpoint.setStatus(PENDING);
                    checkpoint.setResultType(InputCheckpoint.class.getName());
                    checkpoint.setResultJson(write(new InputCheckpoint(card, planning, null)));
                    checkpoints.save(checkpoint);
                    waitForReview(task);
                    events.appendStageReview(List.of(inputEvent(question, id, card, "OPEN")));
                });
                throw new AgentStageReview.Pending();
            }

            @Override
            public void applyPlanningInput() {
                transaction.executeWithoutResult(status -> {
                    if (!ownsActiveAttempt(lockedTask(question.getTaskId()))) {
                        throw new java.util.concurrent.CancellationException("Planning claim was lost");
                    }
                    String id = inputId(question.getTaskId(), question.getAttemptId());
                    var checkpoint = checkpoints.findById(id).orElseThrow();
                    if (!APPROVED.equals(checkpoint.getStatus())) return;
                    checkpoint.setStatus("APPLIED");
                    checkpoints.save(checkpoint);
                    events.appendStageMilestone(List.of(inputEvent(question, id,
                        read(checkpoint.getResultJson(), InputCheckpoint.class).card(), "APPLIED")));
                });
            }

            @Override
            public void publish(Stage stage, String milestone, String text) {
                publishMilestone(stage, outputEvents(question, stage, milestone, text));
            }

            @Override
            public void publishInteraction(Stage stage, String milestone, com.fasterxml.jackson.databind.JsonNode content) {
                if (mode == CollaborationMode.AUTOMATIC) return;
                var output = event(question, "STAGE_OUTPUT", "RUNNING", stage.name() + "-" + milestone,
                    Map.of("stage", stage.name(), "section", milestone, "interaction", content));
                publishMilestone(stage, List.of(output));
            }

            @Override
            public void publishQueryResult(String milestone, StageQueryResult result) {
                transaction.executeWithoutResult(status -> {
                    if (!ownsActiveAttempt(lockedTask(question.getTaskId()))) return;
                    var exploration = checkpoints.findById(key(question.getTaskId(), question.getAttemptId(), Stage.EXPLORE));
                    if (exploration.isPresent() && !APPROVED.equals(exploration.get().getStatus())) return;
                    var stage = exploration.isPresent() ? Stage.ANALYZE : Stage.EXPLORE;
                    if (checkpoints.existsById(key(question.getTaskId(), question.getAttemptId(), stage))) return;
                    var event = queryEvent(stage, "query-result-" + milestone, milestone, result);
                    events.appendStageMilestone(List.of(event));
                });
            }

            @Override
            public void publishQueryResult(Stage stage, String milestone, StageQueryResult result) {
                publishMilestone(stage, List.of(queryEvent(stage, stage.name() + "-query-result-" + milestone,
                    milestone, result)));
            }

            private AgentEvent queryEvent(Stage stage, String key, String milestone, StageQueryResult result) {
                return event(question, "STAGE_OUTPUT", "RUNNING", key,
                    Map.of("stage", stage.name(), "section", milestone, "queryResult", result));
            }

            private void publishMilestone(Stage stage, List<AgentEvent> fragments) {
                transaction.executeWithoutResult(status -> {
                    var task = lockedTask(question.getTaskId());
                    if (!ownsActiveAttempt(task)
                        || checkpoints.existsById(key(question.getTaskId(), question.getAttemptId(), stage))) return;
                    events.appendStageMilestone(fragments);
                });
            }

            private boolean ownsActiveAttempt(AgentTaskLatestEntity task) {
                return Objects.equals(claimToken, task.getClaimToken())
                    && Objects.equals(question.getAttemptId(), task.getExecutionAttemptId())
                    && !AgentExecutionState.fromWire(task.getStatus()).terminal();
            }

            @Override
            public <T> T checkpoint(Stage stage, Class<T> type, Supplier<T> work, Function<T, String> presentation) {
                if (stage == Stage.DELIVER && !pauseForReview) return work.get();
                String section = stage == Stage.ANALYZE
                    && com.chatchat.chat.interaction.model.InteractionResponse.class.equals(type) ? "answer-preview" : "";
                String id = key(question.getTaskId(), question.getAttemptId(), stage);
                var existing = checkpoints.findById(id).orElse(null);
                if (existing != null && APPROVED.equals(existing.getStatus())) {
                    if (!type.getName().equals(existing.getResultType())) return work.get();
                    return read(existing.getResultJson(), type);
                }
                if (existing == null) {
                    T result = work.get();
                    String output = presentation.apply(result);
                    if (output == null || output.isBlank()) return result;
                    transaction.executeWithoutResult(status -> {
                        var task = lockedTask(question.getTaskId());
                        if (!ownsActiveAttempt(task)) {
                            throw new java.util.concurrent.CancellationException("Stage review claim was lost");
                        }
                        var saved = new AgentStageCheckpointEntity();
                        saved.setId(id);
                        saved.setStatus(pauseForReview ? PENDING : APPROVED);
                        saved.setResultType(type.getName());
                        saved.setPresentation(bound(output, 1200));
                        saved.setResultJson(write(result));
                        checkpoints.save(saved);
                        if (!pauseForReview) {
                            events.appendStageMilestone(outputEvents(question, stage, section, output));
                            return;
                        }
                        waitForReview(task);
                        var pending = new ArrayList<>(outputEvents(question, stage, section, output));
                        pending.add(stageEvent(question, stage, PENDING));
                        events.appendStageReview(pending);
                    });
                    if (!pauseForReview) return result;
                }
                throw new AgentStageReview.Pending();
            }
        };
    }

    public AgentTaskResponse answerPlanningInput(String tenantId, String userId, String taskId, String attemptId,
            String interactionId, int revision, String requestId, String answer) {
        if (attemptId == null || !inputId(taskId, attemptId).equals(interactionId) || revision != INPUT_REVISION
                || requestId == null || !requestId.matches("[a-f0-9]{32}")
                || answer == null || answer.isBlank() || answer.length() > INPUT_LIMIT) {
            throw new IllegalArgumentException("Invalid planning interaction response");
        }
        String value = answer.strip();
        return transaction.execute(status -> {
            var task = lockedTask(taskId);
            if (userId == null || !userId.equals(task.getUserId()) || !tenantId.equals(task.getTenantId())
                    || !attemptId.equals(task.getExecutionAttemptId())) {
                throw new IllegalArgumentException("Planning interaction is unavailable for this task");
            }
            var checkpoint = checkpoints.findById(interactionId)
                .orElseThrow(() -> new IllegalArgumentException("Planning interaction is unavailable for this task"));
            var stored = read(checkpoint.getResultJson(), InputCheckpoint.class);
            if (requestId.equals(stored.requestId()) && value.equals(stored.planning().answer())) {
                return AgentTaskResponse.from(task);
            }
            if (!PENDING.equals(checkpoint.getStatus()) || !AgentStageReview.WAITING.equals(task.getStatus())) {
                throw new IllegalArgumentException("Planning interaction is no longer accepting responses");
            }
            var planning = stored.planning();
            checkpoint.setResultJson(write(new InputCheckpoint(stored.card(),
                new PlanningInput(planning.planJson(), planning.taskId(), planning.sha256(), value), requestId)));
            checkpoint.setStatus(APPROVED);
            checkpoints.save(checkpoint);
            task.setStatus("PENDING");
            task.setCanonicalState(AgentExecutionState.SUBMITTED.name());
            Instant now = Instant.now();
            task.setAvailableAt(now);
            task.setUpdateTime(now);
            task.setAttemptCount(Math.max(0, Objects.requireNonNullElse(task.getAttemptCount(), 0) - 1));
            tasks.save(task);
            events.appendStageReview(List.of(inputEvent(taskEnvelope(task, attemptId), interactionId, stored.card(), "RESPONDED")));
            return AgentTaskResponse.from(task);
        });
    }

    private void waitForReview(AgentTaskLatestEntity task) {
        task.setStatus(AgentStageReview.WAITING);
        task.setCanonicalState(AgentExecutionState.WAITING_APPROVAL.name());
        task.setUpdateTime(Instant.now());
        tasks.save(task);
    }

    private String inputId(String taskId, String attemptId) {
        return UUID.nameUUIDFromBytes((taskId + ":" + attemptId + ":planning-input").getBytes(StandardCharsets.UTF_8)).toString();
    }

    private AgentEvent inputEvent(AgentEvent question, String id, JsonNode card, String state) {
        var interaction = json.createObjectNode();
        interaction.setAll((com.fasterxml.jackson.databind.node.ObjectNode) card);
        interaction.put("interactionId", id);
        interaction.put("revision", INPUT_REVISION);
        interaction.put("state", state);
        return event(question, "STAGE_OUTPUT", "RUNNING", id + "-" + state,
            Map.of("stage", Stage.PLAN.name(), "section", INPUT_SECTION, "interaction", interaction));
    }

    public AgentTaskResponse decide(String tenantId, String userId, String taskId, String attemptId,
                                    Stage stage, boolean proceed) {
        return transaction.execute(status -> {
            var task = lockedTask(taskId);
            if (userId == null || !userId.equals(task.getUserId()) || !tenantId.equals(task.getTenantId())
                || !Objects.equals(attemptId, task.getExecutionAttemptId())) {
                throw new IllegalArgumentException("Stage review is unavailable for this task");
            }
            var checkpoint = checkpoints.findById(key(taskId, attemptId, stage))
                .orElseThrow(() -> new IllegalArgumentException("No completed stage to review"));
            String decision = proceed ? APPROVED : STOPPED;
            if (decision.equals(checkpoint.getStatus())) return AgentTaskResponse.from(task);
            if (!PENDING.equals(checkpoint.getStatus()) || !AgentStageReview.WAITING.equals(task.getStatus())) {
                throw new IllegalArgumentException("This stage is no longer waiting for review");
            }
            checkpoint.setStatus(decision);
            checkpoints.save(checkpoint);
            Instant now = Instant.now();
            task.setStatus(proceed ? "PENDING" : "CANCELLED");
            task.setCanonicalState(proceed ? AgentExecutionState.SUBMITTED.name() : AgentExecutionState.CANCELLED.name());
            task.setAvailableAt(now);
            task.setUpdateTime(now);
            if (proceed) task.setAttemptCount(Math.max(0, Objects.requireNonNullElse(task.getAttemptCount(), 0) - 1));
            AgentEvent envelope = taskEnvelope(task, attemptId);
            var messages = new ArrayList<>(List.of(stageEvent(envelope, stage, decision)));
            if (!proceed) {
                messages.add(event(envelope, "STATUS", "CANCELLED", stage.name() + "-cancelled",
                    Map.of("message", "用户结束了分阶段执行。")));
            }
            tasks.save(task);
            events.appendStageReview(messages);
            return AgentTaskResponse.from(task);
        });
    }

    public AgentTaskResponse revise(String tenantId, String userId, String taskId, String attemptId,
                                    Stage stage, String correctedQuestion) {
        if (correctedQuestion == null || correctedQuestion.isBlank()) {
            throw new IllegalArgumentException("请填写更正后的需求。");
        }
        String query = correctedQuestion.strip();
        return transaction.execute(status -> {
            var task = lockedTask(taskId);
            if (userId == null || !userId.equals(task.getUserId()) || !tenantId.equals(task.getTenantId())) {
                throw new IllegalArgumentException("Stage review is unavailable for this task");
            }
            var checkpoint = checkpoints.findById(key(taskId, attemptId, stage))
                .orElseThrow(() -> new IllegalArgumentException("No completed stage to review"));
            if (REVISED.equals(checkpoint.getStatus()) && Objects.equals(attemptId, task.getParentAttemptId())
                    && query.equals(task.getQuestion())) return AgentTaskResponse.from(task);
            if (!Objects.equals(attemptId, task.getExecutionAttemptId()) || !PENDING.equals(checkpoint.getStatus())
                    || !AgentStageReview.WAITING.equals(task.getStatus())) {
                throw new IllegalArgumentException("This stage is no longer waiting for review");
            }
            if (query.equals(task.getQuestion())) throw new IllegalArgumentException("请输入修改后的需求。");
            if (task.getRequestPayloadJson() == null || task.getRequestPayloadJson().isBlank()) {
                throw new IllegalStateException("无法读取原任务需求。");
            }
            var payload = read(task.getRequestPayloadJson(), AgentTaskPayload.class);
            payload.getRequest().setQuery(query);
            InteractionRequestGuard.validate(payload.toInteractionRequest(), contextLimits);
            var next = AgentExecutionIdentity.from(task).retry();
            if (modelBillingRole != null) {
                modelBillingRole.freezeBillingRole(new KernelDataScope(tenantId, userId, null,
                    task.getSessionId(), next.attemptId(), null, Map.of()));
            }
            var predecessor = taskEnvelope(task, attemptId);
            checkpoint.setStatus(REVISED);
            checkpoints.save(checkpoint);
            task.setExecutionAttemptId(next.attemptId());
            task.setExecutionAttemptNumber(next.attemptNumber());
            task.setParentAttemptId(attemptId);
            task.setQuestion(query);
            task.setRequestPayloadJson(write(payload));
            task.setAnswerSummary(null);
            task.setFinalNotificationJson(null);
            task.setErrorMessage(null);
            task.setStatus("PENDING");
            task.setCanonicalState(AgentExecutionState.SUBMITTED.name());
            task.setAvailableAt(Instant.now());
            task.setAttemptCount(0);
            // An in-flight review worker releases its claim before the next attempt can start.
            tasks.save(task);
            events.appendStageReview(List.of(
                event(predecessor, "STAGE_REVIEW", REVISED, stage.name() + "-revised",
                    Map.of("stage", stage.name(), "state", REVISED, "nextAttemptId", next.attemptId())),
                event(taskEnvelope(task, next.attemptId()), "QUESTION", "PENDING", "revised-question",
                    Map.of("request", payload.getRequest()))));
            return AgentTaskResponse.from(task);
        });
    }

    private AgentEvent taskEnvelope(AgentTaskLatestEntity task, String attemptId) {
        return AgentEvent.builder().taskId(task.getTaskId()).runId(attemptId).attemptId(attemptId)
            .executionId(task.getExecutionId()).tenantId(task.getTenantId()).userId(task.getUserId())
            .agentId(task.getAgentId()).sessionId(task.getSessionId()).build();
    }

    private AgentEvent stageEvent(AgentEvent task, Stage stage, String status) {
        return event(task, "STAGE_REVIEW", status, stage.name() + "-" + status,
            Map.of("stage", stage.name(), "state", status));
    }

    private List<AgentEvent> outputEvents(AgentEvent task, Stage stage, String section, String text) {
        List<AgentEvent> fragments = new ArrayList<>();
        String suffix = section.isEmpty() ? "-output" : "-milestone-" + section;
        int size = section.isEmpty() && stage != Stage.DELIVER ? 300 : 600;
        for (int start = 0, index = 0; start < text.length(); index++) {
            int end = Math.min(start + size, text.length());
            int referenceStart = text.lastIndexOf(KNOWLEDGE_REFERENCE_PREFIX, end - 1);
            if (referenceStart > start && end < referenceStart + KNOWLEDGE_REFERENCE_LENGTH
                    && referenceStart + KNOWLEDGE_REFERENCE_LENGTH <= text.length()) {
                end = referenceStart;
            }
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            var payload = new LinkedHashMap<String, Object>();
            payload.put("stage", stage.name());
            if (!section.isEmpty()) payload.put("section", section);
            payload.put("index", index);
            payload.put("text", text.substring(start, end));
            String fragmentSuffix = index == 0 && !section.isEmpty() ? "" : "-" + index;
            fragments.add(event(task, "STAGE_OUTPUT", "RUNNING", stage.name() + suffix + fragmentSuffix, payload));
            start = end;
        }
        return fragments;
    }

    private AgentEvent event(AgentEvent task, String type, String status, String suffix, Map<String, Object> payload) {
        return AgentEvent.builder()
            .eventId(UUID.nameUUIDFromBytes((task.getTaskId() + ":" + task.getAttemptId() + ":" + suffix)
                .getBytes(StandardCharsets.UTF_8)).toString())
            .taskId(task.getTaskId()).runId(task.getRunId()).attemptId(task.getAttemptId())
            .executionId(task.getExecutionId()).tenantId(task.getTenantId()).userId(task.getUserId())
            .agentId(task.getAgentId()).sessionId(task.getSessionId()).eventScope("TASK")
            .type(type).status(status).payload(write(payload)).build();
    }

    private AgentTaskLatestEntity lockedTask(String id) {
        return tasks.findByTaskIdForUpdate(id).orElseThrow(() -> new IllegalArgumentException("Agent task not found"));
    }

    private String key(String taskId, String attemptId, Stage stage) {
        return taskId + ":" + attemptId + ":" + stage.name();
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot persist stage checkpoint", failure);
        }
    }

    private <T> T read(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot restore stage checkpoint", failure);
        }
    }

    private String bound(String text, int maximum) {
        if (text.length() <= maximum) return text;
        int end = maximum - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }
}
