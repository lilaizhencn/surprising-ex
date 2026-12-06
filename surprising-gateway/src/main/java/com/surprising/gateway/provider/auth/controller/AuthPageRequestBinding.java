package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthPageQuery.Order;
import com.surprising.trading.api.utils.*;
import java.time.DateTimeException;
import java.util.*;

/** 认证、会话、审批和合规列表的 HTTP 分页与筛选绑定。 */
public final class AuthPageRequestBinding {
    private static final Set<String> USER_STATUSES =
            Set.of("NORMAL", "FROZEN", "TRADE_DISABLED", "WITHDRAW_DISABLED");
    private static final Set<String> APPROVAL_STATUSES =
            Set.of("PENDING", "APPROVED", "REJECTED", "CONSUMED");

    private AuthPageRequestBinding() {}

    public static AuthPageQuery created(int limit, String cursor, String sort) {
        return bind(
                limit,
                cursor,
                sort,
                Order.CREATED_DESC,
                List.of(Order.CREATED_DESC, Order.CREATED_ASC));
    }

    public static AuthPageQuery requested(int limit, String cursor, String sort) {
        return bind(
                limit,
                cursor,
                sort,
                Order.REQUESTED_DESC,
                List.of(Order.REQUESTED_DESC, Order.REQUESTED_ASC));
    }

    public static AuthPageQuery complianceUsers(int limit, String cursor, String sort) {
        return bind(
                limit,
                cursor,
                sort,
                Order.UPDATED_DESC,
                List.of(Order.UPDATED_DESC, Order.UPDATED_ASC));
    }

    public static AuthPageQuery riskTags(int limit, String cursor, String sort) {
        return bind(
                limit,
                cursor,
                sort,
                Order.CREATED_DESC,
                List.of(
                        Order.CREATED_DESC,
                        Order.CREATED_ASC,
                        Order.UPDATED_DESC,
                        Order.UPDATED_ASC));
    }

    public static AuthPageQuery amlCases(int limit, String cursor, String sort) {
        return bind(
                limit,
                cursor,
                sort,
                Order.UPDATED_DESC,
                List.of(
                        Order.UPDATED_DESC,
                        Order.UPDATED_ASC,
                        Order.CREATED_DESC,
                        Order.CREATED_ASC));
    }

    public static AuthPageQuery bind(
            int limit, String cursor, String sort, Order defaultOrder, List<Order> allowed) {
        String token = Guards.isBlank(sort) ? defaultOrder.token() : sort.trim();
        Order order =
                allowed.stream()
                        .filter(v -> v.token().equals(token))
                        .findFirst()
                        .orElseThrow(
                                () -> new IllegalArgumentException("unsupported sort: " + sort));
        try {
            return new AuthPageQuery(
                    AdminCursorPage.limit(limit, 500), AdminCursorPage.decodeCursor(cursor), order);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("invalid cursor", invalid);
        }
    }

    public static void sessionUser(Long userId) {
        Guards.rejectIf(userId != null && userId <= 0, "userId must be positive");
    }

    public static UserQueryFilter userFilter(String query, String status) {
        String trimmed = Guards.isBlank(query) ? null : query.trim();
        String term =
                trimmed == null
                        ? null
                        : trimmed.toLowerCase(Locale.ROOT)
                                .substring(0, Math.min(trimmed.length(), 64));
        String exact = trimmed != null && trimmed.matches("\\d{1,19}") ? trimmed : null;
        return new UserQueryFilter(
                term, exact, optionalEnum(status, USER_STATUSES, "invalid user status"));
    }

    public static String approvalStatus(String value) {
        return optionalEnum(value, APPROVAL_STATUSES, "invalid approval status");
    }

    public static String approvalService(String value) {
        if (Guards.isBlank(value)) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9][a-z0-9_-]{0,63}"))
            throw new IllegalArgumentException("invalid approval service");
        return normalized;
    }

    private static String optionalEnum(String value, Set<String> allowed, String error) {
        if (Guards.isBlank(value)) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(!allowed.contains(normalized), error);
        return normalized;
    }
}
