package com.surprising.gateway.provider.notification.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class NotificationModels {
    private NotificationModels() {}

    /** 用户通知接收偏好设置模型 */
    public record NotificationPreference(
            long userId,
            boolean marketVolatilityPush,
            boolean marketVolatilityInApp,
            BigDecimal marketVolatilityThresholdPct,
            boolean securityLoginPush,
            boolean securityLoginEmail,
            boolean tradingFillPush,
            boolean tradingFillInApp,
            boolean liquidationRiskPush,
            boolean liquidationRiskInApp,
            boolean assetTransferPush,
            boolean assetTransferInApp,
            boolean c2cOrderPush,
            boolean c2cOrderInApp,
            boolean telegramEnabled,
            boolean telegramSecurityAlert,
            boolean telegramAssetTransfer,
            boolean telegramLiquidationRisk,
            boolean telegramTradingFill,
            boolean telegramC2cOrder,
            boolean telegramMarketVolatility,
            boolean telegramKycStatus,
            Instant updatedAt) {
        public NotificationPreference(
                long userId,
                boolean marketVolatilityPush,
                boolean marketVolatilityInApp,
                BigDecimal marketVolatilityThresholdPct,
                boolean securityLoginPush,
                boolean securityLoginEmail,
                boolean tradingFillPush,
                boolean tradingFillInApp,
                boolean liquidationRiskPush,
                boolean liquidationRiskInApp,
                boolean assetTransferPush,
                boolean assetTransferInApp,
                boolean c2cOrderPush,
                boolean c2cOrderInApp,
                Instant updatedAt) {
            this(
                    userId,
                    marketVolatilityPush,
                    marketVolatilityInApp,
                    marketVolatilityThresholdPct,
                    securityLoginPush,
                    securityLoginEmail,
                    tradingFillPush,
                    tradingFillInApp,
                    liquidationRiskPush,
                    liquidationRiskInApp,
                    assetTransferPush,
                    assetTransferInApp,
                    c2cOrderPush,
                    c2cOrderInApp,
                    false,
                    true,
                    true,
                    true,
                    false,
                    true,
                    false,
                    true,
                    updatedAt);
        }

        public static NotificationPreference defaultForUser(long userId) {
            return new NotificationPreference(
                    userId,
                    true,
                    true,
                    new BigDecimal("5.00"),
                    true,
                    true,
                    true,
                    true,
                    true,
                    true,
                    true,
                    true,
                    true,
                    true,
                    false,
                    true,
                    true,
                    true,
                    false,
                    true,
                    false,
                    true,
                    Instant.now());
        }
    }

    /** 系统推送出件箱条目 */
    public record PushOutboxItem(
            UUID pushId,
            long userId,
            String deviceToken,
            String platform,
            String category,
            String title,
            String body,
            String route,
            String routeParams,
            String status,
            int attempts,
            Instant nextAttemptAt,
            String lastError,
            String idempotencyKey,
            Instant createdAt,
            Instant sentAt) {}

    /** 客户端推送设备标识与环境配置 */
    public record UserDeviceToken(
            long tokenId,
            long userId,
            String deviceToken,
            String platform,
            String deviceName,
            String locale,
            boolean enabled,
            Instant lastActiveAt,
            Instant createdAt,
            Instant updatedAt) {}
}
