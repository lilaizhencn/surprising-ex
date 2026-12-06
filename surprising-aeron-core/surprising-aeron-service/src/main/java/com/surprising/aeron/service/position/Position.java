package com.surprising.aeron.service.position;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.support.collection.ImmutableLongArrayList;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
public final class Position {
    @Getter private long userId;
    @Getter private int symbolId;
    @Getter private int assetId;
    @Getter private CoreMarginMode marginMode;
    @Getter private CorePositionSide positionSide;
    @Getter private CoreInstrument instrument;
    @Getter private long signedQuantitySteps;
    @Getter private long entryPriceTicks;
    @Getter private long entryValueTicks;
    @Getter private long realizedPnlUnits;
    @Getter private long positionMarginUnits;
    private boolean mutable;
    private boolean publicationSlot;

    private Position() {
        publicationSlot = true;
    }

    public Position(
            long userId,
            int symbolId,
            int assetId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits) {
        validate(
                userId,
                symbolId,
                assetId,
                marginMode,
                positionSide,
                instrument,
                signedQuantitySteps,
                entryPriceTicks,
                entryValueTicks,
                positionMarginUnits);
        this.userId = userId;
        this.symbolId = symbolId;
        this.assetId = assetId;
        this.marginMode = marginMode;
        this.positionSide = positionSide;
        this.instrument = instrument;
        this.signedQuantitySteps = signedQuantitySteps;
        this.entryPriceTicks = entryPriceTicks;
        this.entryValueTicks = entryValueTicks;
        this.realizedPnlUnits = realizedPnlUnits;
        this.positionMarginUnits = positionMarginUnits;
        this.mutable = true;
    }

    private static void validate(
            long userId,
            int symbolId,
            int assetId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long positionMarginUnits) {
        if (userId <= 0
                || symbolId < 0
                || assetId < 0
                || marginMode == null
                || positionSide == null
                || instrument == null
                || positionMarginUnits < 0)
            throw new IllegalArgumentException("invalid runtime position");
        if (signedQuantitySteps == 0) {
            CoreGuards.rejectIf(
                    entryPriceTicks != 0 || entryValueTicks != 0 || positionMarginUnits != 0,
                    "flat runtime position contains open state");
        } else if (entryPriceTicks <= 0 || entryValueTicks <= 0) {
            throw new IllegalArgumentException("open runtime position is incomplete");
        }
    }

    public Position snapshot() {
        Position copy =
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
        copy.mutable = false;
        return copy;
    }

    public Position copyIntoPublicationSlot(Position target) {
        if (target == null) target = new Position();
        CoreGuards.rejectIf(!target.publicationSlot, "position target is not a publication slot");
        target.userId = userId;
        target.symbolId = symbolId;
        target.assetId = assetId;
        target.marginMode = marginMode;
        target.positionSide = positionSide;
        target.instrument = instrument;
        target.signedQuantitySteps = signedQuantitySteps;
        target.entryPriceTicks = entryPriceTicks;
        target.entryValueTicks = entryValueTicks;
        target.realizedPnlUnits = realizedPnlUnits;
        target.positionMarginUnits = positionMarginUnits;
        return target;
    }

    public void clearPublicationSlot() {
        CoreGuards.rejectStateIf(!publicationSlot, "position is not a publication slot");
        instrument = null;
        marginMode = null;
        positionSide = null;
    }

    public Position laneValue() {
        return mutable
                ? this
                : new Position(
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
    }

    public Position publicationValue() {
        return mutable ? snapshot() : this;
    }

    public void applyInPlace(
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits) {
        CoreGuards.rejectIf(
                this.instrument != instrument
                        && (instrument == null
                                || !this.instrument
                                        .instrumentId()
                                        .equals(instrument.instrumentId())),
                "position instrument mismatch");
        validate(
                userId,
                symbolId,
                assetId,
                marginMode,
                positionSide,
                this.instrument,
                signedQuantitySteps,
                entryPriceTicks,
                entryValueTicks,
                positionMarginUnits);
        this.signedQuantitySteps = signedQuantitySteps;
        this.entryPriceTicks = entryPriceTicks;
        this.entryValueTicks = entryValueTicks;
        this.realizedPnlUnits = realizedPnlUnits;
        this.positionMarginUnits = positionMarginUnits;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof Position value)) return false;
        return userId == value.userId
                && symbolId == value.symbolId
                && assetId == value.assetId
                && (instrument == value.instrument
                        || (instrument != null
                                && value.instrument != null
                                && instrument
                                        .instrumentId()
                                        .equals(value.instrument.instrumentId())))
                && signedQuantitySteps == value.signedQuantitySteps
                && entryPriceTicks == value.entryPriceTicks
                && entryValueTicks == value.entryValueTicks
                && realizedPnlUnits == value.realizedPnlUnits
                && positionMarginUnits == value.positionMarginUnits
                && marginMode == value.marginMode
                && positionSide == value.positionSide;
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(
                userId,
                symbolId,
                assetId,
                marginMode,
                positionSide,
                System.identityHashCode(instrument),
                signedQuantitySteps,
                entryPriceTicks,
                entryValueTicks,
                realizedPnlUnits,
                positionMarginUnits);
    }

    @Override
    public String toString() {
        return "Position[userId="
                + userId
                + ", symbolId="
                + symbolId
                + ", assetId="
                + assetId
                + ", positionSide="
                + positionSide
                + ", signedQuantitySteps="
                + signedQuantitySteps
                + "]";
    }

    public static final class CloseCapacity {
        private static final Comparator<Order> NEWEST_FIRST =
                Comparator.comparingLong(Order::createdAtEpochMillis)
                        .reversed()
                        .thenComparing(Comparator.comparingLong(Order::orderId).reversed());

        private CloseCapacity() {}

        public static List<Long> conflictsFor(
                AccountPartition lane,
                long userId,
                int symbolId,
                long positionKey,
                CorePositionSide positionSide,
                CoreOrderSide closeSide,
                long excludedOrderId,
                long incomingQuantitySteps) {
            CoreGuards.rejectIf(
                    incomingQuantitySteps <= 0, "incoming close quantity must be positive");
            Position position = lane.position(positionKey);
            long positionQuantity =
                    position == null ? 0 : Math.absExact(position.signedQuantitySteps());
            long requestedQuantity = 0;
            var ids = lane.activeOrderIds(userId);
            if (ids == null) return List.of();
            var iterator = ids.iterator();
            while (iterator.hasNext()) {
                long orderId = iterator.nextValue();
                if (orderId == excludedOrderId || lane.pendingReservation(orderId)) continue;
                Order order = lane.order(orderId);
                if (matches(order, userId, symbolId, positionSide, closeSide)) {
                    CoreGuards.rejectIf(
                            order.reduceOnly()
                                    && (orderId <= 0
                                            || order.remainingQuantitySteps() <= 0
                                            || order.clusterPosition() < 0),
                            "invalid close-capacity commitment");
                    requestedQuantity =
                            Math.addExact(requestedQuantity, order.remainingQuantitySteps());
                }
            }
            long overflow =
                    Math.subtractExact(
                            Math.addExact(requestedQuantity, incomingQuantitySteps),
                            positionQuantity);
            if (overflow <= 0) return List.of();
            ArrayList<Order> candidates = new ArrayList<>();
            iterator = ids.iterator();
            while (iterator.hasNext()) {
                long orderId = iterator.nextValue();
                if (orderId == excludedOrderId || lane.pendingReservation(orderId)) continue;
                Order order = lane.order(orderId);
                if (matches(order, userId, symbolId, positionSide, closeSide)
                        && order.reduceOnly()) {
                    candidates.add(order);
                }
            }
            if (candidates.isEmpty()) return List.of();
            candidates.sort(NEWEST_FIRST);
            long[] conflicts = new long[candidates.size()];
            int count = 0;
            long released = 0;
            for (int index = 0; index < candidates.size(); index++) {
                Order order = candidates.get(index);
                conflicts[count++] = order.orderId();
                released = Math.addExact(released, order.remainingQuantitySteps());
                if (released >= overflow) break;
            }
            return ImmutableLongArrayList.takeOwnership(
                    count == conflicts.length ? conflicts : Arrays.copyOf(conflicts, count));
        }

        private static boolean matches(
                Order order,
                long userId,
                int symbolId,
                CorePositionSide positionSide,
                CoreOrderSide closeSide) {
            return order != null
                    && order.status() == CoreOrderStatus.OPEN
                    && order.userId() == userId
                    && order.symbolId() == symbolId
                    && order.positionSide() == positionSide
                    && order.side() == closeSide;
        }
    }

    public record IndexValue(
            long userId,
            String instrumentId,
            String asset,
            CorePositionSide positionSide,
            long signedQuantitySteps) {}
}
