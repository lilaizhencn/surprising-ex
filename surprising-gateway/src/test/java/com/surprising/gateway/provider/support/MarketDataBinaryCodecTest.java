package com.surprising.gateway.provider.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.service.RecentTradeQueryService.RecentTrade;
import com.surprising.product.api.ProductLine;
import com.surprising.websocket.api.model.SubscriptionTopic;
import com.surprising.websocket.api.model.WsApiModels.*;
import com.surprising.websocket.provider.model.WsProviderModels.DepthUpdate;
import io.netty.buffer.ByteBuf;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarketDataBinaryCodecTest {
    @Test
    void roundTripsCandlesAndEncodesTradesAndDepthBinary() {
        Instant t0 = Instant.parse("2026-12-23T01:00:00Z");
        Instant t1 = Instant.parse("2026-12-23T01:01:00Z");
        var candle =
                new CandleResponse(
                        "604",
                        "1m",
                        t0,
                        t1,
                        new BigDecimal("46800.5"),
                        new BigDecimal("46900.0"),
                        new BigDecimal("46750.0"),
                        new BigDecimal("46890.2"),
                        new BigDecimal("12.345"),
                        new BigDecimal("578000.5"),
                        42L,
                        null,
                        null,
                        null,
                        null,
                        CandleStatus.CLOSED,
                        t1);
        byte[] encoded =
                MarketDataBinaryCodec.encodeCandlesResponse(
                        new CandleQueryResponse("604", "1m", 120, List.of(candle)));
        assertThat(MarketDataBinaryCodec.isSmdb(encoded)).isTrue();
        var decoded = MarketDataBinaryCodec.decodeCandlesResponse(encoded);
        assertThat(decoded.instrumentId()).isEqualTo("604");
        assertThat(decoded.period()).isEqualTo("1m");
        assertThat(decoded.candles()).hasSize(1);
        assertThat(decoded.candles().getFirst().closePrice()).isEqualByComparingTo("46890.2");
        assertThat(decoded.candles().getFirst().status()).isEqualTo(CandleStatus.CLOSED);

        byte[] tradesBin =
                MarketDataBinaryCodec.encodeRecentTrades(
                        List.of(
                                new RecentTrade(
                                        "t1",
                                        100L,
                                        "604",
                                        "BUY",
                                        new BigDecimal("46890.2"),
                                        new BigDecimal("0.01"),
                                        1L,
                                        t0)));
        assertThat(MarketDataBinaryCodec.isSmdb(tradesBin)).isTrue();
        assertThat(tradesBin[4]).isEqualTo(MarketDataBinaryCodec.MSG_RECENT_TRADES);

        ByteBuf depthBuf =
                MarketDataBinaryCodec.encodeWsDepth(
                        new SubscriptionTopic(
                                WsChannel.DEPTH, "604", null, null, ProductLine.LINEAR_PERPETUAL),
                        "v1",
                        "book",
                        new DepthUpdate(
                                "SNAPSHOT",
                                "100",
                                null,
                                50,
                                List.of(new DepthUpdate.Level(468900L, 10L, 1L)),
                                List.of(new DepthUpdate.Level(468910L, 20L, 2L))),
                        t0);
        try {
            assertThat(depthBuf.readableBytes()).isGreaterThan(50);
            assertThat(depthBuf.getByte(0)).isEqualTo((byte) 'S');
            assertThat(depthBuf.getByte(4)).isEqualTo(MarketDataBinaryCodec.MSG_WS_EVENT);
            assertThat(depthBuf.getByte(5)).isEqualTo(MarketDataBinaryCodec.WS_CH_DEPTH);
        } finally {
            depthBuf.release();
        }
    }
}
