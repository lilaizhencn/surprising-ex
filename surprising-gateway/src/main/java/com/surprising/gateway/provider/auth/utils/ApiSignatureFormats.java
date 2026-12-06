package com.surprising.gateway.provider.auth.utils;

import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** API签名原文字节编码，不读取请求或验证业务权限。 */
public final class ApiSignatureFormats {
    private ApiSignatureFormats() {}

    public static String websocketRequest(String challenge, String apiKey, long timestamp) {
        return "WS\n/ws/v1\n" + challenge + "\n" + apiKey + "\n" + timestamp;
    }

    public static String canonicalQuery(String queryString) {
        if (Guards.isBlank(queryString)) {
            return "";
        }
        StringBuilder sb = new StringBuilder(queryString.length());
        int start = 0;
        int len = queryString.length();
        while (start <= len) {
            int amp = queryString.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            int separator = queryString.indexOf('=', start);
            int keyEnd = (separator >= start && separator < end) ? separator : end;
            if (!(keyEnd - start == "signature".length()
                    && queryString.regionMatches(start, "signature", 0, 9))) {
                if (!sb.isEmpty()) sb.append('&');
                sb.append(queryString, start, end);
            }
            if (amp < 0) break;
            start = amp + 1;
        }
        return sb.toString();
    }

    public static String canonicalRequest(
            String method, String path, java.util.Map<String, String[]> parameterMap, byte[] body) {
        String hash =
                com.surprising.gateway.provider.support.Sha256Digests.hex(
                        body == null ? new byte[0] : body);
        return method.toUpperCase(Locale.ROOT)
                + "\n"
                + path
                + "\n"
                + canonicalParameters(parameterMap)
                + "\n"
                + hash;
    }

    public static String canonicalParameters(java.util.Map<String, String[]> parameterMap) {
        List<String> parameters = new ArrayList<>();
        parameterMap.entrySet().stream()
                .filter(entry -> !"signature".equals(entry.getKey()))
                .sorted(java.util.Map.Entry.comparingByKey())
                .forEach(entry -> {
                    String[] values = entry.getValue();
                    if (values == null || values.length == 0) {
                        parameters.add(encodeParameter(entry.getKey(), ""));
                    } else {
                        for (String value : values) {
                            parameters.add(
                                    encodeParameter(
                                            entry.getKey(), Objects.requireNonNullElse(value, "")));
                        }
                    }
                });
        return String.join("&", parameters);
    }

    private static String encodeParameter(String key, String value) {
        return java.net.URLEncoder.encode(key, StandardCharsets.UTF_8)
                + "="
                + java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
