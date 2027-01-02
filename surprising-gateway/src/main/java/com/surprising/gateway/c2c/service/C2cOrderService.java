package com.surprising.gateway.c2c.service;

import static com.surprising.gateway.c2c.service.C2cServices.*;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.c2c.utils.C2cMoney;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.notification.service.PushDispatcher;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 报价固定交易事实，SQL 锁分配库存；实际托管、放币和退款均等待原 Core 指令。 */
@Service
public class C2cOrderService {
    private final C2cOrdersRepository orders;
    private final C2cAdsRepository ads;
    private final C2cMarketService markets;
    private final C2cPaymentAccountService payments;
    private final C2cAccessService access;
    private final C2cFundsRepository funds;
    private final GatewayUserRepository users;
    private final C2cQuoteRepository quotes;
    private final C2cOrderEventRepository events;
    private final C2cAttachmentRepository attachments;
    private final C2cAppealRepository appeals;
    private final C2cMerchantRepository merchants;
    private final C2cRelationRepository relations;
    private final C2cSubmissions submissions;
    private C2cProfileRepository profiles;
    private C2cNotificationRepository notifications;
    private PushDispatcher pushDispatcher;

    @Autowired(required = false)
    void setProfiles(C2cProfileRepository profiles) {
        this.profiles = profiles;
    }

    @Autowired(required = false)
    void setNotifications(C2cNotificationRepository notifications) {
        this.notifications = notifications;
    }

    @Autowired(required = false)
    void setPushDispatcher(PushDispatcher pushDispatcher) {
        this.pushDispatcher = pushDispatcher;
    }

    public C2cOrderService(
            C2cOrdersRepository orders,
            C2cAdsRepository ads,
            C2cMarketService markets,
            C2cPaymentAccountService payments,
            C2cAccessService access,
            C2cFundsRepository funds,
            C2cSubmissions submissions,
            GatewayUserRepository users,
            C2cQuoteRepository quotes,
            C2cOrderEventRepository events,
            C2cAttachmentRepository attachments,
            C2cAppealRepository appeals,
            C2cMerchantRepository merchants,
            C2cRelationRepository relations) {
        this.orders = orders;
        this.ads = ads;
        this.markets = markets;
        this.payments = payments;
        this.access = access;
        this.funds = funds;
        this.submissions = submissions;
        this.users = users;
        this.quotes = quotes;
        this.events = events;
        this.attachments = attachments;
        this.appeals = appeals;
        this.merchants = merchants;
        this.relations = relations;
    }

    public C2cQuote ownedQuote(long userId, UUID id) {
        var q = quotes.get(id, false);
        forbidIf(q.userId() != userId, "只能查看本人报价");
        return q;
    }

    @Transactional
    public C2cQuote quote(
            JwtPrincipal user, UUID adId, String amountType, String amount, UUID paymentAccountId) {
        conflictIf(!markets.configuration(true).enabled(), "C2C 暂未开放");
        requireOrderEligibility(user.userId());
        var ad = ads.get(adId, true);
        var market = markets.market(ad.marketId(), true);
        requireOffer(user, ad, market);
        require(amountType != null && paymentAccountId != null, "报价与收款方式不完整");
        long qty =
                switch (amountType) {
                    case "FIAT" ->
                            C2cMoney.unitsForFiat(
                                    amount, ad.price(), market.assetScale(), market.fiatDecimals());
                    case "CRYPTO" -> C2cMoney.quantityUnits(amount, market.assetScale());
                    default -> throw new IllegalArgumentException("请选择按金额或数量报价");
                };
        var fiat = C2cMoney.fiatAmount(qty, ad.price(), market.assetScale(), market.fiatDecimals());
        requireAmount(ad, market, qty, fiat);
        var account = paymentAccount(user.userId(), ad, market, paymentAccountId);
        UUID quoteId = UUID.randomUUID();
        quotes.insert(
                quoteId,
                user.userId(),
                ad,
                market,
                qty,
                C2cMoney.buyerFee(qty, market.buyerFeePpm()),
                fiat,
                account,
                60);
        return quotes.get(quoteId, false);
    }

    @Transactional
    public C2cOrder create(
            JwtPrincipal user,
            String authorization,
            String key,
            UUID quoteId,
            String email,
            String totp) {
        require(quoteId != null, "请选择有效报价");
        var receipt =
                submissions.begin(
                        user.userId(), key, "ORDER_CREATE", Sha256Digests.hex(quoteId.toString()));
        if ("SUCCEEDED".equals(receipt.status())) {
            var accepted = orders.get(receipt.resultId(), false);
            Guards.rejectStateIf(
                    accepted.creatorUserId() != user.userId()
                            || !accepted.quoteId().equals(quoteId),
                    "原请求订单归属不匹配");
            return accepted;
        }
        var config = markets.configuration(true);
        conflictIf(!config.enabled(), "C2C 暂未开放");
        lockUser(users, user.userId(), C2cProblem.conflict("账户不可用"));
        var initial = quotes.get(quoteId, false);
        var ad = ads.get(initial.adId(), true);
        var quote = quotes.get(quoteId, true);
        var market = markets.market(ad.marketId(), true);
        conflictIf(quote.userId() != user.userId(), "只能使用本人报价");
        conflictIf(
                !quote.expiresAt().isAfter(Instant.now())
                        || quote.adRevision() != ad.revision()
                        || quote.marketRevision() != market.revision(),
                "报价已失效，请重新获取");
        conflictIf(orders.byQuote(quoteId) != null, "报价已使用，请查看原订单");
        requireOffer(user, ad, market);
        requireAmount(ad, market, quote.quantityUnits(), quote.fiatAmount());
        requireOrderEligibility(user.userId());
        var openCount = orders.openCount(market.id(), user.userId());
        conflictIf(openCount != null && openCount >= market.maxOpenOrders(), "请先处理进行中的订单");
        var account = paymentAccount(user.userId(), ad, market, quote.paymentAccountId());
        conflictIf(account.revision() != quote.accountRevision(), "收款账号已变更，请重新报价");
        payments.details(account);
        ads.allocate(ad, quote.quantityUnits());
        UUID id = UUID.randomUUID();
        boolean reserves = "BUY".equals(ad.side());
        long buyer = reserves ? ad.makerUserId() : user.userId(),
                seller = reserves ? user.userId() : ad.makerUserId();
        var status = reserves ? C2cOrderStatus.RESERVING : C2cOrderStatus.PAYMENT_PENDING;
        orders.insert(
                new C2cOrderPlacement(
                        id,
                        quote.id(),
                        ad.id(),
                        ad.marketId(),
                        user.userId(),
                        buyer,
                        seller,
                        quote.quantityUnits(),
                        quote.feeUnits(),
                        quote.fiatAmount(),
                        quote.price(),
                        account.id(),
                        account.ciphertext(),
                        ad.paymentWindowSeconds(),
                        ad.terms(),
                        status,
                        reserves ? null : Instant.now().plusSeconds(ad.paymentWindowSeconds())));
        events.append(id, user.userId(), "ORDER_CREATED", Map.of("status", status.name()));
        var order = orders.get(id, false);
        if (reserves) {
            access.verifyFunds(user, authorization, email, totp);
            funds.createOrGet(
                    "ORDER",
                    order.id(),
                    "ORDER_RESERVE",
                    order.sellerUserId(),
                    config.escrowUserId(),
                    market.asset(),
                    order.quantityUnits());
        }
        notifyOrder(order.buyerUserId(), order.id(), status.name(), "已创建 C2C 订单，请在有效期内完成付款并确认");
        notifyOrder(order.sellerUserId(), order.id(), status.name(), "您有一笔新的 C2C 订单，请留意收款与订单状态");
        submissions.succeed(user.userId(), key, order.id());
        return order;
    }

    @Transactional
    public C2cOrder paid(JwtPrincipal user, UUID id, UUID proofId) {
        var order = lockForParticipant(user.userId(), id);
        conflictIf(order.buyerUserId() != user.userId(), "只有买方可以确认已付款");
        if (order.paidAt() != null) return order;
        order.status().requirePayment();
        conflictIf(
                order.paymentExpiresAt() == null
                        || !order.paymentExpiresAt().isAfter(Instant.now()),
                "付款时间已结束，请勿继续转账");
        require(proofId == null || attachments.readyProof(proofId, user.userId(), id), "付款证明归属不匹配");
        orders.markPaid(order);
        events.append(
                order.id(),
                order.buyerUserId(),
                "BUYER_MARKED_PAID",
                proofId == null ? Map.of() : Map.of("proofId", proofId.toString()));
        notifyOrder(order.sellerUserId(), order.id(), "PAID", "买方已点击确认付款，请核对收款账户到账后放币");
        return orders.get(id, false);
    }

    @Transactional
    public C2cOrder release(
            JwtPrincipal user, String authorization, UUID id, String email, String totp) {
        var order = lockForParticipant(user.userId(), id);
        conflictIf(order.sellerUserId() != user.userId(), "只有卖方核对到账后可以放币");
        if (order.status() == C2cOrderStatus.RELEASE_PENDING
                || order.status() == C2cOrderStatus.COMPLETED) return order;
        order.status().requireRelease();
        var market = markets.market(order.marketId(), false);
        access.requireTrading(user, market);
        access.verifyFunds(user, authorization, email, totp);
        prepareRelease(order, market, user.userId(), "SELLER_CONFIRMED_RECEIPT");
        return orders.get(id, false);
    }

    @Transactional
    public C2cOrder confirmReceived(JwtPrincipal user, UUID id) {
        var order = lockForParticipant(user.userId(), id);
        conflictIf(order.buyerUserId() != user.userId(), "只有买方可以确认收币");
        conflictIf(
                order.status() != C2cOrderStatus.RELEASE_PENDING
                        && order.status() != C2cOrderStatus.COMPLETED,
                "卖方放币后方可确认收币");
        if (!events.hasEventType(order.id(), "BUYER_CONFIRMED_RECEIPT")) {
            events.append(
                    order.id(),
                    order.buyerUserId(),
                    "BUYER_CONFIRMED_RECEIPT",
                    Map.of("status", order.status().name()));
            notifyOrder(order.sellerUserId(), order.id(), order.status().name(), "买方已确认收到资产，订单已圆满完成");
        }
        return orders.get(id, false);
    }

    @Transactional
    public C2cOrder cancel(JwtPrincipal user, UUID id, String reason) {
        var order = lockForParticipant(user.userId(), id);
        conflictIf(order.buyerUserId() != user.userId(), "卖方不能主动取消，未付款请等待到期或发起申诉");
        if (Set.of(C2cOrderStatus.REFUND_PENDING, C2cOrderStatus.CANCELED, C2cOrderStatus.EXPIRED)
                .contains(order.status())) return order;
        order.status().requireCancellation();
        prepareCancellation(
                order,
                C2cOrderStatus.CANCELED,
                requireNonBlank(reason, 1000, "请选择或填写取消原因"),
                user.userId(),
                false);
        return orders.get(id, false);
    }

    @Transactional
    public void expire(UUID id) {
        var initial = orders.get(id, false);
        ads.get(initial.adId(), true);
        var order = orders.get(id, true);
        if (order.status() != C2cOrderStatus.PAYMENT_PENDING
                || order.paymentExpiresAt() == null
                || order.paymentExpiresAt().isAfter(Instant.now())) return;
        prepareCancellation(order, C2cOrderStatus.EXPIRED, "付款窗口已结束", null, false);
        if (profiles != null) {
            int strikes = profiles.recordTimeoutStrike(order.buyerUserId());
            notifyOrder(
                    order.buyerUserId(),
                    order.id(),
                    "EXPIRED",
                    strikes >= 2
                            ? "您的 C2C 订单付款超时已累计超过一次，系统已限制您的 C2C 下单权限，请提交解除申请"
                            : "您的 C2C 订单因超时未付款/未确认已冻结处理，若再次超时将被系统拉黑限制下单");
        }
        notifyOrder(order.sellerUserId(), order.id(), "EXPIRED", "订单已超时自动关闭，托管资产将按规则退回");
    }

    @Transactional
    public void finishFunding(UUID id) {
        var initial = orders.get(id, false);
        var ad = ads.get(initial.adId(), true);
        var order = orders.get(id, true);
        switch (order.status()) {
            case RESERVING -> {
                var intent = funds.find("ORDER", id, "ORDER_RESERVE");
                if (intent != null && "APPLIED".equals(intent.status())) {
                    orders.awaitingPayment(order);
                    events.append(order.id(), null, "ESCROW_CONFIRMED", Map.of());
                } else if (intent != null && "REJECTED".equals(intent.status())) {
                    ads.finishOrder(ad, order.quantityUnits(), false, canRestore(ad));
                    finishOrder(order, C2cOrderStatus.FAILED, "托管未成功，订单未成立");
                }
            }
            case RELEASE_PENDING -> {
                if (applied(id, "ORDER_RELEASE")
                        && (order.feeUnits() == 0 || applied(id, "BUYER_FEE"))) {
                    ads.finishOrder(ad, order.quantityUnits(), true, false);
                    finishOrder(order, C2cOrderStatus.COMPLETED, null);
                }
            }
            case REFUND_PENDING -> {
                if (applied(id, "ORDER_REFUND")) {
                    ads.finishOrder(
                            ad,
                            order.quantityUnits(),
                            false,
                            "BUY".equals(ad.side()) && canRestore(ad));
                    finishOrder(
                            order,
                            C2cOrderStatus.valueOf(order.requestedTerminal()),
                            order.cancelReason());
                }
            }
            default -> {}
        }
    }

    @Transactional
    public UUID appeal(JwtPrincipal user, UUID id, String reason) {
        var order = lockForParticipant(user.userId(), id);
        var existing = appeals.openForOrder(id);
        if (existing.isPresent()) return existing.get();
        order.status().requireAppeal();
        UUID appeal = UUID.randomUUID();
        appeals.insert(
                appeal,
                id,
                user.userId(),
                order.status().name(),
                requireNonBlank(reason, 2000, "请填写申诉原因"));
        changeState(order, C2cOrderStatus.APPEALED, null, null, user.userId(), "APPEAL_OPENED");
        return appeal;
    }

    @Transactional
    public void resolveAppeal(
            UUID appealId, String decision, String reason, long administrator, long approvalId) {
        UUID orderId =
                appeals.orderId(appealId).orElseThrow(() -> new IllegalArgumentException("申诉不存在"));
        var initial = orders.get(orderId, false);
        ads.get(initial.adId(), true);
        var order = orders.get(initial.id(), true);
        String appealStatus =
                appeals.statusForUpdate(appealId)
                        .orElseThrow(() -> new IllegalArgumentException("申诉不存在"));
        conflictIf(
                !Set.of("OPEN", "REVIEWING").contains(appealStatus)
                        || order.status() != C2cOrderStatus.APPEALED,
                "申诉已处理，请刷新订单");
        conflictIf(
                administrator == order.buyerUserId() || administrator == order.sellerUserId(),
                "不能裁决本人交易");
        String trimmed = requireNonBlank(reason, 2000, "请填写证据核验与裁决理由");
        switch (decision) {
            case "RELEASE" ->
                    prepareRelease(
                            order,
                            markets.market(order.marketId(), false),
                            administrator,
                            "APPEAL_RELEASE_APPROVED");
            case "REFUND" ->
                    prepareCancellation(
                            order, C2cOrderStatus.CANCELED, "申诉裁决退款", administrator, true);
            default -> throw new IllegalArgumentException("申诉裁决无效");
        }
        appeals.resolve(appealId, decision, trimmed, administrator, approvalId);
    }

    private void requireOrderEligibility(long userId) {
        forbidIf(
                profiles != null && profiles.isBlacklisted(userId),
                "您因多次 C2C 订单超时违约已被系统限制下单，仅可查看，可在页面顶部提交解除申请");
        if (!merchants.approved(userId)) {
            Long active = orders.activeCountForUser(userId);
            conflictIf(active != null && active >= 1, "普通用户一次只能进行一笔 C2C 订单，请先完成或取消当前订单");
        }
    }

    private void changeState(
            C2cOrder order,
            C2cOrderStatus status,
            String terminal,
            String reason,
            Long actor,
            String eventType) {
        orders.state(order, status, terminal, reason);
        events.append(order.id(), actor, eventType, Map.of("status", status.name()));
    }

    private void finishOrder(C2cOrder order, C2cOrderStatus status, String reason) {
        orders.terminal(order, status, reason);
        events.append(order.id(), null, status.name(), Map.of());
        String msg =
                switch (status) {
                    case COMPLETED -> "C2C 订单已完成放币";
                    case CANCELED -> "C2C 订单已取消";
                    case EXPIRED -> "C2C 订单已超时关闭";
                    case FAILED -> "C2C 订单托管未成功";
                    default -> "C2C 订单状态已更新：" + status.name();
                };
        notifyOrder(order.buyerUserId(), order.id(), status.name(), msg);
        notifyOrder(order.sellerUserId(), order.id(), status.name(), msg);
    }

    private void notifyOrder(long userId, UUID orderId, String status, String message) {
        if (userId <= 0) return;
        if (notifications != null)
            notifications.insertOrderEvent(userId, orderId, status, message);
        if (pushDispatcher != null) {
            try {
                pushDispatcher.publish(
                        userId,
                        "TRADING",
                        "C2C 订单动态",
                        message,
                        "/c2c/messages",
                        "{\"orderId\":\"" + orderId + "\"}",
                        "c2c:" + orderId + ":" + status + ":" + userId);
            } catch (Exception ignored) {
                // 站内推送失败不影响 C2C 核心交易事务
            }
        }
    }

    private C2cOrder lockForParticipant(long userId, UUID id) {
        var initial = orders.get(id, false);
        requireParticipant(userId, initial);
        ads.get(initial.adId(), true);
        var order = orders.get(id, true);
        requireParticipant(userId, order);
        return order;
    }

    public static void requireParticipant(long userId, C2cOrder order) {
        forbidIf(userId != order.buyerUserId() && userId != order.sellerUserId(), "只能查看和操作本人订单");
    }

    private void prepareRelease(C2cOrder order, C2cMarket market, Long actor, String event) {
        var config = markets.configuration();
        funds.createOrGet(
                "ORDER",
                order.id(),
                "ORDER_RELEASE",
                config.escrowUserId(),
                order.buyerUserId(),
                market.asset(),
                order.quantityUnits() - order.feeUnits());
        if (order.feeUnits() > 0)
            funds.createOrGet(
                    "ORDER",
                    order.id(),
                    "BUYER_FEE",
                    config.escrowUserId(),
                    config.feeUserId(),
                    market.asset(),
                    order.feeUnits());
        changeState(order, C2cOrderStatus.RELEASE_PENDING, null, null, actor, event);
        notifyOrder(
                order.buyerUserId(),
                order.id(),
                "RELEASE_PENDING",
                "卖方已确认收款并放币，请核对资产到账并确认收到");
    }

    private void prepareCancellation(
            C2cOrder order,
            C2cOrderStatus terminal,
            String reason,
            Long actor,
            boolean adjudicated) {
        var ad = ads.get(order.adId(), false);
        if (!adjudicated && "SELL".equals(ad.side()) && canRestore(ad)) {
            ads.finishOrder(ad, order.quantityUnits(), false, true);
            finishOrder(order, terminal, reason);
        } else {
            var config = markets.configuration();
            var market = markets.market(order.marketId(), false);
            funds.createOrGet(
                    "ORDER",
                    order.id(),
                    "ORDER_REFUND",
                    config.escrowUserId(),
                    order.sellerUserId(),
                    market.asset(),
                    order.quantityUnits());
            changeState(
                    order,
                    C2cOrderStatus.REFUND_PENDING,
                    terminal.name(),
                    reason,
                    actor,
                    adjudicated ? "APPEAL_REFUND_APPROVED" : "REFUND_REQUESTED");
        }
    }

    private boolean applied(UUID order, String purpose) {
        var i = funds.find("ORDER", order, purpose);
        return i != null && "APPLIED".equals(i.status());
    }

    private static boolean canRestore(C2cAd ad) {
        return Set.of("ACTIVE", "PAUSED").contains(ad.status());
    }

    private C2cPaymentAccount paymentAccount(long userId, C2cAd ad, C2cMarket market, UUID id) {
        var account = payments.get("SELL".equals(ad.side()) ? ad.makerUserId() : userId, id, true);
        require(
                account.fiat().equals(market.fiat())
                        && ad.methods().contains(account.method())
                        && (!"SELL".equals(ad.side()) || ad.accounts().contains(account.id())),
                "收款账号不属于本次报价");
        return account;
    }

    private void requireOffer(JwtPrincipal user, C2cAd ad, C2cMarket market) {
        conflictIf(!"ACTIVE".equals(ad.status()) || ad.availableUnits() <= 0, "广告暂不可交易");
        require(ad.makerUserId() != user.userId(), "不能与本人广告成交");
        access.requireTrading(user, market);
        access.requireCounterparty(ad.makerUserId(), market);
        markets.requireMerchantBond(ad.makerUserId());
        conflictIf(!merchants.approved(ad.makerUserId()), "商家当前不可交易");
        conflictIf(
                relations.blockedEitherDirection(user.userId(), ad.makerUserId()), "暂不能与该交易对手交易");
        Long completed = orders.completedCount(user.userId());
        conflictIf(completed != null && completed < ad.minCompleted(), "尚未满足商家成交笔数要求");
    }

    private static void requireAmount(C2cAd ad, C2cMarket market, long units, BigDecimal fiat) {
        require(
                units > 0
                        && units <= ad.availableUnits()
                        && fiat.compareTo(ad.minFiat()) >= 0
                        && fiat.compareTo(ad.maxFiat()) <= 0
                        && fiat.compareTo(market.minFiat()) >= 0
                        && fiat.compareTo(market.maxFiat()) <= 0,
                "交易金额或数量不在当前广告限额内");
    }
}
