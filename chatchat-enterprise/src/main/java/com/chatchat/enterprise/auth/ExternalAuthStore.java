package com.chatchat.enterprise.auth;

import com.chatchat.enterprise.auth.ExternalAuthProvider.Config;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class ExternalAuthStore {
    public static final String SESSION_PREFIX = "ext_";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @PostConstruct
    void initialize() {
        new ResourceDatabasePopulator(new ClassPathResource("auth/schema.sql")).execute(jdbc.getDataSource());
        if (policyRow(false).isEmpty()) {
            try {
                jdbc.update("insert into sys_auth_policy (id, mode, local_allowed, landing_path) values (1, 'LOCAL', true, '/')");
            } catch (DuplicateKeyException ignored) {
                // Another instance initialized the policy.
            }
        }
    }

    public Policy policy() {
        return policyRow(false).orElseThrow();
    }

    public void lockPolicy() {
        policyRow(true).orElseThrow();
    }

    private Optional<Policy> policyRow(boolean lock) {
        return jdbc.query("select * from sys_auth_policy where id=1" + (lock ? " for update" : ""),
            (rs, row) -> new Policy(rs.getString("mode"), rs.getBoolean("local_allowed"),
                rs.getString("default_provider"), rs.getString("landing_path"))).stream().findFirst();
    }

    void savePolicy(Policy policy) {
        jdbc.update("update sys_auth_policy set mode=?, local_allowed=?, default_provider=?, landing_path=? where id=1",
            policy.mode(), policy.localAllowed(), policy.defaultProvider(), policy.landingPath());
    }

    List<Provider> providers() {
        return jdbc.query("select * from sys_auth_provider order by code", this::providerRow);
    }

    Provider provider(String code, boolean lock) {
        return jdbc.query("select * from sys_auth_provider where code=?" + (lock ? " for update" : ""),
            this::providerRow, code).stream().findFirst().orElse(null);
    }

    private Provider providerRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Provider(rs.getString("code"), rs.getString("tenant_id"), config(rs.getString("draft")),
            rs.getLong("revision"), rs.getObject("tested_revision", Long.class), rs.getObject("tested_at", Long.class),
            rs.getObject("test_passed", Boolean.class), rs.getObject("active_revision", Long.class),
            rs.getBoolean("enabled"));
    }

    void deleteProvider(String code) {
        jdbc.update("delete from sys_auth_oidc_flow where provider_code=?", code);
        jdbc.update("delete from sys_auth_session where provider_code=?", code);
        jdbc.update("delete from sys_auth_oidc_logout where provider_code=?", code);
        jdbc.update("delete from sys_user_identity where provider_code=?", code);
        jdbc.update("delete from sys_auth_config_history where provider_code=?", code);
        if (jdbc.update("delete from sys_auth_provider where code=?", code) != 1) {
            throw new IllegalStateException("认证源已变更，请刷新后重试");
        }
    }

    void saveDraft(String code, String tenantId, Config draft, Provider previous) {
        if (previous == null) {
            jdbc.update("insert into sys_auth_provider (code, tenant_id, draft, revision, enabled) values (?, ?, ?, 1, false)",
                code, tenantId, encode(draft));
            return;
        }
        jdbc.update("""
            update sys_auth_provider set draft=?, revision=revision+1, tested_revision=null, tested_at=null,
                test_passed=null where code=?
            """, encode(draft), code);
    }

    void saveTest(Provider provider, boolean passed) {
        jdbc.update("update sys_auth_provider set tested_revision=?, tested_at=?, test_passed=? where code=?",
            provider.revision(), now(), passed, provider.code());
    }

    void publish(Provider provider, String actorId) {
        jdbc.update("""
            insert into sys_auth_config_history (provider_code, revision, config_json, published_at, actor_id)
            values (?, ?, ?, ?, ?)
            """, provider.code(), provider.revision(), encode(provider.draft()), now(), actorId);
        activate(provider.code(), provider.revision(), true);
    }

    void activate(String code, long revision, boolean enabled) {
        jdbc.update("update sys_auth_provider set active_revision=?, enabled=? where code=?", revision, enabled, code);
        jdbc.update("delete from sys_auth_session where provider_code=?", code);
    }

    List<Version> versions(String code) {
        return jdbc.query("""
            select * from sys_auth_config_history where provider_code=? order by revision desc
            """, this::versionRow, code);
    }

    Version version(String code, long revision) {
        return jdbc.query("select * from sys_auth_config_history where provider_code=? and revision=?",
            this::versionRow, code, revision).stream().findFirst().orElse(null);
    }

    private Version versionRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Version(rs.getLong("revision"), config(rs.getString("config_json")), rs.getLong("published_at"),
            rs.getString("actor_id"));
    }

    List<Identity> identities(String localUserId) {
        return jdbc.query("""
            select * from sys_user_identity where local_user_id=? order by provider_code, external_user_id
            """, this::identityRow, localUserId);
    }

    Identity identity(String code, String externalId) {
        return jdbc.query("select * from sys_user_identity where provider_code=? and external_id_hash=?",
            this::identityRow, code, hash(externalId)).stream().findFirst().orElse(null);
    }

    Identity identityById(String id) {
        return jdbc.query("select * from sys_user_identity where id=?", this::identityRow, id)
            .stream().findFirst().orElse(null);
    }

    private Identity identityRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Identity(rs.getString("id"), rs.getString("provider_code"), rs.getString("external_user_id"),
            rs.getString("local_user_id"), rs.getBoolean("enabled"), rs.getObject("last_login_at", Long.class));
    }

    Identity bind(String code, String externalId, String localUserId, boolean enabled) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
            insert into sys_user_identity (id, provider_code, external_id_hash, external_user_id, local_user_id, enabled)
            values (?, ?, ?, ?, ?, ?)
            """, id, code, hash(externalId), externalId, localUserId, enabled);
        return identityById(id);
    }

    void updateBinding(String id, String externalId, boolean enabled) {
        jdbc.update("""
            update sys_user_identity set last_login_at=case when external_id_hash=? then last_login_at else null end,
                external_id_hash=?, external_user_id=?, enabled=? where id=?
            """, hash(externalId), hash(externalId), externalId, enabled, id);
        jdbc.update("delete from sys_auth_session where identity_id=?", id);
    }

    void unbind(String id) {
        jdbc.update("delete from sys_auth_session where identity_id=?", id);
        jdbc.update("delete from sys_user_identity where id=?", id);
    }

    boolean consume(String replayKey, long expiresAt) {
        jdbc.update("delete from sys_auth_replay where expires_at<=?", now());
        String digest = hash(replayKey);
        if (!jdbc.queryForList("select credential_hash from sys_auth_replay where credential_hash=?", String.class, digest).isEmpty()) {
            return false;
        }
        jdbc.update("insert into sys_auth_replay (credential_hash, expires_at) values (?, ?)", digest, expiresAt);
        return true;
    }

    public void startSession(Identity identity, String token, Instant expiresAt, ExternalAuthProvider.OidcSession oidc) {
        jdbc.update("delete from sys_auth_session where expires_at<=?", now());
        jdbc.update("""
            insert into sys_auth_session (token_hash, identity_id, local_user_id, provider_code, expires_at)
            values (?, ?, ?, ?, ?)
            """, hash(token), identity.id(), identity.localUserId(), identity.providerCode(), expiresAt.getEpochSecond());
        if (oidc != null) {
            jdbc.update("""
                insert into sys_auth_oidc_session (token_hash, provider_code, subject_hash, sid_hash) values (?, ?, ?, ?)
                """, hash(token), identity.providerCode(), hash(oidc.subject()), oidc.sid() == null ? null : hash(oidc.sid()));
        }
        jdbc.update("update sys_user_identity set last_login_at=? where id=?", now(), identity.id());
    }

    public Optional<Session> resolveSession(String token) {
        if (token == null || !token.matches("ext_[A-Za-z0-9_-]{43}")) {
            return Optional.empty();
        }
        return jdbc.query("""
            select s.local_user_id, p.tenant_id from sys_auth_session s
              join sys_user_identity i on i.id=s.identity_id and i.local_user_id=s.local_user_id and i.provider_code=s.provider_code
              join sys_auth_provider p on p.code=i.provider_code
            where s.token_hash=? and s.expires_at>? and i.enabled=true and p.enabled=true
            """, (rs, row) -> new Session(rs.getString(1), rs.getString(2)), hash(token), now()).stream().findFirst();
    }

    void revokeAllSessions() {
        jdbc.update("delete from sys_auth_session");
    }

    public void revokeUserSessions(String localUserId) {
        jdbc.update("delete from sys_auth_session where local_user_id=?", localUserId);
    }

    public void revokeTenantSessions(String tenantId) {
        jdbc.update("delete from sys_auth_session where provider_code in (select code from sys_auth_provider where tenant_id=?)",
            tenantId);
    }

    public void removeUserBindings(String localUserId) {
        jdbc.update("delete from sys_user_identity where local_user_id=?", localUserId);
    }

    public boolean revokeSession(String token) {
        return jdbc.update("delete from sys_auth_session where token_hash=?", hash(token)) == 1;
    }

    boolean loggedOutWhileAuthenticating(String code, ExternalAuthProvider.OidcSession oidc) {
        var targets = new java.util.ArrayList<String>();
        targets.add(logoutTarget(oidc.subject(), null));
        if (oidc.sid() != null) {
            targets.add(logoutTarget(null, oidc.sid()));
            targets.add(logoutTarget(oidc.subject(), oidc.sid()));
        }
        String markers = String.join(",", java.util.Collections.nCopies(targets.size(), "?"));
        var values = new java.util.ArrayList<Object>();
        values.add(code);
        values.add(oidc.startedAt());
        values.addAll(targets);
        return jdbc.queryForObject("select count(*) from sys_auth_oidc_logout where provider_code=? and received_at>=? and target_hash in ("
            + markers + ")", Integer.class, values.toArray()) > 0;
    }

    void revokeOidcSessions(String code, String subject, String sid) {
        long time = now();
        String target = logoutTarget(subject, sid);
        jdbc.update("delete from sys_auth_oidc_logout where received_at<?", time - 600);
        int updated = jdbc.update("update sys_auth_oidc_logout set received_at=? where provider_code=? and target_hash=?",
            time, code, target);
        if (updated == 0) {
            jdbc.update("insert into sys_auth_oidc_logout (provider_code, target_hash, received_at) values (?, ?, ?)", code, target, time);
        }
        String sql = """
            delete from sys_auth_session where token_hash in
              (select token_hash from sys_auth_oidc_session where provider_code=?
            """;
        var arguments = new java.util.ArrayList<String>();
        arguments.add(code);
        if (subject != null) {
            sql += " and subject_hash=?";
            arguments.add(hash(subject));
        }
        if (sid != null) {
            sql += " and sid_hash=?";
            arguments.add(hash(sid));
        }
        jdbc.update(sql + ")", arguments.toArray());
    }

    private static String logoutTarget(String subject, String sid) {
        return hash((subject == null ? "" : subject) + "\n" + (sid == null ? "" : sid));
    }

    void saveOidcFlow(String state, OidcFlow flow) {
        jdbc.update("delete from sys_auth_oidc_flow where expires_at<=?", now());
        jdbc.update("""
            insert into sys_auth_oidc_flow (state_hash, provider_code, revision, browser_challenge,
                pkce_verifier, nonce, actor_id, expires_at) values (?, ?, ?, ?, ?, ?, ?, ?)
            """, hash(state), flow.providerCode(), flow.revision(), flow.browserChallenge(), flow.pkceVerifier(),
            flow.nonce(), flow.actorId(), flow.startedAt() + 300);
    }

    OidcFlow takeOidcFlow(String state, String code, String challenge, String actorId) {
        String digest = hash(state);
        OidcFlow flow = jdbc.query("select * from sys_auth_oidc_flow where state_hash=? and expires_at>? for update",
            (rs, row) -> new OidcFlow(rs.getString("provider_code"), rs.getLong("revision"), rs.getString("browser_challenge"),
                rs.getString("pkce_verifier"), rs.getString("nonce"), rs.getString("actor_id"), rs.getLong("expires_at") - 300), digest, now())
            .stream().findFirst().orElse(null);
        if (flow == null || !code.equals(flow.providerCode()) || !challenge.equals(flow.browserChallenge())
            || !java.util.Objects.equals(flow.actorId(), actorId)) {
            throw new Rejected("OIDC 登录状态无效或已过期");
        }
        jdbc.update("delete from sys_auth_oidc_flow where state_hash=?", digest);
        return flow;
    }

    record OidcFlow(String providerCode, long revision, String browserChallenge, String pkceVerifier, String nonce,
                    String actorId, long startedAt) {}

    private String encode(Config config) {
        try {
            return json.writeValueAsString(config);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("认证配置序列化失败");
        }
    }

    private Config config(String encoded) {
        try {
            return json.readValue(encoded, Config.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("认证配置无法读取");
        }
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record Policy(String mode, boolean localAllowed, String defaultProvider, String landingPath) {
        public boolean permitsLocal() {
            return !"EXTERNAL".equals(mode) && localAllowed;
        }
    }

    public record Provider(String code, String tenantId, Config draft, long revision, Long testedRevision,
                           Long testedAt, Boolean testPassed, Long activeRevision, boolean enabled) {}

    public record Version(long revision, Config config, long publishedAt, String actorId) {}

    public record Identity(String id, String providerCode, String externalUserId, String localUserId, boolean enabled,
                           Long lastLoginAt) {}

    public record Session(String userId, String tenantId) {}
}
