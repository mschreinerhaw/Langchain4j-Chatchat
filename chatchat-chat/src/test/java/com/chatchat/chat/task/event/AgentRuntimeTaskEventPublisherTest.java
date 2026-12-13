package com.chatchat.chat.task.event;

import com.chatchat.chat.task.event.InMemoryAgentEventStore;

import com.chatchat.chat.task.event.AgentRuntimeTaskEventPublisher;

import com.chatchat.chat.task.event.AgentEventStore;

import com.chatchat.chat.task.event.AgentEventBus;

import com.chatchat.chat.task.event.AgentEvent;

import com.chatchat.chat.task.core.AgentTaskLatestRepository;

import com.chatchat.chat.task.core.AgentTaskLatestEntity;

import com.chatchat.agents.runtime.event.AgentRunEvent;
import com.chatchat.agents.runtime.event.AgentRunEventType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentRuntimeTaskEventPublisherTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    @Test void onlyAcquisitionAndAnalysisTransitionsAdvanceTheParentExecution() {
        var repository = mock(AgentTaskLatestRepository.class);
        var task = task("task-id");
        task.setExecutionAttemptId("active-attempt");
        when(repository.findByExecutionAttemptId("active-attempt")).thenReturn(Optional.of(task));
        var publisher = new AgentRuntimeTaskEventPublisher(repository, new InMemoryAgentEventStore(),
            mock(AgentEventBus.class), objectMapper);
        for (var node : List.of("PARAMETER_BINDING", "DATA_ACQUISITION")) {
            publisher.publish(AgentRunEvent.of("active-attempt", AgentRunEventType.OBSERVATION_RECORDED,
                "Node reported progress", Map.of("metadata",
                    Map.of("eventKind", "WORKFLOW_NODE", "eventState", "RUNNING", "nodeType", node))));
        }
        verify(repository).markRuntimeExecuting(org.mockito.ArgumentMatchers.eq("task-id"),
            org.mockito.ArgumentMatchers.eq("active-attempt"), org.mockito.ArgumentMatchers.any(Instant.class));
    }

    @Test void toolFailureWithoutLifecycleMetadataRemainsFailed() {
        var repository = mock(AgentTaskLatestRepository.class);
        var store = new InMemoryAgentEventStore();
        var task = task("tool-failure");
        when(repository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher = new AgentRuntimeTaskEventPublisher(repository, store, mock(AgentEventBus.class), objectMapper);
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "template validation failed", Map.of("type", "tool_failure", "source", "template_lookup",
                "metadata", Map.of("type", "tool_failure"))));
        assertThat(store.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10))
            .extracting(AgentEvent::getStatus).containsExactly("FAILED");
    }

    @Test void reviewerSubstagesRetainStateAndTimingInRuntimeObservations() {
        AgentTaskLatestRepository repository=mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore store=new InMemoryAgentEventStore();
        var task=task("review-substages");when(repository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher=new AgentRuntimeTaskEventPublisher(repository,store,mock(AgentEventBus.class),objectMapper);
        for(String state:List.of("STARTED","COMPLETED","FAILED"))publisher.publish(AgentRunEvent.of(task.getTaskId(),AgentRunEventType.OBSERVATION_RECORDED,
            "review stage",Map.of("metadata",Map.of("eventKind","TOOL_REVIEW_STAGE","eventState",state,"modelPhase","tool_result_review_coverage","stepId",25,"durationMs",42))));
        var events=store.listByTask(task.getTenantId(),task.getSessionId(),task.getTaskId(),10);
        assertThat(events).extracting(AgentEvent::getStatus).containsExactly("RUNNING","SUCCESS","FAILED");
        assertThat(events).allSatisfy(event->{assertThat(event.getType()).isEqualTo("RUNTIME_OBSERVATION");assertThat(event.getPayload()).contains("tool_result_review_coverage","durationMs");});
    }

    @Test void preservesTypedClassificationWithoutForwardingArbitraryUntrustedFields() throws Exception {
        AgentTaskLatestRepository repository=mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore store=new InMemoryAgentEventStore();
        var task=task("classification-task");
        when(repository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher=new AgentRuntimeTaskEventPublisher(repository,store,mock(AgentEventBus.class),objectMapper);
        publisher.publish(AgentRunEvent.of(task.getTaskId(),AgentRunEventType.OBSERVATION_RECORDED,"classification completed",
            Map.of("stage","TASK_CLASSIFICATION","status","COMPLETED","taskType","QA","password","private-secret")));
        var events=store.listByTask(task.getTenantId(),task.getSessionId(),task.getTaskId(),10);
        var payload=objectMapper.readTree(events.get(0).getPayload()).path("payload");
        assertThat(payload.path("taskType").asText()).isEqualTo("QA");
        assertThat(payload.toString()).doesNotContain("private-secret");
    }

    @Test
    void mapsObservationLifecycleStateInsteadOfMarkingEveryObservationRunning() {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository, eventStore, mock(AgentEventBus.class), objectMapper);
        AgentTaskLatestEntity task = task("task-analysis-graph-lifecycle");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));

        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "analysis started", Map.of("metadata", Map.of(
                "eventKind", "ANALYSIS_GRAPH", "eventState", "STARTED"))));
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "analysis completed", Map.of("metadata", Map.of(
                "eventKind", "ANALYSIS_GRAPH", "eventState", "COMPLETED"))));

        assertThat(eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10))
            .extracting(AgentEvent::getStatus)
            .containsExactly("RUNNING", "SUCCESS");
    }

    @Test
    void bridgesRuntimeStepToTaskEventStore() {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            eventBus,
            objectMapper
        );
        AgentTaskLatestEntity task = task("task-runtime-001");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        eventStore.save(AgentEvent.builder()
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("QUESTION")
            .status("PENDING")
            .sequence(1L)
            .payload("{}")
            .build());

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(),
            AgentRunEventType.STEP_RECORDED,
            "Agent step recorded",
            Map.of(
                "step", 1,
                "action", "tool",
                "toolName", "document_search"
            )
        ));

        List<AgentEvent> events = eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10);
        assertThat(events).hasSize(2);
        AgentEvent runtimeEvent = events.get(1);
        assertThat(runtimeEvent.getType()).isEqualTo("RUNTIME_STEP");
        assertThat(runtimeEvent.getStatus()).isEqualTo("RUNNING");
        assertThat(runtimeEvent.getToolName()).isEqualTo("document_search");
        assertThat(runtimeEvent.getParentEventId()).isEqualTo(events.get(0).getEventId());
        assertThat(runtimeEvent.getPayload())
            .contains("STEP_RECORDED")
            .contains("document_search");
        verify(eventBus).publishResult(runtimeEvent);
    }

    @Test
    void publishesEachDeferredRuntimeEventWithoutWaitingForAnEndOfRunBatch() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository, eventStore, eventBus, objectMapper);
        AgentTaskLatestEntity task = task("task-runtime-live-stream");
        CountDownLatch appended = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            delivered.countDown();
            return null;
        }).when(eventBus).publishResult(org.mockito.ArgumentMatchers.any(AgentEvent.class));
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.supportsDeferredAppend()).thenReturn(true);
        when(eventStore.findFirstByTaskAndType(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION"))
            .thenReturn(Optional.empty());
        when(eventStore.appendAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> {
            appended.countDown();
            return List.of("runtime-live-event");
        });

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "live lifecycle event", Map.of("type", "lifecycle")));

        assertThat(appended.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(delivered.await(2, TimeUnit.SECONDS)).as("Persisted events must be delivered without an explicit flush").isTrue();
        verify(eventStore).appendAll(org.mockito.ArgumentMatchers.argThat(events -> events.size() == 1));
        verify(eventBus).publishResult(org.mockito.ArgumentMatchers.any(AgentEvent.class));
        publisher.flushDeferredAppends();
    }

    @Test
    void bridgesBusinessTemplateRequirementMatchingToTaskEventStore() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            eventBus,
            objectMapper
        );
        AgentTaskLatestEntity task = task("task-template-requirement-matching");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(),
            AgentRunEventType.BUSINESS_TEMPLATE_REQUIREMENT_MATCHING,
            "Business template requirements matched",
            Map.of(
                "templateMatchAnalysis", Map.of(
                    "businessGoal", "observe ETF capital flows",
                    "matchedTemplateIds", List.of("sse_etf_scale", "sse_margin_detail")
                )
            )
        ));

        AgentEvent matchingEvent = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), 10
        ).get(0);
        assertThat(matchingEvent.getType()).isEqualTo("BUSINESS_TEMPLATE_REQUIREMENT_MATCHING");
        assertThat(matchingEvent.getStatus()).isEqualTo("RUNNING");
        Map<String, Object> envelope = objectMapper.readValue(matchingEvent.getPayload(), Map.class);
        assertThat(envelope)
            .containsEntry("runtimeEventType", "BUSINESS_TEMPLATE_REQUIREMENT_MATCHING");
        assertThat(envelope.get("payload"))
            .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsKey("templateMatchAnalysis");
        verify(eventBus).publishResult(matchingEvent);
    }

    @Test
    void ignoresRuntimeEventsWithoutMatchingTask() {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            mock(AgentEventBus.class),
            objectMapper
        );
        when(latestRepository.findById("standalone-run")).thenReturn(Optional.empty());

        publisher.publish(AgentRunEvent.of(
            "standalone-run",
            AgentRunEventType.RUN_STARTED,
            "Agent run started",
            Map.of()
        ));

        verifyNoInteractions(eventStore);
    }

    @Test
    void bridgesRuntimeFailedEventToFailedTaskEvent() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            eventBus,
            objectMapper
        );
        AgentTaskLatestEntity task = task("task-runtime-failed-001");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(),
            AgentRunEventType.RUN_FAILED,
            "Agent run failed",
            Map.of(
                "errorCode", "PLAN_INVALID_REQUIRED_TOOL_NOT_EXECUTED",
                "errorMessage", "mandatory workflow incomplete",
                "answer", "必需工具 sql_query_execute 未执行完成，无法生成最终分析。"
            )
        ));

        List<AgentEvent> events = eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10);
        assertThat(events).hasSize(1);
        AgentEvent failedEvent = events.get(0);
        assertThat(failedEvent.getType()).isEqualTo("RUNTIME_FAILED");
        assertThat(failedEvent.getStatus()).isEqualTo("FAILED");
        assertThat(failedEvent.getErrorCode()).isEqualTo("PLAN_INVALID_REQUIRED_TOOL_NOT_EXECUTED");
        Map<String, Object> payload = objectMapper.readValue(failedEvent.getPayload(), Map.class);
        assertThat(payload)
            .containsEntry("status", "FAILED")
            .containsEntry("answer", "必需工具 sql_query_execute 未执行完成，无法生成最终分析。");
        assertThat(payload.get("message")).isEqualTo("必需工具 sql_query_execute 未执行完成，无法生成最终分析。");
        assertThat(payload.get("uiResponse")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("answer", "必需工具 sql_query_execute 未执行完成，无法生成最终分析。")
            .containsEntry("status", "FAILED");
        verify(eventBus).publishResult(failedEvent);
    }

    @Test
    void bridgesRuntimeFailedEventWhenOptionalErrorFieldsAreAbsent() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository, eventStore, eventBus, objectMapper);
        AgentTaskLatestEntity task = task("task-runtime-failed-without-details");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(), AgentRunEventType.RUN_FAILED, "Agent run failed", Map.of()));

        AgentEvent failedEvent = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), 10).get(0);
        Map<String, Object> payload = objectMapper.readValue(failedEvent.getPayload(), Map.class);
        assertThat(failedEvent.getType()).isEqualTo("RUNTIME_FAILED");
        assertThat(payload.get("executionResult"))
            .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsKey("debug");
        verify(eventBus).publishResult(failedEvent);
    }

    @Test
    void concurrentRuntimeCompletionRemainsNonTerminalUntilFinalTaskAnswerIsPublished() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            eventBus,
            objectMapper
        );
        int requestCount = 12;
        Map<String, AgentTaskLatestEntity> tasks = new java.util.LinkedHashMap<>();
        for (int index = 0; index < requestCount; index++) {
            AgentTaskLatestEntity task = task("task-runtime-concurrent-" + index);
            task.setTenantId("tenant-runtime-" + (index % 3));
            task.setSessionId("shared-session-" + (index % 2));
            tasks.put(task.getTaskId(), task);
        }
        when(latestRepository.findById(org.mockito.ArgumentMatchers.anyString()))
            .thenAnswer(invocation -> Optional.ofNullable(tasks.get(invocation.getArgument(0))));

        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = tasks.keySet().stream()
                .map(taskId -> executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    publisher.publish(AgentRunEvent.of(
                        taskId,
                        AgentRunEventType.RUN_COMPLETED,
                        "Agent Runtime completed",
                        Map.of("answer", "final summary")
                    ));
                    return null;
                }))
                .toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Object> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        tasks.values().forEach(task -> {
            List<AgentEvent> events = eventStore.listByTask(
                task.getTenantId(), task.getSessionId(), task.getTaskId(), 10);
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.getType()).isEqualTo("RUNTIME_COMPLETED");
                assertThat(event.getStatus()).isEqualTo("RUNNING");
                assertThat(event.getTenantId()).isEqualTo(task.getTenantId());
                assertThat(event.getSessionId()).isEqualTo(task.getSessionId());
                assertThat(event.getTaskId()).isEqualTo(task.getTaskId());
                assertThat(event.getPayload()).doesNotContain("\"answer\":\"final summary\"");
            });
        });
        verify(eventBus, times(requestCount)).publishResult(org.mockito.ArgumentMatchers.any(AgentEvent.class));
    }

    @Test
    void compactsLargeRuntimeObservationBeforePersistingTaskEvent() throws Exception {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore eventStore = new InMemoryAgentEventStore();
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository,
            eventStore,
            mock(AgentEventBus.class),
            objectMapper
        );
        AgentTaskLatestEntity task = task("task-runtime-large-observation");
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));

        publisher.publish(AgentRunEvent.of(
            task.getTaskId(),
            AgentRunEventType.OBSERVATION_RECORDED,
            "Agent observation recorded",
            Map.of(
                "type", "tool",
                "source", "enterprise_metadata_search",
                "contentPreview", "68 fields matched",
                "metadata", Map.of("evidence", "x".repeat(300_000), "nodeType", "DATA_ANALYSIS",
                    "eventKind", "CODING_TRACE", "payload", Map.of("normalizedType", "NODE_STRUCTURE_CHECK",
                        "validationState", "FAILED", "attempt", 1, "stdout", "private command output"))
            )
        ));

        AgentEvent event = eventStore.listByTask(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), 10
        ).get(0);
        Map<String, Object> envelope = objectMapper.readValue(event.getPayload(), Map.class);
        assertThat(event.getPayload().length()).isLessThan(70_000);
        assertThat(envelope.get("payload"))
            .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("source", "enterprise_metadata_search")
            .containsEntry("contentPreview", "68 fields matched")
            .containsEntry("eventPayloadCompacted", true);
        var metadata = objectMapper.readTree(event.getPayload()).path("payload").path("metadata");
        assertThat(metadata.path("nodeType").asText()).isEqualTo("DATA_ANALYSIS");
        assertThat(metadata.path("workerActivity").path("normalizedType").asText()).isEqualTo("NODE_STRUCTURE_CHECK");
        assertThat(metadata.path("workerActivity").path("validationState").asText()).isEqualTo("FAILED");
        assertThat(metadata.path("workerActivity").has("stdout")).isFalse();
    }

    @Test
    void reusesStableTaskAndParentIdentityAcrossActiveRunEvents() {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentRuntimeTaskEventPublisher publisher = new AgentRuntimeTaskEventPublisher(
            latestRepository, eventStore, eventBus, objectMapper);
        AgentTaskLatestEntity task = task("task-runtime-cached-identity");
        AgentEvent question = AgentEvent.builder().eventId("question-1").build();
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.findFirstByTaskAndType(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION"))
            .thenReturn(Optional.of(question));

        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.STEP_RECORDED,
            "step", Map.of("step", 1)));
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "observation", Map.of("step", 1)));

        verify(latestRepository, times(1)).findById(task.getTaskId());
        verify(eventStore, times(1)).findFirstByTaskAndType(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION");
        verify(eventStore, times(2)).append(org.mockito.ArgumentMatchers.any(AgentEvent.class));
        verify(eventBus, times(2)).publishResult(org.mockito.ArgumentMatchers.any(AgentEvent.class));
    }

    @Test
    void preservesBoundedExecutionReceiptsWhenLargePayloadIsCompacted() throws Exception {
        AgentTaskLatestRepository latest = mock(AgentTaskLatestRepository.class);
        InMemoryAgentEventStore store = new InMemoryAgentEventStore();
        AgentTaskLatestEntity task = task("large-execution-receipt");
        when(latest.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher = new AgentRuntimeTaskEventPublisher(latest, store, mock(AgentEventBus.class), objectMapper);
        var metadata = new java.util.LinkedHashMap<String,Object>();
        metadata.put("eventKind", "CODING_TRACE");
        metadata.put("operationId", "execution-1");
        metadata.put("attemptId", "attempt-2");
        metadata.put("toolCallId", "tool-3");
        metadata.put("payload", Map.of("type", "MODEL_RESOLVED", "modelCall", 2,
            "durationMs", 1200, "resultAvailable",true,"resultDatasetRef","runtime-evidence:verified-result", "prompt", "sensitive-prompt-".repeat(10000)));
        metadata.put("oversized", "x".repeat(300000));
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "receipt", Map.of("metadata", metadata)));
        AgentEvent event = store.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10).get(0);
        var payload = objectMapper.readTree(event.getPayload()).path("payload");
        assertThat(event.getPayload().length()).isLessThan(70000);
        assertThat(payload.path("metadata").path("operationId").asText()).isEqualTo("execution-1");
        assertThat(payload.path("metadata").path("attemptId").asText()).isEqualTo("attempt-2");
        assertThat(payload.path("metadata").path("toolCallId").asText()).isEqualTo("tool-3");
        var worker = payload.path("metadata").path("workerActivity");
        assertThat(worker.path("modelCall").asInt()).isEqualTo(2);
        assertThat(worker.path("durationMs").asInt()).isEqualTo(1200);
        assertThat(worker.has("prompt")).isFalse();
        assertThat(worker.path("resultAvailable").asBoolean()).isTrue();
        assertThat(worker.path("resultDatasetRef").asText()).isEqualTo("runtime-evidence:verified-result");
    }

    @Test
    void publishesOpenCodeAnalysisTextOnceAsAnAnalysisPreview() throws Exception {
        var latest = mock(AgentTaskLatestRepository.class);
        var store = new InMemoryAgentEventStore();
        var task = task("analysis-public-text");
        when(latest.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher = new AgentRuntimeTaskEventPublisher(latest, store, mock(AgentEventBus.class), objectMapper);
        String text = "Public assistant update ".repeat(100);
        var worker = Map.of("normalizedType", "AGENT_PUBLIC_TEXT_PREVIEW", "publicText", text,
            "publicTextPart", "ses_root:msg_turn:2", "prompt", "private-prompt".repeat(12_000));
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "receipt", Map.of("metadata", Map.of("eventKind", "CODING_TRACE", "nodeType", "DATA_ANALYSIS",
                "openCodeAnalysis", true, "payload", worker))));
        var event = store.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10).get(0);
        var metadata = objectMapper.readTree(event.getPayload()).path("payload").path("metadata");
        assertThat(metadata.path("openCodeAnalysis").asBoolean()).isTrue();
        assertThat(metadata.at("/analysisOutput/text").asText()).isEqualTo(text);
        assertThat(metadata.at("/analysisOutput/publicTextPart").asText()).isEqualTo("ses_root:msg_turn:2");
        assertThat(metadata.at("/analysisOutput/pending").asBoolean()).isTrue();
        assertThat(metadata.path("workerActivity").has("publicText")).isFalse();
        assertThat(metadata.toString()).doesNotContain("private-prompt");
    }

    @Test
    void publishesApprovedShellPreviewWithoutPrivateReceiptData() throws Exception {
        var latest = mock(AgentTaskLatestRepository.class);
        var store = new InMemoryAgentEventStore();
        var task = task("analysis-shell-receipt");
        when(latest.findById(task.getTaskId())).thenReturn(Optional.of(task));
        var publisher = new AgentRuntimeTaskEventPublisher(latest, store, mock(AgentEventBus.class), objectMapper);
        var worker = Map.of("nativeEventType", "tool.completed", "tool", "shell", "exitCode", 0,
            "resultBytes", 1300, "publicShellOutput", "rows: 3", "shellOutputTruncated", true,
            "stdout", "private-output", "command", "private-command");
        publisher.publish(AgentRunEvent.of(task.getTaskId(), AgentRunEventType.OBSERVATION_RECORDED,
            "shell receipt", Map.of("metadata", Map.of("eventKind", "CODING_TRACE", "nodeType", "DATA_ANALYSIS",
                "openCodeAnalysis", true, "payload", worker))));
        var event = store.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), 10).get(0);
        var metadata = objectMapper.readTree(event.getPayload()).path("payload").path("metadata");
        var receipt = metadata.path("workerActivity");
        assertThat(receipt.path("publicShellOutput").asText()).isEqualTo("rows: 3");
        assertThat(receipt.path("shellOutputTruncated").asBoolean()).isTrue();
        assertThat(receipt.path("resultBytes").asInt()).isEqualTo(1300);
        assertThat(receipt.path("exitCode").asInt(-1)).isZero();
        assertThat(metadata.toString()).doesNotContain("private-output", "private-command");
    }

    private AgentTaskLatestEntity task(String taskId) {
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId(taskId);
        task.setTenantId("tenant-runtime");
        task.setUserId("user-runtime");
        task.setAgentId("general");
        task.setSessionId("session-runtime");
        task.setStatus("RUNNING");
        task.setQuestion("runtime bridge");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        return task;
    }
}
