package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.GoogleIdentityClient;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata;
import com.surprising.gateway.provider.auth.model.LoginResult;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.social.SocialBindingRepository;
import com.surprising.gateway.provider.social.SocialProvider;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GoogleLoginService {
    private final GoogleLoginRepository identities;
    private final GoogleIdentityClient google;
    private final GatewayUserRepository userRows;
    private final AuthPersistenceService users;
    private final AuthService auth;
    private final com.surprising.affiliate.service.AffiliateService affiliates;
    private final SocialBindingRepository socialBindings;

    public GoogleLoginService(
            GoogleLoginRepository identities,
            GoogleIdentityClient google,
            GatewayUserRepository userRows,
            AuthPersistenceService users,
            AuthService auth,
            com.surprising.affiliate.service.AffiliateService affiliates) {
        this(identities, google, userRows, users, auth, affiliates, null);
    }

    @Autowired
    public GoogleLoginService(
            GoogleLoginRepository identities,
            GoogleIdentityClient google,
            GatewayUserRepository userRows,
            AuthPersistenceService users,
            AuthService auth,
            com.surprising.affiliate.service.AffiliateService affiliates,
            @Autowired(required = false) SocialBindingRepository socialBindings) {
        this.identities = identities;
        this.google = google;
        this.userRows = userRows;
        this.users = users;
        this.auth = auth;
        this.affiliates = affiliates;
        this.socialBindings = socialBindings;
    }

    @Transactional
    public Challenge challenge(String device) {
        requireDevice(device);
        byte[] bytes = new byte[32];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expires = Instant.now().plusSeconds(300);
        identities.createChallenge(hash(nonce), device, expires);
        return new Challenge(nonce, expires);
    }

    @Transactional(noRollbackFor = LoginVerificationService.VerificationFailure.class)
    public LoginResult login(
            String credential,
            String nonce,
            String platform,
            String inviteCode,
            AuthClientMetadata request) {
        requireDevice(request.deviceId());
        if ("WEB".equals(platform) && (nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}")))
            throw new IllegalArgumentException("Invalid Google login challenge");
        var profile = google.verify(credential, nonce, platform);
        Instant now = Instant.now();
        Guards.rejectIf(
                "WEB".equals(platform)
                        && !identities.consumeChallenge(hash(nonce), request.deviceId(), now),
                "Google login expired or already used");
        long userId =
                identities
                        .lockIdentity(profile.subject())
                        .or(
                                () ->
                                        socialBindings == null
                                                ? java.util.Optional.empty()
                                                : socialBindings
                                                        .findOwnerByProviderUid(
                                                                SocialProvider.GOOGLE,
                                                                profile.subject())
                                                        .map(
                                                                existingUid -> {
                                                                    identities.bind(
                                                                            profile.subject(),
                                                                            existingUid,
                                                                            now);
                                                                    return existingUid;
                                                                }))
                        .orElseGet(() -> {
                            // Email is not an account linking credential, especially for funded
                            // exchange accounts.
                            var user = users.createUser(null, null, null, now);
                            users.ensureDefaultRole(user.userId(), now);
                            affiliates.register(user.userId(), inviteCode);
                            identities.bind(profile.subject(), user.userId(), now);
                            return user.userId();
                        });
        if (socialBindings != null) {
            socialBindings.upsertBinding(
                    userId,
                    SocialProvider.GOOGLE,
                    profile.subject(),
                    null,
                    profile.displayName(),
                    null,
                    null,
                    null,
                    now);
        }
        userRows.updateNickname(userId, profile.displayName(), now);
        return auth.loginGoogle(userId, request);
    }

    private static String hash(String value) {
        return com.surprising.gateway.provider.support.Sha256Digests.base64Url(value);
    }

    private static void requireDevice(String device) {
        Guards.rejectIf(
                Guards.isBlank(device) || device.length() > 128, "Device identifier is required");
    }

    public record Challenge(String nonce, Instant expiresAt) {}
}
