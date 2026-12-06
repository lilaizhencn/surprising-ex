package com.surprising.aeron.service.settlement;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.treasury.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

/** 下单步骤 4.2–4.6 的可复用结算事件；ready 还等待发布方交出租约，清理前须交出 changes。 */
@NoArgsConstructor
@Accessors(fluent = true, chain = false)
public final class TradeSettlement
        implements AccountLaneCommand, com.surprising.aeron.service.matcher.OrderMatchingResult {
    /** 原 Matcher 传输占用的释放边界，事件复用现有上下文回调，不新增逐命令任务或状态副本。 */
    public interface MatcherCompletionRoute {
        void releaseMatcherSubmission(int matcherShard);
    }

    private static final SystemFundsChange EMPTY_TREASURY_DELTA = new SystemFundsChange(1);
    @Getter private long commitSequence;
    @Getter private long requiredLaneMask;
    @Getter private AccountBook accountBook;
    @Getter private IdIndex identities;
    private SystemFundsChange[] touchedLaneSystemFundsChanges;
    private TradeSettlementChanges changes;
    private boolean systemFundsTrades;
    private long completedLanesMask;
    private SystemFundsSettlement systemFundsSettlement;
    private BatchStorage batchStorage;
    private boolean directPublished;
    @Getter private long routedLaneMask;
    private final ExecutionState state = new ExecutionState();

    static final class ExecutionState {
        long commitTimestamp;
        long commitClusterPosition;
        boolean collected;
        long observedCompletedLaneMask;
        boolean ownerObservedComplete;
        int batchPlanCount;
        boolean cancellation;
        long cancellationUserId;
        com.surprising.aeron.service.order.ReplaceOrderCheck replacement;
        int replacementAssetId;
        com.surprising.aeron.model.CoreTriggerOrderState sourceTrigger;
        long triggeredAt;
        long directCoreSequence;
        boolean dispatched;
        long queuedLaneMask;
        boolean expandLaneRoute;
        boolean matcherPublicationDeferred;
        Throwable directFailure;
        java.util.UUID directCommandId;
        int directShard;
        java.util.List<Long> authorizedCancellations = java.util.List.of();
        exchange.core2.core.common.MatcherResult directNativeResult;
        long directMatcherSequence;
        long directLastMatcherSequence;
        int directNativeItemCount;
        long[] directAcceptedCancellations;
        int directAcceptedCancellationCount;
        boolean directNativeAccepted;
        boolean directNativeStateChanged;
        String directSyntheticResultCode;
        MatcherCompletionRoute matcherCompletionRoute;
        int matcherCompletionShard;
        boolean orderCheckRequired;
        ResolvedPlaceOrder orderCheckOrder;
        long orderCheckUserId;
        long orderCheckOrderId;
        boolean orderCheckResolved;
        boolean orderCheckAccepted;
        int orderCheckResultCode;
        OrderResultTarget resultTarget;
    }

    public boolean dispatched() {
        return state.dispatched;
    }

    public long queuedLaneMask() {
        return state.queuedLaneMask;
    }

    public int directShard() {
        return state.directShard;
    }

    public long directLastMatcherSequence() {
        return state.directLastMatcherSequence;
    }

    /** 本事件独占复用的批量计划、准入引用、原生结果槽及币对资产列，容量与本代有效前缀分开管理。 */
    public static final class BatchStorage {
        public final org.agrona.collections.Int2IntHashMap metadataSlots =
                new org.agrona.collections.Int2IntHashMap(8, 0.65f, -1, false);
        public final TradeSettlementPlan[] plans;
        public final CoreInstrument[] instruments;
        public final Order[] admittedOrders;
        public final long[] cancellationOrderIds;
        public final exchange.core2.core.common.MatcherResult[] nativeResults;
        public exchange.core2.core.common.MatcherResult replacementCancellation;
        public Order replacementOrder;
        public final int[] baseAssetIds, quoteAssetIds, settleAssetIds;
        private int activeSize;

        BatchStorage(int size) {
            plans = new TradeSettlementPlan[size];
            for (int i = 0; i < size; i++) plans[i] = new TradeSettlementPlan();
            instruments = new CoreInstrument[size];
            admittedOrders = new Order[size];
            cancellationOrderIds = new long[size];
            nativeResults = new exchange.core2.core.common.MatcherResult[size];
            baseAssetIds = new int[size];
            quoteAssetIds = new int[size];
            settleAssetIds = new int[size];
        }

        void activate(int size) {
            CoreGuards.rejectIf(size <= 0 || size > plans.length, "invalid active batch size");
            activeSize = size;
        }

        void clear() {
            metadataSlots.clear();
            for (int index = 0; index < activeSize; index++) {
                plans[index].clearReferences();
                instruments[index] = null;
                admittedOrders[index] = null;
                cancellationOrderIds[index] = 0;
                if (nativeResults[index] != null) nativeResults[index].clearCommandSlot();
            }
            if (replacementCancellation != null) replacementCancellation.clearCommandSlot();
            if (replacementOrder != null) replacementOrder.clearCommandSlot();
            activeSize = 0;
        }
    }

    public exchange.core2.core.common.MatcherResult nativeResultSlot(int index) {
        CoreGuards.rejectStateIf(
                batchStorage == null
                        || index < 0
                        || index >= state.batchPlanCount
                        || directPublished,
                "native result slot is not writable");
        var result = batchStorage.nativeResults[index];
        if (result == null)
            batchStorage.nativeResults[index] =
                    result = exchange.core2.core.common.MatcherResult.commandSlot();
        return result;
    }

    public exchange.core2.core.common.MatcherResult replacementCancellationSlot() {
        CoreGuards.rejectStateIf(
                batchStorage == null || directPublished,
                "replacement cancellation is not writable");
        if (batchStorage.replacementCancellation == null)
            batchStorage.replacementCancellation =
                    exchange.core2.core.common.MatcherResult.commandSlot();
        return batchStorage.replacementCancellation;
    }

    public BatchStorage batchStorage(int size) {
        CoreGuards.rejectStateIf(state.batchPlanCount != 0, "settlement event is still active");
        CoreGuards.rejectIf(size <= 0, "settlement batch must not be empty");
        if (batchStorage == null || batchStorage.plans.length < size)
            batchStorage = new BatchStorage(size);
        batchStorage.activate(size);
        return batchStorage;
    }

    public void prepareDirect(
            long sequence,
            long laneMask,
            long timestamp,
            long position,
            java.util.UUID commandId,
            int shard,
            AccountBook accountBook,
            IdIndex identities,
            int count,
            java.util.List<Long> cancellations,
            OrderResultTarget target) {
        prepareDirect(
                sequence,
                sequence,
                laneMask,
                timestamp,
                position,
                commandId,
                shard,
                accountBook,
                identities,
                count,
                cancellations,
                target);
    }

    public void prepareDirect(
            long coreSequence,
            long commitSequence,
            long laneMask,
            long timestamp,
            long position,
            java.util.UUID commandId,
            int shard,
            AccountBook accountBook,
            IdIndex identities,
            int count,
            java.util.List<Long> cancellations,
            OrderResultTarget target) {
        CoreGuards.rejectIf(
                coreSequence <= 0
                        || commitSequence < 0
                        || laneMask == 0
                        || timestamp < 0
                        || position < 0
                        || commandId == null
                        || count <= 0
                        || batchStorage == null
                        || count > batchStorage.plans.length,
                "invalid direct settlement reservation");
        state.cancellation = false;
        directPublished = false;
        state.matcherPublicationDeferred = false;
        state.dispatched = false;
        state.queuedLaneMask = 0;
        state.expandLaneRoute = Long.bitCount(laneMask) == 1;
        state.directFailure = null;
        resetOrderCheck();
        state.directCoreSequence = coreSequence;
        this.commitSequence = commitSequence;
        routedLaneMask = requiredLaneMask = laneMask;
        state.commitTimestamp = timestamp;
        state.commitClusterPosition = position;
        state.directCommandId = commandId;
        state.directShard = shard;
        state.authorizedCancellations = java.util.Objects.requireNonNull(cancellations);
        this.accountBook = accountBook;
        this.identities = identities;
        state.resultTarget = target;
        state.batchPlanCount = count;
        changes = accountBook.acquireMatcherSettlementChanges(laneMask);
        changes.directPositionIdentities = true;
        state.collected = false;
        resetCompletions(accountBook.topology().accountLaneCount());
    }

    public void cancellation(long userId) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || state.dispatched || directPublished || userId <= 0,
                "invalid direct cancellation preparation");
        state.cancellation = true;
        state.cancellationUserId = userId;
    }

    public void triggerCompletion(
            com.surprising.aeron.model.CoreTriggerOrderState trigger, long timestamp) {
        CoreGuards.rejectStateIf(
                state.dispatched
                        || directPublished
                        || state.batchPlanCount != 1
                        || trigger == null
                        || timestamp < 0
                        || state.sourceTrigger != null,
                "invalid direct trigger preparation");
        state.sourceTrigger = trigger;
        state.triggeredAt = timestamp;
    }

    public void replacement(
            com.surprising.aeron.service.order.ReplaceOrderCheck orderCheck, int assetId) {
        CoreGuards.rejectStateIf(
                state.dispatched
                        || directPublished
                        || state.batchPlanCount != 1
                        || orderCheck == null,
                "invalid direct replacement preparation");
        state.replacement = orderCheck;
        state.replacementAssetId = assetId;
    }

    public Order admittedOrder() {
        CoreGuards.rejectStateIf(state.batchPlanCount != 1, "single direct order is required");
        return batchStorage.admittedOrders[0];
    }

    public boolean direct() {
        return state.batchPlanCount != 0;
    }

    public long coreSequence() {
        return state.directCoreSequence;
    }

    public void markLaneQueued(int laneId) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || !state.dispatched || laneId < 0 || laneId >= Long.SIZE,
                "invalid direct settlement Lane queue");
        long bit = 1L << laneId;
        CoreGuards.rejectStateIf(
                (routedLaneMask & bit) == 0 || (state.queuedLaneMask & bit) != 0,
                "direct settlement Lane queue is outside its route");
        state.queuedLaneMask |= bit;
    }

    public boolean ready() {
        return directPublished && !state.matcherPublicationDeferred;
    }

    public boolean readyForLane() {
        return directPublished;
    }

    public String orderCheckResultCode() {
        return state.orderCheckResultCode == CoreResultCode.NONE.wireCode()
                ? "SUCCESS"
                : CoreResultCode.fromWireCode(state.orderCheckResultCode).name();
    }

    public boolean orderCheckAccepted() {
        return !state.orderCheckRequired || state.orderCheckAccepted;
    }

    public void orderCheckOrder(ResolvedPlaceOrder order, long userId) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0
                        || !state.orderCheckRequired
                        || order == null
                        || userId <= 0,
                "invalid place admission order");
        state.orderCheckOrder = order;
        state.orderCheckUserId = userId;
        state.orderCheckOrderId = order.orderId();
    }

    public void orderCheckReceipt(long reservationId, boolean accepted, int resultCode) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0
                        || !state.orderCheckRequired
                        || state.orderCheckResolved
                        || reservationId <= 0
                        || reservationId != state.orderCheckOrderId
                        || resultCode < 0,
                "invalid place admission receipt");
        state.orderCheckAccepted = accepted;
        state.orderCheckResultCode = resultCode;
        state.orderCheckResolved = true;
    }

    public boolean resultPrepared() {
        return state.directNativeResult != null
                || state.directSyntheticResultCode != null
                || state.directFailure != null;
    }

    public void beginMatcherPublication() {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0
                        || !state.dispatched
                        || directPublished
                        || state.matcherPublicationDeferred,
                "invalid matcher publication start");
        state.matcherPublicationDeferred = true;
    }

    public void completeMatcherPublication() {
        if (state.batchPlanCount == 0 || !state.matcherPublicationDeferred) return;
        if (resultPrepared()) notifyDirectPublication();
        else state.matcherPublicationDeferred = false;
    }

    public void publishDirectNativeResult(
            exchange.core2.core.common.MatcherResult result,
            long coreSequence,
            long commandIdMostSignificantBits,
            long commandIdLeastSignificantBits,
            long orderId,
            long matcherSequence,
            int matcherShard) {
        requireProof(
                state.dispatched && !directPublished && state.batchPlanCount == 1 && result != null,
                coreSequence,
                commandIdMostSignificantBits,
                commandIdLeastSignificantBits,
                matcherShard,
                matcherSequence > 0,
                "direct native matcher result proof is inconsistent");
        try {
            Order admitted = batchStorage.admittedOrders[0];
            if (state.cancellation) {
                CoreGuards.rejectStateIf(
                        batchStorage.cancellationOrderIds[0] != orderId,
                        "direct cancellation order is inconsistent");
                batchStorage.plans[0].buildDirectNativeCancellation(
                        state.directCoreSequence,
                        state.cancellationUserId,
                        orderId,
                        result,
                        accountBook);
            } else if (state.orderCheckRequired && state.orderCheckAccepted) {
                CoreGuards.rejectStateIf(
                        state.orderCheckOrder == null || state.orderCheckOrder.orderId() != orderId,
                        "direct admission order is inconsistent");
                batchStorage.plans[0].buildDirectNative(
                        state.directCoreSequence,
                        state.orderCheckUserId,
                        state.orderCheckOrder,
                        batchStorage.instruments[0],
                        result,
                        accountBook);
            } else {
                CoreGuards.rejectStateIf(
                        admitted == null || admitted.orderId() != orderId,
                        "direct matcher order is inconsistent");
                batchStorage.plans[0].buildDirectNative(
                        state.directCoreSequence,
                        admitted,
                        batchStorage.instruments[0],
                        result,
                        accountBook);
            }
            state.directNativeResult = result;
            state.directMatcherSequence = matcherSequence;
            state.directLastMatcherSequence = matcherSequence;
            state.directNativeItemCount = 1;
            state.directNativeAccepted = nativeAccepted(result);
            state.directNativeStateChanged =
                    state.directAcceptedCancellationCount != 0 && !state.directNativeAccepted;
            if (state.sourceTrigger != null) {
                batchStorage.plans[0].completeTrigger(
                        state.directNativeAccepted
                                ? state.sourceTrigger.toMatchedCompletion(
                                        batchStorage.admittedOrders[0].orderId(), state.triggeredAt)
                                : state.sourceTrigger.toRejectedCompletion(
                                        result.resultCode().name(), state.triggeredAt));
            }
            batchStorage.plans[0].acceptedPreCancellations(
                    state.directAcceptedCancellations, state.directAcceptedCancellationCount);
            finishDirectPublication();
        } catch (Throwable failure) {
            failDirect(failure);
            throw failure;
        }
    }

    public void publishDirectNativeBatchItem(
            exchange.core2.core.common.MatcherResult result,
            int index,
            long coreSequence,
            long commandIdMostSignificantBits,
            long commandIdLeastSignificantBits,
            long orderId,
            long matcherSequence,
            int matcherShard) {
        requireProof(
                state.dispatched
                        && !directPublished
                        && result != null
                        && state.batchPlanCount > 0
                        && index == state.directNativeItemCount
                        && index >= 0
                        && index < state.batchPlanCount,
                coreSequence,
                commandIdMostSignificantBits,
                commandIdLeastSignificantBits,
                matcherShard,
                matcherSequence > state.directLastMatcherSequence,
                "direct native matcher batch proof is inconsistent");
        try {
            Order admitted = batchStorage.admittedOrders[index];
            CoreGuards.rejectStateIf(
                    state.cancellation
                            ? batchStorage.cancellationOrderIds[index] != orderId
                            : admitted == null || admitted.orderId() != orderId,
                    "direct matcher batch order is inconsistent");
            if (state.cancellation) {
                batchStorage.plans[index].buildDirectNativeCancellation(
                        state.directCoreSequence,
                        state.cancellationUserId,
                        orderId,
                        result,
                        accountBook);
            } else {
                batchStorage.plans[index].buildDirectNative(
                        state.directCoreSequence,
                        admitted,
                        batchStorage.instruments[index],
                        result,
                        accountBook);
            }
            if (index == 0) {
                batchStorage.plans[index].acceptedPreCancellations(
                        state.directAcceptedCancellations, state.directAcceptedCancellationCount);
                state.directNativeResult = result;
                state.directMatcherSequence = matcherSequence;
                state.directNativeAccepted = nativeAccepted(result);
            }
            if (state.resultTarget != null)
                state.resultTarget.matcherResult(index, nativeAccepted(result));
            state.directLastMatcherSequence = matcherSequence;
            state.directNativeItemCount++;
            if (state.directNativeItemCount == state.batchPlanCount) finishDirectPublication();
        } catch (Throwable failure) {
            failDirect(failure);
            throw failure;
        }
    }

    public void publishDirectNativeReplacement(
            exchange.core2.core.common.MatcherResult cancelResult,
            exchange.core2.core.common.MatcherResult result,
            long coreSequence,
            long commandIdMostSignificantBits,
            long commandIdLeastSignificantBits,
            long orderId,
            long matcherSequence,
            int matcherShard) {
        requireProof(
                state.dispatched
                        && !directPublished
                        && state.replacement != null
                        && state.batchPlanCount == 1
                        && cancelResult != null
                        && result != null,
                coreSequence,
                commandIdMostSignificantBits,
                commandIdLeastSignificantBits,
                matcherShard,
                matcherSequence > 0
                        && state.replacement != null
                        && state.replacement.resolved().orderId() == orderId,
                "direct native replacement proof is inconsistent");
        try {
            boolean cancellationAccepted = nativeAccepted(cancelResult);
            boolean placementAccepted = cancellationAccepted && nativeAccepted(result);
            boolean businessRejection =
                    cancellationAccepted
                            && !placementAccepted
                            && result.resultCode()
                                    == exchange.core2.core.common.cmd.CommandResultCode
                                            .MATCHING_POST_ONLY_FAILED;
            Order admitted = batchStorage.admittedOrders[0];
            CoreGuards.rejectStateIf(admitted == null, "replacement order is missing");
            batchStorage.plans[0].buildDirectNative(
                    state.directCoreSequence,
                    admitted,
                    batchStorage.instruments[0],
                    result,
                    accountBook);
            if (placementAccepted || businessRejection)
                batchStorage.plans[0].acceptedReplacementCancellation(
                        state.replacement.originalOrderId());
            batchStorage.plans[0].acceptedPreCancellations(
                    state.directAcceptedCancellations, state.directAcceptedCancellationCount);
            if (!placementAccepted) batchStorage.plans[0].omitUnplacedOrder();
            state.directNativeResult = result;
            state.directMatcherSequence = matcherSequence;
            state.directLastMatcherSequence = matcherSequence;
            state.directNativeItemCount = 1;
            state.directNativeAccepted = placementAccepted;
            state.directNativeStateChanged = cancellationAccepted && !placementAccepted;
            finishDirectPublication();
        } catch (Throwable failure) {
            failDirect(failure);
            throw failure;
        }
    }

    public void publishDirectRejection(
            String resultCode,
            long coreSequence,
            long commandIdMostSignificantBits,
            long commandIdLeastSignificantBits,
            long orderId,
            long matcherSequence,
            int matcherShard) {
        requireProof(
                state.batchPlanCount != 0
                        && state.dispatched
                        && !directPublished
                        && state.orderCheckRequired
                        && !state.orderCheckAccepted
                        && CoreGuards.hasText(resultCode),
                coreSequence,
                commandIdMostSignificantBits,
                commandIdLeastSignificantBits,
                matcherShard,
                orderId == state.orderCheckOrderId && matcherSequence > 0,
                "direct matcher rejection proof is inconsistent");
        try {
            batchStorage.plans[0].prepareRejectedDirect(
                    state.directCoreSequence,
                    state.orderCheckUserId,
                    state.orderCheckOrderId,
                    routedLaneMask);
            state.directSyntheticResultCode = resultCode;
            state.directMatcherSequence = state.directLastMatcherSequence = matcherSequence;
            state.directNativeAccepted = false;
            state.directNativeItemCount = 1;
            finishDirectPublication();
        } catch (Throwable failure) {
            failDirect(failure);
            throw failure;
        }
    }

    private void requireProof(
            boolean publishable,
            long coreSequence,
            long commandIdMostSignificantBits,
            long commandIdLeastSignificantBits,
            int matcherShard,
            boolean itemEvidence,
            String message) {
        if (!publishable
                || coreSequence != state.directCoreSequence
                || state.directCommandId == null
                || commandIdMostSignificantBits != state.directCommandId.getMostSignificantBits()
                || commandIdLeastSignificantBits != state.directCommandId.getLeastSignificantBits()
                || matcherShard != state.directShard
                || !itemEvidence) {
            throw new IllegalStateException(message);
        }
    }

    static boolean nativeAccepted(exchange.core2.core.common.MatcherResult result) {
        return result.resultCode() == exchange.core2.core.common.cmd.CommandResultCode.SUCCESS
                || result.resultCode() == exchange.core2.core.common.cmd.CommandResultCode.ACCEPTED;
    }

    public void addOrderCheckCancellations(java.util.List<Long> orderIds) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0
                        || directPublished
                        || !state.orderCheckResolved
                        || !state.orderCheckAccepted,
                "place admission cancellations are not ready");
        if (orderIds.isEmpty()) return;
        var combined = new org.eclipse.collections.impl.set.mutable.primitive.LongHashSet();
        for (int index = 0; index < state.authorizedCancellations.size(); index++)
            combined.add(cancellationIdAt(state.authorizedCancellations, index));
        for (int index = 0; index < orderIds.size(); index++) {
            long orderId = cancellationIdAt(orderIds, index);
            CoreGuards.rejectIf(orderId <= 0, "invalid admission cancellation order");
            combined.add(orderId);
        }
        long[] sorted = combined.toArray();
        java.util.Arrays.sort(sorted);
        state.authorizedCancellations =
                com.surprising.aeron.support.collection.ImmutableLongArrayList.takeOwnership(
                        sorted);
    }

    public java.util.List<Long> orderCheckCancellations() {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || !state.orderCheckResolved || !state.orderCheckAccepted,
                "place admission cancellations are not ready");
        return state.authorizedCancellations;
    }

    public java.util.List<Long> completedPreMatchingCancellations() {
        requireDirectResult();
        return state.authorizedCancellations;
    }

    private static long cancellationIdAt(java.util.List<Long> orderIds, int index) {
        return orderIds
                        instanceof
                        com.surprising.aeron.support.collection.ImmutableLongArrayList primitive
                ? primitive.valueAt(index)
                : orderIds.get(index);
    }

    public void recordDirectPreCancellation(long orderId) {
        boolean authorized =
                state.authorizedCancellations
                                instanceof
                                com.surprising.aeron.support.collection.ImmutableLongArrayList
                                        primitive
                        ? primitive.containsLong(orderId)
                        : state.authorizedCancellations.contains(orderId);
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || directPublished || orderId <= 0 || !authorized,
                "unauthorized direct pre-cancellation");
        if (state.directAcceptedCancellations == null)
            state.directAcceptedCancellations =
                    new long[Math.max(4, state.authorizedCancellations.size())];
        if (state.directAcceptedCancellationCount == state.directAcceptedCancellations.length)
            state.directAcceptedCancellations =
                    java.util.Arrays.copyOf(
                            state.directAcceptedCancellations,
                            state.directAcceptedCancellations.length * 2);
        state.directAcceptedCancellations[state.directAcceptedCancellationCount++] = orderId;
    }

    public boolean hasDirectNativeResult() {
        return state.directNativeResult != null;
    }

    public int directMatcherShard() {
        return state.directShard;
    }

    private void finishDirectPublication() {
        long actualLanes = 0;
        int orders = 0;
        for (int index = 0; index < state.batchPlanCount; index++) {
            actualLanes |= batchStorage.plans[index].requiredLaneMask();
            orders = Math.addExact(orders, batchStorage.plans[index].orderCount());
        }
        // 固定多 Lane 路由的既有票据也必须消费。
        CoreGuards.rejectStateIf(
                actualLanes == 0
                        || !state.expandLaneRoute && (actualLanes & ~routedLaneMask) != 0
                        || state.expandLaneRoute && (routedLaneMask & ~actualLanes) != 0,
                "matcher result escaped its admitted Lane dependency scope");
        if (state.expandLaneRoute) routedLaneMask = actualLanes;
        requiredLaneMask = actualLanes;
        systemFundsTrades = hasTrade(batchStorage.plans, state.batchPlanCount);
        prepareSystemFundsChanges(actualLanes, systemFundsTrades);
        changes.ensureOrderCapacity(orders, actualLanes);
        if (!state.matcherPublicationDeferred) notifyDirectPublication();
    }

    public void failDirect(Throwable failure) {
        if (state.batchPlanCount == 0 || directPublished) return;
        CoreGuards.rejectStateIf(!state.dispatched, "Matcher publication was not reserved");
        state.directFailure = java.util.Objects.requireNonNull(failure);
        if (!state.matcherPublicationDeferred) notifyDirectPublication();
    }

    private void notifyDirectPublication() {
        state.matcherPublicationDeferred = true;
        releaseMatcherCompletionBeforeSignal();
        directPublished = true;
        state.matcherPublicationDeferred = false;
    }

    public void matcherCompletionRoute(MatcherCompletionRoute route, int matcherShard) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0
                        || directPublished
                        || state.matcherCompletionRoute != null
                        || matcherShard < 0,
                "invalid matcher completion release callback");
        state.matcherCompletionRoute = java.util.Objects.requireNonNull(route);
        state.matcherCompletionShard = matcherShard;
    }

    private void releaseMatcherCompletionBeforeSignal() {
        MatcherCompletionRoute route = state.matcherCompletionRoute;
        int shard = state.matcherCompletionShard;
        state.matcherCompletionRoute = null;
        state.matcherCompletionShard = -1;
        if (route != null) route.releaseMatcherSubmission(shard);
    }

    public com.surprising.aeron.service.matcher.OrderMatchingResult directResult() {
        requireDirectResult();
        return this;
    }

    public boolean directResultAvailable() {
        return directPublished && state.directFailure == null && hasEventOwnedResult();
    }

    @Override
    public boolean accepted() {
        return state.directNativeAccepted;
    }

    @Override
    public String resultCode() {
        if (state.directSyntheticResultCode != null) return state.directSyntheticResultCode;
        return state.directNativeResult.resultCode().name();
    }

    @Override
    public java.util.List<com.surprising.aeron.service.matcher.OrderCancelResult> cancellations() {
        return java.util.List.of();
    }

    @Override
    public com.surprising.aeron.service.matcher.OrderMatchingResult.Outcome outcome() {
        if (state.directNativeStateChanged) {
            return state.directNativeResult != null
                            && state.directNativeResult.resultCode()
                                    == exchange.core2.core.common.cmd.CommandResultCode
                                            .MATCHING_POST_ONLY_FAILED
                    ? com.surprising.aeron.service.matcher.OrderMatchingResult.Outcome
                            .KNOWN_PREFIX_APPLIED
                    : com.surprising.aeron.service.matcher.OrderMatchingResult.Outcome
                            .FATAL_DIVERGENCE;
        }
        return state.directNativeAccepted
                ? com.surprising.aeron.service.matcher.OrderMatchingResult.Outcome.APPLIED
                : com.surprising.aeron.service.matcher.OrderMatchingResult.Outcome
                        .REJECTED_UNCHANGED;
    }

    @Override
    public long nativeCoreSequence() {
        return state.directCoreSequence;
    }

    @Override
    public long nativeMatcherSequence() {
        return state.directMatcherSequence;
    }

    @Override
    public int nativeMatcherShardId() {
        return state.directShard;
    }

    @Override
    public boolean nativeMatches(long most, long least) {
        return state.directCommandId == null
                ? most == 0 && least == 0
                : state.directCommandId.getMostSignificantBits() == most
                        && state.directCommandId.getLeastSignificantBits() == least;
    }

    @Override
    public java.util.List<exchange.core2.core.common.MatcherResult.MatcherEvent> matcherEvents() {
        if (state.directSyntheticResultCode != null) return java.util.List.of();
        return state.directNativeResult.events();
    }

    private boolean hasEventOwnedResult() {
        return state.directNativeResult != null || state.directSyntheticResultCode != null;
    }

    private void requireDirectResult() {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || !directPublished, "direct result is not published");
        if (state.directFailure != null)
            throw new IllegalStateException("direct matcher failed", state.directFailure);
    }

    public void orderCheckRoute(int laneId) {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || state.orderCheckRequired || laneId < 0,
                "invalid place admission route");
        state.orderCheckRequired = true;
    }

    public void reserveMatcherPublication() {
        CoreGuards.rejectStateIf(
                state.batchPlanCount == 0 || state.dispatched || directPublished,
                "invalid Matcher publication reservation");
        state.dispatched = true;
    }

    public void clear() {
        CoreGuards.rejectStateIf(
                !complete() || changes != null, "cannot recycle an incomplete matcher settlement");
        if (systemFundsSettlement != null) systemFundsSettlement.clear();
        state.cancellation = false;
        directPublished = false;
        state.directFailure = null;
        state.dispatched = false;
        state.queuedLaneMask = 0;
        state.expandLaneRoute = false;
        state.matcherPublicationDeferred = false;
        state.cancellationUserId = 0;
        state.replacement = null;
        state.replacementAssetId = 0;
        state.sourceTrigger = null;
        state.triggeredAt = 0;
        state.matcherCompletionRoute = null;
        state.matcherCompletionShard = -1;
        resetOrderCheck();
        state.directCoreSequence = 0;
        state.directCommandId = null;
        state.authorizedCancellations = java.util.List.of();
        state.directNativeResult = null;
        state.directMatcherSequence = state.directLastMatcherSequence = 0;
        state.directNativeItemCount = 0;
        state.directAcceptedCancellationCount = 0;
        state.directNativeAccepted = state.directNativeStateChanged = false;
        state.directSyntheticResultCode = null;
        routedLaneMask = 0;
        state.resultTarget = null;
        if (batchStorage != null) batchStorage.clear();
        state.batchPlanCount = 0;
        accountBook = null;
        identities = null;
        systemFundsTrades = false;
        state.collected = false;
    }

    static Order requireOpen(AccountPartition lane, long orderId) {
        return requireOpen(lane.order(orderId), orderId);
    }

    static Order cancelImmediateTakerIfNeeded(
            AccountBook accountBook,
            AccountPartition lane,
            long takerOrderId,
            long commitTimestamp,
            long commitPosition) {
        Order localTaker = lane.order(takerOrderId);
        if (localTaker != null
                && !localTaker.canceled()
                && (localTaker.timeInForce().immediate()
                        || localTaker.orderType()
                                == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType
                                        .MARKET)) {
            accountBook.updateOrderStatusInLane(
                    lane,
                    localTaker.orderId(),
                    CoreOrderStatus.CANCELED,
                    Math.incrementExact(localTaker.revision()),
                    commitTimestamp,
                    commitPosition);
        }
        return localTaker;
    }

    static Order requireOpen(Order order, long orderId) {
        if (order == null || order.canceled() || order.remainingQuantitySteps() == 0)
            throw new IllegalStateException("runtime matched order is not open: " + orderId);
        return order;
    }

    static void releaseCanceledReservation(
            AccountBook accountBook, AccountPartition lane, Order order) {
        if (order == null || !order.canceled()) return;
        long releaseUnits = accountBook.releaseTerminalReservationInLane(lane, order, null);
        if (releaseUnits > 0) accountBook.advanceUserRevision(lane, order.userId());
    }

    private void resetOrderCheck() {
        state.orderCheckRequired = false;
        state.orderCheckOrder = null;
        state.orderCheckUserId = state.orderCheckOrderId = 0;
        state.orderCheckResolved = false;
        state.orderCheckAccepted = false;
        state.orderCheckResultCode = CoreResultCode.NONE.wireCode();
    }

    public void execute(AccountPartition lane) {
        requireDirectResult();
        int laneId = lane.laneId();
        long laneMask = 1L << laneId;
        if ((requiredLaneMask & laneMask) == 0) {
            if ((routedLaneMask & laneMask) != 0) {
                publishCompletion(lane);
                return;
            }
            throw new IllegalStateException("matcher fact was routed to an unrelated account lane");
        }
        // 准入拒绝时只整理完成回执， 不执行正常成交资金计算，让 Owner 能退休已提交的事件。
        CoreGuards.rejectStateIf(
                state.orderCheckRequired && !state.orderCheckResolved,
                "place admission receipt is missing");
        if (state.orderCheckRequired && !state.orderCheckAccepted) {
            changes().prepareLaneTerminal(laneId, identities, lane, state.directCoreSequence);
            publishCompletion(lane);
            return;
        }
        accountBook.enterMatcherSettlementScope(lane, changes());
        try {
            SystemFundsChange delta =
                    !systemFundsTrades
                            ? EMPTY_TREASURY_DELTA
                            : touchedLaneSystemFundsChanges[laneSlot(laneId)];
            for (int index = 0; index < state.batchPlanCount; index++) {
                TradeSettlementPlan batchPlan = batchStorage.plans[index];
                if ((batchPlan.requiredLaneMask() & laneMask) == 0) continue;
                applyPlan(
                        lane,
                        laneId,
                        batchPlan,
                        batchStorage.instruments[index],
                        batchStorage.baseAssetIds[index],
                        batchStorage.quoteAssetIds[index],
                        batchStorage.settleAssetIds[index],
                        delta,
                        batchStorage.admittedOrders[index]);
                if (commitSequence != 0 || state.cancellation)
                    accountBook.stampMatcherOrders(
                            lane, batchPlan, state.commitTimestamp, state.commitClusterPosition);
            }
            changes.prepareLaneTerminal(laneId, identities, lane, state.directCoreSequence);
            if (state.resultTarget != null
                    && laneId == accountBook.topology().accountLaneId(plan().activeUserId())) {
                OrderResultTarget.capture(
                        state.resultTarget, changes.laneDeltas[laneId], identities, lane);
            }
            if (commitSequence != 0) {
                lane.applied(state.directShard, commitSequence);
                lane.committed(state.directShard, commitSequence);
                accountBook.publishLaneCommittedSequence(lane);
            }
        } finally {
            accountBook.exitMatcherSettlementScope(lane, changes);
        }
        // 每个 Lane 独立发布自己的完成位，Owner 核对事件整体完成边界， 避免所有账户线程竞争写同一个原子 OR 位图。
        publishCompletion(lane);
    }

    private void publishCompletion(AccountPartition lane) {
        int laneId = lane.laneId();
        lane.recordSettlementOperation();
        long bit = 1L << laneId;
        CoreGuards.rejectStateIf(
                (completedLanesMask & bit) != 0,
                "account lane completed the same matcher fact twice");
        completedLanesMask |= bit;
    }

    private void applyPlan(
            AccountPartition lane,
            int laneId,
            TradeSettlementPlan value,
            CoreInstrument valueInstrument,
            int valueBaseAssetId,
            int valueQuoteAssetId,
            int valueSettleAssetId,
            SystemFundsChange delta,
            Order orderCheckVersion) {
        if (state.cancellation) {
            if (!value.rejectedTaker())
                accountBook.cancelOrderInLane(
                        lane,
                        value.activeUserId(),
                        value.takerOrderId(),
                        state.commitTimestamp,
                        state.commitClusterPosition);
            return;
        }
        if (state.replacement != null) {
            applyReplacement(lane, value);
            if (!accepted()) return;
        }
        value.validateDirectLane(lane, accountBook, identities, valueInstrument);
        for (int index = 0;
                state.replacement == null && index < value.preCancellationCount();
                index++) {
            long orderId = value.preCancellationOrderId(index);
            Order order = lane.order(orderId);
            if (order != null && order.status() == CoreOrderStatus.OPEN) {
                accountBook.cancelOrderInLane(lane, order.userId(), order, -1, -1);
            }
        }
        if (value.rejectedTaker()) {
            if (lane.laneId() == accountBook.accountLaneId(value.activeUserId()))
                accountBook.rejectOrderInLane(
                        lane,
                        value.activeUserId(),
                        value.takerOrderId(),
                        state.commitTimestamp,
                        state.commitClusterPosition);
        } else if (valueInstrument.contractType().productLine().isDerivative()) {
            DerivativeTradeSettlementService.applyLane(
                    value.takerOrderId(),
                    value,
                    lane,
                    laneId,
                    accountBook,
                    identities,
                    valueInstrument,
                    valueSettleAssetId,
                    delta,
                    state.commitTimestamp,
                    state.commitClusterPosition);
        } else {
            SpotTradeSettlementService.applyLane(
                    value.takerOrderId(),
                    value,
                    lane,
                    laneId,
                    accountBook,
                    valueInstrument,
                    valueBaseAssetId,
                    valueQuoteAssetId,
                    delta,
                    state.commitTimestamp,
                    state.commitClusterPosition);
        }
        accountBook.completeMatcherPendingReservations(lane, value, orderCheckVersion);
        publishAdmittedState(lane, value, orderCheckVersion);
        var trigger = value.completedTrigger();
        if (trigger != null && lane.laneId() == accountBook.accountLaneId(trigger.userId()))
            accountBook.putTriggerOrder(lane, trigger);
    }

    private void publishAdmittedState(
            AccountPartition lane, TradeSettlementPlan value, Order orderCheckVersion) {
        Order admitted = orderCheckVersion == null ? value.admittedTaker() : orderCheckVersion;
        boolean eventOrderCheck =
                state.orderCheckRequired
                        && state.orderCheckAccepted
                        && state.orderCheckOrder != null;
        long userId =
                admitted != null
                        ? admitted.userId()
                        : eventOrderCheck ? state.orderCheckUserId : value.activeUserId();
        long orderId =
                admitted != null
                        ? admitted.orderId()
                        : eventOrderCheck ? state.orderCheckOrderId : value.takerOrderId();
        if ((admitted == null && !eventOrderCheck)
                || lane.laneId() != accountBook.accountLaneId(userId)) return;
        accountBook.publishUser(lane, userId, lane.user(userId));
        accountBook.publishOrder(lane, orderId, lane.order(orderId));
        accountBook.publishReservation(lane, orderId, lane.reservation(orderId));
    }

    private void applyReplacement(AccountPartition lane, TradeSettlementPlan value) {
        if (lane.laneId() != accountBook.accountLaneId(state.replacement.userId())) return;
        long userId = state.replacement.userId();
        Order original = lane.order(state.replacement.originalOrderId());
        UserAccount user = lane.user(userId);
        if (original == null
                || original.revision() != state.replacement.originalOrderRevision()
                || user == null
                || user.revision() != state.replacement.userRevision())
            throw new IllegalStateException(
                    "replace admission changed before Lane execution: order="
                            + (original == null ? "missing" : original.revision())
                            + '/'
                            + state.replacement.originalOrderRevision()
                            + " user="
                            + (user == null ? "missing" : user.revision())
                            + '/'
                            + state.replacement.userRevision());
        for (int index = 0; index < value.preCancellationCount(); index++)
            accountBook.cancelOrderInLane(
                    lane,
                    userId,
                    value.preCancellationOrderId(index),
                    state.commitTimestamp,
                    state.commitClusterPosition);
        if (!accepted()) return;
        Order prepared = batchStorage.admittedOrders[0];
        CoreGuards.rejectStateIf(
                lane.order(state.replacement.originalOrderId()).status()
                        != CoreOrderStatus.CANCELED,
                "accepted replacement did not cancel original order");
        long clientKey =
                IdIndex.clientKeyValue(
                        identities.prepareClientKeyInLane(lane, userId, prepared.clientOrderId()));
        accountBook.accountRollback().captureBalanceBefore(lane, userId, state.replacementAssetId);
        accountBook.placeOrderInLane(
                lane,
                userId,
                state.replacement.resolved(),
                state.directCommandId,
                state.replacement.requiredReservationUnits(),
                clientKey,
                prepared.symbolId(),
                state.replacementAssetId,
                state.directCoreSequence,
                prepared,
                state.commitTimestamp,
                state.commitClusterPosition);
        accountBook.publishUser(lane, userId, lane.user(userId));
        accountBook.publishOrder(lane, prepared.orderId(), lane.order(prepared.orderId()));
        accountBook.publishReservation(
                lane, prepared.orderId(), lane.reservation(prepared.orderId()));
        accountBook.accountRollback().captureBalanceAfter(lane, userId, state.replacementAssetId);
    }

    private void prepareSystemFundsChanges(long laneMask, boolean trades) {
        if (trades) {
            int touchedLaneCount = Long.bitCount(laneMask);
            int capacity =
                    touchedLaneSystemFundsChanges == null
                            ? 0
                            : touchedLaneSystemFundsChanges.length;
            if (capacity < touchedLaneCount) {
                touchedLaneSystemFundsChanges =
                        capacity == 0
                                ? new SystemFundsChange[touchedLaneCount]
                                : java.util.Arrays.copyOf(
                                        touchedLaneSystemFundsChanges, touchedLaneCount);
                for (int index = capacity; index < touchedLaneCount; index++) {
                    touchedLaneSystemFundsChanges[index] = new SystemFundsChange();
                }
            }
        }
        if (touchedLaneSystemFundsChanges != null)
            for (SystemFundsChange delta : touchedLaneSystemFundsChanges) delta.clear();
    }

    private static boolean hasTrade(TradeSettlementPlan[] plans, int planCount) {
        for (int index = 0; index < planCount; index++)
            if (plans[index].tradeCount() != 0) return true;
        return false;
    }

    public long completedLaneMask() {
        if (!ready()) return 0;
        state.observedCompletedLaneMask = completedLanesMask & routedLaneMask();
        return state.observedCompletedLaneMask;
    }

    public void ensureLanesExecuted() {
        if (!ready() || accountBook == null || !state.dispatched) return;
        long remaining = routedLaneMask() & ~completedLaneMask();
        while (remaining != 0) {
            int laneId = Long.numberOfTrailingZeros(remaining);
            remaining &= remaining - 1;
            if ((state.queuedLaneMask & (1L << laneId)) == 0) markLaneQueued(laneId);
            execute(accountBook.accountLane(laneId));
        }
    }

    public boolean complete() {
        if (state.ownerObservedComplete) return true;
        if (!ready()) return false;
        ensureLanesExecuted();
        if (completedLaneMask() != routedLaneMask()) return false;
        if (hasLedgerSettlement() && !systemFundsSettlement.completed)
            systemFundsSettlement.apply(accountBook.systemFunds());
        state.ownerObservedComplete = true;
        return true;
    }

    public TradeSettlementPlan plan() {
        return plan(0);
    }

    public int planCount() {
        return state.batchPlanCount;
    }

    public TradeSettlementPlan plan(int index) {
        if (index < 0 || index >= planCount()) throw new IndexOutOfBoundsException(index);
        return batchStorage.plans[index];
    }

    public TradeSettlementChanges changes() {
        CoreGuards.rejectStateIf(changes == null, "matcher settlement changes are unavailable");
        return changes;
    }

    public boolean hasChanges() {
        return changes != null;
    }

    public TradeSettlementChanges takeChanges() {
        TradeSettlementChanges value = changes();
        changes = null;
        return value;
    }

    public void markCollected() {
        CoreGuards.rejectStateIf(
                !hasLedgerSettlement() || !complete(),
                "matcher financial settlement is incomplete");
        CoreGuards.rejectStateIf(state.collected, "matcher settlement event was already collected");
        state.collected = true;
    }

    private SystemFundsChange mergeSystemFundsChanges() {
        if (!systemFundsTrades) return EMPTY_TREASURY_DELTA;
        SystemFundsChange aggregate = null;
        int touchedLaneCount = Long.bitCount(requiredLaneMask);
        for (int index = 0; index < touchedLaneCount; index++) {
            SystemFundsChange delta = touchedLaneSystemFundsChanges[index];
            if (aggregate == null) aggregate = delta;
            else aggregate.merge(delta);
        }
        CoreGuards.rejectStateIf(aggregate == null, "matcher settlement event has no lane delta");
        return aggregate;
    }

    public void submitSystemFundsSettlement() {
        CoreGuards.rejectStateIf(
                accountBook == null || changes == null || state.collected,
                "Ledger settlement requires retained isolated account facts");
        if (systemFundsSettlement == null) systemFundsSettlement = new SystemFundsSettlement();
        CoreGuards.rejectStateIf(
                systemFundsSettlement.queued, "Treasury settlement was already queued");
        state.ownerObservedComplete = false;
        systemFundsSettlement.queued = true;
        complete();
    }

    public boolean hasLedgerSettlement() {
        return systemFundsSettlement != null && systemFundsSettlement.queued;
    }

    /** 本事件复用的财务槽，Owner 等账户完成后应用差额并核对资金。 */
    private final class SystemFundsSettlement {
        private final FundsTotal funds = new FundsTotal();
        private boolean queued;
        private boolean completed;

        public void apply(SystemFunds systemFunds) {
            CoreGuards.rejectStateIf(
                    completed || (systemFundsTrades && systemFunds.hasChangedValues()),
                    "invalid Ledger financial scope");
            if (systemFundsTrades) mergeSystemFundsChanges().apply(systemFunds);
            changes.appendFundsDelta(requiredLaneMask, funds);
            if (systemFundsTrades) systemFunds.appendFundsDelta(funds);
            funds.requireConserved(false);
            funds.clear();
            if (systemFundsTrades) {
                accountBook.applyLedgerSettlementPositions(changes, requiredLaneMask, identities);
                systemFunds.clearChangedKeys();
            }
            completed = true;
        }

        void clear() {
            CoreGuards.rejectStateIf(queued && !completed, "Ledger still owns this settlement");
            CoreGuards.rejectStateIf(!funds.isEmpty(), "Ledger funds scratch was not cleared");
            queued = completed = false;
        }
    }

    private int laneSlot(int laneId) {
        long laneBit = 1L << laneId;
        if ((requiredLaneMask & laneBit) == 0)
            throw new IllegalStateException("matcher fact has no treasury slot for lane " + laneId);
        return Long.bitCount(requiredLaneMask & (laneBit - 1));
    }

    private void resetCompletions(int laneCount) {
        state.observedCompletedLaneMask = 0;
        state.ownerObservedComplete = false;
        completedLanesMask = 0;
    }
}
