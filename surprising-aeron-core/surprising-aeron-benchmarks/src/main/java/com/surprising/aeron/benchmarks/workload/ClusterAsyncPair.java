package com.surprising.aeron.benchmarks.workload;

import com.surprising.aeron.protocol.CoreResponse;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;

/**
 * One window slot: price prerequisite, maker terminal, then taker terminal. Never blocks a
 * callback.
 */
public final class ClusterAsyncPair {
    private ClusterAsyncPair() {}

    public static CompletableFuture<Void> independent(
            CompletableFuture<Void> price,
            Supplier<CompletableFuture<CoreResponse>> submit,
            BiConsumer<CoreResponse, Long> terminal,
            LongSupplier nanoTime) {
        return price.thenCompose(ignored -> timed(submit, terminal, nanoTime));
    }

    public static CompletableFuture<Void> start(
            CompletableFuture<Void> price,
            Supplier<CompletableFuture<CoreResponse>> maker,
            Supplier<CompletableFuture<CoreResponse>> taker,
            BiConsumer<CoreResponse, Long> makerTerminal,
            BiConsumer<CoreResponse, Long> takerTerminal,
            LongSupplier nanoTime) {
        return price.thenCompose(ignored -> timed(maker, makerTerminal, nanoTime))
                .thenCompose(ignored -> timed(taker, takerTerminal, nanoTime));
    }

    private static CompletableFuture<Void> timed(
            Supplier<CompletableFuture<CoreResponse>> submit,
            BiConsumer<CoreResponse, Long> terminal,
            LongSupplier nanoTime) {
        long started = nanoTime.getAsLong();
        return submit.get()
                .thenAccept(response ->
                        terminal.accept(response, Math.max(1, nanoTime.getAsLong() - started)));
    }
}
