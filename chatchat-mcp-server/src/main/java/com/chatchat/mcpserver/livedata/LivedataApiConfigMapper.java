package com.chatchat.mcpserver.livedata;

import com.chatchat.agents.protocol.ModelProtocolJson;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfig;
import com.chatchat.mcpserver.ops.http.HttpEndpointTechnicalType;
import com.chatchat.tools.livedata.LivedataApiDefinition;
import com.chatchat.tools.livedata.LivedataAutoRegistrationProperties;
import com.chatchat.tools.livedata.LivedataSettingsProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class LivedataApiConfigMapper {

    private final ObjectMapper objectMapper;
    private final LivedataSettingsProvider settingsProvider;

    /**
     * Converts the value to api service config.
     *
     * @param definition the definition value
     * @return the converted api service config
     */
    public ApiServiceConfig toApiServiceConfig(LivedataApiDefinition definition) {
        return toApiServiceConfig(definition, null);
    }

    public ApiServiceConfig toApiServiceConfig(LivedataApiDefinition definition, String gatewayId) {
        return toApiServiceConfig(definition, gatewayId, settingsProvider.current());
    }

    ApiServiceConfig toApiServiceConfig(LivedataApiDefinition definition, String gatewayId,
                                        LivedataAutoRegistrationProperties properties) {
        List<ParamDefinition> params = parseParams(definition.params());
        String serviceName = resolveServiceName(definition);
        String namespace = firstNonBlank(definition.namespace(), properties.getDefaultNamespace());

        ApiServiceConfig config = new ApiServiceConfig();
        config.setToolName(toToolName(definition, properties));
        config.setTitle(firstNonBlank(definition.apiName(), definition.apiId(), serviceName));
        config.setDescription(toDescription(definition, properties));
        config.setGatewayId(gatewayId);
        if (gatewayId == null || gatewayId.isBlank()) {
            config.setMethod("POST");
            config.setUrlTemplate(toUrlTemplate(definition, serviceName, namespace, properties));
            config.setHeadersJson(writeJson(Map.of("Content-Type", "application/json;charset=UTF-8")));
            config.setBodyTemplate(toBodyTemplate(params, namespace, Map.of(), properties));
        }
        config.setInputSchemaJson(toInputSchema(params, properties));
        config.setOutputSchemaJson(toOutputSchema(definition.responseColumns()));
        config.setEnabled(definition.state() == null || definition.state() == properties.getPublishedState());
        config.setTimeoutMs(properties.getTimeoutMs());
        config.setCacheEnabled(properties.isCacheEnabled());
        config.setCacheTtlSeconds(properties.getCacheTtlSeconds());
        return config;
    }

    public HttpEndpointConfig toGatewayConfig(LivedataApiDefinition definition) {
        return toGatewayConfig(definition, null);
    }

    public HttpEndpointConfig toGatewayConfig(LivedataApiDefinition definition, HttpEndpointConfig sourceGateway) {
        return toGatewayConfig(definition, sourceGateway, settingsProvider.current());
    }

    HttpEndpointConfig toGatewayConfig(LivedataApiDefinition definition, HttpEndpointConfig sourceGateway,
                                       LivedataAutoRegistrationProperties properties) {
        List<ParamDefinition> params = parseParams(definition.params());
        String serviceName = resolveServiceName(definition);
        Map<String, Object> sourceHeaders = readJsonObject(sourceGateway == null ? null : sourceGateway.getHeadersJson());
        String namespace = firstNonBlank(
            literalHeader(sourceHeaders, "namespace"),
            definition.namespace(),
            properties.getDefaultNamespace()
        );
        HttpEndpointConfig config = new HttpEndpointConfig();
        String toolName = "http_" + toToolName(definition, properties);
        if (toolName.length() > 128) {
            toolName = toolName.substring(0, 118) + "_" + Integer.toHexString(toolName.hashCode());
        }
        config.setName("LiveData Gateway - " + firstNonBlank(definition.apiName(), definition.apiId(), serviceName));
        config.setToolName(toolName);
        config.setTitle(config.getName());
        config.setDescription(toDescription(definition, properties));
        config.setMethod("POST");
        config.setUrlTemplate(toUrlTemplate(definition, serviceName, namespace, properties));
        Map<String, Object> headers = new LinkedHashMap<>(sourceHeaders);
        removeHeader(headers, "sessionId");
        removeHeader(headers, "namespace");
        putHeaderIfAbsent(headers, "Content-Type", "application/json;charset=UTF-8");
        config.setHeadersJson(writeJson(headers));
        config.setBodyTemplate(toBodyTemplate(params, namespace, sourceHeaders, properties));
        config.setSessionConfigJson(sourceGateway == null ? null : sourceGateway.getSessionConfigJson());
        config.setInputSchemaJson(toInputSchema(params, properties));
        config.setTechnicalType(HttpEndpointTechnicalType.MICROSERVICE.name());
        config.setEnabled(true);
        config.setCategory("api_gateway");
        config.setTags("livedata,api_gateway");
        config.setTimeoutMs(properties.getTimeoutMs());
        return config;
    }

    /**
     * Converts the value to tool name.
     *
     * @param definition the definition value
     * @return the converted tool name
     */
    private String toToolName(LivedataApiDefinition definition, LivedataAutoRegistrationProperties properties) {
        String raw = firstNonBlank(definition.apiId(), definition.methodName(), definition.id());
        String normalized = raw == null ? "api" : raw.trim()
            .replaceAll("[^A-Za-z0-9_]+", "_")
            .replaceAll("_+", "_")
            .replaceAll("^_|_$", "");
        if (normalized.isBlank()) {
            normalized = "api_" + Math.abs(String.valueOf(definition.id()).hashCode());
        }
        String prefix = properties.getToolNamePrefix() == null ? "" : properties.getToolNamePrefix().trim();
        String toolName = prefix + normalized;
        return toolName.length() <= 128 ? toolName : toolName.substring(0, 118) + "_" + Integer.toHexString(toolName.hashCode());
    }

    /**
     * Converts the value to description.
     *
     * @param definition the definition value
     * @return the converted description
     */
    private String toDescription(LivedataApiDefinition definition, LivedataAutoRegistrationProperties properties) {
        List<String> parts = new ArrayList<>();
        String apiKey = firstNonBlank(definition.apiId(), definition.serviceName(), definition.methodName());
        if (apiKey != null) {
            addIfPresent(parts, "LiveData API: " + apiKey);
        }
        String namespace = firstNonBlank(definition.namespace(), properties.getDefaultNamespace());
        if (namespace != null) {
            addIfPresent(parts, "namespace: " + namespace);
        }
        String version = firstNonBlank(definition.releaseVersion(), definition.version());
        if (version != null) {
            addIfPresent(parts, "version: " + version);
        }
        addIfPresent(parts, definition.description());
        return String.join("\n", parts);
    }

    /**
     * Converts the value to url template.
     *
     * @param definition the definition value
     * @param serviceName the service name value
     * @param namespace the namespace value
     * @return the converted url template
     */
    private String toUrlTemplate(LivedataApiDefinition definition, String serviceName, String namespace,
                                 LivedataAutoRegistrationProperties properties) {
        String baseUrl = trimTrailingSlash(properties.getServiceBaseUrl());
        String path = properties.getServicePathTemplate();
        if (path == null || path.isBlank()) {
            path = "/service/{serviceName}/call";
        }
        path = path
            .replace("{serviceName}", safeUrlSegment(serviceName))
            .replace("{apiId}", safeUrlSegment(firstNonBlank(definition.apiId(), "")))
            .replace("{methodName}", safeUrlSegment(firstNonBlank(definition.methodName(), "")))
            .replace("{namespace}", safeUrlSegment(firstNonBlank(namespace, "")));
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return baseUrl + path;
    }

    /**
     * Converts the value to body template.
     *
     * @param params the params value
     * @param namespace the namespace value
     * @return the converted body template
     */
    private String toBodyTemplate(List<ParamDefinition> params, String namespace,
                                  Map<String, Object> gatewayHeaders,
                                  LivedataAutoRegistrationProperties properties) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("namespace", firstNonBlank(namespace, properties.getDefaultNamespace()));
        Map<String, Object> head = new LinkedHashMap<>();
        String amsToken = firstNonBlank(
            literalHeader(gatewayHeaders, "x-ams-token"),
            properties.isExposeAmsTokenParameter() ? "{{amsToken}}" : properties.getAmsToken()
        );
        head.put("x-ams-token", amsToken == null ? "" : amsToken.trim());
        body.put("head", head);

        Map<String, Object> data = new LinkedHashMap<>();
        for (ParamDefinition param : params) {
            data.put(param.name(), "{{" + param.name() + "}}");
        }
        body.put("data", data);
        return writeJson(body);
    }

    private Map<String, Object> readJsonObject(String value) {
        if (value == null || value.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = objectMapper.readTree(value);
            if (root == null || !root.isObject()) {
                return Map.of();
            }
            Map<String, Object> result = new LinkedHashMap<>();
            root.properties().forEach(entry -> {
                JsonNode node = entry.getValue();
                if (node != null && !node.isNull()) {
                    result.put(entry.getKey(), node.isValueNode() ? node.asText() : node);
                }
            });
            return result;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String literalHeader(Map<String, Object> headers, String name) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        return headers.entrySet().stream()
            .filter(entry -> entry.getKey() != null && entry.getKey().equalsIgnoreCase(name))
            .map(Map.Entry::getValue)
            .filter(value -> value != null && !String.valueOf(value).isBlank())
            .map(value -> String.valueOf(value).trim())
            .filter(value -> !value.matches("^\\{\\{[^}]+}}$"))
            .findFirst()
            .orElse(null);
    }

    private void putHeaderIfAbsent(Map<String, Object> headers, String name, String value) {
        boolean present = headers.keySet().stream()
            .anyMatch(key -> key != null && key.equalsIgnoreCase(name));
        if (!present) {
            headers.put(name, value);
        }
    }

    private void removeHeader(Map<String, Object> headers, String name) {
        headers.keySet().removeIf(key -> key != null && key.equalsIgnoreCase(name));
    }

    /**
     * Performs the session id template operation.
     *
     * @return the operation result
     */
    /**
     * Converts the value to input schema.
     *
     * @param params the params value
     * @return the converted input schema
     */
    /** Converts only field declarations, without resolving gateway or login settings. */
    public String externalSchema(String raw, boolean input) {
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonNode root = objectMapper.readTree(raw);
            if (!root.isArray() && !root.isObject()) throw new IllegalArgumentException();
            int count = extractParamNodes(root).size();
            if (count == 0 && !root.isEmpty()) throw new IllegalArgumentException();
            var settings = new LivedataAutoRegistrationProperties();
            settings.setExposeAmsTokenParameter(false);
            String schema = input ? toInputSchema(parseParams(raw), settings) : toOutputSchema(raw);
            if (count > 0 && (schema == null || objectMapper.readTree(schema).path("properties").size() != count))
                throw new IllegalArgumentException();
            return schema;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid LiveData field contract");
        }
    }

    private String toInputSchema(List<ParamDefinition> params, LivedataAutoRegistrationProperties properties) {
        Map<String, Object> schema = new LinkedHashMap<>();
        Map<String, Object> propertiesNode = new LinkedHashMap<>();
        Set<String> required = new LinkedHashSet<>();

        if (properties.isExposeAmsTokenParameter()) {
            propertiesNode.put("amsToken", Map.of("type", "string", "description", "LiveData x-ams-token"));
            required.add("amsToken");
        }

        for (ParamDefinition param : params) {
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("type", param.jsonType());
            if (param.description() != null && !param.description().isBlank()) {
                field.put("description", param.description());
            }
            if (param.defaultValue() != null) {
                field.put("default", param.defaultValue());
            }
            propertiesNode.put(param.name(), field);
            if (param.required()) {
                required.add(param.name());
            }
        }

        schema.put("type", "object");
        schema.put("properties", propertiesNode);
        schema.put("required", List.copyOf(required));
        schema.put("additionalProperties", params.isEmpty());
        return writeJson(schema);
    }

    /**
     * Converts LiveData response_columns metadata to the API service output schema.
     * Empty or malformed metadata means that no return fields were declared.
     */
    private String toOutputSchema(String responseColumnsJson) {
        if (responseColumnsJson == null || responseColumnsJson.isBlank()) return null;
        final JsonNode root;
        try {
            root = objectMapper.readTree(responseColumnsJson);
        } catch (Exception ex) {
            return null;
        }
        Map<String,Object> properties = new LinkedHashMap<>();
        for (JsonNode node : extractParamNodes(root)) {
            if (!node.isObject()) continue;
            String name = normalizeParamName(readText(node, "name"));
            if (name == null) continue;
            Map<String,Object> field = new LinkedHashMap<>();
            field.put("type", normalizeJsonType(readText(node, "dataType")));
            copyText(node, field, List.of("description", "unit", "currency", "statisticKind",
                "statisticDefinition", "timeScope", "timeGrain", "missingValueMeaning"));
            JsonNode labels = node.path("valueLabels");
            if (labels.isObject() && labels.size() <= 64 && labels.properties().stream().allMatch(pair ->
                    !pair.getKey().isBlank() && pair.getKey().length() <= 48 && pair.getValue().isTextual()
                    && !pair.getValue().asText().isBlank() && pair.getValue().asText().length() <= 96))
                field.put("valueLabels", objectMapper.convertValue(labels, Map.class));
            properties.put(name, field);
        }
        if (properties.isEmpty()) return null;
        Map<String,Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of());
        schema.put("additionalProperties", false);
        if (root.isObject() && (root.path("columns").isArray() || root.path("fields").isArray())) {
            copyText(root, schema, List.of("recordMeaning","grain","timeScope","statisticDefinition"));
            for (String key : List.of("primaryKeys","relationshipFields")) {
                JsonNode names = root.path(key);
                if (names.isArray() && names.size() <= 64 && toList(names).stream()
                        .allMatch(n -> n.isTextual() && properties.containsKey(n.asText())))
                    schema.put(key, objectMapper.convertValue(names, List.class));
            }
            var links = new ArrayList<Map<String,Object>>();
            JsonNode relationships = root.path("relationships");
            if (relationships.isArray() && relationships.size() <= 32) {
                for (JsonNode link : relationships) {
                    Map<String,Object> known = new LinkedHashMap<>();
                    copyText(link, known, List.of("field","targetTemplateId","targetField"));
                    if (known.size() == 3 && properties.containsKey(known.get("field"))) links.add(known);
                }
            }
            if (!links.isEmpty()) schema.put("relationships", links);
        }
        return writeJson(schema);
    }

    private static void copyText(JsonNode node, Map<String,Object> target, List<String> keys) {
        for (String key : keys) {
            JsonNode value = node.path(key);
            if (value.isTextual() && !value.asText().isBlank() && value.asText().length() <= 2048)
                target.put(key, value.asText());
        }
    }

    /**
     * Parses the params.
     *
     * @param paramsJson the params json value
     * @return the parsed params
     */
    private List<ParamDefinition> parseParams(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(paramsJson);
            List<JsonNode> nodes = extractParamNodes(root);
            List<ParamDefinition> params = new ArrayList<>();
            for (JsonNode node : nodes) {
                ParamDefinition param = toParamDefinition(node);
                if (param != null) {
                    params.add(param);
                }
            }
            return params;
        } catch (Exception ex) {
            return List.of();
        }
    }

    /**
     * Performs the extract param nodes operation.
     *
     * @param root the root value
     * @return the operation result
     */
    private List<JsonNode> extractParamNodes(JsonNode root) {
        if (root == null || root.isNull()) {
            return List.of();
        }
        if (root.isArray()) {
            return toList(root);
        }
        for (String field : List.of("params", "parameters", "fields", "columns", "items", "data")) {
            JsonNode child = root.get(field);
            if (child != null && child.isArray()) {
                return toList(child);
            }
        }
        if (root.isObject()) {
            List<JsonNode> nodes = new ArrayList<>();
            root.properties().forEach(entry -> {
                if (entry.getValue().isObject()) {
                    ObjectNode copy = entry.getValue().deepCopy();
                    if (!copy.hasNonNull("name")) {
                        copy.put("name", entry.getKey());
                    }
                    nodes.add(copy);
                }
            });
            return nodes;
        }
        return List.of();
    }

    /**
     * Converts the value to list.
     *
     * @param array the array value
     * @return the converted list
     */
    private List<JsonNode> toList(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }

    /**
     * Converts the value to param definition.
     *
     * @param node the node value
     * @return the converted param definition
     */
    private ParamDefinition toParamDefinition(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        // LiveData uses "key" for the machine-readable parameter name and
        // "name" for its localized display label (for example 表名). Prefer
        // key, otherwise the localized label normalizes to an empty Java/MCP
        // identifier and the parameter silently disappears.
        String name = readText(node, "key", "paramName", "param_name", "field", "fieldName", "field_name", "code", "id", "name");
        name = normalizeParamName(name);
        if (name == null) {
            return null;
        }
        String type = normalizeJsonType(readText(node, "type", "dataType", "data_type", "javaType", "fieldType", "paramType"));
        String description = readText(node, "description", "desc", "comment", "label", "title", "name", "nameCn", "paramNameCn");
        boolean required = readRequired(node);
        Object defaultValue = readDefaultValue(node);
        if (defaultValue instanceof String text && !text.isBlank()) {
            String literal=text.trim();
            try {
                if ("integer".equals(type)) defaultValue=new java.math.BigInteger(literal);
                if ("number".equals(type)) defaultValue=new java.math.BigDecimal(literal);
                if ("boolean".equals(type) && ("true".equalsIgnoreCase(literal) || "false".equalsIgnoreCase(literal)))
                    defaultValue=Boolean.valueOf(literal);
            } catch (NumberFormatException invalid) {
                // Preserve invalid defaults for the existing parameter validator to reject.
            }
        }
        return new ParamDefinition(name, type, description, required, defaultValue);
    }

    /**
     * Normalizes the param name.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeParamName(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().replaceAll("[^A-Za-z0-9_]+", "_").replaceAll("_+", "_").replaceAll("^_|_$", "");
        return normalized.isBlank() ? null : normalized;
    }

    /**
     * Normalizes the json type.
     *
     * @param value the value value
     * @return the operation result
     */
    private String normalizeJsonType(String value) {
        if (value == null) {
            return "string";
        }
        String type = value.trim().toLowerCase(Locale.ROOT);
        if (type.contains("int") || type.equals("long") || type.equals("short")) {
            return "integer";
        }
        if (type.contains("decimal") || type.contains("double") || type.contains("float") || type.contains("number")) {
            return "number";
        }
        if (type.contains("bool")) {
            return "boolean";
        }
        if (type.contains("array") || type.contains("list")) {
            return "array";
        }
        if (type.contains("object") || type.contains("map")) {
            return "object";
        }
        return "string";
    }

    /**
     * Returns whether read required.
     *
     * @param node the node value
     * @return whether the condition is satisfied
     */
    private boolean readRequired(JsonNode node) {
        for (String field : List.of("required", "isRequired", "is_required", "isRequire", "is_require", "must")) {
            JsonNode value = node.get(field);
            if (value != null) {
                return value.asBoolean(false) || "1".equals(value.asText());
            }
        }
        JsonNode nullable = node.get("nullable");
        return nullable != null && !nullable.asBoolean(true);
    }

    private Object readDefaultValue(JsonNode node) {
        for (String field : List.of("default", "defaultValue", "default_value", "value")) {
            JsonNode value = node.get(field);
            if (value == null || value.isNull()) {
                continue;
            }
            return objectMapper.convertValue(value, Object.class);
        }
        return null;
    }

    /**
     * Resolves the service name.
     *
     * @param definition the definition value
     * @return the resolved service name
     */
    private String resolveServiceName(LivedataApiDefinition definition) {
        String serviceName = firstNonBlank(definition.serviceName(), definition.apiId());
        String methodName = firstNonBlank(definition.methodName(), "");
        if (serviceName == null || serviceName.isBlank()) {
            return methodName;
        }
        return serviceName;
    }

    /**
     * Reads the text.
     *
     * @param node the node value
     * @param fields the fields value
     * @return the operation result
     */
    private String readText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && !value.isNull() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    /**
     * Writes the json.
     *
     * @param value the value value
     * @return the operation result
     */
    private String writeJson(Object value) {
        try {
            return ModelProtocolJson.compact(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to build livedata API JSON config", ex);
        }
    }

    /**
     * Performs the safe url segment operation.
     *
     * @param value the value value
     * @return the operation result
     */
    private String safeUrlSegment(String value) {
        String segment = value == null ? "" : value.trim();
        if (!segment.matches("[A-Za-z0-9_.-]*") || ".".equals(segment) || "..".equals(segment)) {
            throw new IllegalArgumentException("Invalid LiveData route segment");
        }
        return segment;
    }

    /**
     * Performs the trim trailing slash operation.
     *
     * @param value the value value
     * @return the operation result
     */
    private String trimTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("chatchat.tools.livedata.service-base-url is required");
        }
        return value.trim().replaceAll("/+$", "");
    }

    /**
     * Adds the if present.
     *
     * @param parts the parts value
     * @param value the value value
     */
    private void addIfPresent(List<String> parts, String value) {
        if (value != null && !value.isBlank()) {
            parts.add(value.trim());
        }
    }

    /**
     * Performs the first non blank operation.
     *
     * @param values the values value
     * @return the operation result
     */
    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private record ParamDefinition(String name, String jsonType, String description, boolean required, Object defaultValue) {
    }
}
