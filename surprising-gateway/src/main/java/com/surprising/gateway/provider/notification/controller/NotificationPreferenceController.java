package com.surprising.gateway.provider.notification.controller;

import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import com.surprising.gateway.provider.notification.service.NotificationPreferenceService;
import com.surprising.gateway.provider.notification.service.TelegramNotificationService;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/user/notification-preferences")
public class NotificationPreferenceController {
    private final NotificationPreferenceService preferenceService;
    private final TelegramNotificationService telegramNotificationService;

    @Autowired
    public NotificationPreferenceController(
            NotificationPreferenceService preferenceService,
            @Autowired(required = false) TelegramNotificationService telegramNotificationService) {
        this.preferenceService = preferenceService;
        this.telegramNotificationService = telegramNotificationService;
    }

    public record UpdatePreferenceRequest(
            Boolean marketVolatilityPush,
            Boolean marketVolatilityInApp,
            BigDecimal marketVolatilityThresholdPct,
            Boolean securityLoginPush,
            Boolean securityLoginEmail,
            Boolean tradingFillPush,
            Boolean tradingFillInApp,
            Boolean liquidationRiskPush,
            Boolean liquidationRiskInApp,
            Boolean assetTransferPush,
            Boolean assetTransferInApp,
            Boolean c2cOrderPush,
            Boolean c2cOrderInApp,
            Boolean telegramEnabled,
            Boolean telegramSecurityAlert,
            Boolean telegramAssetTransfer,
            Boolean telegramLiquidationRisk,
            Boolean telegramTradingFill,
            Boolean telegramC2cOrder,
            Boolean telegramMarketVolatility,
            Boolean telegramKycStatus) {}

    @GetMapping
    public NotificationPreference getMyPreferences(@CurrentUser long userId) {
        return preferenceService.getPreference(userId);
    }

    @PutMapping
    public NotificationPreference updateMyPreferences(
            @CurrentUser long userId, @RequestBody UpdatePreferenceRequest req) {
        NotificationPreference current = preferenceService.getPreference(userId);
        NotificationPreference updated =
                new NotificationPreference(
                        userId,
                        req.marketVolatilityPush() != null
                                ? req.marketVolatilityPush()
                                : current.marketVolatilityPush(),
                        req.marketVolatilityInApp() != null
                                ? req.marketVolatilityInApp()
                                : current.marketVolatilityInApp(),
                        req.marketVolatilityThresholdPct() != null
                                ? req.marketVolatilityThresholdPct()
                                : current.marketVolatilityThresholdPct(),
                        req.securityLoginPush() != null
                                ? req.securityLoginPush()
                                : current.securityLoginPush(),
                        req.securityLoginEmail() != null
                                ? req.securityLoginEmail()
                                : current.securityLoginEmail(),
                        req.tradingFillPush() != null
                                ? req.tradingFillPush()
                                : current.tradingFillPush(),
                        req.tradingFillInApp() != null
                                ? req.tradingFillInApp()
                                : current.tradingFillInApp(),
                        req.liquidationRiskPush() != null
                                ? req.liquidationRiskPush()
                                : current.liquidationRiskPush(),
                        req.liquidationRiskInApp() != null
                                ? req.liquidationRiskInApp()
                                : current.liquidationRiskInApp(),
                        req.assetTransferPush() != null
                                ? req.assetTransferPush()
                                : current.assetTransferPush(),
                        req.assetTransferInApp() != null
                                ? req.assetTransferInApp()
                                : current.assetTransferInApp(),
                        req.c2cOrderPush() != null ? req.c2cOrderPush() : current.c2cOrderPush(),
                        req.c2cOrderInApp() != null ? req.c2cOrderInApp() : current.c2cOrderInApp(),
                        req.telegramEnabled() != null
                                ? req.telegramEnabled()
                                : current.telegramEnabled(),
                        req.telegramSecurityAlert() != null
                                ? req.telegramSecurityAlert()
                                : current.telegramSecurityAlert(),
                        req.telegramAssetTransfer() != null
                                ? req.telegramAssetTransfer()
                                : current.telegramAssetTransfer(),
                        req.telegramLiquidationRisk() != null
                                ? req.telegramLiquidationRisk()
                                : current.telegramLiquidationRisk(),
                        req.telegramTradingFill() != null
                                ? req.telegramTradingFill()
                                : current.telegramTradingFill(),
                        req.telegramC2cOrder() != null
                                ? req.telegramC2cOrder()
                                : current.telegramC2cOrder(),
                        req.telegramMarketVolatility() != null
                                ? req.telegramMarketVolatility()
                                : current.telegramMarketVolatility(),
                        req.telegramKycStatus() != null
                                ? req.telegramKycStatus()
                                : current.telegramKycStatus(),
                        java.time.Instant.now());
        return preferenceService.updatePreference(updated);
    }

    @PostMapping("/telegram/test")
    public Map<String, Object> sendTelegramTest(@CurrentUser long userId) {
        if (telegramNotificationService == null) {
            return Map.of("sent", false, "reason", "Telegram 通知服务未启用");
        }
        return telegramNotificationService.sendTestNotification(userId);
    }
}
