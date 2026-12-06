package com.surprising.aeron.service.core.index;

import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.query.QueryTooLargeException;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import java.util.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** 账本持有的 ADL 持仓业务索引。按结算资产维护非空仓候选成员，并保存独立可复用索引值，避免保留账户变更槽的借用对象。绑定业务线程后，索引遍历和更新都在该线程执行。 */
public final class AdlPositionIndex {
    private Thread businessOwner;

    void bindBusinessOwner(Thread thread) {
        businessOwner = thread;
    }

    private void assertBusinessOwner() {
        CoreGuards.rejectStateIf(
                businessOwner != null && businessOwner != Thread.currentThread(),
                "position business index requires bound owner thread");
    }

    private final Map<String, LongHashSet> keysByAsset = new HashMap<>();
    private final LongObjectHashMap<IndexedPosition> positions = new LongObjectHashMap<>();

    public AdlPositionIndex(TradingCoreState state, IdIndex identities) {
        state.users()
                .values()
                .forEach(user ->
                        user.positions()
                                .forEach((key, position) -> {
                                    long positionKey = identities.positionKey(user.userId(), key);
                                    apply(
                                            positionKey,
                                            null,
                                            user.userId(),
                                            position.instrumentId(),
                                            position.marginAsset(),
                                            position.positionSide(),
                                            position.signedQuantitySteps());
                                }));
    }

    public Set<PositionKey> positions(String asset, int maximumPositions) {
        assertBusinessOwner();
        LongHashSet values = keysByAsset.get(AssetBalance.normalizeAsset(asset));
        if (values == null || values.isEmpty()) return Set.of();
        if (values.size() > maximumPositions) throw new QueryTooLargeException();
        PositionKey[] captured = new PositionKey[values.size()];
        int[] cursor = {0};
        values.forEach(positionKey -> {
            IndexedPosition value = positions.get(positionKey);
            if (value != null)
                captured[cursor[0]++] =
                        new PositionKey(value.userId(), value.instrumentId(), value.positionSide());
        });
        PositionKey[] ordered =
                cursor[0] == captured.length
                        ? captured
                        : java.util.Arrays.copyOf(captured, cursor[0]);
        java.util.Arrays.sort(ordered);
        LinkedHashSet<PositionKey> result = new LinkedHashSet<>(ordered.length);
        Collections.addAll(result, ordered);
        return Collections.unmodifiableSet(result);
    }

    public IndexedPosition value(long positionKey) {
        assertBusinessOwner();
        return positions.get(positionKey);
    }

    void apply(long positionKey, IndexedPosition previous, Position.IndexValue current) {
        apply(
                positionKey,
                previous,
                current == null ? 0 : current.userId(),
                current == null ? null : current.instrumentId(),
                current == null ? null : current.asset(),
                current == null ? null : current.positionSide(),
                current == null ? 0 : current.signedQuantitySteps());
    }

    void apply(
            long positionKey,
            IndexedPosition previous,
            long userId,
            String instrumentId,
            String asset,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide side,
            long quantity) {
        assertBusinessOwner();
        CoreGuards.rejectStateIf(
                positions.get(positionKey) != previous,
                "ADL position index differs from shared position index");
        boolean previousActive = previous != null && previous.signedQuantitySteps() != 0;
        boolean currentActive = userId != 0 && quantity != 0;
        boolean membershipChanged =
                previousActive != currentActive
                        || (previousActive && !previous.asset().equals(asset));
        if (membershipChanged && previousActive) remove(previous, positionKey);
        if (membershipChanged && currentActive)
            keysByAsset.computeIfAbsent(asset, ignored -> new LongHashSet()).add(positionKey);
        if (userId == 0) {
            positions.remove(positionKey);
        } else {
            IndexedPosition entry = previous;
            if (entry == null) {
                entry = new IndexedPosition();
                positions.put(positionKey, entry);
            }
            entry.userId = userId;
            entry.instrumentId = instrumentId;
            entry.asset = asset;
            entry.positionSide = side;
            entry.signedQuantitySteps = quantity;
        }
    }

    /** 索引自身持有的可变条目，只复制用户、合约、资产、持仓腿和带方向数量。写线程可原位更新，不能把此条目直接交账户 Lane 当持仓权威状态。 */
    static final class IndexedPosition {
        private long userId, signedQuantitySteps;
        private String instrumentId, asset;

        @Accessors(fluent = true, chain = false)
        @Getter(value = AccessLevel.PACKAGE)
        private com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide positionSide;

        long userId() {
            return userId;
        }

        long signedQuantitySteps() {
            return signedQuantitySteps;
        }

        String instrumentId() {
            return instrumentId;
        }

        String asset() {
            return asset;
        }
    }

    private void remove(IndexedPosition position, long positionKey) {
        if (position.signedQuantitySteps() == 0) return;
        LongHashSet values = keysByAsset.get(position.asset());
        if (values == null) return;
        values.remove(positionKey);
    }

    /** 查询阶段复制出的只读 ADL 持仓路由，只包含用户、外部合约编号和持仓腿，后续账户 Lane 仍需读取并校验实际持仓。 */
    public record PositionKey(
            long userId,
            String instrumentId,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide positionSide)
            implements Comparable<PositionKey> {
        @Override
        public int compareTo(PositionKey other) {
            int user = Long.compare(userId, other.userId);
            if (user != 0) return user;
            int symbolCompare = instrumentId.compareTo(other.instrumentId);
            return symbolCompare != 0
                    ? symbolCompare
                    : Integer.compare(positionSide.ordinal(), other.positionSide.ordinal());
        }
    }
}
