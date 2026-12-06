package com.surprising.aeron.support.collection;

import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 冷状态的有序只读 Map 入口。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class StateMapSupport {
    private static final NavigableMap<?, ?> EMPTY_SORTED = new FrozenMap<>(new TreeMap<>());

    @SuppressWarnings("unchecked")
    public static <K, V> NavigableMap<K, V> freezeSorted(Map<K, V> values) {
        if (values instanceof FrozenMap<?, ?>) return (NavigableMap<K, V>) values;
        if (values.isEmpty()) return (NavigableMap<K, V>) EMPTY_SORTED;
        NavigableMap<K, V> sorted =
                values instanceof NavigableMap<?, ?> navigable
                        ? (NavigableMap<K, V>) navigable
                        : new TreeMap<>(values);
        return new FrozenMap<>(sorted);
    }

    public static boolean isFrozen(Map<?, ?> values) {
        return values instanceof FrozenMap<?, ?>;
    }

    /** 保留原表身份的只读入口外壳。 */
    private static final class FrozenMap<K, V> extends AbstractMap<K, V>
            implements NavigableMap<K, V> {
        private final NavigableMap<K, V> delegate;

        private FrozenMap(NavigableMap<K, V> raw) {
            this.delegate = Collections.unmodifiableNavigableMap(raw);
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public boolean containsKey(Object key) {
            return delegate.containsKey(key);
        }

        @Override
        public boolean containsValue(Object value) {
            return delegate.containsValue(value);
        }

        @Override
        public V get(Object key) {
            return delegate.get(key);
        }

        @Override
        public Set<Entry<K, V>> entrySet() {
            return delegate.entrySet();
        }

        @Override
        public NavigableSet<K> keySet() {
            return delegate.navigableKeySet();
        }

        @Override
        public Comparator<? super K> comparator() {
            return delegate.comparator();
        }

        @Override
        public Entry<K, V> lowerEntry(K key) {
            return delegate.lowerEntry(key);
        }

        @Override
        public K lowerKey(K key) {
            return delegate.lowerKey(key);
        }

        @Override
        public Entry<K, V> floorEntry(K key) {
            return delegate.floorEntry(key);
        }

        @Override
        public K floorKey(K key) {
            return delegate.floorKey(key);
        }

        @Override
        public Entry<K, V> ceilingEntry(K key) {
            return delegate.ceilingEntry(key);
        }

        @Override
        public K ceilingKey(K key) {
            return delegate.ceilingKey(key);
        }

        @Override
        public Entry<K, V> higherEntry(K key) {
            return delegate.higherEntry(key);
        }

        @Override
        public K higherKey(K key) {
            return delegate.higherKey(key);
        }

        @Override
        public Entry<K, V> firstEntry() {
            return delegate.firstEntry();
        }

        @Override
        public Entry<K, V> lastEntry() {
            return delegate.lastEntry();
        }

        @Override
        public Entry<K, V> pollFirstEntry() {
            throw new UnsupportedOperationException("state map is immutable");
        }

        @Override
        public Entry<K, V> pollLastEntry() {
            throw new UnsupportedOperationException("state map is immutable");
        }

        @Override
        public NavigableMap<K, V> descendingMap() {
            return delegate.descendingMap();
        }

        @Override
        public NavigableSet<K> navigableKeySet() {
            return delegate.navigableKeySet();
        }

        @Override
        public NavigableSet<K> descendingKeySet() {
            return delegate.descendingKeySet();
        }

        @Override
        public NavigableMap<K, V> subMap(
                K fromKey, boolean fromInclusive, K toKey, boolean toInclusive) {
            return delegate.subMap(fromKey, fromInclusive, toKey, toInclusive);
        }

        @Override
        public NavigableMap<K, V> headMap(K toKey, boolean inclusive) {
            return delegate.headMap(toKey, inclusive);
        }

        @Override
        public NavigableMap<K, V> tailMap(K fromKey, boolean inclusive) {
            return delegate.tailMap(fromKey, inclusive);
        }

        @Override
        public SortedMap<K, V> subMap(K fromKey, K toKey) {
            return delegate.subMap(fromKey, toKey);
        }

        @Override
        public SortedMap<K, V> headMap(K toKey) {
            return delegate.headMap(toKey);
        }

        @Override
        public SortedMap<K, V> tailMap(K fromKey) {
            return delegate.tailMap(fromKey);
        }

        @Override
        public K firstKey() {
            return delegate.firstKey();
        }

        @Override
        public K lastKey() {
            return delegate.lastKey();
        }
    }
}
