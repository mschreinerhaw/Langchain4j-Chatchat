package com.chatchat.api.assets;

import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedSpaceControllerTest {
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
