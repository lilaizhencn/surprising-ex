package com.surprising.price.mark.service;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.price.mark.repository.MarkPriceTickRepository;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** 聚合最新标记价格缓存与历史标记价格仓储，统一执行查询校验和响应组装。 */
@Service
public class MarkPriceQueryService {
    private final MarkPriceTickRepository tickRepository;
    private final LatestMarkPriceCache markPriceCache;

    public MarkPriceQueryService(
            MarkPriceTickRepository tickRepository, LatestMarkPriceCache markPriceCache) {
        this.tickRepository = tickRepository;
        this.markPriceCache = markPriceCache;
    }

    public MarkPriceResponse latest(String instrumentId) {
        return toResponse(markPriceCache.requireFresh(normalizeSymbol(instrumentId)));
    }

    public MarkPriceQueryResponse history(
            String instrumentId, Instant startTime, Instant endTime, int limit) {
        validateRange(startTime, endTime);
        String normalized = normalizeSymbol(instrumentId);
        int safeLimit = Math.min(limit, 5000);
        return new MarkPriceQueryResponse(
                normalized,
                safeLimit,
                tickRepository.history(normalized, startTime, endTime, safeLimit));
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.rejectIf(
                instrumentId == null
                        || !com.surprising.product.api.utils.InstrumentIds.valid(instrumentId),
                "invalid instrumentId");
        return instrumentId;
    }

    private MarkPriceResponse toResponse(MarkPriceEvent event) {
        return new MarkPriceResponse(
                event.instrumentId(),
                event.markPrice(),
                event.markPriceUnits(),
                event.indexPrice(),
                event.price1(),
                event.price2(),
                event.lastTradePrice(),
                event.bestBidPrice(),
                event.bestAskPrice(),
                event.fundingRate(),
                event.nextFundingTime(),
                event.timeUntilFundingSeconds(),
                event.basisAverage(),
                event.basisWindowSeconds(),
                event.clampLow(),
                event.clampHigh(),
                event.sequence(),
                event.status(),
                event.eventTime());
    }

    private void validateRange(Instant startTime, Instant endTime) {
        Guards.rejectIf(
                startTime == null || endTime == null || !startTime.isBefore(endTime),
                "invalid time range");
    }
}
