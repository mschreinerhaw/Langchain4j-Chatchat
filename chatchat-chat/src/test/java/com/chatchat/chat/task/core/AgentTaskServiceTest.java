package com.chatchat.chat.task.core;

import com.chatchat.chat.task.learning.AgentLearningService;

import com.chatchat.chat.task.event.AgentEventStore;

import com.chatchat.chat.task.event.AgentEventBus;

import com.chatchat.chat.task.event.AgentEvent;

import com.chatchat.chat.task.queue.AgentTaskQueueCoordinator;

import com.chatchat.chat.task.core.TaskConfirmRepository;

import com.chatchat.chat.task.core.TaskConfirmEntity;

import com.chatchat.chat.task.core.AgentTaskSubmitRequest;

import com.chatchat.chat.task.core.AgentTaskService;

import com.chatchat.chat.task.core.AgentTaskResponse;

import com.chatchat.chat.task.core.AgentTaskProperties;

import com.chatchat.chat.task.core.AgentTaskPayload;

import com.chatchat.chat.task.core.AgentTaskLatestRepository;

import com.chatchat.chat.task.core.AgentTaskLatestEntity;

import com.chatchat.chat.task.core.AgentTaskCancellationRegistry;

import com.chatchat.agents.runtime.AgentRuntime;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.runtime.plan.persistence.InterpretationPlanStore;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.interaction.service.InteractionOrchestrationService;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.uiartifact.UiArtifactService;
import com.chatchat.common.interaction.InteractionToolTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentTaskServiceTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void localRecoveryCannotStealDurableQueueTasks(boolean claimed) {
        var repository=mock(AgentTaskLatestRepository.class);var bus=mock(AgentEventBus.class);
        var store=mock(AgentEventStore.class);var task=waitingTask("durable-owner");
        task.setStatus("WAIT_MODEL");
        if(claimed)task.setClaimToken("api-lease");else task.setRequiredWorkerVersion("1.0");
        when(repository.findByStatusInOrderByCreateTimeAsc(any())).thenReturn(List.of(task));
        var service=taskService(bus,store,repository,mock(TaskConfirmRepository.class),new ObjectMapper());
        assertThat(service.recoverActiveTasks()).isZero();
        assertThat(task.getStatus()).isEqualTo("WAIT_MODEL");
        verify(repository,never()).save(any());verify(bus,never()).publish(any(AgentEvent.class));
    }

    @Test void durableSubmissionRecordsItsQueueOriginBeforeWorkersCanRecoverIt() throws Exception {
        var repository=mock(AgentTaskLatestRepository.class);var bus=mock(AgentEventBus.class);
        when(repository.save(any(AgentTaskLatestEntity.class))).thenAnswer(i->i.getArgument(0));
        var service=taskService(bus,mock(AgentEventStore.class),repository,mock(TaskConfirmRepository.class),new ObjectMapper());
        Field field=AgentTaskService.class.getDeclaredField("queueCoordinator");field.setAccessible(true);field.set(service,mock(AgentTaskQueueCoordinator.class));
        service.submit(idempotentRequest("durable-origin","test queue ownership"));
        var capture=ArgumentCaptor.forClass(AgentTaskLatestEntity.class);
        verify(repository,times(2)).save(capture.capture());
        assertThat(capture.getValue().getRequiredWorkerVersion()).isEqualTo("1.0");
        verify(bus,never()).publish(any(AgentEvent.class));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FAILED", "CANCELLED"})
    void retryPreservesTerminalOutcomeAndCreatesNewAttempt(String terminal) throws Exception {
        var mapper = new ObjectMapper();
        var request = idempotentRequest("retry-terminal", "diagnose current evidence");
        var old = taskFor(request);
        old.setStatus(terminal);
        old.setAnswerSummary("Original terminal answer");
        old.setErrorMessage("Original failure detail");
        old.setExecutionAttemptId("att-1-original");
        var repository = mock(AgentTaskLatestRepository.class);
        when(repository.findById(old.getTaskId())).thenReturn(Optional.of(old));
        when(repository.save(any(AgentTaskLatestEntity.class))).thenAnswer(call -> {
            AgentTaskLatestEntity saved = call.getArgument(0);
            when(repository.findById(saved.getTaskId())).thenReturn(Optional.of(saved));
            return saved;
        });
        var store = mock(AgentEventStore.class);
        var question = AgentEvent.builder().taskId(old.getTaskId()).tenantId(old.getTenantId())
            .sessionId(old.getSessionId()).userId(old.getUserId()).type("QUESTION")
            .payload(mapper.writeValueAsString(new AgentTaskPayload(request))).build();
        when(store.findFirstByTaskAndType(old.getTenantId(), old.getSessionId(), old.getTaskId(), "QUESTION"))
            .thenReturn(Optional.of(question));
        var savedEvents = new ArrayList<AgentEvent>();
        when(store.save(any(AgentEvent.class))).thenAnswer(call -> {
            AgentEvent event = call.getArgument(0);
            if (old.getTaskId().equals(event.getTaskId())) {
                // Same invariant enforced by DatabaseAgentEventStore.projectTerminal.
                assertThat(event.getStatus()).isEqualTo(terminal);
            }
            savedEvents.add(event);
            return "event-"+savedEvents.size();
        });
        var service = taskService(mock(AgentEventBus.class), store, repository,
            mock(TaskConfirmRepository.class), mapper);
        var retried = service.retry(old.getTenantId(), old.getTaskId());
        assertThat(retried.taskId()).isNotEqualTo(old.getTaskId());
        assertThat(retried.executionId()).isEqualTo(old.getTaskId());
        assertThat(retried.attemptNumber()).isEqualTo(2);
        assertThat(old.getStatus()).isEqualTo(terminal);
        assertThat(old.getAnswerSummary()).isEqualTo("Original terminal answer");
        assertThat(old.getErrorMessage()).isEqualTo("Original failure detail");
        assertThat(savedEvents).anySatisfy(event -> {
            assertThat(event.getTaskId()).isEqualTo(old.getTaskId());
            assertThat(event.getPayload()).contains("supersededByAttemptId");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void emitsRoleChatSkillExtractionAndApplicationObservations() throws Exception {
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), eventStore, mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        AgentEvent question = AgentEvent.builder()
            .taskId("task-role-skill").runId("run-role-skill").tenantId("tenant-a")
            .userId("user-a").agentId("fixed-income-advisor").sessionId("session-a")
            .type("QUESTION").status("RUNNING").build();
        Map<String, Object> projection = Map.of(
            "schemaVersion", "domain_skill_planning.v2", "status", "MODEL_ROUTED",
            "configuredCount", 1, "selectedCount", 1, "activatedCount", 1, "loadedCount", 1,
            "activatedSkills", List.of(Map.of("id", "skill-fixed-income", "name", "固收净值分析")));
        InteractionResponse response = InteractionResponse.builder().answer("回答").metadata(Map.of(
            "handler", "RoleChatModeHandler",
            com.chatchat.common.skills.DomainSkillRuntimePort.PLANNING_CONTEXT_ATTRIBUTE, projection)).build();
        Method emit = AgentTaskService.class.getDeclaredMethod("emitRuntimeEvents",
            AgentEvent.class, InteractionResponse.class, long.class, long.class);
        emit.setAccessible(true);

        emit.invoke(service, question, response, 100L, 200L);

        ArgumentCaptor<List<AgentEvent>> events = ArgumentCaptor.forClass(List.class);
        verify(eventStore).appendAll(events.capture());
        assertThat(events.getValue()).hasSize(3);
        assertThat(events.getValue().subList(0, 2)).allSatisfy(event -> {
            assertThat(event.getType()).isEqualTo("RUNTIME_OBSERVATION");
            assertThat(event.getToolName()).isEqualTo("knowledge_skills");
            assertThat(event.getPayload()).contains("KNOWLEDGE_SKILLS");
        });
        assertThat(events.getValue().get(0).getPayload()).contains("SKILLS_EXTRACTED", "COMPLETED");
        assertThat(events.getValue().get(1).getPayload()).contains("CONTEXT_APPLIED", "APPLIED");
        assertThat(events.getValue().get(2).getType()).isEqualTo("THINK");
    }

    @Test
    void latestStateUpdateRetriesAConcurrentLeaseHeartbeatConflict() {
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity firstSnapshot = new AgentTaskLatestEntity();
        firstSnapshot.setTaskId("task-heartbeat-race");
        AgentTaskLatestEntity refreshedSnapshot = new AgentTaskLatestEntity();
        refreshedSnapshot.setTaskId("task-heartbeat-race");
        when(latestRepository.findById("task-heartbeat-race"))
            .thenReturn(Optional.of(firstSnapshot), Optional.of(refreshedSnapshot));
        when(latestRepository.save(firstSnapshot)).thenThrow(
            new ObjectOptimisticLockingFailureException(AgentTaskLatestEntity.class, "task-heartbeat-race"));
        when(latestRepository.save(refreshedSnapshot)).thenReturn(refreshedSnapshot);
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), latestRepository,
            mock(TaskConfirmRepository.class), new ObjectMapper());

        service.updateLatest("task-heartbeat-race", "WAIT_MODEL", null, null);

        assertThat(refreshedSnapshot.getStatus()).isEqualTo("WAIT_MODEL");
        verify(latestRepository, times(2)).findById("task-heartbeat-race");
        verify(latestRepository).save(firstSnapshot);
        verify(latestRepository).save(refreshedSnapshot);
    }

    @Test
    void lateWorkerAndRecoveryUpdatesCannotResurrectOrReplaceCancellation() {
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("cancelled-task");
        task.setStatus("CANCELLED");
        when(repository.findById("cancelled-task")).thenReturn(Optional.of(task));
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class), repository,
            mock(TaskConfirmRepository.class), new ObjectMapper());
        service.updateLatest("cancelled-task", "WAIT_MODEL", null, null);
        service.updateLatest("cancelled-task", "SUCCESS", "late answer", null);
        assertThat(task.getStatus()).isEqualTo("CANCELLED");
        assertThat(task.getAnswerSummary()).isNull();
        verify(repository, never()).save(any());
    }

    @Test
    void databaseHeartbeatKeepsMultipleRenewalWindowsInsideTheLease() {
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setWorkerLeaseMs(30_000L);
        properties.setWorkerHeartbeatMs(10_000L);

        assertThat(AgentTaskService.databaseHeartbeatIntervalMs(properties)).isEqualTo(7_500L);

        properties.setWorkerLeaseMs(120_000L);
        assertThat(AgentTaskService.databaseHeartbeatIntervalMs(properties)).isEqualTo(10_000L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void exposesClaimLedgerAndEvidenceManifestInPersistedResultPayload() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        Map<String, Object> claimLedger = Map.of(
            "contractVersion", "claim_ledger_v1", "status", "PASS", "coverage", 1.0);
        Map<String, Object> evidenceManifest = Map.of(
            "contractVersion", "evidence_manifest_v1", "evidenceCount", 1, "manifestHash", "hash-1");
        InteractionResponse response = InteractionResponse.builder()
            .answer("已基于证据完成回答。")
            .metadata(Map.of("agent", Map.of(
                "claimLedger", claimLedger,
                "evidenceManifest", evidenceManifest,
                "claimCoverage", 1.0,
                "claimCoverageStatus", "PASS",
                "answerClaimAuditPassed", true
            )))
            .build();
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        Object contract = compile.invoke(service, response);
        Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
        payloadMethod.setAccessible(true);

        Map<String, Object> payload = (Map<String, Object>) payloadMethod.invoke(contract, response);

        assertThat(payload)
            .containsEntry("claimLedger", claimLedger)
            .containsEntry("evidenceManifest", evidenceManifest)
            .containsEntry("claimCoverage", 1.0)
            .containsEntry("claimCoverageStatus", "PASS");
        assertThat((Map<String, Object>) payload.get("metadata"))
            .containsKey("agent")
            .doesNotContainKeys("observations", "toolResultEvidence");
    }

    @Test
    @SuppressWarnings("unchecked")
    void assetGuidanceExplanationPreservesRuntimeNoEvidenceDecision() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        InteractionResponse response = InteractionResponse.builder().answer("本次未获得可验证的模板信息")
            .metadata(Map.of("workflowFamily", "ASSET_GUIDANCE", "agent", Map.of("publicStatus", "NO_PRESENTABLE_RESULT")))
            .build();
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        Object contract = compile.invoke(service, response);
        Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
        payloadMethod.setAccessible(true);
        Map<String, Object> payload = (Map<String, Object>) payloadMethod.invoke(contract, response);
        assertThat(payload).containsEntry("status", "NO_PRESENTABLE_RESULT");
    }

    @Test
    void deadlineKeepsPublishedAnswerAndDoesNotInventAnEmptyDelivery() throws Exception {
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper());
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        for (String answer : List.of("", "Verified subtotal 375")) {
            InteractionResponse response = InteractionResponse.builder().answer(answer)
                .metadata(Map.of("agent", Map.of("stopReason", "DEADLINE_EXCEEDED"))).build();
            Object contract = compile.invoke(service, response);
            Method status = contract.getClass().getDeclaredMethod("status");
            status.setAccessible(true);
            assertThat(status.invoke(contract)).isEqualTo(answer.isEmpty() ? "TIME_BUDGET_EXHAUSTED" : "PARTIAL_SUCCESS");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void nativeAnalysisDeliveryFailureWinsOverSuccessProjectionAndExplanatoryAnswer() throws Exception {
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper());
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        var response = InteractionResponse.builder().answer("Analysis report delivery failed.")
            .metadata(Map.of("agent", Map.of("stopReason", "native_analysis_delivery_failed", "publicStatus", "SUCCESS")))
            .build();
        Object contract = compile.invoke(service, response);
        Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
        payloadMethod.setAccessible(true);
        Map<String,Object> payload = (Map<String,Object>) payloadMethod.invoke(contract, response);
        assertThat(payload).containsEntry("status", "FAILED");
        assertThat(payload.get("answer")).isEqualTo("本次任务未能完成，请稍后再试。");
    }

    @Test
    void failureContractDoesNotPublishWorkerDiagnostics() throws Exception {
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper());
        Method compile = AgentTaskService.class.getDeclaredMethod("compileFailureResult", String.class, String.class);
        compile.setAccessible(true);
        Object contract = compile.invoke(service, "Native Worker stopped without delivery", "IllegalStateException");
        Method summary = contract.getClass().getDeclaredMethod("answerSummary");
        summary.setAccessible(true);
        assertThat(summary.invoke(contract)).isEqualTo("本次任务未能完成，请稍后再试。");
    }

    @Test
    @SuppressWarnings("unchecked")
    void modelNativeNonPublicationRemainsAnExecutionFactAndNeverPublishesAStrayDraft() throws Exception {
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper());
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        for (String action : List.of("COMPLETE", "PARTIAL_COMPLETE", "CONTINUE", "WAIT")) {
            String reason = action.equals("CONTINUE") ? "RESOURCE_BUDGET_EXHAUSTED" : action.equals("WAIT") ? "WAIT_UNSUPPORTED" : "MODEL_DECISION";
            var facts = Map.<String,Object>of("modelAnalysisProtocol", "model_native_analysis.v2", "modelDecision", Map.of("action", action),
                "publicationState", "NOT_REQUESTED", "executionState", "COMPLETED", "executionStopReason", reason,
                "modelNativeReportDraft", "PRIVATE DRAFT", "publicStatus", "NO_PRESENTABLE_RESULT");
            var response = InteractionResponse.builder().answer("PRIVATE DRAFT").metadata(Map.of("agent", facts)).build();
            Object contract = compile.invoke(service, response);
            Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
            payloadMethod.setAccessible(true);
            Map<String,Object> payload = (Map<String,Object>)payloadMethod.invoke(contract, response);
            assertThat(payload.get("answer").toString()).doesNotContain("PRIVATE DRAFT", "结果整理失败", "草稿");
            if (action.equals("CONTINUE")) assertThat(payload.get("answer").toString()).doesNotContain("已完成");
            var agent = (Map<String,Object>)((Map<?,?>)payload.get("metadata")).get("agent");
            assertThat(agent.get("modelDecision")).isEqualTo(Map.of("action", action));
            assertThat(agent.get("executionStopReason")).isEqualTo(reason);
            assertThat(agent).doesNotContainKey("modelNativeReportDraft");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void modelFinalIsPresentedWithCompleteWithoutAnIndependentPublishDecision() throws Exception {
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper());
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        var facts = Map.<String,Object>of("modelAnalysisProtocol", "model_native_analysis.v2", "modelDecision", Map.of("action", "COMPLETE"),
            "modelOutput", Map.of("author", "MODEL", "type", "FINAL", "target", "CURRENT_SESSION"),
            "publicationState", "DELIVERED", "executionState", "COMPLETED", "executionStopReason", "MODEL_DECISION");
        var response = InteractionResponse.builder().answer("Model-declared final with `mcp_server_tool` [SQL-1], #chunk-2.\n```text\nModel payload\n```").metadata(Map.of("agent", facts)).build();
        Object contract = compile.invoke(service, response);
        Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
        payloadMethod.setAccessible(true);
        Map<String,Object> payload = (Map<String,Object>)payloadMethod.invoke(contract, response);
        assertThat(payload.get("answer")).isEqualTo(response.getAnswer());
        var agent = (Map<String,Object>)((Map<?,?>)payload.get("metadata")).get("agent");
        assertThat(agent.get("modelOutput")).isEqualTo(facts.get("modelOutput"));
        assertThat(agent.get("modelDecision")).isEqualTo(Map.of("action", "COMPLETE"));
        assertThat(((Map<?,?>)payload.get("uiResponse")).get("modelAnalysisProtocol")).isEqualTo("model_native_analysis.v2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void unifiedNoPlanOutcomeOverridesExplanationAndOldPartialTrace() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), mapper);
        var outcome = new com.chatchat.common.runtime.capability.WorkflowOutcome(
            com.chatchat.common.runtime.capability.WorkflowOutcome.Type.NO_EXECUTABLE_PLAN,
            "NO_EXECUTABLE_PLAN", List.of("data_analysis"), List.of(), false);
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        for (Object value : List.of(outcome, mapper.convertValue(outcome, Map.class))) {
            InteractionResponse response = InteractionResponse.builder().answer("当前没有可执行的分析计划")
                .toolTraces(List.of(InteractionToolTrace.builder().toolName("metadata_query").success(true)
                    .runtimeMetadata(Map.of("executionStatus", "PARTIAL_SUCCESS")).build()))
                .metadata(Map.of("workflowOutcome", value, "agent", Map.of("publicStatus", "SUCCESS")))
                .build();
            Object contract = compile.invoke(service, response);
            Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
            payloadMethod.setAccessible(true);
            Map<String, Object> payload = (Map<String, Object>) payloadMethod.invoke(contract, response);
            assertThat(payload).containsEntry("status", "NO_PRESENTABLE_RESULT");
            assertThat((Map<String,Object>)payload.get("metadata")).containsEntry("workflowOutcome", value);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void exposesBoundedDomainKnowledgeProvenanceInPersistedResultPayload() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        Map<String, Object> source = Map.of(
            "documentId", "doc-ids-metrics",
            "documentName", "iDS3.0数据指标清单.xlsx",
            "chunkId", "chunk-1",
            "citation", "iDS3.0数据指标清单.xlsx#chunk: 1");
        InteractionResponse response = InteractionResponse.builder()
            .metadata(Map.of(
                "knowledgeRetrieval", "compiled",
                "domainKnowledgeUsed", true,
                "domainKnowledgeSourceCount", 1,
                "domainKnowledgeTokens", 768,
                "domainKnowledgeTokenBudget", 1500,
                "domainKnowledgeTruncated", false,
                "domainKnowledgeSkillCount", 4,
                "domainKnowledgeContext", Map.of(
                    "schemaVersion", "knowledge_context.v1",
                    "status", "compiled",
                    "used", true,
                    "compiledContext", "large private prompt body",
                    "estimatedTokens", 768,
                    "maxTokens", 1500,
                    "truncated", false,
                    "skillTypes", List.of("CONCEPT", "METRIC"),
                    "activatedSkills", List.of(Map.of(
                        "instanceId", "metric-1", "skillType", "METRIC", "priority", 1)),
                    "sources", List.of(source))))
            .build();
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);
        Object contract = compile.invoke(service, response);
        Method payloadMethod = contract.getClass().getDeclaredMethod("payload", InteractionResponse.class);
        payloadMethod.setAccessible(true);

        Map<String, Object> payload = (Map<String, Object>) payloadMethod.invoke(contract, response);
        Map<String, Object> metadata = (Map<String, Object>) payload.get("metadata");
        Map<String, Object> knowledge = (Map<String, Object>) metadata.get("domainKnowledgeContext");

        assertThat(metadata)
            .containsEntry("domainKnowledgeUsed", true)
            .containsEntry("domainKnowledgeSourceCount", 1)
            .containsEntry("domainKnowledgeTokens", 768)
            .containsEntry("domainKnowledgeSkillCount", 4);
        assertThat(knowledge)
            .containsEntry("used", true)
            .containsEntry("activatedSkills", List.of(Map.of(
                "instanceId", "metric-1", "skillType", "METRIC", "priority", 1)))
            .containsEntry("sources", List.of(source))
            .doesNotContainKey("compiledContext");
    }

    @Test
    void failedToolResultDoesNotOverrideLaterPartialTaskCompletion() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        AgentEvent failedTool = AgentEvent.builder()
            .type("TOOL_RESULT")
            .status("FAILED")
            .toolName("mcp_chatchat_mcp_server_api_template_execute")
            .build();
        AgentEvent partialResult = AgentEvent.builder()
            .type("RESULT")
            .status("PARTIAL_SUCCESS")
            .payload("{\"answer\":\"available evidence\"}")
            .build();
        Method findTerminal = AgentTaskService.class.getDeclaredMethod("findLatestTerminalEvent", List.class);
        findTerminal.setAccessible(true);

        AgentEvent terminal = (AgentEvent) findTerminal.invoke(service, List.of(failedTool, partialResult));

        assertThat(terminal).isSameAs(partialResult);
    }

    @Test
    void failedToolResultAloneIsNotATaskTerminalEvent() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        AgentEvent failedTool = AgentEvent.builder()
            .type("TOOL_RESULT")
            .status("FAILED")
            .build();
        Method findTerminal = AgentTaskService.class.getDeclaredMethod("findLatestTerminalEvent", List.class);
        findTerminal.setAccessible(true);

        assertThat(findTerminal.invoke(service, List.of(failedTool))).isNull();
    }

    @Test
    void failedToolWithCapturedEvidenceCompilesAsPartialSuccess() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        InteractionResponse response = InteractionResponse.builder()
            .answer("已返回可用结果，并明确说明其中一个指标查询失败。")
            .toolTraces(List.of(
                InteractionToolTrace.builder().toolName("api_asset_query").success(true).output("asset").build(),
                InteractionToolTrace.builder().toolName("api_template_execute").success(false)
                    .errorMessage("UNAVAILABLE: NameResolver returned no usable address").build()
            ))
            .metadata(Map.of("agent", Map.of("fatalExecutionBlocked", true)))
            .build();
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);

        Object contract = compile.invoke(service, response);
        Method status = contract.getClass().getDeclaredMethod("status");
        status.setAccessible(true);

        assertThat(status.invoke(contract)).isEqualTo("PARTIAL_SUCCESS");
    }

    @Test
    void snapshotsUserDefinedWorkflowAgainstTaskIdBeforeExecution() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        SkillCatalogService catalog = mock(SkillCatalogService.class);
        SkillDefinition skill = new SkillDefinition(
            "ops", "Ops", "", List.of(), List.of(), "agent_chat", null, "", "",
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
            Map.of("mcpWorkflow", Map.of("steps", List.of(
                Map.of("id", "asset", "tool", "api_asset_query"),
                Map.of("id", "execute", "tool", "api_template_execute", "dependsOn", List.of("asset"))
            ))),
            null, null, List.of(), "published", false
        );
        when(catalog.resolve("ops")).thenReturn(skill);
        Field catalogField = AgentTaskService.class.getDeclaredField("skillCatalogService");
        catalogField.setAccessible(true);
        catalogField.set(service, catalog);
        Method snapshot = AgentTaskService.class.getDeclaredMethod(
            "snapshotUserDefinedWorkflow", AgentTaskSubmitRequest.class, String.class);
        snapshot.setAccessible(true);
        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setSkillId("ops");

        snapshot.invoke(service, request, "task-100");

        assertThat(request.getToolInput())
            .containsEntry("__taskWorkflowTaskId", "task-100")
            .containsEntry("__taskWorkflowSource", "user_defined_mcp_workflow")
            .containsKey("__taskWorkflowDefinition");
    }

    @Test
    void doesNotSnapshotRuntimeSettingsAsUserDefinedWorkflow() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        SkillCatalogService catalog = mock(SkillCatalogService.class);
        SkillDefinition skill = new SkillDefinition(
            "dynamic", "Dynamic", "", List.of(), List.of(), "agent_chat", null, "", "",
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
            Map.of(
                "enabled", true,
                "runtimeEnvironment", "DEV",
                "resultHandlingPolicy", Map.of("mode", "SUMMARIZE_AVAILABLE")
            ),
            null, null, List.of(), "published", false
        );
        when(catalog.resolve("dynamic")).thenReturn(skill);
        Field catalogField = AgentTaskService.class.getDeclaredField("skillCatalogService");
        catalogField.setAccessible(true);
        catalogField.set(service, catalog);
        Method snapshot = AgentTaskService.class.getDeclaredMethod(
            "snapshotUserDefinedWorkflow", AgentTaskSubmitRequest.class, String.class);
        snapshot.setAccessible(true);
        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setSkillId("dynamic");

        snapshot.invoke(service, request, "task-dynamic");

        assertThat(request.getToolInput()).isNullOrEmpty();
    }

    @Test
    void repeatedIdempotentSubmissionReturnsSameTaskAndQueuesOnlyOnce() {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AtomicReference<AgentTaskLatestEntity> saved = new AtomicReference<>();
        when(repository.findByTenantIdAndIdempotencyKey("tenant-1", "message-1001"))
            .thenReturn(Optional.empty());
        when(repository.save(any(AgentTaskLatestEntity.class))).thenAnswer(invocation -> {
            AgentTaskLatestEntity entity = invocation.getArgument(0);
            saved.set(entity);
            when(repository.findById(entity.getTaskId())).thenReturn(Optional.of(entity));
            return entity;
        });
        AgentTaskService service = taskService(
            eventBus, eventStore, repository, mock(TaskConfirmRepository.class), new ObjectMapper());

        AgentTaskSubmitRequest first = idempotentRequest("message-1001", "analyse latest market evidence");
        first.setSessionId(null);
        AgentTaskResponse firstResponse = service.submit(first);
        AgentTaskLatestEntity persisted = saved.get();
        when(repository.findByTenantIdAndIdempotencyKey("tenant-1", "message-1001"))
            .thenReturn(Optional.of(persisted));
        AgentTaskSubmitRequest replay = idempotentRequest("message-1001", "analyse latest market evidence");
        replay.setSessionId(null);
        AgentTaskResponse replayResponse = service.submit(replay);

        assertThat(replayResponse.taskId()).isEqualTo(firstResponse.taskId());
        assertThat(firstResponse.taskId()).isEqualTo(persisted.getTaskId());
        assertThat(persisted.getRequiredWorkerVersion()).startsWith("in-process-");
        verify(eventBus, times(1)).publish(any(AgentEvent.class));
        verify(eventStore, times(1)).save(any(AgentEvent.class));
    }

    @Test
    void idempotencyKeyCannotBeReusedForDifferentRequest() {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity existing = taskFor(idempotentRequest("message-1002", "first query"));
        when(repository.findByTenantIdAndIdempotencyKey("tenant-1", "message-1002"))
            .thenReturn(Optional.of(existing));
        AgentTaskService service = taskService(
            eventBus, mock(AgentEventStore.class), repository,
            mock(TaskConfirmRepository.class), new ObjectMapper());

        assertThatThrownBy(() -> service.submit(idempotentRequest("message-1002", "different query")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("already bound to a different");
        verify(eventBus, never()).publish(any(AgentEvent.class));
    }

    @Test
    void concurrentInsertConflictReturnsCommittedTaskWithoutDuplicateQueue() {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskSubmitRequest request = idempotentRequest("message-race", "race-safe query");
        AgentTaskLatestEntity winner = taskFor(request);
        when(repository.findByTenantIdAndIdempotencyKey("tenant-1", "message-race"))
            .thenReturn(Optional.empty(), Optional.of(winner));
        when(repository.save(any(AgentTaskLatestEntity.class)))
            .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate"));
        AgentTaskService service = taskService(
            eventBus, mock(AgentEventStore.class), repository,
            mock(TaskConfirmRepository.class), new ObjectMapper());

        AgentTaskResponse response = service.submit(request);

        assertThat(response.taskId()).isEqualTo(winner.getTaskId());
        verify(eventBus, never()).publish(any(AgentEvent.class));
    }

    @Test
    void persistentQueueDoesNotClaimTasksBeforeRuntimeCapabilityBootstrap() throws Exception {
        AgentTaskQueueCoordinator coordinator = mock(AgentTaskQueueCoordinator.class);
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setDatabaseQueueEnabled(true);
        AgentTaskService service = new AgentTaskService(
            mock(AgentEventBus.class),
            mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class),
            mock(InteractionOrchestrationService.class),
            new ObjectMapper(),
            properties,
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        Field queueCoordinatorField = AgentTaskService.class.getDeclaredField("queueCoordinator");
        queueCoordinatorField.setAccessible(true);
        queueCoordinatorField.set(service, coordinator);
        when(coordinator.claimAvailable(any(), anyInt())).thenReturn(List.of());

        assertThat(service.dispatchPersistentTasks()).isZero();
        verify(coordinator, never()).claimAvailable(any(), anyInt());

        service.activatePersistentTaskDispatch();
        assertThat(service.dispatchPersistentTasks()).isZero();
        verify(coordinator).claimAvailable(any(), anyInt());
    }

    @Test
    void saturatedWorkerLeavesWaitingTasksWithoutLeases() throws Exception {
        AgentTaskQueueCoordinator coordinator = mock(AgentTaskQueueCoordinator.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setWorkerLeaseMs(1_000);
        properties.setWorkerHeartbeatMs(250);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.initialize();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(repository.findById(any())).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Injected worker wait expired");
            }
            throw new IllegalStateException("Injected execution failure");
        });
        when(coordinator.heartbeat(any())).thenReturn(true);
        var claim = new AgentTaskQueueCoordinator.ClaimedTask("blocked", "tenant", "token", "worker");
        when(coordinator.claimAvailable(any(), anyInt())).thenReturn(List.of(claim));
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            repository, mock(TaskConfirmRepository.class), new ObjectMapper(), properties, executor);
        Field coordinatorField = AgentTaskService.class.getDeclaredField("queueCoordinator");
        coordinatorField.setAccessible(true);
        coordinatorField.set(service, coordinator);
        service.activatePersistentTaskDispatch();
        try {
            assertThat(service.dispatchPersistentTasks()).isEqualTo(1);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            // Stay saturated beyond a full lease, as in the real two-worker failure.
            for (int scan = 0; scan < 60; scan++) {
                assertThat(service.dispatchPersistentTasks()).isZero();
                Thread.sleep(20);
            }
            verify(coordinator, times(1)).claimAvailable(any(), org.mockito.ArgumentMatchers.eq(1));
            verify(coordinator, org.mockito.Mockito.atLeastOnce()).heartbeat(claim);
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int next = 0;
            while (next == 0 && System.nanoTime() < deadline) {
                next = service.dispatchPersistentTasks();
                if (next == 0) Thread.sleep(10);
            }
            assertThat(next).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void rejectedSubmissionReleasesLocalWorkerCapacity() throws Exception {
        AgentTaskQueueCoordinator coordinator = mock(AgentTaskQueueCoordinator.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        when(executor.getCorePoolSize()).thenReturn(1);
        when(executor.submit(any(Runnable.class)))
            .thenThrow(new org.springframework.core.task.TaskRejectedException("Injected rejection"));
        var claim = new AgentTaskQueueCoordinator.ClaimedTask("rejected", "tenant", "token", "worker");
        when(coordinator.claimAvailable(any(), anyInt())).thenReturn(List.of(claim));
        AgentTaskService service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class), mock(TaskConfirmRepository.class), new ObjectMapper(),
            new AgentTaskProperties(), executor);
        Field coordinatorField = AgentTaskService.class.getDeclaredField("queueCoordinator");
        coordinatorField.setAccessible(true);
        coordinatorField.set(service, coordinator);
        service.activatePersistentTaskDispatch();

        assertThat(service.dispatchPersistentTasks()).isZero();
        assertThat(service.dispatchPersistentTasks()).isZero();
        verify(coordinator, times(2)).claimAvailable(any(), org.mockito.ArgumentMatchers.eq(1));
        verify(coordinator, times(2)).requeueRejectedClaim(org.mockito.ArgumentMatchers.eq(claim), any());
    }

    @Test
    void databaseSubmissionIsStagedBeforeItBecomesDispatchable() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskQueueCoordinator coordinator = mock(AgentTaskQueueCoordinator.class);
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setDatabaseQueueEnabled(true);
        List<String> lifecycle = new ArrayList<>();
        when(repository.findByTenantIdAndIdempotencyKey("tenant-1", "message-staged"))
            .thenReturn(Optional.empty());
        when(repository.save(any(AgentTaskLatestEntity.class))).thenAnswer(invocation -> {
            AgentTaskLatestEntity entity = invocation.getArgument(0);
            lifecycle.add("save:" + entity.getStatus());
            return entity;
        });
        when(eventStore.save(any(AgentEvent.class))).thenAnswer(invocation -> {
            lifecycle.add("event:QUESTION");
            return "event-1";
        });
        when(coordinator.claimAvailable(any(), anyInt())).thenAnswer(invocation -> {
            lifecycle.add("dispatch");
            throw new IllegalStateException("temporary dispatcher failure");
        });
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            repository,
            mock(InteractionOrchestrationService.class),
            new ObjectMapper(),
            properties,
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        Field queueCoordinatorField = AgentTaskService.class.getDeclaredField("queueCoordinator");
        queueCoordinatorField.setAccessible(true);
        queueCoordinatorField.set(service, coordinator);
        service.activatePersistentTaskDispatch();

        AgentTaskResponse response = service.submit(
            idempotentRequest("message-staged", "diagnose Oracle health"));

        assertThat(response.status()).isEqualTo("PENDING");
        assertThat(lifecycle).containsExactly(
            "save:SUBMITTING", "event:QUESTION", "save:PENDING", "dispatch");
    }

    @Test
    void startsMultipleWorkersForOneTenantUpToConfiguredLimit() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setMaxConcurrentTasksPerTenant(2);
        when(eventBus.pendingQuestionCount("tenant-1")).thenReturn(3);
        AgentTaskService service = new AgentTaskService(
            eventBus,
            mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class),
            mock(InteractionOrchestrationService.class),
            new ObjectMapper(),
            properties,
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            executor
        );
        Method startWorkers = AgentTaskService.class.getDeclaredMethod("startWorkers", String.class);
        startWorkers.setAccessible(true);

        startWorkers.invoke(service, "tenant-1");

        verify(executor, times(2)).submit(any(Runnable.class));
    }

    @Test
    void taskRuntimeAttributesDoNotImposeConfiguredExecutionTimeout() throws Exception {
        AgentTaskProperties properties = new AgentTaskProperties();
        properties.setExecutionTimeoutMs(123_456);
        AgentTaskService service = new AgentTaskService(
            mock(AgentEventBus.class),
            mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class),
            mock(InteractionOrchestrationService.class),
            new ObjectMapper(),
            properties,
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        Method attach = AgentTaskService.class.getDeclaredMethod(
            "attachCancellationCheck", InteractionRequest.class, String.class);
        attach.setAccessible(true);
        InteractionRequest request = new InteractionRequest();

        attach.invoke(service, request, "task-timeout");

        assertThat(request.getToolInput())
            .containsEntry("__agentTaskId", "task-timeout")
            .containsEntry("__agentRunId", "task-timeout")
            .doesNotContainKey("__agentTimeoutMs");
    }

    @Test
    void attachmentChatInheritsThePersistedAnalysisDeadline() throws Exception {
        var repository = mock(AgentTaskLatestRepository.class);
        var task = waitingTask("attachment-chat");
        var deadline = java.time.Instant.parse("2026-12-13T02:34:56Z");
        task.setAnalysisDeadlineAt(deadline);
        when(repository.findById("attachment-chat")).thenReturn(Optional.of(task));
        var service = taskService(mock(AgentEventBus.class), mock(AgentEventStore.class), repository,
            mock(TaskConfirmRepository.class), new ObjectMapper());
        Method attach = AgentTaskService.class.getDeclaredMethod(
            "attachCancellationCheck", InteractionRequest.class, String.class);
        attach.setAccessible(true);
        var request = new InteractionRequest();
        request.setMode("llm_chat");
        request.setToolInput(Map.of("__userAssetIds", List.of("authorized-file")));

        attach.invoke(service, request, "attachment-chat");

        assertThat(request.getAnalysisDeadline()).isEqualTo(deadline);
    }

    @Test
    void confirmationIsPersistedWithoutHoldingTheTenantWorker() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        InteractionOrchestrationService orchestration = mock(InteractionOrchestrationService.class);
        TaskConfirmRepository confirmationRepository = mock(TaskConfirmRepository.class);
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        AgentTaskLatestEntity latest = new AgentTaskLatestEntity();
        latest.setTaskId("task-confirm");
        latest.setTenantId("tenant-1");
        latest.setUserId("user-1");
        latest.setAgentId("sql-agent");
        latest.setSessionId("session-confirm");
        latest.setStatus("PENDING");
        latest.setCreateTime(Instant.now());
        latest.setUpdateTime(Instant.now());
        when(latestRepository.findById("task-confirm")).thenReturn(Optional.of(latest));
        when(confirmationRepository.save(any(TaskConfirmEntity.class))).thenAnswer(invocation -> {
            TaskConfirmEntity confirmation = invocation.getArgument(0);
            confirmation.onCreate();
            return confirmation;
        });
        when(orchestration.chat(any())).thenReturn(InteractionResponse.builder()
            .mode("agent_chat")
            .metadata(Map.of("confirmationRequired", true))
            .build());
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            orchestration,
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            confirmationRepository,
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        AgentTaskSubmitRequest submit = new AgentTaskSubmitRequest();
        submit.setTenantId("tenant-1");
        submit.setUserId("user-1");
        submit.setAgentId("sql-agent");
        submit.setSessionId("session-confirm");
        submit.setQuery("需要执行确认");
        AgentEvent question = AgentEvent.builder()
            .taskId("task-confirm")
            .tenantId("tenant-1")
            .userId("user-1")
            .agentId("sql-agent")
            .sessionId("session-confirm")
            .type("QUESTION")
            .status("PENDING")
            .payload(objectMapper.writeValueAsString(new AgentTaskPayload(submit)))
            .build();
        Method handleQuestion = AgentTaskService.class.getDeclaredMethod("handleQuestion", AgentEvent.class);
        handleQuestion.setAccessible(true);

        handleQuestion.invoke(service, question);

        assertThat(latest.getStatus()).isEqualTo("WAIT_CONFIRMATION");
        verify(eventBus).publishResult(any(AgentEvent.class));
        verify(eventBus, never()).pollConfirmation(anyLong(), any(TimeUnit.class));
    }

    @Test
    void confirmPersistsAndPublishesCommandEventWithoutInlineResume() {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        TaskConfirmRepository confirmationRepository = mock(TaskConfirmRepository.class);
        AgentTaskLatestEntity latest = waitingTask("task-confirm-command");
        TaskConfirmEntity confirmation = waitingConfirmation("task-confirm-command");
        when(latestRepository.findById(latest.getTaskId())).thenReturn(Optional.of(latest));
        when(confirmationRepository.findTopByTaskIdOrderByCreatedAtDesc(latest.getTaskId()))
            .thenReturn(Optional.of(confirmation));
        AgentTaskService service = taskService(
            eventBus, eventStore, latestRepository, confirmationRepository, new ObjectMapper().findAndRegisterModules());
        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setUserId("user-1");
        request.setToolInput(Map.of("mcpConfirmation", Map.of("approved", true)));

        AgentTaskResponse response = service.confirm("tenant-1", latest.getTaskId(), request);

        ArgumentCaptor<AgentEvent> eventCaptor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventStore).save(eventCaptor.capture());
        AgentEvent command = eventCaptor.getValue();
        assertThat(command.getType()).isEqualTo("CONFIRMATION");
        assertThat(command.getStatus()).isEqualTo("PENDING");
        assertThat(command.getTaskId()).isEqualTo(latest.getTaskId());
        verify(eventBus).publishConfirmation(command);
        verify(eventBus, never()).publish(any(AgentEvent.class));
        assertThat(response.status()).isEqualTo("WAIT_CONFIRMATION");
    }

    @Test
    void confirmationConsumerRestoresPendingToolAndRequeuesQuestionEvent() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        TaskConfirmRepository confirmationRepository = mock(TaskConfirmRepository.class);
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        AgentTaskLatestEntity latest = waitingTask("task-confirm-consume");
        AgentTaskSubmitRequest original = new AgentTaskSubmitRequest();
        original.setTenantId("tenant-1");
        original.setUserId("user-1");
        original.setAgentId("sql-agent");
        original.setSessionId("session-1");
        original.setQuery("execute pending tool");
        latest.setRequestPayloadJson(objectMapper.writeValueAsString(new AgentTaskPayload(original)));
        TaskConfirmEntity confirmation = waitingConfirmation(latest.getTaskId());
        when(latestRepository.findById(latest.getTaskId())).thenReturn(Optional.of(latest));
        when(confirmationRepository.findTopByTaskIdOrderByCreatedAtDesc(latest.getTaskId()))
            .thenReturn(Optional.of(confirmation));
        AgentEvent pendingTool = AgentEvent.builder()
            .taskId(latest.getTaskId())
            .tenantId("tenant-1")
            .sessionId("session-1")
            .type("TOOL_CALL")
            .payload("""
                {"toolName":"database_query","input":{"sql":"select 1"},
                 "runtime":{"outcome":"confirmation_required",
                 "executionPlan":{"toolName":"database_query"},
                 "confirmation":{"token":"token-1"}}}
                """)
            .build();
        when(eventStore.listByTask("tenant-1", "session-1", latest.getTaskId(), 50))
            .thenReturn(List.of(pendingTool));
        AgentTaskService service = taskService(
            eventBus, eventStore, latestRepository, confirmationRepository, objectMapper);
        AgentTaskSubmitRequest approval = new AgentTaskSubmitRequest();
        approval.setUserId("user-1");
        approval.setToolInput(Map.of(
            "mcpConfirmation", Map.of("token", "token-1", "approved", true)));
        AgentEvent command = AgentEvent.builder()
            .taskId(latest.getTaskId())
            .tenantId("tenant-1")
            .userId("user-1")
            .agentId("sql-agent")
            .sessionId("session-1")
            .type("CONFIRMATION")
            .status("PENDING")
            .payload(objectMapper.writeValueAsString(approval))
            .build();

        service.consumeConfirmationEvent(command);

        assertThat(latest.getStatus()).isEqualTo("PENDING");
        assertThat(confirmation.getStatus()).isEqualTo("CONFIRMED");
        ArgumentCaptor<AgentEvent> questionCaptor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventBus).publish(questionCaptor.capture());
        assertThat(questionCaptor.getValue().getType()).isEqualTo("QUESTION");
        AgentTaskPayload resumedPayload =
            objectMapper.readValue(questionCaptor.getValue().getPayload(), AgentTaskPayload.class);
        assertThat(resumedPayload.toSubmitRequest().getToolInput())
            .containsKeys("mcpConfirmation", "mcpPendingToolExecution");
    }

    @Test
    void recoveryRepublishesPersistedUnconsumedConfirmationCommand() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        TaskConfirmRepository confirmationRepository = mock(TaskConfirmRepository.class);
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        AgentTaskLatestEntity latest = waitingTask("task-confirm-recovery");
        TaskConfirmEntity confirmation = waitingConfirmation(latest.getTaskId());
        AgentEvent command = AgentEvent.builder()
            .taskId(latest.getTaskId())
            .tenantId(latest.getTenantId())
            .userId(latest.getUserId())
            .agentId(latest.getAgentId())
            .sessionId(latest.getSessionId())
            .type("CONFIRMATION")
            .status("PENDING")
            .payload(objectMapper.writeValueAsString(new AgentTaskSubmitRequest()))
            .build();
        when(latestRepository.findByStatusInOrderByCreateTimeAsc(any())).thenReturn(List.of(latest));
        when(confirmationRepository.findTopByTaskIdOrderByCreatedAtDesc(latest.getTaskId()))
            .thenReturn(Optional.of(confirmation));
        when(eventStore.listByTask(
            latest.getTenantId(), latest.getSessionId(), latest.getTaskId(), Integer.MAX_VALUE))
            .thenReturn(List.of(command));
        AgentTaskService service = taskService(
            eventBus, eventStore, latestRepository, confirmationRepository, objectMapper);

        int recovered = service.recoverActiveTasks();

        assertThat(recovered).isZero();
        verify(eventBus).publishConfirmation(command);
        verify(eventBus, never()).publish(any(AgentEvent.class));
    }

    @Test
    void recoveryMarksTaskWithMissingQuestionEventFailedWithoutAbortingBatch() {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-missing-question");
        task.setTenantId("tenant-1");
        task.setUserId("user-1");
        task.setAgentId("general");
        task.setSessionId("session-1");
        task.setStatus("WAIT_MODEL");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        when(latestRepository.findByStatusInOrderByCreateTimeAsc(any())).thenReturn(List.of(task));
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.findFirstByTaskAndType(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION"))
            .thenReturn(Optional.empty());
        when(eventStore.nextSequence(task.getTenantId(), task.getSessionId(), task.getTaskId())).thenReturn(1L);
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            new ObjectMapper(),
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );

        int recovered = service.recoverActiveTasks();

        assertThat(recovered).isZero();
        assertThat(task.getStatus()).isEqualTo("FAILED");
        assertThat(task.getErrorMessage()).contains("Question payload not found", task.getTaskId());
        ArgumentCaptor<AgentEvent> eventCaptor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventStore).save(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getStatus()).isEqualTo("FAILED");
        assertThat(eventCaptor.getValue().getPayload()).contains("TASK_RECOVERY_PAYLOAD_INVALID");
    }

    @Test
    void recoveryRebuildsLegacyQuestionEventFromRelationalSnapshot() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-legacy-recovery");
        task.setTenantId("tenant-1");
        task.setUserId("user-1");
        task.setAgentId("general");
        task.setSessionId("session-1");
        task.setQuestion("发送今日市场分析邮件");
        task.setStatus("WAIT_MODEL");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        when(latestRepository.findByStatusInOrderByCreateTimeAsc(any())).thenReturn(List.of(task));
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.findFirstByTaskAndType(
            task.getTenantId(), task.getSessionId(), task.getTaskId(), "QUESTION"))
            .thenReturn(Optional.empty());
        when(eventStore.nextSequence(task.getTenantId(), task.getSessionId(), task.getTaskId())).thenReturn(1L);
        ObjectMapper objectMapper = new ObjectMapper();
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );

        int recovered = service.recoverActiveTasks();

        assertThat(recovered).isEqualTo(1);
        assertThat(task.getStatus()).isEqualTo("PENDING");
        assertThat(task.getRequestPayloadJson()).isNotBlank();
        ArgumentCaptor<AgentEvent> published = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventBus).publish(published.capture());
        AgentTaskPayload payload = objectMapper.readValue(published.getValue().getPayload(), AgentTaskPayload.class);
        assertThat(payload.getRequest().getQuery()).isEqualTo(task.getQuestion());
        assertThat(payload.getRequest().getSkillId()).isEqualTo(task.getAgentId());
        assertThat(published.getValue().getType()).isEqualTo("QUESTION");
    }

    @Test
    void finalAnswerReadsCompleteModelAnswerInsteadOfLatestSummary() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-complete-answer");
        task.setTenantId("tenant-1");
        task.setUserId("user-1");
        task.setAgentId("general");
        task.setSessionId("session-1");
        task.setStatus("SUCCESS");
        task.setAnswerSummary("只有五百字的摘要");
        String fullAnswer = "# 今日市场热点分析\n\n" + "完整模型回答。".repeat(800);
        ObjectMapper objectMapper = new ObjectMapper();
        AgentEvent complete = AgentEvent.builder()
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("COMPLETE")
            .status("SUCCESS")
            .payload(objectMapper.writeValueAsString(
                java.util.Map.of("uiResponse", java.util.Map.of("answer", fullAnswer))))
            .build();
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE))
            .thenReturn(List.of(complete));
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );

        Optional<String> answer = service.finalAnswer(task.getTenantId(), task.getTaskId());

        assertThat(answer).contains(fullAnswer);
        assertThat(answer.orElseThrow()).hasSize(fullAnswer.length());
    }

    @Test
    void finalNotificationUsesPersistedFullAnswerAndReferencesWhenEventsAreUnavailable() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-persisted-notification");
        task.setTenantId("tenant-1");
        task.setUserId("user-1");
        task.setAgentId("general");
        task.setSessionId("session-1");
        task.setStatus("SUCCESS");
        String fullAnswer = "# 今日市场热点分析\n\n" + "完整模型回答。".repeat(800);
        ObjectMapper objectMapper = new ObjectMapper();
        task.setAnswerSummary(fullAnswer);
        task.setFinalNotificationJson(objectMapper.writeValueAsString(Map.of(
            "answer", fullAnswer,
            "references", List.of(Map.of(
                "title", "交易所公告",
                "url", "https://example.com/notice/1"
            ))
        )));
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE))
            .thenReturn(List.of());
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );

        AgentTaskService.AgentNotificationContent content = service
            .finalNotificationContent(task.getTenantId(), task.getTaskId())
            .orElseThrow();

        assertThat(content.answer()).isEqualTo(fullAnswer);
        assertThat(content.references()).hasSize(1);
        assertThat(content.references().get(0))
            .containsEntry("title", "交易所公告")
            .containsEntry("url", "https://example.com/notice/1");
    }

    @Test
    void finalNotificationHydratesExternalizedFullAnswerAndReferences() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository latestRepository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-artifact-notification");
        task.setTenantId("tenant-1");
        task.setUserId("user-1");
        task.setAgentId("db-ops");
        task.setSessionId("session-1");
        task.setStatus("SUCCESS");
        ObjectMapper objectMapper = new ObjectMapper();
        String preview = "报告预览";
        String fullAnswer = "# 数据库健康报告\n\n" + "完整分析。".repeat(1_000);
        AgentEvent complete = AgentEvent.builder()
            .taskId(task.getTaskId())
            .tenantId(task.getTenantId())
            .userId(task.getUserId())
            .agentId(task.getAgentId())
            .sessionId(task.getSessionId())
            .type("COMPLETE")
            .status("SUCCESS")
            .payload(objectMapper.writeValueAsString(Map.of(
                "answer", preview,
                "citations", List.of(),
                "uiArtifact", Map.of("artifactId", "ui-report-1"),
                "uiResponse", Map.of(
                    "answer", preview,
                    "citations", List.of(),
                    "uiArtifact", Map.of("artifactId", "ui-report-1")))))
            .build();
        when(latestRepository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventStore.listByTask(task.getTenantId(), task.getSessionId(), task.getTaskId(), Integer.MAX_VALUE))
            .thenReturn(List.of(complete));
        UiArtifactService uiArtifactService = mock(UiArtifactService.class);
        when(uiArtifactService.resource(task.getTenantId(), "ui-report-1", "answer"))
            .thenReturn(Optional.of(fullAnswer));
        when(uiArtifactService.resource(task.getTenantId(), "ui-report-1", "visual-report"))
            .thenReturn(Optional.of(Map.of("htmlReport", Map.of(
                "schemaVersion", "runtime_html_report.v1", "entryFileId", "report-file",
                "entryPath", "output/report.html", "taskId", "native-task", "runId", "native-run"))));
        when(uiArtifactService.resource(task.getTenantId(), "ui-report-1", "citations"))
            .thenReturn(Optional.of(List.of(Map.of(
                "sourceRef", "ORACLE_INSTANCE_STATUS#chunk-1",
                "title", "ORACLE_INSTANCE_STATUS",
                "text", "实例状态 OPEN"))));
        AgentTaskService service = new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        Field artifactField = AgentTaskService.class.getDeclaredField("uiArtifactService");
        artifactField.setAccessible(true);
        artifactField.set(service, uiArtifactService);

        AgentTaskService.AgentNotificationContent content = service
            .finalNotificationContent(task.getTenantId(), task.getTaskId())
            .orElseThrow();

        assertThat(content.answer()).isEqualTo(fullAnswer);
        assertThat(content.reportArchive()).isEqualTo(
            new AgentTaskService.AgentReportArchive("report-file", "native-task", "native-run", "output/report.html"));
        assertThat(content.references()).singleElement()
            .satisfies(reference -> assertThat(reference)
                .containsEntry("sourceRef", "ORACLE_INSTANCE_STATUS#chunk-1")
                .containsEntry("title", "ORACLE_INSTANCE_STATUS"));
    }

    @Test
    void cleanDisplayAnswerPreservesSqlCodeFence() {
        String answer = """
            ## JDBC SQL 案例

            ```sql
            CREATE TABLE MyUserTable (
              id BIGINT,
              name STRING
            ) WITH (
              'connector' = 'jdbc',
              'url' = 'jdbc:mysql://localhost:3306/mydatabase'
            );
            ```

            来源：[doc://jdbc#chunk=2]
            """;

        String cleaned = AgentTaskService.cleanDisplayAnswer(answer);

        assertThat(cleaned)
            .contains("```sql")
            .contains("CREATE TABLE MyUserTable")
            .contains("'connector' = 'jdbc'")
            .contains("来源：[doc://jdbc#chunk=2]");
    }

    @Test
    void cleanDisplayAnswerStillRemovesJsonProtocolFence() {
        String answer = """
            ## 结果

            ```json
            {"uiResponse":{"answer":"internal"}}
            ```

            可展示内容
            """;

        String cleaned = AgentTaskService.cleanDisplayAnswer(answer);

        assertThat(cleaned)
            .contains("可展示内容")
            .doesNotContain("uiResponse")
            .doesNotContain("```json");
    }

    @Test
    void cleanDisplayAnswerDoesNotTruncateLongUserFacingAnswer() {
        String answer = "# 客户全景分析报告\n\n" + "完整分析段落。".repeat(1200);

        String cleaned = AgentTaskService.cleanDisplayAnswer(answer);

        assertThat(cleaned)
            .isEqualTo(answer)
            .hasSize(answer.length())
            .doesNotContain("truncated");
    }

    @Test
    void cleanDisplayAnswerRemovesInternalEvidenceMarkers() {
        String answer = """
            # 客户交易分析

            - 总资产 847,174.25 元 [evidence: tool://mcp_chatchat_mcp_server_api_template_execute#result=3/child=1, tool://mcp_chatchat_mcp_server_api_template_execute#result=3/child=2]。
            - 当日交易活跃 [EVIDENCE: tool://api_template_execute#result=4]，但正文应保留。
            """;

        String cleaned = AgentTaskService.cleanDisplayAnswer(answer);

        assertThat(cleaned)
            .contains("总资产 847,174.25 元。")
            .contains("当日交易活跃，但正文应保留。")
            .doesNotContainIgnoringCase("[evidence:")
            .doesNotContain("tool://");
    }

    @Test
    void compileExecutionResultPreservesLongReportBeforeArtifactExternalization() throws Exception {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        String fullAnswer = "# Complete report\n\n"
            + "| security | market value | profit |\n|---|---:|---:|\n| 600000 | 100.00 | +1.00 |\n".repeat(180)
            + "\nREPORT_TAIL_MARKER";
        assertThat(fullAnswer.length()).isGreaterThan(8_000);
        InteractionResponse response = InteractionResponse.builder().answer(fullAnswer).build();
        Method compile = AgentTaskService.class.getDeclaredMethod("compileExecutionResult", InteractionResponse.class);
        compile.setAccessible(true);

        Object contract = compile.invoke(service, response);
        Method answerSummary = contract.getClass().getDeclaredMethod("answerSummary");
        answerSummary.setAccessible(true);

        assertThat(answerSummary.invoke(contract))
            .isEqualTo(fullAnswer)
            .asString()
            .endsWith("REPORT_TAIL_MARKER");
    }

    @Test
    void citationsRecoverReadableLinksFromSuccessfulWebSearchTrace() {
        ObjectMapper objectMapper = new ObjectMapper();
        AgentTaskService service = new AgentTaskService(
            mock(AgentEventBus.class),
            mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class),
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        InteractionResponse response = InteractionResponse.builder()
            .toolTraces(List.of(InteractionToolTrace.builder()
                .toolName("mcp_chatchat_mcp_server_web_search")
                .success(true)
                .output("""
                    {
                      "reference_urls": ["https://example.com/news/2", "https://example.com/news/1"],
                      "results": [
                        {
                          "title": "第一条资讯",
                          "url": "https://example.com/news/1",
                          "sourceName": "示例财经",
                          "publishTime": "2026-07-20T10:00:00+08:00",
                          "snippet": "第一条摘要"
                        },
                        {
                          "title": "第二条资讯",
                          "sourceUrl": "https://example.com/news/2",
                          "evidence": {"sourceName": "交易所", "publishTime": "2026-07-20"}
                        }
                      ]
                    }
                    """)
                .build()))
            .build();

        List<Map<String, Object>> citations = service.citations(response, Map.of());

        assertThat(citations).hasSize(2);
        assertThat(citations.get(0))
            .containsEntry("rank", 1)
            .containsEntry("title", "第二条资讯")
            .containsEntry("publisher", "交易所")
            .containsEntry("url", "https://example.com/news/2");
        assertThat(citations.get(1))
            .containsEntry("rank", 2)
            .containsEntry("publisher", "示例财经")
            .containsEntry("publishDate", "2026-07-20T10:00:00+08:00")
            .containsEntry("url", "https://example.com/news/1");
    }

    @Test
    void citationsRecoverAttachedDomainKnowledgeFromDurableRuntimeMetadata() {
        AgentTaskService service = taskService(
            mock(AgentEventBus.class), mock(AgentEventStore.class), mock(AgentTaskLatestRepository.class),
            mock(TaskConfirmRepository.class), new ObjectMapper());
        InteractionResponse response = InteractionResponse.builder()
            .metadata(Map.of("domainKnowledgeContext", Map.of(
                "used", true,
                "sources", List.of(Map.of(
                    "documentId", "doc-risk-policy",
                    "documentName", "风险分析规范",
                    "section", "持仓口径",
                    "version", "v1",
                    "citation", "风险分析规范 / 持仓口径")))))
            .build();

        List<Map<String, Object>> citations = service.citations(response, Map.of());

        assertThat(citations).hasSize(1);
        assertThat(citations.get(0))
            .containsEntry("sourceRef", "doc-risk-policy")
            .containsEntry("title", "风险分析规范")
            .containsEntry("section", "持仓口径")
            .containsEntry("version", "v1");
    }

    @Test
    void citationsRecoverLinksFromNestedMcpStructuredContentAndEvidenceChunks() {
        ObjectMapper objectMapper = new ObjectMapper();
        AgentTaskService service = new AgentTaskService(
            mock(AgentEventBus.class),
            mock(AgentEventStore.class),
            mock(AgentTaskLatestRepository.class),
            mock(InteractionOrchestrationService.class),
            objectMapper,
            new AgentTaskProperties(),
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            mock(TaskConfirmRepository.class),
            mock(InterpretationPlanStore.class),
            mock(ThreadPoolTaskExecutor.class)
        );
        InteractionResponse response = InteractionResponse.builder()
            .toolTraces(List.of(InteractionToolTrace.builder()
                .toolName("mcp_chatchat_mcp_server_web_search")
                .success(true)
                .output("""
                    {
                      "structuredContent": {
                        "data": {
                          "reference_urls": ["https://www.sse.com.cn/market/view/", "https://www.cls.cn/detail/1"],
                          "evidence_chunks": [
                            {
                              "title": "上交所市场总貌",
                              "citation": {"url": "https://www.sse.com.cn/market/view/", "publisher": "上交所"},
                              "snippet": "市场统计"
                            },
                            {
                              "title": "市场新闻",
                              "url": "https://www.cls.cn/detail/1",
                              "sourceName": "财联社"
                            }
                          ]
                        }
                      }
                    }
                    """)
                .build()))
            .build();

        List<Map<String, Object>> citations = service.citations(response, Map.of());

        assertThat(citations).hasSize(2);
        assertThat(citations.get(0))
            .containsEntry("rank", 1)
            .containsEntry("title", "上交所市场总貌")
            .containsEntry("publisher", "上交所")
            .containsEntry("url", "https://www.sse.com.cn/market/view/");
        assertThat(citations.get(1))
            .containsEntry("rank", 2)
            .containsEntry("publisher", "财联社")
            .containsEntry("url", "https://www.cls.cn/detail/1");
    }

    private AgentTaskService taskService(AgentEventBus eventBus,
                                         AgentEventStore eventStore,
                                         AgentTaskLatestRepository latestRepository,
                                         TaskConfirmRepository confirmationRepository,
                                         ObjectMapper objectMapper) {
        return taskService(eventBus, eventStore, latestRepository, confirmationRepository, objectMapper,
            new AgentTaskProperties(), mock(ThreadPoolTaskExecutor.class));
    }

    private AgentTaskService taskService(AgentEventBus eventBus, AgentEventStore eventStore,
                                         AgentTaskLatestRepository latestRepository,
                                         TaskConfirmRepository confirmationRepository,
                                         ObjectMapper objectMapper, AgentTaskProperties taskProperties,
                                         ThreadPoolTaskExecutor executor) {
        return new AgentTaskService(
            eventBus,
            eventStore,
            latestRepository,
            mock(InteractionOrchestrationService.class),
            objectMapper,
            taskProperties,
            mock(ToolRuntimeService.class),
            mock(AgentRuntime.class),
            mock(AgentTaskCancellationRegistry.class),
            mock(AgentLearningService.class),
            confirmationRepository,
            mock(InterpretationPlanStore.class),
            executor
        );
    }

    @Test
    void pollResultSkipsQueuedRuntimeEventsAndReturnsAnswer() throws Exception {
        AgentEventBus eventBus = mock(AgentEventBus.class);
        AgentEventStore eventStore = mock(AgentEventStore.class);
        AgentTaskLatestRepository repository = mock(AgentTaskLatestRepository.class);
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-result-filter");
        task.setTenantId("tenant-1");
        task.setSessionId("session-1");
        task.setStatus("SUCCESS");
        AgentEvent runtimeStarted = AgentEvent.builder()
            .taskId(task.getTaskId()).type("RUNTIME_STARTED").status("RUNNING").build();
        AgentEvent answer = AgentEvent.builder()
            .taskId(task.getTaskId()).type("ANSWER").status("SUCCESS")
            .payload("{\"answer\":\"final\"}").build();
        when(repository.findById(task.getTaskId())).thenReturn(Optional.of(task));
        when(eventBus.pollResult(org.mockito.ArgumentMatchers.eq(task.getTaskId()), anyLong(),
            org.mockito.ArgumentMatchers.eq(TimeUnit.MILLISECONDS)))
            .thenReturn(runtimeStarted, answer);
        AgentTaskService service = taskService(
            eventBus, eventStore, repository, mock(TaskConfirmRepository.class), new ObjectMapper());

        Optional<AgentEvent> result = service.pollResult("tenant-1", task.getTaskId(), 1000);

        assertThat(result).contains(answer);
        verify(eventBus, times(2)).pollResult(
            org.mockito.ArgumentMatchers.eq(task.getTaskId()), anyLong(),
            org.mockito.ArgumentMatchers.eq(TimeUnit.MILLISECONDS));
    }

    private AgentTaskSubmitRequest idempotentRequest(String key, String query) {
        AgentTaskSubmitRequest request = new AgentTaskSubmitRequest();
        request.setTenantId("tenant-1");
        request.setUserId("user-1");
        request.setAgentId("general");
        request.setSessionId("session-1");
        request.setIdempotencyKey(key);
        request.setQuery(query);
        return request;
    }

    private AgentTaskLatestEntity taskFor(AgentTaskSubmitRequest request) {
        AgentTaskLatestEntity task = new AgentTaskLatestEntity();
        task.setTaskId("task-" + request.getIdempotencyKey());
        task.setTenantId(request.getTenantId());
        task.setUserId(request.getUserId());
        task.setAgentId(request.getAgentId());
        task.setSessionId(request.getSessionId());
        task.setIdempotencyKey(request.getIdempotencyKey());
        task.setQuestion(request.getQuery());
        task.setStatus("PENDING");
        task.setCreateTime(Instant.now());
        task.setUpdateTime(Instant.now());
        return task;
    }

    private AgentTaskLatestEntity waitingTask(String taskId) {
        AgentTaskLatestEntity latest = new AgentTaskLatestEntity();
        latest.setTaskId(taskId);
        latest.setTenantId("tenant-1");
        latest.setUserId("user-1");
        latest.setAgentId("sql-agent");
        latest.setSessionId("session-1");
        latest.setStatus("WAIT_CONFIRMATION");
        latest.setQuestion("execute pending tool");
        latest.setCreateTime(Instant.now());
        latest.setUpdateTime(Instant.now());
        return latest;
    }

    private TaskConfirmEntity waitingConfirmation(String taskId) {
        TaskConfirmEntity confirmation = new TaskConfirmEntity();
        confirmation.setId("confirm-" + taskId);
        confirmation.setTaskId(taskId);
        confirmation.setStatus("WAITING_CONFIRM");
        confirmation.setExpiredAt(Instant.now().plusSeconds(600));
        return confirmation;
    }
}
