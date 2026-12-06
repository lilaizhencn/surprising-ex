package com.surprising.aeron.benchmarks.workload;

import java.util.concurrent.CompletableFuture;
import java.util.function.LongFunction;

/**
 * Shares only an in-progress update for a instrumentId; completed updates expire by source
 * timestamp.
 */
public final class ClusterMarkPriceGate {
    private CompletableFuture<Void> pending;
    private long publishedMillis;

    public synchronized CompletableFuture<Void> refresh(
            long now, LongFunction<CompletableFuture<Void>> publish) {
        if (pending != null && !pending.isDone()) return pending;
        if (publishedMillis != 0 && now >= publishedMillis && now - publishedMillis < 1_000) {
            return CompletableFuture.completedFuture(null);
        }
        pending = publish.apply(now).thenRun(() -> published(now));
        return pending;
    }

    private synchronized void published(long timestamp) {
        publishedMillis = timestamp;
    }
}
