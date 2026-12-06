package com.surprising.gateway.provider.auth.support;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import jakarta.servlet.http.*;
import java.time.Duration;
import java.util.List;
import org.springframework.http.ResponseCookie;

/** 浏览器登录令牌 Cookie：Web 和后台各用一个 Cookie 名，由请求头 X-Auth-Client（web / admin）区分。 */
public final class BrowserSessionCookies {
    public static final String CLIENT_HEADER = "X-Auth-Client";
    public static final List<String> CLIENTS = List.of("web", "admin");

    private BrowserSessionCookies() {}

    public static String client(HttpServletRequest request) {
        String client = request.getHeader(CLIENT_HEADER);
        return client != null && CLIENTS.contains(client) ? client : null;
    }

    public static String sessionCookieName(String client) {
        return "surprising-" + client + "-session";
    }

    public static String csrfCookieName(String client) {
        return "surprising-" + client + "-csrf";
    }

    public static String sessionToken(HttpServletRequest request) {
        String client = client(request);
        return client == null ? null : findCookie(request.getCookies(), sessionCookieName(client));
    }

    public static String anySessionToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (String client : CLIENTS) {
            String val = findCookie(cookies, sessionCookieName(client));
            if (val != null) return val;
        }
        return null;
    }

    public static String anySessionToken(String cookieHeader) {
        if (Guards.isBlank(cookieHeader)) return null;
        var decoded = ServerCookieDecoder.LAX.decode(cookieHeader);
        for (String client : CLIENTS) {
            String name = sessionCookieName(client);
            for (var c : decoded) {
                if (name.equals(c.name()) && Guards.hasText(c.value())) return c.value();
            }
        }
        return null;
    }

    private static String findCookie(Cookie[] cookies, String name) {
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName()) && Guards.hasText(c.getValue())) return c.getValue();
        }
        return null;
    }

    public static ResponseCookie sessionCookie(
            GatewayProperties properties, String client, String token, Duration maxAge) {
        var b =
                ResponseCookie.from(sessionCookieName(client), token)
                        .httpOnly(true)
                        .secure(properties.getSecurity().isBrowserCookieSecure())
                        .sameSite("Lax")
                        .path("/")
                        .maxAge(maxAge);
        String domain = properties.getSecurity().getBrowserCookieDomain();
        if (Guards.hasText(domain)) b.domain(domain);
        return b.build();
    }

    public static ResponseCookie clearedSessionCookie(GatewayProperties properties, String client) {
        return sessionCookie(properties, client, "", Duration.ZERO);
    }
}
