package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.support.math.*;
import com.surprising.instrument.api.math.OptionPortfolioMarginCalculator;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import java.util.List;
import org.junit.jupiter.api.Test;

class InverseOptionMathAndPortfolioTest {
    private static final long BTC_SCALE = 100_000_000L; // 1 BTC = 1e8 sats
    private static final long PRICE_TICK = 50_000L; // 0.0005 BTC per tick
    private static final long NOTIONAL_MUL = 500L; // 0.01 BTC contract -> 1 tick = 500 sats

    private static CoreInstrument inverseOption(OptionType type, long strikeUsdTicks) {
        var bracket =
                new CoreRiskLimitBracket(
                        10_000_000_000L, 0L, 150_000L, 75_000L, 1_000_000L);
        var limits =
                new CoreInstrumentRiskLimits(
                        100_000L, 0L, 10_000_000_000L, 1_000_000L, 10_000_000_000L, List.of(bracket));
        return new CoreInstrument(
                "3001",
                ContractType.VANILLA_OPTION,
                "BTC",
                "USD",
                "BTC",
                NOTIONAL_MUL,
                PRICE_TICK,
                BTC_SCALE,
                limits,
                200L,
                300L,
                1_900_000_000_000L,
                type,
                strikeUsdTicks,
                CoreInstrumentMaintenance.TRADING);
    }

    @Test
    void inverseOptionCoinNotionalFeeCapAndExpiryCashAreExact() {
        CoreInstrument call = inverseOption(OptionType.CALL, 50_000L);
        assertThat(call.isInverseOption()).isTrue();

        // 1 step = 0.01 BTC = 1_000_000 sats
        long coinNotional = OptionContractMath.inverseCoinNotionalUnits(call, 1L);
        assertThat(coinNotional).isEqualTo(1_000_000L);

        // Deep OTM premium = 2 ticks = 1_000 sats; 300ppm of 1_000_000 = 300 sats > 12.5% of 1_000 = 125 sats -> capped at 125
        long cappedFee =
                OptionContractMath.cappedOptionFeeUnits(
                        call, 48_000L, 2L, 1L, 300L, OptionContractMath.DEFAULT_OPTION_FEE_PREMIUM_CAP_PPM);
        assertThat(cappedFee).isEqualTo(125L);

        // Expiry ITM Call: S=55_000, K=50_000 -> intrinsicRatio = 5000/55000 = 0.090909... -> 90_909 sats
        long callCash = OptionContractMath.optionSettlementCashUnits(call, 55_000L);
        assertThat(callCash).isEqualTo(90_909L);
        // Expiry OTM Call: S=49_000 < K=50_000 -> 0
        assertThat(OptionContractMath.optionSettlementCashUnits(call, 49_000L)).isEqualTo(0L);

        // Expiry ITM Put: K=50_000, S=25_000 -> (50000-25000)/25000 = 1.0 -> 1_000_000 sats (0.01 BTC)
        CoreInstrument put = inverseOption(OptionType.PUT, 50_000L);
        assertThat(OptionContractMath.optionSettlementCashUnits(put, 25_000L)).isEqualTo(1_000_000L);
    }

    @Test
    void inverseShortCallMarginIsCappedAtOneCoinWhileShortPutIsUncapped() {
        CoreInstrument call = inverseOption(OptionType.CALL, 50_000L);
        CoreInstrument put = inverseOption(OptionType.PUT, 50_000L);
        long coinNotional = OptionContractMath.inverseCoinNotionalUnits(call, 1L); // 1_000_000 sats

        // Deep ITM short Call with mark = 0.95 BTC (1900 ticks = 950_000 sats): margin capped at 1.0 BTC (1_000_000 sats)
        long shortCallIm =
                OptionContractMath.openingMarginUnits(
                        call, CoreOrderSide.SELL, 1_900L, 1L, 150_000L, 1_000_000L, 1_000_000L, 1_000_000L);
        assertThat(shortCallIm).isEqualTo(coinNotional);

        // Deep ITM short Put with mark = 1.20 BTC (2400 ticks = 1_200_000 sats): NOT capped at 1.0 BTC
        long shortPutIm =
                OptionContractMath.openingMarginUnits(
                        put, CoreOrderSide.SELL, 2_400L, 1L, 150_000L, 20_000L, 20_000L, 1_000_000L);
        assertThat(shortPutIm).isGreaterThan(coinNotional);
    }

    @Test
    void inverseStressMarginBookPricingAndPortfolioMarginWorkEndToEnd() {
        double forward = 50_000.0;
        double strike = 50_000.0;
        double timeYears = 30.0 / 365.0;
        double vol = 0.60;

        double coinPrice =
                OptionStressMarginAndIvPricing.blackScholesInversePrice(
                        OptionType.CALL, forward, strike, timeYears, vol);
        assertThat(coinPrice).isGreaterThan(0.05).isLessThan(0.10);

        var pricing =
                OptionStressMarginAndIvPricing.priceInverseFromOrderBook(
                        OptionType.CALL, forward, strike, timeYears, coinPrice * 0.98, coinPrice * 1.02);
        assertThat(pricing.markIv()).isCloseTo(vol, org.assertj.core.data.Offset.offset(0.02));
        // Coin-M Call Delta = linearDelta (~0.53) - coinPremium (~0.068) < 0.50
        assertThat(pricing.delta()).isLessThan(0.50).isGreaterThan(0.40);

        // 20-scenario stress margin for short Inverse Call is capped at 1.0 Coin
        var stressCall =
                OptionStressMarginAndIvPricing.computeInverseShortStressMargin(
                        OptionType.CALL, forward, 5_000.0, timeYears, vol, 0.90, 1.25, 1.0);
        assertThat(stressCall.initialMarginPerUnit()).isLessThanOrEqualTo(1.0);

        // Portfolio Margin with hedged Inverse Call + Inverse Perp reduces margin vs standalone
        var longCall =
                new OptionPortfolioMarginCalculator.PortfolioLeg(
                        "3001", true, OptionType.CALL, 1.0, forward, strike, timeYears, vol, coinPrice, 10_000L, 5_000L, true);
        var shortCall =
                new OptionPortfolioMarginCalculator.PortfolioLeg(
                        "3002", true, OptionType.CALL, -1.0, forward, strike, timeYears, vol, coinPrice, 20_000L, 10_000L, true);
        var summary = OptionPortfolioMarginCalculator.evaluate(List.of(longCall, shortCall), 1.25, 1.0);
        assertThat(summary.portfolioInitialMarginUnits()).isEqualTo(0L);
        assertThat(summary.marginSavingsUnits()).isEqualTo(30_000L);
    }
}
