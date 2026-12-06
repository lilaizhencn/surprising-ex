package com.surprising.aeron.support.collection;

import com.surprising.aeron.protocol.CoreGuards;
import java.util.*;
import java.util.function.LongConsumer;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

/**
 * 用 long 数组保存只读列表，在命令和分页等边界兼容 List<Long>，内部可通过 primitive 视图避免遍历时装箱。它不会为 takeOwnership 自动复制数组。参数
 * values：要接管的原 long 数组，移交后调用方不得再写。
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class ImmutableLongArrayList extends AbstractList<Long>
        implements RandomAccess, com.surprising.aeron.support.collection.PrimitiveLongView {
    private static final ImmutableLongArrayList EMPTY = new ImmutableLongArrayList(new long[0]);
    private final long[] values;

    public static ImmutableLongArrayList takeOwnership(long[] values) {
        if (values == null || values.length == 0) return EMPTY;
        return new ImmutableLongArrayList(values);
    }

    public static ImmutableLongArrayList empty() {
        return EMPTY;
    }

    /** 短期命令页或结果的只追加构建器，保存 long 数组及有效长度。 */
    public static final class Builder {
        private long[] values;

        @Accessors(fluent = true, chain = false)
        @Getter
        private int size;

        public Builder(int initialCapacity) {
            values = new long[Math.max(1, initialCapacity)];
        }

        public void add(long value) {
            if (size == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[size++] = value;
        }

        public long last() {
            CoreGuards.rejectStateIf(size == 0, "empty primitive list");
            return values[size - 1];
        }

        public ImmutableLongArrayList freeze() {
            if (size == 0) return EMPTY;
            return takeOwnership(size == values.length ? values : Arrays.copyOf(values, size));
        }
    }

    public long valueAt(int index) {
        return values[index];
    }

    @Override
    public int primitiveSize() {
        return values.length;
    }

    @Override
    public long primitiveValueAt(int index) {
        return values[index];
    }

    public boolean containsLong(long value) {
        for (long candidate : values) if (candidate == value) return true;
        return false;
    }

    public long[] toPrimitiveArray() {
        return values.clone();
    }

    public void forEachLong(LongConsumer consumer) {
        for (long value : values) consumer.accept(value);
    }

    @Override
    public Long get(int index) {
        return values[index];
    }

    @Override
    public int size() {
        return values.length;
    }

    @Override
    public boolean contains(Object value) {
        if (!(value instanceof Long number)) return false;
        long expected = number;
        for (long candidate : values) if (candidate == expected) return true;
        return false;
    }

    @Override
    public Object[] toArray() {
        Long[] boxed = new Long[values.length];
        for (int index = 0; index < values.length; index++) boxed[index] = values[index];
        return boxed;
    }

    @Override
    public <T> T[] toArray(T[] destination) {
        return super.toArray(destination);
    }

    @Override
    public boolean containsAll(Collection<?> collection) {
        for (Object value : collection) if (!contains(value)) return false;
        return true;
    }
}
