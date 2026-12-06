package com.surprising.websocket.api.model;

import com.surprising.product.api.ProductLine;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Locale;

public final class WsApiModels {
    private WsApiModels() {}

    public enum WsChannel {
        TRADES("trades", true),
        DEPTH("depth", true),
        BOOK_TICKER("bookTicker", true),
        ACCOUNT_STATE("accountState", false),
        CANDLES("candles", true),
        INDEX_PRICE("index", true),
        MARK_PRICE("mark", true),
        FUNDING_RATE("funding", true),
        OPEN_INTEREST("openInterest", true),
        MARKET_LIST("marketList", true),
        ORDERS("orders", false),
        TRIGGER_ORDERS("triggerOrders", false),
        EXECUTION_REPORTS("executionReports", false),
        POSITIONS("positions", false),
        ACCOUNT_RISK("accountRisk", false),
        POSITION_RISK("positionRisk", false);
        private final String code;
        private final boolean publicChannel;

        WsChannel(String code, boolean publicChannel) {
            this.code = code;
            this.publicChannel = publicChannel;
        }

        public String code() {
            return code;
        }

        public boolean isPublicChannel() {
            return publicChannel;
        }

        public static WsChannel fromCode(String value) {
            String trimmed = value == null ? "" : value.trim();
            String normalized = trimmed.toLowerCase(Locale.ROOT);
            for (WsChannel channel : values()) {
                String compactName = channel.name().replace("_", "");
                if (channel.code.equalsIgnoreCase(trimmed)
                        || channel.name().equalsIgnoreCase(trimmed)
                        || compactName.equalsIgnoreCase(normalized)) {
                    return channel;
                }
            }
            throw new IllegalArgumentException("unsupported websocket channel: " + value);
        }
    }

    public record WsClientCommand(
            @Size(max = 32) String op,
            @Size(max = 64) String id,
            @Size(max = 32) String channel,
            @Size(max = 64) String instrumentId,
            @Size(max = 16) String period,
            Long userId,
            @Size(max = 32) String productLine,
            @Size(max = 4096) String token,
            Integer depth) {
        public WsClientCommand(
                String op,
                String id,
                String channel,
                String instrumentId,
                String period,
                Long userId) {
            this(op, id, channel, instrumentId, period, userId, null, null, null);
        }

        public WsClientCommand(
                String op,
                String id,
                String channel,
                String instrumentId,
                String period,
                Long userId,
                String productLine) {
            this(op, id, channel, instrumentId, period, userId, productLine, null, null);
        }
    }

    public record WsServerMessage(
            String op,
            String id,
            String channel,
            String instrumentId,
            String period,
            Long userId,
            ProductLine productLine,
            Object data,
            String error,
            Instant eventTime) {
        public static WsServerMessage ack(String id, SubscriptionTopic topic) {
            return new WsServerMessage(
                    "subscribed",
                    id,
                    topic.channel().code(),
                    topic.instrumentId(),
                    topic.period(),
                    topic.userId(),
                    topic.productLine(),
                    null,
                    null,
                    Instant.now());
        }

        public static WsServerMessage unack(String id, SubscriptionTopic topic) {
            return new WsServerMessage(
                    "unsubscribed",
                    id,
                    topic.channel().code(),
                    topic.instrumentId(),
                    topic.period(),
                    topic.userId(),
                    topic.productLine(),
                    null,
                    null,
                    Instant.now());
        }

        public static WsServerMessage event(
                SubscriptionTopic topic, Object data, Instant eventTime) {
            return new WsServerMessage(
                    "event",
                    null,
                    topic.channel().code(),
                    topic.instrumentId(),
                    topic.period(),
                    topic.userId(),
                    topic.productLine(),
                    data,
                    null,
                    eventTime);
        }

        public static WsServerMessage pong(String id) {
            return new WsServerMessage(
                    "pong", id, null, null, null, null, null, null, null, Instant.now());
        }

        public static WsServerMessage authenticated(String id, long userId) {
            return new WsServerMessage(
                    "authenticated", id, null, null, null, userId, null, null, null, Instant.now());
        }

        public static WsServerMessage error(String id, String error) {
            return new WsServerMessage(
                    "error", id, null, null, null, null, null, null, error, Instant.now());
        }
    }
}
