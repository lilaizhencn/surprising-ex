package com.surprising.aeron.service.settlement;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.model.CoreTriggerOrderState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderStatus;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.change.AccountPartitionCommit;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.treasury.FundsTotal;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** 下单步骤 4.2–4.6 的可复用结算事件；ready 还等待发布方交出租约，清理前须交出 changes。 */

/** 下单步骤 4.4 与 4.6 的结算变化缓冲。完成交接后供财务核对和 Owner 收集。权威账户仍在 AccountPartition，缓冲只在当前事件租约内有效，清空保留容量。 */
@Accessors(fluent = true, chain = false)
public final class TradeSettlementChanges {
    private static final AccountPartitionCommit.Delta EMPTY_LANE_DELTA =
            new AccountPartitionCommit.Delta();
    private static final AccountTransactionRollback.BalancePatches EMPTY_BALANCE_PATCHES =
            new AccountTransactionRollback.BalancePatches();
    private static final FundsTotal EMPTY_FUNDS_DELTA = new FundsTotal();
    private static final LongLongHashMap EMPTY_USER_REVISIONS = new LongLongHashMap();
    @Getter boolean directPositionIdentities;
    @Getter @Setter boolean inUse;
    @Getter final int ringIndex;
    @Getter @Setter long activeLaneMask;
    final AccountPartitionCommit.Delta[] laneDeltas;
    public final AccountTransactionRollback.BalancePatches[] balancePatches;
    final FundsTotal[] laneFundsDeltas;
    final LongLongHashMap[] userRevisionDeltas;

    public TradeSettlementChanges(int laneCount) {
        this(laneCount, -1);
    }

    public TradeSettlementChanges(int laneCount, int ringIndex) {
        this.ringIndex = ringIndex;
        laneDeltas = new AccountPartitionCommit.Delta[laneCount];
        balancePatches = new AccountTransactionRollback.BalancePatches[laneCount];
        laneFundsDeltas = new FundsTotal[laneCount];
        userRevisionDeltas = new LongLongHashMap[laneCount];
        java.util.Arrays.fill(laneDeltas, EMPTY_LANE_DELTA);
        java.util.Arrays.fill(balancePatches, EMPTY_BALANCE_PATCHES);
        java.util.Arrays.fill(laneFundsDeltas, EMPTY_FUNDS_DELTA);
        java.util.Arrays.fill(userRevisionDeltas, EMPTY_USER_REVISIONS);
    }

    public void ensureActiveLanes(long laneMask) {
        while (laneMask != 0) {
            int laneId = Long.numberOfTrailingZeros(laneMask);
            laneMask &= laneMask - 1;
            if (laneDeltas[laneId] == EMPTY_LANE_DELTA)
                laneDeltas[laneId] = new AccountPartitionCommit.Delta();
            if (balancePatches[laneId] == EMPTY_BALANCE_PATCHES)
                balancePatches[laneId] = new AccountTransactionRollback.BalancePatches();
            if (laneFundsDeltas[laneId] == EMPTY_FUNDS_DELTA)
                laneFundsDeltas[laneId] = new FundsTotal();
            if (userRevisionDeltas[laneId] == EMPTY_USER_REVISIONS)
                userRevisionDeltas[laneId] = new LongLongHashMap();
        }
    }

    public void addUserRevision(int laneId, long userId, long count) {
        userRevisionDeltas[laneId].addToValue(userId, count);
    }

    void applyUserRevisions(int laneId, AccountPartition lane) {
        LongLongHashMap deltas = userRevisionDeltas[laneId];
        if (deltas.isEmpty()) return;
        lane.applyUserRevisions(deltas, laneDeltas[laneId]);
        deltas.clear();
    }

    public void ensureOrderCheckCapacity(int laneId, int expectedOrders) {
        if (expectedOrders <= 0) return;
        ensureActiveLanes(1L << laneId);
        laneDeltas[laneId].ensureOrderCheckCapacity(expectedOrders);
        laneDeltas[laneId].ensureTerminalCapacity(expectedOrders);
    }

    public void ensureOrderCapacity(int expectedOrders, long laneMask) {
        if (expectedOrders <= 0) return;
        activeLaneMask |= laneMask;
        ensureActiveLanes(laneMask);
        while (laneMask != 0) {
            int laneId = Long.numberOfTrailingZeros(laneMask);
            laneMask &= laneMask - 1;
            laneDeltas[laneId].ensureOrderCapacity(expectedOrders);
            laneDeltas[laneId].ensureTerminalCapacity(expectedOrders);
        }
    }

    public void prepareLaneTerminal(
            int laneId, IdIndex identities, AccountPartition lane, long sequence) {
        applyUserRevisions(laneId, lane);
        AccountPartitionCommit.Delta changes = laneDeltas[laneId];
        for (int index = 0; index < changes.orders().size(); index++) {
            long orderId = changes.orders().keyAt(index);
            Order order = changes.orders().valueAt(index);
            if (order == null || !order.status().terminal()) continue;
            changes.recordTerminalOrder(order);
            OrderFundsReservation reservation = lane.reservation(orderId);
            if (reservation != null && reservation.reservedUnits() != 0) continue;
            if (reservation != null) {
                lane.removeReservationValue(orderId);
                lane.removeReservationId(order.userId(), orderId);
                changes.removeReservationRoute(orderId);
            }
            if (order.status() == CoreOrderStatus.REJECTED) continue;
            lane.retireAlgoChild(identities, order, changes);
            Order removed = lane.removeOrder(orderId);
            if (removed != null) {
                changes.removeOrderRoute(orderId);
                if (removed.retireForReuse(sequence)) changes.retiredOrder(removed);
            }
            lane.releaseOrderClientIdentities(identities, orderId, order.userId());
            lane.removeClientOrdersForOrder(order.userId(), orderId);
        }
        for (int positionIndex = 0; positionIndex < changes.positions().size(); positionIndex++) {
            Position position = changes.positions().valueAt(positionIndex);
            if (position != null && position.signedQuantitySteps() == 0) {
                LongHashSet ids = lane.triggerIds(position.userId());
                if (ids != null && !ids.isEmpty()) {
                    String instrumentId = identities.instrumentId(position.symbolId());
                    var iterator = ids.longIterator();
                    while (iterator.hasNext()) {
                        long id = iterator.next();
                        CoreTriggerOrderState trigger = lane.triggerOrder(id);
                        if (trigger == null
                                || trigger.status() != CoreTriggerOrderStatus.PENDING
                                || trigger.positionSide() != position.positionSide()
                                || trigger.marginMode() != position.marginMode()
                                || !instrumentId.equals(trigger.instrumentId())) continue;
                        CoreTriggerOrderState canceled = trigger.toPendingCancellation();
                        lane.putTrigger(canceled);
                        changes.putTrigger(id, canceled);
                        changes.closedTriggerCount(
                                Math.incrementExact(changes.closedTriggerCount()));
                    }
                }
            }
        }
        changes.preparePositionRetirement(lane);
        changes.preparePublication();
        AccountBook.prepareBalanceFundsDelta(balancePatches[laneId], laneFundsDeltas[laneId]);
    }

    public void prepareOrderCheckLane(int laneId) {
        AccountBook.prepareBalanceFundsDelta(balancePatches[laneId], laneFundsDeltas[laneId]);
    }

    public void copyBalanceBeforeTo(AccountTransactionRollback.BalancePatches target) {
        CoreGuards.rejectIf(target == null, "balance capture target is required");
        for (int laneId = 0; laneId < balancePatches.length; laneId++) {
            AccountTransactionRollback.BalancePatches source = balancePatches[laneId];
            if (source == EMPTY_BALANCE_PATCHES) continue;
            target.mergeBefore(source);
        }
    }

    public void appendFundsDelta(long laneMask, FundsTotal target) {
        CoreGuards.rejectIf(target == null, "funds accumulator is required");
        long lanes = laneMask;
        while (lanes != 0) {
            int laneId = Long.numberOfTrailingZeros(lanes);
            lanes &= lanes - 1;
            target.add(laneFundsDeltas[laneId]);
        }
    }

    public void returnRetiredOrders(AccountBook accountBook) {
        long lanes = activeLaneMask;
        while (lanes != 0) {
            int laneId = Long.numberOfTrailingZeros(lanes);
            lanes &= lanes - 1;
            laneDeltas[laneId].returnRetiredOrders(accountBook.accountLane(laneId));
        }
    }

    public void clear() {
        directPositionIdentities = false;
        long lanes = activeLaneMask;
        while (lanes != 0) {
            int lane = Long.numberOfTrailingZeros(lanes);
            lanes &= lanes - 1;
            userRevisionDeltas[lane].clear();
            laneDeltas[lane].clear();
            balancePatches[lane].clear();
            laneFundsDeltas[lane].clear();
        }
        activeLaneMask = 0;
    }

    public AccountPartitionCommit.Delta laneDelta(int index) {
        return laneDeltas[index];
    }

    public AccountTransactionRollback.BalancePatches balancePatch(int index) {
        return balancePatches[index];
    }

    public int balancePatchCount() {
        return balancePatches.length;
    }
}
