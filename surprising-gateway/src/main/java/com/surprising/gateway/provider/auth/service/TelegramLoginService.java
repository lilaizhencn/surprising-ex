package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.TelegramOidcClient;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata;
import com.surprising.gateway.provider.auth.model.LoginResult;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.social.SocialBindingRepository;
import com.surprising.gateway.provider.social.SocialProvider;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.Base64;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TelegramLoginService {
    private final TelegramLoginFlowRepository flows;
    private final TelegramOidcClient oidc;
    private final TelegramIdentityService identities;
    private final GatewayUserRepository userRows;
    private final AuthService auth;
    private final com.surprising.gateway.provider.telegram.bot.service
                    .TelegramWebAppInitDataVerifier
            webAppVerifier;
    private final com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties
            botProperties;
    private final SocialBindingRepository socialBindings;

    public TelegramLoginService(
            TelegramLoginFlowRepository flows,
            TelegramIdentityService identities,
            GatewayUserRepository userRows,
            TelegramOidcClient oidc,
            AuthService auth) {
        this(flows, identities, userRows, oidc, auth, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TelegramLoginService(
            TelegramLoginFlowRepository flows,
            TelegramIdentityService identities,
            GatewayUserRepository userRows,
            TelegramOidcClient oidc,
            AuthService auth,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
                    com.surprising.gateway.provider.telegram.bot.service
                                    .TelegramWebAppInitDataVerifier
                            webAppVerifier,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
                    com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties
                            botProperties,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
                    SocialBindingRepository socialBindings) {
        this.flows = flows;
        this.identities = identities;
        this.userRows = userRows;
        this.oidc = oidc;
        this.auth = auth;
        this.webAppVerifier = webAppVerifier;
        this.botProperties = botProperties;
        this.socialBindings = socialBindings;
    }

    public boolean enabled() {
        return oidc.enabled();
    }

    @Transactional
    public Started start(String deviceId, boolean returnToApp) {
        requireDevice(deviceId);
        Guards.rejectStateIf(!enabled(), "Telegram login is not configured");
        flows.lockDevice(deviceId);
        flows.removeExpired();
        Guards.rejectIf(flows.activeCount(deviceId) >= 5, "too many Telegram login attempts");
        String state = random(), verifier = random(), nonce = random(), pkce = random();
        Instant expires = Instant.now().plusSeconds(300);
        flows.create(hash(state), hash(verifier), nonce, pkce, deviceId, expires, returnToApp);
        return new Started(
                state, verifier, oidc.authorizationUrl(state, nonce, hash(pkce)), expires);
    }

    /**
     * Claim is committed before network I/O; duplicate callbacks cannot exchange the code twice.
     */
    @Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public Callback callback(String state, String code, String error) {
        requireToken(state);
        String key = hash(state);
        var flow =
                flows.claimCallback(key, Instant.now())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Telegram login expired or already used"));
        String returnUrl = flow.returnToApp() ? "surprising://auth/telegram?flowId=" + state : null;
        if (error != null || Guards.isBlank(code) || code.length() > 4096) {
            flows.failed(key);
            return new Callback(false, returnUrl);
        }
        try {
            var profile = oidc.exchange(code, flow.codeVerifier(), flow.nonce());
            flows.authorized(key, profile.subject(), profile.displayName());
            return new Callback(true, returnUrl);
        } catch (RuntimeException failure) {
            // Never reflect provider tokens, authorization codes or remote error bodies.
            flows.failed(key);
            return new Callback(false, returnUrl);
        }
    }

    @Transactional(noRollbackFor = LoginVerificationService.VerificationFailure.class)
    public LoginResult complete(
            String state, String verifier, String deviceId, AuthClientMetadata request) {
        requireToken(state);
        requireToken(verifier);
        requireDevice(deviceId);
        String key = hash(state);
        var result =
                flows.lockResult(key, hash(verifier), deviceId, Instant.now())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Telegram login expired or already used"));
        Guards.rejectIf(result.failed(), "Telegram authorization was not completed");
        if (result.subject() == null) return null;
        Instant now = Instant.now();
        // Check unified social bindings first so users who bound Telegram in User Center don't get
        // duplicate accounts.
        long userId =
                (socialBindings != null
                                ? socialBindings.findOwnerByProviderUid(
                                        SocialProvider.TELEGRAM, result.subject())
                                : java.util.Optional.<Long>empty())
                        .orElseGet(() -> identities.registerOrLogin(result.subject(), null));
        if (socialBindings != null) {
            Long chatId = null;
            try {
                long parsed = Long.parseLong(result.subject().trim());
                if (parsed > 0) chatId = parsed;
            } catch (Exception ignored) {
                // non-numeric subject
            }
            socialBindings.upsertBinding(
                    userId,
                    SocialProvider.TELEGRAM,
                    result.subject(),
                    null,
                    result.displayName(),
                    null,
                    null,
                    chatId,
                    now);
        }
        userRows.updateNickname(userId, result.displayName(), now);
        var login = auth.loginTelegram(userId, request);
        flows.consume(key);
        return login;
    }

    private String random() {
        byte[] value = new byte[32];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    public static String hash(String value) {
        return com.surprising.gateway.provider.support.Sha256Digests.base64Url(value);
    }

    private static void requireToken(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}"))
            throw new IllegalArgumentException("invalid Telegram login request");
    }

    private static void requireDevice(String deviceId) {
        Guards.rejectIf(
                Guards.isBlank(deviceId) || deviceId.length() > 128,
                "device identifier is required");
    }

    @Transactional(noRollbackFor = LoginVerificationService.VerificationFailure.class)
    public LoginResult loginWebApp(String initData, AuthClientMetadata request) {
        Guards.rejectStateIf(
                webAppVerifier == null || botProperties == null || !botProperties.isConfigured(),
                "Telegram bot token is not configured");
        var verifiedOpt = webAppVerifier.verify(initData, botProperties.getToken());
        Guards.rejectIf(verifiedOpt.isEmpty(), "invalid Telegram WebApp initData");
        var user = verifiedOpt.get();
        String subject = String.valueOf(user.telegramId());
        Instant now = Instant.now();
        long userId =
                (socialBindings != null
                                ? socialBindings.findOwnerByProviderUid(
                                        SocialProvider.TELEGRAM, subject)
                                : java.util.Optional.<Long>empty())
                        .orElseGet(() -> identities.registerOrLogin(subject, null));
        if (socialBindings != null) {
            socialBindings.upsertBinding(
                    userId,
                    SocialProvider.TELEGRAM,
                    subject,
                    user.username(),
                    user.getDisplayName(),
                    null,
                    null,
                    user.telegramId() > 0 ? user.telegramId() : null,
                    now);
        }
        userRows.updateNickname(userId, user.getDisplayName(), now);
        return auth.loginTelegram(userId, request);
    }

    public record Callback(boolean success, String returnUrl) {}

    public record Started(
            String flowId, String verifier, String authorizationUrl, Instant expiresAt) {}
}
