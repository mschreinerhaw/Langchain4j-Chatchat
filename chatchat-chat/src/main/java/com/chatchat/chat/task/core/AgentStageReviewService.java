package com.chatchat.chat.task.core;

import com.chatchat.agents.runtime.stage.AgentStageReview;
import com.chatchat.agents.runtime.stage.AgentStageReview.Stage;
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
        if (!events.supportsTransactionalStageReview()) return null;
        return new AgentStageReview.Session() {
            @Override
            public void publish(Stage stage, String milestone, String text) {
                publishMilestone(stage, outputEvents(question, stage, milestone, text));
            }

            @Override
            public void publishQueryResult(String milestone, StageQueryResult result) {
                transaction.executeWithoutResult(status -> {
                    if (!ownsActiveAttempt(lockedTask(question.getTaskId()))) return;
                    var exploration = checkpoints.findById(key(question.getTaskId(), question.getAttemptId(), Stage.EXPLORE));
                    if (exploration.isPresent() && !APPROVED.equals(exploration.get().getStatus())) return;
                    var stage = exploration.isPresent() ? Stage.ANALYZE : Stage.EXPLORE;
                    if (checkpoints.existsById(key(question.getTaskId(), question.getAttemptId(), stage))) return;
                    var event = event(question, "STAGE_OUTPUT", "RUNNING", "query-result-" + milestone,
                        Map.of("stage", stage.name(), "section", milestone, "queryResult", result));
                    events.appendStageMilestone(List.of(event));
                });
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
                        saved.setStatus(PENDING);
                        saved.setResultType(type.getName());
                        saved.setPresentation(bound(output, 1200));
                        saved.setResultJson(write(result));
                        checkpoints.save(saved);
                        task.setStatus(AgentStageReview.WAITING);
                        task.setCanonicalState(AgentExecutionState.WAITING_APPROVAL.name());
                        task.setUpdateTime(Instant.now());
                        tasks.save(task);
                        events.appendStageReview(stageEvents(question, stage, output, PENDING));
                    });
                }
                throw new AgentStageReview.Pending();
            }
        };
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
            var messages = stageEvents(envelope, stage, "", decision);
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

    private List<AgentEvent> stageEvents(AgentEvent task, Stage stage, String text, String status) {
        List<AgentEvent> messages = new ArrayList<>();
        if (PENDING.equals(status)) {
            messages.addAll(outputEvents(task, stage, "", text));
        }
        messages.add(event(task, "STAGE_REVIEW", status, stage.name() + "-" + status,
            Map.of("stage", stage.name(), "state", status)));
        return messages;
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
