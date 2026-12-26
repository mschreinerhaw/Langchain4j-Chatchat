package com.chatchat.api.enterprise.controller;

import com.chatchat.api.enterprise.LoginAuditService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.enterprise.auth.AuthDependencyUnavailable;
import com.chatchat.enterprise.auth.ExternalAuthProvider.Config;
import com.chatchat.enterprise.auth.ExternalAuthStore.Policy;
import com.chatchat.enterprise.auth.ExternalAuthStore;
import com.chatchat.enterprise.auth.ExternalLoginService;
import com.chatchat.enterprise.auth.ExternalLoginService.OidcCallback;
import com.chatchat.enterprise.service.EnterpriseAdminService.AuthResult;
import com.chatchat.enterprise.auth.Rejected;
import com.chatchat.enterprise.entity.identity.SysTenant;
import com.chatchat.enterprise.repository.identity.SysTenantRepository;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.EnterpriseAdminService.UserView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Supplier;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/enterprise")
public class ExternalAuthController {
    private static final String LOCAL_DESKTOP_PROVIDER = "@local";
    private final ExternalLoginService login;
    private final EnterpriseAdminService users;
    private final LoginAuditService loginAudits;
    private final SysTenantRepository tenants;

    @Value("${chatchat.auth.emergency.allowed-addresses:}")
    private String emergencyAddresses;
    @Value("${chatchat.auth.desktop.enabled:false}")
    private boolean desktopEnabled;
    private final DesktopLoginChallenge desktopChallenges = new DesktopLoginChallenge();

    @GetMapping("/auth/options")
    public ApiResponse<?> options(HttpServletResponse response) {
        noStore(response);
        return ApiResponse.success(login.loginOptions());
    }

    @GetMapping("/auth/desktop/options")
    public ApiResponse<?> desktopOptions(HttpServletResponse response) {
        noStore(response);
        var sources = new java.util.ArrayList<Map<String, String>>();
        if (desktopEnabled) {
            var options = login.loginOptions();
            if (options.localAllowed()) {
                sources.add(Map.of("code", LOCAL_DESKTOP_PROVIDER, "name", "平台账号", "credentialType", "password"));
            }
            options.providers().stream().filter(provider -> !"OIDC".equals(provider.protocol()))
                .map(provider -> Map.of("code", provider.code(), "name", provider.name(), "credentialType", "accessKey"))
                .forEach(sources::add);
        }
        return ApiResponse.success(Map.of("enabled", desktopEnabled, "providers", sources));
    }

    @PostMapping("/auth/desktop/challenge")
    public ApiResponse<?> desktopChallenge(@RequestBody DesktopIdentity input, HttpServletResponse response) {
        noStore(response);
        requireDesktop(input.providerCode(), input.username());
        return ApiResponse.success(desktopChallenges.create(input.providerCode(), input.username()));
    }

    @PostMapping("/auth/desktop/login")
    public ApiResponse<?> desktopLogin(@RequestBody DesktopCredentials input, HttpServletRequest request,
                                       HttpServletResponse response) {
        noStore(response);
        requireDesktop(input.providerCode(), input.username());
        if (LOCAL_DESKTOP_PROVIDER.equals(input.providerCode())) {
            return desktopPasswordLogin(input, request);
        }
        return auditedExternal(input.providerCode(), request, () -> {
            if (!desktopChallenges.accept(input.challengeId(), input.providerCode(), input.username(), input.captcha()))
                throw new Rejected("验证码无效或已过期，请刷新");
            if (input.accessKey() == null || input.accessKey().isBlank() || input.accessKey().length() > 16384)
                throw new Rejected("AccessKey 无效");
            return login.loginDesktop(input.providerCode(), input.accessKey(), input.username());
        });
    }

    private void requireDesktop(String providerCode, String username) {
        if (!desktopEnabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var options = login.loginOptions();
        boolean allowed = LOCAL_DESKTOP_PROVIDER.equals(providerCode) ? options.localAllowed()
            : options.providers().stream().anyMatch(provider ->
                provider.code().equals(providerCode) && !"OIDC".equals(provider.protocol()));
        if (!allowed || username == null || username.isBlank() || username.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择已授权认证源并输入用户名");
        }
    }

    private ApiResponse<?> desktopPasswordLogin(DesktopCredentials input, HttpServletRequest request) {
        String username = input.username();
        if (!desktopChallenges.accept(input.challengeId(), LOCAL_DESKTOP_PROVIDER, username, input.captcha())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "验证码无效或已过期，请刷新");
        }
        try {
            if (users.isInternalLoginAccount(username) || input.accessKey() == null
                || input.accessKey().isBlank() || input.accessKey().length() > 16384) {
                throw new IllegalArgumentException("Invalid desktop credentials");
            }
            var session = users.login(username, input.accessKey());
            loginAudits.recordSuccess("desktop-password-login", username, session, request);
            return ApiResponse.success(session);
        } catch (IllegalArgumentException denied) {
            loginAudits.recordFailure("desktop-password-login", username, "用户名或密码无效", request);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码无效");
        }
    }

    public record DesktopIdentity(String providerCode, String username) {}
    public record DesktopCredentials(String providerCode, String username, java.util.UUID challengeId,
                                     String captcha, String accessKey) {
        @Override public String toString() { return "DesktopCredentials[redacted]"; }
    }

    @PostMapping(path = "/auth/external", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> external(@RequestBody Credential input, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        boolean iframe = "iframe".equals(input.mode());
        if (iframe) request.setAttribute(LoginAuditService.EXTERNAL_MODE_ATTRIBUTE, "iframe");
        return auditedExternal(input.providerCode(), request, () -> {
            long started = System.nanoTime();
            try {
                var session = login.login(input.providerCode(), input.credential(), input.mode(), input.portalOrigin());
                if (iframe) request.setAttribute(LoginAuditService.VALIDATED_PORTAL_ATTRIBUTE, input.portalOrigin());
                return session;
            } finally {
                if (iframe) request.setAttribute(LoginAuditService.EXCHANGE_MILLIS_ATTRIBUTE,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }
        });
    }

    @PostMapping(path = "/auth/oidc/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> oidcStart(@RequestBody OidcStart input, HttpServletResponse response) {
        noStore(response);
        return ApiResponse.success(oidc(() -> login.startOidc(input.providerCode(), input.challenge(), null, null)));
    }

    @PostMapping(path = "/auth/oidc/finish", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> oidcFinish(@RequestBody OidcCallback input, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        return auditedExternal(input.providerCode(), request, () -> login.finishOidc(input));
    }

    @GetMapping("/auth/oidc/callback/{provider}")
    public void oidcCallback(@PathVariable("provider") String provider, HttpServletRequest request,
                             HttpServletResponse response) {
        ExternalLoginService.checkCode(provider);
        noStore(response);
        response.setHeader("Referrer-Policy", "no-referrer");
        StringJoiner callback = new StringJoiner("&");
        callback.add("providerCode=" + provider);
        appendCallback(callback, request, "state", 43);
        appendCallback(callback, request, "code", 2048);
        appendCallback(callback, request, "iss", 2048);
        if (request.getParameter("error") != null) callback.add("denied=true");
        response.setStatus(HttpStatus.SEE_OTHER.value());
        response.setHeader("Location", request.getContextPath() + "/index.html#oidc?" + callback);
    }

    @PostMapping(path = "/auth/oidc/logout/{provider}", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public void oidcLogout(@PathVariable("provider") String provider, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        try {
            ExternalLoginService.checkCode(provider);
            String[] tokens = request.getParameterValues("logout_token");
            if (request.getQueryString() != null || tokens == null || tokens.length != 1 || tokens[0].length() > 8192) {
                throw new Rejected("OIDC 退出请求无效");
            }
            login.logoutFromOidc(provider, tokens[0]);
            response.setStatus(HttpStatus.OK.value());
        } catch (AuthDependencyUnavailable unavailable) {
            loginAudits.recordFailure("external-unavailable", provider, unavailable.getMessage(), request);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
        } catch (Rejected | IllegalArgumentException denied) {
            loginAudits.recordFailure("oidc-logout", provider, "OIDC 退出凭证校验未通过", request);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OIDC 退出凭证校验未通过");
        }
    }

    private static void appendCallback(StringJoiner callback, HttpServletRequest request, String field, int maxSize) {
        String[] values = request.getParameterValues(field);
        if (values == null) return;
        if (values.length != 1 || values[0].length() > maxSize || values[0].codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("OIDC 回调参数无效");
        }
        callback.add(field + "=" + URLEncoder.encode(values[0], StandardCharsets.UTF_8));
    }

    private ApiResponse<?> auditedExternal(String code, HttpServletRequest request, Supplier<AuthResult> authenticate) {
        String source = null;
        try {
            ExternalLoginService.checkCode(code);
            source = code;
            var session = authenticate.get();
            loginAudits.recordSuccess("external-login", source, session, request);
            return ApiResponse.success(session);
        } catch (AuthDependencyUnavailable unavailable) {
            loginAudits.recordFailure("external-unavailable", source, unavailable.getMessage(), request);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
        } catch (Rejected rejected) {
            loginAudits.recordFailure("external-login", source, rejected.getMessage(), request);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, rejected.getMessage());
        } catch (IllegalArgumentException invalid) {
            loginAudits.recordFailure("external-login", source, "第三方登录请求无效", request);
            throw invalid;
        } catch (RuntimeException unavailable) {
            loginAudits.recordFailure("external-unavailable", source, "第三方认证服务不可用", request);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "第三方认证服务不可用");
        }
    }

    private static <T> T oidc(Supplier<T> flow) {
        try {
            return flow.get();
        } catch (Rejected rejected) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, rejected.getMessage());
        }
    }

    @PostMapping(path = "/auth/emergency", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> emergency(@RequestBody EnterpriseAdminController.LoginRequest input,
                                    HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        try {
            boolean permittedAddress = Arrays.stream(emergencyAddresses.split(",")).map(String::trim)
                .anyMatch(address -> !address.isEmpty() && address.equals(request.getRemoteAddr()));
            if (!permittedAddress || request.getHeader("Origin") != null
                || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null) {
                throw new IllegalArgumentException("应急登录未获准");
            }
            var session = users.loginEmergency(input.username(), input.password());
            loginAudits.recordSuccess("emergency-login", "admin", session, request);
            return ApiResponse.success(session);
        } catch (IllegalArgumentException denied) {
            loginAudits.recordFailure("emergency-login", null, "应急登录未获准", request);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "应急登录未获准");
        }
    }

    @PostMapping("/auth/external/logout")
    public ApiResponse<?> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        if (authorization != null && authorization.startsWith("Bearer " + ExternalAuthStore.SESSION_PREFIX)) {
            login.logout(authorization.substring(7));
        }
        return ApiResponse.success(null);
    }

    @PostMapping("/auth/desktop/logout")
    public ApiResponse<?> desktopLogout(@RequestHeader("Authorization") String authorization) {
        if (authorization.startsWith("Bearer ")) {
            String token = authorization.substring(7);
            if (token.startsWith(ExternalAuthStore.SESSION_PREFIX)) login.logout(token);
            else users.revokePasswordSession(token);
        }
        return ApiResponse.success(null);
    }

    @GetMapping("/auth-management/settings")
    public ApiResponse<?> settings(HttpServletRequest request) {
        return ApiResponse.success(login.management(tenantScope(manager(request))));
    }

    @GetMapping("/auth-management/tenants")
    public ApiResponse<?> tenantOptions(HttpServletRequest request) {
        UserView actor = manager(request);
        String scope = tenantScope(actor);
        List<SysTenant> candidates = scope == null ? tenants.findAllByOrderByTenantNameAsc()
            : tenants.findById(scope).stream().toList();
        Instant now = Instant.now();
        return ApiResponse.success(candidates.stream()
            .filter(tenant -> tenant.activeAt(now))
            .map(tenant -> new TenantOption(tenant.getId(), tenant.getTenantName(), tenant.getId().equals(actor.tenantId())))
            .toList());
    }

    @GetMapping("/auth-management/health")
    public ApiResponse<?> health(HttpServletRequest request) {
        platformManager(request);
        return ApiResponse.success(login.health());
    }

    @GetMapping("/auth-management/audit")
    public ApiResponse<?> audit(HttpServletRequest request) {
        platformManager(request);
        return ApiResponse.success(login.auditEvents());
    }

    @PutMapping("/auth-management/policy")
    public ApiResponse<?> policy(@RequestBody Policy policy, HttpServletRequest request) {
        login.savePolicy(policy, platformManager(request));
        return ApiResponse.success(null);
    }

    @PutMapping("/auth-management/providers/{code}/draft")
    public ApiResponse<?> draft(@PathVariable("code") String code, @RequestBody Draft input, HttpServletRequest request) {
        UserView actor = manager(request);
        requireTenant(actor, input.tenantId());
        if (input.tenantId() == null || !users.isActiveTenant(input.tenantId())) {
            throw new IllegalArgumentException("认证源租户不可用");
        }
        login.saveDraft(code, input.tenantId(), input.expectedRevision(), input.config(), actor);
        return ApiResponse.success(null);
    }

    @DeleteMapping("/auth-management/providers/{code}")
    public ApiResponse<?> deleteProvider(@PathVariable("code") String code, @RequestParam("revision") long revision,
            @RequestParam("tenantId") String tenantId, @RequestParam("enabled") boolean enabled, HttpServletRequest request) {
        UserView actor = providerManager(request, code);
        requireTenant(actor, tenantId);
        login.deleteProvider(code, tenantId, revision, enabled, actor);
        return ApiResponse.success(null);
    }

    @PostMapping("/auth-management/providers/{code}/connection")
    public ApiResponse<?> connection(@PathVariable("code") String code, @RequestBody Revision input,
                                     HttpServletRequest request) {
        providerManager(request, code);
        return ApiResponse.success(login.testConnection(code, input.revision()));
    }

    @PostMapping("/auth-management/providers/{code}/test")
    public ApiResponse<?> test(@PathVariable("code") String code, @RequestBody Test input, HttpServletRequest request) {
        return ApiResponse.success(login.testDraft(code, input.revision(), input.credential(), providerManager(request, code)));
    }

    @PostMapping("/auth-management/providers/{code}/connectivity")
    public ApiResponse<?> connectivity(@PathVariable("code") String code, @RequestBody Revision input, HttpServletRequest request) {
        return connection(code, input, request);
    }

    @PostMapping("/auth-management/providers/{code}/oidc/start")
    public ApiResponse<?> oidcTestStart(@PathVariable("code") String code, @RequestBody OidcDraftStart input,
                                        HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        UserView actor = providerManager(request, code);
        return ApiResponse.success(oidc(() -> login.startOidc(code, input.challenge(), input.revision(), actor)));
    }

    @PostMapping("/auth-management/oidc/finish")
    public ApiResponse<?> oidcTestFinish(@RequestBody OidcCallback input, HttpServletRequest request,
                                         HttpServletResponse response) {
        noStore(response);
        UserView actor = providerManager(request, input.providerCode());
        return ApiResponse.success(oidc(() -> login.finishOidcTest(input, actor)));
    }

    @PostMapping("/auth-management/providers/{code}/publish")
    public ApiResponse<?> publish(@PathVariable("code") String code, @RequestBody Test input, HttpServletRequest request) {
        login.publish(code, input.revision(), providerManager(request, code));
        return ApiResponse.success(null);
    }

    @GetMapping("/auth-management/providers/{code}/history")
    public ApiResponse<?> history(@PathVariable("code") String code, HttpServletRequest request) {
        providerManager(request, code);
        return ApiResponse.success(login.history(code));
    }

    @PutMapping("/auth-management/providers/{code}/active")
    public ApiResponse<?> activate(@PathVariable("code") String code, @RequestBody Active input, HttpServletRequest request) {
        login.activate(code, input.revision(), input.enabled(), providerManager(request, code));
        return ApiResponse.success(null);
    }

    @GetMapping("/auth-management/users")
    public ApiResponse<?> accounts(@RequestParam("tenantId") String tenantId,
                                  @RequestParam(value = "query", defaultValue = "") String query,
                                  @RequestParam(value = "page", defaultValue = "0") int page,
                                  HttpServletRequest request) {
        requireTenant(manager(request), tenantId);
        return ApiResponse.success(users.searchBindableAccounts(tenantId, query, page));
    }

    @GetMapping("/auth-management/users/{userId}/bindings")
    public ApiResponse<?> bindings(@PathVariable("userId") String userId, HttpServletRequest request) {
        bindingManager(request, userId);
        return ApiResponse.success(login.bindings(userId));
    }

    @PutMapping("/auth-management/users/{userId}/bindings")
    public ApiResponse<?> bind(@PathVariable("userId") String userId, @RequestBody Binding input, HttpServletRequest request) {
        return ApiResponse.success(login.bind(userId, input.id(), input.code(), input.externalId(), input.enabled(), bindingManager(request, userId)));
    }

    @DeleteMapping("/auth-management/users/{userId}/bindings/{id}")
    public ApiResponse<?> unbind(@PathVariable("userId") String userId, @PathVariable("id") String id, HttpServletRequest request) {
        login.unbind(userId, id, bindingManager(request, userId));
        return ApiResponse.success(null);
    }

    private static UserView manager(HttpServletRequest request) {
        if (request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW) instanceof UserView user
            && user.tenantId() != null && user.permissionCodes().contains(ExternalLoginService.MANAGE_PERMISSION)) {
            return user;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少认证管理权限");
    }

    private UserView platformManager(HttpServletRequest request) {
        UserView actor = manager(request);
        if (tenantScope(actor) != null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅平台超级管理员可管理全局认证");
        }
        return actor;
    }

    private String tenantScope(UserView actor) {
        return users.isPlatformSuperAdmin(actor) ? null : actor.tenantId();
    }

    private void requireTenant(UserView actor, String tenantId) {
        String scope = tenantScope(actor);
        if (scope != null && !scope.equals(tenantId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权管理该本地租户的认证");
        }
    }

    private UserView providerManager(HttpServletRequest request, String code) {
        UserView actor = manager(request);
        String scope = tenantScope(actor);
        if (scope != null && !login.isProviderInTenant(code, scope)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权管理该认证源");
        }
        return actor;
    }

    private UserView bindingManager(HttpServletRequest request, String userId) {
        UserView actor = manager(request);
        String scope = tenantScope(actor);
        if (scope != null && !users.isUserInTenant(userId, scope)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权管理该本地账号的绑定");
        }
        return actor;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    public record TenantOption(String id, String tenantName, boolean current) {}
    public record Credential(String providerCode, String credential, String mode, String portalOrigin) {
        @Override
        public String toString() {
            return "Credential";
        }
    }
    public record Draft(String tenantId, Long expectedRevision, Config config) {}
    public record Test(long revision, String credential) {
        @Override
        public String toString() {
            return "Test[revision=" + revision + "]";
        }
    }
    public record Revision(long revision) {}
    public record OidcStart(String providerCode, String challenge) {}
    public record OidcDraftStart(long revision, String challenge) {}
    public record Active(Long revision, boolean enabled) {}
    public record Binding(String id, String code, String externalId, boolean enabled) {}
}
