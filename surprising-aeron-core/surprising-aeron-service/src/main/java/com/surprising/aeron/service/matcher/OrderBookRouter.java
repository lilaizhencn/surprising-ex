package com.surprising.aeron.service.matcher;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.settlement.TradeSettlement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 单线程同步订单簿路由与执行器：直接在 Owner 线程按分片同步执行订单簿命令，无跨线程队列或后台线程。 */
@Accessors(fluent = true, chain = false)
public final class OrderBookRouter implements AutoCloseable {
    private final ShardPipeline[] shards;
    private final OrderCommandQueue.Pool contexts;
    private long completedShardMask;
    public OrderBookRouter(int shardCount, int capacityPerShard, OrderCommandQueue.Pool contexts) {
        CoreGuards.rejectIf(shardCount <= 0 || (shardCount & (shardCount - 1)) != 0, "matcher shard count must be a power of two");
        this.contexts = java.util.Objects.requireNonNull(contexts, "matching sequence contexts");
        shards = new ShardPipeline[shardCount];
        for (int shard = 0; shard < shardCount; shard++) {
            int shardId = shard;
            shards[shard] = new ShardPipeline(shard, capacityPerShard, () -> completedShardMask |= 1L << shardId);
        }
    }
    public void start(IntConsumer shardActivation) {
        for (int shardId = 0; shardId < shards.length; shardId++) {
            int currentShardId = shardId;
            shards[shardId].start(shardActivation == null ? null : () -> shardActivation.accept(currentShardId));
        }
    }
    public void submit(int shardId, long coreSequence, Supplier<?> command, TradeSettlement settlement) {
        CoreGuards.rejectIf(coreSequence <= 0 || command == null, "invalid matcher submission");
        ShardPipeline shard = shard(shardId);
        OrderCommand context = contexts.required(coreSequence);
        context.claimMatcherSubmission(shardId);
        try {
            if (settlement != null && settlement.direct()) {
                settlement.matcherCompletionRoute(context, shardId);
                shard.submit(coreSequence, command, settlement);
            } else shard.submit(coreSequence, command, settlement, context);
        } catch (RuntimeException failure) {
            if (context.submittedMatcherShard() == shardId) context.releaseMatcherSubmission(shardId);
            throw failure;
        }
    }
    public boolean hasMatchingCompletions() { return completedShardMask != 0; }
    public void drainMatchingCompletions() {
        long readyMask = completedShardMask;
        completedShardMask = 0;
        for (int shardId = 0; shardId < shards.length; shardId++) {
            if ((readyMask & (1L << shardId)) == 0) continue;
            ShardPipeline shard = shards[shardId];
            long sequence;
            while ((sequence = shard.completedMatchingSequence()) != 0) { if (shard.poll(sequence) == null) break; }
        }
    }
    public <T> CompletableFuture<T> readAtSubmissionFence(int shardId, Supplier<T> read) { return shard(shardId).readAtSubmissionFence(read); }
    public long submitControl(int shardId, Supplier<?> command) { return shard(shardId).submitControl(command); }
    public Object pollControl(int shardId, long token) { return shard(shardId).pollControl(token); }
    public <T> CompletableFuture<java.util.List<T>> readEachAsync(IntFunction<T> read) {
        var futures = new java.util.ArrayList<CompletableFuture<T>>(shards.length);
        for (int shardId = 0; shardId < shards.length; shardId++) {
            int current = shardId;
            futures.add(readAtSubmissionFence(shardId, () -> read.apply(current)));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> futures.stream().map(CompletableFuture::join).toList());
    }
    public int submissionDepth() { return 0; }
    public int completionDepth() {
        int depth = 0;
        for (ShardPipeline shard : shards) depth = Math.addExact(depth, shard.completionDepth());
        return depth;
    }
    public int capacity() { return Math.multiplyExact(shards.length, shards[0].capacity()); }
    public int submissionHighWaterMark() { return 0; }
    public int completionHighWaterMark() {
        int maximum = 0;
        for (ShardPipeline shard : shards) maximum = Math.max(maximum, shard.completionHighWaterMark());
        return maximum;
    }
    private ShardPipeline shard(int shardId) {
        CoreGuards.rejectIf(shardId < 0 || shardId >= shards.length, "matcher shard is outside configured topology");
        return shards[shardId];
    }
    public boolean workersStopped() { return true; }
    @Override public void close() { closeShards(null); }
    public void closeShards(IntConsumer action) {
        Throwable failure = null;
        for (int shardId = 0; shardId < shards.length; shardId++) {
            int currentShardId = shardId;
            try {
                shards[shardId].close(action == null ? null : () -> action.accept(currentShardId));
            } catch (RuntimeException | Error closeFailure) {
                if (failure == null) failure = closeFailure;
                else if (failure != closeFailure) failure.addSuppressed(closeFailure);
            }
        }
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
    }
    public static final class ShardPipeline implements AutoCloseable {
        private Slot[] slots;
        private final int requestedCapacity;
        private final int mask;
        private long submitted;
        private long consumed;
        private boolean accepting;
        private boolean started;
        @Getter private int completionHighWaterMark;
        private long controlSequence;
        private final int workerId;
        private final Runnable completionPublished;
        public ShardPipeline(int workerId, int requestedCapacity, Runnable completionPublished) {
            this.completionPublished = completionPublished;
            CoreGuards.rejectIf(requestedCapacity <= 0 || (requestedCapacity & (requestedCapacity - 1)) != 0, "matcher pipeline capacity must be a power of two");
            this.workerId = workerId;
            this.requestedCapacity = requestedCapacity;
            mask = requestedCapacity - 1;
        }
        public void start(Runnable action) {
            if (started) return;
            slots = new Slot[requestedCapacity];
            for (int index = 0; index < requestedCapacity; index++) slots[index] = new Slot();
            accepting = true;
            started = true;
            if (action != null) action.run();
        }
        public <T> CompletableFuture<T> readAtSubmissionFence(Supplier<T> read) {
            if (!accepting) return CompletableFuture.failedFuture(new RejectedExecutionException("matcher read mailbox unavailable"));
            try { return CompletableFuture.completedFuture(read.get()); }
            catch (RuntimeException | Error failure) { return CompletableFuture.failedFuture(failure); }
        }
        public void submit(long coreSequence, Supplier<?> command, TradeSettlement settlement) {
            CoreGuards.rejectIf(coreSequence <= 0 || command == null, "matcher pipeline command is invalid");
            executeInline(coreSequence, command, settlement, null);
        }
        void submit(long coreSequence, Supplier<?> command, TradeSettlement settlement, OrderCommand resultTarget) {
            CoreGuards.rejectIf(coreSequence <= 0 || resultTarget == null || settlement != null && settlement.direct(), "invalid command result target");
            executeInline(coreSequence, command, settlement, resultTarget);
        }
        public long submitControl(Supplier<?> command) {
            controlSequence = Math.incrementExact(controlSequence);
            long token = -controlSequence;
            executeInline(token, command, null, null);
            return token;
        }
        public Object pollControl(long token) { CoreGuards.rejectIf(token >= 0, "matcher control token must be negative"); return pollResult(token); }
        private void executeInline(long token, Supplier<?> command, TradeSettlement settlement, OrderCommand resultTarget) {
            CoreGuards.rejectIf(token == 0 || command == null, "matcher command is invalid");
            if (!accepting) throw new RejectedExecutionException("matcher pipeline is closed");
            boolean direct = settlement != null && settlement.direct();
            Object result = null;
            Throwable failure = null;
            try {
                if (direct) settlement.beginMatcherPublication();
                Object raw = command.get();
                result = token > 0 && raw instanceof OrderMatchingResult.Control matchingResult ? matchingResult.withCoreSequenceInPlace(token) : raw;
                CoreGuards.rejectStateIf(settlement != null && !settlement.resultPrepared(), "direct matcher did not publish its native result");
            } catch (Throwable problem) {
                if (settlement != null) settlement.failDirect(problem);
                failure = problem;
            } finally {
                if (direct) settlement.completeMatcherPublication();
            }
            if (direct && failure == null) return;
            if (resultTarget != null && failure == null) {
                resultTarget.publishMatcherResult(workerId, (OrderMatchingResult.Control) result);
            }
            if (submitted - consumed >= slots.length) throw new RejectedExecutionException("matcher pipeline is full");
            Slot slot = slots[(int) submitted & mask];
            slot.token = token;
            slot.command = command;
            slot.result = result;
            slot.failure = failure;
            submitted++;
            int depth = Math.toIntExact(submitted - consumed);
            if (depth > completionHighWaterMark) completionHighWaterMark = depth;
            if (completionPublished != null) completionPublished.run();
        }
        public OrderMatchingResult.Control poll(long expectedCoreSequence) {
            CoreGuards.rejectIf(expectedCoreSequence <= 0, "matcher sequence must be positive");
            Object result = pollResult(expectedCoreSequence);
            if (result == null) return null;
            if (result instanceof OrderMatchingResult.Control matchingResult) return matchingResult;
            throw new IllegalStateException("matcher pipeline returned an invalid matching result: " + result.getClass().getName());
        }
        public long completedMatchingSequence() {
            if (consumed >= submitted) return 0;
            Slot slot = slots[(int) consumed & mask];
            return slot.token > 0 ? slot.token : 0;
        }
        private Object pollResult(long expectedToken) {
            CoreGuards.rejectIf(expectedToken == 0, "matcher token must be non-zero");
            if (consumed >= submitted) return null;
            Slot slot = slots[(int) consumed & mask];
            if (slot.token != expectedToken) return null;
            CoreGuards.rejectStateIf(slot.command == null, "matcher completion publication gap");
            Object result = slot.result;
            Throwable failure = slot.failure;
            slot.clear();
            consumed++;
            if (failure != null) {
                if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException("matcher pipeline command failed", failure);
            }
            CoreGuards.rejectStateIf(result == null, "matcher pipeline returned no result");
            return result;
        }
        public int submissionDepth() { return 0; }
        public int completionDepth() { return Math.toIntExact(submitted - consumed); }
        public int submissionHighWaterMark() { return 0; }
        public int capacity() { return requestedCapacity; }
        public boolean workerStopped() { return true; }
        @Override public void close() { close(null); }
        public void close(Runnable action) {
            accepting = false;
            if (action != null) action.run();
        }
        private static final class Slot {
            private long token;
            private Supplier<?> command;
            private Object result;
            private Throwable failure;
            private void clear() {
                token = 0;
                command = null;
                result = null;
                failure = null;
            }
        }
    }
}
