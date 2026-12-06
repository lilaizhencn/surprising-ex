package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationPreferenceRepository {
    private static final BigDecimal DEFAULT_THRESHOLD = new BigDecimal("5.00");
    private final NotificationPreferenceJpaRepository jpa;

    public NotificationPreferenceRepository(NotificationPreferenceJpaRepository jpa) {
        this.jpa = jpa;
    }

    public NotificationPreference findByUserId(long userId) {
        return jpa.findById(userId)
                .map(NotificationPreferenceEntity::toModel)
                .orElseGet(() -> NotificationPreference.defaultForUser(userId));
    }

    public void upsert(NotificationPreference p, Instant now) {
        jpa.upsert(
                p.userId(),
                p.marketVolatilityPush(),
                p.marketVolatilityInApp(),
                p.marketVolatilityThresholdPct() != null
                        ? p.marketVolatilityThresholdPct()
                        : DEFAULT_THRESHOLD,
                p.securityLoginPush(),
                p.securityLoginEmail(),
                p.tradingFillPush(),
                p.tradingFillInApp(),
                p.liquidationRiskPush(),
                p.liquidationRiskInApp(),
                p.assetTransferPush(),
                p.assetTransferInApp(),
                p.c2cOrderPush(),
                p.c2cOrderInApp(),
                now);
    }

    public List<Long> findVolatilityAlertUserIds(BigDecimal absChangePct, int limit) {
        return jpa.findVolatilityAlertUserIds(absChangePct, limit);
    }
}
