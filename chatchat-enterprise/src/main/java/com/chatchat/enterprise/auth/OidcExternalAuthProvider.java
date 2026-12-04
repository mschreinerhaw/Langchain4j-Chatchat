package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.http.client.utils.URIBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

@Component
final class OidcExternalAuthProvider implements ExternalAuthProvider {
    static final String PROTOCOL = "OIDC";
    static final String CALLBACK = "/api/v1/enterprise/auth/oidc/callback/";
    private final AuthEndpointClient http;
    private final AuthClientSecrets secrets;
    private final AuthJwksKeys jwks;
    private final JwtExternalAuthProvider jwt;
    private final String publicOrigin;

    OidcExternalAuthProvider(AuthEndpointClient http, AuthClientSecrets secrets, AuthJwksKeys jwks,
                             JwtExternalAuthProvider jwt, @Value("${chatchat.auth.public-origin:}") String publicOrigin) {
        this.http = http;
        this.secrets = secrets;
        this.jwks = jwks;
        this.jwt = jwt;
        this.publicOrigin = publicOrigin;
    }

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public void validate(Config config) {
        Oidc oidc = config.oidc();
        if (oidc == null || !JwtExternalAuthProvider.validText(oidc.clientId(), 255)
            || !JwtExternalAuthProvider.validText(oidc.scopes(), 256)
            || !oidc.scopes().matches("openid(?: [A-Za-z0-9_.:-]+)*")) {
            throw new IllegalArgumentException("请配置 OIDC 客户端标识及以 openid 开头的 Scope");
        }
        URI origin = AuthEndpointClient.httpsUri(publicOrigin);
        if (!(origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath())) || origin.getRawQuery() != null) {
            throw new IllegalArgumentException("平台公开地址必须是 HTTPS 源地址");
        }
        URI issuer = AuthEndpointClient.httpsUri(config.issuer());
        URI auth = http.trustedUri(oidc.authorizationEndpoint());
        URI token = http.trustedUri(oidc.tokenEndpoint());
        if (issuer.getRawQuery() != null || auth.getRawQuery() != null || token.getRawQuery() != null) {
            throw new IllegalArgumentException("OIDC 签发方和协议端点不能包含查询参数");
        }
        if (oidc.userInfoEndpoint() != null && http.trustedUri(oidc.userInfoEndpoint()).getRawQuery() != null) {
            throw new IllegalArgumentException("OIDC UserInfo 端点不能包含查询参数");
        }
        AuthEndpointClient.timeout(oidc.timeoutMillis());
        JwtExternalAuthProvider.validateMapping(config);
        if ("userinfo".equals(config.admissionPath()) || config.admissionPath().startsWith("userinfo.")) {
            throw new IllegalArgumentException("OIDC 准入必须来自已签名的 ID Token 字段");
        }
        jwks.validate(config.jwksUrl());
        secrets.read(oidc.secretRef());
    }

    void validateCallback(Config config, String provider) {
        ExternalLoginService.checkCode(provider);
        String expected = publicOrigin.endsWith("/") ? publicOrigin.substring(0, publicOrigin.length() - 1) : publicOrigin;
        if (!Objects.equals(config.oidc().redirectUri(), expected + CALLBACK + provider)) {
            throw new IllegalArgumentException("回调地址必须与该认证源的平台 HTTPS 回调地址完全一致");
        }
    }

    @Override
    public ConnectionTest testConnection(Config config) {
        ConnectionTest keys = jwks.test(config.jwksUrl());
        if (!keys.reached()) return keys;
        try {
            var response = http.request(http.trustedUri(config.oidc().tokenEndpoint()), "HEAD", Map.of(), null,
                AuthEndpointClient.timeout(config.oidc().timeoutMillis()));
            return new ConnectionTest(true, response.status() < 500, "JWKS 已读取，令牌端点返回 HTTP " + response.status());
        } catch (Rejected | IllegalArgumentException blocked) {
            return new ConnectionTest(true, false, "OIDC 令牌端点不可用");
        }
    }

    @Override
    public VerifiedIdentity authenticate(Config config, String credential) {
        throw new Rejected("OIDC 必须使用浏览器授权码流程");
    }

    String authorizationUrl(Config config, String state, String nonce, String challenge) {
        Oidc oidc = config.oidc();
        try {
            return new URIBuilder(http.trustedUri(oidc.authorizationEndpoint()))
                .addParameter("response_type", "code")
                .addParameter("client_id", oidc.clientId())
                .addParameter("scope", oidc.scopes())
                .addParameter("redirect_uri", oidc.redirectUri())
                .addParameter("state", state)
                .addParameter("nonce", nonce)
                .addParameter("code_challenge", challenge)
                .addParameter("code_challenge_method", "S256").build().toASCIIString();
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("OIDC 授权地址无效");
        }
    }

    VerifiedIdentity exchange(Config config, String code, String pkceVerifier, String nonce, String responseIssuer, long startedAt) {
        Oidc oidc = config.oidc();
        if (!JwtExternalAuthProvider.validText(code, 2048) || responseIssuer != null && !config.issuer().equals(responseIssuer)) {
            throw new Rejected("OIDC 授权码或回调签发方无效");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", oidc.redirectUri());
        form.put("code_verifier", pkceVerifier);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/x-www-form-urlencoded");
        if (oidc.secretRef() == null) {
            form.put("client_id", oidc.clientId());
        } else {
            headers.put("Authorization", TicketExternalAuthProvider.basic(oidc.clientId(), secrets.read(oidc.secretRef())));
        }
        var response = http.request(http.trustedUri(oidc.tokenEndpoint()), "POST", headers,
            TicketExternalAuthProvider.form(form), AuthEndpointClient.timeout(oidc.timeoutMillis()));
        if (response.status() >= 500) throw new AuthDependencyUnavailable("OIDC 令牌端点不可用");
        if (!response.successful()) throw new Rejected("OIDC 令牌兑换失败");
        JsonNode tokens = JwtExternalAuthProvider.jsonObject(response.body());
        JsonNode claims = jwt.signedClaims(config, tokens.path("id_token").textValue(), JwtExternalAuthProvider.TokenKind.OIDC_ID);
        String subject = claims.path("sub").textValue();
        String sid = claims.path("sid").textValue();
        if (!trustedAudience(config, claims) || !nonce.equals(claims.path("nonce").textValue())
            || !JwtExternalAuthProvider.validText(subject, 255)
            || claims.has("sid") && !JwtExternalAuthProvider.validText(sid, 255)) {
            throw new Rejected("OIDC ID Token 签发方、受众、主体或 nonce 无效");
        }
        long now = Instant.now().getEpochSecond();
        long expiresAt = JwtExternalAuthProvider.seconds(claims.path("exp"));
        long issuedAt = JwtExternalAuthProvider.seconds(claims.path("iat"));
        if (expiresAt <= now || issuedAt > now + 60 || issuedAt < now - 600 || expiresAt <= issuedAt
            || claims.has("nbf") && JwtExternalAuthProvider.seconds(claims.path("nbf")) > now + 60) {
            throw new Rejected("OIDC ID Token 有效期无效");
        }
        if (oidc.userInfoEndpoint() != null) {
            // Treat the UserInfo response as a separate namespace after binding it to the signed subject.
            var enriched = ((com.fasterxml.jackson.databind.node.ObjectNode) claims).deepCopy();
            enriched.set("userinfo", userInfo(oidc, tokens, subject));
            claims = enriched;
        }
        VerifiedIdentity identity = JwtExternalAuthProvider.identity(config, claims,
            "oidc\n" + config.issuer() + "\n" + nonce, Math.min(expiresAt, now + 600));
        return new VerifiedIdentity(identity.externalId(), identity.replayKey(), identity.expiresAt(),
            identity.displayName(), identity.email(), new OidcSession(subject, sid, startedAt));
    }

    private JsonNode userInfo(Oidc oidc, JsonNode tokens, String subject) {
        String accessToken = tokens.path("access_token").textValue();
        if (!"Bearer".equalsIgnoreCase(tokens.path("token_type").textValue())
            || accessToken == null || accessToken.length() > 8192 || !accessToken.matches("[A-Za-z0-9_.~+/=-]+")) {
            throw new Rejected("OIDC UserInfo 访问凭证无效");
        }
        var response = http.request(http.trustedUri(oidc.userInfoEndpoint()), "GET",
            Map.of("Authorization", "Bearer " + accessToken), null, AuthEndpointClient.timeout(oidc.timeoutMillis()));
        if (!response.successful()) throw new AuthDependencyUnavailable("OIDC UserInfo 端点不可用");
        JsonNode claims = JwtExternalAuthProvider.jsonObject(response.body());
        if (!subject.equals(claims.path("sub").textValue())) throw new Rejected("OIDC UserInfo 主体与 ID Token 不一致");
        return claims;
    }

    LogoutToken logoutToken(Config config, String token) {
        JsonNode claims = jwt.signedClaims(config, token, JwtExternalAuthProvider.TokenKind.OIDC_LOGOUT);
        String subject = claims.path("sub").textValue();
        String sid = claims.path("sid").textValue();
        String jti = claims.path("jti").textValue();
        var event = claims.path("events").path("http://schemas.openid.net/event/backchannel-logout");
        if (!trustedAudience(config, claims) || !event.isObject() || claims.has("nonce")
            || !JwtExternalAuthProvider.validText(jti, 255)
            || (subject == null && sid == null)
            || claims.has("sub") && !JwtExternalAuthProvider.validText(subject, 255)
            || claims.has("sid") && !JwtExternalAuthProvider.validText(sid, 255)) {
            throw new Rejected("OIDC 退出凭证无效");
        }
        long now = Instant.now().getEpochSecond();
        long issuedAt = JwtExternalAuthProvider.seconds(claims.path("iat"));
        long expiresAt = JwtExternalAuthProvider.seconds(claims.path("exp"));
        if (issuedAt < now - 300 || issuedAt > now + 60 || expiresAt <= Math.max(now, issuedAt)) {
            throw new Rejected("OIDC 退出凭证有效期无效");
        }
        return new LogoutToken(subject, sid, "oidc-logout\n" + config.issuer() + "\n" + jti,
            Math.min(expiresAt, now + 360));
    }

    private boolean trustedAudience(Config config, JsonNode claims) {
        JsonNode audience = claims.path("aud");
        String clientId = config.oidc().clientId();
        return Objects.equals(config.issuer(), claims.path("iss").textValue())
            && JwtExternalAuthProvider.audience(audience, clientId)
            && (!(audience.isArray() && audience.size() > 1 || claims.has("azp"))
                || clientId.equals(claims.path("azp").textValue()));
    }

    record LogoutToken(String subject, String sid, String replayKey, long expiresAt) {}
}
