package com.surprising.price.mark.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.price.mark.service.SettlementTwapCalculator.IndexSample;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SettlementTwapCalculatorTest {

    @Test
    void computesArithmeticMeanWithinPreExpiryWindowAndAlignsToTick() {
        Instant expiry = Instant.parse("2026-12-28T08:00:00Z");
        List<IndexSample> samples =
                List.of(
                        // 窗口外样本必须被忽略
                        new IndexSample(expiry.minusSeconds(1801), new BigDecimal("50000.00")),
                        new IndexSample(expiry.minusSeconds(1800), new BigDecimal("100000.00")),
                        new IndexSample(expiry.minusSeconds(900), new BigDecimal("100200.00")),
                        new IndexSample(expiry, new BigDecimal("100400.00")),
                        // 到期后样本必须被忽略
                        new IndexSample(expiry.plusSeconds(1), new BigDecimal("200000.00")));

        var result =
                SettlementTwapCalculator.calculate(
                        expiry,
                        Duration.ofMinutes(30),
                        3,
                        samples,
                        100L,
                        10L,
                        2);

        assertThat(result.sampleCount()).isEqualTo(3);
        assertThat(result.twapPrice()).isEqualByComparingTo("100200.00");
        assertThat(result.priceUnits()).isEqualTo(10_020_000L);
        assertThat(result.priceTicks()).isEqualTo(1_002_000L);
    }

    @Test
    void rejectsWhenValidSamplesInWindowAreBelowMinimum() {
        Instant expiry = Instant.parse("2026-12-28T08:00:00Z");
        List<IndexSample> samples =
                List.of(new IndexSample(expiry.minusSeconds(60), new BigDecimal("100000.00")));

        assertThatThrownBy(
                        () ->
                                SettlementTwapCalculator.calculate(
                                        expiry, Duration.ofMinutes(30), 2, samples, 100L, 10L, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("insufficient TWAP settlement samples");
    }
}
