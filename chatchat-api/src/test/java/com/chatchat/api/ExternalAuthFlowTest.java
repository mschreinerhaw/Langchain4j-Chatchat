package com.chatchat.api;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.enterprise.auth.ExternalAuthStore;
import com.chatchat.enterprise.entity.identity.SysRole;
import com.chatchat.enterprise.entity.identity.SysTenant;
import com.chatchat.enterprise.entity.identity.SysUser;
import com.chatchat.enterprise.repository.identity.SysPermissionRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.EnterpriseAdminService.RoleAuthorizationRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@org.springframework.context.annotation.Import(com.chatchat.api.testing.RuntimeSemanticPolicyFixture.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "chatchat.test.context=external-auth-flow",
    "chatchat.api.auth.enabled=true",
    "chatchat.enterprise.bootstrap.admin-password=fixture-bootstrap-password",
    "spring.datasource.url=jdbc:h2:mem:external_auth_flow;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE",
    "chatchat.auth.emergency.allowed-addresses=127.0.0.1"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExternalAuthFlowTest {
    private static final String ROOT = "/api/v1/enterprise";
    private static final String MANAGEMENT = ROOT + "/auth-management";
    private static final String SOURCE = MANAGEMENT + "/providers/fixture";
    private static final String ISSUER = "fixture-issuer";
    private static final String AUDIENCE = "fixture-ai";
    private static final String TYPE = "lingdong-test+jwt";
    private static final String SUBJECT = "fixture-external-user";
    private static final String PASSWORD = "fixture-account-password";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private EnterpriseAdminService users;
    @Autowired private SysPermissionRepository permissions;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private ChatModel chatModel;

    @Test
    void publishedJwtUsesLocalIdentityAndRevokesAcrossDatabaseReaders() throws Exception {
        KeyPair signer = keyPair();
        KeyPair nextSigner = keyPair();
        String admin = users.login("admin", "fixture-bootstrap-password").token();
        var tenant = new SysTenant();
        tenant.setTenantCode("jwt-fixture");
        tenant.setTenantName("JWT fixture");
        tenant = users.saveTenant(tenant);
        var role = new SysRole();
        role.setTenantId(tenant.getId());
        role.setRoleCode("JWT_FIXTURE");
        role.setRoleName("JWT fixture");
        role = users.saveRole(role);
        var permission = permissions.findByPermissionCode("account:self:read").orElseThrow();
        users.saveRoleAuthorization(role.getId(), new RoleAuthorizationRequest(List.of(permission.getId()), List.of(), null, List.of()));
        SysUser local = new SysUser();
        local.setTenantId(tenant.getId());
        local.setUsername("jwt-fixture-user");
        local.setDisplayName("Existing local user");
        local.setPasswordHash(PASSWORD);
        var user = users.saveUser(local, List.of(role.getId()));
        String passwordToken = text(ok(post(ROOT + "/auth/login"), Map.of("username", user.username(), "password", PASSWORD), null), "token");

        mvc.perform(get(MANAGEMENT + "/settings").header("Authorization", bearer(passwordToken))).andExpect(status().isForbidden());
        mvc.perform(get(ROOT + "/auth/options")).andExpect(jsonPath("$.data.providers").isEmpty());
        assertCode(post(ROOT + "/auth/external"), Map.of("providerCode", "fixture", "userId", SUBJECT), null, 401);
        ok(put(SOURCE + "/draft"), draft(tenant.getId(), null, signer), admin);
        assertCode(post(SOURCE + "/publish"), Map.of("revision", 1), admin, 400);
        ok(post(SOURCE + "/test"), Map.of("revision", 1, "credential", jwt(signer, Map.of())), admin);
        ok(post(SOURCE + "/publish"), Map.of("revision", 1), admin);
        ok(put(MANAGEMENT + "/policy"), Map.of("mode", "EXTERNAL", "localAllowed", false,
            "defaultProvider", "fixture", "landingPath", "/"), admin);
        mvc.perform(get(ROOT + "/auth/options")).andExpect(jsonPath("$.data.providers[0].code").value("fixture"))
            .andExpect(jsonPath("$.data.localAllowed").value(false));
        assertCode(post(ROOT + "/auth/login"), Map.of("username", user.username(), "password", PASSWORD), null, 403);
        assertCode(post(ROOT + "/auth/external"), Map.of("providerCode", "fixture", "userId", SUBJECT), null, 401);
        assertCode(put(MANAGEMENT + "/policy"), Map.of("mode", "MIXED", "localAllowed", true,
            "defaultProvider", "fixture", "landingPath", "//other.example/"), admin, 400);
        assertCode(post(ROOT + "/auth/emergency"), Map.of("username", user.username(), "password", PASSWORD), null, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null, 401);

        String bindingRoute = MANAGEMENT + "/users/" + user.id() + "/bindings";
        String bindingId = text(ok(put(bindingRoute), Map.of("code", "fixture", "externalId", SUBJECT, "enabled", true), admin), "id");
        assertCode(put(bindingRoute), Map.of("code", "fixture", "externalId", SUBJECT, "enabled", true), admin, 400);
        assertCode(post(ROOT + "/auth/external"), external(jwt(nextSigner, Map.of())), null, 401);
        var keyUrlHeader = Map.of("alg", "RS256", "typ", TYPE, "jku", "https://example.invalid/keys");
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of(), keyUrlHeader)), null, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of("aud", "another-app"))), null, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of("iss", "another-issuer"))), null, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of("aiAccess", false))), null, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of("exp", Instant.now().minusSeconds(1).getEpochSecond()))), null, 401);

        String credential = jwt(signer, Map.of("administrator", true, "roles", List.of("SUPER_ADMIN")));
        JsonNode authenticated = ok(post(ROOT + "/auth/external"), external(credential), null);
        String token = text(authenticated, "token");
        assertThat(authenticated.path("user").path("id").asText()).isEqualTo(user.id());
        assertThat(authenticated.path("user").path("permissionCodes").get(0).asText()).isEqualTo("account:self:read");
        assertThat(authenticated.path("user").path("permissionCodes").size()).isEqualTo(1);
        assertCode(post(ROOT + "/auth/external"), external(credential), null, 401);
        assertCode(get(ROOT + "/auth/me"), null, credential, 401);
        mvc.perform(get(ROOT + "/auth/me").header("Authorization", bearer(token))).andExpect(status().isOk())
            .andExpect(request().attribute(ApiAuthenticationFilter.CURRENT_USER_ID, user.id()));
        assertThat(new ExternalAuthStore(jdbc, json).resolveSession(token)).isPresent();

        ok(put(SOURCE + "/draft"), draft(tenant.getId(), 1L, nextSigner), admin);
        JsonNode failed = ok(post(SOURCE + "/test"), Map.of("revision", 2, "credential", jwt(signer, Map.of())), admin);
        assertThat(failed.path("passed").asBoolean()).isFalse();
        ok(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null);
        ok(post(SOURCE + "/test"), Map.of("revision", 2, "credential", jwt(nextSigner, Map.of())), admin);
        ok(post(SOURCE + "/publish"), Map.of("revision", 2), admin);
        assertCode(get(ROOT + "/auth/me"), null, token, 401);
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null, 401);
        ok(post(ROOT + "/auth/external"), external(jwt(nextSigner, Map.of())), null);
        ok(put(SOURCE + "/active"), Map.of("revision", 1, "enabled", true), admin);
        String restored = text(ok(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null), "token");
        ok(delete(bindingRoute + "/" + bindingId), null, admin);
        assertCode(get(ROOT + "/auth/me"), null, restored, 401);
        assertThat(new ExternalAuthStore(jdbc, json).resolveSession(restored)).isEmpty();

        String emergencyToken = text(ok(post(ROOT + "/auth/emergency"),
            Map.of("username", "admin", "password", "fixture-bootstrap-password"), null), "token");
        mvc.perform(get(MANAGEMENT + "/settings").header("Authorization", bearer(emergencyToken))).andExpect(status().isOk());
        ok(put(MANAGEMENT + "/policy"), Map.of("mode", "MIXED", "localAllowed", true,
            "defaultProvider", "fixture", "landingPath", "/#/w/permissions/systemAuth"), admin);
        ok(post(ROOT + "/auth/login"), Map.of("username", user.username(), "password", PASSWORD), null);
        var autoDraft = draft(tenant.getId(), 2L, signer, true);
        ok(put(SOURCE + "/draft"), autoDraft, admin);
        ok(post(SOURCE + "/test"), Map.of("revision", 3, "credential", jwt(signer, Map.of())), admin);
        ok(post(SOURCE + "/publish"), Map.of("revision", 3), admin);
        Map<String, Object> profile = Map.of("name", "Fixture profile", "email", "fixture@example.invalid");
        JsonNode created = ok(post(ROOT + "/auth/external"),
            external(jwt(signer, Map.of("administrator", true, "profile", profile))), null);
        assertThat(text(created.path("user"), "displayName")).isEqualTo("Fixture profile");
        assertThat(text(created.path("user"), "email")).isEqualTo("fixture@example.invalid");
        assertThat(created.path("user").path("id").asText()).isNotEqualTo(user.id());
        assertThat(created.path("user").path("roleIds").isEmpty()).isTrue();
        assertThat(created.path("user").path("permissionCodes").isEmpty()).isTrue();
        String createdToken = text(created, "token");
        assertCode(get(MANAGEMENT + "/settings"), null, createdToken, 403);
        ok(post(ROOT + "/auth/external/logout"), null, createdToken);
        assertThat(new ExternalAuthStore(jdbc, json).resolveSession(createdToken)).isEmpty();
        String nextToken = text(ok(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null), "token");
        SysUser update = new SysUser();
        update.setId(text(created.path("user"), "id"));
        update.setTenantId(tenant.getId());
        update.setUsername(text(created.path("user"), "username"));
        update.setDisplayName("Fixture profile");
        update.setStatus("disabled");
        users.saveUser(update, null);
        assertThat(new ExternalAuthStore(jdbc, json).resolveSession(nextToken)).isEmpty();
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null, 401);
        update.setStatus("enabled");
        users.saveUser(update, null);
        nextToken = text(ok(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null), "token");
        ok(put(SOURCE + "/active"), Map.of("enabled", false), admin);
        assertThat(new ExternalAuthStore(jdbc, json).resolveSession(nextToken)).isEmpty();
        assertCode(post(ROOT + "/auth/external"), external(jwt(signer, Map.of())), null, 401);
        ok(put(MANAGEMENT + "/policy"), Map.of("mode", "LOCAL", "localAllowed", true, "landingPath", "/"), admin);
        ok(post(ROOT + "/auth/login"), Map.of("username", user.username(), "password", PASSWORD), null);

    }

    @Test
    void upgradeAndRollbackScriptsLeaveExistingBusinessTablesIntact() {
        String version = "20261204_01__external_auth.sql";
        Map<String, String> dialects = Map.of("h2", "REGULAR", "mysql", "MySQL", "postgresql", "PostgreSQL");
        dialects.forEach((dialect, mode) -> {
            var datasource = new DriverManagerDataSource("jdbc:h2:mem:auth_migration_" + dialect
                + ";DB_CLOSE_DELAY=-1;MODE=" + mode, "sa", "");
            var client = new JdbcTemplate(datasource);
            client.execute("create table existing_business_data (local_user_id varchar(64))");
            client.update("insert into existing_business_data values ('existing-local-user')");
            executeScript(datasource, "../database/migration/" + dialect + "/V" + version);
            executeScript(datasource, "../database/migration/" + dialect + "/V" + version);
            assertThat(client.queryForObject("select count(*) from sys_auth_provider", Integer.class)).isZero();
            executeScript(datasource, "../database/migration/" + dialect + "/V20261204_02__auth_oidc_flow.sql");
            executeScript(datasource, "../database/migration/" + dialect + "/V20261204_03__auth_oidc_logout.sql");
            executeScript(datasource, "../database/migration/" + dialect + "/V20261204_03__auth_oidc_logout.sql");
            executeScript(datasource, "../database/rollback/" + dialect + "/R20261204_03__auth_oidc_logout.sql");
            executeScript(datasource, "../database/rollback/" + dialect + "/R20261204_02__auth_oidc_flow.sql");
            executeScript(datasource, "../database/rollback/" + dialect + "/R" + version);
            assertThat(client.queryForList("select local_user_id from existing_business_data", String.class))
                .containsExactly("existing-local-user");
        });
    }

    @Test
    void authenticationManagementUsesLocalTenantAndActivePlatformRole() throws Exception {
        var root = users.login("admin", "fixture-bootstrap-password");
        String tenantId = createTenant("auth-scope-local", "enabled");
        String otherTenantId = createTenant("auth-scope-other", "enabled");
        String disabledTenantId = createTenant("auth-scope-disabled", "disabled");
        var delegate = createAuthManager(tenantId, "auth-scope-delegate");
        var platformDelegate = createAuthManager(root.user().tenantId(), "auth-scope-platform-delegate");
        String tenantsRoute = MANAGEMENT + "/tenants";

        mvc.perform(prepare(get(tenantsRoute), null, root.token())).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[?(@.id=='" + tenantId + "')]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.id=='" + otherTenantId + "')]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.id=='" + disabledTenantId + "')]").isEmpty())
            .andExpect(jsonPath("$.data[?(@.current==true)]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.current==true && @.id=='" + root.user().tenantId() + "')]").isNotEmpty());
        for (var scoped : List.of(delegate, platformDelegate)) {
            JsonNode listed = ok(get(tenantsRoute), null, scoped.token());
            assertThat(listed.size()).isEqualTo(1);
            assertThat(listed.get(0).path("id").asText()).isEqualTo(scoped.user().tenantId());
            assertThat(listed.get(0).path("current").asBoolean()).isTrue();
        }

        String localSource = MANAGEMENT + "/providers/auth-scope-local";
        String otherSource = MANAGEMENT + "/providers/auth-scope-other";
        KeyPair signer = keyPair();
        ok(put(otherSource + "/draft"), draft(otherTenantId, null, signer), root.token());
        ok(put(localSource + "/draft"), draft(tenantId, null, signer), delegate.token());
        JsonNode settings = ok(get(MANAGEMENT + "/settings"), null, delegate.token());
        assertThat(settings.hasNonNull("policy")).isFalse();
        assertThat(settings.path("providers").size()).isEqualTo(1);
        assertThat(settings.path("providers").get(0).path("tenantId").asText()).isEqualTo(tenantId);
        ok(get(localSource + "/history"), null, delegate.token());
        assertCode(put(otherSource + "/draft"), draft(otherTenantId, 1L, signer), delegate.token(), 403);
        assertCode(get(otherSource + "/history"), null, delegate.token(), 403);
        assertCode(post(otherSource + "/publish"), Map.of("revision", 1), delegate.token(), 403);
        assertCode(get(MANAGEMENT + "/users").param("tenantId", otherTenantId), null, delegate.token(), 403);
        assertCode(get(MANAGEMENT + "/users/" + root.user().id() + "/bindings"), null, delegate.token(), 403);
        assertCode(get(MANAGEMENT + "/audit"), null, delegate.token(), 403);
        assertCode(put(MANAGEMENT + "/policy"), Map.of("mode", "LOCAL", "localAllowed", true, "landingPath", "/"), delegate.token(), 403);
    }

    private String createTenant(String code, String status) {
        var tenant = new SysTenant();
        tenant.setTenantCode(code);
        tenant.setTenantName(code);
        tenant.setStatus(status);
        return users.saveTenant(tenant).getId();
    }

    private EnterpriseAdminService.AuthResult createAuthManager(String tenantId, String username) {
        var role = new SysRole();
        role.setTenantId(tenantId);
        role.setRoleCode("AUTH_SCOPE_DELEGATE");
        role.setRoleName("Authentication manager");
        role = users.saveRole(role);
        var permission = permissions.findByPermissionCode("system:auth:manage").orElseThrow();
        users.saveRoleAuthorization(role.getId(), new RoleAuthorizationRequest(List.of(permission.getId()), List.of(), null, List.of()));
        var local = new SysUser();
        local.setTenantId(tenantId);
        local.setUsername(username);
        local.setDisplayName(username);
        local.setPasswordHash(PASSWORD);
        users.saveUser(local, List.of(role.getId()));
        return users.login(username, PASSWORD);
    }

    private static void executeScript(DriverManagerDataSource datasource, String path) {
        new ResourceDatabasePopulator(new FileSystemResource(path)).execute(datasource);
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, Object payload, String token) throws Exception {
        String body = mvc.perform(prepare(request, payload, token)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data");
    }

    private void assertCode(MockHttpServletRequestBuilder request, Object payload, String token, int code) throws Exception {
        mvc.perform(prepare(request, payload, token)).andExpect(status().is(code));
    }

    private MockHttpServletRequestBuilder prepare(MockHttpServletRequestBuilder request, Object payload, String token) throws Exception {
        if (payload != null) request.contentType("application/json").content(json.writeValueAsBytes(payload));
        if (token != null) request.header("Authorization", bearer(token));
        return request;
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private static String text(JsonNode node, String property) {
        return node.path(property).asText();
    }

    private static Map<String, String> external(String credential) {
        return Map.of("providerCode", "fixture", "credential", credential);
    }

    private Map<String, Object> draft(String tenant, Long revision, KeyPair signer) {
        return draft(tenant, revision, signer, false);
    }

    private Map<String, Object> draft(String tenant, Long revision, KeyPair signer, boolean autoProvision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantId", tenant);
        body.put("expectedRevision", revision);
        var config = new LinkedHashMap<String, Object>(Map.of("name", "JWT fixture", "protocol", "JWT", "issuer", ISSUER,
            "audience", AUDIENCE, "tokenType", TYPE, "identityPath", "sub", "admissionPath", "aiAccess",
            "autoProvision", autoProvision, "publicKey", "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(signer.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----"));
        if (autoProvision) {
            config.put("displayNamePath", "profile.name");
            config.put("emailPath", "profile.email");
            config.put("syncProfile", true);
        }
        body.put("config", config);
        return body;
    }

    private String jwt(KeyPair signer, Map<String, Object> overrides) throws Exception {
        return jwt(signer, overrides, Map.of("alg", "RS256", "typ", TYPE));
    }

    private String jwt(KeyPair signer, Map<String, Object> overrides, Map<String, String> header) throws Exception {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>(Map.of("iss", ISSUER, "aud", AUDIENCE,
            "sub", SUBJECT, "iat", now, "exp", now + 120, "jti", UUID.randomUUID().toString(), "aiAccess", true));
        claims.putAll(overrides);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String signed = encoder.encodeToString(json.writeValueAsBytes(header))
            + "." + encoder.encodeToString(json.writeValueAsBytes(claims));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signer.getPrivate());
        signature.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + encoder.encodeToString(signature.sign());
    }

    private static KeyPair keyPair() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }
}
