package com.surprising.account.provider.controller;

import com.surprising.account.provider.model.AccountHistoryPageQuery;
import com.surprising.trading.api.utils.*;

/** 只绑定历史HTTP查询参数，不访问资金、产品状态或持久化。 */
public final class AccountHistoryRequestBinding {
    private AccountHistoryRequestBinding() {}

    public static void userId(Long value) {
        Guards.rejectIf(value == null || value <= 0L, "userId must be positive");
    }

    public static AccountHistoryPageQuery page(int limit, String cursor, String sort) {
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1, 1000]");
        String token = Guards.isBlank(sort) ? "createdAt.desc" : sort.trim();
        Guards.rejectIf(
                !token.equals("createdAt.asc") && !token.equals("createdAt.desc"),
                () -> "unsupported sort: " + sort);
        try {
            return new AccountHistoryPageQuery(
                    limit, AdminCursorPage.decodeCursor(cursor), token.equals("createdAt.desc"));
        } catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("invalid cursor", invalid);
        }
    }

    public static String optionalAsset(String asset) {
        return Guards.isBlank(asset) ? null : normalizeAsset(asset);
    }

    private static final java.util.regex.Pattern REF_PATTERN =
            java.util.regex.Pattern.compile("[A-Z0-9_:-]{2,80}");

    public static String optionalReferenceType(String value) {
        return optionalIdentifier(value, "referenceType");
    }

    public static String optionalAdjustmentKind(String value) {
        return optionalIdentifier(value, "adjustmentKind");
    }

    private static String optionalIdentifier(String value, String fieldName) {
        if (Guards.isBlank(value)) {
            return null;
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        Guards.rejectIf(
                !REF_PATTERN.matcher(normalized).matches(),
                () -> "invalid " + fieldName + ": " + value);
        return normalized;
    }

    public static String optionalReferenceId(String value) {
        if (Guards.isBlank(value)) {
            return null;
        }
        String normalized = value.trim();
        Guards.rejectIf(normalized.length() > 200, "referenceId is too long");
        return normalized;
    }

    private static String normalizeAsset(String asset) {
        return AccountInputBinding.asset(asset);
    }
}
