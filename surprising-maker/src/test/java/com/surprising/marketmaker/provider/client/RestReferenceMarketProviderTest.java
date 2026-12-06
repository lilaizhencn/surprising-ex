package com.surprising.marketmaker.provider.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.marketmaker.provider.config.MarketMakerProperties;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RestReferenceMarketProviderTest {
    @Test
    void convertsOkxBtcSwapContractsToBtcQuantity() {
        var source = source("OKX_BOOKS");
        source.setQuantityScalePpm(10_000L); // OKX BTC-USDT-SWAP ctVal is 0.01 BTC.
        var snapshot =
                provider()
                        .parsePayload(
                                source,
                                "BTC-USDT",
                                instrument(),
                                """
                                {"code":"0","data":[{"bids":[["60000.1","91.03","0","1"]],
                                 "asks":[["60000.3","1","0","1"]]}]}
                                """,
                                Instant.parse("2026-07-04T00:00:00Z"));
        assertThat(snapshot.bids())
                .singleElement()
                .satisfies(level -> assertThat(level.quantitySteps()).isEqualTo(910L));
        assertThat(snapshot.asks())
                .singleElement()
                .satisfies(level -> assertThat(level.quantitySteps()).isEqualTo(10L));
    }

    @Test
    void parsesBinanceDepthIntoTicksAndSteps() {
        RestReferenceMarketProvider provider = provider();

        var snapshot =
                provider.parsePayload(
                        source("BINANCE_DEPTH"),
                        "BTC-USDT",
                        instrument(),
                        """
                        {"lastUpdateId":1,"bids":[["60000.1","0.015"],["59999.9","0.020"]],
                         "asks":[["60000.3","0.017"],["60000.5","0.025"]]}
                        """,
                        Instant.parse("2026-07-04T00:00:00Z"));

        assertThat(snapshot.source()).isEqualTo("BINANCE");
        assertThat(snapshot.bids())
                .extracting(level -> level.priceTicks())
                .containsExactly(600_001L, 599_999L);
        assertThat(snapshot.bids())
                .extracting(level -> level.quantitySteps())
                .containsExactly(15L, 20L);
        assertThat(snapshot.asks())
                .extracting(level -> level.priceTicks())
                .containsExactly(600_003L, 600_005L);
        assertThat(snapshot.asks())
                .extracting(level -> level.quantitySteps())
                .containsExactly(17L, 25L);
    }

    @Test
    void parsesOkxBooksIntoTicksAndSteps() {
        RestReferenceMarketProvider provider = provider();

        var snapshot =
                provider.parsePayload(
                        source("OKX_BOOKS"),
                        "BTC-USDT",
                        instrument(),
                        """
                        {"code":"0","data":[{"bids":[["60000.1","0.015","0","1"]],
                         "asks":[["60000.3","0.017","0","1"]]}]}
                        """,
                        Instant.parse("2026-07-04T00:00:00Z"));

        assertThat(snapshot.bids())
                .singleElement()
                .satisfies(level -> {
                    assertThat(level.priceTicks()).isEqualTo(600_001L);
                    assertThat(level.quantitySteps()).isEqualTo(15L);
                });
        assertThat(snapshot.asks())
                .singleElement()
                .satisfies(level -> {
                    assertThat(level.priceTicks()).isEqualTo(600_003L);
                    assertThat(level.quantitySteps()).isEqualTo(17L);
                });
    }

    @Test
    void parsesBybitOrderBookIntoTicksAndSteps() {
        RestReferenceMarketProvider provider = provider();

        var snapshot =
                provider.parsePayload(
                        source("BYBIT_ORDERBOOK"),
                        "BTC-USDT",
                        instrument(),
                        """
                        {"retCode":0,"result":{"s":"BTCUSDT","b":[["60000.1","0.015"]],
                         "a":[["60000.3","0.017"]]}}
                        """,
                        Instant.parse("2026-07-04T00:00:00Z"));

        assertThat(snapshot.bids())
                .singleElement()
                .satisfies(level -> assertThat(level.priceTicks()).isEqualTo(600_001L));
        assertThat(snapshot.asks())
                .singleElement()
                .satisfies(level -> assertThat(level.quantitySteps()).isEqualTo(17L));
    }

    @Test
    void acceptedChangedStreamBookWakesQuotesButIdenticalHeartbeatDoesNot() {
        var properties = new MarketMakerProperties();
        var wakeups =
                org.mockito.Mockito.mock(
                        com.surprising.marketmaker.provider.consumer.MakerQuoteWakeups.class);
        var provider = new RestReferenceMarketProvider(properties, new ObjectMapper(), wakeups);
        var source = source("BINANCE_DEPTH");
        source.setProductLine(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL);
        source.setWebSocketParser("BINANCE_DEPTH_STREAM");
        String payload = "{\"b\":[[\"60000.1\",\"0.015\"]],\"a\":[[\"60000.3\",\"0.017\"]]}";
        provider.parseWebSocketPayload(source, "BTC-USDT", instrument(), payload, Instant.now());
        provider.parseWebSocketPayload(source, "BTC-USDT", instrument(), payload, Instant.now());
        org.mockito.Mockito.verify(wakeups, org.mockito.Mockito.times(1))
                .changed(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL, "BTC-USDT");
        provider.parseWebSocketPayload(
                source,
                "BTC-USDT",
                instrument(),
                payload.replace("60000.1", "60000.2"),
                Instant.now());
        org.mockito.Mockito.verify(wakeups, org.mockito.Mockito.times(2))
                .changed(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL, "BTC-USDT");
    }

    @Test
    void parsesBinanceWebSocketDepthStreamIntoLiveBook() {
        RestReferenceMarketProvider provider = provider();
        MarketMakerProperties.ReferenceMarket.Source source = source("BINANCE_DEPTH");
        source.setWebSocketParser("BINANCE_DEPTH_STREAM");

        var snapshot =
                provider.parseWebSocketPayload(
                        source,
                        "BTC-USDT",
                        instrument(),
                        """
                        {"e":"depthUpdate","E":1,"b":[["60000.1","0.015"],["59999.9","0.020"]],
                         "a":[["60000.3","0.017"],["60000.5","0.025"]]}
                        """,
                        Instant.parse("2026-07-04T00:00:00Z"));

        assertThat(snapshot.bids())
                .extracting(level -> level.priceTicks())
                .containsExactly(600_001L, 599_999L);
        assertThat(snapshot.asks())
                .extracting(level -> level.quantitySteps())
                .containsExactly(17L, 25L);
    }

    @Test
    void appliesOkxWebSocketDeltaToLocalBook() {
        RestReferenceMarketProvider provider = provider();
        MarketMakerProperties.ReferenceMarket.Source source = source("OKX_BOOKS");
        source.setWebSocketParser("OKX_BOOKS_WS");

        provider.parseWebSocketPayload(
                source,
                "BTC-USDT",
                instrument(),
                """
                {"arg":{"channel":"books","instId":"BTC-USDT-SWAP"},"action":"snapshot",
                 "data":[{"bids":[["60000.1","0.015","0","1"],["59999.9","0.020","0","1"]],
                 "asks":[["60000.3","0.017","0","1"]]}]}
                """,
                Instant.parse("2026-07-04T00:00:00Z"));

        var snapshot =
                provider.parseWebSocketPayload(
                        source,
                        "BTC-USDT",
                        instrument(),
                        """
                        {"arg":{"channel":"books","instId":"BTC-USDT-SWAP"},"action":"update",
                         "data":[{"bids":[["60000.1","0","0","0"],["60000.0","0.025","0","1"]],
                         "asks":[["60000.3","0.018","0","1"]]}]}
                        """,
                        Instant.parse("2026-07-04T00:00:01Z"));

        assertThat(snapshot.bids())
                .extracting(level -> level.priceTicks())
                .containsExactly(600_000L, 599_999L);
        assertThat(snapshot.bids())
                .extracting(level -> level.quantitySteps())
                .containsExactly(25L, 20L);
        assertThat(snapshot.asks())
                .singleElement()
                .satisfies(level -> assertThat(level.quantitySteps()).isEqualTo(18L));
    }

    @Test
    void okxTradesBecomeDrainedPrintsWithoutChangingTheBook() {
        RestReferenceMarketProvider provider = provider();
        MarketMakerProperties.ReferenceMarket.Source source = source("OKX_BOOKS");
        source.setWebSocketParser("OKX_BOOKS_WS");
        source.setProductLine(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL);
        source.setExternalSymbol("BTC-USDT-SWAP");
        provider.parseWebSocketPayload(
                source,
                "604",
                instrument(),
                """
                {"arg":{"channel":"books","instId":"BTC-USDT-SWAP"},"action":"snapshot",
                 "data":[{"bids":[["60000.1","0.015","0","1"]],"asks":[["60000.3","0.017","0","1"]]}]}
                """,
                Instant.now());
        var book =
                provider.parseWebSocketPayload(
                        source,
                        "604",
                        instrument(),
                        """
                        {"arg":{"channel":"trades","instId":"BTC-USDT-SWAP"},
                         "data":[{"instId":"BTC-USDT-SWAP","tradeId":"9","px":"60000.3","sz":"0.020","side":"buy","ts":"1"},
                                  {"instId":"BTC-USDT-SWAP","tradeId":"9","px":"60000.3","sz":"0.020","side":"buy","ts":"1"},
                                  {"instId":"BTC-USDT-SWAP","tradeId":"10","px":"60000.1","sz":"0.015","side":"sell","ts":"2"}]}
                        """,
                        Instant.now());
        assertThat(book).isNull();
        var prints =
                provider.drainTrades(
                        "604", com.surprising.product.api.ProductLine.LINEAR_PERPETUAL, 10);
        assertThat(prints)
                .extracting(
                        com.surprising.marketmaker.provider.model.MakerModels.ExternalTrade
                                ::tradeId)
                .containsExactly("9", "10");
        assertThat(prints.getFirst().takerSide())
                .isEqualTo(com.surprising.trading.api.model.TradingApiModels.OrderSide.BUY);
        assertThat(prints.getFirst().quantitySteps()).isEqualTo(20L);
        assertThat(
                        provider.drainTrades(
                                "604", com.surprising.product.api.ProductLine.LINEAR_PERPETUAL, 10))
                .isEmpty();
    }

    @Test
    void parsesBybitWebSocketOrderBookSnapshot() {
        RestReferenceMarketProvider provider = provider();
        MarketMakerProperties.ReferenceMarket.Source source = source("BYBIT_ORDERBOOK");
        source.setWebSocketParser("BYBIT_ORDERBOOK_WS");

        var snapshot =
                provider.parseWebSocketPayload(
                        source,
                        "BTC-USDT",
                        instrument(),
                        """
                        {"topic":"orderbook.50.BTCUSDT","type":"snapshot",
                         "data":{"s":"BTCUSDT","b":[["60000.1","0.015"]],"a":[["60000.3","0.017"]]}}
                        """,
                        Instant.parse("2026-07-04T00:00:00Z"));

        assertThat(snapshot.bids())
                .singleElement()
                .satisfies(level -> assertThat(level.quantitySteps()).isEqualTo(15L));
        assertThat(snapshot.asks())
                .singleElement()
                .satisfies(level -> assertThat(level.priceTicks()).isEqualTo(600_003L));
    }

    private RestReferenceMarketProvider provider() {
        MarketMakerProperties properties = new MarketMakerProperties();
        properties.getReferenceMarket().setEnabled(true);
        properties.getReferenceMarket().setDepthLevels(5);
        properties.getReferenceMarket().setMinQuantitySteps(1L);
        properties.getReferenceMarket().setMaxQuantitySteps(10_000L);
        return new RestReferenceMarketProvider(properties, new ObjectMapper());
    }

    private MarketMakerProperties.ReferenceMarket.Source source(String parser) {
        MarketMakerProperties.ReferenceMarket.Source source =
                new MarketMakerProperties.ReferenceMarket.Source();
        source.setName("BINANCE");
        source.setInstrumentId("BTC-USDT");
        source.setExternalSymbol("BTCUSDT");
        source.setUrl("https://example.invalid/depth?instrumentId={externalSymbol}");
        source.setParser(parser);
        return source;
    }

    private InstrumentResponse instrument() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return new InstrumentResponse(
                1,
                3,
                1,
                1,
                3,
                "BTC-USDT",
                1L,
                InstrumentType.PERPETUAL,
                ContractType.LINEAR_PERPETUAL,
                "BTC",
                "USDT",
                "USDT",
                1_000L,
                "BTC",
                10_000_000L,
                100_000L,
                1L,
                1_000_000L,
                1L,
                1_000_000_000_000L,
                1L,
                1,
                3,
                List.of("LIMIT"),
                List.of("GTX"),
                true,
                true,
                true,
                100_000_000L,
                10_000L,
                5_000L,
                -100L,
                500L,
                1_000_000_000L,
                300_000L,
                250_000_000L,
                8,
                100L,
                3_000L,
                -3_000L,
                10_000_000L,
                3,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                InstrumentStatus.TRADING,
                now,
                now,
                now,
                List.of(),
                List.of());
    }
}
