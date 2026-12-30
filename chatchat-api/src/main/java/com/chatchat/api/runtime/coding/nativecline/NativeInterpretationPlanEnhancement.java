package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.orchestration.AgentOrchestrator;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.agents.runtime.coding.CodingTaskAccess;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.runtime.coding.CodingErrorCode;
import com.chatchat.common.runtime.coding.CodingLimit;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.function.Consumer;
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
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.analysis.NativeAnalysisBridge analysis;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.analysis.NativeTemplateParameterService catalogSelection;
    NativeInterpretationPlanEnhancement(AgentOrchestrator orchestrator, NativeCodingTasks tasks,
            CodingInvocationContext identity, SiloCodingWorkspaceService workspace, UserAssetService assets,
            @Value("${chatchat.runtime.interpretation-plan-enhancement.max-plan-bytes:131072}") int planBytes) {
        this.orchestrator = orchestrator;
        this.tasks = tasks;
        this.identity = identity;
        this.workspace = workspace;
        this.assets = assets;
        this.limits = new Limits(-1, -1, -1, planBytes);
    }

    @Override public Limits limits() { return limits; }

    @Override
    public java.util.List<String> selectCatalogTools(com.chatchat.common.kernel.KernelDataScope scope, String model,
            String query, com.fasterxml.jackson.databind.JsonNode interpretation,
            java.util.List<java.util.Map<String, Object>> candidates,
            java.util.List<java.util.Map<String, Object>> workflow,
            java.util.function.BooleanSupplier cancelled, Consumer<Map<String, Object>> progress) {
        return catalogSelection.selectTemplates(scope, model, 0, query, candidates,
            java.util.Map.of("interpretation", interpretation, "scope", "runtime-capabilities", "workflow", workflow), cancelled, NativeCodingProgress.planning("CATALOG_SELECTION", progress))
            .stream().map(template -> (String) template.get("templateId")).toList();
    }

    @Override
    public java.util.List<java.util.Map<String, Object>> bindCatalogTools(com.chatchat.common.kernel.KernelDataScope scope,
            String model, String query, com.fasterxml.jackson.databind.JsonNode interpretation,
            java.util.List<java.util.Map<String, Object>> selected, java.util.function.BooleanSupplier cancelled,
            Consumer<Map<String, Object>> progress) {
        return catalogSelection.proposeFromCatalog(scope, model, 0, query, selected,
            java.util.Map.of("interpretation", interpretation),
            com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.Selection.ALL_PUBLISHED, cancelled,
            NativeCodingProgress.planning("PARAMETER_BINDING", progress));
    }

    @Override public void run(ApplicationArguments args) {
        orchestrator.setInterpretationPlanEnhancementPort(this);
    }

    @Override public Result enhance(Request request) {
        var scope = request.scope();
        if (scope.tenantId() == null || scope.userId() == null || scope.runId() == null
                || request.model() == null || request.model().isBlank()) {
            return new Result("AUTHENTICATED_SCOPE_REQUIRED", null, null, null, 0, 0);
        }
        if (!request.deadline().isAfter(Instant.now())) return new Result("DEADLINE_EXCEEDED", null, null, null, 0, 0);
        try {
            return identity.as(scope, EnumSet.of(CodingTaskAccess.Action.READ, CodingTaskAccess.Action.SUBMIT,
                CodingTaskAccess.Action.STOP), () -> execute(request));
        } catch (org.springframework.web.server.ResponseStatusException rejected) {
            if (rejected.getStatusCode().value() == 401 || rejected.getStatusCode().value() == 403)
                throw new SecurityException("Native planning authorization rejected", rejected);
            throw rejected;
        }
    }

    static com.fasterxml.jackson.databind.node.ObjectNode interpretationContext(
            com.fasterxml.jackson.databind.JsonNode context) {
        var frozen = (com.fasterxml.jackson.databind.node.ObjectNode) context.deepCopy();
        if (INTERPRETATION_CONTRACT.equals(frozen.path("contractVersion").asText())) {
            frozen.retain("contractVersion", "query", "agent", "authorizedFileCount");
            if (frozen.get("agent") instanceof com.fasterxml.jackson.databind.node.ObjectNode agent) {
                agent.retain("agentId", "roleName");
            }
            return frozen;
        }
        if (LEGACY_INTERPRETATION_CONTRACT.equals(frozen.path("contractVersion").asText())) {
            return frozen.retain("contractVersion", "query", "systemPrompt", "observations", "boundDocumentTags");
        }
        return frozen.retain("contractVersion", "query", "systemPrompt", "observations", "boundDocumentTags",
            "agent", "authorizedTools", "mandatoryTools", "planningInputAvailable");
    }

    @Override
    public boolean supportsPlanningInput() {
        return tasks.supportsPlanningInput();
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

    private boolean planningCancelled(Request request) {
        try {
            return request.cancelled().getAsBoolean();
        } catch (com.chatchat.agents.orchestration.model.AgentDeadlineExceededException elapsed) {
            if (CodingTaskContract.Budget.USER_MANAGED_DEADLINE.equals(request.deadline())) throw elapsed;
            return false;
        }
    }

    private Result execute(Request request) {
        var scope = request.scope();
        if (request.cancelled().getAsBoolean()) throw new CancellationException("Planning cancelled");
        String version = request.context().path("contractVersion").asText();
        boolean legacy = LEGACY_INTERPRETATION_CONTRACT.equals(version) || tasks.usesLegacyInterpretationContract(scope);
        var context = (com.fasterxml.jackson.databind.node.ObjectNode) request.context().deepCopy();
        if (legacy) context.put("contractVersion", LEGACY_INTERPRETATION_CONTRACT);
        byte[] input = readableContext(interpretationContext(context).toString()).getBytes(StandardCharsets.UTF_8);
        if (input.length > 256 * 1024) return new Result("CONTEXT_TOO_LARGE", null, null, null, 0, 0);
        NativeCodingTasks.Submitted submitted;
        try {
            submitted = tasks.submitInterpretationPlan(scope, request.model(), context, input, request.deadline(),
                request.maxTokens(), request.limits());
        } catch (NativeExecutionCatalog.PublishedExecutionUnavailable unavailable) {
            return new Result("AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE", null, null, null, 0, 0);
        }
        String taskId = submitted.taskId();
        CodingTaskOutcome outcome;
        try {
            tasks.await(scope, taskId, () -> planningCancelled(request), NativeCodingProgress.planning("INTERPRETATION", request.progress()));
            outcome = tasks.get(scope, taskId);
            if (planningCancelled(request)) throw new CancellationException("Planning cancelled");
        } catch (RuntimeException stopped) {
            throw tasks.reconcileProposalWaitFailure(scope, taskId, stopped);
        }
        if (!outcome.status().terminal() || outcome.executionControl().reconciliationRequired()) {
            throw new com.chatchat.common.runtime.coding.CodingContractException(CodingErrorCode.RECONCILIATION_REQUIRED,
                "Native planning stop is awaiting reconciliation");
        }
        long calls = outcome.usage().consumed().modelCalls();
        long tokens = outcome.usage().meteringComplete() ? outcome.usage().consumed().modelTokens() : -1;
        boolean meteringAccepted = CodingLimit.permits(request.limits().modelCalls(), calls)
            && (tokens < 0 ? CodingLimit.unlimited(request.maxTokens()) : CodingLimit.permits(request.maxTokens(), tokens));
        if (outcome.status() != CodingTaskOutcome.Status.COMPLETED || outcome.cancellationRequested()
                || outcome.executionControl().reconciliationRequired() || outcome.evidenceBundleRef() == null
                || calls < 1 || !meteringAccepted) {
            if (outcome.cancellationRequested() || outcome.status() == CodingTaskOutcome.Status.CANCELLED) {
                return new Result("CANCELLED", taskId, null, null, calls, tokens);
            }
            if (outcome.executionControl().reconciliationRequired()) {
                return new Result("RECONCILIATION_REQUIRED", taskId, null, null, calls, tokens);
            }
            if (!meteringAccepted) {
                return new Result("NATIVE_DELIVERY_UNVERIFIED", taskId, null, null, calls, tokens);
            }
            var reason = outcome.reasonCode();
            String status = reason == null ? "NATIVE_DELIVERY_UNVERIFIED" : reason.name();
            String summary = java.util.Objects.toString(outcome.summary(), "");
            if (summary.contains("NODE_VALIDATION_RECEIPT_MISMATCH")
                    || summary.contains("NATIVE_PLAN_METERING_UNVERIFIED")) {
                return new Result("NATIVE_DELIVERY_UNVERIFIED", taskId, null, null, calls, tokens);
            }
            String prefix = "OUTPUT_CONTRACT_VIOLATION: TEMPLATE_PARAMETERS_REQUIRED: ";
            if (outcome.summary() != null && outcome.summary().startsWith(prefix)) {
                String fields = outcome.summary().substring(prefix.length());
                if (fields.matches("[A-Za-z0-9_. ,\\-]{1,300}")) status = "TEMPLATE_PARAMETERS_REQUIRED: " + fields;
            }
            if (!legacy && INTERPRETATION_CONTRACT.equals(version)
                    && java.util.Set.of("OUTPUT_CONTRACT_VIOLATION", "CONTEXT_TOO_LARGE", "INVALID_INTERPRETATION").contains(status))
                status = "UNVERIFIED_DATA_SCOPE";
            return new Result(status, taskId, null, null, calls, tokens);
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
        String status = tasks.directExecution(scope, taskId) == null ? "DELIVERED" : JAVA_EXECUTION_COMPLETED;
        var normalized = tasks.normalizedInterpretation(scope, taskId, artifact.sha256());
        if (!legacy && INTERPRETATION_CONTRACT.equals(version)) {
            try {
                var verified = normalized == null
                    ? com.chatchat.agents.protocol.ModelProtocolJson.strictTreeReader(
                        new com.fasterxml.jackson.databind.ObjectMapper()).readTree(content)
                    : normalized;
                if (verified == null || !java.util.Set.of("INPUT_ONLY", "EXTERNAL", "TEMPLATE_INFO")
                        .contains(verified.path("data_scope").asText("")))
                    return new Result("UNVERIFIED_DATA_SCOPE", taskId, null, null, calls, tokens);
            } catch (java.io.IOException invalid) {
                return new Result("UNVERIFIED_DATA_SCOPE", taskId, null, null, calls, tokens);
            }
        }
        String plan = normalized == null ? new String(content, StandardCharsets.UTF_8) : normalized.toString();
        return new Result(status, taskId, artifact.sha256(), plan, calls, tokens, legacy);
    }
    @Override
    public java.util.Map<String,Object> autonomousBusiness(com.chatchat.common.kernel.KernelDataScope scope,
            String query, java.util.Map<String,Object> attributes, java.util.Map<String,Object> metadata,
            java.util.function.BooleanSupplier cancelled,
            java.util.function.Consumer<java.util.Map<String,Object>> observer) {
        return analysis.autonomousBusiness(scope, query, attributes, metadata, cancelled, observer);
    }

    @Override
    public java.util.Map<String, Object> analyzeJavaExecution(com.chatchat.common.kernel.KernelDataScope scope,
            String planningTaskId, String query, java.util.Map<String, Object> attributes,
            java.util.Map<String, Object> metadata, java.util.function.BooleanSupplier cancelled,
            java.util.function.Consumer<java.util.Map<String, Object>> observer) {
        return identity.as(scope, EnumSet.of(CodingTaskAccess.Action.READ, CodingTaskAccess.Action.SUBMIT,
            CodingTaskAccess.Action.STOP), () -> {
                var outcome = tasks.get(scope, planningTaskId);
                var result = tasks.directExecution(scope, planningTaskId);
                if (outcome.status() != CodingTaskOutcome.Status.COMPLETED || result == null
                        || !result.path("checkpointSha256").asText().equals(metadata.get("plannerEnhancementSha256")))
                    throw new SecurityException("Java execution does not belong to the accepted plan");
                return analysis.analyzeJavaExecution(scope, planningTaskId, query, attributes, metadata,
                    cancelled, observer, result, tasks.acceptedPlan(scope, planningTaskId));
            });
    }
}
