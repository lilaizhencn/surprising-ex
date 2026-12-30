package com.surprising.gateway.provider.auth.support;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.utils.ClientIpResolver;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.service.GatewayRequestLimits;
import com.surprising.gateway.provider.support.GatewayLimitRequestBinding;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Servlet到鉴权原生元数据的协议边界；沿用Spring上下文和既有可信代理规则。 */
@Component
public class AuthClientMetadataBinding {
    private static final String CHARGED = AuthClientMetadataBinding.class.getName() + ".charged";
    private static final String BEARER = AuthClientMetadataBinding.class.getName() + ".bearer";

    private record VerifiedBearer(String authorization, JwtPrincipal principal) {}

    private final ClientIpResolver clientIpResolver;
    private final GatewayRequestLimits limits;
    private final GatewayLimitRequestBinding limitRequests;

    public AuthClientMetadataBinding(
            GatewayProperties properties,
            GatewayRequestLimits limits,
            GatewayLimitRequestBinding limitRequests) {
        this.clientIpResolver = new ClientIpResolver(properties);
        this.limits = limits;
        this.limitRequests = limitRequests;
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes s
                ? s.getRequest()
                : null;
    }

    public JwtPrincipal cachedBearer(String authorization) {
        HttpServletRequest req = currentRequest();
        return req != null
                        && req.getAttribute(BEARER) instanceof VerifiedBearer c
                        && c.authorization().equals(authorization)
                ? c.principal()
                : null;
    }

    public void cacheBearer(String authorization, JwtPrincipal principal) {
        HttpServletRequest req = currentRequest();
        if (req != null) req.setAttribute(BEARER, new VerifiedBearer(authorization, principal));
    }

    public AuthClientMetadata bind(HttpServletRequest request) {
        return new AuthClientMetadata(
                request == null ? null : buildUserAgent(request),
                truncate(clientIpResolver.resolve(request), 80),
                deviceId(request),
                LegalAcceptanceHeader.parse(request.getHeader(LegalAcceptanceHeader.NAME)),
                "admin".equals(request.getHeader("X-Auth-Client")));
    }

    private static String buildUserAgent(HttpServletRequest request) {
        String rawUa = request.getHeader("User-Agent");
        String deviceName = sanitizeDeviceName(request.getHeader("X-Device-Name"));
        if (deviceName == null) {
            return truncate(rawUa, 300);
        }
        String combined =
                Guards.isBlank(rawUa) ? "[" + deviceName + "]" : "[" + deviceName + "] " + rawUa.trim();
        return truncate(combined, 300);
    }

    private static String sanitizeDeviceName(String raw) {
        if (Guards.isBlank(raw)) return null;
        String cleaned =
                raw.replaceAll("[\\p{Cntrl}\\[\\]]+", " ")
                        .replaceAll("\\s{2,}", " ")
                        .trim();
        if (cleaned.isEmpty()) return null;
        return cleaned.length() <= 80 ? cleaned : cleaned.substring(0, 80);
    }

    public AuthClientMetadata current() {
        HttpServletRequest req = currentRequest();
        return req == null
                ? null
                : new AuthClientMetadata(
                        null, truncate(clientIpResolver.resolve(req), 80), null, List.of(), false);
    }

    public void authenticated(long userId, String apiKey) {
        HttpServletRequest req = currentRequest();
        if (req == null || req.getAttribute(GatewayLimitRequestBinding.ACTIVE) == null) return;
        Object charged = req.getAttribute(CHARGED);
        if (charged != null) {
            Guards.rejectStateIf(
                    !charged.equals(userId), "request authentication identity changed");
            return;
        }
        var policy = limitRequests.bind(req);
        limits.checkUser(userId, apiKey, policy.group(), policy.product(), policy.cost());
        req.setAttribute(CHARGED, userId);
    }

    public void loginAttempt(String identifier) {
        HttpServletRequest req = currentRequest();
        if (req != null && req.getAttribute(GatewayLimitRequestBinding.ACTIVE) != null)
            limits.checkLoginAccount(identifier);
    }

    private static String deviceId(HttpServletRequest request) {
        String raw = request == null ? null : request.getHeader("X-Device-Id");
        if (raw == null) return null;
        String value = raw.trim();
        try {
            String canonical = UUID.fromString(value).toString();
            Guards.rejectIf(!canonical.equalsIgnoreCase(value), "invalid device ID");
            return canonical;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("invalid device ID", ex);
        }
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
