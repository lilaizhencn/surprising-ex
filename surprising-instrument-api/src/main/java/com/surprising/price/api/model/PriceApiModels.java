package com.surprising.price.api.model;

import com.surprising.product.api.ProductLine;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class PriceApiModels {
    private PriceApiModels() {}

    public record ExchangeRateConvertResponse(
            String fromCurrency,
            String toCurrency,
            BigDecimal amount,
            BigDecimal convertedAmount,
            BigDecimal rate,
            String route,
            Instant rateTime) {}

    public record ExchangeRateQueryResponse(
            String baseCurrency, int count, List<ExchangeRateResponse> rates) {}

    public record ExchangeRateResponse(
            String baseCurrency,
            String quoteCurrency,
            BigDecimal rate,
            String provider,
            Instant rateTime,
            Instant updatedAt) {}

    public record IndexComponentSnapshot(
            String source,
            String sourceSymbol,
            BigDecimal price,
            BigDecimal bidPrice,
            BigDecimal askPrice,
            BigDecimal configuredWeight,
            BigDecimal effectiveWeight,
            SourceStatus status,
            String reason,
            Instant sourceTime,
            Instant receivedAt,
            Long latencyMillis,
            QuoteTransport transport) {}

    /**
     * Fair underlying index calculated from configured external venues. Option sources additionally
     * carry a distinct premium and same-expiry forward reference.
     *
     * <p>The event includes component snapshots so downstream risk and audit systems can explain
     * why a specific index value was produced at a specific time.
     */
    public record IndexPriceEvent(
            String instrumentId,
            BigDecimal indexPrice,
            long sequence,
            PriceStatus status,
            int componentCount,
            int validComponentCount,
            BigDecimal totalConfiguredWeight,
            Instant eventTime,
            List<IndexComponentSnapshot> components,
            OptionPriceReference optionReference) {
        public IndexPriceEvent(
                String instrumentId,
                BigDecimal indexPrice,
                long sequence,
                PriceStatus status,
                int componentCount,
                int validComponentCount,
                BigDecimal totalConfiguredWeight,
                Instant eventTime,
                List<IndexComponentSnapshot> components) {
            this(
                    instrumentId,
                    indexPrice,
                    sequence,
                    status,
                    componentCount,
                    validComponentCount,
                    totalConfiguredWeight,
                    eventTime,
                    components,
                    null);
        }
    }

    public record IndexPriceQueryResponse(
            String instrumentId, int limit, List<IndexPriceResponse> prices) {}

    public record IndexPriceResponse(
            String instrumentId,
            BigDecimal indexPrice,
            long sequence,
            PriceStatus status,
            int componentCount,
            int validComponentCount,
            Instant eventTime,
            List<IndexComponentSnapshot> components) {}

    /**
     * Fair mark price used by risk, liquidation, account equity, and WebSocket display.
     *
     * <p>The perpetual calculation uses price1 for funding convergence and price2 for smoothed book
     * basis. Options must additionally provide {@code sameExpiryForwardPrice}; it is a distinct
     * risk input and must never be synthesized from price1.
     */
    public record MarkPriceEvent(
            ProductLine productLine,
            String instrumentId,
            long instrumentChangeId,
            long markPriceUnits,
            long markPriceTicks,
            BigDecimal markPrice,
            BigDecimal indexPrice,
            BigDecimal sameExpiryForwardPrice,
            BigDecimal price1,
            BigDecimal price2,
            BigDecimal lastTradePrice,
            BigDecimal bestBidPrice,
            BigDecimal bestAskPrice,
            BigDecimal fundingRate,
            Instant nextFundingTime,
            long timeUntilFundingSeconds,
            BigDecimal basisAverage,
            long basisWindowSeconds,
            BigDecimal clampLow,
            BigDecimal clampHigh,
            long sequence,
            PriceStatus status,
            Instant eventTime,
            Instant publishedAt) {}

    /**
     * Single mark-price publication containing both the compact business result and its calculation
     * inputs.
     *
     * <p>Real-time consumers use {@link #result()}; the audit consumer persists the complete
     * envelope asynchronously from the same Kafka record.
     */
    public record MarkPricePublishedEvent(
            MarkPriceEvent result,
            IndexPriceEvent indexInput,
            PerpBookTickerEvent bookInput,
            PerpTradeEvent tradeInput,
            PerpFundingRateEvent fundingInput,
            BigDecimal basisAverage,
            long basisWindowSeconds,
            Instant calculatedAt) {}

    public record MarkPriceQueryResponse(
            String instrumentId, int limit, List<MarkPriceResponse> prices) {}

    public record MarkPriceResponse(
            String instrumentId,
            BigDecimal markPrice,
            long markPriceUnits,
            BigDecimal indexPrice,
            BigDecimal price1,
            BigDecimal price2,
            BigDecimal lastTradePrice,
            BigDecimal bestBidPrice,
            BigDecimal bestAskPrice,
            BigDecimal fundingRate,
            Instant nextFundingTime,
            long timeUntilFundingSeconds,
            BigDecimal basisAverage,
            long basisWindowSeconds,
            BigDecimal clampLow,
            BigDecimal clampHigh,
            long sequence,
            PriceStatus status,
            Instant eventTime) {}

    /** 同一到期期权的外部权利金和远期风险价格；标的指数单独保存在指数事件中。 */
    public record OptionPriceReference(
            BigDecimal premiumPrice, BigDecimal sameExpiryForwardPrice, Instant expiryTime) {
        public OptionPriceReference {
            if (premiumPrice == null
                    || premiumPrice.signum() <= 0
                    || sameExpiryForwardPrice == null
                    || sameExpiryForwardPrice.signum() <= 0
                    || expiryTime == null)
                throw new IllegalArgumentException(
                        "positive option premium, same-expiry forward and expiry are required");
        }
    }

    public record PerpBookTickerEvent(
            @NotBlank String instrumentId,
            @NotNull @Positive BigDecimal bestBidPrice,
            @NotNull @Positive BigDecimal bestAskPrice,
            @PositiveOrZero long sequence,
            @NotNull Instant eventTime) {}

    public record PerpFundingRateEvent(
            @NotBlank String instrumentId,
            @NotNull BigDecimal fundingRate,
            @NotNull Instant nextFundingTime,
            int fundingIntervalHours,
            long sequence,
            @NotNull Instant eventTime) {}

    /**
     * Last-trade input for mark price calculation.
     *
     * <p>This is the internal calculation and audit representation after canonical matcher trades
     * have been converted from their fixed-point wire encoding.
     */
    public record PerpTradeEvent(
            @NotBlank String instrumentId,
            String tradeId,
            @PositiveOrZero long sequence,
            @NotNull Instant tradeTime,
            @NotNull @Positive BigDecimal price,
            @NotNull @Positive BigDecimal quantity,
            String side) {}

    public enum PriceEventType {
        INDEX_PRICE,
        MARK_PRICE
    }

    /**
     * Versioned union event for the product-line price stream.
     *
     * <p>The mark-price branch contains the complete calculation envelope. Its {@link
     * MarkPricePublishedEvent#indexInput()} contains every index component snapshot used for the
     * mark-price calculation, while {@link #generatedAt()} identifies when the published price was
     * generated.
     */
    public record PricePublishedEvent(
            int schemaVersion,
            PriceEventType eventType,
            String instrumentId,
            Instant generatedAt,
            IndexPriceEvent indexPrice,
            MarkPricePublishedEvent markPrice) {
        public static final int CURRENT_SCHEMA_VERSION = 1;

        public PricePublishedEvent {
            if (schemaVersion != CURRENT_SCHEMA_VERSION) {
                throw new IllegalArgumentException(
                        "unsupported price event schema version: " + schemaVersion);
            }
            if (eventType == null
                    || instrumentId == null
                    || instrumentId.isBlank()
                    || generatedAt == null) {
                throw new IllegalArgumentException(
                        "price event type, instrument_id, and generatedAt are required");
            }
            boolean hasIndex = indexPrice != null;
            boolean hasMark = markPrice != null;
            if (hasIndex == hasMark)
                throw new IllegalArgumentException("price event must contain exactly one payload");
            if (eventType == PriceEventType.INDEX_PRICE && (!hasIndex || hasMark)) {
                throw new IllegalArgumentException("index price event payload is required");
            }
            if (eventType == PriceEventType.MARK_PRICE && (!hasMark || hasIndex)) {
                throw new IllegalArgumentException("mark price event payload is required");
            }
            if (eventType == PriceEventType.INDEX_PRICE && indexPrice.components() == null) {
                throw new IllegalArgumentException("index price components are required");
            }
            if (eventType == PriceEventType.MARK_PRICE
                    && (markPrice.result() == null
                            || markPrice.indexInput() == null
                            || markPrice.indexInput().components() == null
                            || markPrice.calculatedAt() == null)) {
                throw new IllegalArgumentException(
                        "mark price calculation inputs and generatedAt are required");
            }
            String payloadSymbol =
                    hasIndex
                            ? indexPrice.instrumentId()
                            : markPrice.result() == null ? null : markPrice.result().instrumentId();
            if (!instrumentId.equals(payloadSymbol)) {
                throw new IllegalArgumentException(
                        "price event instrumentId must match payload instrumentId");
            }
        }

        public static PricePublishedEvent index(IndexPriceEvent event) {
            if (event == null) {
                throw new IllegalArgumentException("index price event is required");
            }
            return new PricePublishedEvent(
                    CURRENT_SCHEMA_VERSION,
                    PriceEventType.INDEX_PRICE,
                    event.instrumentId(),
                    event.eventTime(),
                    event,
                    null);
        }

        public static PricePublishedEvent mark(MarkPricePublishedEvent event) {
            if (event == null
                    || event.result() == null
                    || event.indexInput() == null
                    || event.indexInput().components() == null
                    || event.calculatedAt() == null) {
                throw new IllegalArgumentException(
                        "mark price publication and result are required");
            }
            Instant generatedAt = event.calculatedAt();
            return new PricePublishedEvent(
                    CURRENT_SCHEMA_VERSION,
                    PriceEventType.MARK_PRICE,
                    event.result().instrumentId(),
                    generatedAt,
                    null,
                    event);
        }
    }

    public enum PriceStatus {
        HEALTHY,
        DEGRADED,
        STALE,
        INSUFFICIENT_SOURCES,
        CLAMPED
    }

    public enum QuoteTransport {
        REST,
        PUBLIC_WEBSOCKET
    }

    public enum SourceStatus {
        HEALTHY,
        DISABLED,
        STALE,
        OUTLIER,
        ERROR
    }
}
