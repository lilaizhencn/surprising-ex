package com.surprising.aeron.service.core;

import com.surprising.aeron.config.CoreCapacities;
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
        return book.accounts.leveragesSnapshot();
    }

    Map<Long, CoreAlgoOrderState> algoOrdersForRuntime() {
        book.assertOwner();
        TreeMap<Long, CoreAlgoOrderState> values = new TreeMap<>();
        book.accounts.forEachAlgoOrder(values::put);
        return values;
    }

    Map<Long, CoreTriggerOrderState> triggerOrdersForRuntime() {
        book.assertOwner();
        TreeMap<Long, CoreTriggerOrderState> values = new TreeMap<>();
        book.accounts.forEachTriggerOrder(values::put);
        return values;
    }

    LongObjectHashMap<UserAccount> usersForSnapshot() {
        return book.accounts.usersSnapshot();
    }

    LongObjectHashMap<IntObjectHashMap<AccountBalance>> balancesForSnapshot() {
        return book.accounts.balancesSnapshot();
    }

    LongObjectHashMap<Order> ordersForSnapshot() {
        LongObjectHashMap<Order> values = new LongObjectHashMap<>();
        book.accounts.forEachOrder(values::put);
        return values;
    }

    LongObjectHashMap<OrderFundsReservation> reservationsForSnapshot() {
        LongObjectHashMap<OrderFundsReservation> values = new LongObjectHashMap<>();
        book.accounts.forEachReservation(values::put);
        return values;
    }

    LongObjectHashMap<LongLongHashMap> clientOrderIndexForSnapshot() {
        return book.accounts.clientOrdersSnapshot();
    }

    LongObjectHashMap<Position> positionsForSnapshot() {
        return book.accounts.positionsSnapshot();
    }

    LongObjectHashMap<RiskScanner.LiquidationOrder> liquidationsForSnapshot() {
        return book.accounts.liquidationsSnapshot();
    }

    IntObjectHashMap<MarkPrice> markPricesForSnapshot() {
        return book.markPrices;
    }

    LongObjectHashMap<RiskMarginCalculator.Snapshot> riskSnapshotsForSnapshot() {
        return book.accounts.riskSnapshotsSnapshot();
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
        AccountLaneSnapshot snapshot = book.withAccounts(lane -> lane.snapshot(fenceSequence));
        AccountState lane = book.accounts;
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
        return book.control.pending();
    }

    void requireSnapshotFenceReady() {
        book.assertOwner();
        CoreGuards.rejectStateIf(book.control.pending(), "control Lane work is unfinished");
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
        book.withAccounts(lane -> {
            for (long userId : snapshot.userIds())
                CoreGuards.rejectIf(
                        lane.user(userId) == null,
                        "account lane contains an incorrectly routed user");
            lane.forEachUserId(userId ->
                    CoreGuards.rejectIf(
                            !lane.owns(userId), "runtime user is absent from its account lane"));
            lane.restore(snapshot);
            book.publishAccountCommittedSequence(lane);
            return null;
        });
        book.pendingReservations.clearRestoredPendingReservations();
    }

    static void validateAccountLaneSnapshotManifest(
            List<AccountLaneSnapshot> snapshots,
            long fenceSequence,
            TradingCoreState globalState,
            CoreCapacities topology) {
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
                    userId == null || userId <= 0 || !actualUsers.add(userId),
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
        book.dispatchControl(() -> {
            AccountState lane = book.currentAccountCommandScope();
            int completed = 0;
            for (long orderId : pendingOrders) {
                long userId = book.pendingReservations.pendingUser(orderId);
                AccountBook.requireUserId(userId);
                lane.completePendingReservation(orderId, coreSequence);
                completed++;
            }
            if (batch != null) {
                for (int index = 0; index < batch.count(); index++) {
                    Order order = batch.order(index);
                    if (order == null
                            || lane.pendingReservationSequence(order.orderId()) != coreSequence)
                        continue;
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
                if (!book.pollControl()) return false;
                int completed = (Integer) book.controlResult();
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
        book.withAccounts(lane -> {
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
