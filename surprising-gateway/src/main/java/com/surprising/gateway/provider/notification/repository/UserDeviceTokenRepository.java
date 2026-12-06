package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.UserDeviceToken;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class UserDeviceTokenRepository {
    private final UserDeviceTokenJpaRepository jpa;

    public UserDeviceTokenRepository(UserDeviceTokenJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Transactional
    public void upsertToken(
            long userId,
            String deviceToken,
            String platform,
            String deviceName,
            String locale,
            Instant now) {
        String cleanPlatform = Guards.isBlank(platform) ? "ANDROID" : platform.trim().toUpperCase();
        String cleanLocale = Guards.isBlank(locale) ? "en-US" : locale.trim();
        jpa.disableTokenForOtherUsers(now, deviceToken, userId);
        jpa.upsertUserToken(userId, deviceToken, cleanPlatform, deviceName, cleanLocale, now);
    }

    public boolean unregisterToken(long userId, String deviceToken, Instant now) {
        return jpa.unregister(now, userId, deviceToken) > 0;
    }

    public List<UserDeviceToken> findActiveTokens(long userId) {
        return jpa.findByUserIdAndEnabledTrueOrderByLastActiveAtDesc(userId).stream()
                .map(UserDeviceTokenEntity::toModel)
                .toList();
    }

    public List<UserDeviceToken> findUserDevices(long userId) {
        return jpa.findTop20ByUserIdOrderByLastActiveAtDesc(userId).stream()
                .map(UserDeviceTokenEntity::toModel)
                .toList();
    }
}
