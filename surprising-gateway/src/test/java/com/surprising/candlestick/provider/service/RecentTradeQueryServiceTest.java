package com.surprising.candlestick.provider.service;

import static org.assertj.core.api.Assertions.*;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RecentTradeQueryServiceTest {
    @Test
    void retainsLatest50TradesPerInstrumentInDescendingSequenceOrder() {
        var service = new RecentTradeQueryService();
        Instant base = Instant.parse("2026-12-23T01:00:00Z");
        for (int i = 1; i <= 60; i++) {
            service.record(
                    new TradeEvent(
                            "604",
                            "t-" + i,
                            i,
                            base.plusSeconds(i),
                            BigDecimal.valueOf(1000 + i),
                            BigDecimal.ONE,
                            TradeSide.BUY,
                            "m1",
                            "t1"),
                    100L);
        }
        var top5 = service.recent("604", 5);
        assertThat(top5).hasSize(5);
        assertThat(top5.getFirst().sequence()).isEqualTo(60L);
        assertThat(top5.getLast().sequence()).isEqualTo(56L);

        var all = service.recent("604", 50);
        assertThat(all).hasSize(50);
        assertThat(all.getLast().sequence()).isEqualTo(11L);

        assertThat(service.recent("653", 10)).isEmpty();
        assertThatThrownBy(() -> service.recent("604", 51))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
