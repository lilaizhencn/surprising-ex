package com.surprising.instrument.provider.service;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentUpsertRequest;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.stereotype.Component;

/** 校验产品、资金、风险档位和指数源间的业务不变量；原始格式由入口负责。 */
@Component
public class InstrumentValidator {
    public void validate(InstrumentUpsertRequest request) {
        Guards.rejectIf(
                request.baseAssetId() == request.quoteAssetId(),
                "base and quote assets must differ");
        Guards.rejectIf(
                request.marketOrderEnabled() != request.supportedOrderTypes().contains("MARKET"),
                "marketOrderEnabled must match supportedOrderTypes MARKET");
        Guards.rejectIf(
                request.postOnlyEnabled() && !request.supportedOrderTypes().contains("LIMIT"),
                "postOnlyEnabled requires LIMIT");
        requireMarginRates(
                "instrument", request.initialMarginRatePpm(), request.maintenanceMarginRatePpm());
        Guards.rejectIf(
                request.maxLeveragePpm() < 1_000_000L,
                "maxLeveragePpm must be at least 1000000 (1x)");
        Guards.rejectIf(
                request.userOpenInterestLimitRatePpm() > 1_000_000L,
                "userOpenInterestLimitRatePpm must not exceed 1000000");
        validateProductContractPair(request.instrumentType(), request.contractType());
        requirePositive("contractMultiplierPpm", request.contractMultiplierPpm());
        requirePositive("priceTickUnits", request.priceTickUnits());
        requirePositive("quantityStepUnits", request.quantityStepUnits());
        requireRange("quantity steps", request.minQuantitySteps(), request.maxQuantitySteps());
        requireRange("notional units", request.minNotionalUnits(), request.maxNotionalUnits());
        requirePositive("notionalMultiplierUnits", request.notionalMultiplierUnits());
        requirePositive("maxLeveragePpm", request.maxLeveragePpm());
        requirePositive("initialMarginRatePpm", request.initialMarginRatePpm());
        requirePositive("maintenanceMarginRatePpm", request.maintenanceMarginRatePpm());
        requireFeeRate("makerFeeRatePpm", request.makerFeeRatePpm());
        requireFeeRate("takerFeeRatePpm", request.takerFeeRatePpm());
        requirePositive("maxPositionNotionalUnits", request.maxPositionNotionalUnits());
        requireNonNegative("userOpenInterestLimitRatePpm", request.userOpenInterestLimitRatePpm());
        requirePositive(
                "userOpenInterestLimitFloorUnits", request.userOpenInterestLimitFloorUnits());
        requirePositive("impactNotionalUnits", request.impactNotionalUnits());
        Guards.rejectIf(
                request.minValidIndexSources() <= 0, "minValidIndexSources must be positive");
        validateFundingRules(request);
        switch (request.instrumentType()) {
            case SPOT -> validateSpotRules(request);
            case PERPETUAL -> validatePerpetualRules(request);
            case DELIVERY -> validateDeliveryRules(request);
            case OPTION -> validateOptionRules(request);
        }
    }

    private void validateProductContractPair(
            InstrumentType instrumentType, ContractType contractType) {
        Guards.requireNonNull(instrumentType, "instrumentType is required");
        Guards.requireNonNull(contractType, "contractType is required");
        Guards.rejectIf(
                instrumentType == InstrumentType.SPOT && contractType != ContractType.SPOT,
                "SPOT instruments must use SPOT contractType");
        Guards.rejectIf(
                instrumentType == InstrumentType.PERPETUAL && !contractType.isPerpetual(),
                "PERPETUAL instruments must use a perpetual contractType");
        Guards.rejectIf(
                instrumentType == InstrumentType.DELIVERY && !contractType.isDelivery(),
                "DELIVERY instruments must use a delivery contractType");
        Guards.rejectIf(
                instrumentType == InstrumentType.OPTION && !contractType.isOption(),
                "OPTION instruments must use an option contractType");
    }

    private void validateSpotRules(InstrumentUpsertRequest request) {
        Guards.rejectIf(request.reduceOnlyEnabled(), "spot instruments cannot enable reduce-only");
        validateNonExpiringRules(request, "spot");
        Guards.rejectIf(
                request.riskLimitBrackets() != null && !request.riskLimitBrackets().isEmpty(),
                "spot instruments must not define risk limit brackets");
        if (request.indexSources() != null && !request.indexSources().isEmpty()) {
            validateIndexSources(
                    request.indexSources(),
                    request.minValidIndexSources(),
                    request.instrumentType() == InstrumentType.OPTION);
        }
    }

    private void validatePerpetualRules(InstrumentUpsertRequest request) {
        validateNonExpiringRules(request, "perpetual");
        validateDerivativeRules(request);
    }

    private void validateDeliveryRules(InstrumentUpsertRequest request) {
        validateExpiringRules(request, "DELIVERY");
        validateDerivativeRules(request);
        Guards.rejectIf(
                request.strikePriceUnits() != null
                        || request.optionType() != null
                        || request.optionExerciseStyle() != null,
                "delivery instruments must not define option metadata");
    }

    private void validateOptionRules(InstrumentUpsertRequest request) {
        validateExpiringRules(request, "OPTION");
        validateDerivativeRules(request);
        Guards.requireNonBlank(
                request.underlyingInstrumentId(),
                "option instruments require underlyingInstrumentId");
        Guards.rejectIf(
                request.underlyingProductLine() == null
                        || request.underlyingProductLine()
                                == com.surprising.product.api.ProductLine.OPTION,
                "option underlying requires an explicit non-option product line");
        requirePositive("strikePriceUnits", request.strikePriceUnits());
        Guards.rejectIf(
                request.strikePriceUnits() % request.priceTickUnits() != 0,
                "strikePriceUnits must align with priceTickUnits");
        Guards.requireNonNull(request.optionType(), "option instruments require optionType");
        Guards.requireNonNull(
                request.optionExerciseStyle(), "option instruments require optionExerciseStyle");
        for (var source : request.indexSources()) {
            if (!"OPTION_RISK_TICKER".equals(source.parser())
                    || source.websocketEnabled()
                            && !"OPTION_RISK_TICKER".equals(source.websocketParser())
                    || !source.quoteCurrency().equalsIgnoreCase(source.targetQuoteCurrency()))
                throw new IllegalArgumentException(
                        "option sources require OPTION_RISK_TICKER with premium, index and"
                                + " same-expiry forward in the contract quote currency");
        }
    }

    private void validateDerivativeRules(InstrumentUpsertRequest request) {
        validateBrackets(request.riskLimitBrackets());
        validateIndexSources(
                request.indexSources(),
                request.minValidIndexSources(),
                request.instrumentType() == InstrumentType.OPTION);
        for (var bracket : request.riskLimitBrackets()) {
            Guards.rejectIf(
                    bracket.maxLeveragePpm() > request.maxLeveragePpm(),
                    "risk bracket leverage exceeds instrument maximum");
        }
        Guards.rejectIf(
                request.riskLimitBrackets().getLast().notionalCapUnits()
                        < request.maxPositionNotionalUnits(),
                "risk brackets must cover maxPositionNotionalUnits");
    }

    private void validateExpiringRules(InstrumentUpsertRequest request, String name) {
        Guards.requireNonNull(request.expiryTime(), name + " instruments require expiryTime");
        Guards.requireNonNull(request.deliveryTime(), name + " instruments require deliveryTime");
        Guards.rejectIf(
                request.deliveryTime().isBefore(request.expiryTime()),
                "deliveryTime must be greater than or equal to expiryTime");
        Guards.requireNonNull(
                request.settlementMethod(), name + " instruments require settlementMethod");
    }

    private void validateNonExpiringRules(InstrumentUpsertRequest request, String name) {
        Guards.rejectIf(
                request.expiryTime() != null
                        || request.deliveryTime() != null
                        || request.settlementMethod() != null,
                () -> name + " instruments must not define expiry or settlement metadata");
        Guards.rejectIf(
                request.underlyingInstrumentId() != null || request.underlyingProductLine() != null,
                () -> name + " instruments must not define underlyingInstrumentId");
        Guards.rejectIf(
                request.strikePriceUnits() != null
                        || request.optionType() != null
                        || request.optionExerciseStyle() != null,
                () -> name + " instruments must not define option metadata");
    }

    private void validateFundingRules(InstrumentUpsertRequest request) {
        if (request.instrumentType() == InstrumentType.PERPETUAL) {
            if (request.fundingIntervalHours() <= 0
                    || request.fundingIntervalHours() > 24
                    || 24 % request.fundingIntervalHours() != 0) {
                throw new IllegalArgumentException(
                        "fundingIntervalHours must be one of 1, 2, 3, 4, 6, 8, 12, 24");
            }
            requireFeeRate("interestRatePpm", request.interestRatePpm());
            requireFeeRate("fundingRateCapPpm", request.fundingRateCapPpm());
            requireFeeRate("fundingRateFloorPpm", request.fundingRateFloorPpm());
            Guards.rejectIf(
                    request.fundingRateCapPpm() < request.fundingRateFloorPpm(),
                    "fundingRateCap must be greater than or equal to fundingRateFloor");
            return;
        }
        Guards.rejectIf(
                request.fundingIntervalHours() != 0
                        || request.interestRatePpm() != 0
                        || request.fundingRateCapPpm() != 0
                        || request.fundingRateFloorPpm() != 0,
                "non-perpetual instruments must not define funding settings");
    }

    private void validateBrackets(List<RiskLimitBracket> brackets) {
        Guards.rejectIf(Guards.isEmpty(brackets), "at least one risk limit bracket is required");
        long previousCap = 0L;
        int expected = 1;
        for (RiskLimitBracket bracket : brackets) {
            Guards.requireNonNull(bracket, "risk bracket must not be null");
            requireMarginRates(
                    "risk bracket",
                    bracket.initialMarginRatePpm(),
                    bracket.maintenanceMarginRatePpm());
            Guards.rejectIf(
                    bracket.maxLeveragePpm() < 1_000_000L,
                    "risk bracket leverage must be at least 1x");
            Guards.rejectIf(
                    bracket.bracketNo() != expected++,
                    "risk brackets must start at 1 and be contiguous");
            Guards.rejectIf(
                    bracket.notionalFloorUnits() < 0,
                    "risk bracket notionalFloor must be non-negative");
            requirePositive("risk bracket notionalCapUnits", bracket.notionalCapUnits());
            Guards.rejectIf(
                    bracket.notionalCapUnits() <= bracket.notionalFloorUnits(),
                    "risk bracket notionalCap must be greater than notionalFloor");
            Guards.rejectIf(
                    bracket.notionalFloorUnits() != previousCap,
                    "risk bracket notional ranges must be contiguous");
            requirePositive("risk bracket maxLeveragePpm", bracket.maxLeveragePpm());
            requirePositive("risk bracket initialMarginRatePpm", bracket.initialMarginRatePpm());
            requirePositive(
                    "risk bracket maintenanceMarginRatePpm", bracket.maintenanceMarginRatePpm());
            requirePositive("risk bracket optionMarginFactorPpm", bracket.optionMarginFactorPpm());
            Guards.rejectIf(
                    bracket.optionMarginFactorPpm() > 10_000_000L,
                    "risk bracket optionMarginFactorPpm exceeds limit");
            previousCap = bracket.notionalCapUnits();
        }
    }

    private void validateIndexSources(
            List<IndexSourceConfig> sources, int minValidSources, boolean option) {
        Guards.rejectIf(Guards.isEmpty(sources), "at least one index source is required");
        Set<String> names = new HashSet<>();
        int enabledCount = 0;
        for (IndexSourceConfig source : sources) {
            Guards.requireNonNull(source, "index source must not be null");
            Guards.rejectIf(
                    option != "OPTION_RISK_TICKER".equals(source.parser()),
                    "OPTION_RISK_TICKER is required exclusively for option sources");
            Guards.rejectIf(
                    !names.add(source.source().trim().toUpperCase(java.util.Locale.ROOT)),
                    () -> "duplicate index source: " + source.source());
            if (source.enabled()) {
                enabledCount++;
            }
            requirePositive("index source weightPpm", source.weightPpm());
            Guards.rejectIf(
                    source.fallbackWeightMultiplierPpm() < 0
                            || source.fallbackWeightMultiplierPpm() > 1_000_000L,
                    "index source fallbackWeightMultiplierPpm must be in [0,1000000]");
        }
        Guards.rejectIf(
                enabledCount < minValidSources,
                "enabled index sources must be >= minValidIndexSources");
    }

    private void requireMarginRates(String name, long initial, long maintenance) {
        Guards.rejectIf(
                initial <= 0 || initial > 1_000_000 || maintenance <= 0 || maintenance > initial,
                () ->
                        name
                                + " requires 0 < maintenanceMarginRatePpm <= initialMarginRatePpm"
                                + " <= 1000000");
    }

    private void requireRange(String name, long min, long max) {
        requirePositive("min " + name, min);
        requirePositive("max " + name, max);
        Guards.rejectIf(
                max < min, () -> "max " + name + " must be greater than or equal to min " + name);
    }

    private void requirePositive(String name, long value) {
        Guards.rejectIf(value <= 0, name + " must be positive");
    }

    private void requirePositive(String name, Long value) {
        Guards.rejectIf(value == null || value <= 0, name + " must be positive");
    }

    private void requireNonNegative(String name, long value) {
        Guards.rejectIf(value < 0, name + " must be non-negative");
    }

    private void requireFeeRate(String name, long value) {
        Guards.rejectIf(
                value < -1_000_000L || value > 1_000_000L, name + " must be within +/- 100%");
    }
}
