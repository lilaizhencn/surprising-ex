package com.surprising.aeron.model;

import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.util.UUID;

/** 普通订单的不可变业务记录，集中保存委托、成交进度、费率、状态和提交信息。 */
public record CoreOrderState(
        long orderId,
        ProductLine productLine,
        long userId,
        String instrumentId,
        CoreOrderSide side,
        long matchingPriceTicks,
        long quantitySteps,
        long executedQuantitySteps,
        boolean reduceOnly,
        CoreMarginMode marginMode,
        CorePositionSide positionSide,
        CoreOrderType orderType,
        CoreTimeInForce timeInForce,
        boolean postOnly,
        String clientOrderId,
        UUID commandId,
        long makerFeeRatePpm,
        long takerFeeRatePpm,
        long cumulativeFeeUnits,
        long executedValueHigh,
        long executedValueLow,
        long createdAtEpochMillis,
        long updatedAtEpochMillis,
        long clusterPosition,
        CoreOrderStatus status,
        long revision) {
    public CoreOrderState {
        if (orderId <= 0
                || productLine == null
                || userId <= 0
                || side == null
                || matchingPriceTicks < 0
                || quantitySteps <= 0
                || executedQuantitySteps < 0
                || executedQuantitySteps > quantitySteps
                || marginMode == null
                || positionSide == null
                || orderType == null
                || timeInForce == null
                || clientOrderId == null
                || clientOrderId.length() > 64
                || commandId == null
                || createdAtEpochMillis < 0
                || updatedAtEpochMillis < createdAtEpochMillis
                || clusterPosition < 0
                || postOnly
                        && (orderType != CoreOrderType.LIMIT || timeInForce != CoreTimeInForce.GTX)
                || status == null
                || revision <= 0) {
            throw new IllegalArgumentException("invalid order state");
        }
        instrumentId = InstrumentId.requireValid(instrumentId);
        CoreGuards.rejectIf(
                status == CoreOrderStatus.OPEN && executedQuantitySteps == quantitySteps,
                "open order must have remaining quantity");
    }

    public long priceTicks() {
        return productLine != ProductLine.SPOT && orderType == CoreOrderType.MARKET
                ? 0
                : matchingPriceTicks;
    }

    public long remainingQuantitySteps() {
        return Math.subtractExact(quantitySteps, executedQuantitySteps);
    }

    public CoreOrderState(
            long orderId,
            ProductLine productLine,
            long userId,
            String instrumentId,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            boolean reduceOnly,
            CoreOrderStatus status,
            long revision) {
        this(
                orderId,
                productLine,
                userId,
                instrumentId,
                side,
                priceTicks,
                quantitySteps,
                executedQuantitySteps,
                reduceOnly,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                false,
                "",
                new UUID(0, orderId),
                0,
                0,
                status,
                revision);
    }

    public CoreOrderState(
            long orderId,
            ProductLine productLine,
            long userId,
            String instrumentId,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            boolean postOnly,
            String clientOrderId,
            UUID commandId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            CoreOrderStatus status,
            long revision) {
        this(
                orderId,
                productLine,
                userId,
                instrumentId,
                side,
                priceTicks,
                quantitySteps,
                executedQuantitySteps,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                0,
                executedQuantitySteps == 0 ? 0 : -1,
                0,
                0,
                0,
                0,
                status,
                revision);
    }

    public CoreOrderState(
            long orderId,
            ProductLine productLine,
            long userId,
            String instrumentId,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderStatus status,
            long revision) {
        this(
                orderId,
                productLine,
                userId,
                instrumentId,
                side,
                priceTicks,
                quantitySteps,
                executedQuantitySteps,
                reduceOnly,
                marginMode,
                positionSide,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                false,
                "",
                new UUID(0, orderId),
                0,
                0,
                status,
                revision);
    }
}
