package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.*;
import com.surprising.gateway.provider.auth.model.LoginVerificationModels.*;
import com.surprising.gateway.provider.auth.model.LoginVerificationRows;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.service.GatewayRequestLimits;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 密码验证后的短时挑战。此处不签发会话，所有要求的方式一起通过后才交回 AuthService。 */
@Service
public class LoginVerificationService {
    private static final Pattern SIX_DIGIT_PATTERN = Pattern.compile("[0-9]{6}");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern PHONE_PATTERN = Pattern.compile("\\+[1-9][0-9]{6,14}");
    private static final Set<String> SETTING_METHODS = Set.of("EMAIL", "PHONE", "TOTP");
    private final LoginChallengeRepository challenges;
    private final AuthPersistenceService users;
    private final LoginFactorRepository factorRows;
    private final GatewayUserRepository userRows;
    private final GatewayUserMfaRepository mfa;
    private final GatewayProperties properties;
    private final TotpService totp;
    private final EmailMessageSender email;
    private final ObjectProvider<SmsMessageSender> sms;
    private final PasswordHasher passwordHasher;

    public LoginVerificationService(
            LoginChallengeRepository challenges,
            LoginFactorRepository factors,
            GatewayUserRepository userRows,
            GatewayUserMfaRepository mfa,
            AuthPersistenceService users,
            GatewayProperties properties,
            TotpService totp,
            EmailMessageSender email,
            ObjectProvider<SmsMessageSender> sms,
            PasswordHasher passwordHasher) {
        this.challenges = challenges;
        this.factorRows = factors;
        this.userRows = userRows;
        this.mfa = mfa;
        this.users = users;
        this.properties = properties;
        this.totp = totp;
        this.email = email;
        this.sms = sms;
        this.passwordHasher = passwordHasher;
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public ChallengeResponse begin(long userId, String checkedPasswordHash, Instant now) {
        userRows.lockForUpdate(userId);
        var cred = users.credential(userId).orElseThrow();
        if ("FROZEN".equals(cred.status())
                || !Objects.equals(cred.passwordHash(), checkedPasswordHash))
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        List<Method> methods = methods(userId);
        return methods.isEmpty() ? null : issue(userId, "LOGIN", methods, null, true, now);
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public long verify(VerifyRequest request, Instant now) {
        var challenge = active(request.challengeToken(), "LOGIN", now);
        if (!challenge.fingerprint().equals(fingerprint(challenge.userId()))) {
            challenges.consume(challenge.tokenHash());
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        }
        verifyCodes(challenge, request, now, true);
        challenges.consume(challenge.tokenHash());
        return challenge.userId();
    }

    private void verifyCodes(
            LoginVerificationRows.Challenge c, VerifyRequest req, Instant now, boolean login) {
        long step = -1;
        boolean valid = true;
        for (String m : c.methods().split(",")) {
            valid &=
                    switch (m) {
                        case "EMAIL" -> matches(c.emailHash(), req.emailCode(), c.tokenHash(), m);
                        case "PHONE" -> matches(c.phoneHash(), req.phoneCode(), c.tokenHash(), m);
                        case "TOTP" -> {
                            var cred = users.mfaCredential(c.userId()).orElseThrow();
                            step =
                                    totp.matchingStep(
                                            totp.decryptSecret(cred.totpSecretCiphertext()),
                                            req.totpCode(),
                                            now);
                            yield step >= 0;
                        }
                        default -> false;
                    };
        }
        if (valid && step >= 0)
            valid =
                    login
                            ? mfa.consumeVerifiedLoginCode(c.userId(), step)
                            : users.consumeMfaCode(c.userId(), step);
        if (!valid) {
            challenges.failed(c.tokenHash());
            throw new VerificationFailure("LOGIN_VERIFICATION_INVALID");
        }
    }

    public List<Method> methods(long userId) {
        var cred =
                users.credential(userId)
                        .orElseThrow(() -> new VerificationFailure("LOGIN_CHALLENGE_EXPIRED"));
        List<Method> methods = new ArrayList<>();
        for (var f : factorRows.factors(userId)) {
            if (!f.enabled() || f.verifiedAt() == null) continue;
            String current = "EMAIL".equals(f.method()) ? cred.email() : cred.phone();
            if (!f.destination().equals(current))
                throw new VerificationFailure("LOGIN_SECURITY_CHANGED");
            methods.add(new Method(f.method(), mask(current)));
        }
        var mfaCred = users.mfaCredential(userId).orElse(null);
        boolean enrolled = mfaCred != null && mfaCred.enabled() && mfaCred.verifiedAt() != null;
        boolean admin =
                users.user(userId).orElseThrow().roles().stream()
                        .anyMatch(properties.getSecurity().getAdminRoles()::contains);
        if (admin && properties.getSecurity().isRequireAdminMfa() && !enrolled)
            throw new VerificationFailure("LOGIN_MFA_ENROLLMENT_REQUIRED");
        if (enrolled) methods.add(new Method("TOTP", null));
        return List.copyOf(methods);
    }

    public List<Setting> settings(long userId) {
        var factors = factorRows.factors(userId);
        var cred = users.credential(userId).orElseThrow();
        List<Setting> result = new ArrayList<>();
        for (String method : List.of("EMAIL", "PHONE")) {
            var factor =
                    factors.stream()
                            .filter(f -> f.method().equals(method))
                            .findFirst()
                            .orElse(null);
            String dest =
                    factor != null
                            ? factor.destination()
                            : ("EMAIL".equals(method) ? cred.email() : cred.phone());
            result.add(
                    new Setting(
                            method,
                            Guards.hasText(dest),
                            factor != null && factor.enabled(),
                            mask(dest)));
        }
        var mfaCred = users.mfaCredential(userId).orElse(null);
        boolean verified = mfaCred != null && mfaCred.verifiedAt() != null;
        result.add(new Setting("TOTP", verified, verified && mfaCred.enabled(), null));
        return List.copyOf(result);
    }

    public void verifySettingPassword(long userId, String method, String currentPassword) {
        verifySettingPassword(userId, method, currentPassword, Instant.now(), null);
    }

    public void verifySettingPassword(
            long userId,
            String method,
            String currentPassword,
            Instant now,
            Instant authenticatedAt) {
        requireSettingMethod(method);
        requirePassword(userId, currentPassword, now, authenticatedAt);
    }

    public PrimaryAuthentication primaryAuthentication(
            long userId, Instant now, Instant authenticatedAt) {
        boolean pwdRequired = users.credential(userId).orElseThrow().passwordHash() != null;
        return new PrimaryAuthentication(
                pwdRequired,
                !pwdRequired && !recent(authenticatedAt, now),
                pwdRequired || authenticatedAt == null ? null : authenticatedAt.plusSeconds(300));
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public BindingResponse beginBinding(
            long userId, String method, SettingRequest request, Instant now) {
        return beginBinding(userId, method, request, now, null);
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public BindingResponse beginBinding(
            long userId, String method, SettingRequest req, Instant now, Instant authenticatedAt) {
        requireSettingMethod(method);
        userRows.lockForUpdate(userId);
        requirePassword(userId, req.currentPassword(), now, authenticatedAt);
        var account = users.credential(userId).orElseThrow();
        if ("TOTP".equals(method)
                && !req.enabled()
                && properties.getSecurity().isRequireAdminMfa()
                && users.roles(userId).stream()
                        .anyMatch(properties.getSecurity().getAdminRoles()::contains))
            throw new VerificationFailure("LOGIN_MFA_ENROLLMENT_REQUIRED");
        String destination = null, enrollmentSecret = null;
        List<Setting> currentSettings = settings(userId);
        String enrollmentContact =
                "TOTP".equals(method) && req.enabled()
                        ? availableContactMethod(currentSettings, account.email(), account.phone())
                        : null;
        if ("TOTP".equals(method)) {
            var mfaCred = users.mfaCredential(userId).orElse(null);
            if (mfaCred == null || mfaCred.verifiedAt() == null) {
                if (!req.enabled()) throw new VerificationFailure("LOGIN_CONTACT_MISSING");
                enrollmentSecret = totp.newSecret();
                users.upsertMfaSecret(userId, totp.encryptSecret(enrollmentSecret), now);
            }
        } else {
            var existing =
                    factorRows.factors(userId).stream()
                            .filter(f -> f.method().equals(method))
                            .findFirst()
                            .orElse(null);
            destination =
                    req.enabled() && Guards.hasText(req.destination())
                            ? req.destination().trim()
                            : existing != null
                                    ? existing.destination()
                                    : ("EMAIL".equals(method) ? account.email() : account.phone());
            if (Guards.isBlank(destination)) throw new VerificationFailure("LOGIN_CONTACT_MISSING");
            if ("EMAIL".equals(method)) {
                destination = destination.toLowerCase(Locale.ROOT);
                if (!EMAIL_PATTERN.matcher(destination).matches() || destination.length() > 254)
                    throw new VerificationFailure("LOGIN_CONTACT_INVALID");
            } else if (!PHONE_PATTERN.matcher(destination).matches()) {
                throw new VerificationFailure("LOGIN_CONTACT_INVALID");
            }
        }
        List<Method> required = new ArrayList<>();
        for (Setting s : currentSettings) {
            if (s.type().equals(method)) required.add(new Method(method, mask(destination)));
            else if (req.enabled() && s.bound() && !"TOTP".equals(method))
                required.add(new Method(s.type(), s.destination()));
        }
        if ("TOTP".equals(method)
                && req.enabled()
                && required.stream().noneMatch(i -> i.type().equals(enrollmentContact))) {
            required.add(
                    new Method(
                            enrollmentContact,
                            mask(
                                    "EMAIL".equals(enrollmentContact)
                                            ? account.email()
                                            : account.phone())));
        }
        ChallengeResponse challenge =
                issue(userId, method, required, destination, req.enabled(), now);
        String uri =
                enrollmentSecret == null
                        ? null
                        : totp.provisioningUri(
                                account.email() == null ? account.username() : account.email(),
                                enrollmentSecret);
        return new BindingResponse(
                challenge, enrollmentSecret, uri, uri == null ? null : totp.qrCodeDataUrl(uri));
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public ChallengeResponse resendBindingCode(
            long userId, String method, ResendRequest request, Instant now) {
        requireSettingMethod(method);
        Guards.rejectIf(!"TOTP".equals(method), "resend is only supported for TOTP enrollment");
        var c = active(request.challengeToken(), method, now);
        if (c.userId() != userId || !c.targetEnabled())
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        var cred = users.credential(userId).orElseThrow();
        List<Method> required = new ArrayList<>();
        for (String rm : c.methods().split(",")) {
            String dest =
                    switch (rm) {
                        case "EMAIL" -> cred.email();
                        case "PHONE" -> cred.phone();
                        case "TOTP" -> null;
                        default -> throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
                    };
            required.add(new Method(rm, mask(dest)));
        }
        if (required.stream().noneMatch(i -> i.type().equals("TOTP"))
                || required.stream()
                        .noneMatch(i -> i.type().equals("EMAIL") || i.type().equals("PHONE")))
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        return issue(userId, method, required, c.destination(), true, now);
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public void confirmBinding(
            long userId, String method, SettingConfirmation request, Instant now) {
        confirmBinding(userId, method, request, now, null);
    }

    @Transactional(noRollbackFor = VerificationFailure.class)
    public void confirmBinding(
            long userId,
            String method,
            SettingConfirmation req,
            Instant now,
            Instant authenticatedAt) {
        requireSettingMethod(method);
        var c = active(req.codes().challengeToken(), method, now);
        if (c.userId() != userId) throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        try {
            requirePassword(userId, req.currentPassword(), now, authenticatedAt);
        } catch (VerificationFailure failure) {
            challenges.failed(c.tokenHash());
            throw failure;
        }
        if (!c.fingerprint().equals(fingerprint(userId))) {
            challenges.consume(c.tokenHash());
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        }
        verifyCodes(c, req.codes(), now, false);
        if ("TOTP".equals(method)) {
            if (c.targetEnabled()) users.enableMfa(userId, now);
            else users.disableMfa(userId, now);
        } else {
            factorRows.saveFactor(userId, method, c.destination(), c.targetEnabled(), now);
            if (c.targetEnabled()) {
                if ("EMAIL".equals(method))
                    userRows.updateVerifiedEmailContact(userId, c.destination(), now);
                else userRows.updatePhoneContact(userId, c.destination(), now);
            }
        }
        challenges.consume(c.tokenHash());
        users.recordSecurityChange(userId, now);
    }

    private String availableContactMethod(List<Setting> settings, String email, String phone) {
        boolean validEmail = email != null && EMAIL_PATTERN.matcher(email.trim()).matches();
        boolean validPhone = phone != null && PHONE_PATTERN.matcher(phone.trim()).matches();
        if (validEmail && settings.stream().anyMatch(s -> s.type().equals("EMAIL") && s.bound()))
            return "EMAIL";
        if (validPhone && settings.stream().anyMatch(s -> s.type().equals("PHONE") && s.bound()))
            return "PHONE";
        if (validEmail) return "EMAIL";
        if (validPhone) return "PHONE";
        throw new VerificationFailure("LOGIN_CONTACT_MISSING");
    }

    private void requireSettingMethod(String method) {
        Guards.rejectIf(!SETTING_METHODS.contains(method), "unsupported verification method");
    }

    private boolean recent(Instant authenticatedAt, Instant now) {
        return authenticatedAt != null
                && !authenticatedAt.isAfter(now)
                && authenticatedAt.isAfter(now.minusSeconds(300));
    }

    private void requirePassword(
            long userId, String password, Instant now, Instant authenticatedAt) {
        var cred = users.credential(userId).orElseThrow();
        if ("FROZEN".equals(cred.status()))
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        if (cred.passwordHash() == null) {
            if (!recent(authenticatedAt, now))
                throw new VerificationFailure("LOGIN_RECENT_AUTHENTICATION_REQUIRED");
            return;
        }
        if (!passwordHasher.matches(password, cred.passwordHash()))
            throw new VerificationFailure("LOGIN_PASSWORD_INVALID");
    }

    private ChallengeResponse issue(
            long userId,
            String purpose,
            List<Method> methods,
            String destination,
            boolean targetEnabled,
            Instant now) {
        byte[] bytes = new byte[32];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                hash = Sha256Digests.base64Url(token);
        boolean sim = properties.getSecurity().isSimulatedVerificationCodesEnabled();
        String emailCode =
                methods.stream().anyMatch(m -> m.type().equals("EMAIL"))
                        ? (sim ? "123456" : AuthCodeFormats.sixDigitCode(false))
                        : null;
        String phoneCode =
                methods.stream().anyMatch(m -> m.type().equals("PHONE"))
                        ? (sim ? "123456" : AuthCodeFormats.sixDigitCode(false))
                        : null;
        SmsMessageSender sender = phoneCode == null || sim ? null : sms.getIfAvailable();
        if (phoneCode != null && !sim && sender == null)
            throw new VerificationFailure("LOGIN_SMS_UNAVAILABLE");
        if (!challenges.issue(
                userId,
                purpose,
                hash,
                fingerprint(userId),
                String.join(",", methods.stream().map(Method::type).toList()),
                emailCode == null ? null : codeHash(emailCode, hash, "EMAIL"),
                phoneCode == null ? null : codeHash(phoneCode, hash, "PHONE"),
                destination,
                targetEnabled,
                now)) throw new VerificationFailure("LOGIN_VERIFICATION_RATE_LIMITED");
        if (sim) return new ChallengeResponse(true, token, now.plusSeconds(300), methods, true);
        var user = users.credential(userId).orElseThrow();
        try {
            if (emailCode != null)
                email.send(
                        "EMAIL".equals(purpose) ? destination : user.email(),
                        "Surprising EX verification / 安全验证",
                        "Verification code / 验证码: "
                                + emailCode
                                + ". Valid for 5 minutes / 5 分钟内有效。 Do not share this code /"
                                + " 请勿向他人透露。");
            if (phoneCode != null)
                sender.send("PHONE".equals(purpose) ? destination : user.phone(), phoneCode);
        } catch (GatewayRequestLimits.Rejection limited) {
            challenges.consume(hash);
            throw limited;
        } catch (RuntimeException ex) {
            challenges.consume(hash);
            throw new VerificationFailure("LOGIN_CODE_DELIVERY_FAILED");
        }
        return new ChallengeResponse(true, token, now.plusSeconds(300), methods, false);
    }

    private LoginVerificationRows.Challenge active(String token, String purpose, Instant now) {
        if (token == null || !TOKEN_PATTERN.matcher(token).matches())
            throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        String hash = Sha256Digests.base64Url(token);
        var initial =
                challenges
                        .find(hash)
                        .orElseThrow(() -> new VerificationFailure("LOGIN_CHALLENGE_EXPIRED"));
        userRows.lockForUpdate(initial.userId());
        var c =
                challenges
                        .find(hash)
                        .orElseThrow(() -> new VerificationFailure("LOGIN_CHALLENGE_EXPIRED"));
        if (!c.purpose().equals(purpose)
                || c.consumed()
                || !c.expiresAt().isAfter(now)
                || c.attempts() >= 5) throw new VerificationFailure("LOGIN_CHALLENGE_EXPIRED");
        return c;
    }

    private String fingerprint(long userId) {
        var c = users.credential(userId).orElseThrow();
        var mfaCred = users.mfaCredential(userId).orElse(null);
        return Sha256Digests.base64Url(
                c.passwordHash()
                        + "|"
                        + c.status()
                        + "|"
                        + c.email()
                        + "|"
                        + c.phone()
                        + "|"
                        + users.roles(userId)
                        + "|"
                        + factorRows.factors(userId)
                        + "|"
                        + (mfaCred == null
                                ? ""
                                : mfaCred.totpSecretCiphertext()
                                        + ":"
                                        + mfaCred.enabled()
                                        + ":"
                                        + mfaCred.verifiedAt()));
    }

    private String codeHash(String code, String tokenHash, String method) {
        return Sha256Digests.base64Url(
                properties.getSecurity().getVerificationCodePepper()
                        + "|"
                        + tokenHash
                        + "|"
                        + method
                        + "|"
                        + code);
    }

    private boolean matches(String expected, String code, String tokenHash, String method) {
        return expected != null
                && code != null
                && SIX_DIGIT_PATTERN.matcher(code).matches()
                && Sha256Digests.constantTimeEquals(expected, codeHash(code, tokenHash, method));
    }

    private String mask(String value) {
        if (value == null) return null;
        int at = value.indexOf('@');
        return at >= 0
                ? value.substring(0, 1) + "***" + value.substring(at)
                : "***" + value.substring(Math.max(0, value.length() - 4));
    }

    public static class VerificationFailure extends RuntimeException {
        public VerificationFailure(String code) {
            super(code);
        }
    }
}
