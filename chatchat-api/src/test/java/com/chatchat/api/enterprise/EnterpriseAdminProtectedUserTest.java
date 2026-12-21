package com.chatchat.api.enterprise;

import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.PasswordHashCodec;
import com.chatchat.common.mcp.runtime.McpRuntimeKernel;
import com.chatchat.enterprise.entity.identity.SysUser;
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
import com.chatchat.enterprise.service.EnterpriseAdminService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EnterpriseAdminProtectedUserTest {

    private SysTenantRepository tenantRepository;
    private SysUserRepository userRepository;
    private SysUserRoleRepository userRoleRepository;
    private SysRoleRepository roleRepository;
    private SysPermissionRepository permissionRepository;
    private EnterpriseAdminService service;
    private final McpToolAssetRepository tools = mock(McpToolAssetRepository.class);
    private final McpRuntimeKernel kernel = mock(McpRuntimeKernel.class);

    @Test void confirmedOfflineOnlyReconcilesTheMatchingAbsentTool() {
        String remote = "tpl_" + "a".repeat(32);
        String local = com.chatchat.common.tool.TemplateToolNames.local(remote);
        var asset = new com.chatchat.enterprise.entity.mcp.McpToolAsset();
        asset.setRemoteToolName(remote);
        asset.setLocalToolName(local);
        when(tools.findByLocalToolName(local)).thenReturn(Optional.of(asset));
        var live = mock(com.chatchat.common.mcp.service.McpToolDescriptor.class);
        when(live.localToolName()).thenReturn(local);
        when(live.remoteToolName()).thenReturn(remote);
        when(kernel.tools(any())).thenReturn(List.of(live));
        service.syncTemplatePublication(remote,true);
        assertThat(asset.isEnabled()).isTrue();
        when(kernel.tools(any())).thenReturn(List.of());
        service.syncTemplatePublication(remote,true);
        service.syncTemplatePublication(remote,true);
        assertThat(asset.isEnabled()).isFalse();
        assertThat(asset.getStatus()).isEqualTo("offline");
        verify(tools).save(asset);
        when(kernel.tools(any())).thenReturn(List.of(live));
        service.syncTemplatePublication(remote,false);
        assertThat(asset.isEnabled()).isTrue();
        assertThat(asset.getStatus()).isEqualTo("online");
    }

    @BeforeEach
    void setUp() {
        tenantRepository = mock(SysTenantRepository.class);
        userRepository = mock(SysUserRepository.class);
        userRoleRepository = mock(SysUserRoleRepository.class);
        roleRepository = mock(SysRoleRepository.class);
        permissionRepository = mock(SysPermissionRepository.class);
        InternalCredentialProperties internalCredentials = new InternalCredentialProperties();
        internalCredentials.setUsername("runtime_service_account");
        service = new EnterpriseAdminService(
            tenantRepository,
            mock(SysOrgRepository.class),
            roleRepository,
            userRepository,
            userRoleRepository,
            mock(SysMenuRepository.class),
            mock(SysMenuPermissionRepository.class),
            permissionRepository,
            mock(SysRolePermissionRepository.class),
            mock(SysRoleOrgScopeRepository.class),
            mock(RoleAgentBindingRepository.class),
            mock(ResourceGrantRepository.class),
            mock(ExternalOrgRepository.class),
            mock(ExternalUserRepository.class),
            tools,
            mock(McpToolPermissionRepository.class),
            mock(DataSourceConfigRepository.class),
            mock(SysAuditLogRepository.class),
            kernel,
            mock(EmbedLoginTokenRepository.class),
            internalCredentials,
            mock(com.chatchat.enterprise.auth.ExternalAuthStore.class)
        );
        when(userRoleRepository.findByUserId(any())).thenReturn(List.of());
        when(roleRepository.findAllById(any())).thenReturn(List.of());
        when(permissionRepository.findAllById(any())).thenReturn(List.of());
        when(tenantRepository.findById(any())).thenReturn(Optional.empty());
    }

    @Test
    void marksBuiltInAccountsAsProtected() {
        SysUser internal = user("internal-id", "runtime_service_account");
        SysUser admin = user("admin-id", "admin");

        EnterpriseAdminService.UserView internalView = service.toUserView(internal);
        EnterpriseAdminService.UserView adminView = service.toUserView(admin);

        assertThat(internalView.protectedAccount()).isTrue();
        assertThat(adminView.protectedAccount()).isTrue();
    }

    @Test
    void rejectsDirectDeletionOfConfiguredInternalAccount() {
        SysUser internal = user("internal-id", "runtime_service_account");
        when(userRepository.findById("internal-id")).thenReturn(Optional.of(internal));

        assertThatThrownBy(() -> service.delete("user", "internal-id"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("built-in user cannot be deleted");
        verify(userRoleRepository, never()).deleteByUserId("internal-id");
        verify(userRepository, never()).deleteById("internal-id");
    }

    @Test
    void upgradesLegacyPlaintextPasswordAfterSuccessfulLogin() {
        SysUser legacy = user("legacy-id", "legacy-user");
        legacy.setPasswordHash("legacy-password");
        when(userRepository.findByUsername("legacy-user")).thenReturn(Optional.of(legacy));

        var tenant = new com.chatchat.enterprise.entity.identity.SysTenant();
        tenant.setStatus("enabled");
        when(tenantRepository.findById(legacy.getTenantId())).thenReturn(Optional.of(tenant));
        service.login("legacy-user", "legacy-password");

        assertThat(legacy.getPasswordHash()).isNotEqualTo("legacy-password");
        assertThat(PasswordHashCodec.matches("legacy-password", legacy.getPasswordHash())).isTrue();
    }

    private SysUser user(String id, String username) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setTenantId("tenant-id");
        user.setUsername(username);
        user.setDisplayName(username);
        user.setStatus("enabled");
        return user;
    }
}
