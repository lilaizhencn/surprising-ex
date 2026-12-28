package com.surprising.aeron.support.math;

import static com.surprising.aeron.support.math.CoreArithmetic.*;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.instrument.api.math.PerpetualContractMath;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import java.math.BigInteger;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 交易 Core 使用的合约金额换算入口，按现货、期货和期权选择各自的数学口径。所有金额都以整数最小单位传递，计算本身不修改余额、订单或持仓。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CoreContractMath {
    private static final BigInteger PPM = BigInteger.valueOf(1_000_000L);
    private static final long LEVERAGE_RATE_NUMERATOR = 1_000_000_000_000L;

    public static long openingMarginUnits(
            CoreInstrument instrument,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long indexPriceTicks,
            long forwardPriceTicks) {
        if (quantitySteps <= 0 || instrument.contractType().isOption() && side == CoreOrderSide.BUY)
            return 0;
        if (instrument.contractType() == ContractType.SPOT)
            throw new IllegalArgumentException(
                    "unsupported contract type: " + instrument.contractType());
        CoreRiskLimitBracket bracket =
                riskBracket(
                        instrument,
                        riskNotionalUnits(
                                instrument,
                                quantitySteps,
                                instrument.contractType().isOption()
                                        ? indexPriceTicks
                                        : priceTicks));
        if (instrument.contractType().isOption())
            return openingMarginUnits(
                    instrument,
                    side,
                    priceTicks,
                    quantitySteps,
                    bracket.initialMarginRatePpm(),
                    indexPriceTicks,
                    forwardPriceTicks,
                    bracket.optionMarginFactorPpm());
        return PerpetualContractMath.initialMarginUnits(
                instrument.contractType(),
                quantitySteps,
                priceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits(),
                bracket.initialMarginRatePpm());
    }

    public static long initialMarginRateFromLeverage(long leveragePpm) {
        CoreGuards.rejectIf(leveragePpm <= 0, "leverage must be positive");
        return divideCeiling(LEVERAGE_RATE_NUMERATOR, leveragePpm);
    }

    public static long openingMarginUnits(
            CoreInstrument instrument,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long initialMarginRatePpm,
            long indexPriceTicks,
            long forwardPriceTicks) {
        return openingMarginUnits(
                instrument,
                side,
                priceTicks,
                quantitySteps,
                initialMarginRatePpm,
                indexPriceTicks,
                forwardPriceTicks,
                1_000_000L);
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
        if (quantitySteps <= 0) return 0;
        if (instrument.contractType().isOption()) {
            return OptionContractMath.openingMarginUnits(
                    instrument,
                    side,
                    priceTicks,
                    quantitySteps,
                    initialMarginRatePpm,
                    indexPriceTicks,
                    forwardPriceTicks,
                    optionMarginFactorPpm);
        }
        return PerpetualContractMath.initialMarginUnits(
                instrument.contractType(),
                quantitySteps,
                priceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits(),
                initialMarginRatePpm);
    }

    public static long maintenanceMarginUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks) {
        if (instrument.contractType() == ContractType.SPOT)
            throw new IllegalArgumentException(
                    "unsupported contract type: " + instrument.contractType());
        CoreRiskLimitBracket bracket =
                maintenanceRiskBracket(
                        instrument,
                        riskNotionalUnits(
                                instrument,
                                Math.absExact(signedQuantitySteps),
                                instrument.contractType().isOption()
                                        ? indexPriceTicks
                                        : markPriceTicks));
        long maintenanceMarginRatePpm = bracket.maintenanceMarginRatePpm();
        if (instrument.contractType().isOption()) {
            return OptionContractMath.maintenanceMarginUnits(
                    instrument,
                    signedQuantitySteps,
                    markPriceTicks,
                    indexPriceTicks,
                    forwardPriceTicks,
                    bracket,
                    maintenanceMarginRatePpm);
        }
        return PerpetualContractMath.maintenanceMarginUnits(
                instrument.contractType(),
                signedQuantitySteps,
                markPriceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits(),
                maintenanceMarginRatePpm);
    }

    public static CoreRiskLimitBracket riskBracket(CoreInstrument instrument, long notionalUnits) {
        CoreRiskLimitBracket bracket = maintenanceRiskBracket(instrument, notionalUnits);
        if (notionalUnits > bracket.notionalCapUnits()) {
            throw new CoreStateRejectedException(
                    "RISK_BRACKET_EXCEEDED", "position notional exceeds instrument risk brackets");
        }
        return bracket;
    }

    public static CoreRiskLimitBracket maintenanceRiskBracket(
            CoreInstrument instrument, long notionalUnits) {
        CoreGuards.rejectIf(notionalUnits < 0, "notional must not be negative");
        var brackets = instrument.riskLimitBrackets();
        for (CoreRiskLimitBracket bracket : brackets) {
            if (notionalUnits < bracket.notionalCapUnits()) return bracket;
        }
        return brackets.getLast();
    }

    public static long pnlUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long exitPriceTicks) {
        return PerpetualContractMath.unrealizedPnlUnits(
                instrument.contractType(),
                signedQuantitySteps,
                entryPriceTicks,
                exitPriceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits());
    }

    public static long feeDeltaUnits(
            CoreInstrument instrument, long priceTicks, long quantitySteps, long feeRatePpm) {
        return feeDeltaUnits(instrument, priceTicks, quantitySteps, feeRatePpm, 0L);
    }

    public static long feeDeltaUnits(
            CoreInstrument instrument,
            long priceTicks,
            long quantitySteps,
            long feeRatePpm,
            long indexPriceTicks) {
        if (feeRatePpm == 0) return 0;
        long absoluteRate = Math.absExact(feeRatePpm);
        long fee;
        if (instrument.contractType().isOption()) {
            if (indexPriceTicks > 0) {
                fee =
                        OptionContractMath.cappedOptionFeeUnits(
                                instrument,
                                indexPriceTicks,
                                priceTicks,
                                quantitySteps,
                                absoluteRate,
                                OptionContractMath.DEFAULT_OPTION_FEE_PREMIUM_CAP_PPM);
            } else {
                long premium =
                        OptionContractMath.optionPremiumUnits(
                                instrument, priceTicks, quantitySteps);
                long rawFee;
                try {
                    rawFee = divideCeiling(Math.multiplyExact(premium, absoluteRate), 1_000_000L);
                } catch (ArithmeticException overflow) {
                    rawFee = divideCeiling(big(premium).multiply(big(absoluteRate)), PPM);
                }
                long cap =
                        scalePpmCeiling(
                                premium, OptionContractMath.DEFAULT_OPTION_FEE_PREMIUM_CAP_PPM);
                fee = Math.min(rawFee, cap);
            }
            return feeRatePpm > 0 ? Math.negateExact(fee) : fee;
        }
        long notional =
                instrument.contractType() == ContractType.SPOT
                        ? spotQuoteUnits(instrument, priceTicks, quantitySteps)
                        : PerpetualContractMath.notionalUnits(
                                instrument.contractType(),
                                quantitySteps,
                                priceTicks,
                                instrument.notionalMultiplierUnits(),
                                instrument.priceTickUnits(),
                                instrument.settleScaleUnits());
        try {
            fee = divideCeiling(Math.multiplyExact(notional, absoluteRate), 1_000_000L);
        } catch (ArithmeticException overflow) {
            fee = divideCeiling(big(notional).multiply(big(absoluteRate)), PPM);
        }
        return feeRatePpm > 0 ? Math.negateExact(fee) : fee;
    }

    public static long notionalUnits(
            CoreInstrument instrument, long quantitySteps, long priceTicks) {
        if (quantitySteps <= 0) return 0;
        if (instrument.contractType() == ContractType.SPOT)
            return spotQuoteUnits(instrument, priceTicks, quantitySteps);
        if (instrument.contractType().isOption()) {
            return OptionContractMath.optionPremiumUnits(instrument, priceTicks, quantitySteps);
        }
        return PerpetualContractMath.notionalUnits(
                instrument.contractType(),
                quantitySteps,
                priceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits());
    }

    public static long spotBaseUnits(CoreInstrument instrument, long quantitySteps) {
        return Math.multiplyExact(quantitySteps, instrument.quantityStepUnits());
    }

    public static long spotQuoteUnits(
            CoreInstrument instrument, long priceTicks, long quantitySteps) {
        return Math.multiplyExact(
                Math.multiplyExact(priceTicks, quantitySteps),
                instrument.notionalMultiplierUnits());
    }

    public static long riskNotionalUnits(
            CoreInstrument instrument, long quantitySteps, long referencePriceTicks) {
        if (quantitySteps <= 0) return 0;
        if (instrument.isInverseOption()) {
            return OptionContractMath.inverseCoinNotionalUnits(instrument, quantitySteps);
        }
        return instrument.contractType().isOption()
                ? OptionContractMath.optionPremiumUnits(
                        instrument, referencePriceTicks, quantitySteps)
                : notionalUnits(instrument, quantitySteps, referencePriceTicks);
    }

    public static long fundingDeltaUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long markPriceTicks,
            long fundingRatePpm) {
        long notional =
                PerpetualContractMath.notionalUnits(
                        instrument.contractType(),
                        signedQuantitySteps,
                        markPriceTicks,
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        try {
            long numerator = Math.multiplyExact(notional, fundingRatePpm);
            numerator = Math.multiplyExact(numerator, Long.signum(signedQuantitySteps));
            return Math.negateExact(numerator / 1_000_000L);
        } catch (ArithmeticException overflow) {
            BigInteger signedPayment =
                    big(notional)
                            .multiply(big(fundingRatePpm))
                            .multiply(BigInteger.valueOf(Long.signum(signedQuantitySteps)))
                            .divide(PPM);
            return signedPayment.negate().longValueExact();
        }
    }

    public static long weightedEntryPrice(
            CoreInstrument instrument,
            long currentAbs,
            long currentPrice,
            long addedAbs,
            long addedPrice) {
        return instrument.contractType().isInverse()
                ? weightedInverseEntryPrice(currentAbs, currentPrice, addedAbs, addedPrice)
                : weightedLinearEntryPrice(currentAbs, currentPrice, addedAbs, addedPrice);
    }

    private static long weightedLinearEntryPrice(
            long currentAbs, long currentPrice, long addedAbs, long addedPrice) {
        try {
            long value =
                    Math.addExact(
                            Math.multiplyExact(currentAbs, currentPrice),
                            Math.multiplyExact(addedAbs, addedPrice));
            return value / Math.addExact(currentAbs, addedAbs);
        } catch (ArithmeticException overflow) {
            BigInteger value =
                    big(currentAbs)
                            .multiply(big(currentPrice))
                            .add(big(addedAbs).multiply(big(addedPrice)));
            return value.divide(big(Math.addExact(currentAbs, addedAbs))).longValueExact();
        }
    }

    private static long weightedInverseEntryPrice(
            long currentAbs, long currentPrice, long addedAbs, long addedPrice) {
        try {
            long numerator = Math.multiplyExact(Math.addExact(currentAbs, addedAbs), currentPrice);
            numerator = Math.multiplyExact(numerator, addedPrice);
            long denominator =
                    Math.addExact(
                            Math.multiplyExact(currentAbs, addedPrice),
                            Math.multiplyExact(addedAbs, currentPrice));
            return Math.max(1, divideRounded(numerator, denominator));
        } catch (ArithmeticException overflow) {
            BigInteger numerator =
                    big(Math.addExact(currentAbs, addedAbs))
                            .multiply(big(currentPrice))
                            .multiply(big(addedPrice));
            BigInteger denominator =
                    big(currentAbs)
                            .multiply(big(addedPrice))
                            .add(big(addedAbs).multiply(big(currentPrice)));
            return Math.max(1, divideRounded(numerator, denominator));
        }
    }

    public static long fragmentationSafeFeeDebit(
            CoreInstrument instrument, ResolvedPlaceOrder order) {
        long feePerStep =
                feeDeltaUnits(
                        instrument,
                        order.reservationPriceTicks(),
                        1,
                        order.takerFeeRatePpm(),
                        order.indexPriceTicks());
        long debitPerStep = Math.max(0, Math.negateExact(feePerStep));
        return Math.multiplyExact(debitPerStep, order.quantitySteps());
    }

    public static long openingMarginForFill(
            CoreInstrument instrument,
            long projectedQuantitySteps,
            long openSteps,
            long priceTicks,
            long leveragePpm) {
        if (openSteps <= 0) return 0;
        long projectedNotional =
                riskNotionalUnits(instrument, Math.absExact(projectedQuantitySteps), priceTicks);
        var bracket = maintenanceRiskBracket(instrument, projectedNotional);
        long leverageRate = initialMarginRateFromLeverage(leveragePpm);
        long effectiveRate =
                Math.max(
                        Math.max(instrument.initialMarginRatePpm(), bracket.initialMarginRatePpm()),
                        leverageRate);
        return PerpetualContractMath.initialMarginUnits(
                instrument.contractType(),
                openSteps,
                priceTicks,
                instrument.notionalMultiplierUnits(),
                instrument.priceTickUnits(),
                instrument.settleScaleUnits(),
                effectiveRate);
    }

    /**
     * 按风险限额阶梯计算分级强平减仓量：处于最低档（Tier 1）或期权合约时全额强平；处于更高档时减仓至低一档上限，
     * 同时兼容 U 本位与币本位反向合约的名义价值换算。
     */
    public static long partialLiquidationSteps(
            CoreInstrument instrument, long signedQuantitySteps, long markPriceTicks) {
        long absQty = Math.absExact(signedQuantitySteps);
        if (absQty <= 1 || markPriceTicks <= 0 || instrument.contractType().isOption()) {
            return absQty;
        }
        var brackets = instrument.riskLimitBrackets();
        if (brackets.size() <= 1) {
            return absQty;
        }
        long currentNotional =
                PerpetualContractMath.notionalUnits(
                        instrument.contractType(),
                        absQty,
                        markPriceTicks,
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        int currentIndex = brackets.size() - 1;
        for (int i = 0; i < brackets.size(); i++) {
            if (currentNotional < brackets.get(i).notionalCapUnits()) {
                currentIndex = i;
                break;
            }
        }
        if (currentIndex <= 0) {
            return absQty;
        }
        long lowerCap = brackets.get(currentIndex - 1).notionalCapUnits();
        if (lowerCap >= currentNotional) {
            return absQty;
        }
        long unitNotional =
                PerpetualContractMath.notionalPerStepUnits(
                        instrument.contractType(),
                        markPriceTicks,
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        if (unitNotional <= 0) {
            return absQty;
        }
        long targetSteps = lowerCap / unitNotional;
        if (targetSteps >= absQty) {
            return absQty;
        }
        return Math.max(1L, Math.subtractExact(absQty, targetSteps));
    }

    /**
     * 计算多档风险限额在当前名义价值下的连续累进速算扣除数（Maintenance Amount），
     * 消除跨档位时维持保证金的断崖跳变：D_0 = 0, D_i = D_{i-1} + C_{i-1} * (r_i - r_{i-1}) / 1_000_000。
     */
    public static long maintenanceMarginDeductionUnits(
            CoreInstrument instrument, long notionalUnits) {
        CoreGuards.rejectIf(notionalUnits < 0, "notional must not be negative");
        var brackets = instrument.riskLimitBrackets();
        if (brackets.size() <= 1) return 0;
        long deduction = 0;
        for (int i = 1; i < brackets.size(); i++) {
            CoreRiskLimitBracket previous = brackets.get(i - 1);
            if (notionalUnits < previous.notionalCapUnits()) {
                return deduction;
            }
            CoreRiskLimitBracket current = brackets.get(i);
            long rateDiff =
                    Math.max(
                            0L,
                            Math.subtractExact(
                                    current.maintenanceMarginRatePpm(),
                                    previous.maintenanceMarginRatePpm()));
            if (rateDiff > 0) {
                long stepDeduction =
                        big(previous.notionalCapUnits())
                                .multiply(big(rateDiff))
                                .divide(PPM)
                                .longValueExact();
                deduction = Math.addExact(deduction, stepDeduction);
            }
        }
        return deduction;
    }

    /** 带速算扣除数的连续累进维持保证金（跨档位无跳变，下界为 0）。 */
    public static long progressiveMaintenanceMarginUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks) {
        long flat =
                maintenanceMarginUnits(
                        instrument,
                        signedQuantitySteps,
                        markPriceTicks,
                        indexPriceTicks,
                        forwardPriceTicks);
        if (instrument.contractType().isOption()) return flat;
        long notional =
                riskNotionalUnits(instrument, Math.absExact(signedQuantitySteps), markPriceTicks);
        long deduction = maintenanceMarginDeductionUnits(instrument, notional);
        return Math.max(0L, Math.subtractExact(flat, deduction));
    }
}
