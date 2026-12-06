package com.surprising.aeron.service.core.index;

import com.surprising.aeron.model.CoreStateModels.CorePositionState;
import com.surprising.aeron.model.InstrumentId;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import java.util.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;

/** 账本维护的每合约多空持仓总量索引，持仓发布时按旧值减、新值加的差额更新。 */
public final class OpenInterestIndex {
    private Thread businessOwner;

    void bindBusinessOwner(Thread thread) {
        businessOwner = thread;
    }

    private void assertBusinessOwner() {
        CoreGuards.rejectStateIf(
                businessOwner != null && businessOwner != Thread.currentThread(),
                "position business index requires bound owner thread");
    }

    private final Map<String, MutableTotals> totals = new HashMap<>();

    public OpenInterestIndex(TradingCoreState state) {
        rebuild(state);
    }

    public NavigableMap<String, Totals> totals() {
        assertBusinessOwner();
        TreeMap<String, Totals> snapshot = new TreeMap<>();
        totals.forEach((instrumentId, value) -> {
            if (value.longQuantity != 0 || value.shortQuantity != 0)
                snapshot.put(instrumentId, new Totals(value.longQuantity, value.shortQuantity));
        });
        return Collections.unmodifiableNavigableMap(snapshot);
    }

    public long openInterestSteps(String instrumentId) {
        assertBusinessOwner();
        MutableTotals value = totals.get(InstrumentId.requireValid(instrumentId));
        return value == null ? 0 : Math.max(value.longQuantity, value.shortQuantity);
    }

    void apply(Position.IndexValue previous, Position.IndexValue current) {
        applyQuantities(
                previous == null ? null : previous.instrumentId(),
                previous == null ? 0 : previous.signedQuantitySteps(),
                current == null ? null : current.instrumentId(),
                current == null ? 0 : current.signedQuantitySteps());
    }

    void applyQuantities(
            String previousSymbol,
            long previousQuantity,
            String currentSymbol,
            long currentQuantity) {
        assertBusinessOwner();
        if (previousSymbol != null && previousSymbol.equals(currentSymbol)) {
            adjust(
                    currentSymbol,
                    longQuantity(currentQuantity) - longQuantity(previousQuantity),
                    shortQuantity(currentQuantity) - shortQuantity(previousQuantity));
            return;
        }
        if (previousSymbol != null)
            adjust(
                    previousSymbol,
                    -longQuantity(previousQuantity),
                    -shortQuantity(previousQuantity));
        if (currentSymbol != null)
            adjust(currentSymbol, longQuantity(currentQuantity), shortQuantity(currentQuantity));
    }

    public void rebuild(TradingCoreState state) {
        assertBusinessOwner();
        totals.clear();
        state.users().values().forEach(user -> user.positions().values().forEach(this::add));
    }

    private void add(CorePositionState position) {
        long quantity = position.signedQuantitySteps();
        if (quantity == 0) return;
        adjust(position.instrumentId(), longQuantity(quantity), shortQuantity(quantity));
    }

    private void adjust(String instrumentId, long longDelta, long shortDelta) {
        if (longDelta == 0 && shortDelta == 0) return;
        MutableTotals current = totals.get(instrumentId);
        if (current == null) {
            if (longDelta < 0 || shortDelta < 0)
                throw new IllegalStateException(
                        "open interest index is missing instrumentId=" + instrumentId);
            totals.put(instrumentId, new MutableTotals(longDelta, shortDelta));
            return;
        }
        long longs = Math.addExact(current.longQuantity, longDelta);
        long shorts = Math.addExact(current.shortQuantity, shortDelta);
        if (longs < 0 || shorts < 0)
            throw new IllegalStateException(
                    "open interest index is negative for instrumentId=" + instrumentId);
        current.longQuantity = longs;
        current.shortQuantity = shorts;
    }

    private static long longQuantity(long signedQuantity) {
        return signedQuantity > 0 ? signedQuantity : 0;
    }

    private static long shortQuantity(long signedQuantity) {
        return signedQuantity < 0 ? Math.negateExact(signedQuantity) : 0;
    }

    /** 查询复制出的单合约只读多空总量，两个方向都保存非负绝对步数，不把空头写成负数。 */
    public record Totals(long longQuantity, long shortQuantity) {}

    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class MutableTotals {
        private long longQuantity;
        private long shortQuantity;
    }
}
