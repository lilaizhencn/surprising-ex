package com.surprising.candlestick.provider.service;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.trading.api.utils.Guards;
import io.micrometer.core.instrument.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** K 线热数据本地缓存；Kafka Streams 的 RocksDB 是恢复源，PostgreSQL 只保存关闭快照。 */
@Component
public class CandleHotCache {
    private static final int MAX_ENTRIES = 100_000;

    /** 按交易对和周期分桶，查询时只访问目标桶的时间范围。 */
    private final ConcurrentMap<BucketKey, NavigableMap<Instant, CandleResponse>> buckets =
            new ConcurrentHashMap<>();

    private final AtomicInteger entryCount = new AtomicInteger();
    private final LongAdder rangeHits = new LongAdder();
    private final LongAdder rangeMisses = new LongAdder();
    private final LongAdder latestHits = new LongAdder();
    private final LongAdder latestMisses = new LongAdder();

    public CandleHotCache() {
        this(null, null);
    }

    @Autowired
    public CandleHotCache(
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Autowired(required = false)
                    com.surprising.candlestick.provider.config.CandlestickProperties properties) {
        if (meterRegistry != null) {
            String productLine = properties == null ? "SHARED" : properties.getProductLine().name();
            Gauge.builder(
                            "surprising.candlestick.hot-cache.entries",
                            entryCount,
                            AtomicInteger::get)
                    .tag("productLine", productLine)
                    .description("K 线热缓存当前条目数")
                    .register(meterRegistry);
            Gauge.builder("surprising.candlestick.hot-cache.range.hits", rangeHits, LongAdder::sum)
                    .tag("productLine", productLine)
                    .description("K 线区间查询命中热缓存次数")
                    .register(meterRegistry);
            Gauge.builder(
                            "surprising.candlestick.hot-cache.range.misses",
                            rangeMisses,
                            LongAdder::sum)
                    .tag("productLine", productLine)
                    .description("K 线区间查询未命中热缓存次数")
                    .register(meterRegistry);
            Gauge.builder(
                            "surprising.candlestick.hot-cache.latest.hits",
                            latestHits,
                            LongAdder::sum)
                    .tag("productLine", productLine)
                    .description("K 线最新查询命中热缓存次数")
                    .register(meterRegistry);
            Gauge.builder(
                            "surprising.candlestick.hot-cache.latest.misses",
                            latestMisses,
                            LongAdder::sum)
                    .tag("productLine", productLine)
                    .description("K 线最新查询未命中热缓存次数")
                    .register(meterRegistry);
        }
    }

    public void put(CandleUpdatedEvent event) {
        if (event == null
                || event.instrumentId() == null
                || event.period() == null
                || event.openTime() == null) return;
        String instrumentId = event.instrumentId().trim().toUpperCase(Locale.ROOT);
        CandleResponse candle =
                new CandleResponse(
                        instrumentId,
                        event.period(),
                        event.openTime(),
                        event.closeTime(),
                        event.openPrice(),
                        event.highPrice(),
                        event.lowPrice(),
                        event.closePrice(),
                        event.baseVolume(),
                        event.quoteVolume(),
                        event.tradeCount(),
                        event.firstTradeId(),
                        event.lastTradeId(),
                        event.firstSequence(),
                        event.lastSequence(),
                        event.status(),
                        event.eventTime());
        NavigableMap<Instant, CandleResponse> bucket =
                buckets.computeIfAbsent(
                        new BucketKey(instrumentId, event.period()),
                        ignored -> new ConcurrentSkipListMap<>());
        bucket.compute(
                event.openTime(),
                (time, previous) -> {
                    if (previous == null) entryCount.incrementAndGet();
                    else if (candle.tradeCount() < previous.tradeCount()
                            || (previous.lastSequence() != null
                                    && candle.lastSequence() != null
                                    && candle.lastSequence() < previous.lastSequence()))
                        return previous;
                    return candle;
                });
        trimIfNeeded();
    }

    public List<CandleResponse> range(
            String instrumentId, String period, Instant startTime, Instant endTime, int limit) {
        NavigableMap<Instant, CandleResponse> bucket =
                buckets.get(new BucketKey(normalizeSymbol(instrumentId), period));
        if (Guards.isEmpty(bucket)) {
            rangeMisses.increment();
            return List.of();
        }
        rangeHits.increment();
        return bucket.subMap(startTime, true, endTime, false).values().stream()
                .map(this::closeIfExpired)
                .limit(Math.max(1, limit))
                .toList();
    }

    public Optional<CandleResponse> latest(String instrumentId, String period) {
        NavigableMap<Instant, CandleResponse> bucket =
                buckets.get(new BucketKey(normalizeSymbol(instrumentId), period));
        if (bucket == null) {
            latestMisses.increment();
            return Optional.empty();
        }
        Map.Entry<Instant, CandleResponse> latest = bucket.lastEntry();
        if (latest == null) {
            latestMisses.increment();
            return Optional.empty();
        }
        latestHits.increment();
        return Optional.of(closeIfExpired(latest.getValue()));
    }

    public int size() {
        return entryCount.get();
    }

    private void trimIfNeeded() {
        while (entryCount.get() > MAX_ENTRIES) {
            OldestEntry oldest =
                    buckets.entrySet().stream()
                            .map(entry -> {
                                Map.Entry<Instant, CandleResponse> first =
                                        entry.getValue().firstEntry();
                                return first == null
                                        ? null
                                        : new OldestEntry(entry.getKey(), entry.getValue(), first);
                            })
                            .filter(entry -> entry != null)
                            .min(Comparator.comparing(entry -> entry.entry().getKey()))
                            .orElse(null);
            if (oldest == null
                    || !oldest.bucket().remove(oldest.entry().getKey(), oldest.entry().getValue()))
                return;
            entryCount.decrementAndGet();
            if (oldest.bucket().isEmpty()) {
                buckets.remove(oldest.key(), oldest.bucket());
            }
        }
    }

    private String normalizeSymbol(String instrumentId) {
        return instrumentId == null ? "" : instrumentId.trim().toUpperCase(Locale.ROOT);
    }

    private CandleResponse closeIfExpired(CandleResponse value) {
        if (value.status() == CandleStatus.CLOSED
                || value.closeTime() == null
                || value.closeTime().isAfter(Instant.now())) {
            return value;
        }
        return new CandleResponse(
                value.instrumentId(),
                value.period(),
                value.openTime(),
                value.closeTime(),
                value.openPrice(),
                value.highPrice(),
                value.lowPrice(),
                value.closePrice(),
                value.baseVolume(),
                value.quoteVolume(),
                value.tradeCount(),
                value.firstTradeId(),
                value.lastTradeId(),
                value.firstSequence(),
                value.lastSequence(),
                CandleStatus.CLOSED,
                value.updatedAt());
    }

    private record BucketKey(String instrumentId, String period) {}

    private record OldestEntry(
            BucketKey key,
            NavigableMap<Instant, CandleResponse> bucket,
            Map.Entry<Instant, CandleResponse> entry) {}
}
