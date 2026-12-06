package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.util.Objects;

public record CoreTriggerOrderStateView(
        long triggerOrderId,
        ProductLine productLine,
        long userId,
        String clientTriggerOrderId,
        String ocoGroupId,
        String instrumentId,
        CoreOrderSide side,
        CoreTriggerOrderType triggerType,
        CoreTriggerCondition triggerCondition,
        long triggerPriceTicks,
        long activationPriceTicks,
        long callbackRatePpm,
        long highestPriceTicks,
        long lowestPriceTicks,
        long activatedAtEpochMillis,
        CoreOrderType orderType,
        CoreTimeInForce timeInForce,
        long priceTicks,
        long quantitySteps,
        CoreMarginMode marginMode,
        CorePositionSide positionSide,
        CoreTriggerOrderStatus status,
        long placedOrderId,
        long triggerSequence,
        long triggeredPriceTicks,
        String rejectReason,
        long expiresAtEpochMillis,
        long triggeredAtEpochMillis,
        long createdAtEpochMillis,
        long updatedAtEpochMillis,
        long revision,
        CoreTriggerPriceSource priceSource) {
    public CoreTriggerOrderStateView(
            long triggerOrderId,
            ProductLine productLine,
            long userId,
            String clientTriggerOrderId,
            String ocoGroupId,
            String instrumentId,
            CoreOrderSide side,
            CoreTriggerOrderType triggerType,
            CoreTriggerCondition triggerCondition,
            long triggerPriceTicks,
            long activationPriceTicks,
            long callbackRatePpm,
            long highestPriceTicks,
            long lowestPriceTicks,
            long activatedAtEpochMillis,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            long priceTicks,
            long quantitySteps,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreTriggerOrderStatus status,
            long placedOrderId,
            long triggerSequence,
            long triggeredPriceTicks,
            String rejectReason,
            long expiresAtEpochMillis,
            long triggeredAtEpochMillis,
            long createdAtEpochMillis,
            long updatedAtEpochMillis,
            long revision) {
        this(
                triggerOrderId,
                productLine,
                userId,
                clientTriggerOrderId,
                ocoGroupId,
                instrumentId,
                side,
                triggerType,
                triggerCondition,
                triggerPriceTicks,
                activationPriceTicks,
                callbackRatePpm,
                highestPriceTicks,
                lowestPriceTicks,
                activatedAtEpochMillis,
                orderType,
                timeInForce,
                priceTicks,
                quantitySteps,
                marginMode,
                positionSide,
                status,
                placedOrderId,
                triggerSequence,
                triggeredPriceTicks,
                rejectReason,
                expiresAtEpochMillis,
                triggeredAtEpochMillis,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                revision,
                CoreTriggerPriceSource.MARK);
    }

    public CoreTriggerOrderStateView {
        clientTriggerOrderId = Objects.requireNonNullElse(clientTriggerOrderId, "");
        ocoGroupId = Objects.requireNonNullElse(ocoGroupId, "");
        rejectReason = Objects.requireNonNullElse(rejectReason, "");
        if (triggerOrderId <= 0
                || productLine == null
                || userId <= 0
                || CoreGuards.isBlank(instrumentId)
                || side == null
                || triggerType == null
                || triggerCondition == null
                || triggerPriceTicks < 0
                || callbackRatePpm < 0
                || orderType == null
                || timeInForce == null
                || quantitySteps <= 0
                || marginMode == null
                || positionSide == null
                || status == null
                || priceSource == null
                || revision < 0) {
            throw new IllegalArgumentException("invalid trigger order state");
        }
    }
}
