package com.surprising.gateway.provider.controller;

import com.surprising.gateway.provider.auth.controller.AuthPageRequestBinding;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthPageQuery;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthPageQuery.Order;
import com.surprising.trading.api.utils.Guards;
import java.util.List;
import java.util.Locale;

/** 客服 HTTP 参数格式与原生分页绑定；权限、状态与事务由 Service 负责。 */
public final class SupportRequestBinding {
    private static final int MAX_LIMIT = 100;

    private SupportRequestBinding() {}

    public static AuthPageQuery tickets(int limit, String cursor, String sort) {
        return AuthPageRequestBinding.bind(
                boundLimit(limit),
                cursor,
                sort,
                Order.UPDATED_DESC,
                List.of(
                        Order.UPDATED_DESC,
                        Order.UPDATED_ASC,
                        Order.CREATED_DESC,
                        Order.CREATED_ASC));
    }

    public static AuthPageQuery notes(int limit, String cursor, String sort) {
        return AuthPageRequestBinding.bind(
                limit,
                cursor,
                sort,
                Order.CREATED_ASC,
                List.of(Order.CREATED_ASC, Order.CREATED_DESC));
    }

    public static String optionalStatus(String status) {
        return Guards.isBlank(status) ? null : normalizeTicketStatus(status);
    }

    public static String initialNote(String note) {
        return Guards.isBlank(note) ? null : requireText(note, "initialNote", 2000);
    }

    public static int boundLimit(int limit) {
        Guards.rejectIf(limit < 1, "limit must be positive");
        return Math.min(limit, MAX_LIMIT);
    }

    public static String normalizeTicketStatus(String status) {
        String normalized = requireText(status, "status", 32).toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !List.of("OPEN", "PENDING_USER", "PENDING_INTERNAL", "RESOLVED", "CLOSED")
                        .contains(normalized),
                () -> "invalid ticket status: " + status);
        return normalized;
    }

    public static String normalizePriority(String priority) {
        String normalized =
                Guards.isBlank(priority) ? "MEDIUM" : priority.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !List.of("LOW", "MEDIUM", "HIGH", "URGENT").contains(normalized),
                () -> "invalid ticket priority: " + priority);
        return normalized;
    }

    public static String normalizeNoteType(String noteType) {
        String normalized =
                Guards.isBlank(noteType) ? "NOTE" : noteType.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !List.of("NOTE", "STATUS_CHANGE", "ESCALATION", "FOLLOW_UP").contains(normalized),
                () -> "invalid note type: " + noteType);
        return normalized;
    }

    public static String normalizeVisibility(String visibility) {
        String normalized =
                Guards.isBlank(visibility)
                        ? "INTERNAL"
                        : visibility.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !List.of("INTERNAL", "CUSTOMER").contains(normalized),
                () -> "invalid note visibility: " + visibility);
        return normalized;
    }

    public static String normalizeCode(String value, String fallback, String field) {
        String normalized =
                Guards.isBlank(value) ? fallback : value.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z0-9_.:-]{2,64}")) {
            throw new IllegalArgumentException("invalid " + field + ": " + value);
        }
        return normalized;
    }

    public static String requireText(String value, String field, int maxLength) {
        Guards.requireNonBlank(value, field + " is required");
        String normalized = value.trim();
        Guards.rejectIf(
                normalized.length() > maxLength,
                () -> field + " must be at most " + maxLength + " characters");
        return normalized;
    }
}
