package com.chatchat.api.enterprise;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.chatchat.enterprise.service.EnterpriseAdminService.UserView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@RestController
@RequiredArgsConstructor
public class OpenPageController {
    private final OpenPageService pages;
    private final EnterpriseAdminService identities;

    @GetMapping(value = "/embed/{code}", produces = MediaType.TEXT_HTML_VALUE)
    public String frame(@PathVariable("code") String code, HttpServletResponse response) throws IOException {
        noStore(response);
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'");
        var page = pages.publicPage(code);
        if (page == null) {
            response.setHeader("X-Frame-Options", "DENY");
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "开放页面不可用");
        }
        response.setHeader("Content-Security-Policy", "frame-ancestors " + page.portalOrigin());
        String html = new ClassPathResource("static/index.html").getContentAsString(StandardCharsets.UTF_8);
        return html.replace("src=\"./", "src=\"/").replace("href=\"./", "href=\"/");
    }

    @GetMapping("/api/v1/open-pages/options/{code}")
    public ApiResponse<?> options(@PathVariable("code") String code, HttpServletResponse response) {
        noStore(response);
        var page = pages.publicPage(code);
        if (page == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "开放页面不可用");
        return ApiResponse.success(page);
    }

    @PostMapping(value = "/api/v1/open-pages/token", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> issue(@RequestBody Credential input, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        if (request.getHeader("Origin") != null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请从门户后端申请访问凭证");
        return ApiResponse.success(pages.issue(input.appId(), input.appSecret(), input.resumeToken()));
    }

    @GetMapping("/api/v1/open-pages/session")
    public ApiResponse<?> session(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        var access = scope(request);
        return ApiResponse.success(new SessionView(access.code(), access.settings().workspace(), access.settings().page(),
            access.user(), access.expiresAt()));
    }

    @PostMapping("/api/v1/open-pages/logout")
    public ApiResponse<?> logout(HttpServletRequest request, HttpServletResponse response,
                                @RequestHeader("Authorization") String header,
                                @RequestParam(name = "preserveHistory", defaultValue = "false") boolean preserveHistory) {
        noStore(response);
        scope(request);
        if (header.startsWith("Bearer ")) pages.revoke(header.substring(7).trim(), preserveHistory);
        return ApiResponse.success(null);
    }

    @GetMapping("/api/v1/enterprise/open-pages")
    public ApiResponse<?> list(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        admin(request);
        return ApiResponse.success(pages.list());
    }

    @GetMapping("/api/v1/enterprise/open-pages/permissions")
    public ApiResponse<?> permissions(HttpServletRequest request) {
        admin(request);
        return ApiResponse.success(OpenPageService.permissionOptions());
    }

    @PostMapping("/api/v1/enterprise/open-pages")
    public ApiResponse<?> create(@RequestBody Create input, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        admin(request);
        return ApiResponse.success(pages.create(input.code(), input.settings()));
    }

    @PutMapping("/api/v1/enterprise/open-pages/{code}")
    public ApiResponse<?> update(@PathVariable("code") String code, @RequestBody Update input, HttpServletRequest request) {
        admin(request);
        return ApiResponse.success(pages.update(code, input.revision(), input.settings()));
    }

    @DeleteMapping("/api/v1/enterprise/open-pages/{code}")
    public ApiResponse<?> delete(@PathVariable("code") String code, @RequestParam("appId") String appId,
                                 @RequestParam("revision") long revision, HttpServletRequest request) {
        admin(request);
        pages.delete(code, appId, revision);
        return ApiResponse.success(true);
    }

    @PostMapping("/api/v1/enterprise/open-pages/{code}/disable")
    public ApiResponse<?> disable(@PathVariable("code") String code, @RequestBody Revision input, HttpServletRequest request) {
        admin(request);
        return ApiResponse.success(pages.disable(code, input.revision()));
    }

    @PostMapping("/api/v1/enterprise/open-pages/{code}/reset-secret")
    public ApiResponse<?> reset(@PathVariable("code") String code, @RequestBody Revision input,
                               HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        admin(request);
        return ApiResponse.success(pages.reset(code, input.revision()));
    }

    private void admin(HttpServletRequest request) {
        if (!(request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW) instanceof UserView actor)
            || !actor.permissionCodes().contains("system:admin:operate") || !identities.isPlatformSuperAdmin(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅平台管理员可管理开放应用");
        }
    }

    private static OpenPageService.Access scope(HttpServletRequest request) {
        if (request.getAttribute(OpenPageService.REQUEST_SCOPE) instanceof OpenPageService.Access access) return access;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要开放应用会话");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    public record Credential(String appId, String appSecret, String resumeToken) {
        @Override public String toString() { return "OpenPageCredential"; }
    }
    public record Create(String code, OpenPageService.Settings settings) {}
    public record Update(long revision, OpenPageService.Settings settings) {}
    public record Revision(long revision) {}
    public record SessionView(String code, String workspace, String page, UserView user, java.time.Instant expiresAt) {}
}
