package com.surprising.account.provider.controller;

import com.surprising.account.api.model.*;
import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.api.model.GatewayAccountModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;

/** 实时账户HTTP/本地入口格式绑定；不读取账户或决定资金操作。 */
public final class AccountInputBinding {
    private AccountInputBinding() {}

    private static final java.util.regex.Pattern ASSET_PATTERN =
            java.util.regex.Pattern.compile("[A-Z0-9]{2,20}");

    public static String asset(String asset) {
        Guards.requireNonBlank(asset, "asset is required");
        String value = asset.trim().toUpperCase(java.util.Locale.ROOT);
        Guards.rejectIf(!ASSET_PATTERN.matcher(value).matches(), () -> "invalid asset: " + asset);
        return value;
    }

    public static String instrument(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    public static MarginMode marginMode(String value) {
        return Guards.isBlank(value)
                ? MarginMode.CROSS
                : MarginMode.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
    }

    public static PositionSide positionSide(String value) {
        return Guards.isBlank(value)
                ? PositionSide.NET
                : PositionSide.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
    }

    private static String reference(String value) {
        Guards.rejectIf(
                Guards.isBlank(value) || value.length() > 128,
                "referenceId is required and must be <= 128 characters");
        return value.trim();
    }

    private static void request(Object request) {
        Guards.requireNonNull(request, "request is required");
    }

    public static BalanceAdjustmentRequest adjustment(BalanceAdjustmentRequest value) {
        request(value);
        return new BalanceAdjustmentRequest(
                value.userId(),
                asset(value.asset()),
                value.amountUnits(),
                reference(value.referenceId()),
                value.reason());
    }

    public static ProductBalanceAdjustmentRequest productAdjustment(
            ProductBalanceAdjustmentRequest value) {
        request(value);
        return new ProductBalanceAdjustmentRequest(
                value.userId(),
                value.accountType(),
                asset(value.asset()),
                value.amountUnits(),
                reference(value.referenceId()),
                value.reason());
    }

    public static PositionModeUpdateRequest positionMode(PositionModeUpdateRequest value) {
        request(value);
        return new PositionModeUpdateRequest(
                value.userId(),
                value.productLine(),
                value.positionMode(),
                reference(value.referenceId()));
    }

    public static PositionMarginAdjustmentRequest positionMargin(
            PositionMarginAdjustmentRequest value) {
        request(value);
        return new PositionMarginAdjustmentRequest(
                value.userId(),
                instrument(value.instrumentId()),
                value.marginMode(),
                value.positionSide(),
                value.amountUnits(),
                reference(value.referenceId()),
                value.reason());
    }

    public static PositionSide optionalPositionSide(String value) {
        return Guards.isBlank(value) ? null : positionSide(value);
    }
}
