package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.stream.StreamSupport;

@Component
@RequiredArgsConstructor
class AuthJwksKeys {
    private final AuthEndpointClient http;

    void validate(String url) {
        if (http.trustedUri(url).getRawQuery() != null) {
            throw new IllegalArgumentException("JWKS 端点不能包含查询参数");
        }
    }

    ExternalAuthProvider.ConnectionTest test(String url) {
        try {
            keys(url);
            return new ExternalAuthProvider.ConnectionTest(true, true, "JWKS 端点可访问，身份仍须使用凭证验证");
        } catch (Rejected | IllegalArgumentException unavailable) {
            return new ExternalAuthProvider.ConnectionTest(true, false, "JWKS 端点不可用或响应无效");
        }
    }

    RSAPublicKey key(String url, String kid) {
        if (!JwtExternalAuthProvider.validText(kid, 128)) {
            throw new Rejected("JWT 缺少有效的 kid");
        }
        JsonNode matched = null;
        for (JsonNode candidate : keys(url)) {
            if (kid.equals(candidate.path("kid").textValue())) {
                if (matched != null) throw new Rejected("JWKS 中的 kid 重复");
                matched = candidate;
            }
        }
        if (matched == null || !"RSA".equals(matched.path("kty").textValue())
            || matched.has("alg") && !"RS256".equals(matched.path("alg").textValue())
            || matched.has("use") && !"sig".equals(matched.path("use").textValue())
            || matched.has("key_ops") && !canVerify(matched.path("key_ops"))) {
            throw new Rejected("JWKS 中没有匹配的 RS256 验签公钥");
        }
        try {
            BigInteger modulus = number(matched.path("n"), 684);
            BigInteger exponent = number(matched.path("e"), 8);
            if (modulus.bitLength() < 2048 || modulus.bitLength() > 4096 || exponent.compareTo(BigInteger.valueOf(3)) < 0
                || !exponent.testBit(0)) {
                throw new IllegalArgumentException();
            }
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new Rejected("JWKS 公钥无效");
        }
    }

    private JsonNode keys(String url) {
        var response = http.request(http.trustedUri(url), "GET", Map.of(), null, 3000);
        if (!response.successful()) throw new AuthDependencyUnavailable("JWKS 端点不可用");
        JsonNode keys = JwtExternalAuthProvider.jsonObject(response.body()).path("keys");
        if (!keys.isArray() || keys.isEmpty() || keys.size() > 64) throw new Rejected("JWKS 格式无效");
        return keys;
    }

    private static boolean canVerify(JsonNode operations) {
        return operations.isArray() && StreamSupport.stream(operations.spliterator(), false)
            .anyMatch(operation -> "verify".equals(operation.textValue()));
    }

    private static BigInteger number(JsonNode value, int max) {
        String encoded = value.textValue();
        if (encoded == null || encoded.length() > max || !encoded.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException();
        }
        return new BigInteger(1, Base64.getUrlDecoder().decode(encoded));
    }
}
