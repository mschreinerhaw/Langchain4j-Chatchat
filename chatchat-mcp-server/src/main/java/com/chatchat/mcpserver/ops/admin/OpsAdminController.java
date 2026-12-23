package com.chatchat.mcpserver.ops.admin;

import com.chatchat.mcpserver.ops.command.CommandTemplateConfig;
import com.chatchat.mcpserver.ops.command.CommandTemplateService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.http.HttpRequestToolResult;
import com.chatchat.mcpserver.ops.http.HttpRequestToolService;
import com.chatchat.mcpserver.ops.jmx.JmxMonitorResult;
import com.chatchat.mcpserver.ops.jmx.JmxMonitorService;
import com.chatchat.mcpserver.ops.jmx.JmxTemplateConfig;
import com.chatchat.mcpserver.ops.jmx.JmxTemplateService;
import com.chatchat.mcpserver.ops.ssh.LinuxCommandResult;
import com.chatchat.mcpserver.ops.ssh.LinuxCommandService;
import com.chatchat.mcpserver.ops.tool.OpsMcpToolPublisher;
import com.chatchat.mcpserver.ops.ssh.SshHostConfig;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.search.index.McpAssetLuceneIndexService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/ops")
public class OpsAdminController {

    private final SshHostConfigService hostConfigService;
    private final HttpEndpointConfigService httpEndpointConfigService;
    private final CommandTemplateService templateService;
    private final JmxTemplateService jmxTemplateService;
    private final JmxMonitorService jmxMonitorService;
    private final OpsMcpToolPublisher publisher;
    private final LinuxCommandService linuxCommandService;
    private final HttpRequestToolService httpRequestToolService;
    private final McpAssetLuceneIndexService assetLuceneIndexService;

    @GetMapping("/ssh-hosts")
    public ApiResponse<List<SshHostConfig>> listHosts() {
        return ApiResponse.success(hostConfigService.listAll());
    }

    @PostMapping("/ssh-hosts")
    public ApiResponse<SshHostConfig> createHost(@RequestBody SshHostConfig request) {
        SshHostConfig saved = hostConfigService.create(request);
        publisher.refresh();
        assetLuceneIndexService.upsertSshHost(saved);
        return ApiResponse.success(saved, "SSH host created");
    }

    @PutMapping("/ssh-hosts/{id}")
    public ApiResponse<SshHostConfig> updateHost(@PathVariable("id") String id,
                                                 @RequestBody SshHostConfig request) {
        SshHostConfig saved = hostConfigService.update(id, request);
        publisher.refresh();
        assetLuceneIndexService.upsertSshHost(saved);
        return ApiResponse.success(saved, "SSH host updated");
    }

    @PostMapping("/ssh-hosts/{id}/enabled")
    public ApiResponse<Void> setSshHostEnabled(@PathVariable("id") String id,
            @org.springframework.web.bind.annotation.RequestParam("enabled") boolean enabled) {
        var saved = hostConfigService.setEnabled(id, enabled);
        publisher.refresh();
        assetLuceneIndexService.upsertSshHost(saved);
        return ApiResponse.success(null, enabled ? "已启用" : "已停用");
    }

    @DeleteMapping("/ssh-hosts/{id}")
    public ApiResponse<Void> deleteHost(@PathVariable("id") String id) {
        hostConfigService.delete(id);
        publisher.refresh();
        assetLuceneIndexService.refresh("ssh_host");
        return ApiResponse.success(null, "SSH host deleted");
    }

    @PostMapping("/ssh-hosts/test")
    public ApiResponse<LinuxCommandResult> testHost(@RequestBody SshHostConfig request) {
        return ApiResponse.success(linuxCommandService.testConnection(request), "SSH host tested");
    }

    @GetMapping("/http-endpoints")
    public ApiResponse<List<HttpEndpointConfig>> listHttpEndpoints() {
        return ApiResponse.success(httpEndpointConfigService.listAll());
    }

    @PostMapping("/http-endpoints")
    public ApiResponse<HttpEndpointConfig> createHttpEndpoint(@RequestBody HttpEndpointConfig request) {
        HttpEndpointConfig saved = httpEndpointConfigService.create(request);
        publisher.refresh();
        assetLuceneIndexService.upsertHttpEndpoint(saved);
        return ApiResponse.success(saved, "HTTP endpoint created");
    }

    @PutMapping("/http-endpoints/{id}")
    public ApiResponse<HttpEndpointConfig> updateHttpEndpoint(@PathVariable("id") String id,
                                                              @RequestBody HttpEndpointConfig request) {
        HttpEndpointConfig saved = httpEndpointConfigService.update(id, request);
        publisher.refresh();
        assetLuceneIndexService.upsertHttpEndpoint(saved);
        return ApiResponse.success(saved, "HTTP endpoint updated");
    }

    @PostMapping("/http-endpoints/{id}/enabled")
    public ApiResponse<Void> setHttpEndpointEnabled(@PathVariable("id") String id,
            @org.springframework.web.bind.annotation.RequestParam("enabled") boolean enabled) {
        var saved = httpEndpointConfigService.setEnabled(id, enabled);
        publisher.refresh();
        assetLuceneIndexService.upsertHttpEndpoint(saved);
        return ApiResponse.success(null, enabled ? "已启用" : "已停用");
    }

    @DeleteMapping("/http-endpoints/{id}")
    public ApiResponse<Void> deleteHttpEndpoint(@PathVariable("id") String id) {
        httpEndpointConfigService.delete(id);
        publisher.refresh();
        assetLuceneIndexService.refresh("http_endpoint");
        return ApiResponse.success(null, "HTTP endpoint deleted");
    }

    @PostMapping("/http-endpoints/test-auth")
    public ApiResponse<com.chatchat.mcpserver.ops.http.GatewaySessions.Probe> testAuthentication(
            @RequestBody HttpRequestToolService.AuthenticationDraft draft) {
        var result = httpRequestToolService.testAuthentication(draft);
        return ApiResponse.success(result, result.message());
    }

    @PostMapping("/http-endpoints/{id}/test-gateway")
    public ApiResponse<com.chatchat.mcpserver.ops.http.GatewaySessions.Probe> testGateway(@PathVariable("id") String id) {
        var result = httpRequestToolService.testGateway(httpEndpointConfigService.getById(id));
        return ApiResponse.success(result, result.message());
    }

    @PostMapping("/http-endpoints/test")
    public ApiResponse<HttpRequestToolResult> testHttpEndpoint(@RequestBody HttpEndpointConfig request) {
        return ApiResponse.success(httpRequestToolService.execute(request, Map.of("sourceTaskId", "asset-center")), "HTTP endpoint tested");
    }

    @PostMapping("/http-endpoints/test-with-arguments")
    public ApiResponse<HttpRequestToolResult> testHttpEndpointWithArguments(
        @RequestBody HttpEndpointTestRequest request) {
        if (request == null || request.asset() == null) {
            throw new IllegalArgumentException("HTTP endpoint asset is required");
        }
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (request.arguments() != null) {
            arguments.putAll(request.arguments());
        }
        arguments.put("sourceTaskId", "asset-center");
        return ApiResponse.success(httpRequestToolService.execute(request.asset(), arguments), "HTTP endpoint tested");
    }

    @GetMapping("/command-templates")
    public ApiResponse<List<CommandTemplateConfig>> listTemplates() {
        return ApiResponse.success(templateService.listAll());
    }

    @PostMapping("/command-templates")
    public ApiResponse<CommandTemplateConfig> createTemplate(@RequestBody CommandTemplateConfig request) {
        return ApiResponse.success(templateService.save(request), "Command template created");
    }

    @PutMapping("/command-templates/{id}")
    public ApiResponse<CommandTemplateConfig> updateTemplate(@PathVariable("id") String id,
                                                             @RequestBody CommandTemplateConfig request) {
        return ApiResponse.success(templateService.update(id, request), "Command template updated");
    }

    @DeleteMapping("/command-templates/{id}")
    public ApiResponse<Void> deleteTemplate(@PathVariable("id") String id) {
        templateService.delete(id);
        return ApiResponse.success(null, "Command template deleted");
    }

    @GetMapping("/jmx-templates")
    public ApiResponse<List<JmxTemplateConfig>> listJmxTemplates() {
        return ApiResponse.success(jmxTemplateService.listAll());
    }

    @PostMapping("/jmx-templates")
    public ApiResponse<JmxTemplateConfig> createJmxTemplate(@RequestBody JmxTemplateConfig request) {
        JmxTemplateConfig saved = jmxTemplateService.save(request);
        publisher.refresh();
        return ApiResponse.success(saved, "JMX template created");
    }

    @PutMapping("/jmx-templates/{id}")
    public ApiResponse<JmxTemplateConfig> updateJmxTemplate(@PathVariable("id") String id,
                                                            @RequestBody JmxTemplateConfig request) {
        JmxTemplateConfig saved = jmxTemplateService.update(id, request);
        publisher.refresh();
        return ApiResponse.success(saved, "JMX template updated");
    }

    @DeleteMapping("/jmx-templates/{id}")
    public ApiResponse<Void> deleteJmxTemplate(@PathVariable("id") String id) {
        jmxTemplateService.delete(id);
        publisher.refresh();
        return ApiResponse.success(null, "JMX template deleted");
    }

    @PostMapping("/jmx-templates/test")
    public ApiResponse<JmxMonitorResult> testJmxTemplate(@RequestBody JmxTemplateConfig request) {
        JmxTemplateConfig normalized = jmxTemplateService.saveTransient(request);
        return ApiResponse.success(jmxMonitorService.test(normalized), "JMX template tested");
    }

    @PostMapping("/refresh-tools")
    public ApiResponse<Map<String, Object>> refreshTools() {
        publisher.refresh();
        Map<String, Object> indexSummary = assetLuceneIndexService.refreshAll();
        return ApiResponse.success(Map.of("refreshed", true, "assetIndex", indexSummary), "Ops MCP tools refreshed");
    }

    public record HttpEndpointTestRequest(HttpEndpointConfig asset, Map<String, Object> arguments) {
    }
}
