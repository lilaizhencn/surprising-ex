package com.surprising.instrument.api.model;


import com.surprising.instrument.api.model.InstrumentApiModels.*;
import java.time.Instant;
import java.util.List;

public record InstrumentResponse(
        int instrumentId,
        int baseAssetId, int quoteAssetId, int settleAssetId, int contractValueAssetId,
        String symbol,
        long changeId,
        InstrumentType instrumentType,
        ContractType contractType,
        String baseAsset,
        String quoteAsset,
        String settleAsset,
        long contractMultiplierPpm,
        String contractValueAsset,
        long priceTickUnits,
        long quantityStepUnits,
        long minQuantitySteps,
        long maxQuantitySteps,
        long minNotionalUnits,
        long maxNotionalUnits,
        long notionalMultiplierUnits,
        int pricePrecision,
        int quantityPrecision,
        List<String> supportedOrderTypes,
        List<String> supportedTimeInForce,
        boolean postOnlyEnabled,
        boolean reduceOnlyEnabled,
        boolean marketOrderEnabled,
        long maxLeveragePpm,
        long initialMarginRatePpm,
        long maintenanceMarginRatePpm,
        long makerFeeRatePpm,
        long takerFeeRatePpm,
        long maxPositionNotionalUnits,
        long userOpenInterestLimitRatePpm,
        long userOpenInterestLimitFloorUnits,
        int fundingIntervalHours,
        long interestRatePpm,
        long fundingRateCapPpm,
        long fundingRateFloorPpm,
        long impactNotionalUnits,
        int minValidIndexSources,
        Instant expiryTime,
        Instant deliveryTime,
        String underlyingInstrumentId,
        com.surprising.product.api.ProductLine underlyingProductLine,
        Long strikePriceUnits,
        OptionType optionType,
        OptionExerciseStyle optionExerciseStyle,
        ContractSettlementMethod settlementMethod,
        InstrumentStatus status,
        Instant effectiveTime,
        Instant createdAt,
        Instant updatedAt,
        List<RiskLimitBracket> riskLimitBrackets,
        List<IndexSourceConfig> indexSources,
        long lastChangeId) {

    public InstrumentResponse {
        if (instrumentId <= 0) throw new IllegalArgumentException("instrumentId must be positive");
        supportedOrderTypes = supportedOrderTypes == null ? List.of() : List.copyOf(supportedOrderTypes);
        supportedTimeInForce = supportedTimeInForce == null ? List.of() : List.copyOf(supportedTimeInForce);
        riskLimitBrackets = riskLimitBrackets == null ? List.of() : List.copyOf(riskLimitBrackets);
        indexSources = indexSources == null ? List.of() : List.copyOf(indexSources);
    }

    public InstrumentResponse(
        int instrumentId,
        int baseAssetId, int quoteAssetId, int settleAssetId, int contractValueAssetId,
        String symbol,
        long changeId,
        InstrumentType instrumentType,
        ContractType contractType,
        String baseAsset,
        String quoteAsset,
        String settleAsset,
        long contractMultiplierPpm,
        String contractValueAsset,
        long priceTickUnits,
        long quantityStepUnits,
        long minQuantitySteps,
        long maxQuantitySteps,
        long minNotionalUnits,
        long maxNotionalUnits,
        long notionalMultiplierUnits,
        int pricePrecision,
        int quantityPrecision,
        List<String> supportedOrderTypes,
        List<String> supportedTimeInForce,
        boolean postOnlyEnabled,
        boolean reduceOnlyEnabled,
        boolean marketOrderEnabled,
        long maxLeveragePpm,
        long initialMarginRatePpm,
        long maintenanceMarginRatePpm,
        long makerFeeRatePpm,
        long takerFeeRatePpm,
        long maxPositionNotionalUnits,
        long userOpenInterestLimitRatePpm,
        long userOpenInterestLimitFloorUnits,
        int fundingIntervalHours,
        long interestRatePpm,
        long fundingRateCapPpm,
        long fundingRateFloorPpm,
        long impactNotionalUnits,
        int minValidIndexSources,
        Instant expiryTime,
        Instant deliveryTime,
        String underlyingInstrumentId,
        com.surprising.product.api.ProductLine underlyingProductLine,
        Long strikePriceUnits,
        OptionType optionType,
        OptionExerciseStyle optionExerciseStyle,
        ContractSettlementMethod settlementMethod,
        InstrumentStatus status,
        Instant effectiveTime,
        Instant createdAt,
        Instant updatedAt,
        List<RiskLimitBracket> riskLimitBrackets,
        List<IndexSourceConfig> indexSources) {
        this(instrumentId, baseAssetId, quoteAssetId, settleAssetId, contractValueAssetId, symbol, changeId, instrumentType, contractType, baseAsset, quoteAsset, settleAsset, contractMultiplierPpm, contractValueAsset, priceTickUnits, quantityStepUnits, minQuantitySteps, maxQuantitySteps, minNotionalUnits, maxNotionalUnits, notionalMultiplierUnits, pricePrecision, quantityPrecision, supportedOrderTypes, supportedTimeInForce, postOnlyEnabled, reduceOnlyEnabled, marketOrderEnabled, maxLeveragePpm, initialMarginRatePpm, maintenanceMarginRatePpm, makerFeeRatePpm, takerFeeRatePpm, maxPositionNotionalUnits, userOpenInterestLimitRatePpm, userOpenInterestLimitFloorUnits, fundingIntervalHours, interestRatePpm, fundingRateCapPpm, fundingRateFloorPpm, impactNotionalUnits, minValidIndexSources, expiryTime, deliveryTime, underlyingInstrumentId, underlyingProductLine, strikePriceUnits, optionType, optionExerciseStyle, settlementMethod, status, effectiveTime, createdAt, updatedAt, riskLimitBrackets, indexSources, changeId);
    }

    /**
     * 校验非空并返回不可变合约快照（所有集合已在紧凑构造器中不可变复制，零拷贝复用）。
     */
    public static InstrumentResponse immutableCopy(InstrumentResponse value) {
        if (value == null) {
            throw new IllegalArgumentException("instrument snapshot is required");
        }
        return value;
    }
}
