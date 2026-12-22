package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import com.surprising.jdbc.JdbcRows;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class NotificationPreferenceRepository {
    private static final BigDecimal DEFAULT_THRESHOLD = new BigDecimal("5.00");
    private final JdbcClient jdbc;

    public NotificationPreferenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public NotificationPreference findByUserId(long userId) {
        return jdbc.sql("SELECT * FROM gateway_user_notification_preferences WHERE user_id = ?")
                .param(userId)
                .query(JdbcRows.mapperFor(NotificationPreference.class))
                .optional()
                .orElseGet(() -> NotificationPreference.defaultForUser(userId));
    }

    @Transactional
    public void upsert(NotificationPreference p, Instant now) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_user_notification_preferences (
                            user_id, market_volatility_push, market_volatility_in_app, market_volatility_threshold_pct,
                            security_login_push, security_login_email, trading_fill_push, trading_fill_in_app,
                            liquidation_risk_push, liquidation_risk_in_app, asset_transfer_push, asset_transfer_in_app,
                            c2c_order_push, c2c_order_in_app, created_at, updated_at
                        ) VALUES (:userId, :mvPush, :mvInApp, :mvThreshold, :secPush, :secEmail, :fillPush, :fillInApp,
                                  :liqPush, :liqInApp, :trPush, :trInApp, :c2cPush, :c2cInApp, :now, :now)
                        ON CONFLICT (user_id) DO UPDATE SET
                            market_volatility_push = EXCLUDED.market_volatility_push, market_volatility_in_app = EXCLUDED.market_volatility_in_app,
                            market_volatility_threshold_pct = EXCLUDED.market_volatility_threshold_pct,
                            security_login_push = EXCLUDED.security_login_push, security_login_email = EXCLUDED.security_login_email,
                            trading_fill_push = EXCLUDED.trading_fill_push, trading_fill_in_app = EXCLUDED.trading_fill_in_app,
                            liquidation_risk_push = EXCLUDED.liquidation_risk_push, liquidation_risk_in_app = EXCLUDED.liquidation_risk_in_app,
                            asset_transfer_push = EXCLUDED.asset_transfer_push, asset_transfer_in_app = EXCLUDED.asset_transfer_in_app,
                            c2c_order_push = EXCLUDED.c2c_order_push, c2c_order_in_app = EXCLUDED.c2c_order_in_app, updated_at = EXCLUDED.updated_at\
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
