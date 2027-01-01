package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import com.surprising.jdbc.JdbcRows;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Slf4j
public class NotificationPreferenceRepository {
    private static final BigDecimal DEFAULT_THRESHOLD = new BigDecimal("5.00");
    private final JdbcClient jdbc;

    public NotificationPreferenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void ensureTelegramColumns() {
        try {
            jdbc.sql(
                            """
                            ALTER TABLE gateway_user_notification_preferences
                                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                                ADD COLUMN IF NOT EXISTS telegram_security_alert BOOLEAN NOT NULL DEFAULT TRUE,
                                ADD COLUMN IF NOT EXISTS telegram_asset_transfer BOOLEAN NOT NULL DEFAULT TRUE,
                                ADD COLUMN IF NOT EXISTS telegram_liquidation_risk BOOLEAN NOT NULL DEFAULT TRUE,
                                ADD COLUMN IF NOT EXISTS telegram_trading_fill BOOLEAN NOT NULL DEFAULT FALSE,
                                ADD COLUMN IF NOT EXISTS telegram_c2c_order BOOLEAN NOT NULL DEFAULT TRUE,
                                ADD COLUMN IF NOT EXISTS telegram_market_volatility BOOLEAN NOT NULL DEFAULT FALSE,
                                ADD COLUMN IF NOT EXISTS telegram_kyc_status BOOLEAN NOT NULL DEFAULT TRUE
                            """)
                    .update();
        } catch (Exception ex) {
            log.warn("ensureTelegramColumns skipped: {}", ex.getMessage());
        }
    }

    public NotificationPreference findByUserId(long userId) {
        return jdbc.sql("SELECT * FROM gateway_user_notification_preferences WHERE user_id = ?")
                .param(userId)
                .query(JdbcRows.mapperFor(NotificationPreference.class))
                .optional()
                .orElseGet(() -> NotificationPreference.defaultForUser(userId));
    }

    @Transactional
    public void setTelegramEnabled(long userId, boolean enabled, Instant now) {
        NotificationPreference current = findByUserId(userId);
        NotificationPreference next =
                new NotificationPreference(
                        userId,
                        current.marketVolatilityPush(),
                        current.marketVolatilityInApp(),
                        current.marketVolatilityThresholdPct(),
                        current.securityLoginPush(),
                        current.securityLoginEmail(),
                        current.tradingFillPush(),
                        current.tradingFillInApp(),
                        current.liquidationRiskPush(),
                        current.liquidationRiskInApp(),
                        current.assetTransferPush(),
                        current.assetTransferInApp(),
                        current.c2cOrderPush(),
                        current.c2cOrderInApp(),
                        enabled,
                        current.telegramSecurityAlert(),
                        current.telegramAssetTransfer(),
                        current.telegramLiquidationRisk(),
                        current.telegramTradingFill(),
                        current.telegramC2cOrder(),
                        current.telegramMarketVolatility(),
                        current.telegramKycStatus(),
                        now);
        upsert(next, now);
    }

    @Transactional
    public void upsert(NotificationPreference p, Instant now) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_user_notification_preferences (
                            user_id, market_volatility_push, market_volatility_in_app, market_volatility_threshold_pct,
                            security_login_push, security_login_email, trading_fill_push, trading_fill_in_app,
                            liquidation_risk_push, liquidation_risk_in_app, asset_transfer_push, asset_transfer_in_app,
                            c2c_order_push, c2c_order_in_app,
                            telegram_enabled, telegram_security_alert, telegram_asset_transfer,
                            telegram_liquidation_risk, telegram_trading_fill, telegram_c2c_order,
                            telegram_market_volatility, telegram_kyc_status,
                            created_at, updated_at
                        ) VALUES (:userId, :mvPush, :mvInApp, :mvThreshold, :secPush, :secEmail, :fillPush, :fillInApp,
                                  :liqPush, :liqInApp, :trPush, :trInApp, :c2cPush, :c2cInApp,
                                  :tgEnabled, :tgSec, :tgAsset, :tgLiq, :tgFill, :tgC2c, :tgVol, :tgKyc,
                                  :now, :now)
                        ON CONFLICT (user_id) DO UPDATE SET
                            market_volatility_push = EXCLUDED.market_volatility_push, market_volatility_in_app = EXCLUDED.market_volatility_in_app,
                            market_volatility_threshold_pct = EXCLUDED.market_volatility_threshold_pct,
                            security_login_push = EXCLUDED.security_login_push, security_login_email = EXCLUDED.security_login_email,
                            trading_fill_push = EXCLUDED.trading_fill_push, trading_fill_in_app = EXCLUDED.trading_fill_in_app,
                            liquidation_risk_push = EXCLUDED.liquidation_risk_push, liquidation_risk_in_app = EXCLUDED.liquidation_risk_in_app,
                            asset_transfer_push = EXCLUDED.asset_transfer_push, asset_transfer_in_app = EXCLUDED.asset_transfer_in_app,
                            c2c_order_push = EXCLUDED.c2c_order_push, c2c_order_in_app = EXCLUDED.c2c_order_in_app,
                            telegram_enabled = EXCLUDED.telegram_enabled,
                            telegram_security_alert = EXCLUDED.telegram_security_alert,
                            telegram_asset_transfer = EXCLUDED.telegram_asset_transfer,
                            telegram_liquidation_risk = EXCLUDED.telegram_liquidation_risk,
                            telegram_trading_fill = EXCLUDED.telegram_trading_fill,
                            telegram_c2c_order = EXCLUDED.telegram_c2c_order,
                            telegram_market_volatility = EXCLUDED.telegram_market_volatility,
                            telegram_kyc_status = EXCLUDED.telegram_kyc_status,
                            updated_at = EXCLUDED.updated_at\
                        """)
                .param("userId", p.userId())
                .param("mvPush", p.marketVolatilityPush())
                .param("mvInApp", p.marketVolatilityInApp())
                .param(
                        "mvThreshold",
                        p.marketVolatilityThresholdPct() != null
                                ? p.marketVolatilityThresholdPct()
                                : DEFAULT_THRESHOLD)
                .param("secPush", p.securityLoginPush())
                .param("secEmail", p.securityLoginEmail())
                .param("fillPush", p.tradingFillPush())
                .param("fillInApp", p.tradingFillInApp())
                .param("liqPush", p.liquidationRiskPush())
                .param("liqInApp", p.liquidationRiskInApp())
                .param("trPush", p.assetTransferPush())
                .param("trInApp", p.assetTransferInApp())
                .param("c2cPush", p.c2cOrderPush())
                .param("c2cInApp", p.c2cOrderInApp())
                .param("tgEnabled", p.telegramEnabled())
                .param("tgSec", p.telegramSecurityAlert())
                .param("tgAsset", p.telegramAssetTransfer())
                .param("tgLiq", p.telegramLiquidationRisk())
                .param("tgFill", p.telegramTradingFill())
                .param("tgC2c", p.telegramC2cOrder())
                .param("tgVol", p.telegramMarketVolatility())
                .param("tgKyc", p.telegramKycStatus())
                .param("now", JdbcRows.timestamp(now))
                .update();
    }

    public List<Long> findVolatilityAlertUserIds(BigDecimal absChangePct, int limit) {
        return jdbc.sql(
                        """
                        SELECT user_id FROM gateway_user_notification_preferences
                        WHERE (market_volatility_push = true OR market_volatility_in_app = true)
                        AND market_volatility_threshold_pct <= :absChangePct
                        LIMIT :limit
                        """)
                .param("absChangePct", absChangePct)
                .param("limit", limit)
                .query(Long.class)
                .list();
    }
}
