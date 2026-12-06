package com.surprising.gateway.provider.notification.repository;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface UserDeviceTokenJpaRepository extends JpaRepository<UserDeviceTokenEntity, Long> {
    List<UserDeviceTokenEntity> findByUserIdAndEnabledTrueOrderByLastActiveAtDesc(long userId);

    List<UserDeviceTokenEntity> findTop20ByUserIdOrderByLastActiveAtDesc(long userId);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_user_device_tokens SET enabled = false, updated_at = :now WHERE"
                            + " device_token = :deviceToken AND user_id <> :userId",
            nativeQuery = true)
    int disableTokenForOtherUsers(
            @Param("now") Instant now,
            @Param("deviceToken") String deviceToken,
            @Param("userId") long userId);

    @Modifying
    @Transactional
    @Query(
            value =
                    """
                    INSERT INTO gateway_user_device_tokens (user_id, device_token, platform, device_name, locale, enabled, last_active_at, created_at, updated_at)
                    VALUES (:userId, :deviceToken, :platform, :deviceName, :locale, true, :now, :now, :now)
                    ON CONFLICT (user_id, device_token) DO UPDATE SET
                        platform = EXCLUDED.platform, device_name = COALESCE(EXCLUDED.device_name, gateway_user_device_tokens.device_name),
                        locale = EXCLUDED.locale, enabled = true, last_active_at = EXCLUDED.last_active_at, updated_at = EXCLUDED.updated_at\
                    """,
            nativeQuery = true)
    void upsertUserToken(
            @Param("userId") long userId,
            @Param("deviceToken") String deviceToken,
            @Param("platform") String platform,
            @Param("deviceName") String deviceName,
            @Param("locale") String locale,
            @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_user_device_tokens SET enabled = false, updated_at = :now WHERE"
                            + " user_id = :userId AND device_token = :deviceToken",
            nativeQuery = true)
    int unregister(
            @Param("now") Instant now,
            @Param("userId") long userId,
            @Param("deviceToken") String deviceToken);
}
