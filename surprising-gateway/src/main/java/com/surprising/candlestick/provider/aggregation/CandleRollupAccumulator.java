package com.surprising.candlestick.provider.aggregation;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CandleRollupAccumulator {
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
    private Instant firstMinute;
    private Instant lastMinute;
    private Instant updatedAt;
    private boolean complete;
    // One replaceable minute tail, owned and restored with this rollup's RocksDB value.
    // Its cumulative quantities are excluded from the folded totals until the minute advances.
    private CandleUpdatedEvent activeMinute;

    public static CandleRollupAccumulator create(
            String instrumentId, CandlePeriod period, Instant openTime) {
        CandleRollupAccumulator value = new CandleRollupAccumulator();
        value.instrumentId = instrumentId;
        value.period = period.code();
        value.openTime = openTime;
        value.closeTime = period.closeTime(openTime);
        return value;
    }

    public void add(CandleUpdatedEvent minute) {
        Guards.rejectStateIf(complete, "closed candle rollup is immutable");
        if (firstMinute == null || minute.openTime().isBefore(firstMinute)) {
            firstMinute = minute.openTime();
            openPrice = minute.openPrice();
            firstTradeId = minute.firstTradeId();
            firstSequence = minute.firstSequence();
        }
        if (lastMinute == null || minute.openTime().isAfter(lastMinute)) {
            lastMinute = minute.openTime();
            closePrice = minute.closePrice();
            lastTradeId = minute.lastTradeId();
            lastSequence = minute.lastSequence();
        }
        highPrice = highPrice == null ? minute.highPrice() : highPrice.max(minute.highPrice());
        lowPrice = lowPrice == null ? minute.lowPrice() : lowPrice.min(minute.lowPrice());
        baseVolume = baseVolume.add(minute.baseVolume());
        quoteVolume = quoteVolume.add(minute.quoteVolume());
        tradeCount += minute.tradeCount();
        if (updatedAt == null || minute.eventTime().isAfter(updatedAt)) {
            updatedAt = minute.eventTime();
        }
    }

    public void close() {
        complete = true;
    }

    public CandleUpdatedEvent event(Instant emittedAt) {
        if (activeMinute != null) {
            boolean empty = firstMinute == null;
            return new CandleUpdatedEvent(
                    instrumentId,
                    period,
                    openTime,
                    closeTime,
                    empty ? activeMinute.openPrice() : openPrice,
                    empty ? activeMinute.highPrice() : highPrice.max(activeMinute.highPrice()),
                    empty ? activeMinute.lowPrice() : lowPrice.min(activeMinute.lowPrice()),
                    activeMinute.closePrice(),
                    baseVolume.add(activeMinute.baseVolume()),
                    quoteVolume.add(activeMinute.quoteVolume()),
                    Math.addExact(tradeCount, activeMinute.tradeCount()),
                    empty ? activeMinute.firstTradeId() : firstTradeId,
                    activeMinute.lastTradeId(),
                    empty ? activeMinute.firstSequence() : firstSequence,
                    activeMinute.lastSequence(),
                    complete ? CandleStatus.CLOSED : CandleStatus.PARTIAL,
                    updatedAt == null || activeMinute.eventTime().isAfter(updatedAt)
                            ? activeMinute.eventTime()
                            : updatedAt,
                    emittedAt,
                    null,
                    null);
        }
        return new CandleUpdatedEvent(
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
                complete ? CandleStatus.CLOSED : CandleStatus.PARTIAL,
                updatedAt,
                emittedAt,
                null,
                null);
    }
}
