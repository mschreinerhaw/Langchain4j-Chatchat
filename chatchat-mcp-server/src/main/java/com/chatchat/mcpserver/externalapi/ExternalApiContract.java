package com.chatchat.mcpserver.externalapi;

import com.chatchat.mcpserver.livedata.LivedataApiConfigMapper;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
class ExternalApiContract {
    private final ObjectMapper json;
    private final LivedataApiConfigMapper live;
    private static final Pattern UNSAFE=Pattern.compile(
        "(?i)password|passwd|token|secret|api[_-]?key|authorization|cookie|private[_-]?key|bearer\\s|://|<script|密码|密钥");
    private static final Set<String> TYPES=Set.of("string","number","integer","boolean");

    record Definition(String name,String title,String description,JsonNode input,JsonNode output,String version,
                      String status) {}

    Definition normalize(ExternalApiReader.Metadata row) {
        try {
            if (!row.name().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") || row.title().isBlank()) throw new IllegalArgumentException();
            safe(row.name()); safe(row.title()); safe(row.description()); safe(row.version());
            return new Definition(row.name(),row.title(),row.description(),schema(row.input(),true),
                schema(row.output(),false),row.version(),!"0".equals(row.state()) ? "UNPUBLISHED"
                    : row.description().isBlank() ? "INCOMPLETE" : "REVIEW");
        } catch (Exception invalid) {
            // Never echo malformed rows, raw schemas, parser diagnostics or credentials.
            return new Definition("","","",null,null,"","INVALID");
        }
    }

    private static void safe(String value) {
        if (UNSAFE.matcher(value).find()) throw new IllegalArgumentException();
    }

    private ObjectNode schema(String raw,boolean input) throws Exception {
        ObjectNode schema=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var properties=schema.putObject("properties");
        var required=schema.putArray("required");
        if (raw.isBlank()) return schema;
        JsonNode contract=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(raw);
        if (!contract.has("properties")) {
            String converted=live.externalSchema(raw,input);
            if (converted==null) return schema;
            contract=json.readTree(converted);
        } else if (!"object".equals(contract.path("type").asText())
                || (contract.has("additionalProperties") && !contract.path("additionalProperties").isBoolean())
                || contract.path("additionalProperties").asBoolean(false)) {
            throw new IllegalArgumentException();
        }
        for (String key:contract.properties().stream().map(java.util.Map.Entry::getKey).toList()) {
            if (!Set.of("type","properties","required","additionalProperties","title","description").contains(key))
                throw new IllegalArgumentException();
        }
        var fields=contract.path("properties");
        if (!fields.isObject() || fields.size()>512) throw new IllegalArgumentException();
        for (var e:fields.properties()) {
            String key=e.getKey();
            safe(key);
            if (!key.matches("[\\p{L}_][\\p{L}0-9_.-]{0,127}")) throw new IllegalArgumentException();
            var f=e.getValue();
            for (var property:f.properties()) {
                if (!Set.of("type","title","description","default").contains(property.getKey()))
                    throw new IllegalArgumentException();
            }
            String type=f.path("type").asText();
            if (!TYPES.contains(type)) throw new IllegalArgumentException();
            var field=properties.putObject(key).put("type",type);
            String description=f.path("description").asText("");
            safe(description);
            if (!description.isBlank()) field.put("description",description);
        }
        if (contract.has("required") && !contract.get("required").isArray()) throw new IllegalArgumentException();
        for (var key:contract.path("required")) {
            if (!key.isTextual() || !properties.has(key.asText())) throw new IllegalArgumentException();
            required.add(key.asText());
        }
        return schema;
    }
}
