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
    /** 行业标准期权手续费权利金上限比例：不超过权利金的 12.5%（125,000 ppm）。 */
    public static final long DEFAULT_OPTION_FEE_PREMIUM_CAP_PPM = 125_000L;

    /**
     * 币本位（反向）期权单份/多份合约对应的结算币种名义数量（最小整数单位）：
     * {@code floor(quantitySteps * notionalMultiplierUnits * settleScaleUnits / priceTickUnits)}。
     * 当期权权利金为 1.0 币（即 {@code priceTicks = settleScaleUnits / priceTickUnits}）时与
     * {@link #optionPremiumUnits} 完全一致。
     */
    public static long inverseCoinNotionalUnits(CoreInstrument instrument, long quantitySteps) {
        CoreGuards.rejectIf(
                !instrument.isInverseOption()
                        || quantitySteps <= 0
                        || instrument.priceTickUnits() <= 0
                        || instrument.settleScaleUnits() <= 0,
                "invalid inverse option coin notional input");
        return big(quantitySteps)
                .multiply(big(instrument.notionalMultiplierUnits()))
                .multiply(big(instrument.settleScaleUnits()))
                .divide(big(instrument.priceTickUnits()))
                .longValueExact();
    }

    /**
     * 按标的价值计算期权手续费，并以权利金的一定比例封顶（行业标准：min(标的价值 * feeRate, 权利金 * capRate)），
     * 防止深度虚值期权手续费高于权利金本身。同时支持 U 本位线性期权与币本位反向期权。
     */
    public static long cappedOptionFeeUnits(
            CoreInstrument instrument,
            long indexPriceTicks,
            long premiumPriceTicks,
            long quantitySteps,
            long feeRatePpm,
            long maxPremiumFeeRatePpm) {
        CoreGuards.rejectIf(
                !instrument.contractType().isOption()
                        || indexPriceTicks <= 0
                        || premiumPriceTicks <= 0
                        || quantitySteps <= 0
                        || feeRatePpm < 0
                        || maxPremiumFeeRatePpm <= 0
                        || maxPremiumFeeRatePpm > 1_000_000L,
                "invalid capped option fee input");
        if (feeRatePpm == 0) return 0;
        long underlyingNotional =
                instrument.isInverseOption()
                        ? inverseCoinNotionalUnits(instrument, quantitySteps)
                        : optionPremiumUnits(instrument, indexPriceTicks, quantitySteps);
        long premiumUnits = optionPremiumUnits(instrument, premiumPriceTicks, quantitySteps);
        long notionalFee = scalePpmCeiling(underlyingNotional, feeRatePpm);
        long premiumCap = scalePpmCeiling(premiumUnits, maxPremiumFeeRatePpm);
        return Math.min(notionalFee, premiumCap);
    }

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
        // 卖单挂单权利金抵扣按 min(orderPriceTicks, markPriceTicks) 封顶，
        // 防止高挂远离标记价的卖单人为压低挂单保证金冻结。
        long effectivePremiumPriceTicks =
                markPriceTicks > 0 ? Math.min(orderPriceTicks, markPriceTicks) : orderPriceTicks;
        long orderPremium =
                optionPremiumUnits(instrument, effectivePremiumPriceTicks, quantitySteps);
        long marginLessPremium = Math.max(0, Math.subtractExact(positionMargin, orderPremium));
        if (instrument.isInverseOption()) {
            long coinNotional = inverseCoinNotionalUnits(instrument, quantitySteps);
            long minimumOpenMargin =
                    scalePpmCeiling(coinNotional, instrument.initialMarginRatePpm());
            long required = Math.max(marginLessPremium, minimumOpenMargin);
            if (instrument.optionType() == OptionType.CALL) {
                long capLessPremium = Math.max(0, Math.subtractExact(coinNotional, orderPremium));
                return Math.min(required, Math.max(capLessPremium, minimumOpenMargin));
            }
            return required;
        }
        long minimumBaseTicks =
                instrument.optionType() == OptionType.PUT
                        ? Math.min(indexPriceTicks, instrument.strikePriceTicks())
                        : indexPriceTicks;
        long minimumRiskTicks =
                scalePpmCeiling(minimumBaseTicks, instrument.initialMarginRatePpm());
        long minimumOpenMargin = optionPremiumUnits(instrument, minimumRiskTicks, quantitySteps);
        long required = Math.max(marginLessPremium, minimumOpenMargin);
        if (instrument.optionType() == OptionType.PUT) {
            long strikeCap =
                    optionPremiumUnits(instrument, instrument.strikePriceTicks(), quantitySteps);
            long capLessPremium = Math.max(0, Math.subtractExact(strikeCap, orderPremium));
            return Math.min(required, Math.max(capLessPremium, minimumOpenMargin));
        }
        return required;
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
        if (instrument.isInverseOption()) {
            // 币本位期权到期行权现金 = floor(intrinsicUsd / S * coinContractUnits)
            return intrinsic
                    .multiply(big(instrument.notionalMultiplierUnits()))
                    .multiply(big(instrument.settleScaleUnits()))
                    .divide(big(instrument.priceTickUnits()).multiply(settlement))
                    .longValueExact();
        }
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
        if (instrument.isInverseOption()) {
            long coinNotional = inverseCoinNotionalUnits(instrument, quantitySteps);
            long risk = scalePpmSquaredCeiling(coinNotional, riskRatePpm, optionMarginFactorPpm);
            long total = Math.addExact(premium, risk);
            // 币本位卖 Call 最大亏损以 1 份标的币（coinNotional）封顶；卖 Put 在币本位下理论无上限
            if (instrument.optionType() == OptionType.CALL) {
                return Math.min(total, Math.max(premium, coinNotional));
            }
            return total;
        }
        long riskTicks =
                scalePpmSquaredCeiling(indexPriceTicks, riskRatePpm, optionMarginFactorPpm);
        if (instrument.optionType() == OptionType.PUT) {
            riskTicks = Math.min(riskTicks, instrument.strikePriceTicks());
        }
        long risk = optionPremiumUnits(instrument, riskTicks, quantitySteps);
        long total = Math.addExact(premium, risk);
        if (instrument.optionType() == OptionType.PUT) {
            long maxLossUnits =
                    optionPremiumUnits(instrument, instrument.strikePriceTicks(), quantitySteps);
            return Math.min(total, Math.max(premium, maxLossUnits));
        }
        return total;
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
        if (instrument.isInverseOption()) {
            long coinNotional = inverseCoinNotionalUnits(instrument, quantity);
            long markUnits = optionPremiumUnits(instrument, markPriceTicks, quantity);
            long risk =
                    scalePpmSquaredCeiling(coinNotional, maintenanceMarginRatePpm, factor);
            long total = Math.addExact(markUnits, risk);
            if (instrument.optionType() == OptionType.CALL && markUnits <= coinNotional) {
                return Math.min(total, coinNotional);
            }
            return total;
        }
        long baseRiskIndexTicks =
                instrument.optionType() == OptionType.PUT
                        ? Math.min(indexPriceTicks, instrument.strikePriceTicks())
                        : indexPriceTicks;
        long underlyingRiskTicks =
                scalePpmSquaredCeiling(baseRiskIndexTicks, maintenanceMarginRatePpm, factor);
        long riskTicks =
                instrument.optionType() == OptionType.PUT
                        ? Math.max(
                                underlyingRiskTicks,
                                scalePpmSquaredCeiling(
                                        markPriceTicks, maintenanceMarginRatePpm, factor))
                        : underlyingRiskTicks;
        long total =
                Math.addExact(
                        optionPremiumUnits(instrument, markPriceTicks, quantity),
                        optionPremiumUnits(instrument, riskTicks, quantity));
        if (instrument.optionType() == OptionType.PUT) {
            long strikeUnits =
                    optionPremiumUnits(instrument, instrument.strikePriceTicks(), quantity);
            long markUnits = optionPremiumUnits(instrument, markPriceTicks, quantity);
            if (markUnits <= strikeUnits) {
                return Math.min(total, strikeUnits);
            }
        }
        return total;
    }
}
