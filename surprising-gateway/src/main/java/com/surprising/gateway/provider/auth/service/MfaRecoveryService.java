package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.model.LoginVerificationModels;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.service.*;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MfaRecoveryService {
    private static final String PURPOSE = "MFA_RECOVERY";
    private static final Pattern SIX_DIGIT_PATTERN = Pattern.compile("\\d{6}");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern PHONE_PATTERN = Pattern.compile("\\+[1-9][0-9]{6,14}");
    private final AuthPersistenceService users;
    private final GatewayAuthChallengeRepository challenges;
    private final LoginVerificationService loginVerification;
    private final MfaRecoveryRepository recovery;
    private final ComplianceKycRepository kyc;
    private final KycDocumentService documents;
    private final PasswordHasher passwords;
    private final GatewayProperties properties;
    private final EmailMessageSender email;
    private final ObjectProvider<SmsMessageSender> sms;
    private final AdminAuditRepository audit;
    private final SecurityNotificationService notifications;

    public MfaRecoveryService(
            AuthPersistenceService users,
            GatewayAuthChallengeRepository challenges,
            LoginVerificationService loginVerification,
            MfaRecoveryRepository recovery,
            ComplianceKycRepository kyc,
            KycDocumentService documents,
            PasswordHasher passwords,
            GatewayProperties properties,
            EmailMessageSender email,
            ObjectProvider<SmsMessageSender> sms,
            AdminAuditRepository audit,
            SecurityNotificationService notifications) {
        this.users = users;
        this.challenges = challenges;
        this.loginVerification = loginVerification;
        this.recovery = recovery;
        this.kyc = kyc;
        this.documents = documents;
        this.passwords = passwords;
        this.properties = properties;
        this.email = email;
        this.sms = sms;
        this.audit = audit;
        this.notifications = notifications;
    }

    @Transactional
    public RecoveryChallenge issue(
            long userId, String currentPassword, String requestIp, Instant now) {
        requirePassword(userId, currentPassword);
        requireRecoveryEligible(userId);
        Guards.rejectStateIf(recovery.hasPending(userId), "MFA recovery is already under review");
        var account = users.credential(userId).orElseThrow();
        String channel;
        String destination;
        String emailAddress =
                account.email() == null ? "" : account.email().trim().toLowerCase(Locale.ROOT);
        String phoneNumber = account.phone() == null ? "" : account.phone().trim();
        List<LoginVerificationModels.Setting> methods = loginVerification.settings(userId);
        boolean emailBound =
                methods.stream()
                        .anyMatch(setting -> setting.type().equals("EMAIL") && setting.bound());
        boolean phoneBound =
                methods.stream()
                        .anyMatch(setting -> setting.type().equals("PHONE") && setting.bound());
        if (emailBound && EMAIL_PATTERN.matcher(emailAddress).matches()) {
            channel = "EMAIL";
            destination = emailAddress;
        } else if (phoneBound && PHONE_PATTERN.matcher(phoneNumber).matches()) {
            channel = "PHONE";
            destination = phoneNumber;
        } else if (EMAIL_PATTERN.matcher(emailAddress).matches()) {
            channel = "EMAIL";
            destination = emailAddress;
        } else if (PHONE_PATTERN.matcher(phoneNumber).matches()) {
            channel = "PHONE";
            destination = phoneNumber;
        } else
            throw new IllegalStateException("No verified email or phone is available for recovery");
        Guards.rejectStateIf(
                challenges.findActive(userId, PURPOSE, destination, now).isPresent(),
                "A recovery code was already sent. Check your inbox or messages.");
        boolean simulated = properties.getSecurity().isSimulatedVerificationCodesEnabled();
        String code = AuthCodeFormats.sixDigitCode(simulated);
        var challenge =
                challenges.create(
                        userId,
                        PURPOSE,
                        channel,
                        destination,
                        digest(code, userId, destination),
                        now.plusSeconds(300),
                        requestIp,
                        now);
        try {
            if (simulated)
                return new RecoveryChallenge(
                        challenge.challengeId(),
                        channel,
                        mask(destination),
                        challenge.expiresAt(),
                        true);
            if ("EMAIL".equals(channel)) {
                email.send(
                        destination,
                        "Surprising MFA recovery code",
                        "Your MFA recovery code is " + code + ". It expires in 5 minutes.");
            } else {
                SmsMessageSender sender = sms.getIfAvailable();
                Guards.rejectStateIf(sender == null, "SMS recovery is not configured");
                sender.send(destination, code);
            }
        } catch (RuntimeException ex) {
            challenges.consume(challenge.challengeId(), userId, now);
            throw new IllegalStateException("Recovery code delivery failed", ex);
        }
        return new RecoveryChallenge(
                challenge.challengeId(), channel, mask(destination), challenge.expiresAt(), false);
    }

    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public MfaRecoveryRepository.RecoveryRequest submit(
            long userId, RecoverySubmission request, Instant now) {
        requirePassword(userId, request.currentPassword());
        requireRecoveryEligible(userId);
        Guards.rejectStateIf(recovery.hasPending(userId), "MFA recovery is already under review");
        var account = users.credential(userId).orElseThrow();
        var challenge =
                challenges
                        .findActive(request.challengeId(), userId, PURPOSE, now)
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "recovery code expired; request a new code"));
        String reason = request.reason() == null ? "" : request.reason().trim();
        Guards.rejectIf(
                reason.length() < 8 || reason.length() > 500,
                "explain how you lost access to the authenticator");
        String expected = digest(request.code(), userId, challenge.destination());
        if (request.code() == null
                || !SIX_DIGIT_PATTERN.matcher(request.code()).matches()
                || !com.surprising.gateway.provider.support.Sha256Digests.constantTimeEquals(
                        expected, challenge.codeHash())) {
            challenges.incrementAttempts(challenge.challengeId(), userId, now);
            throw new IllegalArgumentException("recovery code is invalid");
        }
        if (!challenges.consume(challenge.challengeId(), userId, now)) {
            throw new IllegalArgumentException("recovery code expired; request a new code");
        }
        return recovery.create(userId, reason, now);
    }

    public MfaRecoveryRepository.RecoveryRequest status(long userId) {
        return recovery.latestForUser(userId);
    }

    public List<MfaRecoveryRepository.RecoveryRequest> pending() {
        return recovery.pending();
    }

    @Transactional
    public MfaRecoveryRepository.RecoveryRequest decide(
            long requestId,
            JwtPrincipal administrator,
            boolean approved,
            String reason,
            String userAgent,
            String ipAddress,
            Instant now) {
        MfaRecoveryRepository.RecoveryRequest request =
                recovery.decide(requestId, administrator.userId(), approved, reason, now);
        if (approved) {
            users.disableMfa(request.userId(), now);
            users.recordSecurityChange(request.userId(), now);
        }
        audit.recordRequired(
                new com.surprising.gateway.provider.auth.model.AuthModels.AdminOperationRecord(
                        administrator.userId(),
                        administrator.username(),
                        administrator.roles(),
                        "gateway",
                        "POST",
                        "/api/v1/admin/compliance/mfa-recovery/" + requestId + "/decision",
                        null,
                        null,
                        null,
                        200,
                        null,
                        true,
                        null,
                        userAgent,
                        ipAddress,
                        now));
        users.user(request.userId())
                .map(AuthenticatedUser::email)
                .filter(address -> Guards.hasText(address))
                .ifPresent(address -> notifications.mfaRecoveryDecision(request, address));
        return request;
    }

    private void requireRecoveryEligible(long userId) {
        var credential = users.mfaCredential(userId).orElse(null);
        Guards.rejectStateIf(
                credential == null || !credential.enabled(),
                "Authenticator recovery is only available for an enrolled account");
        var profile = kyc.find(userId);
        Guards.rejectStateIf(
                profile == null
                        || !"VERIFIED".equalsIgnoreCase(profile.status())
                        || documents.findForUser(userId).isEmpty(),
                "Complete verified KYC before requesting authenticator recovery");
    }

    private void requirePassword(long userId, String password) {
        var credential =
                users.credential(userId)
                        .orElseThrow(() -> new IllegalArgumentException("user not found"));
        Guards.rejectIf(
                !passwords.matches(password, credential.passwordHash()),
                "current password is invalid");
    }

    private String digest(String code, long userId, String destination) {
        String payload =
                properties.getSecurity().getVerificationCodePepper()
                        + "|"
                        + PURPOSE
                        + "|"
                        + userId
                        + "|"
                        + destination
                        + "|"
                        + code;
        return com.surprising.gateway.provider.support.Sha256Digests.base64Url(payload);
    }

    private String mask(String destination) {
        int at = destination.indexOf('@');
        return at > 0
                ? destination.substring(0, 1) + "***" + destination.substring(at)
                : "***" + destination.substring(Math.max(0, destination.length() - 4));
    }

    public record RecoveryChallenge(
            long challengeId,
            String channel,
            String destination,
            Instant expiresAt,
            boolean simulated) {}

    public record RecoverySubmission(
            long challengeId, String currentPassword, String code, String reason) {}
}
