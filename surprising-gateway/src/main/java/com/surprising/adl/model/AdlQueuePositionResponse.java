package com.surprising.adl.api.model;

import com.surprising.trading.api.model.TradingApiModels.PositionSide;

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
