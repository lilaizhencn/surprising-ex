package com.surprising.aeron.service.product;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.support.math.*;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.product.api.ProductLine;

public final class OptionTradingRules implements ProductTradingRules {
    public ProductLine productLine() {
        return ProductLine.OPTION;
    }

    public ContractType contractType() {
        return ContractType.VANILLA_OPTION;
    }

    @Override
    public void validateLifecycleSettlementProductRule(
            CoreInstrument instrument, SettleInstrumentCommand command) {}

    public long premiumDeltaUnits(
            CoreInstrument instrument, CoreOrderSide side, long priceTicks, long quantitySteps) {
        requireInstrument(instrument);
        long premium = OptionContractMath.optionPremiumUnits(instrument, priceTicks, quantitySteps);
        return side == CoreOrderSide.BUY ? Math.negateExact(premium) : premium;
    }

    public long realizedPnlUnits(
            CoreInstrument instrument, long quantity, long entry, long execution) {
        requireInstrument(instrument);
        return 0;
    }

    @Override
    public long lifecycleSettlementCashDeltaUnits(
            CoreInstrument instrument, long quantity, long entry, long settlement) {
        requireInstrument(instrument);
        return Math.multiplyExact(
                OptionContractMath.optionSettlementCashUnits(instrument, settlement), quantity);
    }

    @Override
    public long reservationUnits(
            CoreInstrument instrument,
            Position position,
            ResolvedPlaceOrder order,
            long leverage,
            long pendingQuantitySteps) {
        long current = position == null ? 0 : position.signedQuantitySteps();
        long signedOrder =
                order.side() == CoreOrderSide.BUY
                        ? order.quantitySteps()
                        : Math.negateExact(order.quantitySteps());
        long currentAbs = Math.absExact(current);
        boolean opposite = current != 0 && Long.signum(current) != Long.signum(signedOrder);
        long closeSteps = opposite ? Math.min(currentAbs, order.quantitySteps()) : 0;
        long openSteps =
                order.reduceOnly() ? 0 : Math.subtractExact(order.quantitySteps(), closeSteps);
        long feeDebit = CoreContractMath.fragmentationSafeFeeDebit(instrument, order);
        if (order.side() == CoreOrderSide.BUY) {
            long premium =
                    OptionContractMath.optionPremiumUnits(
                            instrument, order.reservationPriceTicks(), order.quantitySteps());
            long releasedMargin =
                    position == null || closeSteps == 0
                            ? 0
                            : proportional(position.positionMarginUnits(), closeSteps, currentAbs);
            return Math.max(
                    1,
                    Math.max(
                            0,
                            Math.subtractExact(Math.addExact(premium, feeDebit), releasedMargin)));
        }
        if (openSteps == 0) return Math.max(1, feeDebit);
        long totalSellOrders = Math.addExact(pendingQuantitySteps, order.quantitySteps());
        long projectedSigned = Math.subtractExact(current, totalSellOrders);
        long projectedRisk = Math.max(0, Math.negateExact(projectedSigned));
        long projectedNotional =
                CoreContractMath.riskNotionalUnits(
                        instrument, projectedRisk, order.indexPriceTicks());
        var bracket = CoreContractMath.maintenanceRiskBracket(instrument, projectedNotional);
        long margin =
                OptionContractMath.optionSellOpenOrderMarginUnits(
                        instrument,
                        order.reservationPriceTicks(),
                        order.markPriceTicks(),
                        openSteps,
                        order.indexPriceTicks(),
                        order.forwardPriceTicks(),
                        bracket);
        return Math.max(1, Math.addExact(margin, feeDebit));
    }

    private static long proportional(long units, long part, long total) {
        return part == total ? units : Math.multiplyExact(units, part) / total;
    }

    public static long openingMarginForFill(
            CoreInstrument instrument,
            long projectedQuantitySteps,
            long signedFillSteps,
            long openSteps,
            MarkPrice riskMark) {
        if (openSteps == 0 || signedFillSteps > 0) return 0;
        long projectedNotional =
                CoreContractMath.riskNotionalUnits(
                        instrument,
                        Math.absExact(projectedQuantitySteps),
                        riskMark.indexPriceTicks());
        var bracket = CoreContractMath.maintenanceRiskBracket(instrument, projectedNotional);
        return CoreContractMath.openingMarginUnits(
                instrument,
                CoreOrderSide.SELL,
                riskMark.markPriceTicks(),
                openSteps,
                bracket.initialMarginRatePpm(),
                riskMark.indexPriceTicks(),
                riskMark.forwardPriceTicks(),
                bracket.optionMarginFactorPpm());
    }

    public static void requireRiskMark(MarkPrice riskMark) {
        if (riskMark == null
                || riskMark.indexPriceTicks() <= 0
                || riskMark.forwardPriceTicks() <= 0) {
            throw new CoreStateRejectedException(
                    "OPTION_RISK_PRICE_MISSING",
                    "option fill requires index and same-expiry forward prices");
        }
    }

    public static long premiumMarginFunding(
            CoreInstrument instrument,
            long premiumDelta,
            long openSteps,
            long marginIncrease,
            long fillPriceTicks) {
        return premiumDelta > 0 && openSteps > 0
                ? Math.min(
                        marginIncrease,
                        OptionContractMath.optionPremiumUnits(
                                instrument, fillPriceTicks, openSteps))
                : 0;
    }
}
