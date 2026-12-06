package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.EmailMessageSender;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthChallenge;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PasswordResetService {
    private static final String PURPOSE = "PASSWORD_RESET";
    private final GatewayProperties properties;
    private final AuthPersistenceService persistence;
    private final GatewayAuthChallengeRepository challenges;
    private final EmailMessageSender sender;
    private final PasswordHasher passwordHasher;

    public PasswordResetService(
            GatewayProperties properties,
            AuthPersistenceService persistence,
            GatewayAuthChallengeRepository challenges,
            EmailMessageSender sender,
            PasswordHasher passwordHasher) {
        this.properties = properties;
        this.persistence = persistence;
        this.challenges = challenges;
        this.sender = sender;
        this.passwordHasher = passwordHasher;
    }

    @Transactional
    public ResetResult requestPasswordReset(String identifier, String requestIp, Instant now) {
        String normalized = normalizeIdentifier(identifier);
        Optional<GatewayUserRepository.UserCredential> credential = credential(normalized);
        if (credential.isPresent() && credential.get().email() != null) {
            String email = credential.get().email().toLowerCase(Locale.ROOT);
            boolean simulated = properties.getSecurity().isSimulatedVerificationCodesEnabled();
            String code = AuthCodeFormats.sixDigitCode(simulated);
            Instant expiresAt = now.plus(properties.getSecurity().getVerificationCodeTtl());
            challenges.create(
                    credential.get().userId(),
                    PURPOSE,
                    "EMAIL",
                    email,
                    digest(code, PURPOSE, email),
                    expiresAt,
                    requestIp,
                    now);
            if (!simulated)
                sender.send(
                        email,
                        "Reset your Surprising password",
                        "Your password reset code is "
                                + code
                                + ". It expires in 10 minutes. If you did not request this, ignore"
                                + " this email.");
        }
        return new ResetResult(true);
    }

    @Transactional
    public ResetResult resetPassword(
            String identifier, String code, String newPassword, Instant now) {
        validatePassword(newPassword);
        String normalized = normalizeIdentifier(identifier);
        GatewayUserRepository.UserCredential credential = credential(normalized).orElse(null);
        if (credential == null
                || credential.email() == null
                || code == null
                || !code.matches("\\d{6}")) {
            return new ResetResult(false);
        }
        String email = credential.email().toLowerCase(Locale.ROOT);
        AuthChallenge challenge =
                challenges.findActive(credential.userId(), PURPOSE, email, now).orElse(null);
        if (challenge == null || challenge.attempts() >= 5) {
            return new ResetResult(false);
        }
        String expected = digest(code, PURPOSE, email);
        if (!com.surprising.gateway.provider.support.Sha256Digests.constantTimeEquals(
                expected, challenge.codeHash())) {
            challenges.incrementAttempts(challenge.challengeId(), credential.userId(), now);
            return new ResetResult(false);
        }
        if (!challenges.consume(challenge.challengeId(), credential.userId(), now)) {
            return new ResetResult(false);
        }
        persistence.updatePasswordHash(credential.userId(), passwordHasher.hash(newPassword), now);
        persistence.revokeUserSessions(credential.userId(), now);
        return new ResetResult(true);
    }

    private Optional<GatewayUserRepository.UserCredential> credential(String identifier) {
        if (identifier.contains("@")) {
            return persistence.credentialByEmail(identifier);
        }
        if (identifier.startsWith("+") && properties.getSecurity().isPhoneRegistrationEnabled()) {
            return persistence.credentialByPhone(identifier);
        }
        return Optional.empty();
    }

    private String normalizeIdentifier(String identifier) {
        Guards.requireNonBlank(identifier, "email or phone is required");
        String normalized = identifier.trim();
        if (normalized.contains("@")) {
            normalized = normalized.toLowerCase(Locale.ROOT);
            Guards.rejectIf(
                    normalized.length() > 254 || !normalized.contains("@"), "invalid email");
            return normalized;
        }
        if (!normalized.matches("\\+[1-9]\\d{7,14}")) {
            throw new IllegalArgumentException("email or phone is required");
        }
        return normalized;
    }

    private String digest(String code, String purpose, String destination) {
        return com.surprising.gateway.provider.support.Sha256Digests.base64Url(
                properties.getSecurity().getVerificationCodePepper()
                        + "|"
                        + purpose
                        + "|"
                        + destination
                        + "|"
                        + code);
    }

    private void validatePassword(String password) {
        Guards.rejectIf(
                password == null || password.length() < 8 || password.length() > 128,
                "password length must be 8-128");
    }

    public record ResetResult(boolean accepted) {}
}
