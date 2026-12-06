package com.surprising.price.consumer;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.consumer.config.MarkPriceConsumerProperties;
import com.surprising.trading.api.utils.Guards;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class LatestMarkPriceCache {
    private final MarkPriceConsumerProperties properties;
    private final Clock clock;
    private final ConcurrentMap<String, MarkPriceEvent> latestBySymbol = new ConcurrentHashMap<>();

    @Autowired
    public LatestMarkPriceCache(MarkPriceConsumerProperties properties) {
        this(properties, Clock.systemUTC());
    }

    LatestMarkPriceCache(MarkPriceConsumerProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public boolean update(MarkPriceEvent event) {
        validate(event, clock.instant());
        String instrumentId = normalizeSymbol(event.instrumentId());
        MarkPriceEvent updated =
                latestBySymbol.compute(
                        instrumentId,
                        (ignored, current) ->
                                current == null || newer(event, current) ? event : current);
        return updated == event;
    }

    public Optional<MarkPriceEvent> latest(String instrumentId) {
        return Optional.ofNullable(latestBySymbol.get(normalizeSymbol(instrumentId)));
    }

    public Optional<MarkPriceEvent> fresh(String instrumentId) {
        return latest(instrumentId).filter(this::isFresh);
    }

    public Optional<MarkPriceEvent> fresh(String instrumentId, Duration maxAge) {
        Guards.rejectIf(
                maxAge == null || maxAge.isZero() || maxAge.isNegative(),
                "maxAge must be positive");
        return latest(instrumentId).filter(event -> isFresh(event, maxAge));
    }

    public MarkPriceEvent requireFresh(String instrumentId) {
        MarkPriceEvent event =
                latest(instrumentId)
                        .orElseThrow(() ->
                                new StaleMarkPriceException(
                                        "mark price unavailable: "
                                                + normalizeSymbol(instrumentId)));
        if (!isFresh(event)) {
            throw new StaleMarkPriceException(
                    "mark price is stale: "
                            + event.instrumentId()
                            + " eventTime="
                            + event.eventTime());
        }
        return event;
    }

    public boolean isFresh(MarkPriceEvent event) {
        return isFresh(event, properties.getMaxAge());
    }

    private boolean isFresh(MarkPriceEvent event, Duration maxAge) {
        Instant now = clock.instant();
        return !event.eventTime().isAfter(now.plus(properties.getAllowedFutureSkew()))
                && !event.eventTime().isBefore(now.minus(maxAge));
    }

    public List<MarkPriceEvent> freshSnapshots() {
        return freshSnapshots(properties.getMaxAge());
    }

    public List<MarkPriceEvent> freshSnapshots(Duration maxAge) {
        Guards.rejectIf(
                maxAge == null || maxAge.isZero() || maxAge.isNegative(),
                "maxAge must be positive");
        return latestBySymbol.values().stream()
                .filter(event -> isFresh(event, maxAge))
                .sorted(Comparator.comparing(MarkPriceEvent::instrumentId))
                .toList();
    }

    public Duration maxAge() {
        return properties.getMaxAge();
    }

    private void validate(MarkPriceEvent event, Instant now) {
        Guards.rejectIf(
                event == null
                        || event.productLine() == null
                        || event.productLine() != properties.getProductLine(),
                "mark price product line does not match consumer");
        Guards.rejectIf(
                event.instrumentChangeId() <= 0
                        || event.markPriceUnits() <= 0
                        || event.markPriceTicks() <= 0
                        || event.sequence() <= 0
                        || event.eventTime() == null
                        || event.publishedAt() == null,
                "mark price fixed-point fields and timestamps must be positive");
        Guards.rejectIf(
                event.status() == null
                        || event.status() == PriceStatus.STALE
                        || event.status() == PriceStatus.INSUFFICIENT_SOURCES,
                () -> "mark price status is not usable: " + event.status());
        Guards.rejectIf(
                event.eventTime().isAfter(now.plus(properties.getAllowedFutureSkew())),
                () -> "mark price eventTime is in the future: " + event.eventTime());
        Guards.rejectIf(
                event.publishedAt().isBefore(event.eventTime()),
                "mark price publishedAt precedes eventTime");
        Guards.rejectIf(
                event.publishedAt().isAfter(now.plus(properties.getAllowedFutureSkew())),
                () -> "mark price publishedAt is in the future: " + event.publishedAt());
        normalizeSymbol(event.instrumentId());
    }

    private boolean newer(MarkPriceEvent candidate, MarkPriceEvent current) {
        return candidate.sequence() > current.sequence()
                || candidate.sequence() == current.sequence()
                        && candidate.eventTime().isAfter(current.eventTime());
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
