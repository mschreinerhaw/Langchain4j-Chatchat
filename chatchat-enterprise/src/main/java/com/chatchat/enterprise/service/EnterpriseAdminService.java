package com.chatchat.enterprise.service;

import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.PasswordHashCodec;
import com.chatchat.common.mcp.runtime.McpRuntimeKernel;
import com.chatchat.common.mcp.service.McpToolDescriptor;
import com.chatchat.common.mcp.service.McpToolQuery;
import com.chatchat.common.retrieval.ResourceAuthorizationPort;
import com.chatchat.enterprise.entity.datasource.DataSourceConfig;
import com.chatchat.enterprise.entity.security.EmbedLoginToken;
import com.chatchat.enterprise.entity.federation.ExternalOrg;
import com.chatchat.enterprise.entity.federation.ExternalUser;
import com.chatchat.enterprise.entity.mcp.McpToolAsset;
import com.chatchat.enterprise.entity.mcp.McpToolPermission;
import com.chatchat.enterprise.entity.security.RoleAgentBinding;
import com.chatchat.enterprise.entity.security.ResourceGrant;
import com.chatchat.enterprise.entity.audit.SysAuditLog;
import com.chatchat.enterprise.entity.identity.SysOrg;
import com.chatchat.enterprise.entity.identity.SysMenu;
import com.chatchat.enterprise.entity.identity.SysMenuPermission;
import com.chatchat.enterprise.entity.identity.SysPermission;
import com.chatchat.enterprise.entity.identity.SysRole;
import com.chatchat.enterprise.entity.identity.SysRoleOrgScope;
import com.chatchat.enterprise.entity.identity.SysRolePermission;
import com.chatchat.enterprise.entity.identity.SysTenant;
import com.chatchat.enterprise.entity.identity.SysUser;
import com.chatchat.enterprise.entity.identity.SysUserRole;
import com.chatchat.enterprise.repository.datasource.DataSourceConfigRepository;
import com.chatchat.enterprise.repository.security.EmbedLoginTokenRepository;
import com.chatchat.enterprise.repository.federation.ExternalOrgRepository;
import com.chatchat.enterprise.repository.federation.ExternalUserRepository;
import com.chatchat.enterprise.repository.mcp.McpToolAssetRepository;
import com.chatchat.enterprise.repository.mcp.McpToolPermissionRepository;
import com.chatchat.enterprise.repository.security.RoleAgentBindingRepository;
import com.chatchat.enterprise.repository.security.ResourceGrantRepository;
import com.chatchat.enterprise.repository.audit.SysAuditLogRepository;
import com.chatchat.enterprise.repository.identity.SysOrgRepository;
import com.chatchat.enterprise.repository.identity.SysMenuRepository;
import com.chatchat.enterprise.repository.identity.SysMenuPermissionRepository;
import com.chatchat.enterprise.repository.identity.SysPermissionRepository;
import com.chatchat.enterprise.repository.identity.SysRoleOrgScopeRepository;
import com.chatchat.enterprise.repository.identity.SysRolePermissionRepository;
import com.chatchat.enterprise.repository.identity.SysRoleRepository;
import com.chatchat.enterprise.repository.identity.SysTenantRepository;
import com.chatchat.enterprise.repository.identity.SysUserRepository;
import com.chatchat.enterprise.repository.identity.SysUserRoleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.chatchat.enterprise.auth.ExternalAuthStore;
import com.chatchat.enterprise.auth.ExternalAuthProvider.OidcSession;
import com.chatchat.enterprise.auth.ExternalLoginService;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.chatchat.common.constants.TenantConstants.FIRST_BUSINESS_TENANT_NO;
import static com.chatchat.common.constants.TenantConstants.PLATFORM_TENANT_NO;

@Service
@RequiredArgsConstructor
public class EnterpriseAdminService implements ApplicationRunner {

    private static final String DEFAULT_TENANT_CODE = "default";

    @Value("${chatchat.enterprise.bootstrap.admin-password:}")
    private String bootstrapAdminPassword;

    @Value("${chatchat.enterprise.migration.legacy-tenant-code:}")
    private String legacyTenantCode;

    private final SysTenantRepository tenantRepository;
    private final SysOrgRepository orgRepository;
    private final SysRoleRepository roleRepository;
    private final SysUserRepository userRepository;
    private final SysUserRoleRepository userRoleRepository;
    private final SysMenuRepository menuRepository;
    private final SysMenuPermissionRepository menuPermissionRepository;
    private final SysPermissionRepository permissionRepository;
    private final SysRolePermissionRepository rolePermissionRepository;
    private final SysRoleOrgScopeRepository roleOrgScopeRepository;
    private final RoleAgentBindingRepository roleAgentBindingRepository;
    private final ResourceGrantRepository resourceGrantRepository;
    private final ExternalOrgRepository externalOrgRepository;
    private final ExternalUserRepository externalUserRepository;
    private final McpToolAssetRepository toolAssetRepository;
    private final McpToolPermissionRepository toolPermissionRepository;
    private final DataSourceConfigRepository dataSourceRepository;
    private final SysAuditLogRepository auditLogRepository;
    private final McpRuntimeKernel runtimeKernel;
    private final EmbedLoginTokenRepository embedLoginTokenRepository;
    private final InternalCredentialProperties internalCredentialProperties;
    private final ExternalAuthStore externalAuthStore;
    private final Map<String, String> activeTokens = new ConcurrentHashMap<>();
    private final Map<String, UserView> activeTokenUsers = new ConcurrentHashMap<>();
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Runs the configured startup logic.
     *
     * @param args the args value
     */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        initializeDemoData();
        migrateLegacyPlaintextPasswords();
    }

    /**
     * Performs the summary operation.
     *
     * @return the operation result
     */
    @Transactional(readOnly = true)
    public Map<String, Object> summary() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tenantCount", tenantRepository.count());
        data.put("orgCount", orgRepository.count());
        data.put("userCount", userRepository.count());
        data.put("roleCount", roleRepository.count());
        data.put("permissionCount", permissionRepository.count());
        data.put("rolePermissionCount", rolePermissionRepository.count());
        data.put("menuCount", menuRepository.count());
        data.put("menuPermissionCount", menuPermissionRepository.count());
        data.put("mcpToolCount", toolAssetRepository.count());
        data.put("toolPermissionCount", toolPermissionRepository.count());
        data.put("dataSourceCount", dataSourceRepository.count());
        data.put("auditLogCount", auditLogRepository.count());
        return data;
    }

    /**
     * Performs the login operation.
     *
     * @param username the username value
     * @param password the password value
     * @return the operation result
     */
    @Transactional
    public AuthResult login(String username, String password) {
        return loginWithPassword(username, password, false);
    }

    @Transactional
    public AuthResult loginEmergency(String username, String password) {
        return loginWithPassword(username, password, true);
    }

    private AuthResult loginWithPassword(String username, String password, boolean emergency) {
        SysUser user = userRepository.findByUsername(requireText(username, "username"))
            .orElseThrow(() -> new IllegalArgumentException("user not found"));
        if (!identityActive(user, Instant.now())) {
            throw new IllegalArgumentException("用户或租户授权未生效、已过期或已停用");
        }
        if (emergency && (!"admin".equals(user.getUsername())
            || !hasPermission(user.getId(), ExternalLoginService.MANAGE_PERMISSION))) {
            throw new IllegalArgumentException("应急登录凭证无效");
        }
        if (!matchesAndUpgradePassword(user, password)) {
            throw new IllegalArgumentException("invalid username or password");
        }
        return startSession(user, null, null, null);
    }

    public boolean isInternalLoginAccount(String username) {
        return internalCredentialProperties.isEnabled() && !internalCredentialProperties.resolvedSecret().isBlank()
            && Objects.equals(internalCredentialProperties.resolvedUsername(), username);
    }

    public boolean isPlatformSuperAdmin(UserView user) {
        if (!Objects.equals(user.tenantNo(), PLATFORM_TENANT_NO)) {
            return false;
        }
        Instant now = Instant.now();
        return roleRepository.findByTenantIdAndRoleCode(user.tenantId(), "SUPER_ADMIN")
            .filter(role -> user.roleIds().contains(role.getId()) && role.activeAt(now))
            .isPresent();
    }

    public boolean isActiveTenant(String tenantId) {
        Instant now = Instant.now();
        return tenantRepository.findById(tenantId).filter(tenant -> tenant.activeAt(now)).isPresent();
    }

    @Transactional(readOnly = true)
    public BindableAccounts searchBindableAccounts(String tenantId, String query, int page) {
        if (tenantId == null || tenantId.isBlank() || tenantId.length() > 64 || page < 0 || page > 10_000
            || query != null && query.length() > 128) {
            throw new IllegalArgumentException("本地账号查询参数无效");
        }
        String lookup = query == null ? "" : query.strip().toLowerCase(java.util.Locale.ROOT);
        String internal = Objects.toString(internalCredentialProperties.resolvedUsername(), "").toLowerCase(java.util.Locale.ROOT);
        var accounts = userRepository.searchBindableAccounts(tenantId, lookup, internal,
            org.springframework.data.domain.PageRequest.of(page, 20));
        return new BindableAccounts(accounts.stream().map(user -> new BindableAccount(user.getId(), user.getTenantId(),
            user.getUsername(), user.getDisplayName())).toList(), accounts.hasNext());
    }

    public record BindableAccount(String id, String tenantId, String username, String displayName) {}
    public record BindableAccounts(List<BindableAccount> items, boolean hasNext) {}

    @Transactional
    public AuthResult startExternalSession(ExternalAuthStore.Identity identity, String tenantId,
                                           String displayName, String email, OidcSession oidc, Instant sessionDeadline) {
        SysUser user = userRepository.findById(identity.localUserId())
            .filter(candidate -> Objects.equals(candidate.getTenantId(), tenantId))
            .filter(candidate -> !isProtectedUser(candidate) && identityActive(candidate, Instant.now()))
            .orElseThrow(() -> new IllegalArgumentException("关联的本地账号不可用"));
        if (displayName != null) user.setDisplayName(displayName);
        if (email != null) user.setEmail(email);
        return startSession(user, identity, oidc, sessionDeadline);
    }

    private AuthResult startSession(SysUser user, ExternalAuthStore.Identity externalIdentity, OidcSession oidc,
                                    Instant sessionDeadline) {
        Instant now = Instant.now();
        user.setLastLoginAt(now);
        userRepository.save(user);
        UserView userView = toUserView(user);
        if (externalIdentity != null) {
            String token = ExternalAuthStore.SESSION_PREFIX + generateSecureToken();
            Instant expiresAt = now.plus(1, ChronoUnit.HOURS);
            if (sessionDeadline != null && sessionDeadline.isBefore(expiresAt)) {
                expiresAt = sessionDeadline;
            }
            if (!expiresAt.isAfter(now)) {
                throw new IllegalArgumentException("外部会话已过期，请重新认证");
            }
            externalAuthStore.startSession(externalIdentity, token, expiresAt, oidc);
            return new AuthResult(token, userView, expiresAt, false);
        }
        String tokenSeed = user.getId() + ":" + user.getUsername() + ":" + UUID.randomUUID();
        String token = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(tokenSeed.getBytes(StandardCharsets.UTF_8));
        activeTokens.put(token, user.getId());
        activeTokenUsers.put(token, userView);
        return new AuthResult(token, userView);
    }

    /**
     * Logs in with an admin-owned embed token.
     *
     * @param token the embed token value
     * @return the operation result
     */
    @Transactional
    public AuthResult loginWithEmbedToken(String token) {
        EmbedLoginToken record = resolveUsableEmbedToken(token)
            .orElseThrow(() -> new IllegalArgumentException("embed token is invalid or expired"));
        SysUser user = userRepository.findById(record.getUserId())
            .orElseThrow(() -> new IllegalArgumentException("user not found"));
        if (!identityActive(user, Instant.now())
            || !hasPermission(user.getId(), "system:admin:operate")) {
            throw new IllegalArgumentException("embed token user is not available");
        }
        Instant now = Instant.now();
        user.setLastLoginAt(now);
        userRepository.save(user);
        record.setLastUsedAt(now);
        record.setUsedCount(record.getUsedCount() + 1L);
        embedLoginTokenRepository.save(record);
        UserView userView = toUserView(user);
        activeTokenUsers.put(record.getToken(), userView);
        return new AuthResult(record.getToken(), userView, record.getExpiresAt(), true);
    }

    /**
     * Lists the embed login tokens for the admin user.
     *
     * @param operatorUsername the current operator username
     * @return the embed token views
     */
    @Transactional(readOnly = true)
    public List<EmbedLoginTokenView> listEmbedLoginTokens(String operatorUsername) {
        SysUser admin = requireAdminOperator(operatorUsername);
        return embedLoginTokenRepository.findByUserIdOrderByCreatedAtDesc(admin.getId()).stream()
            .map(this::toEmbedLoginTokenView)
            .toList();
    }

    /**
     * Creates an embed login token for the admin user.
     *
     * @param operatorUsername the current operator username
     * @param request the create request
     * @return the created token view
     */
    @Transactional
    public EmbedLoginTokenView createEmbedLoginToken(String operatorUsername, EmbedLoginTokenRequest request) {
        SysUser admin = requireAdminOperator(operatorUsername);
        long expiresInSeconds = request == null || request.expiresInSeconds() == null
            ? ChronoUnit.DAYS.getDuration().getSeconds()
            : request.expiresInSeconds();
        Instant expiresAt = expiresInSeconds <= 0 ? null : Instant.now().plusSeconds(expiresInSeconds);
        String token = generateSecureToken();
        EmbedLoginToken record = new EmbedLoginToken();
        record.setToken(token);
        record.setTokenPreview(tokenPreview(token));
        record.setTenantId(admin.getTenantId());
        record.setUserId(admin.getId());
        record.setUsername(admin.getUsername());
        record.setDisplayName(admin.getDisplayName());
        record.setExpiresAt(expiresAt);
        record.setStatus("active");
        record.setCreatedBy(admin.getId());
        record.setCreatedByName(admin.getDisplayName());
        EmbedLoginToken saved = embedLoginTokenRepository.save(record);
        audit(admin.getTenantId(), admin.getId(), admin.getDisplayName(), "auth", "embed-token-create",
            "embed_login_token", saved.getId(), expiresAt == null ? "permanent" : expiresAt.toString());
        return toEmbedLoginTokenView(saved);
    }

    /**
     * Expires an embed login token.
     *
     * @param operatorUsername the current operator username
     * @param tokenId the token id
     * @return the expired token view
     */
    @Transactional
    public EmbedLoginTokenView expireEmbedLoginToken(String operatorUsername, String tokenId) {
        SysUser admin = requireAdminOperator(operatorUsername);
        EmbedLoginToken record = embedLoginTokenRepository.findById(requireText(tokenId, "tokenId"))
            .orElseThrow(() -> new IllegalArgumentException("embed token not found"));
        if (!admin.getId().equals(record.getUserId())) {
            throw new IllegalArgumentException("embed token is not owned by admin");
        }
        record.setStatus("expired");
        record.setExpiresAt(Instant.now());
        record.setRevokedAt(Instant.now());
        activeTokenUsers.remove(record.getToken());
        EmbedLoginToken saved = embedLoginTokenRepository.save(record);
        audit(admin.getTenantId(), admin.getId(), admin.getDisplayName(), "auth", "embed-token-expire",
            "embed_login_token", saved.getId(), "expired by admin");
        return toEmbedLoginTokenView(saved);
    }

    /**
     * Returns whether is token valid.
     *
     * @param token the token value
     * @return whether the condition is satisfied
     */
    @Transactional(readOnly = true)
    public boolean isTokenValid(String token) {
        return resolveUserByToken(token).isPresent();
    }

    /**
     * Resolves the user by bearer token.
     *
     * @param token the token value
     * @return the matching user
     */
    @Transactional(readOnly = true)
    public Optional<SysUser> resolveUserByToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        if (token.startsWith(ExternalAuthStore.SESSION_PREFIX)) {
            return externalAuthStore.resolveSession(token).flatMap(session -> userRepository.findById(session.userId())
                .filter(user -> Objects.equals(user.getTenantId(), session.tenantId()) && identityActive(user, Instant.now())));
        }
        String userId = activeTokens.get(token.trim());
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        var current = userRepository.findById(userId)
            .filter(user -> "enabled".equalsIgnoreCase(user.getStatus()));
        if (current.isEmpty()) {
            activeTokens.remove(token.trim(), userId);
            activeTokenUsers.remove(token.trim());
        }
        Instant now = Instant.now();
        return current.filter(user -> identityActive(user, now));
    }

    /**
     * Resolves the already-authenticated user snapshot without opening a JPA transaction.
     *
     * @param token the bearer token value
     * @return the cached user snapshot
     */
    public Optional<UserView> resolveSessionByToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String normalized = token.trim();
        if (normalized.startsWith(ExternalAuthStore.SESSION_PREFIX)) {
            return resolveUserByToken(normalized).map(this::toUserView);
        }
        String userId = activeTokens.get(normalized);
        if (userId != null) {
            // A token authenticates identity, never a frozen copy of role/permission state.
            return resolveUserByToken(normalized).map(this::toUserView);
        }
        activeTokenUsers.remove(normalized);
        return Optional.empty();
    }

    /**
     * Saves the tenant.
     *
     * @param input the input value
     * @return the saved tenant
     */
    @Transactional
    public SysTenant saveTenant(SysTenant input) {
        SysTenant entity = input.getId() == null ? new SysTenant() :
            tenantRepository.findById(input.getId()).orElseGet(SysTenant::new);
        if (entity.getTenantNo() == null) {
            entity.setTenantNo(nextTenantNo(input.getTenantCode()));
        }
        entity.setTenantCode(requireText(input.getTenantCode(), "tenantCode"));
        entity.setTenantName(requireText(input.getTenantName(), "tenantName"));
        entity.applySchedule(input, Objects.equals(entity.getTenantNo(), PLATFORM_TENANT_NO));
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        if (entity.getId() != null && !entity.activeAt(Instant.now())) {
            externalAuthStore.lockPolicy();
            externalAuthStore.revokeTenantSessions(entity.getId());
        }
        entity.setContactName(trimToNull(input.getContactName()));
        entity.setContactPhone(trimToNull(input.getContactPhone()));
        entity.setDescription(trimToNull(input.getDescription()));
        SysTenant saved = tenantRepository.save(entity);
        audit(saved.getId(), null, "system", "tenant", input.getId() == null ? "create" : "update",
            "sys_tenant", saved.getId(), saved.getTenantName());
        return saved;
    }

    /**
     * Saves the org.
     *
     * @param input the input value
     * @return the saved org
     */
    @Transactional
    public SysOrg saveOrg(SysOrg input) {
        SysOrg entity = input.getId() == null ? new SysOrg() :
            orgRepository.findById(input.getId()).orElseGet(SysOrg::new);
        entity.setTenantId(requireText(input.getTenantId(), "tenantId"));
        entity.setParentId(trimToNull(input.getParentId()));
        entity.setOrgCode(requireText(input.getOrgCode(), "orgCode"));
        entity.setOrgName(requireText(input.getOrgName(), "orgName"));
        entity.setSortOrder(input.getSortOrder() == null ? 0 : input.getSortOrder());
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        SysOrg saved = orgRepository.save(entity);
        audit(saved.getTenantId(), null, "system", "org", input.getId() == null ? "create" : "update",
            "sys_org", saved.getId(), saved.getOrgName());
        return saved;
    }

    /**
     * Saves the role.
     *
     * @param input the input value
     * @return the saved role
     */
    @Transactional
    public SysRole saveRole(SysRole input) {
        SysRole entity = input.getId() == null ? new SysRole() :
            roleRepository.findById(input.getId()).orElseGet(SysRole::new);
        entity.setTenantId(requireText(input.getTenantId(), "tenantId"));
        String roleCode = requireText(input.getRoleCode(), "roleCode");
        entity.applySchedule(input, "SUPER_ADMIN".equalsIgnoreCase(entity.getRoleCode()) || "SUPER_ADMIN".equalsIgnoreCase(roleCode));
        entity.setRoleCode(roleCode);
        entity.setRoleName(requireText(input.getRoleName(), "roleName"));
        entity.setRoleType(defaultText(input.getRoleType(), "business"));
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        entity.setDescription(trimToNull(input.getDescription()));
        SysRole saved = roleRepository.save(entity);
        audit(saved.getTenantId(), null, "system", "role", input.getId() == null ? "create" : "update",
            "sys_role", saved.getId(), saved.getRoleName());
        return saved;
    }

    /**
     * Saves the permission.
     *
     * @param input the input value
     * @return the saved permission
     */
    @Transactional
    public SysPermission savePermission(SysPermission input) {
        SysPermission entity = input.getId() == null ? new SysPermission() :
            permissionRepository.findById(input.getId()).orElseGet(SysPermission::new);
        entity.setParentId(trimToNull(input.getParentId()));
        entity.setPermissionCode(requireText(input.getPermissionCode(), "permissionCode"));
        entity.setPermissionName(requireText(input.getPermissionName(), "permissionName"));
        entity.setPermissionType(defaultText(input.getPermissionType(), "menu").toLowerCase());
        entity.setResourcePath(trimToNull(input.getResourcePath()));
        entity.setHttpMethod(trimToNull(input.getHttpMethod()));
        entity.setIcon(trimToNull(input.getIcon()));
        entity.setSortOrder(input.getSortOrder() == null ? 0 : input.getSortOrder());
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        SysPermission saved = permissionRepository.save(entity);
        audit(null, null, "system", "permission", input.getId() == null ? "create" : "update",
            "sys_permission", saved.getId(), saved.getPermissionCode());
        return saved;
    }

    /**
     * Saves the user.
     *
     * @param input the input value
     * @param roleIds the role ids value
     * @return the saved user
     */
    @Transactional
    public UserView saveUser(SysUser input, List<String> roleIds) {
        SysUser entity = input.getId() == null ? new SysUser() :
            userRepository.findById(input.getId()).orElseGet(SysUser::new);
        String tenantId = requireText(input.getTenantId(), "tenantId");
        List<SysRole> assignedRoles = validateRolesForTenant(tenantId, roleIds);
        String previousBillingRole = entity.getTokenBillingRoleId();
        String requestedBillingRole = input.getTokenBillingRoleId();
        if (requestedBillingRole != null) {
            String selected = trimToNull(requestedBillingRole);
            if (selected != null) {
                List<SysRole> membership = roleIds != null ? assignedRoles :
                    validateRolesForTenant(tenantId, entity.getId() == null ? List.of() : userRoleRepository.findByUserId(entity.getId()).stream()
                        .filter(link -> tenantId.equals(link.getTenantId())).map(SysUserRole::getRoleId).toList());
                if (membership.stream().noneMatch(role -> selected.equals(role.getId()) && "enabled".equalsIgnoreCase(role.getStatus())))
                    throw new IllegalArgumentException("Token 消费角色必须是该用户当前租户内已分配的启用角色");
            }
            entity.setTokenBillingRoleId(selected);
        } else if (!tenantId.equals(entity.getTenantId()) || roleIds != null
            && assignedRoles.stream().noneMatch(role -> Objects.equals(previousBillingRole, role.getId()))) {
            entity.setTokenBillingRoleId(null);
        }
        String orgId = trimToNull(input.getOrgId());
        if (orgId != null) {
            SysOrg assignedOrg = orgRepository.findById(orgId)
                .orElseThrow(() -> new IllegalArgumentException("organization not found: " + orgId));
            if (!tenantId.equals(assignedOrg.getTenantId())) {
                throw new IllegalArgumentException("organization does not belong to user tenant: " + orgId);
            }
            if (!"enabled".equalsIgnoreCase(defaultText(assignedOrg.getStatus(), "enabled"))
                && !orgId.equals(entity.getOrgId())) {
                throw new IllegalArgumentException("organization is disabled: " + orgId);
            }
        }
        String previousTenant = entity.getTenantId();
        entity.setTenantId(tenantId);
        entity.setOrgId(orgId);
        boolean protectedUser = isProtectedUser(entity) || "admin".equalsIgnoreCase(input.getUsername())
            || Objects.equals(internalCredentialProperties.resolvedUsername(), input.getUsername());
        entity.applySchedule(input, protectedUser);
        entity.setUsername(requireText(input.getUsername(), "username"));
        entity.setDisplayName(requireText(input.getDisplayName(), "displayName"));
        String suppliedPassword = trimToNull(input.getPasswordHash());
        if (entity.getId() == null) {
            entity.setPasswordHash(PasswordHashCodec.encode(requireText(suppliedPassword, "password")));
        } else if (suppliedPassword != null && !suppliedPassword.equals(entity.getPasswordHash())) {
            entity.setPasswordHash(PasswordHashCodec.encode(suppliedPassword));
        }
        entity.setEmail(trimToNull(input.getEmail()));
        entity.setPhone(trimToNull(input.getPhone()));
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        if (entity.getId() != null && (!tenantId.equals(previousTenant) || !entity.activeAt(Instant.now()))) {
            externalAuthStore.lockPolicy();
            externalAuthStore.revokeUserSessions(entity.getId());
        }
        SysUser saved = userRepository.save(entity);
        if (roleIds != null) {
            userRoleRepository.deleteByUserId(saved.getId());
            assignedRoles.forEach(role -> {
                SysUserRole userRole = new SysUserRole();
                userRole.setTenantId(saved.getTenantId());
                userRole.setUserId(saved.getId());
                userRole.setRoleId(role.getId());
                userRoleRepository.save(userRole);
            });
        }
        audit(saved.getTenantId(), null, "system", "user", input.getId() == null ? "create" : "update",
            "sys_user", saved.getId(), saved.getUsername());
        if (!Objects.equals(previousBillingRole, saved.getTokenBillingRoleId()))
            audit(saved.getTenantId(), null, "system", "user", "token-billing-role-update", "sys_user", saved.getId(),
                "from=" + previousBillingRole + ", to=" + saved.getTokenBillingRoleId());
        return toUserView(saved);
    }

    /**
     * Changes the platform admin password.
     *
     * @param operatorUsername the current operator username
     * @param currentPassword the current password value
     * @param newPassword the new password value
     * @param confirmPassword the confirmation password value
     * @return the updated admin user view
     */
    @Transactional
    public UserView changeAdminPassword(String operatorUsername,
                                        String currentPassword,
                                        String newPassword,
                                        String confirmPassword) {
        SysUser admin = requireAdminOperator(operatorUsername);
        if (!matchesAndUpgradePassword(admin, currentPassword)) {
            throw new IllegalArgumentException("current password is incorrect");
        }
        String nextPassword = requireText(newPassword, "newPassword");
        if (nextPassword.length() < 6) {
            throw new IllegalArgumentException("new password must be at least 6 characters");
        }
        if (!nextPassword.equals(confirmPassword == null ? "" : confirmPassword)) {
            throw new IllegalArgumentException("password confirmation does not match");
        }
        admin.setPasswordHash(PasswordHashCodec.encode(nextPassword));
        SysUser saved = userRepository.save(admin);
        invalidateUserPasswordSessions(saved.getId());
        audit(saved.getTenantId(), saved.getId(), saved.getDisplayName(), "auth", "password-change",
            "sys_user", saved.getId(), "admin password changed");
        return toUserView(saved);
    }

    /**
     * Lists the permissions.
     *
     * @return the permissions list
     */
    @Transactional(readOnly = true)
    public List<SysPermission> listPermissions() {
        return permissionRepository.findAllByOrderBySortOrderAscPermissionNameAsc();
    }

    /**
     * Returns the enabled menu tree authorized by the user's persisted role permissions.
     * Directory ancestors are included automatically and never grant access by themselves.
     */
    @Transactional(readOnly = true)
    public List<MenuNode> listAuthorizedMenus(String userId) {
        SysUser user = userRepository.findById(requireText(userId, "userId"))
            .orElseThrow(() -> new IllegalArgumentException("user not found"));
        List<String> roleIds = userRoleRepository.findByUserId(user.getId()).stream()
            .map(SysUserRole::getRoleId)
            .toList();
        Set<String> permissionIds = effectivePermissionIds(user, roleIds);
        Set<String> menuPermissionIds = permissionIdsWithAncestors(permissionIds);
        Set<String> directlyAuthorizedMenuIds = menuPermissionIds.isEmpty()
            ? Set.of()
            : menuPermissionRepository.findByPermissionIdIn(menuPermissionIds).stream()
                .map(SysMenuPermission::getMenuId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        List<SysMenu> enabledMenus = menuRepository.findAllByOrderBySortOrderAscMenuNameAsc().stream()
            .filter(menu -> "enabled".equalsIgnoreCase(menu.getStatus()))
            .toList();
        Map<String, SysMenu> menusById = enabledMenus.stream()
            .collect(Collectors.toMap(SysMenu::getId, menu -> menu));
        LinkedHashSet<String> visibleMenuIds = new LinkedHashSet<>(directlyAuthorizedMenuIds);
        for (String menuId : directlyAuthorizedMenuIds) {
            SysMenu current = menusById.get(menuId);
            Set<String> visited = new LinkedHashSet<>();
            while (current != null && current.getParentId() != null && visited.add(current.getId())) {
                visibleMenuIds.add(current.getParentId());
                current = menusById.get(current.getParentId());
            }
        }
        Map<String, List<SysMenu>> childrenByParent = enabledMenus.stream()
            .filter(menu -> visibleMenuIds.contains(menu.getId()))
            .collect(Collectors.groupingBy(
                menu -> menu.getParentId() == null ? "" : menu.getParentId(),
                LinkedHashMap::new,
                Collectors.toList()
            ));
        return childrenByParent.getOrDefault("", List.of()).stream()
            .map(menu -> toMenuNode(menu, childrenByParent))
            .toList();
    }

    private Set<String> permissionIdsWithAncestors(Set<String> permissionIds) {
        if (permissionIds.isEmpty()) return Set.of();
        Map<String, SysPermission> permissionsById = permissionRepository.findAll().stream()
            .collect(Collectors.toMap(SysPermission::getId, permission -> permission));
        LinkedHashSet<String> expanded = new LinkedHashSet<>(permissionIds);
        for (String permissionId : permissionIds) {
            SysPermission current = permissionsById.get(permissionId);
            Set<String> visited = new LinkedHashSet<>();
            while (current != null && current.getParentId() != null && visited.add(current.getId())) {
                expanded.add(current.getParentId());
                current = permissionsById.get(current.getParentId());
            }
        }
        return expanded;
    }

    @Transactional(readOnly = true)
    public List<MenuConfigurationView> listMenuConfigurations() {
        Map<String, List<String>> permissionIdsByMenu = menuPermissionRepository.findAll().stream()
            .collect(Collectors.groupingBy(
                SysMenuPermission::getMenuId,
                Collectors.mapping(SysMenuPermission::getPermissionId, Collectors.toList())
            ));
        return menuRepository.findAllByOrderBySortOrderAscMenuNameAsc().stream()
            .map(menu -> new MenuConfigurationView(
                menu,
                permissionIdsByMenu.getOrDefault(menu.getId(), List.of())
            ))
            .toList();
    }

    @Transactional
    public MenuConfigurationView saveMenu(SysMenu input, List<String> permissionIds) {
        if (input == null) {
            throw new IllegalArgumentException("menu must not be null");
        }
        SysMenu menu = input.getId() == null ? new SysMenu()
            : menuRepository.findById(input.getId()).orElseThrow(() -> new IllegalArgumentException("menu not found"));
        String parentId = trimToNull(input.getParentId());
        if (parentId != null) {
            SysMenu parent = menuRepository.findById(parentId)
                .orElseThrow(() -> new IllegalArgumentException("parent menu not found"));
            if (Objects.equals(parent.getId(), menu.getId()) || isMenuDescendant(parent, menu.getId())) {
                throw new IllegalArgumentException("menu hierarchy contains a cycle");
            }
        }
        menu.setParentId(parentId);
        menu.setMenuCode(requireText(input.getMenuCode(), "menuCode"));
        menu.setMenuName(requireText(input.getMenuName(), "menuName"));
        menu.setMenuType(defaultText(input.getMenuType(), "menu").toLowerCase());
        menu.setRoutePath(trimToNull(input.getRoutePath()));
        menu.setIcon(trimToNull(input.getIcon()));
        menu.setSortOrder(input.getSortOrder() == null ? 0 : input.getSortOrder());
        menu.setStatus(defaultText(input.getStatus(), "enabled"));
        SysMenu saved = menuRepository.save(menu);
        if (permissionIds != null) {
            Set<String> normalizedPermissionIds = normalizePermissionIds(permissionIds);
            menuPermissionRepository.deleteByMenuId(saved.getId());
            menuPermissionRepository.flush();
            normalizedPermissionIds.forEach(permissionId -> {
                SysMenuPermission relation = new SysMenuPermission();
                relation.setMenuId(saved.getId());
                relation.setPermissionId(permissionId);
                menuPermissionRepository.save(relation);
            });
        }
        audit(null, null, "system", "menu", input.getId() == null ? "create" : "update",
            "sys_menu", saved.getId(), saved.getMenuCode());
        List<String> savedPermissionIds = menuPermissionRepository.findByMenuId(saved.getId()).stream()
            .map(SysMenuPermission::getPermissionId)
            .toList();
        return new MenuConfigurationView(saved, savedPermissionIds);
    }

    private MenuNode toMenuNode(SysMenu menu, Map<String, List<SysMenu>> childrenByParent) {
        return new MenuNode(
            menu.getMenuCode(),
            menu.getMenuName(),
            menu.getRoutePath(),
            menu.getIcon(),
            menu.getMenuType(),
            childrenByParent.getOrDefault(menu.getId(), List.of()).stream()
                .map(child -> toMenuNode(child, childrenByParent))
                .toList()
        );
    }

    private boolean isMenuDescendant(SysMenu candidateParent, String menuId) {
        if (menuId == null) return false;
        SysMenu current = candidateParent;
        Set<String> visited = new LinkedHashSet<>();
        while (current != null && visited.add(current.getId())) {
            if (menuId.equals(current.getId())) return true;
            current = current.getParentId() == null ? null : menuRepository.findById(current.getParentId()).orElse(null);
        }
        return false;
    }

    private Set<String> normalizePermissionIds(List<String> permissionIds) {
        LinkedHashSet<String> normalized = permissionIds.stream()
            .map(this::trimToNull)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> existing = permissionRepository.findAllById(normalized).stream()
            .map(SysPermission::getId)
            .collect(Collectors.toSet());
        if (!existing.equals(normalized)) {
            LinkedHashSet<String> missing = new LinkedHashSet<>(normalized);
            missing.removeAll(existing);
            throw new IllegalArgumentException("permission not found: " + String.join(",", missing));
        }
        return normalized;
    }

    /**
     * Returns the role authorization.
     *
     * @param roleId the role id value
     * @return the role authorization
     */
    @Transactional(readOnly = true)
    public RoleAuthorizationView getRoleAuthorization(String roleId) {
        SysRole role = roleRepository.findById(requireText(roleId, "roleId"))
            .orElseThrow(() -> new IllegalArgumentException("role not found"));
        List<String> permissionIds = rolePermissionRepository.findByRoleId(role.getId()).stream()
            .map(SysRolePermission::getPermissionId)
            .toList();
        List<String> userIds = userRoleRepository.findByRoleId(role.getId()).stream()
            .map(SysUserRole::getUserId)
            .toList();
        List<String> agentIds = roleAgentBindingRepository.findByRoleId(role.getId()).stream()
            .map(RoleAgentBinding::getAgentId)
            .distinct()
            .toList();
        return new RoleAuthorizationView(
            role,
            permissionIds,
            roleOrgScopeRepository.findByRoleIdOrderByScopeTypeAscOrgIdAsc(role.getId()),
            userIds,
            agentIds,
            "enabled".equalsIgnoreCase(role.getStatus()) && permissionRepository.findAllById(permissionIds).stream()
                .anyMatch(permission -> "enabled".equalsIgnoreCase(permission.getStatus())
                    && "platform:agents:all".equals(permission.getPermissionCode()))
        );
    }

    /**
     * Saves the role authorization.
     *
     * @param roleId the role id value
     * @param request the request value
     * @return the saved role authorization
     */
    @Transactional
    public RoleAuthorizationView saveRoleAuthorization(String roleId, RoleAuthorizationRequest request) {
        SysRole role = roleRepository.findByIdForUpdate(requireText(roleId, "roleId"))
            .orElseThrow(() -> new IllegalArgumentException("role not found"));
        String tenantId = role.getTenantId();
        List<SysUser> assignedUsers = validateUsersForTenant(
            tenantId,
            request == null ? null : request.userIds()
        );

        List<String> permissionIds = request == null || request.permissionIds() == null
            ? List.of()
            : request.permissionIds();
        Set<String> normalizedPermissionIds = replaceRolePermissions(role, permissionIds);

        roleOrgScopeRepository.deleteByRoleId(role.getId());
        List<RoleOrgScopeInput> orgScopes = request == null || request.orgScopes() == null
            ? List.of()
            : request.orgScopes();
        validateOrgScopesForTenant(tenantId, orgScopes);
        orgScopes.stream()
            .filter(Objects::nonNull)
            .forEach(scopeInput -> {
                String scopeType = defaultText(scopeInput.scopeType(), "org_and_children");
                SysRoleOrgScope scope = new SysRoleOrgScope();
                scope.setTenantId(tenantId);
                scope.setRoleId(role.getId());
                scope.setScopeType(scopeType);
                scope.setOrgId("all".equalsIgnoreCase(scopeType) ? null : trimToNull(scopeInput.orgId()));
                roleOrgScopeRepository.save(scope);
            });

        if (request != null && request.userIds() != null) {
            userRoleRepository.deleteByRoleId(role.getId());
            assignedUsers.forEach(user -> {
                    SysUserRole userRole = new SysUserRole();
                    userRole.setTenantId(tenantId);
                    userRole.setUserId(user.getId());
                    userRole.setRoleId(role.getId());
                    userRoleRepository.save(userRole);
                });
        }

        roleAgentBindingRepository.deleteByRoleId(role.getId());
        List<String> agentIds = request == null || request.agentIds() == null
            ? List.of()
            : request.agentIds();
        agentIds.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(id -> id.trim().toLowerCase())
            .distinct()
            .forEach(agentId -> {
                RoleAgentBinding binding = new RoleAgentBinding();
                binding.setTenantId(tenantId);
                binding.setRoleId(role.getId());
                binding.setAgentId(agentId);
                binding.setEnabled(true);
                roleAgentBindingRepository.save(binding);
            });

        audit(tenantId, null, "system", "role", "authorize",
            "sys_role", role.getId(), "permissions=" + normalizedPermissionIds.size()
                + ", scopes=" + orgScopes.size()
                + ", agents=" + agentIds.size());
        return getRoleAuthorization(role.getId());
    }

    @Transactional
    public RoleAuthorizationView changeRolePermissions(String roleId, RolePermissionChanges changes) {
        if (changes == null) throw new IllegalArgumentException("Permission changes are required");
        SysRole role = roleRepository.findByIdForUpdate(requireText(roleId, "roleId"))
            .orElseThrow(() -> new IllegalArgumentException("role not found"));
        Set<String> added = normalizePermissionIds(changes.added() == null ? List.of() : changes.added());
        Set<String> removed = normalizePermissionIds(changes.removed() == null ? List.of() : changes.removed());
        if (!Collections.disjoint(added, removed)) {
            throw new IllegalArgumentException("A permission cannot be added and removed together");
        }
        var ids = rolePermissionRepository.findByRoleId(role.getId()).stream()
            .map(SysRolePermission::getPermissionId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        boolean modified = ids.removeAll(removed);
        modified |= ids.addAll(added);
        if (modified) {
            var saved = replaceRolePermissions(role, List.copyOf(ids));
            audit(role.getTenantId(), null, "system", "role", "authorize", "sys_role", role.getId(),
                "permissions=" + saved.size());
        }
        return getRoleAuthorization(role.getId());
    }

    private Set<String> replaceRolePermissions(SysRole role, List<String> permissionIds) {
        rolePermissionRepository.deleteByRoleId(role.getId());
        rolePermissionRepository.flush();
        Set<String> normalizedPermissionIds = normalizePermissionIds(permissionIds);
        // Entering an application requires its own account/menu/workspace directory APIs,
        // not unrelated feature, management or resource privileges.
        boolean workspaceAccess = permissionRepository.findAllById(normalizedPermissionIds).stream()
            .anyMatch(permission -> "capability:data-science".equals(permission.getPermissionCode())
                || permission.getPermissionCode().matches("workspace:(?!api:)[^:]+:access"));
        if (workspaceAccess) permissionRepository.findAllByOrderBySortOrderAscPermissionNameAsc().stream()
            .filter(permission -> "enabled".equalsIgnoreCase(permission.getStatus()))
            .filter(permission -> Set.of("workspace:api:access", "account:self:read", "account:menus:read").contains(permission.getPermissionCode()))
            .map(SysPermission::getId).forEach(normalizedPermissionIds::add);
        normalizedPermissionIds.stream()
            .forEach(permissionId -> {
                SysRolePermission rolePermission = new SysRolePermission();
                rolePermission.setTenantId(role.getTenantId());
                rolePermission.setRoleId(role.getId());
                rolePermission.setPermissionId(permissionId);
                rolePermissionRepository.save(rolePermission);
            });

        return normalizedPermissionIds;
    }

    private List<SysRole> validateRolesForTenant(String tenantId, List<String> roleIds) {
        if (roleIds == null) {
            return List.of();
        }
        return roleIds.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(String::trim)
            .distinct()
            .map(id -> roleRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("role not found: " + id)))
            .peek(role -> {
                if (!tenantId.equals(role.getTenantId())) {
                    throw new IllegalArgumentException("role does not belong to user tenant: " + role.getId());
                }
            })
            .toList();
    }

    private List<SysUser> validateUsersForTenant(String tenantId, List<String> userIds) {
        if (userIds == null) {
            return List.of();
        }
        return userIds.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(String::trim)
            .distinct()
            .map(id -> userRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("user not found: " + id)))
            .peek(user -> {
                if (!tenantId.equals(user.getTenantId())) {
                    throw new IllegalArgumentException("user does not belong to role tenant: " + user.getId());
                }
            })
            .toList();
    }

    private void validateOrgScopesForTenant(String tenantId, List<RoleOrgScopeInput> orgScopes) {
        orgScopes.stream()
            .filter(Objects::nonNull)
            .filter(scope -> !"all".equalsIgnoreCase(defaultText(scope.scopeType(), "org_and_children")))
            .forEach(scope -> {
                String orgId = requireText(scope.orgId(), "orgId");
                SysOrg org = orgRepository.findById(orgId)
                    .orElseThrow(() -> new IllegalArgumentException("organization not found: " + orgId));
                if (!tenantId.equals(org.getTenantId())) {
                    throw new IllegalArgumentException("organization does not belong to role tenant: " + orgId);
                }
            });
    }

    /**
     * Lists the external orgs.
     *
     * @return the external orgs list
     */
    @Transactional(readOnly = true)
    public List<ExternalOrgView> listExternalOrgs() {
        return externalOrgRepository.findAllByOrderByGradeAscOrgOrderAscNameAsc().stream()
            .map(org -> new ExternalOrgView(
                org.getId(),
                org.getFid(),
                org.getOrgCode(),
                org.getName(),
                org.getFdnCode(),
                org.getStatus(),
                org.getOrgOrder()
            ))
            .toList();
    }

    /**
     * Lists the external users.
     *
     * @return the external users list
     */
    @Transactional(readOnly = true)
    public List<ExternalUserView> listExternalUsers() {
        return externalUserRepository.findAllByOrderByUserIdAscNameAsc().stream()
            .map(user -> new ExternalUserView(
                user.getId(),
                user.getUserId(),
                user.getName(),
                user.getOrgId(),
                user.getStatus(),
                firstText(user.getEmail(), user.getOaEmail()),
                firstText(user.getOaTelephone(), user.getHrTelephone())
            ))
            .toList();
    }

    /**
     * Synchronizes the external orgs.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    @Transactional
    public SyncResult syncExternalOrgs(String tenantId) {
        String resolvedTenantId = resolveTenantId(tenantId);
        List<ExternalOrg> externalOrgs = externalOrgRepository.findAllByOrderByGradeAscOrgOrderAscNameAsc();
        Map<Long, SysOrg> savedByExternalId = new HashMap<>();
        int created = 0;
        int updated = 0;

        for (ExternalOrg external : externalOrgs) {
            String orgCode = firstText(external.getOrgCode(), "ext-org-" + external.getId());
            SysOrg org = orgRepository.findByTenantIdAndOrgCode(resolvedTenantId, orgCode)
                .orElseGet(SysOrg::new);
            boolean isNew = org.getId() == null;
            org.setTenantId(resolvedTenantId);
            org.setOrgCode(orgCode);
            org.setOrgName(firstText(external.getName(), orgCode));
            org.setSortOrder(toInt(external.getOrgOrder()));
            org.setStatus(activeStatus(external.getStatus()));
            SysOrg saved = orgRepository.save(org);
            savedByExternalId.put(external.getId(), saved);
            if (isNew) {
                created++;
            } else {
                updated++;
            }
        }

        for (ExternalOrg external : externalOrgs) {
            SysOrg saved = savedByExternalId.get(external.getId());
            SysOrg parent = external.getFid() == null ? null : savedByExternalId.get(external.getFid());
            String nextParentId = parent == null ? null : parent.getId();
            if (!Objects.equals(saved.getParentId(), nextParentId)) {
                saved.setParentId(nextParentId);
                orgRepository.save(saved);
            }
        }

        audit(resolvedTenantId, null, "system", "external_org", "sync",
            "lborganization", null, "synced orgs: " + externalOrgs.size());
        return new SyncResult(externalOrgs.size(), created, updated);
    }

    /**
     * Synchronizes the external users.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    @Transactional
    public SyncResult syncExternalUsers(String tenantId) {
        String resolvedTenantId = resolveTenantId(tenantId);
        Map<String, String> sysOrgIdByCode = orgRepository.findByTenantIdOrderBySortOrderAscOrgNameAsc(resolvedTenantId).stream()
            .collect(Collectors.toMap(SysOrg::getOrgCode, SysOrg::getId, (left, right) -> left));
        Map<Long, String> externalOrgCodeById = externalOrgRepository.findAll().stream()
            .filter(org -> org.getId() != null && org.getOrgCode() != null)
            .collect(Collectors.toMap(ExternalOrg::getId, ExternalOrg::getOrgCode, (left, right) -> left));

        List<ExternalUser> externalUsers = externalUserRepository.findAllByOrderByUserIdAscNameAsc();
        int created = 0;
        int updated = 0;
        for (ExternalUser external : externalUsers) {
            String username = firstText(external.getUserId(), external.getOaFno(), "u" + external.getId());
            SysUser user = userRepository.findByUsername(username).orElseGet(SysUser::new);
            boolean isNew = user.getId() == null;
            String status = activeStatus(external.getStatus());
            if (!isNew && (!"enabled".equals(status) || !Objects.equals(resolvedTenantId, user.getTenantId()))) {
                externalAuthStore.lockPolicy();
                externalAuthStore.revokeUserSessions(user.getId());
            }
            user.setTenantId(resolvedTenantId);
            String orgCode = externalOrgCodeById.get(external.getOrgId());
            user.setOrgId(orgCode == null ? null : sysOrgIdByCode.get(orgCode));
            user.setUsername(username);
            user.setDisplayName(firstText(external.getName(), username));
            if (isNew) {
                String password = trimToNull(external.getPassword());
                // Passwordless imports must not share a known local login credential.
                if (password == null) {
                    byte[] random = new byte[32];
                    secureRandom.nextBytes(random);
                    password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
                }
                user.setPasswordHash(PasswordHashCodec.encode(password));
            }
            user.setEmail(trimToNull(firstText(external.getEmail(), external.getOaEmail())));
            user.setPhone(trimToNull(firstText(external.getOaTelephone(), external.getHrTelephone())));
            user.setStatus(status);
            user.setLastLoginAt(external.getLastLogin());
            userRepository.save(user);
            if (isNew) {
                created++;
            } else {
                updated++;
            }
        }

        audit(resolvedTenantId, null, "system", "external_user", "sync",
            "tuser", null, "synced users: " + externalUsers.size());
        return new SyncResult(externalUsers.size(), created, updated);
    }

    /**
     * Saves the data source.
     *
     * @param input the input value
     * @return the saved data source
     */
    @Transactional
    public DataSourceConfig saveDataSource(DataSourceConfig input) {
        DataSourceConfig entity = input.getId() == null ? new DataSourceConfig() :
            dataSourceRepository.findById(input.getId()).orElseGet(DataSourceConfig::new);
        entity.setTenantId(requireText(input.getTenantId(), "tenantId"));
        entity.setName(requireText(input.getName(), "name"));
        entity.setType(requireText(input.getType(), "type").toUpperCase());
        entity.setJdbcUrl(requireText(input.getJdbcUrl(), "jdbcUrl"));
        entity.setUsername(trimToNull(input.getUsername()));
        entity.setPasswordCipher(trimToNull(input.getPasswordCipher()));
        entity.setStatus(defaultText(input.getStatus(), "enabled"));
        entity.setRemark(trimToNull(input.getRemark()));
        DataSourceConfig saved = dataSourceRepository.save(entity);
        audit(saved.getTenantId(), null, "system", "data_source", input.getId() == null ? "create" : "update",
            "data_source", saved.getId(), saved.getName());
        return saved;
    }

    /** Reconcile only the named template after a confirmed publication change. */
    @Transactional
    public void syncTemplatePublication(String toolName, boolean offline) {
        String local = com.chatchat.common.tool.TemplateToolNames.local(toolName);
        String remote = com.chatchat.common.tool.TemplateToolNames.remote(toolName);
        var live = runtimeKernel.tools(McpToolQuery.all()).stream()
            .filter(t -> local.equals(t.localToolName()) && remote.equals(t.remoteToolName()))
            .findFirst();
        if (offline) {
            // Another release of this logical tool may still be running.
            if (live.isPresent()) return;
            toolAssetRepository.findByLocalToolName(local)
                .filter(asset -> remote.equals(asset.getRemoteToolName()) && asset.isEnabled())
                .ifPresent(asset -> {
                    asset.setEnabled(false);
                    asset.setStatus("offline");
                    toolAssetRepository.save(asset);
                });
        } else {
            live.ifPresent(this::saveRegisteredTool);
        }
    }

    /**
     * Synchronizes the mcp tools.
     *
     * @return the operation result
     */
    @Transactional
    public List<McpToolAsset> syncMcpTools() {
        runtimeKernel.refresh();
        return syncRegisteredMcpTools();
    }

    /**
     * Synchronizes the tools already loaded in the local MCP registry.
     *
     * @return the synchronized MCP tool assets
     */
    @Transactional
    public List<McpToolAsset> syncRegisteredMcpTools() {
        List<McpToolDescriptor> registered = runtimeKernel.tools(McpToolQuery.all());
        registered.forEach(this::saveRegisteredTool);
        audit(null, null, "system", "mcp_tool", "sync", "mcp_tool", null,
            "synced registered tools: " + registered.size());
        return toolAssetRepository.findAllByOrderByLocalToolNameAsc();
    }

    private void saveRegisteredTool(McpToolDescriptor tool) {
        McpToolAsset asset = toolAssetRepository.findByLocalToolName(tool.localToolName())
            .orElseGet(McpToolAsset::new);
        asset.setLocalToolName(tool.localToolName());
        asset.setServiceId(tool.serviceId());
        Object serviceName = tool.metadata().get("serviceName");
        asset.setServiceName(trimToNull(serviceName == null ? tool.serviceId() : String.valueOf(serviceName)));
        asset.setRemoteToolName(tool.remoteToolName());
        asset.setDescription(trimToNull(tool.description()));
        asset.setResourceType("tool");
        asset.setEnabled(true);
        asset.setStatus("online");
        toolAssetRepository.save(asset);
    }

    /**
     * Saves the tool permission.
     *
     * @param input the input value
     * @return the saved tool permission
     */
    @Transactional
    public McpToolPermission saveToolPermission(McpToolPermission input) {
        if(input==null || input.getTenantId()==null || input.getTenantId().isBlank())
            throw new IllegalArgumentException("Tool permission tenant is required");
        String targetType=defaultText(input.getTargetType(),"").toUpperCase(java.util.Locale.ROOT);
        boolean validTarget=switch(targetType) {
            case "ROLE" -> roleRepository.findById(defaultText(input.getTargetId(),""))
                .filter(role->input.getTenantId().equals(role.getTenantId())).isPresent();
            case "USER" -> userRepository.findById(defaultText(input.getTargetId(),""))
                .filter(user->input.getTenantId().equals(user.getTenantId())).isPresent();
            case "TENANT" -> input.getTenantId().equals(input.getTargetId()) && tenantRepository.existsById(input.getTenantId());
            default -> false;
        };
        if(!validTarget)throw new IllegalArgumentException("Tool permission subject is outside its tenant");
        if(!Set.of("allow","deny").contains(defaultText(input.getEffect(),"allow").toLowerCase(java.util.Locale.ROOT)))
            throw new IllegalArgumentException("Invalid tool permission effect");
        if(input.getScopeExpression()!=null && !input.getScopeExpression().isBlank()) {
            var scope=com.chatchat.common.security.McpScopeExpression.parseStrict(input.getScopeExpression());
            if(scope.tenantId()!=null && !input.getTenantId().equals(scope.tenantId()))
                throw new IllegalArgumentException("Scope tenant does not match permission tenant");
            input.setScopeExpression(com.chatchat.common.security.McpScopeExpression.of(scope.assetType(),scope.capability(),
                scope.action(),input.getTenantId(),scope.domain(),scope.level()).value());
        }
        McpToolPermission entity = input.getId() == null ? new McpToolPermission() :
            toolPermissionRepository.findById(input.getId()).orElseGet(McpToolPermission::new);
        if(entity.getTenantId()!=null && !entity.getTenantId().equals(input.getTenantId()))
            throw new SecurityException("An existing tool permission cannot move between tenants");
        entity.setTenantId(trimToNull(input.getTenantId()));
        entity.setTargetType(requireText(input.getTargetType(), "targetType").toUpperCase());
        entity.setTargetId(requireText(input.getTargetId(), "targetId"));
        entity.setToolId(trimToNull(input.getToolId()));
        entity.setLocalToolName(requireText(input.getLocalToolName(), "localToolName"));
        entity.setScopeExpression(trimToNull(input.getScopeExpression()));
        entity.setEffect(defaultText(input.getEffect(), "allow").toLowerCase());
        entity.setEnabled(input.isEnabled());
        entity.setExpiresAt(input.getExpiresAt());
        entity.setRemark(trimToNull(input.getRemark()));
        McpToolPermission saved = toolPermissionRepository.save(entity);
        synchronizeToolResourceGrant(saved);
        audit(saved.getTenantId(), null, "system", "tool_permission", input.getId() == null ? "grant" : "update",
            "mcp_tool_permission", saved.getId(), saved.getTargetType() + ":" + saved.getTargetId());
        return saved;
    }

    /** A managed companion row joins console tool grants to the shared resource gate. */
    @Transactional
    public void synchronizeToolResourceGrant(McpToolPermission tool) {
        String id = toolResourceGrantId(tool.getId());
        // Scoped denies belong to invocation-time evaluation, not a whole-tool deny.
        if ("deny".equalsIgnoreCase(tool.getEffect()) && tool.getScopeExpression() != null && !tool.getScopeExpression().isBlank()) {
            resourceGrantRepository.findById(id).ifPresent(resourceGrantRepository::delete);
            return;
        }
        ResourceGrant grant = resourceGrantRepository.findById(id).orElseGet(ResourceGrant::new);
        grant.setId(id); grant.setTenantId(tool.getTenantId()); grant.setResourceType(ResourceAuthorizationPort.MCP_TOOL);
        grant.setResourceId(tool.getLocalToolName()); grant.setPrincipalType(tool.getTargetType().toUpperCase(java.util.Locale.ROOT));
        grant.setPrincipalId(tool.getTargetId()); grant.setEffect(tool.getEffect().toUpperCase(java.util.Locale.ROOT));
        grant.setEnabled(tool.isEnabled()); grant.setExpiresAt(tool.getExpiresAt());
        resourceGrantRepository.save(grant);
    }

    private String toolResourceGrantId(String id) {
        return java.util.UUID.nameUUIDFromBytes(("mcp-tool-permission:" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    /**
     * Deletes tool permissions in one transaction.
     *
     * @param ids permission ids
     * @return number of existing permissions deleted
     */
    @Transactional
    public int deleteToolPermissions(List<String> ids) {
        LinkedHashSet<String> normalizedIds = ids == null ? new LinkedHashSet<>() : ids.stream()
            .map(this::trimToNull)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (normalizedIds.isEmpty()) {
            throw new IllegalArgumentException("permission ids must not be empty");
        }
        if (normalizedIds.size() > 500) {
            throw new IllegalArgumentException("at most 500 permissions can be deleted at once");
        }

        List<McpToolPermission> permissions = toolPermissionRepository.findAllById(normalizedIds);
        if (!permissions.isEmpty()) {
            resourceGrantRepository.deleteAllById(permissions.stream().map(p -> toolResourceGrantId(p.getId())).toList());
            toolPermissionRepository.deleteAllInBatch(permissions);
            audit(null, null, "system", "tool_permission", "batch_delete", "mcp_tool_permission", null,
                "deleted tool permissions: " + permissions.size());
        }
        return permissions.size();
    }

    /**
     * Deletes the delete.
     *
     * @param module the module value
     * @param id the id value
     */
    @Transactional
    public void delete(String module, String id) {
        switch (module) {
            case "tenant" -> tenantRepository.deleteById(id);
            case "org" -> orgRepository.deleteById(id);
            case "role" -> {
                rolePermissionRepository.deleteByRoleId(id);
                roleOrgScopeRepository.deleteByRoleId(id);
                userRoleRepository.deleteByRoleId(id);
                roleAgentBindingRepository.deleteByRoleId(id);
                roleRepository.deleteById(id);
            }
            case "permission" -> {
                menuPermissionRepository.deleteByPermissionId(id);
                rolePermissionRepository.deleteByPermissionId(id);
                permissionRepository.deleteById(id);
            }
            case "menu" -> {
                if (!menuRepository.findByParentId(id).isEmpty()) {
                    throw new IllegalArgumentException("menu with children cannot be deleted");
                }
                menuPermissionRepository.deleteByMenuId(id);
                menuRepository.deleteById(id);
            }
            case "user" -> {
                SysUser user = userRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("user not found"));
                if (isProtectedUser(user)) {
                    throw new IllegalArgumentException("built-in user cannot be deleted");
                }
                externalAuthStore.lockPolicy();
                externalAuthStore.revokeUserSessions(id);
                externalAuthStore.removeUserBindings(id);
                userRoleRepository.deleteByUserId(id);
                userRepository.deleteById(id);
            }
            case "data-source" -> dataSourceRepository.deleteById(id);
            case "tool-permission" -> deleteToolPermissions(List.of(id));
            default -> throw new IllegalArgumentException("unsupported delete module: " + module);
        }
        audit(null, null, "system", module, "delete", module, id, "delete " + module);
    }

    /**
     * Lists the user views.
     *
     * @param tenantId the tenant id value
     * @return the user views list
     */
    @Transactional(readOnly = true)
    public List<UserView> listUserViews(String tenantId) {
        List<SysUser> users = tenantId == null || tenantId.isBlank()
            ? userRepository.findAll()
            : userRepository.findByTenantIdOrderByUsernameAsc(tenantId);
        if (users.isEmpty()) {
            return List.of();
        }

        Set<String> userIds = users.stream().map(SysUser::getId).collect(Collectors.toSet());
        Map<String, List<String>> roleIdsByUser = userRoleRepository.findByUserIdIn(userIds).stream()
            .collect(Collectors.groupingBy(
                SysUserRole::getUserId,
                Collectors.mapping(SysUserRole::getRoleId, Collectors.toList())
            ));
        Set<String> roleIds = roleIdsByUser.values().stream()
            .flatMap(List::stream)
            .collect(Collectors.toSet());
        Map<String, SysRole> rolesById = roleRepository.findAllById(roleIds).stream()
            .collect(Collectors.toMap(SysRole::getId, role -> role));
        Map<String, List<String>> permissionIdsByRole = roleIds.isEmpty()
            ? Map.of()
            : rolePermissionRepository.findByRoleIdIn(roleIds).stream()
                .collect(Collectors.groupingBy(
                    SysRolePermission::getRoleId,
                    Collectors.mapping(SysRolePermission::getPermissionId, Collectors.toList())
                ));
        List<SysPermission> orderedPermissions = permissionRepository
            .findAllByOrderBySortOrderAscPermissionNameAsc();
        Map<String, SysPermission> permissionsById = orderedPermissions.stream()
            .collect(Collectors.toMap(SysPermission::getId, permission -> permission));
        Set<String> tenantIds = users.stream()
            .map(SysUser::getTenantId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
        Map<String, SysTenant> tenantsById = tenantRepository.findAllById(tenantIds).stream()
            .collect(Collectors.toMap(SysTenant::getId, value -> value));

        Instant now = Instant.now();
        return users.stream().map(user -> {
            List<String> assignedRoleIds = roleIdsByUser.getOrDefault(user.getId(), List.of());
            SysTenant tenant = tenantsById.get(user.getTenantId());
            Set<String> allowedPermissionIds = assignedRoleIds.stream()
                .map(rolesById::get)
                .filter(Objects::nonNull)
                .filter(role -> Objects.equals(user.getTenantId(), role.getTenantId()))
                .filter(role -> role.activeAt(now) && user.activeAt(now) && tenant != null && tenant.activeAt(now))
                .flatMap(role -> permissionIdsByRole.getOrDefault(role.getId(), List.of()).stream())
                .collect(Collectors.toSet());
            List<String> permissionCodes = orderedPermissions.stream()
                .filter(permission -> allowedPermissionIds.contains(permission.getId()))
                .filter(permission -> "enabled".equalsIgnoreCase(permission.getStatus()))
                .map(SysPermission::getPermissionCode)
                .distinct()
                .toList();
            return new UserView(
                user.getId(),
                user.getTenantId(),
                tenant == null ? null : tenant.getTenantNo(),
                tenant == null ? null : tenant.getTenantName(),
                user.getOrgId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getEmail(),
                user.getPhone(),
                user.getStatus(),
                user.getLastLoginAt(),
                assignedRoleIds,
                permissionCodes,
                user.getCreatedAt(),
                user.getUpdatedAt(),
                isProtectedUser(user),
                user.getTokenBillingRoleId(),
                user.getEffectiveAt(),
                user.getExpiresAt()
            );
        }).toList();
    }

    /**
     * Converts the value to user view.
     *
     * @param user the user value
     * @return the converted user view
     */
    public UserView toUserView(SysUser user) {
        List<String> roleIds = userRoleRepository.findByUserId(user.getId()).stream()
            .map(SysUserRole::getRoleId)
            .toList();
        SysTenant tenant = tenantRepository.findById(user.getTenantId()).orElse(null);
        Instant now = Instant.now();
        List<String> permissionCodes = user.activeAt(now) && tenant != null && tenant.activeAt(now)
            ? permissionCodes(user, roleIds) : List.of();
        return new UserView(
            user.getId(),
            user.getTenantId(),
            tenant == null ? null : tenant.getTenantNo(),
            tenant == null ? null : tenant.getTenantName(),
            user.getOrgId(),
            user.getUsername(),
            user.getDisplayName(),
            user.getEmail(),
            user.getPhone(),
            user.getStatus(),
            user.getLastLoginAt(),
            roleIds,
            permissionCodes,
            user.getCreatedAt(),
            user.getUpdatedAt(),
            isProtectedUser(user),
            user.getTokenBillingRoleId(),
            user.getEffectiveAt(),
            user.getExpiresAt()
        );
    }

    @Transactional(readOnly = true)
    public UserView getUserView(String userId) {
        return userRepository.findById(requireText(userId, "userId"))
            .map(this::toUserView)
            .orElseThrow(() -> new IllegalArgumentException("user not found"));
    }

    public boolean isUserInTenant(String userId, String tenantId) {
        return userRepository.findById(userId).filter(user -> tenantId.equals(user.getTenantId())).isPresent();
    }

    public boolean isActiveIdentity(String tenantId, String userId) {
        if (tenantId == null || tenantId.isBlank() || userId == null || userId.isBlank()) {
            return false;
        }
        Instant now = Instant.now();
        return userRepository.findById(userId).filter(user -> Objects.equals(tenantId, user.getTenantId()))
            .filter(user -> identityActive(user, now)).isPresent();
    }

    private boolean identityActive(SysUser user, Instant now) {
        return user.activeAt(now) && user.getTenantId() != null
            && tenantRepository.findById(user.getTenantId()).filter(tenant -> tenant.activeAt(now)).isPresent();
    }

    /**
     * Returns trusted role identifiers used by downstream resource ACLs.
     * IDs preserve persisted grants, while codes and names preserve legacy
     * document ACLs. Every returned key comes from an enabled persisted role.
     */
    @Transactional(readOnly = true)
    public List<String> authorizationRoleKeys(String userId) {
        SysUser user = userRepository.findById(requireText(userId, "userId"))
            .orElseThrow(() -> new IllegalArgumentException("user not found"));
        Instant now = Instant.now();
        if (!identityActive(user, now)
            || user.getTenantId() == null || user.getTenantId().isBlank()) {
            return List.of();
        }
        String tenantId = user.getTenantId().trim();
        Set<String> assignedRoleIds = userRoleRepository.findByUserId(user.getId()).stream()
            .filter(binding -> tenantId.equals(binding.getTenantId()))
            .map(SysUserRole::getRoleId)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (SysRole role : assignedRoleIds.isEmpty() ? List.<SysRole>of()
            : roleRepository.findByTenantIdAndIdIn(tenantId, assignedRoleIds)) {
            if (!role.activeAt(now)) {
                continue;
            }
            addRoleKey(keys, role.getId());
            addRoleKey(keys, role.getRoleCode());
            addRoleKey(keys, role.getRoleName());
        }
        return List.copyOf(keys);
    }

    private void addRoleKey(Set<String> keys, String value) {
        if (value != null && !value.isBlank()) {
            keys.add(value.trim());
        }
    }

    private List<String> permissionCodes(SysUser user, List<String> roleIds) {
        Set<String> permissionIds = effectivePermissionIds(user, roleIds);
        return permissionRepository.findAllById(permissionIds).stream()
            .filter(permission -> "enabled".equalsIgnoreCase(permission.getStatus()))
            .sorted(java.util.Comparator.comparing(SysPermission::getSortOrder)
                .thenComparing(SysPermission::getPermissionName))
            .map(SysPermission::getPermissionCode)
            .distinct()
            .toList();
    }

    private Set<String> effectivePermissionIds(SysUser user, List<String> roleIds) {
        Instant now = Instant.now();
        Set<String> enabledRoleIds = roleRepository.findAllById(roleIds).stream()
            .filter(role -> user.getTenantId().equals(role.getTenantId()))
            .filter(role -> role.activeAt(now))
            .map(SysRole::getId)
            .collect(java.util.stream.Collectors.toSet());
        Set<String> permissionIds = enabledRoleIds.stream()
            .flatMap(roleId -> rolePermissionRepository.findByRoleId(roleId).stream())
            .map(SysRolePermission::getPermissionId)
            .collect(java.util.stream.Collectors.toSet());
        return permissionRepository.findAllById(permissionIds).stream()
            .filter(permission -> "enabled".equalsIgnoreCase(permission.getStatus()))
            .map(SysPermission::getId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Returns whether the user has unrestricted agent access.
     *
     * @param userId the user id value
     * @return whether the user has all agent permissions
     */
    @Transactional(readOnly = true)
    public boolean hasAllAgentAccess(String userId) {
        return resolveUser(userId)
            .map(this::hasAllAgentAccess)
            .orElse(false);
    }

    /** Returns whether an already resolved user snapshot has unrestricted Agent access. */
    public boolean hasAllAgentAccess(UserView user) {
        return user != null && user.permissionCodes() != null
            && user.permissionCodes().contains("platform:agents:all");
    }

    /** Returns whether an enabled user receives a permission through an enabled persisted role. */
    @Transactional(readOnly = true)
    public boolean hasPermission(String userId, String permissionCode) {
        if (userId == null || userId.isBlank() || permissionCode == null || permissionCode.isBlank()) {
            return false;
        }
        return resolveUser(userId)
            .filter(user -> identityActive(user, Instant.now()))
            .map(user -> permissionCodes(user, userRoleRepository.findByUserId(user.getId()).stream()
                .map(SysUserRole::getRoleId)
                .toList()).contains(permissionCode.trim()))
            .orElse(false);
    }

    /**
     * Returns whether can access agent.
     *
     * @param userId the user id value
     * @param agentId the agent id value
     * @return whether access is allowed
     */
    @Transactional(readOnly = true)
    public boolean canAccessAgent(String userId, String agentId) {
        String normalizedAgentId = normalizeAgentId(agentId);
        if (normalizedAgentId == null) {
            return true;
        }
        Optional<SysUser> user = resolveUser(userId);
        if (user.isEmpty()) {
            return false;
        }
        if (!"enabled".equalsIgnoreCase(user.get().getStatus())) {
            return false;
        }
        if (hasAllAgentAccess(user.get())) {
            return true;
        }
        return allowedAgentIds(user.get(), Set.of(normalizedAgentId), legacyAgentIdsForUser(user.get()))
            .contains(normalizedAgentId);
    }

    /**
     * Lists the accessible agent ids for a non-admin user.
     *
     * @param userId the user id value
     * @return the accessible agent ids
     */
    @Transactional(readOnly = true)
    public Set<String> accessibleAgentIds(String userId) {
        return resolveUser(userId)
            .map(user -> hasAllAgentAccess(user) ? Set.<String>of() : accessibleAgentIdsForUser(user))
            .orElse(Set.of());
    }

    private Optional<SysUser> resolveUser(String userIdOrUsername) {
        if (userIdOrUsername == null || userIdOrUsername.isBlank()) {
            return Optional.empty();
        }
        String value = userIdOrUsername.trim();
        return userRepository.findById(value)
            .or(() -> userRepository.findByUsername(value));
    }

    private SysUser requireAdminOperator(String username) {
        SysUser user = userRepository.findByUsername(requireText(username, "username"))
            .orElseThrow(() -> new IllegalArgumentException("admin user not found"));
        if (!"enabled".equalsIgnoreCase(user.getStatus())
            || !hasPermission(user.getId(), "system:admin:operate")) {
            throw new IllegalArgumentException("operator lacks system administration permission");
        }
        return user;
    }

    private void invalidateUserPasswordSessions(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        List<String> tokens = activeTokens.entrySet().stream()
            .filter(entry -> userId.equals(entry.getValue()))
            .map(Map.Entry::getKey)
            .toList();
        tokens.forEach(this::revokePasswordSession);
    }

    public void revokePasswordSession(String token) {
        activeTokens.remove(token);
        activeTokenUsers.remove(token);
    }

    private Optional<EmbedLoginToken> resolveUsableEmbedToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return embedLoginTokenRepository.findByToken(token.trim())
            .filter(record -> "active".equalsIgnoreCase(record.getStatus()))
            .filter(record -> record.getExpiresAt() == null || record.getExpiresAt().isAfter(now));
    }

    private EmbedLoginTokenView toEmbedLoginTokenView(EmbedLoginToken record) {
        boolean expired = record.getExpiresAt() != null && !record.getExpiresAt().isAfter(Instant.now());
        String effectiveStatus = expired && "active".equalsIgnoreCase(record.getStatus())
            ? "expired"
            : record.getStatus();
        return new EmbedLoginTokenView(
            record.getId(),
            record.getToken(),
            record.getTokenPreview(),
            record.getUserId(),
            record.getUsername(),
            record.getDisplayName(),
            effectiveStatus,
            record.getExpiresAt(),
            record.getLastUsedAt(),
            record.getUsedCount(),
            record.getCreatedAt(),
            record.getUpdatedAt()
        );
    }

    private boolean isProtectedUser(SysUser user) {
        if (user == null) {
            return false;
        }
        if ("admin".equalsIgnoreCase(user.getUsername())) {
            return true;
        }
        String internalUsername = internalCredentialProperties.resolvedUsername();
        return internalUsername != null
            && !internalUsername.isBlank()
            && internalUsername.equalsIgnoreCase(user.getUsername());
    }

    private String generateSecureToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String tokenPreview(String token) {
        if (token == null || token.length() <= 12) {
            return token;
        }
        return token.substring(0, 6) + "..." + token.substring(token.length() - 6);
    }

    private boolean hasAllAgentAccess(SysUser user) {
        return user != null && hasPermission(user.getId(), "platform:agents:all");
    }

    private Set<String> accessibleAgentIdsForUser(SysUser user) {
        Set<String> legacy = legacyAgentIdsForUser(user);
        Set<String> candidates = new LinkedHashSet<>(legacy);
        resourceGrantRepository.findByTenantIdAndResourceTypeOrderByUpdatedAtDesc(user.getTenantId(), ResourceAuthorizationPort.AGENT_SKILL)
            .stream().map(ResourceGrant::getResourceId).filter(id -> id != null && !"*".equals(id)).forEach(candidates::add);
        return allowedAgentIds(user, candidates, legacy);
    }

    /** Central resource grants and legacy role bindings are alternative allows; an explicit deny wins. */
    private Set<String> allowedAgentIds(SysUser user, Set<String> candidates, Set<String> legacy) {
        Instant now = Instant.now();
        if (!identityActive(user, now)) return Set.of();
        Set<String> roleIds = userRoleRepository.findByUserId(user.getId()).stream()
            .filter(binding -> user.getTenantId().equals(binding.getTenantId()))
            .map(SysUserRole::getRoleId).collect(Collectors.toSet());
        List<String> lookup = new java.util.ArrayList<>(candidates);
        lookup.add("*");
        var rules = resourceGrantRepository.findByTenantIdAndResourceTypeAndResourceIdIn(
            user.getTenantId(), ResourceAuthorizationPort.AGENT_SKILL, lookup);
        Set<String> allowed = new LinkedHashSet<>();
        for (String id : candidates) {
            boolean allow = legacy.contains(id), deny = false;
            for (ResourceGrant rule : rules) {
                if (!rule.activeAt(now)
                    || rule.getAgentId() != null && !rule.getAgentId().isBlank()
                    || !(id.equals(rule.getResourceId()) || "*".equals(rule.getResourceId()))) continue;
                boolean matches = switch (rule.getPrincipalType()) {
                    case "USER" -> user.getId().equals(rule.getPrincipalId());
                    case "ROLE" -> roleIds.contains(rule.getPrincipalId()) && roleRepository.findById(rule.getPrincipalId())
                        .filter(role -> user.getTenantId().equals(role.getTenantId()) && role.activeAt(now)).isPresent();
                    case "TENANT" -> user.getTenantId().equals(rule.getPrincipalId());
                    default -> false;
                };
                if (!matches) continue;
                allow |= "ALLOW".equalsIgnoreCase(rule.getEffect());
                deny |= "DENY".equalsIgnoreCase(rule.getEffect());
            }
            if (allow && !deny) allowed.add(id);
        }
        return allowed;
    }

    private Set<String> legacyAgentIdsForUser(SysUser user) {
        if (user == null || user.getId() == null || user.getTenantId() == null) {
            return Set.of();
        }
        String tenantId = user.getTenantId().trim();
        List<String> roleIds = userRoleRepository.findByUserId(user.getId()).stream()
            .filter(userRole -> tenantId.equals(userRole.getTenantId()))
            .map(SysUserRole::getRoleId)
            .toList();
        if (roleIds.isEmpty()) {
            return Set.of();
        }
        Instant now = Instant.now();
        Set<String> activeRoleIds = roleRepository.findAllById(roleIds).stream()
            .filter(role -> tenantId.equals(role.getTenantId()))
            .filter(role -> role.activeAt(now))
            .map(SysRole::getId)
            .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
        if (activeRoleIds.isEmpty()) {
            return Set.of();
        }
        return roleAgentBindingRepository.findByRoleIdIn(List.copyOf(activeRoleIds)).stream()
            .filter(binding -> tenantId.equals(binding.getTenantId()))
            .filter(binding -> isActiveAgentBinding(binding, now))
            .map(RoleAgentBinding::getAgentId)
            .map(this::normalizeAgentId)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private boolean isActiveAgentBinding(RoleAgentBinding binding, Instant now) {
        if (binding == null || !binding.isEnabled()) {
            return false;
        }
        Instant effectiveTime = binding.getEffectiveTime();
        Instant expireTime = binding.getExpireTime();
        return (effectiveTime == null || !effectiveTime.isAfter(now))
            && (expireTime == null || expireTime.isAfter(now));
    }

    private String normalizeAgentId(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return null;
        }
        return agentId.trim().toLowerCase();
    }

    /**
     * Performs the initialize demo data operation.
     */
    private void initializeDemoData() {
        SysTenant tenant = resolveDefaultTenant();
        initializeTenantNumbers(tenant);

        SysOrg root = ensureNeutralOrg(tenant.getId(), null, "guodu-root", "default-root", "默认组织", 0);
        ensureNeutralOrg(tenant.getId(), root.getId(), "wealth", "operations", "运营部", 10);
        ensureNeutralOrg(tenant.getId(), root.getId(), "fixed-income", "product", "产品部", 20);
        ensureNeutralOrg(tenant.getId(), root.getId(), "asset-management", "knowledge", "知识管理部", 30);
        SysOrg it = ensureOrg(tenant.getId(), root.getId(), "it", "信息技术部", 40);

        SysRole superAdmin = ensureRole(tenant.getId(), "SUPER_ADMIN", "超级管理员", "platform");
        ensureRole(tenant.getId(), "TENANT_ADMIN", "租户管理员", "tenant");
        ensureRole(tenant.getId(), "BUSINESS_ADMIN", "业务管理员", "business");
        ensureRole(tenant.getId(), "USER", "普通用户", "business");
        ensureRole(tenant.getId(), "GUEST", "访客", "guest");
        boolean permissionModelMigrationRequired = permissionRepository
            .findByPermissionCode("system:api:all").isEmpty();
        boolean resourceGrantMigrationRequired = permissionRepository
            .findByPermissionCode("system:resource-grants:model:v2").isEmpty();
        boolean systemMenuOrderMigrationRequired = permissionRepository
            .findByPermissionCode("system:menu-order:v3").isEmpty();
        boolean authPermissionMissing = permissionRepository
            .findByPermissionCode(ExternalLoginService.MANAGE_PERMISSION).isEmpty();
        List<SysPermission> permissions = ensureDefaultPermissions();
        ensureDefaultMenus();
        if (systemMenuOrderMigrationRequired) {
            migrateSystemMenuOrder();
        }
        ensureRolePermissions(tenant.getId(), superAdmin.getId(), permissions, permissionModelMigrationRequired, authPermissionMissing);
        if (permissionModelMigrationRequired) {
            migrateRolePermissionModel(permissions, superAdmin.getId());
        }
        if (resourceGrantMigrationRequired) {
            migrateResourceGrantModel(tenant.getId(), superAdmin.getId());
        }
        ensureAllOrgScope(tenant.getId(), superAdmin.getId());

        SysUser admin = userRepository.findByUsername("admin").orElseGet(() -> {
            SysUser seed = new SysUser();
            seed.setTenantId(tenant.getId());
            seed.setOrgId(it.getId());
            seed.setUsername("admin");
            seed.setDisplayName("系统管理员");
            seed.setPasswordHash(PasswordHashCodec.encode(requireBootstrapAdminPassword()));
            seed.setEmail("admin@example.com");
            return userRepository.save(seed);
        });
        admin.setTenantId(tenant.getId());
        admin.setOrgId(it.getId());
        admin.setDisplayName("系统管理员");
        if (admin.getPasswordHash() == null || admin.getPasswordHash().isBlank() || "admin".equals(admin.getPasswordHash())) {
            admin.setPasswordHash(PasswordHashCodec.encode(requireBootstrapAdminPassword()));
        }
        admin.setEmail(defaultText(admin.getEmail(), "admin@example.com"));
        admin.setStatus(defaultText(admin.getStatus(), "enabled"));
        userRepository.save(admin);
        if (userRoleRepository.findByUserId(admin.getId()).isEmpty()) {
            SysUserRole userRole = new SysUserRole();
            userRole.setTenantId(tenant.getId());
            userRole.setUserId(admin.getId());
            userRole.setRoleId(superAdmin.getId());
            userRoleRepository.save(userRole);
        }
        ensureInternalServiceAccount(tenant, it, superAdmin);

        if (dataSourceRepository.findByTenantIdOrderByNameAsc(tenant.getId()).isEmpty()) {
            DataSourceConfig ds = new DataSourceConfig();
            ds.setTenantId(tenant.getId());
            ds.setName("开发环境 H2");
            ds.setType("H2");
            ds.setJdbcUrl("jdbc:h2:file:./data/h2/chatchat");
            ds.setUsername("sa");
            ds.setRemark("默认开发数据源");
            dataSourceRepository.save(ds);
        }

        if (auditLogRepository.count() == 0) {
            audit(tenant.getId(), admin.getId(), admin.getDisplayName(), "system", "initialize",
                "enterprise_platform", tenant.getId(), "enterprise seed data initialized");
        }
    }

    private void ensureInternalServiceAccount(SysTenant tenant, SysOrg org, SysRole superAdmin) {
        if (internalCredentialProperties == null || !internalCredentialProperties.isEnabled()) {
            return;
        }
        String secret = internalCredentialProperties.resolvedSecret();
        if (secret.isBlank()) {
            return;
        }
        String username = internalCredentialProperties.resolvedUsername();
        SysUser internal = userRepository.findByUsername(username).orElseGet(SysUser::new);
        internal.setTenantId(tenant.getId());
        internal.setOrgId(org.getId());
        internal.setUsername(username);
        internal.setDisplayName("ChatChat Internal Service Account");
        if (!PasswordHashCodec.matches(secret, internal.getPasswordHash())) {
            internal.setPasswordHash(PasswordHashCodec.encode(secret));
        }
        internal.setEmail(defaultText(internal.getEmail(), username + "@internal.chatchat"));
        internal.setStatus("enabled");
        SysUser saved = userRepository.save(internal);
        boolean bound = userRoleRepository.findByUserId(saved.getId()).stream()
            .anyMatch(userRole -> superAdmin.getId().equals(userRole.getRoleId()));
        if (!bound) {
            SysUserRole userRole = new SysUserRole();
            userRole.setTenantId(tenant.getId());
            userRole.setUserId(saved.getId());
            userRole.setRoleId(superAdmin.getId());
            userRoleRepository.save(userRole);
        }
    }

    /**
     * Resolves the default tenant.
     *
     * @return the resolved default tenant
     */
    private SysTenant resolveDefaultTenant() {
        return tenantRepository.findByTenantCode(DEFAULT_TENANT_CODE)
            .map(this::neutralizeDefaultTenant)
            .orElseGet(() -> tenantRepository.findByTenantNo(PLATFORM_TENANT_NO)
                .or(() -> Optional.ofNullable(trimToNull(legacyTenantCode))
                    .flatMap(tenantRepository::findByTenantCode))
                .map(this::neutralizeDefaultTenant)
                .orElseGet(() -> {
                    SysTenant seed = new SysTenant();
                    seed.setTenantNo(PLATFORM_TENANT_NO);
                    seed.setTenantCode(DEFAULT_TENANT_CODE);
                    seed.setTenantName("默认租户");
                    seed.setContactName("平台管理员");
                    seed.setDescription("企业级智能问答助手平台默认租户");
                    return tenantRepository.save(seed);
                }));
    }

    private String requireBootstrapAdminPassword() {
        if (bootstrapAdminPassword == null || bootstrapAdminPassword.isBlank()
            || bootstrapAdminPassword.length() < 12) {
            throw new IllegalStateException(
                "Set chatchat.enterprise.bootstrap.admin-password to at least 12 characters "
                    + "before initializing the administrator account");
        }
        return bootstrapAdminPassword;
    }

    /**
     * Performs the neutralize default tenant operation.
     *
     * @param tenant the tenant value
     * @return the operation result
     */
    private SysTenant neutralizeDefaultTenant(SysTenant tenant) {
        tenant.setTenantNo(PLATFORM_TENANT_NO);
        tenant.setTenantCode(DEFAULT_TENANT_CODE);
        tenant.setTenantName("默认租户");
        tenant.setContactName(defaultText(tenant.getContactName(), "平台管理员"));
        tenant.setDescription("企业级智能问答助手平台默认租户");
        tenant.setStatus(defaultText(tenant.getStatus(), "enabled"));
        return tenantRepository.save(tenant);
    }

    private void migrateLegacyPlaintextPasswords() {
        List<SysUser> changed = userRepository.findAll().stream()
            .filter(user -> user.getPasswordHash() != null && !user.getPasswordHash().isBlank())
            .filter(user -> !PasswordHashCodec.isEncoded(user.getPasswordHash()))
            .peek(user -> user.setPasswordHash(PasswordHashCodec.encode(user.getPasswordHash())))
            .toList();
        if (!changed.isEmpty()) {
            userRepository.saveAll(changed);
        }
    }

    private boolean matchesAndUpgradePassword(SysUser user, String rawPassword) {
        String storedPassword = user == null ? null : user.getPasswordHash();
        if (PasswordHashCodec.isEncoded(storedPassword)) {
            return PasswordHashCodec.matches(rawPassword, storedPassword);
        }
        if (storedPassword == null || rawPassword == null || !storedPassword.equals(rawPassword)) {
            return false;
        }
        user.setPasswordHash(PasswordHashCodec.encode(rawPassword));
        userRepository.save(user);
        return true;
    }

    private void initializeTenantNumbers(SysTenant platformTenant) {
        if (platformTenant.getTenantNo() == null || platformTenant.getTenantNo() != PLATFORM_TENANT_NO) {
            platformTenant.setTenantNo(PLATFORM_TENANT_NO);
            tenantRepository.save(platformTenant);
        }
        long next = tenantRepository.findFirstByTenantNoIsNotNullOrderByTenantNoDesc()
            .map(SysTenant::getTenantNo)
            .map(value -> Math.max(value + 1L, FIRST_BUSINESS_TENANT_NO))
            .orElse(FIRST_BUSINESS_TENANT_NO);
        List<SysTenant> unnumbered = tenantRepository.findAllByOrderByTenantNameAsc().stream()
            .filter(tenant -> tenant.getTenantNo() == null)
            .toList();
        for (SysTenant tenant : unnumbered) {
            tenant.setTenantNo(next++);
        }
        if (!unnumbered.isEmpty()) {
            tenantRepository.saveAll(unnumbered);
        }
    }

    private long nextTenantNo(String tenantCode) {
        if (DEFAULT_TENANT_CODE.equalsIgnoreCase(defaultText(tenantCode, ""))) {
            return PLATFORM_TENANT_NO;
        }
        return tenantRepository.findFirstByTenantNoIsNotNullOrderByTenantNoDesc()
            .map(SysTenant::getTenantNo)
            .map(value -> Math.max(value + 1L, FIRST_BUSINESS_TENANT_NO))
            .orElse(FIRST_BUSINESS_TENANT_NO);
    }

    /**
     * Ensures the neutral org.
     *
     * @param tenantId the tenant id value
     * @param parentId the parent id value
     * @param legacyCode the legacy code value
     * @param code the code value
     * @param name the name value
     * @param sortOrder the sort order value
     * @return the operation result
     */
    private SysOrg ensureNeutralOrg(String tenantId, String parentId, String legacyCode, String code, String name, int sortOrder) {
        SysOrg current = orgRepository.findByTenantIdAndOrgCode(tenantId, code).orElse(null);
        SysOrg legacy = orgRepository.findByTenantIdAndOrgCode(tenantId, legacyCode).orElse(null);
        if (current != null) {
            current.setParentId(parentId);
            current.setOrgName(name);
            current.setSortOrder(sortOrder);
            current.setStatus(defaultText(current.getStatus(), "enabled"));
            SysOrg saved = orgRepository.save(current);
            if (legacy != null && !legacy.getId().equals(saved.getId())) {
                migrateOrgReferences(tenantId, legacy.getId(), saved.getId());
                orgRepository.deleteById(legacy.getId());
            }
            return saved;
        }
        if (legacy != null) {
            legacy.setParentId(parentId);
            legacy.setOrgCode(code);
            legacy.setOrgName(name);
            legacy.setSortOrder(sortOrder);
            legacy.setStatus(defaultText(legacy.getStatus(), "enabled"));
            return orgRepository.save(legacy);
        }
        return ensureOrg(tenantId, parentId, code, name, sortOrder);
    }

    /**
     * Performs the migrate org references operation.
     *
     * @param tenantId the tenant id value
     * @param oldOrgId the old org id value
     * @param newOrgId the new org id value
     */
    private void migrateOrgReferences(String tenantId, String oldOrgId, String newOrgId) {
        orgRepository.findByTenantIdOrderBySortOrderAscOrgNameAsc(tenantId).stream()
            .filter(org -> oldOrgId.equals(org.getParentId()))
            .forEach(org -> {
                org.setParentId(newOrgId);
                orgRepository.save(org);
            });
        userRepository.findByTenantIdOrderByUsernameAsc(tenantId).stream()
            .filter(user -> oldOrgId.equals(user.getOrgId()))
            .forEach(user -> {
                user.setOrgId(newOrgId);
                userRepository.save(user);
            });
    }

    /**
     * Ensures the org.
     *
     * @param tenantId the tenant id value
     * @param parentId the parent id value
     * @param code the code value
     * @param name the name value
     * @param sortOrder the sort order value
     * @return the operation result
     */
    private SysOrg ensureOrg(String tenantId, String parentId, String code, String name, int sortOrder) {
        return orgRepository.findByTenantIdAndOrgCode(tenantId, code).orElseGet(() -> {
            SysOrg org = new SysOrg();
            org.setTenantId(tenantId);
            org.setParentId(parentId);
            org.setOrgCode(code);
            org.setOrgName(name);
            org.setSortOrder(sortOrder);
            return orgRepository.save(org);
        });
    }

    /**
     * Ensures the role.
     *
     * @param tenantId the tenant id value
     * @param code the code value
     * @param name the name value
     * @param type the type value
     * @return the operation result
     */
    private SysRole ensureRole(String tenantId, String code, String name, String type) {
        return roleRepository.findByTenantIdAndRoleCode(tenantId, code).orElseGet(() -> {
            SysRole role = new SysRole();
            role.setTenantId(tenantId);
            role.setRoleCode(code);
            role.setRoleName(name);
            role.setRoleType(type);
            return roleRepository.save(role);
        });
    }

    /**
     * Ensures the default permissions.
     *
     * @return the operation result
     */
    private List<SysPermission> ensureDefaultPermissions() {
        final String catalogMigrationCode = "system:permission-catalog:zh:v1";
        boolean migrateCatalog = permissionRepository.findByPermissionCode(catalogMigrationCode).isEmpty();
        List<PermissionSeed> seeds = List.of(
            new PermissionSeed(null, "system:api:all", "系统全部接口权限", "api", "/api/v1/**", "*", "shield", 1),
            new PermissionSeed(null, "system:resource-grants:model:v1", "资源授权模型 V1", "internal", null, null, null, 1),
            new PermissionSeed(null, "system:resource-grants:model:v2", "资源授权模型 V2", "internal", null, null, null, 2),
            new PermissionSeed(null, "system:menu-order:v2", "系统菜单排序 V2", "internal", null, null, null, 1),
            new PermissionSeed(null, "system:menu-order:v3", "系统菜单排序 V3", "internal", null, null, null, 1),
            new PermissionSeed(null, "account:self:read", "当前账户", "api", "/api/v1/enterprise/auth/me", "GET", "user", 2),
            new PermissionSeed(null, "account:menus:read", "当前账户菜单", "api", "/api/v1/enterprise/menus", "GET", "menu", 3),
            new PermissionSeed(null, "system:health:read", "系统健康检查", "api", "/api/v1/health/**", "GET", "activity", 4),
            new PermissionSeed(null, "workspace", "工作台", "menu", "/index.html", null, "layout-dashboard", 10),
            new PermissionSeed("workspace", "workspace:chat", "智能对话", "menu", "/index.html#chat", null, "message-circle", 11),
            new PermissionSeed("workspace", "workspace:search", "文档检索", "menu", "/index.html#search", null, "search", 12),
            new PermissionSeed(null, "capability", "能力管理", "menu", "/index.html#market", null, "grid-3x3", 20),
            new PermissionSeed("capability", "capability:market", "能力市场", "menu", "/index.html#market", null, "store", 21),
            new PermissionSeed("capability", "capability:library", "文档库", "menu", "/index.html#library", null, "book-open", 22),
            new PermissionSeed("capability", "capability:data-science", "数据车间", "menu", "/api/v1/data-science/**", "*", "code-2", 23),
            new PermissionSeed(null, "platform", "平台管理", "menu", "/index.html#tasks", null, "boxes", 30),
            new PermissionSeed("platform", "mcp", "MCP服务", "menu", "/index.html#mcp", null, "plug", 31),
            new PermissionSeed("mcp", "mcp:service:manage", "服务管理", "button", "/api/v1/mcp/**", "*", "server", 32),
            new PermissionSeed("mcp", "mcp:capability:read", "能力目录查询", "button", "/api/v1/capabilities/**", "GET", "scan-search", 32),
            new PermissionSeed("mcp", "mcp:capability:search", "能力目录检索", "button", "/api/v1/capabilities/search", "POST", "scan-search", 32),
            new PermissionSeed("mcp", "mcp:capability:invoke", "能力受控执行", "button", "/api/v1/capabilities/*/invoke", "POST", "play", 32),
            new PermissionSeed("mcp", "mcp:runtime:read", "运行时契约查询", "button", "/api/v1/mcp/runtime/**", "GET", "scan-search", 32),
            new PermissionSeed("mcp", "mcp:runtime:invoke", "运行时工具执行", "button", "/api/v1/mcp/runtime/invoke*", "POST", "play", 32),
            new PermissionSeed("mcp", "mcp:runtime:repair", "运行时结果修复", "button", "/api/v1/mcp/runtime/repair*", "POST", "wrench", 32),
            new PermissionSeed("mcp", "mcp:runtime:refresh", "运行时目录刷新", "button", "/api/v1/mcp/runtime/refresh*", "POST", "refresh-cw", 32),
            new PermissionSeed("mcp", "mcp:runtime:audit", "运行时契约审计", "button", "/api/v1/mcp/runtime/contracts/audit*", "POST", "shield-check", 32),
            new PermissionSeed("mcp", "mcp:tool:authorize", "工具授权", "button", "/api/v1/enterprise/tool-permissions", "*", "key-round", 33),
            new PermissionSeed("platform", "platform:agents", "Agent管理", "menu", "/index.html#agents", null, "bot", 34),
            new PermissionSeed("platform:agents", "platform:agents:curl-example", "Agent API示例", "button", "/api/v1/published-agents/*/curl-example", "GET", "terminal", 34),
            new PermissionSeed("platform", "platform:schedules", "Agent调度", "menu", "/index.html#schedules", null, "calendar-clock", 35),
            new PermissionSeed("platform:schedules", "platform:schedules:manage", "Agent调度管理", "button", "/api/v1/agent/tasks/runtime/schedules/**", "*", "calendar-check", 35),
            new PermissionSeed("platform", "platform:tasks", "运行监控", "menu", "/index.html#tasks", null, "clipboard-list", 37),
            new PermissionSeed("platform", "platform:models", "模型管理", "menu", "/index.html#models", null, "bot", 39),
            new PermissionSeed("platform:models", "platform:models:manage", "模型配置管理", "button", "/api/v1/platform/models/**", "*", "key-round", 39),
            new PermissionSeed("platform:tasks", "platform:tasks:monitor", "运行监控查询", "button", "/api/v1/agent/tasks/**", "GET", "activity", 38),
            new PermissionSeed("platform", "system", "系统管理", "menu", "/index.html#system", null, "settings", 40),
            new PermissionSeed("system", "system:resource-grants:manage", "资源授权管理", "button", "/api/v1/enterprise/resource-grants/**", "*", "shield-check", 44),
            new PermissionSeed("system", "system:skill-resource-scopes:manage", "技能资源范围管理", "button", "/api/v1/enterprise/skill-resource-scopes/**", "*", "shield-check", 45),
            new PermissionSeed("system", "system:agent-registry:manage", "Runtime 运行配置管理", "button", "/api/v1/enterprise/runtime-adapters/**", "*", "shield-check", 45),
            new PermissionSeed("system", "system:tenant", "租户管理", "menu", "/api/v1/enterprise/tenants", "*", "building", 41),
            new PermissionSeed("system", "system:org", "组织管理", "menu", "/api/v1/enterprise/orgs", "*", "building-2", 42),
            new PermissionSeed("system", "system:user", "用户管理", "menu", "/api/v1/enterprise/users", "*", "users", 43),
            new PermissionSeed("system:user", "system:user:agent-api-token", "Agent API令牌", "button", "/api/v1/enterprise/agent-api-tokens/**", "*", "key-round", 43),
            new PermissionSeed("system", "system:role", "角色管理", "menu", "/api/v1/enterprise/roles", "*", "shield", 44),
            new PermissionSeed("system:role", "system:role:authorize", "角色授权", "button", "/api/v1/enterprise/roles/*/authorization", "*", "shield-check", 45),
            new PermissionSeed("system", "system:permission", "权限管理", "menu", "/api/v1/enterprise/permissions", "*", "list-tree", 46),
            new PermissionSeed("system:permission", "system:menu:manage", "功能菜单管理", "button", "/api/v1/enterprise/menu-configurations/**", "*", "menu", 46),
            new PermissionSeed("system", "system:external-sync", "外部组织用户同步", "button", "/api/v1/enterprise/sync/**", "*", "refresh-cw", 47),
            new PermissionSeed(null, "audit", "审计中心", "menu", "/api/v1/enterprise/audit-logs", "GET", "file-search", 50),
            new PermissionSeed("workspace:chat", "workspace:chat:interact", "智能对话交互接口", "api", "/api/v1/interactions/**", "*", "message-circle", 11),
            new PermissionSeed("workspace:chat", "workspace:chat:conversation", "会话管理接口", "api", "/api/v1/conversations/**", "*", "message-circle", 11),
            new PermissionSeed("workspace:search", "workspace:search:api", "文档检索接口", "api", "/api/v1/search/**", "*", "search", 12),
            new PermissionSeed("workspace:search", "workspace:search:delete", "文档删除权限", "button", null, null, "trash-2", 12),
            new PermissionSeed("capability:data-science", "capability:data-science:data", "数据能力接口", "api", "/api/v1/data/**", "*", "database", 24),
            new PermissionSeed("capability:data-science", "capability:data-science:images", "图像理解接口", "api", "/api/v1/images/**", "*", "image", 24),
            new PermissionSeed("capability:data-science", "capability:data-science:profiles", "分析配置接口", "api", "/api/v1/analysis-profiles/**", "*", "settings", 24),
            new PermissionSeed("platform:agents", "platform:agents:all", "全部 Agent 访问权限", "button", null, null, "shield-check", 34),
            new PermissionSeed("platform:agents", "platform:agents:workshop", "Agent 工作台接口", "api", "/api/v1/agents/workshop/**", "*", "bot", 34),
            new PermissionSeed("platform:agents", "platform:agents:published", "已发布 Agent 接口", "api", "/api/v1/published-agents/**", "*", "bot", 34),
            new PermissionSeed("platform:agents", "platform:agents:optimization", "Agent 优化接口", "api", "/api/v1/agent-optimizations/**", "*", "bot", 34),
            new PermissionSeed("platform:agents", "platform:agents:runtime", "Agent 运行接口", "api", "/api/v1/agent/runtime/**", "*", "bot", 34),
            new PermissionSeed("platform:schedules", "platform:schedules:all", "全部调度任务访问权限", "button", null, null, "shield-check", 35),
            new PermissionSeed("platform:agents", "platform:tasks:all", "全部 Agent 任务访问权限", "button", null, null, "shield-check", 35),
            new PermissionSeed("platform", "platform:rules:manage", "检索规则管理", "api", "/api/v1/retrieval/rules/**", "*", "list-filter", 36),
            new PermissionSeed(null, ExternalLoginService.MANAGE_PERMISSION, "认证管理", "api", "/api/v1/enterprise/auth-management/**", "*", "shield-check", 44),
            new PermissionSeed("system:user", "system:admin:operate", "系统管理操作", "button", "/api/v1/enterprise/users/admin/password", "*", "shield-check", 43),
            new PermissionSeed(null, catalogMigrationCode, "权限中文目录 V1", "internal", null, null, null, 99)
        );
        Map<String, String> idsByCode = permissionRepository.findAll().stream()
            .collect(Collectors.toMap(SysPermission::getPermissionCode, SysPermission::getId, (left, right) -> left));
        for (PermissionSeed seed : seeds) {
            Optional<SysPermission> existing = permissionRepository.findByPermissionCode(seed.code());
            if (existing.isPresent()) {
                if (migrateCatalog) {
                    SysPermission permission = existing.get();
                    permission.setParentId(seed.parentCode() == null ? null : idsByCode.get(seed.parentCode()));
                    permission.setPermissionName(seed.name());
                    permissionRepository.save(permission);
                }
                continue;
            }
            SysPermission permission = new SysPermission();
            permission.setParentId(seed.parentCode() == null ? null : idsByCode.get(seed.parentCode()));
            permission.setPermissionCode(seed.code());
            permission.setPermissionName(seed.name());
            permission.setPermissionType(seed.type());
            permission.setResourcePath(seed.path());
            permission.setHttpMethod(seed.method());
            permission.setIcon(seed.icon());
            permission.setSortOrder(seed.sortOrder());
            permission.setStatus("enabled");
            SysPermission saved = permissionRepository.save(permission);
            idsByCode.put(saved.getPermissionCode(), saved.getId());
        }
        return permissionRepository.findAllByOrderBySortOrderAscPermissionNameAsc();
    }

    /**
     * Bootstraps the initial navigation catalog once. Existing rows and mappings are deliberately
     * left untouched so database configuration remains authoritative after first startup.
     */
    private void ensureDefaultMenus() {
        List<MenuSeed> seeds = List.of(
            new MenuSeed(null, "workspace", "工作台", "directory", null, null, 10),
            new MenuSeed("workspace", "chat", "智能对话", "menu", "/index.html#chat", "workspace:chat", 11),
            new MenuSeed("workspace", "search", "文档检索", "menu", "/index.html#search", "workspace:search", 12),
            new MenuSeed(null, "capability", "能力管理", "directory", null, null, 20),
            new MenuSeed("capability", "market", "能力市场", "menu", "/index.html#market", "capability:market", 21),
            new MenuSeed("capability", "favorites", "我的收藏", "menu", "/index.html#favorites", "capability:market", 22),
            new MenuSeed("capability", "library", "文档库", "menu", "/index.html#library", "capability:library", 23),
            new MenuSeed("capability", "dataScience", "数据车间", "menu", "/index.html#dataScience", "capability:data-science", 24),
            new MenuSeed("dataScience", "dataScienceEnvironment", "Python 环境", "menu", "/index.html#dataScienceEnvironment", "capability:data-science", 25),
            new MenuSeed("dataScience", "dataScienceDevelop", "Python 开发", "menu", "/index.html#dataScienceDevelop", "capability:data-science", 26),
            new MenuSeed("dataScience", "dataScienceData", "用户空间", "menu", "/index.html#dataScienceData", "capability:data-science", 27),
            new MenuSeed("capability", "dataScienceSkills", "领域技能", "menu", "/index.html#dataScienceSkills", "capability:data-science", 29),
            new MenuSeed(null, "platform", "平台管理", "directory", null, null, 30),
            new MenuSeed("platform", "mcp", "MCP能力", "menu", "/index.html#mcp", "mcp", 31),
            new MenuSeed("platform", "agents", "Agent管理", "menu", "/index.html#agents", "platform:agents", 32),
            new MenuSeed("platform", "schedules", "Agent调度", "menu", "/index.html#schedules", "platform:schedules", 33),
            new MenuSeed("platform", "tasks", "运行监控", "menu", "/index.html#tasks", "platform:tasks", 35),
            new MenuSeed("platform", "models", "模型管理", "menu", "/index.html#models", "platform:models", 36),
            new MenuSeed("platform", "system", "系统管理", "menu", "/index.html#system", "system", 40),
            new MenuSeed("system", "systemUsers", "用户管理", "menu", "/index.html#systemUsers", "system", 41),
            new MenuSeed("system", "systemRoles", "角色管理", "menu", "/index.html#systemRoles", "system", 42),
            new MenuSeed("system", "systemOrganizations", "组织管理", "menu", "/index.html#systemOrganizations", "system", 43),
            new MenuSeed("system", "systemResources", "资源授权", "menu", "/index.html#systemResources", "system", 44),
            new MenuSeed("system", "systemLogins", "登录审计", "menu", "/index.html#systemLogins", "system", 46)
        );
        Map<String, String> idsByCode = menuRepository.findAll().stream()
            .collect(Collectors.toMap(SysMenu::getMenuCode, SysMenu::getId, (left, right) -> left));
        for (MenuSeed seed : seeds) {
            if (menuRepository.findByMenuCode(seed.code()).isPresent()) {
                continue;
            }
            SysMenu menu = new SysMenu();
            menu.setParentId(seed.parentCode() == null ? null : idsByCode.get(seed.parentCode()));
            menu.setMenuCode(seed.code());
            menu.setMenuName(seed.name());
            menu.setMenuType(seed.type());
            menu.setRoutePath(seed.path());
            menu.setIcon(defaultMenuIcon(seed.code()));
            menu.setSortOrder(seed.sortOrder());
            menu.setStatus("enabled");
            SysMenu saved = menuRepository.save(menu);
            idsByCode.put(saved.getMenuCode(), saved.getId());
            if (seed.permissionCode() != null) {
                permissionRepository.findByPermissionCode(seed.permissionCode()).ifPresent(permission -> {
                    SysMenuPermission relation = new SysMenuPermission();
                    relation.setMenuId(saved.getId());
                    relation.setPermissionId(permission.getId());
                    menuPermissionRepository.save(relation);
                });
            }
        }
    }

    /** Applies the requested system submenu order once, then leaves database configuration authoritative. */
    private void migrateSystemMenuOrder() {
        // The unified workspace migration now owns these positions; startup must preserve its archive/rollback state.
        if (menuRepository.findByMenuCode("permissionsRoot").isPresent()) {
            return;
        }
        Map<String, Integer> orderByCode = Map.of(
            "systemUsers", 41,
            "systemRoles", 42,
            "systemOrganizations", 43,
            "systemResources", 44,

            "systemLogins", 46
        );
        orderByCode.forEach((code, sortOrder) -> menuRepository.findByMenuCode(code).ifPresent(menu -> {
            menu.setSortOrder(sortOrder);
            menuRepository.save(menu);
        }));
    }

    private String defaultMenuIcon(String menuCode) {
        return switch (menuCode) {
            case "chat" -> "chat";
            case "search" -> "search";
            case "agents" -> "agent";
            case "market" -> "grid";
            case "favorites" -> "star";
            case "library", "dataScienceScripts", "dataScienceSkills" -> "book";
            case "dataScience", "dataScienceDevelop" -> "code";
            case "dataScienceEnvironment" -> "runtime";
            case "dataScienceData" -> "file";
            case "mcp" -> "mcp";
            case "schedules", "systemLogins" -> "schedule";
            case "tasks" -> "tasks";
            case "system", "models" -> "gear";
            case "systemUsers" -> "users";
            case "systemOrganizations" -> "organization";
            case "systemRoles" -> "shield";
            case "systemResources" -> "key";

            default -> null;
        };
    }

    /**
     * Ensures the role permissions.
     *
     * @param tenantId the tenant id value
     * @param roleId the role id value
     * @param permissions the permissions value
     */
    private void ensureRolePermissions(String tenantId, String roleId, List<SysPermission> permissions,
                                       boolean migrationRequired, boolean authPermissionMissing) {
        Set<String> exists = rolePermissionRepository.findByRoleId(roleId).stream()
            .map(SysRolePermission::getPermissionId)
            .collect(Collectors.toSet());
        for (SysPermission permission : permissions) {
            if (exists.contains(permission.getId()) || (!exists.isEmpty() && !migrationRequired
                && !(authPermissionMissing && ExternalLoginService.MANAGE_PERMISSION.equals(permission.getPermissionCode())))) {
                continue;
            }
            SysRolePermission rolePermission = new SysRolePermission();
            rolePermission.setTenantId(tenantId);
            rolePermission.setRoleId(roleId);
            rolePermission.setPermissionId(permission.getId());
            rolePermissionRepository.save(rolePermission);
        }
    }

    /**
     * One-time upgrade from menu-only grants to explicit API grants. Existing roles retain their
     * functional access through persisted child relations; unrestricted permissions remain limited
     * to the separately initialized super-admin role.
     */
    private void migrateRolePermissionModel(List<SysPermission> permissions, String superAdminRoleId) {
        Map<String, SysPermission> permissionsById = permissions.stream()
            .collect(Collectors.toMap(SysPermission::getId, permission -> permission));
        Set<String> accountPermissionIds = permissions.stream()
            .filter(permission -> Set.of("account:self:read", "account:menus:read")
                .contains(permission.getPermissionCode()))
            .map(SysPermission::getId)
            .collect(Collectors.toSet());
        for (SysRole role : roleRepository.findAll()) {
            if (role.getId().equals(superAdminRoleId)) {
                continue;
            }
            Set<String> existing = rolePermissionRepository.findByRoleId(role.getId()).stream()
                .map(SysRolePermission::getPermissionId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
            Set<String> additions = new LinkedHashSet<>(accountPermissionIds);
            permissions.stream()
                .filter(permission -> "api".equalsIgnoreCase(permission.getPermissionType()))
                .filter(permission -> !"system:api:all".equals(permission.getPermissionCode()))
                .filter(permission -> hasGrantedAncestor(permission, existing, permissionsById))
                .map(SysPermission::getId)
                .forEach(additions::add);
            additions.removeAll(existing);
            for (String permissionId : additions) {
                SysRolePermission relation = new SysRolePermission();
                relation.setTenantId(role.getTenantId());
                relation.setRoleId(role.getId());
                relation.setPermissionId(permissionId);
                rolePermissionRepository.save(relation);
            }
        }
    }

    /**
     * Seeds the first database-owned resource policy once. The migration marker is persisted as a
     * permission so later administrator changes to these grants are never undone on restart.
     */
    private void migrateResourceGrantModel(String tenantId, String superAdminRoleId) {
        for (String resourceType : List.of(
            ResourceAuthorizationPort.KNOWLEDGE,
            ResourceAuthorizationPort.KNOWLEDGE_BASE,
            ResourceAuthorizationPort.MCP_TOOL,
            ResourceAuthorizationPort.SKILL,
            ResourceAuthorizationPort.AGENT_SKILL,
            ResourceAuthorizationPort.WORKFLOW,
            ResourceAuthorizationPort.TEMPLATE
        )) {
            boolean exists = resourceGrantRepository
                .findByTenantIdAndResourceTypeOrderByUpdatedAtDesc(tenantId, resourceType).stream()
                .anyMatch(grant -> "*".equals(grant.getResourceId())
                    && "ROLE".equalsIgnoreCase(grant.getPrincipalType())
                    && superAdminRoleId.equals(grant.getPrincipalId()));
            if (exists) {
                continue;
            }
            ResourceGrant grant = new ResourceGrant();
            grant.setTenantId(tenantId);
            grant.setResourceType(resourceType);
            grant.setResourceId("*");
            grant.setPrincipalType("ROLE");
            grant.setPrincipalId(superAdminRoleId);
            grant.setEffect("ALLOW");
            grant.setEnabled(true);
            resourceGrantRepository.save(grant);
        }
    }

    private boolean hasGrantedAncestor(SysPermission permission, Set<String> grantedIds,
                                       Map<String, SysPermission> permissionsById) {
        String parentId = permission.getParentId();
        Set<String> visited = new java.util.HashSet<>();
        while (parentId != null && visited.add(parentId)) {
            if (grantedIds.contains(parentId)) {
                return true;
            }
            SysPermission parent = permissionsById.get(parentId);
            parentId = parent == null ? null : parent.getParentId();
        }
        return false;
    }

    /**
     * Ensures the all org scope.
     *
     * @param tenantId the tenant id value
     * @param roleId the role id value
     */
    private void ensureAllOrgScope(String tenantId, String roleId) {
        boolean hasAllScope = roleOrgScopeRepository.findByRoleIdOrderByScopeTypeAscOrgIdAsc(roleId).stream()
            .anyMatch(scope -> "all".equalsIgnoreCase(scope.getScopeType()));
        if (hasAllScope) {
            return;
        }
        SysRoleOrgScope scope = new SysRoleOrgScope();
        scope.setTenantId(tenantId);
        scope.setRoleId(roleId);
        scope.setScopeType("all");
        roleOrgScopeRepository.save(scope);
    }

    /**
     * Performs the audit operation.
     *
     * @param tenantId the tenant id value
     * @param actorId the actor id value
     * @param actorName the actor name value
     * @param module the module value
     * @param action the action value
     * @param resourceType the resource type value
     * @param resourceId the resource id value
     * @param detail the detail value
     */
    private void audit(String tenantId, String actorId, String actorName, String module, String action,
                       String resourceType, String resourceId, String detail) {
        SysAuditLog log = new SysAuditLog();
        log.setTenantId(tenantId);
        log.setActorId(actorId);
        log.setActorName(actorName);
        log.setModuleName(module);
        log.setActionName(action);
        log.setResourceType(resourceType);
        log.setResourceId(resourceId);
        log.setDetail(detail);
        auditLogRepository.save(log);
    }

    /**
     * Performs the require text operation.
     *
     * @param value the value value
     * @param field the field value
     * @return the operation result
     */
    private String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    /**
     * Performs the default text operation.
     *
     * @param value the value value
     * @param fallback the fallback value
     * @return the operation result
     */
    private String defaultText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /**
     * Performs the trim to null operation.
     *
     * @param value the value value
     * @return the operation result
     */
    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Performs the first text operation.
     *
     * @param values the values value
     * @return the operation result
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    /**
     * Performs the active status operation.
     *
     * @param status the status value
     * @return the operation result
     */
    private String activeStatus(Long status) {
        return status == null || status.longValue() == 1L ? "enabled" : "disabled";
    }

    /**
     * Converts the value to int.
     *
     * @param value the value value
     * @return the converted int
     */
    private int toInt(Long value) {
        if (value == null) {
            return 0;
        }
        if (value > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (value < Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return value.intValue();
    }

    /**
     * Resolves the tenant id.
     *
     * @param tenantId the tenant id value
     * @return the resolved tenant id
     */
    private String resolveTenantId(String tenantId) {
        if (tenantId != null && !tenantId.isBlank()) {
            return tenantRepository.findById(tenantId.trim())
                .orElseThrow(() -> new IllegalArgumentException("tenant not found"))
                .getId();
        }
        return tenantRepository.findByTenantCode(DEFAULT_TENANT_CODE)
            .map(SysTenant::getId)
            .orElseGet(() -> tenantRepository.findAll().stream()
                .findFirst()
                .map(SysTenant::getId)
                .orElseThrow(() -> new IllegalArgumentException("tenant not found")));
    }

    public record AuthResult(String token, UserView user, Instant expiresAt, boolean embedded) {
        @Override
        public String toString() {
            return "AuthResult[expiresAt=" + expiresAt + ", embedded=" + embedded + "]";
        }

        public AuthResult(String token, UserView user) {
            this(token, user, null, false);
        }
    }

    public record EmbedLoginTokenRequest(Long expiresInSeconds) {
    }

    public record EmbedLoginTokenView(
        String id,
        String token,
        String tokenPreview,
        String userId,
        String username,
        String displayName,
        String status,
        Instant expiresAt,
        Instant lastUsedAt,
        long usedCount,
        Instant createdAt,
        Instant updatedAt
    ) {
    }

    public record RoleAuthorizationRequest(
        List<String> permissionIds,
        List<RoleOrgScopeInput> orgScopes,
        List<String> userIds,
        List<String> agentIds
    ) {
    }

    public record RolePermissionChanges(List<String> added, List<String> removed) {}

    public record RoleOrgScopeInput(String scopeType, String orgId) {
    }

    public record RoleAuthorizationView(
        SysRole role,
        List<String> permissionIds,
        List<SysRoleOrgScope> orgScopes,
        List<String> userIds,
        List<String> agentIds,
        boolean allAgentAccess
    ) {
        public RoleAuthorizationView(SysRole role, List<String> permissionIds, List<SysRoleOrgScope> orgScopes,
                                     List<String> userIds, List<String> agentIds) {
            this(role, permissionIds, orgScopes, userIds, agentIds, false);
        }
    }

    public record SyncResult(int total, int created, int updated) {
    }

    public record ExternalOrgView(
        Long id,
        Long parentId,
        String orgCode,
        String orgName,
        String fdnCode,
        Long status,
        Long sortOrder
    ) {
    }

    public record ExternalUserView(
        Long id,
        String username,
        String displayName,
        Long orgId,
        Long status,
        String email,
        String phone
    ) {
    }

    private record PermissionSeed(
        String parentCode,
        String code,
        String name,
        String type,
        String path,
        String method,
        String icon,
        int sortOrder
    ) {
    }

    private record MenuSeed(
        String parentCode,
        String code,
        String name,
        String type,
        String path,
        String permissionCode,
        int sortOrder
    ) {
    }

    public record MenuNode(
        String id,
        String title,
        String path,
        String icon,
        String type,
        List<MenuNode> children
    ) {
    }

    public record MenuConfigurationView(SysMenu menu, List<String> permissionIds) {
    }

    public record UserView(
        String id,
        String tenantId,
        Long tenantNo,
        String tenantName,
        String orgId,
        String username,
        String displayName,
        String email,
        String phone,
        String status,
        Instant lastLoginAt,
        List<String> roleIds,
        List<String> permissionCodes,
        Instant createdAt,
        Instant updatedAt,
        boolean protectedAccount,
        String tokenBillingRoleId,
        Instant effectiveAt,
        Instant expiresAt
    ) {
        public UserView(String id, String tenantId, Long tenantNo, String tenantName, String orgId, String username,
                        String displayName, String email, String phone, String status, Instant lastLoginAt,
                        List<String> roleIds, List<String> permissionCodes, Instant createdAt, Instant updatedAt,
                        boolean protectedAccount, String tokenBillingRoleId) {
            this(id, tenantId, tenantNo, tenantName, orgId, username, displayName, email, phone, status, lastLoginAt,
                roleIds, permissionCodes, createdAt, updatedAt, protectedAccount, tokenBillingRoleId, null, null);
        }

        public UserView(String id, String tenantId, Long tenantNo, String tenantName, String orgId, String username,
                        String displayName, String email, String phone, String status, Instant lastLoginAt,
                        List<String> roleIds, List<String> permissionCodes, Instant createdAt, Instant updatedAt,
                        boolean protectedAccount) {
            this(id, tenantId, tenantNo, tenantName, orgId, username, displayName, email, phone, status, lastLoginAt,
                roleIds, permissionCodes, createdAt, updatedAt, protectedAccount, null);
        }

        public UserView(String id,
                        String tenantId,
                        Long tenantNo,
                        String orgId,
                        String username,
                        String displayName,
                        String email,
                        String phone,
                        String status,
                        Instant lastLoginAt,
                        List<String> roleIds,
                        List<String> permissionCodes,
                        Instant createdAt,
                        Instant updatedAt) {
            this(id, tenantId, tenantNo, null, orgId, username, displayName, email, phone, status,
                lastLoginAt, roleIds, permissionCodes, createdAt, updatedAt, false);
        }
    }
}
