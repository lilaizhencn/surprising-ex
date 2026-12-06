package com.surprising.gateway.c2c.model;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.provider.auth.model.AuthModels.AdminApprovalReference;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class C2cModels {
    private C2cModels() {}

    public record C2cAd(
            UUID id,
            long makerUserId,
            UUID marketId,
            String side,
            BigDecimal price,
            long totalUnits,
            long availableUnits,
            long reservedUnits,
            long completedUnits,
            long closedUnits,
            BigDecimal minFiat,
            BigDecimal maxFiat,
            List<String> methods,
            List<UUID> accounts,
            int paymentWindowSeconds,
            String terms,
            int minCompleted,
            String status,
            long revision) {}

    /** Controller已校验并规范化的广告资料；市场额度、资格、精度和托管仍由Service决定。 */
    public record C2cAdPublish(
            UUID marketId,
            Side side,
            BigDecimal price,
            BigDecimal quantity,
            BigDecimal minFiat,
            BigDecimal maxFiat,
            List<String> methodCodes,
            List<UUID> paymentAccountIds,
            int paymentWindowSeconds,
            String terms,
            int minCompleted) {
        public enum Side {
            BUY,
            SELL
        }
    }

    /** Controller 绑定的审批引用及请求事实；正文单独保持原始字节。 */
    public record C2cAdminRequest(
            AdminApprovalReference approval,
            String method,
            String path,
            String query,
            String userAgent,
            String ip) {}

    /** 订单双方可见的申诉时间线；不包含后台审批人与审批记录身份。 */
    public record C2cAppealTimeline(
            UUID appealId,
            long openerUserId,
            String reason,
            String status,
            String decision,
            String decisionReason,
            Instant createdAt,
            Instant resolvedAt) {}

    public record C2cAttachment(
            UUID id,
            long user,
            UUID order,
            UUID conversation,
            String purpose,
            String key,
            String mime,
            int bytes,
            String sha256,
            String name,
            String status) {}

    public record C2cAttachmentContent(byte[] bytes, String mime, String filename) {}

    public record C2cBondConfirmation(C2cMerchantBond bond, String intentStatus) {}

    public record C2cBondDeposit(
            UUID requestId, long policyRevision, String emailCode, String totpCode) {}

    public record C2cBondPolicy(String asset, long amountUnits, long assetScale, long revision) {}

    public record C2cBondPolicyChange(long revision, String asset, BigDecimal amount) {}

    public record C2cConfiguration(
            boolean enabled, long escrowUserId, long feeUserId, int maxActiveAds, long revision) {}

    public record C2cConfigurationChange(long revision, boolean enabled, int maxActiveAds) {}

    public record C2cConversation(UUID id, long low, long high, UUID orderId) {
        public long peer(long user) {
            return user == low ? high : low;
        }
    }

    public record C2cFundTotals(String asset, BigDecimal escrow, BigDecimal fees) {}

    /** 市场配置与币种权威精度的只读投影，不保存第二份资产配置。 */
    public record C2cMarket(
            UUID id,
            String asset,
            long assetScale,
            String fiat,
            int fiatDecimals,
            boolean enabled,
            BigDecimal minFiat,
            BigDecimal maxFiat,
            BigDecimal minPrice,
            BigDecimal maxPrice,
            int buyerFeePpm,
            int paymentWindowSeconds,
            int maxOpenOrders,
            boolean requireKyc,
            int vipMinCompleted,
            long revision) {}

    /** Controller解析后的市场配置；资产精度仍从权威资产表读取，不能由请求指定。 */
    public record C2cMarketChange(
            UUID marketId,
            long revision,
            String asset,
            String fiat,
            int fiatDecimals,
            boolean enabled,
            BigDecimal minFiat,
            BigDecimal maxFiat,
            BigDecimal minPrice,
            BigDecimal maxPrice,
            int buyerFeePpm,
            int paymentWindowSeconds,
            int maxOpenOrders,
            boolean requireKyc,
            int vipMinCompleted) {}

    public record C2cMerchant(
            long userId,
            String status,
            String tier,
            String application,
            String reviewReason,
            String targetFiat,
            String targetAsset,
            boolean premiumVerified,
            boolean freezeCompensation,
            String bdContact,
            long revision,
            Instant createdAt,
            Instant updatedAt) {}

    public record C2cMerchantBond(
            UUID id,
            long userId,
            UUID requestId,
            String asset,
            long amountUnits,
            String status,
            long assetScale) {}

    public record C2cMerchantStats(
            long userId,
            String nickname,
            String status,
            String tier,
            boolean premiumVerified,
            boolean freezeCompensation,
            long completed,
            long ended,
            long total,
            BigDecimal paidSeconds,
            BigDecimal releasedSeconds) {}

    public record C2cMessage(
            long id,
            UUID conversation,
            Long sender,
            UUID request,
            String text,
            UUID attachment,
            String kind,
            Instant createdAt) {}

    public record C2cOffer(
            C2cAd ad,
            String nickname,
            String tier,
            boolean premiumVerified,
            boolean freezeCompensation,
            long completed,
            long ended,
            long completedTotal,
            BigDecimal paidSeconds,
            BigDecimal releasedSeconds) {}

    /** Controller已完成格式和范围校验的筛选；市场精度与VIP资格仍由业务Service判断。 */
    public record C2cOfferFilter(
            UUID marketId,
            Side side,
            BigDecimal amount,
            String method,
            Long merchantId,
            boolean vipOnly,
            int minCompleted,
            int minCompletionRate,
            int maxPaymentSeconds,
            Sort sort,
            int limit,
            int offset) {
        public enum Side {
            BUY,
            SELL
        }

        public enum Sort {
            PRICE,
            COMPLETED
        }
    }

    public record C2cOrder(
            UUID id,
            UUID quoteId,
            UUID adId,
            UUID marketId,
            long creatorUserId,
            long buyerUserId,
            long sellerUserId,
            long quantityUnits,
            long feeUnits,
            BigDecimal fiatAmount,
            BigDecimal price,
            UUID paymentAccountId,
            String paymentCiphertext,
            int paymentWindowSeconds,
            String terms,
            C2cOrderStatus status,
            String requestedTerminal,
            Instant paymentExpiresAt,
            Instant paidAt,
            Instant completedAt,
            Instant canceledAt,
            String cancelReason,
            long revision,
            Instant createdAt) {}

    /** 事件元信息有明确类型，details保留该事件的JSON文档，不反向作为业务命令。 */
    public record C2cOrderEvent(
            long id, Long actorUserId, String type, JsonNode details, Instant createdAt) {}

    /** 下单聚合已确定的交易双方、价格、费用与收款快照；Repository只负责写入这些事实。 */
    public record C2cOrderPlacement(
            UUID id,
            UUID quoteId,
            UUID adId,
            UUID marketId,
            long creatorUserId,
            long buyerUserId,
            long sellerUserId,
            long quantityUnits,
            long feeUnits,
            BigDecimal fiatAmount,
            BigDecimal price,
            UUID paymentAccountId,
            String paymentCiphertext,
            int paymentWindowSeconds,
            String terms,
            C2cOrderStatus status,
            Instant paymentExpiresAt) {}

    /** SQL 中的订单流程；资产是否实际移动只由对应 Core 资金指令的已提交结果决定。 */
    public enum C2cOrderStatus {
        RESERVING,
        PAYMENT_PENDING,
        PAID,
        APPEALED,
        RELEASE_PENDING,
        REFUND_PENDING,
        COMPLETED,
        CANCELED,
        EXPIRED,
        FAILED;

        public boolean terminal() {
            return this == COMPLETED || this == CANCELED || this == EXPIRED || this == FAILED;
        }

        public void requirePayment() {
            if (this != PAYMENT_PENDING) throw C2cProblem.conflict("当前订单不能标记付款");
        }

        public void requireRelease() {
            if (this != PAID) throw C2cProblem.conflict("核对到账并确认付款状态后才能放币");
        }

        public void requireCancellation() {
            if (this != PAYMENT_PENDING) throw C2cProblem.conflict("只有待付款订单可以直接取消；已付款请发起申诉");
        }

        public void requireAppeal() {
            if (this != PAYMENT_PENDING && this != PAID) throw C2cProblem.conflict("当前订单不能申诉");
        }
    }

    /** 当前有界页的响应；额外读取的一条只用于判断 hasMore，不返回给调用者。 */
    public record C2cPage<T>(List<T> items, boolean hasMore, int offset) {}

    /** 持久收款事实；HTTP只能通过脱敏视图或授权解密结果返回，禁止直接序列化本记录。 */
    public record C2cPaymentAccount(
            UUID id,
            long userId,
            String fiat,
            String method,
            String ciphertext,
            String maskedLabel,
            String status,
            long revision) {}

    /** 已绑定的资料与银行格式事实；该布尔值由服务端生成，不接受客户端提交。 */
    public record C2cPaymentAccountInput(Details details, boolean bankDetailsComplete) {
        public record Details(
                String holderName, String accountNumber, String bankName, UUID qrAttachmentId) {}
    }

    /** 授权后解密得到的明确字段；不包含密文、内部用途标记或用户身份声明。 */
    public record C2cPaymentDetails(
            String fiat,
            String methodCode,
            String holderName,
            String accountNumber,
            String bankName,
            UUID qrAttachmentId) {}

    /** 加密资料的持久格式，只由付款Service验证后转换为公开解密结果。 */
    public record C2cPaymentEnvelope(
            String purpose,
            String userId,
            String fiat,
            String methodCode,
            String holderName,
            String accountNumber,
            String bankName,
            UUID qrAttachmentId) {}

    public record C2cPaymentMethod(
            String code,
            String label,
            boolean enabled,
            List<String> currencies,
            boolean requiresBankName,
            boolean supportsQr,
            long revision) {}

    /** 可用于当前广告的脱敏收款选项，不选择或返回密文及完整账号。 */
    public record C2cPaymentOption(UUID accountId, String methodCode, String maskedLabel) {}

    /** 本轮已锁定的预警及通知所需市场字段，仅在当前业务事务内使用。 */
    public record C2cPriceAlertTrigger(
            UUID id,
            long userId,
            UUID marketId,
            String asset,
            String fiat,
            String side,
            BigDecimal targetPrice) {}

    public record C2cQuickQuoteSpec(
            UUID marketId,
            C2cOfferFilter.Side side,
            BigDecimal amount,
            String methodCode,
            UUID paymentAccountId) {}

    public record C2cQuote(
            UUID id,
            long userId,
            UUID adId,
            long adRevision,
            long marketRevision,
            long quantityUnits,
            long feeUnits,
            BigDecimal fiatAmount,
            BigDecimal price,
            UUID paymentAccountId,
            long accountRevision,
            Instant expiresAt) {}

    public record C2cReadPosition(long userId, long messageId, long eventId, long revision) {}

    /** 只读核对结果；期望值由已确认意图聚合，实际值来自SPOT权威账户查询，不保存派生余额。 */
    public record C2cReconciliation(
            Status status, long pending, long failed, String reason, List<Asset> assets) {
        public enum Status {
            PENDING,
            REVIEW_REQUIRED,
            UNAVAILABLE,
            MATCHED,
            MISMATCH
        }

        public record Asset(
                String asset,
                BigDecimal expectedEscrow,
                long actualEscrow,
                long escrowLocked,
                BigDecimal expectedFees,
                long actualFees,
                long feeLocked,
                boolean matches) {}
    }

    public record C2cUserOrderFilter(
            Scope scope, UUID marketId, Side side, UUID orderId, int limit, int offset) {
        public enum Scope {
            ONGOING,
            APPEALED,
            ENDED,
            ALL
        }

        public enum Side {
            BUY,
            SELL,
            ALL
        }
    }

    /** 所有 C2C 表单共用的安全验证输入；不进入请求指纹、审计正文或资金意图。 */
    public record C2cVerification(String emailCode, String totpCode) {
        public C2cVerification {
            emailCode = emailCode == null ? "" : emailCode.trim();
            totpCode = totpCode == null ? "" : totpCode.trim();
            Guards.rejectIf(emailCode.length() > 12 || totpCode.length() > 12, "安全验证码格式无效");
        }

        public static C2cVerification orEmpty(C2cVerification value) {
            return value == null ? new C2cVerification("", "") : value;
        }
    }
}
