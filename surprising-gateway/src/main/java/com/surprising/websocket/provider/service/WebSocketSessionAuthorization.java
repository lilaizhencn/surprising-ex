package com.surprising.websocket.provider.service;

import com.surprising.gateway.c2c.websocket.C2cChatRealtime;
import com.surprising.trading.api.utils.Guards;
import com.surprising.websocket.provider.session.*;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;

/** Revalidates a connected trading session; queueing and worker lifecycle belong to the task. */
@Service
public final class WebSocketSessionAuthorization {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(WebSocketSessionAuthorization.class);
    private final AtomicLong nextFailureLog = new AtomicLong();
    private final SubscriptionRegistry registry;
    private final WebSocketAuthenticator authenticator;
    private final java.util.Optional<C2cChatRealtime> chat;

    public WebSocketSessionAuthorization(
            SubscriptionRegistry registry,
            WebSocketAuthenticator authenticator,
            java.util.Optional<C2cChatRealtime> chat) {
        this.registry = registry;
        this.authenticator = authenticator;
        this.chat = chat;
    }

    public void revalidate(ClientConnection connection) {
        String token = connection.accessToken();
        String apiKey = connection.apiKey();
        if (!connection.isOpen()) {
            chat.ifPresent(value -> value.closed(connection.id()));
            registry.remove(connection.id());
            return;
        }
        try {
            Guards.rejectIf(
                    connection.authorizationExpired(System.currentTimeMillis()),
                    "websocket authorization expired");
            if (apiKey == null) {
                var principal = authenticator.principal(token, connection.clientIp());
                Guards.rejectIf(
                        !Objects.equals(
                                connection.authenticatedUserId(), principal.operatingUserId()),
                        "websocket identity mismatch");
                connection.renewAuthorization(token, principal.expiresAt());
            } else {
                long user = authenticator.apiKeyUser(apiKey, connection.clientIp());
                Guards.rejectIf(
                        !Objects.equals(connection.authenticatedUserId(), user),
                        "websocket identity mismatch");
                connection.renewApiKeyAuthorization(apiKey);
            }
        } catch (RuntimeException failure) {
            synchronized (connection) {
                // A slow result for the previous token must not invalidate a concurrent token
                // rotation.
                if (!Objects.equals(token, connection.accessToken())
                        || !Objects.equals(apiKey, connection.apiKey())) return;
                connection.close(
                        WsCloseStatus.POLICY_VIOLATION.withReason(
                                "websocket authorization unavailable"));
                chat.ifPresent(value -> value.closed(connection.id()));
                registry.remove(connection.id());
            }
            long now = System.nanoTime();
            long next = nextFailureLog.get();
            if (now >= next && nextFailureLog.compareAndSet(next, now + 5_000_000_000L))
                LOG.warn(
                        "ws.authorization.closed session={} error={}",
                        connection.id(),
                        failure.getClass().getSimpleName());
        }
    }
}
