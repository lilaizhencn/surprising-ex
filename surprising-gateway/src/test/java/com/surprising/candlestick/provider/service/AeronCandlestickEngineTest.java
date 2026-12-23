package com.surprising.candlestick.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.candlestick.provider.model.CandleSnapshot;
import com.surprising.candlestick.provider.repository.PostgresCandleSink;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.OrderSide;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class AeronCandlestickEngineTest {
    @Test
    void aggregatesTradesIntoM1AndRollupsDeduplicatesAndFlushesClosedMinutes() {
        CandlestickProperties properties = new CandlestickProperties();
        properties.setProductLine(ProductLine.LINEAR_PERPETUAL);
        properties.setPeriods(List.of("1m", "5m"));

        PostgresCandleSink sink = mock(PostgresCandleSink.class);
        SymbolRegistryService registry = mock(SymbolRegistryService.class);
        when(registry.isEnabled("604")).thenReturn(true);

        PublicTradeEventMapper mapper = mock(PublicTradeEventMapper.class);
        when(mapper.toTradeEvent(any()))
                .thenAnswer(
                        inv -> {
                            PublicTradeEvent pt = inv.getArgument(0);
                            return new TradeEvent(
                                    pt.instrumentId(),
                                    pt.tradeId(),
                                    pt.sequence(),
                                    pt.eventTime(),
                                    BigDecimal.valueOf(pt.priceTicks(), 1),
                                    BigDecimal.valueOf(pt.quantitySteps(), 3),
                                    pt.takerSide() == OrderSide.SELL
                                            ? TradeSide.SELL
                                            : TradeSide.BUY,
                                    "m1",
                                    "t1");
                        });

        CandleHotCache hotCache = new CandleHotCache();
        AeronCandlestickEngine engine =
                new AeronCandlestickEngine(
                        properties,
                        sink,
                        registry,
                        mapper,
                        hotCache,
                        new RecentTradeQueryService(),
                        null,
                        new ObjectMapper());

        Instant t0 = Instant.parse("2026-12-23T01:00:05Z");
        Instant t1 = Instant.parse("2026-12-23T01:00:25Z");
        Instant afterClose = Instant.parse("2026-12-23T01:01:02Z");

        engine.processTrade(
                new PublicTradeEvent("t1", 10L, "604", OrderSide.BUY, 10000L, 2000L, t0), t0);
        // Duplicate sequence ignored
        engine.processTrade(
                new PublicTradeEvent("t1-dup", 10L, "604", OrderSide.BUY, 99999L, 9999L, t0), t0);
        engine.processTrade(
                new PublicTradeEvent("t2", 11L, "604", OrderSide.SELL, 10100L, 3000L, t1), t1);

        var latest1m = hotCache.latest("604", "1m").orElseThrow();
        assertThat(latest1m.tradeCount()).isEqualTo(2L);
        assertThat(latest1m.openPrice()).isEqualByComparingTo("1000.0");
        assertThat(latest1m.highPrice()).isEqualByComparingTo("1010.0");
        assertThat(latest1m.closePrice()).isEqualByComparingTo("1010.0");
        assertThat(latest1m.baseVolume()).isEqualByComparingTo("5.000");

        var latest5m = hotCache.latest("604", "5m").orElseThrow();
        assertThat(latest5m.tradeCount()).isEqualTo(2L);
        assertThat(latest5m.closePrice()).isEqualByComparingTo("1010.0");

        // Flush after minute closes -> persisted to PostgreSQL as CLOSED
        engine.flushAndCloseElapsed(afterClose);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<CandleSnapshot>> captor = ArgumentCaptor.forClass(List.class);
        verify(sink, times(1)).upsertBatch(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().getFirst().getStatus()).isEqualTo(CandleStatus.CLOSED);
    }
}
