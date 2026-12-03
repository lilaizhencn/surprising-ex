package com.surprising.trading.api.model;


import com.surprising.trading.api.model.TradingApiModels.*;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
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

    public PlaceTriggerOrderRequest(long userId, String clientTriggerOrderId, String ocoGroupId,
                                    String instrumentId, OrderSide side, TriggerOrderType triggerType,
                                    long triggerPriceTicks, Long activationPriceTicks, Long callbackRatePpm,
                                    OrderType orderType, TimeInForce timeInForce, long priceTicks,
                                    long quantitySteps, MarginMode marginMode, PositionSide positionSide,
                                    Instant expiresAt) {
        this(userId, clientTriggerOrderId, ocoGroupId, instrumentId, side, triggerType, triggerPriceTicks,
                activationPriceTicks, callbackRatePpm, orderType, timeInForce, priceTicks, quantitySteps,
                marginMode, positionSide, expiresAt, TriggerPriceSource.MARK);
    }

    public PlaceTriggerOrderRequest(long userId,
                                    String clientTriggerOrderId,
                                    String ocoGroupId,
                                    String instrumentId,
                                    OrderSide side,
                                    TriggerOrderType triggerType,
                                    long triggerPriceTicks,
                                    OrderType orderType,
                                    TimeInForce timeInForce,
                                    long priceTicks,
                                    long quantitySteps,
                                    MarginMode marginMode,
                                    Instant expiresAt) {
        this(userId, clientTriggerOrderId, ocoGroupId, instrumentId, side, triggerType,
                triggerPriceTicks, null, null, orderType, timeInForce, priceTicks, quantitySteps, marginMode,
                PositionSide.NET, expiresAt);
    }

    public PlaceTriggerOrderRequest(long userId,
                                    String clientTriggerOrderId,
                                    String ocoGroupId,
                                    String instrumentId,
                                    OrderSide side,
                                    TriggerOrderType triggerType,
                                    long triggerPriceTicks,
                                    OrderType orderType,
                                    TimeInForce timeInForce,
                                    long priceTicks,
                                    long quantitySteps,
                                    MarginMode marginMode,
                                    PositionSide positionSide,
                                    Instant expiresAt) {
        this(userId, clientTriggerOrderId, ocoGroupId, instrumentId, side, triggerType,
                triggerPriceTicks, null, null, orderType, timeInForce, priceTicks, quantitySteps, marginMode,
                positionSide, expiresAt);
    }
}
