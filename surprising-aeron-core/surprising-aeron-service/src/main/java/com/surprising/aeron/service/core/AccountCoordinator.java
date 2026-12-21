package com.surprising.aeron.service.core;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.change.AccountCommit;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.settlement.*;
import com.surprising.aeron.service.treasury.SystemFunds;
import com.surprising.aeron.support.collection.*;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.eclipse.collections.api.iterator.LongIterator;
import org.eclipse.collections.api.map.primitive.LongLongMap;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;

/** 账户作用域管理、读写栅栏、对象池、准入派发与撮合结算交接协作器。 */
final class AccountCoordinator {
    private final AccountBook book;

    AccountCoordinator(AccountBook book) {
        this.book = book;
    }

    void readFence(long userId, long committedCoreSequence) {
        book.assertOwner();
        AccountBook.requireUserId(userId);
        readFenceAll(committedCoreSequence);
    }

    void readFenceAll(long committedCoreSequence) {
        book.assertOwner();
        book.withAccounts(lane -> {
            lane.readFence(committedCoreSequence);
            return null;
        });
    }

    <T> T readAccountLane(AccountState lane, Function<AccountState, T> query) {
        CoreGuards.rejectIf(
                lane != book.accounts || query == null, "invalid account lane read scope");
        enterAccountCommandScope(lane);
        lane.queryScopeActive(true);
        try {
            return query.apply(lane);
        } finally {
            lane.queryScopeActive(false);
            exitAccountCommandScope(lane, false);
        }
    }

    void enterAccountCommandScope(AccountState lane) {
        CoreGuards.rejectStateIf(lane != book.accounts, "invalid account lane command scope");
        Thread current = Thread.currentThread();
        if (book.owner == null) book.bindOwner();
        CoreGuards.rejectStateIf(
                current != book.owner || book.ownerAccountScope != null,
                "invalid account lane command scope");
        lane.assertOwner();
        book.ownerAccountScope = lane;
        lane.commandScopeActive(true);
    }

    void enterMatcherSettlementScope(AccountState lane, TradeSettlementChanges changes) {
        CoreGuards.rejectStateIf(
                changes == null
                        || lane == null
                        || lane.matcherSettlementChanges() != null
                        || book.ownerMatcherSettlementChangesScope != null
                        || !changes.inUse(),
                "invalid matcher settlement scope");
        enterAccountCommandScope(lane);
        book.ownerMatcherSettlementChangesScope = changes;
        lane.matcherSettlementChanges(changes);
    }

    void exitAccountCommandScope(AccountState lane) {
        exitAccountCommandScope(lane, true);
    }

    void exitAccountCommandScope(AccountState lane, boolean captureRetirementProof) {
        CoreGuards.rejectStateIf(
                lane == null || book.ownerAccountScope != lane,
                "account lane command scope is not active");
        lane.assertOwner();
        if (captureRetirementProof) book.controlDelta.preparePositionRetirement(lane);
        book.ownerAccountScope = null;
        lane.commandScopeActive(false);
        book.flushPublishedChanges();
    }

    void exitMatcherSettlementScope(AccountState lane, TradeSettlementChanges changes) {
        CoreGuards.rejectStateIf(
                changes == null
                        || lane == null
                        || book.ownerMatcherSettlementChangesScope != changes,
                "matcher settlement scope is not active");
        book.ownerMatcherSettlementChangesScope = null;
        lane.matcherSettlementChanges(null);
        exitAccountCommandScope(lane, false);
    }

    void applyAccountUsers(AccountState lane, LongArrayList users, long coreSequence) {
        LongIterator iterator = users.longIterator();
        while (iterator.hasNext()) {
            long userId = iterator.next();
            if (!lane.owns(userId)) lane.registerUser(userId);
        }
        lane.applied(coreSequence);
        lane.committed(coreSequence);
        publishAccountCommittedSequence(lane);
    }

    void publishAccountCommittedSequence(AccountState lane) {
        book.publishedAccountCommitted = lane.committedSequence();
    }

    TradeSettlementChanges acquireMatcherSettlementChanges() {
        book.assertOwner();
        if (book.freeMatcherSettlementChangeCount == 0)
            throw new IllegalStateException("AccountCommit.Delta ring is full");
        TradeSettlementChanges changes =
                book.matcherSettlementChangesRing[
                        book.freeMatcherSettlementChangeSlots[
                                --book.freeMatcherSettlementChangeCount]];
        if (changes.inUse())
            throw new IllegalStateException("AccountCommit.Delta ring slot is already active");
        changes.inUse(true);

        return changes;
    }

    void releaseMatcherSettlementChanges(TradeSettlementChanges changes) {
        if (changes == null || !changes.inUse())
            throw new IllegalStateException("AccountCommit.Delta slot is not active");
        changes.returnRetiredOrders(book);
        changes.clear();
        changes.inUse(false);
        book.freeMatcherSettlementChangeSlots[book.freeMatcherSettlementChangeCount++] =
                changes.ringIndex();
    }

    AccountCommit dispatchAccountMutation(
            long coreSequence,
            Iterable<Long> userIds,
            LongLongMap orderUsers,
            Iterable<Long> triggerIds,
            long timestamp,
            long position) {
        book.assertOwner();
        CoreGuards.rejectIf(
                coreSequence <= 0 || userIds == null || timestamp < 0 || position < 0,
                "invalid account metadata commit");
        clearUserScratch();
        addCommitUsers(userIds);
        return dispatchAccountMutationFromScratch(
                coreSequence, orderUsers, triggerIds, timestamp, position, null, null);
    }

    AccountCommit dispatchBatchCommit(
            long coreSequence,
            Iterable<Long> userIds,
            LongLongMap orderUsers,
            long timestamp,
            long position,
            long responseUserId,
            OrderResultTarget target,
            IdIndex identities) {
        book.assertOwner();
        CoreGuards.rejectIf(
                coreSequence <= 0
                        || userIds == null
                        || timestamp < 0
                        || position < 0
                        || responseUserId <= 0
                        || target == null
                        || identities == null,
                "invalid final batch account task");
        clearUserScratch();
        addCommitUsers(userIds);
        return dispatchAccountMutationFromScratch(
                coreSequence, orderUsers, null, timestamp, position, target, identities);
    }

    private void addCommitUsers(Iterable<Long> userIds) {
        if (userIds instanceof ImmutableLongArrayList primitive) {
            primitive.forEachLong(userId -> {
                if (userId > 0) addCommitUser(userId);
            });
            return;
        }
        if (userIds instanceof PrimitiveLongView view) {
            for (int i = 0; i < view.primitiveSize(); i++) {
                long userId = view.primitiveValueAt(i);
                if (userId > 0) addCommitUser(userId);
            }
            return;
        }
        for (Long userId : userIds) if (userId != null && userId > 0) addCommitUser(userId);
    }

    void clearUserScratch() {
        book.userScratch.clear();
    }

    void addCommitUser(long userId) {
        AccountBook.requireUserId(userId);
        book.userScratch.add(userId);
    }

    private AccountCommit dispatchAccountMutationFromScratch(
            long coreSequence,
            LongLongMap orderUsers,
            Iterable<Long> triggerIds,
            long timestamp,
            long position,
            OrderResultTarget target,
            IdIndex identities) {
        boolean commit = !book.userScratch.isEmpty();
        if (!commit && target == null) return null;
        CoreGuards.rejectStateIf(
                commit
                        && coreSequence
                                <= Math.max(
                                        book.publishedAccountCommitted,
                                        book.dispatchedAccountCommitSequence),
                "account lane apply is out of order");
        AccountCommit event = book.accountCommitEventPool.pollFirst();
        if (event == null) event = new AccountCommit();
        event.prepare(coreSequence, book.userScratch, book);
        try {
            if (target != null) event.prepareResponse(target, identities);
            event.prepareMetadata(orderUsers, timestamp, position);
            event.prepareTriggerCancellations(triggerIds);
        } catch (RuntimeException failure) {
            event.discard();
            book.accountCommitEventPool.addFirst(event);
            throw failure;
        }
        event.execute(book.accounts);
        if (commit) book.dispatchedAccountCommitSequence = coreSequence;
        return event;
    }

    boolean accountCommitComplete(AccountCommit event) {
        book.assertOwner();
        CoreGuards.rejectIf(event == null, "Account Lane commit event is required");
        book.assertAccountLanesHealthy();
        return event.complete();
    }

    void releaseAccountCommit(AccountCommit event) {
        CoreGuards.rejectIf(event == null, "Account Lane commit event is required");
        event.publishAndClear();
        book.accountCommitEventPool.addFirst(event);
    }

    PlaceOrderCheckEvent acquirePlaceOrderCheck() {
        PlaceOrderCheckEvent event = book.placeOrderCheckEventPool.pollFirst();
        return event == null ? new PlaceOrderCheckEvent() : event;
    }

    void discardPlaceOrderCheck(PlaceOrderCheckEvent event) {
        if (event == null) return;
        event.discard();
        book.placeOrderCheckEventPool.addFirst(event);
    }

    PlaceOrderCheckEvent dispatchPlaceOrderCheck(
            long coreSequence,
            long userId,
            PlaceOrderCheckEvent event,
            UUID commandId,
            SystemFunds.SettlementStatus settlementStatus,
            int assetId,
            IdIndex identities,
            long timestamp,
            long position) {
        book.assertOwner();
        AccountBook.requireUserId(userId);
        event.prepare(
                coreSequence,
                userId,
                commandId,
                settlementStatus,
                assetId,
                book,
                identities,
                timestamp,
                position);
        if (event.instrument().usesOpenInterestForUserLimit() && !event.reduceOnly()) {
            event.bindOpenInterest(book.ledgerOrderCheckOpenInterest(event.instrumentId()));
        }
        try {
            event.execute(book.accounts);
        } catch (RuntimeException | Error failure) {
            if (!event.complete()) event.discard();
            book.placeOrderCheckEventPool.addFirst(event);
            throw failure;
        }
        return event;
    }

    void releasePlaceOrderCheck(PlaceOrderCheckEvent event) {
        if (event == null) return;
        event.clear();
        book.placeOrderCheckEventPool.addFirst(event);
    }

    ReplaceOrderCheckEvent dispatchReplaceOrderCheck(
            long sequence,
            long userId,
            long originalOrderId,
            AmendOrderCommand amend,
            ReplaceOrderCommand replace,
            OrderCheckService.Context decision,
            int matcherShard,
            IdIndex identities) {
        book.assertOwner();
        AccountBook.requireUserId(userId);
        ReplaceOrderCheckEvent event = book.replacementOrderCheckEventPool.pollFirst();
        if (event == null) event = new ReplaceOrderCheckEvent();
        event.prepare(
                sequence,
                userId,
                originalOrderId,
                amend,
                replace,
                decision,
                matcherShard,
                book,
                identities);
        if (decision.instrument().usesOpenInterestForUserLimit()
                && (replace == null
                        || replace.replacement() == null
                        || !replace.replacement().reduceOnly())) {
            event.bindOpenInterest(
                    book.ledgerOrderCheckOpenInterest(decision.instrument().instrumentId()));
        }
        try {
            event.execute(book.accounts);
        } catch (RuntimeException | Error failure) {
            event.discard();
            book.replacementOrderCheckEventPool.addFirst(event);
            throw failure;
        }
        return event;
    }

    void releaseReplaceOrderCheck(ReplaceOrderCheckEvent event) {
        book.assertOwner();
        if (event == null) return;
        event.clear();
        book.replacementOrderCheckEventPool.addFirst(event);
    }

    PlaceBatchCheckEvent dispatchPlaceBatchOrderCheck(
            long coreSequence,
            long userId,
            UUID commandId,
            ResolvedPlaceOrder[] orders,
            long[] clientKeys,
            Order[] admittedOrders,
            int itemCount,
            int matcherShard,
            IdIndex identities,
            PendingOrderBatch source,
            long timestamp,
            long position) {
        book.assertOwner();
        AccountBook.requireUserId(userId);
        TradeSettlementChanges changes = acquireMatcherSettlementChanges();
        changes.ensureOrderCheckCapacity(itemCount);
        PlaceBatchCheckEvent event = book.placeBatchOrderCheckEventPool.pollFirst();
        if (event == null) event = new PlaceBatchCheckEvent();
        event.prepare(
                coreSequence,
                userId,
                commandId,
                orders,
                clientKeys,
                admittedOrders,
                itemCount,
                matcherShard,
                book,
                changes,
                identities,
                source,
                timestamp,
                position);
        try {
            event.execute(book.accounts);
        } catch (RuntimeException | Error failure) {
            releaseMatcherSettlementChanges(event.discardChanges());
            event.clear();
            book.placeBatchOrderCheckEventPool.addFirst(event);
            throw failure;
        }
        return event;
    }

    void registerPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        book.assertOwner();
        CoreGuards.rejectStateIf(
                event == null || !event.complete() || event.rejection() != null,
                "place batch admission is not collectable");
        long userId = event.userId();
        book.pendingReservations.registerBatch(
                event.coreSequence(), userId, event.admittedOrders(), event.itemCount());
        book.revision = Math.addExact(book.revision, event.itemCount());
    }

    void collectPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        book.assertOwner();
        CoreGuards.rejectStateIf(
                event == null || !event.complete() || event.rejection() != null,
                "place batch admission is not collectable");
        book.accountRollback.captureBatchOrderCheckBefore(
                event.userId(), event.userBefore(), event.admittedOrders(), event.itemCount());
        event.copyBalanceBeforeTo(book.accountRollback.balancePatch());
        TradeSettlementChanges changes = event.takeChanges();
        try {
            changes.laneDelta().commitBatchOrderCheckToOwner(book);
            AccountTransactionRollback.BalancePatches balances = changes.balancePatch();
            for (int index = 0; index < balances.size(); index++) {
                balances.publishAvailableAt(book, index);
                if (book.changedUsers != null) book.changedUsers.add(balances.userId(index));
                book.markBalancesChanged();
            }
        } finally {
            releaseMatcherSettlementChanges(changes);
        }
    }

    void discardPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        book.assertOwner();
        if (event == null) return;
        releaseMatcherSettlementChanges(event.takeChanges());
    }

    void releasePlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        book.assertOwner();
        if (event == null) return;
        event.clear();
        book.placeBatchOrderCheckEventPool.addFirst(event);
    }

    void rollbackPlaceBatchOrderCheckInLane(
            AccountState lane,
            long userId,
            long coreSequence,
            ResolvedPlaceOrder[] orders,
            long[] clientKeys,
            int admittedCount,
            UserAccount userBefore) {
        lane.assertOwner();
        for (int index = admittedCount - 1; index >= 0; index--) {
            long orderId = orders[index].orderId();
            OrderFundsReservation reservation = lane.reservation(orderId);
            CoreGuards.rejectStateIf(
                    reservation == null, "batch admission rollback reservation is missing");
            lane.completePendingReservation(orderId, coreSequence);
            if (clientKeys[index] != 0)
                AccountBook.removeClientOrderIndex(lane, userId, clientKeys[index]);
            lane.removeReservationValue(orderId);
            lane.removeReservationId(userId, orderId);
            lane.removeOrder(orderId);
            IntObjectHashMap<AccountBalance> balances = lane.userBalances(userId);
            AccountBalance balance = balances == null ? null : balances.get(reservation.assetId());
            CoreGuards.rejectStateIf(
                    balance == null, "batch admission rollback balance is missing");
            balance.release(reservation.reservedUnits());
        }
        if (userBefore != null) {
            UserAccount current = lane.user(userId);
            lane.storeUser(
                    userId, current.withState(userBefore.revision(), userBefore.positionMode()));
        }
    }

    ResolvedPlaceOrder collectPlaceOrderCheck(PlaceOrderCheckEvent event) {
        book.assertOwner();
        if (event == null || !event.complete()) return null;
        if (event.rejection() != null) return null;
        long orderId = event.orderId();
        long userId = event.userId();
        CoreGuards.rejectStateIf(
                book.pendingReservations.hasPendingUser(orderId),
                "place admission was collected twice");
        book.pendingReservations.indexPendingReservation(
                userId,
                orderId,
                event.coreSequence(),
                Math.incrementExact(book.pendingReservations.totalPendingReservations()));
        book.revision = Math.incrementExact(book.revision);
        return event.resolvedOrder();
    }

    void dispatchMatcherFinancialSettlement(TradeSettlement event) {
        book.assertOwner();
        if (event == null) return;
        CoreGuards.rejectStateIf(
                book.ledgerControl != null,
                "Matcher money cannot enter an unfinished control scope");
        if (!event.hasLedgerSettlement()) event.submitSystemFundsSettlement();
    }

    boolean pollMatcherFinancialSettlement(TradeSettlement event) {
        if (event == null) return true;
        dispatchMatcherFinancialSettlement(event);
        return event.complete();
    }

    boolean collectMatcherSettlement(
            TradeSettlement event,
            AccountBook.TerminalOrderSink terminalOrderSink,
            PrimitiveLongChangeSet changedUsers,
            PrimitiveLongChangeSet changedOrders) {
        book.assertOwner();
        if (event == null || !event.complete()) return false;
        event.markCollected();
        boolean ownerPending =
                book.pendingReservations.containsSequence(event.plan().coreSequence());
        for (int index = 0; index < event.planCount(); index++) {
            if (ownerPending)
                book.pendingReservations.unindexMatcherPendingReservations(event.plan(index));
            if (event.plan(index).completedTrigger() != null)
                book.revision = Math.incrementExact(book.revision);
        }
        TradeSettlementChanges changes = event.takeChanges();
        try {
            int completed = changes.laneDelta().completedPending();
            if (changes.directPositionIdentities()) {
                var positions = changes.laneDelta().positions();
                for (int index = 0; index < positions.size(); index++)
                    event.identities().releasePublishedPosition(positions.keyAt(index));
            }
            changes.laneDelta()
                    .commitTerminalToOwner(book, terminalOrderSink, changedUsers, changedOrders);
            AccountTransactionRollback.BalancePatches balances = changes.balancePatch();
            for (int index = 0; index < balances.size(); index++) {
                balances.publishAvailableAt(book, index);
                if (changedUsers != null) changedUsers.add(balances.userId(index));
                book.markBalancesChanged();
            }
            if (terminalOrderSink != null) terminalOrderSink.completeSequence();
            book.pendingReservations.completedBatchItems(event.plan().coreSequence(), completed);
            return true;
        } finally {
            releaseMatcherSettlementChanges(changes);
        }
    }

    void completeMatcherPendingReservations(
            AccountState lane, TradeSettlementPlan plan, Order orderCheckVersion) {
        for (int index = 0; index < plan.orderCount(); index++) {
            long orderId = plan.orderId(index);
            if (lane.pendingReservationSequence(orderId) != plan.coreSequence()) continue;
            OrderFundsReservation reservation = lane.reservation(orderId);
            CoreGuards.rejectStateIf(
                    reservation == null
                            || lane != book.readableAccountsForUser(reservation.userId()),
                    "matcher pending reservation is missing from its owner lane");
            TradeSettlementChanges changes = lane.matcherSettlementChanges();
            if (changes == null) {
                book.accountRollback.captureUserBefore(reservation.userId());
                book.accountRollback.captureOrderBefore(orderId);
                book.accountRollback.captureReservationBefore(orderId);
                lane.clientKeysByOrderId()
                        .forEach(
                                orderId,
                                clientKey ->
                                        book.accountRollback.captureClientOrderBefore(
                                                reservation.userId(), clientKey));
            }
            book.accountRollback.captureBalanceBefore(
                    lane, reservation.userId(), reservation.assetId());
            lane.completePendingReservation(orderId, plan.coreSequence());
            if (changes != null)
                changes.laneDelta().completedPending(changes.laneDelta().completedPending() + 1);
            if (changes == null || !changes.laneDelta().orders().containsKey(orderId)) {
                Order admitted = lane.order(orderId);
                book.publishOrder(
                        lane,
                        orderId,
                        orderCheckVersion != null && orderCheckVersion.equals(admitted)
                                ? orderCheckVersion
                                : admitted);
                if (changes == null) {
                    book.changedOrder(orderId, admitted);
                    book.markUserChanged(reservation.userId());
                }
            }
            book.accountRollback.captureBalanceAfter(
                    lane, reservation.userId(), reservation.assetId());
        }
    }

    void stampMatcherOrders(
            AccountState lane, TradeSettlementPlan plan, long timestamp, long clusterPosition) {
        for (int index = 0; index < plan.orderCount(); index++) {
            Order order = lane.order(plan.orderId(index));
            if (order == null
                    || order.updatedAtEpochMillis() == timestamp
                            && order.clusterPosition() == clusterPosition) {
                continue;
            }
            if (lane.matcherSettlementChanges() == null)
                book.replaceOrder(order.withCommitMetadata(timestamp, clusterPosition));
            else
                book.updateOrderStatusInLane(
                        lane,
                        order.orderId(),
                        order.status(),
                        order.revision(),
                        timestamp,
                        clusterPosition);
        }
    }

    TradeSettlement prepareDirectMatcherSettlement(
            long sequence,
            Order single,
            Order[] orders,
            int count,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        return prepareDirectMatcherSettlement(
                sequence,
                sequence,
                single,
                orders,
                count,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                target,
                null);
    }

    TradeSettlement prepareDirectMatcherSettlement(
            long sequence,
            PlaceOrderCheckEvent orderCheck,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        book.assertOwner();
        CoreGuards.rejectIf(orderCheck == null, "place admission is missing");
        ResolvedPlaceOrder resolved = orderCheck.matchingOrder();
        TradeSettlement event = book.matcherSettlementEventPool.pollFirst();
        if (event == null) event = new TradeSettlement();
        TradeSettlement.BatchStorage storage = event.batchStorage(1);
        CoreInstrument instrument = book.instrument(identities.instrumentId(resolved.symbolId()));
        CoreGuards.rejectStateIf(
                instrument == null || instrument != resolved.instrument(),
                "direct settlement instrument changed");
        storage.instruments[0] = instrument;
        storage.baseAssetIds[0] = identities.assetId(instrument.baseAsset());
        storage.quoteAssetIds[0] = identities.assetId(instrument.quoteAsset());
        storage.settleAssetIds[0] = identities.assetId(instrument.settleAsset());
        storage.metadataSlots.put(resolved.symbolId(), 0);
        event.prepareDirect(
                sequence,
                timestamp,
                position,
                commandId,
                shard,
                book,
                identities,
                1,
                cancellations,
                target);
        event.requireOrderCheck();
        event.orderCheckOrder(resolved, orderCheck.userId());
        return event;
    }

    TradeSettlement prepareDirectMatcherSettlement(
            long coreSequence,
            long commitSequence,
            Order single,
            Order[] orders,
            int count,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        return prepareDirectMatcherSettlement(
                coreSequence,
                commitSequence,
                single,
                orders,
                count,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                target,
                null);
    }

    private TradeSettlement prepareDirectMatcherSettlement(
            long coreSequence,
            long commitSequence,
            Order single,
            Order[] orders,
            int count,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target,
            ReplaceOrderCheck replacement) {
        book.assertOwner();
        CoreGuards.rejectIf(
                count <= 0
                        || replacement == null
                                && single == null
                                && (orders == null || count > orders.length),
                "direct settlement admission is missing");
        TradeSettlement event = book.matcherSettlementEventPool.pollFirst();
        if (event == null) event = new TradeSettlement();
        TradeSettlement.BatchStorage storage = event.batchStorage(count);
        if (replacement != null) {
            CoreGuards.rejectStateIf(count != 1, "replacement must have one admission slot");
            var resolved = replacement.resolved();
            single =
                    storage.replacementOrder =
                            Order.prepareCommandOrder(
                                    storage.replacementOrder,
                                    book.productLine,
                                    replacement.userId(),
                                    resolved,
                                    commandId,
                                    resolved.symbolId(),
                                    timestamp,
                                    position);
        }
        for (int index = 0; index < count; index++) {
            Order order = single == null ? orders[index] : single;
            CoreGuards.rejectStateIf(order == null, "direct settlement order was not admitted");
            storage.admittedOrders[index] = order;
            int prior = storage.metadataSlots.get(order.symbolId());
            if (prior < 0) {
                CoreInstrument instrument =
                        book.instrument(identities.instrumentId(order.symbolId()));
                CoreGuards.rejectStateIf(
                        instrument == null || instrument != order.instrument(),
                        "direct settlement instrument changed");
                storage.instruments[index] = instrument;
                storage.baseAssetIds[index] = identities.assetId(instrument.baseAsset());
                storage.quoteAssetIds[index] = identities.assetId(instrument.quoteAsset());
                storage.settleAssetIds[index] = identities.assetId(instrument.settleAsset());
                storage.metadataSlots.put(order.symbolId(), index);
            } else {
                storage.instruments[index] = storage.instruments[prior];
                storage.baseAssetIds[index] = storage.baseAssetIds[prior];
                storage.quoteAssetIds[index] = storage.quoteAssetIds[prior];
                storage.settleAssetIds[index] = storage.settleAssetIds[prior];
            }
        }
        event.prepareDirect(
                coreSequence,
                commitSequence,
                timestamp,
                position,
                commandId,
                shard,
                book,
                identities,
                count,
                cancellations,
                target);
        return event;
    }

    TradeSettlement prepareDirectReplacement(
            long sequence,
            long commitSequence,
            ReplaceOrderCheck orderCheck,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget resultTarget) {
        book.assertOwner();
        var resolved = orderCheck.resolved();
        TradeSettlement event =
                prepareDirectMatcherSettlement(
                        sequence,
                        commitSequence,
                        null,
                        null,
                        1,
                        commandId,
                        shard,
                        identities,
                        timestamp,
                        position,
                        cancellations,
                        resultTarget,
                        orderCheck);
        event.replacement(orderCheck, identities.assetId(resolved.reservationAsset()));
        return event;
    }

    TradeSettlement prepareDirectCancellation(
            long sequence,
            long userId,
            long orderId,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position) {
        return prepareDirectCancellation(
                sequence, userId, orderId, commandId, shard, identities, timestamp, position, null);
    }

    TradeSettlement prepareDirectCancellation(
            long sequence,
            long userId,
            long orderId,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            OrderResultTarget resultTarget) {
        book.assertOwner();
        CoreGuards.rejectIf(userId <= 0 || orderId <= 0, "cancel order is missing");
        AccountBook.requireUserId(userId);
        TradeSettlement event = book.matcherSettlementEventPool.pollFirst();
        if (event == null) event = new TradeSettlement();
        event.batchStorage(1).cancellationOrderIds[0] = orderId;
        event.prepareDirect(
                sequence,
                timestamp,
                position,
                commandId,
                shard,
                book,
                identities,
                1,
                List.of(),
                resultTarget);
        event.cancellation(userId);
        return event;
    }

    TradeSettlement prepareDirectCancelBatch(
            long sequence,
            boolean finalChunk,
            long userId,
            long[] orders,
            int count,
            UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            OrderResultTarget resultTarget) {
        book.assertOwner();
        CoreGuards.rejectIf(count <= 0 || count > orders.length, "invalid cancel chunk");
        AccountBook.requireUserId(userId);
        TradeSettlement event = book.matcherSettlementEventPool.pollFirst();
        if (event == null) event = new TradeSettlement();
        System.arraycopy(orders, 0, event.batchStorage(count).cancellationOrderIds, 0, count);
        event.prepareDirect(
                sequence,
                finalChunk ? sequence : 0,
                timestamp,
                position,
                commandId,
                shard,
                book,
                identities,
                count,
                List.of(),
                resultTarget);
        event.cancellation(userId);
        return event;
    }

    void releaseMatcherSettlement(TradeSettlement event) {
        book.assertOwner();
        if (event == null) return;
        event.clear();
        book.matcherSettlementEventPool.addFirst(event);
    }

    void discardMatcherSettlement(TradeSettlement event) {
        book.assertOwner();
        if (event == null) return;
        CoreGuards.rejectStateIf(!event.complete(), "rejected direct settlement is incomplete");
        if (event.hasChanges()) releaseMatcherSettlementChanges(event.takeChanges());
        event.clear();
        book.matcherSettlementEventPool.addFirst(event);
    }

    void collectOrderBatchMatcherSettlement(
            TradeSettlement event, AccountBook.TerminalOrderSink terminalOrderSink) {
        book.assertOwner();
        CoreGuards.rejectStateIf(
                !book.orderBatchMutationScope() || !event.complete(),
                "batch item settlement is not ready to collect");
        book.assertAccountLanesHealthy();
        book.accountRollback.balancePatch().mergeSequential(event.changes().balancePatch());
        collectMatcherSettlement(event, terminalOrderSink, null, null);
    }
}
