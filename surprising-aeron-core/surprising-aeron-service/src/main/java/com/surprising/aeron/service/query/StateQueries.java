package com.surprising.aeron.service.query;

import com.surprising.aeron.model.CoreStateModels.CoreLeverageKey;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.snapshot.state.CoreStateHash;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 账户 Lane 内的用户及订单只读查询。先按用户范围检查物化规模，再把整数身份转换成协议视图，并按固定字段顺序计算状态比较哈希。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class StateQueries {
    public static final int MAX_USER_QUERY_ENTITIES = 4_096;

    public static UserQueryResult userState(
            AccountBook accountBook,
            AccountPartition lane,
            IdIndex identities,
            long userId,
            boolean hashOnly) {
        UserAccount user = accountBook.user(lane, userId);
        if (user == null) return UserQueryResult.notFound();
        var balancesByAsset = accountBook.balancesForUser(lane, userId);
        int balanceCount = balancesByAsset == null ? 0 : balancesByAsset.size();
        int reservationCount = accountBook.reservationCountForUser(lane, userId);
        int positionCount = accountBook.positionCountForUser(lane, userId);
        var leverageKeys = accountBook.leverageKeysForUser(lane, userId);
        int entityCount =
                Math.addExact(
                        balanceCount,
                        Math.addExact(
                                reservationCount,
                                Math.addExact(positionCount, leverageKeys.size())));
        if (entityCount > MAX_USER_QUERY_ENTITIES) return UserQueryResult.oversized();
        long[] reservationIds = accountBook.reservationIdsForUser(lane, userId);
        long[] positionKeys = accountBook.positionKeysForUser(lane, userId);
        ArrayList<CoreBalanceView> balances = new ArrayList<>(balanceCount);
        if (balancesByAsset != null) {
            balancesByAsset.forEachValue(balance ->
                    balances.add(
                            new CoreBalanceView(
                                    identities.asset(balance.assetId()),
                                    balance.availableUnits(),
                                    balance.lockedUnits())));
            balances.sort(Comparator.comparing(CoreBalanceView::asset));
        }
        Arrays.sort(reservationIds);
        ArrayList<CoreReservationView> reservations = new ArrayList<>(reservationIds.length);
        for (long orderId : reservationIds) {
            OrderFundsReservation reservation = accountBook.reservation(lane, orderId);
            if (reservation == null) continue;
            reservations.add(
                    new CoreReservationView(
                            reservation.orderId(),
                            identities.instrumentId(reservation.symbolId()),
                            reservation.kind(),
                            identities.asset(reservation.assetId()),
                            reservation.totalReservedUnits(),
                            reservation.releasedUnits(),
                            reservation.consumedUnits(),
                            reservation.orderQuantitySteps()));
        }
        ArrayList<PositionEntry> positionEntries = new ArrayList<>(positionKeys.length);
        for (long positionKey : positionKeys) {
            Position position = accountBook.position(lane, positionKey);
            if (position == null) continue;
            String instrumentId = identities.instrumentId(position.symbolId());
            CorePositionView view =
                    new CorePositionView(
                            instrumentId,
                            identities.asset(position.assetId()),
                            position.marginMode(),
                            position.positionSide(),
                            position.signedQuantitySteps(),
                            position.entryPriceTicks(),
                            position.entryValueTicks(),
                            position.realizedPnlUnits(),
                            position.positionMarginUnits());
            String key =
                    position.positionSide()
                                    == com.surprising.aeron.protocol.CoreProtocolModels
                                            .CorePositionSide.NET
                            ? instrumentId
                            : instrumentId + ':' + position.positionSide().name();
            positionEntries.add(new PositionEntry(key, view));
        }
        positionEntries.sort(Comparator.comparing(PositionEntry::key));
        List<CorePositionView> positions =
                positionEntries.stream().map(PositionEntry::view).toList();
        ArrayList<CoreLeverageView> leverages = new ArrayList<>(leverageKeys.size());
        for (CoreLeverageKey key : leverageKeys) {
            leverages.add(
                    new CoreLeverageView(
                            key.instrumentId(), key.marginMode(), accountBook.leverage(lane, key)));
        }
        if (hashOnly)
            return UserQueryResult.found(
                    null, userStateHash(user, balances, reservations, positions, leverages));
        CoreUserStateView view =
                new CoreUserStateView(
                        user.productLine(),
                        user.userId(),
                        user.revision(),
                        user.positionMode(),
                        balances,
                        reservations,
                        positions,
                        leverages);
        return UserQueryResult.found(view, 0);
    }

    public static OrderQueryResult orderState(
            AccountBook accountBook,
            AccountPartition lane,
            IdIndex identities,
            long orderId,
            boolean hashOnly) {
        Order order = accountBook.order(lane, orderId);
        if (order == null) return OrderQueryResult.notFound();
        if (hashOnly)
            return OrderQueryResult.found(
                    null, orderStateHash(order, identities.instrumentId(order.symbolId())));
        CoreOrderStateView view =
                new CoreOrderStateView(
                        order.orderId(),
                        order.productLine(),
                        order.userId(),
                        identities.instrumentId(order.symbolId()),
                        order.side(),
                        order.priceTicks(),
                        order.quantitySteps(),
                        order.executedQuantitySteps(),
                        order.remainingQuantitySteps(),
                        order.reduceOnly(),
                        order.marginMode(),
                        order.positionSide(),
                        order.orderType(),
                        order.timeInForce(),
                        order.postOnly(),
                        order.clientOrderId(),
                        order.commandId(),
                        order.makerFeeRatePpm(),
                        order.takerFeeRatePpm(),
                        order.cumulativeFeeUnits(),
                        order.executedValueHigh(),
                        order.executedValueLow(),
                        order.createdAtEpochMillis(),
                        order.updatedAtEpochMillis(),
                        order.clusterPosition(),
                        order.status().name(),
                        order.revision());
        return OrderQueryResult.found(view, 0);
    }

    public static OrderQueryResult clientOrderState(
            AccountBook accountBook,
            AccountPartition lane,
            IdIndex identities,
            long userId,
            String clientOrderId) {
        long clientKey = identities.findClientKeyValueInLane(lane, userId, clientOrderId);
        if (clientKey == 0) return OrderQueryResult.notFound();
        long orderId = accountBook.orderIdByClientValue(lane, userId, clientKey);
        return orderId == 0
                ? OrderQueryResult.notFound()
                : orderState(accountBook, lane, identities, orderId, false);
    }

    private static long userStateHash(
            UserAccount user,
            List<CoreBalanceView> balances,
            List<CoreReservationView> reservations,
            List<CorePositionView> positions,
            List<CoreLeverageView> leverages) {
        long hash =
                CoreStateHash.mixAll(
                        CoreStateHash.start(),
                        com.surprising.aeron.service.snapshot.state.SnapshotEnumCodes.encode(
                                user.productLine()),
                        user.userId(),
                        user.revision(),
                        user.positionMode().wireCode());
        for (CoreBalanceView b : balances) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, b.asset()),
                            b.availableUnits(),
                            b.lockedUnits());
        }
        for (CoreReservationView r : reservations) {
            if (r.reservedUnits() - r.releasedUnits() - r.consumedUnits() == 0) continue;
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(
                                            CoreStateHash.mix(
                                                    CoreStateHash.mix(hash, r.orderId()),
                                                    r.instrumentId()),
                                            r.kind().wireCode()),
                                    r.asset()),
                            r.reservedUnits(),
                            r.releasedUnits(),
                            r.consumedUnits(),
                            r.orderQuantitySteps());
        }
        for (CorePositionView p : positions) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(hash, p.instrumentId()), p.marginAsset()),
                            p.marginMode().wireCode(),
                            p.positionSide().wireCode(),
                            p.signedQuantitySteps(),
                            p.entryPriceTicks(),
                            p.entryValueTicks(),
                            p.realizedPnlUnits(),
                            p.positionMarginUnits());
        }
        for (CoreLeverageView l : leverages) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, l.instrumentId()),
                            l.marginMode().wireCode(),
                            l.leveragePpm());
        }
        return hash;
    }

    private static long orderStateHash(Order o, String instrumentId) {
        long h =
                CoreStateHash.mixAll(
                        CoreStateHash.mix(
                                CoreStateHash.mixAll(
                                        CoreStateHash.start(),
                                        o.orderId(),
                                        com.surprising.aeron.service.snapshot.state
                                                .SnapshotEnumCodes.encode(o.productLine()),
                                        o.userId()),
                                instrumentId),
                        o.side().wireCode(),
                        o.priceTicks(),
                        o.matchingPriceTicks(),
                        o.quantitySteps(),
                        o.executedQuantitySteps(),
                        o.remainingQuantitySteps(),
                        o.reduceOnly() ? 1 : 0,
                        o.marginMode().wireCode(),
                        o.positionSide().wireCode(),
                        o.orderType().wireCode(),
                        o.timeInForce().wireCode(),
                        o.postOnly() ? 1 : 0);
        return CoreStateHash.mixAll(
                CoreStateHash.mix(h, o.clientOrderId()),
                o.commandId().getMostSignificantBits(),
                o.commandId().getLeastSignificantBits(),
                o.makerFeeRatePpm(),
                o.takerFeeRatePpm(),
                o.cumulativeFeeUnits(),
                o.executedValueHigh(),
                o.executedValueLow(),
                o.createdAtEpochMillis(),
                o.updatedAtEpochMillis(),
                o.clusterPosition(),
                com.surprising.aeron.service.snapshot.state.SnapshotEnumCodes.encode(o.status()),
                o.revision());
    }

    private record PositionEntry(String key, CorePositionView view) {}

    public record UserQueryResult(
            boolean found, boolean tooLarge, CoreUserStateView view, long stateHash) {
        static UserQueryResult found(CoreUserStateView view, long stateHash) {
            return new UserQueryResult(true, false, view, stateHash);
        }

        static UserQueryResult notFound() {
            return new UserQueryResult(false, false, null, 0);
        }

        static UserQueryResult oversized() {
            return new UserQueryResult(false, true, null, 0);
        }
    }

    public record OrderQueryResult(boolean found, CoreOrderStateView view, long stateHash) {
        static OrderQueryResult found(CoreOrderStateView view, long stateHash) {
            return new OrderQueryResult(true, view, stateHash);
        }

        static OrderQueryResult notFound() {
            return new OrderQueryResult(false, null, 0);
        }
    }
}
