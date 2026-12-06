package com.surprising.gateway.c2c.service;

import static com.surprising.gateway.c2c.service.C2cServices.*;
import static com.surprising.gateway.c2c.utils.C2cViews.*;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.model.C2cProfileRows.Profile;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 聚合本人设置、关系、举报与通知；用户锁保护配额，资金展示只派生已确认意图。 */
@Service
public class C2cProfileService {
    private final C2cAccessService access;
    private final ComplianceService compliance;
    private final GatewayUserRepository users;
    private final C2cOrdersRepository orders;
    private final C2cMarketService markets;
    private final C2cProfileRepository profiles;
    private final C2cSecurityGrantRepository grants;
    private final C2cMerchantRepository merchants;
    private final C2cQuickReplyRepository replies;
    private final C2cRelationRepository relations;
    private final C2cReportRepository reports;
    private final C2cPriceAlertRepository alerts;
    private final C2cNotificationRepository notifications;
    private final C2cFundsRepository funds;

    public C2cProfileService(
            C2cAccessService access,
            ComplianceService compliance,
            GatewayUserRepository users,
            C2cOrdersRepository orders,
            C2cMarketService markets,
            C2cProfileRepository profiles,
            C2cSecurityGrantRepository grants,
            C2cMerchantRepository merchants,
            C2cQuickReplyRepository replies,
            C2cRelationRepository relations,
            C2cReportRepository reports,
            C2cPriceAlertRepository alerts,
            C2cNotificationRepository notifications,
            C2cFundsRepository funds) {
        this.access = access;
        this.compliance = compliance;
        this.users = users;
        this.orders = orders;
        this.markets = markets;
        this.profiles = profiles;
        this.grants = grants;
        this.merchants = merchants;
        this.replies = replies;
        this.relations = relations;
        this.reports = reports;
        this.alerts = alerts;
        this.notifications = notifications;
        this.funds = funds;
    }

    public Map<String, Object> me(JwtPrincipal user) {
        var view = profileView(profile(user.userId(), false), user.userId());
        var kyc = compliance.kyc(user.userId());
        var stats = orders.userStats(user.userId());
        view.put("accountStatus", user.status());
        view.put("kycStatus", kyc == null ? "UNVERIFIED" : kyc.status());
        view.put("kycLevel", kyc == null ? "NONE" : kyc.kycLevel());
        view.put("kycVerified", isKycValid(kyc));
        view.put("merchant", merchant(user.userId()));
        view.put(
                "statistics",
                Map.of(
                        "completed",
                        str(stats.completed()),
                        "canceled",
                        str(stats.canceled()),
                        "ongoing",
                        str(stats.ongoing()),
                        "appealed",
                        str(stats.appealed())));
        view.put("escrow", escrow(user.userId()));
        view.put("serverTime", Instant.now().toString());
        return view;
    }

    @Transactional
    public Map<String, Object> update(
            JwtPrincipal user,
            long revision,
            String nickname,
            boolean strangers,
            int minutes,
            C2cVerification verification) {
        lockUser(users, user.userId(), C2cProblem.conflict("账户不可用"));
        var current = profile(user.userId(), true);
        conflictIf(current.revision() != revision, "个人设置已变更，请刷新");
        boolean minutesChanged = current.verificationMinutes() != minutes;
        if (minutesChanged) {
            var c = C2cVerification.orEmpty(verification);
            access.verifySettings(user, c.emailCode(), c.totpCode());
        }
        if (current.revision() == 0) profiles.insert(user.userId(), nickname, strangers, minutes);
        else profiles.update(user.userId(), nickname, strangers, minutes);
        if (minutesChanged) grants.deleteByUser(user.userId());
        return profileView(profile(user.userId(), false), user.userId());
    }

    @Transactional
    public Map<String, Object> applyMerchant(JwtPrincipal user, long revision, String application) {
        return applyMerchant(user, revision, application, null, null);
    }

    @Transactional
    public Map<String, Object> applyMerchant(
            JwtPrincipal user,
            long revision,
            String application,
            String targetFiat,
            String targetAsset) {
        conflictIf(!"NORMAL".equals(user.status()), "账户当前不能申请商家");
        requireValidKyc(compliance, user.userId(), "请先完成有效身份认证");
        String fiat =
                Guards.isBlank(targetFiat) ? null : targetFiat.trim().toUpperCase(Locale.ROOT);
        String asset =
                Guards.isBlank(targetAsset) ? null : targetAsset.trim().toUpperCase(Locale.ROOT);
        lockUser(users, user.userId(), C2cProblem.conflict("账户不可用"));
        var existing = merchants.find(user.userId(), true);
        if (existing.isEmpty()) {
            conflictIf(revision != 0, "商家申请状态已变更");
            merchants.apply(user.userId(), application, fiat, asset);
        } else {
            var current = existing.get();
            conflictIf(current.revision() != revision, "商家申请状态已变更");
            conflictIf(
                    !Set.of("PENDING", "REJECTED", "WITHDRAWN").contains(current.status()),
                    "请联系客服处理当前商家状态");
            merchants.reapply(user.userId(), application, fiat, asset);
        }
        return merchant(user.userId());
    }

    public List<Map<String, Object>> quickReplies(long userId) {
        return replies.byUser(userId).stream()
                .map(r -> Map.<String, Object>of("replyId", r.id().toString(), "text", r.text()))
                .toList();
    }

    @Transactional
    public Map<String, Object> saveReply(long userId, UUID id, String content) {
        lockUser(users, userId, C2cProblem.conflict("账户不可用"));
        UUID targetId = id == null ? UUID.randomUUID() : id;
        var owner = replies.owner(targetId);
        forbidIf(owner.isPresent() && owner.get() != userId, "只能修改本人快捷回复");
        conflictIf(owner.isEmpty() && replies.count(userId) >= 30, "最多保存 30 条快捷回复");
        replies.save(targetId, userId, content);
        return Map.of("replyId", targetId.toString(), "text", content);
    }

    @Transactional
    public void deleteReply(long userId, UUID id) {
        replies.delete(userId, id);
    }

    public Map<String, Object> relations(long userId, String kind, int limit, int offset) {
        return pageMap(
                relations.byUser(userId, kind, limit + 1, offset),
                limit,
                offset,
                r ->
                        mapOf(
                                "userId",
                                str(r.targetUserId()),
                                "nickname",
                                r.nickname(),
                                "kind",
                                r.kind(),
                                "merchantStatus",
                                r.merchantStatus(),
                                "tier",
                                r.tier()),
                false);
    }

    @Transactional
    public void relation(long userId, long target, String kind, boolean enabled) {
        require(target != userId && users.find(target).isPresent(), "关系对象无效");
        if (enabled) relations.insert(userId, target, kind);
        else relations.delete(userId, target, kind);
    }

    @Transactional
    public UUID report(long userId, UUID id, long target, UUID orderId, String reason) {
        require(userId != target && users.find(target).isPresent(), "举报对象无效");
        if (orderId != null) {
            var order = orders.get(orderId, false);
            C2cOrderService.requireParticipant(userId, order);
            require(order.buyerUserId() == target || order.sellerUserId() == target, "举报对象不属于当前订单");
        }
        lockUser(users, userId, C2cProblem.conflict("账户不可用"));
        UUID targetId = id == null ? UUID.randomUUID() : id;
        var existing = reports.find(targetId, false);
        if (existing.isPresent()) {
            var c = existing.get();
            conflictIf(
                    c.userId() != userId
                            || c.targetUserId() != target
                            || !Objects.equals(orderId, c.orderId())
                            || !reason.equals(c.reason()),
                    "原举报内容不匹配");
            return targetId;
        }
        conflictIf(reports.recentCount(userId) >= 20, "今日举报较多，请等待客服处理");
        reports.insert(targetId, userId, target, orderId, reason);
        return targetId;
    }

    public Map<String, Object> reports(long userId, int limit, int offset) {
        return pageMap(
                reports.byUser(userId, limit + 1, offset),
                limit,
                offset,
                r ->
                        mapOf(
                                "reportId",
                                r.reportId().toString(),
                                "targetUserId",
                                str(r.targetUserId()),
                                "orderId",
                                text(r.orderId()),
                                "reason",
                                r.reason(),
                                "status",
                                r.status(),
                                "reviewReason",
                                r.reviewReason(),
                                "createdAt",
                                r.createdAt().toString()),
                false);
    }

    public List<Map<String, Object>> alerts(long userId) {
        return alerts.byUser(userId).stream()
                .map(r ->
                        mapOf(
                                "alertId",
                                r.id().toString(),
                                "marketId",
                                r.marketId().toString(),
                                "side",
                                r.side(),
                                "targetPrice",
                                r.targetPrice().toPlainString(),
                                "enabled",
                                r.enabled(),
                                "revision",
                                str(r.revision()),
                                "triggeredAt",
                                text(r.triggeredAt())))
                .toList();
    }

    @Transactional
    public UUID saveAlert(
            long userId,
            UUID id,
            long revision,
            UUID market,
            C2cOfferFilter.Side side,
            BigDecimal target,
            boolean enabled) {
        var config = markets.market(market, false);
        require(
                target.compareTo(config.minPrice()) >= 0
                        && target.compareTo(config.maxPrice()) <= 0,
                "预警价格超出市场范围");
        lockUser(users, userId, C2cProblem.conflict("账户不可用"));
        conflictIf(id == null && revision != 0, "预警版本无效");
        conflictIf(enabled && alerts.enabledCountExcept(userId, id) >= 20, "最多启用 20 条价格预警");
        if (id == null) {
            id = UUID.randomUUID();
            alerts.insert(id, userId, market, side.name(), target, enabled);
        } else
            conflictIf(
                    alerts.replace(id, userId, revision, market, side.name(), target, enabled) != 1,
                    "价格预警已变更，请刷新");
        return id;
    }

    @Transactional
    public void deleteAlert(long userId, UUID id) {
        alerts.delete(userId, id);
    }

    public Map<String, Object> notifications(long userId, Long before, int limit) {
        var rows = notifications.byUser(userId, before, limit + 1);
        var visible = rows.stream().limit(limit).toList();
        var items =
                visible.stream()
                        .map(r ->
                                Map.<String, Object>of(
                                        "notificationId",
                                        str(r.id()),
                                        "kind",
                                        r.kind(),
                                        "entityId",
                                        r.entityId().toString(),
                                        "details",
                                        r.details(),
                                        "read",
                                        r.read(),
                                        "createdAt",
                                        r.createdAt().toString()))
                        .toList();
        return mapOf(
                "items",
                items,
                "hasMore",
                rows.size() > limit,
                "nextBeforeId",
                rows.size() > limit ? str(visible.getLast().id()) : null,
                "unreadCount",
                str(notifications.unreadCount(userId)));
    }

    @Transactional
    public void readNotifications(long userId, long through) {
        notifications.readThrough(userId, through);
    }

    @Transactional
    public Map<String, Object> submitUnblockAppeal(JwtPrincipal user, String reason) {
        lockUser(users, user.userId(), C2cProblem.conflict("账户不可用"));
        var current =
                profiles.find(user.userId(), true)
                        .orElseThrow(() -> C2cProblem.conflict("当前账户暂无 C2C 档案"));
        conflictIf(!current.blacklisted(), "当前账户未被限制下单，无需申请解除");
        conflictIf("PENDING".equals(current.unblockAppealStatus()), "解除申请正在审核中，请勿重复提交");
        profiles.submitUnblockAppeal(user.userId(), reason);
        return profileView(profiles.find(user.userId(), false).orElseThrow(), user.userId());
    }

    private List<Map<String, Object>> escrow(long userId) {
        return funds.escrowByOwner(userId).stream()
                .map(r -> {
                    boolean known =
                            r.pending() == 0
                                    && r.failed() == 0
                                    && r.held().signum() >= 0
                                    && r.held().compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0;
                    return mapOf(
                            "asset",
                            r.asset(),
                            "assetScale",
                            str(r.assetScale()),
                            "confirmedEscrowUnits",
                            known ? r.held().toBigIntegerExact().toString() : null,
                            "pendingIntentCount",
                            str(r.pending()),
                            "requiresReview",
                            r.failed() > 0 || r.held().signum() < 0);
                })
                .toList();
    }

    private Profile profile(long userId, boolean lock) {
        return profiles.find(userId, lock)
                .orElseGet(() -> {
                    String id = str(userId);
                    return new Profile(
                            "用户" + id.substring(Math.max(0, id.length() - 6)), false, 0, 0);
                });
    }

    private Map<String, Object> profileView(Profile p, long userId) {
        return mapOf(
                "userId",
                str(userId),
                "nickname",
                p.nickname(),
                "receiveStrangers",
                p.strangers(),
                "verificationMinutes",
                p.verificationMinutes(),
                "timeoutStrikes",
                p.timeoutStrikes(),
                "blacklisted",
                p.blacklisted(),
                "blacklistReason",
                p.blacklistReason(),
                "unblockAppealStatus",
                p.unblockAppealStatus(),
                "unblockAppealReason",
                p.unblockAppealReason(),
                "unblockReviewNote",
                p.unblockReviewNote(),
                "revision",
                str(p.revision()));
    }

    private Map<String, Object> merchant(long userId) {
        return merchants
                .find(userId, false)
                .map(r ->
                        mapOf(
                                "status",
                                r.status(),
                                "tier",
                                r.tier(),
                                "application",
                                r.application(),
                                "reviewReason",
                                r.reviewReason(),
                                "targetFiat",
                                r.targetFiat(),
                                "targetAsset",
                                r.targetAsset(),
                                "premiumVerified",
                                r.premiumVerified(),
                                "freezeCompensation",
                                r.freezeCompensation(),
                                "bdContact",
                                r.bdContact(),
                                "revision",
                                str(r.revision())))
                .orElse(null);
    }
}
