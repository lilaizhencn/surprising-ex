package com.surprising.aeron.service.account;

import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.support.collection.StateMapSupport;
import com.surprising.product.api.ProductLine;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 物化后的完整用户业务状态，保存余额、订单冻结、持仓及模式。 */
@Accessors(fluent = true, chain = false)
public final class UserAccountSnapshot {
    @Getter private final ProductLine productLine;
    @Getter private final long userId;
    @Getter private final long revision;
    @Getter private final Map<String, AssetBalance> balances;
    @Getter private final Map<Long, OrderFundsReservation.Snapshot> reservations;
    @Getter private final Map<String, CorePositionState> positions;
    @Getter private final CorePositionMode positionMode;

    public UserAccountSnapshot(
            ProductLine productLine,
            long userId,
            long revision,
            Map<String, AssetBalance> balances,
            Map<Long, OrderFundsReservation.Snapshot> reservations,
            Map<String, CorePositionState> positions,
            CorePositionMode positionMode) {
        CoreGuards.rejectIf(
                productLine == null
                        || userId <= 0
                        || revision < 0
                        || balances == null
                        || reservations == null
                        || positions == null
                        || positionMode == null,
                "invalid user state");
        validateEntries(balances, reservations, positions);
        validateLocks(balances, reservations, positions);
        this.productLine = productLine;
        this.userId = userId;
        this.revision = revision;
        this.balances = StateMapSupport.freezeSorted(balances);
        this.reservations = StateMapSupport.freezeSorted(reservations);
        this.positions = StateMapSupport.freezeSorted(positions);
        this.positionMode = positionMode;
    }

    private static void validateEntries(
            Map<String, AssetBalance> balances,
            Map<Long, OrderFundsReservation.Snapshot> reservations,
            Map<String, CorePositionState> positions) {
        balances.forEach((asset, balance) -> {
            CoreGuards.rejectIf(
                    balance != null && !asset.equals(balance.asset()),
                    "balance key does not match asset");
        });
        reservations.forEach((orderId, reservation) -> {
            CoreGuards.rejectIf(
                    reservation != null && orderId != reservation.orderId(),
                    "reservation key does not match orderId");
        });
        positions.forEach((key, position) -> {
            CoreGuards.rejectIf(
                    position != null && !key.equals(position.key()),
                    "position key does not match position identity");
        });
    }

    private static void validateLocks(
            Map<String, AssetBalance> balances,
            Map<Long, OrderFundsReservation.Snapshot> reservations,
            Map<String, CorePositionState> positions) {
        if (reservations.isEmpty() && positions.isEmpty()) return;
        Map<String, Long> locks = new HashMap<>();
        reservations
                .values()
                .forEach(reservation -> {
                    long units = reservation.remainingUnits();
                    if (units != 0) locks.merge(reservation.asset(), units, Math::addExact);
                });
        positions
                .values()
                .forEach(position -> {
                    long units = position.positionMarginUnits();
                    if (units != 0) locks.merge(position.marginAsset(), units, Math::addExact);
                });
        locks.forEach((asset, units) -> {
            AssetBalance balance = balances.get(asset);
            if (balance == null || units > balance.lockedUnits())
                throw new IllegalStateException("reservation locks exceed balance asset=" + asset);
        });
    }

    @Override
    public boolean equals(Object value) {
        if (this == value) return true;
        if (!(value instanceof UserAccountSnapshot other)) return false;
        return userId == other.userId
                && revision == other.revision
                && productLine == other.productLine
                && balances.equals(other.balances)
                && reservations.equals(other.reservations)
                && positions.equals(other.positions)
                && positionMode == other.positionMode;
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                productLine, userId, revision, balances, reservations, positions, positionMode);
    }

    @Override
    public String toString() {
        return "UserAccountSnapshot[productLine="
                + productLine
                + ", userId="
                + userId
                + ", revision="
                + revision
                + ", balances="
                + balances
                + ", reservations="
                + reservations
                + ", positions="
                + positions
                + ", positionMode="
                + positionMode
                + ']';
    }
}
