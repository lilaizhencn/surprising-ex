package com.surprising.trading.order.service;

import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.OrderDomainModels.*;
import com.surprising.trading.order.repository.OrderMarkPriceRepository;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class OrderValidator {
    private final InstrumentSnapshotRuleLookup instrumentRuleLookup;
    private final TradingOrderProperties properties;
    private final OrderMarkPriceRepository markPriceLookup;

    public OrderValidator(InstrumentSnapshotRuleLookup instrumentRuleLookup) {
        this(instrumentRuleLookup, new TradingOrderProperties(), null);
    }

    @Autowired
    public OrderValidator(
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            TradingOrderProperties properties,
            OrderMarkPriceRepository markPriceLookup) {
        this.instrumentRuleLookup = instrumentRuleLookup;
        this.properties = properties;
        this.markPriceLookup = markPriceLookup;
    }

    private OptionalLong latestMarkPriceTicks(String instrumentId, long changeId, long maxAgeMs) {
        return markPriceLookup == null
                ? OptionalLong.empty()
                : markPriceLookup.latestMarkPriceTicks(instrumentId, changeId, maxAgeMs);
    }

    public ValidationResult validate(PlaceOrderRequest request) {
        InstrumentRule rule = instrumentRuleLookup.currentRule(request.instrumentId()).orElse(null);
        return validate(request, rule);
    }

    public java.util.Optional<InstrumentRule> currentRule(String instrumentId) {
        return instrumentRuleLookup.currentRule(instrumentId);
    }

    public ValidationResult validate(PlaceOrderRequest request, InstrumentRule rule) {
        if (request.userId() <= 0) {
            return ValidationResult.reject("userId must be positive");
        }
        if (request.side() == null
                || request.orderType() == null
                || request.timeInForce() == null) {
            return ValidationResult.reject("side, orderType and timeInForce are required");
        }
        if (request.quantitySteps() <= 0) {
            return ValidationResult.reject("quantitySteps must be positive");
        }
        if (rule == null) {
            return ValidationResult.reject("unknown instrumentId");
        }
        ValidationResult tradingMode = validateInstrumentTradingMode(request, rule);
        if (!tradingMode.accepted()) {
            return tradingMode;
        }
        if (!rule.supportedOrderTypes().contains(request.orderType().name())) {
            return ValidationResult.reject(
                    "order type is not supported", rule.changeId(), rule.instrumentType());
        }
        if (!rule.supportedTimeInForce().contains(request.timeInForce().name())) {
            return ValidationResult.reject(
                    "time in force is not supported", rule.changeId(), rule.instrumentType());
        }
        if (request.quantitySteps() < rule.minQuantitySteps()) {
            return ValidationResult.reject(
                    "quantity is below minimum step limit", rule.changeId(), rule.instrumentType());
        }
        if (request.quantitySteps() > rule.maxQuantitySteps()) {
            return ValidationResult.reject(
                    "quantity is above maximum step limit", rule.changeId(), rule.instrumentType());
        }
        if (request.reduceOnly() && rule.spot()) {
            return ValidationResult.reject(
                    "reduce-only is only supported for derivative instruments",
                    rule.changeId(),
                    rule.instrumentType());
        }
        if (request.reduceOnly() && !rule.reduceOnlyEnabled()) {
            return ValidationResult.reject(
                    "reduce-only is disabled", rule.changeId(), rule.instrumentType());
        }
        if (request.hasBracketOrders()) {
            ValidationResult bracketValidation = validateBracketOrders(request, rule);
            if (!bracketValidation.accepted()) {
                return bracketValidation;
            }
        }
        if (request.postOnly() && !rule.postOnlyEnabled()) {
            return ValidationResult.reject(
                    "post-only is disabled", rule.changeId(), rule.instrumentType());
        }
        if (request.timeInForce() == TimeInForce.GTX
                && (!request.postOnly() || request.orderType() != OrderType.LIMIT)) {
            return ValidationResult.reject(
                    "GTX requires a post-only limit order", rule.changeId(), rule.instrumentType());
        }
        if (request.postOnly() && request.orderType() != OrderType.LIMIT) {
            return ValidationResult.reject(
                    "post-only requires a limit order", rule.changeId(), rule.instrumentType());
        }
        if (request.orderType() == OrderType.MARKET) {
            return validateMarket(request, rule);
        }
        return validateLimit(request, rule);
    }

    private ValidationResult validateBracketOrders(PlaceOrderRequest request, InstrumentRule rule) {
        if (request.reduceOnly()) {
            return ValidationResult.reject(
                    "bracket orders cannot be set on reduce-only orders",
                    rule.changeId(),
                    rule.instrumentType());
        }
        long referencePriceTicks = request.priceTicks();
        if (referencePriceTicks <= 0) {
            OptionalLong markOpt =
                    latestMarkPriceTicks(
                            request.instrumentId(),
                            rule.changeId(),
                            properties.getRisk().getMarketMaxMarkAgeMs());
            if (markOpt.isPresent()) {
                referencePriceTicks = markOpt.getAsLong();
            }
        }
        if (referencePriceTicks > 0) {
            if (request.side() == OrderSide.BUY) {
                if (request.takeProfitPriceTicks() > 0
                        && request.takeProfitPriceTicks() <= referencePriceTicks) {
                    return ValidationResult.reject(
                            "take-profit price must be greater than entry price for BUY orders",
                            rule.changeId(),
                            rule.instrumentType());
                }
                if (request.stopLossPriceTicks() > 0
                        && request.stopLossPriceTicks() >= referencePriceTicks) {
                    return ValidationResult.reject(
                            "stop-loss price must be less than entry price for BUY orders",
                            rule.changeId(),
                            rule.instrumentType());
                }
            } else {
                if (request.takeProfitPriceTicks() > 0
                        && request.takeProfitPriceTicks() >= referencePriceTicks) {
                    return ValidationResult.reject(
                            "take-profit price must be less than entry price for SELL orders",
                            rule.changeId(),
                            rule.instrumentType());
                }
                if (request.stopLossPriceTicks() > 0
                        && request.stopLossPriceTicks() <= referencePriceTicks) {
                    return ValidationResult.reject(
                            "stop-loss price must be greater than entry price for SELL orders",
                            rule.changeId(),
                            rule.instrumentType());
                }
            }
        }
        return ValidationResult.ok(rule.changeId(), rule.instrumentType(), rule.contractType());
    }

    /** 交割与期权到期前保护期（默认 10 分钟）：禁止开新仓，仅允许 reduceOnly 平仓单。 */
    static final java.time.Duration PRE_EXPIRY_CLOSE_ONLY_WINDOW =
            java.time.Duration.ofMinutes(10);

    private ValidationResult validateInstrumentTradingMode(
            PlaceOrderRequest request, InstrumentRule rule) {
        String status = rule.status();
        if ("TRADING".equals(status)) {
            if (isInPreExpiryCloseOnlyWindow(rule, java.time.Instant.now())) {
                if (request.reduceOnly()) {
                    return ValidationResult.ok(
                            rule.changeId(), rule.instrumentType(), rule.contractType());
                }
                return ValidationResult.reject(
                        "instrument is in pre-expiry close-only window",
                        rule.changeId(),
                        rule.instrumentType());
            }
            return ValidationResult.ok(rule.changeId(), rule.instrumentType(), rule.contractType());
        }
        if ("SETTLING".equals(status)) {
            if (request.reduceOnly()) {
                return ValidationResult.ok(
                        rule.changeId(), rule.instrumentType(), rule.contractType());
            }
            return ValidationResult.reject(
                    "instrument is reduce-only", rule.changeId(), rule.instrumentType());
        }
        if ("HALT".equals(status)) {
            return ValidationResult.reject(
                    "instrument is cancel-only", rule.changeId(), rule.instrumentType());
        }
        return ValidationResult.reject(
                "instrument is not trading", rule.changeId(), rule.instrumentType());
    }

    static boolean isInPreExpiryCloseOnlyWindow(InstrumentRule rule, java.time.Instant now) {
        if (rule == null || rule.expiryTime() == null || rule.contractType() == null) {
            return false;
        }
        if (!rule.contractType().isDelivery() && !rule.contractType().isOption()) {
            return false;
        }
        return !now.isBefore(rule.expiryTime().minus(PRE_EXPIRY_CLOSE_ONLY_WINDOW));
    }

    private ValidationResult validateMarket(PlaceOrderRequest request, InstrumentRule rule) {
        if (!rule.marketOrderEnabled()) {
            return ValidationResult.reject(
                    "market order is disabled", rule.changeId(), rule.instrumentType());
        }
        if (request.priceTicks() != 0) {
            return ValidationResult.reject(
                    "market order priceTicks must be zero", rule.changeId(), rule.instrumentType());
        }
        if (request.timeInForce() != TimeInForce.IOC && request.timeInForce() != TimeInForce.FOK) {
            return ValidationResult.reject(
                    "market order requires IOC or FOK", rule.changeId(), rule.instrumentType());
        }
        // SPOT protection is sourced from realtime when building the command. Core checks its
        // bound, notional, fee-inclusive reservation and actual matching result authoritatively.
        if (rule.spot()) return ValidationResult.ok(rule.changeId(), rule.instrumentType());
        OptionalLong markPriceTicks =
                latestMarkPriceTicks(
                        request.instrumentId(),
                        rule.changeId(),
                        properties.getRisk().getMarketMaxMarkAgeMs());
        if (markPriceTicks.isEmpty()) {
            return ValidationResult.reject(
                    "mark price unavailable", rule.changeId(), rule.instrumentType());
        }
        long lowerPriceTicks;
        long upperPriceTicks;
        try {
            lowerPriceTicks =
                    OrderMarginMath.lowerBoundPriceTicks(
                            request.orderType(),
                            request.priceTicks(),
                            markPriceTicks.getAsLong(),
                            properties.getRisk().getMarketMaxSlippagePpm());
            upperPriceTicks =
                    OrderMarginMath.upperBoundPriceTicks(
                            request.orderType(),
                            request.priceTicks(),
                            markPriceTicks.getAsLong(),
                            properties.getRisk().getMarketMaxSlippagePpm());
        } catch (ArithmeticException ex) {
            return ValidationResult.reject(
                    "notional overflow", rule.changeId(), rule.instrumentType());
        }
        return validateNotionalRange(request, rule, lowerPriceTicks, upperPriceTicks);
    }

    private ValidationResult validateLimit(PlaceOrderRequest request, InstrumentRule rule) {
        if (request.priceTicks() <= 0) {
            return ValidationResult.reject(
                    "limit order priceTicks must be positive",
                    rule.changeId(),
                    rule.instrumentType());
        }
        // 衍生品强制校验标记价价格带保护；现货在行情可用时执行防手抖保护，短暂不可用时宽容放行
        if (!rule.spot()) {
            ValidationResult priceBand = validateLimitPriceBand(request, rule, false);
            if (!priceBand.accepted()) {
                return priceBand;
            }
        } else if (properties.getRisk().isLimitPriceProtectionEnabled()) {
            ValidationResult priceBand = validateLimitPriceBand(request, rule, true);
            if (!priceBand.accepted()) {
                return priceBand;
            }
        }
        return validateNotionalRange(request, rule, request.priceTicks(), request.priceTicks());
    }

    private ValidationResult validateLimitPriceBand(
            PlaceOrderRequest request, InstrumentRule rule, boolean softFallbackOnMissingPrice) {
        if (!properties.getRisk().isLimitPriceProtectionEnabled()) {
            return ValidationResult.ok(rule.changeId(), rule.instrumentType(), rule.contractType());
        }
        OptionalLong markPriceTicks =
                latestMarkPriceTicks(
                        request.instrumentId(),
                        rule.changeId(),
                        properties.getRisk().getLimitPriceMaxMarkAgeMs());
        if (markPriceTicks.isEmpty()) {
            if (softFallbackOnMissingPrice) {
                return ValidationResult.ok(
                        rule.changeId(), rule.instrumentType(), rule.contractType());
            }
            return ValidationResult.reject(
                    "mark price unavailable", rule.changeId(), rule.instrumentType());
        }
        long markPrice = markPriceTicks.getAsLong();
        long aggressiveBandPpm = properties.getRisk().getLimitPriceBandPpm();
        long passiveBandPpm = properties.getRisk().getLimitPricePassiveBandPpm();
        try {
            if (request.side() == OrderSide.BUY) {
                // 1. 买单激进上限（防吃单穿仓与恶意拉抬）
                long maxBuyTicks =
                        MarketPriceProtection.protectedPriceTicks(
                                OrderSide.BUY, markPrice, aggressiveBandPpm);
                if (request.priceTicks() > maxBuyTicks) {
                    return ValidationResult.reject(
                            "limit buy price exceeds mark price band",
                            rule.changeId(),
                            rule.instrumentType());
                }
                // 2. 买单被动下限（防极端偏离垃圾挂单与输入敲错位数）
                if (passiveBandPpm > 0) {
                    long minBuyTicks =
                            MarketPriceProtection.protectedPriceTicks(
                                    OrderSide.SELL, markPrice, passiveBandPpm);
                    if (request.priceTicks() < minBuyTicks) {
                        return ValidationResult.reject(
                                "limit buy price below mark price passive band",
                                rule.changeId(),
                                rule.instrumentType());
                    }
                }
            } else {
                // 1. 卖单激进下限（防砸穿仓与恶意砸盘）
                long minSellTicks =
                        MarketPriceProtection.protectedPriceTicks(
                                OrderSide.SELL, markPrice, aggressiveBandPpm);
                if (request.priceTicks() < minSellTicks) {
                    return ValidationResult.reject(
                            "limit sell price exceeds mark price band",
                            rule.changeId(),
                            rule.instrumentType());
                }
                // 2. 卖单被动上限（防天价垃圾挂单与输入敲错位数）
                if (passiveBandPpm > 0) {
                    long maxSellTicks =
                            MarketPriceProtection.protectedPriceTicks(
                                    OrderSide.BUY, markPrice, passiveBandPpm);
                    if (request.priceTicks() > maxSellTicks) {
                        return ValidationResult.reject(
                                "limit sell price exceeds mark price passive band",
                                rule.changeId(),
                                rule.instrumentType());
                    }
                }
            }
        } catch (ArithmeticException ex) {
            return ValidationResult.reject(
                    "price protection overflow", rule.changeId(), rule.instrumentType());
        }
        return ValidationResult.ok(rule.changeId(), rule.instrumentType(), rule.contractType());
    }

    private ValidationResult validateNotionalRange(
            PlaceOrderRequest request,
            InstrumentRule rule,
            long lowerPriceTicks,
            long upperPriceTicks) {
        long minExecutionNotionalUnits;
        long maxExecutionNotionalUnits;
        try {
            // 数值溢出时直接拒单，避免名义价值回绕后错误接受不安全订单。
            minExecutionNotionalUnits = notionalUnits(request, rule, lowerPriceTicks);
            maxExecutionNotionalUnits =
                    lowerPriceTicks == upperPriceTicks
                            ? minExecutionNotionalUnits
                            : notionalUnits(request, rule, upperPriceTicks);
        } catch (ArithmeticException ex) {
            return ValidationResult.reject(
                    "notional overflow", rule.changeId(), rule.instrumentType());
        }
        if (minExecutionNotionalUnits < rule.minNotionalUnits()) {
            return ValidationResult.reject(
                    "notional is below minimum limit", rule.changeId(), rule.instrumentType());
        }
        if (maxExecutionNotionalUnits > rule.maxNotionalUnits()) {
            return ValidationResult.reject(
                    "notional is above maximum limit", rule.changeId(), rule.instrumentType());
        }
        return ValidationResult.ok(rule.changeId(), rule.instrumentType(), rule.contractType());
    }

    private long notionalUnits(
            PlaceOrderRequest request, InstrumentRule rule, long effectivePriceTicks) {
        if (rule.contractType().isInverse()) {
            return Math.multiplyExact(request.quantitySteps(), rule.notionalMultiplierUnits());
        }
        return Math.multiplyExact(
                Math.multiplyExact(effectivePriceTicks, request.quantitySteps()),
                rule.notionalMultiplierUnits());
    }
}
