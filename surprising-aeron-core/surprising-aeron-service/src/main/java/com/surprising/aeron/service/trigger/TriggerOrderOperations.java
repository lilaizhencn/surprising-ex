package com.surprising.aeron.service.trigger;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreTriggerOrderState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.UserAccount;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.trigger.command.TriggerOrderCommands;

/** 条件单在 AccountBook 中的生命周期和准入校验业务操作。 */
public final class TriggerOrderOperations {
    private final AccountBook accountBook;

    public TriggerOrderOperations(AccountBook accountBook) {
        this.accountBook = accountBook;
    }

    public void upsertTriggerOrder(
            long userId,
            CoreTriggerOrderStateView view,
            int symbolId,
            long positionKey,
            boolean instrumentSettled) {
        accountBook.requireRevisionCapacity();
        CoreTriggerOrderState trigger =
                prepareTriggerPlacement(userId, view, symbolId, positionKey, instrumentSettled);
        accountBook.putTriggerOrder(trigger);
        accountBook.incrementCommandRevision();
    }

    public void placeOcoPair(
            long userId,
            CoreTriggerOrderStateView takeProfit,
            CoreTriggerOrderStateView stopLoss,
            int symbolId,
            long positionKey,
            boolean instrumentSettled) {
        TriggerOrderCommands.validateOcoPair(takeProfit, stopLoss);
        var first =
                prepareTriggerPlacement(
                        userId, takeProfit, symbolId, positionKey, instrumentSettled);
        var second =
                prepareTriggerPlacement(userId, stopLoss, symbolId, positionKey, instrumentSettled);
        Math.addExact(accountBook.revision(), 2);
        accountBook.putTriggerOrder(first);
        accountBook.putTriggerOrder(second);
        accountBook.incrementCommandRevision();
        accountBook.incrementCommandRevision();
    }

    public CoreTriggerOrderState prepareTriggerPlacement(
            long userId,
            CoreTriggerOrderStateView view,
            int symbolId,
            long positionKey,
            boolean instrumentSettled) {
        CoreGuards.rejectIf(
                view == null || userId <= 0 || symbolId < 0 || positionKey < 0,
                "invalid prepared runtime trigger order update");
        accountBook.assertOwner();
        if (view.userId() != userId || view.productLine() != accountBook.productLine()) {
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_OWNER_MISMATCH", "trigger order owner mismatch");
        }
        if (view.clientTriggerOrderId().isBlank()) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "clientTriggerOrderId is required");
        }
        CoreInstrument instrument = accountBook.instrument(view.instrumentId());
        if (instrument == null) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_FOUND", "trigger order instrument does not exist");
        }
        if (instrumentSettled) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_SETTLED", "instrument is already settled");
        }
        if (accountBook.triggerOrder(view.triggerOrderId()) != null) {
            throw new CoreStateRejectedException(
                    "DUPLICATE_TRIGGER_ORDER_ID", "trigger order already exists");
        }
        if (accountBook.hasTriggerClient(userId, view.clientTriggerOrderId())) {
            throw new CoreStateRejectedException(
                    "DUPLICATE_CLIENT_TRIGGER_ORDER_ID", "clientTriggerOrderId already exists");
        }
        validateTriggerPlacement(userId, symbolId, positionKey, view);
        return CoreTriggerOrderState.from(view, instrument);
    }

    private void validateTriggerPlacement(
            long userId, int symbolId, long positionKey, CoreTriggerOrderStateView view) {
        UserAccount user = accountBook.user(userId);
        if (user == null)
            throw new CoreStateRejectedException("USER_NOT_FOUND", "user does not exist");
        if (!accountBook.productLine().isDerivative()) return;
        if (user.positionMode() == CorePositionMode.ONE_WAY && view.positionSide().hedgeSide()
                || user.positionMode() == CorePositionMode.HEDGE
                        && !view.positionSide().hedgeSide()) {
            throw new CoreStateRejectedException(
                    "POSITION_MODE_MISMATCH",
                    "trigger position side does not match user position mode");
        }
        Position position = accountBook.position(positionKey);
        if (position == null || position.signedQuantitySteps() == 0) {
            throw new CoreStateRejectedException(
                    "TRIGGER_POSITION_REQUIRED", "trigger order requires an open position");
        }
        if (position.marginMode() != view.marginMode()) {
            throw new CoreStateRejectedException(
                    "POSITION_MARGIN_ADJUSTMENT_INVALID",
                    "trigger margin mode does not match position");
        }
        CoreOrderSide closeSide =
                position.signedQuantitySteps() > 0 ? CoreOrderSide.SELL : CoreOrderSide.BUY;
        if (view.side() != closeSide) {
            throw new CoreStateRejectedException(
                    "TRIGGER_SIDE_NOT_REDUCING",
                    "trigger order side must reduce the current position");
        }
        if (view.triggerType() == CoreTriggerOrderType.TAKE_PROFIT
                || view.triggerType() == CoreTriggerOrderType.STOP_LOSS) {
            int existingCount = accountBook.openTriggerCountByType(userId, view);
            if (existingCount >= AccountBook.MAX_POSITION_TP_SL_TIERS_PER_TYPE) {
                throw new CoreStateRejectedException(
                        "TRIGGER_CLOSE_CAPACITY_EXCEEDED",
                        "at most "
                                + AccountBook.MAX_POSITION_TP_SL_TIERS_PER_TYPE
                                + " "
                                + view.triggerType().name().toLowerCase()
                                + " tiers are allowed per position");
            }
        }
        long openReduceOnly =
                accountBook.openReduceOnlyQuantity(
                        userId, symbolId, view.positionSide(), closeSide, view.marginMode());
        long projectedTriggerCapacity = accountBook.projectedTriggerCapacity(userId, view);
        if (Math.addExact(openReduceOnly, projectedTriggerCapacity)
                > Math.absExact(position.signedQuantitySteps())) {
            throw new CoreStateRejectedException(
                    "TRIGGER_CLOSE_CAPACITY_EXCEEDED",
                    "trigger order quantity exceeds available position");
        }
    }

    public boolean cancelTriggerOrder(long userId, long triggerOrderId) {
        requireTriggerInput(userId, triggerOrderId);
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (current.userId() != userId) {
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_OWNER_MISMATCH", "trigger order owner mismatch");
        }
        if (!current.status().open()) return false;
        updateTriggerOrder(
                current,
                CoreTriggerOrderStatus.CANCELED,
                0,
                current.triggerSequence(),
                current.triggeredPriceTicks(),
                current.rejectReason(),
                current.updatedAtEpochMillis());
        return true;
    }

    public boolean cancelPendingTriggerOrderForCommit(long triggerId) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerId);
        if (current.status() != CoreTriggerOrderStatus.PENDING) return false;
        accountBook.putTriggerOrder(current.toPendingCancellation());
        return true;
    }

    public boolean claimTriggerOrder(
            long triggerOrderId,
            long triggerSequence,
            long triggeredPriceTicks,
            long triggeredAtEpochMillis) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (current.status() != CoreTriggerOrderStatus.PENDING) return false;
        updateTriggerOrder(
                current,
                CoreTriggerOrderStatus.TRIGGERING,
                0,
                triggerSequence,
                triggeredPriceTicks,
                current.rejectReason(),
                triggeredAtEpochMillis);
        return true;
    }

    public boolean completeTriggerOrder(
            long triggerOrderId,
            boolean success,
            long placedOrderId,
            String rejectReason,
            long completedAtEpochMillis) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (current.status() != CoreTriggerOrderStatus.TRIGGERING) return false;
        updateTriggerOrder(
                current,
                success ? CoreTriggerOrderStatus.TRIGGERED : CoreTriggerOrderStatus.TRIGGER_FAILED,
                placedOrderId,
                current.triggerSequence(),
                current.triggeredPriceTicks(),
                rejectReason,
                completedAtEpochMillis);
        return true;
    }

    public boolean updateTrailingTriggerOrder(
            long triggerOrderId,
            long highestPriceTicks,
            long lowestPriceTicks,
            long activatedAtEpochMillis) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (!current.status().open() || current.triggerType() != CoreTriggerOrderType.TRAILING_STOP)
            return false;
        accountBook.putTriggerOrder(
                new CoreTriggerOrderState(
                        current.triggerOrderId(),
                        current.userId(),
                        current.clientTriggerOrderId(),
                        current.ocoGroupId(),
                        current.instrument(),
                        current.side(),
                        current.triggerType(),
                        current.triggerCondition(),
                        current.triggerPriceTicks(),
                        current.activationPriceTicks(),
                        current.callbackRatePpm(),
                        highestPriceTicks,
                        lowestPriceTicks,
                        activatedAtEpochMillis,
                        current.orderType(),
                        current.timeInForce(),
                        current.priceTicks(),
                        current.quantitySteps(),
                        current.marginMode(),
                        current.positionSide(),
                        current.status(),
                        current.placedOrderId(),
                        current.triggerSequence(),
                        current.triggeredPriceTicks(),
                        current.rejectReason(),
                        current.expiresAtEpochMillis(),
                        current.triggeredAtEpochMillis(),
                        current.createdAtEpochMillis(),
                        Math.max(current.updatedAtEpochMillis(), activatedAtEpochMillis),
                        Math.incrementExact(current.revision()),
                        current.priceSource()));
        accountBook.incrementCommandRevision();
        return true;
    }

    public boolean expireTriggerOrder(long triggerOrderId, long expiredAtEpochMillis) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (current.status() != CoreTriggerOrderStatus.PENDING
                || current.expiresAtEpochMillis() == 0
                || current.expiresAtEpochMillis() > expiredAtEpochMillis) return false;
        updateTriggerOrder(
                current,
                CoreTriggerOrderStatus.EXPIRED,
                0,
                current.triggerSequence(),
                current.triggeredPriceTicks(),
                current.rejectReason(),
                expiredAtEpochMillis);
        return true;
    }

    public boolean retryTriggerOrder(
            long triggerOrderId, long staleBeforeEpochMillis, long retryAtEpochMillis) {
        CoreTriggerOrderState current = requireTriggerOrder(triggerOrderId);
        if (current.status() != CoreTriggerOrderStatus.TRIGGERING
                || current.updatedAtEpochMillis() > staleBeforeEpochMillis) return false;
        updateTriggerOrder(
                current,
                CoreTriggerOrderStatus.PENDING,
                0,
                0,
                0,
                current.rejectReason(),
                retryAtEpochMillis);
        return true;
    }

    private void updateTriggerOrder(
            CoreTriggerOrderState current,
            CoreTriggerOrderStatus status,
            long placedOrderId,
            long triggerSequence,
            long triggeredPriceTicks,
            String rejectReason,
            long updatedAt) {
        accountBook.requireRevisionCapacity();
        accountBook.putTriggerOrder(
                current.transition(
                        status,
                        placedOrderId,
                        triggerSequence,
                        triggeredPriceTicks,
                        rejectReason,
                        updatedAt));
        accountBook.incrementCommandRevision();
    }

    private CoreTriggerOrderState requireTriggerOrder(long triggerOrderId) {
        CoreGuards.rejectIf(triggerOrderId <= 0, "invalid runtime trigger order");
        accountBook.assertOwner();
        CoreTriggerOrderState current = accountBook.triggerOrder(triggerOrderId);
        if (current == null)
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_NOT_FOUND", "trigger order not found");
        return current;
    }

    private static void requireTriggerInput(long userId, long triggerOrderId) {
        CoreGuards.rejectIf(userId <= 0 || triggerOrderId <= 0, "invalid runtime trigger order");
    }
}
