package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.apache.http.client.utils.URIBuilder;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
final class TicketExternalAuthProvider implements ExternalAuthProvider {
    private static final JsonMapper JSON = new JsonMapper();
    private final AuthEndpointClient http;
    private final AuthClientSecrets secrets;

    @Override
    public String protocol() {
        return "TICKET";
    }

    @Override
    public void validate(Config config) {
        Ticket ticket = config.ticket();
        if (ticket == null || !("GET".equals(ticket.method()) || "POST".equals(ticket.method()))
            || ticket.parameter() == null || !ticket.parameter().matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("请配置票据校验方式及参数名");
        }
        if (http.trustedUri(ticket.endpoint()).getRawQuery() != null) {
            throw new IllegalArgumentException("票据校验端点不能包含查询参数");
        }
        if (!JwtExternalAuthProvider.validText(config.issuer(), 512) || !JwtExternalAuthProvider.validText(config.audience(), 512)
            || (ticket.clientId() == null) != (ticket.secretRef() == null)
            || ticket.clientId() != null && !JwtExternalAuthProvider.validText(ticket.clientId(), 128)) {
            throw new IllegalArgumentException("票据签发方、受众或客户端标识无效");
        }
        secrets.read(ticket.secretRef());
        if (ticket.requestFormat() != null && !("FORM".equals(ticket.requestFormat()) || "JSON".equals(ticket.requestFormat()))
            || "GET".equals(ticket.method()) && "JSON".equals(ticket.requestFormat())) {
            throw new IllegalArgumentException("票据请求格式无效");
        }
        validateEntries(ticket.requestParameters(), "[a-zA-Z][a-zA-Z0-9_-]{0,63}");
        validateEntries(ticket.requestHeaders(), "(?i)X-Auth-[a-z][a-z0-9-]{0,48}");
        if (ticket.requestParameters() != null && ticket.requestParameters().containsKey(ticket.parameter())) {
            throw new IllegalArgumentException("固定请求参数不能覆盖票据参数");
        }
        AuthEndpointClient.timeout(ticket.timeoutMillis());
        JwtExternalAuthProvider.validateMapping(config);
        JwtExternalAuthProvider.validatePath(ticket.successPath());
        JwtExternalAuthProvider.validatePath(ticket.issuerPath());
        JwtExternalAuthProvider.validatePath(ticket.audiencePath());
        JwtExternalAuthProvider.validatePath(ticket.expiresAtPath());
    }

    @Override
    public ConnectionTest testConnection(Config config) {
        Ticket ticket = config.ticket();
        try {
            var result = http.request(http.trustedUri(ticket.endpoint()), "HEAD", authHeaders(ticket), null,
                AuthEndpointClient.timeout(ticket.timeoutMillis()));
            boolean reached = result.status() < 500;
            return new ConnectionTest(true, reached, "校验端点返回 HTTP " + result.status() + "，请使用票据另行验证身份");
        } catch (Rejected | IllegalArgumentException failure) {
            return new ConnectionTest(true, false, "票据校验端点不可用");
        }
    }

    @Override
    public VerifiedIdentity authenticate(Config config, String credential) {
        if (!JwtExternalAuthProvider.validText(credential, 4096)) {
            throw new Rejected("票据格式无效");
        }
        Ticket ticket = config.ticket();
        URI endpoint = http.trustedUri(ticket.endpoint());
        Map<String, String> headers = authHeaders(ticket);
        Map<String, String> params = new LinkedHashMap<>();
        if (ticket.requestParameters() != null) params.putAll(ticket.requestParameters());
        params.put(ticket.parameter(), credential);
        byte[] body = null;
        if ("GET".equals(ticket.method())) {
            try {
                var query = new URIBuilder(endpoint);
                params.forEach(query::addParameter);
                endpoint = query.build();
            } catch (URISyntaxException invalid) {
                throw new Rejected("票据校验请求无效");
            }
        } else if ("JSON".equals(ticket.requestFormat())) {
            headers.put("Content-Type", "application/json");
            try {
                body = JSON.writeValueAsBytes(params);
            } catch (JsonProcessingException invalid) {
                throw new Rejected("票据校验参数无效");
            }
        } else {
            headers.put("Content-Type", "application/x-www-form-urlencoded");
            body = form(params);
        }
        var response = http.request(endpoint, ticket.method(), headers, body, AuthEndpointClient.timeout(ticket.timeoutMillis()));
        if (!response.successful()) {
            if (response.status() >= 500) throw new AuthDependencyUnavailable("票据校验端点不可用");
            throw new Rejected("第三方拒绝了票据");
        }
        JsonNode claims = JwtExternalAuthProvider.jsonObject(response.body());
        JsonNode success = JwtExternalAuthProvider.field(claims, ticket.successPath());
        if (!success.isBoolean() || !success.booleanValue()
            || !Objects.equals(config.issuer(), JwtExternalAuthProvider.field(claims, ticket.issuerPath()).textValue())
            || !Objects.equals(config.audience(), JwtExternalAuthProvider.field(claims, ticket.audiencePath()).textValue())) {
            throw new Rejected("票据验证结果、签发方或使用范围无效");
        }
        long expiresAt = JwtExternalAuthProvider.seconds(JwtExternalAuthProvider.field(claims, ticket.expiresAtPath()));
        long now = Instant.now().getEpochSecond();
        if (expiresAt <= now || expiresAt > now + 300) {
            throw new Rejected("票据已过期或剩余有效期过长");
        }
        return JwtExternalAuthProvider.identity(config, claims, "ticket\n" + config.issuer() + "\n" + credential, expiresAt);
    }

    private Map<String, String> authHeaders(Ticket ticket) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (ticket.requestHeaders() != null) headers.putAll(ticket.requestHeaders());
        if (ticket.secretRef() != null) {
            String userInfo = ticket.clientId() + ":" + secrets.read(ticket.secretRef());
            headers.put("Authorization", "Basic " + java.util.Base64.getEncoder()
                .encodeToString(userInfo.getBytes(StandardCharsets.UTF_8)));
        }
        return headers;
    }

    private static void validateEntries(Map<String, String> entries, String pattern) {
        if (entries != null && (entries.size() > 12 || entries.entrySet().stream()
            .anyMatch(entry -> !entry.getKey().matches(pattern) || !JwtExternalAuthProvider.validText(entry.getValue(), 256)))) {
            throw new IllegalArgumentException("票据固定参数或自定义请求头无效");
        }
    }

    static String basic(String id, String secret) {
        return "Basic " + java.util.Base64.getEncoder().encodeToString((encode(id) + ":" + encode(secret))
            .getBytes(StandardCharsets.UTF_8));
    }

    static byte[] form(Map<String, String> values) {
        return values.entrySet().stream().map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
            .collect(Collectors.joining("&")).getBytes(StandardCharsets.UTF_8);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
