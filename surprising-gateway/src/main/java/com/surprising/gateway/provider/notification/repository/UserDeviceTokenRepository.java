package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.UserDeviceToken;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class UserDeviceTokenRepository {
    private final JdbcClient jdbc;

    public UserDeviceTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
        jdbc.sql(
                        """
                        UPDATE gateway_user_device_tokens
                        SET enabled = false, updated_at = :now
                        WHERE device_token = :deviceToken
                        AND user_id <> :userId
                        """)
                .param("now", JdbcRows.timestamp(now))
                .param("deviceToken", deviceToken)
                .param("userId", userId)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO gateway_user_device_tokens (user_id, device_token, platform, device_name, locale, enabled, last_active_at, created_at, updated_at)
                        VALUES (:userId, :deviceToken, :platform, :deviceName, :locale, true, :now, :now, :now)
                        ON CONFLICT (user_id, device_token) DO UPDATE SET
                            platform = EXCLUDED.platform, device_name = COALESCE(EXCLUDED.device_name, gateway_user_device_tokens.device_name),
                            locale = EXCLUDED.locale, enabled = true, last_active_at = EXCLUDED.last_active_at, updated_at = EXCLUDED.updated_at\
                        """)
                .param("userId", userId)
                .param("deviceToken", deviceToken)
                .param("platform", cleanPlatform)
                .param("deviceName", deviceName)
                .param("locale", cleanLocale)
                .param("now", JdbcRows.timestamp(now))
                .update();
    }

    @Transactional
    public boolean unregisterToken(long userId, String deviceToken, Instant now) {
        return jdbc.sql(
                                """
                                UPDATE gateway_user_device_tokens
                                SET enabled = false, updated_at = :now
                                WHERE user_id = :userId
                                AND device_token = :deviceToken
                                """)
                        .param("now", JdbcRows.timestamp(now))
                        .param("userId", userId)
                        .param("deviceToken", deviceToken)
                        .update()
                > 0;
    }

    public List<UserDeviceToken> findActiveTokens(long userId) {
        return jdbc.sql(
                        "SELECT * FROM gateway_user_device_tokens WHERE user_id = ? AND enabled"
                                + " ORDER BY last_active_at DESC")
                .param(userId)
                .query(JdbcRows.mapperFor(UserDeviceToken.class))
                .list();
    }

    public List<UserDeviceToken> findUserDevices(long userId) {
        return jdbc.sql(
                        "SELECT * FROM gateway_user_device_tokens WHERE user_id = ? ORDER BY"
                                + " last_active_at DESC LIMIT 20")
                .param(userId)
                .query(JdbcRows.mapperFor(UserDeviceToken.class))
                .list();
    }
}
