package com.surprising.liquidation.api.model;

import com.surprising.trading.api.model.TradingApiModels.*;
import java.time.Instant;
import java.util.List;

public final class LiquidationModels {
    private LiquidationModels() {}

    public record LiquidationOrderQueryResponse(
            int count,
            List<LiquidationOrderResponse> orders,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public LiquidationOrderQueryResponse(int count, List<LiquidationOrderResponse> orders) {
            this(count, orders, null, false, "createdAt.desc", count);
        }
    }

    public record LiquidationOrderResponse(
            long liquidationOrderId,
            long candidateId,
            long orderId,
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            OrderSide side,
            long quantitySteps,
            long takeoverPriceTicks,
            long liquidationFeeRatePpm,
            long liquidationFeeUnits,
            LiquidationOrderStatus status,
            String reason,
            Instant createdAt) {}

    public enum LiquidationOrderStatus {
        SUBMITTED,
        PARTIALLY_FILLED,
        FILLED,
        CANCELED,
        REJECTED,
        FAILED
    }
}
