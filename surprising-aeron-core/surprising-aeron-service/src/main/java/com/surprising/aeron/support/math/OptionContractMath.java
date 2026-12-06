package com.surprising.aeron.support.math;

import static com.surprising.aeron.support.math.CoreArithmetic.*;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import java.math.BigInteger;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 期权专用的权利金、虚值程度、卖方保证金和到期现金计算。价格以 tick、数量以数量步数传入，返回金额使用结算资产的最小整数单位，不在这里写入账户。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class OptionContractMath {
    public static long optionSellOpenOrderMarginUnits(
            CoreInstrument instrument,
            long orderPriceTicks,
            long markPriceTicks,
            long quantitySteps,
            long indexPriceTicks,
            long forwardPriceTicks,
            CoreRiskLimitBracket bracket) {
        CoreGuards.rejectIf(
                !instrument.contractType().isOption() || bracket == null || quantitySteps <= 0,
                "invalid option sell-open margin input");
        long positionMargin =
                openingMarginUnits(
                        instrument,
                        CoreOrderSide.SELL,
                        markPriceTicks,
                        quantitySteps,
                        bracket.initialMarginRatePpm(),
                        indexPriceTicks,
                        forwardPriceTicks,
                        bracket.optionMarginFactorPpm());
        long orderPremium = optionPremiumUnits(instrument, orderPriceTicks, quantitySteps);
        long marginLessPremium = Math.max(0, Math.subtractExact(positionMargin, orderPremium));
        long minimumRiskTicks = scalePpmCeiling(indexPriceTicks, instrument.initialMarginRatePpm());
        long minimumOpenMargin = optionPremiumUnits(instrument, minimumRiskTicks, quantitySteps);
        return Math.max(marginLessPremium, minimumOpenMargin);
    }

    public static long optionPremiumUnits(
            CoreInstrument instrument, long priceTicks, long quantitySteps) {
        CoreGuards.rejectIf(
                !instrument.contractType().isOption() || priceTicks <= 0 || quantitySteps <= 0,
                "invalid option premium input");
        try {
            return Math.multiplyExact(
                    Math.multiplyExact(priceTicks, quantitySteps),
                    instrument.notionalMultiplierUnits());
        } catch (ArithmeticException overflow) {
            return big(priceTicks)
                    .multiply(big(quantitySteps))
                    .multiply(big(instrument.notionalMultiplierUnits()))
                    .longValueExact();
        }
    }

    public static long optionMarketValueUnits(
            CoreInstrument instrument, long signedQuantitySteps, long markPriceTicks) {
        long value =
                optionPremiumUnits(instrument, markPriceTicks, Math.absExact(signedQuantitySteps));
        return signedQuantitySteps > 0 ? value : Math.negateExact(value);
    }

    private static long optionOutOfMoneyTicks(CoreInstrument instrument, long forwardPriceTicks) {
        return instrument.optionType() == OptionType.CALL
                ? Math.max(0, Math.subtractExact(instrument.strikePriceTicks(), forwardPriceTicks))
                : Math.max(0, Math.subtractExact(forwardPriceTicks, instrument.strikePriceTicks()));
    }

    public static void requireOptionRiskPrices(long indexPriceTicks, long forwardPriceTicks) {
        if (indexPriceTicks <= 0 || forwardPriceTicks <= 0) {
            throw new CoreStateRejectedException(
                    "OPTION_RISK_PRICE_MISSING",
                    "option margin requires index and same-expiry forward prices");
        }
    }

    public static long optionSettlementCashUnits(
            CoreInstrument instrument, long underlyingSettlementPriceTicks) {
        CoreGuards.rejectIf(
                !instrument.contractType().isOption()
                        || underlyingSettlementPriceTicks <= 0
                        || instrument.optionType() == null
                        || instrument.strikePriceTicks() <= 0,
                "invalid option settlement input");
        BigInteger settlement = big(underlyingSettlementPriceTicks);
        BigInteger strike = big(instrument.strikePriceTicks());
        BigInteger intrinsic =
                instrument.optionType() == OptionType.CALL
                        ? settlement.subtract(strike).max(BigInteger.ZERO)
                        : strike.subtract(settlement).max(BigInteger.ZERO);
        return intrinsic.multiply(big(instrument.notionalMultiplierUnits())).longValueExact();
    }

    public static long openingMarginUnits(
            CoreInstrument instrument,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long initialMarginRatePpm,
            long indexPriceTicks,
            long forwardPriceTicks,
            long optionMarginFactorPpm) {
        if (side == CoreOrderSide.BUY) return 0;
        requireOptionRiskPrices(indexPriceTicks, forwardPriceTicks);
        long premium = optionPremiumUnits(instrument, priceTicks, quantitySteps);
        long outOfMoneyTicks = optionOutOfMoneyTicks(instrument, forwardPriceTicks);
        long outOfMoneyRatePpm = scalePpmFloor(outOfMoneyTicks, forwardPriceTicks);
        long riskRatePpm =
                Math.max(
                        instrument.initialMarginRatePpm(),
                        Math.max(0, Math.subtractExact(initialMarginRatePpm, outOfMoneyRatePpm)));
        long riskTicks =
                scalePpmSquaredCeiling(indexPriceTicks, riskRatePpm, optionMarginFactorPpm);
        long risk = optionPremiumUnits(instrument, riskTicks, quantitySteps);
        return Math.addExact(premium, risk);
    }

    public static long maintenanceMarginUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks,
            CoreRiskLimitBracket bracket,
            long maintenanceMarginRatePpm) {
        if (signedQuantitySteps > 0) return 0;
        requireOptionRiskPrices(indexPriceTicks, forwardPriceTicks);
        long quantity = Math.absExact(signedQuantitySteps);
        long factor = bracket.optionMarginFactorPpm();
        long underlyingRiskTicks =
                scalePpmSquaredCeiling(indexPriceTicks, maintenanceMarginRatePpm, factor);
        long riskTicks =
                instrument.optionType() == OptionType.PUT
                        ? Math.max(
                                underlyingRiskTicks,
                                scalePpmSquaredCeiling(
                                        markPriceTicks, maintenanceMarginRatePpm, factor))
                        : underlyingRiskTicks;
        return Math.addExact(
                optionPremiumUnits(instrument, markPriceTicks, quantity),
                optionPremiumUnits(instrument, riskTicks, quantity));
    }
}
