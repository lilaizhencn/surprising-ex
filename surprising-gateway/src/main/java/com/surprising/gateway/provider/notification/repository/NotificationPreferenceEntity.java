package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.*;

@Entity
@Table(name = "gateway_user_notification_preferences")
@Getter
@Setter
@NoArgsConstructor
public class NotificationPreferenceEntity {
    @Id
    @Column(name = "user_id")
    private long userId;

    @Column(name = "market_volatility_push")
    private boolean marketVolatilityPush;

    @Column(name = "market_volatility_in_app")
    private boolean marketVolatilityInApp;

    @Column(name = "market_volatility_threshold_pct")
    private BigDecimal marketVolatilityThresholdPct;

    @Column(name = "security_login_push")
    private boolean securityLoginPush;

    @Column(name = "security_login_email")
    private boolean securityLoginEmail;

    @Column(name = "trading_fill_push")
    private boolean tradingFillPush;

    @Column(name = "trading_fill_in_app")
    private boolean tradingFillInApp;

    @Column(name = "liquidation_risk_push")
    private boolean liquidationRiskPush;

    @Column(name = "liquidation_risk_in_app")
    private boolean liquidationRiskInApp;

    @Column(name = "asset_transfer_push")
    private boolean assetTransferPush;

    @Column(name = "asset_transfer_in_app")
    private boolean assetTransferInApp;

    @Column(name = "c2c_order_push")
    private boolean c2cOrderPush;

    @Column(name = "c2c_order_in_app")
    private boolean c2cOrderInApp;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    NotificationPreference toModel() {
        return new NotificationPreference(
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
                updatedAt);
    }
}
