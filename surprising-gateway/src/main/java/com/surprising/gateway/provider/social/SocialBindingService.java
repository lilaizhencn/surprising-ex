package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.auth.client.GoogleIdentityClient;
import com.surprising.gateway.provider.config.GoogleLoginProperties;
import com.surprising.gateway.provider.notification.repository.NotificationPreferenceRepository;
import com.surprising.gateway.provider.social.SocialBindingModels.*;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.trading.api.utils.Guards;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 统一第三方账号绑定业务服务（Google / Telegram / X / Instagram）。 */
@Service
@Slf4j
public class SocialBindingService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration STATE_TTL = Duration.ofMinutes(10);

    private final SocialBindingRepository repository;
    private final SocialOAuthProperties oauthProperties;
    private final GoogleLoginProperties googleProperties;
    private final GoogleIdentityClient googleClient;
    private final TelegramBotProperties telegramBotProperties;
    private final NotificationPreferenceRepository notificationPreferenceRepository;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public SocialBindingService(
            SocialBindingRepository repository,
            SocialOAuthProperties oauthProperties,
            GoogleLoginProperties googleProperties,
            GoogleIdentityClient googleClient,
            TelegramBotProperties telegramBotProperties,
            NotificationPreferenceRepository notificationPreferenceRepository,
            HttpClient gatewayHttpClient,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.oauthProperties = oauthProperties;
        this.googleProperties = googleProperties;
        this.googleClient = googleClient;
        this.telegramBotProperties = telegramBotProperties;
        this.notificationPreferenceRepository = notificationPreferenceRepository;
        this.httpClient = gatewayHttpClient;
        this.objectMapper =
                com.surprising.gateway.provider.support.JsonMappers.orDefault(objectMapper);
    }

    public List<SocialProviderView> listBindings(long userId) {
        ensureLegacyBackfill(userId);
        Map<String, SocialBinding> active = new HashMap<>();
        for (SocialBinding b : repository.findActiveByUserId(userId)) {
            active.put(b.provider(), b);
        }
        List<SocialProviderView> result = new ArrayList<>(SocialProvider.values().length);
        for (SocialProvider provider : SocialProvider.values()) {
            SocialBinding binding = active.get(provider.name());
            boolean configured = isProviderConfigured(provider);
            if (binding == null) {
                result.add(
                        new SocialProviderView(
                                provider.name(),
                                configured,
                                false,
                                null,
                                null,
                                null,
                                null,
                                false,
                                false,
                                null));
            } else {
                result.add(
                        new SocialProviderView(
                                provider.name(),
                                configured,
                                true,
                                binding.username(),
                                binding.displayName(),
                                binding.avatarUrl(),
                                binding.email(),
                                binding.telegramChatId() != null && binding.telegramChatId() > 0,
                                binding.botBlocked(),
                                binding.boundAt()));
            }
        }
        return result;
    }

    public boolean isProviderConfigured(SocialProvider provider) {
        return switch (provider) {
            case GOOGLE -> googleProperties.enabled();
            case TELEGRAM ->
                    telegramBotProperties.isConfigured()
                            && Guards.hasText(telegramBotProperties.getUsername());
            case X -> oauthProperties.getX().isConfigured();
            case INSTAGRAM -> oauthProperties.getInstagram().isConfigured();
        };
    }

    @Transactional
    public StartBindResponse startBind(long userId, SocialProvider provider) {
        Guards.rejectStateIf(!isProviderConfigured(provider), provider.name() + " 暂未配置，敬请期待");
        Instant expiresAt = Instant.now().plus(STATE_TTL);
        String stateToken = randomUrlSafeToken(24);
        return switch (provider) {
            case TELEGRAM -> {
                repository.saveBindState(stateToken, userId, provider, null, expiresAt);
                String botName = telegramBotProperties.getUsername().replaceFirst("^@", "");
                String deepLink = "https://t.me/" + botName + "?start=bind_" + stateToken;
                yield new StartBindResponse(
                        provider.name(),
                        "TELEGRAM_DEEP_LINK",
                        deepLink,
                        deepLink,
                        botName,
                        stateToken,
                        null,
                        expiresAt);
            }
            case GOOGLE -> {
                String nonce = randomUrlSafeToken(32);
                repository.saveBindState(nonce, userId, provider, null, expiresAt);
                yield new StartBindResponse(
                        provider.name(),
                        "GOOGLE_ID_TOKEN",
                        null,
                        null,
                        null,
                        nonce,
                        googleProperties.getWebClientId(),
                        expiresAt);
            }
            case X -> {
                var cfg = oauthProperties.getX();
                String verifier = randomUrlSafeToken(48);
                String challenge = sha256Base64Url(verifier);
                repository.saveBindState(stateToken, userId, provider, verifier, expiresAt);
                String url =
                        cfg.getAuthorizeUrl()
                                + "?response_type=code"
                                + "&client_id="
                                + enc(cfg.getClientId())
                                + "&redirect_uri="
                                + enc(cfg.getRedirectUri())
                                + "&scope="
                                + enc(cfg.getScopes())
                                + "&state="
                                + enc(stateToken)
                                + "&code_challenge="
                                + enc(challenge)
                                + "&code_challenge_method=S256";
                yield new StartBindResponse(
                        provider.name(),
                        "OAUTH_REDIRECT",
                        url,
                        null,
                        null,
                        stateToken,
                        null,
                        expiresAt);
            }
            case INSTAGRAM -> {
                var cfg = oauthProperties.getInstagram();
                repository.saveBindState(stateToken, userId, provider, null, expiresAt);
                String url =
                        cfg.getAuthorizeUrl()
                                + "?response_type=code"
                                + "&client_id="
                                + enc(cfg.getClientId())
                                + "&redirect_uri="
                                + enc(cfg.getRedirectUri())
                                + "&scope="
                                + enc(cfg.getScopes())
                                + "&state="
                                + enc(stateToken);
                yield new StartBindResponse(
                        provider.name(),
                        "OAUTH_REDIRECT",
                        url,
                        null,
                        null,
                        stateToken,
                        null,
                        expiresAt);
            }
        };
    }

    @Transactional
    public SocialProviderView completeGoogleBind(
            long userId, String credential, String nonce, String platform) {
        var state = repository.consumeBindState(nonce, SocialProvider.GOOGLE);
        Guards.rejectIf(
                state.isEmpty() || state.get().userId() != userId,
                "绑定会话已失效，请重新发起 Google 绑定");
        GoogleIdentityClient.Profile profile =
                googleClient.verify(credential, nonce, Guards.isBlank(platform) ? "WEB" : platform);
        ensureNotBoundToOther(SocialProvider.GOOGLE, profile.subject(), userId);
        repository.upsertBinding(
                userId,
                SocialProvider.GOOGLE,
                profile.subject(),
                null,
                profile.displayName(),
                null,
                null,
                null,
                Instant.now());
        return listBindings(userId).stream()
                .filter(v -> SocialProvider.GOOGLE.name().equals(v.provider()))
                .findFirst()
                .orElseThrow();
    }

    /** Telegram Bot 收到 /start bind_<token> 后调用，完成账号与 chatId 的实时绑定闭环。 */
    @Transactional
    public Optional<Long> completeTelegramDeepLinkBind(
            String token, long chatId, long tgUserId, String username, String displayName) {
        if (Guards.isBlank(token) || chatId <= 0 || tgUserId <= 0) {
            return Optional.empty();
        }
        var stateOpt = repository.consumeBindState(token.trim(), SocialProvider.TELEGRAM);
        if (stateOpt.isEmpty()) {
            return Optional.empty();
        }
        long userId = stateOpt.get().userId();
        String providerUid = String.valueOf(tgUserId);
        ensureNotBoundToOther(SocialProvider.TELEGRAM, providerUid, userId);
        Instant now = Instant.now();
        repository.upsertBinding(
                userId,
                SocialProvider.TELEGRAM,
                providerUid,
                Guards.hasText(username) ? username.trim() : null,
                Guards.hasText(displayName) ? displayName.trim() : null,
                null,
                null,
                chatId,
                now);
        // 首次绑定 Telegram 后自动开启 Telegram 通知总开关
        notificationPreferenceRepository.setTelegramEnabled(userId, true, now);
        log.info(
                "Telegram deep-link bind succeeded: userId={} tgUserId={} chatId={}",
                userId,
                tgUserId,
                chatId);
        return Optional.of(userId);
    }

    @Transactional
    public String completeOAuthCallback(SocialProvider provider, String code, String stateToken) {
        String base = oauthProperties.getFrontendBaseUrl().replaceAll("/+$", "");
        String failUrl = base + "/user/profile?bind=" + provider.name().toLowerCase(Locale.ROOT) + "&status=error";
        if (Guards.isBlank(code) || Guards.isBlank(stateToken)) {
            return failUrl;
        }
        var stateOpt = repository.consumeBindState(stateToken.trim(), provider);
        if (stateOpt.isEmpty()) {
            return failUrl;
        }
        BindState state = stateOpt.get();
        try {
            OAuthProfile profile =
                    switch (provider) {
                        case X -> exchangeXProfile(code.trim(), state.codeVerifier());
                        case INSTAGRAM -> exchangeInstagramProfile(code.trim());
                        default -> throw new IllegalArgumentException("unsupported OAuth callback");
                    };
            ensureNotBoundToOther(provider, profile.id(), state.userId());
            repository.upsertBinding(
                    state.userId(),
                    provider,
                    profile.id(),
                    profile.username(),
                    profile.displayName(),
                    profile.avatarUrl(),
                    null,
                    null,
                    Instant.now());
            return base + "/user/profile?bind=" + provider.name().toLowerCase(Locale.ROOT) + "&status=ok";
        } catch (Exception ex) {
            log.warn("OAuth bind callback failed provider={}: {}", provider, ex.getMessage());
            return failUrl;
        }
    }

    @Transactional
    public void unbind(long userId, SocialProvider provider) {
        var existing = repository.findActiveByUserAndProvider(userId, provider);
        if (existing.isEmpty()) {
            return;
        }
        List<SocialBinding> active = repository.findActiveByUserId(userId);
        boolean hasPassword = repository.hasPasswordHash(userId);
        if (!hasPassword && active.size() <= 1) {
            throw new IllegalStateException("请先设置登录密码或绑定其他方式，再解绑当前唯一登录账号");
        }
        Instant now = Instant.now();
        repository.revoke(userId, provider, now);
        if (provider == SocialProvider.TELEGRAM) {
            notificationPreferenceRepository.setTelegramEnabled(userId, false, now);
        }
    }

    private void ensureNotBoundToOther(
            SocialProvider provider, String providerUserId, long userId) {
        var owner = repository.findOwnerByProviderUid(provider, providerUserId);
        if (owner.isPresent() && owner.get() != userId) {
            throw new IllegalStateException("该第三方账号已绑定其他用户，请先解绑后再试");
        }
    }

    private void ensureLegacyBackfill(long userId) {
        Instant now = Instant.now();
        if (repository.findActiveByUserAndProvider(userId, SocialProvider.TELEGRAM).isEmpty()) {
            repository
                    .findLegacyTelegramSubject(userId)
                    .ifPresent(
                            subject -> {
                                Long chatId = parsePositiveLong(subject);
                                repository.upsertBinding(
                                        userId,
                                        SocialProvider.TELEGRAM,
                                        subject,
                                        null,
                                        null,
                                        null,
                                        null,
                                        chatId,
                                        now);
                            });
        }
        if (repository.findActiveByUserAndProvider(userId, SocialProvider.GOOGLE).isEmpty()) {
            repository
                    .findLegacyGoogleSubject(userId)
                    .ifPresent(
                            subject ->
                                    repository.upsertBinding(
                                            userId,
                                            SocialProvider.GOOGLE,
                                            subject,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            now));
        }
    }

    public OAuthProfile exchangeOAuthProfile(
            SocialProvider provider, String code, String verifier, String redirectUriOverride)
            throws Exception {
        return switch (provider) {
            case X -> exchangeXProfile(code, verifier, redirectUriOverride);
            case INSTAGRAM -> exchangeInstagramProfile(code, redirectUriOverride);
            default -> throw new IllegalArgumentException("unsupported OAuth provider");
        };
    }

    private OAuthProfile exchangeXProfile(String code, String verifier) throws Exception {
        return exchangeXProfile(code, verifier, null);
    }

    private OAuthProfile exchangeXProfile(
            String code, String verifier, String redirectUriOverride) throws Exception {
        var cfg = oauthProperties.getX();
        String redirectUri =
                Guards.hasText(redirectUriOverride) ? redirectUriOverride : cfg.getRedirectUri();
        String form =
                "code="
                        + enc(code)
                        + "&grant_type=authorization_code"
                        + "&client_id="
                        + enc(cfg.getClientId())
                        + "&redirect_uri="
                        + enc(redirectUri)
                        + "&code_verifier="
                        + enc(verifier == null ? "" : verifier);
        String basic =
                Base64.getEncoder()
                        .encodeToString(
                                (cfg.getClientId() + ":" + cfg.getClientSecret())
                                        .getBytes(StandardCharsets.UTF_8));
        HttpRequest tokenReq =
                HttpRequest.newBuilder(URI.create(cfg.getTokenUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Authorization", "Basic " + basic)
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build();
        HttpResponse<String> tokenRes =
                httpClient.send(tokenReq, HttpResponse.BodyHandlers.ofString());
        if (tokenRes.statusCode() < 200 || tokenRes.statusCode() >= 300) {
            throw new IllegalStateException("X token exchange failed");
        }
        String accessToken = objectMapper.readTree(tokenRes.body()).path("access_token").asString("");
        Guards.rejectStateIf(Guards.isBlank(accessToken), "X access_token missing");
        HttpRequest meReq =
                HttpRequest.newBuilder(URI.create(cfg.getUserInfoUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + accessToken)
                        .GET()
                        .build();
        HttpResponse<String> meRes = httpClient.send(meReq, HttpResponse.BodyHandlers.ofString());
        JsonNode data = objectMapper.readTree(meRes.body()).path("data");
        String id = data.path("id").asString("");
        Guards.rejectStateIf(Guards.isBlank(id), "X user id missing");
        return new OAuthProfile(
                id,
                data.path("username").asString(null),
                data.path("name").asString(null),
                data.path("profile_image_url").asString(null));
    }

    private OAuthProfile exchangeInstagramProfile(String code) throws Exception {
        return exchangeInstagramProfile(code, null);
    }

    private OAuthProfile exchangeInstagramProfile(String code, String redirectUriOverride)
            throws Exception {
        var cfg = oauthProperties.getInstagram();
        String redirectUri =
                Guards.hasText(redirectUriOverride) ? redirectUriOverride : cfg.getRedirectUri();
        String form =
                "client_id="
                        + enc(cfg.getClientId())
                        + "&client_secret="
                        + enc(cfg.getClientSecret())
                        + "&grant_type=authorization_code"
                        + "&redirect_uri="
                        + enc(redirectUri)
                        + "&code="
                        + enc(code);
        HttpRequest tokenReq =
                HttpRequest.newBuilder(URI.create(cfg.getTokenUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build();
        HttpResponse<String> tokenRes =
                httpClient.send(tokenReq, HttpResponse.BodyHandlers.ofString());
        if (tokenRes.statusCode() < 200 || tokenRes.statusCode() >= 300) {
            throw new IllegalStateException("Instagram token exchange failed");
        }
        String accessToken = objectMapper.readTree(tokenRes.body()).path("access_token").asString("");
        Guards.rejectStateIf(Guards.isBlank(accessToken), "Instagram access_token missing");
        String meUrl = cfg.getUserInfoUrl() + "&access_token=" + enc(accessToken);
        HttpRequest meReq =
                HttpRequest.newBuilder(URI.create(meUrl))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
        HttpResponse<String> meRes = httpClient.send(meReq, HttpResponse.BodyHandlers.ofString());
        JsonNode data = objectMapper.readTree(meRes.body());
        String id = data.path("id").asString("");
        Guards.rejectStateIf(Guards.isBlank(id), "Instagram user id missing");
        return new OAuthProfile(
                id,
                data.path("username").asString(null),
                data.path("name").asString(null),
                data.path("profile_picture_url").asString(null));
    }

    public record OAuthProfile(
            String id, String username, String displayName, String avatarUrl) {}

    private static Long parsePositiveLong(String raw) {
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String randomUrlSafeToken(int byteLength) {
        byte[] bytes = new byte[byteLength];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Base64Url(String input) {
        try {
            byte[] hash =
                    MessageDigest.getInstance("SHA-256")
                            .digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
