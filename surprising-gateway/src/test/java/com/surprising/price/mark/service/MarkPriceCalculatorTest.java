package com.surprising.price.mark.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarkPriceCalculatorTest {

    @Test
    void calculatesMedianMarkPriceWithClamp() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getCalculation().setClampRatio(new BigDecimal("0.03"));
        MarkPriceCalculator calculator = new MarkPriceCalculator(properties);
        Instant now = Instant.parse("2026-06-30T10:00:00Z");

        MarkPriceEvent event =
                calculator.calculate(
                        "1",
                        1,
                        new IndexPriceEvent(
                                "1",
                                new BigDecimal("100.00"),
                                1,
                                PriceStatus.HEALTHY,
                                5,
                                5,
                                BigDecimal.valueOf(5),
                                now,
                                List.of()),
                        new PerpBookTickerEvent(
                                "1", new BigDecimal("100.00"), new BigDecimal("102.00"), 1, now),
                        new PerpTradeEvent(
                                "1", "t1", 1, now, new BigDecimal("101.00"), BigDecimal.ONE, "BUY"),
                        new PerpFundingRateEvent(
                                "1", BigDecimal.ZERO, now.plusSeconds(3600), 8, 1, now),
                        BigDecimal.ONE,
                        new MarkPriceEncoding(7L, 100_000_000L, 1_000_000L, 100_000_000L, 1L),
                        now);

        assertThat(event.price1()).isEqualByComparingTo("100.000000000000000000");
        assertThat(event.price2()).isEqualByComparingTo("101.000000000000000000");
        assertThat(event.markPrice()).isEqualByComparingTo("101.000000000000000000");
        assertThat(event.markPriceUnits()).isEqualTo(10_100_000_000L);
        assertThat(event.markPriceTicks()).isEqualTo(10_100L);
        assertThat(event.instrumentChangeId()).isEqualTo(7L);
        assertThat(event.eventTime()).isEqualTo(now);
        assertThat(event.publishedAt()).isEqualTo(now);
        assertThat(event.status()).isEqualTo(PriceStatus.HEALTHY);
    }

    @Test
    void nonFundingProductDoesNotRequireFundingRateForHealthyMarkPrice() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.setProductLine(com.surprising.product.api.ProductLine.LINEAR_DELIVERY);
        MarkPriceCalculator calculator = new MarkPriceCalculator(properties);
        Instant now = Instant.parse("2026-06-30T10:00:00Z");

        MarkPriceEvent event =
                calculator.calculate(
                        "44",
                        1,
                        new IndexPriceEvent(
                                "44",
                                new BigDecimal("100.00"),
                                1,
                                PriceStatus.HEALTHY,
                                5,
                                5,
                                BigDecimal.valueOf(5),
                                now,
                                List.of()),
                        new PerpBookTickerEvent(
                                "44", new BigDecimal("100.00"), new BigDecimal("100.00"), 1, now),
                        new PerpTradeEvent(
                                "44",
                                "t1",
                                1,
                                now,
                                new BigDecimal("100.00"),
                                BigDecimal.ONE,
                                "BUY"),
                        null,
                        BigDecimal.ZERO,
                        new MarkPriceEncoding(3L, 100_000_000L, 1_000_000L, 100_000_000L, 1L),
                        now);

        assertThat(event.status()).isEqualTo(PriceStatus.HEALTHY);
        assertThat(event.fundingRate()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void fallbackFundingTimeUsesTheNextSettlementBoundaryInsteadOfSlidingWithEachMark() {
        MarkPriceProperties properties = new MarkPriceProperties();
        MarkPriceCalculator calculator = new MarkPriceCalculator(properties);
        Instant now = Instant.parse("2026-06-30T10:00:00Z");

        MarkPriceEvent event =
                calculator.calculate(
                        "1",
                        1,
                        new IndexPriceEvent(
                                "1",
                                new BigDecimal("100.00"),
                                1,
                                PriceStatus.HEALTHY,
                                5,
                                5,
                                BigDecimal.valueOf(5),
                                now,
                                List.of()),
                        new PerpBookTickerEvent(
                                "1", new BigDecimal("100.00"), new BigDecimal("100.00"), 1, now),
                        new PerpTradeEvent(
                                "1", "t1", 1, now, new BigDecimal("100.00"), BigDecimal.ONE, "BUY"),
                        null,
                        BigDecimal.ZERO,
                        new MarkPriceEncoding(1L, 100_000_000L, 1_000_000L, 100_000_000L, 1L),
                        now);

        assertThat(event.nextFundingTime()).isEqualTo(Instant.parse("2026-06-30T16:00:00Z"));
        assertThat(event.timeUntilFundingSeconds()).isEqualTo(21_600L);
    }

    @Test
    void deliveryMarkPricePreservesContangoBasisInsteadOfPullingTowardSpotIndex() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.setProductLine(com.surprising.product.api.ProductLine.LINEAR_DELIVERY);
        properties.getCalculation().setClampRatio(new BigDecimal("0.03"));
        MarkPriceCalculator calculator = new MarkPriceCalculator(properties);
        Instant now = Instant.parse("2026-06-30T10:00:00Z");

        MarkPriceEvent event =
                calculator.calculate(
                        "44",
                        1,
                        new IndexPriceEvent(
                                "44",
                                new BigDecimal("100.00"),
                                1,
                                PriceStatus.HEALTHY,
                                5,
                                5,
                                BigDecimal.valueOf(5),
                                now,
                                List.of()),
                        new PerpBookTickerEvent(
                                "44", new BigDecimal("104.80"), new BigDecimal("105.20"), 1, now),
                        new PerpTradeEvent(
                                "44",
                                "t1",
                                1,
                                now,
                                new BigDecimal("105.10"),
                                BigDecimal.ONE,
                                "BUY"),
                        null,
                        new BigDecimal("5.00"),
                        new MarkPriceEncoding(3L, 100_000_000L, 1_000_000L, 100_000_000L, 1L),
                        now);

        assertThat(event.price1()).isEqualByComparingTo("105.000000000000000000");
        assertThat(event.price2()).isEqualByComparingTo("105.000000000000000000");
        assertThat(event.markPrice()).isEqualByComparingTo("105.000000000000000000");
        assertThat(event.status()).isEqualTo(PriceStatus.HEALTHY);
        assertThat(event.nextFundingTime()).isNull();
    }
}
