package com.surprising.candlestick.provider.service;

import com.surprising.candlestick.api.model.CandlestickApiModels.TradeEvent;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/** 查询当前产品线最近 50 笔已提交公开成交；由 Aeron 成交流直接写入每品种定长内存环形缓冲，零 Kafka 访问。 */
@Service
public class RecentTradeQueryService {
    static final int MAX_RETAINED_PER_INSTRUMENT = 50;

    private final ConcurrentHashMap<String, ArrayDeque<RecentTrade>> ringByInstrument =
            new ConcurrentHashMap<>();

    public void record(TradeEvent trade, long quantitySteps) {
        if (trade == null || trade.instrumentId() == null) return;
        String normalized = trade.instrumentId().trim().toUpperCase(Locale.ROOT);
        RecentTrade entry =
                new RecentTrade(
                        trade.tradeId(),
                        trade.sequence(),
                        normalized,
                        trade.side().name(),
                        trade.price(),
                        trade.quantity(),
                        quantitySteps,
                        trade.tradeTime());
        ArrayDeque<RecentTrade> ring =
                ringByInstrument.computeIfAbsent(
                        normalized, ignored -> new ArrayDeque<>(MAX_RETAINED_PER_INSTRUMENT + 1));
        synchronized (ring) {
            ring.addFirst(entry);
            while (ring.size() > MAX_RETAINED_PER_INSTRUMENT) {
                ring.removeLast();
            }
        }
    }

    public List<RecentTrade> recent(String instrumentId, int limit) {
        Guards.rejectIf(
                instrumentId == null
                        || !com.surprising.product.api.utils.InstrumentIds.valid(instrumentId),
                "invalid instrumentId");
        Guards.rejectIf(limit < 1 || limit > MAX_RETAINED_PER_INSTRUMENT, "limit must be in [1,50]");
        String normalized = instrumentId.toUpperCase(Locale.ROOT);
        ArrayDeque<RecentTrade> ring = ringByInstrument.get(normalized);
        if (ring == null) return List.of();
        List<RecentTrade> snapshot;
        synchronized (ring) {
            if (ring.isEmpty()) return List.of();
            snapshot = new ArrayList<>(Math.min(limit, ring.size()));
            for (RecentTrade trade : ring) {
                snapshot.add(trade);
                if (snapshot.size() >= limit) break;
            }
        }
        snapshot.sort(Comparator.comparingLong(RecentTrade::sequence).reversed());
        return List.copyOf(snapshot);
    }

    public record RecentTrade(
            String tradeId,
            long sequence,
            String instrumentId,
            String side,
            BigDecimal price,
            BigDecimal quantity,
            long quantitySteps,
            Instant eventTime) {}
}
