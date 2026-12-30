package com.surprising.gateway.provider.auth.utils;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.net.*;
import java.util.List;
import java.util.function.Function;

public final class ClientIpResolver {
    private static final List<String> CLIENT_IP_HEADERS =
            List.of(
                    "CF-Connecting-IP",
                    "True-Client-IP",
                    "Fastly-Client-IP",
                    "X-Azure-ClientIP",
                    "CloudFront-Viewer-Address");
    private static final List<String> FALLBACK_CLIENT_IP_HEADERS =
            List.of("X-Real-IP", "X-Client-IP");
    private final GatewayProperties properties;

    public ClientIpResolver(GatewayProperties properties) {
        this.properties = properties;
    }

    public String resolve(HttpServletRequest request) {
        return request == null ? null : resolve(request.getRemoteAddr(), request::getHeader);
    }

    public String resolve(String rawRemoteAddr, Function<String, String> headerLookup) {
        String remote = literalValue(rawRemoteAddr);
        if (remote == null) return rawRemoteAddr;
        List<String> trusted = properties.getSecurity().getTrustedProxyIpAllowlist();
        boolean implicitPrivateProxy = Guards.isEmpty(trusted) && isPrivateOrLoopback(remote);
        if (!implicitPrivateProxy && !isAllowed(remote, trusted)) return remote;
        for (String h : CLIENT_IP_HEADERS) {
            String ip = directHeaderIp(headerLookup.apply(h), h);
            if (ip != null) return ip;
        }
        String forwarded =
                forwardedChainClientIp(
                        headerLookup.apply("X-Forwarded-For"),
                        remote,
                        trusted,
                        implicitPrivateProxy);
        if (forwarded != null) return forwarded;
        for (String h : FALLBACK_CLIENT_IP_HEADERS) {
            String ip = literalValue(headerLookup.apply(h));
            if (ip != null) return ip;
        }
        return remote;
    }

    private String forwardedChainClientIp(
            String forwarded, String remote, List<String> trusted, boolean implicitPrivateProxy) {
        if (Guards.isBlank(forwarded)) return null;
        String current = remote;
        String[] chain = forwarded.split(",", -1);
        for (int i = chain.length - 1; i >= 0; i--) {
            boolean trustedHop =
                    implicitPrivateProxy
                            ? isPrivateOrLoopback(current)
                            : isAllowed(current, trusted);
            if (!trustedHop) return current;
            String candidate = literalValue(chain[i]);
            if (candidate == null) return null;
            current = candidate;
        }
        return current;
    }

    public boolean isPrivateOrLoopback(String ip) {
        InetAddress addr = parseLiteral(ip);
        if (addr == null) return false;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            return b0 == 100 && b1 >= 64 && b1 <= 127;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xFF;
            return (b0 & 0xFE) == 0xFC;
        }
        return false;
    }

    private String directHeaderIp(String value, String header) {
        if (Guards.isBlank(value)) return null;
        String c = value.trim();
        if ("CloudFront-Viewer-Address".equalsIgnoreCase(header)) {
            int end =
                    c.startsWith("[")
                            ? c.indexOf(']')
                            : (c.indexOf(':') == c.lastIndexOf(':') ? c.lastIndexOf(':') : -1);
            if (end > 0) c = c.substring(c.startsWith("[") ? 1 : 0, end);
        }
        return literalValue(c);
    }

    public boolean isAllowed(String clientIp, List<String> allowlist) {
        if (Guards.isEmpty(allowlist)) return false;
        InetAddress client = parseLiteral(clientIp);
        if (client == null) return false;
        byte[] clientBytes = client.getAddress();
        for (String rule : allowlist) {
            if (matchesRule(clientBytes, parseRule(rule))) return true;
        }
        return false;
    }

    public boolean isValidRule(String rule) {
        return parseRule(rule) != null;
    }

    private record Cidr(byte[] bytes, int prefix) {}

    private Cidr parseRule(String rule) {
        if (Guards.isBlank(rule)) return null;
        String trimmed = rule.trim();
        int slash = trimmed.indexOf('/');
        if (slash < 0) {
            InetAddress net = parseLiteral(trimmed);
            return net == null ? null : new Cidr(net.getAddress(), net.getAddress().length * 8);
        }
        if (trimmed.indexOf('/', slash + 1) >= 0) return null;
        InetAddress net = parseLiteral(trimmed.substring(0, slash));
        if (net == null) return null;
        byte[] bytes = net.getAddress();
        try {
            int prefix = Integer.parseInt(trimmed.substring(slash + 1));
            return prefix >= 0 && prefix <= bytes.length * 8 ? new Cidr(bytes, prefix) : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private boolean matchesRule(byte[] clientBytes, Cidr cidr) {
        if (cidr == null || clientBytes.length != cidr.bytes.length) return false;
        int fullBytes = cidr.prefix / 8, rem = cidr.prefix % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (clientBytes[i] != cidr.bytes[i]) return false;
        }
        if (rem == 0) return true;
        int mask = 0xFF << (8 - rem);
        return (clientBytes[fullBytes] & mask) == (cidr.bytes[fullBytes] & mask);
    }

    private String literalValue(String value) {
        return parseLiteral(value) == null ? null : value.trim();
    }

    private InetAddress parseLiteral(String value) {
        if (Guards.isBlank(value)) return null;
        String c = value.trim();
        try {
            if (c.indexOf(':') >= 0) {
                for (int i = 0; i < c.length(); i++) {
                    char ch = c.charAt(i);
                    if (!((ch >= '0' && ch <= '9')
                            || (ch >= 'a' && ch <= 'f')
                            || (ch >= 'A' && ch <= 'F')
                            || ch == ':'
                            || ch == '.')) {
                        return null;
                    }
                }
                return InetAddress.getByName(c);
            }
            byte[] ipv4 = parseIpv4Bytes(c);
            return ipv4 == null ? null : InetAddress.getByAddress(ipv4);
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    private static byte[] parseIpv4Bytes(String s) {
        int len = s.length();
        if (len < 7 || len > 15) return null;
        byte[] out = new byte[4];
        int octet = 0, digits = 0, part = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (++digits > 3 || (octet = octet * 10 + (c - '0')) > 255) return null;
            } else if (c == '.' && digits > 0 && part < 3) {
                out[part++] = (byte) octet;
                octet = 0;
                digits = 0;
            } else {
                return null;
            }
        }
        if (digits == 0 || part != 3) return null;
        out[3] = (byte) octet;
        return out;
    }
}
