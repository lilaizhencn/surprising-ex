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

/** 跨 Lane 快照视图、快照捕获恢复与命令回滚协作器。 */
final class AccountSnapshotViews {
    private final AccountBook book;

    AccountSnapshotViews(AccountBook book) {
        this.book = book;
    }

    Map<CoreLeverageKey, Long> leveragesForRuntime() {
        book.assertOwner();
        TreeMap<CoreLeverageKey, Long> values = new TreeMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::leveragesSnapshot));
        }
        return values;
    }

    Map<Long, CoreAlgoOrderState> algoOrdersForRuntime() {
        book.assertOwner();
        TreeMap<Long, CoreAlgoOrderState> values = new TreeMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLaneReadOnly(
                    laneId,
                    lane -> {
                        lane.forEachAlgoOrder(values::put);
                        return null;
                    });
        }
        return values;
    }

    Map<Long, CoreTriggerOrderState> triggerOrdersForRuntime() {
        book.assertOwner();
        AccountPartition scoped = book.currentLaneCommandScope();
        if (scoped != null) {
            TreeMap<Long, CoreTriggerOrderState> values = new TreeMap<>();
            scoped.forEachTriggerOrder(values::put);
            return values;
        }
        TreeMap<Long, CoreTriggerOrderState> values = new TreeMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLaneReadOnly(
                    laneId,
                    lane -> {
                        lane.forEachTriggerOrder(values::put);
                        return null;
                    });
        }
        return values;
    }

    LongObjectHashMap<UserAccount> usersForSnapshot() {
        LongObjectHashMap<UserAccount> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::usersSnapshot));
        }
        return values;
    }

    LongObjectHashMap<IntObjectHashMap<AccountBalance>> balancesForSnapshot() {
        LongObjectHashMap<IntObjectHashMap<AccountBalance>> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::balancesSnapshot));
        }
        return values;
    }

    LongObjectHashMap<Order> ordersForSnapshot() {
        LongObjectHashMap<Order> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLaneReadOnly(
                    laneId,
                    lane -> {
                        lane.forEachOrder(values::put);
                        return null;
                    });
        }
        return values;
    }

    LongObjectHashMap<OrderFundsReservation> reservationsForSnapshot() {
        LongObjectHashMap<OrderFundsReservation> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLaneReadOnly(
                    laneId,
                    lane -> {
                        lane.forEachReservation(values::put);
                        return null;
                    });
        }
        return values;
    }

    LongObjectHashMap<LongLongHashMap> clientOrderIndexForSnapshot() {
        LongObjectHashMap<LongLongHashMap> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::clientOrdersSnapshot));
        }
        return values;
    }

    LongObjectHashMap<Position> positionsForSnapshot() {
        LongObjectHashMap<Position> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::positionsSnapshot));
        }
        return values;
    }

    LongObjectHashMap<RiskScanner.LiquidationOrder> liquidationsForSnapshot() {
        LongObjectHashMap<RiskScanner.LiquidationOrder> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::liquidationsSnapshot));
        }
        return values;
    }

    IntObjectHashMap<MarkPrice> markPricesForSnapshot() {
        return book.markPrices;
    }

    LongObjectHashMap<RiskMarginCalculator.Snapshot> riskSnapshotsForSnapshot() {
        LongObjectHashMap<RiskMarginCalculator.Snapshot> values = new LongObjectHashMap<>();
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            values.putAll(book.onLaneReadOnly(laneId, AccountPartition::riskSnapshotsSnapshot));
        }
        return values;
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
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLane(
                    laneId,
                    lane -> {
                        lane.requireSnapshot(fenceSequence);
                        return null;
                    });
        }
        List<AccountLaneSnapshot> snapshots = new ArrayList<>(book.accountLanes.length);
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            int currentLaneId = laneId;
            snapshots.add(book.onLane(currentLaneId, lane -> lane.snapshot(fenceSequence)));
        }
        for (AccountLaneSnapshot snapshot : snapshots) {
            boolean unchanged =
                    book.onLane(
                            snapshot.laneId(),
                            lane ->
                                    lane.revision() == snapshot.revision()
                                            && lane.appliedSequence() == snapshot.appliedSequence()
                                            && lane.committedSequence()
                                                    == snapshot.committedSequence()
                                            && lane.localStateHash() == snapshot.localStateHash()
                                            && lane.localFundsHash() == snapshot.localFundsHash());
            CoreGuards.rejectStateIf(!unchanged, "account lane changed during snapshot capture");
        }
        return List.copyOf(snapshots);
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
        for (AccountLaneSnapshot snapshot : snapshots) {
            int laneId = snapshot.laneId();
            for (Long userId : snapshot.userIds()) {
                if (!book.onLane(laneId, lane -> lane.user(userId) != null))
                    throw new IllegalArgumentException(
                            "account lane contains an incorrectly routed user");
            }
        }
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            int currentLaneId = laneId;
            book.onLane(
                    currentLaneId,
                    lane -> {
                        lane.forEachUserId(userId -> {
                            CoreGuards.rejectIf(
                                    !lane.owns(userId),
                                    "runtime user is absent from its account lane");
                        });
                        return null;
                    });
        }
        for (AccountLaneSnapshot snapshot : snapshots) {
            book.onLane(
                    snapshot.laneId(),
                    lane -> {
                        lane.restore(snapshot);
                        book.publishLaneCommittedSequence(lane);
                        return null;
                    });
        }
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
        @SuppressWarnings("unchecked")
        TreeSet<Long>[] expectedUsers = new TreeSet[topology.accountLaneCount()];
        for (int laneId = 0; laneId < expectedUsers.length; laneId++)
            expectedUsers[laneId] = new TreeSet<>();
        globalState
                .users()
                .keySet()
                .forEach(userId -> expectedUsers[topology.accountLaneId(userId)].add(userId));
        boolean[] present = new boolean[topology.accountLaneCount()];
        for (AccountLaneSnapshot snapshot : snapshots) {
            int laneId = snapshot.laneId();
            CoreGuards.rejectIf(
                    laneId < 0
                            || laneId >= present.length
                            || present[laneId]
                            || snapshot.appliedSequence() != fenceSequence
                            || snapshot.committedSequence() != fenceSequence,
                    "invalid account lane snapshot manifest");
            TreeSet<Long> actualUsers = new TreeSet<>(snapshot.userIds());
            if (actualUsers.size() != snapshot.userIds().size()
                    || actualUsers.stream()
                            .anyMatch(userId -> topology.accountLaneId(userId) != laneId)) {
                throw new IllegalArgumentException(
                        "account lane contains an incorrectly routed user");
            }
            CoreGuards.rejectIf(
                    !expectedUsers[laneId].equals(actualUsers),
                    "account lane user manifest differs from global state");
            present[laneId] = true;
        }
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
        long laneMask = book.accountLanes.length == 64 ? -1L : (1L << book.accountLanes.length) - 1;
        book.dispatchControlLanes(
                laneMask,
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
                int completed = 0;
                for (int id = 0; id < book.accountLanes.length; id++)
                    completed = Math.addExact(completed, (Integer) book.controlLaneResult(id));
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
        for (int laneId = 0; laneId < book.accountLanes.length; laneId++) {
            book.onLane(
                    laneId,
                    lane -> {
                        book.accountRollback.restoreLane(lane);
                        return null;
                    });
        }
        book.accountRollback.restoreOwner();
        CoreGuards.rejectStateIf(
                book.ledgerControl != null,
                "active Ledger rollback requires its asynchronous continuation");
        book.systemFunds.rollbackChangedValues();
        book.revision = revisionCheckpoint;
        book.clearChangedKeys();
    }
}
