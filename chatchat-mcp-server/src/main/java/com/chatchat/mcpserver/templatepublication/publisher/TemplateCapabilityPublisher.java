package com.chatchat.mcpserver.templatepublication.publisher;

import com.chatchat.mcpserver.templatepublication.admin.TemplateCapabilityService;
import com.chatchat.common.tool.TemplateToolNames;
import com.chatchat.mcpserver.tool.McpToolContributor;
import com.chatchat.mcpserver.tool.ToolPublication;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.ObjectProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

@Component @RequiredArgsConstructor
public class TemplateCapabilityPublisher implements McpToolContributor {
    private final TemplateCapabilityService capabilities;
    private final ObjectProvider<McpSyncServer> server;
    private final ObjectMapper json;
    @Override public String contributorId() { return "template-capabilities"; }
    @Override public McpSyncServer publicationServer() { return server.getObject(); }
    @Override public List<ToolPublication> contribute() {
        return capabilities.running().stream().map(row -> {
            var snapshot = capabilities.definition(row);
            var schema = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.path("inputSchema").deepCopy();
            boolean reviewed = capabilities.reviewedRelease(row, snapshot);
            if (reviewed) schema.withObjectProperty("properties").putObject(TemplateToolNames.EXPECTED_RELEASE).put("type", "string");
            boolean studioSql=snapshot.path("binding").path("sqlRevisionId").isTextual();
            boolean verifiedReadOnly=studioSql && "sql_query_execute".equals(snapshot.path("executor").asText())
                && snapshot.path("sqlTest").path("success").asBoolean(false);
            var binding=snapshot.path("binding");
            // Published bindings are applied as top-level arguments by Java. This executor
            // validates every SQL statement and opens its connection in read-only mode.
            boolean reviewedReadOnlyTemplate=reviewed && !studioSql && "sql_query_execute".equals(snapshot.path("executor").asText())
                && !binding.path("datasourceId").asText().isBlank() && !binding.has("sql")
                && List.of("template", "templateId", "template_id").stream().anyMatch(field -> !binding.path(field).asText().isBlank());
            String description=row.getDescription() == null || row.getDescription().isBlank() ? row.getTitle() : row.getDescription();
            if(studioSql)description+="\nReturns the existing ToolOutput envelope: SQL rows are at $.data.data.rows and rowCount at $.data.data.rowCount. SQL column names are NOT top-level result fields. Preserve this actual envelope in downstream contracts.";
            List<String> resultColumns = new ArrayList<>();
            if (verifiedReadOnly && snapshot.path("sqlTest").path("preview").path("columns").isArray()) {
                for (var column : snapshot.path("sqlTest").path("preview").path("columns")) {
                    if (!column.isTextual() || column.asText().isBlank() || column.asText().length() > 256
                        || column.asText().chars().anyMatch(Character::isISOControl) || resultColumns.size() >= 256) {
                        resultColumns.clear(); break;
                    }
                    resultColumns.add(column.asText());
                }
            }
            if (!resultColumns.isEmpty()) description += "\nVerified trial declares SQL row column identifiers at $.data.data.rows[*]: "
                + json.valueToTree(resultColumns) + ". Identifiers only, never sample values or proof of current rows. "
                + "Bind the exact scalar leaf using field selectors and numeric array indexes. jq pipes, map, min and alternative field guesses are not executable output paths.";
            Map<String,Object> outputSchema=Map.of("type", "object", "properties", Map.of());
            if(studioSql)try {outputSchema=json.readValue(row.getOutputSchemaJson(),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});}
                catch(Exception invalid){throw new IllegalStateException("Invalid published SQL output contract",invalid);}
            var metadata=new LinkedHashMap<String,Object>(Map.of("templateCapability", true, "schemaVersion", "template-capability.v1", "toolVersion", row.getReleaseNumber() + ".0.0",
                "visibleTenantIds", List.of(row.getTenantId()), "breakingChangeApproved", true,
                "runtimeLevel", "controlled", "riskLevel", verifiedReadOnly||reviewedReadOnlyTemplate?"low":"high", "operationType", "execute"));
            if (reviewed) {
                metadata.put("reviewedTemplateRelease", row.getId());
                metadata.put("reviewedTemplateKey", snapshot.path("templateKey").asText());
                metadata.put("confirmation", Map.of("default", "auto_execute"));
            }
            if(studioSql) {metadata.put("resultKind","RAW_RECORDS");metadata.put("resultSchemaRef","sql_result.v1");}
            if(!resultColumns.isEmpty()) metadata.put("sqlResultColumns",List.copyOf(resultColumns));
            var tool = McpSchema.Tool.builder().name(TemplateCapabilityService.toolName(row)).title(row.getTitle())
                .description(description)
                .inputSchema(json.convertValue(schema, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}))
                .outputSchema(outputSchema)
                .meta(metadata)
                .build();
            return ToolPublication.from(McpServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((exchange, request) -> {
                try {
                    var output = capabilities.invoke(request.name(), request.arguments(), request.meta());
                    return McpSchema.CallToolResult.builder().structuredContent(json.convertValue(output, Object.class))
                        .addTextContent(output.isSuccess() ? "模板执行完成" : Objects.toString(output.getErrorMessage(), "模板执行失败"))
                        .isError(!output.isSuccess()).build();
                } catch (SecurityException denied) {
                    return McpSchema.CallToolResult.builder().isError(true).addTextContent(denied.getMessage())
                        .structuredContent(Map.of("success", false, "code", "TEMPLATE_ACCESS_DENIED")).build();
                } catch (IllegalArgumentException invalid) {
                    return McpSchema.CallToolResult.builder().isError(true).addTextContent(invalid.getMessage())
                        .structuredContent(Map.of("success", false, "code", "TEMPLATE_PARAMETER_INVALID")).build();
                }
            }).build());
        }).toList();
    }
}
