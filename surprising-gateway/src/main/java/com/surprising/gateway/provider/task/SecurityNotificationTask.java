package com.surprising.gateway.provider.task;

import com.surprising.gateway.provider.service.KycExpirationNotificationService;
import com.surprising.gateway.provider.service.SecurityNotificationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SecurityNotificationTask {
    private final SecurityNotificationService notifications;
    private final KycExpirationNotificationService kycExpirationNotifications;

    public SecurityNotificationTask(SecurityNotificationService notifications) {
        this(notifications, null);
    }

    @Autowired
    public SecurityNotificationTask(
            SecurityNotificationService notifications,
            @Autowired(required = false)
                    KycExpirationNotificationService kycExpirationNotifications) {
        this.notifications = notifications;
        this.kycExpirationNotifications = kycExpirationNotifications;
    }

    @Scheduled(fixedDelayString = "${surprising.gateway.security-notification-delay-ms:5000}")
    public void deliver() {
        notifications.deliverDue();
    }

    @Scheduled(fixedDelayString = "${surprising.gateway.kyc-expiration-scan-delay-ms:60000}")
    public void scanExpiredKyc() {
        if (kycExpirationNotifications != null) {
            kycExpirationNotifications.processExpiredKycBatch();
        }
    }
}
