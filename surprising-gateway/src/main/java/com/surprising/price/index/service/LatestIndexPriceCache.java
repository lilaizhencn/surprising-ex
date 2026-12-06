package com.surprising.price.index.service;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.index.config.IndexPriceProperties;
import com.surprising.price.index.exception.StaleIndexPriceException;
import com.surprising.trading.api.utils.Guards;
import java.time.*;
import java.util.Locale;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 保存每个交易对最新的 Kafka 指数快照；审计表不作为实时输入。 */
@Component
public class LatestIndexPriceCache {
    private final IndexPriceProperties properties;
    private final Clock clock;
    private final ConcurrentMap<String, IndexPriceEvent> latestBySymbol = new ConcurrentHashMap<>();

    @Autowired
    public LatestIndexPriceCache(IndexPriceProperties properties) {
        this(properties, Clock.systemUTC());
    }

    LatestIndexPriceCache(IndexPriceProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public boolean update(IndexPriceEvent event) {
        validate(event, clock.instant());
        String instrumentId = normalizeSymbol(event.instrumentId());
        IndexPriceEvent updated =
                latestBySymbol.compute(
                        instrumentId,
                        (ignored, current) ->
                                current == null || newer(event, current) ? event : current);
        return updated == event;
    }

    public IndexPriceResponse requireFresh(String instrumentId) {
        IndexPriceEvent event = latestBySymbol.get(normalizeSymbol(instrumentId));
        if (event == null) {
            throw new StaleIndexPriceException("index price unavailable: " + instrumentId);
        }
        if (!isFresh(event)) {
            throw new StaleIndexPriceException(
                    "index price is stale: "
                            + event.instrumentId()
                            + " eventTime="
                            + event.eventTime());
        }
        if (!usable(event.status()) || event.indexPrice() == null) {
            throw new StaleIndexPriceException(
                    "index price is unavailable: "
                            + event.instrumentId()
                            + " status="
                            + event.status());
        }
        return new IndexPriceResponse(
                event.instrumentId(),
                event.indexPrice(),
                event.sequence(),
                event.status(),
                event.componentCount(),
                event.validComponentCount(),
                event.eventTime(),
                event.components());
    }

    boolean isFresh(IndexPriceEvent event) {
        Instant now = clock.instant();
        Duration maxAge = properties.getCalculation().getMaxSourceAge();
        return event.eventTime() != null
                && !event.eventTime().isAfter(now.plusSeconds(1))
                && !event.eventTime().isBefore(now.minus(maxAge));
    }

    private void validate(IndexPriceEvent event, Instant now) {
        if (event == null
                || event.sequence() <= 0
                || event.status() == null
                || event.eventTime() == null) {
            throw new IllegalArgumentException(
                    "index price sequence, status, and eventTime are required");
        }
        Guards.rejectIf(
                event.eventTime().isAfter(now.plusSeconds(1)),
                () -> "index price eventTime is in the future: " + event.eventTime());
        normalizeSymbol(event.instrumentId());
    }

    private boolean newer(IndexPriceEvent candidate, IndexPriceEvent current) {
        return candidate.sequence() > current.sequence()
                || candidate.sequence() == current.sequence()
                        && candidate.eventTime().isAfter(current.eventTime());
    }

    private boolean usable(PriceStatus status) {
        return status == PriceStatus.HEALTHY || status == PriceStatus.DEGRADED;
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }
}
