package com.surprising.candlestick.provider.service;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.aggregation.*;
import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.candlestick.provider.model.CandleSnapshot;
import com.surprising.candlestick.provider.repository.PostgresCandleSink;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.provider.RealtimeRouter;
import com.surprising.trading.api.model.TradingApiModels.OrderSide;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 轻量纯内存 K 线聚合引擎（方案 B）：直接消费 Core Aeron 实时成交流，彻底移除 Kafka Streams 与 RocksDB。
 *
 * <p>单线程后台消费有界队列（不阻塞 {@link RealtimeRouter}），按单调递增 {@code sequence} 去重， 维护活跃 1m 桶与多周期
 * rollup，定时批量 {@code UPSERT} 关闭的 1m 快照至 PostgreSQL，并实时更新 {@link CandleHotCache} 与推送 WS。
 */
@Component("candleStreamsHealthIndicator")
@Slf4j
public class AeronCandlestickEngine implements SmartLifecycle, HealthIndicator {
    private static final CoreOrderSide[] ORDER_SIDES = CoreOrderSide.values();

    private final CandlestickProperties properties;
    private final PostgresCandleSink candleSink;
    private final SymbolRegistryService symbolRegistryService;
    private final PublicTradeEventMapper tradeEventMapper;
    private final CandleHotCache hotCache;
    private final RecentTradeQueryService recentTrades;
    private final RealtimeRouter realtime;
    private final ObjectMapper objectMapper;
    private final List<CandlePeriod> rollupPeriods;
    private final ProductLine productLine;

    private final ArrayBlockingQueue<PublicTradeEvent> inbound = new ArrayBlockingQueue<>(16384);
    private final Map<String, CandleAccumulator> activeMinutes = new HashMap<>();
    private final Map<String, CandleSnapshot> pendingFlush = new LinkedHashMap<>();
    private final Map<String, Long> lastSequenceByInstrument = new HashMap<>();
    private final Map<String, CandleRollupAccumulator> activeRollups = new HashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedTrades = new AtomicLong(0);
    private final AtomicLong processedTrades = new AtomicLong(0);
    private volatile Thread worker;
    private final Consumer<RealtimeFrame> tradeListener = this::onRealtimeTradeFrame;

    @Autowired
    public AeronCandlestickEngine(
            CandlestickProperties properties,
            PostgresCandleSink candleSink,
            SymbolRegistryService symbolRegistryService,
            PublicTradeEventMapper tradeEventMapper,
            CandleHotCache hotCache,
            @Autowired(required = false) RecentTradeQueryService recentTrades,
            @Autowired(required = false) RealtimeRouter realtime,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.candleSink = candleSink;
        this.symbolRegistryService = symbolRegistryService;
        this.tradeEventMapper = tradeEventMapper;
        this.hotCache = hotCache;
        this.recentTrades = recentTrades;
        this.realtime = realtime;
        this.objectMapper = objectMapper;
        this.productLine = properties.getProductLine();
        this.rollupPeriods =
                properties.getPeriods().stream()
                        .map(CandlePeriod::fromCode)
                        .filter(period -> period != CandlePeriod.M1)
                        .distinct()
                        .toList();
    }

    @Override
    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        if (realtime != null) {
            realtime.registerTradeListener(productLine, tradeListener);
        }
        worker =
                Thread.ofPlatform()
                        .name("aeron-candlestick-" + productLine.name().toLowerCase())
                        .daemon(true)
                        .start(this::runLoop);
        log.info(
                "AeronCandlestickEngine started productLine={} rollupPeriods={}",
                productLine,
                rollupPeriods);
    }

    @Override
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        if (realtime != null) {
            realtime.unregisterTradeListener(productLine, tradeListener);
        }
        Thread current = worker;
        if (current != null) {
            current.interrupt();
            try {
                current.join(3000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public Health health() {
        boolean up = running.get() && worker != null && worker.isAlive();
        return (up ? Health.up() : Health.down())
                .withDetail("mode", "AERON_IN_MEMORY")
                .withDetail("productLine", productLine.name())
                .withDetail("processedTrades", processedTrades.get())
                .withDetail("droppedTrades", droppedTrades.get())
                .withDetail("queuedTrades", inbound.size())
                .build();
    }

    /** 由 RealtimeRouter 回调：非阻塞解码 25B 成交载荷并入队，绝不阻塞路由线程。 */
    void onRealtimeTradeFrame(RealtimeFrame frame) {
        if (!running.get() || frame == null || frame.payloadLength() != 25) return;
        ByteBuffer b = ByteBuffer.wrap(frame.payload()).order(ByteOrder.LITTLE_ENDIAN);
        long priceTicks = b.getLong();
        long quantitySteps = b.getLong();
        b.getLong(); // skip maker/taker match id
        int sideIdx = b.get();
        OrderSide takerSide =
                (sideIdx >= 0
                                && sideIdx < ORDER_SIDES.length
                                && ORDER_SIDES[sideIdx] == CoreOrderSide.SELL)
                        ? OrderSide.SELL
                        : OrderSide.BUY;
        PublicTradeEvent trade =
                new PublicTradeEvent(
                        frame.entityId(),
                        frame.sequence(),
                        frame.instrumentId(),
                        takerSide,
                        priceTicks,
                        quantitySteps,
                        Instant.ofEpochMilli(frame.timestamp()));
        if (!inbound.offer(trade)) {
            droppedTrades.incrementAndGet();
        }
    }

    private void runLoop() {
        long flushIntervalNanos =
                Math.max(200_000_000L, properties.getFlush().getInterval().toNanos());
        long nextFlushNanos = System.nanoTime() + flushIntervalNanos;
        List<PublicTradeEvent> batch = new ArrayList<>(256);
        while (running.get()) {
            try {
                long waitNanos = Math.max(1_000_000L, nextFlushNanos - System.nanoTime());
                PublicTradeEvent first =
                        inbound.poll(Math.min(waitNanos, 200_000_000L), TimeUnit.NANOSECONDS);
                if (first != null) {
                    batch.clear();
                    batch.add(first);
                    inbound.drainTo(batch, 255);
                    Instant now = Instant.now();
                    for (PublicTradeEvent trade : batch) {
                        processTrade(trade, now);
                    }
                }
                long nowNanos = System.nanoTime();
                if (nowNanos >= nextFlushNanos) {
                    flushAndCloseElapsed(Instant.now());
                    nextFlushNanos = nowNanos + flushIntervalNanos;
                }
            } catch (InterruptedException interrupted) {
                if (!running.get()) break;
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                log.warn("AeronCandlestickEngine loop error productLine={}", productLine, failure);
            }
        }
        // Final drain & flush on shutdown
        batch.clear();
        inbound.drainTo(batch);
        Instant now = Instant.now();
        for (PublicTradeEvent trade : batch) {
            processTrade(trade, now);
        }
        flushAndCloseElapsed(now);
    }

    /** 单线程同步处理一笔成交（同时供单元测试直接调用）。 */
    void processTrade(PublicTradeEvent publicTrade, Instant now) {
        if (publicTrade == null) return;
        TradeEvent trade;
        String instrumentId;
        try {
            trade = tradeEventMapper.toTradeEvent(publicTrade);
            instrumentId = CandleKey.normalizeSymbol(trade.instrumentId());
            if (!symbolRegistryService.isEnabled(instrumentId)) return;
        } catch (IllegalArgumentException ex) {
            log.debug("Ignored invalid trade for candlestick: {}", ex.getMessage());
            return;
        }
        Long lastSeq = lastSequenceByInstrument.get(instrumentId);
        if (lastSeq != null && trade.sequence() <= lastSeq) {
            return;
        }
        lastSequenceByInstrument.put(instrumentId, trade.sequence());
        if (recentTrades != null) {
            recentTrades.record(trade, publicTrade.quantitySteps());
        }

        Instant openTime = CandlePeriod.M1.floor(trade.tradeTime());
        String key = minuteKey(instrumentId, openTime);
        CandleAccumulator acc =
                activeMinutes.computeIfAbsent(
                        key, ignored -> CandleAccumulator.create(instrumentId, CandlePeriod.M1, openTime));
        CandleMath.apply(acc, trade, now);
        processedTrades.incrementAndGet();

        CandleSnapshot snapshot = acc.snapshot(now, null, null);
        if (snapshot.getStatus() == CandleStatus.CLOSED) {
            pendingFlush.put(key, snapshot);
        }
        CandleUpdatedEvent m1Event = toEvent(snapshot, now);
        emitCandle(m1Event);
        applyRollups(m1Event, now);
    }

    void flushAndCloseElapsed(Instant now) {
        if (!activeMinutes.isEmpty()) {
            Iterator<Map.Entry<String, CandleAccumulator>> it = activeMinutes.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, CandleAccumulator> entry = it.next();
                CandleAccumulator acc = entry.getValue();
                if (acc.getCloseTime() != null && !acc.getCloseTime().isAfter(now)) {
                    CandleSnapshot closed = acc.snapshot(now, null, null);
                    pendingFlush.put(entry.getKey(), closed);
                    CandleUpdatedEvent closedEvent = toEvent(closed, now);
                    emitCandle(closedEvent);
                    applyRollups(closedEvent, now);
                    it.remove();
                }
            }
        }
        if (!activeRollups.isEmpty()) {
            Iterator<Map.Entry<String, CandleRollupAccumulator>> it =
                    activeRollups.entrySet().iterator();
            while (it.hasNext()) {
                CandleRollupAccumulator rollup = it.next().getValue();
                if (rollup.getCloseTime() != null && !rollup.getCloseTime().isAfter(now)) {
                    if (rollup.getActiveMinute() != null) {
                        rollup.add(rollup.getActiveMinute());
                        rollup.setActiveMinute(null);
                    }
                    rollup.close();
                    emitCandle(rollup.event(now));
                    it.remove();
                }
            }
        }
        if (!pendingFlush.isEmpty()) {
            List<CandleSnapshot> toPersist = new ArrayList<>(pendingFlush.values());
            try {
                candleSink.upsertBatch(toPersist);
                pendingFlush.clear();
            } catch (RuntimeException failure) {
                log.warn(
                        "Failed to flush {} closed candles to PostgreSQL; will retry",
                        toPersist.size(),
                        failure);
            }
        }
    }

    private void applyRollups(CandleUpdatedEvent minute, Instant now) {
        String instrumentId = CandleKey.normalizeSymbol(minute.instrumentId());
        for (CandlePeriod period : rollupPeriods) {
            Instant openTime = period.floor(minute.openTime());
            String key = rollupKey(instrumentId, period, openTime);
            CandleRollupAccumulator rollup =
                    activeRollups.computeIfAbsent(
                            key, ignored -> CandleRollupAccumulator.create(instrumentId, period, openTime));
            if (rollup.isComplete()) continue;
            if (minute.status() == CandleStatus.PARTIAL) {
                CandleUpdatedEvent prevActive = rollup.getActiveMinute();
                if (prevActive != null && minute.openTime().isAfter(prevActive.openTime())) {
                    rollup.add(prevActive);
                }
                rollup.setActiveMinute(minute);
            } else {
                CandleUpdatedEvent prevActive = rollup.getActiveMinute();
                if (prevActive != null) {
                    if (minute.openTime().isAfter(prevActive.openTime())) {
                        rollup.add(prevActive);
                    }
                    rollup.setActiveMinute(null);
                }
                rollup.add(minute);
            }
            emitCandle(rollup.event(now));
        }
    }

    private void emitCandle(CandleUpdatedEvent event) {
        hotCache.put(event);
        if (realtime != null) {
            realtime.offer(
                    new RealtimeFrame(
                            productLine,
                            RealtimeFrame.Kind.CANDLE,
                            0,
                            Math.max(0, event.emittedAt().toEpochMilli()),
                            0,
                            event.eventTime().toEpochMilli(),
                            0,
                            event.instrumentId(),
                            event.period(),
                            objectMapper.writeValueAsBytes(event)));
        }
    }

    private static CandleUpdatedEvent toEvent(CandleSnapshot s, Instant emittedAt) {
        return new CandleUpdatedEvent(
                s.getInstrumentId(),
                s.getPeriod(),
                s.getOpenTime(),
                s.getCloseTime(),
                s.getOpenPrice(),
                s.getHighPrice(),
                s.getLowPrice(),
                s.getClosePrice(),
                s.getBaseVolume(),
                s.getQuoteVolume(),
                s.getTradeCount(),
                s.getFirstTradeId(),
                s.getLastTradeId(),
                s.getFirstSequence(),
                s.getLastSequence(),
                s.getStatus(),
                s.getUpdatedAt(),
                emittedAt,
                s.getSourcePartition(),
                s.getSourceOffset());
    }

    private static String minuteKey(String instrumentId, Instant openTime) {
        return instrumentId + "|" + openTime.toEpochMilli();
    }

    private static String rollupKey(String instrumentId, CandlePeriod period, Instant openTime) {
        return instrumentId + "|" + period.code() + "|" + openTime.toEpochMilli();
    }
}
