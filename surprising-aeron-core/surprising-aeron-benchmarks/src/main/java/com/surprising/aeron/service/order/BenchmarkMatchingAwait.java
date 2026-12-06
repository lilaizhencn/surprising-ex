package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.TradingCore;

/** 独立基准边界等待适配器，不进入生产服务包。 */
public final class BenchmarkMatchingAwait {
    public static com.surprising.aeron.service.matcher.OrderMatchingResult awaitMatchingResult(
            TradingCore state, long sequence) {
        return awaitMatchingResult(
                state, sequence, TradingCore.Limits.MATCHING_AWAIT_TIMEOUT_NANOS);
    }

    public static com.surprising.aeron.service.matcher.OrderMatchingResult awaitMatchingResult(
            TradingCore state, long sequence, long timeoutNanos) {
        if (state.fatalFailure() != null) return null;
        if (timeoutNanos <= 0) return null;
        long deadline = System.nanoTime() + timeoutNanos;
        OrderCommand pending = state.pendingMatching().get(sequence);
        while (pending != null
                && placeOrderCheckOutstanding(pending)
                && !state.matchingFlow.hasPendingMatchingRejection(sequence)
                && System.nanoTime() < deadline) {
            state.matchingProgress.progressPlaceBatchOrderChecks();
            if (placeOrderCheckOutstanding(pending)) Thread.onSpinWait();
        }
        if (state.matchingFlow.hasPendingMatchingRejection(sequence)) return null;
        int idle = 0;
        while (state.pendingMatching().contains(sequence) && System.nanoTime() < deadline) {
            state.matchingProgress.drainMatchingCompletions();
            if (state.matchingFlow.hasPendingMatchingRejection(sequence)) return null;
            var result = BenchmarkMatchingAwait.takeMatchingResult(state, sequence);
            if (result != null) return result;
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) break;
            if (idle++ < 1_024) {
                Thread.onSpinWait();
            } else {
                java.util.concurrent.locks.LockSupport.parkNanos(
                        state, Math.min(remainingNanos, 1_000L));
                CoreGuards.rejectStateIf(
                        Thread.currentThread().isInterrupted(),
                        "matching completion wait was interrupted");
            }
        }
        return null;
    }

    public static com.surprising.aeron.service.matcher.OrderMatchingResult takeMatchingResult(
            TradingCore owner, long sequence) {
        if (owner.fatalFailure() != null) return null;
        OrderCommand pending = owner.pendingMatching().get(sequence);
        if (pending == null) return null;
        if (pending.matchingResult() != null) return pending.matchingResult();
        var direct = pending.settlementEvent();
        if (direct == null && pending.orderBatch != null) {
            direct =
                    pending.orderBatch.itemSettlementEvent != null
                            ? pending.orderBatch.itemSettlementEvent
                            : pending.orderBatch.settlementEvent;
        }
        if (direct != null && direct.direct()) return direct.ready() ? direct.directResult() : null;
        return pending.takeMatchingCompletion();
    }

    private static boolean placeOrderCheckOutstanding(OrderCommand pending) {
        var batch = pending.orderBatch;
        return batch != null
                && batch.placeBatchOrderCheckEvent != null
                && !pending.isMatchingSubmitted();
    }
}
