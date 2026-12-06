package com.surprising.aeron.protocol;

/** Zero-allocation validation helpers for Aeron core and protocol modules (JIT-inlined). */
public final class CoreGuards {
    private CoreGuards() {}

    public static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    public static <T> T orElse(T value, T fallback) {
        return value != null ? value : fallback;
    }

    public static void rejectIf(boolean condition, String message) {
        if (condition) throw new IllegalArgumentException(message);
    }

    public static void rejectIf(boolean condition, java.util.function.Supplier<String> message) {
        if (condition) throw new IllegalArgumentException(message.get());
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
}
