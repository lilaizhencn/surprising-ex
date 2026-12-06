package com.surprising.aeron.service.product;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.support.math.CoreContractMath;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.product.api.ProductLine;
import java.util.Objects;

public interface ProductTradingRules {
    long reservationUnits(
            CoreInstrument instrument,
            Position position,
            ResolvedPlaceOrder order,
            long leverage,
            long pendingQuantitySteps);

    ProductLine productLine();

    ContractType contractType();

    default void validateLifecycleSettlement(
            CoreInstrument instrument, SettleInstrumentCommand command) {
        requireInstrument(instrument);
        CoreGuards.rejectIf(command == null, "settlement command is required");
        if (instrument.maintenance().mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.SETTLEMENT
                && !instrument.administrativeSettlement(command)) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "settlement differs from approved maintenance task");
        }
        validateLifecycleSettlementProductRule(instrument, command);
        if (command.settlementPriceTicks() <= 0) {
            throw new CoreStateRejectedException(
                    "INVALID_SETTLEMENT_PRICE", "delivery price must be positive");
        }
    }

    default void validateLifecycleSettlementProductRule(
            CoreInstrument instrument, SettleInstrumentCommand command) {
        throw new CoreStateRejectedException(
                "PRODUCT_LINE_UNSUPPORTED",
                "instrument settlement is unsupported for " + productLine());
    }

    default void requireInstrument(CoreInstrument instrument) {
        if (instrument.contractType() != contractType()
                || instrument.contractType().productLine() != productLine()) {
            throw new CoreStateRejectedException(
                    "PRODUCT_LINE_UNSUPPORTED",
                    "instrument does not belong to settlement kernel " + productLine());
        }
    }

    default long premiumDeltaUnits(
            CoreInstrument instrument, CoreOrderSide side, long priceTicks, long quantitySteps) {
        requireInstrument(instrument);
        return 0;
    }

    default long realizedPnlUnits(
            CoreInstrument instrument,
            long signedCloseSteps,
            long entryPriceTicks,
            long executionPriceTicks) {
        requireInstrument(instrument);
        throw new CoreStateRejectedException(
                "PRODUCT_LINE_UNSUPPORTED", "realized PnL is unsupported for " + productLine());
    }

    default long fundingDeltaUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long markPriceTicks,
            long fundingRatePpm) {
        requireInstrument(instrument);
        throw new CoreStateRejectedException(
                "PRODUCT_LINE_UNSUPPORTED", "funding is unsupported for " + productLine());
    }

    default long lifecycleSettlementCashDeltaUnits(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long settlementPriceTicks) {
        requireInstrument(instrument);
        throw new CoreStateRejectedException(
                "PRODUCT_LINE_UNSUPPORTED",
                "lifecycle settlement is unsupported for " + productLine());
    }

    static final ProductTradingRules SPOT = new Spot();
    static final ProductTradingRules LINEAR_PERPETUAL =
            new Perpetual(ContractType.LINEAR_PERPETUAL);
    static final ProductTradingRules INVERSE_PERPETUAL =
            new Perpetual(ContractType.INVERSE_PERPETUAL);
    static final ProductTradingRules LINEAR_DELIVERY = new Delivery(ContractType.LINEAR_DELIVERY);
    static final ProductTradingRules INVERSE_DELIVERY = new Delivery(ContractType.INVERSE_DELIVERY);
    static final ProductTradingRules OPTION = new OptionTradingRules();

    public static ProductTradingRules forInstrument(CoreInstrument instrument) {
        CoreGuards.rejectIf(instrument == null, "settlement instrument is required");
        ProductTradingRules kernel = forProductLine(instrument.contractType().productLine());
        kernel.requireInstrument(instrument);
        return kernel;
    }

    public static ProductTradingRules forProductLine(ProductLine productLine) {
        CoreGuards.rejectIf(productLine == null, "product line is required");
        return switch (productLine) {
            case SPOT -> SPOT;
            case LINEAR_PERPETUAL -> LINEAR_PERPETUAL;
            case INVERSE_PERPETUAL -> INVERSE_PERPETUAL;
            case LINEAR_DELIVERY -> LINEAR_DELIVERY;
            case INVERSE_DELIVERY -> INVERSE_DELIVERY;
            case OPTION -> OPTION;
        };
    }

    final class Spot implements ProductTradingRules {
        public ProductLine productLine() {
            return ProductLine.SPOT;
        }

        public ContractType contractType() {
            return ContractType.SPOT;
        }

        @Override
        public long reservationUnits(
                CoreInstrument instrument,
                Position position,
                ResolvedPlaceOrder order,
                long leverage,
                long pendingQuantitySteps) {
            if (order.side() == CoreOrderSide.SELL)
                return CoreContractMath.spotBaseUnits(instrument, order.quantitySteps());
            long notional =
                    CoreContractMath.spotQuoteUnits(
                            instrument, order.reservationPriceTicks(), order.quantitySteps());
            long feeDebit = CoreContractMath.fragmentationSafeFeeDebit(instrument, order);
            return Math.addExact(notional, feeDebit);
        }
    }

    abstract class AbstractFutures implements ProductTradingRules {
        protected final ContractType contractType;

        protected AbstractFutures(ContractType contractType) {
            this.contractType = Objects.requireNonNull(contractType, "contractType is required");
        }

        @Override
        public ProductLine productLine() {
            return contractType.productLine();
        }

        @Override
        public ContractType contractType() {
            return contractType;
        }

        @Override
        public long realizedPnlUnits(
                CoreInstrument instrument, long quantity, long entry, long execution) {
            requireInstrument(instrument);
            return CoreContractMath.pnlUnits(instrument, quantity, entry, execution);
        }

        @Override
        public long reservationUnits(
                CoreInstrument instrument,
                Position position,
                ResolvedPlaceOrder order,
                long leverage,
                long pendingQuantitySteps) {
            long current = position == null ? 0 : position.signedQuantitySteps();
            long openSteps = order.reduceOnly() ? 0 : order.quantitySteps();
            long projectedRisk = Math.addExact(Math.absExact(current), order.quantitySteps());
            long margin =
                    openingMargin(
                            instrument,
                            projectedRisk,
                            openSteps,
                            order.reservationPriceTicks(),
                            leverage);
            long feeDebit = CoreContractMath.fragmentationSafeFeeDebit(instrument, order);
            return Math.max(1, Math.addExact(margin, feeDebit));
        }

        private static long openingMargin(
                CoreInstrument instrument,
                long projectedQuantity,
                long openSteps,
                long priceTicks,
                long leveragePpm) {
            if (openSteps == 0) return 0;
            long projectedNotional =
                    CoreContractMath.riskNotionalUnits(
                            instrument, Math.absExact(projectedQuantity), priceTicks);
            var bracket = CoreContractMath.maintenanceRiskBracket(instrument, projectedNotional);
            long rate =
                    Math.max(
                            Math.max(
                                    instrument.initialMarginRatePpm(),
                                    bracket.initialMarginRatePpm()),
                            CoreContractMath.initialMarginRateFromLeverage(leveragePpm));
            return com.surprising.instrument.api.math.PerpetualContractMath.initialMarginUnits(
                    instrument.contractType(),
                    openSteps,
                    priceTicks,
                    instrument.notionalMultiplierUnits(),
                    instrument.priceTickUnits(),
                    instrument.settleScaleUnits(),
                    rate);
        }

        @Override
        public long lifecycleSettlementCashDeltaUnits(
                CoreInstrument instrument, long quantity, long entry, long settlement) {
            return realizedPnlUnits(instrument, quantity, entry, settlement);
        }
    }

    final class Perpetual extends AbstractFutures {
        public Perpetual(ContractType contractType) {
            super(contractType);
            CoreGuards.rejectIf(
                    contractType != ContractType.LINEAR_PERPETUAL
                            && contractType != ContractType.INVERSE_PERPETUAL,
                    "perpetual contract type is required");
        }

        @Override
        public void validateLifecycleSettlementProductRule(
                CoreInstrument instrument, SettleInstrumentCommand command) {
            if (!instrument.administrativeSettlement(command)) {
                throw new CoreStateRejectedException(
                        "PRODUCT_LINE_UNSUPPORTED",
                        "perpetual settlement requires an approved maintenance gate");
            }
        }

        @Override
        public long fundingDeltaUnits(
                CoreInstrument instrument, long quantity, long mark, long rate) {
            requireInstrument(instrument);
            return CoreContractMath.fundingDeltaUnits(instrument, quantity, mark, rate);
        }
    }

    final class Delivery extends AbstractFutures {
        public Delivery(ContractType contractType) {
            super(contractType);
            CoreGuards.rejectIf(
                    contractType != ContractType.LINEAR_DELIVERY
                            && contractType != ContractType.INVERSE_DELIVERY,
                    "delivery contract type is required");
        }

        @Override
        public void validateLifecycleSettlementProductRule(
                CoreInstrument instrument, SettleInstrumentCommand command) {}

        @Override
        public long lifecycleSettlementCashDeltaUnits(
                CoreInstrument instrument, long quantity, long entry, long settlement) {
            requireInstrument(instrument);
            return CoreContractMath.pnlUnits(instrument, quantity, entry, settlement);
        }
    }
}
