package com.chatchat.agents.runtime.plan.template;

import com.chatchat.common.mcp.capability.McpTemplateSelectionScope;
import com.chatchat.common.tool.ToolMetadata;
import java.util.*;

/** One view of publisher metadata for direct descriptors and registered MCP envelopes. */
public final class TemplateWorkflowMetadata {
    private TemplateWorkflowMetadata() {}

    public static Map<String,Object> publisher(ToolMetadata tool) {
        if (tool == null || tool.getMetadata() == null) return Map.of();
        Map<String,Object> result=new LinkedHashMap<>();
        Object nested=tool.getMetadata().get("mcpToolMeta");
        if(nested instanceof Map<?,?> map) map.forEach((k,v)->{if(k!=null)result.put(k.toString(),v);});
        result.putAll(tool.getMetadata());
        return Collections.unmodifiableMap(result);
    }

    public static Optional<McpTemplateSelectionScope> fixedScope(ToolMetadata tool) {
        return McpTemplateSelectionScope.fromToolMetadata(publisher(tool))
            .filter(McpTemplateSelectionScope::fixedBindingAuthority);
    }

    public static boolean templateOwnsTarget(Object type) {
        return "api_service".equals(type) || "http_endpoint".equals(type);
    }

    public static String assetType(ToolMetadata tool) {
        Map<String,Object> meta=publisher(tool);
        for(String key:List.of("assetType","asset_type")) {
            Object value=meta.get(key);
            if(value!=null && !value.toString().isBlank()) return value.toString().trim().toLowerCase(Locale.ROOT);
        }
        return fixedScope(tool).map(McpTemplateSelectionScope::assetType)
            .map(value->value.trim().toLowerCase(Locale.ROOT)).orElse(null);
    }

    /** Fixed bindings replace a generic discovery boundary, never another fixed publication.
     * This resolves capability coverage only; MCP still resolves and authorizes every bound asset.
     */
    public static boolean suppliesBoundDiscovery(ToolMetadata provider, ToolMetadata discovery) {
        if (!sameService(provider, discovery)) return false;
        if (fixedScope(provider).isEmpty() || fixedScope(discovery).isPresent()) return false;
        var role=com.chatchat.common.tool.ToolWorkflowContract.resolveRole(null, discovery);
        if (role != com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY
                && role != com.chatchat.common.tool.ToolWorkflowRole.ASSET_DISCOVERY) return false;
        String family=assetType(provider);
        return family != null && family.equals(assetType(discovery));
    }

    // Service identity belongs to the local registry, never to the remote MCP payload.
    public static boolean sameService(ToolMetadata left, ToolMetadata right) {
        return Objects.equals(service(left), service(right));
    }

    private static Object service(ToolMetadata tool) {
        return tool == null || tool.getMetadata() == null ? null : tool.getMetadata().get("serviceId");
    }

    public static boolean matchesPublisher(ToolMetadata discovery, ToolMetadata executor) {
        if (!sameService(discovery, executor)) return false;
        var provider = publisher(discovery);
        var target = publisher(executor);
        Object parent = provider.get("parentRemoteToolName");
        Object expected = target.get("templateDiscoveryTool");
        if (parent != null && expected != null && !parent.equals(expected)) return false;
        Object declared = provider.get("executionTool");
        Object remote = target.get("remoteToolName");
        return declared == null || remote == null || declared.equals(remote);
    }

    public static boolean assetStages(ToolMetadata tool) {
        if (tool == null) return false;
        if (tool.getParameters() != null && tool.getParameters().stream().anyMatch(parameter ->
            parameter != null && "stage".equals(parameter.getName()) && parameter.getEnumValues() != null
                && Arrays.asList(parameter.getEnumValues()).containsAll(List.of("asset", "template")))) return true;
        Object schema = publisher(tool).get("inputSchema");
        if (!(schema instanceof Map<?,?> input) || !(input.get("properties") instanceof Map<?,?> properties)
            || !(properties.get("stage") instanceof Map<?,?> stage)) return false;
        return stage.get("enum") instanceof Collection<?> values && values.containsAll(List.of("asset", "template"));
    }
}
