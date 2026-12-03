package com.surprising.instrument.api.model;


import com.surprising.instrument.api.model.InstrumentApiModels.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Instant;
import java.util.List;

public record InstrumentUpsertRequest(
        @Positive Integer instrumentId,
        @NotBlank String symbol,
        @NotNull InstrumentType instrumentType,
        @NotNull ContractType contractType,
        @Positive int baseAssetId,
        @Positive int quoteAssetId,
        @Positive int settleAssetId,
        @Positive long contractMultiplierPpm,
        @Positive int contractValueAssetId,
        @Positive long priceTickUnits,
        @Positive long quantityStepUnits,
        @Positive long minQuantitySteps,
        @Positive long maxQuantitySteps,
        @Positive long minNotionalUnits,
        @Positive long maxNotionalUnits,
        @Positive long notionalMultiplierUnits,
        int pricePrecision,
        int quantityPrecision,
        List<String> supportedOrderTypes,
        List<String> supportedTimeInForce,
        boolean postOnlyEnabled,
        boolean reduceOnlyEnabled,
        boolean marketOrderEnabled,
        @Positive long maxLeveragePpm,
        @Positive long initialMarginRatePpm,
        @Positive long maintenanceMarginRatePpm,
        long makerFeeRatePpm,
        long takerFeeRatePpm,
        @Positive long maxPositionNotionalUnits,
        @PositiveOrZero long userOpenInterestLimitRatePpm,
        @Positive long userOpenInterestLimitFloorUnits,
        int fundingIntervalHours,
        long interestRatePpm,
        long fundingRateCapPpm,
        long fundingRateFloorPpm,
        @Positive long impactNotionalUnits,
        int minValidIndexSources,
        Instant expiryTime,
        Instant deliveryTime,
        String underlyingInstrumentId,
        com.surprising.product.api.ProductLine underlyingProductLine,
        @Positive Long strikePriceUnits,
        OptionType optionType,
        OptionExerciseStyle optionExerciseStyle,
        ContractSettlementMethod settlementMethod,
        @NotNull InstrumentStatus status,
        Instant effectiveTime,
        List<RiskLimitBracket> riskLimitBrackets,
        List<IndexSourceConfig> indexSources) {
}
