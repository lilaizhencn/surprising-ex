package com.surprising.aeron.model;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;

/** 一笔强平从风险计划、撤单处理到执行及补亏的不可变记录。 */
public record CoreLiquidationState(
        long liquidationId,
        long userId,
        String instrumentId,
        CoreMarginMode marginMode,
        CorePositionSide positionSide,
        long triggerPriceSequence,
        long signedQuantitySteps,
        long closeQuantitySteps,
        long deficitUnits,
        long executionPriceTicks,
        long liquidationFeeRatePpm,
        long liquidationFeeUnits,
        Status status,
        long nextCancelOrderId) {
    public CoreLiquidationState {
        instrumentId = InstrumentId.requireValid(instrumentId);
        if (liquidationId <= 0
                || userId <= 0
                || marginMode == null
                || positionSide == null
                || triggerPriceSequence <= 0
                || signedQuantitySteps == 0
                || closeQuantitySteps <= 0
                || closeQuantitySteps > Math.absExact(signedQuantitySteps)
                || deficitUnits < 0
                || executionPriceTicks < 0
                || liquidationFeeRatePpm < 0
                || liquidationFeeRatePpm > 1_000_000
                || liquidationFeeUnits < 0
                || status == null
                || nextCancelOrderId < 0
                || status == Status.COMPLETED && deficitUnits != 0
                || (status == Status.PLANNED || status == Status.CANCELED)
                        && (executionPriceTicks != 0
                                || liquidationFeeRatePpm != 0
                                || liquidationFeeUnits != 0)
                || (status != Status.ORDERED && nextCancelOrderId != 0)) {
            throw new IllegalArgumentException("invalid liquidation state");
        }
    }

    public CoreLiquidationState(
            long liquidationId,
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long triggerPriceSequence,
            long signedQuantitySteps,
            long closeQuantitySteps,
            long deficitUnits,
            long executionPriceTicks,
            long liquidationFeeRatePpm,
            long liquidationFeeUnits,
            Status status) {
        this(
                liquidationId,
                userId,
                instrumentId,
                marginMode,
                positionSide,
                triggerPriceSequence,
                signedQuantitySteps,
                closeQuantitySteps,
                deficitUnits,
                executionPriceTicks,
                liquidationFeeRatePpm,
                liquidationFeeUnits,
                status,
                0);
    }

    public CoreLiquidationState(
            long liquidationId,
            long userId,
            String instrumentId,
            long triggerPriceSequence,
            long closeQuantitySteps,
            long deficitUnits,
            Status status) {
        this(
                liquidationId,
                userId,
                instrumentId,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                triggerPriceSequence,
                closeQuantitySteps,
                closeQuantitySteps,
                deficitUnits,
                0,
                0,
                0,
                status,
                0);
    }

    /** 强平流程的业务阶段。有剩余亏空时，平仓执行完也不能算整个流程结束。 */
    public enum Status {
        PLANNED,
        ORDERED,
        COMPLETED,
        INSURANCE_REQUIRED,
        ADL_REQUIRED,
        CANCELED
    }

    public boolean terminal() {
        return status == Status.CANCELED || status == Status.COMPLETED;
    }

    public CoreLiquidationState ordered(long nextOrderId) {
        CoreGuards.rejectIf(nextOrderId <= 0, "next cancellation order id must be positive");
        return new CoreLiquidationState(
                liquidationId,
                userId,
                instrumentId,
                marginMode,
                positionSide,
                triggerPriceSequence,
                signedQuantitySteps,
                closeQuantitySteps,
                deficitUnits,
                executionPriceTicks,
                liquidationFeeRatePpm,
                liquidationFeeUnits,
                Status.ORDERED,
                nextOrderId);
    }
}
