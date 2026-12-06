package com.surprising.aeron.service.account;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.identity.IdIndex;
import java.util.Arrays;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.agrona.collections.*;
import org.eclipse.collections.api.block.procedure.primitive.LongProcedure;
import org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** 一个账户分片的客户订单身份行表、正向客户订单映射及订单到客户别名的反向索引。跨线程监控只读发布数量，不直接读取行表。 */
@Accessors(fluent = true, chain = false)
public final class ClientOrderIdRegistry {
    @lombok.NonNull private final AccountPartition lane;
    final LongObjectHashMap<Long2LongHashMap> clientOrderIndex;
    @Getter final OrderKeyIndex clientKeysByOrderId = new OrderKeyIndex();
    private final Long2LongHashMap rowsByKey = new Long2LongHashMap(16, 0.65f, 0);
    private long[] keys = new long[16];
    private long[] users = new long[16];
    private long[] references = new long[16];
    private String[] names = new String[16];
    private int[] freeRows = new int[16];
    private int freeCount;
    private int nextRow;
    @Getter private volatile int publishedCount;
    private IdIndex releasingClientIdentities;
    private long releasingClientUser;
    private final LongProcedure releaseClientIdentity = this::releaseClientIdentity;
    private Long2LongHashMap unlinkingClientOrders;
    private long unlinkingOrderId;
    private final LongProcedure unlinkClientOrder = this::unlinkClientOrder;

    public ClientOrderIdRegistry(AccountPartition lane) {
        this(lane, 16);
    }

    public ClientOrderIdRegistry(AccountPartition lane, int initialEntityCapacity) {
        this.lane = java.util.Objects.requireNonNull(lane, "lane");
        this.clientOrderIndex = new LongObjectHashMap<>(initialEntityCapacity);
    }

    private void assertOwner() {
        lane.assertOwner();
    }

    public long prepare(long key, long userId, String name, boolean retain) {
        assertOwner();
        int row = row(key);
        if (row >= 0) {
            requireIdentity(row, userId, name);
            if (retain) references[row] = Math.incrementExact(references[row]);
            return key;
        }
        insert(key, userId, name, 1);
        return -key;
    }

    public long find(long key, long userId, String name) {
        assertOwner();
        int row = row(key);
        return row >= 0 && users[row] == userId && names[row].equals(name) ? key : 0;
    }

    public String name(long key, long userId) {
        assertOwner();
        int row = row(key);
        if (row < 0 || users[row] != userId)
            throw new IllegalArgumentException("unknown runtime client key: " + userId + '/' + key);
        return names[row];
    }

    public void rollback(long key, long userId, String name) {
        assertOwner();
        int row = row(key);
        CoreGuards.rejectStateIf(row < 0, "deterministic client identity collision");
        requireIdentity(row, userId, name);
        releaseRow(key, row);
    }

    public void release(long key, long userId) {
        assertOwner();
        int row = row(key);
        if (row >= 0 && users[row] == userId) releaseRow(key, row);
    }

    public void releaseOrderClientIdentities(IdIndex identities, long orderId, long userId) {
        assertOwner();
        CoreGuards.rejectStateIf(
                releasingClientIdentities != null, "nested terminal client identity release");
        releasingClientIdentities = java.util.Objects.requireNonNull(identities);
        releasingClientUser = userId;
        try {
            clientKeysByOrderId.forEach(orderId, releaseClientIdentity);
        } finally {
            releasingClientIdentities = null;
            releasingClientUser = 0;
        }
    }

    private void releaseClientIdentity(long clientKey) {
        releasingClientIdentities.releaseClientKeyInLane(lane, releasingClientUser, clientKey);
    }

    public void removeClientOrdersForOrder(long userId, long orderId) {
        assertOwner();
        CoreGuards.rejectStateIf(unlinkingClientOrders != null, "nested client order unlink");
        Long2LongHashMap ordersByClient = clientOrderIndex.get(userId);
        if (ordersByClient != null) {
            unlinkingClientOrders = ordersByClient;
            unlinkingOrderId = orderId;
            try {
                clientKeysByOrderId.forEach(orderId, unlinkClientOrder);
            } finally {
                unlinkingClientOrders = null;
                unlinkingOrderId = 0;
            }
        }
        clientKeysByOrderId.remove(orderId);
    }

    private void unlinkClientOrder(long clientKey) {
        if (unlinkingClientOrders.get(clientKey) == unlinkingOrderId)
            unlinkingClientOrders.remove(clientKey);
    }

    private void requireIdentity(int row, long userId, String name) {
        CoreGuards.rejectStateIf(
                users[row] != userId || !names[row].equals(name),
                "deterministic client identity collision");
    }

    private int row(long key) {
        return (int) rowsByKey.get(key) - 1;
    }

    private void insert(long key, long userId, String name, long count) {
        CoreGuards.rejectIf(
                key <= 0 || userId <= 0 || CoreGuards.isBlank(name) || count <= 0,
                "invalid client identity");
        CoreGuards.rejectStateIf(rowsByKey.containsKey(key), "duplicate imported client identity");
        int row = freeCount == 0 ? nextRow : freeRows[freeCount - 1];
        if (row == keys.length) {
            int capacity = Math.multiplyExact(keys.length, 2);
            keys = Arrays.copyOf(keys, capacity);
            users = Arrays.copyOf(users, capacity);
            references = Arrays.copyOf(references, capacity);
            names = Arrays.copyOf(names, capacity);
            freeRows = Arrays.copyOf(freeRows, capacity);
        }
        rowsByKey.put(key, row + 1L);
        if (freeCount == 0) nextRow++;
        else freeCount--;
        keys[row] = key;
        users[row] = userId;
        names[row] = name;
        references[row] = count;
        publishedCount++;
    }

    private void releaseRow(long key, int row) {
        CoreGuards.rejectStateIf(references[row] <= 0, "client identity released twice");
        if (--references[row] != 0) return;
        rowsByKey.remove(key);
        keys[row] = users[row] = 0;
        names[row] = null;
        freeRows[freeCount++] = row;
        publishedCount--;
    }

    /** 账户分片拥有的订单到客户身份别名反向索引。 */
    public static final class OrderKeyIndex {
        private final Long2LongHashMap single = new Long2LongHashMap(-1);
        private final Long2ObjectHashMap<LongHashSet> multiple = new Long2ObjectHashMap<>();

        public void add(long orderId, long key) {
            LongHashSet keys = multiple.get(orderId);
            if (keys != null) {
                keys.add(key);
                return;
            }
            long previous = single.get(orderId);
            if (previous == -1) {
                single.put(orderId, key);
            } else if (previous != key) {
                keys = new LongHashSet();
                keys.add(previous);
                single.remove(orderId);
                keys.add(key);
                multiple.put(orderId, keys);
            }
        }

        public void remove(long orderId, long key) {
            LongHashSet keys = multiple.get(orderId);
            if (keys == null) {
                if (single.get(orderId) == key) single.remove(orderId);
            } else if (keys.remove(key) && keys.size() == 1) {
                single.put(orderId, keys.longIterator().next());
                multiple.remove(orderId);
            }
        }

        public void forEach(long orderId, LongProcedure consumer) {
            LongHashSet keys = multiple.get(orderId);
            if (keys != null) keys.forEach(consumer);
            else {
                long key = single.get(orderId);
                if (key != -1) consumer.value(key);
            }
        }

        public void remove(long orderId) {
            single.remove(orderId);
            multiple.remove(orderId);
        }
    }
}
