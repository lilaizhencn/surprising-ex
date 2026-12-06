package com.surprising.candlestick.provider.aggregation;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.model.CandleSnapshot;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

/**
 * Mutable hot-state object stored in Kafka Streams RocksDB.
 *
 * <p>It keeps the full OHLCV snapshot for one {@code instrumentId + period + openTime}. The
 * processor updates this object per accepted trade and later converts it to {@link CandleSnapshot}
 * for PostgreSQL upsert and realtime Kafka emission.
 */
@Getter
@Setter
public class CandleAccumulator {
    private String instrumentId;
    private String period;
    private Instant openTime;
    private Instant closeTime;
    private BigDecimal openPrice;
    private BigDecimal highPrice;
    private BigDecimal lowPrice;
    private BigDecimal closePrice;
    private BigDecimal baseVolume = BigDecimal.ZERO;
    private BigDecimal quoteVolume = BigDecimal.ZERO;
    private long tradeCount;
    private String firstTradeId;
    private String lastTradeId;
    private Long firstSequence;
    private Long lastSequence;
    private Instant firstTradeTime;
    private Instant lastTradeTime;
    private Instant updatedAt;

    public static CandleAccumulator create(
            String instrumentId, CandlePeriod period, Instant openTime) {
        CandleAccumulator accumulator = new CandleAccumulator();
        accumulator.instrumentId = instrumentId;
        accumulator.period = period.code();
        accumulator.openTime = openTime;
        accumulator.closeTime = period.closeTime(openTime);
        return accumulator;
    }

    public CandleSnapshot snapshot(Instant now, Integer sourcePartition, Long sourceOffset) {
        CandleStatus status =
                closeTime != null && !closeTime.isAfter(now)
                        ? CandleStatus.CLOSED
                        : CandleStatus.PARTIAL;
        return new CandleSnapshot(
                instrumentId,
                period,
                openTime,
                closeTime,
                openPrice,
                highPrice,
                lowPrice,
                closePrice,
                baseVolume,
                quoteVolume,
                tradeCount,
                firstTradeId,
                lastTradeId,
                firstSequence,
                lastSequence,
                status,
                updatedAt,
                sourcePartition,
                sourceOffset);
    }
}
