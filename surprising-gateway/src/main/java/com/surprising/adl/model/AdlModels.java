package com.surprising.adl.api.model;

import com.surprising.trading.api.model.TradingApiModels.PositionSide;
import java.time.Instant;
import java.util.List;

public final class AdlModels {
    private AdlModels() {}

    public record AdlEventQueryResponse(
            int count,
            List<AdlEventResponse> events,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdlEventResponse(
            long eventId,
            long deficitUserId,
            long targetUserId,
            String asset,
            String instrumentId,
            AdlSide targetSide,
            PositionSide targetPositionSide,
            long closedQuantitySteps,
            long entryPriceTicks,
            long markPriceTicks,
            long requestedDeficitUnits,
            long realizedProfitUnits,
            long coveredUnits,
            long remainingDeficitUnits,
            long priorityScorePpm,
            String reason,
            Instant createdAt) {
        public AdlEventResponse {
            targetPositionSide = PositionSide.defaultIfNull(targetPositionSide);
        }
    }

    public record AdlQueuePositionResponse(
            long userId,
            String asset,
            String instrumentId,
            PositionSide positionSide,
            AdlSide side,
            long signedQuantitySteps,
            long entryPriceTicks,
            long markPriceTicks,
            long notionalUnits,
            long unrealizedProfitUnits,
            long marginUnits,
            long profitRatePpm,
            long effectiveLeveragePpm,
            long priorityScorePpm) {
        public AdlQueuePositionResponse {
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    public record AdlQueueQueryResponse(
            int count,
            List<AdlQueuePositionResponse> positions,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public enum AdlSide {
        LONG,
        SHORT
    }
}
