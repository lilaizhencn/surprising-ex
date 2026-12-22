package com.surprising.gateway.c2c.service;

import static com.surprising.gateway.c2c.service.C2cServices.page;
import static com.surprising.gateway.c2c.utils.C2cViews.str;
import static com.surprising.gateway.c2c.utils.C2cViews.text;
import static java.util.stream.Collectors.toSet;

import com.surprising.gateway.c2c.model.C2cAdminViews;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.c2c.utils.C2cViews;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 聚合后台当前页及市场信息；参数格式在Controller校验，Repository不再构造HTTP响应。 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class C2cAdminQueryService {
    private final C2cMerchantRepository merchants;
    private final C2cPaymentAccountRepository payments;
    private final C2cAdsRepository ads;
    private final C2cOrdersRepository orders;
    private final C2cFundsRepository funds;
    private final C2cAppealRepository appeals;
    private final C2cReportRepository reports;
    private final C2cMarketRepository markets;

    public C2cPage<C2cAdminViews.Merchant> merchants(
            String status, Long userId, int limit, int offset) {
        var rows = merchants.adminPage(status, userId, limit + 1, offset);
        return page(
                rows,
                limit,
                offset,
                row ->
                        new C2cAdminViews.Merchant(
                                str(row.userId()),
                                row.nickname(),
                                row.status(),
                                row.tier(),
                                row.application(),
                                row.reviewReason(),
                                row.targetFiat(),
                                row.targetAsset(),
                                row.premiumVerified(),
                                row.freezeCompensation(),
                                row.bdContact(),
                                str(row.revision()),
                                row.kycStatus(),
                                row.bondStatus(),
                                row.bondAsset(),
                                row.bondUnits() == null
                                        ? null
                                        : C2cViews.quantity(row.bondUnits(), row.bondScale()),
                                text(row.kycExpiresAt()),
                                text(row.createdAt())));
    }

    public C2cPage<C2cAdminViews.PaymentAccount> paymentAccounts(
            String status, Long userId, int limit, int offset) {
        var rows = payments.adminPage(status, userId, limit + 1, offset);
        return page(
                rows,
                limit,
                offset,
                row ->
                        new C2cAdminViews.PaymentAccount(
                                text(row.accountId()),
                                str(row.userId()),
                                row.nickname(),
                                row.fiat(),
                                row.methodCode(),
                                row.maskedLabel(),
                                row.status(),
                                str(row.revision()),
                                row.reviewReason(),
                                text(row.createdAt())));
    }

    public C2cPage<Map<String, Object>> ads(
            String status, Long userId, UUID market, int limit, int offset) {
        var rows = ads.adminPage(status, userId, market, limit + 1, offset);
        var pageMarkets =
                markets.byIds(rows.stream().limit(limit).map(C2cAd::marketId).collect(toSet()));
        return page(
                rows, limit, offset, ad -> C2cViews.ad(ad, pageMarkets.get(ad.marketId()), true));
    }

    public C2cPage<Map<String, Object>> orders(
            String status, Long userId, UUID orderId, UUID market, int limit, int offset) {
        var rows = orders.adminPage(status, userId, orderId, market, limit + 1, offset);
        var pageMarkets =
                markets.byIds(rows.stream().limit(limit).map(C2cOrder::marketId).collect(toSet()));
        return page(
                rows,
                limit,
                offset,
                order -> C2cViews.order(order, pageMarkets.get(order.marketId())));
    }

    public C2cPage<C2cAdminViews.FundIntent> funds(
            String status, UUID ownerId, int limit, int offset) {
        var rows = funds.adminPage(status, ownerId, limit + 1, offset);
        return page(
                rows,
                limit,
                offset,
                row ->
                        new C2cAdminViews.FundIntent(
                                text(row.intentId()),
                                str(row.transferId()),
                                row.ownerType(),
                                text(row.ownerId()),
                                row.purpose(),
                                str(row.sourceUserId()),
                                str(row.targetUserId()),
                                row.asset(),
                                str(row.amountUnits()),
                                row.status(),
                                row.errorCode(),
                                row.attempts(),
                                text(row.retryAfter()),
                                text(row.updatedAt())));
    }

    public C2cPage<C2cAdminViews.Appeal> appeals(
            String status, UUID orderId, int limit, int offset) {
        var rows = appeals.adminPage(status, orderId, limit + 1, offset);
        return page(
                rows,
                limit,
                offset,
                row ->
                        new C2cAdminViews.Appeal(
                                text(row.appealId()),
                                text(row.orderId()),
                                str(row.openerUserId()),
                                row.status(),
                                row.reason(),
                                row.decision(),
                                row.decisionReason(),
                                text(row.approvalId()),
                                text(row.decidedBy()),
                                text(row.createdAt())));
    }

    public C2cPage<C2cAdminViews.Report> reports(
            String status, Long userId, int limit, int offset) {
        var rows = reports.adminPage(status, userId, limit + 1, offset);
        return page(
                rows,
                limit,
                offset,
                row ->
                        new C2cAdminViews.Report(
                                text(row.reportId()),
                                str(row.userId()),
                                str(row.targetUserId()),
                                text(row.orderId()),
                                row.reason(),
                                row.status(),
                                row.reviewReason(),
                                text(row.createdAt())));
    }
}
