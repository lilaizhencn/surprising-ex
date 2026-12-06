package com.surprising.candlestick.provider.model;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class CandleSnapshot {
    private String instrumentId;
    private String period;
    private Instant openTime;
    private Instant closeTime;
    private BigDecimal openPrice;
    private BigDecimal highPrice;
    private BigDecimal lowPrice;
    private BigDecimal closePrice;
    private BigDecimal baseVolume;
    private BigDecimal quoteVolume;
    private long tradeCount;
    private String firstTradeId;
    private String lastTradeId;
    private Long firstSequence;
    private Long lastSequence;
    private CandleStatus status;
    private Instant updatedAt;
    private Integer sourcePartition;
    private Long sourceOffset;

    public CandleUpdatedEvent toUpdatedEvent(Instant emittedAt) {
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
                status,
                updatedAt,
                emittedAt,
                sourcePartition,
                sourceOffset);
    }
}
