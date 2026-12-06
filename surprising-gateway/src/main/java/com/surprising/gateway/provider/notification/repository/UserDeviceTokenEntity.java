package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.UserDeviceToken;
import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity
@Table(name = "gateway_user_device_tokens")
@Getter
@Setter
@NoArgsConstructor
public class UserDeviceTokenEntity {
    @Id
    @Column(name = "token_id")
    private long tokenId;

    @Column(name = "user_id")
    private long userId;

    @Column(name = "device_token")
    private String deviceToken;

    @Column(name = "platform")
    private String platform;

    @Column(name = "device_name")
    private String deviceName;

    @Column(name = "locale")
    private String locale;

    @Column(name = "enabled")
    private boolean enabled;

    @Column(name = "last_active_at")
    private Instant lastActiveAt;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    UserDeviceToken toModel() {
        return new UserDeviceToken(
                tokenId,
                userId,
                deviceToken,
                platform,
                deviceName,
                locale,
                enabled,
                lastActiveAt,
                createdAt,
                updatedAt);
    }
}
