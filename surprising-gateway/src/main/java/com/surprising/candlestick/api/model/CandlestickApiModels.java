package com.surprising.candlestick.api.model;

import com.surprising.trading.api.utils.Guards;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class CandlestickApiModels {
    private CandlestickApiModels() {}

    public enum CandlePeriod {
        M1("1m", Duration.ofMinutes(1)),
        M3("3m", Duration.ofMinutes(3)),
        M5("5m", Duration.ofMinutes(5)),
        M15("15m", Duration.ofMinutes(15)),
        M30("30m", Duration.ofMinutes(30)),
        H1("1h", Duration.ofHours(1)),
        H2("2h", Duration.ofHours(2)),
        H4("4h", Duration.ofHours(4)),
        H6("6h", Duration.ofHours(6)),
        H12("12h", Duration.ofHours(12)),
        D1("1d", Duration.ofDays(1)),
        W1("1w", Duration.ofDays(7));

        private final String code;
        private final Duration duration;

        CandlePeriod(String code, Duration duration) {
            this.code = code;
            this.duration = duration;
        }

        public String code() {
            return code;
        }

        public Duration duration() {
            return duration;
        }

        public Instant floor(Instant instant) {
            long bucketMillis = duration.toMillis();
            long epochMillis = instant.toEpochMilli();
            return Instant.ofEpochMilli(Math.floorDiv(epochMillis, bucketMillis) * bucketMillis);
        }

        public Instant closeTime(Instant openTime) {
            return openTime.plus(duration);
        }

        public static CandlePeriod fromCode(String code) {
            String normalized = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
            return Arrays.stream(values())
                    .filter(period -> period.code.equals(normalized) || period.name().equalsIgnoreCase(normalized))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unsupported candle period: " + code));
        }
    }

    public record CandleQueryResponse(
            String instrumentId,
            String period,
            int limit,
            List<CandleResponse> candles) {
    }

    public record CandleResponse(
            String instrumentId,
            String period,
            Instant openTime,
            Instant closeTime,
            BigDecimal openPrice,
            BigDecimal highPrice,
            BigDecimal lowPrice,
            BigDecimal closePrice,
            BigDecimal baseVolume,
            BigDecimal quoteVolume,
            long tradeCount,
            String firstTradeId,
            String lastTradeId,
            Long firstSequence,
            Long lastSequence,
            CandleStatus status,
            Instant updatedAt) {
    }

    public enum CandleStatus {
        PARTIAL,
        CLOSED
    }

    /**
     * Realtime candle update emitted to Kafka after every accepted trade changes a candle.
     *
     * <p>WebSocket/fanout services should consume this event from the candle topic and push the
     * latest snapshot to subscribed clients. {@code status=PARTIAL} means the candle is still open;
     * {@code status=CLOSED} means the time bucket has ended.</p>
     */
    public record CandleUpdatedEvent(
            String instrumentId,
            String period,
            Instant openTime,
            Instant closeTime,
            BigDecimal openPrice,
            BigDecimal highPrice,
            BigDecimal lowPrice,
            BigDecimal closePrice,
            BigDecimal baseVolume,
            BigDecimal quoteVolume,
            long tradeCount,
            String firstTradeId,
            String lastTradeId,
            Long firstSequence,
            Long lastSequence,
            CandleStatus status,
            Instant eventTime,
            Instant emittedAt,
            Integer sourcePartition,
            Long sourceOffset) {
    }

    /**
     * Executed perpetual trade produced by the matching/trading service.
     *
     * <p>The Kafka record key must be the normalized {@code instrumentId}. That keeps all trades for
     * one instrumentId in one Kafka partition, which is the concurrency boundary for candle aggregation.
     * {@code tradeId} and {@code sequence} are both carried so the consumer can reject duplicates
     * and old replayed trades after restarts or Kafka redelivery.</p>
     */
    public record TradeEvent(
            @NotBlank String instrumentId,
            @NotBlank String tradeId,
            @PositiveOrZero long sequence,
            @NotNull Instant tradeTime,
            @NotNull @Positive BigDecimal price,
            @NotNull @Positive BigDecimal quantity,
            @NotNull TradeSide side,
            String makerOrderId,
            String takerOrderId) {

        /**
         * Stable idempotency key used by the RocksDB dedupe state store.
         */
        public String idempotencyKey() {
            if (Guards.hasText(tradeId)) {
                return "trade:" + tradeId.trim();
            }
            return "sequence:" + sequence;
        }
    }

    public enum TradeSide {
        BUY,
        SELL,
        UNKNOWN
    }
}
