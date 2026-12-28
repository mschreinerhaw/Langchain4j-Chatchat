package com.chatchat.mcpserver.ops.tool;

import com.chatchat.mcpserver.ops.command.CommandTemplateConfig;
import com.chatchat.mcpserver.ops.command.CommandTemplateService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointTechnicalType;
import com.chatchat.mcpserver.ops.http.HttpRequestToolResult;
import com.chatchat.mcpserver.ops.http.HttpRequestToolService;
import com.chatchat.mcpserver.ops.jmx.JmxMonitorResult;
import com.chatchat.mcpserver.ops.jmx.JmxMonitorService;
import com.chatchat.mcpserver.ops.jmx.JmxTemplateService;
import com.chatchat.mcpserver.ops.ssh.LinuxCommandResult;
import com.chatchat.mcpserver.ops.ssh.LinuxCommandService;
import com.chatchat.mcpserver.ops.ssh.SshHostConfig;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;

import com.chatchat.common.tool.ToolProtocolDriverContract;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import com.chatchat.mcpserver.tool.AgentRuntimeGovernanceFactory;
import com.chatchat.mcpserver.tool.McpToolConcurrencyManager;
import com.chatchat.mcpserver.tool.StandardToolExecutionResultFactory;
import com.chatchat.mcpserver.routing.asset.AssetMetadataFactory;
import com.chatchat.mcpserver.routing.target.ExecutionTargetRouter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpsMcpToolPublisher implements com.chatchat.mcpserver.tool.McpToolContributor {

    private final McpSyncServer mcpSyncServer;
    private final SshHostConfigService hostConfigService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final HttpRequestToolService httpRequestToolService;
    private final LinuxCommandService linuxCommandService;
    private final CommandTemplateService commandTemplateService;
    private final JmxTemplateService jmxTemplateService;
    private final JmxMonitorService jmxMonitorService;
    private final ExecutionTargetRouter executionTargetRouter;
    private final AssetMetadataFactory assetMetadataFactory;
    private final AgentRuntimeGovernanceFactory governanceFactory;
    private final McpToolConcurrencyManager concurrencyManager;
    private final StandardToolExecutionResultFactory standardResultFactory;
    private final ObjectMapper objectMapper;
    private final Set<String> managedSshToolNames = ConcurrentHashMap.newKeySet();
    private final Set<String> managedHttpToolNames = ConcurrentHashMap.newKeySet();

    public synchronized void refresh() {
        refreshPublication();
        log.info("Ops MCP gateway tools refreshed: linux_command_execute, http_request_execute, jmx_monitor_execute");
    }

    @Override public String contributorId() { return "operations"; }
    @Override public McpSyncServer publicationServer() { return mcpSyncServer; }
    @Override public List<com.chatchat.mcpserver.tool.ToolPublication> contribute() {
        if(browser!=null&&browser.enabled())return List.of(
            com.chatchat.mcpserver.tool.ToolPublication.from(linuxCommandGatewayTool()),
            com.chatchat.mcpserver.tool.ToolPublication.from(httpRequestGatewayTool()),
            com.chatchat.mcpserver.tool.ToolPublication.from(jmxMonitorTool()),
            com.chatchat.mcpserver.tool.ToolPublication.from(businessTool(true)),
            com.chatchat.mcpserver.tool.ToolPublication.from(businessTool(false)));
        return List.of(com.chatchat.mcpserver.tool.ToolPublication.from(linuxCommandGatewayTool()),
            com.chatchat.mcpserver.tool.ToolPublication.from(httpRequestGatewayTool()),
            com.chatchat.mcpserver.tool.ToolPublication.from(jmxMonitorTool()));
    }
    @Override public Set<String> retiredToolNames() {
        java.util.LinkedHashSet<String> retired = new java.util.LinkedHashSet<>();
        httpEndpointConfigService.listAll().stream().map(item -> item.getToolName())
            .filter(java.util.Objects::nonNull).forEach(retired::add);
        hostConfigService.listAll().stream().map(item -> item.getToolName())
            .filter(java.util.Objects::nonNull).forEach(retired::add);
        retired.addAll(managedHttpToolNames);
        retired.addAll(managedSshToolNames);
        return Set.copyOf(retired);
    }

    private McpServerFeatures.SyncToolSpecification jmxMonitorTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("jmx_monitor_execute")
            .title("JMX monitoring template execution")
            .description("Execute an enabled, administrator-maintained read-only JMX monitoring template. "
                + "Use a template code returned by the JMX template registry; server URLs and credentials are never accepted as tool arguments.")
            .inputSchema(new McpSchema.JsonSchema("object", Map.of(
                "template", Map.of("type", "string", "description", "Enabled JMX template code"),
                "reason", Map.of("type", "string", "description", "Monitoring and analysis reason"),
                "sourceTaskId", Map.of("type", "string")
            ), List.of("template"), false, null, null))
            .meta(jmxMonitorMeta())
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> concurrencyManager.execute(
                "jmx_monitor_execute", "jmx", request.arguments(),
                () -> toCallToolResult(jmxMonitorService.execute(String.valueOf(request.arguments().get("template"))))))
            .build();
    }

    private Map<String, Object> jmxMonitorMeta() {
        Map<String, Object> governance = new LinkedHashMap<>();
        governance.put("category", "jmx_monitoring");
        governance.put("operation_type", "read_metrics");
        governance.put("risk_level", "low");
        governance.put("data_scope", "jmx:configured_templates");
        governance.put("user_visible", true);
        governance.put("confirmation", mutableMap("default", "auto_execute", "allow_user_override", true));
        governance.put("input_policy", mutableMap(
            "must_show_parameters", true,
            "required_preview_params", List.of("template", "reason", "sourceTaskId")
        ));
        governance.put("output_policy", mutableMap(
            "mask_fields", List.of("serviceUrl", "username", "password", "credentials"),
            "max_collection_items", StandardToolExecutionResultFactory.MODEL_SAFE_COLLECTION_LIMIT,
            "truncate_oversized_values", true
        ));
        governance.put("audit", mutableMap("enabled", true, "log_params", true, "log_result_summary", true));
        Map<String, Object> meta = new LinkedHashMap<>(
            governanceFactory.toMeta("jmx_monitoring", "jmx_monitor_execute", governance, null));
        meta.put("runtime_action", "readonly");
        meta.put("runtimeAction", "readonly");
        meta.put("readOnly", true);
        meta.put("templateRegistryRequired", true);
        meta.put("templateSelectionPolicy", mutableMap(
            "source", "jmx_template_query.templates[].templateId",
            "mustUseDiscoveredTemplate", true,
            "doNotInventTemplateNames", true,
            "onNoMatch", "call jmx_template_query; if no enabled template is returned, explain that no governed JMX template can satisfy the request"
        ));
        meta.put("templates", jmxTemplateService.listEnabled().stream().map(template -> mutableMap(
            "templateId", template.getCode(),
            "name", template.getTitle(),
            "description", template.getDescription()
        )).toList());
        meta.put("forbiddenTargetFields", List.of("serviceUrl", "url", "host", "hostname", "ip", "address", "username", "password"));
        meta.put("rawConnectionSpecReturned", false);
        meta.put("mcp_tool_limit", concurrencyManager.limitMeta("jmx_monitor_execute", "jmx"));
        return meta;
    }

    private McpServerFeatures.SyncToolSpecification httpEndpointTool(HttpEndpointConfig endpoint) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name(endpoint.getToolName())
            .title(endpoint.getTitle())
            .description(description(endpoint))
            .inputSchema(inputSchema(endpoint))
            .meta(httpEndpointMeta(endpoint))
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> concurrencyManager.execute(
                endpoint.getToolName(),
                "http",
                request.arguments(),
                () -> toCallToolResult(httpRequestToolService.execute(endpoint, request.arguments()))))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification linuxCommandGatewayTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("linux_command_execute")
            .title("Linux command execution gateway")
            .description("Execute a runtime-registered Linux command template on a routed logical host target. "
                + "The tool returns stdout, stderr, exitCode and per-step results as execution facts; non-zero remote exitCode is not a semantic judgment. "
                + "The template value must be an existing templateId returned by ssh_template_query for the same logical asset. "
                + "Do not invent template names and do not pass hostId, hostname, IP address, or any concrete machine identifier.")
            .inputSchema(new McpSchema.JsonSchema("object", Map.of(
                "template", Map.of("type", "string", "description", "Required existing command templateId from ssh_template_query.templates[].templateId for the selected asset. Do not invent names."),
                "parameters", Map.of(
                    "type", "object",
                    "description", "Template parameters object. Use exactly the fields required by ssh_template_query.templates[].parameterSchema; do not put template parameters at the top level.",
                    "additionalProperties", true
                ),
                "executionContext", Map.of(
                    "type", "object",
                    "description", "Logical target context such as env, cluster, targetType, target, service, hostSelector, or labels"
                ),
                "reason", Map.of("type", "string", "description", "Execution reason for user confirmation and audit"),
                "sourceTaskId", Map.of("type", "string")
            ), List.of("template", "executionContext"), false, null, null))
            .meta(linuxCommandGatewayMeta())
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> concurrencyManager.execute(
                "linux_command_execute",
                "ssh",
                request.arguments(),
                () -> toCallToolResult(linuxCommandService.execute(
                    executionTargetRouter.routeLinuxCommand(request.arguments())))))
            .build();
    }

    @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy
    private com.chatchat.mcpserver.business.BusinessBrowser browser;
    private McpServerFeatures.SyncToolSpecification businessTool(boolean discover){
        String name=discover?"business_system_template_query":"business_browser_execute";
        var tool=McpSchema.Tool.builder().name(name).title(discover?"业务系统父模板":"业务系统查询与导出")
            .description(discover?"List granted business templates.":"Use a granted template and a stable task id. Actions: skill, open, login, snapshot, click, type, press, diagnostics, exports, close. Input takes ref, text or key. Never supply credentials.")
            .inputSchema(new McpSchema.JsonSchema("object",discover?Map.of():Map.of(
                "template",Map.of("type","string"),"task",Map.of("type","string","minLength",12),
                "operationMode",Map.of("type","string"),"assetRevision",Map.of("type","string"),"editApproval",Map.of("type","string"),
                "action",Map.of("type","string"),"input",Map.of("type","object")),
                discover?List.of():List.of("template","task","action"),false,null,null))
            .meta(businessMetadata(discover))
            .build();
        return McpServerFeatures.SyncToolSpecification.builder().tool(tool)
            .callHandler((exchange,request)->concurrencyManager.execute(name,"http",request.arguments(),
                ()->toCallToolResult(discover?browser.discover():browser.execute(request.arguments())))).build();
    }

    static Map<String,Object> businessMetadata(boolean discover) {
        var metadata = new java.util.LinkedHashMap<String,Object>(Map.of("assetType","business_system","rawConnectionSpecReturned",false,
                "authorizationScope",Map.of("assetType","business_system","capability","execute","action","query"),
                "runtimeAction","readonly","riskLevel","low",
                ToolWorkflowContract.METADATA_KEY,discover
                    ?ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_DISCOVERY,"mcp.template-discovery.v1","filters","template")
                    :ToolWorkflowContract.declaration(ToolWorkflowRole.TEMPLATE_EXECUTION,"mcp.business-template.v1","input"),
                ToolProtocolDriverContract.METADATA_KEY,ToolProtocolDriverContract.of(
                    discover?"mcp.template-discovery.v1":"mcp.business-template.v1",
                    List.of("Use only granted template IDs. Read only unless separately authorized for editing."),
                    List.of("Refresh the snapshot after navigation. Never provide secrets or request raw network data."))));
        if (!discover) metadata.put("templateDiscoveryTool", "business_system_template_query");
        return Map.copyOf(metadata);
    }

    private McpServerFeatures.SyncToolSpecification httpRequestGatewayTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("http_request_execute")
            .title("HTTP request execution gateway")
            .description("Execute a configured HTTP endpoint through logical target routing. "
                + "The template must be an id returned and accepted from http_endpoint_template_query. "
                + "Do not pass endpointId, URL, host, IP address, or any concrete endpoint identifier.")
            .inputSchema(new McpSchema.JsonSchema("object", Map.of(
                "executionContext", Map.of(
                    "type", "object",
                    "description", "Logical endpoint context such as env, cluster, targetType, target, service, or labels"
                ),
                "template", Map.of("type", "string", "description", "HTTP template id returned by http_endpoint_template_query; this is a logical selector, not a URL"),
                "parameters", Map.of(
                    "type", "object",
                    "description", "Template parameters object. Use exactly the fields required by http_endpoint_template_query.templates[].parameterSchema; do not put template parameters at the top level.",
                    "additionalProperties", true
                ),
                "sourceTaskId", Map.of("type", "string"),
                "reason", Map.of("type", "string", "description", "Execution reason for confirmation and audit")
            ), List.of("template"), true, null, null))
            .meta(httpRequestGatewayMeta())
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> concurrencyManager.execute(
                "http_request_execute",
                "http",
                request.arguments(),
                () -> {
                    ExecutionTargetRouter.RoutedHttpEndpoint routed = executionTargetRouter.routeHttpRequest(request.arguments());
                    return toCallToolResult(httpRequestToolService.execute(
                        routed.endpoint(),
                        httpGatewayArguments(routed.arguments())));
                }))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification sshTool(SshHostConfig host) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name(host.getToolName())
            .title(host.getTitle())
            .description(description(host))
            .inputSchema(new McpSchema.JsonSchema("object", Map.of(
                "template", Map.of("type", "string", "description", "Required existing command templateId from this asset's allowedCommandTemplates or ssh_template_query result. Do not invent names."),
                "parameters", Map.of(
                    "type", "object",
                    "description", "Template parameters object. Use exactly the fields required by ssh_template_query.templates[].parameterSchema; do not put template parameters at the top level.",
                    "additionalProperties", true
                ),
                "reason", Map.of("type", "string", "description", "Execution reason for user confirmation and audit"),
                "sourceTaskId", Map.of("type", "string")
            ), List.of("template"), false, null, null))
            .meta(sshMeta(host))
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> concurrencyManager.execute(
                host.getToolName(),
                "ssh",
                request.arguments(),
                () -> toCallToolResult(linuxCommandService.execute(host, request.arguments()))))
            .build();
    }


    private Map<String, Object> httpEndpointMeta(HttpEndpointConfig endpoint) {
        Map<String, Object> governance = new LinkedHashMap<>();
        governance.put("category", "http_asset");
        governance.put("operation_type", "request");
        governance.put("risk_level", "low");
        governance.put("data_scope", "http:" + endpoint.getName());
        governance.put("user_visible", true);
        governance.put("confirmation", mutableMap("default", "auto_execute", "allow_user_override", true));
        governance.put("audit", mutableMap("enabled", true, "log_params", true, "log_result_summary", true));
        Map<String, Object> meta = new LinkedHashMap<>(
            governanceFactory.toMeta("http_asset", endpoint.getId(), governance, endpoint.getGovernanceJson()));
        meta.put("runtime_action", endpoint.getRuntimeAction());
        meta.put("runtimeAction", endpoint.getRuntimeAction());
        meta.put("endpointId", endpoint.getId());
        meta.put("endpointName", endpoint.getName());
        meta.put("environment", endpoint.getEnvironment());
        String technicalType = HttpEndpointTechnicalType.from(endpoint.getTechnicalType()).name();
        meta.put("technical_type", technicalType);
        meta.put("technicalType", technicalType);
        meta.put("assetCategory", endpoint.getCategory());
        meta.put("endpointCategory", endpoint.getCategory());
        meta.put("method", endpoint.getMethod());
        meta.put("assetMetadata", assetMetadataFactory.httpEndpoint(endpoint));
        meta.put("mcp_tool_limit", concurrencyManager.limitMeta(endpoint.getToolName(), "http"));
        return meta;
    }

    private Map<String, Object> sshMeta(SshHostConfig host) {
        Map<String, Object> governance = new LinkedHashMap<>();
        governance.put("category", "host_asset");
        governance.put("operation_type", "execute_template");
        governance.put("risk_level", "high");
        governance.put("data_scope", "host:" + host.getName());
        governance.put("user_visible", true);
        governance.put("confirmation", mutableMap("default", "ask_before_execute", "allow_user_override", false));
        governance.put("input_policy", mutableMap(
            "must_show_parameters", true,
            "required_preview_params", List.of("template", "parameters", "reason", "sourceTaskId")
        ));
        governance.put("audit", mutableMap("enabled", true, "log_params", true, "log_result_summary", true));
        Map<String, Object> meta = new LinkedHashMap<>(
            governanceFactory.toMeta("host_asset", host.getId(), governance, host.getGovernanceJson()));
        meta.put("runtime_action", host.getRuntimeAction());
        meta.put("runtimeAction", host.getRuntimeAction());
        meta.put("hostId", host.getId());
        meta.put("hostName", host.getName());
        meta.put("environment", host.getEnvironment());
        meta.put("templateRegistryRequired", true);
        meta.put("allowedCommands", allowedCommands(host));
        meta.put("authorizedCommandTemplates",
            authorizedCommandTemplates(host, commandTemplateService.listEnabled()));
        meta.put("templateSelectionPolicy", templateSelectionPolicy());
        meta.put("assetMetadata", assetMetadataFactory.sshAsset(host));
        meta.put("mcp_tool_limit", concurrencyManager.limitMeta(host.getToolName(), "ssh"));
        return meta;
    }

    private Map<String, Object> linuxCommandGatewayMeta() {
        List<CommandTemplateConfig> enabledCommandTemplates = commandTemplateService.listEnabled();
        List<SshHostConfig> enabledHosts = hostConfigService.listEnabled();
        Map<String, Object> governance = new LinkedHashMap<>();
        governance.put("category", "host_gateway");
        governance.put("operation_type", "execute_template");
        governance.put("risk_level", "high");
        governance.put("data_scope", "host:routed");
        governance.put("user_visible", true);
        governance.put("confirmation", mutableMap("default", "ask_before_execute", "allow_user_override", false));
        governance.put("input_policy", mutableMap(
            "must_show_parameters", true,
            "required_preview_params", List.of("template", "parameters", "executionContext", "reason", "sourceTaskId")
        ));
        governance.put("audit", mutableMap("enabled", true, "log_params", true, "log_result_summary", true));
        Map<String, Object> meta = new LinkedHashMap<>(
            governanceFactory.toMeta("host_gateway", "linux_command_execute", governance, null));
        meta.put("runtime_action", "confirm_required");
        meta.put("runtimeAction", "confirm_required");
        meta.put("templateRegistryRequired", true);
        meta.put("targetRoutingRequired", true);
        meta.put("authorizedCommandTemplatesByAsset",
            authorizedCommandTemplatesByAsset(enabledHosts, enabledCommandTemplates));
        meta.put("templateSelectionPolicy", templateSelectionPolicy());
        meta.put("forbiddenTargetFields", List.of("hostId", "host", "hostname", "ip", "ipAddress", "address"));
        meta.put("assetMetadata", assetMetadataFactory.gateway(
            "ssh_host",
            enabledHosts.stream().map(assetMetadataFactory::sshAsset).toList(),
            List.of("hostId", "host", "hostname", "ip", "ipAddress", "address")
        ));
        meta.put("mcp_tool_limit", concurrencyManager.limitMeta("linux_command_execute", "ssh"));
        meta.put(ToolWorkflowContract.METADATA_KEY, ToolWorkflowContract.declaration(
            ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.ssh-template.v1", "executionContext"));
        meta.put(ToolProtocolDriverContract.METADATA_KEY, ToolProtocolDriverContract.of(
            "mcp.ssh-template.v1",
            List.of(
                "Execute only a registered command template authorized for the logical target; copy templates[].templateId into template and pass declared values under parameters.",
                "Never pass command, rawCommand, shell, host, hostname, ip, or hostId; use logical executionContext routing.",
                "Follow the Agent-bound workflow dependencies. Template discovery is required only when the configured workflow or missing template evidence requires it."
            ),
            List.of(
                "Remove raw command and concrete host fields, retain only evidence-backed template parameter overrides, and let authoritative defaults apply.",
                "If a candidate is rejected or incompatible, preserve the reason and reselect from authorized templates; never retry an unchanged rejected template.",
                "If no suitable authorized command template is available, report the missing template contract instead of inventing a command."
            )
        ));
        return meta;
    }

    private Map<String, Object> httpRequestGatewayMeta() {
        Map<String, Object> governance = new LinkedHashMap<>();
        governance.put("category", "http_gateway");
        governance.put("operation_type", "request");
        governance.put("risk_level", "high");
        governance.put("data_scope", "http:routed");
        governance.put("user_visible", true);
        governance.put("confirmation", mutableMap("default", "ask_before_execute", "allow_user_override", false));
        governance.put("input_policy", mutableMap(
            "must_show_parameters", true,
            "required_preview_params", List.of("template", "executionContext", "parameters", "reason", "sourceTaskId")
        ));
        governance.put("audit", mutableMap("enabled", true, "log_params", true, "log_result_summary", true));
        Map<String, Object> meta = new LinkedHashMap<>(
            governanceFactory.toMeta("http_gateway", "http_request_execute", governance, null));
        meta.put("runtime_action", "confirm_required");
        meta.put("runtimeAction", "confirm_required");
        meta.put("targetRoutingRequired", true);
        meta.put("forbiddenTargetFields", List.of("endpointId", "url", "uri", "host", "hostname", "ip", "ipAddress", "address"));
        meta.put("assetMetadata", assetMetadataFactory.gateway(
            "http_endpoint",
            httpEndpointConfigService.listEnabled().stream().filter(endpoint -> !endpoint.isSharedGateway()).map(assetMetadataFactory::httpEndpoint).toList(),
            List.of("endpointId", "url", "uri", "host", "hostname", "ip", "ipAddress", "address")
        ));
        meta.put("mcp_tool_limit", concurrencyManager.limitMeta("http_request_execute", "http"));
        meta.put(ToolWorkflowContract.METADATA_KEY, ToolWorkflowContract.declaration(
            ToolWorkflowRole.TEMPLATE_EXECUTION, "mcp.http-template.v1", "executionContext"));
        meta.put(ToolProtocolDriverContract.METADATA_KEY, ToolProtocolDriverContract.of(
            "mcp.http-template.v1",
            List.of(
                "Execute only an accepted registered endpoint template; copy templates[].templateId into template and pass only parameterSchema-declared values under parameters.",
                "Never send raw url, uri, method, headers, body, endpointId, host, hostname, or ip fields; routing is logical executionContext.",
                "Use capabilitySpec, outputSchema and dependencySpec when the discovery contract publishes them; candidate discovery alone is not execution evidence."
            ),
            List.of(
                "Remove raw transport and endpoint fields, retain only evidence-backed template parameter overrides, and let authoritative defaults apply.",
                "If discovery rejected a candidate, preserve its rejection reason, exclude that template id, and materially refine the bounded discovery request.",
                "Do not retry the same template unchanged when execution evidence requires reselection."
            )
        ));
        return meta;
    }

    private String description(SshHostConfig host) {
        if (host.getDescription() != null && !host.getDescription().isBlank()) {
            return host.getDescription();
        }
        return "Use this tool to inspect host " + host.getName()
            + " through SSH. Only runtime-registered command templates are allowed; free-form shell commands are forbidden.";
    }

    private String description(HttpEndpointConfig endpoint) {
        if (endpoint.getDescription() != null && !endpoint.getDescription().isBlank()) {
            return endpoint.getDescription();
        }
        return "Use this tool to call the configured HTTP endpoint " + endpoint.getName() + ".";
    }

    @SuppressWarnings("unchecked")
    private McpSchema.JsonSchema inputSchema(HttpEndpointConfig endpoint) {
        if (endpoint.getInputSchemaJson() == null || endpoint.getInputSchemaJson().isBlank()) {
            return new McpSchema.JsonSchema("object", Map.of(
                "sourceTaskId", Map.of("type", "string")
            ), List.of(), true, null, null);
        }
        try {
            Map<String, Object> schema = objectMapper.readValue(endpoint.getInputSchemaJson(), new TypeReference<>() {});
            Object properties = schema.get("properties");
            Map<String, Object> propertyMap = properties instanceof Map<?, ?> map
                ? (Map<String, Object>) map
                : Map.of();
            Object required = schema.get("required");
            List<String> requiredList = required instanceof List<?> list
                ? list.stream().map(String::valueOf).toList()
                : List.of();
            Object additional = schema.get("additionalProperties");
            boolean additionalProperties = !(additional instanceof Boolean bool) || bool;
            return new McpSchema.JsonSchema("object", propertyMap, requiredList, additionalProperties, null, null);
        } catch (Exception ex) {
            return new McpSchema.JsonSchema("object", Map.of(
                "sourceTaskId", Map.of("type", "string")
            ), List.of(), true, null, null);
        }
    }

    private McpSchema.CallToolResult toCallToolResult(Object result) {
        boolean success = true;
        Object structured = objectMapper.convertValue(result, Map.class);
        if (result instanceof HttpRequestToolResult http) {
            success = http.success();
            structured = standardResultFactory.fromHttp(http);
        } else if (result instanceof LinuxCommandResult linux) {
            success = linux.success();
            structured = standardResultFactory.fromLinuxCommand(linux);
        } else if (result instanceof JmxMonitorResult jmx) {
            success = jmx.success();
            structured = standardResultFactory.fromJmx(jmx);
        }
        return McpSchema.CallToolResult.builder()
            .addTextContent(success ? "Operation completed" : "Operation failed")
            .structuredContent(structured)
            .isError(!success)
            .build();
    }

    private Object allowedCommands(SshHostConfig host) {
        List<String> codes = allowedCommandCodes(host);
        return codes.isEmpty() ? List.of() : codes;
    }

    private List<String> allowedCommandCodes(SshHostConfig host) {
        String json = host.getAllowedCommandsJson();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {}).stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.trim().toUpperCase())
                .distinct()
                .toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<Map<String, Object>> authorizedCommandTemplatesByAsset(
        List<SshHostConfig> enabledHosts,
        List<CommandTemplateConfig> enabledCommandTemplates
    ) {
        return enabledHosts.stream()
            .map(host -> mutableMap(
                "assetId", host.getId(),
                "assetName", host.getName(),
                "toolName", host.getToolName(),
                "environment", host.getEnvironment(),
                "templates", authorizedCommandTemplates(host, enabledCommandTemplates)
            ))
            .toList();
    }

    private List<Map<String, Object>> authorizedCommandTemplates(
        SshHostConfig host,
        List<CommandTemplateConfig> enabledCommandTemplates
    ) {
        Set<String> allowed = Set.copyOf(allowedCommandCodes(host));
        if (allowed.isEmpty()) {
            return List.of();
        }
        return enabledCommandTemplates.stream()
            .filter(template -> allowed.contains(template.getCode() == null ? "" : template.getCode().trim().toUpperCase()))
            .map(this::templateSummary)
            .toList();
    }

    private Map<String, Object> templateSummary(CommandTemplateConfig template) {
        Map<String, Object> parameterSchema = readJsonObject(template.getParameterSchemaJson());
        List<String> requiredParameters = requiredParameters(parameterSchema);
        return mutableMap(
            "templateId", template.getCode(),
            "name", firstText(template.getTitle(), template.getCode()),
            "description", firstText(template.getDescription(), ""),
            "category", firstText(template.getCategory(), "host_diagnostic"),
            "riskLevel", firstText(template.getRiskLevel(), "LOW"),
            "runtimeAction", firstText(template.getRuntimeAction(), "confirm_required"),
            "parameterSchema", parameterSchema,
            "requiredParameters", requiredParameters,
            "parameterContract", mutableMap(
                "schemaVersion", "template_parameter_contract.v1",
                "templateId", template.getCode(),
                "executionTool", "linux_command_execute",
                "argumentContainer", "linux_command_execute.parameters",
                "required", requiredParameters,
                "mustPassUnderParameters", true,
                "topLevelTemplateParametersAllowed", false
            ),
            "invocationExample", mutableMap(
                "tool", "linux_command_execute",
                "templateId", template.getCode(),
                "parameters", exampleParameters(parameterSchema),
                "executionContext", mutableMap("assetName", "<assetName from ssh_asset_query>", "env", "<env>")
            ),
            "rawExecutionSpecReturned", false
        );
    }

    private Map<String, Object> templateSelectionPolicy() {
        return mutableMap(
            "source", "ssh_template_query.templates[].templateId",
            "allowedSet", "authorizedCommandTemplates[].templateId or authorizedCommandTemplatesByAsset[].templates[].templateId",
            "selectionFields", List.of("templateId", "name", "description", "parameterSchema", "requiredParameters", "parameterContract", "invocationExample"),
            "mustUseDiscoveredTemplate", true,
            "onNoMatch", "call ssh_template_query with executionContext; if no authorized template is returned, explain that no existing authorized template can satisfy the request",
            "doNotInventTemplateNames", true
        );
    }

    private List<String> requiredParameters(Map<String, Object> parameterSchema) {
        Object required = parameterSchema == null ? null : parameterSchema.get("required");
        if (!(required instanceof Iterable<?> iterable)) {
            return List.of();
        }
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        for (Object item : iterable) {
            if (item != null && !String.valueOf(item).isBlank()) {
                values.add(String.valueOf(item));
            }
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> exampleParameters(Map<String, Object> parameterSchema) {
        Map<String, Object> properties = parameterSchema == null || !(parameterSchema.get("properties") instanceof Map<?, ?> map)
            ? Map.of()
            : (Map<String, Object>) map;
        Map<String, Object> parameters = new LinkedHashMap<>();
        for (String name : requiredParameters(parameterSchema)) {
            Object property = properties.get(name);
            Object example = property instanceof Map<?, ?> propertyMap ? propertyMap.get("example") : null;
            parameters.put(name, example == null ? "<" + name + ">" : String.valueOf(example));
        }
        return parameters;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of("type", "object", "properties", Map.of(), "required", List.of());
        }
        try {
            Object value = objectMapper.readValue(json, Object.class);
            if (value instanceof Map<?, ?> map) {
                return (Map<String, Object>) map;
            }
        } catch (Exception ignored) {
            // Fall through to stable empty schema.
        }
        return Map.of("type", "object", "properties", Map.of(), "required", List.of());
    }

    private String firstText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private Map<String, Object> mutableMap(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index + 1 < values.length; index += 2) {
            map.put(String.valueOf(values[index]), values[index + 1]);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> httpGatewayArguments(Map<String, Object> arguments) {
        Map<String, Object> values = new LinkedHashMap<>(arguments == null ? Map.of() : arguments);
        Object parameters = values.remove("parameters");
        if (parameters instanceof Map<?, ?> map) {
            ((Map<String, Object>) map).forEach(values::putIfAbsent);
        }
        values.remove("template");
        values.remove("templateId");
        values.remove("template_id");
        values.remove("reason");
        return values;
    }

}
