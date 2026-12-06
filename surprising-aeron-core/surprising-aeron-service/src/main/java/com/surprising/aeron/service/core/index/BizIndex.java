package com.surprising.aeron.service.core.index;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.change.StateChangeBuffer;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.settlement.TradeSettlementChanges;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 把账户已发布变化应用到现有派生索引的入口。Owner 维护订单及条件任务轻量路由，持仓用户、未平仓量及 ADL 业务索引可绑定给 System Ledger。 */
@Accessors(fluent = true, chain = false)
public final class BizIndex {
    @Getter private final PositionUserIndex positionUsers;
    @Getter private final OpenInterestIndex openInterest;
    @Getter private final TriggerOrderIndex triggers;
    @Getter private final AlgoOrderIndex algos;
    @Getter private final LiquidationIndex liquidations;
    @Getter private final CancelAllAfterIndex timers;
    @Getter private final ActiveOrderIndex activeOrders;
    @Getter private final AdlPositionIndex adlPositions;

    public BizIndex(
            PositionUserIndex positionUsers,
            OpenInterestIndex openInterest,
            TriggerOrderIndex triggers,
            AlgoOrderIndex algos,
            LiquidationIndex liquidations,
            CancelAllAfterIndex timers,
            ActiveOrderIndex activeOrders,
            AdlPositionIndex adlPositions) {
        this.positionUsers = require(positionUsers, "position-user");
        this.openInterest = require(openInterest, "open-interest");
        this.triggers = require(triggers, "trigger");
        this.algos = require(algos, "algo");
        this.liquidations = require(liquidations, "liquidation");
        this.timers = require(timers, "timer");
        this.activeOrders = require(activeOrders, "active-order");
        this.adlPositions = require(adlPositions, "ADL-position");
    }

    public void bindBusinessOwner(Thread thread) {
        positionUsers.bindBusinessOwner(thread);
        openInterest.bindBusinessOwner(thread);
        adlPositions.bindBusinessOwner(thread);
    }

    public void applySettlementPositions(
            TradeSettlementChanges changes, long laneMask, IdIndex identities) {
        while (laneMask != 0) {
            int laneId = Long.numberOfTrailingZeros(laneMask);
            laneMask &= laneMask - 1;
            applyPositions(changes.laneDelta(laneId).positions(), identities, null);
        }
    }

    public void applyPositions(
            StateChangeBuffer.Indexed<Position, Position.IndexValue> positions,
            IdIndex identities,
            PositionUndo undo) {
        for (int slot = 0; slot < positions.size(); slot++) {
            long key = positions.keyAt(slot);
            Position value = positions.valueAt(slot);
            Position.IndexValue prepared = positions.preparedAt(slot);
            boolean hasPrepared = positions.hasPreparedAt(slot);
            long userId =
                    hasPrepared
                            ? prepared == null ? 0 : prepared.userId()
                            : value == null ? 0 : value.userId();
            String symbol =
                    hasPrepared
                            ? prepared == null ? null : prepared.instrumentId()
                            : value == null ? null : identities.instrumentId(value.symbolId());
            String asset =
                    hasPrepared
                            ? prepared == null ? null : prepared.asset()
                            : value == null ? null : identities.asset(value.assetId());
            var side =
                    hasPrepared
                            ? prepared == null ? null : prepared.positionSide()
                            : value == null ? null : value.positionSide();
            long quantity =
                    hasPrepared
                            ? prepared == null ? 0 : prepared.signedQuantitySteps()
                            : value == null ? 0 : value.signedQuantitySteps();
            var previous = adlPositions.value(key);
            if (previous == null && userId == 0
                    || previous != null
                            && previous.userId() == userId
                            && previous.signedQuantitySteps() == quantity
                            && java.util.Objects.equals(previous.instrumentId(), symbol)
                            && java.util.Objects.equals(previous.asset(), asset)
                            && previous.positionSide() == side) continue;
            if (undo != null) undo.capture(key, previous);
            applyPosition(key, previous, userId, symbol, asset, side, quantity);
        }
    }

    public void applyControlPositions(
            StateChangeBuffer.OwnerIndexed<Position, Position.IndexValue> positions,
            IdIndex identities,
            PositionUndo undo) {
        applyPositions(positions.directBuffer(), identities, undo);
        long remaining = positions.retainedLaneMask();
        while (remaining != 0) {
            int lane = Long.numberOfTrailingZeros(remaining);
            remaining &= remaining - 1;
            applyPositions(positions.laneBuffer(lane), identities, undo);
        }
    }

    /** 尚未发布控制范围的持仓原值记录，平行数组只复制必要字段。 */
    public static final class PositionUndo {
        private int size;
        private long[] keys = new long[8], users = new long[8], quantities = new long[8];
        private String[] symbols = new String[8], assets = new String[8];
        private com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide[] sides =
                new com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide[8];

        void capture(long key, AdlPositionIndex.IndexedPosition previous) {
            if (size == keys.length) {
                int capacity = Math.multiplyExact(size, 2);
                keys = java.util.Arrays.copyOf(keys, capacity);
                users = java.util.Arrays.copyOf(users, capacity);
                quantities = java.util.Arrays.copyOf(quantities, capacity);
                symbols = java.util.Arrays.copyOf(symbols, capacity);
                assets = java.util.Arrays.copyOf(assets, capacity);
                sides = java.util.Arrays.copyOf(sides, capacity);
            }
            keys[size] = key;
            users[size] = previous == null ? 0 : previous.userId();
            quantities[size] = previous == null ? 0 : previous.signedQuantitySteps();
            symbols[size] = previous == null ? null : previous.instrumentId();
            assets[size] = previous == null ? null : previous.asset();
            sides[size] = previous == null ? null : previous.positionSide();
            size++;
        }

        public void rollback(BizIndex indexes) {
            for (int slot = size - 1; slot >= 0; slot--)
                indexes.applyPosition(
                        keys[slot],
                        users[slot],
                        symbols[slot],
                        assets[slot],
                        sides[slot],
                        quantities[slot]);
            clear();
        }

        public void clear() {
            java.util.Arrays.fill(symbols, 0, size, null);
            java.util.Arrays.fill(assets, 0, size, null);
            java.util.Arrays.fill(sides, 0, size, null);
            size = 0;
        }
    }

    private void applyPosition(
            long key,
            long userId,
            String symbol,
            String asset,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide side,
            long quantity) {
        applyPosition(key, adlPositions.value(key), userId, symbol, asset, side, quantity);
    }

    private void applyPosition(
            long key,
            AdlPositionIndex.IndexedPosition previous,
            long userId,
            String symbol,
            String asset,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide side,
            long quantity) {
        positionUsers.applyRoutes(
                previous == null ? 0 : previous.userId(),
                previous == null ? null : previous.instrumentId(),
                userId,
                symbol);
        openInterest.applyQuantities(
                previous == null ? null : previous.instrumentId(),
                previous == null ? 0 : previous.signedQuantitySteps(),
                symbol,
                quantity);
        adlPositions.apply(key, previous, userId, symbol, asset, side, quantity);
    }

    public void applyPosition(long positionKey, Position after, IdIndex identities) {
        applyPosition(
                positionKey,
                after == null ? 0 : after.userId(),
                after == null ? null : identities.instrumentId(after.symbolId()),
                after == null ? null : identities.asset(after.assetId()),
                after == null ? null : after.positionSide(),
                after == null ? 0 : after.signedQuantitySteps());
    }

    private static <T> T require(T index, String name) {
        CoreGuards.rejectIf(index == null, name + " index is required");
        return index;
    }
}
