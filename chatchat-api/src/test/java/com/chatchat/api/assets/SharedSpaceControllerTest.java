package com.chatchat.api.assets;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedSpaceControllerTest {
    @Test void bucketEndpointsRejectAnUnverifiedManagerBeforeStorage() {
        var identity=mock(ObjectAccessService.class);
        var users=mock(EnterpriseAdminService.class);
        var silo=mock(SiloAssetBlobStore.class);
        var controller=new SharedSpaceController(mock(SharedSpaceService.class),identity,users,silo,new AssetStorageProperties());
        var request=new MockHttpServletRequest();
        when(identity.tenant(request)).thenReturn("company");
        when(identity.user(request)).thenReturn("operator");
        when(users.hasPermission("operator",SharedSpaceService.MANAGE)).thenReturn(true);
        var change=new SiloBucketFiles.Change("test.txt","0".repeat(32),"next.txt");
        assertThatThrownBy(()->controller.objects(request,"","",20)).hasMessageContaining("403");
        assertThatThrownBy(()->controller.object(request,change.path(),change.etag())).hasMessageContaining("403");
        assertThatThrownBy(()->controller.uploadObject(request,"test.txt","",null)).hasMessageContaining("403");
        assertThatThrownBy(()->controller.folder(request,change)).hasMessageContaining("403");
        assertThatThrownBy(()->controller.rename(request,change)).hasMessageContaining("403");
        assertThatThrownBy(()->controller.remove(request,change)).hasMessageContaining("403");
        verifyNoInteractions(silo);
    }
    @Test
    void delegatedQuotaManagementRequiresAnActivePlatformAdminInTheSameTenant() {
        var identity = mock(ObjectAccessService.class);
        var users = mock(EnterpriseAdminService.class);
        var spaces = mock(SharedSpaceService.class);
        var silo = mock(SiloAssetBlobStore.class);
        var controller = new SharedSpaceController(spaces,identity,users,silo,new AssetStorageProperties());
        var request = new MockHttpServletRequest();
        var actor = mock(EnterpriseAdminService.UserView.class);
        request.setAttribute(ApiAuthenticationFilter.AUTHENTICATION_TYPE, "session");
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW, actor);
        when(identity.user(request)).thenReturn("operator");
        when(identity.tenant(request)).thenReturn("company");
        when(actor.id()).thenReturn("operator");
        when(actor.tenantId()).thenReturn("company");
        when(actor.status()).thenReturn("enabled");
        when(users.hasPermission("operator",SharedSpaceService.MANAGE)).thenReturn(true);
        when(users.getUserView("operator")).thenReturn(actor);
        var limit = new SharedSpaceController.Quota(3L << 30);
        assertThatThrownBy(() -> controller.setPersonalQuota(request,"operator",limit)).hasMessageContaining("403");
        when(users.isPlatformSuperAdmin(actor)).thenReturn(true);
        assertThat(controller.access(request).getData().platformAdmin()).isTrue();
        controller.setPersonalQuota(request,"operator",limit);
        verify(spaces).personalQuota("company","operator",3L << 30);
        var other = mock(EnterpriseAdminService.UserView.class);
        when(users.getUserView("outside")).thenReturn(other);
        when(other.tenantId()).thenReturn("other");
        assertThatThrownBy(() -> controller.setPersonalQuota(request,"outside",limit)).hasMessageContaining("404");
        request.setAttribute(ApiAuthenticationFilter.AUTHENTICATION_TYPE, "open_page");
        assertThatThrownBy(() -> controller.setPersonalQuota(request,"operator",limit)).hasMessageContaining("403");
        verifyNoMoreInteractions(spaces);
        verifyNoInteractions(silo);
    }

    @Test
    void doesNotTrustAnUnverifiedForwardedHttpsHeader() {
        var identity = mock(ObjectAccessService.class);
        var users = mock(EnterpriseAdminService.class);
        var silo = mock(SiloAssetBlobStore.class);
        var controller = new SharedSpaceController(mock(SharedSpaceService.class),identity,users,silo,new AssetStorageProperties());
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("172.18.0.20");
        request.setServerName("runtime.example.test");
        request.addHeader("X-Forwarded-Proto", "https");
        when(identity.user(request)).thenReturn("alice");
        when(identity.tenant(request)).thenReturn("company");
        when(users.hasPermission("alice",SharedSpaceService.MANAGE)).thenReturn(true);
        assertThatThrownBy(() -> controller.login(request,new SharedSpaceController.Credentials("root","test")))
            .hasMessageContaining("请通过 HTTPS 登录 Silo 管理员账户");
        verifyNoInteractions(silo);
    }

    @Test
    void storageAdministratorElevationIsBoundToTheAuthorizedEnterpriseLogin() {
        var spaces = mock(SharedSpaceService.class);
        var identity = mock(ObjectAccessService.class);
        var users = mock(EnterpriseAdminService.class);
        var silo = mock(SiloAssetBlobStore.class);
        var settings = new AssetStorageProperties();
        settings.setAdminAccessKeyFile("/private/admin");
        settings.setAdminSecretKeyFile("/private/password");
        var controller = new SharedSpaceController(spaces,identity,users,silo,settings);
        var request = new MockHttpServletRequest();
        request.setSecure(true);
        request.addHeader("Authorization","Bearer app-session-one");
        when(identity.user(request)).thenReturn("alice");
        when(identity.tenant(request)).thenReturn("company");
        when(users.hasPermission("alice",SharedSpaceService.MANAGE)).thenReturn(true);
        var definition = new SharedSpaceController.Definition("Finance",100000000,false);
        assertThatThrownBy(() -> controller.create(request,definition)).hasMessageContaining("403");
        when(silo.verifyAdministrator(settings,"root","test-credential")).thenReturn(true);
        controller.login(request,new SharedSpaceController.Credentials("root","test-credential"));
        controller.create(request,definition);
        verify(spaces).create("company","Finance",100000000);
        request.removeHeader("Authorization");
        request.addHeader("Authorization","Bearer app-session-two");
        assertThatThrownBy(() -> controller.create(request,definition)).hasMessageContaining("403");
        when(users.hasPermission("alice",SharedSpaceService.MANAGE)).thenReturn(false);
        assertThatThrownBy(() -> controller.login(request,new SharedSpaceController.Credentials("root","test-credential")))
            .hasMessageContaining("403");
        verify(silo,times(1)).verifyAdministrator(settings,"root","test-credential");
    }
}
