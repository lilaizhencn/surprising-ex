package com.surprising.gateway.provider.notification.repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface NotificationPreferenceJpaRepository
        extends JpaRepository<NotificationPreferenceEntity, Long> {
    @Modifying
    @Transactional
    @Query(
            value =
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
                    """,
            nativeQuery = true)
    void upsert(
            @Param("userId") long userId,
            @Param("mvPush") boolean mvPush,
            @Param("mvInApp") boolean mvInApp,
            @Param("mvThreshold") BigDecimal mvThreshold,
            @Param("secPush") boolean secPush,
            @Param("secEmail") boolean secEmail,
            @Param("fillPush") boolean fillPush,
            @Param("fillInApp") boolean fillInApp,
            @Param("liqPush") boolean liqPush,
            @Param("liqInApp") boolean liqInApp,
            @Param("trPush") boolean trPush,
            @Param("trInApp") boolean trInApp,
            @Param("c2cPush") boolean c2cPush,
            @Param("c2cInApp") boolean c2cInApp,
            @Param("now") Instant now);

    @Query(
            value =
                    "SELECT user_id FROM gateway_user_notification_preferences WHERE"
                        + " (market_volatility_push = true OR market_volatility_in_app = true) AND"
                        + " market_volatility_threshold_pct <= :absChangePct LIMIT :limit",
            nativeQuery = true)
    List<Long> findVolatilityAlertUserIds(
            @Param("absChangePct") BigDecimal absChangePct, @Param("limit") int limit);
}
