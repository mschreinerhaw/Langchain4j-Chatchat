package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.stream.StreamSupport;

@Component
@RequiredArgsConstructor
final class JwtExternalAuthProvider implements ExternalAuthProvider {
    private static final long MAX_LIFETIME = 300;
    private static final long CLOCK_SKEW = 30;
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private final AuthJwksKeys jwks;

    @Override
    public String protocol() {
        return "JWT";
    }

    @Override
    public void validate(Config config) {
        required(config.issuer(), 512);
        required(config.audience(), 512);
        required(config.tokenType(), 128);
        if (!config.tokenType().matches("[a-zA-Z0-9.+/-]+") || "JWT".equalsIgnoreCase(config.tokenType())) {
            throw new IllegalArgumentException("请配置专用 JWT typ");
        }
        validateMapping(config);
        if (config.jwksUrl() == null) {
            key(config.publicKey());
        } else {
            if (config.publicKey() != null && !config.publicKey().isBlank()) {
                throw new IllegalArgumentException("请选择 RSA PEM 公钥或 JWKS 端点");
            }
            jwks.validate(config.jwksUrl());
        }
    }

    @Override
    public ConnectionTest testConnection(Config config) {
        return config.jwksUrl() == null ? ExternalAuthProvider.super.testConnection(config) : jwks.test(config.jwksUrl());
    }

    @Override
    public VerifiedIdentity authenticate(Config config, String credential) {
        JsonNode claims = signedClaims(config, credential, TokenKind.LOGIN);
        if (!Objects.equals(config.issuer(), claims.path("iss").textValue())
            || !audience(claims.path("aud"), config.audience())) {
            throw new Rejected("外部凭证签发方或使用范围无效");
        }
        long now = Instant.now().getEpochSecond();
        long issued = seconds(claims.path("iat"));
        long expiry = seconds(claims.path("exp"));
        if (expiry <= now) {
            throw new Rejected("外部凭证已过期，请重新认证");
        }
        if (issued > now + CLOCK_SKEW || issued < now - MAX_LIFETIME
            || expiry <= issued || expiry > issued + MAX_LIFETIME
            || (claims.has("nbf") && seconds(claims.path("nbf")) > Math.min(expiry - 1, now + CLOCK_SKEW))) {
            throw new Rejected("外部凭证有效期无效");
        }
        String nonce = claims.path("jti").textValue();
        if (!validText(nonce, 255)) throw new Rejected("外部凭证缺少有效的 jti");
        return identity(config, claims, config.issuer() + "\n" + nonce, expiry);
    }

    JsonNode signedClaims(Config config, String credential, TokenKind kind) {
        if (credential == null || credential.length() > 8192
            || !credential.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
            throw new Rejected("外部凭证格式无效");
        }
        String[] parts = credential.split("\\.");
        try {
            JsonNode header = jsonObject(Base64.getUrlDecoder().decode(parts[0]));
            String typ = header.path("typ").textValue();
            boolean typeAllowed = switch (kind) {
                case LOGIN -> Objects.equals(config.tokenType(), typ);
                case OIDC_ID -> !header.has("typ") || "JWT".equalsIgnoreCase(typ);
                case OIDC_LOGOUT -> !header.has("typ") || "JWT".equalsIgnoreCase(typ) || "logout+jwt".equalsIgnoreCase(typ);
            };
            if (!"RS256".equals(header.path("alg").textValue())
                || !typeAllowed
                || header.has("crit") || header.has("b64") || header.has("jku") || header.has("jwk")
                || header.has("x5u") || header.has("x5c")) {
                throw new Rejected("外部凭证签名类型无效");
            }
            Signature signature = Signature.getInstance("SHA256withRSA");
            var publicKey = config.jwksUrl() == null ? key(config.publicKey())
                : jwks.key(config.jwksUrl(), header.path("kid").textValue());
            signature.initVerify(publicKey);
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(Base64.getUrlDecoder().decode(parts[2]))) {
                throw new Rejected("外部凭证签名无效");
            }
            return jsonObject(Base64.getUrlDecoder().decode(parts[1]));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new Rejected("外部凭证校验失败");
        }
    }

    enum TokenKind { LOGIN, OIDC_ID, OIDC_LOGOUT }

    static JsonNode jsonObject(byte[] bytes) {
        try {
            String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode value = JSON.readTree(utf8);
            if (value != null && value.isObject()) return value;
        } catch (IOException invalid) {
            throw new Rejected("认证响应 JSON 无效");
        }
        throw new Rejected("认证响应 JSON 无效");
    }

    static VerifiedIdentity identity(Config config, JsonNode claims, String replayKey, long expiresAt) {
        JsonNode admitted = field(claims, config.admissionPath());
        if (!admitted.isBoolean() || !admitted.booleanValue()) {
            throw new Rejected("第三方未授予 AI 系统访问权限");
        }
        String subject = field(claims, config.identityPath()).textValue();
        if (!validText(subject, 255)) throw new Rejected("外部凭证缺少有效的用户标识");
        String name = optionalText(claims, config.displayNamePath());
        String email = optionalText(claims, config.emailPath());
        return new VerifiedIdentity(subject, replayKey, expiresAt, validText(name, 128) ? name : null,
            validText(email, 128) && email.matches("[^\\s@]+@[^\\s@]+") ? email : null);
    }

    static void validateMapping(Config config) {
        validatePath(config.identityPath());
        validatePath(config.admissionPath());
        if (config.displayNamePath() != null) validatePath(config.displayNamePath());
        if (config.emailPath() != null) validatePath(config.emailPath());
    }

    static boolean audience(JsonNode claim, String expected) {
        if (claim.isTextual()) {
            return expected.equals(claim.textValue());
        }
        return claim.isArray()
            && StreamSupport.stream(claim.spliterator(), false).allMatch(JsonNode::isTextual)
            && StreamSupport.stream(claim.spliterator(), false).anyMatch(value -> expected.equals(value.textValue()));
    }

    static long seconds(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new Rejected("外部凭证时间字段无效");
        }
        return value.longValue();
    }

    static JsonNode field(JsonNode root, String path) {
        for (String segment : path.split("\\.")) {
            root = root.path(segment);
        }
        return root;
    }

    private static String optionalText(JsonNode claims, String path) {
        return path == null ? null : field(claims, path).textValue();
    }

    static void validatePath(String path) {
        if (path == null || !path.matches("[A-Za-z0-9_-]{1,64}(\\.[A-Za-z0-9_-]{1,64}){0,7}")) {
            throw new IllegalArgumentException("字段路径必须是以点分隔的 JSON 属性名");
        }
    }

    private static RSAPublicKey key(String pem) {
        required(pem, 8192, false);
        try {
            String normalized = pem.strip();
            String begin = "-----BEGIN PUBLIC KEY-----";
            String end = "-----END PUBLIC KEY-----";
            if (!normalized.startsWith(begin) || !normalized.endsWith(end)) {
                throw new IllegalArgumentException();
            }
            byte[] bytes = Base64.getDecoder().decode(normalized.substring(begin.length(),
                normalized.length() - end.length()).replaceAll("\\s", ""));
            RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(bytes));
            if (publicKey.getModulus().bitLength() >= 2048 && publicKey.getModulus().bitLength() <= 4096) {
                return publicKey;
            }
        } catch (GeneralSecurityException | IllegalArgumentException ignored) {
            // Report only the expected public-key format.
        }
        throw new IllegalArgumentException("请提供 2048 至 4096 位 RSA 公钥 PEM");
    }

    private static void required(String text, int max) {
        required(text, max, true);
    }

    private static void required(String text, int max, boolean singleLine) {
        if (text == null || text.isBlank() || text.length() > max || (singleLine && !validText(text, max))) {
            throw new IllegalArgumentException("JWT 配置字段为空或超出允许格式");
        }
    }

    static boolean validText(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.equals(value.strip())
            && value.codePoints().noneMatch(Character::isISOControl);
    }
}
