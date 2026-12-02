package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationPreference;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationPreferenceRepository {

    private final NotificationPreferenceJpaRepository jpa;

    public NotificationPreferenceRepository(NotificationPreferenceJpaRepository jpa) {
        this.jpa = jpa;
    }

    public NotificationPreference findByUserId(long userId) {
        return jpa.findById(userId)
                .map(NotificationPreferenceEntity::toModel)
                .orElseGet(() -> NotificationPreference.defaultForUser(userId));
    }

    public void upsert(NotificationPreference pref, Instant now) {
        BigDecimal threshold = pref.marketVolatilityThresholdPct() != null
                ? pref.marketVolatilityThresholdPct()
                : new BigDecimal("5.00");
        jpa.upsert(pref.userId(),
                pref.marketVolatilityPush(), pref.marketVolatilityInApp(), threshold,
                pref.securityLoginPush(), pref.securityLoginEmail(),
                pref.tradingFillPush(), pref.tradingFillInApp(),
                pref.liquidationRiskPush(), pref.liquidationRiskInApp(),
                pref.assetTransferPush(), pref.assetTransferInApp(),
                pref.c2cOrderPush(), pref.c2cOrderInApp(), now);
    }

    public List<Long> findVolatilityAlertUserIds(BigDecimal absChangePct, int limit) {
        return jpa.findVolatilityAlertUserIds(absChangePct, limit);
    }
}
