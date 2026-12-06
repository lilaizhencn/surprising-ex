package com.surprising.gateway.provider.interceptor;

import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.service.AuthService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class AdminPermissionFilter extends OncePerRequestFilter {
    private static final String ADMIN_PREFIX = "/api/v1/admin/";
    private static final String ADMIN_GATEWAY_PREFIX = "/api/v1/admin/gateway/";
    private static final Pattern C2C_PAY_ACCOUNT = Pattern.compile("/c2c/payment-accounts/[^/]+");
    private static final Pattern C2C_ORDER_PAYMENT = Pattern.compile("/c2c/orders/[^/]+/payment");
    private static final Pattern C2C_ORDER_CHAT = Pattern.compile("/c2c/orders/[^/]+/chat(?:/.*)?");
    private static final Pattern C2C_APPEAL_DECISION =
            Pattern.compile("/c2c/appeals/[^/]+/decision");
    private static final Pattern C2C_AD_CLOSE = Pattern.compile("/c2c/ads/[^/]+/close");
    private final AuthService authService;

    public AdminPermissionFilter(AuthService authService) {
        this.authService = authService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String permission = permissionCode(request);
        if (permission == null) {
            filterChain.doFilter(request, response);
            return;
        }
        if (permission.startsWith("admin.unmapped.")) {
            GatewaySecurityErrors.write(response, 403, "ACCESS_DENIED");
            return;
        }
        try {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null
                    && authentication.isAuthenticated()
                    && authentication.getPrincipal() instanceof JwtPrincipal principal) {
                authService.requireAdminPermission(
                        principal.userId(), principal.roles(), permission);
            } else {
                authService.requireAdminPermission(
                        request.getHeader(HttpHeaders.AUTHORIZATION), permission);
            }
        } catch (IllegalArgumentException ex) {
            GatewaySecurityErrors.write(response, 401, "UNAUTHENTICATED");
            return;
        } catch (IllegalStateException ex) {
            GatewaySecurityErrors.write(response, 403, "ACCESS_DENIED");
            return;
        }
        filterChain.doFilter(request, response);
    }

    String permissionCode(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !(uri.equals("/api/v1/admin") || uri.startsWith(ADMIN_PREFIX))) {
            return null;
        }
        if (uri.startsWith(ADMIN_GATEWAY_PREFIX)) {
            return null;
        }
        HttpMethod method = HttpMethod.valueOf(request.getMethod());
        if (HttpMethod.OPTIONS.equals(method)) {
            return null;
        }
        boolean read = HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method);
        String path = uri.substring("/api/v1/admin".length()).toLowerCase(Locale.ROOT);
        if (path.equals("/c2c") || path.startsWith("/c2c/")) {
            if (read
                    && (C2C_PAY_ACCOUNT.matcher(path).matches()
                            || C2C_ORDER_PAYMENT.matcher(path).matches()
                            || C2C_ORDER_CHAT.matcher(path).matches())) {
                return "admin.c2c.sensitive.read";
            }
            if (!read
                    && (C2C_APPEAL_DECISION.matcher(path).matches()
                            || C2C_AD_CLOSE.matcher(path).matches())) {
                return "admin.c2c.resolve";
            }
            return "admin.c2c." + (read ? "read" : "write");
        }
        if (path.startsWith("/product-lines")) {
            return "admin.gateway.instrument-admin." + (read ? "read" : "write");
        }
        if (path.startsWith("/users")
                || path.startsWith("/sessions")
                || path.startsWith("/sub-accounts")) {
            return "admin.users." + (read ? "read" : "write");
        }
        if (path.startsWith("/audit")) {
            return "admin.audit.read";
        }
        if (path.startsWith("/approvals")) {
            return "admin.approvals." + (read ? "read" : "write");
        }
        if (path.startsWith("/system")) {
            return "admin.system.read";
        }
        if (path.startsWith("/security/mfa")) {
            return "admin.security.mfa";
        }
        if ((path.equals("/assets")
                || path.startsWith("/assets/")
                || path.startsWith("/wallet/withdrawals")))
            return "admin.wallet." + (read ? "read" : "write");
        if (path.startsWith("/support")) {
            return "admin.support." + (read ? "read" : "write");
        }
        if (path.equals("/content/media") && !read) return "admin.content.media.write";
        if (path.equals("/legal") || path.startsWith("/legal/")) {
            if (path.endsWith("/publish") || path.endsWith("/withdraw"))
                return "admin.legal.publish";
            return "admin.legal." + (read ? "read" : "write");
        }
        if (path.equals("/telegram/broadcasts") || path.startsWith("/telegram/broadcasts/")) {
            return "admin.telegram.broadcast";
        }
        if (path.startsWith("/announcements")) {
            if (path.endsWith("/publish") || path.endsWith("/withdraw")) {
                return "admin.announcements.publish";
            }
            return "admin.announcements." + (read ? "read" : "write");
        }
        if (path.startsWith("/compliance")) {
            return "admin.compliance." + (read ? "read" : "write");
        }
        if (path.startsWith("/roles") || path.startsWith("/permissions")) {
            return "admin.permissions." + (read ? "read" : "write");
        }
        if (path.equals("/affiliate") || path.startsWith("/affiliate/")) {
            return "admin.affiliate." + (read ? "read" : "write");
        }
        for (String prefix :
                new String[] {
                    "/adl",
                    "/funding",
                    "/market-maker",
                    "/risk",
                    "/risk-admin",
                    "/liquidations",
                    "/liquidation-admin",
                    "/insurance-admin",
                    "/instrument-admin",
                    "/order-admin",
                    "/account-admin",
                    "/fee-admin",
                    "/fees",
                    "/lifecycle",
                    "/maintenance",
                    "/alerts",
                    "/exports",
                    "/queries",
                    "/trading",
                    "/accounts",
                    "/instruments",
                    "/orders",
                    "/reports",
                    "/market",
                    "/websocket"
                }) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return "admin.gateway." + prefix.substring(1) + "." + (read ? "read" : "write");
            }
        }
        return "admin.unmapped." + (read ? "read" : "write");
    }
}
