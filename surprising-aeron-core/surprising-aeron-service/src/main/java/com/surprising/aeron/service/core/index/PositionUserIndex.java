package com.surprising.aeron.service.core.index;

import com.surprising.aeron.config.*;
import com.surprising.aeron.model.CoreStateModels.CorePositionState;
import com.surprising.aeron.model.InstrumentId;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.UserAccountSnapshot;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.query.QueryTooLargeException;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import java.util.*;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;
import org.eclipse.collections.impl.map.mutable.primitive.LongIntHashMap;

/** 账本持有的合约持仓用户路由索引。 */
public final class PositionUserIndex {
    private Thread businessOwner;

    void bindBusinessOwner(Thread thread) {
        businessOwner = thread;
    }

    private void assertBusinessOwner() {
        CoreGuards.rejectStateIf(
                businessOwner != null && businessOwner != Thread.currentThread(),
                "position business index requires bound owner thread");
    }

    // 按 Lane 保持整数用户列表有序， 在线续扫用二分查后继，避免每次复制装箱 TreeSet 或线性遍历哈希集合。
    private final LaneTopology topology;
    private final Map<String, LongArrayList[]> usersBySymbol = new HashMap<>();
    private final Map<String, LongIntHashMap> positionCountsBySymbol = new HashMap<>();

    public PositionUserIndex(TradingCoreState state) {
        this(state, CoreConfiguration.standaloneLaneTopology());
    }

    public PositionUserIndex(TradingCoreState state, LaneTopology topology) {
        CoreGuards.rejectIf(topology == null, "lane topology is required");
        this.topology = topology;
        rebuild(state);
    }

    public long[] riskQueryUserIds(long userId, int maximumPositions) {
        assertBusinessOwner();
        CoreGuards.rejectIf(userId < 0 || maximumPositions < 1, "invalid risk query route");
        TreeSet<Long> users = new TreeSet<>();
        long total = 0;
        for (LongIntHashMap counts : positionCountsBySymbol.values()) {
            long count = userId == 0 ? counts.sum() : counts.get(userId);
            total = Math.addExact(total, count);
            if (total > maximumPositions) throw new QueryTooLargeException();
            if (count == 0) continue;
            if (userId == 0) counts.forEachKey(users::add);
        }
        if (userId != 0) users.add(userId);
        long[] selected = new long[users.size()];
        int index = 0;
        for (long user : users) selected[index++] = user;
        return selected;
    }

    public long higherUserId(String instrumentId, long cursorUserId) {
        assertBusinessOwner();
        LongArrayList[] lanes = usersBySymbol.get(InstrumentId.requireValid(instrumentId));
        if (lanes == null) return 0;
        long higher = 0;
        for (LongArrayList users : lanes) {
            long candidate = higherUserId(users, cursorUserId);
            if (candidate != 0 && (higher == 0 || candidate < higher)) higher = candidate;
        }
        return higher;
    }

    public long higherUserId(String instrumentId, int accountLaneId, long cursorUserId) {
        assertBusinessOwner();
        CoreGuards.rejectIf(
                accountLaneId < 0 || accountLaneId >= topology.accountLaneCount(),
                "invalid Account Lane id");
        LongArrayList[] lanes = usersBySymbol.get(InstrumentId.requireValid(instrumentId));
        return lanes == null ? 0 : higherUserId(lanes[accountLaneId], cursorUserId);
    }

    private static long higherUserId(LongArrayList users, long cursorUserId) {
        if (users.isEmpty()) return 0;
        int index = users.binarySearch(cursorUserId);
        index = index >= 0 ? index + 1 : -index - 1;
        return index == users.size() ? 0 : users.get(index);
    }

    void apply(Position.IndexValue previous, Position.IndexValue current) {
        applyRoutes(
                previous == null ? 0 : previous.userId(),
                previous == null ? null : previous.instrumentId(),
                current == null ? 0 : current.userId(),
                current == null ? null : current.instrumentId());
    }

    void applyRoutes(
            long previousUser, String previousSymbol, long currentUser, String currentSymbol) {
        assertBusinessOwner();
        if (previousUser == currentUser
                && (previousUser == 0 || previousSymbol.equals(currentSymbol))) return;
        if (previousUser != 0) removePosition(previousUser, previousSymbol);
        if (currentUser != 0) addPosition(currentUser, currentSymbol);
    }

    public Iterable<Long> usersAfter(String instrumentId, long afterUserId) {
        String normalized = InstrumentId.requireValid(instrumentId);
        return () ->
                new java.util.Iterator<>() {
                    private long next = higherUserId(normalized, afterUserId);

                    public boolean hasNext() {
                        return next != 0;
                    }

                    public Long next() {
                        if (next == 0) throw new java.util.NoSuchElementException();
                        long result = next;
                        next = higherUserId(normalized, result);
                        return result;
                    }
                };
    }

    public void rebuild(TradingCoreState state) {
        assertBusinessOwner();
        usersBySymbol.clear();
        positionCountsBySymbol.clear();
        for (UserAccountSnapshot user : state.users().values()) {
            long userId = user.userId();
            for (CorePositionState position : user.positions().values())
                addPosition(userId, position.instrumentId());
        }
    }

    private void addPosition(long userId, String instrumentId) {
        LongIntHashMap counts =
                positionCountsBySymbol.computeIfAbsent(
                        instrumentId, ignored -> new LongIntHashMap());
        int count = counts.addToValue(userId, 1);
        if (count == 1) add(instrumentId, userId);
    }

    private void removePosition(long userId, String instrumentId) {
        LongIntHashMap counts = positionCountsBySymbol.get(instrumentId);
        CoreGuards.rejectStateIf(counts == null, "position user count is missing");
        int count = counts.addToValue(userId, -1);
        if (count == 0) {
            counts.removeKey(userId);
            if (counts.isEmpty()) positionCountsBySymbol.remove(instrumentId);
            remove(instrumentId, userId);
        } else if (count < 0) throw new IllegalStateException("negative position user count");
    }

    private void add(String instrumentId, long userId) {
        LongArrayList[] lanes =
                usersBySymbol.computeIfAbsent(instrumentId, ignored -> newLaneLists());
        LongArrayList users = lanes[topology.accountLaneId(userId)];
        int index = users.binarySearch(userId);
        if (index >= 0) return;
        users.addAtIndex(-index - 1, userId);
    }

    private void remove(String instrumentId, long userId) {
        LongArrayList[] lanes = usersBySymbol.get(instrumentId);
        if (lanes == null) return;
        LongArrayList users = lanes[topology.accountLaneId(userId)];
        int index = users.binarySearch(userId);
        if (index >= 0) users.removeAtIndex(index);
        boolean empty = true;
        for (LongArrayList lane : lanes) empty &= lane.isEmpty();
        if (empty) usersBySymbol.remove(instrumentId);
    }

    private LongArrayList[] newLaneLists() {
        LongArrayList[] lanes = new LongArrayList[topology.accountLaneCount()];
        for (int laneId = 0; laneId < lanes.length; laneId++) lanes[laneId] = new LongArrayList();
        return lanes;
    }
}
