package com.surprising.aeron.service.instrument;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Objects;
import lombok.Getter;
import lombok.experimental.Accessors;

/**
 * 单个标的的身份与配置外壳。整数身份固定，配置和维护状态以两个 volatile 引用分别发布。业务转换保留外壳供已有订单引用，更新时换不可变配置。volatile
 * 只保证各引用可见，不把两项变更合成原子事务。
 */
@Accessors(fluent = true, chain = false)
public final class CoreInstrument {
    @Getter private final String instrumentId;
    @Getter private final int instrumentIdValue;
    @Getter private volatile Configuration configuration;
    @Getter private volatile CoreInstrumentMaintenance maintenance;

    public CoreInstrument(
            String instrumentId,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks,
            CoreInstrumentMaintenance maintenance) {
        this(
                instrumentId,
                contractType,
                baseAsset,
                quoteAsset,
                settleAsset,
                notionalMultiplierUnits,
                priceTickUnits,
                settleScaleUnits,
                riskLimits,
                makerFeeRatePpm,
                takerFeeRatePpm,
                expiryEpochMillis,
                optionType,
                strikePriceTicks,
                maintenance,
                InstrumentStatus.TRADING,
                true,
                true,
                true,
                0b11,
                0b1111);
    }

    public CoreInstrument(
            String instrumentId,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks,
            CoreInstrumentMaintenance maintenance,
            InstrumentStatus instrumentStatus,
            boolean marketOrderEnabled,
            boolean postOnlyEnabled,
            boolean reduceOnlyEnabled,
            int supportedOrderTypeMask,
            int supportedTimeInForceMask) {
        this(
                instrumentId,
                contractType,
                baseAsset,
                quoteAsset,
                settleAsset,
                notionalMultiplierUnits,
                priceTickUnits,
                settleScaleUnits,
                riskLimits,
                makerFeeRatePpm,
                takerFeeRatePpm,
                expiryEpochMillis,
                optionType,
                strikePriceTicks,
                maintenance,
                instrumentStatus,
                marketOrderEnabled,
                postOnlyEnabled,
                reduceOnlyEnabled,
                supportedOrderTypeMask,
                supportedTimeInForceMask,
                1L);
    }

    public CoreInstrument(
            String instrumentId,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks,
            CoreInstrumentMaintenance maintenance,
            InstrumentStatus instrumentStatus,
            boolean marketOrderEnabled,
            boolean postOnlyEnabled,
            boolean reduceOnlyEnabled,
            int supportedOrderTypeMask,
            int supportedTimeInForceMask,
            long quantityStepUnits) {
        this(
                instrumentId,
                contractType,
                baseAsset,
                quoteAsset,
                settleAsset,
                notionalMultiplierUnits,
                priceTickUnits,
                settleScaleUnits,
                riskLimits,
                makerFeeRatePpm,
                takerFeeRatePpm,
                expiryEpochMillis,
                optionType,
                strikePriceTicks,
                maintenance,
                instrumentStatus,
                marketOrderEnabled,
                postOnlyEnabled,
                reduceOnlyEnabled,
                supportedOrderTypeMask,
                supportedTimeInForceMask,
                quantityStepUnits,
                contractType == ContractType.SPOT ? null : CoreOrderProtection.initial());
    }

    public CoreInstrument(
            String instrumentId,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks,
            CoreInstrumentMaintenance maintenance,
            InstrumentStatus instrumentStatus,
            boolean marketOrderEnabled,
            boolean postOnlyEnabled,
            boolean reduceOnlyEnabled,
            int supportedOrderTypeMask,
            int supportedTimeInForceMask,
            long quantityStepUnits,
            CoreOrderProtection orderProtection) {
        this.instrumentIdValue = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        this.instrumentId = instrumentId;
        this.configuration =
                new Configuration(
                        Objects.requireNonNull(contractType, "contractType"),
                        AssetBalance.normalizeAsset(baseAsset),
                        AssetBalance.normalizeAsset(quoteAsset),
                        AssetBalance.normalizeAsset(settleAsset),
                        notionalMultiplierUnits,
                        priceTickUnits,
                        settleScaleUnits,
                        riskLimits,
                        makerFeeRatePpm,
                        takerFeeRatePpm,
                        expiryEpochMillis,
                        optionType,
                        strikePriceTicks,
                        Objects.requireNonNull(instrumentStatus, "instrumentStatus"),
                        marketOrderEnabled,
                        postOnlyEnabled,
                        reduceOnlyEnabled,
                        supportedOrderTypeMask,
                        supportedTimeInForceMask,
                        quantityStepUnits,
                        orderProtection);
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
        validate();
    }

    public CoreInstrument(
            String instrumentId,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks) {
        this(
                instrumentId,
                contractType,
                baseAsset,
                quoteAsset,
                settleAsset,
                notionalMultiplierUnits,
                priceTickUnits,
                settleScaleUnits,
                riskLimits,
                makerFeeRatePpm,
                takerFeeRatePpm,
                expiryEpochMillis,
                optionType,
                strikePriceTicks,
                CoreInstrumentMaintenance.TRADING);
    }

    public CoreInstrument captureForQuery() {
        return new CoreInstrument(instrumentId, configuration, maintenance);
    }

    private CoreInstrument(
            String instrumentId,
            Configuration configuration,
            CoreInstrumentMaintenance maintenance) {
        this.instrumentId = instrumentId;
        this.instrumentIdValue = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        this.configuration = configuration;
        this.maintenance = maintenance;
    }

    public void updateConfiguration(CoreInstrument updated) {
        CoreGuards.rejectIf(
                updated == null || instrumentIdValue != updated.instrumentIdValue,
                "instrument instrumentId mismatch");
        this.configuration = updated.configuration;
    }

    public ContractType contractType() {
        return configuration.contractType();
    }

    public String baseAsset() {
        return configuration.baseAsset();
    }

    public String quoteAsset() {
        return configuration.quoteAsset();
    }

    public String settleAsset() {
        return configuration.settleAsset();
    }

    /** 币本位（反向）期权：结算资产与标的资产相同且不同于计价资产（如 BTC-USD 合约以 BTC 结算）。 */
    public boolean isInverseOption() {
        return contractType().isOption()
                && settleAsset() != null
                && baseAsset() != null
                && settleAsset().equalsIgnoreCase(baseAsset())
                && !settleAsset().equalsIgnoreCase(quoteAsset());
    }

    public long notionalMultiplierUnits() {
        return configuration.notionalMultiplierUnits();
    }

    public long priceTickUnits() {
        return configuration.priceTickUnits();
    }

    public CoreOrderProtection orderProtection() {
        return configuration.orderProtection();
    }

    public long quantityStepUnits() {
        return configuration.quantityStepUnits();
    }

    public long settleScaleUnits() {
        return configuration.settleScaleUnits();
    }

    public CoreInstrumentRiskLimits riskLimits() {
        return configuration.riskLimits();
    }

    public long initialMarginRatePpm() {
        return configuration.riskLimits().initialMarginRatePpm();
    }

    public long makerFeeRatePpm() {
        return configuration.makerFeeRatePpm();
    }

    public long takerFeeRatePpm() {
        return configuration.takerFeeRatePpm();
    }

    public long expiryEpochMillis() {
        return configuration.expiryEpochMillis();
    }

    public OptionType optionType() {
        return configuration.optionType();
    }

    public long strikePriceTicks() {
        return configuration.strikePriceTicks();
    }

    public long maxLeveragePpm() {
        return configuration.riskLimits().maxLeveragePpm();
    }

    public long maxPositionNotionalUnits() {
        return configuration.riskLimits().maxPositionNotionalUnits();
    }

    public long userOpenInterestLimitRatePpm() {
        return configuration.riskLimits().userOpenInterestLimitRatePpm();
    }

    public long userOpenInterestLimitFloorUnits() {
        return configuration.riskLimits().userOpenInterestLimitFloorUnits();
    }

    public boolean usesOpenInterestForUserLimit() {
        Configuration current = configuration;
        return current.contractType() != ContractType.SPOT
                && current.riskLimits().userOpenInterestLimitRatePpm() != 0
                && current.riskLimits().userOpenInterestLimitFloorUnits()
                        < current.riskLimits().maxPositionNotionalUnits();
    }

    public List<CoreRiskLimitBracket> riskLimitBrackets() {
        return configuration.riskLimits().riskLimitBrackets();
    }

    public InstrumentStatus instrumentStatus() {
        return configuration.instrumentStatus();
    }

    public boolean marketOrderEnabled() {
        return configuration.marketOrderEnabled();
    }

    public boolean postOnlyEnabled() {
        return configuration.postOnlyEnabled();
    }

    public boolean reduceOnlyEnabled() {
        return configuration.reduceOnlyEnabled();
    }

    public int supportedOrderTypeMask() {
        return configuration.supportedOrderTypeMask();
    }

    public int supportedTimeInForceMask() {
        return configuration.supportedTimeInForceMask();
    }

    public void updateMaintenance(CoreInstrumentMaintenance maintenance) {
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
    }

    public void requireTrading(boolean reduceOnly) {
        InstrumentStatus status = instrumentStatus();
        if (status != InstrumentStatus.TRADING
                && !(status == InstrumentStatus.SETTLING && reduceOnly)) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_TRADING", "instrument status does not allow this order");
        }
        if (reduceOnly && contractType().productLine() == ProductLine.SPOT) {
            throw new CoreStateRejectedException(
                    "PRODUCT_LINE_UNSUPPORTED", "spot assets do not support reduce-only orders");
        }
        var mode = maintenance().mode();
        if (mode
                        != com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.TRADING
                && !(mode
                                == com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreInstrumentMaintenance.Mode.REDUCE_ONLY
                        && reduceOnly)) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_TRADING", "instrument is under maintenance");
        }
        if (reduceOnly && !reduceOnlyEnabled()) {
            throw new CoreStateRejectedException(
                    "REDUCE_ONLY_DISABLED", "reduce-only orders are disabled");
        }
    }

    public void requireOrderEnabled(com.surprising.aeron.protocol.PlaceOrderCommand command) {
        requireOrderEnabled(
                command.orderType(),
                command.timeInForce(),
                command.postOnly(),
                command.reduceOnly());
    }

    public void requireOrderEnabled(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType orderType,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreTimeInForce timeInForce,
            boolean postOnly,
            boolean reduceOnly) {
        requireTrading(reduceOnly);
        int orderTypeBit = 1 << (orderType.wireCode() - 1);
        int timeInForceBit = 1 << (timeInForce.wireCode() - 1);
        if ((supportedOrderTypeMask() & orderTypeBit) == 0) {
            throw new CoreStateRejectedException(
                    "ORDER_TYPE_DISABLED", "order type is not enabled");
        }
        if ((supportedTimeInForceMask() & timeInForceBit) == 0) {
            throw new CoreStateRejectedException(
                    "TIME_IN_FORCE_DISABLED", "time in force is not enabled");
        }
        if (orderType == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType.MARKET
                && !marketOrderEnabled()) {
            throw new CoreStateRejectedException(
                    "MARKET_ORDER_DISABLED", "market orders are disabled");
        }
        if (postOnly && !postOnlyEnabled()) {
            throw new CoreStateRejectedException(
                    "POST_ONLY_DISABLED", "post-only orders are disabled");
        }
    }

    public boolean administrativeSettlement(
            com.surprising.aeron.protocol.CoreProtocolModels.SettleInstrumentCommand command) {
        var maintenance = maintenance();
        return maintenance.mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.SETTLEMENT
                && maintenance.taskId() == command.settlementId()
                && maintenance.settlementPriceTicks() == command.settlementPriceTicks();
    }

    private void validate() {
        Configuration configuration = this.configuration;
        if (configuration.baseAsset().equals(configuration.quoteAsset())) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "base and quote assets must differ");
        }
        if (configuration.notionalMultiplierUnits() <= 0
                || configuration.priceTickUnits() <= 0
                || configuration.quantityStepUnits() <= 0
                || configuration.settleScaleUnits() <= 0
                || configuration.instrumentStatus() == null
                || configuration.supportedOrderTypeMask() <= 0
                || (configuration.supportedOrderTypeMask() & ~0b11) != 0
                || configuration.supportedTimeInForceMask() <= 0
                || (configuration.supportedTimeInForceMask() & ~0b1111) != 0) {
            throw new IllegalArgumentException("invalid instrument");
        }
        CoreGuards.rejectIf(
                configuration.contractType().isDelivery() && configuration.expiryEpochMillis() <= 0,
                "delivery instrument requires expiry time");
        if (configuration.contractType().isOption()) {
            if (configuration.expiryEpochMillis() <= 0
                    || configuration.optionType() == null
                    || configuration.strikePriceTicks() <= 0) {
                throw new IllegalArgumentException(
                        "option instrument requires expiry, type, and strike");
            }
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof CoreInstrument that)) return false;
        return instrumentId.equals(that.instrumentId)
                && configuration.equals(that.configuration)
                && maintenance.equals(that.maintenance);
    }

    @Override
    public int hashCode() {
        return Objects.hash(instrumentId, configuration);
    }

    @Override
    public String toString() {
        Configuration current = configuration;
        return "CoreInstrument[instrumentId="
                + instrumentId
                + ", contractType="
                + current.contractType()
                + ", baseAsset="
                + current.baseAsset()
                + ", quoteAsset="
                + current.quoteAsset()
                + ", settleAsset="
                + current.settleAsset()
                + ", maintenance="
                + maintenance
                + ']';
    }

    public static CoreInstrument from(ProductLine productLine, RegisterInstrumentCommand command) {
        ContractType contractType = ContractType.valueOf(productLine.contractTypeCode());
        OptionType optionType = null;
        if (contractType.isOption()) {
            if (command.optionTypeCode() < 0
                    || command.optionTypeCode() >= OptionType.values().length) {
                throw new CoreStateRejectedException(
                        "INVALID_OPTION_TYPE", "option type code is unknown");
            }
            optionType = OptionType.values()[command.optionTypeCode()];
        }
        return new CoreInstrument(
                command.instrumentId(),
                contractType,
                command.baseAsset(),
                command.quoteAsset(),
                command.settleAsset(),
                command.notionalMultiplierUnits(),
                command.priceTickUnits(),
                command.settleScaleUnits(),
                command.riskLimits(),
                command.makerFeeRatePpm(),
                command.takerFeeRatePpm(),
                command.expiryEpochMillis(),
                optionType,
                command.strikePriceTicks(),
                CoreInstrumentMaintenance.TRADING,
                InstrumentStatus.values()[command.instrumentStatusCode()],
                command.marketOrderEnabled(),
                command.postOnlyEnabled(),
                command.reduceOnlyEnabled(),
                command.supportedOrderTypeMask(),
                command.supportedTimeInForceMask(),
                command.quantityStepUnits(),
                command.orderProtection());
    }

    /** 一整版不可变的合约、费率、风险及订单开关配置。 */
    public record Configuration(
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScaleUnits,
            CoreInstrumentRiskLimits riskLimits,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long expiryEpochMillis,
            OptionType optionType,
            long strikePriceTicks,
            InstrumentStatus instrumentStatus,
            boolean marketOrderEnabled,
            boolean postOnlyEnabled,
            boolean reduceOnlyEnabled,
            int supportedOrderTypeMask,
            int supportedTimeInForceMask,
            long quantityStepUnits,
            CoreOrderProtection orderProtection) {
        public Configuration {
            Objects.requireNonNull(contractType, "contractType");
            orderProtection =
                    contractType == ContractType.SPOT
                            ? null
                            : Objects.requireNonNull(orderProtection, "orderProtection");
            CoreGuards.rejectIf(
                    (contractType == ContractType.SPOT) != (riskLimits == null),
                    "risk limits are required only for derivative instruments");
            if (riskLimits != null) riskLimits = riskLimits.forProduct(contractType.productLine());
            if (contractType != ContractType.SPOT) quantityStepUnits = 1;
            boolean inverseOption =
                    contractType.isOption()
                            && settleAsset != null
                            && baseAsset != null
                            && settleAsset.equalsIgnoreCase(baseAsset)
                            && !settleAsset.equalsIgnoreCase(quoteAsset);
            if (!contractType.isInverse() && !inverseOption) {
                priceTickUnits = 1;
                settleScaleUnits = 1;
            }
            if (!contractType.isDelivery() && !contractType.isOption()) expiryEpochMillis = 0;
            if (!contractType.isOption()) {
                optionType = null;
                strikePriceTicks = 0;
            }
            Objects.requireNonNull(instrumentStatus, "instrumentStatus");
        }
    }
}
