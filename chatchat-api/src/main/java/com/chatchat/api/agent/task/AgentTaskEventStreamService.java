package com.chatchat.api.agent.task;

import com.chatchat.chat.task.core.AgentTaskResponse;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.event.AgentEvent;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** Incremental, sequence-based event stream for the chat task UI. */
@Service
@RequiredArgsConstructor
public class AgentTaskEventStreamService {

    private static final long MAX_TIMEOUT_MS = 1_800_000L;
    private static final long DEFAULT_POLL_INTERVAL_MS = 250L;
    private static final long HEARTBEAT_INTERVAL_MS = 2_000L;
    private static final Set<String> TERMINAL_STATUSES = Set.of(
        "SUCCESS", "FAILED", "CANCELLED", "KILLED", "REJECTED", "TIMEOUT_CANCELLED",
        "PARTIAL", "PARTIAL_SUCCESS", "EMPTY",
        "TIME_BUDGET_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED", "NO_PRESENTABLE_RESULT", "INPUT_REQUIRED");

    private final AgentTaskService taskService;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.runtime.coding.knowledge.KnowledgeDisclosureGuard> knowledgeGuards;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.common.retrieval.SkillExecutionScopePort> documentScopes;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<ResourceAuthorizationPort> resourceAuthorization;
    private static final com.fasterxml.jackson.databind.ObjectMapper STAGE_JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final ExecutorService executor = Executors.newCachedThreadPool(new StreamThreadFactory());

    public SseEmitter stream(String tenantId, String taskId, long afterSequence,
                             int limit, long pollIntervalMs, long timeoutMs) {
        return stream(tenantId, taskId, afterSequence, limit, pollIntervalMs, timeoutMs, null);
    }

    public SseEmitter stream(String tenantId, String taskId, long afterSequence,
                             int limit, long pollIntervalMs, long timeoutMs, String viewerId) {
        long safeTimeout = timeoutMs <= 0 ? MAX_TIMEOUT_MS : Math.min(timeoutMs, MAX_TIMEOUT_MS);
        SseEmitter emitter = new SseEmitter(safeTimeout + 5_000L);
        executor.execute(() -> streamLoop(emitter, tenantId, taskId,
            Math.max(0L, afterSequence), normalizeLimit(limit),
            normalizePollInterval(pollIntervalMs), safeTimeout, viewerId));
        return emitter;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private void streamLoop(SseEmitter emitter, String tenantId, String taskId,
                            long cursor, int limit, long pollIntervalMs, long timeoutMs, String viewerId) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long nextHeartbeat = System.currentTimeMillis();
        try {
            AgentTaskResponse initial = taskService.get(tenantId, taskId).orElseThrow();
            send(emitter, "start", Map.of(
                "taskId", taskId, "status", initial.status(), "cursor", cursor));
            while (System.currentTimeMillis() <= deadline) {
                List<AgentEvent> events = taskService.listEventsAfter(tenantId, taskId, cursor, limit);
                Set<String> checkedStageRuns = new java.util.HashSet<>();
                for (AgentEvent event : events) {
                    sendEvent(emitter, visibleStageEvent(event, viewerId), checkedStageRuns);
                    if (event.getSequence() != null) cursor = Math.max(cursor, event.getSequence());
                }
                AgentTaskResponse current = taskService.get(tenantId, taskId).orElseThrow();
                // Step observations may be SUCCESS while the task is still running. A terminal
                // task can also have more than one page of history: drain its authoritative cursor.
                if (terminalStatus(current.status()) && cursor >= current.lastEventSequence()) {
                    send(emitter, "done", Map.of(
                        "taskId", taskId,
                        "status", current.status() == null ? "" : current.status(),
                        "cursor", cursor));
                    emitter.complete();
                    return;
                }
                if (!events.isEmpty() && cursor < current.lastEventSequence()) continue;
                long now = System.currentTimeMillis();
                if (events.isEmpty() && now >= nextHeartbeat) {
                    send(emitter, "heartbeat", Map.of(
                        "taskId", taskId,
                        "status", current.status() == null ? "" : current.status(),
                        "cursor", cursor,
                        "heartbeatIntervalMs", HEARTBEAT_INTERVAL_MS,
                        "attemptId", current.attemptId() == null ? "" : current.attemptId(),
                        "snapshot", progressSnapshot(current),
                        "timestamp", now));
                    nextHeartbeat = now + HEARTBEAT_INTERVAL_MS;
                }
                sleep(pollIntervalMs);
            }
            send(emitter, "timeout", Map.of("taskId", taskId, "cursor", cursor));
            emitter.complete();
        } catch (Exception ex) {
            try {
                send(emitter, "error", Map.of("message",
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            } catch (IOException ignored) {
                // Client disconnected.
            } finally {
                emitter.completeWithError(ex);
            }
        }
    }

    private boolean terminalStatus(String status) {
        return TERMINAL_STATUSES.contains(normalized(status))
            || "WAIT_CONFIRMATION".equals(normalized(status))
            || "WAITING_CONFIRM".equals(normalized(status));
    }

    private Map<String,Object> progressSnapshot(AgentTaskResponse task) {
        var snapshot = new java.util.LinkedHashMap<String,Object>();
        snapshot.put("attemptId",task.attemptId());snapshot.put("status",task.status());snapshot.put("canonicalState",task.canonicalState());
        snapshot.put("createTime",task.createTime());snapshot.put("updateTime",task.updateTime());
        snapshot.put("finishedAt",task.finishedAt());snapshot.put("lastEventSequence",task.lastEventSequence());
        snapshot.put("attemptNumber", task.attemptNumber());
        return snapshot;
    }

    private String normalized(String value) {
        return value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private int normalizeLimit(int limit) {
        return limit <= 0 ? 100 : Math.min(limit, 500);
    }

    private long normalizePollInterval(long value) {
        return value <= 0 ? DEFAULT_POLL_INTERVAL_MS : Math.min(Math.max(value, 100L), 2_000L);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Agent task event stream interrupted", ex);
        }
    }

    private void send(SseEmitter emitter, String name, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
    }

    static AgentEvent stageEventForViewer(AgentEvent event, String viewerId) {
        if (!"STAGE_OUTPUT".equals(event.getType())
            || viewerId != null && viewerId.equals(event.getUserId())) return event;
        return event.toBuilder().payload("{}").build();
    }

    List<AgentEvent> stageHistoryForViewer(List<AgentEvent> events, String viewerId) {
        Set<String> checkedStageRuns = new java.util.HashSet<>();
        return events.stream().map(event -> {
            var visible = visibleStageEvent(event, viewerId);
            checkStageOutput(visible, checkedStageRuns);
            return visible;
        }).toList();
    }

    private AgentEvent visibleStageEvent(AgentEvent event, String viewerId) {
        var visible = stageEventForViewer(event, viewerId);
        if (!"STAGE_OUTPUT".equals(visible.getType()) || visible.getPayload() == null
                || !visible.getPayload().contains("\"queryResult\"")) return visible;
        try {
            var sources = STAGE_JSON.readTree(visible.getPayload()).path("queryResult").path("sources");
            var documentIds = new java.util.LinkedHashSet<String>();
            for (var source : sources) {
                if (source.path("documentId").isTextual()) documentIds.add(source.path("documentId").asText());
            }
            if (documentIds.isEmpty()) return visible;
            var scope = documentScopes == null ? null : documentScopes.getIfAvailable();
            if (scope != null && visible.getAgentId() != null) {
                var grants = scope.resolve(visible.getTenantId(), viewerId, visible.getAgentId(), List.copyOf(documentIds), List.of());
                if (grants.skillAllowed() && !grants.documentScopeDenied()) {
                    if (grants.documentIds().containsAll(documentIds)) return visible;
                    // A planned MCP query can return explicitly granted documents without an Agent
                    // knowledge binding. Recheck those exact IDs using the retrieval permission rule.
                    if (grants.managed() && !grants.hasKnowledgeResources() && resourceAuthorization != null) {
                        var authorization = resourceAuthorization.getIfAvailable();
                        if (authorization != null && authorization.allowedIdsForAgent(ResourceAuthorizationPort.KNOWLEDGE,
                                visible.getTenantId(), viewerId, Set.of(), documentIds, visible.getAgentId())
                                .containsAll(documentIds)) return visible;
                    }
                }
            }
        } catch (IOException | SecurityException unavailable) {
            // The sequence remains available for replay even when the preview cannot be disclosed.
        }
        return visible.toBuilder().payload("{}").build();
    }

    private boolean checkStageOutput(AgentEvent event, Set<String> checkedStageRuns) {
        if (!"STAGE_OUTPUT".equals(event.getType()) || "{}".equals(event.getPayload())) return false;
        var guard = knowledgeGuards == null ? null : knowledgeGuards.getIfAvailable();
        if (guard == null) throw new SecurityException("Knowledge disclosure validation unavailable");
        if (checkedStageRuns.add(event.getRunId())) {
            guard.checkRun(event.getTenantId(), event.getUserId(), event.getRunId());
        }
        guard.check(event.getTenantId(), event.getUserId(), event.getPayload());
        return true;
    }

    private void sendEvent(SseEmitter emitter, AgentEvent event, Set<String> checkedStageRuns) throws IOException {
        if(!checkStageOutput(event, checkedStageRuns)
                && (event.getPayload()!=null && event.getPayload().contains("runtime-evidence:knowledge:")
                || Set.of("ANSWER","RESULT","COMPLETE","FINAL").contains(java.util.Objects.toString(event.getType(),"")))) {
            var guard=knowledgeGuards==null?null:knowledgeGuards.getIfAvailable();
            if(guard==null) {
                if(event.getPayload()!=null&&event.getPayload().contains("runtime-evidence:knowledge:"))throw new SecurityException("Knowledge disclosure validation unavailable");
            } else {
                var owner=taskService.get(event.getTenantId(),event.getTaskId()).orElseThrow();
                guard.checkRun(owner.tenantId(),owner.userId(),owner.attemptId());
                guard.check(owner.tenantId(),owner.userId(),event.getPayload());
            }
        }
        SseEmitter.SseEventBuilder builder = SseEmitter.event().name("event").data(event, MediaType.APPLICATION_JSON);
        if (event.getSequence() != null) builder.id(String.valueOf(event.getSequence()));
        emitter.send(builder);
    }

    private static final class StreamThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "agent-task-event-stream");
            thread.setDaemon(true);
            return thread;
        }
    }
}
