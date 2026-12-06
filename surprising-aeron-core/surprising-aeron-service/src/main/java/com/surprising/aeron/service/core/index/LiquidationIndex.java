package com.surprising.aeron.service.core.index;

import com.surprising.aeron.model.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.risk.RiskScanner;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import java.util.*;
import org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap;

/** Owner 强平路由及未结束任务索引。 */
public final class LiquidationIndex {
    private final Map<LiquidationKey, NavigableSet<Long>> activeIds = new TreeMap<>();
    private final NavigableSet<Long> allActiveIds = new TreeSet<>();
    private final LongObjectHashMap<LiquidationRoute> keysById = new LongObjectHashMap<>();

    public LiquidationIndex(TradingCoreState state) {
        rebuild(state);
    }

    public NavigableSet<Long> activeIds() {
        return allActiveIds;
    }

    /** 强平路由的不可变用户、标的、方向及未结束/可执行标志，不保留资金和持仓正文。 */
    public record LiquidationRoute(
            long userId,
            String instrumentId,
            CorePositionSide positionSide,
            boolean unresolved,
            boolean executable) {
        LiquidationKey key() {
            return new LiquidationKey(userId, instrumentId, positionSide);
        }
    }

    public LiquidationRoute route(long id) {
        return keysById.get(id);
    }

    public boolean hasUnresolved(String instrumentId) {
        for (LiquidationRoute route : keysById.values())
            if (route.unresolved()
                    && (instrumentId == null || route.instrumentId().equals(instrumentId)))
                return true;
        return false;
    }

    public void apply(long liquidationId, RiskScanner.LiquidationOrder after, IdIndex identities) {
        LiquidationRoute previous = keysById.remove(liquidationId);
        if (previous != null && previous.unresolved()) remove(liquidationId, previous.key());
        if (after != null) {
            LiquidationRoute current =
                    new LiquidationRoute(
                            after.userId(),
                            identities.instrumentId(after.symbolId()),
                            after.positionSide(),
                            isActive(after),
                            after.status() == CoreLiquidationState.Status.PLANNED
                                    || after.status() == CoreLiquidationState.Status.ORDERED);
            keysById.put(liquidationId, current);
            if (current.unresolved()) add(liquidationId, current.key());
        }
    }

    public void rebuild(TradingCoreState state) {
        activeIds.clear();
        allActiveIds.clear();
        keysById.clear();
        state.riskState().liquidations().values().forEach(this::add);
    }

    private static boolean isActive(CoreLiquidationState value) {
        return value != null
                && value.status() != CoreLiquidationState.Status.COMPLETED
                && value.status() != CoreLiquidationState.Status.CANCELED;
    }

    private static boolean isActive(RiskScanner.LiquidationOrder value) {
        return value != null
                && value.status() != CoreLiquidationState.Status.COMPLETED
                && value.status() != CoreLiquidationState.Status.CANCELED;
    }

    private void add(CoreLiquidationState value) {
        LiquidationKey key =
                new LiquidationKey(value.userId(), value.instrumentId(), value.positionSide());
        keysById.put(
                value.liquidationId(),
                new LiquidationRoute(
                        value.userId(),
                        value.instrumentId(),
                        value.positionSide(),
                        isActive(value),
                        value.status() == CoreLiquidationState.Status.PLANNED
                                || value.status() == CoreLiquidationState.Status.ORDERED));
        if (isActive(value)) add(value.liquidationId(), key);
    }

    private void add(long liquidationId, LiquidationKey key) {
        allActiveIds.add(liquidationId);
        activeIds.computeIfAbsent(key, ignored -> new TreeSet<>()).add(liquidationId);
    }

    private void remove(long liquidationId, LiquidationKey key) {
        allActiveIds.remove(liquidationId);
        NavigableSet<Long> ids = activeIds.get(key);
        if (ids == null) return;
        ids.remove(liquidationId);
        if (ids.isEmpty()) activeIds.remove(key);
    }

    /** 未结束强平的用户、标的和持仓方向分组键。 */
    private record LiquidationKey(long userId, String instrumentId, CorePositionSide positionSide)
            implements Comparable<LiquidationKey> {
        private LiquidationKey {
            instrumentId = InstrumentId.requireValid(instrumentId);
        }

        @Override
        public int compareTo(LiquidationKey other) {
            int user = Long.compare(userId, other.userId);
            if (user != 0) return user;
            int symbolCompare = instrumentId.compareTo(other.instrumentId);
            return symbolCompare != 0
                    ? symbolCompare
                    : Integer.compare(positionSide.ordinal(), other.positionSide.ordinal());
        }
    }
}
