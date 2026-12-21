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

/** 下单步骤 4.4 与 4.6 的结算变化缓冲。完成交接后供财务核对和 Owner 收集。权威账户仍在 AccountPartition，缓冲只在当前事件租约内有效，清空保留容量。 */
@Accessors(fluent = true, chain = false)
public final class TradeSettlementChanges {
    @Getter boolean directPositionIdentities;
    @Getter @Setter boolean inUse;
    @Getter final int ringIndex;

    @Getter
    private final AccountPartitionCommit.Delta laneDelta = new AccountPartitionCommit.Delta();

    @Getter
    private final AccountTransactionRollback.BalancePatches balancePatch =
            new AccountTransactionRollback.BalancePatches();

    private final FundsTotal fundsDelta = new FundsTotal();
    final LongLongHashMap userRevisionDeltas = new LongLongHashMap();

    public TradeSettlementChanges() {
        this(-1);
    }

    public TradeSettlementChanges(int ringIndex) {
        this.ringIndex = ringIndex;
    }

    public void addUserRevision(long userId, long count) {
        userRevisionDeltas.addToValue(userId, count);
    }

    void applyUserRevisions(AccountPartition lane) {
        if (userRevisionDeltas.isEmpty()) return;
        lane.applyUserRevisions(userRevisionDeltas, laneDelta);
        userRevisionDeltas.clear();
    }

    public void ensureOrderCheckCapacity(int expectedOrders) {
        if (expectedOrders <= 0) return;
        laneDelta.ensureOrderCheckCapacity(expectedOrders);
        laneDelta.ensureTerminalCapacity(expectedOrders);
    }

    public void ensureOrderCapacity(int expectedOrders) {
        if (expectedOrders <= 0) return;
        laneDelta.ensureOrderCapacity(expectedOrders);
        laneDelta.ensureTerminalCapacity(expectedOrders);
    }

    public void prepareLaneTerminal(IdIndex identities, AccountPartition lane, long sequence) {
        applyUserRevisions(lane);
        AccountPartitionCommit.Delta changes = laneDelta;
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
        prepareFundsDelta();
    }

    public void prepareFundsDelta() {
        AccountBook.prepareBalanceFundsDelta(balancePatch, fundsDelta);
    }

    public void copyBalanceBeforeTo(AccountTransactionRollback.BalancePatches target) {
        CoreGuards.rejectIf(target == null, "balance capture target is required");
        target.mergeBefore(balancePatch);
    }

    public void appendFundsDelta(FundsTotal target) {
        CoreGuards.rejectIf(target == null, "funds accumulator is required");
        target.add(fundsDelta);
    }

    public void returnRetiredOrders(AccountBook accountBook) {
        laneDelta.returnRetiredOrders(accountBook.accountLane(0));
    }

    public void clear() {
        directPositionIdentities = false;
        userRevisionDeltas.clear();
        laneDelta.clear();
        balancePatch.clear();
        fundsDelta.clear();
    }
}
