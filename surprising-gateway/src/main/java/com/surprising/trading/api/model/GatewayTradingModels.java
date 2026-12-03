package com.surprising.trading.api.model;


import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.product.api.ProductLine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

public final class GatewayTradingModels {
    private GatewayTradingModels() {}

    public record AdminBatchCancelOrdersRequest(
            @Positive Long userId,
            @Size(max = 64) String instrumentId,
            @Positive @Max(1000) Integer limit,
            @Size(max = 500) String reason) {
    }

    public record AdminCancelByInstrumentRequest(
            @NotBlank @Size(max = 64) String instrumentId,
            @Positive @Max(1000) Integer limit,
            @Size(max = 500) String reason) {
    }

    public record AdminCancelOrderRequest(
            @Size(max = 500) String reason) {
    }

    public record AdminCancelOrderResult(
            long orderId,
            long userId,
            String instrumentId,
            OrderStatus status,
            boolean cancelRequested,
            String message,
            OrderResponse order) {
    }

    public record AdminCancelOrdersPreviewResponse(
            Long userId,
            String instrumentId,
            int matched,
            int sampleSize,
            long totalRemainingQuantitySteps,
            int buyOrders,
            int sellOrders,
            List<OrderResponse> orders) {
    }

    public record AdminCancelOrdersResponse(
            int requested,
            int canceled,
            int skipped,
            List<AdminCancelOrderResult> results) {
    }

    public record AdminTriggerOrderTimelineResponse(
            TriggerOrderResponse order,
            List<AdminTriggerOrderTimelineEvent> events) {
    }

    public record BatchCancelTriggerOrdersRequest(
            @NotEmpty @Size(max = 50) List<@Valid CancelTriggerOrderRequest> orders) {

        public BatchCancelTriggerOrdersRequest {
            orders = orders == null ? List.of() : List.copyOf(orders);
        }
    }

    public record BatchPlaceTriggerOrderRequest(
            @NotEmpty @Size(max = 20) List<@Valid PlaceTriggerOrderRequest> orders,
            Boolean atomic) {

        public BatchPlaceTriggerOrderRequest(List<PlaceTriggerOrderRequest> orders) {
            this(orders, false);
        }

        public BatchPlaceTriggerOrderRequest {
            orders = orders == null ? List.of() : List.copyOf(orders);
            atomic = Boolean.TRUE.equals(atomic);
        }
    }

    public record CancelOpenTriggerOrdersRequest(
            @Positive long userId,
            @Size(max = 64) String instrumentId,
            @Min(1) @Max(1000) Integer limit) {
    }

    public record CancelTriggerOrderRequest(
            @Positive long userId,
            @Positive long triggerOrderId) {
    }

    public record EffectiveTradingFeeResponse(
            long userId,
            ProductLine productLine,
            String instrumentId,
            long changeId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            String source,
            Instant resolvedAt) {

    }

    public record FeeScheduleQueryResponse(
            int count,
            List<FeeScheduleResponse> schedules,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
    }

    /** 费率模块提供给其他模块初始化 JVM 快照的完整响应。 */
    public record FeeScheduleSnapshotResponse(
            ProductLine productLine,
            long snapshotSequence,
            String checksum,
            List<FeeScheduleResponse> schedules) {

        public FeeScheduleSnapshotResponse {
            Guards.requireNonNull(productLine, "productLine is required");
            schedules = schedules == null ? List.of() : schedules.stream().filter(java.util.Objects::nonNull).toList();
            checksum = Objects.requireNonNullElse(checksum, "");
        }
    }

    public record FeeScheduleUpsertRequest(
            @NotNull @Positive Long feeScheduleId,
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
            Instant expireTime) {

    }

    public record LeverageSettingRequest(
            @Positive long userId,
            ProductLine productLine,
            @NotBlank @Size(max = 64) String instrumentId,
            MarginMode marginMode,
            @Positive long leveragePpm,
            @Size(max = 256) String reason,
            Boolean repriceCrossMargin) {

        public LeverageSettingRequest(long userId, ProductLine productLine, String instrumentId,
                MarginMode marginMode, long leveragePpm, String reason) {
            this(userId, productLine, instrumentId, marginMode, leveragePpm, reason, false);
        }

        public LeverageSettingRequest {
            marginMode = MarginMode.defaultIfNull(marginMode);
            repriceCrossMargin = Boolean.TRUE.equals(repriceCrossMargin);
        }

    }

    public record LeverageSettingResponse(
            long userId,
            ProductLine productLine,
            String instrumentId,
            MarginMode marginMode,
            long leveragePpm,
            long maxLeveragePpm,
            long initialMarginRatePpm,
            String source,
            Instant updatedAt) {

        public LeverageSettingResponse {
            productLine = Objects.requireNonNull(productLine, "productLine");
            marginMode = MarginMode.defaultIfNull(marginMode);
        }
    }

    public record TriggerOrderBatchItemResponse(
            int index,
            boolean success,
            String message,
            TriggerOrderResponse order) {
    }

    public record TriggerOrderBatchResponse(
            int requested,
            int completed,
            int failed,
            List<TriggerOrderBatchItemResponse> results) {

        public TriggerOrderBatchResponse {
            results = results == null ? List.of() : List.copyOf(results);
        }
    }

    public record TriggerOrderQueryResponse(
            int count,
            List<TriggerOrderResponse> orders,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
    }
}
