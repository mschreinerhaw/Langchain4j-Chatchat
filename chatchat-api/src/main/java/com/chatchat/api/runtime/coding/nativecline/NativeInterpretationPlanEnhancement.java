package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.orchestration.AgentOrchestrator;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.runtime.coding.CodingTaskAccess;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.EnumSet;
import java.util.concurrent.CancellationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "chatchat.runtime.coding.unified.enabled", havingValue = "true")
final class NativeInterpretationPlanEnhancement implements InterpretationPlanEnhancementPort, ApplicationRunner {
    private static final int CONTEXT_LINE_CHARS = 1536;
    private final AgentOrchestrator orchestrator;
    private final NativeCodingTasks tasks;
    private final CodingInvocationContext identity;
    private final SiloCodingWorkspaceService workspace;
    private final UserAssetService assets;
    private final Limits limits;

    NativeInterpretationPlanEnhancement(AgentOrchestrator orchestrator, NativeCodingTasks tasks,
            CodingInvocationContext identity, SiloCodingWorkspaceService workspace, UserAssetService assets,
            @Value("${chatchat.runtime.interpretation-plan-enhancement.max-model-calls:8}") long modelCalls,
            @Value("${chatchat.runtime.interpretation-plan-enhancement.max-tokens:96000}") long tokens,
            @Value("${chatchat.runtime.interpretation-plan-enhancement.timeout-ms:180000}") long timeoutMs,
            @Value("${chatchat.runtime.interpretation-plan-enhancement.max-plan-bytes:131072}") int planBytes) {
        this.orchestrator = orchestrator;
        this.tasks = tasks;
        this.identity = identity;
        this.workspace = workspace;
        this.assets = assets;
        this.limits = new Limits(modelCalls, tokens, timeoutMs, planBytes);
    }

    @Override public Limits limits() { return limits; }

    @Override public void run(ApplicationArguments args) {
        orchestrator.setInterpretationPlanEnhancementPort(this);
    }

    @Override public Result enhance(Request request) {
        var scope = request.scope();
        if (scope.tenantId() == null || scope.userId() == null || scope.runId() == null
                || request.model() == null || request.model().isBlank()) {
            return new Result("AUTHENTICATED_SCOPE_REQUIRED", null, null, null, 0, 0);
        }
        byte[] input = readableContext(request.context().toString()).getBytes(StandardCharsets.UTF_8);
        if (input.length > 256 * 1024) return new Result("CONTEXT_TOO_LARGE", null, null, null, 0, 0);
        if (!request.deadline().isAfter(Instant.now())) return new Result("DEADLINE_EXCEEDED", null, null, null, 0, 0);
        return identity.as(scope, EnumSet.of(CodingTaskAccess.Action.READ, CodingTaskAccess.Action.SUBMIT,
            CodingTaskAccess.Action.STOP), () -> execute(request, input));
    }

    // Native read_files truncates long lines and adds line metadata to every
    // line it returns. Pack compact JSON at legal whitespace boundaries.
    static String readableContext(String json) {
        var output = new StringBuilder(json.length());
        int start = 0;
        int boundary = 0;
        for (int i = 0; i < json.length(); i++) {
            char current = json.charAt(i);
            if (current == '"') {
                while (++i < json.length() && json.charAt(i) != '"') {
                    if (json.charAt(i) == '\\') i++;
                }
                continue;
            }
            if (",{}[]:".indexOf(current) < 0) continue;
            int end = i + 1;
            if (end - start > CONTEXT_LINE_CHARS && boundary > start) {
                output.append(json, start, boundary).append('\n');
                start = boundary;
            }
            boundary = end;
            if (end - start >= CONTEXT_LINE_CHARS) {
                output.append(json, start, end).append('\n');
                start = end;
            }
        }
        return output.append(json, start, json.length()).toString();
    }

    private Result execute(Request request, byte[] input) {
        var scope = request.scope();
        if (request.cancelled().getAsBoolean()) throw new CancellationException("Planning cancelled");
        var submitted = tasks.submitInterpretationPlan(scope, request.model(), input, request.deadline(),
            request.maxTokens(), request.limits());
        String taskId = submitted.taskId();
        CodingTaskOutcome outcome;
        try {
            tasks.await(scope, taskId, request.cancelled());
            outcome = tasks.get(scope, taskId);
            if (request.cancelled().getAsBoolean()) throw new CancellationException("Planning cancelled");
        } catch (RuntimeException stopped) {
            try { tasks.cancel(scope, taskId); }
            catch (RuntimeException cancelFailed) { stopped.addSuppressed(cancelFailed); }
            throw stopped;
        }
        if (!outcome.status().terminal()) {
            tasks.cancel(scope, taskId);
            return new Result("NATIVE_DEADLINE_EXCEEDED", taskId, null, null, 0, -1);
        }
        long calls = outcome.usage().consumed().modelCalls();
        long tokens = outcome.usage().meteringComplete() ? outcome.usage().consumed().modelTokens() : -1;
        if (outcome.status() != CodingTaskOutcome.Status.COMPLETED || outcome.cancellationRequested()
                || outcome.executionControl().reconciliationRequired() || outcome.evidenceBundleRef() == null
                || tokens < 0 || tokens > request.maxTokens() || calls < 1 || calls > request.limits().modelCalls()) {
            var reason = outcome.reasonCode();
            return new Result(reason == null ? "NATIVE_DELIVERY_UNVERIFIED" : reason.name(), taskId, null, null, calls, tokens);
        }
        var sealed = workspace.get(scope, taskId);
        if (!"COMPLETED".equals(sealed.status()) || sealed.delivery() == null
                || sealed.delivery().artifacts().size() != 1 || sealed.assetIds().isEmpty()) {
            return new Result("NATIVE_ARTIFACT_UNVERIFIED", taskId, null, null, calls, tokens);
        }
        var artifact = sealed.delivery().artifacts().get(0);
        if (!OUTPUT_PATH.equals(artifact.path()) || !"RESULT".equals(artifact.type())
                || artifact.size() < 1 || artifact.size() > request.limits().planBytes()) {
            return new Result("NATIVE_ARTIFACT_UNVERIFIED", taskId, null, null, calls, tokens);
        }
        byte[] content = assets.readTask(scope, taskId, sealed.assetIds().get(0));
        if (content.length != artifact.size() || !UserAssetService.hash(content).equals(artifact.sha256())) {
            throw new SecurityException("Native plan delivery integrity check failed");
        }
        return new Result("DELIVERED", taskId, artifact.sha256(), new String(content, StandardCharsets.UTF_8), calls, tokens);
    }
}
