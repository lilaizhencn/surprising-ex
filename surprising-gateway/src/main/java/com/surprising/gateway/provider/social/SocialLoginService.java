package com.surprising.gateway.provider.social;

import com.surprising.affiliate.service.AffiliateService;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata;
import com.surprising.gateway.provider.auth.model.LoginResult;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.AuthPersistenceService;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.LoginVerificationService;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 统一第三方 OAuth 登录服务（X / Instagram）：已绑定自动登录，未绑定自动创建账号并绑定。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class SocialLoginService {
    private static final Duration FLOW_TTL = Duration.ofMinutes(5);

    private final SocialBindingRepository repository;
    private final SocialBindingService bindingService;
    private final SocialOAuthProperties oauthProperties;
    private final AuthPersistenceService users;
    private final GatewayUserRepository userRows;
    private final AuthService auth;
    private final AffiliateService affiliates;

    public Map<String, ProviderStatus> providers() {
        return Map.of(
                "x", new ProviderStatus(oauthProperties.getX().isConfigured()),
                "instagram", new ProviderStatus(oauthProperties.getInstagram().isConfigured()));
    }

    @Transactional
    public Started start(
            SocialProvider provider, String deviceId, String inviteCode, String callbackUrl) {
        requireSupportedLoginProvider(provider);
        requireDevice(deviceId);
        Guards.rejectStateIf(
                !bindingService.isProviderConfigured(provider),
                provider.name() + " login is not configured");
        String flowId = randomToken();
        String verifier = randomToken();
        String pkce = provider == SocialProvider.X ? randomToken() : null;
        Instant expiresAt = Instant.now().plus(FLOW_TTL);
        repository.createLoginFlow(
                hash(flowId),
                hash(verifier),
                provider,
                pkce,
                deviceId,
                Guards.hasText(inviteCode) ? inviteCode.trim() : null,
                expiresAt);
        String authorizationUrl = buildAuthorizeUrl(provider, flowId, pkce, callbackUrl);
        return new Started(flowId, verifier, authorizationUrl, expiresAt);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean handleCallback(
            SocialProvider provider, String state, String code, String error, String callbackUrl) {
        requireSupportedLoginProvider(provider);
        requireToken(state);
        String key = hash(state);
        var flow =
                repository
                        .claimLoginFlow(key, provider)
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Social login expired or already used"));
        if (error != null || Guards.isBlank(code) || code.length() > 4096) {
            repository.markLoginFlowFailed(key);
            return false;
        }
        try {
            var profile =
                    bindingService.exchangeOAuthProfile(
                            provider, code.trim(), flow.codeVerifier(), callbackUrl);
            repository.markLoginFlowAuthorized(
                    key,
                    profile.id(),
                    profile.username(),
                    profile.displayName(),
                    profile.avatarUrl());
            return true;
        } catch (Exception ex) {
            log.warn("Social login callback failed provider={}: {}", provider, ex.getMessage());
            repository.markLoginFlowFailed(key);
            return false;
        }
    }

    @Transactional(noRollbackFor = LoginVerificationService.VerificationFailure.class)
    public LoginResult complete(
            SocialProvider provider,
            String flowId,
            String verifier,
            String deviceId,
            AuthClientMetadata request) {
        requireSupportedLoginProvider(provider);
        requireToken(flowId);
        requireToken(verifier);
        requireDevice(deviceId);
        String key = hash(flowId);
        var flow =
                repository
                        .lockLoginFlowResult(key, hash(verifier), provider, deviceId)
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Social login expired or already used"));
        Guards.rejectIf(flow.failed(), "Authorization was not completed");
        if (Guards.isBlank(flow.providerUid())) {
            return null;
        }
        Instant now = Instant.now();
        long userId =
                repository
                        .findOwnerByProviderUid(provider, flow.providerUid())
                        .orElseGet(
                                () -> {
                                    var user = users.createUser(null, null, null, now);
                                    users.ensureDefaultRole(user.userId(), now);
                                    affiliates.register(user.userId(), flow.inviteCode());
                                    return user.userId();
                                });
        repository.upsertBinding(
                userId,
                provider,
                flow.providerUid(),
                flow.username(),
                flow.displayName(),
                flow.avatarUrl(),
                null,
                null,
                now);
        String nickname =
                Guards.hasText(flow.displayName())
                        ? flow.displayName()
                        : Guards.hasText(flow.username()) ? flow.username() : null;
        if (nickname != null) {
            userRows.updateNickname(userId, nickname, now);
        }
        LoginResult result = auth.loginSocial(userId, provider.name(), request);
        repository.consumeLoginFlow(key);
        return result;
    }

    private String buildAuthorizeUrl(
            SocialProvider provider, String state, String pkce, String callbackUrl) {
        if (provider == SocialProvider.X) {
            var cfg = oauthProperties.getX();
            String redirectUri =
                    Guards.hasText(callbackUrl) ? callbackUrl : cfg.getRedirectUri();
            return cfg.getAuthorizeUrl()
                    + "?response_type=code"
                    + "&client_id="
                    + enc(cfg.getClientId())
                    + "&redirect_uri="
                    + enc(redirectUri)
                    + "&scope="
                    + enc(cfg.getScopes())
                    + "&state="
                    + enc(state)
                    + "&code_challenge="
                    + enc(sha256Base64Url(pkce))
                    + "&code_challenge_method=S256";
        }
        var cfg = oauthProperties.getInstagram();
        String redirectUri = Guards.hasText(callbackUrl) ? callbackUrl : cfg.getRedirectUri();
        return cfg.getAuthorizeUrl()
                + "?response_type=code"
                + "&client_id="
                + enc(cfg.getClientId())
                + "&redirect_uri="
                + enc(redirectUri)
                + "&scope="
                + enc(cfg.getScopes())
                + "&state="
                + enc(state);
    }

    public static SocialProvider parseLoginProvider(String raw) {
        SocialProvider provider = SocialProvider.parse(raw);
        requireSupportedLoginProvider(provider);
        return provider;
    }

    private static void requireSupportedLoginProvider(SocialProvider provider) {
        Guards.rejectIf(
                provider != SocialProvider.X && provider != SocialProvider.INSTAGRAM,
                "unsupported social login provider: "
                        + provider.name().toLowerCase(Locale.ROOT));
    }

    private static void requireToken(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("invalid social login request");
        }
    }

    private static void requireDevice(String deviceId) {
        Guards.rejectIf(
                Guards.isBlank(deviceId) || deviceId.length() > 128,
                "device identifier is required");
    }

    private static String randomToken() {
        byte[] value = new byte[32];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String hash(String value) {
        return Sha256Digests.base64Url(value);
    }

    private static String sha256Base64Url(String input) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    public record ProviderStatus(boolean enabled) {}

    public record Started(
            String flowId, String verifier, String authorizationUrl, Instant expiresAt) {}
}
