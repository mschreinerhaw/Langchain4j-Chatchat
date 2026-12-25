package com.chatchat.mcpserver.admin;

import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/auth")
public class AdminAuthController {

    private final AdminAuthService authService;
    private final AdminLoginAuditService loginAuditService;
    private final AdminMenuAccessService menuAccess;
    private final AdminCaptcha captcha;

    @GetMapping("/captcha")
    public ApiResponse<AdminCaptcha.Challenge> challenge(jakarta.servlet.http.HttpServletResponse response)
            throws java.io.IOException {
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(captcha.issue());
    }

    /**
     * Performs the login operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @PostMapping("/login")
    public ApiResponse<AdminAuthService.LoginResult> login(HttpServletRequest servletRequest, @RequestBody LoginRequest request) {
        String username = request == null ? null : request.username();
        try {
            String password = request == null ? null : request.password();
            // Existing control-plane clients authenticate with the configured service secret.
            if (!authService.matchesInternalAccount(username, password)) {
                captcha.verify(request == null ? null : request.captchaId(), request == null ? null : request.captcha());
            }
            AdminAuthService.LoginResult result = authService.login(username, password);
            loginAuditService.recordSuccess(username, servletRequest);
            return ApiResponse.success(result, "Login success");
        } catch (RuntimeException ex) {
            loginAuditService.recordFailure(username, ex.getMessage(), servletRequest);
            throw ex;
        }
    }

    /**
     * Performs the logout operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @PostMapping("/logout")
    public ApiResponse<Map<String, Object>> logout(HttpServletRequest request) {
        authService.logout(resolveBearerToken(request));
        return ApiResponse.success(Map.of("loggedOut", true), "Logout success");
    }

    /**
     * Performs the me operation.
     *
     * @param request the request value
     * @return the operation result
     */
    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me(HttpServletRequest request) {
        String username = authService.username(resolveBearerToken(request));
        return ApiResponse.success(Map.of(
            "authenticated", username != null,
            "username", username == null ? "" : username,
            "admin", menuAccess.superAdmin(request),
            "menuKeys", menuAccess.keys(request)
        ));
    }

    /**
     * Changes the administrator password.
     *
     * @param request the servlet request
     * @param payload the password change payload
     * @return the operation result
     */
    @PostMapping("/password")
    public ApiResponse<Map<String, Object>> changePassword(HttpServletRequest request, @RequestBody ChangePasswordRequest payload) {
        authService.changePassword(resolveBearerToken(request), payload.currentPassword(), payload.newPassword());
        return ApiResponse.success(Map.of("changed", true, "requiresLogin", true), "密码已修改");
    }

    /**
     * Resolves the bearer token.
     *
     * @param request the request value
     * @return the resolved bearer token
     */
    private String resolveBearerToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        String prefix = "Bearer ";
        if (!authorization.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        return authorization.substring(prefix.length()).trim();
    }

    public record LoginRequest(String username, String password, String captchaId, String captcha) {
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
    }
}
