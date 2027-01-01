package com.surprising.gateway.c2c.service;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.C2cAdminReviewModels.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.c2c.utils.C2cViews;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 审核与裁决只更改原业务对象。金额、资产及退款/收款人不来自后台表单。 */
@Service
@RequiredArgsConstructor
public class C2cAdminReviewService {
    private final C2cAdminAccessService access;
    private final C2cMerchantRepository merchants;
    private final C2cAppealRepository appeals;
    private final C2cPaymentAccountRepository paymentRows;
    private final C2cReportRepository reports;
    private final C2cMarketService markets;
    private final C2cAdsRepository adRows;
    private final C2cAdService ads;
    private final C2cOrdersRepository orderRows;
    private final C2cOrderService orders;
    private final C2cPaymentAccountService payments;
    private final C2cQueryService queries;
    private final ComplianceService compliance;
    private final GatewayUserRepository users;
    private C2cProfileRepository profileRows;
    private C2cNotificationRepository notificationRows;

    @Autowired(required = false)
    void setProfileRows(C2cProfileRepository profileRows) {
        this.profileRows = profileRows;
    }

    @Autowired(required = false)
    void setNotificationRows(C2cNotificationRepository notificationRows) {
        this.notificationRows = notificationRows;
    }

    @Transactional
    public Map<String, Object> merchant(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            long userId,
            MerchantDecision input) {
        var administrator = access.write(authorization, request, body);
        if (administrator.userId() == userId) throw C2cProblem.forbidden("不能审核本人的商家资格");
        Guards.rejectIf(!users.lockForNoKeyUpdate(userId), "用户不存在");
        var current =
                merchants
                        .find(userId, true)
                        .orElseThrow(() -> new IllegalArgumentException("商家申请不存在"));
        if (current.revision() != input.revision()) throw C2cProblem.conflict("商家状态已变更，请刷新");
        String state;
        String tier = current.tier();
        if ("APPROVE".equals(input.decision())) {
            markets.requireMerchantBond(userId);
            var user = users.find(userId).orElseThrow();
            var kyc = compliance.kyc(userId);
            if (!"NORMAL".equals(user.status())
                    || kyc == null
                    || !"VERIFIED".equals(kyc.status())
                    || (kyc.expiresAt() != null && !kyc.expiresAt().isAfter(Instant.now())))
                throw C2cProblem.conflict("用户当前没有有效身份认证或账户受限");
            Guards.rejectIf(
                    input.tier() == null || !List.of("VERIFIED", "VIP").contains(input.tier()),
                    "商家等级无效");
            state = "APPROVED";
            tier = input.tier();
        } else if ("REJECT".equals(input.decision()) && "PENDING".equals(current.status()))
            state = "REJECTED";
        else if ("SUSPEND".equals(input.decision())) {
            adRows.pauseByMerchant(userId);
            state = "SUSPENDED";
        } else throw new IllegalArgumentException("商家审核操作无效");
        merchants.review(userId, state, tier, input.reason(), administrator.userId());
        access.audit(administrator, request, body);
        return Map.of(
                "userId",
                Long.toString(userId),
                "status",
                state,
                "tier",
                tier,
                "revision",
                Long.toString(current.revision() + 1));
    }

    @Transactional
    public Map<String, Object> merchantAttributes(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            long userId,
            MerchantAttributesDecision input) {
        var administrator = access.write(authorization, request, body);
        Guards.rejectIf(!users.lockForNoKeyUpdate(userId), "用户不存在");
        var current =
                merchants
                        .find(userId, true)
                        .orElseThrow(() -> new IllegalArgumentException("商家不存在"));
        if (current.revision() != input.revision()) throw C2cProblem.conflict("商家状态已变更，请刷新");
        String bd = Guards.isBlank(input.bdContact()) ? null : input.bdContact().trim();
        merchants.updateAttributes(userId, input.premiumVerified(), input.freezeCompensation(), bd);
        access.audit(administrator, request, body);
        return Map.of(
                "userId",
                Long.toString(userId),
                "premiumVerified",
                input.premiumVerified(),
                "freezeCompensation",
                input.freezeCompensation(),
                "bdContact",
                Objects.requireNonNullElse(bd, ""),
                "revision",
                Long.toString(current.revision() + 1));
    }

    @Transactional
    public Map<String, Object> payment(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            UUID id,
            PaymentDecision input) {
        var administrator = access.write(authorization, request, body);
        var account = payment(id);
        if (account.userId() == administrator.userId()) throw C2cProblem.forbidden("不能审核本人的收款资料");
        long revision = input.revision();
        if ("DISABLE".equals(input.decision())) payments.disable(account.userId(), id, revision);
        else if ("APPROVE".equals(input.decision()) || "REJECT".equals(input.decision())) {
            Guards.rejectIf(
                    "APPROVE".equals(input.decision()) && !input.identityChecked(),
                    "请先核对收款实名与有效认证资料，并确认已完成核验");
            payments.review(
                    id,
                    revision,
                    "APPROVE".equals(input.decision()),
                    input.reason(),
                    administrator);
        } else throw new IllegalArgumentException("收款审核操作无效");
        access.audit(administrator, request, body);
        return C2cViews.paymentAccount(payments.get(account.userId(), id, false));
    }

    @Transactional
    public Map<String, Object> paymentDetails(
            String authorization, C2cAdminRequest request, UUID id) {
        var administrator = access.read(authorization, true);
        var account = payment(id);
        var result = new LinkedHashMap<>(C2cViews.paymentAccount(account));
        result.put("details", payments.details(account));
        result.put("manualIdentityVerificationRequired", true);
        var kyc = compliance.kyc(account.userId());
        result.put("kycStatus", kyc == null ? "UNVERIFIED" : kyc.status());
        result.put(
                "kycExpiresAt",
                kyc == null || kyc.expiresAt() == null ? null : kyc.expiresAt().toString());
        access.audit(administrator, request, null);
        return result;
    }

    public Map<String, Object> order(String authorization, UUID id) {
        access.read(authorization, false);
        return queries.adminOrder(id, false);
    }

    @Transactional
    public Map<String, Object> orderPayment(
            String authorization, C2cAdminRequest request, UUID id) {
        var administrator = access.read(authorization, true);
        var result = queries.adminOrder(id, true);
        access.audit(administrator, request, null);
        return result;
    }

    @Transactional
    public Map<String, Object> ad(
            String authorization, C2cAdminRequest request, byte[] body, UUID id, AdDecision input) {
        var administrator = access.write(authorization, request, body);
        Guards.rejectIf("CLOSE".equals(input.action()), "强制关闭与退款须使用双人审批入口");
        var ad = ads.moderate(id, input.revision(), input.action());
        access.audit(administrator, request, body);
        return C2cViews.ad(ad, markets.market(ad.marketId(), false), true);
    }

    @Transactional
    public Map<String, Object> closeAd(
            String authorization, C2cAdminRequest request, byte[] body, UUID id, AdDecision input) {
        Guards.rejectIf(!"CLOSE".equals(input.action()), "强制关闭操作无效");
        var approved = access.resolve(authorization, request, body);
        var owner = adRows.get(id, false).makerUserId();
        requireIndependent(approved, owner, owner);
        var ad = ads.closeByAdministrator(id, input.revision());
        access.audit(approved.administrator(), request, body);
        return C2cViews.ad(ad, markets.market(ad.marketId(), false), true);
    }

    @Transactional
    public Map<String, Object> appeal(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            UUID id,
            AppealDecision input) {
        var approved = access.resolve(authorization, request, body);
        UUID orderId = appeals.orderId(id).orElseThrow(() -> new IllegalArgumentException("申诉不存在"));
        var order = orderRows.get(orderId, false);
        requireIndependent(approved, order.buyerUserId(), order.sellerUserId());
        orders.resolveAppeal(
                id,
                input.decision(),
                input.reason(),
                approved.administrator().userId(),
                approved.approval().approvalId());
        applyAppealPenalty(order, input, approved.administrator().userId());
        access.audit(approved.administrator(), request, body);
        return queries.adminOrder(order.id(), false);
    }

    private void applyAppealPenalty(C2cOrder order, AppealDecision input, long administratorId) {
        String penalty =
                input.penalty() == null || input.penalty().isBlank()
                        ? "NONE"
                        : input.penalty().trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(penalty)) return;
        String penaltyReason = "纠纷裁决违约处罚：" + input.reason();
        switch (penalty) {
            case "BLACKLIST_BUYER" -> blacklistForDispute(order.buyerUserId(), order.id(), penaltyReason);
            case "BLACKLIST_SELLER" -> blacklistForDispute(order.sellerUserId(), order.id(), penaltyReason);
            case "SUSPEND_MERCHANT" -> suspendOrderMerchant(order, penaltyReason, administratorId);
            case "SUSPEND_AND_BLACKLIST" -> {
                long merchantId = suspendOrderMerchant(order, penaltyReason, administratorId);
                long targetId =
                        merchantId > 0
                                ? merchantId
                                : ("RELEASE".equals(input.decision())
                                        ? order.sellerUserId()
                                        : order.buyerUserId());
                blacklistForDispute(targetId, order.id(), penaltyReason);
            }
            default -> throw new IllegalArgumentException("无效的违约处罚选项: " + penalty);
        }
    }

    private void blacklistForDispute(long userId, UUID orderId, String reason) {
        if (profileRows != null) {
            profileRows.blacklistUser(userId, reason);
        }
        if (notificationRows != null) {
            notificationRows.insertOrderEvent(
                    userId, orderId, "BLACKLISTED", "因 C2C 纠纷裁决违约，您的 C2C 下单权限已被限制：" + reason);
        }
    }

    private long suspendOrderMerchant(C2cOrder order, String reason, long administratorId) {
        long merchantId = 0;
        var sellerMerchant = merchants.find(order.sellerUserId(), true);
        if (sellerMerchant.isPresent() && "APPROVED".equals(sellerMerchant.get().status())) {
            merchantId = order.sellerUserId();
        } else {
            var buyerMerchant = merchants.find(order.buyerUserId(), true);
            if (buyerMerchant.isPresent() && "APPROVED".equals(buyerMerchant.get().status())) {
                merchantId = order.buyerUserId();
            }
        }
        if (merchantId > 0) {
            var current = merchants.find(merchantId, true).orElseThrow();
            adRows.pauseByMerchant(merchantId);
            merchants.review(merchantId, "SUSPENDED", current.tier(), reason, administratorId);
            if (notificationRows != null) {
                notificationRows.insertOrderEvent(
                        merchantId,
                        order.id(),
                        "MERCHANT_SUSPENDED",
                        "因 C2C 纠纷违约，您的商家资格已被停用且保证金已风控锁定：" + reason);
            }
        }
        return merchantId;
    }

    @Transactional
    public Map<String, Object> report(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            UUID id,
            ReportDecision input) {
        var administrator = access.write(authorization, request, body);
        Guards.rejectIf(
                input.decision() == null
                        || !List.of("REVIEWED", "DISMISSED").contains(input.decision()),
                "举报结论无效");
        var current =
                reports.find(id, true).orElseThrow(() -> new IllegalArgumentException("举报不存在"));
        if (current.userId() == administrator.userId()
                || current.targetUserId() == administrator.userId())
            throw C2cProblem.forbidden("不能处理涉及本人的举报");
        if (!"OPEN".equals(current.status())) throw C2cProblem.conflict("举报已处理，请刷新");
        reports.decide(id, input.decision(), input.reason(), administrator.userId());
        access.audit(administrator, request, body);
        return Map.of("reportId", id.toString(), "status", input.decision());
    }

    public C2cPage<Map<String, Object>> blacklistAppeals(String status, int limit, int offset) {
        if (profileRows == null) return new C2cPage<>(List.of(), false, offset);
        var rows = profileRows.adminBlacklistAppeals(status, limit + 1, offset);
        return new C2cPage<>(rows.stream().limit(limit).toList(), rows.size() > limit, offset);
    }

    @Transactional
    public Map<String, Object> reviewBlacklistAppeal(
            String authorization,
            C2cAdminRequest request,
            byte[] body,
            long userId,
            ReportDecision input) {
        var administrator = access.write(authorization, request, body);
        Guards.rejectIf(
                input.decision() == null
                        || !List.of("APPROVE", "REJECT").contains(input.decision()),
                "解除审核结论无效");
        if (profileRows == null) throw C2cProblem.conflict("档案服务暂不可用");
        Guards.rejectIf(!users.lockForNoKeyUpdate(userId), "用户不存在");
        profileRows
                .find(userId, true)
                .orElseThrow(() -> new IllegalArgumentException("用户 C2C 档案不存在"));
        boolean approve = "APPROVE".equals(input.decision());
        profileRows.reviewUnblockAppeal(userId, approve, input.reason());
        access.audit(administrator, request, body);
        return Map.of("userId", Long.toString(userId), "status", approve ? "APPROVED" : "REJECTED");
    }

    private C2cPaymentAccount payment(UUID id) {
        long owner =
                paymentRows.owner(id).orElseThrow(() -> new IllegalArgumentException("收款资料不存在"));
        return payments.get(owner, id, false);
    }

    private static void requireIndependent(
            C2cAdminAccessService.Approved approved, long buyer, long seller) {
        long operator = approved.administrator().userId(),
                reviewer = approved.approval().approverUserId();
        if (operator == buyer || operator == seller || reviewer == buyer || reviewer == seller)
            throw C2cProblem.forbidden("裁决人与审批人均不能参与当前交易");
    }
}
