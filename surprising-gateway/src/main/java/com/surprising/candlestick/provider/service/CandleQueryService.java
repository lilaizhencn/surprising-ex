package com.surprising.candlestick.provider.service;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.aggregation.CandleKey;
import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.candlestick.provider.repository.CandleQueryRepository;
import com.surprising.gateway.provider.support.MarketDataBinaryCodec;
import com.surprising.trading.api.utils.Guards;
import io.micrometer.core.instrument.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class CandleQueryService {
    private static final long VALKEY_HISTORY_TTL_SECONDS = 60L;

    private final CandleQueryRepository candleQueryRepository;
    private final CandlestickProperties properties;
    private final CandleHotCache hotCache;
    private final RedisConnectionFactory redisConnectionFactory;
    private final LongAdder databaseFallbacks = new LongAdder();
    private final LongAdder valkeyHits = new LongAdder();

    public CandleQueryService(
            CandleQueryRepository candleQueryRepository, CandlestickProperties properties) {
        this(candleQueryRepository, properties, null, null, null);
    }

    public CandleQueryService(
            CandleQueryRepository candleQueryRepository,
            CandlestickProperties properties,
            CandleHotCache hotCache) {
        this(candleQueryRepository, properties, hotCache, null, null);
    }

    public CandleQueryService(
            CandleQueryRepository candleQueryRepository,
            CandlestickProperties properties,
            CandleHotCache hotCache,
            MeterRegistry meterRegistry) {
        this(candleQueryRepository, properties, hotCache, meterRegistry, null);
    }

    @Autowired
    public CandleQueryService(
            CandleQueryRepository candleQueryRepository,
            CandlestickProperties properties,
            CandleHotCache hotCache,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Autowired(required = false) RedisConnectionFactory redisConnectionFactory) {
        this.candleQueryRepository = candleQueryRepository;
        this.properties = properties;
        this.hotCache = hotCache;
        this.redisConnectionFactory = redisConnectionFactory;
        if (meterRegistry != null) {
            Gauge.builder(
                            "surprising.candlestick.query.database-fallbacks",
                            databaseFallbacks,
                            LongAdder::sum)
                    .tag("productLine", properties.getProductLine().name())
                    .description("K 线查询回退数据库次数")
                    .register(meterRegistry);
            Gauge.builder("surprising.candlestick.query.valkey-hits", valkeyHits, LongAdder::sum)
                    .tag("productLine", properties.getProductLine().name())
                    .description("K 线历史查询命中 Valkey 二进制缓存次数")
                    .register(meterRegistry);
        }
    }

    public CandleQueryResponse query(
            String instrumentId, String period, Instant startTime, Instant endTime, int limit) {
        String normalizedSymbol = CandleKey.normalizeSymbol(instrumentId);
        CandlePeriod candlePeriod = CandlePeriod.fromCode(period);
        validateRange(startTime, endTime);
        int safeLimit = Math.min(limit, properties.getQuery().getMaxLimit());
        List<CandleResponse> hotCandles =
                hotCache == null
                        ? List.of()
                        : hotCache.range(
                                normalizedSymbol,
                                candlePeriod.code(),
                                startTime,
                                endTime,
                                safeLimit);
        // 已关闭分钟也组成当前大周期的持久部分，再与最新实时完整快照合并。
        Instant now = Instant.now();
        Instant closedEnd = endTime.isBefore(now) ? endTime : now;
        List<CandleResponse> persistedCandles =
                startTime.isBefore(closedEnd)
                        ? loadPersistedRange(
                                normalizedSymbol,
                                candlePeriod.code(),
                                startTime,
                                closedEnd,
                                safeLimit)
                        : List.of();
        Map<Instant, CandleResponse> merged = new LinkedHashMap<>();
        persistedCandles.forEach(candle -> merged.put(candle.openTime(), candle));
        hotCandles.forEach(candle -> merged.put(candle.openTime(), candle));
        List<CandleResponse> actualCandles =
                merged.values().stream()
                        .sorted(Comparator.comparing(CandleResponse::openTime))
                        .limit(safeLimit)
                        .toList();
        Instant firstOpen = candlePeriod.floor(startTime);
        if (firstOpen.isBefore(startTime)) firstOpen = candlePeriod.closeTime(firstOpen);
        CandleResponse previous =
                actualCandles.isEmpty() || actualCandles.getFirst().openTime().isAfter(firstOpen)
                        ? candleQueryRepository.findBefore(normalizedSymbol, firstOpen).orElse(null)
                        : null;
        return new CandleQueryResponse(
                normalizedSymbol,
                candlePeriod.code(),
                safeLimit,
                fillNoTradePeriods(
                        actualCandles,
                        previous,
                        firstOpen,
                        candlePeriod,
                        endTime.isBefore(now) ? endTime : now,
                        safeLimit));
    }

    /** 只在已有真实成交之后补齐无成交周期；价格沿用真实收盘价，成交量与笔数为零。 */
    private List<CandleResponse> fillNoTradePeriods(
            List<CandleResponse> actual,
            CandleResponse previous,
            Instant start,
            CandlePeriod period,
            Instant through,
            int limit) {
        if (actual.isEmpty() && previous == null) return actual;
        Map<Instant, CandleResponse> byOpenTime = new TreeMap<>();
        actual.forEach(candle -> byOpenTime.put(candle.openTime(), candle));
        List<CandleResponse> result = new ArrayList<>(limit);
        if (previous == null) {
            previous = actual.getFirst();
            start = previous.openTime();
        }
        for (Instant open = start;
                open.isBefore(through) && result.size() < limit;
                open = period.closeTime(open)) {
            CandleResponse real = byOpenTime.get(open);
            if (real != null) {
                result.add(real);
                previous = real;
                continue;
            }
            Instant close = period.closeTime(open);
            BigDecimal price = previous.closePrice();
            CandleResponse carried =
                    new CandleResponse(
                            previous.instrumentId(),
                            period.code(),
                            open,
                            close,
                            price,
                            price,
                            price,
                            price,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            0,
                            null,
                            null,
                            null,
                            null,
                            close.isAfter(through) ? CandleStatus.PARTIAL : CandleStatus.CLOSED,
                            previous.updatedAt());
            result.add(carried);
            previous = carried;
        }
        return List.copyOf(result);
    }

    public Optional<CandleResponse> latest(String instrumentId, String period) {
        String normalizedSymbol = CandleKey.normalizeSymbol(instrumentId);
        CandlePeriod candlePeriod = CandlePeriod.fromCode(period);
        if (hotCache != null) {
            Optional<CandleResponse> latest =
                    hotCache.latest(normalizedSymbol, candlePeriod.code());
            if (latest.isPresent()) {
                return latest;
            }
        }
        databaseFallbacks.increment();
        return candleQueryRepository.findLatest(normalizedSymbol, candlePeriod.code());
    }

    private List<CandleResponse> loadPersistedRange(
            String instrumentId, String period, Instant startTime, Instant endTime, int limit) {
        CandlePeriod candlePeriod = CandlePeriod.fromCode(period);
        long startBucket = candlePeriod.floor(startTime).toEpochMilli();
        long endBucket = candlePeriod.floor(endTime).toEpochMilli();
        byte[] cacheKey =
                ("surprising:candle:hist:"
                                + properties.getProductLine().name()
                                + ":"
                                + instrumentId
                                + ":"
                                + period
                                + ":"
                                + startBucket
                                + ":"
                                + endBucket
                                + ":"
                                + limit)
                        .getBytes(StandardCharsets.UTF_8);
        if (redisConnectionFactory != null) {
            try (var conn = redisConnectionFactory.getConnection()) {
                byte[] cached = conn.stringCommands().get(cacheKey);
                if (cached != null && MarketDataBinaryCodec.isSmdb(cached)) {
                    valkeyHits.increment();
                    return MarketDataBinaryCodec.decodeCandlesResponse(cached).candles();
                }
            } catch (RuntimeException failure) {
                log.debug("Valkey candle cache read failed; falling back to PG", failure);
            }
        }
        databaseFallbacks.increment();
        List<CandleResponse> rows =
                candleQueryRepository.findRange(instrumentId, period, startTime, endTime, limit);
        if (redisConnectionFactory != null && !rows.isEmpty()) {
            try (var conn = redisConnectionFactory.getConnection()) {
                byte[] encoded =
                        MarketDataBinaryCodec.encodeCandlesList(instrumentId, period, limit, rows);
                conn.stringCommands().setEx(cacheKey, VALKEY_HISTORY_TTL_SECONDS, encoded);
            } catch (RuntimeException failure) {
                log.debug("Valkey candle cache write failed", failure);
            }
        }
        return rows;
    }

    private void validateRange(Instant startTime, Instant endTime) {
        Guards.rejectIf(startTime == null || endTime == null, "startTime and endTime are required");
        Guards.rejectIf(!startTime.isBefore(endTime), "startTime must be before endTime");
    }
}
