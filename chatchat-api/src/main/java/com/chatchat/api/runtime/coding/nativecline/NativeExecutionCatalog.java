package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.agents.runtime.tool.ToolRuntimeRequest;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.api.service.CapabilityAccessService;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.chat.task.core.AgentExecutionState;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.mcp.contract.McpTemplateBindingEvidence;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** The planning input supplies candidates. The registry and active business grant own admission. */
@Service
@ConditionalOnProperty(prefix = "chatchat.runtime.coding.unified", name = "enabled", havingValue = "true")
public class NativeExecutionCatalog {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NativeExecutionCatalog.class);
    static final String CONTEXT = com.chatchat.common.runtime.coding.CodingRuntimeContext.NATIVE_EXECUTION_CATALOG;
    static final String PHASE = "native-s3:execution-phase";
    private static final String CATALOG_MODE = "AUTHORIZED_CATALOG";
    private static final String RECEIPT_TYPE = "CODING_NATIVE_CATALOG_RESULT";
    private final ToolRegistry registry;
    private final CapabilityAccessService policy;
    private final ToolRuntimeService runtime;
    private final DurableCodingTaskService tasks;
    private final NativeS3Evidence evidence;
    private final ObjectMapper json;
    private final NativeS3Settings settings;
    private final AgentTaskLatestRepository businessTasks;

    public NativeExecutionCatalog(ToolRegistry registry, CapabilityAccessService policy, ToolRuntimeService runtime,
                                  DurableCodingTaskService tasks, NativeS3Evidence evidence, ObjectMapper json,
                                  NativeS3Settings settings, AgentTaskLatestRepository businessTasks) {
        this.registry = registry;
        this.policy = policy;
        this.runtime = runtime;
        this.tasks = tasks;
        this.evidence = evidence;
        this.json = json;
        this.settings = settings;
        this.businessTasks = businessTasks;
    }

    Map<String, Object> freeze(KernelDataScope scope, byte[] input) {
        var business = businessTasks.findByExecutionAttemptId(scope.runId())
            .filter(task -> scopeMatches(scope, task)).orElse(null);
        if (business == null || business.getAgentId() == null || business.getAgentId().isBlank()) {
            log.info("Native execution catalog unavailable runId={} reason=NO_ACTIVE_BUSINESS_ATTEMPT", scope.runId());
            return Map.of();
        }
        var taskId = business.getTaskId();
        var agentId = business.getAgentId();
        JsonNode source;
        try {
            source = json.readTree(input);
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("Invalid frozen planning input", invalid);
        }
        var candidates = new java.util.TreeSet<String>();
        source.path("authorizedTools").forEach(tool -> {
            var name = tool.path("name").asText();
            var metadata = registry.getToolMetadata(name);
            if (catalogTool(metadata) || sshExecutor(metadata)) candidates.add(name);
        });
        if (candidates.isEmpty()) {
            log.info("Native execution catalog unavailable runId={} reason=NO_PUBLISHED_CATALOG_TOOLS", scope.runId());
            return Map.of();
        }
        var catalogScope = new CapabilityAccessService.Scope(scope.tenantId(), scope.userId(), agentId);
        var tools = new LinkedHashMap<String, String>();
        candidates.stream().filter(name -> policy.allowedRegisteredTool(catalogScope, name))
            .forEach(name -> tools.put(name, Long.toString(registry.getToolRevision(name))));
        if (tools.isEmpty() || tools.size() > 64) {
            log.info("Native execution catalog unavailable runId={} reason=NO_BOUNDED_AUTHORIZED_TOOLS candidates={} allowed={}",
                scope.runId(), candidates.size(), tools.size());
            return Map.of();
        }
        log.info("Native execution catalog frozen runId={} authorizedToolCount={}", scope.runId(), tools.size());
        return Map.of("businessTaskId", taskId, "agentId", agentId, "tools", tools, "version", "authorized_catalog.v1");
    }

    public Map<String, Object> call(CodingTaskContract task, JsonNode request) {
        var phase = tasks.privateState(task.scope(), task.taskId(), PHASE);
        var binding = tasks.privateState(task.scope(), task.taskId(), "native-s3:binding");
        var lease = tasks.ownership(task.scope(), task.taskId());
        var caller = request.path("identity");
        var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
        if (phase == null || binding == null || !request.path("phaseGrant").isTextual()
                || !activeBusinessTask(task.scope(), catalog.path("businessTaskId").asText(), catalog.path("agentId").asText())
                || !java.security.MessageDigest.isEqual(request.path("phaseGrant").asText().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    phase.path("grant").asText().getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                || !lease.leaseUntil().isAfter(Instant.now()) || !Long.toString(lease.fencingToken()).equals(caller.path("fenceToken").asText())
                || !binding.path("receiptEpoch").equals(caller.path("epoch"))
                || !binding.path("receiptSessionId").equals(caller.path("workerSessionId"))
                || !binding.path("coreSessionId").equals(caller.path("coreSessionId"))
                || !catalog.path("version").equals(caller.path("catalogVersion"))
                || phase.path("expiresAt").asLong() <= Instant.now().toEpochMilli()
                || !catalogHash(catalog, evidence).equals(phase.path("catalogSha256").asText())
                || !caller.path("toolCallId").asText().matches("[A-Za-z0-9_.:-]{1,160}")
                || !caller.path("receiptId").asText().matches("[a-f0-9]{64}"))
            throw new SecurityException("Native execution phase identities differ");
        var round = caller.path("roundId");
        if (!round.isTextual() || round.equals(phase.path("planningRoundId")))
            throw new SecurityException("Native execution round is invalid");
        if (phase.hasNonNull("roundId") && !round.equals(phase.path("roundId")))
            throw new SecurityException("Native execution round differs");
        if (!phase.hasNonNull("roundId")) {
            var nativeState = settings.client(binding.path("nodeId").asText("default"))
                .status(binding.path("grant").asText(), binding.path("sessionId").asText()).path("native");
            if (!round.equals(nativeState.path("taskId")) || !caller.path("epoch").equals(nativeState.path("epoch"))
                    || !caller.path("coreSessionId").equals(nativeState.path("nativeSessionId")))
                throw new SecurityException("Native execution round is not active");
        }
        var args = request.path("arguments");
        var input = args.path("input");
        if ("execute".equals(args.path("operation").asText())) return executeSsh(task, catalog, caller, input);
        if (!"discover".equals(args.path("operation").asText()))
            return result("INVALID_OPERATION", Map.of(), true);
        if (input.isEmpty()) {
            var visible = new java.util.ArrayList<Map<String, Object>>();
            catalog.path("tools").fieldNames().forEachRemaining(name -> {
                var metadata = registry.getToolMetadata(name);
                if (authorized(task, catalog, name, metadata)) visible.add(Map.of("tool", name,
                    "description", metadata.getDescription(), "inputSchema", metadata.getMetadata().get("inputSchema")));
            });
            return result("SUCCEEDED", Map.of("catalogVersion", catalog.path("version").asText(), "capabilities", visible), false);
        }
        var tool = input.path("tool").asText();
        var metadata = registry.getToolMetadata(tool);
        if (!authorized(task, catalog, tool, metadata)) return result("AUTHORIZATION_DENIED", Map.of(), true);
        var supplied = input.has("arguments") ? input.path("arguments") : input.path("input");
        if (input.size() != 2 || !supplied.isObject())
            return result("AUTHORIZED_CATALOG_ARGUMENTS_REQUIRED", Map.of(), true);
        if (supplied.has("catalogMode") && !CATALOG_MODE.equals(supplied.path("catalogMode").asText()))
            return result("INVALID_CATALOG_ARGUMENTS", Map.of(), true);
        var parameters = json.convertValue(supplied, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        if (!Set.of("catalogMode", "stage", "filters", "pageToken", "templateIds", "cursor", "limit", "query")
                .containsAll(parameters.keySet()))
            return result("INVALID_CATALOG_ARGUMENTS", Map.of(), true);
        parameters.put("catalogMode", CATALOG_MODE);
        var requestId = caller.path("receiptId").asText();
        var execution = invoke(task, catalog, tool, requestId, parameters, Map.of());
        var output = execution.output();
        if (output == null || !output.isSuccess()) return result("CATALOG_REQUEST_FAILED", Map.of(), true);
        byte[] body = evidence.bytes(output.getData());
        var asset = evidence.archive(task, "execution-catalog-" + requestId, "authorized-catalog.json", body);
        var digest = com.chatchat.api.assets.UserAssetService.hash(body);
        var record = evidence.register(task, RECEIPT_TYPE, requestId,
            Map.of("assetId", asset.id(), "sha256", digest, "tool", tool, "roundId", round.asText(),
                "fenceToken", caller.path("fenceToken").asText(), "arguments", parameters), List.of(task.inputSnapshotRef()));
        return result("SUCCEEDED", Map.of("data", json.valueToTree(output.getData()), "evidenceRef", asset.id(),
            "sha256", digest, "catalogReceiptId", requestId, "catalogReceiptRef", record), false);
    }

    private Map<String, Object> executeSsh(CodingTaskContract task, JsonNode catalog, JsonNode caller, JsonNode input) {
        if (input.size() != 5 || !input.path("parameters").isObject())
            return result("TEMPLATE_EXECUTION_ARGUMENTS_REQUIRED", Map.of(), true);
        String assetId = input.path("assetId").asText();
        String templateId = input.path("templateId").asText();
        var assetReceipt = catalogReceipt(task, caller, input.path("assetReceiptId").asText());
        var templateReceipt = catalogReceipt(task, caller, input.path("templateReceiptId").asText());
        if (assetId.isBlank() || templateId.isBlank() || assetReceipt == null || templateReceipt == null
                || !assetReceipt.path("tool").equals(templateReceipt.path("tool"))
                || !templateReceipt.path("arguments").path("filters").path("assetIds").isArray()
                || templateReceipt.path("arguments").path("filters").path("assetIds").size() != 1
                || !assetId.equals(templateReceipt.path("arguments").path("filters").path("assetIds").path(0).asText()))
            return result("TEMPLATE_CATALOG_PROVENANCE_REQUIRED", Map.of(), true);
        var assets = catalogDetail(task, assetReceipt);
        var templates = catalogDetail(task, templateReceipt);
        var selectedAsset = unique(assets.path("assets"), row -> assetId.equals(row.path("asset").path("id").asText()));
        var selectedTemplate = unique(templates.path("templates"), row -> templateId.equals(row.path("templateId").asText()));
        if (selectedAsset == null || selectedTemplate == null || !"ssh_host".equals(assets.path("assetType").asText())
                || !"ssh_host".equals(templates.path("assetType").asText()) || !"template".equals(templates.path("stage").asText()))
            return result("TEMPLATE_CATALOG_PROVENANCE_REQUIRED", Map.of(), true);
        String remoteTool = templates.path("executionTool").asText();
        if (remoteTool.isBlank() || !remoteTool.equals(assets.path("executionTool").asText()))
            return result("AUTHORIZATION_DENIED", Map.of(), true);
        var candidates = new java.util.ArrayList<String>();
        catalog.path("tools").fieldNames().forEachRemaining(name -> {
            var metadata = registry.getToolMetadata(name);
            if (sshExecutor(metadata) && remoteTool.equals(Objects.toString(metadata.getMetadata().get("remoteToolName"), ""))
                    && allowedRevision(task, catalog, name)) candidates.add(name);
        });
        if (candidates.size() != 1) return result("AUTHORIZATION_DENIED", Map.of(), true);
        String tool = candidates.get(0);
        var metadata = TemplateWorkflowMetadata.publisher(registry.getToolMetadata(tool));
        var host = unique(json.valueToTree(metadata.get("authorizedCommandTemplatesByAsset")),
            row -> assetId.equals(row.path("assetId").asText()));
        var grant = host == null ? null : unique(host.path("templates"),
            row -> templateId.equals(row.path("templateId").asText()));
        if (!readOnlyTemplate(grant, selectedTemplate.path("parameterSchema")))
            return result("READ_ONLY_TEMPLATE_NOT_AUTHORIZED", Map.of(), true);
        var proposed = input.path("parameters");
        if (proposed.fieldNames().hasNext() && !grant.path("parameterSchema").path("properties").isObject())
            return result("INVALID_TEMPLATE_PARAMETERS", Map.of(), true);
        var fields = proposed.fieldNames();
        while (fields.hasNext()) {
            if (!grant.path("parameterSchema").path("properties").has(fields.next()))
                return result("INVALID_TEMPLATE_PARAMETERS", Map.of(), true);
        }
        var binding = new McpTemplateBindingEvidence(McpTemplateBindingEvidence.SCHEMA_VERSION,
            "NATIVE_CATALOG_RECEIPT", templateId, tool, assetId, null, null, null, null);
        var templateParameters = json.convertValue(proposed,
            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        var parameters = Map.<String, Object>of("template", templateId, "parameters", templateParameters,
            "executionContext", Map.of("assetId", assetId), "sourceTaskId", catalog.path("businessTaskId").asText(),
            "reason", "Run the registered read-only template selected from the authorized catalog.");
        var proof = Map.of("executionPlan", Map.of("parameters", Map.of(McpTemplateBindingEvidence.CONTEXT_KEY, binding.toMap())));
        String invocation = caller.path("receiptId").asText();
        var execution = invoke(task, catalog, tool, invocation, parameters, proof);
        if ("confirmation_required".equals(execution.outcome()))
            return result("TEMPLATE_CONFIRMATION_REQUIRED", Map.of(), true);
        var output = execution.output();
        if (output == null || !output.isSuccess()) return result("TEMPLATE_EXECUTION_FAILED", Map.of(), true);
        var bytes = evidence.bytes(output.getData());
        var saved = evidence.archive(task, "execution-template-" + invocation, "native-template-result.json", bytes);
        return result("SUCCEEDED", Map.of("templateId", templateId, "data", json.valueToTree(output.getData()),
            "evidenceRef", saved.id(), "sha256", com.chatchat.api.assets.UserAssetService.hash(bytes)), false);
    }

    private com.chatchat.agents.runtime.tool.ToolRuntimeExecution invoke(CodingTaskContract task, JsonNode catalog,
            String tool, String requestId, Map<String, Object> parameters, Map<String, ?> extra) {
        var scope = task.scope();
        var attributes = new LinkedHashMap<String, Object>(extra);
        attributes.put("authorizationAgentId", catalog.path("agentId").asText());
        attributes.put("toolRegistryRevisions", Map.of(tool, catalog.path("tools").path(tool).asLong()));
        attributes.put("toolRetryAttempts", 0);
        return runtime.execute(ToolRuntimeRequest.builder().toolName(tool).runtimeMode("analysis")
            .tenantId(scope.tenantId()).userId(scope.userId()).requestId(requestId).allowedTools(List.of(tool))
            .toolInput(ToolInput.builder().requestId(requestId).userId(scope.userId()).parameters(parameters).build())
            .attributes(attributes).build());
    }

    private JsonNode catalogReceipt(CodingTaskContract task, JsonNode caller, String id) {
        if (!id.matches("[a-f0-9]{64}")) return null;
        var reference = evidence.reference(task, RECEIPT_TYPE, id);
        JsonNode receipt = evidence.payload(task, reference).map(value -> json.<JsonNode>valueToTree(value)).orElse(null);
        return receipt != null && caller.path("roundId").equals(receipt.path("roundId"))
            && caller.path("fenceToken").equals(receipt.path("fenceToken")) ? receipt : null;
    }

    private JsonNode catalogDetail(CodingTaskContract task, JsonNode receipt) {
        var bytes = evidence.assets.readTask(task.scope(), task.taskId(), receipt.path("assetId").asText());
        if (!com.chatchat.api.assets.UserAssetService.hash(bytes).equals(receipt.path("sha256").asText()))
            throw new SecurityException("Native catalog result integrity differs");
        try {
            return json.readTree(bytes).path("data");
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Native catalog result cannot be decoded", invalid);
        }
    }

    private static JsonNode unique(JsonNode records, java.util.function.Predicate<JsonNode> match) {
        JsonNode found = null;
        for (var record : records) {
            if (!match.test(record)) continue;
            if (found != null) return null;
            found = record;
        }
        return found;
    }

    static boolean readOnlyTemplate(JsonNode grant, JsonNode discoveredSchema) {
        return grant != null && "low".equalsIgnoreCase(grant.path("riskLevel").asText())
            && Set.of("readonly", "read_only", "read-only").contains(grant.path("runtimeAction").asText().toLowerCase(java.util.Locale.ROOT))
            && discoveredSchema.isObject() && grant.path("parameterSchema").equals(discoveredSchema);
    }

    static String catalogHash(JsonNode catalog, NativeS3Evidence evidence) {
        var tools = new java.util.TreeMap<String, Long>();
        catalog.path("tools").fields().forEachRemaining(tool -> tools.put(tool.getKey(), tool.getValue().asLong()));
        return evidence.hash(List.of(catalog.path("version"), catalog.path("businessTaskId"),
            catalog.path("agentId"), tools));
    }

    private boolean authorized(CodingTaskContract task, JsonNode catalog, String name, ToolMetadata metadata) {
        return catalogTool(metadata) && allowedRevision(task, catalog, name);
    }

    private boolean allowedRevision(CodingTaskContract task, JsonNode catalog, String name) {
        return catalog.path("tools").has(name)
            && catalog.path("tools").path(name).asLong(-1) == registry.getToolRevision(name)
            && policy.allowedRegisteredTool(new CapabilityAccessService.Scope(task.scope().tenantId(),
                task.scope().userId(), catalog.path("agentId").asText()), name);
    }

    private boolean activeBusinessTask(KernelDataScope scope, String businessTask, String agent) {
        return businessTasks.findById(businessTask).filter(task -> scopeMatches(scope, task)
            && Objects.equals(agent, task.getAgentId())).isPresent();
    }

    private static boolean scopeMatches(KernelDataScope scope,
                                        com.chatchat.chat.task.core.AgentTaskLatestEntity task) {
        return !AgentExecutionState.fromWire(task.getCanonicalState()).terminal()
            && Objects.equals(scope.runId(), task.getExecutionAttemptId())
            && Objects.equals(scope.tenantId(), task.getTenantId())
            && Objects.equals(scope.userId(), task.getUserId());
    }

    private static boolean catalogTool(ToolMetadata tool) {
        var publisher = TemplateWorkflowMetadata.publisher(tool);
        return tool != null && tool.isAgentCompatible() && tool.isUserVisible()
            && tool.getDescription() != null && tool.getMetadata() != null
            && Boolean.TRUE.equals(publisher.get("authorizedAssetCatalog"))
            && Boolean.TRUE.equals(publisher.get("readOnly"))
            && "read_only".equals(publisher.get("runtimeAction"))
            && tool.getMetadata().get("inputSchema") instanceof Map<?, ?>;
    }

    private static boolean sshExecutor(ToolMetadata tool) {
        return tool != null && tool.isAgentCompatible() && tool.isUserVisible() && tool.getMetadata() != null
            && ToolWorkflowContract.declaredProtocolFamily(tool).filter("mcp.ssh-template.v1"::equals).isPresent()
            && TemplateWorkflowMetadata.publisher(tool).get("authorizedCommandTemplatesByAsset") instanceof List<?>;
    }

    private Map<String, Object> result(String status, Map<String, Object> data, boolean error) {
        var payload = new LinkedHashMap<String, Object>(data);
        payload.put("status", status);
        return Map.of("isError", error, "structuredContent", payload,
            "content", List.of(Map.of("type", "text", "text", new String(evidence.bytes(payload), java.nio.charset.StandardCharsets.UTF_8))));
    }
}
