package com.surprising.adl.api.model;

import com.surprising.trading.api.model.TradingApiModels.PositionSide;
import java.time.Instant;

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
