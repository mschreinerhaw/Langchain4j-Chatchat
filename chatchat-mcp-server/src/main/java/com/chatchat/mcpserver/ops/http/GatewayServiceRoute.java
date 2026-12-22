package com.chatchat.mcpserver.ops.http;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.*;

/** A service route is always relative to its administrator-maintained gateway. */
public final class GatewayServiceRoute {
    private GatewayServiceRoute() {}

    public static void validateBase(String base) {
        URI uri = URI.create(base);
        if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost() == null ||
            uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null ||
            base.contains("{") || base.contains("}"))
            throw new IllegalArgumentException("共享网关地址必须为固定 HTTP(S) 基础地址");
    }

    public static String resolve(String base, String path) {
        validateBase(base);
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("\\") ||
            path.contains("#") || path.contains("://"))
            throw new IllegalArgumentException("服务路径必须为以 / 开头的相对路径");
        String preview = path.replaceAll("\\{\\{[^}]+}}", "x").replaceAll("\\{[^}]+}", "x");
        URI relative = URI.create(preview);
        if (relative.isAbsolute() || relative.getRawAuthority() != null || relative.getFragment() != null)
            throw new IllegalArgumentException("服务路径不能指定其他主机");
        return base.replaceAll("/+$", "") + path;
    }

    public static String headers(ObjectMapper json, String common, String service) {
        try {
            Map<String,Object> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            if (common != null && !common.isBlank()) headers.putAll(json.readValue(common, new TypeReference<Map<String,Object>>() {}));
            if (service != null && !service.isBlank()) headers.putAll(json.readValue(service, new TypeReference<Map<String,Object>>() {}));
            return json.writeValueAsString(headers);
        } catch (Exception e) {
            throw new IllegalArgumentException("网关或接口请求头配置无效");
        }
    }
}
