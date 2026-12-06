package com.surprising.trading.api.utils;

import java.util.Collection;
import java.util.Map;

/**
 * Shared lightweight argument validation and null/blank helpers to avoid repeated guard
 * boilerplate.
 */
public final class Guards {
    private Guards() {}

    public static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    public static boolean isEmpty(Collection<?> c) {
        return c == null || c.isEmpty();
    }

    public static boolean isEmpty(Map<?, ?> m) {
        return m == null || m.isEmpty();
    }

    public static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    public static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    public static String trimOrNull(String s) {
        return s == null ? null : s.trim();
    }

    public static String enumName(Enum<?> e) {
        return e == null ? null : e.name();
    }

    public static <T> T orElse(T value, T fallback) {
        return value != null ? value : fallback;
    }

    public static void check(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    public static void rejectIf(boolean condition, String message) {
        if (condition) throw new IllegalArgumentException(message);
    }

    public static void rejectIf(boolean condition, java.util.function.Supplier<String> message) {
        if (condition) throw new IllegalArgumentException(message.get());
    }

    public static void checkState(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static void rejectStateIf(boolean condition, String message) {
        if (condition) throw new IllegalStateException(message);
    }

    public static void rejectStateIf(
            boolean condition, java.util.function.Supplier<String> message) {
        if (condition) throw new IllegalStateException(message.get());
    }

    public static <T> T requireNonNull(T value, String message) {
        if (value == null) throw new IllegalArgumentException(message);
        return value;
    }

    public static String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(message);
        return value;
    }

    public static String requireTrimmed(String value, String message) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    public static long requirePositive(long value, String message) {
        if (value <= 0L) throw new IllegalArgumentException(message);
        return value;
    }

    public static int requirePositive(int value, String message) {
        if (value <= 0) throw new IllegalArgumentException(message);
        return value;
    }

    public static long requireNonNegative(long value, String message) {
        if (value < 0L) throw new IllegalArgumentException(message);
        return value;
    }

    public static int requireNonNegative(int value, String message) {
        if (value < 0) throw new IllegalArgumentException(message);
        return value;
    }
}
