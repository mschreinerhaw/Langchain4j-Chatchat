package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import com.chatchat.common.runtime.coding.CodingContractException;
import com.chatchat.common.runtime.coding.CodingErrorCode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AnalysisAnswerFallbackTest {
    private final DirectModelGateway gateway = mock(DirectModelGateway.class);
    private final ModelResourceRegistry models = mock(ModelResourceRegistry.class);
    private final AnalysisAnswerFallback service = new AnalysisAnswerFallback(gateway, models);
    private final InteractionRequest request = InteractionRequest.builder().userId("user-a").tenantId("tenant-a")
        .query("Analyze holdings").build();
    private final InteractionContext context = InteractionContext.builder().requestId("request-a")
        .conversationId("conversation-a").build();

    @Test
    void triesDefaultThenAnotherPublishedModelAndPreservesOriginalFailure() {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(models.selectableChatModels()).thenReturn(List.of("default-model", "other-model", "third-model"));
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenAnswer(call -> {
            InteractionRequest input = call.getArgument(0);
            input.getModelProgressObserver().accept(Map.of("phase", "REQUEST_SENT"));
            if ("default-model".equals(input.getModelName())) throw new DirectModelGateway.Unavailable("Unavailable");
            return new DirectModelGateway.Reply(null, InteractionResponse.builder().answer("A holdings export is needed.").build(),
                Map.of("usage", Map.of("totalTokens", 21L)));
        });

        var original = failed("NATIVE_ANALYSIS_DELIVERY_FAILED", Map.of("nativeAnalysisSettled", true));
        var result = service.recover(request, context, request.getQuery(), original, null);
        assertThat(result.getAnswer()).contains("A holdings export is needed.");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalStatus=FAILED", "requestCount=2", "model=other-model", "totalTokens=21");
        assertThat(service.recover(request, context, request.getQuery(), result, null)).isSameAs(result);

        var inputs = ArgumentCaptor.forClass(InteractionRequest.class);
        verify(gateway, org.mockito.Mockito.times(2)).submitFallback(inputs.capture(), any(), any(), anyInt());
        assertThat(inputs.getAllValues()).extracting(InteractionRequest::getModelName)
            .containsExactly("default-model", "other-model");
    }

    @Test
    void recoversFromTypedNativeAdmissionFailureButNotAnUnrelated503() {
        var unavailable = new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Native engine unavailable",
            new CodingContractException(CodingErrorCode.ADAPTER_UNAVAILABLE, "Native engine unavailable"));
        var unrelated = new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Unknown execution state");
        assertThatThrownBy(() -> service.recover(request, context, request.getQuery(), null, unrelated)).isSameAs(unrelated);
        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("A report upload is needed.").build(), Map.of()));
        var result = service.recover(request, context, request.getQuery(), null, unavailable);
        assertThat(result.getAnswer()).contains("A report upload is needed.");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalStatus=FAILED", "originalReason=ADAPTER_UNAVAILABLE", "triggerStage=WORKER_STARTUP");
    }

    @Test
    void noEvidenceFromAnAuthorizedQueryStillReceivesALimitedAnswer() {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("Provide the exact authorized instance name to check its health.").build(), Map.of()));
        var result = service.recover(request, context, request.getQuery(), failed("no_evidence", Map.of()), null);
        assertThat(result.getAnswer()).contains("Provide the exact authorized instance name");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalStatus=FAILED", "triggerCode=NO_EVIDENCE", "triggerStage=DATA_ACQUISITION", "userAnswerStatus=DELIVERED");
        verify(gateway).submitFallback(any(), any(), any(), anyInt());
    }

    @Test
    void recoversTheVerifiedAssetMismatchWithoutReplayingQueriesOrRequestingAModel() {
        var evidence = Map.of("schemaVersion", "runtime_os.data_supply.v1", "status", "EXECUTION_FAILED",
            "businessDataAvailable", false, "rowCount", 0, "failures", List.of(
                Map.of("code", "TARGET_NOT_FOUND", "mcpDiscoverySucceeded", true)));
        var result = service.recover(request, context, request.getQuery(),
            failed("NO_EVIDENCE", Map.of("dataSupply", evidence)), null);

        assertThat(result.getAnswer()).contains("未匹配到目标", "未执行该目标的业务查询", "已获授权且绑定该资产的助手")
            .doesNotContain("0 行", "TARGET_NOT_FOUND");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalStatus=FAILED", "triggerCode=NO_EVIDENCE", "state=DETERMINISTIC_SUMMARY",
                "selectionFailureCodes=[TARGET_NOT_FOUND]", "userAnswerStatus=DELIVERED", "requestCount=0");
        verifyNoInteractions(gateway, models);
    }

    @Test
    void aPersistedLegacyProtocolFailureUsesTheSameRecoveryPathAfterWorkflowProjection() {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("Only verified evidence can support this analysis.").build(), Map.of()));
        var original = InteractionResponse.builder().answer("CLINE_EVIDENCE_ANALYSIS_REQUIRED")
            .metadata(Map.of("agent", Map.of("publicStatus", "FAILED", "stopReason", "failed",
                "runtimeExecutionFailed", true, "errorMessage", "CLINE_EVIDENCE_ANALYSIS_REQUIRED"))).build();
        CapabilityWorkflowRuntime.normalizeOutcome(original);

        var recovered = service.recover(request, context, request.getQuery(), original, null);

        assertThat(recovered.getAnswer()).contains("Only verified evidence").doesNotContain("CLINE_EVIDENCE_ANALYSIS_REQUIRED");
        assertThat(recovered.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalStatus=FAILED", "triggerCode=EVIDENCE_ANALYSIS_REQUIRED",
                "triggerStage=EVIDENCE_HANDOFF", "userAnswerStatus=DELIVERED");
        verify(gateway).submitFallback(any(), any(), any(), anyInt());
    }

    @Test
    void refusesProtocolFallbackWhenTheUnderlyingFailureWasDeniedOrStillUnsettled() {
        var denied = failed("EVIDENCE_ANALYSIS_REQUIRED", Map.of("errorCode", "AUTHORIZATION_DENIED"));
        var unknown = failed("EVIDENCE_ANALYSIS_REQUIRED", Map.of("nativeAnalysisSettled", false));
        var unreconciled = failed("EVIDENCE_ANALYSIS_REQUIRED", Map.of("primaryCodingReceipt",
            Map.of("reconciliationRequired", true)));
        assertThat(service.recover(request, context, request.getQuery(), denied, null)).isSameAs(denied);
        assertThat(service.recover(request, context, request.getQuery(), unknown, null)).isSameAs(unknown);
        assertThat(service.recover(request, context, request.getQuery(), unreconciled, null)).isSameAs(unreconciled);
        verifyNoInteractions(gateway, models);
    }

    @Test
    void stepByStepRecoversATerminalHandoffButNeverAWaitingReview() {
        request.setCollaborationMode(com.chatchat.agents.runtime.stage.AgentStageReview.CollaborationMode.STEP_BY_STEP);
        var waiting = failed("CODING_ANALYSIS_REQUIRED", Map.of("confirmationRequired", true));
        assertThat(service.recover(request, context, request.getQuery(), waiting, null)).isSameAs(waiting);
        verifyNoInteractions(gateway, models);

        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenThrow(new DirectModelGateway.Unavailable("offline"));
        var stopped = failed("CODING_ANALYSIS_REQUIRED", Map.of("dataSupply", Map.of(
            "schemaVersion", "runtime_os.data_supply.v1", "businessDataAvailable", true,
            "rowCount", 4, "deliveryComplete", false)));
        var recovered = service.recover(request, context, request.getQuery(), stopped, null);

        assertThat(recovered.getAnswer()).contains("4 行记录", "业务指标仍待计算").doesNotContain("CODING_ANALYSIS_REQUIRED");
        assertThat(recovered.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("state=DETERMINISTIC_SUMMARY", "originalStatus=FAILED", "userAnswerStatus=DELIVERED");
    }

    @Test
    void doesNotTreatMissingAuthorizationOrPendingConfirmationAsARecoverablePlanningFailure() {
        var denied = failed("AUTHORIZATION_REQUIRED", Map.of("planningAdmissionFailed", true));
        assertThat(service.recover(request, context, request.getQuery(), denied, null)).isSameAs(denied);
        var waiting = failed("PLANNER_RESPONSE_INCOMPLETE", Map.of("planningAdmissionFailed", true));
        var metadata = new java.util.LinkedHashMap<>(waiting.getMetadata());
        metadata.put("confirmationRequired", true);
        waiting.setMetadata(metadata);
        assertThat(service.recover(request, context, request.getQuery(), waiting, null)).isSameAs(waiting);
        verifyNoInteractions(gateway, models);
    }

    @Test
    void keepsPublishedFinalAnswerWithoutStartingAModel() {
        var original = failed("NATIVE_ANALYSIS_DELIVERY_FAILED", Map.of(
            "nativeAnalysisSettled", true, "modelAnalysisProtocol", "model_native_analysis.v2",
            "modelOutput", Map.of("author", "MODEL", "type", "FINAL"), "publicationState", "DELIVERED",
            "modelDecision", Map.of("action", "COMPLETE")));
        var result = service.recover(request, context, request.getQuery(), original, null);
        assertThat(result.getAnswer()).isEqualTo("Original report");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("PUBLISHED_NATIVE_ANSWER", "requestCount=0");
        verifyNoInteractions(gateway, models);
    }

    @Test
    void doesNotRecoverCancelledDeniedOrUnreconciledExecution() {
        var denied = new CodingContractException(CodingErrorCode.AUTHORIZATION_DENIED, "Operation rejected");
        assertThatThrownBy(() -> service.recover(request, context, request.getQuery(), null, denied)).isSameAs(denied);
        var pending = failed("NATIVE_ANALYSIS_DELIVERY_FAILED", Map.of("nativeAnalysisSettled", false));
        assertThat(service.recover(request, context, request.getQuery(), pending, null)).isSameAs(pending);
        request.setToolInput(Map.of("__agentCancellation", (BooleanSupplier) () -> true));
        assertThatThrownBy(() -> service.recover(request, context, request.getQuery(), null,
            new DirectModelGateway.Unavailable("Unavailable"))).isInstanceOf(CancellationException.class);
        verifyNoInteractions(gateway, models);
    }

    @Test
    void presentsServiceUnavailableWhenBothModelAttemptsFail() {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(models.selectableChatModels()).thenReturn(List.of("other-model"));
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenThrow(new DirectModelGateway.Unavailable("private-url"));
        var report = failed("BUSINESS_DATA_UNAVAILABLE", Map.of());
        var result = service.recover(request, context, request.getQuery(), report, null);
        assertThat(result.getAnswer()).contains("请稍后再试").doesNotContain("private-url");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString()).contains("userAnswerStatus=UNAVAILABLE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "NATIVE_PLAN_UNAVAILABLE", "NATIVE_UNAVAILABLE", "INVALID_INTERPRETATION_PLAN", "INVALID_INTERPRETATION",
        "INVALID_INTERPRETATION_OR_CATALOG", "CATALOG_UNAVAILABLE", "CATALOG_SELECTION_UNAVAILABLE", "TEMPLATE_SELECTION_FAILED",
        "TEMPLATE_PARAMETER_EXTRACTION_FAILED", "MCP_UNAVAILABLE", "TIME_BUDGET_EXHAUSTED", "ADAPTER_UNAVAILABLE",
        "OUTPUT_CONTRACT_VIOLATION", "EVIDENCE_COMMIT_FAILED"
    })
    void knownFailuresUseTheSameToolFreePath(String reason) {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("Provide a verified input.").build(), Map.of()));
        var original = failed(reason, Map.of());
        assertThat(service.recover(request, context, request.getQuery(), original, null).getAnswer())
            .contains("Provide a verified input.");
        verify(gateway).submitFallback(any(), any(), any(), anyInt());
    }

    @Test
    void explainsTerminalPlanningFailureInStepModeAndKeepsPendingOrDeniedWorkBlocked() {
        request.setCollaborationMode(com.chatchat.agents.runtime.stage.AgentStageReview.CollaborationMode.STEP_BY_STEP);
        var waiting = failed("NATIVE_UNAVAILABLE", Map.of("planningAdmissionFailed", true, "confirmationRequired", true));
        var denied = failed("NATIVE_UNAVAILABLE", Map.of("planningAdmissionFailed", true, "stopReason", "AUTHORIZATION_DENIED"));
        var unreconciled = failed("NATIVE_UNAVAILABLE", Map.of("planningAdmissionFailed", true, "stopReason", "RECONCILIATION_REQUIRED"));
        assertThat(service.recover(request, context, request.getQuery(), waiting, null)).isSameAs(waiting);
        assertThat(service.recover(request, context, request.getQuery(), denied, null)).isSameAs(denied);
        assertThat(service.recover(request, context, request.getQuery(), unreconciled, null)).isSameAs(unreconciled);
        verifyNoInteractions(gateway, models);

        when(models.defaultChatModel()).thenReturn("default-model");
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("The database observations are missing.").build(), Map.of()));
        var stopped = failed("NATIVE_UNAVAILABLE", Map.of("planningAdmissionFailed", true));
        var result = service.recover(request, context, request.getQuery(), stopped, null);
        assertThat(result.getAnswer()).contains("The database observations are missing.");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("originalReason=NATIVE_UNAVAILABLE", "triggerStage=INTERPRETATION_PLAN", "userAnswerStatus=DELIVERED");
        verify(gateway).submitFallback(any(), any(), any(), anyInt());
    }

    @Test
    void canUseResolvedDefaultIfListingAlternatesFails() {
        when(models.defaultChatModel()).thenReturn("default-model");
        when(models.selectableChatModels()).thenThrow(new IllegalStateException("catalog offline"));
        when(gateway.submitFallback(any(), any(), any(), anyInt())).thenReturn(new DirectModelGateway.Reply(null,
            InteractionResponse.builder().answer("Explain what can be verified.").build(), Map.of()));
        assertThat(service.recover(request, context, request.getQuery(), failed("BUSINESS_DATA_UNAVAILABLE", Map.of()), null)
            .getAnswer()).contains("Explain what can be verified.");
    }

    @Test
    void keepsPermissionDenialInFailedToolReceiptOutOfFallback() {
        var denied = failed("BUSINESS_DATA_UNAVAILABLE", Map.of());
        denied.setToolTraces(List.of(com.chatchat.common.interaction.InteractionToolTrace.builder()
            .errorMessage("权限不足").build()));
        assertThat(service.recover(request, context, request.getQuery(), denied, null)).isSameAs(denied);
        verifyNoInteractions(gateway, models);
    }

    @Test
    void rendersVerifiedCoverageAfterDeadlineWhenModelsAreUnavailable() {
        var supply = Map.of("schemaVersion", "runtime_os.data_supply.v1", "businessDataAvailable", true,
            "rowCount", 17, "deliveryComplete", false);
        var original = failed("TIME_BUDGET_EXHAUSTED", Map.of("dataSupply", supply));
        var result = service.recover(request, context, request.getQuery(), original, null);
        assertThat(result.getAnswer()).contains("17");
        assertThat(result.getMetadata().get(AnalysisAnswerFallback.RECEIPT).toString())
            .contains("userAnswerStatus=DELIVERED");
    }

    private InteractionResponse failed(String reason, Map<String, Object> agent) {
        return InteractionResponse.builder().answer("Original report").metadata(Map.of("agent", agent,
            WorkflowOutcome.METADATA_KEY,
            new WorkflowOutcome(WorkflowOutcome.Type.FAILED, reason, List.of(), List.of(), false))).build();
    }
}
