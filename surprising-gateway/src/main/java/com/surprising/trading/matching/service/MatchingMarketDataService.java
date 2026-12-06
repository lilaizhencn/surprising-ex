package com.surprising.trading.matching.service;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.ValkeyMarketData;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import java.time.Instant;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class MatchingMarketDataService {
    private final ValkeyMarketData marketData;
    private final ProductLine product;

    @org.springframework.beans.factory.annotation.Autowired
    public MatchingMarketDataService(StringRedisTemplate redis, TradingOrderProperties properties) {
        this(new ValkeyMarketData(redis), properties.getProductLine());
    }

    public MatchingMarketDataService(ValkeyMarketData marketData, ProductLine product) {
        this.marketData = marketData;
        this.product = java.util.Objects.requireNonNull(product, "market product is required");
    }

    public OrderBookSnapshotResponse orderBookSnapshot(String instrumentId, int depth) {
        com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        if (depth == 0) depth = 30;
        Guards.rejectIf(depth < 1 || depth > 100, "invalid book depth");
        int availableDepth = Math.min(depth, 50);
        var source = marketData.requireBook(product, instrumentId);
        CoreOrderBookView book = source.view();
        String normalized = instrumentId.trim().toUpperCase(Locale.ROOT);
        List<OrderBookLevel> bids =
                book.levels().stream()
                        .filter(level ->
                                level.side()
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreOrderSide.BUY)
                        .sorted(Comparator.comparingLong(CoreBookLevelView::priceTicks).reversed())
                        .limit(availableDepth)
                        .map(MatchingMarketDataService::toLevel)
                        .toList();
        List<OrderBookLevel> asks =
                book.levels().stream()
                        .filter(level ->
                                level.side()
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreOrderSide.SELL)
                        .sorted(Comparator.comparingLong(CoreBookLevelView::priceTicks))
                        .limit(availableDepth)
                        .map(MatchingMarketDataService::toLevel)
                        .toList();
        return new OrderBookSnapshotResponse(
                normalized,
                book.exportSequence(),
                availableDepth,
                bids,
                asks,
                Instant.ofEpochMilli(source.refreshedAt()));
    }

    private static OrderBookLevel toLevel(CoreBookLevelView level) {
        return new OrderBookLevel(level.priceTicks(), level.quantitySteps(), level.orderCount());
    }
}
