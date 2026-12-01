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
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.platform.spring.mcp.ToolReleaseSchemas;
import static com.chatchat.common.tool.TemplateToolNames.EXPECTED_RELEASE;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** The planning input supplies candidates. The registry and active business grant own admission. */
@Service
@ConditionalOnProperty(prefix = "chatchat.runtime.coding.unified", name = "enabled", havingValue = "true")
public class NativeExecutionCatalog {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NativeExecutionCatalog.class);
    static final String CONTEXT = com.chatchat.common.runtime.coding.CodingRuntimeContext.NATIVE_EXECUTION_CATALOG;
    static final String DIRECT_RESULT = "native-s3:java-execution-result";
    private static final String DIRECT = "JAVA_CHECKPOINT";
    private static final Set<String> MYSQL_SNAPSHOT_WORKFLOW = Set.of(
        "mcp_chatchat_mcp_server_database_capability_query",
        "mcp_chatchat_mcp_server_mysql_db_status_template_query",
        "mcp_chatchat_mcp_server_sql_query_execute");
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
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NativeMcpTemporalDispatch temporalDispatch;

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
            if (catalogTool(metadata) || publicationId(metadata) != null) candidates.add(name);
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
        var result = new LinkedHashMap<String, Object>(Map.of("businessTaskId", taskId, "agentId", agentId,
            "tools", tools, "version", "authorized_catalog.v1"));
        var published = tools.keySet().stream().filter(name -> publicationId(registry.getToolMetadata(name)) != null).toList();
        var configured = new java.util.ArrayList<String>();
        source.path("mandatoryTools").forEach(tool -> {
            String name = tool.asText();
            if (published.contains(name) && !configured.contains(name)) configured.add(name);
        });
        boolean requiresPublished = source.path(com.chatchat.common.tool.TemplateToolNames.REQUIRES_PUBLISHED_EXECUTION).asBoolean();
        var ordered = configured.isEmpty() && requiresPublished ? mappedTools(source.path("query").asText(), published)
            : List.copyOf(configured);
        boolean reviewedMySqlSnapshot = requiresPublished && ordered.size() == 2
            && "MYSQL_INNODB_STATUS".equals(reviewedTemplateKey(ordered.get(0)))
            && "MYSQL_INNODB_TRX".equals(reviewedTemplateKey(ordered.get(1)));
        var workflow = source.path("workflow");
        boolean independentWorkflow = workflow.isArray() && !workflow.isEmpty()
            && !(reviewedMySqlSnapshot && matchesMySqlSnapshotWorkflow(workflow));
        boolean requiresVerification = source.path("requiresDocumentWebVerification").asBoolean();
        boolean otherMandatory = false;
        for (var tool : source.path("mandatoryTools")) {
            String name = tool.asText();
            if (ordered.contains(name) || catalogTool(registry.getToolMetadata(name))) continue;
            if (reviewedMySqlSnapshot && MYSQL_SNAPSHOT_WORKFLOW.contains(name)) continue;
            otherMandatory = true;
            log.info("Java template execution blocked by an independent required tool: {}", name);
        }
        if (!ordered.isEmpty() && !independentWorkflow && !requiresVerification && !otherMandatory) {
            int maxSteps = source.at("/planBudget/maxSteps").asInt(Integer.MAX_VALUE);
            int maxCalls = source.path("javaTemplateCallLimit").asInt(Integer.MAX_VALUE);
            if (maxCalls < 0) maxCalls = Integer.MAX_VALUE;
            if (ordered.size() > Math.min(maxSteps, maxCalls)) throw new PublishedExecutionUnavailable();
            result.put("orderedTools", List.copyOf(ordered));
        }
        log.info("Native execution catalog frozen runId={} authorizedToolCount={} reviewedReleaseCount={} mappedCallCount={} explicitWorkflow={}",
            scope.runId(), tools.size(), published.size(), ordered.size(), independentWorkflow);
        return result;
    }

    private static boolean matchesMySqlSnapshotWorkflow(JsonNode workflow) {
        var tools = new java.util.HashSet<String>();
        for (var node : workflow) {
            if (!MYSQL_SNAPSHOT_WORKFLOW.contains(node.path("tool").asText())) return false;
            tools.add(node.path("tool").asText());
            for (var predecessor : node.path("dependsOnTools"))
                if (!MYSQL_SNAPSHOT_WORKFLOW.contains(predecessor.asText())) return false;
        }
        return tools.contains("mcp_chatchat_mcp_server_sql_query_execute");
    }

    private List<String> mappedTools(String query, List<String> published) {
        String intent = query.toLowerCase(java.util.Locale.ROOT);
        boolean docker = intent.contains("docker");
        boolean innodb = intent.contains("innodb") || intent.contains("mysql")
            && (intent.contains("transaction") || intent.contains("\u4e8b\u52a1"));
        List<String> keys = docker == innodb ? List.of() : docker ? List.of("CHECK_DOCKER_PS_ALL")
            : List.of("MYSQL_INNODB_STATUS", "MYSQL_INNODB_TRX");
        if (keys.isEmpty()) return published.size() == 1 && !docker ? published : List.of();
        var ordered = new java.util.ArrayList<String>();
        for (String key : keys) {
            var matches = published.stream().filter(tool -> key.equals(reviewedTemplateKey(tool))).toList();
            if (matches.size() != 1) return List.of();
            ordered.add(matches.get(0));
        }
        return ordered;
    }

    private String reviewedTemplateKey(String tool) {
        String key = Objects.toString(TemplateWorkflowMetadata.publisher(registry.getToolMetadata(tool))
            .get("reviewedTemplateKey"), "");
        int separator = key.indexOf(':');
        return separator < 0 ? key : key.substring(separator + 1);
    }

    void requirePublishedExecution(JsonNode input, Map<String, Object> catalog) {
        var required = new java.util.HashSet<String>();
        input.path("mandatoryTools").forEach(tool -> {
            if (com.chatchat.common.tool.TemplateToolNames.remote(tool.asText()) != null) required.add(tool.asText());
        });
        if (required.isEmpty() && !input.path(com.chatchat.common.tool.TemplateToolNames.REQUIRES_PUBLISHED_EXECUTION).asBoolean(false)) return;
        if (!(catalog.get("tools") instanceof Map<?, ?> tools)) throw new PublishedExecutionUnavailable();
        var executable = new java.util.HashSet<String>();
        tools.forEach((name, revision) -> {
            if (name instanceof String tool && publicationId(registry.getToolMetadata(tool)) != null) executable.add(tool);
        });
        if (!catalog.containsKey("orderedTools") || executable.isEmpty() || !executable.containsAll(required)) throw new PublishedExecutionUnavailable();
    }

    static final class PublishedExecutionUnavailable extends IllegalStateException { }

    static boolean isDirect(CodingTaskContract task) {
        return task.runtimeContext().get(CONTEXT) instanceof Map<?, ?> catalog
            && catalog.get("orderedTools") instanceof List<?> ordered && !ordered.isEmpty();
    }

    byte[] planningInput(JsonNode source, Map<String, Object> catalog) {
        var result = json.createObjectNode();
        for (String name : List.of("query", "systemPrompt", "observations"))
            if (source.has(name)) result.set(name, source.get(name));
        var configured = result.putArray("configured_calls");
        json.valueToTree(catalog.get("orderedTools")).forEach(value -> {
            String tool = value.asText();
            var metadata = registry.getToolMetadata(tool);
            var entry = configured.addObject().put("template_id", tool).put("description", metadata.getDescription());
            var schema = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(metadata.getMetadata().get("inputSchema"));
            if (schema.get("properties") instanceof com.fasterxml.jackson.databind.node.ObjectNode properties)
                for (String reserved : List.of(EXPECTED_RELEASE, "tenantId", "userId", "agentId")) properties.remove(reserved);
            if (schema.get("required") instanceof com.fasterxml.jackson.databind.node.ArrayNode required) {
                for (int i = required.size() - 1; i >= 0; i--)
                    if (List.of(EXPECTED_RELEASE, "tenantId", "userId", "agentId").contains(required.get(i).asText()))
                        required.remove(i);
            }
            entry.set("parameters_schema", schema);
        });
        result.put("schema", "user_intent and analysis_requirement: nonempty strings. tool_calls: one object per "
            + "configured call, in that order, with template_id and parameters. required_data: array of nonempty field names.");
        return NativeInterpretationPlanEnhancement.readableContext(result.toString())
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    void validateExplanation(CodingTaskContract task, JsonNode plan) {
        var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
        if (!plan.isObject() || plan.size() != 4 || !nonblank(plan.path("user_intent"))
                || !nonblank(plan.path("analysis_requirement")) || !plan.path("required_data").isArray()
                || plan.path("required_data").isEmpty() || !plan.path("tool_calls").isArray())
            throw new IllegalArgumentException("EXPLANATION_PLAN_REQUIRES_FOUR_FIELDS");
        plan.path("required_data").forEach(field -> {
            if (!nonblank(field)) throw new IllegalArgumentException("INVALID_REQUIRED_DATA_FIELD");
        });
        var calls = plan.path("tool_calls");
        var tools = catalog.path("orderedTools");
        if (calls.size() != tools.size()) throw new IllegalArgumentException("CONFIGURED_TEMPLATE_CALLS_REQUIRED");
        var missingParameters = new java.util.LinkedHashSet<String>();
        for (int i = 0; i < tools.size(); i++) {
            var call = calls.get(i);
            String name = tools.get(i).asText();
            if (!call.isObject() || call.size() != (call.has("purpose") ? 3 : 2)
                    || !tools.get(i).equals(call.path("template_id"))
                    || !call.path("parameters").isObject() || call.has("purpose") && !nonblank(call.path("purpose")))
                throw new IllegalArgumentException("INVALID_CONFIGURED_TEMPLATE_CALL_AT_" + i);
            if (!allowedRevision(task, catalog, name) || publicationId(registry.getToolMetadata(name)) == null)
                throw new IllegalArgumentException("TEMPLATE_NOT_AUTHORIZED_AT_" + i);
            var values = call.path("parameters");
            var schema = json.valueToTree(registry.getToolMetadata(name).getMetadata().get("inputSchema"));
            var missing = new java.util.ArrayList<String>();
            schema.path("required").forEach(field -> {
                String parameter = field.asText();
                if (parameter.matches("[A-Za-z0-9_.-]{1,80}") && !Set.of("tenantId", "userId", "agentId", EXPECTED_RELEASE).contains(parameter)
                        && !values.hasNonNull(parameter) && !schema.path("properties").path(parameter).has("default"))
                    missing.add(parameter);
            });
            missingParameters.addAll(missing);
            if (missing.isEmpty() && !validParameters(task, catalog, name, values))
                throw new IllegalArgumentException("MISSING_OR_INVALID_TEMPLATE_PARAMETERS_AT_" + i);
        }
        if (!missingParameters.isEmpty())
            throw new IllegalArgumentException("TEMPLATE_PARAMETERS_REQUIRED: " + String.join(", ", missingParameters));
    }

    private static boolean nonblank(JsonNode value) {
        return value.isTextual() && !value.asText().isBlank();
    }

    private JsonNode checkpointPlan(CodingTaskContract task, JsonNode checkpoint) {
        if (checkpoint == null || !"PLAN_COMPLETED".equals(checkpoint.at("/receipt/status").asText())
                || !task.taskId().equals(checkpoint.at("/receipt/taskId").asText())
                || !task.scope().runId().equals(checkpoint.at("/registration/runId").asText()))
            throw new SecurityException("Java execution requires the registered plan checkpoint");
        byte[] content = java.util.Base64.getDecoder().decode(checkpoint.path("data").asText());
        if (content.length != checkpoint.at("/receipt/size").asLong()
                || !com.chatchat.api.assets.UserAssetService.hash(content).equals(checkpoint.at("/receipt/sha256").asText()))
            throw new SecurityException("Java execution plan checkpoint integrity differs");
        try {
            return json.readTree(content);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Unreadable plan checkpoint", invalid);
        }
    }

    private JsonNode directRequest(CodingTaskContract task, JsonNode checkpoint, JsonNode plan, int index) {
        var call = plan.path("tool_calls").path(index);
        String name = call.path("template_id").asText();
        var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
        if (!isDirect(task) || !call.path("template_id").equals(catalog.path("orderedTools").path(index))
                || !allowedRevision(task, catalog, name))
            throw new SecurityException("Java template call authorization changed");
        String release = publicationId(registry.getToolMetadata(name));
        if (release == null) throw new SecurityException("Java template release unavailable");
        var checkpointHash = checkpoint.at("/receipt/sha256").asText();
        String id = evidence.hash(List.of(DIRECT, task.taskId(), checkpointHash, index));
        return json.valueToTree(Map.of("source", DIRECT, "index", index, "checkpointSha256", checkpointHash,
            "identity", Map.of("receiptId", id),
            "arguments", Map.of("operation", "execute", "input", Map.of("tool", name, "releaseId", release,
                "parameters", call.path("parameters")))));
    }

    Map<String, Object> executeCheckpoint(CodingTaskContract task, JsonNode checkpoint,
            com.chatchat.agents.runtime.coding.CodingJournal.Lease owner) {
        var current = tasks.ownership(task.scope(), task.taskId());
        if (current == null || current.fencingToken() != owner.fencingToken()
                || !Objects.equals(current.owner(), owner.owner()))
            throw new SecurityException("Java checkpoint execution lease changed");
        var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
        requireActiveDirectTask(task, catalog);
        var plan = checkpointPlan(task, checkpoint);
        var receipts = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < plan.path("tool_calls").size(); i++) {
            var request = directRequest(task, checkpoint, plan, i);
            var completed = temporalDispatch == null ? Optional.of(executeLocal(task, request, current))
                : temporalDispatch.pollDirect(task, request);
            if (completed.isEmpty()) return null;
            var response = completed.get();
            receipts.add(Map.of("invocationId", request.at("/identity/receiptId").asText(),
                "template", request.at("/arguments/input/tool").asText(),
                "releaseId", request.at("/arguments/input/releaseId").asText(),
                "response", response.get("structuredContent")));
        }
        return Map.of("businessTaskId", catalog.path("businessTaskId").asText(),
            "checkpointSha256", checkpoint.at("/receipt/sha256").asText(), "receipts", receipts);
    }

    private Map<String, Object> executeLocal(CodingTaskContract task, JsonNode request,
            com.chatchat.agents.runtime.coding.CodingJournal.Lease lease) {
        var scope = task.scope();
        String id = request.at("/identity/receiptId").asText();
        String key = "native-s3:java-mcp:" + id;
        var state = tasks.privateState(scope, task.taskId(), key);
        if (state != null) {
            if (!request.equals(state.path("request")) || !state.has("response"))
                throw new IllegalStateException("JAVA_TEMPLATE_EXECUTION_REQUIRES_RECONCILIATION");
            return json.convertValue(state.path("response"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        }
        var dispatching = json.createObjectNode().set("request", request);
        tasks.privateState(scope, task.taskId(), lease, key, null, dispatching);
        var response = executeFromActivity(task, request);
        var completed = ((com.fasterxml.jackson.databind.node.ObjectNode) dispatching).deepCopy();
        completed.set("response", json.valueToTree(response));
        tasks.privateState(scope, task.taskId(), lease, key, dispatching, completed);
        return response;
    }

    private void requireActiveDirectTask(CodingTaskContract task, JsonNode catalog) {
        var lease = tasks.ownership(task.scope(), task.taskId());
        var outcome = tasks.get(task.scope(), task.taskId());
        if (!isDirect(task) || lease == null || !lease.leaseUntil().isAfter(Instant.now())
                || !task.budget().deadlineAt().isAfter(Instant.now()) || outcome.status().terminal()
                || outcome.cancellationRequested() || outcome.executionControl().stopReason() != null
                || !activeBusinessTask(task.scope(), catalog.path("businessTaskId").asText(), catalog.path("agentId").asText()))
            throw new SecurityException("Java execution task is no longer authorized");
    }

    static boolean directRequest(JsonNode request) {
        return DIRECT.equals(request.path("source").asText());
    }

    public Map<String, Object> call(CodingTaskContract task, JsonNode request) {
        return call(task, request, true);
    }

    public Optional<Map<String, Object>> recoverCompleted(CodingTaskContract task, JsonNode request) {
        var catalog = validatedCatalog(task, request);
        var input = request.at("/arguments/input");
        String tool = input.path("tool").asText();
        String release = publicationId(registry.getToolMetadata(tool));
        if (!"execute".equals(request.at("/arguments/operation").asText()) || release == null
                || !release.equals(input.path("releaseId").asText()) || !allowedRevision(task, catalog, tool))
            throw new SecurityException("Reviewed template receipt authorization changed");
        if (temporalDispatch == null) return Optional.empty();
        var response = temporalDispatch.readCompleted(task, request);
        if (response.isPresent()) validatedCatalog(task, request);
        return response;
    }

    Map<String, Object> executeFromActivity(CodingTaskContract task, JsonNode request) {
        if (!"execute".equals(request.at("/arguments/operation").asText()))
            throw new SecurityException("Only a published template execution can be dispatched");
        if (directRequest(request)) {
            var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
            requireActiveDirectTask(task, catalog);
            var checkpoint = tasks.privateState(task.scope(), task.taskId(), NativeS3CodingAdapter.PLAN_CHECKPOINT);
            var plan = checkpointPlan(task, checkpoint);
            if (!directRequest(task, checkpoint, plan, request.path("index").asInt(-1)).equals(request))
                throw new SecurityException("Java execution request differs from the frozen checkpoint");
            return executePublished(task, catalog, request.path("identity"), request.at("/arguments/input"), request, false);
        }
        return call(task, request, false);
    }

    private JsonNode validatedCatalog(CodingTaskContract task, JsonNode request) {
        var phase = tasks.privateState(task.scope(), task.taskId(), PHASE);
        var binding = tasks.privateState(task.scope(), task.taskId(), "native-s3:binding");
        var lease = tasks.ownership(task.scope(), task.taskId());
        var caller = request.path("identity");
        var catalog = json.valueToTree(task.runtimeContext().get(CONTEXT));
        if (isDirect(task) || phase == null || binding == null || lease == null || !request.path("phaseGrant").isTextual()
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
        if (!evidence.hash(List.of(round.asText(), caller.path("toolCallId").asText()))
                .equals(caller.path("receiptId").asText()))
            throw new SecurityException("Native tool receipt does not match the original invocation");
        if (phase.hasNonNull("roundId") && !round.equals(phase.path("roundId")))
            throw new SecurityException("Native execution round differs");
        if (!phase.hasNonNull("roundId")) {
            var nativeState = settings.client(binding.path("nodeId").asText("default"))
                .status(binding.path("grant").asText(), binding.path("sessionId").asText()).path("native");
            if (!round.equals(nativeState.path("taskId")) || !caller.path("epoch").equals(nativeState.path("epoch"))
                    || !caller.path("coreSessionId").equals(nativeState.path("nativeSessionId")))
                throw new SecurityException("Native execution round is not active");
        }
        return catalog;
    }

    private Map<String, Object> call(CodingTaskContract task, JsonNode request, boolean schedule) {
        var catalog = validatedCatalog(task, request);
        var caller = request.path("identity");
        var round = caller.path("roundId");
        var args = request.path("arguments");
        var input = args.path("input");
        if ("execute".equals(args.path("operation").asText())) return executePublished(task, catalog, caller, input, request, schedule);
        if (!"discover".equals(args.path("operation").asText()))
            return result("INVALID_OPERATION", Map.of(), true);
        if (input.isEmpty()) {
            var visible = new java.util.ArrayList<Map<String, Object>>();
            catalog.path("tools").fieldNames().forEachRemaining(name -> {
                var metadata = registry.getToolMetadata(name);
                if (authorized(task, catalog, name, metadata)) visible.add(Map.of("tool", name,
                    "description", metadata.getDescription(), "inputSchema", metadata.getMetadata().get("inputSchema")));
                String release = publicationId(metadata);
                if (release != null && allowedRevision(task, catalog, name)) {
                    var schema = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(metadata.getMetadata().get("inputSchema"));
                    if (schema.get("properties") instanceof com.fasterxml.jackson.databind.node.ObjectNode properties)
                        properties.remove(EXPECTED_RELEASE);
                    visible.add(Map.of("tool", name, "description", metadata.getDescription(),
                        "inputSchema", schema, "releaseId", release, "operation", "execute"));
                }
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

    private Map<String, Object> executePublished(CodingTaskContract task, JsonNode catalog, JsonNode caller, JsonNode input,
            JsonNode request, boolean schedule) {
        if (input.size() != 3 || !input.path("tool").isTextual() || !input.path("releaseId").isTextual()
                || !input.path("parameters").isObject())
            return result("PUBLISHED_TEMPLATE_ARGUMENTS_REQUIRED", Map.of(), true);
        String tool = input.path("tool").asText();
        var metadata = registry.getToolMetadata(tool);
        String release = publicationId(metadata);
        if (release == null || !release.equals(input.path("releaseId").asText()) || !allowedRevision(task, catalog, tool))
            return result("PUBLISHED_TEMPLATE_NOT_AUTHORIZED", Map.of(), true);
        var values = input.path("parameters");
        if (!validParameters(task, catalog, tool, values))
            return result("INVALID_TEMPLATE_PARAMETERS", Map.of(), true);
        if (schedule && temporalDispatch != null) return temporalDispatch.submit(task, request);
        var parameters = json.convertValue(values, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        parameters.put(EXPECTED_RELEASE, release);
        String invocation = caller.path("receiptId").asText();
        var startedAt = Instant.now().toString();
        var execution = invoke(task, catalog, tool, invocation, parameters, Map.of());
        var output = execution.output();
        var receipt = new LinkedHashMap<String, Object>(Map.of("tool", tool, "releaseId", release,
            "startedAt", startedAt, "finishedAt", Instant.now().toString()));
        if (output == null) return result("TEMPLATE_EXECUTION_REJECTED", receipt, true);
        boolean javaExecution = directRequest(request);
        Object data = output.isSuccess()
            ? javaExecution ? runtime.resolveOutputForEvidenceReview(output) : output.getData()
            : output;
        var bytes = evidence.bytes(data);
        var saved = evidence.archive(task, "execution-template-" + invocation, "native-template-result.json", bytes);
        receipt.put("evidenceRef", saved.id());
        receipt.put("sha256", com.chatchat.api.assets.UserAssetService.hash(bytes));
        if (output.isSuccess() && !javaExecution) receipt.put("data", json.valueToTree(output.getData()));
        return result(output.isSuccess() ? "SUCCEEDED" : "TEMPLATE_EXECUTION_REJECTED", receipt, !output.isSuccess());
    }

    private boolean validParameters(CodingTaskContract task, JsonNode catalog, String tool, JsonNode values) {
        var schema = json.valueToTree(registry.getToolMetadata(tool).getMetadata().get("inputSchema"));
        var names = values.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (Set.of(EXPECTED_RELEASE, "tenantId", "userId", "agentId").contains(name)
                    || !schema.path("properties").has(name)) return false;
        }
        return validPublishedParameters(schema, values, task.scope(), catalog.path("agentId").asText());
    }

    static boolean validPublishedParameters(JsonNode schema, JsonNode values, KernelDataScope scope, String agentId) {
        var supplied = (com.fasterxml.jackson.databind.node.ObjectNode) values.deepCopy();
        var identity = Map.of("tenantId", scope.tenantId(), "userId", scope.userId(), "agentId", agentId);
        schema.path("properties").fields().forEachRemaining(property -> {
            String key = property.getKey();
            if (identity.containsKey(key)) supplied.put(key, identity.get(key));
            else if (!supplied.has(key) && property.getValue().has("default"))
                supplied.set(key, property.getValue().path("default"));
        });
        try {
            ToolReleaseSchemas.validate(schema, supplied);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private com.chatchat.agents.runtime.tool.ToolRuntimeExecution invoke(CodingTaskContract task, JsonNode catalog,
            String tool, String requestId, Map<String, Object> parameters, Map<String, ?> extra) {
        var scope = task.scope();
        var attributes = new LinkedHashMap<String, Object>(extra);
        attributes.put("authorizationAgentId", catalog.path("agentId").asText());
        attributes.put("__agentRunId", scope.runId());
        attributes.put("toolRegistryRevisions", Map.of(tool, catalog.path("tools").path(tool).asLong()));
        attributes.put("toolRetryAttempts", 0);
        return runtime.execute(ToolRuntimeRequest.builder().toolName(tool).runtimeMode("analysis")
            .tenantId(scope.tenantId()).userId(scope.userId()).requestId(requestId).allowedTools(List.of(tool))
            .toolInput(ToolInput.builder().requestId(requestId).userId(scope.userId()).parameters(parameters).build())
            .attributes(attributes).build());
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

    static String publicationId(ToolMetadata tool) {
        if (tool == null || !tool.isAgentCompatible() || !tool.isUserVisible() || tool.getDescription() == null
                || tool.getMetadata() == null || !(tool.getMetadata().get("inputSchema") instanceof Map<?, ?>)) return null;
        var publisher = TemplateWorkflowMetadata.publisher(tool);
        return Boolean.TRUE.equals(publisher.get("templateCapability"))
            && "template-capability.v1".equals(publisher.get("schemaVersion"))
            && publisher.get("reviewedTemplateRelease") instanceof String id && !id.isBlank() ? id : null;
    }

    private Map<String, Object> result(String status, Map<String, Object> data, boolean error) {
        var payload = new LinkedHashMap<String, Object>(data);
        payload.put("status", status);
        return Map.of("isError", error, "structuredContent", payload,
            "content", List.of(Map.of("type", "text", "text", new String(evidence.bytes(payload), java.nio.charset.StandardCharsets.UTF_8))));
    }
}
