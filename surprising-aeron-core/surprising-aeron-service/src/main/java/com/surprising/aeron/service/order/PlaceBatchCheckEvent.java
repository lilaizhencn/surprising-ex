package com.surprising.aeron.service.order;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.settlement.TradeSettlementChanges;
import java.util.UUID;
import lombok.Getter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
public final class PlaceBatchCheckEvent implements AccountLaneCommand {
    @Getter private long coreSequence;
    private long timestamp, position;
    @Getter private long userId;
    private UUID commandId;
    private PendingOrderBatch source;
    private ResolvedPlaceOrder[] orders;
    private long[] clientKeys;
    @Getter private Order[] admittedOrders;
    @Getter private int itemCount;
    private int admittedCount;
    private int laneId;
    private int matcherShard;
    private AccountBook accountBook;
    private TradeSettlementChanges changes;
    private IdIndex identities;
    private UserAccount userBefore;
    private UserAccount userBeforeSlot;
    private RuntimeException rejection;
    private boolean completed;

    public PlaceBatchCheckEvent prepare(
            long coreSequence,
            long userId,
            UUID commandId,
            ResolvedPlaceOrder[] orders,
            long[] clientKeys,
            Order[] admittedOrders,
            int itemCount,
            int laneId,
            int matcherShard,
            AccountBook accountBook,
            TradeSettlementChanges changes,
            IdIndex identities,
            PendingOrderBatch source,
            long timestamp,
            long position) {
        if (timestamp < 0
                || position < 0
                || coreSequence <= 0
                || userId <= 0
                || commandId == null
                || orders == null
                || source == null
                || identities == null
                || clientKeys == null
                || admittedOrders == null
                || itemCount <= 0
                || itemCount > orders.length
                || itemCount > clientKeys.length
                || itemCount > admittedOrders.length
                || laneId < 0
                || matcherShard < 0
                || accountBook == null
                || matcherShard >= accountBook.topology().matchingEngineCount()
                || changes == null) {
            throw new IllegalArgumentException("invalid place batch admission event");
        }
        this.coreSequence = coreSequence;
        this.timestamp = timestamp;
        this.position = position;
        this.userId = userId;
        this.commandId = commandId;
        this.orders = orders;
        this.source = source;
        this.clientKeys = clientKeys;
        this.admittedOrders = admittedOrders;
        this.itemCount = itemCount;
        this.laneId = laneId;
        this.matcherShard = matcherShard;
        this.accountBook = accountBook;
        this.changes = changes;
        this.identities = identities;
        admittedCount = 0;
        rejection = null;
        completed = false;
        return this;
    }

    public void execute(AccountPartition lane) {
        CoreGuards.rejectStateIf(
                lane.laneId() != laneId || laneId != accountBook.topology().accountLaneId(userId),
                "place batch admission reached the wrong Account Lane");
        UserAccount currentUser = lane.user(userId);
        userBefore =
                currentUser == null
                        ? null
                        : (userBeforeSlot = currentUser.copyIntoCommandSlot(userBeforeSlot));
        try {
            accountBook.enterMatcherSettlementScope(lane, changes);
            lane.orderCheckIndexCapacity(Math.max(2, itemCount));
            try {
                for (int index = 0; index < itemCount; index++) {
                    var decision = source.decision(index);
                    ResolvedPlaceOrder order =
                            OrderCheckService.resolveInto(
                                    source.resolvedOrderSlot(index),
                                    decision.context(),
                                    userId,
                                    source.intent(index));
                    orders[index] = order;
                    int symbolId = order.symbolId();
                    int assetId =
                            accountBook.productLine().isDerivative()
                                    ? decision.settleAssetId()
                                    : order.side()
                                                    == com.surprising.aeron.protocol
                                                            .CoreProtocolModels.CoreOrderSide.BUY
                                            ? decision.quoteAssetId()
                                            : decision.baseAssetId();
                    long key =
                            IdIndex.clientKeyValue(
                                    identities.prepareClientKeyInLane(
                                            lane, userId, order.clientOrderId()));
                    clientKeys[index] = key;
                    long positionKey =
                            identities.findPositionKeyValueInLane(
                                    lane, userId, order.instrument(), order.positionSide());
                    if (accountBook.productLine().isDerivative() && positionKey != 0) {
                        var position = lane.position(positionKey);
                        if (position != null
                                && position.signedQuantitySteps() != 0
                                && (position.signedQuantitySteps() > 0)
                                        != (order.side()
                                                == com.surprising.aeron.protocol.CoreProtocolModels
                                                        .CoreOrderSide.BUY)) {
                            var summary =
                                    lane.orderCheckSummary(
                                            symbolId,
                                            userId,
                                            order.positionSide(),
                                            order.side(),
                                            order.marginMode());
                            if (summary.reduceOnlyQuantity() > 0
                                    && Math.addExact(
                                                    Math.addExact(
                                                            summary.pendingQuantity(),
                                                            summary.reduceOnlyQuantity()),
                                                    order.quantitySteps())
                                            > Math.absExact(position.signedQuantitySteps()))
                                throw new CoreStateRejectedException(
                                        "CLOSE_CAPACITY_REQUIRES_ORDERED_ADMISSION",
                                        "close commitments require ordered cancellation");
                        }
                    }
                    long requiredReservation =
                            OrderCheckService.requiredReservationPrepared(
                                    accountBook,
                                    lane,
                                    userId,
                                    order,
                                    decision.openInterestSteps(),
                                    key,
                                    positionKey,
                                    decision.context().lifecycleSettled(),
                                    decision.context().fundingInProgress());
                    accountBook.placeOrderInLane(
                            lane,
                            userId,
                            order,
                            commandId,
                            requiredReservation,
                            clientKeys[index],
                            symbolId,
                            assetId,
                            coreSequence,
                            null,
                            timestamp,
                            position);
                    Order live = lane.order(order.orderId());
                    admittedOrders[index] = source.captureAdmittedOrder(index, live);
                    admittedCount++;
                }
                changes.prepareOrderCheckLane(laneId);
            } finally {
                lane.orderCheckIndexCapacity(2);
                accountBook.exitMatcherSettlementScope(lane, changes);
            }
        } catch (CoreStateRejectedException
                | ArithmeticException
                | IllegalArgumentException failure) {
            accountBook.rollbackPlaceBatchOrderCheckInLane(
                    lane, userId, coreSequence, orders, clientKeys, admittedCount, userBefore);
            for (int i = 0; i < itemCount; i++) {
                if (clientKeys[i] != 0 && orders[i] != null && orders[i].hasIntent()) {
                    identities.rollbackClientKeyInLane(
                            lane, userId, orders[i].clientOrderId(), clientKeys[i]);
                }
                clientKeys[i] = 0;
            }
            admittedCount = 0;
            rejection = failure;
        }
        lane.recordCommandOperation();
        completed = true;
    }

    public void clear() {
        CoreGuards.rejectStateIf(
                !complete() || changes != null,
                "cannot recycle an incomplete place batch admission");
        source = null;
        orders = null;
        clientKeys = null;
        admittedOrders = null;
        userBefore = null;
        if (userBeforeSlot != null) userBeforeSlot.clearCommandSlot();
        accountBook = null;
        identities = null;
        rejection = null;
        itemCount = 0;
        admittedCount = 0;
        matcherShard = 0;
    }

    public boolean complete() {
        return completed;
    }

    public RuntimeException rejection() {
        CoreGuards.rejectStateIf(!complete(), "place batch admission is incomplete");
        return rejection;
    }

    public UserAccount userBefore() {
        CoreGuards.rejectStateIf(!complete(), "place batch admission is incomplete");
        return userBefore;
    }

    Order admittedOrder(int index) {
        return admittedOrders[index];
    }

    ResolvedPlaceOrder order(int index) {
        return orders[index];
    }

    public TradeSettlementChanges takeChanges() {
        CoreGuards.rejectStateIf(
                !complete() || changes == null, "place batch admission changes are unavailable");
        TradeSettlementChanges value = changes;
        changes = null;
        return value;
    }

    public void copyBalanceBeforeTo(AccountTransactionRollback.BalancePatches target) {
        CoreGuards.rejectStateIf(
                !complete() || changes == null || target == null,
                "place batch admission changes are unavailable");
        changes.copyBalanceBeforeTo(target);
    }

    public TradeSettlementChanges discardChanges() {
        TradeSettlementChanges value = changes;
        changes = null;
        completed = true;
        return value;
    }
}
