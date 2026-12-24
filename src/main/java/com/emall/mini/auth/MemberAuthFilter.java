package com.emall.mini.auth;

import java.io.IOException;

import com.emall.api.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class MemberAuthFilter extends OncePerRequestFilter {

    private final MemberToken tokens;

    public MemberAuthFilter(MemberToken tokens) {
        this.tokens = tokens;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/c/")) {
            filterChain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                request.setAttribute(MemberContext.ATTR, tokens.parse(header.substring(7).trim()));
            } catch (ApiException exception) {
                if (requiresLogin(path)) {
                    write(response, exception.status(), exception.getMessage());
                    return;
                }
            }
        }
        if (requiresLogin(path) && !(request.getAttribute(MemberContext.ATTR) instanceof Long)) {
            write(response, 401, "请先登录");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean requiresLogin(String path) {
        return path.startsWith("/api/c/cart")
                || path.startsWith("/api/c/orders")
                || path.startsWith("/api/c/me")
                || path.startsWith("/api/c/points")
                || path.startsWith("/api/c/uploads")
                || path.startsWith("/api/c/addresses")
                || path.startsWith("/api/c/reviews")
                || path.startsWith("/api/c/advisor/profile")
                || path.startsWith("/api/c/reports")
                || path.startsWith("/api/c/family")
                || path.startsWith("/api/c/share-offers")
                || path.startsWith("/api/c/after-sale-reasons");
    }

    private static void write(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        String escaped = message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.getWriter().write("{\"code\":-1,\"data\":null,\"message\":\"" + escaped + "\"}");
    }
}
