package com.surprising.instrument.api.cache;

import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentEvent;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内完整合约快照缓存。
 *
 * <p>快照以整体引用方式替换，读取线程不会看到字段、风险档位和指数源的半成品状态。
 */
public final class InstrumentSnapshotCache {
    private final AtomicReference<State> state =
            new AtomicReference<>(new State(Map.of(), Map.of(), false, java.util.Set.of()));

    public void replace(ProductLine productLine, List<InstrumentResponse> instruments) {
        replace(productLine, instruments, Map.of());
    }

    public void replace(
            ProductLine productLine,
            List<InstrumentResponse> instruments,
            Map<String, Long> assetScales) {
        requireProductLine(productLine);
        Map<InstrumentKey, InstrumentResponse> current = new HashMap<>();
        for (InstrumentResponse instrument :
                instruments == null ? List.<InstrumentResponse>of() : instruments) {
            if (instrument == null
                    || instrument.contractType() == null
                    || instrument.contractType().productLine() != productLine) {
                continue;
            }
            InstrumentResponse immutable = InstrumentResponse.immutableCopy(instrument);
            current.merge(
                    new InstrumentKey(productLine, immutable.instrumentId()),
                    immutable,
                    InstrumentSnapshotCache::newer);
        }
        state.updateAndGet(previous -> {
            Map<InstrumentKey, InstrumentResponse> mergedCurrent =
                    new HashMap<>(previous.current());
            current.forEach((key, value) ->
                    mergedCurrent.merge(key, value, InstrumentSnapshotCache::newer));
            java.util.Set<ProductLine> initialized =
                    new java.util.HashSet<>(previous.initializedProductLines());
            initialized.add(productLine);
            Map<ProductLine, Map<String, Long>> mergedScales =
                    new HashMap<>(previous.assetScales());
            mergedScales.put(productLine, normalizeScales(assetScales));
            return new State(
                    Map.copyOf(mergedCurrent),
                    Map.copyOf(mergedScales),
                    true,
                    java.util.Set.copyOf(initialized));
        });
    }

    public boolean apply(InstrumentEvent event) {
        if (event == null || event.snapshot() == null) {
            return false;
        }
        if (event.instrumentId() != event.snapshot().instrumentId()
                || event.symbol() == null
                || !normalize(event.symbol()).equals(normalize(event.snapshot().symbol()))
                || event.changeId() != event.snapshot().lastChangeId()) {
            return false;
        }
        ProductLine productLine = event.productLine();
        if (productLine == null
                || event.snapshot().contractType() == null
                || event.snapshot().contractType().productLine() != productLine) {
            return false;
        }
        InstrumentResponse immutable = InstrumentResponse.immutableCopy(event.snapshot());
        InstrumentKey symbolKey = new InstrumentKey(productLine, immutable.instrumentId());
        while (true) {
            State previous = state.get();
            InstrumentResponse oldVersion = previous.current().get(symbolKey);
            if (oldVersion != null && oldVersion.lastChangeId() >= immutable.lastChangeId()) {
                return false;
            }
            Map<InstrumentKey, InstrumentResponse> current = new HashMap<>(previous.current());
            current.merge(symbolKey, immutable, InstrumentSnapshotCache::newer);
            java.util.Set<ProductLine> initialized =
                    new java.util.HashSet<>(previous.initializedProductLines());
            initialized.add(productLine);
            Map<ProductLine, Map<String, Long>> scales = new HashMap<>(previous.assetScales());
            Map<String, Long> productScales =
                    new HashMap<>(scales.getOrDefault(productLine, Map.of()));
            event.assetScales()
                    .forEach((asset, scale) -> {
                        if (asset == null || asset.isBlank() || scale == null || scale <= 0)
                            throw new IllegalArgumentException(
                                    "invalid instrument event asset scale");
                        String key = asset.trim().toUpperCase(java.util.Locale.ROOT);
                        Long existing = productScales.putIfAbsent(key, scale);
                        if (existing != null && !existing.equals(scale))
                            throw new IllegalArgumentException(
                                    "existing asset scale cannot change: " + key);
                    });
            scales.put(productLine, Map.copyOf(productScales));
            State next =
                    new State(
                            Map.copyOf(current),
                            Map.copyOf(scales),
                            true,
                            java.util.Set.copyOf(initialized));
            if (state.compareAndSet(previous, next)) return true;
        }
    }

    public Optional<InstrumentResponse> current(ProductLine productLine, int instrumentId) {
        requireProductLine(productLine);
        if (instrumentId <= 0) throw new IllegalArgumentException("instrumentId must be positive");
        return Optional.ofNullable(
                state.get().current().get(new InstrumentKey(productLine, instrumentId)));
    }

    /** Metadata lookup for a displayed name; business state is keyed by permanent ID. */
    public Optional<InstrumentResponse> bySymbol(ProductLine productLine, String symbol) {
        requireProductLine(productLine);
        String name = normalize(symbol);
        return state.get().current().entrySet().stream()
                .filter(entry ->
                        entry.getKey().productLine() == productLine
                                && normalize(entry.getValue().symbol()).equals(name))
                .map(Map.Entry::getValue)
                .findFirst();
    }

    public Optional<InstrumentResponse> current(
            ProductLine productLine, int instrumentId, long expectedChangeId) {
        return current(productLine, instrumentId)
                .filter(value -> value.changeId() == expectedChangeId);
    }

    public List<InstrumentResponse> current(ProductLine productLine) {
        List<InstrumentResponse> result = new ArrayList<>();
        state.get()
                .current()
                .forEach((key, value) -> {
                    if (key.productLine() == productLine) {
                        result.add(value);
                    }
                });
        return result.stream()
                .sorted(java.util.Comparator.comparing(InstrumentResponse::symbol))
                .toList();
    }

    public boolean ready(ProductLine productLine) {
        return initialized(productLine) && !current(productLine).isEmpty();
    }

    public boolean initialized(ProductLine productLine) {
        State currentState = state.get();
        return currentState.ready() && currentState.initializedProductLines().contains(productLine);
    }

    public int size(ProductLine productLine) {
        return current(productLine).size();
    }

    public Optional<Long> scale(ProductLine productLine, String asset) {
        if (productLine == null || asset == null || asset.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(
                state.get()
                        .assetScales()
                        .getOrDefault(productLine, Map.of())
                        .get(asset.trim().toUpperCase(java.util.Locale.ROOT)));
    }

    private static InstrumentResponse newer(InstrumentResponse left, InstrumentResponse right) {
        if (right.lastChangeId() > left.lastChangeId()) {
            return right;
        }
        if (right.lastChangeId() < left.lastChangeId()) {
            return left;
        }
        return compare(right.updatedAt(), left.updatedAt()) > 0 ? right : left;
    }

    private static int compare(Instant left, Instant right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        return left.compareTo(right);
    }

    private static void requireProductLine(ProductLine productLine) {
        if (productLine == null) {
            throw new IllegalArgumentException("productLine is required");
        }
    }

    private static Map<String, Long> normalizeScales(Map<String, Long> scales) {
        if (scales == null || scales.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> normalized = new HashMap<>();
        scales.forEach((asset, scale) -> {
            if (asset != null && !asset.isBlank() && scale != null && scale > 0L) {
                normalized.put(asset.trim().toUpperCase(java.util.Locale.ROOT), scale);
            }
        });
        return Map.copyOf(normalized);
    }

    private static String normalize(String symbol) {
        return symbol == null ? "" : symbol.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private record State(
            Map<InstrumentKey, InstrumentResponse> current,
            Map<ProductLine, Map<String, Long>> assetScales,
            boolean ready,
            java.util.Set<ProductLine> initializedProductLines) {}

    private record InstrumentKey(ProductLine productLine, int instrumentId) {}
}
