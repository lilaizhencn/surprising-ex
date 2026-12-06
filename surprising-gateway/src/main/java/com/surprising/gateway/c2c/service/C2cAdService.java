package com.surprising.gateway.c2c.service;

import static com.surprising.gateway.c2c.service.C2cServices.*;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.c2c.utils.C2cMoney;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 广告从真实托管到账后开始接受订单；关闭只释放尚未被订单分配的库存。 */
@Service
public class C2cAdService {
    private static final Set<String> EDITABLE = Set.of("ACTIVE", "PAUSED");
    private final C2cAdsRepository ads;
    private final C2cMarketService markets;
    private final C2cPaymentAccountService payments;
    private final C2cAccessService access;
    private final C2cFundsRepository funds;
    private final C2cSubmissions submissions;
    private final GatewayUserRepository users;
    private final C2cMerchantRepository merchants;
    private final C2cPaymentMethodRepository paymentMethods;

    public C2cAdService(
            C2cAdsRepository ads,
            C2cMarketService markets,
            C2cPaymentAccountService payments,
            C2cAccessService access,
            C2cFundsRepository funds,
            C2cSubmissions submissions,
            GatewayUserRepository users,
            C2cMerchantRepository merchants,
            C2cPaymentMethodRepository paymentMethods) {
        this.ads = ads;
        this.markets = markets;
        this.payments = payments;
        this.access = access;
        this.funds = funds;
        this.submissions = submissions;
        this.users = users;
        this.merchants = merchants;
        this.paymentMethods = paymentMethods;
    }

    @Transactional
    public C2cAd publish(
            JwtPrincipal user,
            String authorization,
            String key,
            String hash,
            C2cAdPublish request,
            String email,
            String totp) {
        var receipt = submissions.begin(user.userId(), key, "AD_PUBLISH", hash);
        if ("SUCCEEDED".equals(receipt.status())) {
            var accepted = ads.get(receipt.resultId(), false);
            requireOwner(user, accepted);
            return accepted;
        }
        var configuration = markets.configuration(true);
        conflictIf(!configuration.enabled(), "C2C 暂未开放");
        lockUser(users, user.userId(), C2cProblem.conflict("账户不可用"));
        Long active = ads.activeCount(user.userId());
        conflictIf(active != null && active >= configuration.maxActiveAds(), "请先关闭不再使用的广告");
        var market = markets.market(request.marketId(), true);
        access.requireTrading(user, market);
        requireMerchant(user.userId());
        validateTerms(
                market,
                request.price(),
                request.minFiat(),
                request.maxFiat(),
                request.terms(),
                request.minCompleted());
        long units =
                C2cMoney.quantityUnits(request.quantity().toPlainString(), market.assetScale());
        require(
                C2cMoney.fiatAmount(
                                        units,
                                        request.price(),
                                        market.assetScale(),
                                        market.fiatDecimals())
                                .compareTo(request.minFiat())
                        >= 0,
                "广告库存小于最低交易限额");
        require(request.paymentWindowSeconds() <= market.paymentWindowSeconds(), "付款窗口超过市场允许范围");
        var methods = request.methodCodes();
        var accounts = request.paymentAccountIds();
        for (String method : methods)
            require(paymentMethods.available(method, market.fiat()).isPresent(), "收付款方式尚未开放");
        boolean sell = request.side() == C2cAdPublish.Side.SELL;
        if (sell) {
            var actual = new HashSet<String>();
            for (UUID id : accounts) {
                var account = payments.get(user.userId(), id, true);
                require(market.fiat().equals(account.fiat()), "收款账号法币不匹配");
                actual.add(account.method());
            }
            require(actual.equals(new HashSet<>(methods)), "收款账号与广告方式不匹配");
        }
        var ad =
                ads.create(
                        UUID.randomUUID(),
                        user.userId(),
                        market.id(),
                        request.side().name(),
                        request.price(),
                        units,
                        request.minFiat(),
                        request.maxFiat(),
                        methods,
                        accounts,
                        request.paymentWindowSeconds(),
                        request.terms(),
                        request.minCompleted(),
                        sell ? "RESERVING" : "ACTIVE");
        if (sell) {
            access.verifyFunds(user, authorization, email, totp);
            funds.createOrGet(
                    "AD",
                    ad.id(),
                    "AD_RESERVE",
                    user.userId(),
                    configuration.escrowUserId(),
                    market.asset(),
                    units);
        }
        submissions.succeed(user.userId(), key, ad.id());
        return ad;
    }

    @Transactional
    public C2cAd status(
            JwtPrincipal user,
            String authorization,
            UUID id,
            long revision,
            String action,
            String email,
            String totp) {
        require(action != null, "广告操作无效");
        var ad = ads.get(id, true);
        requireOwner(user, ad);
        conflictIf(ad.revision() != revision, "广告版本已变更，请刷新");
        if ("CLOSE".equals(action) && "CLOSED".equals(ad.status())) return ad;
        conflictIf(!EDITABLE.contains(ad.status()), "请等待广告资金结果确认");
        switch (action) {
            case "PAUSE" -> ads.setStatus(id, "PAUSED");
            case "RESUME" -> {
                requirePublishable(ad);
                ads.setStatus(id, "ACTIVE");
            }
            case "CLOSE" -> {
                if ("SELL".equals(ad.side()) && ad.availableUnits() > 0)
                    access.verifyFunds(user, authorization, email, totp);
                closeAvailable(ad);
            }
            default -> throw new IllegalArgumentException("广告操作无效");
        }
        return ads.get(id, false);
    }

    @Transactional
    public C2cAd moderate(UUID id, long revision, String action) {
        var ad = lockEditable(id, revision, "广告已变更或资金尚在确认中");
        switch (Objects.requireNonNullElse(action, "")) {
            case "PAUSE" -> ads.setStatus(id, "PAUSED");
            case "RESUME" -> {
                requirePublishable(ad);
                ads.setStatus(id, "ACTIVE");
            }
            default -> throw new IllegalArgumentException("请选择暂停或恢复广告");
        }
        return ads.get(id, false);
    }

    @Transactional
    public C2cAd closeByAdministrator(UUID id, long revision) {
        closeAvailable(lockEditable(id, revision, "广告已变更或资金尚在确认中"));
        return ads.get(id, false);
    }

    @Transactional
    public C2cAd edit(
            JwtPrincipal user,
            UUID id,
            long revision,
            String price,
            String min,
            String max,
            String terms,
            int minCompleted) {
        var ad = ads.get(id, true);
        requireOwner(user, ad);
        conflictIf(ad.revision() != revision || !EDITABLE.contains(ad.status()), "广告已变更或资金尚在处理中");
        var market = markets.market(ad.marketId(), true);
        access.requireTrading(user, market);
        requireMerchant(user.userId());
        var p = C2cMoney.decimal(price);
        var low = C2cMoney.decimal(min);
        var high = C2cMoney.decimal(max);
        validateTerms(market, p, low, high, terms, minCompleted);
        ads.edit(ad, p, low, high, terms == null ? "" : terms.trim(), minCompleted);
        return ads.get(id, false);
    }

    @Transactional
    public void finishFunding(UUID id) {
        var ad = ads.get(id, true);
        if (!Set.of("RESERVING", "CLOSING").contains(ad.status())) return;
        String purpose = "RESERVING".equals(ad.status()) ? "AD_RESERVE" : "AD_REFUND";
        var intent = funds.find("AD", id, purpose);
        Guards.rejectStateIf(intent == null, "广告缺少原资金意图");
        if ("APPLIED".equals(intent.status())) {
            if ("AD_REFUND".equals(purpose)) ads.setStatus(id, "CLOSED");
            else ads.setStatus(id, canActivate(ad) ? "ACTIVE" : "PAUSED");
        } else if ("AD_RESERVE".equals(purpose) && "REJECTED".equals(intent.status()))
            ads.closeAvailable(ad, "REJECTED");
    }

    private boolean canActivate(C2cAd ad) {
        if (!merchants.approved(ad.makerUserId()) || !markets.configuration().enabled())
            return false;
        try {
            for (UUID account : ad.accounts()) payments.get(ad.makerUserId(), account, true);
            var current = markets.market(ad.marketId(), true);
            access.requireCounterparty(ad.makerUserId(), current);
            markets.requireMerchantBond(ad.makerUserId());
            validateTerms(
                    current, ad.price(), ad.minFiat(), ad.maxFiat(), ad.terms(), ad.minCompleted());
            return ad.paymentWindowSeconds() <= current.paymentWindowSeconds();
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            return false;
        }
    }

    private C2cAd lockEditable(UUID id, long revision, String message) {
        var ad = ads.get(id, true);
        conflictIf(ad.revision() != revision || !EDITABLE.contains(ad.status()), message);
        return ad;
    }

    private void closeAvailable(C2cAd ad) {
        if ("SELL".equals(ad.side()) && ad.availableUnits() > 0) {
            var config = markets.configuration();
            var market = markets.market(ad.marketId(), false);
            funds.createOrGet(
                    "AD",
                    ad.id(),
                    "AD_REFUND",
                    config.escrowUserId(),
                    ad.makerUserId(),
                    market.asset(),
                    ad.availableUnits());
            ads.closeAvailable(ad, "CLOSING");
        } else ads.closeAvailable(ad, "CLOSED");
    }

    private void requirePublishable(C2cAd ad) {
        markets.requireOpen();
        var market = markets.market(ad.marketId(), true);
        access.requireCounterparty(ad.makerUserId(), market);
        requireMerchant(ad.makerUserId());
        validateTerms(
                market, ad.price(), ad.minFiat(), ad.maxFiat(), ad.terms(), ad.minCompleted());
        conflictIf(ad.paymentWindowSeconds() > market.paymentWindowSeconds(), "付款窗口已变更，请关闭后按新规则发布");
        if ("SELL".equals(ad.side()))
            for (UUID account : ad.accounts()) payments.get(ad.makerUserId(), account, true);
    }

    private void requireMerchant(long userId) {
        markets.requireMerchantBond(userId);
        conflictIf(!merchants.approved(userId), "请先完成认证商家申请");
    }

    private static void requireOwner(JwtPrincipal user, C2cAd ad) {
        conflictIf(user.userId() != ad.makerUserId(), "只能管理本人广告");
    }

    private static void validateTerms(
            C2cMarket market,
            BigDecimal p,
            BigDecimal low,
            BigDecimal high,
            String terms,
            int minCompleted) {
        require(
                p.compareTo(market.minPrice()) >= 0
                        && p.compareTo(market.maxPrice()) <= 0
                        && p.scale() <= 18
                        && low.compareTo(market.minFiat()) >= 0
                        && high.compareTo(market.maxFiat()) <= 0
                        && low.compareTo(high) <= 0
                        && low.stripTrailingZeros().scale() <= market.fiatDecimals()
                        && high.stripTrailingZeros().scale() <= market.fiatDecimals()
                        && (terms == null || terms.length() <= 2000)
                        && minCompleted >= 0
                        && minCompleted <= 1000000,
                "广告价格、限额或交易条件超出市场范围");
    }
}
