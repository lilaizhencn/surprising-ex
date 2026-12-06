package com.surprising.instrument.api.model;

import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class InstrumentApiModels {
    private InstrumentApiModels() {}

    public enum ContractSettlementMethod {
        CASH,
        PHYSICAL
    }

    public enum ContractType {
        SPOT,
        LINEAR_PERPETUAL,
        INVERSE_PERPETUAL,
        LINEAR_DELIVERY,
        INVERSE_DELIVERY,
        VANILLA_OPTION;

        public boolean isPerpetual() {
            return this == LINEAR_PERPETUAL || this == INVERSE_PERPETUAL;
        }

        public boolean isDelivery() {
            return this == LINEAR_DELIVERY || this == INVERSE_DELIVERY;
        }

        public boolean isOption() {
            return this == VANILLA_OPTION;
        }

        public boolean isLinear() {
            return this == LINEAR_PERPETUAL || this == LINEAR_DELIVERY || this == VANILLA_OPTION;
        }

        public boolean isInverse() {
            return this == INVERSE_PERPETUAL || this == INVERSE_DELIVERY;
        }

        public ProductLine productLine() {
            return switch (this) {
                case SPOT -> ProductLine.SPOT;
                case LINEAR_PERPETUAL -> ProductLine.LINEAR_PERPETUAL;
                case INVERSE_PERPETUAL -> ProductLine.INVERSE_PERPETUAL;
                case LINEAR_DELIVERY -> ProductLine.LINEAR_DELIVERY;
                case INVERSE_DELIVERY -> ProductLine.INVERSE_DELIVERY;
                case VANILLA_OPTION -> ProductLine.OPTION;
            };
        }

        public boolean usesPriceQuantityNotional() {
            return this == SPOT
                    || this == LINEAR_PERPETUAL
                    || this == LINEAR_DELIVERY
                    || this == VANILLA_OPTION;
        }
    }

    public record DeliverySettlementEvent(
            String instrumentId,
            long changeId,
            ContractType contractType,
            long settlementPriceTicks,
            Instant expiryTime,
            Instant deliveryTime,
            ContractSettlementMethod settlementMethod,
            InstrumentStatus status,
            Instant eventTime,
            InstrumentResponse instrument) {
        public DeliverySettlementEvent {
            com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
            if (instrumentId == null
                    || instrumentId.isBlank()
                    || changeId <= 0L
                    || settlementPriceTicks <= 0L
                    || contractType == null
                    || !contractType.isDelivery()
                    || status != InstrumentStatus.CLOSED
                    || settlementMethod != ContractSettlementMethod.CASH
                    || eventTime == null) {
                throw new IllegalArgumentException("交割事件必须携带有效合约和结算价");
            }
            if (instrument != null
                    && (!instrumentId.equals(Integer.toString(instrument.instrumentId()))
                            || changeId != instrument.changeId()
                            || contractType != instrument.contractType()
                            || instrument.status() != InstrumentStatus.CLOSED)) {
                throw new IllegalArgumentException("交割事件中的合约快照与事件不一致");
            }
        }
    }

    public record IndexSourceConfig(
            String source,
            boolean enabled,
            String baseUrl,
            String path,
            String sourceSymbol,
            String parser,
            String quoteCurrency,
            String targetQuoteCurrency,
            String conversionBaseUrl,
            String conversionPath,
            String conversionParser,
            String conversionMode,
            String conversionOperation,
            long fallbackWeightMultiplierPpm,
            boolean websocketEnabled,
            String websocketUrl,
            String websocketSubscribeMessage,
            String websocketParser,
            long weightPpm) {}

    /** 合约变更审计记录视图。 */
    public record InstrumentChangeEntry(
            String changeId,
            String operatorId,
            String reason,
            String changedAt,
            String beforeValues,
            String afterValues) {}

    public record InstrumentEvent(
            int instrumentId,
            String symbol,
            long changeId,
            InstrumentStatus status,
            InstrumentEventType eventType,
            Instant eventTime,
            InstrumentResponse snapshot,
            ProductLine productLine,
            long sequence,
            java.util.Map<String, Long> assetScales) {
        public InstrumentEvent(
                int instrumentId,
                String symbol,
                long changeId,
                InstrumentStatus status,
                InstrumentEventType eventType,
                Instant eventTime,
                InstrumentResponse snapshot,
                ProductLine productLine,
                long sequence) {
            this(
                    instrumentId,
                    symbol,
                    changeId,
                    status,
                    eventType,
                    eventTime,
                    snapshot,
                    productLine,
                    sequence,
                    java.util.Map.of());
        }

        public InstrumentEvent {
            assetScales =
                    assetScales == null ? java.util.Map.of() : java.util.Map.copyOf(assetScales);
            if (instrumentId <= 0)
                throw new IllegalArgumentException("instrumentId must be positive");
            if (productLine == null) {
                throw new IllegalArgumentException("productLine is required");
            }
            if (sequence <= 0L) {
                throw new IllegalArgumentException("sequence must be positive");
            }
        }
    }

    public enum InstrumentEventType {
        UPSERTED,
        STATUS_CHANGED
    }

    public enum InstrumentLifecycleDrainComponent {
        ORDER,
        ACCOUNT
    }

    public record InstrumentLifecycleDrainEvent(
            int schemaVersion,
            String instrumentId,
            long instrumentChangeId,
            ProductLine productLine,
            InstrumentLifecycleDrainComponent component,
            Instant readyAt) {
        public static final int CURRENT_SCHEMA_VERSION = 1;

        public InstrumentLifecycleDrainEvent {
            com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
            if (schemaVersion != CURRENT_SCHEMA_VERSION) {
                throw new IllegalArgumentException("不支持的生命周期清理事件版本: " + schemaVersion);
            }
            if (instrumentId == null
                    || instrumentId.isBlank()
                    || instrumentChangeId <= 0
                    || productLine == null
                    || component == null
                    || readyAt == null) {
                throw new IllegalArgumentException("生命周期清理事件字段不完整");
            }
        }
    }

    public record InstrumentQueryResponse(
            int count,
            List<InstrumentResponse> instruments,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public InstrumentQueryResponse(int count, List<InstrumentResponse> instruments) {
            this(count, instruments, null, false, null, count);
        }
    }

    /** Instrument 启动初始化和缓存重建使用的完整快照。 */
    public record InstrumentSnapshotResponse(
            ProductLine productLine,
            long snapshotSequence,
            List<InstrumentResponse> instruments,
            Map<String, Long> assetScales) {
        public InstrumentSnapshotResponse {
            if (productLine == null) {
                throw new IllegalArgumentException("productLine is required");
            }
            instruments =
                    instruments == null
                            ? List.of()
                            : instruments.stream().map(InstrumentResponse::immutableCopy).toList();
            assetScales = assetScales == null ? Map.of() : Map.copyOf(assetScales);
        }

        public InstrumentSnapshotResponse(
                ProductLine productLine,
                long snapshotSequence,
                List<InstrumentResponse> instruments) {
            this(productLine, snapshotSequence, instruments, Map.of());
        }
    }

    public enum InstrumentStatus {
        PRE_TRADING,
        TRADING,
        HALT,
        SETTLING,
        CLOSED,
        DRAFT;

        public boolean visible() {
            return this == PRE_TRADING || this == TRADING || this == HALT;
        }
    }

    /**
     * Read-only units for decoding a committed trade; never an executable instrument specification.
     */
    public record InstrumentTradeEncoding(
            long priceTickUnits,
            long quantityStepUnits,
            long baseScaleUnits,
            long quoteScaleUnits) {
        public InstrumentTradeEncoding {
            if (priceTickUnits <= 0
                    || quantityStepUnits <= 0
                    || baseScaleUnits <= 0
                    || quoteScaleUnits <= 0)
                throw new IllegalArgumentException("invalid trade encoding");
        }
    }

    public enum InstrumentType {
        SPOT,
        PERPETUAL,
        DELIVERY,
        OPTION;

        public boolean isDerivative() {
            return this != SPOT;
        }
    }

    public record OptionExerciseEvent(
            String instrumentId,
            long changeId,
            String underlyingInstrumentId,
            com.surprising.product.api.ProductLine underlyingProductLine,
            long strikePriceUnits,
            long underlyingSettlementPriceUnits,
            long cashSettlementUnitsPerContract,
            OptionType optionType,
            OptionExerciseStyle optionExerciseStyle,
            Instant expiryTime,
            Instant deliveryTime,
            ContractSettlementMethod settlementMethod,
            InstrumentStatus status,
            Instant eventTime,
            InstrumentResponse instrument) {
        public OptionExerciseEvent {
            com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
            com.surprising.product.api.utils.InstrumentIds.parse(underlyingInstrumentId);
            if (underlyingProductLine == null
                    || underlyingProductLine == com.surprising.product.api.ProductLine.OPTION)
                throw new IllegalArgumentException("invalid underlying product line");
            if (instrumentId == null
                    || instrumentId.isBlank()
                    || changeId <= 0L
                    || underlyingInstrumentId == null
                    || underlyingInstrumentId.isBlank()
                    || strikePriceUnits <= 0L
                    || underlyingSettlementPriceUnits <= 0L
                    || cashSettlementUnitsPerContract < 0L
                    || optionType == null
                    || optionExerciseStyle == null
                    || status != InstrumentStatus.CLOSED
                    || settlementMethod != ContractSettlementMethod.CASH
                    || eventTime == null) {
                throw new IllegalArgumentException("期权行权事件必须携带有效合约和标的结算价");
            }
            if (instrument != null
                    && (!instrumentId.equals(Integer.toString(instrument.instrumentId()))
                            || changeId != instrument.changeId()
                            || instrument.instrumentType() != InstrumentType.OPTION
                            || !underlyingInstrumentId.equals(instrument.underlyingInstrumentId())
                            || underlyingProductLine != instrument.underlyingProductLine()
                            || instrument.strikePriceUnits() == null
                            || strikePriceUnits != instrument.strikePriceUnits()
                            || optionType != instrument.optionType()
                            || optionExerciseStyle != instrument.optionExerciseStyle()
                            || instrument.status() != InstrumentStatus.CLOSED)) {
                throw new IllegalArgumentException("期权行权事件中的合约快照与事件不一致");
            }
        }
    }

    public enum OptionExerciseStyle {
        EUROPEAN,
        AMERICAN
    }

    public enum OptionType {
        CALL,
        PUT
    }

    public record RiskLimitBracket(
            int bracketNo,
            long notionalFloorUnits,
            long notionalCapUnits,
            long maxLeveragePpm,
            long initialMarginRatePpm,
            long maintenanceMarginRatePpm,
            long optionMarginFactorPpm) {
        public RiskLimitBracket(
                int bracketNo,
                long notionalFloorUnits,
                long notionalCapUnits,
                long maxLeveragePpm,
                long initialMarginRatePpm,
                long maintenanceMarginRatePpm) {
            this(
                    bracketNo,
                    notionalFloorUnits,
                    notionalCapUnits,
                    maxLeveragePpm,
                    initialMarginRatePpm,
                    maintenanceMarginRatePpm,
                    1_000_000L);
        }
    }
}
