package com.surprising.gateway.provider.model;

import com.surprising.account.api.model.AccountApiModels.AccountType;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class GatewayModels {
    private GatewayModels() {}

    /** 数据库中保存的产品线接入意图，与本机连接状态分开。 */
    public record GatewayProductSetting(
            ProductLine productLine,
            boolean enabled,
            long configurationVersion,
            String updatedBy,
            String reason,
            Instant updatedAt) {}

    /** Controller完成Multipart绑定/格式校验后的文档；字节只在同步上传调用内交接。 */
    public record KycDocumentUpload(
            String documentType,
            byte[] content,
            String contentType,
            String filename,
            String extension) {}

    /** Controller从本机请求绑定的审计事实；不携带Servlet或持久化对象。 */
    public record LiquidityOperationMetadata(
            String reference, String reason, String requestPath, String clientIp) {}

    /** 已由请求入口解析的资产和精确原子单位，供安全估值使用。 */
    public record ProductTransferAmount(String asset, long amountUnits) {}

    public record ProductTransferCommand(
            long userId,
            String idempotencyKey,
            AccountType sourceAccountType,
            AccountType targetAccountType,
            String asset,
            long amountUnits,
            String referenceId,
            String reason,
            long recipientUserId) {
        public ProductTransferCommand(
                long userId,
                String idempotencyKey,
                AccountType sourceAccountType,
                AccountType targetAccountType,
                String asset,
                long amountUnits,
                String referenceId,
                String reason) {
            this(
                    userId,
                    idempotencyKey,
                    sourceAccountType,
                    targetAccountType,
                    asset,
                    amountUnits,
                    referenceId,
                    reason,
                    userId);
        }
    }

    public record ProductTransferResult(
            long transferId,
            long userId,
            long recipientUserId,
            String sourceAccountType,
            String targetAccountType,
            String asset,
            long amountUnits,
            String referenceId,
            ProductTransferStatus status,
            String errorCode,
            String errorMessage,
            Instant createdAt,
            Instant updatedAt) {
        public static ProductTransferResult from(
                long transferId,
                ProductTransferCommand command,
                ProductTransferStatus status,
                String errorCode,
                String errorMessage,
                Instant startedAt) {
            return new ProductTransferResult(
                    transferId,
                    command.userId(),
                    command.recipientUserId(),
                    command.sourceAccountType().name(),
                    command.targetAccountType().name(),
                    command.asset(),
                    command.amountUnits(),
                    command.referenceId(),
                    status,
                    errorCode,
                    errorMessage,
                    startedAt,
                    Instant.now());
        }
    }

    public enum ProductTransferStatus {
        PENDING,
        SOURCE_DEBITED,
        COMPLETED,
        FAILED;

        public boolean terminal() {
            return this == COMPLETED || this == FAILED;
        }
    }

    public record ProductTransferWireRequest(
            String sourceAccountType,
            String targetAccountType,
            String asset,
            java.math.BigDecimal amountUnits,
            String referenceId,
            String reason,
            Long recipientUserId) {}

    public record RouteResponse(
            String routeType,
            String service,
            String baseUrl,
            String targetPrefix,
            boolean privateRoute,
            boolean basicAuthConfigured) {}

    /** 已提交安全通知的一次投递租约；只在后台任务中使用，不作为用户接口返回。 */
    public record SecurityEmailDelivery(
            UUID notificationId,
            UUID leaseId,
            String recipient,
            String subject,
            String body,
            int attempts) {}

    public record SystemHealthItem(
            String routeType,
            String service,
            String baseUrl,
            String healthUrl,
            String targetPrefix,
            boolean privateRoute,
            boolean basicAuthConfigured,
            String status,
            Integer httpStatus,
            long latencyMs,
            String responseBody,
            String error) {}

    public record SystemHealthResponse(
            Instant generatedAt,
            int count,
            long up,
            long down,
            long unknown,
            List<SystemHealthItem> services) {}

    public record SystemRoutesResponse(
            Instant generatedAt,
            List<RouteResponse> publicRoutes,
            List<RouteResponse> adminRoutes) {}

    public record UserDeviceStatus(
            long sessionId,
            String deviceId,
            String userAgent,
            String ipAddress,
            String location,
            Instant lastSeen,
            boolean active,
            boolean current,
            boolean blocked) {
        public UserDeviceStatus(
                long sessionId,
                String deviceId,
                String userAgent,
                String ipAddress,
                Instant lastSeen,
                boolean active,
                boolean current,
                boolean blocked) {
            this(sessionId, deviceId, userAgent, ipAddress, null, lastSeen, active, current, blocked);
        }
    }

    public record UserIpStatus(
            String ipAddress, String location, long loginCount, Instant lastSeen, boolean blocked) {
        public UserIpStatus(
                String ipAddress, long loginCount, Instant lastSeen, boolean blocked) {
            this(ipAddress, null, loginCount, lastSeen, blocked);
        }
    }
}
