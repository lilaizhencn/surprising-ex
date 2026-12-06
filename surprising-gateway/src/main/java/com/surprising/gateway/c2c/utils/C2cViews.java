package com.surprising.gateway.c2c.utils;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.C2cSubmissions;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 三端共用的 HTTP 字段：int64 全部为字符串，密文和内部托管身份永不直接序列化。 */
public final class C2cViews {
    private C2cViews() {}

    public static Map<String, Object> mapOf(Object... kv) {
        var view = new LinkedHashMap<String, Object>(kv.length);
        for (int i = 0; i < kv.length; i += 2) view.put((String) kv[i], kv[i + 1]);
        return view;
    }

    public static Map<String, Object> market(C2cMarket m) {
        return mapOf(
                "marketId",
                m.id().toString(),
                "asset",
                m.asset(),
                "assetScale",
                str(m.assetScale()),
                "fiat",
                m.fiat(),
                "fiatDecimals",
                m.fiatDecimals(),
                "enabled",
                m.enabled(),
                "minFiat",
                m.minFiat().toPlainString(),
                "maxFiat",
                m.maxFiat().toPlainString(),
                "minPrice",
                m.minPrice().toPlainString(),
                "maxPrice",
                m.maxPrice().toPlainString(),
                "buyerFeePpm",
                m.buyerFeePpm(),
                "paymentWindowSeconds",
                m.paymentWindowSeconds(),
                "maxOpenOrders",
                m.maxOpenOrders(),
                "requireKyc",
                m.requireKyc(),
                "vipMinCompleted",
                m.vipMinCompleted(),
                "revision",
                str(m.revision()));
    }

    public static Map<String, Object> ad(C2cAd a, C2cMarket m, boolean own) {
        var v =
                mapOf(
                        "adId",
                        a.id().toString(),
                        "makerUserId",
                        str(a.makerUserId()),
                        "market",
                        market(m),
                        "side",
                        a.side(),
                        "price",
                        a.price().toPlainString(),
                        "availableUnits",
                        str(a.availableUnits()),
                        "availableQuantity",
                        quantity(a.availableUnits(), m.assetScale()),
                        "minFiat",
                        a.minFiat().toPlainString(),
                        "maxFiat",
                        a.maxFiat().toPlainString(),
                        "methodCodes",
                        a.methods(),
                        "paymentWindowSeconds",
                        a.paymentWindowSeconds(),
                        "terms",
                        a.terms(),
                        "minCompleted",
                        a.minCompleted(),
                        "status",
                        a.status(),
                        "revision",
                        str(a.revision()));
        if (own) {
            v.put("totalUnits", str(a.totalUnits()));
            v.put("reservedUnits", str(a.reservedUnits()));
            v.put("completedUnits", str(a.completedUnits()));
            v.put("closedUnits", str(a.closedUnits()));
            v.put("paymentAccountIds", a.accounts().stream().map(Object::toString).toList());
        }
        return v;
    }

    public static Map<String, Object> quote(C2cQuote q, C2cMarket m) {
        return mapOf(
                "quoteId",
                q.id().toString(),
                "ownerUserId",
                str(q.userId()),
                "adId",
                q.adId().toString(),
                "adRevision",
                str(q.adRevision()),
                "marketRevision",
                str(q.marketRevision()),
                "market",
                market(m),
                "quantityUnits",
                str(q.quantityUnits()),
                "quantity",
                quantity(q.quantityUnits(), m.assetScale()),
                "buyerFeeUnits",
                str(q.feeUnits()),
                "buyerReceivesUnits",
                str(q.quantityUnits() - q.feeUnits()),
                "fiatAmount",
                q.fiatAmount().toPlainString(),
                "price",
                q.price().toPlainString(),
                "paymentAccountId",
                q.paymentAccountId().toString(),
                "paymentAccountRevision",
                str(q.accountRevision()),
                "expiresAt",
                q.expiresAt().toString(),
                "serverTime",
                Instant.now().toString());
    }

    public static Map<String, Object> order(C2cOrder o, C2cMarket m) {
        return mapOf(
                "orderId",
                o.id().toString(),
                "quoteId",
                o.quoteId().toString(),
                "adId",
                o.adId().toString(),
                "market",
                market(m),
                "creatorUserId",
                str(o.creatorUserId()),
                "buyerUserId",
                str(o.buyerUserId()),
                "sellerUserId",
                str(o.sellerUserId()),
                "quantityUnits",
                str(o.quantityUnits()),
                "quantity",
                quantity(o.quantityUnits(), m.assetScale()),
                "buyerFeeUnits",
                str(o.feeUnits()),
                "buyerReceivesUnits",
                str(o.quantityUnits() - o.feeUnits()),
                "fiatAmount",
                o.fiatAmount().toPlainString(),
                "price",
                o.price().toPlainString(),
                "paymentAccountId",
                o.paymentAccountId().toString(),
                "paymentWindowSeconds",
                o.paymentWindowSeconds(),
                "terms",
                o.terms(),
                "status",
                o.status().name(),
                "requestedTerminal",
                o.requestedTerminal(),
                "paymentExpiresAt",
                text(o.paymentExpiresAt()),
                "paidAt",
                text(o.paidAt()),
                "completedAt",
                text(o.completedAt()),
                "canceledAt",
                text(o.canceledAt()),
                "cancelReason",
                o.cancelReason(),
                "revision",
                str(o.revision()),
                "createdAt",
                text(o.createdAt()));
    }

    public static Map<String, Object> paymentAccount(C2cPaymentAccount a) {
        return Map.of(
                "accountId",
                a.id().toString(),
                "ownerUserId",
                str(a.userId()),
                "fiat",
                a.fiat(),
                "methodCode",
                a.method(),
                "maskedLabel",
                a.maskedLabel(),
                "status",
                a.status(),
                "revision",
                str(a.revision()));
    }

    public static Map<String, Object> submission(
            long userId, String key, String kind, String hash, C2cSubmissions.Submission r) {
        return mapOf(
                "ownerUserId",
                str(userId),
                "requestKey",
                key,
                "kind",
                kind,
                "requestHash",
                hash,
                "status",
                r == null ? "UNKNOWN" : r.status(),
                "resultId",
                r == null ? null : text(r.resultId()),
                "errorCode",
                r == null ? null : r.errorCode(),
                "message",
                r == null ? "原请求尚未确认，请继续查询或明确停止；勿更换标识重新提交" : r.errorMessage());
    }

    public static Map<String, Object> paymentMethod(C2cPaymentMethod m) {
        return Map.of(
                "code",
                m.code(),
                "label",
                m.label(),
                "enabled",
                m.enabled(),
                "currencies",
                m.currencies(),
                "requiresBankName",
                m.requiresBankName(),
                "supportsQr",
                m.supportsQr(),
                "revision",
                str(m.revision()));
    }

    public static Map<String, Object> reconciliation(C2cReconciliation r) {
        var v =
                mapOf(
                        "status",
                        r.status().name(),
                        "assets",
                        r.assets().stream()
                                .map(a ->
                                        Map.<String, Object>of(
                                                "asset",
                                                a.asset(),
                                                "expectedEscrowUnits",
                                                a.expectedEscrow().toBigIntegerExact().toString(),
                                                "actualEscrowUnits",
                                                str(a.actualEscrow()),
                                                "escrowLockedUnits",
                                                str(a.escrowLocked()),
                                                "expectedFeeUnits",
                                                a.expectedFees().toBigIntegerExact().toString(),
                                                "actualFeeUnits",
                                                str(a.actualFees()),
                                                "feeLockedUnits",
                                                str(a.feeLocked()),
                                                "matches",
                                                a.matches()))
                                .toList());
        switch (r.status()) {
            case REVIEW_REQUIRED -> v.put("failedSettlementCount", str(r.failed()));
            case UNAVAILABLE -> v.put("reason", r.reason());
            default -> v.put("pendingIntentCount", str(r.pending()));
        }
        return v;
    }

    public static String quantity(long units, long scale) {
        if (scale <= 0 || !str(scale).matches("10*")) throw C2cProblem.unavailable("资产精度未就绪");
        return BigDecimal.valueOf(units)
                .divide(BigDecimal.valueOf(scale))
                .stripTrailingZeros()
                .toPlainString();
    }

    public static String text(Object value) {
        return java.util.Objects.toString(value, null);
    }

    public static String str(long value) {
        return Long.toString(value);
    }
}
