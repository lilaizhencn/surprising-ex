package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentType;
import com.surprising.trading.order.model.OrderDomainModels.InstrumentRule;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PriceBandAndCloseOnlyTest {

    @Test
    void priceBandSweepsOpeningOrdersOutsideBandAndPreservesReduceOnly() {
        long mark = 100_000L;
        long bandBps = 500L; // 5% -> [95_000, 105_000]
        var aggressiveBuy = order(1L, CoreOrderSide.BUY, 106_000L, false);
        var aggressiveSell = order(2L, CoreOrderSide.SELL, 94_000L, false);
        var reduceOnlyBuy = order(3L, CoreOrderSide.BUY, 120_000L, true);
        var normalBuy = order(4L, CoreOrderSide.BUY, 102_000L, false);

        assertThat(PriceBandOrderSweeper.shouldSweep(aggressiveBuy, mark, bandBps)).isTrue();
        assertThat(PriceBandOrderSweeper.shouldSweep(aggressiveSell, mark, bandBps)).isTrue();
        assertThat(PriceBandOrderSweeper.shouldSweep(reduceOnlyBuy, mark, bandBps)).isFalse();
        assertThat(PriceBandOrderSweeper.shouldSweep(normalBuy, mark, bandBps)).isFalse();
    }

    @Test
    void preExpiryCloseOnlyWindowActivatesTenMinutesBeforeExpiry() {
        Instant expiry = Instant.parse("2026-12-31T08:00:00Z");
        InstrumentRule deliveryRule =
                new InstrumentRule(
                        "10",
                        1L,
                        "TRADING",
                        InstrumentType.DELIVERY,
                        ContractType.LINEAR_DELIVERY,
                        "BTC",
                        "USDT",
                        "USDT",
                        Set.of("LIMIT"),
                        Set.of("GTC"),
                        true,
                        true,
                        true,
                        1L,
                        1L,
                        1000L,
                        1L,
                        1_000_000L,
                        1L,
                        20_000_000L,
                        50_000L,
                        expiry);
        assertThat(
                        OrderValidator.isInPreExpiryCloseOnlyWindow(
                                deliveryRule, expiry.minusSeconds(601)))
                .isFalse();
        assertThat(
                        OrderValidator.isInPreExpiryCloseOnlyWindow(
                                deliveryRule, expiry.minusSeconds(600)))
                .isTrue();
        assertThat(
                        OrderValidator.isInPreExpiryCloseOnlyWindow(
                                deliveryRule, expiry.minusSeconds(30)))
                .isTrue();
    }

    private static CoreOrderStateView order(
            long orderId, CoreOrderSide side, long priceTicks, boolean reduceOnly) {
        return new CoreOrderStateView(
                orderId,
                com.surprising.product.api.ProductLine.LINEAR_PERPETUAL,
                1001L,
                "1",
                side,
                priceTicks,
                10L,
                0L,
                10L,
                reduceOnly,
                "OPEN",
                1L);
    }
}
