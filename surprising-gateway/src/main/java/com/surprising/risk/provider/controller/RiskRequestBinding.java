package com.surprising.risk.provider.controller;

import com.surprising.risk.api.model.RiskApiModels.LiquidationCandidateStatus;
import com.surprising.risk.provider.model.LiquidationCandidatePageQuery;
import com.surprising.risk.provider.model.RiskRuleModels.RiskRuleUpdateCommand;
import com.surprising.trading.api.utils.*;
import java.util.Locale;

/** 风控两个HTTP入口共同的输入格式绑定；策略所有权、Core版本冲突和默认值归Service。 */
public final class RiskRequestBinding {
    private static final java.util.regex.Pattern ASSET_PATTERN =
            java.util.regex.Pattern.compile("[A-Z0-9]{2,20}");
    private static final java.util.regex.Pattern RULE_CODE_PATTERN =
            java.util.regex.Pattern.compile("[A-Z0-9_.:-]{2,96}");

    private RiskRequestBinding() {}

    public static long userId(long value) {
        Guards.rejectIf(value <= 0, "userId must be positive");
        return value;
    }

    public static String accountType(String value) {
        return Guards.isBlank(value) ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    public static LiquidationCandidatePageQuery candidates(
            String status, int limit, String cursor, String sort) {
        LiquidationCandidateStatus requested =
                LiquidationCandidateStatus.valueOf(
                        requireText(status, "status").toUpperCase(Locale.ROOT));
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be between 1 and 1000");
        String order = Guards.isBlank(sort) ? "eventTime.asc" : sort.trim();
        Guards.rejectIf(
                !order.equals("eventTime.asc") && !order.equals("eventTime.desc"),
                () -> "unsupported sort: " + sort);
        var after = AdminCursorPage.decodeCursor(cursor);
        return new LiquidationCandidatePageQuery(
                requested,
                limit,
                after == null ? null : after.id(),
                order.equals("eventTime.desc"));
    }

    public static RiskRuleUpdateCommand command(RiskRuleUpdateCommand request) {
        Guards.requireNonNull(request, "request is required");
        String reason = requireText(request.reason(), "reason");
        Guards.rejectIf(reason.length() > 500, "reason must be at most 500 characters");
        Guards.rejectIf(
                request.expectedVersion() != null && request.expectedVersion() <= 0,
                "expectedVersion must be positive");
        Guards.rejectIf(
                request.scanDelayMs() != null && request.scanDelayMs() < 0,
                "scanDelayMs must be non-negative");
        Guards.rejectIf(
                request.scanBatchSize() != null
                        && (request.scanBatchSize() < 1 || request.scanBatchSize() > 4096),
                "scanBatchSize must be between 1 and 4096");
        return new RiskRuleUpdateCommand(
                request.expectedVersion(),
                ruleName(request.ruleName(), null),
                request.enabled(),
                request.scanDelayMs(),
                request.scanBatchSize(),
                reason);
    }

    public static String asset(String value) {
        String normalized = requireText(value, "settleAsset").toUpperCase(Locale.ROOT);
        Guards.rejectIf(!ASSET_PATTERN.matcher(normalized).matches(), "invalid settleAsset");
        return normalized;
    }

    public static String ruleCode(String value) {
        String normalized = requireText(value, "ruleCode").toUpperCase(Locale.ROOT);
        Guards.rejectIf(!RULE_CODE_PATTERN.matcher(normalized).matches(), "invalid ruleCode");
        return normalized;
    }

    private static String ruleName(String value, String fallback) {
        if (Guards.isBlank(value)) return fallback;
        String normalized = value.trim();
        Guards.rejectIf(normalized.length() > 120, "ruleName must be at most 120 characters");
        return normalized;
    }

    private static String requireText(String value, String field) {
        Guards.requireNonBlank(value, field + " is required");
        return value.trim();
    }
}
