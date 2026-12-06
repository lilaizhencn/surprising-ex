package com.surprising.gateway.provider.auth.support;

import com.surprising.gateway.provider.auth.model.AuthModels.ApiKeyAuthenticationRequest;
import com.surprising.gateway.provider.auth.utils.*;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** API Key管理格式及Binance签名原始字节绑定，不访问账号或密钥仓储。 */
public final class ApiKeyRequestBinding {
    private static final Pattern API_KEY_PATTERN = Pattern.compile("sx_[A-Za-z0-9_-]{20,80}");
    private static final Set<String> PERMISSIONS = Set.of("READ", "TRADE", "WITHDRAW");
    private final ClientIpResolver addresses;

    public ApiKeyRequestBinding(GatewayProperties properties) {
        addresses = new ClientIpResolver(properties);
    }

    public ApiKeyAuthenticationRequest bind(HttpServletRequest request, byte[] body) {
        return bind(request, body, false);
    }

    public ApiKeyAuthenticationRequest bindNative(HttpServletRequest request, byte[] body) {
        return bind(request, body, true);
    }

    private ApiKeyAuthenticationRequest bind(
            HttpServletRequest request, byte[] body, boolean nativeApi) {
        String apiKey = requireApiKey(request.getHeader(nativeApi ? "X-API-Key" : "X-MBX-APIKEY"));
        var params = formParameters(request, nativeApi ? null : body);
        long timestamp = parseLong(single(params, "timestamp"), "timestamp");
        String window = single(params, "recvWindow");
        long recvWindow = window == null ? 5_000L : parseLong(window, "recvWindow");
        Guards.rejectIf(
                recvWindow < 1L || recvWindow > 60_000L, "request timestamp is outside recvWindow");
        String signature = single(params, "signature");
        Guards.requireNonBlank(signature, "signature is required");
        String canonical;
        if (nativeApi) {
            var query = new LinkedHashMap<String, String[]>();
            params.forEach((k, v) -> query.put(k, v.toArray(String[]::new)));
            canonical =
                    ApiSignatureFormats.canonicalRequest(
                            request.getMethod(), request.getRequestURI(), query, body);
        } else {
            canonical = canonicalQuery(request, body);
        }
        return new ApiKeyAuthenticationRequest(
                apiKey, addresses.resolve(request), timestamp, recvWindow, signature, canonical);
    }

    public Map<String, List<String>> formParameters(HttpServletRequest request, byte[] body) {
        var params = new LinkedHashMap<String, List<String>>();
        addForm(params, request.getQueryString());
        if (body != null && body.length > 0) {
            String text = new String(body, StandardCharsets.UTF_8);
            if (text.stripLeading().startsWith("{"))
                throw new IllegalArgumentException(
                        "signed API requests require query or form parameters");
            addForm(params, text);
        }
        if (params.isEmpty())
            request.getParameterMap()
                    .forEach((k, v) -> params.put(k, v == null ? List.of() : List.of(v)));
        return params;
    }

    private static void addForm(Map<String, List<String>> params, String form) {
        if (Guards.isBlank(form)) return;
        for (int start = 0, len = form.length(); start < len; ) {
            int amp = form.indexOf('&', start), end = amp < 0 ? len : amp;
            if (end > start) {
                int eq = form.indexOf('=', start);
                boolean hasSep = eq >= start && eq < end;
                String key =
                        URLDecoder.decode(
                                form.substring(start, hasSep ? eq : end), StandardCharsets.UTF_8);
                String val =
                        hasSep
                                ? URLDecoder.decode(
                                        form.substring(eq + 1, end), StandardCharsets.UTF_8)
                                : "";
                params.computeIfAbsent(key, ignored -> new ArrayList<>()).add(val);
            }
            if (amp < 0) break;
            start = amp + 1;
        }
    }

    private static String single(Map<String, List<String>> params, String name) {
        var values = params.get(name);
        if (values == null) return null;
        Guards.rejectIf(values.size() != 1, () -> name + " must occur exactly once");
        return values.getFirst();
    }

    private static long parseLong(String value, String field) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " is invalid", ex);
        }
    }

    public String canonicalQuery(HttpServletRequest request) {
        return canonicalQuery(request, null);
    }

    public String canonicalQuery(HttpServletRequest request, byte[] body) {
        String qs = request.getQueryString();
        String query = Guards.isBlank(qs) ? "" : ApiSignatureFormats.canonicalQuery(qs);
        String reqBody =
                body == null || body.length == 0
                        ? ""
                        : ApiSignatureFormats.canonicalQuery(
                                new String(body, StandardCharsets.UTF_8));
        String combined = query + reqBody;
        return combined.isBlank()
                ? ApiSignatureFormats.canonicalParameters(request.getParameterMap())
                : combined;
    }

    public String label(String label) {
        String s = label == null ? "" : label.trim();
        Guards.rejectIf(s.isBlank() || s.length() > 80, "api key label must be 1-80 characters");
        return s;
    }

    public String normalizePermissions(List<String> permissions) {
        Set<String> normalized = new LinkedHashSet<>();
        if (permissions != null) {
            for (String v : permissions) {
                String item = v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
                Guards.rejectIf(!PERMISSIONS.contains(item), "unsupported api key permission");
                normalized.add(item);
            }
        }
        normalized.add("READ");
        return String.join(",", normalized);
    }

    public String normalizeIpAllowlist(List<String> values) {
        if (Guards.isEmpty(values)) return "";
        Guards.rejectIf(
                values.size() > 100, "api key IP allowlist cannot contain more than 100 addresses");
        var normalized = new LinkedHashSet<String>();
        for (String v : values) {
            String item = v == null ? "" : v.trim();
            Guards.rejectIf(
                    item.isBlank() || item.length() > 64 || !addresses.isValidRule(item),
                    "api key IP allowlist contains an invalid address");
            normalized.add(item);
        }
        return String.join(",", normalized);
    }

    public String requireApiKey(String value) {
        Guards.rejectIf(
                value == null || !API_KEY_PATTERN.matcher(value).matches(), "api key is invalid");
        return value;
    }
}
