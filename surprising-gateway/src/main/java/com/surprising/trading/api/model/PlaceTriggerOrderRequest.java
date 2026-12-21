package com.surprising.trading.api.model;

import com.surprising.trading.api.model.TradingApiModels.*;
import jakarta.validation.constraints.*;
import java.time.Instant;

public record PlaceTriggerOrderRequest(
        @Positive long userId,
        @NotBlank @Size(max = 64) String clientTriggerOrderId,
        @Size(max = 64) String ocoGroupId,
        @NotBlank @Size(max = 64) String instrumentId,
        @NotNull OrderSide side,
        @NotNull TriggerOrderType triggerType,
        @Min(0) long triggerPriceTicks,
        @Min(0) Long activationPriceTicks,
        @Min(1000) @Max(100000) Long callbackRatePpm,
        @NotNull OrderType orderType,
        @NotNull TimeInForce timeInForce,
        @Min(0) long priceTicks,
        @Positive long quantitySteps,
        MarginMode marginMode,
        PositionSide positionSide,
        Instant expiresAt,
        TriggerPriceSource priceSource) {
    public PlaceTriggerOrderRequest {
        marginMode = MarginMode.defaultIfNull(marginMode);
        positionSide = PositionSide.defaultIfNull(positionSide);
        priceSource = priceSource == null ? TriggerPriceSource.MARK : priceSource;
    }
}
