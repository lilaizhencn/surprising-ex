package com.surprising.aeron.service.order;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreLiquidationState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.core.index.ActiveOrderIndex;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.matcher.OrderMatchingResult;
import com.surprising.aeron.service.settlement.*;
import com.surprising.aeron.support.collection.ImmutableLongArrayList;
import java.util.*;
import java.util.function.*;

public final class OrderMatchingFlow {
    private final TradingCore owner;

    public OrderMatchingFlow(TradingCore owner) {
        this.owner = java.util.Objects.requireNonNull(owner);
    }

    CoreResponse recordRejectedMatching(
            CoreMessage message,
            TradingCore.SourceKey sourceKey,
            CommandFingerprint fingerprint,
            CoreResultCode resultCode) {
        if (!owner.pendingMatching().isEmpty()) {
            long sequence = owner.nextAppliedSequence();
            OrderCommand pending =
                    owner.orderChecks()
                            .newPendingMatching(
                                    sequence,
                                    OrderCheckService.matchingOperation(
                                            message.header().messageType()),
                                    message,
                                    fingerprint,
                                    owner.decodeMatchingCommand(message));
            putPendingMatching(pending);
            pending.rejectMatching(resultCode);
            owner.pendingMatching().completeSubmission(sequence);
            owner.recordAppliedSequence(sequence, sourceKey, message.header().sourceSequence());
            return new CoreResponse(
                    ResponseStatus.OK,
                    ResponseStatus.OK,
                    CoreResultCode.MATCHING_PENDING,
                    sequence,
                    TradingCore.EMPTY_RESPONSE_DATA);
        }
        long sequence = owner.nextAppliedSequence();
        owner.recordAppliedSequence(sequence, sourceKey, message.header().sourceSequence());
        owner.commandResultLog()
                .storeOwnedResult(
                        message.header().commandIdMsb(),
                        message.header().commandIdLsb(),
                        fingerprint,
                        ResponseStatus.REJECTED,
                        resultCode,
                        sequence,
                        TradingCore.EMPTY_RESPONSE_DATA);
        return new CoreResponse(
                ResponseStatus.REJECTED,
                ResponseStatus.REJECTED,
                resultCode,
                sequence,
                TradingCore.EMPTY_RESPONSE_DATA);
    }

    public OrderCommand removePendingMatching(long sequence) {
        owner.orderChecks().releasePendingLifecycle(sequence);
        int shard = owner.pendingMatching().submissionShard(sequence);
        boolean releasesSubmissionHead =
                shard >= 0 && owner.pendingMatching().isSubmissionHead(sequence, shard);
        OrderCommand current = owner.pendingMatching().get(sequence);
        if (current != null) {
            if (current.replacementOrderCheck() != null) {
                CoreGuards.rejectStateIf(
                        !current.replacementOrderCheck().complete(),
                        "terminal command has incomplete replacement admission");
                owner.accountBook().releaseReplaceOrderCheck(current.takeReplaceOrderCheck());
            }
            CoreGuards.rejectStateIf(
                    current.placeOrderCheck() != null
                            && !current.placeOrderCheckOwnerCollected()
                            && !collectPlaceOrderCheckIfReady(current),
                    "terminal command has an incomplete place admission");
            current.committed();
            if (current.placeOrderCheck() != null && !current.placeOrderCheck().matcherConsumed()) {
                current.placeOrderCheck().cancelMatcherWait();
            }
            releasePlaceOrderCheckIfConsumed(current);
            CoreGuards.rejectStateIf(
                    current.placeOrderCheck() != null,
                    "terminal command still owns an unconsumed place admission");
        }
        OrderCommand removed = owner.pendingMatching().remove(sequence);
        if (releasesSubmissionHead) owner.matchingProgress.submissionHeadReleased(shard);
        owner.refreshCommittedCoreSequence();
        return removed;
    }

    public void commitMatchingSequence(long sequence) {
        CoreGuards.rejectStateIf(
                !owner.pendingMatching().contains(sequence)
                        || sequence <= owner.committedCoreSequence(),
                "matching sequence is not pending above the committed watermark");
    }

    void putPendingMatching(OrderCommand pending) {
        pending.clusterIndependent = owner.clusterPipelineOrderCheck();
        CoreGuards.rejectStateIf(
                owner.pendingMatching().size() >= owner.pendingMatching().capacity(),
                "matching pending capacity is exhausted");
        try {
            if (owner.clusterPipelineOrderCheck()
                    && owner.preparedRouteUserLaneBit() != 0
                    && owner.preparedRouteMatcherShard() >= 0) {
                pending.cachedMatcherShard(owner.preparedRouteMatcherShard());
            }
            owner.pendingMatching().put(pending);
            CoreMessageType type = pending.command().header().messageType();
            if (!TradingCore.isOrderBatchCommand(type)) {
                owner.pendingMatching()
                        .registerSubmission(pending.sequence(), matcherShard(pending));
            }
        } catch (RuntimeException failure) {
            if (owner.pendingMatching().remove(pending.sequence()) == null) {
                owner.pendingMatching().discardPrepared(pending.sequence());
            }
            throw failure;
        }
    }

    public int matcherShard(OrderCommand pending) {
        int cached = pending.cachedMatcherShard();
        if (cached >= 0) return cached;
        String instrumentId =
                pending.operation() == OrderCommand.Operation.LIQUIDATION
                                || pending.operation() == OrderCommand.Operation.LIQUIDATION_BATCH
                                || pending.operation() == OrderCommand.Operation.SETTLEMENT
                        ? owner.orderChecks().pendingLifecycleSymbol(pending)
                        : owner.orderChecks()
                                .matchingSymbol(pending.operation(), pending.decodedCommand());
        int shard =
                CoreGuards.isBlank(instrumentId)
                        ? 0
                        : owner.matchingAdapter().matcherShardId(instrumentId);
        pending.cachedMatcherShard(shard);
        return shard;
    }

    List<CancellationOrder> batchCancellationOrders(OrderCommand pending) {
        var command = pending.decodedCommand().liquidationBatch();
        List<CancellationOrder> orders = new ArrayList<>();
        int remaining = command.maxCancelOrders();
        for (int index = 0; index < command.actions().size(); index++) {
            if (remaining == 0) break;
            if (!pending.liquidationCheck().cancelsOrders(index)) continue;
            var action = command.actions().get(index);
            var liquidation = pending.liquidationCheck().liquidation(index);
            if (liquidation == null
                    || (liquidation.status() != CoreLiquidationState.Status.PLANNED
                            && liquidation.status() != CoreLiquidationState.Status.ORDERED))
                continue;
            ActiveOrderIndex.LifecycleOrderChunk chunk =
                    owner.activeOrderIndex()
                            .lifecycleOrders(
                                    liquidation.userId(),
                                    owner.identities().instrumentId(liquidation.symbolId()),
                                    action.cursorOrderId(),
                                    remaining);
            orders.addAll(chunk.orders());
            remaining -= chunk.orders().size();
        }
        return orders;
    }

    void submitMatching(OrderCommand pending) {
        boolean batchContinuation =
                pending.orderBatch != null
                        && pending.orderBatch.commitStarted()
                        && pending.orderBatch.nextIndex > 0
                        && pending.isMatchingSubmitted();
        if (pending.crossShardCancellationStarted
                || !batchContinuation
                        && owner.matchingProgress.submissionDeferred(pending.sequence())) return;
        if (!collectReplaceOrderCheckIfReady(pending)
                || hasPendingMatchingRejection(pending.sequence())) return;
        if (!collectLiquidationChecksIfReady(pending) || pending.hasMatchingRejection()) return;
        pending.prepareLaneResultTarget(owner.responseSlotPool());
        if (pending.orderBatch != null) {
            owner.batches().submitOrderBatchMatching(pending);
            if (pending.isMatchingSubmitted()
                    && owner.pendingMatching().submissionShard(pending.sequence()) >= 0
                    && owner.batches().remainingMatcherShardMask(pending.orderBatch) == 0)
                owner.matchingProgress.submissionCompleted(pending);
            return;
        }
        if (pending.operation() == OrderCommand.Operation.LIQUIDATION_BATCH
                && owner.matchingAdapter().topology().matchingEngineCount() > 1) {
            List<CancellationOrder> orders = batchCancellationOrders(pending);
            int shardId = singleMatcherShard(orders);
            if (shardId == -2) {
                owner.executeCrossShardCancellations(pending, orders);
                return;
            }
            owner.executeMatching(
                    shardId < 0 ? matcherShard(pending) : shardId,
                    pending.sequence(),
                    prepareControlCancellations(pending, orders),
                    null);
            pending.matchingSubmitted();
            owner.matchingProgress.submissionCompleted(pending);
            return;
        }
        var direct = owner.prepareForMatching(pending);
        var command = prepareMatchingCommand(pending, direct);
        java.util.function.Supplier<?> matcherSubmission = command;
        if (direct != null && pending.placeOrderCheck() != null) {
            matcherSubmission =
                    pending.gateOrderCheck(
                            owner,
                            pending.placeOrderCheck(),
                            matcherShard(pending),
                            direct,
                            matcherSubmission);
        }
        owner.executeMatching(matcherShard(pending), pending.sequence(), matcherSubmission, direct);
        pending.matchingSubmitted();
        if (pending.placeOrderCheck() != null) collectPlaceOrderCheckIfReady(pending);
        else owner.matchingProgress.submissionCompleted(pending);
    }

    int singleMatcherShard(List<CancellationOrder> orders) {
        int shardId = -1;
        for (var order : orders) {
            int orderShard = owner.matchingAdapter().topology().matcherShardId(order.symbolId());
            if (shardId == -1) shardId = orderShard;
            else if (shardId != orderShard) return -2;
        }
        return shardId;
    }

    int pendingSubmissionShard(OrderCommand pending) {
        PendingOrderBatch batch = pending.orderBatch;
        return batch == null
                ? matcherShard(pending)
                : owner.batches().orderBatchMatcherShard(batch);
    }

    public void publishMatchingCompletion(long sequence, OrderMatchingResult.Control result) {
        CoreGuards.rejectStateIf(
                result == null || result.nativeCoreSequence() != sequence,
                "synchronous matcher returned an invalid result");
        owner.pendingMatching().required(sequence).publishMatchingCompletion(result);
        owner.pendingMatching().progressChanged();
    }

    boolean collectReplaceOrderCheckIfReady(OrderCommand pending) {
        var event = pending.replacementOrderCheck();
        if (event == null || pending.matchingOrderCheck() != null || pending.hasMatchingRejection())
            return true;
        if (!event.complete()) {
            owner.accountBook().assertAccountLanesHealthy();
            return false;
        }
        RuntimeException rejection = event.rejection();
        try {
            if (rejection != null) throw rejection;
            var orderCheck = event.orderCheck();
            if (orderCheck.resolved().orderId() != orderCheck.originalOrderId())
                owner.requireOrderIdentityAvailable(orderCheck.userId(), orderCheck.command());
            pending.withOrderCheck(orderCheck);
            pending.withPreMatchingCancellations(
                    pending.replacementOrderCheck().closeCapacityCancellations());
        } catch (com.surprising.aeron.exception.CoreStateRejectedException
                | ArithmeticException
                | IllegalArgumentException failure) {
            pending.rejectMatching(
                    failure
                                    instanceof
                                    com.surprising.aeron.exception.CoreStateRejectedException
                                            rejected
                            ? CoreResultCode.fromRejectionCode(rejected.code())
                            : failure instanceof ArithmeticException
                                    ? CoreResultCode.ARITHMETIC_OVERFLOW
                                    : CoreResultCode.INVALID_COMMAND);
            owner.matchingProgress.submissionCompleted(pending);
        }
        return true;
    }

    private boolean collectLiquidationChecksIfReady(OrderCommand pending) {
        if (pending.operation() != OrderCommand.Operation.LIQUIDATION
                && pending.operation() != OrderCommand.Operation.LIQUIDATION_BATCH) return true;
        var check = pending.liquidationCheck();
        if (!check.prepared()) {
            if (pending.operation() == OrderCommand.Operation.LIQUIDATION)
                check.prepare(
                        pending.decodedCommand().liquidation(),
                        owner.accountBook(),
                        owner.identities());
            else
                check.prepare(
                        pending.decodedCommand().liquidationBatch(),
                        owner.accountBook(),
                        owner.identities());
        }
        try {
            if (!check.poll()) return false;
        } catch (CoreStateRejectedException rejection) {
            pending.rejectMatching(CoreResultCode.fromRejectionCode(rejection.code()));
            owner.matchingProgress.submissionCompleted(pending);
            return true;
        }
        if (pending.operation() == OrderCommand.Operation.LIQUIDATION) {
            try {
                check.executable(0);
            } catch (CoreStateRejectedException rejection) {
                pending.rejectMatching(CoreResultCode.fromRejectionCode(rejection.code()));
                owner.matchingProgress.submissionCompleted(pending);
            }
        }
        return true;
    }

    public boolean collectPlaceOrderCheckIfReady(OrderCommand pending) {
        if (pending == null || pending.placeOrderCheck() == null) return true;
        var orderCheck = pending.placeOrderCheck();
        if (!orderCheck.complete()) return false;
        RuntimeException rejection = orderCheck.rejection();
        if (!pending.placeOrderCheckOwnerCollected()) {
            if (rejection != null) {
                CoreResultCode resultCode =
                        rejection instanceof CoreStateRejectedException rejected
                                ? CoreResultCode.fromRejectionCode(rejected.code())
                                : rejection instanceof ArithmeticException
                                        ? CoreResultCode.ARITHMETIC_OVERFLOW
                                        : CoreResultCode.INVALID_COMMAND;
                pending.rejectMatching(resultCode);
            } else {
                ResolvedPlaceOrder admitted =
                        owner.accountBook().collectPlaceOrderCheck(orderCheck);
                if (owner.realtimeCapture() != null) pending.realtimeResolvedTakerOrder(admitted);
            }
            pending.markPlaceOrderCheckOwnerCollected();
        }
        completePlaceOrderCheckSubmission(pending);
        if (!pending.isMatchingSubmitted() && rejection != null && !orderCheck.matcherConsumed()) {
            orderCheck.cancelMatcherWait();
        }
        return true;
    }

    void releasePlaceOrderCheckIfConsumed(OrderCommand pending) {
        if (pending != null
                && pending.placeOrderCheckOwnerCollected()
                && pending.placeOrderCheck() != null
                && pending.placeOrderCheck().matcherConsumed()) {
            owner.accountBook().releasePlaceOrderCheck(pending.takePlaceOrderCheck());
        }
    }

    private void completePlaceOrderCheckSubmission(OrderCommand pending) {
        if (pending != null
                && pending.isMatchingSubmitted()
                && owner.pendingMatching().submissionShard(pending.sequence()) >= 0) {
            owner.matchingProgress.submissionCompleted(pending);
        }
    }

    public boolean hasPendingMatchingRejection(long sequence) {
        return owner.pendingMatching().claimed(sequence)
                && owner.pendingMatching().required(sequence).hasMatchingRejection();
    }

    Supplier<?> prepareMatchingCommand(
            OrderCommand pending, com.surprising.aeron.service.settlement.TradeSettlement direct) {
        if (isControlCommand(pending)) return prepareControlCancellations(pending);
        java.util.Objects.requireNonNull(
                direct, "trading command requires its direct settlement slot");
        pending.matcherPreCancellations(preMatchingCancellationOrders(pending));
        long userId = pending.command().header().userId();
        int shard = matcherShard(pending);
        return switch (pending.operation()) {
            case PLACE ->
                    pending.preparePlaceMatching(
                            owner,
                            shard,
                            userId,
                            java.util.Objects.requireNonNull(
                                            pending.placeOrderCheck(), "place admission receipt")
                                    .matchingOrder(),
                            direct);
            case CANCEL -> {
                var command = pending.decodedCommand().cancelOrder();
                var route =
                        java.util.Objects.requireNonNull(
                                owner.activeOrderIndex().activeOrderRoute(command.orderId()),
                                "admitted cancellation route");
                yield pending.prepareCancelMatching(
                        owner, shard, command.orderId(), userId, route.instrumentId(), direct);
            }
            case REPLACE, AMEND -> {
                var orderCheck = owner.requireMatchingOrderCheck(pending);
                yield pending.prepareReplaceMatching(
                        owner,
                        shard,
                        orderCheck.resolved().orderId(),
                        userId,
                        orderCheck.originalOrderId(),
                        orderCheck.command().instrumentId(),
                        orderCheck.resolved(),
                        direct);
            }
            case TRIGGER ->
                    pending.prepareAdmittedPlaceMatching(
                            owner,
                            shard,
                            userId,
                            java.util.Objects.requireNonNull(
                                    pending.triggerOrderCheckOrder(), "trigger admission receipt"),
                            direct);
            default ->
                    throw new IllegalStateException(
                            "unsupported trading operation " + pending.operation());
        };
    }

    private boolean isControlCommand(OrderCommand pending) {
        return pending.operation() == OrderCommand.Operation.LIQUIDATION
                || pending.operation() == OrderCommand.Operation.LIQUIDATION_BATCH
                || pending.operation() == OrderCommand.Operation.SETTLEMENT;
    }

    private Supplier<?> prepareControlCancellations(OrderCommand pending) {
        List<CancellationOrder> orders;
        switch (pending.operation()) {
            case LIQUIDATION -> {
                var command = pending.decodedCommand().liquidation();
                var liquidation = pending.liquidationCheck().liquidation(0);
                orders =
                        liquidation == null || !pending.liquidationCheck().executable(0)
                                ? List.of()
                                : owner.activeOrderIndex()
                                        .lifecycleOrders(
                                                liquidation.userId(),
                                                owner.identities()
                                                        .instrumentId(liquidation.symbolId()),
                                                command.cursorOrderId(),
                                                command.maxOrders())
                                        .orders();
            }
            case LIQUIDATION_BATCH -> orders = batchCancellationOrders(pending);
            case SETTLEMENT -> {
                var command = pending.decodedCommand().settlement();
                var progress = owner.lifecycleProgress(command.instrumentId());
                orders =
                        progress != null && progress.ordersComplete()
                                ? List.of()
                                : owner.activeOrderIndex()
                                        .lifecycleOrders(
                                                0,
                                                command.instrumentId(),
                                                command.cursorOrderId(),
                                                command.maxOrders())
                                        .orders();
            }
            default -> throw new IllegalStateException("unsupported cancellation control");
        }
        return prepareControlCancellations(pending, orders);
    }

    private Supplier<?> prepareControlCancellations(
            OrderCommand pending, List<CancellationOrder> orders) {
        var prefix = preMatchingCancellationOrders(pending);
        if (!prefix.isEmpty()) {
            var combined = new ArrayList<CancellationOrder>(prefix.size() + orders.size());
            combined.addAll(prefix);
            combined.addAll(orders);
            orders = combined;
        }
        return pending.prepareControlMatching(owner, orders);
    }

    List<CancellationOrder> preMatchingCancellationOrders(OrderCommand pending) {
        List<Long> orderIds = pending.preMatchingCancellationOrderIds();
        if (orderIds.isEmpty()) return List.of();
        ArrayList<CancellationOrder> orders = new ArrayList<>(orderIds.size());
        for (long orderId : orderIds) {
            var order = owner.activeOrderIndex().activeOrderRoute(orderId);
            if (order != null)
                orders.add(
                        new CancellationOrder(
                                order.orderId(), order.userId(), order.instrumentId()));
        }
        return orders.isEmpty() ? List.of() : orders;
    }

    public static final class Progress {
        private final TradingCore owner;
        private long readyShardMask;
        private long nextHealthCheckNs = System.nanoTime();

        public Progress(TradingCore owner) {
            this.owner = java.util.Objects.requireNonNull(owner);
        }

        void submissionHeadReleased(int shard) {
            if (shard >= 0) readyShardMask |= 1L << shard;
        }

        void batchCompleted() {
            for (int shard = 0;
                    shard < owner.matchingAdapter().topology().matchingEngineCount();
                    shard++) {
                if (owner.pendingMatching().submissionHead(shard) != null)
                    readyShardMask |= 1L << shard;
            }
        }

        boolean submissionDeferred(long sequence) {
            OrderCommand pending = owner.pendingMatching().get(sequence);
            if (pending != null) {
                int shardId = owner.matchingFlow.pendingSubmissionShard(pending);
                if (!owner.pendingMatching().isSubmissionHead(sequence, shardId)) return true;
            }
            if (!owner.batches().hasPendingBatches()
                    || sequence <= owner.batches().firstBatch().sequence) return false;
            return pending == null
                    || !pending.clusterIndependent
                    || (owner.batches().remainingMatcherShardMask(owner.batches().firstBatch())
                                    & (1L << owner.matchingFlow.pendingSubmissionShard(pending)))
                            != 0;
        }

        public void submissionCompleted(OrderCommand pending) {
            owner.pendingMatching().progressChanged();
            int shard = owner.matchingFlow.pendingSubmissionShard(pending);
            owner.pendingMatching().completeSubmission(pending.sequence());
            // 提交头释放后立即提示同分片后继，避免普通下单后的撤单或控制项还在等一个不会再来的 Lane 通知。
            if (pending.orderBatch != null
                    || owner.pendingMatching().submissionHead(shard) != null
                    || owner.pendingMatching().hasDeferred()) {
                readyShardMask |= 1L << shard;
            }
        }

        public void markShardReady(int shard) {
            readyShardMask |= 1L << shard;
        }

        public void progressPlaceBatchOrderChecks() {
            if (readyShardMask == 0 && hasDeferredMatchingSubmission()) {
                OrderCommand head =
                        owner.pendingMatching().get(owner.pendingMatching().firstSequence());
                readyShardMask |= 1L << owner.matchingFlow.pendingSubmissionShard(head);
            }
            long readyShards = readyShardMask;
            while (readyShards != 0) {
                int shard = Long.numberOfTrailingZeros(readyShards);
                long shardBit = 1L << shard;
                readyShards &= ~shardBit;
                while ((readyShardMask & shardBit) != 0) {
                    OrderCommand pending = owner.pendingMatching().submissionHead(shard);
                    if (pending == null) {
                        readyShardMask &= ~shardBit;
                        break;
                    }
                    var orderCheck = pending.placeOrderCheck();
                    PendingOrderBatch orderBatch = pending.orderBatch;
                    PlaceBatchCheckEvent batchOrderCheck =
                            orderBatch == null ? null : orderBatch.placeBatchOrderCheckEvent;
                    if (pending != null && pending.hasMatchingRejection()) {
                        readyShardMask &= ~shardBit;
                        break;
                    }
                    if (orderCheck == null && batchOrderCheck == null) {
                        if (orderBatch != null
                                && pending.clusterIndependent
                                && orderBatch.kind == OrderBatchKind.CANCEL
                                && orderBatch.activated()
                                && !pending.isMatchingSubmitted()) {
                            owner.matchingFlow.submitMatching(pending);
                        }
                        // 顺序批次自己的项游标仍归批次执行器，不能在这里重复提交。
                        if (orderBatch == null
                                && !pending.isMatchingSubmitted()
                                && !pending.deferredMatching()) {
                            owner.matchingFlow.submitMatching(pending);
                            if (pending.isMatchingSubmitted()) continue;
                        }
                        readyShardMask &= ~shardBit;
                        break;
                    }
                    if (batchOrderCheck != null) {
                        if (!batchOrderCheck.complete()) {
                            // 就绪位只是合并提示，事件未完成时保留，避免同分片较晚通知合并后被清掉。
                            break;
                        }
                        RuntimeException rejection = batchOrderCheck.rejection();
                        if (rejection != null) {
                            owner.accountBook().discardPlaceBatchOrderCheck(batchOrderCheck);
                            owner.accountBook().releasePlaceBatchOrderCheck(batchOrderCheck);
                            orderBatch.placeBatchOrderCheckEvent = null;
                            owner.batches().unregisterPipelinedBatchSymbols(orderBatch);
                            orderBatch.clearPreparedDecisionCache();
                            orderBatch.pipelined = false;
                            orderBatch.sequentialOrderCheck = true;
                            // 只有一项时，Lane 已校验并回滚，无需重做部分批次准入。
                            if (orderBatch.items.size() == 1
                                    && (rejection instanceof CoreStateRejectedException
                                            || rejection instanceof ArithmeticException
                                            || rejection instanceof IllegalArgumentException)) {
                                CoreResultCode code =
                                        rejection
                                                        instanceof
                                                        CoreStateRejectedException stateRejection
                                                ? CoreResultCode.fromRejectionCode(
                                                        stateRejection.code())
                                                : rejection instanceof ArithmeticException
                                                        ? CoreResultCode.ARITHMETIC_OVERFLOW
                                                        : CoreResultCode.INVALID_COMMAND;
                                owner.batches()
                                        .appendOrderBatchResult(
                                                orderBatch.items.getFirst(),
                                                ResponseStatus.REJECTED,
                                                code);
                                orderBatch.nextIndex = 1;
                            }
                            readyShardMask &= ~shardBit;
                            if (orderBatch.commitStarted()) {
                                owner.restoreMatchingCommitContext(pending);
                                try {
                                    owner.batches()
                                            .startOrderBatchItem(
                                                    orderBatch,
                                                    pending,
                                                    orderBatch.clusterTimestamp,
                                                    orderBatch.clusterPosition,
                                                    true);
                                } finally {
                                    owner.clearFactContext();
                                }
                            } else {
                                orderBatch.activated(false);
                                submitDeferredMatchingAfterBatch();
                            }
                            break;
                        }
                        if (!orderBatch.orderCheckCollected()) {
                            owner.accountBook().registerPlaceBatchOrderCheck(batchOrderCheck);
                            orderBatch.orderCheckCollected(true);
                        }
                        if (!pending.isMatchingSubmitted()) {
                            owner.batches().submitPipelinedPlaceBatch(pending, orderBatch);
                            pending.matchingSubmitted();
                            if (owner.batches().remainingMatcherShardMask(orderBatch) == 0)
                                submissionCompleted(pending);
                        }
                        if (owner.pendingMatching().isSubmissionHead(pending.sequence(), shard)) {
                            readyShardMask &= ~shardBit;
                            break;
                        }
                        continue;
                    }
                    if (!pending.isMatchingSubmitted()) {
                        owner.matchingFlow.submitMatching(pending);
                        if (pending.isMatchingSubmitted()) continue;
                    }
                    readyShardMask &= ~shardBit;
                    break;
                }
            }
        }

        public void submitDeferredMatchingAfterBatch() {
            while (!owner.pendingMatching().isEmpty()) {
                PendingOrderBatch batch = owner.batches().firstBatch();
                OrderCommand deferredPending = owner.pendingMatching().firstDeferred();
                Long deferredSequence = deferredPending == null ? null : deferredPending.sequence();
                OrderCommand pending;
                if (deferredSequence != null
                        && (batch == null || deferredSequence < batch.sequence)) {
                    pending = owner.pendingMatching().get(deferredSequence);
                    batch = null;
                } else if (batch != null && !batch.activated()) {
                    pending = owner.pendingMatching().get(batch.sequence);
                } else return;
                if (batch != null && !batch.activated()) {
                    if (owner.batches().tryActivatePipelinedOrderBatch(batch, pending)) continue;
                    // 顺序准入共用当前回滚/提交边界，前序命令尚能发布该边界时不能启动。
                    if (owner.pendingMatching().firstSequence() != batch.sequence) return;
                    owner.batches().activateOrderBatch(batch, pending, true);
                    return;
                }
                if (pending != null && pending.deferredMatching()) {
                    CoreResponse response =
                            owner.orderChecks()
                                    .prepareMatching(
                                            pending.command(),
                                            pending.deferredClusterTimestamp(),
                                            pending.deferredClusterPosition(),
                                            pending.deferredSourceKey(),
                                            pending.operation(),
                                            pending.fingerprint(),
                                            pending);
                    if (response == null) return;
                    if (response.status() == ResponseStatus.REJECTED) continue;
                    continue;
                }
            }
        }

        public boolean hasDrainWork() {
            return readyShardMask != 0 || hasLocalMatchingWork();
        }

        public void drainMatchingCompletions() {
            if (readyShardMask != 0 || hasDeferredMatchingSubmission()) {
                progressPlaceBatchOrderChecks();
            }
        }

        public boolean hasLocalMatchingWork() {
            if (readyShardMask != 0 || owner.commits.hasFinancialDispatchWork()) return true;
            OrderCommand head =
                    owner.pendingMatching().get(owner.pendingMatching().firstSequence());
            PendingOrderBatch batch = head == null ? null : head.orderBatch;
            // 交接和最终元数据提交可能没有新的结算通知，仍要推进这些有界 Owner 续步。
            return batch != null
                            && (!batch.activated()
                                    || batch.laneCommitEvent != null
                                    || batch.itemOrderCheck != null)
                    || head != null
                            && !head.isMatchingSubmitted()
                            && head.placeOrderCheck() == null
                            && !head.deferredMatching()
                    || head != null && owner.commits.matchingCommitReady(head);
        }

        private boolean hasDeferredMatchingSubmission() {
            OrderCommand head =
                    owner.pendingMatching().get(owner.pendingMatching().firstSequence());
            return head != null
                    && !head.hasMatchingRejection()
                    && !head.isMatchingSubmitted()
                    && !head.deferredMatching()
                    && head.orderBatch == null;
        }

        public boolean hasNotifications() {
            return hasNotifications(System.nanoTime());
        }

        public boolean hasNotifications(long now) {
            if (now - nextHealthCheckNs >= 0) {
                owner.assertHealthy();
                nextHealthCheckNs = now + 1_000_000L;
            }
            return readyShardMask != 0;
        }
    }
}

final class ControlMatchCallback implements Supplier<Object> {
    private final OrderCommand slot;
    private TradingCore owner;
    private List<CancellationOrder> orders;

    ControlMatchCallback(OrderCommand slot) {
        this.slot = Objects.requireNonNull(slot);
    }

    void prepare(TradingCore owner, List<CancellationOrder> orders) {
        this.owner = Objects.requireNonNull(owner);
        this.orders = Objects.requireNonNull(orders);
    }

    void clear() {
        owner = null;
        orders = null;
    }

    @Override
    public Object get() {
        return owner.matchingAdapter()
                .cancelControlOrders(
                        slot.coreSequence,
                        slot.command().header().commandId(),
                        slot.command().header().submittedAtEpochMillis(),
                        orders);
    }
}

final class AfterCheckMatchCallback implements Supplier<Object> {
    private final OrderCommand slot;
    private TradingCore owner;
    private PlaceOrderCheckEvent orderCheck;
    private int matcherShard;
    private TradeSettlement settlement;
    private Supplier<?> original;

    AfterCheckMatchCallback(OrderCommand slot) {
        this.slot = Objects.requireNonNull(slot);
    }

    void prepare(
            TradingCore owner,
            PlaceOrderCheckEvent orderCheck,
            int matcherShard,
            TradeSettlement settlement,
            Supplier<?> original) {
        this.owner = Objects.requireNonNull(owner);
        this.orderCheck = Objects.requireNonNull(orderCheck);
        this.matcherShard = matcherShard;
        this.settlement = Objects.requireNonNull(settlement);
        this.original = Objects.requireNonNull(original);
    }

    void clear() {
        owner = null;
        orderCheck = null;
        matcherShard = 0;
        settlement = null;
        original = null;
    }

    @Override
    public Object get() {
        orderCheck.awaitMatcherReceipt(settlement);
        if (!settlement.orderCheckAccepted()) {
            var place = slot.decodedCommand().placeOrder();
            owner.matchingAdapter()
                    .rejectedPlaceDirect(
                            matcherShard,
                            slot.coreSequence,
                            slot.command().header().commandId(),
                            place.orderId(),
                            slot.command().header().submittedAtEpochMillis(),
                            settlement.orderCheckResultCode(),
                            settlement);
            return settlement;
        }
        var cancellations = settlement.orderCheckCancellations();
        var place = slot.decodedCommand().placeOrder();
        for (int index = 0; index < cancellations.size(); index++) {
            long orderId =
                    cancellations instanceof ImmutableLongArrayList primitive
                            ? primitive.valueAt(index)
                            : cancellations.get(index);
            var result =
                    owner.matchingAdapter()
                            .cancelDirectPrefix(
                                    slot.command().header().submittedAtEpochMillis(),
                                    slot.command().header().userId(),
                                    orderId,
                                    orderCheck.matchingOrder().instrument().instrumentIdValue());
            if (result.resultCode()
                    == exchange.core2.core.common.cmd.CommandResultCode.MATCHING_UNKNOWN_ORDER_ID) {
                continue;
            }
            if (result.resultCode() == exchange.core2.core.common.cmd.CommandResultCode.SUCCESS
                    || result.resultCode()
                            == exchange.core2.core.common.cmd.CommandResultCode.ACCEPTED) {
                settlement.recordDirectPreCancellation(orderId);
            } else {
                return owner.matchingAdapter()
                        .publishDirectPrefixFailure(
                                matcherShard,
                                slot.coreSequence,
                                slot.command().header().commandId(),
                                place.orderId(),
                                result,
                                settlement);
            }
        }
        return original.get();
    }
}

final class OrderMatchCallback implements Supplier<Object> {
    private enum Action {
        PLACE,
        CANCEL,
        REPLACE
    }

    private final OrderCommand slot;
    private TradingCore owner;
    private Action action;
    private int matcherShard;
    private long userId;
    private long orderId;
    private long originalOrderId;
    private int permanentSymbolId;
    private ResolvedPlaceOrder resolvedOrder;
    private Order admittedOrder;
    private TradeSettlement direct;

    OrderMatchCallback(OrderCommand slot) {
        this.slot = Objects.requireNonNull(slot);
    }

    void preparePlace(
            TradingCore owner,
            int matcherShard,
            long userId,
            ResolvedPlaceOrder resolvedOrder,
            Order admittedOrder,
            TradeSettlement direct) {
        CoreGuards.rejectIf(
                (resolvedOrder == null) == (admittedOrder == null),
                "exactly one admitted PLACE order representation is required");
        this.owner = Objects.requireNonNull(owner);
        this.action = Action.PLACE;
        this.matcherShard = matcherShard;
        this.userId = userId;
        this.resolvedOrder = resolvedOrder;
        this.admittedOrder = admittedOrder;
        this.direct = Objects.requireNonNull(direct, "direct settlement");
    }

    void prepareCancel(
            TradingCore owner,
            int matcherShard,
            long orderId,
            long userId,
            String instrumentId,
            TradeSettlement direct) {
        this.owner = Objects.requireNonNull(owner);
        this.action = Action.CANCEL;
        this.matcherShard = matcherShard;
        this.orderId = orderId;
        this.userId = userId;
        this.permanentSymbolId = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        this.direct = Objects.requireNonNull(direct, "direct settlement");
    }

    void prepareReplace(
            TradingCore owner,
            int matcherShard,
            long orderId,
            long userId,
            long originalOrderId,
            String instrumentId,
            ResolvedPlaceOrder replacement,
            TradeSettlement direct) {
        this.owner = Objects.requireNonNull(owner);
        this.action = Action.REPLACE;
        this.matcherShard = matcherShard;
        this.orderId = orderId;
        this.userId = userId;
        this.originalOrderId = originalOrderId;
        this.permanentSymbolId = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        this.resolvedOrder = Objects.requireNonNull(replacement);
        this.direct = Objects.requireNonNull(direct);
    }

    void clear() {
        owner = null;
        action = null;
        matcherShard = 0;
        userId = 0;
        orderId = 0;
        originalOrderId = 0;
        permanentSymbolId = 0;
        resolvedOrder = null;
        admittedOrder = null;
        direct = null;
    }

    @Override
    public Object get() {
        CoreGuards.rejectStateIf(action == null, "matching task is not prepared");
        long logicalOrderId =
                action == Action.PLACE
                        ? admittedOrder != null ? admittedOrder.orderId() : resolvedOrder.orderId()
                        : orderId;
        var failure =
                slot.applyMatcherPreCancellations(owner, matcherShard, logicalOrderId, direct);
        if (failure != null) return failure;
        long msb = slot.command().header().commandIdMsb();
        long lsb = slot.command().header().commandIdLsb();
        return switch (action) {
            case PLACE ->
                    admittedOrder != null
                            ? owner.matchingAdapter()
                                    .placeAdmittedDirect(
                                            matcherShard,
                                            slot.coreSequence,
                                            msb,
                                            lsb,
                                            slot.command().header().submittedAtEpochMillis(),
                                            userId,
                                            admittedOrder,
                                            direct)
                            : owner.matchingAdapter()
                                    .placeDirect(
                                            matcherShard,
                                            slot.coreSequence,
                                            msb,
                                            lsb,
                                            slot.command().header().submittedAtEpochMillis(),
                                            userId,
                                            resolvedOrder,
                                            direct);
            case CANCEL ->
                    owner.matchingAdapter()
                            .cancelDirect(
                                    matcherShard,
                                    slot.coreSequence,
                                    msb,
                                    lsb,
                                    orderId,
                                    slot.command().header().submittedAtEpochMillis(),
                                    userId,
                                    permanentSymbolId,
                                    direct);
            case REPLACE ->
                    owner.matchingAdapter()
                            .replaceDirect(
                                    matcherShard,
                                    slot.coreSequence,
                                    msb,
                                    lsb,
                                    orderId,
                                    slot.command().header().submittedAtEpochMillis(),
                                    userId,
                                    originalOrderId,
                                    permanentSymbolId,
                                    resolvedOrder,
                                    direct);
        };
    }
}

final class SettlementCallback implements BooleanSupplier {
    private OrderCommitService coordinator;
    private com.surprising.aeron.service.settlement.ContractExpirySettlementService.SettlementWork
            work;

    void prepare(
            OrderCommitService coordinator,
            com.surprising.aeron.service.settlement.ContractExpirySettlementService.SettlementWork
                    work) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.work = Objects.requireNonNull(work);
    }

    void clear() {
        coordinator = null;
        work = null;
    }

    @Override
    public boolean getAsBoolean() {
        if (!work.poll()) return false;
        coordinator.owner().resultBuilder.beginChangedUsers();
        for (long user : work.selectedUsers())
            coordinator.owner().resultBuilder.addChangedUser(user);
        coordinator.owner().resultBuilder.commandSettlementProgress = work.result();
        coordinator.publication.request();
        return true;
    }
}

final class LiquidationCallback implements BooleanSupplier {
    private OrderCommitService coordinator;
    private com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork work;
    private com.surprising.aeron.protocol.CoreProtocolModels.CoreLiquidationProgressView progress;

    void prepare(
            OrderCommitService coordinator,
            com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork work,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreLiquidationProgressView progress) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.work = Objects.requireNonNull(work);
        this.progress = Objects.requireNonNull(progress);
    }

    void clear() {
        coordinator = null;
        work = null;
        progress = null;
    }

    @Override
    public boolean getAsBoolean() {
        if (!work.getAsBoolean()) return false;
        coordinator.owner().resultBuilder.commandLiquidationProgress = progress;
        coordinator.publication.request();
        return true;
    }
}
