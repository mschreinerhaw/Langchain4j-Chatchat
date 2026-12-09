package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

@Component
@RequiredArgsConstructor
final class SessionTokenExternalAuthProvider implements ExternalAuthProvider {
    private static final int DEFAULT_LEASE_SECONDS = 120;
    private static final int MAX_LEASE_SECONDS = 300;
    private final AuthEndpointClient http;

    @Override
    public String protocol() {
        return "SESSION_TOKEN";
    }

    @Override
    public void validate(Config config) {
        SessionToken session = config.sessionToken();
        if (session == null || !("GET".equals(session.method()) || "POST".equals(session.method()))) {
            throw new IllegalArgumentException("会话验证方式须为 GET 或 POST");
        }
        if (http.trustedSessionUri(session.endpoint()).getRawQuery() != null) {
            throw new IllegalArgumentException("会话验证端点不能包含查询参数");
        }
        String header = session.headerName();
        if (header == null || !header.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")
            || !credentialHeader(header.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("请配置 Authorization 或名称含 token 的凭证请求头");
        }
        if (session.headerScheme() != null && !session.headerScheme().matches("[a-zA-Z][a-zA-Z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("会话 Token 请求头前缀无效");
        }
        if (portalOrigin(session.portalOrigin()) == null && session.embed() != null && session.embed().enabled()) {
            throw new IllegalArgumentException("启用 iframe 接入时必须配置 HTTP 或 HTTPS 门户来源");
        }
        JwtExternalAuthProvider.validateMapping(config);
        validateOptionalPath(session.activePath());
        validateOptionalPath(session.expiresAtPath());
        validateExpectedClaim(session.issuerPath(), config.issuer());
        validateExpectedClaim(session.audiencePath(), config.audience());
        AuthEndpointClient.timeout(session.timeoutMillis());
        int seconds = leaseSeconds(session);
        if (seconds < 30 || seconds > MAX_LEASE_SECONDS) {
            throw new IllegalArgumentException("本地会话有效期应为 30 至 300 秒");
        }
    }

    @Override
    public ConnectionTest testConnection(Config config) {
        SessionToken session = config.sessionToken();
        try {
            var result = http.requestSession(http.trustedSessionUri(session.endpoint()), "HEAD", Map.of(),
                AuthEndpointClient.timeout(session.timeoutMillis()));
            return new ConnectionTest(true, result.status() < 500, "验证端点返回 HTTP " + result.status()
                + "，请另行验证真实 Token 和 AI 准入");
        } catch (Rejected | IllegalArgumentException failure) {
            return new ConnectionTest(true, false, "会话验证端点不可用");
        }
    }

    @Override
    public VerifiedIdentity authenticate(Config config, String credential) {
        if (credential == null || credential.length() > 8192 || !credential.matches("[!-~]+")) {
            throw new Rejected("会话 Token 格式无效");
        }
        SessionToken session = config.sessionToken();
        String value = session.headerScheme() == null ? credential : session.headerScheme() + " " + credential;
        var response = http.requestSession(http.trustedSessionUri(session.endpoint()), session.method(),
            Map.of(session.headerName(), value), AuthEndpointClient.timeout(session.timeoutMillis()));
        if (!response.successful()) {
            if (response.status() == 429 || response.status() >= 500) {
                throw new AuthDependencyUnavailable("第三方会话验证端点暂不可用");
            }
            throw new Rejected(response.status() == 403 ? "第三方未授予 AI 系统访问权限" : "第三方会话无效或已过期");
        }
        JsonNode claims = JwtExternalAuthProvider.jsonObject(response.body());
        if (session.activePath() != null) {
            JsonNode active = JwtExternalAuthProvider.field(claims, session.activePath());
            if (!active.isBoolean() || !active.booleanValue()) throw new Rejected("第三方会话无效或已过期");
        }
        if (session.issuerPath() != null
            && !config.issuer().equals(JwtExternalAuthProvider.field(claims, session.issuerPath()).textValue())
            || session.audiencePath() != null
            && !JwtExternalAuthProvider.audience(JwtExternalAuthProvider.field(claims, session.audiencePath()), config.audience())) {
            throw new Rejected("第三方会话的签发方或使用范围无效");
        }
        long now = Instant.now().getEpochSecond();
        long deadline = now + leaseSeconds(session);
        if (session.expiresAtPath() != null) {
            long upstreamExpiry = JwtExternalAuthProvider.seconds(JwtExternalAuthProvider.field(claims, session.expiresAtPath()));
            if (upstreamExpiry <= now) throw new Rejected("第三方会话已过期，请重新登录");
            deadline = Math.min(deadline, upstreamExpiry);
        }
        var identity = JwtExternalAuthProvider.identity(config, claims, null, deadline);
        return new VerifiedIdentity(identity.externalId(), null, deadline, identity.displayName(), identity.email(),
            null, Instant.ofEpochSecond(deadline));
    }

    static String portalOrigin(String configured) {
        if (configured == null) return null;
        String error = "门户接入地址必须是 HTTP 或 HTTPS 来源地址";
        if (configured.length() > 2048) throw new IllegalArgumentException(error);
        URI uri;
        try {
            uri = URI.create(configured);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(error);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        int port = uri.getPort();
        if ((!scheme.equals("http") && !scheme.equals("https")) || host == null
            || !host.matches("[a-zA-Z0-9.-]+") || uri.getRawUserInfo() != null || uri.getRawQuery() != null
            || uri.getRawFragment() != null || port == 0 || port > 65535 || uri.getRawAuthority().endsWith(":")
            || (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException(error);
        }
        String[] labels = host.split("\\.");
        if (labels[labels.length - 1].matches("(?i)(?:[0-9]+|0x[0-9a-f]*)") && !AuthEndpointClient.ipv4Host(host)) {
            throw new IllegalArgumentException(error);
        }
        int defaultPort = scheme.equals("https") ? 443 : 80;
        return scheme + "://" + host.toLowerCase(Locale.ROOT) + (port == -1 || port == defaultPort ? "" : ":" + port);
    }

    private static boolean credentialHeader(String header) {
        return "authorization".equals(header) || header.contains("token")
            && !header.startsWith("proxy-") && !header.startsWith("x-forwarded-") && !header.startsWith("sec-");
    }

    private static void validateExpectedClaim(String path, String expected) {
        if ((path == null) != (expected == null) || path != null && !JwtExternalAuthProvider.validText(expected, 512)) {
            throw new IllegalArgumentException("签发方或受众字段与期望值须成对配置");
        }
        validateOptionalPath(path);
    }

    private static void validateOptionalPath(String path) {
        if (path != null) JwtExternalAuthProvider.validatePath(path);
    }

    private static int leaseSeconds(SessionToken session) {
        return session.localSessionSeconds() == null ? DEFAULT_LEASE_SECONDS : session.localSessionSeconds();
    }
}
