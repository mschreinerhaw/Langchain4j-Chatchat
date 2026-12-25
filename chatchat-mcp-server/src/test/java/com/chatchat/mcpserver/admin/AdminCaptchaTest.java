package com.chatchat.mcpserver.admin;

import java.security.SecureRandom;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminCaptchaTest {
    @Test void userLoginRequiresOneTimeChallengeAndInternalClientUsesItsCredential() throws Exception {
        var captcha = new AdminCaptcha(mock(SecureRandom.class), Clock.systemUTC());
        var auth = mock(AdminAuthService.class);
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var controller = new AdminAuthController(auth, mock(AdminLoginAuditService.class),
            mock(AdminMenuAccessService.class), captcha);
        var noCode = new AdminAuthController.LoginRequest("person", "test", null, null);
        assertThrows(IllegalArgumentException.class, () -> controller.login(request, noCode));
        verify(auth, never()).login(any(), any());

        var code = new AdminAuthController.LoginRequest("person", "test", captcha.issue().id(), "AAAA");
        controller.login(request, code);
        assertThrows(IllegalArgumentException.class, () -> controller.login(request, code));
        verify(auth).login("person", "test");

        when(auth.matchesInternalAccount("service", "test-secret")).thenReturn(true);
        controller.login(request, new AdminAuthController.LoginRequest("service", "test-secret", null, null));
        verify(auth).login("service", "test-secret");
        assertThrows(IllegalArgumentException.class, () -> controller.login(request,
            new AdminAuthController.LoginRequest("service", "wrong", null, null)));
    }

    @Test void expiresAndConsumesEvenIncorrectAttempts() throws Exception {
        var clock = mock(Clock.class);
        var service = new AdminCaptcha(mock(SecureRandom.class),clock);
        var first = service.issue();
        assertTrue(first.image().startsWith("data:image/png;base64,"));
        service.verify(first.id(), "aaaa");
        assertThrows(IllegalArgumentException.class, () -> service.verify(first.id(),"AAAA"));
        String second = service.issue().id();
        assertThrows(IllegalArgumentException.class, () -> service.verify(second, "BBBB"));
        assertThrows(IllegalArgumentException.class, () -> service.verify(second, "AAAA"));
        String third = service.issue().id();
        when(clock.millis()).thenReturn(120000L);
        assertThrows(IllegalArgumentException.class, () -> service.verify(third, "AAAA"));
        assertThrows(IllegalArgumentException.class, () -> service.verify(null, null));
    }
}
