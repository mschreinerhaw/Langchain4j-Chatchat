package com.chatchat.api.enterprise;

import com.chatchat.enterprise.auth.ExternalAuthStore;
import com.chatchat.enterprise.auth.ExternalLoginService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.EnterpriseAdminService.UserView;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class OpenPageService implements com.chatchat.common.retrieval.ResourceAuthorizationPort.McpDelegation {
    public static final String TOKEN_PREFIX = "page_";
    public static final String REQUEST_SCOPE = "chatchat.openPageScope";
    private static final long RESUME_SECONDS = 24 * 60 * 60;
    private static final Set<String> PERMISSIONS = Set.of(
        "account:self:read", "workspace", "workspace:access", "workspace:zhice:access", "workspace:business:access",
        "workspace:chat", "workspace:chat:interact", "workspace:chat:conversation", "workspace:business:knowledge",
        "capability:data-science", "capability:data-science:images", "capability:library", "capability:mcp:query",
        "workspace:api:access");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final EnterpriseAdminService identities;
    private final SecureRandom random = new SecureRandom();

    @PostConstruct
    void initialize() {
        new ResourceDatabasePopulator(new ClassPathResource("open-pages/schema.sql")).execute(jdbc.getDataSource());
    }

    public static boolean validCode(String code) {
        return code != null && code.matches("[a-z][a-z0-9-]{0,62}");
    }

    public static boolean supportedPage(String workspace, String page) {
        return ("zhice".equals(workspace) && "chat".equals(page)) || ("business".equals(workspace) && "businessHome".equals(page));
    }

    public static List<String> permissionOptions() {
        return PERMISSIONS.stream().sorted().toList();
    }

    public static boolean allowsAgent(EnterpriseAdminService identities, Access access, String agentId) {
        return agentId != null && identities.canAccessAgent(access.settings().userId(), agentId)
            && access.settings().roleIds().stream().map(identities::getRoleAuthorization)
                .anyMatch(role -> role.allAgentAccess() || role.agentIds().contains(agentId));
    }

    public List<Application> list() {
        return jdbc.query("select * from sys_open_page_app order by app_code", this::app);
    }

    @Transactional
    public Created create(String code, Settings settings) {
        if (!validCode(code)) throw new IllegalArgumentException("开放应用编码无效");
        Settings config = validate(settings);
        if (find("app_code", code, false) != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该应用编码已存在");
        String id = UUID.randomUUID().toString();
        String secret = material("pas_");
        jdbc.update("insert into sys_open_page_app(app_code,app_id,secret_hash,config_json,revision) values(?,?,?,?,1)",
            code, id, ExternalAuthStore.hash(secret), encode(config));
        return new Created(find("app_code", code, false), secret);
    }

    @Transactional
    public Application update(String code, long revision, Settings settings) {
        Application app = existing(code, revision);
        Settings config = validate(settings);
        jdbc.update("update sys_open_page_app set config_json=?, revision=revision+1 where app_code=?",
            encode(config), app.code());
        return find("app_code", code, false);
    }

    @Transactional
    public Application disable(String code, long revision) {
        Application app = existing(code, revision);
        Settings s = app.settings();
        var disabled = new Settings(s.name(), s.workspace(), s.page(), s.tenantId(), s.userId(), s.roleIds(),
            s.permissionCodes(), s.portalOrigin(), s.ttlSeconds(), s.layout(), false);
        jdbc.update("update sys_open_page_app set config_json=?, revision=revision+1 where app_code=?",
            encode(disabled), code);
        return find("app_code", code, false);
    }

    @Transactional
    public Created reset(String code, long revision) {
        Application app = existing(code, revision);
        String secret = material("pas_");
        jdbc.update("update sys_open_page_app set secret_hash=?, revision=revision+1 where app_code=?",
            ExternalAuthStore.hash(secret), app.code());
        return new Created(find("app_code", code, false), secret);
    }

    @Transactional
    public void delete(String code, String appId, long revision) {
        Application application = existing(code, revision);
        if (!application.appId().equals(appId))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "开放应用已变更，请刷新后重试");
        jdbc.update("delete from sys_open_page_session where app_code=?", code);
        if (jdbc.update("delete from sys_open_page_app where app_code=? and app_id=? and revision=?",
            code, appId, revision) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "开放应用已更新，请刷新后重试");
    }

    public PublicPage publicPage(String code) {
        Application app = validCode(code) ? find("app_code", code, false) : null;
        if (app == null || !app.settings().enabled()) return null;
        Settings s = app.settings();
        return new PublicPage(app.code(), s.portalOrigin(), s.workspace(), s.page(), s.layout());
    }

    @Transactional
    public Issued issue(String appId, String secret, String resumeToken) {
        if (appId == null || appId.length() > 64 || !validSecret(secret, "pas_")) throw unauthorized();
        Application app = find("app_id", appId, true);
        if (app == null || !app.settings().enabled() || !MessageDigest.isEqual(
                app.secretHash().getBytes(StandardCharsets.US_ASCII),
                ExternalAuthStore.hash(secret).getBytes(StandardCharsets.US_ASCII))) throw unauthorized();
        effective(app.settings(), null);
        long now = Instant.now().getEpochSecond();
        long expires = now + app.settings().ttlSeconds();
        String token = material(TOKEN_PREFIX);
        String tokenHash = ExternalAuthStore.hash(token);
        jdbc.update("""
            delete from sys_open_page_session where app_code=? and (resume_until<=? or revision<>?)
            """, app.code(), now, app.revision());
        if (resumeToken == null) {
            resumeToken = material("par_");
            jdbc.update("""
                insert into sys_open_page_session(session_id,resume_hash,token_hash,app_code,revision,expires_at,resume_until)
                values(?,?,?,?,?,?,?)
                """, "open-" + UUID.randomUUID(), ExternalAuthStore.hash(resumeToken), tokenHash,
                app.code(), app.revision(), expires, now + RESUME_SECONDS);
        } else {
            if (!validSecret(resumeToken, "par_") || jdbc.update("""
                update sys_open_page_session set token_hash=?, expires_at=
                case when resume_until < ? then resume_until else ? end
                where resume_hash=? and app_code=? and revision=? and resume_until>?
                """, tokenHash, expires, expires, ExternalAuthStore.hash(resumeToken), app.code(), app.revision(), now) != 1)
                throw unauthorized();
            expires = jdbc.queryForObject("select expires_at from sys_open_page_session where token_hash=?", Long.class, tokenHash);
        }
        return new Issued(token, resumeToken, Instant.ofEpochSecond(expires));
    }

    public Access authenticate(String token) {
        if (!validSecret(token, TOKEN_PREFIX)) throw unauthorized();
        return jdbc.query("""
            select s.session_id,s.expires_at,a.* from sys_open_page_session s
            join sys_open_page_app a on a.app_code=s.app_code and a.revision=s.revision
            where s.token_hash=? and s.expires_at>?
            """, (rs, row) -> {
                Application app = app(rs, row);
                if (!app.settings().enabled()) throw unauthorized();
                return new Access(app.code(), app.settings(), effective(app.settings(), rs.getString("session_id")),
                    Instant.ofEpochSecond(rs.getLong("expires_at")));
            }, ExternalAuthStore.hash(token), Instant.now().getEpochSecond()).stream().findFirst().orElseThrow(OpenPageService::unauthorized);
    }

    public static boolean isRuntimeSession(String owner) {
        return owner != null && owner.matches("open-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    @Override
    public boolean isDelegated(String owner) {
        return isRuntimeSession(owner);
    }

    @Override
    public java.util.Optional<Subject> resolve(String tenant, String owner, String agent) {
        return runtimeAccess(tenant, owner)
            .filter(access -> access.user().permissionCodes().contains("workspace:chat:interact"))
            .filter(access -> agent != null && !agent.isBlank() && allowsAgent(identities, access, agent))
            .map(access -> new Subject(access.settings().userId(), Set.copyOf(access.settings().roleIds())));
    }

    /** Internal use after checking the task's persisted owner. Browser/API authorization still requires a token. */
    public java.util.Optional<Access> runtimeAccess(String tenant, String owner) {
        if (!isRuntimeSession(owner) || tenant == null) return java.util.Optional.empty();
        try {
            return jdbc.query("""
                select s.resume_until,a.* from sys_open_page_session s
                join sys_open_page_app a on a.app_code=s.app_code and a.revision=s.revision
                where s.session_id=? and s.resume_until>?
                """, (rs, row) -> {
                    var app = app(rs, row);
                    var settings = app.settings();
                    if (!settings.enabled() || !tenant.equals(settings.tenantId())) throw unauthorized();
                    return new Access(app.code(), settings, effective(settings, owner),
                        Instant.ofEpochSecond(rs.getLong("resume_until")));
                }, owner, Instant.now().getEpochSecond()).stream().findFirst();
        } catch (ResponseStatusException | IllegalArgumentException denied) {
            return java.util.Optional.empty();
        }
    }

    @Transactional
    public void revoke(String token, boolean preserveHistory) {
        if (!validSecret(token, TOKEN_PREFIX)) return;
        String hash = ExternalAuthStore.hash(token);
        if (preserveHistory) {
            jdbc.update("update sys_open_page_session set expires_at=0 where token_hash=?", hash);
        } else {
            jdbc.update("delete from sys_open_page_session where token_hash=?", hash);
        }
    }

    private UserView effective(Settings settings, String owner) {
        if (!identities.isActiveIdentity(settings.tenantId(), settings.userId())) throw unauthorized();
        UserView user = identities.getUserView(settings.userId());
        if (user.protectedAccount() || !user.roleIds().containsAll(settings.roleIds())) throw unauthorized();
        List<String> roleIds = settings.roleIds();
        Set<String> assigned = new HashSet<>();
        for (String id : roleIds) {
            var role = identities.getRoleAuthorization(id);
            if (!role.role().activeAt(Instant.now()) || !settings.tenantId().equals(role.role().getTenantId()))
                throw unauthorized();
            assigned.addAll(role.permissionIds());
        }
        Set<String> codes = identities.listPermissions().stream()
            .filter(permission -> assigned.contains(permission.getId()) && "enabled".equalsIgnoreCase(permission.getStatus()))
            .map(permission -> permission.getPermissionCode()).collect(Collectors.toSet());
        codes.retainAll(user.permissionCodes());
        if (!codes.containsAll(settings.permissionCodes())) throw unauthorized();
        if (owner == null) return user;
        return new UserView(owner, user.tenantId(), user.tenantNo(), user.tenantName(), user.orgId(), owner,
            user.displayName() == null || user.displayName().isBlank() ? user.username() : user.displayName(),
            null, null, user.status(), null, roleIds, settings.permissionCodes(),
            user.createdAt(), user.updatedAt(), false, null);
    }

    private Settings validate(Settings config) {
        if (config == null || config.name() == null || config.name().isBlank() || config.name().length() > 120
            || !supportedPage(config.workspace(), config.page()) || config.roleIds() == null || config.roleIds().isEmpty()
            || config.roleIds().size() > 20 || config.roleIds().stream().anyMatch(Objects::isNull)
            || config.permissionCodes() == null || config.permissionCodes().isEmpty()
            || config.permissionCodes().stream().anyMatch(code -> code == null || !PERMISSIONS.contains(code))
            || config.ttlSeconds() < 30 || config.ttlSeconds() > 900
            || config.portalOrigin() == null || config.layout() == null) throw new IllegalArgumentException("开放应用配置无效");
        var clean = new Settings(config.name().strip(), config.workspace(), config.page(), config.tenantId(),
            config.userId(), config.roleIds().stream().distinct().toList(), config.permissionCodes().stream().distinct().toList(),
            ExternalLoginService.normalizePortalOrigin(config.portalOrigin()), config.ttlSeconds(), config.layout(), config.enabled());
        if (!clean.permissionCodes().containsAll(List.of("workspace:api:access",
            "workspace:" + clean.workspace() + ":access",
            "zhice".equals(clean.workspace()) ? "workspace:chat" : "workspace:business:access"))) {
            throw new IllegalArgumentException("请选择开放页面所需的工作空间及页面权限");
        }
        effective(clean, null);
        return clean;
    }

    private Application existing(String code, long revision) {
        Application value = find("app_code", code, true);
        if (value == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "开放应用不存在");
        if (value.revision() != revision) throw new ResponseStatusException(HttpStatus.CONFLICT, "开放应用已更新");
        return value;
    }

    private Application find(String field, String key, boolean lock) {
        return jdbc.query("select * from sys_open_page_app where " + field + "=?" + (lock ? " for update" : ""),
            this::app, key).stream().findFirst().orElse(null);
    }

    private Application app(ResultSet row, int index) throws SQLException {
        try {
            return new Application(row.getString("app_code"), row.getString("app_id"), row.getLong("revision"),
                json.readValue(row.getString("config_json"), Settings.class), row.getString("secret_hash"));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("开放应用配置无法读取", invalid);
        }
    }

    private String encode(Settings value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("开放应用配置无法写入", invalid);
        }
    }

    private static boolean validSecret(String value, String prefix) {
        return value != null && value.length() == prefix.length() + 43 && value.startsWith(prefix)
            && value.substring(prefix.length()).matches("[a-zA-Z0-9_-]{43}");
    }

    private String material(String prefix) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "开放应用凭证或授权无效");
    }

    public record Layout(boolean hideNavigation, boolean hideSidebar, boolean hideLogout) {}
    public record Settings(String name, String workspace, String page, String tenantId, String userId,
                           List<String> roleIds, List<String> permissionCodes, String portalOrigin, int ttlSeconds,
                           Layout layout, boolean enabled) {}
    public record Application(String code, String appId, long revision, Settings settings, @JsonIgnore String secretHash) {
        @Override public String toString() { return "Application[" + code + "]"; }
    }
    public record Created(Application application, String appSecret) {
        @Override public String toString() { return "OpenPageSecret"; }
    }
    public record Issued(String token, String resumeToken, Instant expiresAt) {
        @Override public String toString() { return "OpenPageToken"; }
    }
    public record PublicPage(String code, String portalOrigin, String workspace, String page, Layout layout) {}
    public record Access(String code, Settings settings, UserView user, Instant expiresAt) {}
}
