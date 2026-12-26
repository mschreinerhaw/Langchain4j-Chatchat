package com.chatchat.api.model;

import com.chatchat.agents.runtime.coding.CodingTaskAccess.Action;
import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.api.runtime.coding.nativecline.NativeActivityProgress;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "chatchat.runtime.coding.unified.enabled", havingValue = "true")
final class NativeModelCompatibilityProbe {
    private static final List<String> UNMEASURED = List.of("schema", "dag", "nativeTools", "multiTools",
        "toolContinuation", "longContext", "codeGeneration", "codeRepair", "streaming", "reportDelivery", "taskRecovery");
    private static final String RESULT = "compatibility.json";

    private final PlatformModelCatalogService catalog;
    private final NativeCodingTasks coding;
    private final DurableCodingTaskService journal;
    private final CodingInvocationContext identity;
    private final UserAssetService assets;
    private final ObjectAccessService access;
    private final EnterpriseAdminService enterprise;
    private final ObjectMapper json;

    NativeModelCompatibilityProbe(PlatformModelCatalogService catalog, NativeCodingTasks coding, DurableCodingTaskService journal,
            CodingInvocationContext identity, UserAssetService assets, ObjectAccessService access,
            EnterpriseAdminService enterprise, ObjectMapper json) {
        this.catalog = catalog;
        this.coding = coding;
        this.journal = journal;
        this.identity = identity;
        this.assets = assets;
        this.access = access;
        this.enterprise = enterprise;
        this.json = json;
    }

    private final NativeActivityProgress activity = new NativeActivityProgress();

    private UserAssetService.Owner requireOwner(HttpServletRequest request) {
        String tenant = access.tenant(request);
        String user = access.user(request);
        if (tenant == null || user == null || !enterprise.hasPermission(user, "platform:models:manage")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Model configuration permission required");
        }
        return new UserAssetService.Owner(tenant, user);
    }

    List<Map<String, Object>> progress(HttpServletRequest request, String progressId) {
        return activity.read(requireOwner(request), progressId);
    }

    JsonNode run(HttpServletRequest request, String model) {
        var owner = requireOwner(request);
        long publication = catalog.capabilityPublicationVersion(model);
        var connection = catalog.resolveChatModel(model);
        if (connection == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "已启用的发布模型不存在");
        String challenge = UUID.randomUUID().toString();
        String run = "model-compatibility-" + challenge;
        var scope = new KernelDataScope(owner.tenant(), owner.user(), run, null, run, null, Map.of());
        return identity.as(scope, Set.of(Action.READ, Action.SUBMIT, Action.STOP), () -> {
            boolean openCode = coding.usesOpenCode(model);
            String objective = "Write output/" + (openCode ? "result/" : "") + RESULT
                + " with one JSON object containing exactly the challenge field. Its value is the string " + challenge
                + (openCode ? ". Verify the file, then finish the turn. The runtime collects the RESULT automatically."
                    : ". Submit the file as the RESULT and finish with submit_and_exit.");
            String progressId = request.getParameter("progressId");
            var window = new NativeActivityProgress.Window();
            var detach = activity.attach(owner, progressId, window);
            Map<String, Object> delivery;
            NativeCodingTasks.Submitted submitted;
            try {
                submitted = coding.submit(scope, "compatibility", List.of(), objective, model, List.of("RESULT"), Map.of());
                delivery = progressId != null && openCode
                    ? coding.await(scope, submitted.taskId(), Thread.currentThread()::isInterrupted, window::observe)
                    : coding.await(scope, submitted.taskId(), Thread.currentThread()::isInterrupted);
            } finally {
                detach.run();
            }
            var outcome = coding.get(scope, submitted.taskId());
            var usage = outcome.usage();
            var measured = usage.consumed();
            var receipts = journal.nativeTelemetry(scope, submitted.taskId(), "model");
            var responses = receipts.stream().filter(NativeModelCompatibilityProbe::successfulProviderResponse).toList();
            boolean answered = !responses.isEmpty() && !outcome.executionControl().reconciliationRequired();
            boolean providerMeteringComplete = answered && responses.size() == receipts.size()
                && responses.stream().allMatch(receipt -> "COMPLETE".equals(receipt.path("usageStatus").asText())
                    && receipt.path("usage").path("totalTokens").canConvertToLong());
            var value = json.createObjectNode().put("contractVersion", "model_compatibility.v1")
                .put("source", openCode ? "OPENCODE_NATIVE" : "CLINE_NATIVE").put("model", model).put("providerModel", connection.providerModelName())
                .put("publicationVersion", publication).put("testedAt", Instant.now().toString())
                .put("taskId", submitted.taskId()).put("taskStatus", outcome.status().name());
            if (outcome.reasonCode() != null) value.put("reasonCode", outcome.reasonCode().name());
            value.putObject("usage").put("modelCalls", measured.modelCalls())
                .put("modelTokens", measured.modelTokens()).put("meteringComplete", usage.meteringComplete())
                .put("successfulProviderResponses", responses.size())
                .put("providerMeteringComplete", providerMeteringComplete);
            var capabilities = value.putObject("capabilities");
            var chat = capabilities.putObject("chat").put("status", answered ? "PASS" : "ERROR");
            if (providerMeteringComplete) {
                chat.put("providerTokens", responses.stream().mapToLong(receipt -> receipt.path("usage").path("totalTokens").asLong()).sum());
            }
            if (outcome.startedAt() != null && outcome.endedAt() != null) {
                chat.put("elapsedMs", Duration.between(outcome.startedAt(), outcome.endedAt()).toMillis());
            }
            String resultStatus = !answered ? "UNVERIFIED"
                : verifiesChallenge(scope, submitted.taskId(), outcome, delivery, challenge) ? "PASS" : "FAIL";
            capabilities.putObject("json").put("status", resultStatus)
                .put("detail", "JSON artifact verification through " + (openCode ? "OpenCode" : "Native Cline"));
            UNMEASURED.forEach(key -> capabilities.putObject(key).put("status", "UNVERIFIED"));
            catalog.saveCapabilityProfile(model, publication, value.toString());
            return value;
        });
    }

    private static boolean successfulProviderResponse(JsonNode receipt) {
        int status = receipt.path("httpStatus").asInt();
        return "model.request.completed".equals(receipt.path("eventType").asText())
            && receipt.path("providerDispatched").asBoolean(false) && status >= 200 && status < 300
            && !receipt.hasNonNull("errorCode");
    }

    private boolean verifiesChallenge(KernelDataScope scope, String task, CodingTaskOutcome outcome,
            Map<String, Object> delivery, String challenge) {
        if (outcome.status() != CodingTaskOutcome.Status.COMPLETED || outcome.evidenceBundleRef() == null
                || !(delivery.get("artifacts") instanceof List<?> artifacts)) return false;
        var matches = artifacts.stream().filter(UserAssetService.File.class::isInstance)
            .map(UserAssetService.File.class::cast).filter(file -> RESULT.equals(file.fileName())).toList();
        if (matches.size() != 1 || matches.get(0).size() > 1024) return false;
        try {
            var file = matches.get(0);
            byte[] data = assets.readTask(scope, task, file.id());
            if (file.size() != data.length || !file.sha256().equals(UserAssetService.hash(data))) return false;
            var artifact = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(data);
            return artifact.isObject() && artifact.size() == 1 && challenge.equals(artifact.path("challenge").textValue());
        } catch (IOException invalid) {
            return false;
        }
    }
}
