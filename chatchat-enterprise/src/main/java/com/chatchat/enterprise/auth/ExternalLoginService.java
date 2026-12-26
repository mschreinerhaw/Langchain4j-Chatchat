package com.chatchat.enterprise.auth;

import com.chatchat.enterprise.auth.ExternalAuthProvider.Config;
import com.chatchat.enterprise.auth.ExternalAuthProvider.VerifiedIdentity;
import com.chatchat.enterprise.auth.ExternalAuthStore.OidcFlow;
import com.chatchat.enterprise.auth.ExternalAuthStore.Identity;
import com.chatchat.enterprise.auth.ExternalAuthStore.Policy;
import com.chatchat.enterprise.auth.ExternalAuthStore.Provider;
import com.chatchat.enterprise.auth.ExternalAuthStore.Version;
import com.chatchat.enterprise.entity.audit.SysAuditLog;
import com.chatchat.enterprise.entity.identity.SysUser;
import com.chatchat.enterprise.repository.audit.SysAuditLogRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.EnterpriseAdminService.AuthResult;
import com.chatchat.enterprise.service.EnterpriseAdminService.UserView;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ExternalLoginService {
    public static String normalizePortalOrigin(String value) {
        return SessionTokenExternalAuthProvider.portalOrigin(value);
    }
    public static final String MANAGE_PERMISSION = "system:auth:manage";
    private static final String UNAVAILABLE = "第三方认证源不可用";

    private final ExternalAuthStore store;
    private final EnterpriseAdminService users;
    private final SysAuditLogRepository audits;
    private final List<ExternalAuthProvider> adapters;
    private final OidcExternalAuthProvider oidc;
    private final TransactionTemplate transactions;
    private final SecureRandom random = new SecureRandom();

    public LoginOptions loginOptions() {
        Policy policy = store.policy();
        List<Source> sources = "LOCAL".equals(policy.mode()) ? List.of() : store.providers().stream()
            .filter(Provider::enabled)
            .map(provider -> {
                Config config = active(provider).config();
                String portalOrigin = "SESSION_TOKEN".equals(config.protocol()) && config.sessionToken() != null
                    ? SessionTokenExternalAuthProvider.portalOrigin(config.sessionToken().portalOrigin()) : null;
                return new Source(provider.code(), config.name(), config.protocol(), portalOrigin,
                    portalOrigin == null ? null : config.sessionToken().embed());
            })
            .toList();
        return new LoginOptions(policy.permitsLocal(), policy.defaultProvider(), policy.landingPath(), sources);
    }

    public Management management(String tenantId) {
        var providers = store.providers();
        if (tenantId != null) {
            providers = providers.stream().filter(provider -> tenantId.equals(provider.tenantId())).toList();
        }
        return new Management(tenantId == null ? store.policy() : null, providers,
            adapters.stream().map(ExternalAuthProvider::protocol).toList());
    }

    public boolean isProviderInTenant(String code, String tenantId) {
        Provider provider = store.provider(code, false);
        return provider != null && tenantId.equals(provider.tenantId());
    }

    public List<SysAuditLog> auditEvents() {
        return audits.findTop100ByResourceTypeOrderByCreatedAtDesc("external_auth");
    }

    public AuthHealth health() {
        int windowMinutes = 15;
        Instant since = Instant.now().minusSeconds(windowMinutes * 60L);
        return new AuthHealth(windowMinutes, auditCount("external-login", "success", since),
            auditCount("external-login", "failure", since), auditCount("external-unavailable", "failure", since));
    }

    private long auditCount(String action, String result, Instant since) {
        return audits.countByModuleNameAndActionNameAndResultAndCreatedAtGreaterThanEqual("auth", action, result, since);
    }

    public record AuthHealth(int windowMinutes, long successes, long rejections, long unavailable) {}

    @Transactional
    public void savePolicy(Policy policy, UserView actor) {
        if (policy == null || policy.mode() == null || !Set.of("LOCAL", "EXTERNAL", "MIXED").contains(policy.mode())
            || "LOCAL".equals(policy.mode()) && !policy.localAllowed()) {
            throw new IllegalArgumentException("登录策略无效");
        }
        String landing = policy.landingPath();
        if (landing == null || landing.length() > 200 || !landing.matches("/(?:index\\.html)?(?:#/?[A-Za-z0-9/_-]+)?") || landing.contains("//")) {
            throw new IllegalArgumentException("请输入本站登录后路径");
        }
        store.lockPolicy();
        if (policy.defaultProvider() != null) {
            Provider provider = requireProvider(policy.defaultProvider(), false);
            if (!provider.enabled()) {
                throw new IllegalArgumentException("默认认证源必须已启用");
            }
        } else if (!policy.permitsLocal()) {
            throw new IllegalArgumentException("关闭普通本地登录前请选择已启用的默认认证源");
        }
        store.savePolicy(new Policy(policy.mode(), policy.permitsLocal(), policy.defaultProvider(), policy.landingPath()));
        if ("LOCAL".equals(policy.mode())) {
            store.revokeAllSessions();
        }
        audit(actor, "auth-policy", policy.mode());
    }

    @Transactional
    public void saveDraft(String code, String tenantId, Long expectedRevision, Config config, UserView actor) {
        checkCode(code);
        if (config == null || !JwtExternalAuthProvider.validText(config.name(), 120)) {
            throw new IllegalArgumentException("认证源名称无效");
        }
        adapter(config).validate(config);
        if (OidcExternalAuthProvider.PROTOCOL.equals(config.protocol())) {
            oidc.validateCallback(config, code);
        }
        store.lockPolicy();
        Provider previous = store.provider(code, true);
        if (previous != null && !previous.tenantId().equals(tenantId)) {
            throw new IllegalArgumentException("认证源租户为固定属性");
        }
        if (!Objects.equals(expectedRevision, previous == null ? null : previous.revision())) {
            throw new IllegalArgumentException("草稿已更新，请刷新后重试");
        }
        store.saveDraft(code, tenantId, config, previous);
        audit(actor, previous == null ? "auth-provider-create" : "auth-draft-update", code);
    }

    public ExternalAuthProvider.ConnectionTest testConnection(String code, long revision) {
        Config config = draft(code, revision, false).draft();
        return adapter(config).testConnection(config);
    }

    public TestResult testDraft(String code, long revision, String credential, UserView actor) {
        Config config = draft(code, revision, false).draft();
        return verifyDraft(code, revision, actor, () -> adapter(config).authenticate(config, credential));
    }

    private TestResult verifyDraft(String code, long revision, UserView actor,
                                   java.util.function.Supplier<VerifiedIdentity> verification) {
        VerifiedIdentity verified = null;
        String failure = null;
        try {
            verified = verification.get();
        } catch (Rejected | IllegalArgumentException denied) {
            failure = denied instanceof Rejected ? denied.getMessage() : "认证配置不可用";
        }
        VerifiedIdentity identity = verified;
        String reason = failure;
        return transactions.execute(status -> {
            Provider provider = requireDraft(code, revision);
            TestResult result;
            if (identity == null) {
                result = new TestResult(false, null, null, null, reason);
            } else if (!acceptCredential(identity)) {
                result = new TestResult(false, null, null, null, "外部凭证已使用或已过期");
            } else {
                result = new TestResult(true, identity.externalId(), identity.displayName(), identity.email(),
                    "凭证、准入和身份字段验证成功");
            }
            store.saveTest(provider, result.passed());
            audit(actor, result.passed() ? "auth-test-success" : "auth-test-failure", code);
            return result;
        });
    }

    @Transactional
    public void publish(String code, long revision, UserView actor) {
        Provider provider = requireDraft(code, revision);
        if (!Boolean.TRUE.equals(provider.testPassed()) || !Objects.equals(provider.testedRevision(), revision)) {
            throw new IllegalArgumentException("当前草稿需要通过凭证验证测试");
        }
        if (store.version(code, revision) != null) {
            throw new IllegalArgumentException("该版本已发布，请使用启用或回滚操作");
        }
        store.publish(provider, actor.id());
        audit(actor, "auth-publish", code + "/" + revision);
    }

    public List<Version> history(String code) {
        requireProvider(code, false);
        return store.versions(code);
    }

    @Transactional
    public void activate(String code, Long revision, boolean enabled, UserView actor) {
        store.lockPolicy();
        Provider provider = requireProvider(code, true);
        Long target = revision == null ? provider.activeRevision() : revision;
        if (target == null || store.version(code, target) == null) {
            throw new IllegalArgumentException("认证配置版本不存在");
        }
        store.activate(code, target, enabled);
        audit(actor, !enabled ? "auth-provider-disable-and-revoke" : revision == null ? "auth-provider-enable" : "auth-rollback",
            code + "/" + target);
    }

    @Transactional
    public void deleteProvider(String code, String tenantId, long revision, boolean enabled, UserView actor) {
        Provider provider = requireDraft(code, revision);
        if (!provider.tenantId().equals(tenantId) || provider.enabled() != enabled) {
            throw new IllegalArgumentException("认证源已变更，请刷新后重试");
        }
        if (code.equals(store.policy().defaultProvider())) {
            throw new IllegalArgumentException("请先在登录策略中更换或取消默认认证源");
        }
        store.deleteProvider(code);
        audit(actor, "auth-provider-delete", code);
    }

    public List<Identity> bindings(String userId) {
        users.getUserView(userId);
        return store.identities(userId);
    }

    @Transactional
    public Identity bind(String userId, String id, String code, String externalId, boolean enabled, UserView actor) {
        store.lockPolicy();
        Provider provider = requireProvider(code, true);
        UserView user = users.getUserView(userId);
        if (user.protectedAccount() || !user.tenantId().equals(provider.tenantId())) {
            throw new IllegalArgumentException("本地账户无法绑定该认证源");
        }
        if (!JwtExternalAuthProvider.validText(externalId, 255)) {
            throw new IllegalArgumentException("外部用户标识无效");
        }
        Identity existing = store.identity(code, externalId);
        if (existing != null && !existing.id().equals(id)) {
            throw new IllegalArgumentException("外部用户标识已存在绑定");
        }
        if (id == null) {
            Identity binding = store.bind(code, externalId, userId, enabled);
            audit(actor, "auth-bind", binding.id());
            return binding;
        }
        Identity before = requireBinding(userId, id);
        if (!before.providerCode().equals(code)) {
            throw new IllegalArgumentException("请先解除旧认证源绑定");
        }
        store.updateBinding(id, externalId, enabled);
        audit(actor, "auth-binding-update-and-revoke", id);
        return store.identityById(id);
    }

    @Transactional
    public void unbind(String userId, String id, UserView actor) {
        store.lockPolicy();
        requireBinding(userId, id);
        store.unbind(id);
        audit(actor, "auth-unbind-and-revoke", id);
    }

    public AuthResult login(String code, String credential) {
        return login(code, credential, null, null);
    }

    public AuthResult login(String code, String credential, String mode, String portalOrigin) {
        Provider provider = currentSource(code, false);
        Config config = active(provider).config();
        if (mode != null && (!"iframe".equals(mode) || !Objects.equals(iframeOrigin(config), portalOrigin)
                || portalOrigin == null)) {
            throw new Rejected("认证源未授权此 iframe 来源");
        }
        return completeLogin(code, provider.activeRevision(), config, adapter(config).authenticate(config, credential));
    }

    public String iframeOrigin(String code) {
        try {
            return iframeOrigin(active(currentSource(code, false)).config());
        } catch (Rejected | IllegalArgumentException denied) {
            return null;
        }
    }

    private static String iframeOrigin(Config config) {
        var session = config.sessionToken();
        if (!"SESSION_TOKEN".equals(config.protocol()) || session == null || session.embed() == null
                || !session.embed().enabled()) return null;
        return SessionTokenExternalAuthProvider.portalOrigin(session.portalOrigin());
    }

    private AuthResult completeLogin(String code, long revision, Config config, VerifiedIdentity verified) {
        return completeLogin(code, revision, config, verified, null);
    }

    /** Desktop credentials use an already configured external provider and an existing local binding. */
    public AuthResult loginDesktop(String code, String credential, String username) {
        if (!JwtExternalAuthProvider.validText(username, 128)) throw new Rejected("桌面登录身份无效");
        Provider provider = currentSource(code, false);
        Config config = active(provider).config();
        if (OidcExternalAuthProvider.PROTOCOL.equals(config.protocol())) throw new Rejected("该认证源需要浏览器授权");
        return completeLogin(code, provider.activeRevision(), config, adapter(config).authenticate(config, credential), username);
    }

    private AuthResult completeLogin(String code, long revision, Config config, VerifiedIdentity verified, String desktopUsername) {
        LoginOutcome outcome = transactions.execute(status -> {
            store.lockPolicy();
            Provider provider = currentSource(code, true);
            if (!Objects.equals(provider.activeRevision(), revision)) {
                throw new Rejected("认证配置已更新，请重新认证");
            }
            try {
                return new LoginOutcome(openSession(provider, config, verified, desktopUsername), null);
            } catch (Rejected denied) {
                return new LoginOutcome(null, denied);
            }
        });
        if (outcome.failure() != null) throw outcome.failure();
        return outcome.session();
    }

    private AuthResult openSession(Provider provider, Config config, VerifiedIdentity verified, String desktopUsername) {
        String code = provider.code();
        if (!acceptCredential(verified)) {
            throw new Rejected("外部凭证已使用或已过期，请重新认证");
        }
        if (verified.oidcSession() != null && store.loggedOutWhileAuthenticating(code, verified.oidcSession())) {
            throw new Rejected("第三方会话已退出，请重新认证");
        }
        Identity binding = store.identity(code, verified.externalId());
        if (binding == null && desktopUsername == null && config.autoProvision()) {
            SysUser user = new SysUser();
            user.setTenantId(provider.tenantId());
            user.setUsername("sso-" + UUID.randomUUID());
            user.setDisplayName(user.getUsername());
            user.setPasswordHash(UUID.randomUUID() + "-" + UUID.randomUUID());
            if (!users.isActiveTenant(provider.tenantId())) {
                throw new Rejected("本地租户不可用");
            }
            UserView created = users.saveUser(user, List.of());
            binding = store.bind(code, verified.externalId(), created.id(), true);
            audit(created, "auth-auto-bind", binding.id());
        }
        if (binding == null || !binding.enabled()) {
            throw new Rejected("外部身份未绑定或已停用，请联系管理员");
        }
        if (!users.isActiveIdentity(provider.tenantId(), binding.localUserId())) {
            throw new Rejected("关联的本地账号不可用");
        }
        if (desktopUsername != null && !desktopUsername.equals(users.getUserView(binding.localUserId()).username())) {
            throw new Rejected("桌面登录身份无效");
        }
        return users.startExternalSession(binding, provider.tenantId(),
            config.syncProfile() ? verified.displayName() : null, config.syncProfile() ? verified.email() : null,
            verified.oidcSession(), verified.sessionDeadline());
    }

    private boolean acceptCredential(VerifiedIdentity verified) {
        return verified.expiresAt() > Instant.now().getEpochSecond()
            && (verified.replayKey() == null ? verified.sessionDeadline() != null
                : store.consume(verified.replayKey(), verified.expiresAt()));
    }

    @Transactional
    public OidcStart startOidc(String code, String challenge, Long draftRevision, UserView actor) {
        requireRandomValue(challenge);
        store.lockPolicy();
        boolean testing = draftRevision != null && actor != null;
        Provider provider = testing ? draft(code, draftRevision, true) : currentSource(code, true);
        Config config = testing ? provider.draft() : active(provider).config();
        requireOidc(config, code);
        String state = secureRandom();
        String verifier = secureRandom();
        String nonce = secureRandom();
        long revision = testing ? draftRevision : provider.activeRevision();
        String url = oidc.authorizationUrl(config, state, nonce, browserChallenge(verifier));
        store.saveOidcFlow(state, new OidcFlow(code, revision, challenge, verifier, nonce, testing ? actor.id() : null, Instant.now().getEpochSecond()));
        return new OidcStart(url, state);
    }

    public AuthResult finishOidc(OidcCallback callback) {
        OidcFlow flow = consumeOidc(callback, null);
        Provider provider = currentSource(flow.providerCode(), false);
        if (!Objects.equals(provider.activeRevision(), flow.revision())) {
            throw new Rejected("认证配置已更新，请重新认证");
        }
        Config config = active(provider).config();
        requireOidc(config, flow.providerCode());
        return completeLogin(flow.providerCode(), flow.revision(), config, exchange(config, callback, flow));
    }

    public TestResult finishOidcTest(OidcCallback callback, UserView actor) {
        OidcFlow flow = consumeOidc(callback, actor.id());
        Config config = draft(flow.providerCode(), flow.revision(), false).draft();
        requireOidc(config, flow.providerCode());
        return verifyDraft(flow.providerCode(), flow.revision(), actor, () -> exchange(config, callback, flow));
    }

    private VerifiedIdentity exchange(Config config, OidcCallback callback, OidcFlow flow) {
        if (callback.denied()) throw new Rejected("第三方授权失败或已取消");
        return oidc.exchange(config, callback.code(), flow.pkceVerifier(), flow.nonce(), callback.issuer(), flow.startedAt());
    }

    private OidcFlow consumeOidc(OidcCallback callback, String actorId) {
        checkCode(callback.providerCode());
        requireRandomValue(callback.state());
        requireRandomValue(callback.proof());
        return transactions.execute(status -> store.takeOidcFlow(callback.state(), callback.providerCode(),
            browserChallenge(callback.proof()), actorId));
    }

    public void logoutFromOidc(String code, String token) {
        Provider provider = currentSource(code, false);
        Config config = active(provider).config();
        requireOidc(config, code);
        var logout = oidc.logoutToken(config, token);
        transactions.executeWithoutResult(status -> {
            store.lockPolicy();
            Provider current = currentSource(code, true);
            if (!Objects.equals(current.activeRevision(), provider.activeRevision())
                || logout.expiresAt() <= Instant.now().getEpochSecond()) {
                throw new Rejected("OIDC 退出凭证无效或配置已更新");
            }
            if (store.consume(code + "\n" + logout.replayKey(), logout.expiresAt())) {
                store.revokeOidcSessions(code, logout.subject(), logout.sid());
                SysAuditLog log = new SysAuditLog();
                log.setTenantId(provider.tenantId());
                log.setActorName(code);
                log.setModuleName("auth");
                log.setActionName("auth-oidc-backchannel-logout");
                log.setResourceType("external_auth");
                log.setResourceId(code);
                log.setResult("success");
                audits.save(log);
            }
        });
    }

    private Provider currentSource(String code, boolean lock) {
        checkCode(code);
        Provider provider = store.provider(code, lock);
        if ("LOCAL".equals(store.policy().mode()) || provider == null || !provider.enabled()) {
            throw new Rejected(UNAVAILABLE);
        }
        return provider;
    }

    private void requireOidc(Config config, String code) {
        if (!OidcExternalAuthProvider.PROTOCOL.equals(config.protocol())) {
            throw new Rejected("此认证源未启用 OIDC");
        }
        oidc.validateCallback(config, code);
    }

    private static void requireRandomValue(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) {
            throw new Rejected("OIDC 登录状态无效");
        }
    }

    private String secureRandom() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String browserChallenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @Transactional
    public void logout(String token) {
        var session = store.resolveSession(token);
        if (session.isPresent() && store.revokeSession(token)) {
            audit(users.getUserView(session.get().userId()), "auth-session-revoke", session.get().userId());
        }
    }

    private Provider requireProvider(String code, boolean lock) {
        checkCode(code);
        Provider provider = store.provider(code, lock);
        if (provider == null) {
            throw new IllegalArgumentException(UNAVAILABLE);
        }
        return provider;
    }

    private Provider requireDraft(String code, long revision) {
        store.lockPolicy();
        return draft(code, revision, true);
    }

    private Provider draft(String code, long revision, boolean lock) {
        Provider provider = requireProvider(code, lock);
        if (provider.revision() != revision) {
            throw new IllegalArgumentException("草稿已更新，请刷新后重试");
        }
        return provider;
    }

    private Version active(Provider provider) {
        return store.version(provider.code(), provider.activeRevision());
    }

    private Identity requireBinding(String userId, String id) {
        Identity binding = store.identityById(id);
        if (binding == null || !binding.localUserId().equals(userId)) {
            throw new IllegalArgumentException("身份绑定不存在");
        }
        return binding;
    }

    private ExternalAuthProvider adapter(Config config) {
        return adapters.stream().filter(adapter -> adapter.protocol().equals(config.protocol()))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("该认证协议尚未启用"));
    }

    public static void checkCode(String code) {
        if (code == null || !code.matches("[a-z][a-z0-9-]{0,62}")) {
            throw new IllegalArgumentException("认证源编码无效");
        }
    }

    private void audit(UserView actor, String action, String resource) {
        SysAuditLog log = new SysAuditLog();
        log.setTenantId(actor.tenantId());
        log.setActorId(actor.id());
        log.setActorName(actor.username());
        log.setModuleName("auth");
        log.setActionName(action);
        log.setResourceType("external_auth");
        log.setResourceId(resource);
        log.setResult(action.endsWith("failure") ? "failure" : "success");
        audits.save(log);
    }

    public record Source(String code, String name, String protocol, String portalOrigin, ExternalAuthProvider.Embed embed) {}
    public record OidcStart(String authorizationUrl, String state) {
        @Override
        public String toString() {
            return "OidcStart";
        }
    }
    public record OidcCallback(String providerCode, String state, String proof, String code, String issuer, boolean denied) {
        @Override
        public String toString() {
            return "OidcCallback[denied=" + denied + "]";
        }
    }
    private record LoginOutcome(AuthResult session, Rejected failure) {}
    public record LoginOptions(boolean localAllowed, String defaultProvider, String landingPath, List<Source> providers) {}
    public record Management(Policy policy, List<Provider> providers, List<String> protocols) {}
    public record TestResult(boolean passed, String externalUserId, String displayName, String email, String message) {}
}
