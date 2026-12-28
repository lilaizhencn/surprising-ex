package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.surprising.aeron.config.CoreConfigLoader;
import com.surprising.aeron.config.CoreRuntimeConfiguration;
import com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.snapshot.state.SnapshotLoader;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.aeron.support.math.OptionStressMarginAndIvPricing;
import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SelfTradePreventionAndOptionStressTest {

    @Test
    void whitelistedMarketMakersAlwaysBypassStpRegardlessOfGlobalMode() {
        CoreRuntimeConfiguration cfg =
                CoreConfigLoader.fromProperties(
                                Map.of(
                                        "surprising.aeron.self-trade-allowed-users", "7,101,102,103",
                                        "surprising.aeron.self-trade-prevention-mode",
                                                "CANCEL_AGGRESSOR"))
                        .runtimeConfiguration();
        assertThat(cfg.selfTradeAllowedUsers()).containsExactlyInAnyOrder(7L, 101L, 102L, 103L);
        assertThat(cfg.selfTradePreventionMode())
                .isEqualTo(SelfTradePreventionMode.CANCEL_AGGRESSOR);

        TradingCoreState state = TradingCoreState.empty(ProductLine.LINEAR_PERPETUAL);
        IdIndex identities = new IdIndex();
        try (AccountBook book =
                SnapshotLoader.loadSnapshot(
                        state,
                        identities,
                        com.surprising.aeron.config.CoreConfiguration.standaloneCapacities(),
                        cfg)) {
            // 白名单做市账户无条件豁免自成交防范
            for (long makerId : Set.of(7L, 101L, 102L, 103L)) {
                assertThat(book.selfTradeAllowed(makerId)).isTrue();
                assertThat(book.selfTradePreventionMode(makerId))
                        .isEqualTo(SelfTradePreventionMode.OFF);
            }
            // 普通用户遵循全局 CANCEL_AGGRESSOR 策略
            assertThat(book.selfTradeAllowed(9999L)).isFalse();
            assertThat(book.selfTradePreventionMode(9999L))
                    .isEqualTo(SelfTradePreventionMode.CANCEL_AGGRESSOR);
        }
    }

    @Test
    void optionBookIvPricingRoundTripsAndStressMarginCapsShortPutAtStrike() {
        double forward = 100_000.0;
        double strike = 100_000.0;
        double timeYears = 30.0 / 365.0;
        double trueBidIv = 0.55;
        double trueAskIv = 0.65;
        double bestBid =
                OptionStressMarginAndIvPricing.blackScholesPrice(
                        OptionType.CALL, forward, strike, timeYears, trueBidIv);
        double bestAsk =
                OptionStressMarginAndIvPricing.blackScholesPrice(
                        OptionType.CALL, forward, strike, timeYears, trueAskIv);

        var pricing =
                OptionStressMarginAndIvPricing.priceFromOrderBook(
                        OptionType.CALL, forward, strike, timeYears, bestBid, bestAsk);
        assertThat(pricing.bidIv()).isCloseTo(trueBidIv, within(1e-4));
        assertThat(pricing.askIv()).isCloseTo(trueAskIv, within(1e-4));
        assertThat(pricing.markIv()).isCloseTo(0.60, within(1e-4));
        assertThat(pricing.delta()).isBetween(0.45, 0.60);
        assertThat(pricing.gamma()).isPositive();
        assertThat(pricing.vega()).isPositive();

        // 深度虚值 Short Put（strike=5000, forward=100000）20 情景压力保证金必须严格不超过行权价 5000
        double otmPutPrice =
                OptionStressMarginAndIvPricing.blackScholesPrice(
                        OptionType.PUT, 100_000.0, 5_000.0, timeYears, 0.80);
        var stress =
                OptionStressMarginAndIvPricing.computeShortStressMargin(
                        OptionType.PUT, 100_000.0, 5_000.0, timeYears, 0.80, otmPutPrice, 1.25, 1.0);
        assertThat(stress.initialMarginPerUnit()).isLessThanOrEqualTo(5_000.0);
        assertThat(stress.maintenanceMarginPerUnit()).isLessThanOrEqualTo(5_000.0);
    }
}
