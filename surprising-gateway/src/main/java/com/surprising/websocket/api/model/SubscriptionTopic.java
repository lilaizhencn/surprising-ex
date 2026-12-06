package com.surprising.websocket.api.model;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import com.surprising.websocket.api.model.WsApiModels.*;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

public record SubscriptionTopic(
        WsChannel channel,
        String instrumentId,
        String period,
        Long userId,
        ProductLine productLine,
        Integer depth) {
    public static final String WILDCARD = "*";
    public static final int MAX_DEPTH = 50;
    private static final Pattern PERIOD_PATTERN = Pattern.compile("[0-9]{1,3}[mhdw]");

    public SubscriptionTopic(WsChannel channel, String instrumentId, String period, Long userId) {
        this(channel, instrumentId, period, userId, null, null);
    }

    public SubscriptionTopic(
            WsChannel channel,
            String instrumentId,
            String period,
            Long userId,
            ProductLine productLine) {
        this(channel, instrumentId, period, userId, productLine, null);
    }

    public SubscriptionTopic {
        Guards.requireNonNull(channel, "channel is required");
        instrumentId = normalizeInstrumentId(instrumentId, channel);
        period = normalizePeriod(period, channel);
        depth = normalizeDepth(depth, channel);
        Guards.rejectIf(
                channel == WsChannel.MARKET_LIST && productLine == null,
                "productLine is required for marketList");
        Guards.rejectIf(
                !channel.isPublicChannel() && userId == null, "private channel requires userId");
    }

    public static SubscriptionTopic fromCommand(WsClientCommand command, Long authenticatedUserId) {
        WsChannel channel = WsChannel.fromCode(command.channel());
        Long userId =
                channel.isPublicChannel()
                        ? null
                        : privateUserId(command.userId(), authenticatedUserId);
        return new SubscriptionTopic(
                channel,
                command.instrumentId(),
                command.period(),
                userId,
                parseProductLine(command.productLine()),
                command.depth());
    }

    public SubscriptionTopic withInstrumentId(String instrumentId) {
        return new SubscriptionTopic(channel, instrumentId, period, userId, productLine, depth);
    }

    public int effectiveDepth() {
        return Objects.requireNonNullElse(depth, MAX_DEPTH);
    }

    private static Integer normalizeDepth(Integer depth, WsChannel channel) {
        if (channel != WsChannel.DEPTH || depth == null) {
            return null;
        }
        Guards.rejectIf(
                depth < 1 || depth > MAX_DEPTH, () -> "depth must be between 1 and " + MAX_DEPTH);
        return depth;
    }

    private static Long privateUserId(Long requestedUserId, Long authenticatedUserId) {
        Guards.requireNonNull(
                authenticatedUserId, "private websocket channel requires authenticated user");
        Guards.rejectIf(
                requestedUserId != null
                        && requestedUserId.longValue() != authenticatedUserId.longValue(),
                "requested userId does not match authenticated user");
        return authenticatedUserId;
    }

    private static String normalizeInstrumentId(String instrumentId, WsChannel channel) {
        if (channel == WsChannel.MARKET_LIST) {
            if (Guards.isBlank(instrumentId) || WILDCARD.equals(instrumentId.trim())) {
                return WILDCARD;
            }
        }
        if (!channel.isPublicChannel() && (Guards.isBlank(instrumentId))) {
            return WILDCARD;
        }
        Guards.requireNonBlank(
                instrumentId, "instrumentId is required for channel " + channel.code());
        String normalized = instrumentId.trim().toUpperCase(Locale.ROOT);
        if (!channel.isPublicChannel() && WILDCARD.equals(normalized)) {
            return WILDCARD;
        }
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    private static ProductLine parseProductLine(String value) {
        if (Guards.isBlank(value)) {
            return null;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        ProductLine byAccountType = ProductLine.fromAccountTypeCode(normalized).orElse(null);
        if (byAccountType != null) {
            return byAccountType;
        }
        ProductLine byContractType = ProductLine.fromContractTypeCode(normalized).orElse(null);
        if (byContractType != null) {
            return byContractType;
        }
        String enumName = normalized.replace('-', '_');
        for (ProductLine productLine : ProductLine.values()) {
            if (productLine.name().equals(enumName)
                    || productLine.topicSegment().equalsIgnoreCase(value.trim())) {
                return productLine;
            }
        }
        throw new IllegalArgumentException("unsupported productLine: " + value);
    }

    private static String normalizePeriod(String period, WsChannel channel) {
        if (channel != WsChannel.CANDLES) {
            return null;
        }
        Guards.requireNonBlank(period, "period is required for candles");
        String normalized = period.trim().toLowerCase(Locale.ROOT);
        Guards.rejectIf(
                !PERIOD_PATTERN.matcher(normalized).matches(),
                () -> "invalid candle period: " + period);
        return normalized;
    }
}
