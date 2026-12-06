package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.OrderDomainModels.InstrumentRule;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OrderValidatorTest {

    @Test
    void acceptsLimitOrderWithinStepAndNotionalRules() {
        OrderValidator validator = new OrderValidator(lookup(tradingRule()));

        var result = validator.validate(limit(300_000L, 2L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void rejectsLimitOrderWhenNotionalOverflowsLong() {
        OrderValidator validator = new OrderValidator(lookup(tradingRule()));

        var result = validator.validate(limit(Long.MAX_VALUE, 2L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("notional overflow");
    }

    @Test
    void rejectsMarketOrderWithPriceTicks() {
        OrderValidator validator = new OrderValidator(lookup(tradingRule()));
        var request =
                new PlaceOrderRequest(
                        1001L,
                        "c1",
                        "1",
                        OrderSide.BUY,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        1L,
                        10L,
                        false,
                        false);

        var result = validator.validate(request);

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("market order priceTicks must be zero");
    }

    @Test
    void rejectsGtcMarketOrder() {
        OrderValidator validator = new OrderValidator(lookup(tradingRule()));
        var request =
                new PlaceOrderRequest(
                        1001L,
                        "c1",
                        "1",
                        OrderSide.BUY,
                        OrderType.MARKET,
                        TimeInForce.GTC,
                        0L,
                        10L,
                        false,
                        false);

        var result = validator.validate(request);

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("market order requires IOC or FOK");
    }

    @Test
    void acceptsInverseLimitOrderByContractFaceValue() {
        OrderValidator validator = new OrderValidator(lookup(inverseRule()));

        var result = validator.validate(limit(1_000_000L, 10L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void acceptsInverseDeliveryLimitOrderByContractFaceValue() {
        OrderValidator validator =
                new OrderValidator(lookup(deliveryRule(ContractType.INVERSE_DELIVERY)));

        var result = validator.validate(limit(1_000_000L, 10L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void linearDeliveryLimitOrderUsesPriceQuantityNotional() {
        OrderValidator validator =
                new OrderValidator(lookup(deliveryRule(ContractType.LINEAR_DELIVERY)));

        var result = validator.validate(limit(1_000_000L, 10L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("notional is above maximum limit");
    }

    @Test
    void acceptsSpotLimitOrderWithLinearQuoteNotionalAndProductType() {
        OrderValidator validator = new OrderValidator(lookup(spotRule()));

        var result = validator.validate(limit(1_000_000L, 10L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.instrumentType()).isEqualTo(InstrumentType.SPOT);
        assertThat(result.instrumentChangeId()).isEqualTo(3L);
    }

    @Test
    void acceptsSpotLimitOrderWhenMarkPriceIsUnavailableEvenIfProtectionIsEnabled() {
        OrderValidator validator =
                limitPriceBandValidator(spotRule(), OptionalLong.empty(), 50_000L);

        var result = validator.validate(limit(1_000_000L, 10L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void spotMarketOrderDefersBookBoundAndFundOrderCheckToCoreWithoutAMarkPrice() {
        OrderValidator validator = validator(spotMarketRule(), OptionalLong.empty(), 10_000L);

        var result = validator.validate(market(10L));

        assertThat(result.accepted()).isTrue();
    }

    @Test
    void rejectsSpotReduceOnlyOrderBeforePerpetualPositionValidation() {
        OrderValidator validator = new OrderValidator(lookup(spotRule()));
        var request =
                new PlaceOrderRequest(
                        1001L,
                        "spot-reduce",
                        "1",
                        OrderSide.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        1_000_000L,
                        10L,
                        true,
                        false);

        var result = validator.validate(request);

        assertThat(result.accepted()).isFalse();
        assertThat(result.instrumentType()).isEqualTo(InstrumentType.SPOT);
        assertThat(result.rejectReason())
                .isEqualTo("reduce-only is only supported for derivative instruments");
    }

    @Test
    void rejectsMarketOrderWithoutFreshMarkPrice() {
        OrderValidator validator = validator(tradingRule(), OptionalLong.empty(), 10_000L);
        var request = market(10L);

        var result = validator.validate(request);

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("mark price unavailable");
    }

    @Test
    void rejectsMarketOrderWhenProtectedNotionalExceedsMaxLimit() {
        InstrumentRule rule =
                new InstrumentRule(
                        "1",
                        1L,
                        "TRADING",
                        ContractType.LINEAR_PERPETUAL,
                        Set.of("LIMIT", "MARKET"),
                        Set.of("GTC", "IOC", "FOK", "GTX"),
                        true,
                        true,
                        true,
                        1L,
                        100_000L,
                        1L,
                        1_000L,
                        1L,
                        100_000_000L,
                        10_000L);
        OrderValidator validator = validator(rule, OptionalLong.of(100L), 10_000L);

        var result = validator.validate(market(10L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("notional is above maximum limit");
    }

    @Test
    void rejectsLinearSellMarketOrderWhenUpperBoundNotionalExceedsMaxLimit() {
        InstrumentRule rule =
                new InstrumentRule(
                        "1",
                        1L,
                        "TRADING",
                        ContractType.LINEAR_PERPETUAL,
                        Set.of("LIMIT", "MARKET"),
                        Set.of("GTC", "IOC", "FOK", "GTX"),
                        true,
                        true,
                        true,
                        1L,
                        100_000L,
                        1L,
                        1_000L,
                        1L,
                        100_000_000L,
                        10_000L);
        OrderValidator validator = validator(rule, OptionalLong.of(100L), 10_000L);

        var result = validator.validate(market(OrderSide.SELL, 10L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("notional is above maximum limit");
    }

    @Test
    void rejectsMarketOrderWhenLowerBoundNotionalIsBelowMinLimit() {
        InstrumentRule rule =
                new InstrumentRule(
                        "1",
                        1L,
                        "TRADING",
                        ContractType.LINEAR_PERPETUAL,
                        Set.of("LIMIT", "MARKET"),
                        Set.of("GTC", "IOC", "FOK", "GTX"),
                        true,
                        true,
                        true,
                        1L,
                        100_000L,
                        100L,
                        1_000_000L,
                        1L,
                        100_000_000L,
                        10_000L);
        OrderValidator validator = validator(rule, OptionalLong.of(100L), 10_000L);

        var result = validator.validate(market(OrderSide.BUY, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("notional is below minimum limit");
    }

    @Test
    void acceptsMarketOrderWithinProtectedNotionalLimits() {
        OrderValidator validator = validator(tradingRule(), OptionalLong.of(100_000L), 10_000L);

        var result = validator.validate(market(1L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void rejectsLimitBuyAboveMarkPriceBand() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.of(100_000L), 50_000L);

        var result = validator.validate(limit(OrderSide.BUY, 106_000L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("limit buy price exceeds mark price band");
    }

    @Test
    void rejectsLimitSellBelowMarkPriceBand() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.of(100_000L), 50_000L);

        var result = validator.validate(limit(OrderSide.SELL, 94_999L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("limit sell price exceeds mark price band");
    }

    @Test
    void acceptsLimitPassivePricesInsideAndOutsideOppositeSideBand() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.of(100_000L), 50_000L);

        var lowBid = validator.validate(limit(OrderSide.BUY, 80_000L, 1L));
        var highAsk = validator.validate(limit(OrderSide.SELL, 130_000L, 1L));

        assertThat(lowBid.accepted()).isTrue();
        assertThat(highAsk.accepted()).isTrue();
    }

    @Test
    void rejectsLimitBuyBelowMarkPricePassiveBand() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.of(100_000L), 50_000L);

        // 默认 passiveBandPpm = 500_000 (50%)，下限是 50_000L，买单挂 40_000L 应被拦截
        var result = validator.validate(limit(OrderSide.BUY, 40_000L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason())
                .isEqualTo("limit buy price below mark price passive band");
    }

    @Test
    void rejectsLimitSellAboveMarkPricePassiveBand() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.of(100_000L), 50_000L);

        // 默认 passiveBandPpm = 500_000 (50%)，上限是 150_000L，卖单挂 160_000L 应被拦截
        var result = validator.validate(limit(OrderSide.SELL, 160_000L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason())
                .isEqualTo("limit sell price exceeds mark price passive band");
    }

    @Test
    void rejectsSpotLimitOrderWhenExceedsPriceBand() {
        OrderValidator validator =
                limitPriceBandValidator(spotRule(), OptionalLong.of(100_000L), 50_000L);

        // 现货买单超出标记价 +5% 激进带，被拦截防手抖
        var result = validator.validate(limit(OrderSide.BUY, 106_000L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("limit buy price exceeds mark price band");
    }

    @Test
    void acceptsSpotLimitOrderWhenMarkUnavailable() {
        OrderValidator validator =
                limitPriceBandValidator(spotRule(), OptionalLong.empty(), 50_000L);

        // 现货若标记价短暂缺失，优雅降级放行
        var result = validator.validate(limit(OrderSide.BUY, 100_000L, 1L));

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    @Test
    void rejectsLimitOrderWithoutFreshMarkWhenPriceBandEnabled() {
        OrderValidator validator =
                limitPriceBandValidator(tradingRule(), OptionalLong.empty(), 50_000L);

        var result = validator.validate(limit(100_000L, 1L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("mark price unavailable");
    }

    @Test
    void rejectsHaltedInstrument() {
        OrderValidator validator = new OrderValidator(lookup(ruleWithStatus("HALT")));

        var result = validator.validate(limit(300_000L, 2L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("instrument is cancel-only");
    }

    @Test
    void rejectsReduceOnlyOrderWhenInstrumentIsHalted() {
        OrderValidator validator = new OrderValidator(lookup(ruleWithStatus("HALT")));
        var request = reduceOnlyLimit(OrderSide.SELL, 300_000L, 2L);

        var result = validator.validate(request);

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("instrument is cancel-only");
    }

    @Test
    void rejectsOpeningOrderWhenInstrumentIsSettling() {
        OrderValidator validator = new OrderValidator(lookup(ruleWithStatus("SETTLING")));

        var result = validator.validate(limit(300_000L, 2L));

        assertThat(result.accepted()).isFalse();
        assertThat(result.rejectReason()).isEqualTo("instrument is reduce-only");
    }

    @Test
    void acceptsReduceOnlyOrderWhenInstrumentIsSettling() {
        OrderValidator validator = new OrderValidator(lookup(ruleWithStatus("SETTLING")));
        var request = reduceOnlyLimit(OrderSide.SELL, 300_000L, 2L);

        var result = validator.validate(request);

        assertThat(result.accepted()).isTrue();
        assertThat(result.rejectReason()).isNull();
    }

    private PlaceOrderRequest limit(long priceTicks, long quantitySteps) {
        return limit(OrderSide.BUY, priceTicks, quantitySteps);
    }

    private PlaceOrderRequest limit(OrderSide side, long priceTicks, long quantitySteps) {
        return new PlaceOrderRequest(
                1001L,
                "c1",
                "1",
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                priceTicks,
                quantitySteps,
                false,
                false);
    }

    private PlaceOrderRequest market(long quantitySteps) {
        return market(OrderSide.BUY, quantitySteps);
    }

    private PlaceOrderRequest market(OrderSide side, long quantitySteps) {
        return new PlaceOrderRequest(
                1001L,
                "c1",
                "1",
                side,
                OrderType.MARKET,
                TimeInForce.IOC,
                0L,
                quantitySteps,
                false,
                false);
    }

    private PlaceOrderRequest reduceOnlyLimit(OrderSide side, long priceTicks, long quantitySteps) {
        return new PlaceOrderRequest(
                1001L,
                "c1",
                "1",
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                priceTicks,
                quantitySteps,
                true,
                false);
    }

    private InstrumentRule tradingRule() {
        return ruleWithStatus("TRADING");
    }

    private InstrumentRule ruleWithStatus(String status) {
        return new InstrumentRule(
                "1",
                1L,
                status,
                ContractType.LINEAR_PERPETUAL,
                Set.of("LIMIT", "MARKET"),
                Set.of("GTC", "IOC", "FOK", "GTX"),
                true,
                true,
                true,
                1L,
                100_000L,
                50_000L,
                100_000_000_000L,
                1L,
                100_000_000L,
                10_000L);
    }

    private InstrumentRule inverseRule() {
        return new InstrumentRule(
                "5",
                2L,
                "TRADING",
                ContractType.INVERSE_PERPETUAL,
                Set.of("LIMIT", "MARKET"),
                Set.of("GTC", "IOC", "FOK", "GTX"),
                true,
                true,
                true,
                1L,
                100_000L,
                1_000L,
                10_000L,
                100L,
                100_000_000L,
                10_000L);
    }

    private InstrumentRule deliveryRule(ContractType contractType) {
        return new InstrumentRule(
                "53",
                4L,
                "TRADING",
                contractType,
                Set.of("LIMIT", "MARKET"),
                Set.of("GTC", "IOC", "FOK", "GTX"),
                true,
                true,
                true,
                1L,
                100_000L,
                1_000L,
                10_000L,
                100L,
                100_000_000L,
                10_000L);
    }

    private InstrumentRule spotRule() {
        return new InstrumentRule(
                "1",
                3L,
                "TRADING",
                InstrumentType.SPOT,
                ContractType.SPOT,
                "BTC",
                "USDT",
                "USDT",
                Set.of("LIMIT"),
                Set.of("GTC", "IOC", "FOK", "GTX"),
                false,
                true,
                false,
                100_000L,
                1L,
                100_000L,
                1_000L,
                1_000_000_000_000L,
                10_000L,
                1_000_000L,
                1_000_000L);
    }

    private InstrumentRule spotMarketRule() {
        return new InstrumentRule(
                "1",
                3L,
                "TRADING",
                InstrumentType.SPOT,
                ContractType.SPOT,
                "BTC",
                "USDT",
                "USDT",
                Set.of("LIMIT", "MARKET"),
                Set.of("GTC", "IOC", "FOK", "GTX"),
                true,
                true,
                false,
                100_000L,
                1L,
                100_000L,
                1_000L,
                1_000_000_000_000L,
                10_000L,
                1_000_000L,
                1_000_000L);
    }

    private InstrumentSnapshotRuleLookup lookup(InstrumentRule rule) {
        InstrumentSnapshotRuleLookup mock =
                org.mockito.Mockito.mock(InstrumentSnapshotRuleLookup.class);
        org.mockito.Mockito.when(mock.currentRule(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Optional.of(rule));
        return mock;
    }

    private com.surprising.trading.order.repository.OrderMarkPriceRepository markPriceLookup(
            OptionalLong ticks) {
        var mock =
                org.mockito.Mockito.mock(
                        com.surprising.trading.order.repository.OrderMarkPriceRepository.class);
        org.mockito.Mockito.when(
                        mock.latestMarkPriceTicks(
                                org.mockito.ArgumentMatchers.anyString(),
                                org.mockito.ArgumentMatchers.anyLong(),
                                org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(ticks);
        return mock;
    }

    private OrderValidator validator(
            InstrumentRule rule, OptionalLong markPriceTicks, long maxSlippagePpm) {
        TradingOrderProperties properties = new TradingOrderProperties();
        properties.getRisk().setMarketMaxSlippagePpm(maxSlippagePpm);
        return new OrderValidator(lookup(rule), properties, markPriceLookup(markPriceTicks));
    }

    private OrderValidator limitPriceBandValidator(
            InstrumentRule rule, OptionalLong markPriceTicks, long limitPriceBandPpm) {
        TradingOrderProperties properties = new TradingOrderProperties();
        properties.getRisk().setLimitPriceProtectionEnabled(true);
        properties.getRisk().setLimitPriceBandPpm(limitPriceBandPpm);
        return new OrderValidator(lookup(rule), properties, markPriceLookup(markPriceTicks));
    }
}
