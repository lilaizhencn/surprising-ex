package com.surprising.aeron.service.core.identity;

import com.surprising.aeron.config.*;
import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap;

/** 运行期身份表：把资产和永久数字标的映射成内部稠密编号，并保存用户范围的客户端单号、持仓名与确定性长整数键。资产、标的和分配记录由 Owner 写。 */
public final class IdIndex {
    private final LookupScratch ownerLookupScratch = new LookupScratch();

    private LookupScratch lookupScratch() {
        if (Thread.currentThread() == owner) return ownerLookupScratch;
        AccountPartition lane =
                clientRuntime == null ? null : clientRuntime.currentLaneCommandScope();
        return lane == null ? new LookupScratch() : lane.identityLookupScratch();
    }

    /** 单个 Owner 或账户 Lane 独占的查找暂存：复用正向、反向探针和已登记持仓项缓存。 */
    public static final class LookupScratch {
        private final PositionLookup position = new PositionLookup();
        private final PositionMapLookup positionMap = new PositionMapLookup();
        private final org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap<
                        PositionEntry>
                positionEntries =
                        new org.eclipse.collections.impl.map.mutable.primitive
                                .LongObjectHashMap<>();
    }

    private Long findPositionIdentity(long userId, String key) {
        PositionLookup lookup = lookupScratch().position;
        lookup.userId = userId;
        lookup.key = key;
        try {
            return positionKeys.get(lookup);
        } finally {
            lookup.key = null;
        }
    }

    /** 只在一次查询中填入用户、持仓名的可变探针，不作为长期字典键。 */
    private static final class PositionLookup {
        long userId;
        String key;

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(userId) + key.hashCode();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PositionIdentity identity
                    && userId == identity.userId()
                    && key.equals(identity.positionKey());
        }
    }

    // 资产、标的正向字典及分配记录只由 Owner 修改。
    // 只增身份的反向数组通过 volatile 发布。
    // 可释放的身份另按账户所有权及并发表规则处理，供异步事实发布读取。
    private final Map<String, Integer> assetIds = new HashMap<>();
    private volatile String[] assets = new String[16];
    private final org.eclipse.collections.impl.map.mutable.primitive.IntIntHashMap symbolIds =
            new org.eclipse.collections.impl.map.mutable.primitive.IntIntHashMap();
    private volatile String[] symbols = new String[16];
    private LaneTopology clientTopology;

    public IdIndex() {
        this(CoreConfiguration.standaloneLaneTopology());
    }

    public IdIndex(LaneTopology topology) {
        clientTopology = java.util.Objects.requireNonNull(topology, "topology");
    }

    private AccountBook clientRuntime;

    public void bindClientLanes(AccountBook accountBook) {
        assertOwner();
        java.util.Objects.requireNonNull(accountBook, "runtime");
        CoreGuards.rejectStateIf(
                clientRuntime != null, "client identities require one passive runtime binding");
        clientTopology = accountBook.topology();
        clientRuntime = accountBook;
    }

    private AccountPartition clientLane(long userId) {
        CoreGuards.rejectStateIf(clientRuntime == null, "client identity requires a runtime");
        return clientRuntime.accountLaneForUserReadOnly(userId);
    }

    private ClientOrderIdRegistry clientTable(long userId) {
        return clientLane(userId).clientIdentities();
    }

    private ClientOrderIdRegistry clientTable(AccountPartition lane, long userId) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane.laneId() != clientTopology.accountLaneId(userId)
                        || clientRuntime == null
                        || clientRuntime.accountLane(lane.laneId()) != lane,
                "client identity crossed account Lane");
        return lane.clientIdentities();
    }

    public long prepareClientKeyInCurrentLane(long userId, String name) {
        return prepareClientKeyInLane(clientLane(userId), userId, name);
    }

    public void rollbackClientKeyInCurrentLane(long userId, String name, long key) {
        rollbackClientKeyInLane(clientLane(userId), userId, name, key);
    }

    // 账户 Lane 读取已准备持仓键时，Owner 仍可准备后续命令的身份。
    private final Map<PositionIdentity, Long> positionKeys = new ConcurrentHashMap<>();
    private final Map<PositionMapKey, PositionEntry> positions = new ConcurrentHashMap<>();

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class PositionMapKey {
        final long value;

        @Override
        public int hashCode() {
            return Long.hashCode(value);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PositionMapKey key && value == key.value
                    || other instanceof PositionMapLookup lookup && value == lookup.value;
        }
    }

    /** 单个查找暂存复用的长整数探针，查询时避免新建存储键对象。 */
    private static final class PositionMapLookup {
        long value;

        @Override
        public int hashCode() {
            return Long.hashCode(value);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PositionMapKey key && value == key.value;
        }
    }

    private PositionEntry positionEntry(long key) {
        return positionEntry(lookupScratch(), key);
    }

    private PositionEntry positionEntry(AccountPartition lane, long key) {
        return positionEntry(lane.identityLookupScratch(), key);
    }

    private PositionEntry positionEntry(LookupScratch scratch, long key) {
        PositionEntry cached = scratch.positionEntries.get(key);
        if (cached != null && cached.get() >= 0 && cached.identityRegistered) return cached;
        PositionMapLookup lookup = scratch.positionMap;
        lookup.value = key;
        PositionEntry entry = positions.get(lookup);
        if (entry != null && entry.get() >= 0 && entry.identityRegistered) {
            scratch.positionEntries.put(key, entry);
        } else if (cached != null) {
            scratch.positionEntries.remove(key);
        }
        return entry;
    }

    /** 持仓身份及其发布保留计数。Owner 分配记录与正向登记是两个独立状态。 */
    private static final class PositionEntry extends java.util.concurrent.atomic.AtomicInteger {
        final PositionIdentity identity;
        String verifiedInstrumentId;
        CorePositionSide verifiedSide;
        boolean allocationRecorded;
        volatile boolean identityRegistered;

        PositionEntry(PositionIdentity identity, boolean recorded) {
            this.identity = identity;
            this.allocationRecorded = recorded;
            this.identityRegistered = recorded;
        }

        PositionEntry(
                PositionIdentity identity,
                String instrumentId,
                CorePositionSide side,
                boolean recorded) {
            this.identity = identity;
            this.verifiedInstrumentId = instrumentId;
            this.verifiedSide = side;
            this.allocationRecorded = recorded;
            this.identityRegistered = recorded;
        }

        boolean matches(long userId, String instrumentId, CorePositionSide side) {
            if (identity.userId() != userId) return false;
            if (verifiedSide == side
                    && verifiedInstrumentId != null
                    && verifiedInstrumentId.equals(instrumentId)) {
                return true;
            }
            if (!positionNameEquals(identity.positionKey(), instrumentId, side)) return false;
            verifiedInstrumentId = instrumentId;
            verifiedSide = side;
            return true;
        }
    }

    private final LongLongHashMap positionAllocationKeys = new LongLongHashMap();
    private final LongLongHashMap positionKeyAllocations = new LongLongHashMap();
    private int nextAssetId;
    private int nextSymbolId;
    private long nextPositionKey = 1;
    private Thread owner;

    public void assertOwner() {
        Thread current = Thread.currentThread();
        if (owner == null) owner = current;
        else if (owner != current)
            throw new IllegalStateException("runtime identities are bound to another thread");
    }

    public void releaseOwnerForHandoff() {
        owner = null;
    }

    public int assetId(String asset) {
        assertOwner();
        Integer known = assetIds.get(asset);
        if (known != null) return known;
        String normalized = AssetBalance.normalizeAsset(asset);
        Integer existing = assetIds.get(normalized);
        if (existing != null) return existing;
        int id = nextAssetId++;
        assetIds.put(normalized, id);
        assets = storeIdentity(assets, id, normalized);
        return id;
    }

    public Integer findAssetId(String asset) {
        assertOwner();
        Integer known = assetIds.get(asset);
        if (known != null) return known;
        return assetIds.get(AssetBalance.normalizeAsset(asset));
    }

    public String asset(int assetId) {
        String[] current = assets;
        String asset = assetId < 0 || assetId >= current.length ? null : current[assetId];
        if (asset == null)
            throw new IllegalArgumentException("unknown runtime asset id: " + assetId);
        return asset;
    }

    public int symbolId(String instrumentId) {
        return symbolId(com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
    }

    public int symbolId(int instrumentId) {
        assertOwner();
        CoreGuards.rejectIf(instrumentId <= 0, "positive instrumentId is required");
        int existing = symbolIds.getIfAbsent(instrumentId, -1);
        if (existing >= 0) return existing;
        int id = nextSymbolId++;
        symbolIds.put(instrumentId, id);
        symbols = storeIdentity(symbols, id, Integer.toString(instrumentId));
        return id;
    }

    public Integer findSymbolId(String instrumentId) {
        int id =
                findSymbolIdValue(
                        com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
        return id < 0 ? null : id;
    }

    public int findSymbolIdValue(int instrumentId) {
        assertOwner();
        return symbolIds.getIfAbsent(instrumentId, -1);
    }

    public String instrumentId(int symbolId) {
        String[] current = symbols;
        String instrumentId = symbolId < 0 || symbolId >= current.length ? null : current[symbolId];
        if (instrumentId == null)
            throw new IllegalArgumentException("unknown runtime instrumentId id: " + symbolId);
        return instrumentId;
    }

    public long clientKey(long userId, String clientOrderId) {
        assertOwner();
        long key = clientKeyOrZero(userId, clientOrderId);
        if (key == 0) return 0;
        clientTable(userId).prepare(key, userId, clientOrderId, false);
        return key;
    }

    public long prepareClientKeyInLane(AccountPartition lane, long userId, String clientOrderId) {
        ClientOrderIdRegistry table = clientTable(lane, userId);
        long key = clientKeyOrZero(userId, clientOrderId);
        if (key == 0) return 0;
        long prepared = table.prepare(key, userId, clientOrderId, true);
        return prepared;
    }

    private static long clientKeyOrZero(long userId, String name) {
        CoreGuards.rejectIf(userId <= 0, "userId must be positive");
        return CoreGuards.isBlank(name) ? 0 : deterministicKey(userId, name);
    }

    public void rollbackClientKeyInLane(
            AccountPartition lane, long userId, String clientOrderId, long preparedKey) {
        ClientOrderIdRegistry table = clientTable(lane, userId);
        if (preparedKey != 0) table.rollback(clientKeyValue(preparedKey), userId, clientOrderId);
    }

    public static long clientKeyValue(long preparedKey) {
        return preparedKey < 0 ? Math.negateExact(preparedKey) : preparedKey;
    }

    public long findPositionKeyValueInLane(
            AccountPartition lane, long userId, CoreInstrument instrument, CorePositionSide side) {
        lane.assertOwner();
        CoreGuards.rejectStateIf(
                lane.laneId() != clientTopology.accountLaneId(userId)
                        || instrument == null
                        || side == null,
                "position identity crossed account Lane");
        long key = positionIdentityKey(userId, instrument.instrumentId(), side);
        PositionEntry entry = positionEntry(lane, key);
        return entry != null && entry.matches(userId, instrument.instrumentId(), side) ? key : 0;
    }

    public long findClientKeyValue(long userId, String clientOrderId) {
        long key = clientKeyOrZero(userId, clientOrderId);
        if (key == 0) return 0;
        ClientOrderIdRegistry table = clientTable(userId);
        return table.find(key, userId, clientOrderId);
    }

    public long findClientKeyValueInLane(AccountPartition lane, long userId, String clientOrderId) {
        ClientOrderIdRegistry table = clientTable(lane, userId);
        long key = clientKeyOrZero(userId, clientOrderId);
        return key == 0 ? 0 : table.find(key, userId, clientOrderId);
    }

    public String clientOrderId(long userId, long clientKey) {
        if (clientKey == 0) return "";
        ClientOrderIdRegistry table = clientTable(userId);
        return table.name(clientKey, userId);
    }

    public void releaseClientKeyInLane(AccountPartition lane, long userId, long clientKey) {
        clientTable(lane, userId).release(clientKey, userId);
    }

    public long positionKey(long userId, String positionKey) {
        assertOwner();
        CoreGuards.rejectIf(
                userId <= 0 || CoreGuards.isBlank(positionKey), "invalid position identity");
        Long existing = findPositionIdentity(userId, positionKey);
        if (existing != null) return existing;
        PositionIdentity identity = new PositionIdentity(userId, positionKey);
        long key = deterministicPositionKey(identity);
        PositionEntry entry = new PositionEntry(identity, false);
        PositionEntry collision = positions.putIfAbsent(new PositionMapKey(key), entry);
        CoreGuards.rejectStateIf(
                collision != null && !collision.identity.equals(identity),
                "deterministic position identity collision");
        PositionEntry retained = collision == null ? entry : collision;
        ensurePositionIdentityRegistered(retained, key);
        recordPositionAllocation(key, retained);
        ownerLookupScratch.positionEntries.put(key, retained);
        return key;
    }

    public long positionKey(long userId, CoreInstrument instrument, CorePositionSide side) {
        CoreGuards.rejectIf(instrument == null, "invalid position identity");
        return positionKey(userId, instrument.instrumentId(), side);
    }

    public long positionKey(long userId, String instrumentId, CorePositionSide side) {
        assertOwner();
        CoreGuards.rejectIf(
                userId <= 0 || CoreGuards.isBlank(instrumentId) || side == null,
                "invalid position identity");
        long key = positionIdentityKey(userId, instrumentId, side);
        PositionEntry existing = positionEntry(key);
        if (existing != null) {
            CoreGuards.rejectStateIf(
                    !existing.matches(userId, instrumentId, side),
                    "deterministic position identity collision");
            return key;
        }
        String name =
                side == CorePositionSide.NET ? instrumentId : instrumentId + ':' + side.name();
        PositionEntry created =
                new PositionEntry(new PositionIdentity(userId, name), instrumentId, side, false);
        PositionEntry collision = positions.putIfAbsent(new PositionMapKey(key), created);
        CoreGuards.rejectStateIf(
                collision != null && !collision.matches(userId, instrumentId, side),
                "deterministic position identity collision");
        PositionEntry retained = collision == null ? created : collision;
        ensurePositionIdentityRegistered(retained, key);
        recordPositionAllocation(key, retained);
        ownerLookupScratch.positionEntries.put(key, retained);
        return key;
    }

    private void ensurePositionIdentityRegistered(PositionEntry entry, long key) {
        if (entry.identityRegistered) return;
        positionKeys.putIfAbsent(entry.identity, key);
        entry.identityRegistered = true;
    }

    public long retainPositionInLane(
            AccountPartition lane,
            long key,
            long userId,
            String instrumentId,
            CorePositionSide side) {
        lane.assertOwner();
        CoreGuards.rejectIf(
                clientTopology.accountLaneId(userId) != lane.laneId()
                        || CoreGuards.isBlank(instrumentId)
                        || side == null,
                "position identity belongs to another Lane");
        while (true) {
            PositionEntry entry = positionEntry(lane, key);
            if (entry == null) {
                String name =
                        side == CorePositionSide.NET
                                ? instrumentId
                                : instrumentId + ':' + side.name();
                PositionEntry created =
                        new PositionEntry(
                                new PositionIdentity(userId, name), instrumentId, side, false);
                entry = positions.putIfAbsent(new PositionMapKey(key), created);
                if (entry == null) entry = created;
            }
            CoreGuards.rejectStateIf(
                    !entry.matches(userId, instrumentId, side),
                    "deterministic position identity collision");
            int uses = entry.get();
            if (uses < 0) {
                Thread.onSpinWait();
                continue;
            }
            if (!entry.compareAndSet(uses, Math.incrementExact(uses))) continue;
            ensurePositionIdentityRegistered(entry, key);
            lane.identityLookupScratch().positionEntries.put(key, entry);
            return key;
        }
    }

    public void releasePublishedPosition(long key) {
        assertOwner();
        PositionEntry entry = positionEntry(key);
        CoreGuards.rejectStateIf(
                entry == null || entry.get() <= 0, "position publication has no retained identity");
        recordPositionAllocation(key, entry);
        CoreGuards.rejectStateIf(entry.decrementAndGet() < 0, "position identity released twice");
    }

    private void recordPositionAllocation(long key, PositionEntry entry) {
        if (entry.allocationRecorded) return;
        trackAllocation(positionAllocationKeys, positionKeyAllocations, nextPositionKey++, key);
        entry.allocationRecorded = true;
    }

    public long findPositionKeyValue(
            long userId, CoreInstrument instrument, CorePositionSide side) {
        assertOwner();
        if (userId <= 0 || instrument == null || side == null) return 0;
        return findPositionKeyValue(userId, instrument.instrumentId(), side);
    }

    private long findPositionKeyValue(long userId, String instrumentId, CorePositionSide side) {
        long key = positionIdentityKey(userId, instrumentId, side);
        PositionEntry entry = positionEntry(key);
        return entry != null && entry.matches(userId, instrumentId, side) ? key : 0;
    }

    public long positionCheckpoint() {
        assertOwner();
        return nextPositionKey;
    }

    public void rollbackPositionKeys(long checkpoint) {
        assertOwner();
        CoreGuards.rejectIf(
                checkpoint <= 0 || checkpoint > nextPositionKey,
                "invalid position identity checkpoint");
        while (nextPositionKey > checkpoint) {
            long allocation = --nextPositionKey;
            long key = positionAllocationKeys.removeKeyIfAbsent(allocation, 0);
            if (key == 0) continue;
            CoreGuards.rejectStateIf(
                    positionKeyAllocations.removeKeyIfAbsent(key, allocation) != allocation,
                    "position identity allocation index is inconsistent");
            PositionEntry entry = positionEntry(key);
            CoreGuards.rejectStateIf(
                    entry != null && !entry.compareAndSet(0, -1),
                    "cannot roll back a Lane-owned position identity");
            PositionIdentity identity = entry == null ? null : entry.identity;
            CoreGuards.rejectStateIf(
                    identity == null || !Long.valueOf(key).equals(positionKeys.remove(identity)),
                    "position identity checkpoint is inconsistent");
            entry.identityRegistered = false;
            ownerLookupScratch.positionEntries.remove(key);
            positions.remove(new PositionMapKey(key), entry);
        }
    }

    private static long deterministicPositionKey(PositionIdentity identity) {
        return deterministicKey(identity.userId(), identity.positionKey());
    }

    public static long positionIdentityKey(
            long userId, String instrumentId, CorePositionSide side) {
        if (side == CorePositionSide.NET) return deterministicKey(userId, instrumentId);
        long hash = 0xcbf29ce484222325L;
        for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE)
            hash = hashByte(hash, (int) (userId >>> shift & 0xffL));
        hash = hashUtf8(hash, instrumentId);
        hash = hashByte(hash, ':');
        String sideName = side.name();
        for (int i = 0; i < sideName.length(); i++) hash = hashByte(hash, sideName.charAt(i));
        hash &= Long.MAX_VALUE;
        return hash == 0 ? 1 : hash;
    }

    public long preparedPositionKey(long userId, String positionKey) {
        Long key = findPositionIdentity(userId, positionKey);
        CoreGuards.rejectStateIf(
                key == null, "position identity was not prepared by the Sequencer");
        return key;
    }

    public long preparedPositionKey(AccountPartition lane, Order order) {
        lane.assertOwner();
        long userId = order.userId();
        CoreGuards.rejectStateIf(
                lane.laneId() != clientTopology.accountLaneId(userId),
                "position identity crossed account Lane");
        long key = order.positionIdentityKey();
        PositionEntry entry = positionEntry(lane, key);
        CoreGuards.rejectStateIf(
                entry == null
                        || !entry.matches(
                                userId, order.instrument().instrumentId(), order.positionSide()),
                "position identity was not prepared by the Sequencer");
        return key;
    }

    private static boolean positionNameEquals(
            String actual, String instrumentId, CorePositionSide side) {
        if (side == CorePositionSide.NET) return actual.equals(instrumentId);
        String sideName = side.name();
        int prefixLength = instrumentId.length();
        if (actual.length() != prefixLength + 1 + sideName.length()
                || actual.charAt(prefixLength) != ':') return false;
        if (!actual.regionMatches(0, instrumentId, 0, prefixLength)) return false;
        return actual.regionMatches(prefixLength + 1, sideName, 0, sideName.length());
    }

    public String positionKey(long userId, long positionKey) {
        PositionEntry entry = positionEntry(positionKey);
        PositionIdentity identity = entry == null ? null : entry.identity;
        if (identity == null || identity.userId() != userId)
            throw new IllegalArgumentException(
                    "unknown runtime position key: " + userId + '/' + positionKey);
        return identity.positionKey();
    }

    public PositionIdentity positionIdentity(long positionKey) {
        PositionEntry entry = positionEntry(positionKey);
        PositionIdentity identity = entry == null ? null : entry.identity;
        if (identity == null)
            throw new IllegalArgumentException("unknown runtime position key: " + positionKey);
        return identity;
    }

    public int clientIdentityCount() {
        assertOwner();
        int count = 0;
        if (clientRuntime == null) return 0;
        for (int laneIndex = 0; laneIndex < clientRuntime.accountLaneCount(); laneIndex++) {
            AccountPartition lane = clientRuntime.accountLane(laneIndex);
            count = Math.addExact(count, lane.clientIdentities().publishedCount());
        }
        return count;
    }

    public void releasePositionKey(long positionKey) {
        assertOwner();
        PositionEntry entry = positionEntry(positionKey);
        if (entry == null || !entry.compareAndSet(0, -1)) return;
        // 先移除旧正向身份，再让新一代身份有机会取得同一个确定性键。
        positionKeys.remove(entry.identity, positionKey);
        entry.identityRegistered = false;
        ownerLookupScratch.positionEntries.remove(positionKey);
        positions.remove(new PositionMapKey(positionKey), entry);
        removeAllocation(positionAllocationKeys, positionKeyAllocations, positionKey);
    }

    private static long deterministicKey(long userId, String value) {
        long hash = 0xcbf29ce484222325L;
        for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE) {
            hash = (hash ^ (userId >>> shift & 0xffL)) * 0x100000001b3L;
        }
        hash = hashUtf8(hash, value);
        long key = hash & Long.MAX_VALUE;
        return key == 0 ? 1 : key;
    }

    private static long hashUtf8(long hash, String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x80) hash = hashByte(hash, c);
            else if (c < 0x800) {
                hash = hashByte(hash, 0xc0 | (c >>> 6));
                hash = hashByte(hash, 0x80 | (c & 0x3f));
            } else if (!Character.isSurrogate(c)) {
                hash = hashByte(hash, 0xe0 | (c >>> 12));
                hash = hashByte(hash, 0x80 | ((c >>> 6) & 0x3f));
                hash = hashByte(hash, 0x80 | (c & 0x3f));
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(i + 1))) {
                int point = Character.toCodePoint(c, value.charAt(++i));
                hash = hashByte(hash, 0xf0 | (point >>> 18));
                hash = hashByte(hash, 0x80 | ((point >>> 12) & 0x3f));
                hash = hashByte(hash, 0x80 | ((point >>> 6) & 0x3f));
                hash = hashByte(hash, 0x80 | (point & 0x3f));
            } else hash = hashByte(hash, '?');
        }
        return hash;
    }

    private static long hashByte(long hash, int value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    private static String[] storeIdentity(String[] values, int id, String value) {
        String[] target = values;
        if (id >= target.length) {
            int capacity = target.length;
            while (capacity <= id) capacity = Math.multiplyExact(capacity, 2);
            target = java.util.Arrays.copyOf(target, capacity);
        }
        target[id] = value;
        return target;
    }

    private static void trackAllocation(
            LongLongHashMap allocations,
            LongLongHashMap allocationsByKey,
            long allocation,
            long key) {
        CoreGuards.rejectStateIf(
                allocations.containsKey(allocation) || allocationsByKey.containsKey(key),
                "runtime identity allocation collision");
        allocations.put(allocation, key);
        allocationsByKey.put(key, allocation);
    }

    private static void removeAllocation(
            LongLongHashMap allocations, LongLongHashMap allocationsByKey, long key) {
        long allocation = allocationsByKey.removeKeyIfAbsent(key, 0);
        if (allocation == 0) return;
        CoreGuards.rejectStateIf(
                allocations.removeKeyIfAbsent(allocation, key) != key,
                "runtime identity allocation index is inconsistent");
    }

    /** 用户范围内的原持仓名值。 */
    public record PositionIdentity(long userId, String positionKey)
            implements Comparable<PositionIdentity> {
        @Override
        public int compareTo(PositionIdentity other) {
            int result = Long.compare(userId, other.userId);
            return result != 0 ? result : positionKey.compareTo(other.positionKey);
        }
    }
}
