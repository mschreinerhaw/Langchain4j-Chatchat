package com.chatchat.enterprise.auth;

import com.chatchat.api.ChatChatApplication;
import com.chatchat.api.testing.RuntimeSemanticPolicyFixture;
import com.chatchat.common.mcp.license.McpLicenseEntitlementPort;
import com.chatchat.enterprise.entity.identity.SysTenant;
import com.chatchat.enterprise.entity.identity.SysUser;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.apache.http.client.utils.URLEncodedUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = ChatChatApplication.class, properties = {
    "chatchat.test.context=remote-auth-flow",
    "chatchat.api.auth.enabled=true",
    "chatchat.enterprise.bootstrap.admin-password=fixture-bootstrap-password",
    "chatchat.auth.public-origin=https://ai.example.test",
    "spring.datasource.url=jdbc:h2:mem:remote_auth_flow;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE"
})
@Import(RuntimeSemanticPolicyFixture.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RemoteAuthenticationFlowTest {
    private static final String ROOT = "/api/v1/enterprise";
    private static final String MANAGEMENT = ROOT + "/auth-management";
    private static final String OIDC_ROUTE = ROOT + "/auth/oidc";
    private static final String ISSUER = "https://identity.example.test";
    private static final String CLIENT = "ai-fixture";
    private static final String SUBJECT = "provider-subject";
    private static final String EXTERNAL_ID = "mapping-id";
    private static final String CALLBACK = "https://ai.example.test" + OIDC_ROUTE + "/callback/oidc";
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private ExternalAuthStore store;
    @Autowired private EnterpriseAdminService users;
    @MockitoBean private ChatModel chat;
    @MockitoBean private McpLicenseEntitlementPort license;
    @MockitoBean private AuthEndpointClient http;

    @Test
    void ticketAndOidcRemainProviderScopedAndBackchannelLogoutRevokesOnlyMatchingSessions() throws Exception {
        KeyPair signer = keyPair();
        KeyPair rotated = keyPair();
        var signingKey = new java.util.concurrent.atomic.AtomicReference<>(signer);
        Map<String, Grant> grants = new ConcurrentHashMap<>();
        configureProviderFixture(signingKey, grants);
        String admin = users.login("admin", "fixture-bootstrap-password").token();
        SysTenant tenant = new SysTenant();
        tenant.setTenantCode("remote-fixture");
        tenant.setTenantName("Remote identity fixture");
        tenant = users.saveTenant(tenant);
        SysUser local = new SysUser();
        local.setTenantId(tenant.getId());
        local.setUsername("local-remote-fixture");
        local.setDisplayName("Local account");
        local.setPasswordHash("fixture-user-password");
        var user = users.saveUser(local, java.util.List.of());

        Map<String, Object> ticket = settings("Ticket fixture", "TICKET");
        ticket.put("ticket", Map.of("endpoint", ISSUER + "/ticket", "method", "POST", "parameter", "ticket",
            "successPath", "success", "issuerPath", "iss", "audiencePath", "aud", "expiresAtPath", "exp",
            "requestFormat", "JSON", "requestParameters", Map.of("service", "fixture-app"),
            "requestHeaders", Map.of("X-Auth-Service", "fixture-app")));
        saveDraft("ticket", tenant.getId(), ticket, admin);
        assertThat(ok(post(provider("ticket", "connection")), revision(), admin).path("reached").asBoolean()).isTrue();
        assertThat(ok(post(provider("ticket", "test")), Map.of("revision", 1, "credential", "fixture-ticket-test"), admin)
            .path("passed").asBoolean()).isTrue();
        ok(post(provider("ticket", "publish")), revision(), admin);
        bind(user.id(), "ticket", admin);
        ok(put(MANAGEMENT + "/policy"), Map.of("mode", "MIXED", "localAllowed", true,
            "defaultProvider", "ticket", "landingPath", "/"), admin);
        String ticketToken = ok(post(ROOT + "/auth/external"),
            Map.of("providerCode", "ticket", "credential", "fixture-ticket-login"), null).path("token").asText();
        assertThat(store.resolveSession(ticketToken).orElseThrow().userId()).isEqualTo(user.id());
        mvc.perform(request(post(ROOT + "/auth/external"), Map.of("providerCode", "ticket", "credential", "fixture-ticket-login"), null))
            .andExpect(status().isUnauthorized());
        mvc.perform(request(post(ROOT + "/auth/external"), Map.of("providerCode", "ticket", "credential", "fixture-ticket-denied"), null))
            .andExpect(status().isUnauthorized());

        int initialUnavailable = ok(get(MANAGEMENT + "/health"), null, admin).path("unavailable").asInt();
        mvc.perform(request(post(ROOT + "/auth/external"), Map.of("providerCode", "ticket", "credential", "fixture-ticket-unavailable"), null))
            .andExpect(status().isServiceUnavailable());
        assertThat(ok(get(MANAGEMENT + "/health"), null, admin).path("unavailable").asInt()).isEqualTo(initialUnavailable + 1);
        assertThat(store.resolveSession(ticketToken)).isPresent();

        Map<String, Object> oidc = settings("OIDC fixture", "OIDC");
        oidc.put("jwksUrl", ISSUER + "/jwks");
        oidc.put("oidc", Map.of("authorizationEndpoint", ISSUER + "/authorize", "tokenEndpoint", ISSUER + "/token",
            "redirectUri", CALLBACK, "clientId", CLIENT, "scopes", "openid profile", "userInfoEndpoint", ISSUER + "/userinfo"));
        oidc.put("displayNamePath", "userinfo.name");
        oidc.put("syncProfile", true);
        saveDraft("oidc", tenant.getId(), oidc, admin);
        BrowserFlow test = start(grants, "test-sid", true, admin, false);
        assertThat(ok(post(MANAGEMENT + "/oidc/finish"), test.callback(), admin).path("passed").asBoolean()).isTrue();
        ok(post(provider("oidc", "publish")), revision(), admin);
        bind(user.id(), "oidc", admin);

        BrowserFlow first = start(grants, "sid-1", false, null, false);
        mvc.perform(get(OIDC_ROUTE + "/callback/oidc").param("state", first.state()).param("code", first.code()).param("iss", ISSUER))
            .andExpect(status().isSeeOther())
            .andExpect(header().string("Referrer-Policy", "no-referrer"))
            .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/index.html#oidc?providerCode=oidc&")));
        Map<String, Object> forged = new HashMap<>(first.callback());
        forged.put("proof", encode(new byte[32]));
        mvc.perform(request(post(OIDC_ROUTE + "/finish"), forged, null)).andExpect(status().isUnauthorized());
        JsonNode firstResult = ok(post(OIDC_ROUTE + "/finish"), first.callback(), null);
        String firstToken = firstResult.path("token").asText();
        assertThat(firstResult.path("user").path("displayName").asText()).isEqualTo("Verified UserInfo");
        assertThat(store.resolveSession(firstToken).orElseThrow().userId()).isEqualTo(user.id());
        mvc.perform(request(post(OIDC_ROUTE + "/finish"), first.callback(), null)).andExpect(status().isUnauthorized());

        signingKey.set(rotated);
        BrowserFlow second = start(grants, "sid-2", false, null, false);
        String secondToken = ok(post(OIDC_ROUTE + "/finish"), second.callback(), null).path("token").asText();
        BrowserFlow wrongNonce = start(grants, "sid-other", false, null, true);
        mvc.perform(request(post(OIDC_ROUTE + "/finish"), wrongNonce.callback(), null)).andExpect(status().isUnauthorized());
        BrowserFlow wrongUserInfo = start(grants, "sid-wrong-sub", false, null, false);
        mvc.perform(request(post(OIDC_ROUTE + "/finish"), wrongUserInfo.callback(), null)).andExpect(status().isUnauthorized());

        Map<String, Object> logout = Map.of("sub", SUBJECT, "sid", "sid-1", "jti", UUID.randomUUID().toString(),
            "events", Map.of("http://schemas.openid.net/event/backchannel-logout", Map.of()));
        formLogout(sign(signer, "logout+jwt", logout), 400);
        assertThat(store.resolveSession(firstToken)).isPresent();
        String valid = sign(rotated, "logout+jwt", logout);
        formLogout(valid, 200);
        formLogout(valid, 200);
        assertThat(store.resolveSession(firstToken)).isEmpty();
        assertThat(store.resolveSession(secondToken)).isPresent();
        assertThat(store.resolveSession(ticketToken)).isPresent();

        formLogout(sign(rotated, "logout+jwt", Map.of("sub", SUBJECT, "jti", UUID.randomUUID().toString(),
            "events", Map.of("http://schemas.openid.net/event/backchannel-logout", Map.of()))), 200);
        assertThat(store.resolveSession(secondToken)).isEmpty();
        assertThat(store.resolveSession(ticketToken)).isPresent();

        Map<String, Object> jwt = settings("JWT with JWKS", "JWT");
        jwt.put("jwksUrl", ISSUER + "/jwks");
        jwt.put("tokenType", "fixture-login+jwt");
        saveDraft("remote-jwt", tenant.getId(), jwt, admin);
        assertThat(ok(post(provider("remote-jwt", "connection")), revision(), admin).path("reached").asBoolean()).isTrue();
        assertThat(ok(post(provider("remote-jwt", "test")), Map.of("revision", 1, "credential", loginJwt(rotated)), admin)
            .path("passed").asBoolean()).isTrue();
        ok(post(provider("remote-jwt", "publish")), revision(), admin);
        bind(user.id(), "remote-jwt", admin);
        var jwtSession = ok(post(ROOT + "/auth/external"),
            Map.of("providerCode", "remote-jwt", "credential", loginJwt(rotated)), null);
        assertThat(store.resolveSession(jwtSession.path("token").asText()).orElseThrow().userId()).isEqualTo(user.id());
    }

    @Test
    void reusableOpaqueSessionTokenIsVerifiedAgainAndUsesAShortLocalSession() throws Exception {
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        when(http.trustedUri(anyString())).thenAnswer(call -> AuthEndpointClient.httpsUri(call.getArgument(0)));
        when(http.request(any(URI.class), anyString(), anyMap(), nullable(byte[].class), anyInt())).thenAnswer(call -> {
            assertThat(((URI) call.getArgument(0)).getPath()).isEqualTo("/session-verify");
            Map<String, String> headers = call.getArgument(2);
            String method = call.getArgument(1);
            if ("HEAD".equals(method)) {
                assertThat(headers).isEmpty();
                return new AuthEndpointClient.Response(405, new byte[0]);
            }
            checks.incrementAndGet();
            assertThat(method).isEqualTo("GET");
            String token = headers.get("X-Session-Token");
            assertThat(headers).containsOnlyKeys("X-Session-Token");
            assertThat((byte[]) call.getArgument(3)).isNull();
            if ("expired-token".equals(token)) return new AuthEndpointClient.Response(401, new byte[0]);
            if ("down-token".equals(token)) return new AuthEndpointClient.Response(503, new byte[0]);
            return response(Map.of("active", true, "localIdentifier", EXTERNAL_ID,
                "aiAccess", !"denied-token".equals(token), "exp", "short-token".equals(token)
                    ? Instant.now().getEpochSecond() + 30 : Instant.now().getEpochSecond() + 3600));
        });
        String admin = users.login("admin", "fixture-bootstrap-password").token();
        SysTenant tenant = new SysTenant();
        tenant.setTenantCode("session-fixture");
        tenant.setTenantName("Session fixture");
        tenant = users.saveTenant(tenant);
        SysUser local = new SysUser();
        local.setTenantId(tenant.getId());
        local.setUsername("session-fixture-user");
        local.setDisplayName("Existing source account");
        local.setPasswordHash("fixture-local-password");
        var user = users.saveUser(local, java.util.List.of());
        Map<String, Object> sourceConfig = new HashMap<>(Map.of("name", "Session fixture", "protocol", "SESSION_TOKEN",
            "identityPath", "localIdentifier", "admissionPath", "aiAccess"));
        sourceConfig.put("sessionToken", Map.of("endpoint", ISSUER + "/session-verify", "method", "GET",
            "headerName", "X-Session-Token", "activePath", "active", "expiresAtPath", "exp", "localSessionSeconds", 120,
            "portalOrigin", "https://portal.fixture.test/"));
        saveDraft("remote-session", tenant.getId(), sourceConfig, admin);
        assertThat(ok(post(provider("remote-session", "connection")), revision(), admin).path("reached").asBoolean()).isTrue();
        assertThat(ok(post(provider("remote-session", "test")), Map.of("revision", 1, "credential", "opaque-token"), admin)
            .path("passed").asBoolean()).isTrue();
        ok(post(provider("remote-session", "publish")), revision(), admin);
        when(license.workspaceEntitlement()).thenReturn(new McpLicenseEntitlementPort.WorkspaceEntitlement(
            true, java.util.Set.of("permissions"), "VALID"));
        mvc.perform(get("/api/v1/workspaces/permissions/manifest").header("Authorization", "Bearer " + admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.manifest.pages[?(@.id=='systemAuth')]").isNotEmpty());
        mvc.perform(get(MANAGEMENT + "/users").param("tenantId", tenant.getId()).param("query", "session-fixture")
                .header("Authorization", "Bearer " + admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].id").value(user.id()))
            .andExpect(jsonPath("$.data.items[0].username").value(user.username()));
        mvc.perform(get(MANAGEMENT + "/users").param("tenantId", tenant.getId()).param("query", "admin")
                .header("Authorization", "Bearer " + admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        bind(user.id(), "remote-session", admin);
        ok(put(MANAGEMENT + "/policy"), Map.of("mode", "MIXED", "localAllowed", true,
            "defaultProvider", "remote-session", "landingPath", "/"), admin);
        mvc.perform(get(ROOT + "/auth/options")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.providers[?(@.code=='remote-session')].portalOrigin",
                org.hamcrest.Matchers.contains("https://portal.fixture.test")));
        String endpoint = ROOT + "/auth/external";
        var exchange = Map.of("providerCode", "remote-session", "credential", "opaque-token");
        JsonNode first = ok(post(endpoint), exchange, null);
        JsonNode second = ok(post(endpoint), exchange, null);
        assertThat(first.path("token").asText()).isNotEqualTo("opaque-token").isNotEqualTo(second.path("token").asText());
        assertThat(store.resolveSession(first.path("token").asText()).orElseThrow().userId()).isEqualTo(user.id());
        assertThat(checks.get()).isEqualTo(3);
        assertThat(Instant.parse(first.path("expiresAt").asText())).isBeforeOrEqualTo(Instant.now().plusSeconds(120));
        JsonNode shortLease = ok(post(endpoint), Map.of("providerCode", "remote-session", "credential", "short-token"), null);
        assertThat(Instant.parse(shortLease.path("expiresAt").asText())).isBeforeOrEqualTo(Instant.now().plusSeconds(30));
        for (String rejected : java.util.List.of("expired-token", "denied-token", "invalid token")) {
            mvc.perform(request(post(endpoint), Map.of("providerCode", "remote-session", "credential", rejected), null))
                .andExpect(status().isUnauthorized());
        }
        mvc.perform(request(post(endpoint), Map.of("providerCode", "remote-session", "credential", "down-token"), null))
            .andExpect(status().isServiceUnavailable());
        assertThat(checks.get()).isEqualTo(7);
    }

    private String loginJwt(KeyPair key) throws Exception {
        return sign(key, "fixture-login+jwt",
            Map.of("localIdentifier", EXTERNAL_ID, "aiAccess", true, "jti", UUID.randomUUID().toString()));
    }

    private void formLogout(String token, int statusCode) throws Exception {
        mvc.perform(post(OIDC_ROUTE + "/logout/oidc").contentType("application/x-www-form-urlencoded")
            .formField("logout_token", token)).andExpect(status().is(statusCode));
    }

    private BrowserFlow start(Map<String, Grant> grants, String sid, boolean test, String admin, boolean wrongNonce) throws Exception {
        String proof = encode(MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
        String challenge = sha256(proof);
        var result = ok(post(test ? provider("oidc", "oidc/start") : OIDC_ROUTE + "/start"),
            Map.of("providerCode", "oidc", "revision", 1, "challenge", challenge), admin);
        String state = result.path("state").asText();
        Map<String, String> query = parameters(URI.create(result.path("authorizationUrl").asText()));
        assertThat(query).containsEntry("redirect_uri", CALLBACK).containsEntry("code_challenge_method", "S256")
            .containsEntry("state", state).containsEntry("response_type", "code");
        String code = UUID.randomUUID().toString();
        grants.put(code, new Grant(wrongNonce ? "invalid-nonce" : query.get("nonce"), query.get("code_challenge"), sid));
        return new BrowserFlow(state, code, Map.of("providerCode", "oidc", "state", state, "proof", proof, "code", code, "issuer", ISSUER));
    }

    private void configureProviderFixture(java.util.concurrent.atomic.AtomicReference<KeyPair> key, Map<String, Grant> grants) {
        when(http.trustedUri(anyString())).thenAnswer(call -> AuthEndpointClient.httpsUri(call.getArgument(0)));
        when(http.request(any(URI.class), anyString(), anyMap(), nullable(byte[].class), anyInt())).thenAnswer(call -> {
            URI uri = call.getArgument(0);
            String method = call.getArgument(1);
            Map<String, String> headers = call.getArgument(2);
            byte[] body = call.getArgument(3);
            return switch (uri.getPath()) {
                case "/jwks" -> {
                    RSAPublicKey publicKey = (RSAPublicKey) key.get().getPublic();
                    yield response(Map.of("keys", java.util.List.of(Map.of("kty", "RSA", "kid", "fixture", "alg", "RS256", "use", "sig",
                        "n", encode(unsigned(publicKey.getModulus())), "e", encode(unsigned(publicKey.getPublicExponent()))))));
                }
                case "/ticket" -> {
                    if ("HEAD".equals(method)) yield new AuthEndpointClient.Response(405, new byte[0]);
                    assertThat(method).isEqualTo("POST");
                    assertThat(headers).containsEntry("Content-Type", "application/json").containsEntry("X-Auth-Service", "fixture-app");
                    JsonNode payload = json.readTree(body);
                    assertThat(payload.path("service").asText()).isEqualTo("fixture-app");
                    String ticket = payload.path("ticket").asText();
                    if (ticket.endsWith("unavailable")) yield new AuthEndpointClient.Response(503, new byte[0]);
                    yield response(Map.of("success", true, "aiAccess", !ticket.endsWith("denied"), "localIdentifier", EXTERNAL_ID,
                        "iss", ISSUER, "aud", CLIENT, "exp", Instant.now().plusSeconds(90).getEpochSecond()));
                }
                case "/token" -> {
                    Map<String, String> fields = parameters(URI.create("https://test.example?" + new String(body, StandardCharsets.UTF_8)));
                    Grant grant = grants.remove(fields.get("code"));
                    assertThat(grant).isNotNull();
                    assertThat(fields).containsEntry("client_id", CLIENT).containsEntry("redirect_uri", CALLBACK);
                    assertThat(sha256(fields.get("code_verifier"))).isEqualTo(grant.challenge());
                    yield response(Map.of("id_token", sign(key.get(), "JWT", Map.of("sub", SUBJECT, "sid", grant.sid(),
                        "nonce", grant.nonce(), "localIdentifier", EXTERNAL_ID, "aiAccess", true)),
                        "access_token", "sid-wrong-sub".equals(grant.sid()) ? "wrong-sub" : "userinfo-access",
                        "token_type", "Bearer"));
                }
                case "/userinfo" -> response(Map.of("sub",
                    "Bearer wrong-sub".equals(headers.get("Authorization")) ? "unrelated" : SUBJECT, "name", "Verified UserInfo"));
                default -> throw new AssertionError("Unexpected fixture endpoint");
            };
        });
    }

    private static Map<String, String> parameters(URI uri) {
        return URLEncodedUtils.parse(uri, StandardCharsets.UTF_8).stream()
            .collect(Collectors.toMap(org.apache.http.NameValuePair::getName, org.apache.http.NameValuePair::getValue));
    }

    private AuthEndpointClient.Response response(Map<String, Object> data) throws Exception {
        return new AuthEndpointClient.Response(200, json.writeValueAsBytes(data));
    }

    private String sign(KeyPair signer, String typ, Map<String, Object> values) throws Exception {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> data = new HashMap<>(Map.of("iss", ISSUER, "aud", CLIENT, "iat", now, "exp", now + 120));
        data.putAll(values);
        String input = encode(json.writeValueAsBytes(Map.of("alg", "RS256", "kid", "fixture", "typ", typ)))
            + "." + encode(json.writeValueAsBytes(data));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signer.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + encode(signature.sign());
    }

    private Map<String, Object> settings(String name, String protocol) {
        return new HashMap<>(Map.of("name", name, "protocol", protocol, "issuer", ISSUER, "audience", CLIENT,
            "identityPath", "localIdentifier", "admissionPath", "aiAccess"));
    }

    private void saveDraft(String source, String tenant, Map<String, Object> config, String admin) throws Exception {
        ok(put(provider(source, "draft")), Map.of("tenantId", tenant, "config", config), admin);
    }

    private void bind(String user, String code, String admin) throws Exception {
        ok(put(MANAGEMENT + "/users/" + user + "/bindings"), Map.of("code", code, "externalId", EXTERNAL_ID, "enabled", true), admin);
    }

    private JsonNode ok(MockHttpServletRequestBuilder builder, Object data, String token) throws Exception {
        var result = mvc.perform(request(builder, data, token)).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }

    private MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder builder, Object data, String token) throws Exception {
        if (data != null) builder.contentType("application/json").content(json.writeValueAsBytes(data));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return builder;
    }

    private static Map<String, Integer> revision() {
        return Map.of("revision", 1);
    }

    private static String provider(String source, String path) {
        return MANAGEMENT + "/providers/" + source + "/" + path;
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String sha256(String value) throws Exception {
        return encode(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(byte[] bytes) {
        return BASE64.encodeToString(bytes);
    }

    private static byte[] unsigned(java.math.BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private record Grant(String nonce, String challenge, String sid) {}
    private record BrowserFlow(String state, String code, Map<String, Object> callback) {}
}
