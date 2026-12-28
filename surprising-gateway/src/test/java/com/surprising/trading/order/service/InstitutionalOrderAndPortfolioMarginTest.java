package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.math.OptionPortfolioMarginCalculator;
import com.surprising.instrument.api.math.OptionPortfolioMarginCalculator.PortfolioLeg;
import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.matching.service.MatchingMarketDataService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class InstitutionalOrderAndPortfolioMarginTest {

    @Test
    void normalizesMarketToLimitPeggedGtdAndDayOrders() {
        MatchingMarketDataService book = mock(MatchingMarketDataService.class);
        when(book.orderBookSnapshot("604", 1))
                .thenReturn(
                        new OrderBookSnapshotResponse(
                                "604",
                                1L,
                                1,
                                List.of(new OrderBookLevel(99_900L, 10L, 1)),
                                List.of(new OrderBookLevel(100_100L, 10L, 1)),
                                Instant.now()));

        // MARKET_TO_LIMIT BUY resolves to best ask 100_100 and LIMIT GTC
        PlaceOrderRequest mtl =
                new PlaceOrderRequest(
                        1001L,
                        "mtl-1",
                        "604",
                        OrderSide.BUY,
                        OrderType.MARKET_TO_LIMIT,
                        TimeInForce.GTC,
                        0L,
                        5L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false);
        PlaceOrderRequest normMtl =
                OrderRequestNormalizer.normalize(mtl, ProductLine.LINEAR_PERPETUAL, book);
        assertThat(normMtl.orderType()).isEqualTo(OrderType.LIMIT);
        assertThat(normMtl.priceTicks()).isEqualTo(100_100L);

        // PEGGED MIDPOINT resolves to (99_900 + 100_100)/2 = 100_000
        PlaceOrderRequest pegged =
                new PlaceOrderRequest(
                        1001L,
                        "peg-1",
                        "604",
                        OrderSide.BUY,
                        OrderType.PEGGED,
                        TimeInForce.DAY,
                        0L,
                        5L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        true,
                        null,
                        0L,
                        0L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.NONE,
                        null,
                        PegPriceType.MIDPOINT);
        PlaceOrderRequest normPeg =
                OrderRequestNormalizer.normalize(pegged, ProductLine.LINEAR_PERPETUAL, book);
        assertThat(normPeg.orderType()).isEqualTo(OrderType.LIMIT);
        assertThat(normPeg.timeInForce()).isEqualTo(TimeInForce.GTC);
        assertThat(normPeg.priceTicks()).isEqualTo(100_000L);
        assertThat(normPeg.expireTimeEpochMs()).isGreaterThan(System.currentTimeMillis());

        // GTD preserves future expiration and registers on scheduler
        long expireAt = System.currentTimeMillis() + 60_000L;
        PlaceOrderRequest gtd =
                new PlaceOrderRequest(
                        1001L,
                        "gtd-1",
                        "604",
                        OrderSide.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTD,
                        100_500L,
                        2L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false,
                        null,
                        0L,
                        0L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.NONE,
                        expireAt,
                        null);
        PlaceOrderRequest normGtd =
                OrderRequestNormalizer.normalize(gtd, ProductLine.LINEAR_PERPETUAL, book);
        assertThat(normGtd.timeInForce()).isEqualTo(TimeInForce.GTC);
        assertThat(normGtd.expireTimeEpochMs()).isEqualTo(expireAt);
    }

    @Test
    void portfolioMarginOffsetsCallSpreadRiskAndSavesMargin() {
        // Long 100k Call + Short 110k Call (Bull Call Spread) — max loss is bounded, massive savings vs standalone!
        var longCall =
                new PortfolioLeg(
                        "OPT-100K-C",
                        true,
                        OptionType.CALL,
                        1.0,
                        100_000.0,
                        100_000.0,
                        30.0 / 365.0,
                        0.60,
                        6_800.0,
                        6_800L,
                        0L);
        var shortCall =
                new PortfolioLeg(
                        "OPT-110K-C",
                        true,
                        OptionType.CALL,
                        -1.0,
                        100_000.0,
                        110_000.0,
                        30.0 / 365.0,
                        0.60,
                        3_100.0,
                        18_000L,
                        12_000L);
        var summary =
                OptionPortfolioMarginCalculator.evaluate(List.of(longCall, shortCall), 1.25, 1.0);
        assertThat(summary.positionCount()).isEqualTo(2);
        assertThat(summary.standaloneInitialMarginUnits()).isEqualTo(24_800L);
        assertThat(summary.portfolioInitialMarginUnits()).isLessThan(summary.standaloneInitialMarginUnits());
        assertThat(summary.marginSavingsUnits()).isPositive();
    }
}
