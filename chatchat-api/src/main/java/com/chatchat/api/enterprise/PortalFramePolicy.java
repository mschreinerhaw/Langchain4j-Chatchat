package com.chatchat.api.enterprise;

import com.chatchat.enterprise.auth.ExternalLoginService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
public class PortalFramePolicy extends OncePerRequestFilter {
    private final ExternalLoginService login;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return !path.isEmpty() && !"/".equals(path) && !"/index.html".equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setHeader("Cache-Control", "no-store, max-age=0");
        response.setHeader("Content-Security-Policy", "frame-ancestors 'self'");
        String origin = null;
        String[] mode = request.getParameterValues("embed");
        String[] provider = request.getParameterValues("externalProvider");
        if (mode != null && mode.length == 1 && "iframe".equals(mode[0]) && provider != null && provider.length == 1) {
            origin = login.iframeOrigin(provider[0]);
        }
        if (origin == null) {
            response.setHeader("X-Frame-Options", "SAMEORIGIN");
        } else {
            response.setHeader("Content-Security-Policy", "frame-ancestors 'self' " + origin);
        }
        chain.doFilter(request, response);
    }
}
