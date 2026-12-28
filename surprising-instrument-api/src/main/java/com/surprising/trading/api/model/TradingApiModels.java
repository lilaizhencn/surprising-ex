package com.surprising.trading.api.model;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;

public final class TradingApiModels {
    private TradingApiModels() {}

    public record AdminTradeQueryResponse(
            ProductLine productLine,
            int count,
            List<AdminTradeResponse> trades,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    /** One committed match, counted once even when both sides belong to the same user. */
    public record AdminTradeResponse(
            String tradeId,
            ProductLine productLine,
            String instrumentId,
            OrderSide takerSide,
            PositionSide takerPositionSide,
            PositionSide makerPositionSide,
            long priceTicks,
            long quantitySteps,
            long takerOrderId,
            long makerOrderId,
            long takerUserId,
            long makerUserId,
            long takerFeeRatePpm,
            long makerFeeRatePpm,
            Instant eventTime,
            long clusterPosition,
            int executionIndex) {}

    public record AdminTriggerOrderTimelineEvent(
            String eventType,
            TriggerOrderStatus status,
            Long triggerSequence,
            Long triggerPriceTicks,
            Long placedOrderId,
            String reason,
            Instant eventTime) {}

    public record AlgoOrderBatchItemResponse(
            int index, boolean success, String message, AlgoOrderResponse algoOrder) {}

    public record AlgoOrderBatchResponse(
            int requested, int completed, int failed, List<AlgoOrderBatchItemResponse> results) {}

    public record AlgoOrderQueryResponse(int count, List<AlgoOrderResponse> orders) {}

    public record AlgoOrderResponse(
            long algoOrderId,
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
            boolean postOnly,
            TimeInForce timeInForce,
            AlgoOrderStatus status,
            long executedQuantitySteps,
            long activeQuantitySteps,
            int childOrderCount,
            Long currentOrderId,
            String rejectReason,
            Instant startAt,
            Instant nextSliceAt,
            Instant createdAt,
            Instant updatedAt) {
        public AlgoOrderResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    public enum AlgoOrderStatus {
        PENDING,
        RUNNING,
        CANCEL_REQUESTED,
        CANCELED,
        COMPLETED,
        FAILED
    }

    /** Creation receipt and latest parent state from committed realtime projections. */
    public record AlgoOrderSubmissionResponse(
            long userId,
            ProductLine productLine,
            String clientAlgoOrderId,
            long algoOrderId,
            UUID commandId,
            String outcome,
            String code,
            AlgoOrderResponse algoOrder) {}

    public enum AlgoOrderType {
        TWAP,
        ICEBERG
    }

    public record AmendOrderBatchItemResponse(
            int index, boolean success, String message, AmendOrderResponse amend) {}

    public record AmendOrderBatchResponse(
            int requested, int completed, int failed, List<AmendOrderBatchItemResponse> results)
            implements OrderCommandResult {
        public AmendOrderBatchResponse {
            results = results == null ? List.of() : List.copyOf(results);
        }
    }

    public record AmendOrderRequest(
            @Positive long userId,
            @Positive long orderId,
            @NotBlank @Size(max = 64) String newClientOrderId,
            @Min(0) Long priceTicks,
            @Positive Long quantitySteps,
            TimeInForce timeInForce,
            Boolean postOnly,
            @NotBlank @Size(max = 64) String clientRequestId) {
        public AmendOrderRequest(
                long userId,
                long orderId,
                String newClientOrderId,
                Long priceTicks,
                Long quantitySteps,
                TimeInForce timeInForce,
                Boolean postOnly) {
            this(
                    userId,
                    orderId,
                    newClientOrderId,
                    priceTicks,
                    quantitySteps,
                    timeInForce,
                    postOnly,
                    newClientOrderId);
        }
    }

    public record AmendOrderResponse(
            OrderResponse originalOrder,
            OrderResponse replacementOrder,
            boolean cancelRequested,
            String message)
            implements OrderCommandResult {}

    public record BatchAmendOrdersRequest(
            @NotBlank @Size(max = 64) String batchKey,
            @NotEmpty @Size(max = 20) List<@Valid AmendOrderRequest> orders) {
        public BatchAmendOrdersRequest(List<AmendOrderRequest> orders) {
            this(legacyBatchKey(orders), orders);
        }

        public BatchAmendOrdersRequest {
            Guards.rejectIf(batchKey == null || batchKey.isBlank(), "batchKey is required");
            orders = orders == null ? List.of() : List.copyOf(orders);
        }

        private static String legacyBatchKey(List<?> orders) {
            return "legacy-"
                    + UUID.nameUUIDFromBytes(
                            String.valueOf(orders)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    public record BatchCancelOrdersRequest(
            @NotBlank @Size(max = 64) String batchKey,
            @NotEmpty @Size(max = 50) List<@Valid CancelOrderRequest> orders) {
        public BatchCancelOrdersRequest(List<CancelOrderRequest> orders) {
            this(legacyBatchKey(orders), orders);
        }

        public BatchCancelOrdersRequest {
            Guards.rejectIf(batchKey == null || batchKey.isBlank(), "batchKey is required");
            orders = orders == null ? List.of() : List.copyOf(orders);
        }

        private static String legacyBatchKey(List<?> orders) {
            return "legacy-"
                    + UUID.nameUUIDFromBytes(
                            String.valueOf(orders)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    public record BatchPlaceOrderRequest(
            @NotBlank @Size(max = 64) String batchKey,
            @NotEmpty @Size(max = 20) List<@Valid PlaceOrderRequest> orders) {
        public BatchPlaceOrderRequest(List<PlaceOrderRequest> orders) {
            this(legacyBatchKey(orders), orders);
        }

        public BatchPlaceOrderRequest {
            Guards.rejectIf(batchKey == null || batchKey.isBlank(), "batchKey is required");
            orders = orders == null ? List.of() : List.copyOf(orders);
        }

        private static String legacyBatchKey(List<?> orders) {
            return "legacy-"
                    + UUID.nameUUIDFromBytes(
                            String.valueOf(orders)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /** One-time server-side limit price selection; never a continuously pegged order. */
    public enum BboPriceMode {
        OPPONENT_1(false, 1),
        OPPONENT_5(false, 5),
        SAME_SIDE_1(true, 1),
        SAME_SIDE_5(true, 5);
        private final boolean sameSide;
        private final int depth;

        BboPriceMode(boolean sameSide, int depth) {
            this.sameSide = sameSide;
            this.depth = depth;
        }

        public boolean sameSide() {
            return sameSide;
        }

        public int depth() {
            return depth;
        }
    }

    public record CancelAlgoOrderRequest(@Positive long userId, @Positive long algoOrderId) {}

    public record CancelAllAfterRequest(
            @Positive long userId,
            @Size(max = 64) String instrumentId,
            @Min(0) @Max(120_000) Long countdownMs) {}

    public record CancelAllAfterResponse(
            long userId,
            String instrumentId,
            boolean active,
            Instant triggerAt,
            Instant updatedAt) {}

    public record CancelOpenAlgoOrdersRequest(
            @Positive long userId,
            @Size(max = 64) String instrumentId,
            AlgoOrderType algoType,
            @Min(1) @Max(1000) Integer limit) {}

    public record CancelOpenOrdersRequest(
            @Positive long userId,
            @Size(max = 64) String instrumentId,
            @Min(1) @Max(1000) Integer limit) {}

    public record CancelOrderRequest(@Positive long userId, @Positive long orderId) {}

    /** 一次 realtime 快照中固定的撤单目标；不包含将来新建的订单。 */
    public record CancellationPlanResponse(
            long userId, ProductLine productLine, String instrumentId, List<Long> orderIds) {
        public CancellationPlanResponse {
            orderIds = List.copyOf(orderIds);
        }
    }

    public record ClosePositionRequest(
            @Positive long userId,
            @NotBlank @Size(max = 64) String clientOrderId,
            @Size(max = 64) String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide) {
        public ClosePositionRequest {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    /**
     * 费率计划增量事件。
     *
     * <p>事件携带完整记录，消费方可以幂等重放并在本地重新计算用户最终费率。
     */
    public record FeeScheduleEvent(
            int schemaVersion,
            ProductLine productLine,
            long feeScheduleId,
            FeeScheduleEventType eventType,
            FeeScheduleResponse schedule,
            Instant eventTime) {
        public static final int CURRENT_SCHEMA_VERSION = 1;

        public FeeScheduleEvent {
            Guards.rejectIf(schemaVersion <= 0, "schemaVersion must be positive");
            Guards.rejectIf(productLine == null, "productLine is required");
            Guards.rejectIf(feeScheduleId <= 0, "feeScheduleId must be positive");
            Guards.rejectIf(eventType == null, "eventType is required");
            Guards.rejectIf(
                    schedule == null
                            || schedule.feeScheduleId() != feeScheduleId
                            || schedule.productLine() != productLine,
                    "fee schedule event identity does not match payload");
            Guards.rejectIf(
                    eventType == FeeScheduleEventType.DISABLED
                            && schedule.status() != FeeScheduleStatus.DISABLED,
                    "disabled fee schedule event must carry DISABLED status");
            Guards.rejectIf(
                    eventType == FeeScheduleEventType.UPSERTED
                            && schedule.status() == FeeScheduleStatus.DISABLED,
                    "upserted fee schedule event cannot carry DISABLED status");
            eventTime = eventTime == null ? Instant.now() : eventTime;
        }
    }

    /** 费率快照事件类型。 */
    public enum FeeScheduleEventType {
        UPSERTED,
        DISABLED
    }

    public record FeeScheduleResponse(
            long feeScheduleId,
            ProductLine productLine,
            long userId,
            String instrumentId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            FeeScheduleSourceType sourceType,
            String tierCode,
            String reason,
            FeeScheduleStatus status,
            Instant effectiveTime,
            Instant expireTime,
            Instant createdAt,
            Instant updatedAt) {}

    public enum FeeScheduleSourceType {
        USER_OVERRIDE,
        VIP,
        MARKET_MAKER,
        PROMOTION,
        RISK_OVERRIDE
    }

    public enum FeeScheduleStatus {
        ACTIVE,
        DISABLED
    }

    public enum MarginMode {
        CROSS,
        ISOLATED;

        public static MarginMode defaultIfNull(MarginMode marginMode) {
            return Objects.requireNonNullElse(marginMode, CROSS);
        }

        public static MarginMode fromNullableDbValue(String value) {
            if (value == null || value.isBlank()) {
                return CROSS;
            }
            return MarginMode.valueOf(value.trim().toUpperCase());
        }
    }

    public record OrderBatchItemResponse(
            int index, boolean success, String message, OrderResponse order) {}

    public record OrderBatchResponse(
            int requested, int completed, int failed, List<OrderBatchItemResponse> results)
            implements OrderCommandResult {
        public OrderBatchResponse {
            results = results == null ? List.of() : List.copyOf(results);
        }
    }

    public record OrderBookLevel(long priceTicks, long quantitySteps, long orderCount) {}

    public record OrderBookSnapshotResponse(
            String instrumentId,
            long sequence,
            int depth,
            List<OrderBookLevel> bids,
            List<OrderBookLevel> asks,
            Instant eventTime) {}

    public record OrderCommandReceipt(
            UUID commandId,
            String outcome,
            String code,
            String message,
            String commandResultUrl,
            List<Long> prospectiveOrderIds,
            OrderCommandResult result,
            Long rawOfferResult) {
        public OrderCommandReceipt {
            Objects.requireNonNull(commandId, "commandId");
            outcome = requireText(outcome, "outcome");
            code = requireText(code, "code");
            prospectiveOrderIds =
                    prospectiveOrderIds == null ? List.of() : List.copyOf(prospectiveOrderIds);
            if (prospectiveOrderIds.stream().anyMatch(id -> id == null || id <= 0L))
                throw new IllegalArgumentException("prospective order ids must be positive");
        }

        public static String commandResultUrl(UUID commandId) {
            return "/api/v1/trading/orders/commands/"
                    + Objects.requireNonNull(commandId, "commandId");
        }

        private static String requireText(String value, String field) {
            if (value == null || value.isBlank())
                throw new IllegalArgumentException(field + " is required");
            return value.trim();
        }
    }

    /** 用户端预估市价单资金预留时使用的当前产品线保护参数；最终准入由 Core 裁决。 */
    public record OrderPriceProtectionResponse(
            ProductLine productLine, long marketMaxSlippagePpm) {}

    public record OrderQueryResponse(
            int count,
            List<OrderResponse> orders,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public OrderQueryResponse(int count, List<OrderResponse> orders) {
            this(count, orders, null, false, "createdAt.desc", count);
        }
    }

    public enum OrderSide {
        BUY,
        SELL
    }

    public enum OrderStatus {
        PENDING_RESERVE,
        ACCEPTED,
        REJECTED,
        CANCEL_REQUESTED,
        CANCELED,
        PARTIALLY_FILLED,
        FILLED
    }

    /** 已提交交易处理结果；RESULT_UNKNOWN 只表示尚无投影，不能证明原请求未执行。 */
    public record OrderSubmissionResponse(
            long userId,
            ProductLine productLine,
            String clientOrderId,
            String instrumentId,
            UUID commandId,
            String outcome,
            String code) {}

    public enum OrderType {
        LIMIT,
        MARKET,
        MARKET_TO_LIMIT,
        PEGGED
    }

    public enum PegPriceType {
        PRIMARY,
        MIDPOINT,
        LAST_TRADE
    }

    public record PlaceAlgoOrderRequest(
            @Positive long userId,
            @NotBlank @Size(max = 64) String clientAlgoOrderId,
            @NotBlank @Size(max = 64) String instrumentId,
            @NotNull AlgoOrderType algoType,
            @NotNull OrderSide side,
            @Min(0) long priceTicks,
            @Positive long quantitySteps,
            @Positive long childQuantitySteps,
            long intervalSeconds,
            @Min(1) @Max(86_400) long durationSeconds,
            MarginMode marginMode,
            PositionSide positionSide,
            boolean reduceOnly,
            boolean postOnly,
            TimeInForce timeInForce,
            Instant startAt) {
        public PlaceAlgoOrderRequest {
            if (algoType == AlgoOrderType.ICEBERG) intervalSeconds = 0;
            else if (algoType == AlgoOrderType.TWAP) {
                Guards.rejectIf(
                        intervalSeconds < 1 || intervalSeconds > 86_400,
                        "TWAP intervalSeconds must be in [1, 86400]");
                postOnly = false;
                timeInForce = TimeInForce.IOC;
            }
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    public enum PositionMode {
        ONE_WAY,
        HEDGE;

        public static PositionMode defaultIfNull(PositionMode positionMode) {
            return Objects.requireNonNullElse(positionMode, ONE_WAY);
        }

        public static PositionMode fromNullableDbValue(String value) {
            return value == null || value.isBlank() ? ONE_WAY : PositionMode.valueOf(value);
        }
    }

    public enum PositionSide {
        NET,
        LONG,
        SHORT;

        public static PositionSide defaultIfNull(PositionSide positionSide) {
            return Objects.requireNonNullElse(positionSide, NET);
        }

        public boolean isHedgeSide() {
            return this == LONG || this == SHORT;
        }

        public static PositionSide fromNullableDbValue(String value) {
            return value == null || value.isBlank() ? NET : PositionSide.valueOf(value);
        }

        public boolean isOpeningSide(OrderSide orderSide) {
            return (this == NET)
                    || (this == LONG && orderSide == OrderSide.BUY)
                    || (this == SHORT && orderSide == OrderSide.SELL);
        }

        public boolean isClosingSide(OrderSide orderSide) {
            return (this == LONG && orderSide == OrderSide.SELL)
                    || (this == SHORT && orderSide == OrderSide.BUY);
        }
    }

    /**
     * Public trade from committed business replay; no private account fields. Sequence is monotonic
     * per product exporter.
     */
    public record PublicTradeEvent(
            String tradeId,
            long sequence,
            String instrumentId,
            OrderSide takerSide,
            long priceTicks,
            long quantitySteps,
            Instant eventTime) {}

    /** 防自成交保护模式 (Self-Trade Prevention Mode) */
    public enum SelfTradePreventionMode {
        NONE,
        EXPIRE_MAKER,
        EXPIRE_TAKER,
        EXPIRE_BOTH;

        public static SelfTradePreventionMode defaultIfNull(SelfTradePreventionMode mode) {
            return Objects.requireNonNullElse(mode, NONE);
        }
    }

    public record TestOrderResponse(
            boolean accepted,
            String rejectReason,
            long instrumentChangeId,
            String validationStage,
            String accountType,
            String asset,
            long estimatedReserveUnits) {}

    public enum TimeInForce {
        GTC,
        IOC,
        FOK,
        GTX,
        GTD,
        DAY
    }

    public record TradeFillQueryResponse(
            long userId,
            ProductLine productLine,
            int count,
            List<TradeFillResponse> trades,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    /** One execution of the authenticated user's own order; no counterparty identities. */
    public record TradeFillResponse(
            String tradeId,
            ProductLine productLine,
            String instrumentId,
            long orderId,
            OrderSide side,
            PositionSide positionSide,
            String liquidityRole,
            long priceTicks,
            long quantitySteps,
            long feeRatePpm,
            Instant eventTime) {}

    public enum TriggerCondition {
        GREATER_OR_EQUAL,
        LESS_OR_EQUAL
    }

    public enum TriggerOrderStatus {
        PENDING,
        TRIGGERING,
        TRIGGERED,
        TRIGGER_FAILED,
        CANCELED,
        EXPIRED
    }

    public enum TriggerOrderType {
        TAKE_PROFIT,
        STOP_LOSS,
        TRAILING_STOP
    }

    public enum TriggerPriceSource {
        MARK,
        LAST,
        INDEX
    }
}
