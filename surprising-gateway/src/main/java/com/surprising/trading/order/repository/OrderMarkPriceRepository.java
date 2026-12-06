package com.surprising.trading.order.repository;

import com.surprising.price.consumer.LatestMarkPriceCache;
import java.time.Duration;
import java.util.OptionalLong;
import org.springframework.stereotype.Component;

@Component
public class OrderMarkPriceRepository {
    private final LatestMarkPriceCache cache;

    public OrderMarkPriceRepository(LatestMarkPriceCache cache) {
        this.cache = cache;
    }

    public OptionalLong latestMarkPriceTicks(
            String instrumentId, long instrumentChangeId, long maxAgeMs) {
        return cache.fresh(instrumentId, Duration.ofMillis(Math.max(1L, maxAgeMs)))
                .filter(v -> v.instrumentChangeId() == instrumentChangeId && v.markPriceTicks() > 0)
                .map(v -> OptionalLong.of(v.markPriceTicks()))
                .orElseGet(OptionalLong::empty);
    }
}
