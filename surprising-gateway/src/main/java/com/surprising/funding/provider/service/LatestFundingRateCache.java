package com.surprising.funding.provider.service;

import com.surprising.funding.api.model.FundingApiModels.FundingRateResponse;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.exception.StaleFundingRateException;
import com.surprising.price.api.model.PriceApiModels.PerpFundingRateEvent;
import com.surprising.trading.api.utils.Guards;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;

/**
 * Kafka-backed latest predicted funding rates. Database rows are reserved for frozen settlement
 * rates.
 */
@Component
public class LatestFundingRateCache {
    private final FundingProperties properties;
    private final Clock clock;
    private final ConcurrentMap<FundingRateKey, FundingRateResponse> ratesByFundingTime =
            new ConcurrentHashMap<>();

    public LatestFundingRateCache(FundingProperties properties) {
        this.properties = properties;
        this.clock = Clock.systemUTC();
    }

    public boolean update(FundingRateResponse rate) {
        validate(rate, clock.instant());
        String instrumentId = normalizeSymbol(rate.instrumentId());
        FundingRateResponse normalized =
                new FundingRateResponse(
                        instrumentId,
                        rate.sequence(),
                        rate.fundingRatePpm(),
                        rate.premiumRatePpm(),
                        rate.interestRatePpm(),
                        rate.fundingTime(),
                        rate.fundingIntervalHours(),
                        rate.status(),
                        rate.eventTime());
        FundingRateKey key = new FundingRateKey(instrumentId, rate.fundingTime());
        FundingRateResponse updated =
                ratesByFundingTime.compute(
                        key,
                        (ignored, current) ->
                                current == null || newer(normalized, current)
                                        ? normalized
                                        : current);
        return updated == normalized;
    }

    public boolean update(PerpFundingRateEvent event) {
        Guards.rejectIf(
                event == null || event.fundingRate() == null, "funding rate event is required");
        long fundingRatePpm = event.fundingRate().movePointRight(6).longValueExact();
        return update(
                new FundingRateResponse(
                        event.instrumentId(),
                        event.sequence(),
                        fundingRatePpm,
                        0L,
                        0L,
                        event.nextFundingTime(),
                        event.fundingIntervalHours(),
                        "PREDICTED",
                        event.eventTime()));
    }

    public FundingRateResponse requireFresh(String instrumentId) {
        String normalizedSymbol = normalizeSymbol(instrumentId);
        FundingRateResponse rate =
                ratesByFundingTime.entrySet().stream()
                        .filter(entry -> entry.getKey().instrumentId().equals(normalizedSymbol))
                        .map(java.util.Map.Entry::getValue)
                        .max(
                                Comparator.comparing(FundingRateResponse::fundingTime)
                                        .thenComparing(FundingRateResponse::sequence)
                                        .thenComparing(FundingRateResponse::eventTime))
                        .orElse(null);
        if (rate == null || !fresh(rate, clock.instant())) {
            throw new StaleFundingRateException(
                    "funding rate unavailable or stale: " + instrumentId);
        }
        return rate;
    }

    public List<FundingRateResponse> duePredictions(Instant now) {
        return ratesByFundingTime.values().stream()
                .filter(rate -> rate.fundingTime() != null && !rate.fundingTime().isAfter(now))
                .sorted(
                        Comparator.comparing(FundingRateResponse::fundingTime)
                                .thenComparing(FundingRateResponse::instrumentId))
                .toList();
    }

    public void removeIfCurrent(FundingRateResponse rate) {
        if (rate != null) {
            ratesByFundingTime.remove(
                    new FundingRateKey(normalizeSymbol(rate.instrumentId()), rate.fundingTime()),
                    rate);
        }
    }

    public void removeThrough(String instrumentId, Instant fundingTime) {
        String normalized = normalizeSymbol(instrumentId);
        ratesByFundingTime
                .keySet()
                .removeIf(key ->
                        key.instrumentId().equals(normalized)
                                && !key.fundingTime().isAfter(fundingTime));
    }

    private boolean fresh(FundingRateResponse rate, Instant now) {
        return rate.eventTime() != null
                && !rate.eventTime().isAfter(now.plusSeconds(1))
                && !rate.eventTime()
                        .isBefore(now.minus(properties.getCalculation().getMaxRateAge()));
    }

    private boolean newer(FundingRateResponse candidate, FundingRateResponse current) {
        return candidate.sequence() > current.sequence()
                || candidate.sequence() == current.sequence()
                        && candidate.eventTime().isAfter(current.eventTime());
    }

    private void validate(FundingRateResponse rate, Instant now) {
        Guards.rejectIf(
                rate == null
                        || rate.sequence() <= 0
                        || rate.eventTime() == null
                        || rate.fundingTime() == null
                        || rate.fundingIntervalHours() <= 0,
                "funding rate sequence and timestamps are required");
        Guards.rejectIf(
                rate.eventTime().isAfter(now.plusSeconds(1)),
                () -> "funding rate eventTime is in the future: " + rate.eventTime());
        normalizeSymbol(rate.instrumentId());
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    private record FundingRateKey(String instrumentId, Instant fundingTime) {}
}
