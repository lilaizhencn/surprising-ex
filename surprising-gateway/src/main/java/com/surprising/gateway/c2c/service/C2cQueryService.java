package com.surprising.gateway.c2c.service;

import static com.surprising.gateway.c2c.service.C2cServices.*;
import static com.surprising.gateway.c2c.utils.C2cViews.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.c2c.utils.C2cViews;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 聚合市场资格、本人记录和不可变收款快照；不读取Core余额、不发送资金命令。 */
@Service
@Transactional(readOnly = true)
public class C2cQueryService {
    private final C2cAdsRepository ads;
    private final C2cOrdersRepository orders;
    private final C2cMarketService markets;
    private final C2cMarketRepository marketRows;
    private final C2cPaymentAccountService payments;
    private final C2cMerchantRepository merchants;
    private final C2cPaymentMethodRepository methods;
    private final C2cPaymentAccountRepository accounts;
    private final C2cOrderEventRepository events;
    private final C2cAppealRepository appeals;
    private final C2cSubmissions submissions;

    public C2cQueryService(
            C2cAdsRepository ads,
            C2cOrdersRepository orders,
            C2cMarketService markets,
            C2cMarketRepository marketRows,
            C2cPaymentAccountService payments,
            C2cMerchantRepository merchants,
            C2cPaymentMethodRepository methods,
            C2cPaymentAccountRepository accounts,
            C2cOrderEventRepository events,
            C2cAppealRepository appeals,
            C2cSubmissions submissions) {
        this.ads = ads;
        this.orders = orders;
        this.markets = markets;
        this.marketRows = marketRows;
        this.payments = payments;
        this.merchants = merchants;
        this.methods = methods;
        this.accounts = accounts;
        this.events = events;
        this.appeals = appeals;
        this.submissions = submissions;
    }

    public Map<String, Object> markets() {
        return Map.of(
                "markets",
                markets.markets(true).stream().map(C2cViews::market).toList(),
                "paymentMethods",
                paymentMethods(true),
                "serverTime",
                Instant.now().toString());
    }

    public Map<String, Object> offers(C2cOfferFilter filter, JwtPrincipal viewer) {
        var market = markets.market(filter.marketId(), true);
        var enabled = methods.enabledCodes(market.fiat());
        return pageMap(
                readOffers(filter, viewer, market),
                filter.limit(),
                filter.offset(),
                row -> {
                    var view = C2cViews.ad(row.ad(), market, false);
                    view.put(
                            "methodCodes",
                            row.ad().methods().stream().filter(enabled::contains).toList());
                    view.put(
                            "merchant",
                            stats(
                                    row.ad().makerUserId(),
                                    row.nickname(),
                                    row.tier(),
                                    row.premiumVerified(),
                                    row.freezeCompensation(),
                                    row.completed(),
                                    row.ended(),
                                    row.completedTotal(),
                                    row.paidSeconds(),
                                    row.releasedSeconds()));
                    return view;
                },
                true);
    }

    public List<C2cOffer> candidates(C2cOfferFilter filter, JwtPrincipal viewer) {
        return readOffers(filter, viewer, markets.market(filter.marketId(), true)).stream()
                .limit(filter.limit())
                .toList();
    }

    private List<C2cOffer> readOffers(
            C2cOfferFilter filter, JwtPrincipal viewer, C2cMarket market) {
        require(
                filter.amount() == null
                        || filter.amount().stripTrailingZeros().scale() <= market.fiatDecimals(),
                "法币金额精度超出市场范围");
        if (filter.vipOnly()) {
            forbidIf(viewer == null, "请登录后查看 VIP 市场");
            forbidIf(
                    orders.completedCount(viewer.userId()) < market.vipMinCompleted(),
                    "尚未满足 VIP 市场成交资格");
        }
        return ads.eligiblePage(
                filter,
                market,
                filter.side() == C2cOfferFilter.Side.BUY ? "SELL" : "BUY",
                viewer == null ? 0 : viewer.userId());
    }

    public Map<String, Object> offer(UUID id) {
        var ad = ads.get(id, false);
        var market = markets.market(ad.marketId(), true);
        conflictIf(!"ACTIVE".equals(ad.status()) || ad.availableUnits() <= 0, "广告暂不可交易");
        var view = C2cViews.ad(ad, market, false);
        var enabled = methods.enabledCodes(market.fiat());
        view.put("merchant", merchant(ad.makerUserId()));
        view.put("methodCodes", ad.methods().stream().filter(enabled::contains).toList());
        view.put(
                "paymentOptions",
                "SELL".equals(ad.side())
                        ? paymentOptions(ad).stream()
                                .map(o ->
                                        Map.<String, Object>of(
                                                "accountId",
                                                o.accountId().toString(),
                                                "methodCode",
                                                o.methodCode(),
                                                "maskedLabel",
                                                o.maskedLabel()))
                                .toList()
                        : List.of());
        view.put("requiresOwnPaymentAccount", "BUY".equals(ad.side()));
        return view;
    }

    public List<C2cPaymentOption> paymentOptions(C2cAd ad) {
        return accounts.approvedOptions(ad.makerUserId(), ad.accounts());
    }

    public Map<String, Object> merchant(long userId) {
        var row =
                merchants
                        .stats(userId)
                        .filter(v -> "APPROVED".equals(v.status()))
                        .orElseThrow(() -> new IllegalArgumentException("商家当前不可用"));
        var view =
                stats(
                        row.userId(),
                        row.nickname(),
                        row.tier(),
                        row.premiumVerified(),
                        row.freezeCompensation(),
                        row.completed(),
                        row.ended(),
                        row.total(),
                        row.paidSeconds(),
                        row.releasedSeconds());
        view.put("status", row.status());
        return view;
    }

    public Map<String, Object> ownAdView(C2cAd ad) {
        return C2cViews.ad(ad, markets.market(ad.marketId(), false), true);
    }

    public List<Map<String, Object>> myAds(long userId, int limit) {
        var rows = ads.mine(userId, limit);
        var pm = pageMarkets(rows.stream().map(C2cAd::marketId).toList());
        return rows.stream().map(a -> C2cViews.ad(a, pageMarket(pm, a.marketId()), true)).toList();
    }

    public Map<String, Object> myOrders(long userId, C2cUserOrderFilter filter) {
        var rows = orders.mine(userId, filter);
        var pm = pageMarkets(rows.stream().limit(filter.limit()).map(C2cOrder::marketId).toList());
        return pageMap(
                rows,
                filter.limit(),
                filter.offset(),
                o -> C2cViews.order(o, pageMarket(pm, o.marketId())),
                true);
    }

    private Map<UUID, C2cMarket> pageMarkets(List<UUID> ids) {
        return marketRows.byIds(ids).stream()
                .collect(Collectors.toMap(C2cMarket::id, Function.identity()));
    }

    private static C2cMarket pageMarket(Map<UUID, C2cMarket> values, UUID id) {
        var m = values.get(id);
        require(m != null, "交易市场不存在");
        return m;
    }

    public Map<String, Object> order(long userId, UUID id) {
        var order = orders.get(id, false);
        C2cOrderService.requireParticipant(userId, order);
        return orderDetails(order, true);
    }

    public Map<String, Object> adminOrder(UUID id, boolean includePayment) {
        return orderDetails(orders.get(id, false), includePayment);
    }

    private Map<String, Object> orderDetails(C2cOrder order, boolean includePayment) {
        var market = markets.market(order.marketId(), false);
        var view = C2cViews.order(order, market);
        if (includePayment) {
            var payment = payments.details(order.sellerUserId(), order.paymentCiphertext());
            Guards.rejectStateIf(!market.fiat().equals(payment.fiat()), "订单收款快照法币不匹配");
            view.put("payment", payment);
        }
        view.put(
                "events",
                events.forOrder(order.id()).stream()
                        .map(e ->
                                mapOf(
                                        "eventId",
                                        str(e.id()),
                                        "actorUserId",
                                        text(e.actorUserId()),
                                        "type",
                                        e.type(),
                                        "details",
                                        e.details(),
                                        "createdAt",
                                        e.createdAt().toString()))
                        .toList());
        view.put(
                "appeals",
                appeals.timeline(order.id()).stream()
                        .map(a ->
                                mapOf(
                                        "appealId",
                                        a.appealId().toString(),
                                        "openerUserId",
                                        str(a.openerUserId()),
                                        "reason",
                                        a.reason(),
                                        "status",
                                        a.status(),
                                        "decision",
                                        a.decision(),
                                        "decisionReason",
                                        a.decisionReason(),
                                        "createdAt",
                                        a.createdAt().toString(),
                                        "resolvedAt",
                                        text(a.resolvedAt())))
                        .toList());
        view.put("serverTime", Instant.now().toString());
        return view;
    }

    public List<Map<String, Object>> paymentMethods(boolean enabledOnly) {
        return methods.list(enabledOnly).stream().map(C2cViews::paymentMethod).toList();
    }

    public Map<String, Object> submission(long userId, String key, String kind, String hash) {
        var receipt = submissions.lookup(userId, key, kind, hash);
        var view = C2cViews.submission(userId, key, kind, hash, receipt);
        if (receipt != null && "SUCCEEDED".equals(receipt.status())) {
            if ("ORDER_CREATE".equals(kind)) {
                var o = orders.get(receipt.resultId(), false);
                forbidIf(o.creatorUserId() != userId, "原订单归属不匹配");
                view.put("result", C2cViews.order(o, markets.market(o.marketId(), false)));
            } else {
                var a = ads.get(receipt.resultId(), false);
                forbidIf(a.makerUserId() != userId, "原广告归属不匹配");
                view.put("result", ownAdView(a));
            }
        }
        return view;
    }

    public Map<String, Object> quoteView(C2cQuote quote) {
        var ad = ads.get(quote.adId(), false);
        var market = markets.market(ad.marketId(), false);
        var view = C2cViews.quote(quote, market);
        boolean accountReady;
        try {
            accountReady =
                    payments.get(
                                            "SELL".equals(ad.side())
                                                    ? ad.makerUserId()
                                                    : quote.userId(),
                                            quote.paymentAccountId(),
                                            true)
                                    .revision()
                            == quote.accountRevision();
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            accountReady = false;
        }
        view.put(
                "valid",
                accountReady
                        && quote.expiresAt().isAfter(Instant.now())
                        && quote.adRevision() == ad.revision()
                        && quote.marketRevision() == market.revision()
                        && "ACTIVE".equals(ad.status())
                        && ad.availableUnits() >= quote.quantityUnits()
                        && market.enabled()
                        && markets.configuration().enabled());
        return view;
    }

    private static Map<String, Object> stats(
            long userId,
            String nickname,
            String tier,
            boolean premiumVerified,
            boolean freezeCompensation,
            long completed,
            long ended,
            long total,
            BigDecimal paid,
            BigDecimal released) {
        return mapOf(
                "userId",
                str(userId),
                "nickname",
                nickname,
                "tier",
                tier,
                "premiumVerified",
                premiumVerified,
                "freezeCompensation",
                freezeCompensation,
                "completed30d",
                str(completed),
                "ended30d",
                str(ended),
                "completedTotal",
                str(total),
                "completionRate",
                ended == 0
                        ? null
                        : BigDecimal.valueOf(completed)
                                .multiply(BigDecimal.valueOf(100))
                                .divide(BigDecimal.valueOf(ended), 2, RoundingMode.HALF_UP)
                                .toPlainString(),
                "averagePaymentSeconds",
                paid == null ? null : paid.setScale(0, RoundingMode.HALF_UP).toPlainString(),
                "averageReleaseSeconds",
                released == null
                        ? null
                        : released.setScale(0, RoundingMode.HALF_UP).toPlainString());
    }
}
