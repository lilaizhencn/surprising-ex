package com.surprising.price.index.service;

import com.surprising.price.api.model.PriceApiModels.IndexPriceResponse;
import com.surprising.price.index.repository.*;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 聚合指数价格主记录与成分明细。 */
@Service
@RequiredArgsConstructor
public class IndexPriceQueryService {
    private final IndexPriceTickRepository tickRepository;
    private final IndexPriceComponentRepository componentRepository;

    public List<IndexPriceResponse> history(
            String instrumentId, Instant startTime, Instant endTime, int limit) {
        return tickRepository.history(instrumentId, startTime, endTime, limit).stream()
                .map(tick ->
                        new IndexPriceResponse(
                                tick.instrumentId(),
                                tick.indexPrice(),
                                tick.sequence(),
                                tick.status(),
                                tick.componentCount(),
                                tick.validComponentCount(),
                                tick.eventTime(),
                                componentRepository.find(tick.instrumentId(), tick.sequence())))
                .toList();
    }
}
