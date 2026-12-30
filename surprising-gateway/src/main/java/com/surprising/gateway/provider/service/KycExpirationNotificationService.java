package com.surprising.gateway.provider.service;

import com.surprising.gateway.provider.auth.model.AuthModels.KycProfile;
import com.surprising.gateway.provider.auth.repository.ComplianceKycRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.repository.UserNotificationRepository;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 扫描已过期 KYC 资料：原子标记为 EXPIRED，并下发站内信与美化 HTML 邮件提醒。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KycExpirationNotificationService {
    private final ComplianceKycRepository kycRepository;
    private final GatewayUserRepository userRepository;
    private final UserNotificationRepository userNotificationRepository;
    private final SecurityNotificationService securityNotifications;

    @Value("${surprising.gateway.public-web-url:https://aetern.exchange}")
    private String publicWebUrl;

    @Transactional
    public int processExpiredKycBatch() {
        Instant now = Instant.now();
        List<KycProfile> expired = kycRepository.markDueExpired(now, 50);
        if (expired.isEmpty()) return 0;
        String baseUrl = publicWebUrl.endsWith("/")
                ? publicWebUrl.substring(0, publicWebUrl.length() - 1)
                : publicWebUrl;
        String verifyUrl = baseUrl + "/account/kyc";
        for (KycProfile profile : expired) {
            userNotificationRepository.create(
                    profile.userId(),
                    "COMPLIANCE",
                    "身份认证已过期，请重新提交认证",
                    "您的身份认证证件已过期。为保障账户安全，充值与提现功能将暂时受限，请尽快前往身份认证页面重新提交有效证件。",
                    "/account/kyc",
                    null,
                    now);
            userRepository
                    .find(profile.userId())
                    .ifPresent(
                            user -> {
                                String displayName =
                                        user.displayName() != null && !user.displayName().isBlank()
                                                ? user.displayName()
                                                : user.username();
                                securityNotifications.kycExpired(
                                        profile, user.email(), displayName, verifyUrl);
                            });
        }
        log.info("Processed {} expired KYC profiles with in-app and email notifications", expired.size());
        return expired.size();
    }
}
