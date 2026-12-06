package com.surprising.aeron.service.snapshot;

import static com.surprising.aeron.service.core.TradingCore.*;

import com.surprising.aeron.model.CoreOrderState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.matcher.*;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.experimental.Accessors;

/**
 * Owner 上的一致性快照流程：先建立屏障并收齐待撮合/待结算命令，再物化状态和哈希，捕获各 Matcher 原生模块，审计配对后同步编码并交出分段字节。线程与跨 Lane 读取权限沿用现有
 * Owner 边界。参数 owner：所属交易 Owner 运行时。
 */
@RequiredArgsConstructor
@Accessors(fluent = true, chain = false)
public final class CoreSnapshotLifecycle {
    final TradingCore owner;

    @Getter
    final AtomicReference<CompletionStage<OrderBookSnapshot>> inFlightMatcherSnapshot =
            new AtomicReference<>();

    @Getter SnapshotFence snapshotFence;
    @Setter long lastSnapshotId;

    public CompletionStage<OrderBookSnapshot> captureMatcherSnapshot(
            long snapshotId,
            long coreSequence,
            long businessStateHash,
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders) {
        try {
            int count = owner.matchingAdapter().topology().matchingEngineCount();
            var shards =
                    java.util.stream.IntStream.range(0, count)
                            .mapToObj(shardId ->
                                    owner.matchingAdapter()
                                            .captureShardSnapshot(
                                                    shardId,
                                                    snapshotId,
                                                    coreSequence,
                                                    activeOrders))
                            .toList();
            return java.util.concurrent.CompletableFuture.completedStage(
                    owner.matchingAdapter()
                            .finishShardedSnapshot(
                                    snapshotId, coreSequence, businessStateHash, state, shards));
        } catch (Throwable failure) {
            owner.matchingAdapter().discardSnapshot(snapshotId);
            return java.util.concurrent.CompletableFuture.failedStage(failure);
        }
    }

    public byte[] snapshot() {
        return snapshot(
                Math.max(
                        Math.addExact(lastSnapshotId, 1),
                        Math.max(1, Math.addExact(owner.appliedCommandCount(), 1))));
    }

    public byte[] snapshot(long snapshotId) {
        if (!owner.activated()) owner.activate();
        owner.assertHealthy();
        long deadlineNanos =
                Math.addExact(
                        System.nanoTime(),
                        java.util.concurrent.TimeUnit.SECONDS.toNanos(
                                owner.configuration().snapshotTimeoutSeconds()));
        beginSnapshot(snapshotId, deadlineNanos);
        while (true) {
            SectionedCoreSnapshotCodec.SectionedSnapshot snapshot =
                    pollSnapshotSections(0, 0, System.nanoTime());
            if (snapshot != null) return snapshot.toByteArray();
            java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    public void beginSnapshot(long snapshotId, long deadlineNanos) {
        if (!owner.activated()) owner.activate();
        owner.assertOwner();
        owner.assertHealthy();
        CoreGuards.rejectIf(snapshotId <= 0 || deadlineNanos <= 0, "invalid snapshot fence");
        if (owner.directCommand.active()
                || owner.commits.controlPending(owner.pendingMatching().firstSequence()))
            throw new TradingCore.SnapshotNotReadyException();
        if (snapshotFence != null) {
            if (snapshotFence.snapshotId == snapshotId) {
                snapshotFence.deadlineNanos = Math.min(snapshotFence.deadlineNanos, deadlineNanos);
                return;
            }
            throw new TradingCore.SnapshotNotReadyException();
        }
        if (inFlightMatcherSnapshot.get() != null)
            throw new TradingCore.SnapshotNotReadyException();
        snapshotFence = new SnapshotFence(snapshotId, deadlineNanos);
    }

    public SectionedCoreSnapshotCodec.SectionedSnapshot pollSnapshotSections(
            long clusterTimestamp, long clusterPosition, long nowNanos) {
        owner.assertOwner();
        owner.assertHealthy();
        SnapshotFence fence = snapshotFence;
        CoreGuards.rejectStateIf(fence == null, "snapshot fence is not active");
        if (Thread.currentThread().isInterrupted()) {
            releaseSnapshotFence();
            throw new IllegalStateException("snapshot fence interrupted");
        }
        if (nowNanos >= fence.deadlineNanos) {
            releaseSnapshotFence();
            throw new TradingCore.SnapshotFenceTimeoutException();
        }
        try {
            owner.matchingProgress.drainMatchingCompletions();
            while (!owner.pendingMatching().isEmpty()) {
                long sequence = owner.pendingMatching().firstSequence();
                OrderCommand pending = owner.pendingMatching().get(sequence);
                OrderMatchingResult result =
                        pending != null && pending.settlementEvent() != null
                                ? pending.matchingResult()
                                : pending.takeMatchingCompletion();
                if (result == null
                        && pending != null
                        && pending.settlementEvent() != null
                        && pending.settlementEvent().direct()
                        && pending.settlementEvent().ready())
                    result = pending.settlementEvent().directResult();
                if (result == null) return null;
                if (owner.commits.completeMatching(
                                sequence, result, clusterTimestamp, clusterPosition)
                        == null) return null;
                owner.matchingProgress.drainMatchingCompletions();
            }
            CoreGuards.rejectStateIf(
                    owner.pendingMatching().inFlight() != 0,
                    "snapshot fence contains unfinished lane or matcher work");
            CoreGuards.rejectStateIf(
                    owner.snapshotHasPendingCommands()
                            || owner.commits.publication.deferred()
                            || owner.commits.publication.dirty(),
                    "snapshot fence contains unfinished commands or patch work");
            if (owner.accountBook().hasUnfinishedSettlementRing()) return null;
            owner.accountBook().requireSnapshotFenceReady();
            if (fence.snapshotState == null) {
                fence.snapshotState = owner.tradingState();
                fence.feePolicies = owner.accountBook().feePoliciesSnapshot();
                fence.pendingTransfers = owner.accountBook().pendingTransfersSnapshot();
                long businessStateHash =
                        TradingCore.canonicalBusinessStateHash(
                                fence.snapshotState.businessStateHash(),
                                fence.feePolicies,
                                fence.pendingTransfers);
                fence.businessStateHash = businessStateHash;
            }
            if (fence.matcherSnapshot == null) {
                fence.coreSequence = owner.appliedCommandCount();
                CompletionStage<OrderBookSnapshot> matcherSnapshot =
                        captureMatcherSnapshot(
                                fence.snapshotId,
                                fence.coreSequence,
                                fence.businessStateHash,
                                fence.snapshotState,
                                fence.snapshotState.orders().values().stream()
                                        .filter(order ->
                                                order.status()
                                                        == com.surprising.aeron.model
                                                                .CoreStateModels.CoreOrderStatus
                                                                .OPEN)
                                        .toList());
                if (!inFlightMatcherSnapshot.compareAndSet(null, matcherSnapshot)) {
                    throw new TradingCore.SnapshotNotReadyException();
                }
                fence.matcherSnapshot = matcherSnapshot.toCompletableFuture();
                matcherSnapshot.whenComplete((ignored, failure) ->
                        inFlightMatcherSnapshot.compareAndSet(matcherSnapshot, null));
            }
            if (!fence.matcherSnapshot.isDone()) return null;
            OrderBookSnapshot matcherSnapshot = fence.matcherSnapshot.getNow(null);
            CoreGuards.rejectStateIf(
                    matcherSnapshot == null
                            || owner.appliedCommandCount() != fence.coreSequence
                            || !owner.pendingMatching().isEmpty(),
                    "snapshot fence state changed during capture");
            CoreSnapshotImage image =
                    SectionedCoreSnapshotWriter.capture(
                            owner,
                            matcherSnapshot,
                            fence.snapshotId,
                            fence.coreSequence,
                            clusterTimestamp,
                            clusterPosition,
                            fence.snapshotState,
                            fence.feePolicies,
                            fence.pendingTransfers,
                            fence.businessStateHash);
            SectionedCoreSnapshotCodec.SectionedSnapshot encoded =
                    SectionedCoreSnapshotWriter.encode(
                            image, owner.configuration().snapshot().maxBytes());
            lastSnapshotId = Math.max(lastSnapshotId, fence.snapshotId);
            snapshotFence = null;
            return encoded;
        } catch (RuntimeException failure) {
            releaseSnapshotFence();
            throw failure;
        }
    }

    public void releaseSnapshotFence() {
        snapshotFence = null;
    }

    /** Owner 持有的一次快照进度：记录编号、截止时间、首次物化状态、水位与 Matcher 捕获 Future。它不拥有独立线程，也不把账户或订单簿变成另一个可写权威。 */
    public static final class SnapshotFence {
        final long snapshotId;
        long deadlineNanos;
        long coreSequence = -1;
        @Getter TradingCoreState snapshotState;
        long businessStateHash;
        java.util.Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState>
                feePolicies;
        java.util.Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                pendingTransfers;
        CompletableFuture<OrderBookSnapshot> matcherSnapshot;

        SnapshotFence(long snapshotId, long deadlineNanos) {
            this.snapshotId = snapshotId;
            this.deadlineNanos = deadlineNanos;
        }
    }
}
