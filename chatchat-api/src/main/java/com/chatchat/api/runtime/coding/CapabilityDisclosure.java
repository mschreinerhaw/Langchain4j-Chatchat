package com.chatchat.api.runtime.coding;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;

/** Defense in depth for author-provided text. Connection configuration must
 * never be used to populate skill cards, resources or template descriptors. */
public final class CapabilityDisclosure {
    private CapabilityDisclosure() {}
    private static final Pattern SECRET = Pattern.compile(
        "(?i)(?:password|passwd|api[_-]?key|client[_-]?secret|access[_-]?token|refresh[_-]?token|"
        + "private[_-]?key|authorization|x-auth-token|密码|密钥)");
    private static final Pattern MATERIAL = Pattern.compile(
        "(?i)(?:-----BEGIN [A-Z0-9 ]{0,32}PRIVATE KEY-----|"
        + "://[^\\s/@:]{1,128}:[^\\s/@]+@|\\bBearer\\s+[a-z0-9._~+/-]{12,}|"
        + SECRET.pattern() + "[\"']?\\s*[:=：]\\s*[\"']?[^\\s\"',}]+)");

    public static void check(String text) {
        if (text != null && MATERIAL.matcher(text).find()) throw new SecurityException("Credential disclosure denied");
    }

    public static void checkSchema(JsonNode node) {
        if (node == null) return;
        if (node.isTextual()) check(node.textValue());
        if (node.isObject()) {
            node.fieldNames().forEachRemaining(key -> {
                if (SECRET.matcher(key).matches()) throw new SecurityException("Credential field denied");
            });
        }
        node.forEach(CapabilityDisclosure::checkSchema);
    }
}
