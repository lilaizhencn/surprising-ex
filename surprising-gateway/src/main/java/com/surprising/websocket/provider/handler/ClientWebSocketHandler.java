package com.surprising.websocket.provider.handler;

import com.surprising.trading.api.utils.Guards;
import com.surprising.websocket.api.model.SubscriptionTopic;
import com.surprising.websocket.api.model.WsApiModels.*;
import com.surprising.websocket.provider.config.WebSocketProperties;
import com.surprising.websocket.provider.service.*;
import com.surprising.websocket.provider.session.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Slf4j
public class ClientWebSocketHandler {
    private final java.util.concurrent.atomic.AtomicLong nextFailureLog =
            new java.util.concurrent.atomic.AtomicLong();
    private com.surprising.gateway.c2c.websocket.C2cChatRealtime c2c;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void c2c(com.surprising.gateway.c2c.websocket.C2cChatRealtime chat) {
        this.c2c = chat;
    }

    private TradingWsCommandHandler tradingWs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void tradingWs(TradingWsCommandHandler handler) {
        this.tradingWs = handler;
    }

    private RealtimeWebSocketDispatcher realtime;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void realtime(RealtimeWebSocketDispatcher bridge) {
        this.realtime = bridge;
    }

    private final ObjectMapper objectMapper;
    private final SubscriptionRegistry registry;
    private final WebSocketProperties properties;
    private final WebSocketAuthenticator authenticator;
    private final com.surprising.gateway.provider.product.GatewayProductServices products;
    private final com.surprising.gateway.provider.service.GatewayRequestLimits limits;

    public ClientWebSocketHandler(
            ObjectMapper objectMapper,
            SubscriptionRegistry registry,
            WebSocketProperties properties,
            WebSocketAuthenticator authenticator,
            com.surprising.gateway.provider.product.GatewayProductServices products,
            com.surprising.gateway.provider.service.GatewayRequestLimits limits) {
        this.objectMapper = objectMapper;
        this.registry = registry;
        this.properties = properties;
        this.authenticator = authenticator;
        this.products = products;
        this.limits = limits;
    }

    public void afterConnectionEstablished(WsTransportSession session) throws Exception {
        AutoCloseable admission;
        try {
            admission = limits.admitSocket();
        } catch (com.surprising.gateway.provider.service.GatewayRequestLimits.Rejection limited) {
            session.close(WsCloseStatus.SERVICE_OVERLOAD.withReason(limited.reason().name()));
            return;
        }
        String ip = session.clientIp();
        try {
            limits.checkNewSocket(ip);
            long deadline = limits.renewSocket(ip, null, session.id());
            var connection = new ClientConnection(session, null);
            connection.renewLimits(deadline);
            registry.add(connection);
            connection.onClosed(() -> {
                try {
                    registry.remove(session.id());
                } finally {
                    try {
                        limits.releaseSocket(ip, connection.authenticatedUserId(), session.id());
                    } finally {
                        try {
                            admission.close();
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        }
                    }
                }
            });
        } catch (RuntimeException failure) {
            limits.releaseSocket(ip, null, session.id());
            admission.close();
            session.close(
                    WsCloseStatus.SERVICE_OVERLOAD.withReason(
                            failure
                                            instanceof
                                            com.surprising.gateway.provider.service
                                                    .GatewayRequestLimits.Rejection
                                    ? failure.getMessage()
                                    : "websocket admission unavailable"));
        }
    }

    public void handleTextMessage(WsTransportSession session, String payload) {
        ClientConnection connection = connection(session);
        if (connection == null) {
            return;
        }
        String operation = "";
        try {
            limits.checkSocketMessage(connection);
            var envelope = objectMapper.readTree(payload);
            Guards.rejectIf(!envelope.isObject(), "invalid websocket command");
            operation = envelope.path("op").asString("");
            if (operation.startsWith("order.")) {
                Guards.requireNonNull(tradingWs, "WebSocket trading is not available");
                tradingWs.handle(connection, envelope);
                connection.admittedMessage();
                return;
            }
            if (operation.startsWith("c2c.")) {
                Guards.rejectIf(
                        connection.apiKey() != null,
                        "API key sessions do not support C2C commands");
                Guards.requireNonNull(c2c, "C2C is not available");
                c2c.handle(
                        connection,
                        objectMapper.treeToValue(
                                envelope,
                                com.surprising.gateway.c2c.websocket.C2cChatRealtime.Command
                                        .class));
                connection.admittedMessage();
                return;
            }
            if ("authenticateApiKey".equalsIgnoreCase(operation)) {
                limits.checkSocketAuthentication(connection.clientIp());
                var proof = objectMapper.treeToValue(envelope, ApiKeyProof.class);
                Guards.rejectIf(
                        proof.id() != null && proof.id().length() > 64, "websocket id is too long");
                var challenge = connection.apiChallenge();
                long user =
                        authenticator.authenticateApiKey(
                                proof.apiKey(),
                                connection.clientIp(),
                                proof.timestamp(),
                                proof.signature(),
                                challenge.challenge());
                try {
                    connection.renewLimits(
                            limits.renewSocket(connection.clientIp(), user, connection.id()));
                    connection.authenticateApiKey(user, proof.apiKey(), challenge);
                } catch (RuntimeException failure) {
                    limits.releaseSocket(connection.clientIp(), user, connection.id());
                    connection.close(
                            WsCloseStatus.SERVICE_OVERLOAD.withReason(
                                    failure
                                                    instanceof
                                                    com.surprising.gateway.provider.service
                                                                    .GatewayRequestLimits.Rejection
                                                            rejected
                                            ? rejected.reason().name()
                                            : "websocket authorization unavailable"));
                    throw failure;
                }
                connection.send(
                        objectMapper.writeValueAsString(
                                WsServerMessage.authenticated(proof.id(), user)));
                connection.admittedMessage();
                return;
            }
            WsClientCommand command = objectMapper.treeToValue(envelope, WsClientCommand.class);
            String op = command.op() == null ? "" : command.op().trim().toLowerCase();
            log.debug("ws.command.start session={} op={}", session.id(), op);
            switch (op) {
                case "apichallenge" ->
                        connection.send(
                                objectMapper.writeValueAsString(
                                        new WsServerMessage(
                                                "apiChallenge",
                                                command.id(),
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                connection.issueApiChallenge(),
                                                null,
                                                java.time.Instant.now())));
                case "authenticate" -> authenticate(connection, command);
                case "subscribe" -> subscribe(connection, command);
                case "unsubscribe" -> unsubscribe(connection, command);
                case "ping" ->
                        connection.send(
                                objectMapper.writeValueAsString(
                                        WsServerMessage.pong(command.id())));
                default ->
                        throw new IllegalArgumentException(
                                "unsupported websocket op: " + command.op());
            }
            connection.admittedMessage();
            log.debug("ws.command.end session={} op={} result=OK", session.id(), op);
        } catch (com.surprising.gateway.provider.service.GatewayRequestLimits.Rejection limited) {
            connection.send(
                    objectMapper.writeValueAsString(
                            new WsServerMessage(
                                    "error",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    java.util.Map.of(
                                            "code",
                                            limited.reason().name(),
                                            "retryAfterSeconds",
                                            limited.retryAfterSeconds()),
                                    limited.reason().name(),
                                    java.time.Instant.now())));
            if (limited.reason()
                            != com.surprising.gateway.provider.service.GatewayRequestLimits.Reason
                                    .RATE_LIMITED
                    || connection.rejectLimit())
                connection.close(
                        WsCloseStatus.SERVICE_OVERLOAD.withReason(limited.reason().name()));
        } catch (Exception ex) {
            logFailure("ws.command.failed", session.id(), ex);
            if (operation.startsWith("c2c.")) {
                String error =
                        (ex instanceof IllegalArgumentException
                                                || ex instanceof IllegalStateException)
                                        && ex.getMessage() != null
                                ? ex.getMessage()
                                : "聊天请求未完成，请稍后重试";
                connection.send(
                        objectMapper.writeValueAsString(
                                java.util.Map.of(
                                        "op",
                                        "c2c.error",
                                        "channel",
                                        "c2c.messages",
                                        "message",
                                        error)));
            } else
                connection.send(
                        objectMapper.writeValueAsString(
                                WsServerMessage.error(null, ex.getMessage())));
        }
    }

    private record ApiKeyProof(
            String op, String id, String apiKey, long timestamp, String signature) {}

    public void afterConnectionClosed(WsTransportSession session, WsCloseStatus status) {
        if (c2c != null) c2c.closed(session.id());
        registry.remove(session.id());
    }

    private void subscribe(ClientConnection connection, WsClientCommand command) {
        SubscriptionTopic topic =
                SubscriptionTopic.fromCommand(command, connection.authenticatedUserId());
        if (topic.userId() != null) {
            long verified =
                    connection.apiKey() == null
                            ? authenticator
                                    .principal(connection.accessToken(), connection.clientIp())
                                    .operatingUserId()
                            : authenticator.apiKeyUser(connection.apiKey(), connection.clientIp());
            Guards.rejectIf(verified != topic.userId(), "websocket identity mismatch");
        }
        products.requireEnabled(topic.productLine());
        if (topic.channel()
                == com.surprising.websocket.api.model.WsApiModels.WsChannel.OPEN_INTEREST) {
            Guards.rejectIf(
                    topic.productLine() == com.surprising.product.api.ProductLine.SPOT,
                    "open interest requires a derivatives product");
        }
        registry.subscribe(connection, topic);
        connection.send(objectMapper.writeValueAsString(WsServerMessage.ack(command.id(), topic)));
        if (realtime != null && topic.userId() != null) {
            var view = realtime.snapshot(topic.productLine(), topic.userId());
            connection.send(
                    objectMapper.writeValueAsString(
                            new WsServerMessage(
                                    "snapshot",
                                    command.id(),
                                    topic.channel().code(),
                                    topic.instrumentId(),
                                    topic.period(),
                                    topic.userId(),
                                    topic.productLine(),
                                    view,
                                    null,
                                    java.time.Instant.now())));
        }
    }

    private void authenticate(ClientConnection connection, WsClientCommand command) {
        limits.checkSocketAuthentication(connection.clientIp());
        String token =
                Guards.hasText(command.token())
                        ? command.token()
                        : connection.browserSessionToken();
        var principal = authenticator.principal(token, connection.clientIp());
        long userId = principal.operatingUserId();
        try {
            Guards.rejectIf(
                    connection.authenticatedUserId() != null
                            && connection.authenticatedUserId() != userId,
                    "websocket session is already authenticated");
            connection.renewLimits(
                    limits.renewSocket(connection.clientIp(), userId, connection.id()));
            connection.authenticate(userId, token, principal.expiresAt());
        } catch (RuntimeException failure) {
            limits.releaseSocket(connection.clientIp(), userId, connection.id());
            connection.close(
                    WsCloseStatus.SERVICE_OVERLOAD.withReason(
                            failure
                                            instanceof
                                            com.surprising.gateway.provider.service
                                                            .GatewayRequestLimits.Rejection
                                                    rejected
                                    ? rejected.reason().name()
                                    : "websocket authorization unavailable"));
            throw failure;
        }
        connection.send(
                objectMapper.writeValueAsString(
                        WsServerMessage.authenticated(command.id(), userId)));
    }

    private void unsubscribe(ClientConnection connection, WsClientCommand command) {
        SubscriptionTopic topic =
                SubscriptionTopic.fromCommand(command, connection.authenticatedUserId());
        registry.unsubscribe(connection, topic);
        connection.send(
                objectMapper.writeValueAsString(WsServerMessage.unack(command.id(), topic)));
    }

    private void logFailure(String operation, String sessionId, Exception failure) {
        long now = System.nanoTime();
        long next = nextFailureLog.get();
        if (now >= next && nextFailureLog.compareAndSet(next, now + 5_000_000_000L))
            log.warn(
                    "{} session={} error={}",
                    operation,
                    sessionId,
                    failure.getClass().getSimpleName());
    }

    private ClientConnection connection(WsTransportSession session) {
        return registry.connection(session.id());
    }
}
