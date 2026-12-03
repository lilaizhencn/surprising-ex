package com.surprising.aeron.support.collection;

import com.surprising.aeron.protocol.CoreGuards;
import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 单个业务范围复用的变更 ID 集合：long 数组保留首次出现顺序，开放寻址索引去重，代号清空让旧槽立即失效。它继承 Collection 以接入现有边界，非线程安全，也不是任意删除或并发修改安全的通用 Set。 */
public final class PrimitiveLongChangeSet extends AbstractCollection<Long> implements PrimitiveLongView {
    private long[] values;
    private long[] indexKeys;
    private int[] indexGenerations;
    private int generation = 1;
    @Accessors(fluent = true, chain = false)
    @Getter(onMethod_ = {@Override})
    private int size;

    @Override
    public int primitiveSize() { return size; }

    @Override
    public long primitiveValueAt(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException("index=" + index + " size=" + size);
        return values[index];
    }

    public void forEachLong(java.util.function.LongConsumer consumer) {
        for (int index = 0; index < size; index++) consumer.accept(values[index]);
    }

    public PrimitiveLongChangeSet() { this(8); }

    public PrimitiveLongChangeSet(int expectedSize) {
        CoreGuards.rejectIf(expectedSize < 0, "expected size must not be negative");
        int valueCapacity = 8;
        while (valueCapacity < expectedSize) valueCapacity = Math.multiplyExact(valueCapacity, 2);
        int indexCapacity = valueCapacity << 1;
        values = new long[valueCapacity];
        indexKeys = new long[indexCapacity];
        indexGenerations = new int[indexCapacity];
    }

    public boolean add(long value) {
        int mask = indexKeys.length - 1;
        int position = longHash(value) & mask;
        while (indexGenerations[position] == generation) {
            if (indexKeys[position] == value) return false;
            position = (position + 1) & mask;
        }
        ensureCapacity(size + 1);
        if (mask != indexKeys.length - 1) position = emptyIndexPosition(value);
        values[size++] = value;
        indexKeys[position] = value;
        indexGenerations[position] = generation;
        return true;
    }

    @Override
    public boolean addAll(Collection<? extends Long> values) {
        boolean changed = false;
        if (values instanceof PrimitiveLongChangeSet primitive) {
            for (int index = 0; index < primitive.size; index++) changed |= add(primitive.values[index]);
            return changed;
        }
        if (values instanceof PrimitiveLongView primitive) {
            for (int index = 0; index < primitive.primitiveSize(); index++) {
                changed |= add(primitive.primitiveValueAt(index));
            }
            return changed;
        }
        for (Long value : values) changed |= add(value);
        return changed;
    }

    @Override
    public boolean add(Long value) {
        if (value == null) throw new NullPointerException("primitive change id is required");
        return add(value.longValue());
    }

    @Override
    public boolean contains(Object value) { return value instanceof Long id && indexOf(id.longValue()) >= 0; }

    public long[] toPrimitiveArray() { return Arrays.copyOf(values, size); }

    public ImmutableLongArrayList toImmutableList() {
        if (size == 0) return ImmutableLongArrayList.empty();
        return ImmutableLongArrayList.takeOwnership(toPrimitiveArray());
    }

    public long valueAt(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
        return values[index];
    }

    @Override
    public Iterator<Long> iterator() {
        // 本次调用独占顺序下标的轻量迭代器，借用外部集合的当前数组与长度，不是快照。
        return new Iterator<>() {
            private int index;

            @Override
            public boolean hasNext() { return index < size; }

            @Override
            public Long next() {
                if (index >= size) throw new NoSuchElementException();
                return values[index++];
            }
        };
    }

    @Override
    public void clear() {
        size = 0;
        if (++generation == 0) {
            Arrays.fill(indexGenerations, 0);
            generation = 1;
        }
    }

    private int indexOf(long value) {
        int mask = indexKeys.length - 1;
        int position = longHash(value) & mask;
        while (indexGenerations[position] == generation) {
            if (indexKeys[position] == value) return position;
            position = (position + 1) & mask;
        }
        return -1;
    }

    private int emptyIndexPosition(long value) {
        int mask = indexKeys.length - 1;
        int position = longHash(value) & mask;
        while (indexGenerations[position] == generation) position = (position + 1) & mask;
        return position;
    }

    private void ensureCapacity(int required) {
        if (required > values.length) values = Arrays.copyOf(values, values.length << 1);
        if (required * 2 < indexKeys.length) return;
        indexKeys = new long[indexKeys.length << 1];
        indexGenerations = new int[indexKeys.length];
        generation = 1;
        for (int index = 0; index < size; index++) {
            int position = emptyIndexPosition(values[index]);
            indexKeys[position] = values[index];
            indexGenerations[position] = generation;
        }
    }

    private static int longHash(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return (int) value;
    }
}
