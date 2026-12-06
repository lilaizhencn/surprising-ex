package com.surprising.aeron.service.order;

import static com.surprising.aeron.service.core.AccountBook.*;

import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.model.InstrumentId;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.ReservationKind;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.settlement.TradeSettlementPlan;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.agrona.collections.Long2LongHashMap;
import org.eclipse.collections.impl.map.mutable.primitive.*;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

@Accessors(fluent = true, chain = false)
public final class OrderFundsReservation {
    @Getter private long orderId;
    @Getter private long userId;
    @Getter private int symbolId;
    @Getter private ReservationKind kind;
    @Getter private int assetId;
    @Getter private long totalReservedUnits;
    @Getter private long releasedUnits;
    @Getter private long consumedUnits;
    @Getter private long orderQuantitySteps;
    private boolean mutable;
    private boolean orderSlot;
    private boolean publicationSlot;

    public OrderFundsReservation(
            long orderId,
            long userId,
            int symbolId,
            ReservationKind kind,
            int assetId,
            long totalReservedUnits,
            long releasedUnits,
            long consumedUnits,
            long orderQuantitySteps) {
        validate(
                orderId,
                userId,
                symbolId,
                kind,
                assetId,
                totalReservedUnits,
                releasedUnits,
                consumedUnits,
                orderQuantitySteps);
        this.orderId = orderId;
        this.userId = userId;
        this.symbolId = symbolId;
        this.kind = kind;
        this.assetId = assetId;
        this.totalReservedUnits = totalReservedUnits;
        this.releasedUnits = releasedUnits;
        this.consumedUnits = consumedUnits;
        this.orderQuantitySteps = orderQuantitySteps;
        this.mutable = true;
    }

    private static void validate(
            long orderId,
            long userId,
            int symbolId,
            ReservationKind kind,
            int assetId,
            long totalReservedUnits,
            long releasedUnits,
            long consumedUnits,
            long orderQuantitySteps) {
        if (orderId <= 0
                || userId <= 0
                || symbolId < 0
                || kind == null
                || assetId < 0
                || totalReservedUnits <= 0
                || releasedUnits < 0
                || consumedUnits < 0
                || Math.addExact(releasedUnits, consumedUnits) > totalReservedUnits
                || orderQuantitySteps <= 0) {
            throw new IllegalArgumentException("invalid runtime reservation");
        }
    }

    public static OrderFundsReservation prepareForOrderSlot(
            OrderFundsReservation target,
            long orderId,
            long userId,
            int symbolId,
            ReservationKind kind,
            int assetId,
            long reservedUnits,
            long quantitySteps) {
        validate(orderId, userId, symbolId, kind, assetId, reservedUnits, 0, 0, quantitySteps);
        if (target == null) {
            target =
                    new OrderFundsReservation(
                            orderId,
                            userId,
                            symbolId,
                            kind,
                            assetId,
                            reservedUnits,
                            0,
                            0,
                            quantitySteps);
            target.orderSlot = true;
            return target;
        }
        CoreGuards.rejectIf(
                !target.orderSlot || !target.mutable,
                "reservation is not an authoritative order slot");
        target.orderId = orderId;
        target.userId = userId;
        target.symbolId = symbolId;
        target.kind = kind;
        target.assetId = assetId;
        target.totalReservedUnits = reservedUnits;
        target.releasedUnits = target.consumedUnits = 0;
        target.orderQuantitySteps = quantitySteps;
        return target;
    }

    public long reservedUnits() {
        return Math.subtractExact(totalReservedUnits, Math.addExact(releasedUnits, consumedUnits));
    }

    public OrderFundsReservation snapshot() {
        OrderFundsReservation copy =
                new OrderFundsReservation(
                        orderId,
                        userId,
                        symbolId,
                        kind,
                        assetId,
                        totalReservedUnits,
                        releasedUnits,
                        consumedUnits,
                        orderQuantitySteps);
        copy.mutable = false;
        return copy;
    }

    public OrderFundsReservation copyIntoPublicationSlot(OrderFundsReservation target) {
        if (target == null) {
            target = snapshot();
            target.publicationSlot = true;
            return target;
        }
        CoreGuards.rejectIf(
                !target.publicationSlot || target.mutable || target.orderSlot,
                "reservation copy target is not a publication slot");
        target.orderId = orderId;
        target.userId = userId;
        target.symbolId = symbolId;
        target.kind = kind;
        target.assetId = assetId;
        target.totalReservedUnits = totalReservedUnits;
        target.releasedUnits = releasedUnits;
        target.consumedUnits = consumedUnits;
        target.orderQuantitySteps = orderQuantitySteps;
        return target;
    }

    public void clearPublicationSlot() {
        CoreGuards.rejectStateIf(
                !publicationSlot || mutable || orderSlot, "reservation is not a publication slot");
        orderId = userId = 0;
        kind = null;
    }

    public OrderFundsReservation laneValue() {
        return mutable
                ? this
                : new OrderFundsReservation(
                        orderId,
                        userId,
                        symbolId,
                        kind,
                        assetId,
                        totalReservedUnits,
                        releasedUnits,
                        consumedUnits,
                        orderQuantitySteps);
    }

    public OrderFundsReservation publicationValue() {
        return mutable ? snapshot() : this;
    }

    public void releaseInPlace(long units) {
        CoreGuards.rejectIf(units < 0 || units > reservedUnits(), "invalid runtime release");
        releasedUnits = Math.addExact(releasedUnits, units);
    }

    public void setConsumedInPlace(long nextConsumed) {
        CoreGuards.rejectIf(
                nextConsumed < consumedUnits
                        || Math.addExact(releasedUnits, nextConsumed) > totalReservedUnits,
                "invalid runtime consumption");
        consumedUnits = nextConsumed;
    }

    public OrderFundsReservation release(long units) {
        CoreGuards.rejectIf(units < 0 || units > reservedUnits(), "invalid runtime release");
        if (units == 0) return this;
        return new OrderFundsReservation(
                orderId,
                userId,
                symbolId,
                kind,
                assetId,
                totalReservedUnits,
                Math.addExact(releasedUnits, units),
                consumedUnits,
                orderQuantitySteps);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof OrderFundsReservation value)) return false;
        return orderId == value.orderId
                && userId == value.userId
                && symbolId == value.symbolId
                && assetId == value.assetId
                && totalReservedUnits == value.totalReservedUnits
                && releasedUnits == value.releasedUnits
                && consumedUnits == value.consumedUnits
                && orderQuantitySteps == value.orderQuantitySteps
                && kind == value.kind;
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(
                orderId,
                userId,
                symbolId,
                kind,
                assetId,
                totalReservedUnits,
                releasedUnits,
                consumedUnits,
                orderQuantitySteps);
    }

    @Override
    public String toString() {
        return "OrderFundsReservation[orderId="
                + orderId
                + ", userId="
                + userId
                + ", assetId="
                + assetId
                + ", totalReservedUnits="
                + totalReservedUnits
                + ", releasedUnits="
                + releasedUnits
                + ", consumedUnits="
                + consumedUnits
                + "]";
    }

    public static final class Snapshot {
        @Getter private final long orderId;
        @Getter private final String instrumentId;
        @Getter private final ReservationKind kind;
        @Getter private final String asset;
        @Getter private final long reservedUnits;
        @Getter private final long releasedUnits;
        @Getter private final long consumedUnits;
        @Getter private final long orderQuantitySteps;

        public Snapshot(
                long orderId,
                String instrumentId,
                ReservationKind kind,
                String asset,
                long reservedUnits,
                long releasedUnits,
                long consumedUnits,
                long orderQuantitySteps) {
            CoreGuards.rejectIf(
                    orderId <= 0
                            || kind == null
                            || reservedUnits <= 0
                            || releasedUnits < 0
                            || consumedUnits < 0
                            || Math.addExact(releasedUnits, consumedUnits) > reservedUnits
                            || orderQuantitySteps <= 0,
                    "invalid order reservation");
            this.orderId = orderId;
            this.instrumentId = InstrumentId.requireValid(instrumentId);
            this.kind = kind;
            this.asset = AssetBalance.normalizeAsset(asset);
            this.reservedUnits = reservedUnits;
            this.releasedUnits = releasedUnits;
            this.consumedUnits = consumedUnits;
            this.orderQuantitySteps = orderQuantitySteps;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Snapshot value
                            && orderId == value.orderId
                            && kind == value.kind
                            && reservedUnits == value.reservedUnits
                            && releasedUnits == value.releasedUnits
                            && consumedUnits == value.consumedUnits
                            && orderQuantitySteps == value.orderQuantitySteps
                            && instrumentId.equals(value.instrumentId)
                            && asset.equals(value.asset);
        }

        @Override
        public int hashCode() {
            int hash = Long.hashCode(orderId);
            hash = 31 * hash + instrumentId.hashCode();
            hash = 31 * hash + kind.hashCode();
            hash = 31 * hash + asset.hashCode();
            hash = 31 * hash + Long.hashCode(reservedUnits);
            hash = 31 * hash + Long.hashCode(releasedUnits);
            hash = 31 * hash + Long.hashCode(consumedUnits);
            return 31 * hash + Long.hashCode(orderQuantitySteps);
        }

        @Override
        public String toString() {
            return "OrderFundsReservation.Snapshot[orderId="
                    + orderId
                    + ", instrumentId="
                    + instrumentId
                    + ", kind="
                    + kind
                    + ", asset="
                    + asset
                    + ", reservedUnits="
                    + reservedUnits
                    + ", releasedUnits="
                    + releasedUnits
                    + ", consumedUnits="
                    + consumedUnits
                    + ", orderQuantitySteps="
                    + orderQuantitySteps
                    + "]";
        }

        public long remainingUnits() {
            return Math.subtractExact(reservedUnits, Math.addExact(releasedUnits, consumedUnits));
        }
    }

    @RequiredArgsConstructor
    public static final class PendingTracker {
        final AccountBook owner;
        final PendingReservationSequenceIndex pendingReservationsBySequence =
                new PendingReservationSequenceIndex(4_096);
        final Long2LongHashMap pendingReservationUsers = new Long2LongHashMap(4_096, 0.65f, 0);
        final LongIntHashMap pendingReservationCountsByUser = new LongIntHashMap(4_096);
        private final LongIntHashMap matcherRemovedByUserScratch = new LongIntHashMap(64);
        @Getter int totalPendingReservations;
        final LongObjectHashMap<PendingBatch> batches = new LongObjectHashMap<>();

        /** 一批已准入订单的借用收据，保存原命令数组及剩余预留数。Owner 按完成项递减，归零后移除，必须先移除收据再让原批次归还订单租约。 */
        public static final class PendingBatch {
            @Getter final long userId;
            final Order[] orders;
            @Getter final int count;
            @Getter int remaining;

            PendingBatch(long userId, Order[] orders, int count) {
                this.userId = userId;
                this.orders = orders;
                this.count = count;
                this.remaining = count;
            }

            public Order order(int index) {
                return orders[index];
            }
        }

        public void registerBatch(long sequence, long userId, Order[] orders, int count) {
            CoreGuards.rejectStateIf(
                    batches.containsKey(sequence)
                            || pendingReservationsBySequence.containsKey(sequence),
                    "batch reservation was registered twice");
            batches.put(sequence, new PendingBatch(userId, orders, count));
            pendingReservationCountsByUser.addToValue(userId, count);
            totalPendingReservations = Math.addExact(totalPendingReservations, count);
        }

        public void completedBatchItems(long sequence, int count) {
            PendingBatch batch = batches.get(sequence);
            if (batch == null || count == 0) return;
            CoreGuards.rejectStateIf(
                    count > batch.remaining, "batch reservation completion overflow");
            batch.remaining -= count;
            totalPendingReservations = Math.subtractExact(totalPendingReservations, count);
            int remaining = pendingReservationCountsByUser.addToValue(batch.userId, -count);
            if (remaining == 0) pendingReservationCountsByUser.removeKey(batch.userId);
            if (batch.remaining == 0) batches.removeKey(sequence);
        }

        private void completeBatchRemainder(long sequence, PendingBatch batch) {
            int completed =
                    owner.onLane(
                            batch.userId,
                            lane -> {
                                int count = 0;
                                for (int i = 0; i < batch.count; i++) {
                                    Order order = batch.orders[i];
                                    if (order == null
                                            || lane.pendingReservationSequence(order.orderId())
                                                    != sequence) continue;
                                    OrderFundsReservation reservation =
                                            lane.reservation(order.orderId());
                                    owner.accountRollback()
                                            .captureBalanceBefore(
                                                    batch.userId, reservation.assetId());
                                    lane.completePendingReservation(order.orderId(), sequence);
                                    owner.accountRollback()
                                            .captureBalanceAfter(
                                                    lane, batch.userId, reservation.assetId());
                                    owner.changedOrder(order.orderId());
                                    owner.changedReservation(order.orderId());
                                    owner.changedUser(batch.userId);
                                    owner.markBalancesChanged();
                                    count++;
                                }
                                return count;
                            });
            CoreGuards.rejectStateIf(
                    completed != batch.remaining, "batch Lane reservation count mismatch");
            completedBatchItems(sequence, completed);
        }

        public void collectControlReservation(Order order, long coreSequence) {
            owner.assertOwner();
            CoreGuards.rejectStateIf(
                    coreSequence <= 0 || order == null || order.userId() <= 0,
                    "control reservation receipt is missing");
            long orderId = order.orderId();
            long userId = order.userId();
            CoreGuards.rejectStateIf(
                    pendingReservationUsers.containsKey(orderId),
                    "control reservation receipt was collected twice");
            indexPendingReservation(
                    userId, orderId, coreSequence, Math.incrementExact(totalPendingReservations));
            // 这里只登记身份路由，不能再向第二个 Owner 缓冲复制相同订单。
            owner.changedOrder(orderId);
            owner.changedReservation(orderId);
            owner.changedUser(userId);
            owner.markBalancesChanged();
        }

        public void indexPendingReservation(
                long userId, long orderId, long coreSequence, int nextTotalPendingReservations) {
            pendingReservationsBySequence.add(coreSequence, orderId);
            pendingReservationUsers.put(orderId, userId);
            pendingReservationCountsByUser.addToValue(userId, 1);
            totalPendingReservations = nextTotalPendingReservations;
        }

        public void completePendingReservation(long userId, long orderId, long coreSequence) {
            owner.assertOwner();
            owner.accountRollback().captureUserBefore(userId);
            owner.accountRollback().captureOrderBefore(orderId);
            owner.accountRollback().captureReservationBefore(orderId);
            int nextTotalPendingReservations = Math.subtractExact(totalPendingReservations, 1);
            CoreGuards.rejectStateIf(
                    nextTotalPendingReservations < 0,
                    "pending reservation counters are inconsistent");
            requirePendingReservationIndex(orderId, coreSequence, userId);
            OrderFundsReservation reservation =
                    owner.onLane(
                            userId,
                            accountLane -> {
                                OrderFundsReservation currentReservation =
                                        accountLane.reservation(orderId);
                                if (currentReservation != null)
                                    owner.accountRollback()
                                            .captureBalanceBefore(
                                                    userId, currentReservation.assetId());
                                accountLane
                                        .clientKeysByOrderId()
                                        .forEach(
                                                orderId,
                                                clientKey ->
                                                        owner.accountRollback()
                                                                .captureClientOrderBefore(
                                                                        userId, clientKey));
                                accountLane.completePendingReservation(orderId, coreSequence);
                                if (currentReservation != null)
                                    owner.accountRollback()
                                            .captureBalanceAfter(
                                                    accountLane,
                                                    userId,
                                                    currentReservation.assetId());
                                return currentReservation;
                            });
            owner.changedOrder(orderId);
            owner.changedReservation(orderId);
            owner.changedUser(userId);
            if (reservation != null) owner.markBalancesChanged();
            unindexPendingReservation(orderId, coreSequence, userId, nextTotalPendingReservations);
        }

        public void completePendingReservations(long coreSequence) {
            owner.assertOwner();
            CoreGuards.rejectIf(coreSequence <= 0, "coreSequence must be positive");
            PendingBatch batch = batches.get(coreSequence);
            if (batch != null) {
                completeBatchRemainder(coreSequence, batch);
                return;
            }
            long firstOrderId = pendingReservationsBySequence.firstOrderId(coreSequence);
            if (firstOrderId == 0) return;
            if (!pendingReservationsBySequence.hasAdditional(coreSequence)) {
                long userId = pendingReservationUsers.getOrDefault(firstOrderId, 0);
                CoreGuards.rejectStateIf(userId == 0, "pending reservation owner is missing");
                completePendingReservation(userId, firstOrderId, coreSequence);
                return;
            }
            long[] pending = pendingReservationsBySequence.orderIds(coreSequence);
            if (pending.length == 0) return;
            long[] userIds = new long[pending.length];
            for (int index = 0; index < pending.length; index++) {
                long userId = pendingReservationUsers.getOrDefault(pending[index], 0);
                CoreGuards.rejectStateIf(userId == 0, "pending reservation owner is missing");
                userIds[index] = userId;
            }
            int remainingPendingReservations = totalPendingReservations;
            OrderFundsReservation[] reservations = new OrderFundsReservation[pending.length];
            long selectedLanes = 0;
            for (int index = 0; index < pending.length; index++) {
                long orderId = pending[index];
                long userId = userIds[index];
                CoreGuards.rejectIf(
                        orderId <= 0 || userId <= 0, "invalid pending reservation completion");
                owner.accountRollback().captureUserBefore(userId);
                owner.accountRollback().captureOrderBefore(orderId);
                owner.accountRollback().captureReservationBefore(orderId);
                requirePendingReservationIndex(orderId, coreSequence, userId);
                reservations[index] =
                        owner.onLane(
                                userId,
                                lane -> {
                                    OrderFundsReservation reservation = lane.reservation(orderId);
                                    if (reservation != null)
                                        owner.accountRollback()
                                                .captureBalanceBefore(
                                                        userId, reservation.assetId());
                                    lane.clientKeysByOrderId()
                                            .forEach(
                                                    orderId,
                                                    clientKey ->
                                                            owner.accountRollback()
                                                                    .captureClientOrderBefore(
                                                                            userId, clientKey));
                                    lane.requirePendingReservationCompletion(orderId, coreSequence);
                                    return reservation;
                                });
                remainingPendingReservations = Math.subtractExact(remainingPendingReservations, 1);
                CoreGuards.rejectStateIf(
                        remainingPendingReservations < 0,
                        "pending reservation counters are inconsistent");
                selectedLanes |= owner.topology().accountLaneMask(userId);
            }
            while (selectedLanes != 0) {
                int laneId = Long.numberOfTrailingZeros(selectedLanes);
                selectedLanes &= selectedLanes - 1;
                owner.onLane(
                        laneId,
                        lane -> {
                            for (int index = 0; index < pending.length; index++) {
                                long userId = userIds[index];
                                if (owner.topology().accountLaneId(userId) != laneId) continue;
                                lane.completePendingReservation(pending[index], coreSequence);
                                owner.accountRollback()
                                        .captureBalanceAfter(
                                                lane, userId, reservations[index].assetId());
                            }
                            lane.recordSettlementOperation();
                            return null;
                        });
            }
            for (int index = 0; index < pending.length; index++) {
                long orderId = pending[index];
                long userId = userIds[index];
                owner.changedOrder(orderId);
                owner.changedReservation(orderId);
                owner.changedUser(userId);
                owner.markBalancesChanged();
                int nextTotalPendingReservations = Math.subtractExact(totalPendingReservations, 1);
                unindexPendingReservation(
                        orderId, coreSequence, userId, nextTotalPendingReservations);
            }
        }

        void requirePendingReservationIndex(long orderId, long coreSequence, long userId) {
            long indexedUserId = pendingReservationUsers.getOrDefault(orderId, 0);
            CoreGuards.rejectStateIf(
                    indexedUserId != userId
                            || !pendingReservationsBySequence.contains(coreSequence, orderId),
                    "pending reservation index differs from account lane state");
        }

        public void unindexPendingReservation(
                long orderId, long coreSequence, long userId, int nextTotalPendingReservations) {
            requirePendingReservationIndex(orderId, coreSequence, userId);
            pendingReservationsBySequence.remove(coreSequence, orderId);
            pendingReservationUsers.remove(orderId);
            int nextUserCount = Math.subtractExact(pendingReservationCountsByUser.get(userId), 1);
            if (nextUserCount == 0) pendingReservationCountsByUser.removeKey(userId);
            else pendingReservationCountsByUser.put(userId, nextUserCount);
            totalPendingReservations = nextTotalPendingReservations;
        }

        public void unindexMatcherPendingReservations(TradeSettlementPlan plan) {
            if (plan == null || !pendingReservationsBySequence.containsKey(plan.coreSequence()))
                return;
            LongIntHashMap removedByUser = matcherRemovedByUserScratch;
            removedByUser.clear();
            int removed = 0;
            for (int index = 0; index < plan.orderCount(); index++) {
                long orderId = plan.orderId(index);
                if (!pendingReservationsBySequence.contains(plan.coreSequence(), orderId)) continue;
                long userId = pendingReservationUsers.getOrDefault(orderId, 0);
                CoreGuards.rejectStateIf(
                        userId == 0, "matcher pending reservation owner is missing");
                removedByUser.addToValue(userId, 1);
                removed++;
            }
            if (removed == 0) return;
            for (int index = 0; index < plan.orderCount(); index++) {
                long orderId = plan.orderId(index);
                if (!pendingReservationsBySequence.contains(plan.coreSequence(), orderId)) continue;
                pendingReservationsBySequence.remove(plan.coreSequence(), orderId);
                pendingReservationUsers.remove(orderId);
            }
            removedByUser.forEachKeyValue((userId, count) -> {
                int next = Math.subtractExact(pendingReservationCountsByUser.get(userId), count);
                if (next == 0) pendingReservationCountsByUser.removeKey(userId);
                else if (next > 0) pendingReservationCountsByUser.put(userId, next);
                else
                    throw new IllegalStateException(
                            "pending reservation counters are inconsistent");
            });
            totalPendingReservations = Math.subtractExact(totalPendingReservations, removed);
            removedByUser.clear();
        }

        public boolean pendingReservation(long orderId, long userId) {
            owner.assertOwner();
            AccountPartition scoped = owner.currentLaneCommandScope();
            if (scoped != null) {
                CoreGuards.rejectStateIf(
                        scoped.laneId() != owner.topology().accountLaneId(userId),
                        "pending reservation query crossed its owner lane");
                return scoped.pendingReservation(orderId);
            }
            if (pendingReservationUsers.getOrDefault(orderId, 0) == userId) return true;
            for (PendingBatch batch : batches.values()) {
                if (batch.userId != userId) continue;
                for (int index = 0; index < batch.count; index++) {
                    Order order = batch.orders[index];
                    if (order != null && order.orderId() == orderId) return true;
                }
            }
            return false;
        }

        public long pendingReservedUnits(long userId, int assetId) {
            owner.assertOwner();
            return owner.onLaneReadOnly(
                    owner.topology().accountLaneId(userId),
                    lane -> lane.pendingReservedUnits(userId, assetId));
        }

        public int pendingReservationCount(long userId) {
            owner.assertOwner();
            AccountPartition scoped = owner.currentLaneCommandScope();
            if (scoped != null) {
                CoreGuards.rejectStateIf(
                        scoped.laneId() != owner.topology().accountLaneId(userId),
                        "pending reservation count crossed its owner lane");
                return scoped.pendingReservationCount(userId);
            }
            return pendingReservationCountsByUser.get(userId);
        }

        public int pendingReservationCount() {
            owner.assertOwner();
            return totalPendingReservations;
        }

        public void assertPendingReservationCounts() {
            int lanePendingReservations = 0;
            for (int laneId = 0; laneId < owner.accountLaneCount(); laneId++) {
                int currentLaneId = laneId;
                lanePendingReservations =
                        Math.addExact(
                                lanePendingReservations,
                                owner.onLane(
                                        currentLaneId, AccountPartition::pendingReservationCount));
            }
            if (lanePendingReservations != totalPendingReservations) {
                throw new IllegalStateException(
                        "pending reservation counters differ from account lanes, lane="
                                + lanePendingReservations
                                + ", total="
                                + totalPendingReservations);
            }
        }

        /** 命令序号到预留订单编号的 primitive 索引。 */
        static final class PendingReservationSequenceIndex {
            static final long[] EMPTY_ORDER_IDS = new long[0];
            final Long2LongHashMap firstOrderBySequence;
            final LongObjectHashMap<LongHashSet> additionalOrdersBySequence;

            PendingReservationSequenceIndex(int initialCapacity) {
                firstOrderBySequence = new Long2LongHashMap(initialCapacity, 0.65f, 0);
                additionalOrdersBySequence = new LongObjectHashMap<>();
            }

            long firstOrderId(long coreSequence) {
                return firstOrderBySequence.get(coreSequence);
            }

            boolean hasAdditional(long coreSequence) {
                LongHashSet additional = additionalOrdersBySequence.get(coreSequence);
                return additional != null && !additional.isEmpty();
            }

            void add(long coreSequence, long orderId) {
                long firstOrderId = firstOrderBySequence.get(coreSequence);
                if (firstOrderId == 0) {
                    firstOrderBySequence.put(coreSequence, orderId);
                    return;
                }
                CoreGuards.rejectStateIf(
                        firstOrderId == orderId, "reservation is already indexed for sequence");
                LongHashSet additionalOrderIds = additionalOrdersBySequence.get(coreSequence);
                if (additionalOrderIds == null) {
                    additionalOrderIds = new LongHashSet();
                    additionalOrdersBySequence.put(coreSequence, additionalOrderIds);
                }
                CoreGuards.rejectStateIf(
                        !additionalOrderIds.add(orderId),
                        "reservation is already indexed for sequence");
            }

            boolean containsKey(long coreSequence) {
                return firstOrderBySequence.containsKey(coreSequence);
            }

            boolean contains(long coreSequence, long orderId) {
                long firstOrderId = firstOrderBySequence.get(coreSequence);
                if (firstOrderId == orderId) return orderId != 0;
                LongHashSet additionalOrderIds = additionalOrdersBySequence.get(coreSequence);
                return additionalOrderIds != null && additionalOrderIds.contains(orderId);
            }

            long[] orderIds(long coreSequence) {
                long firstOrderId = firstOrderBySequence.get(coreSequence);
                if (firstOrderId == 0) return EMPTY_ORDER_IDS;
                LongHashSet additionalOrderIds = additionalOrdersBySequence.get(coreSequence);
                if (additionalOrderIds == null || additionalOrderIds.isEmpty()) {
                    return new long[] {firstOrderId};
                }
                long[] additional = additionalOrderIds.toArray();
                long[] orderIds = new long[additional.length + 1];
                orderIds[0] = firstOrderId;
                System.arraycopy(additional, 0, orderIds, 1, additional.length);
                return orderIds;
            }

            void remove(long coreSequence, long orderId) {
                long firstOrderId = firstOrderBySequence.get(coreSequence);
                CoreGuards.rejectStateIf(
                        firstOrderId == 0, "pending reservation sequence is missing");
                LongHashSet additionalOrderIds = additionalOrdersBySequence.get(coreSequence);
                if (firstOrderId != orderId) {
                    CoreGuards.rejectStateIf(
                            additionalOrderIds == null || !additionalOrderIds.remove(orderId),
                            "pending reservation is missing from sequence");
                    if (additionalOrderIds.isEmpty())
                        additionalOrdersBySequence.removeKey(coreSequence);
                    return;
                }
                if (additionalOrderIds == null || additionalOrderIds.isEmpty()) {
                    firstOrderBySequence.remove(coreSequence);
                    return;
                }
                long promotedOrderId = additionalOrderIds.longIterator().next();
                additionalOrderIds.remove(promotedOrderId);
                firstOrderBySequence.put(coreSequence, promotedOrderId);
                if (additionalOrderIds.isEmpty())
                    additionalOrdersBySequence.removeKey(coreSequence);
            }

            boolean isEmpty() {
                return firstOrderBySequence.isEmpty();
            }

            void clear() {
                firstOrderBySequence.clear();
                additionalOrdersBySequence.clear();
            }
        }

        public long pendingUser(long key) {
            return pendingReservationUsers.get(key);
        }

        public boolean hasPendingUser(long key) {
            return pendingReservationUsers.containsKey(key);
        }

        public boolean pendingUserIndexEmpty() {
            return pendingReservationUsers.isEmpty();
        }

        public PendingBatch batch(long key) {
            return batches.get(key);
        }

        public boolean hasBatch(long key) {
            return batches.containsKey(key);
        }

        public boolean containsSequence(long sequence) {
            return pendingReservationsBySequence.containsKey(sequence);
        }

        public boolean sequenceIndexEmpty() {
            return pendingReservationsBySequence.isEmpty();
        }

        public long[] pendingOrderIds(long sequence) {
            return pendingReservationsBySequence.orderIds(sequence);
        }

        public void clearRestoredPendingReservations() {
            pendingReservationsBySequence.clear();
            batches.clear();
            pendingReservationUsers.clear();
            pendingReservationCountsByUser.clear();
            totalPendingReservations = 0;
            assertPendingReservationCounts();
        }
    }
}
