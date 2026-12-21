package com.surprising.aeron.service.core;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.*;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.settlement.TradeSettlementChanges;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;

/** 账户用户、余额、订单、预留、持仓、强平与风险快照写入变更协作器。 */
final class AccountEntityMutations {
    private final AccountBook book;

    AccountEntityMutations(AccountBook book) {
        this.book = book;
    }

    void putUser(UserAccount user) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(user.userId());
        book.withUserAccount(
                user.userId(),
                lane -> {
                    lane.storeUser(user.userId(), user);
                    lane.registerUser(user.userId());
                    return null;
                });
        book.publishUser(user.userId(), user);
        if (book.currentAccountCommandScope() == null) book.markUserChanged(user.userId());
    }

    void advanceUserRevision(long userId, long count) {
        CoreGuards.rejectIf(count <= 0, "revision advance must be positive");
        book.assertOwner();
        TradeSettlementChanges settlementChanges = book.currentMatcherSettlementChangesScope();
        if (settlementChanges != null) {
            AccountState lane = book.currentAccountCommandScope();
            CoreGuards.rejectStateIf(
                    lane == null || lane != book.readableAccountsForUser(userId),
                    "user revision crossed its owner lane");
            if (lane.user(userId) == null)
                throw new IllegalArgumentException("runtime user is not registered: " + userId);
            settlementChanges.addUserRevision(userId, count);
            return;
        }
        UserAccount current = book.requireUser(userId);
        setUserState(userId, Math.addExact(current.revision(), count), current.positionMode());
    }

    void advanceUserRevision(AccountState lane, long userId, long count) {
        book.requireAccountAccessForState(lane, userId);
        if (count <= 0) return;
        if (lane.matcherSettlementChanges() == null) {
            advanceUserRevision(userId, count);
            return;
        }
        if (lane.user(userId) == null)
            throw new IllegalArgumentException("runtime user is not registered: " + userId);
        lane.matcherSettlementChanges().addUserRevision(userId, count);
    }

    void setUserState(long userId, long revision, CorePositionMode mode) {
        book.assertOwner();
        CoreGuards.rejectIf(userId <= 0 || revision < 0 || mode == null, "invalid runtime user");
        book.accountRollback.captureUserBefore(userId);
        UserAccount updated =
                book.withUserAccount(
                        userId,
                        lane -> {
                            UserAccount current = lane.user(userId);
                            UserAccount value =
                                    current == null
                                            ? new UserAccount(
                                                    book.productLine, userId, revision, mode)
                                            : current.withState(revision, mode);
                            lane.storeUser(userId, value);
                            lane.registerUser(userId);
                            return value;
                        });
        book.publishUser(userId, updated);
        if (book.currentAccountCommandScope() == null) book.markUserChanged(userId);
    }

    void putBalance(AccountBalance balance) {
        book.assertOwner();
        long userId = balance.userId();
        int assetId = balance.assetId();
        long availableUnits = balance.availableUnits();
        long lockedUnits = balance.lockedUnits();
        book.withUserAccount(
                userId,
                lane -> {
                    book.accountRollback.captureUserBefore(userId);
                    book.accountRollback.captureBalanceBefore(userId, assetId);
                    IntObjectHashMap<AccountBalance> userBalances = lane.userBalances(userId);
                    if (userBalances == null) {
                        userBalances = new IntObjectHashMap<>();
                        lane.storeUserBalances(userId, userBalances);
                    }
                    userBalances.put(
                            assetId,
                            new AccountBalance(userId, assetId, availableUnits, lockedUnits));
                    book.accountRollback.captureBalanceAfter(lane, userId, assetId);
                    return null;
                });
        if (book.currentAccountCommandScope() == null) {
            book.markBalancesChanged();
            book.markUserChanged(userId);
        }
    }

    void putBalance(AccountState lane, AccountBalance balance) {
        book.requireAccountAccessForState(lane, balance.userId());
        if (lane.matcherSettlementChanges() == null) {
            putBalance(balance);
            return;
        }
        book.accountRollback.captureBalanceBefore(lane, balance.userId(), balance.assetId());
        IntObjectHashMap<AccountBalance> balances = lane.userBalances(balance.userId());
        if (balances == null) {
            balances = new IntObjectHashMap<>();
            lane.storeUserBalances(balance.userId(), balances);
        }
        balances.put(balance.assetId(), balance);
        book.accountRollback.captureBalanceAfter(lane, balance.userId(), balance.assetId());
    }

    void putOrder(Order order) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(order.userId());
        book.accountRollback.captureOrderBefore(order.orderId());
        book.withUserAccount(
                order.userId(),
                lane -> {
                    lane.putOrder(order);
                    return null;
                });
        book.publishOrder(order.orderId(), order);
        book.changedOrder(order.orderId(), order);
        book.markUserChanged(order.userId());
    }

    void putReservation(OrderFundsReservation reservation) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(reservation.userId());
        book.accountRollback.captureReservationBefore(reservation.orderId());
        OrderFundsReservation previous = book.reservation(reservation.orderId());
        if (previous != null
                && book.withUserAccount(
                        previous.userId(), lane -> lane.pendingReservation(previous.orderId()))) {
            throw new IllegalStateException(
                    "pending reservation must be replaced through its owner lane");
        }
        if (previous != null) {
            book.withUserAccount(
                    previous.userId(),
                    lane -> {
                        lane.removeReservationValue(previous.orderId());
                        lane.removeReservationId(previous.userId(), previous.orderId());
                        return null;
                    });
        }
        book.withUserAccount(
                reservation.userId(),
                lane -> {
                    lane.storeReservation(reservation.orderId(), reservation.laneValue());
                    lane.addReservationId(reservation.userId(), reservation.orderId());
                    return null;
                });
        book.publishReservation(reservation.orderId(), reservation);
        book.markReservationChanged(reservation.orderId());
        book.markUserChanged(reservation.userId());
        if (previous != null) book.markUserChanged(previous.userId());
    }

    void replaceOrder(Order order) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(order.userId());
        book.accountRollback.captureOrderBefore(order.orderId());
        Order previous = book.order(order.orderId());
        CoreGuards.rejectIf(
                previous != null && previous.userId() != order.userId(),
                "runtime order owner cannot change");
        book.withUserAccount(
                order.userId(),
                lane -> {
                    lane.putOrder(order);
                    return null;
                });
        book.publishOrder(order.orderId(), order);
        if (book.currentMatcherSettlementChangesScope() == null) {
            book.changedOrder(order.orderId(), order);
            book.markUserChanged(order.userId());
        }
    }

    void replaceBalance(long userId, int assetId, long availableUnits, long lockedUnits) {
        book.assertOwner();
        AccountState scoped = book.currentAccountCommandScope();
        CoreGuards.rejectStateIf(
                scoped != null && scoped != book.readableAccountsForUser(userId),
                "balance write crossed its owner Lane");
        if (scoped != null) {
            book.accountRollback.captureUserBefore(userId);
            book.accountRollback.captureBalanceBefore(userId, assetId);
            replaceBalanceInLane(scoped, userId, assetId, availableUnits, lockedUnits);
            return;
        }
        book.withUserAccount(
                userId,
                lane -> {
                    book.accountRollback.captureUserBefore(userId);
                    book.accountRollback.captureBalanceBefore(userId, assetId);
                    replaceBalanceInLane(lane, userId, assetId, availableUnits, lockedUnits);
                    return null;
                });
        book.markBalancesChanged();
        book.markUserChanged(userId);
    }

    private void replaceBalanceInLane(
            AccountState lane, long userId, int assetId, long availableUnits, long lockedUnits) {
        IntObjectHashMap<AccountBalance> balances = lane.userBalances(userId);
        AccountBalance current = balances == null ? null : balances.get(assetId);
        CoreGuards.rejectIf(current == null, "runtime balance is not registered");
        current.replace(availableUnits, lockedUnits);
        book.accountRollback.captureBalanceAfter(lane, userId, assetId);
    }

    void replaceBalance(AccountState lane, long userId, int assetId, long available, long locked) {
        book.requireAccountAccessForState(lane, userId);
        if (lane.matcherSettlementChanges() == null) {
            replaceBalance(userId, assetId, available, locked);
            return;
        }
        book.accountRollback.captureBalanceBefore(lane, userId, assetId);
        replaceBalanceInLane(lane, userId, assetId, available, locked);
    }

    Position updatePositionInLane(
            AccountState lane,
            long positionKey,
            long userId,
            int symbolId,
            int assetId,
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits,
            CoreMarginMode marginMode,
            CorePositionSide positionSide) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane == null || lane != book.readableAccountsForUser(userId),
                "position update must execute in its owning Account Lane");
        Position current = lane.position(positionKey);
        if (current == null) {
            Position created =
                    new Position(
                            userId,
                            symbolId,
                            assetId,
                            marginMode,
                            positionSide,
                            instrument,
                            signedQuantitySteps,
                            entryPriceTicks,
                            entryValueTicks,
                            realizedPnlUnits,
                            positionMarginUnits);
            lane.storePosition(positionKey, created.laneValue());
            AccountBook.indexPosition(lane, positionKey, created);
            book.publishPosition(lane, positionKey, created);
            return created;
        }
        boolean wasOpen = current.signedQuantitySteps() != 0;
        int oldSymbol = current.symbolId();
        current.applyInPlace(
                instrument,
                signedQuantitySteps,
                entryPriceTicks,
                entryValueTicks,
                realizedPnlUnits,
                positionMarginUnits);
        boolean isOpen = current.signedQuantitySteps() != 0;
        if (wasOpen && (!isOpen || oldSymbol != current.symbolId()))
            PositionIndexOps.unindexOpenPosition(lane, positionKey, current.userId(), oldSymbol);
        if ((!wasOpen && isOpen) || oldSymbol != current.symbolId())
            PositionIndexOps.indexOpenPosition(lane, positionKey, current);
        book.publishPosition(lane, positionKey, current);
        return current;
    }

    Order updateOrderInLane(
            AccountState lane,
            long orderId,
            long executed,
            long remaining,
            long feeUnits,
            long executedValueHigh,
            long executedValueLow,
            CoreOrderStatus status,
            long revision,
            long commitTimestamp,
            long commitPosition) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane == null, "order update must execute in its owning Account Lane");
        Order order =
                lane.updateOrderInPlace(
                        orderId,
                        executed,
                        remaining,
                        feeUnits,
                        status,
                        revision,
                        commitTimestamp,
                        commitPosition);
        order.executionValue(executedValueHigh, executedValueLow);
        book.publishOrder(lane, orderId, order);
        return order;
    }

    Order updateOrderStatusInLane(
            AccountState lane,
            long orderId,
            CoreOrderStatus status,
            long revision,
            long commitTimestamp,
            long commitPosition) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane == null, "order status update must execute in its owning Account Lane");
        Order order =
                lane.updateOrderStatusInPlace(
                        orderId, status, revision, commitTimestamp, commitPosition);
        book.publishOrder(lane, orderId, order);
        return order;
    }

    OrderFundsReservation updateReservationInLane(
            AccountState lane,
            long orderId,
            long nextConsumed,
            long nextReleased,
            boolean publish) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane == null, "reservation update must execute in its owning Account Lane");
        OrderFundsReservation reservation = lane.reservation(orderId);
        if (reservation == null)
            throw new IllegalArgumentException("runtime reservation is not registered: " + orderId);
        long previousReserved = reservation.reservedUnits();
        CoreGuards.rejectIf(
                nextReleased < reservation.releasedUnits(), "reservation release moved backwards");
        reservation.setConsumedInPlace(nextConsumed);
        if (nextReleased != reservation.releasedUnits())
            reservation.releaseInPlace(nextReleased - reservation.releasedUnits());
        lane.updatePendingReservationInPlace(reservation, previousReserved);
        if (publish) book.publishReservation(lane, orderId, reservation);
        return reservation;
    }

    void replacePosition(long positionKey, Position position) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(position.userId());
        book.accountRollback.capturePositionBefore(positionKey, position.userId());
        Position previous = book.position(positionKey);
        CoreGuards.rejectIf(
                previous != null && previous.userId() != position.userId(),
                "runtime position owner cannot change");
        book.withUserAccount(
                position.userId(),
                lane -> {
                    lane.storePosition(positionKey, position.laneValue());
                    PositionIndexOps.replacePositionIndexes(lane, positionKey, previous, position);
                    return null;
                });
        book.publishPosition(positionKey, position);
        if (book.currentAccountCommandScope() == null) {
            book.changedPosition(positionKey, position);
            book.markUserChanged(position.userId());
            if (previous != null) book.markUserChanged(previous.userId());
        }
    }

    void putLiquidation(RiskScanner.LiquidationOrder liquidation) {
        book.assertOwner();
        book.accountRollback.captureUserBefore(liquidation.userId());
        if (book.liquidation(liquidation.liquidationId()) != null)
            throw new IllegalArgumentException(
                    "runtime liquidation already exists: " + liquidation.liquidationId());
        book.withUserAccount(
                liquidation.userId(),
                lane -> {
                    lane.storeLiquidation(liquidation.liquidationId(), liquidation);
                    AccountBook.indexActiveLiquidation(lane, liquidation);
                    book.publishLiquidation(liquidation.liquidationId(), liquidation);
                    return null;
                });
        if (book.currentAccountCommandScope() == null) {
            book.changedLiquidations.put(liquidation.liquidationId(), liquidation);
        }
        book.markUserChanged(liquidation.userId());
    }

    void putRiskSnapshot(long positionKey, RiskMarginCalculator.Snapshot snapshot) {
        book.assertOwner();
        book.rejectUnsupportedOrderBatchMutation("risk snapshot");
        book.accountRollback.captureUserBefore(snapshot.userId());
        book.accountRollback.captureRiskSnapshotBefore(positionKey, snapshot.userId());
        book.withUserAccount(
                snapshot.userId(),
                lane -> {
                    lane.storeRiskSnapshot(positionKey, snapshot);
                    book.publishRiskSnapshot(positionKey, snapshot);
                    return null;
                });
        if (book.currentAccountCommandScope() == null)
            book.changedRiskSnapshots.put(positionKey, snapshot);
        book.markUserChanged(snapshot.userId());
    }
}
