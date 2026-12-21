package com.surprising.aeron.service.core;

import com.surprising.aeron.config.LaneTopology;
import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreStateModels.CoreLeverageKey;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.snapshot.state.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.eclipse.collections.impl.map.mutable.primitive.*;

/** 账户快照视图、快照捕获恢复与命令回滚协作器。 */
final class AccountSnapshotViews {
    private final AccountBook book;

    AccountSnapshotViews(AccountBook book) {
        this.book = book;
    }

    Map<CoreLeverageKey, Long> leveragesForRuntime() {
        book.assertOwner();
        return book.accountLane.leveragesSnapshot();
    }

    Map<Long, CoreAlgoOrderState> algoOrdersForRuntime() {
        book.assertOwner();
        TreeMap<Long, CoreAlgoOrderState> values = new TreeMap<>();
        book.accountLane.forEachAlgoOrder(values::put);
        return values;
    }

    Map<Long, CoreTriggerOrderState> triggerOrdersForRuntime() {
        book.assertOwner();
        TreeMap<Long, CoreTriggerOrderState> values = new TreeMap<>();
        book.accountLane.forEachTriggerOrder(values::put);
        return values;
    }

    LongObjectHashMap<UserAccount> usersForSnapshot() {
        return book.accountLane.usersSnapshot();
    }

    LongObjectHashMap<IntObjectHashMap<AccountBalance>> balancesForSnapshot() {
        return book.accountLane.balancesSnapshot();
    }

    LongObjectHashMap<Order> ordersForSnapshot() {
        LongObjectHashMap<Order> values = new LongObjectHashMap<>();
        book.accountLane.forEachOrder(values::put);
        return values;
    }

    LongObjectHashMap<OrderFundsReservation> reservationsForSnapshot() {
        LongObjectHashMap<OrderFundsReservation> values = new LongObjectHashMap<>();
        book.accountLane.forEachReservation(values::put);
        return values;
    }

    LongObjectHashMap<LongLongHashMap> clientOrderIndexForSnapshot() {
        return book.accountLane.clientOrdersSnapshot();
    }

    LongObjectHashMap<Position> positionsForSnapshot() {
        return book.accountLane.positionsSnapshot();
    }

    LongObjectHashMap<RiskScanner.LiquidationOrder> liquidationsForSnapshot() {
        return book.accountLane.liquidationsSnapshot();
    }

    IntObjectHashMap<MarkPrice> markPricesForSnapshot() {
        return book.markPrices;
    }

    LongObjectHashMap<RiskMarginCalculator.Snapshot> riskSnapshotsForSnapshot() {
        return book.accountLane.riskSnapshotsSnapshot();
    }

    IntObjectHashMap<RiskScanner.State> riskScansForSnapshot() {
        return book.riskScans;
    }

    List<AccountLaneSnapshot> accountLaneSnapshots(
            long fenceSequence, TradingCoreState globalState) {
        book.assertOwner();
        CoreGuards.rejectIf(
                globalState == null || globalState.productLine() != book.productLine,
                "global snapshot state is required");
        book.pendingReservations.assertPendingReservationCounts();
        AccountLaneSnapshot snapshot = book.onLane(0, lane -> lane.snapshot(fenceSequence));
        AccountPartition lane = book.accountLane;
        CoreGuards.rejectStateIf(
                lane.revision() != snapshot.revision()
                        || lane.appliedSequence() != snapshot.appliedSequence()
                        || lane.committedSequence() != snapshot.committedSequence()
                        || lane.localStateHash() != snapshot.localStateHash()
                        || lane.localFundsHash() != snapshot.localFundsHash(),
                "account lane changed during snapshot capture");
        return List.of(snapshot);
    }

    boolean hasUnfinishedSettlementRing() {
        book.assertOwner();
        return book.controlLanes.pending();
    }

    void requireSnapshotFenceReady() {
        book.assertOwner();
        CoreGuards.rejectStateIf(book.controlLanes.pending(), "control Lane work is unfinished");
        book.pendingReservations.assertPendingReservationCounts();
        CoreGuards.rejectStateIf(
                book.pendingReservations.totalPendingReservations() != 0
                        || !book.pendingReservations.sequenceIndexEmpty()
                        || !book.pendingReservations.pendingUserIndexEmpty()
                        || book.snapshotProjectionStateDirty(),
                "runtime contains unfinished reservation or patch work");
    }

    void restoreAccountLaneSnapshots(
            List<AccountLaneSnapshot> snapshots, long fenceSequence, TradingCoreState globalState) {
        book.assertOwner();
        validateAccountLaneSnapshotManifest(snapshots, fenceSequence, globalState, book.topology);
        AccountLaneSnapshot snapshot = snapshots.getFirst();
        book.onLane(
                0,
                lane -> {
                    for (long userId : snapshot.userIds())
                        CoreGuards.rejectIf(
                                lane.user(userId) == null,
                                "account lane contains an incorrectly routed user");
                    lane.forEachUserId(userId ->
                            CoreGuards.rejectIf(
                                    !lane.owns(userId),
                                    "runtime user is absent from its account lane"));
                    lane.restore(snapshot);
                    book.publishLaneCommittedSequence(lane);
                    return null;
                });
        book.pendingReservations.clearRestoredPendingReservations();
    }

    static void validateAccountLaneSnapshotManifest(
            List<AccountLaneSnapshot> snapshots,
            long fenceSequence,
            TradingCoreState globalState,
            LaneTopology topology) {
        CoreGuards.rejectIf(
                snapshots == null
                        || topology == null
                        || snapshots.size() != topology.accountLaneCount()
                        || globalState == null
                        || fenceSequence < 0,
                "incomplete account lane snapshot set");
        AccountLaneSnapshot snapshot = snapshots.getFirst();
        CoreGuards.rejectIf(
                snapshot == null
                        || snapshot.laneId() != 0
                        || snapshot.appliedSequence() != fenceSequence
                        || snapshot.committedSequence() != fenceSequence,
                "invalid account lane snapshot manifest");
        Set<Long> actualUsers = new HashSet<>();
        for (Long userId : snapshot.userIds()) {
            CoreGuards.rejectIf(
                    userId == null
                            || topology.accountLaneId(userId) != 0
                            || !actualUsers.add(userId),
                    "account lane contains an incorrectly routed user");
        }
        CoreGuards.rejectIf(
                !actualUsers.equals(globalState.users().keySet()),
                "account lane user manifest differs from global state");
    }

    BooleanSupplier beginCommandRollback(long revisionCheckpoint, long coreSequence) {
        book.assertOwner();
        CoreGuards.rejectIf(
                revisionCheckpoint < 0 || coreSequence <= 0, "invalid asynchronous rollback");
        if (book.realtimeCapture != null && book.realtimeCapture.active())
            book.realtimeCapture.abort();
        long[] pendingOrders = book.pendingReservations.pendingOrderIds(coreSequence);
        OrderFundsReservation.PendingTracker.PendingBatch batch =
                book.pendingReservations.batch(coreSequence);
        int expectedPending = pendingOrders.length + (batch == null ? 0 : batch.remaining());
        book.dispatchControlLanes(
                1L,
                id -> {
                    AccountPartition lane = book.currentLaneCommandScope();
                    int completed = 0;
                    for (long orderId : pendingOrders) {
                        long userId = book.pendingReservations.pendingUser(orderId);
                        if (book.topology.accountLaneId(userId) != id) continue;
                        lane.completePendingReservation(orderId, coreSequence);
                        completed++;
                    }
                    if (batch != null && book.topology.accountLaneId(batch.userId()) == id) {
                        for (int index = 0; index < batch.count(); index++) {
                            Order order = batch.order(index);
                            if (order == null
                                    || lane.pendingReservationSequence(order.orderId())
                                            != coreSequence) continue;
                            lane.completePendingReservation(order.orderId(), coreSequence);
                            completed++;
                        }
                    }
                    book.accountRollback.restoreLane(lane);
                    return completed;
                });
        return new BooleanSupplier() {
            @Override
            public boolean getAsBoolean() {
                if (!book.pollControlLanes()) return false;
                int completed = (Integer) book.controlLaneResult(0);
                CoreGuards.rejectStateIf(
                        completed != expectedPending, "rollback reservation count mismatch");
                for (long orderId : pendingOrders) {
                    long userId = book.pendingReservations.pendingUser(orderId);
                    book.pendingReservations.unindexPendingReservation(
                            orderId,
                            coreSequence,
                            userId,
                            Math.subtractExact(
                                    book.pendingReservations.totalPendingReservations(), 1));
                }
                if (batch != null)
                    book.pendingReservations.completedBatchItems(coreSequence, batch.remaining());
                book.accountRollback.restoreOwner();
                book.rollbackLedgerControl();
                book.ledgerControl = null;
                book.revision = revisionCheckpoint;
                book.clearChangedKeys();
                return true;
            }
        };
    }

    void rollbackActiveCommand(long revisionCheckpoint, long coreSequence) {
        book.assertOwner();
        if (book.realtimeCapture != null && book.realtimeCapture.active())
            book.realtimeCapture.abort();
        CoreGuards.rejectIf(
                revisionCheckpoint < 0 || coreSequence <= 0,
                "invalid runtime command rollback checkpoint");
        if (book.pendingReservations.containsSequence(coreSequence)
                || book.pendingReservations.hasBatch(coreSequence)) {
            book.pendingReservations.completePendingReservations(coreSequence);
        }
        book.onLane(
                0,
                lane -> {
                    book.accountRollback.restoreLane(lane);
                    return null;
                });
        book.accountRollback.restoreOwner();
        CoreGuards.rejectStateIf(
                book.ledgerControl != null,
                "active Ledger rollback requires its asynchronous continuation");
        book.systemFunds.rollbackChangedValues();
        book.revision = revisionCheckpoint;
        book.clearChangedKeys();
    }
}
