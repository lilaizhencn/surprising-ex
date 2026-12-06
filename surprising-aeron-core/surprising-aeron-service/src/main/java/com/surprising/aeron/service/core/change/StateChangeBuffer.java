package com.surprising.aeron.service.core.change;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import java.util.Objects;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 由单个 Owner 或 Lane 持有的命令变化缓冲。键和值按首次插入顺序连续保存，原语索引负责定位，重复键覆盖同一槽。 */
public class StateChangeBuffer<V> {
    private long[] keys = new long[8];
    private Object[] values = new Object[8];
    private long[] indexKeys = new long[16];
    private int[] indexSlots = new int[16];
    private int[] indexGenerations = new int[16];
    private int indexGeneration = 1;

    @Accessors(fluent = true, chain = false)
    @Getter
    int size;

    void swapStorage(StateChangeBuffer<V> other) {
        long[] k = keys;
        keys = other.keys;
        other.keys = k;
        Object[] v = values;
        values = other.values;
        other.values = v;
        long[] ik = indexKeys;
        indexKeys = other.indexKeys;
        other.indexKeys = ik;
        int[] slots = indexSlots;
        indexSlots = other.indexSlots;
        other.indexSlots = slots;
        int[] gens = indexGenerations;
        indexGenerations = other.indexGenerations;
        other.indexGenerations = gens;
        int gen = indexGeneration;
        indexGeneration = other.indexGeneration;
        other.indexGeneration = gen;
        int count = size;
        size = other.size;
        other.size = count;
    }

    void ensureCapacity(int expectedSize) {
        if (expectedSize <= 0) return;
        int valueCapacity = keys.length;
        while (valueCapacity < expectedSize) valueCapacity = Math.multiplyExact(valueCapacity, 2);
        if (valueCapacity != keys.length) {
            keys = java.util.Arrays.copyOf(keys, valueCapacity);
            values = java.util.Arrays.copyOf(values, valueCapacity);
        }
        int indexCapacity = indexSlots.length;
        while (indexCapacity < expectedSize * 2)
            indexCapacity = Math.multiplyExact(indexCapacity, 2);
        if (indexCapacity == indexSlots.length) return;
        indexKeys = new long[indexCapacity];
        indexSlots = new int[indexCapacity];
        indexGenerations = new int[indexCapacity];
        indexGeneration = 1;
        for (int index = 0; index < size; index++) {
            int position = emptyIndexPosition(keys[index]);
            indexKeys[position] = keys[index];
            indexSlots[position] = index;
            indexGenerations[position] = indexGeneration;
        }
    }

    private static int longHash(long key) {
        key ^= key >>> 33;
        key *= 0xff51afd7ed558ccdL;
        key ^= key >>> 33;
        return (int) key;
    }

    public int put(long key, V value) {
        int mask = indexSlots.length - 1;
        int indexPosition = longHash(key) & mask;
        while (indexGenerations[indexPosition] == indexGeneration) {
            if (indexKeys[indexPosition] == key) {
                int slot = indexSlots[indexPosition];
                values[slot] = value;
                return slot;
            }
            indexPosition = (indexPosition + 1) & mask;
        }
        ensureIndexCapacity(size + 1);
        if (mask != indexSlots.length - 1) indexPosition = emptyIndexPosition(key);
        if (size == keys.length) {
            int capacity = Math.multiplyExact(size, 2);
            keys = java.util.Arrays.copyOf(keys, capacity);
            values = java.util.Arrays.copyOf(values, capacity);
        }
        keys[size] = key;
        values[size] = value;
        indexKeys[indexPosition] = key;
        indexSlots[indexPosition] = size;
        indexGenerations[indexPosition] = indexGeneration;
        return size++;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public long keyAt(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
        return keys[index];
    }

    public @SuppressWarnings("unchecked") V valueAt(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
        return (V) values[index];
    }

    protected void replaceAt(int slot, V value) {
        if (slot < 0 || slot >= size) throw new IndexOutOfBoundsException(slot);
        values[slot] = value;
    }

    public @SuppressWarnings("unchecked") V get(long key) {
        int slot = indexOf(key);
        return slot < 0 ? null : (V) values[slot];
    }

    public boolean containsKey(long key) {
        return indexOf(key) >= 0;
    }

    public void forEach(
            org.eclipse.collections.api.block.procedure.primitive.LongObjectProcedure<V> consumer) {
        for (int index = 0; index < size; index++) {
            // 当前连续槽的业务值引用，null 删除项也必须被消费者看到。
            @SuppressWarnings("unchecked")
            V value = (V) values[index];
            consumer.value(keys[index], value);
        }
    }

    void drainTo(
            org.eclipse.collections.api.block.procedure.primitive.LongObjectProcedure<V> consumer) {
        for (int index = 0; index < size; index++) {
            // 当前连续槽的业务值引用，null 删除项也必须被消费者看到。
            @SuppressWarnings("unchecked")
            V value = (V) values[index];
            consumer.value(keys[index], value);
            values[index] = null;
        }
        resetIndex();
    }

    public void clear() {
        if (size == 0) return;
        for (int index = 0; index < size; index++) values[index] = null;
        resetIndex();
    }

    private void resetIndex() {
        size = 0;
        if (++indexGeneration == 0) {
            java.util.Arrays.fill(indexGenerations, 0);
            indexGeneration = 1;
        }
    }

    public int indexOf(long key) {
        if (size == 0) return -1;
        int mask = indexSlots.length - 1;
        int position = longHash(key) & mask;
        while (indexGenerations[position] == indexGeneration) {
            if (indexKeys[position] == key) return indexSlots[position];
            position = (position + 1) & mask;
        }
        return -1;
    }

    int emptyIndexPosition(long key) {
        int mask = indexSlots.length - 1;
        int position = longHash(key) & mask;
        while (indexGenerations[position] == indexGeneration) {
            position = (position + 1) & mask;
        }
        return position;
    }

    void ensureIndexCapacity(int requiredSize) {
        if (requiredSize <= indexSlots.length / 2) return;
        int capacity = Math.multiplyExact(indexSlots.length, 2);
        indexKeys = new long[capacity];
        indexSlots = new int[capacity];
        indexGenerations = new int[capacity];
        indexGeneration = 1;
        for (int index = 0; index < size; index++) {
            int position = emptyIndexPosition(keys[index]);
            indexKeys[position] = keys[index];
            indexSlots[position] = index;
            indexGenerations[position] = indexGeneration;
        }
    }

    /** 业务变化与可选预计算事实共用键和槽位的缓冲。 */
    public static class Indexed<V, I> extends StateChangeBuffer<V> {
        private static final Object[] NO_PREPARED = new Object[0];
        private static final Object DELETED_INDEX = new Object();
        private Object[] prepared = NO_PREPARED;

        Indexed<V, I> emptyLike() {
            return new Indexed<>();
        }

        void swapWith(Indexed<V, I> other) {
            swapStorage(other);
            Object[] values = prepared;
            prepared = other.prepared;
            other.prepared = values;
        }

        public @Override int put(long key, V value) {
            int slot = super.put(key, value);
            if (slot < prepared.length) prepared[slot] = null;
            return slot;
        }

        @Override
        protected void replaceAt(int slot, V value) {
            super.replaceAt(slot, value);
            if (slot < prepared.length) prepared[slot] = null;
        }

        void putPrepared(long key, I value) {
            int slot = indexOf(key);
            CoreGuards.rejectStateIf(slot < 0, "prepared index has no state change");
            setPrepared(slot, value);
        }

        public void putIndexed(long key, V value, boolean hasPrepared, I indexValue) {
            int slot = put(key, value);
            if (hasPrepared) setPrepared(slot, indexValue);
        }

        private void setPrepared(int slot, I value) {
            if (slot >= prepared.length) {
                int length = Math.max(8, prepared.length);
                while (length <= slot) length = Math.multiplyExact(length, 2);
                prepared = java.util.Arrays.copyOf(prepared, length);
            }
            prepared[slot] = Objects.requireNonNullElse(value, DELETED_INDEX);
        }

        public boolean hasPreparedAt(int slot) {
            return slot < prepared.length && prepared[slot] != null;
        }

        public @SuppressWarnings("unchecked") I preparedAt(int slot) {
            Object value = slot < prepared.length ? prepared[slot] : null;
            return value == DELETED_INDEX ? null : (I) value;
        }

        void drainIndexedTo(Indexed<V, I> target) {
            CoreGuards.rejectIf(target == this, "change source and target must differ");
            for (int slot = 0; slot < size; slot++)
                target.putIndexed(
                        keyAt(slot), valueAt(slot), hasPreparedAt(slot), preparedAt(slot));
            clear();
        }

        @Override
        void drainTo(
                org.eclipse.collections.api.block.procedure.primitive.LongObjectProcedure<V>
                        consumer) {
            forEach(consumer);
            clear();
        }

        public @Override void clear() {
            if (size == 0) return;
            int length = Math.min(size, prepared.length);
            java.util.Arrays.fill(prepared, 0, length, null);
            super.clear();
        }
    }

    /**
     * Owner 按有序提交边界接管 Lane 变化的视图。不同账户分区先保留各自物理缓冲，同 Lane 后续结果或 Owner 直接更新才合并。同一实体只能由所属 Lane
     * 提供，最后更新覆盖旧值。返回值和迭代器都受当前缓冲租约约束，不是永久快照。
     */
    public static final class OwnerIndexed<V, I> {
        private final Indexed<V, I> direct;
        private final Indexed<V, I>[] lanes;
        private long laneMask;

        public @SuppressWarnings("unchecked") OwnerIndexed(Indexed<V, I> direct) {
            this.direct = direct;
            lanes = new Indexed[Long.SIZE];
        }

        public void adopt(int laneId, Indexed<V, I> source) {
            CoreGuards.rejectIf(laneId < 0 || laneId >= lanes.length, "invalid change Lane");
            if (source.isEmpty()) return;
            if (!direct.isEmpty()) {
                source.drainIndexedTo(direct);
                return;
            }
            var target = lanes[laneId];
            if (target == null) lanes[laneId] = target = source.emptyLike();
            if (target.isEmpty()) target.swapWith(source);
            else source.drainIndexedTo(target);
            laneMask |= 1L << laneId;
        }

        public void put(long key, V value) {
            // 新值可能借自保留 Lane 的发布槽，先按 direct 的规则保存，再释放源，旧键不得覆盖新值。
            direct.put(key, value);
            consolidateExcept(key);
        }

        private void consolidateExcept(long replacementKey) {
            long remaining = laneMask;
            while (remaining != 0) {
                int lane = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                var source = lanes[lane];
                for (int slot = 0; slot < source.size(); slot++) {
                    long key = source.keyAt(slot);
                    if (key != replacementKey)
                        direct.putIndexed(
                                key,
                                source.valueAt(slot),
                                source.hasPreparedAt(slot),
                                source.preparedAt(slot));
                }
                source.clear();
            }
            laneMask = 0;
        }

        public V get(long key) {
            int slot = direct.indexOf(key);
            if (slot >= 0) return direct.valueAt(slot);
            long remaining = laneMask;
            while (remaining != 0) {
                int lane = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                slot = lanes[lane].indexOf(key);
                if (slot >= 0) return lanes[lane].valueAt(slot);
            }
            return null;
        }

        public boolean containsKey(long key) {
            if (direct.indexOf(key) >= 0) return true;
            long remaining = laneMask;
            while (remaining != 0) {
                int lane = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                if (lanes[lane].indexOf(key) >= 0) return true;
            }
            return false;
        }

        public boolean isEmpty() {
            return laneMask == 0 && direct.isEmpty();
        }

        public Indexed<V, I> directBuffer() {
            return direct;
        }

        public long retainedLaneMask() {
            return laneMask;
        }

        public Indexed<V, I> laneBuffer(int laneId) {
            return lanes[laneId];
        }

        public void forEach(
                org.eclipse.collections.api.block.procedure.primitive.LongObjectProcedure<V>
                        consumer) {
            direct.forEach(consumer);
            long remaining = laneMask;
            while (remaining != 0) {
                int lane = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                lanes[lane].forEach(consumer);
            }
        }

        public org.eclipse.collections.api.iterator.LongIterator longIterator() {
            return new org.eclipse.collections.api.iterator.LongIterator() {
                long remaining = laneMask;
                Indexed<V, I> current = direct;
                int offset;

                public boolean hasNext() {
                    while (offset == current.size() && remaining != 0) {
                        int lane = Long.numberOfTrailingZeros(remaining);
                        remaining &= remaining - 1;
                        current = lanes[lane];
                        offset = 0;
                    }
                    return offset < current.size();
                }

                public long next() {
                    if (!hasNext()) throw new java.util.NoSuchElementException();
                    return current.keyAt(offset++);
                }
            };
        }

        public void clear() {
            direct.clear();
            long remaining = laneMask;
            while (remaining != 0) {
                int lane = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                lanes[lane].clear();
            }
            laneMask = 0;
        }
    }

    /** 命令独占的订单后值缓冲。Lane 可先用 putLive 登记活订单引用，发布完成前必须冻结。冻结槽数组随基础物理缓冲一起交给 Owner，消费结束后才能清空和复用。 */
    public static final class Orders extends Indexed<Order, Void> {
        private Order[] copies = new Order[8];

        public void putLive(long key, Order value) {
            super.put(key, value);
        }

        public void freezeValues() {
            if (size > copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(size, copies.length * 2));
            for (int slot = 0; slot < size; slot++) freezeAt(slot, valueAt(slot));
        }

        private void freezeAt(int slot, Order value) {
            if (value != null && value != copies[slot])
                value = copies[slot] = value.copyIntoCommandSlot(copies[slot]);
            replaceAt(slot, value);
        }

        public @Override int put(long key, Order value) {
            int slot = super.put(key, null);
            if (slot >= copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(slot + 1, copies.length * 2));
            freezeAt(slot, value);
            return slot;
        }

        @Override
        Indexed<Order, Void> emptyLike() {
            return new Orders();
        }

        public @Override void swapWith(Indexed<Order, Void> other) {
            if (!(other instanceof Orders orders))
                throw new IllegalStateException(
                        "order after-images require an order change buffer");
            super.swapWith(other);
            Order[] previous = copies;
            copies = orders.copies;
            orders.copies = previous;
        }

        public @Override void clear() {
            for (int slot = 0, count = Math.min(size, copies.length); slot < count; slot++)
                if (copies[slot] != null) copies[slot].clearCommandSlot();
            super.clear();
        }
    }

    /** 命令独占的持仓后值及预计算索引缓冲。Owner 消费后才能清理这些可复用值。 */
    public static final class Positions extends Indexed<Position, Position.IndexValue> {
        private Position[] copies = new Position[8];

        public @Override int put(long key, Position value) {
            int slot = indexOf(key);
            if (slot < 0) slot = super.put(key, null);
            if (slot >= copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(slot + 1, copies.length * 2));
            if (value != null) value = copies[slot] = value.copyIntoPublicationSlot(copies[slot]);
            return super.put(key, value);
        }

        @Override
        Indexed<Position, Position.IndexValue> emptyLike() {
            return new Positions();
        }

        @Override
        void swapWith(Indexed<Position, Position.IndexValue> other) {
            if (!(other instanceof Positions positions))
                throw new IllegalStateException(
                        "position after-images require a position change buffer");
            super.swapWith(other);
            Position[] previous = copies;
            copies = positions.copies;
            positions.copies = previous;
        }

        public @Override void clear() {
            for (int slot = 0; slot < size; slot++)
                if (copies[slot] != null) copies[slot].clearPublicationSlot();
            super.clear();
        }
    }

    /** 一个 Lane 输出缓冲独占的预留后值。消费者结束后清空租约内容，保留槽对象。 */
    public static final class Reservations extends StateChangeBuffer<OrderFundsReservation> {
        private OrderFundsReservation[] copies = new OrderFundsReservation[8];

        public void putLive(long key, OrderFundsReservation value) {
            super.put(key, value);
        }

        public void freezeValues() {
            if (size > copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(size, copies.length * 2));
            for (int slot = 0; slot < size; slot++) freezeAt(slot, valueAt(slot));
        }

        private void freezeAt(int slot, OrderFundsReservation value) {
            if (value != null && value != copies[slot])
                value = copies[slot] = value.copyIntoPublicationSlot(copies[slot]);
            replaceAt(slot, value);
        }

        public @Override int put(long key, OrderFundsReservation value) {
            int slot = super.put(key, null);
            if (slot >= copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(slot + 1, copies.length * 2));
            freezeAt(slot, value);
            return slot;
        }

        public @Override void clear() {
            for (int slot = 0, count = Math.min(size, copies.length); slot < count; slot++)
                if (copies[slot] != null) copies[slot].clearPublicationSlot();
            super.clear();
        }
    }

    /** 命令独占的用户前后值缓冲。 */
    public static final class Users
            extends Indexed<
                    com.surprising.aeron.service.account.UserAccount,
                    com.surprising.aeron.service.account.UserAccount> {
        private com.surprising.aeron.service.account.UserAccount[] copies =
                new com.surprising.aeron.service.account.UserAccount[8];

        public @Override int put(long key, com.surprising.aeron.service.account.UserAccount value) {
            int slot = indexOf(key);
            if (slot < 0) slot = super.put(key, null);
            if (slot >= copies.length)
                copies = java.util.Arrays.copyOf(copies, Math.max(slot + 1, copies.length * 2));
            if (value != null) value = copies[slot] = value.copyIntoCommandSlot(copies[slot]);
            return super.put(key, value);
        }

        public void captureBefore(
                long key, com.surprising.aeron.service.account.UserAccount authority) {
            if (containsKey(key)) return;
            put(key, authority);
            putPrepared(key, authority);
        }

        public @Override void clear() {
            for (int slot = 0; slot < size; slot++)
                if (copies[slot] != null) copies[slot].clearCommandSlot();
            super.clear();
        }
    }
}
