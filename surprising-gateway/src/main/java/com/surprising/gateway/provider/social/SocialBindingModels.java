package com.surprising.gateway.provider.social;

import java.time.Instant;

public final class SocialBindingModels {
    private SocialBindingModels() {}

    public record SocialBinding(
            long bindingId,
            long userId,
            String provider,
            String providerUserId,
            String username,
            String displayName,
            String avatarUrl,
            String email,
            Long telegramChatId,
            boolean botBlocked,
            Instant boundAt,
            Instant updatedAt,
            Instant revokedAt) {}

    public record SocialProviderView(
            String provider,
            boolean configured,
            boolean bound,
            String username,
            String displayName,
            String avatarUrl,
            String email,
            boolean telegramChatReady,
            boolean botBlocked,
            Instant boundAt) {}

    public record StartBindResponse(
            String provider,
            String mode,
            String authorizeUrl,
            String botDeepLink,
            String botUsername,
            String stateToken,
            String googleClientId,
            Instant expiresAt) {}

    public record BindState(
            String stateToken,
            long userId,
            String provider,
            String codeVerifier,
            Instant expiresAt,
            Instant consumedAt) {}
}
