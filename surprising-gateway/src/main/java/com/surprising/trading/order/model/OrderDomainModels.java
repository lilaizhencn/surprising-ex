package com.surprising.trading.order.model;

import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderProtection;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.AdminCursorPage.Cursor;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

public final class OrderDomainModels {
    private OrderDomainModels() {}

    /** Controller已绑定的活动查询；beforeId=0表示首屏，不限制合法int64上界。 */
    public record ActiveOrderPageQuery(int limit, long beforeId) {}

    public record AlgoOrderRecord(
            long algoOrderId,
            ProductLine productLine,
            long userId,
            String clientAlgoOrderId,
            String instrumentId,
            AlgoOrderType algoType,
            OrderSide side,
            long priceTicks,
            long quantitySteps,
            long childQuantitySteps,
            long intervalSeconds,
            long durationSeconds,
            MarginMode marginMode,
            PositionSide positionSide,
            boolean reduceOnly,
            TimeInForce timeInForce,
            AlgoOrderStatus status,
            Long currentOrderId,
            String rejectReason,
            Instant startAt,
            Instant nextSliceAt,
            Instant createdAt,
            Instant updatedAt) {
        public AlgoOrderRecord {
            if (algoType == AlgoOrderType.TWAP) timeInForce = TimeInForce.IOC;
            productLine = Objects.requireNonNull(productLine, "productLine");
        }

        public boolean postOnly() {
            return timeInForce == TimeInForce.GTX;
        }
    }

    /** 费率历史查询的原生分页；入口解析文本，Repository映射固定SQL列。 */
    public record FeeSchedulePageQuery(int limit, Cursor after, Order order) {
        public enum Order {
            UPDATED_DESC("updatedAt", true),
            UPDATED_ASC("updatedAt", false),
            CREATED_DESC("createdAt", true),
            CREATED_ASC("createdAt", false),
            EFFECTIVE_DESC("effectiveTime", true),
            EFFECTIVE_ASC("effectiveTime", false);
            private final String field;
            private final boolean descending;

            Order(String field, boolean descending) {
                this.field = field;
                this.descending = descending;
            }

            public String field() {
                return field;
            }

            public boolean descending() {
                return descending;
            }

            public String token() {
                return field + "." + (descending ? "desc" : "asc");
            }
        }
    }

    public record InstrumentRule(
            String instrumentId,
            long changeId,
            String status,
            InstrumentType instrumentType,
            ContractType contractType,
            String baseAsset,
            String quoteAsset,
            String settleAsset,
            Set<String> supportedOrderTypes,
            Set<String> supportedTimeInForce,
            boolean marketOrderEnabled,
            boolean postOnlyEnabled,
            boolean reduceOnlyEnabled,
            long quantityStepUnits,
            long minQuantitySteps,
            long maxQuantitySteps,
            long minNotionalUnits,
            long maxNotionalUnits,
            long notionalMultiplierUnits,
            long maxLeveragePpm,
            long initialMarginRatePpm,
            Instant expiryTime) {
        public InstrumentRule(
                String instrumentId,
                long changeId,
                String status,
                InstrumentType instrumentType,
                ContractType contractType,
                String baseAsset,
                String quoteAsset,
                String settleAsset,
                Set<String> supportedOrderTypes,
                Set<String> supportedTimeInForce,
                boolean marketOrderEnabled,
                boolean postOnlyEnabled,
                boolean reduceOnlyEnabled,
                long quantityStepUnits,
                long minQuantitySteps,
                long maxQuantitySteps,
                long minNotionalUnits,
                long maxNotionalUnits,
                long notionalMultiplierUnits,
                long maxLeveragePpm,
                long initialMarginRatePpm) {
            this(
                    instrumentId,
                    changeId,
                    status,
                    instrumentType,
                    contractType,
                    baseAsset,
                    quoteAsset,
                    settleAsset,
                    supportedOrderTypes,
                    supportedTimeInForce,
                    marketOrderEnabled,
                    postOnlyEnabled,
                    reduceOnlyEnabled,
                    quantityStepUnits,
                    minQuantitySteps,
                    maxQuantitySteps,
                    minNotionalUnits,
                    maxNotionalUnits,
                    notionalMultiplierUnits,
                    maxLeveragePpm,
                    initialMarginRatePpm,
                    null);
        }
        public InstrumentRule(
                String instrumentId,
                long changeId,
                String status,
                ContractType contractType,
                Set<String> supportedOrderTypes,
                Set<String> supportedTimeInForce,
                boolean marketOrderEnabled,
                boolean postOnlyEnabled,
                boolean reduceOnlyEnabled,
                long minQuantitySteps,
                long maxQuantitySteps,
                long minNotionalUnits,
                long maxNotionalUnits,
                long notionalMultiplierUnits,
                long maxLeveragePpm,
                long initialMarginRatePpm) {
            this(
                    instrumentId,
                    changeId,
                    status,
                    InstrumentType.PERPETUAL,
                    contractType,
                    "",
                    "",
                    "",
                    supportedOrderTypes,
                    supportedTimeInForce,
                    marketOrderEnabled,
                    postOnlyEnabled,
                    reduceOnlyEnabled,
                    1L,
                    minQuantitySteps,
                    maxQuantitySteps,
                    minNotionalUnits,
                    maxNotionalUnits,
                    notionalMultiplierUnits,
                    maxLeveragePpm,
                    initialMarginRatePpm);
        }

        public boolean spot() {
            return instrumentType == InstrumentType.SPOT;
        }
    }

    /** 每条产品线的订单业务规则。连接、线程参数不在此处。 */
    public record OrderBusinessSettings(CoreOrderProtection risk, Algo algo) {
        public OrderBusinessSettings {
            java.util.Objects.requireNonNull(risk, "risk settings required");
            java.util.Objects.requireNonNull(algo, "algo settings required");
        }

        public record Algo(
                boolean enabled,
                int claimBatchSize,
                long scanDelayMs,
                long minIntervalSeconds,
                long maxIntervalSeconds,
                long minDurationSeconds,
                long maxDurationSeconds,
                long claimLeaseMs) {
            public Algo {
                if (claimBatchSize < 1
                        || claimBatchSize > 1000
                        || scanDelayMs < 25
                        || scanDelayMs > 60_000
                        || minIntervalSeconds < 1
                        || maxIntervalSeconds < minIntervalSeconds
                        || maxIntervalSeconds > 86_400
                        || minDurationSeconds < 1
                        || maxDurationSeconds < minDurationSeconds
                        || maxDurationSeconds > 604_800
                        || claimLeaseMs < 1000
                        || claimLeaseMs > 600_000)
                    throw new IllegalArgumentException("invalid algorithm order limits");
            }
        }

        public static OrderBusinessSettings initial() {
            return new OrderBusinessSettings(
                    CoreOrderProtection.initial(),
                    new Algo(true, 100, 250, 1, 86_400, 5, 86_400, 30_000));
        }
    }

    public record OrderFeeSnapshot(
            ProductLine productLine, long makerFeeRatePpm, long takerFeeRatePpm, String source) {
        private static final long MAX_ABS_FEE_RATE_PPM = 1_000_000L;

        public OrderFeeSnapshot {
            productLine = Objects.requireNonNull(productLine, "productLine");
            Guards.rejectIf(
                    makerFeeRatePpm < -MAX_ABS_FEE_RATE_PPM
                            || makerFeeRatePpm > MAX_ABS_FEE_RATE_PPM
                            || takerFeeRatePpm < -MAX_ABS_FEE_RATE_PPM
                            || takerFeeRatePpm > MAX_ABS_FEE_RATE_PPM,
                    "fee rates must be within +/- 100%");
            source = Guards.isBlank(source) ? "INSTRUMENT" : source.trim();
        }
    }

    /** 单一产品线数据库版本与完整订单规则。 */
    public record OrderSettingsSnapshot(
            long configurationVersion,
            OrderBusinessSettings settings,
            String updatedBy,
            String reason,
            Instant updatedAt) {}

    /** core_trading_statistics_snapshot的原生持久化事实，JSON保持Core投影的原始版本与数值。 */
    public record StoredTradingMetrics(
            long clusterPosition, long generatedAtEpochMs, String metricsJson) {}

    public record ValidationResult(
            boolean accepted,
            String rejectReason,
            long instrumentChangeId,
            InstrumentType instrumentType,
            ContractType contractType) {
        public ValidationResult {
            instrumentType = instrumentType == null ? InstrumentType.PERPETUAL : instrumentType;
            contractType =
                    contractType == null ? defaultContractType(instrumentType) : contractType;
        }

        public static ValidationResult ok() {
            return ok(0L);
        }

        public static ValidationResult ok(long instrumentChangeId) {
            return ok(instrumentChangeId, InstrumentType.PERPETUAL);
        }

        public static ValidationResult ok(long instrumentChangeId, InstrumentType instrumentType) {
            return ok(instrumentChangeId, instrumentType, defaultContractType(instrumentType));
        }

        public static ValidationResult ok(
                long instrumentChangeId, InstrumentType instrumentType, ContractType contractType) {
            return new ValidationResult(
                    true, null, instrumentChangeId, instrumentType, contractType);
        }

        public static ValidationResult reject(String rejectReason) {
            return reject(rejectReason, 0L);
        }

        public static ValidationResult reject(String rejectReason, long instrumentChangeId) {
            return reject(rejectReason, instrumentChangeId, InstrumentType.PERPETUAL);
        }

        public static ValidationResult reject(
                String rejectReason, long instrumentChangeId, InstrumentType instrumentType) {
            return reject(
                    rejectReason,
                    instrumentChangeId,
                    instrumentType,
                    defaultContractType(instrumentType));
        }

        public static ValidationResult reject(
                String rejectReason,
                long instrumentChangeId,
                InstrumentType instrumentType,
                ContractType contractType) {
            return new ValidationResult(
                    false, rejectReason, instrumentChangeId, instrumentType, contractType);
        }

        private static ContractType defaultContractType(InstrumentType instrumentType) {
            return instrumentType == InstrumentType.SPOT
                    ? ContractType.SPOT
                    : ContractType.LINEAR_PERPETUAL;
        }
    }
}
