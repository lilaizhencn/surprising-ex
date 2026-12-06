package com.surprising.gateway.provider.config;

import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

final class ConfigValues {
    private ConfigValues() {}

    static String nonNull(String v) {
        return Objects.requireNonNullElse(v, "");
    }

    static String nonBlank(String v, String def) {
        return Guards.isBlank(v) ? def : v;
    }

    static String nonBlankTrim(String v, String def) {
        return Guards.isBlank(v) ? def : v.trim();
    }

    static Duration positive(Duration v, Duration def) {
        return v == null || v.isZero() || v.isNegative() ? def : v;
    }

    static List<String> copyList(List<String> v, List<String> def) {
        return Guards.isEmpty(v) ? def : List.copyOf(v);
    }

    static <T> T orNew(T v, Supplier<T> factory) {
        return v == null ? factory.get() : v;
    }

    static String stripTrailingSlashes(String v) {
        return v.replaceAll("/+$", "");
    }

    static String stripSlashes(String v) {
        return v.replaceAll("^/+|/+$", "");
    }
}
