package com.surprising.gateway.provider.social;

import java.util.Locale;

/** 统一第三方账号绑定平台枚举。 */
public enum SocialProvider {
    GOOGLE,
    TELEGRAM,
    X,
    INSTAGRAM;

    public static SocialProvider parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("provider is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("TWITTER".equals(normalized)) {
            return X;
        }
        return SocialProvider.valueOf(normalized);
    }
}
