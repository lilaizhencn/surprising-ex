package com.surprising.aeron.service.order;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.position.Position;
import java.util.List;

public final class ReplaceOrderCheckEvent extends OrderCheckEvent implements AccountTask {
    private long sequence, userId, originalOrderId;
    private int matcherShard;
    private AmendOrderCommand amend;
    private ReplaceOrderCommand replace;
    private OrderCheckService.Context decision;
    private AccountBook accountBook;
    private IdIndex identities;
    private ReplaceOrderCheck orderCheck;

    public ReplaceOrderCheckEvent prepare(
            long sequence,
            long userId,
            long originalOrderId,
            AmendOrderCommand amend,
            ReplaceOrderCommand replace,
            OrderCheckService.Context decision,
            int matcherShard,
            AccountBook accountBook,
            IdIndex identities) {
        if (sequence <= 0
                || userId <= 0
                || originalOrderId <= 0
                || (amend == null) == (replace == null)
                || decision == null
                || accountBook == null
                || identities == null
                || matcherShard < 0
                || matcherShard >= accountBook.topology().matchingEngineCount())
            throw new IllegalArgumentException("invalid replacement admission");
        this.sequence = sequence;
        this.userId = userId;
        this.originalOrderId = originalOrderId;
        this.amend = amend;
        this.replace = replace;
        this.decision = decision;
        this.matcherShard = matcherShard;
        openInterestSteps = 0;
        this.accountBook = accountBook;
        this.identities = identities;
        orderCheck = null;
        rejection = null;
        completed = false;
        closeCapacityCancellations = List.of();
        return this;
    }

    @Override
    public void execute(AccountState lane) {
        CoreGuards.rejectStateIf(
                lane != accountBook.accountsForUser(userId),
                "replacement admission crossed Account Lane");
        accountBook.enterAccountCommandScope(lane);
        try {
            Order original = lane.order(originalOrderId);
            if (original == null) throw rejected("ORDER_NOT_FOUND", "order does not exist");
            if (original.userId() != userId)
                throw rejected("ORDER_OWNER_MISMATCH", "order belongs to another user");
            if (original.status() != CoreOrderStatus.OPEN)
                throw rejected("INVALID_COMMAND", "order is not replaceable");
            if (amend != null && original.orderType() != CoreOrderType.LIMIT)
                throw rejected("INVALID_COMMAND", "order is not amendable");
            PlaceOrderCommand command =
                    replace == null ? amendCommand(original) : replace.replacement();
            OrderCheckService.resolveInto(this, decision, userId, command);
            long positionKey =
                    identities.findPositionKeyValueInLane(
                            lane, userId, instrument(), positionSide());
            long required =
                    OrderCheckService.requiredReplacementReservationPrepared(
                            accountBook,
                            lane,
                            userId,
                            this,
                            openInterestSteps,
                            original,
                            identities.findClientKeyValueInLane(lane, userId, clientOrderId()),
                            positionKey,
                            decision.lifecycleSettled(),
                            decision.fundingInProgress());
            if (amend != null
                    && accountBook.productLine() == com.surprising.product.api.ProductLine.SPOT) {
                var reservation = lane.reservation(originalOrderId);
                CoreGuards.rejectStateIf(
                        reservation == null
                                || !reservationAsset()
                                        .equals(identities.asset(reservation.assetId())),
                        "spot amend original reservation is missing or mismatched");
                var balance = accountBook.balance(userId, reservation.assetId());
                if (balance == null)
                    throw rejected("BALANCE_NOT_FOUND", "required balance is missing");
                if (required > Math.addExact(balance.availableUnits(), reservation.reservedUnits()))
                    throw rejected(
                            "INSUFFICIENT_AVAILABLE_BALANCE",
                            "available balance is insufficient for amended order");
            }
            Position position = positionKey == 0 ? null : lane.position(positionKey);
            if (instrument().contractType().productLine().isDerivative()
                    && !reduceOnly()
                    && position != null
                    && position.signedQuantitySteps() != 0
                    && (position.signedQuantitySteps() > 0)
                            != (side()
                                    == com.surprising.aeron.protocol.CoreProtocolModels
                                            .CoreOrderSide.BUY)) {
                closeCapacityCancellations =
                        Position.CloseCapacity.conflictsFor(
                                lane,
                                userId,
                                symbolId(),
                                positionKey,
                                positionSide(),
                                side(),
                                originalOrderId,
                                quantitySteps());
            }
            var stpMode = accountBook.selfTradePreventionMode(userId);
            if (stpMode
                    == com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode
                            .CANCEL_AGGRESSOR) {
                if (lane.hasCrossingOppositeOrder(
                        userId,
                        symbolId(),
                        side(),
                        matchingPriceTicks(),
                        originalOrderId,
                        orderId())) {
                    throw new CoreStateRejectedException(
                            "SELF_TRADE_PREVENTED",
                            "replacement order rejected by self-trade prevention");
                }
            } else if (stpMode
                            == com.surprising.aeron.config.CoreRuntimeConfiguration
                                    .SelfTradePreventionMode.CANCEL_RESTING
                    || stpMode
                            == com.surprising.aeron.config.CoreRuntimeConfiguration
                                    .SelfTradePreventionMode.CANCEL_BOTH) {
                closeCapacityCancellations =
                        lane.preMatchingCancellations(
                                userId,
                                symbolId(),
                                side(),
                                matchingPriceTicks(),
                                originalOrderId,
                                orderId(),
                                closeCapacityCancellations);
            }
            var user = lane.user(userId);
            orderCheck =
                    new ReplaceOrderCheck(
                            userId,
                            originalOrderId,
                            original.revision(),
                            user == null ? 0 : user.revision(),
                            command,
                            this,
                            required);
        } catch (CoreStateRejectedException
                | ArithmeticException
                | IllegalArgumentException failure) {
            rejection = failure;
        } finally {
            accountBook.exitAccountCommandScope(lane);
        }
        lane.recordCommandOperation();
        completed = true;
    }

    private PlaceOrderCommand amendCommand(Order original) {
        return new PlaceOrderCommand(
                amend.replacementOrderId(),
                decision.instrument().instrumentId(),
                original.side(),
                amend.hasPriceTicks() ? amend.rawPriceTicks() : original.priceTicks(),
                amend.hasQuantitySteps()
                        ? amend.rawQuantitySteps()
                        : original.remainingQuantitySteps(),
                original.reduceOnly(),
                original.marginMode(),
                original.positionSide(),
                original.orderType(),
                amend.timeInForce() == null ? original.timeInForce() : amend.timeInForce(),
                amend.hasPostOnly() ? amend.isPostOnly() : original.postOnly(),
                amend.newClientOrderId() == null ? "" : amend.newClientOrderId());
    }

    public long coreSequence() {
        return sequence;
    }

    public ReplaceOrderCheck orderCheck() {
        requireComplete();
        return orderCheck;
    }

    @Override
    public void clear() {
        requireComplete();
        discard();
    }

    public void discard() {
        clearBaseOrderCheck();
        amend = null;
        replace = null;
        decision = null;
        accountBook = null;
        identities = null;
        orderCheck = null;
    }

    private void requireComplete() {
        CoreGuards.rejectStateIf(!completed, "replacement admission is incomplete");
    }

    private static CoreStateRejectedException rejected(String code, String message) {
        return new CoreStateRejectedException(code, message);
    }
}
