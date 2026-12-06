package com.surprising.aeron.model;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.product.api.ProductLine;
import java.util.Objects;

/** 条件单和追踪止损的不可变业务记录，保存触发条件、价格来源、追踪极值及触发后的普通订单结果。 */
public record CoreTriggerOrderState(
        long triggerOrderId,
        long userId,
        String clientTriggerOrderId,
        String ocoGroupId,
        CoreInstrument instrument,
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
    public CoreTriggerOrderState(
            long triggerOrderId,
            long userId,
            String clientTriggerOrderId,
            String ocoGroupId,
            CoreInstrument instrument,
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
                userId,
                clientTriggerOrderId,
                ocoGroupId,
                instrument,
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

    public CoreTriggerOrderState {
        clientTriggerOrderId = Objects.requireNonNullElse(clientTriggerOrderId, "");
        ocoGroupId = Objects.requireNonNullElse(ocoGroupId, "");
        rejectReason = Objects.requireNonNullElse(rejectReason, "");
        if (triggerOrderId <= 0
                || userId <= 0
                || instrument == null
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

    public String instrumentId() {
        return instrument.instrumentId();
    }

    public ProductLine productLine() {
        return instrument.contractType().productLine();
    }

    public CoreTriggerOrderStateView view() {
        return new CoreTriggerOrderStateView(
                triggerOrderId,
                productLine(),
                userId,
                clientTriggerOrderId,
                ocoGroupId,
                instrumentId(),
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
                priceSource);
    }

    public static CoreTriggerOrderState from(
            CoreTriggerOrderStateView view, CoreInstrument instrument) {
        CoreGuards.rejectIf(
                view == null
                        || instrument == null
                        || !instrument.instrumentId().equals(view.instrumentId())
                        || instrument.contractType().productLine() != view.productLine(),
                "trigger order instrument mismatch");
        return new CoreTriggerOrderState(
                view.triggerOrderId(),
                view.userId(),
                view.clientTriggerOrderId(),
                view.ocoGroupId(),
                instrument,
                view.side(),
                view.triggerType(),
                view.triggerCondition(),
                view.triggerPriceTicks(),
                view.activationPriceTicks(),
                view.callbackRatePpm(),
                view.highestPriceTicks(),
                view.lowestPriceTicks(),
                view.activatedAtEpochMillis(),
                view.orderType(),
                view.timeInForce(),
                view.priceTicks(),
                view.quantitySteps(),
                view.marginMode(),
                view.positionSide(),
                view.status(),
                view.placedOrderId(),
                view.triggerSequence(),
                view.triggeredPriceTicks(),
                view.rejectReason(),
                view.expiresAtEpochMillis(),
                view.triggeredAtEpochMillis(),
                view.createdAtEpochMillis(),
                view.updatedAtEpochMillis(),
                view.revision(),
                view.priceSource());
    }

    public CoreTriggerOrderState toPendingCancellation() {
        CoreGuards.rejectStateIf(
                status != CoreTriggerOrderStatus.PENDING, "closing trigger must be pending");
        return transition(
                CoreTriggerOrderStatus.CANCELED,
                0,
                triggerSequence,
                triggeredPriceTicks,
                rejectReason,
                updatedAtEpochMillis);
    }

    public CoreTriggerOrderState toMatchedCompletion(long placedOrderId, long updatedAt) {
        CoreGuards.rejectStateIf(
                status != CoreTriggerOrderStatus.TRIGGERING || placedOrderId <= 0,
                "invalid matched trigger completion");
        return transition(
                CoreTriggerOrderStatus.TRIGGERED,
                placedOrderId,
                triggerSequence,
                triggeredPriceTicks,
                "",
                updatedAt);
    }

    public CoreTriggerOrderState toRejectedCompletion(String reason, long updatedAt) {
        CoreGuards.rejectStateIf(
                status != CoreTriggerOrderStatus.TRIGGERING, "invalid rejected trigger completion");
        return transition(
                CoreTriggerOrderStatus.TRIGGER_FAILED,
                0,
                triggerSequence,
                triggeredPriceTicks,
                reason,
                updatedAt);
    }

    public CoreTriggerOrderState transition(
            CoreTriggerOrderStatus nextStatus,
            long nextPlacedOrderId,
            long nextTriggerSequence,
            long nextTriggeredPriceTicks,
            String nextRejectReason,
            long nextUpdatedAt) {
        return new CoreTriggerOrderState(
                triggerOrderId,
                userId,
                clientTriggerOrderId,
                ocoGroupId,
                instrument,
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
                nextStatus,
                nextPlacedOrderId,
                nextTriggerSequence,
                nextTriggeredPriceTicks,
                nextRejectReason,
                expiresAtEpochMillis,
                nextStatus == CoreTriggerOrderStatus.TRIGGERED
                                || nextStatus == CoreTriggerOrderStatus.TRIGGER_FAILED
                        ? nextUpdatedAt
                        : triggeredAtEpochMillis,
                createdAtEpochMillis,
                nextUpdatedAt,
                Math.incrementExact(revision),
                priceSource);
    }
}
