package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.matcher.OrderMatchingResult;
import com.surprising.aeron.service.result.*;
import com.surprising.aeron.service.settlement.*;
import com.surprising.aeron.support.collection.*;
import java.util.List;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.Accessors;

@NoArgsConstructor(access = AccessLevel.PACKAGE)
@Accessors(fluent = true, chain = false)
public final class OrderCommand implements TradeSettlement.MatcherCompletionRoute {
    long coreSequence;
    boolean claimed;
    @Getter PendingOrderBatch orderBatch;
    @Getter private Operation operation;
    @Getter private CoreMessage command;
    @Getter private CommandFingerprint fingerprint;
    @Getter private DecodedOrderCommand decodedCommand;
    @Getter @Setter boolean crossShardCancellationStarted;
    @Getter boolean clusterIndependent;
    @Getter @Setter Order realtimeTakerOrder;
    private final OrderCheckState orderCheckState = new OrderCheckState();
    private final MatchingTasks matchingTasks = new MatchingTasks(this);
    private final SettlementState settlementState = new SettlementState();
    private final CommitControlState commitControl = new CommitControlState();

    static final class OrderCheckState {
        List<Long> preMatchingCancellationOrderIds = List.of();
        ReplaceOrderCheck orderCheck;
        PlaceOrderCheckEvent placeOrderCheck;
        boolean placeOrderCheckOwnerCollected;
        ResolvedPlaceOrder realtimeResolvedTakerOrder;
        Order triggerOrderCheckOrder;
        com.surprising.aeron.model.CoreTriggerOrderState sourceTrigger;
        ReplaceOrderCheckEvent replacementOrderCheck;
        long deferredClusterTimestamp;
        long deferredClusterPosition;
        TradingCore.SourceKey deferredSourceKey;
    }

    static final class MatchingTasks {
        static final byte MATCHING_ADMITTED = 0;
        static final byte MATCHING_DEFERRED = 1;
        static final byte MATCHING_SUBMITTED = 2;
        static final byte MATCHER_DONE = 3;
        static final byte LANES_DONE = 4;
        static final byte COMMITTED = 5;
        byte matchingLifecycle;
        int cachedMatcherShard = -1;
        volatile int submittedMatcherShard = -1;
        volatile OrderMatchingResult.Control completedMatchingResult;
        OrderMatchingResult matchingResult;
        CoreResultCode matchingRejection;
        List<CancellationOrder> matcherPreCancellations = List.of();
        final AfterCheckMatchCallback orderCheckMatching;
        final ControlMatchCallback controlMatching;
        final OrderMatchCallback orderMatching;

        MatchingTasks(OrderCommand ownerSlot) {
            this.orderCheckMatching = new AfterCheckMatchCallback(ownerSlot);
            this.controlMatching = new ControlMatchCallback(ownerSlot);
            this.orderMatching = new OrderMatchCallback(ownerSlot);
        }
    }

    static final class SettlementState {
        TradeSettlement settlementContinuation;
        TradeSettlementPlan settlementPlan;
        long expectedLaneMask;
        long completedLaneMask;
        boolean ledgerDispatchClosed;
        boolean pipelinedSettlementCounted;
        final LaneResultTarget laneResultTarget = new LaneResultTarget();
    }

    static final class CommitControlState {
        long commitFenceTimestamp;
        long commitFenceClusterPosition;
        boolean commitFenceEstablished;
        java.util.function.BooleanSupplier controlWork;
        boolean controlPending;
        boolean controlAccountsCommitted;
        com.surprising.aeron.service.core.change.AccountPartitionCommit commitEvent;
        byte[] resultData;
        PrimitiveLongChangeSet commitChangedUserIds = new PrimitiveLongChangeSet();
        PrimitiveLongChangeSet commitChangedOrderIds = new PrimitiveLongChangeSet();
        boolean commitContextActive;
        boolean commitSnapshotDirty;
        com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork
                reusableLiquidationWork;
        com.surprising.aeron.service.liquidation.LiquidationService.ExecutionCheck liquidationCheck;
        ContractExpirySettlementService.SettlementWork reusableSettlementWork;
        final SettlementCallback settlementControl = new SettlementCallback();
        final LiquidationCallback liquidationExecutionControl = new LiquidationCallback();
    }

    public List<Long> preMatchingCancellationOrderIds() {
        return orderCheckState.preMatchingCancellationOrderIds;
    }

    public boolean ledgerDispatchClosed() {
        return settlementState.ledgerDispatchClosed;
    }

    public void ledgerDispatchClosed(boolean ledgerDispatchClosed) {
        settlementState.ledgerDispatchClosed = ledgerDispatchClosed;
    }

    int cachedMatcherShard() {
        return matchingTasks.cachedMatcherShard;
    }

    public java.util.function.BooleanSupplier controlWork() {
        return commitControl.controlWork;
    }

    public void controlWork(java.util.function.BooleanSupplier controlWork) {
        commitControl.controlWork = controlWork;
    }

    public com.surprising.aeron.service.core.change.AccountPartitionCommit commitEvent() {
        return commitControl.commitEvent;
    }

    public void commitEvent(
            com.surprising.aeron.service.core.change.AccountPartitionCommit commitEvent) {
        commitControl.commitEvent = commitEvent;
    }

    public boolean controlPending() {
        return commitControl.controlPending;
    }

    public void controlPending(boolean controlPending) {
        commitControl.controlPending = controlPending;
    }

    public boolean controlAccountsCommitted() {
        return commitControl.controlAccountsCommitted;
    }

    public void controlAccountsCommitted(boolean controlAccountsCommitted) {
        commitControl.controlAccountsCommitted = controlAccountsCommitted;
    }

    public byte[] resultData() {
        return commitControl.resultData;
    }

    public void resultData(byte[] resultData) {
        commitControl.resultData = resultData;
    }

    public long expectedLaneMask() {
        return settlementState.expectedLaneMask;
    }

    public long completedLaneMask() {
        return settlementState.completedLaneMask;
    }

    public OrderMatchingResult matchingResult() {
        return matchingTasks.matchingResult;
    }

    public int submittedMatcherShard() {
        return matchingTasks.submittedMatcherShard;
    }

    void prepareLaneResultTarget(ResponseSlotPool responseSlotPool) {
        if (orderBatch != null) return;
        long first = 0, second = 0;
        switch (operation) {
            case PLACE -> first = decodedCommand.placeOrder().orderId();
            case CANCEL -> first = decodedCommand.cancelOrder().orderId();
            case REPLACE, AMEND -> {
                ReplaceOrderCheck value = orderCheckState.orderCheck;
                if (value != null) {
                    first = value.originalOrderId();
                    second = value.command().orderId();
                }
            }
            case TRIGGER -> {
                if (orderCheckState.triggerOrderCheckOrder != null)
                    first = orderCheckState.triggerOrderCheckOrder.orderId();
            }
            default -> {}
        }
        settlementState.laneResultTarget.bind(first, second, responseSlotPool);
    }

    public com.surprising.aeron.service.order.OrderResultTarget laneResultTarget() {
        return settlementState.laneResultTarget.active() ? settlementState.laneResultTarget : null;
    }

    public Order laneResultOrder(long orderId) {
        return settlementState.laneResultTarget.order(orderId);
    }

    public String laneResultSymbol(long orderId) {
        return settlementState.laneResultTarget.instrumentId(orderId);
    }

    public boolean laneResultPrepared() {
        return settlementState.laneResultTarget.prepared();
    }

    public byte[] lanePreparedResponse() {
        return settlementState.laneResultTarget.preparedResponse();
    }

    public int lanePreparedResponseLength() {
        return settlementState.laneResultTarget.preparedResponseLength();
    }

    public void transferLaneResponseOwnership() {
        settlementState.laneResultTarget.transferResponseOwnership();
    }

    java.util.function.Supplier<?> gateOrderCheck(
            TradingCore owner,
            PlaceOrderCheckEvent orderCheck,
            int matcherShard,
            com.surprising.aeron.service.settlement.TradeSettlement settlement,
            java.util.function.Supplier<?> original) {
        matchingTasks.orderCheckMatching.prepare(
                owner, orderCheck, matcherShard, settlement, original);
        return matchingTasks.orderCheckMatching;
    }

    java.util.function.Supplier<?> preparePlaceMatching(
            TradingCore owner,
            int matcherShard,
            long userId,
            ResolvedPlaceOrder resolvedOrder,
            TradeSettlement direct) {
        matchingTasks.orderMatching.preparePlace(
                owner, matcherShard, userId, resolvedOrder, null, direct);
        return matchingTasks.orderMatching;
    }

    java.util.function.Supplier<?> prepareAdmittedPlaceMatching(
            TradingCore owner,
            int matcherShard,
            long userId,
            Order admittedOrder,
            TradeSettlement direct) {
        matchingTasks.orderMatching.preparePlace(
                owner, matcherShard, userId, null, admittedOrder, direct);
        return matchingTasks.orderMatching;
    }

    java.util.function.Supplier<?> prepareCancelMatching(
            TradingCore owner,
            int matcherShard,
            long orderId,
            long userId,
            String instrumentId,
            TradeSettlement direct) {
        matchingTasks.orderMatching.prepareCancel(
                owner, matcherShard, orderId, userId, instrumentId, direct);
        return matchingTasks.orderMatching;
    }

    java.util.function.Supplier<?> prepareReplaceMatching(
            TradingCore owner,
            int matcherShard,
            long orderId,
            long userId,
            long originalOrderId,
            String instrumentId,
            ResolvedPlaceOrder replacement,
            TradeSettlement direct) {
        matchingTasks.orderMatching.prepareReplace(
                owner,
                matcherShard,
                orderId,
                userId,
                originalOrderId,
                instrumentId,
                replacement,
                direct);
        return matchingTasks.orderMatching;
    }

    void matcherPreCancellations(List<CancellationOrder> orders) {
        matchingTasks.matcherPreCancellations = Objects.requireNonNull(orders);
    }

    java.util.function.Supplier<?> prepareControlMatching(
            TradingCore owner, List<CancellationOrder> orders) {
        matchingTasks.controlMatching.prepare(owner, orders);
        return matchingTasks.controlMatching;
    }

    exchange.core2.core.common.MatcherResult applyMatcherPreCancellations(
            TradingCore owner, int shard, long logicalOrderId, TradeSettlement target) {
        for (int index = 0; index < matchingTasks.matcherPreCancellations.size(); index++) {
            var cancellation = matchingTasks.matcherPreCancellations.get(index);
            var result =
                    owner.matchingAdapter()
                            .cancelDirectPrefix(
                                    command.header().submittedAtEpochMillis(),
                                    cancellation.userId(),
                                    cancellation.orderId(),
                                    cancellation.symbolId());
            boolean accepted =
                    result.resultCode() == exchange.core2.core.common.cmd.CommandResultCode.SUCCESS
                            || result.resultCode()
                                    == exchange.core2.core.common.cmd.CommandResultCode.ACCEPTED;
            if (accepted) target.recordDirectPreCancellation(cancellation.orderId());
            else
                return owner.matchingAdapter()
                        .publishDirectPrefixFailure(
                                shard,
                                coreSequence,
                                command.header().commandId(),
                                logicalOrderId,
                                result,
                                target);
        }
        return null;
    }

    public void deferControl(java.util.function.BooleanSupplier work) {
        CoreGuards.rejectStateIf(
                commitControl.controlWork != null, "command already has pending work");
        commitControl.controlWork = Objects.requireNonNull(work);
    }

    public com.surprising.aeron.service.settlement.ContractExpirySettlementService.SettlementWork
            settlementWork() {
        return commitControl.reusableSettlementWork;
    }

    public void settlementWork(
            com.surprising.aeron.service.settlement.ContractExpirySettlementService.SettlementWork
                    work) {
        commitControl.reusableSettlementWork = Objects.requireNonNull(work);
    }

    public void deferSettlementControl(
            OrderCommitService coordinator,
            com.surprising.aeron.service.settlement.ContractExpirySettlementService.SettlementWork
                    work) {
        CoreGuards.rejectStateIf(
                commitControl.controlWork != null, "command already has pending work");
        commitControl.settlementControl.prepare(coordinator, work);
        commitControl.controlWork = commitControl.settlementControl;
    }

    public com.surprising.aeron.service.liquidation.LiquidationService.ExecutionCheck
            liquidationCheck() {
        if (commitControl.liquidationCheck == null)
            commitControl.liquidationCheck =
                    new com.surprising.aeron.service.liquidation.LiquidationService
                            .ExecutionCheck();
        return commitControl.liquidationCheck;
    }

    public com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork
            liquidationWork() {
        return commitControl.reusableLiquidationWork;
    }

    public void liquidationWork(
            com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork work) {
        commitControl.reusableLiquidationWork = Objects.requireNonNull(work);
    }

    public void deferLiquidationExecutionControl(
            OrderCommitService coordinator,
            com.surprising.aeron.service.liquidation.LiquidationService.ExecutionWork work,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreLiquidationProgressView progress) {
        CoreGuards.rejectStateIf(
                commitControl.controlWork != null, "command already has pending work");
        commitControl.liquidationExecutionControl.prepare(coordinator, work, progress);
        commitControl.controlWork = commitControl.liquidationExecutionControl;
    }

    OrderCommand initialize(
            long sequence,
            Operation operation,
            CoreMessage command,
            CommandFingerprint fingerprint,
            List<Long> preMatchingCancellationOrderIds,
            DecodedOrderCommand decodedCommand,
            ReplaceOrderCheck orderCheck) {
        if (sequence <= 0
                || operation == null
                || command == null
                || preMatchingCancellationOrderIds == null
                || fingerprint == null
                || decodedCommand == null
                || command.header().kind()
                        != com.surprising.aeron.protocol.CoreProtocolModels.WireMessageKind
                                .COMMAND) {
            throw new IllegalArgumentException("invalid pending matching request");
        }
        if (!command.header().hasCommandId()) throw new NullPointerException("commandId");
        clear();
        this.coreSequence = sequence;
        claimed = true;
        orderBatch = null;
        this.operation = operation;
        this.command = command;
        this.fingerprint = fingerprint;
        orderCheckState.preMatchingCancellationOrderIds =
                retainCancellationIds(preMatchingCancellationOrderIds);
        this.decodedCommand = decodedCommand;
        orderCheckState.orderCheck = orderCheck;
        commitControl.commitFenceTimestamp = 0;
        commitControl.commitFenceClusterPosition = 0;
        commitControl.commitFenceEstablished = false;
        settlementState.settlementContinuation = null;
        clearPlaceReferences();
        orderCheckState.replacementOrderCheck = null;
        settlementState.settlementPlan = null;
        orderCheckState.triggerOrderCheckOrder = null;
        orderCheckState.sourceTrigger = null;
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_ADMITTED;
        clearDeferredMatching();
        crossShardCancellationStarted = false;
        clusterIndependent = false;
        settlementState.ledgerDispatchClosed = false;
        realtimeTakerOrder = null;
        settlementState.pipelinedSettlementCounted = false;
        matchingTasks.cachedMatcherShard = -1;
        return this;
    }

    OrderCommand withPreMatchingCancellations(List<Long> orderIds) {
        orderCheckState.preMatchingCancellationOrderIds = retainCancellationIds(orderIds);
        return this;
    }

    private static List<Long> retainCancellationIds(List<Long> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) return List.of();
        if (orderIds instanceof ImmutableLongArrayList) return orderIds;
        return List.copyOf(orderIds);
    }

    OrderCommand withOrderCheck(ReplaceOrderCheck nextOrderCheck) {
        orderCheckState.orderCheck = nextOrderCheck;
        return this;
    }

    public void establishCommitFence(long clusterTimestamp, long clusterPosition) {
        CoreGuards.rejectIf(
                clusterTimestamp < 0 || clusterPosition < 0,
                "matching commit fence cannot be negative");
        if (commitControl.commitFenceEstablished) return;
        commitControl.commitFenceTimestamp = clusterTimestamp;
        commitControl.commitFenceClusterPosition = clusterPosition;
        commitControl.commitFenceEstablished = true;
    }

    public long sequence() {
        return coreSequence;
    }

    public ReplaceOrderCheck matchingOrderCheck() {
        return orderCheckState.orderCheck;
    }

    com.surprising.aeron.service.order.ReplaceOrderCheckEvent replacementOrderCheck() {
        return orderCheckState.replacementOrderCheck;
    }

    void replacementOrderCheck(com.surprising.aeron.service.order.ReplaceOrderCheckEvent event) {
        if (event == null
                || orderCheckState.replacementOrderCheck != null
                || operation != Operation.AMEND && operation != Operation.REPLACE)
            throw new IllegalStateException("invalid replacement admissionState.admission slot");
        orderCheckState.replacementOrderCheck = event;
    }

    com.surprising.aeron.service.order.ReplaceOrderCheckEvent takeReplaceOrderCheck() {
        var value = orderCheckState.replacementOrderCheck;
        orderCheckState.replacementOrderCheck = null;
        return value;
    }

    public com.surprising.aeron.service.settlement.TradeSettlement settlementEvent() {
        return settlementState.settlementContinuation;
    }

    public com.surprising.aeron.service.settlement.TradeSettlement takeSettlementEvent() {
        var value = settlementEvent();
        settlementState.settlementContinuation = null;
        return value;
    }

    public com.surprising.aeron.service.settlement.TradeSettlementPlan settlementPlan() {
        return settlementState.settlementPlan;
    }

    public PlaceOrderCheckEvent placeOrderCheck() {
        return orderCheckState.placeOrderCheck;
    }

    public boolean hasLaneContinuation() {
        return settlementState.settlementContinuation != null;
    }

    public boolean laneContinuationComplete() {
        if (!hasLaneContinuation()) return false;
        return settlementState.settlementContinuation.complete();
    }

    PlaceOrderCheckEvent takePlaceOrderCheck() {
        PlaceOrderCheckEvent value = orderCheckState.placeOrderCheck;
        orderCheckState.placeOrderCheck = null;
        return value;
    }

    public void placeOrderCheck(PlaceOrderCheckEvent event) {
        if (event == null
                || orderCheckState.placeOrderCheck != null
                || operation != Operation.PLACE)
            throw new IllegalStateException("invalid place admissionState.admission continuation");
        orderCheckState.placeOrderCheck = event;
    }

    boolean placeOrderCheckOwnerCollected() {
        return orderCheckState.placeOrderCheckOwnerCollected;
    }

    void markPlaceOrderCheckOwnerCollected() {
        orderCheckState.placeOrderCheckOwnerCollected = true;
    }

    public ResolvedPlaceOrder realtimeResolvedTakerOrder() {
        return orderCheckState.realtimeResolvedTakerOrder;
    }

    public void realtimeResolvedTakerOrder(ResolvedPlaceOrder order) {
        orderCheckState.realtimeResolvedTakerOrder = order;
    }

    public com.surprising.aeron.model.CoreTriggerOrderState sourceTrigger() {
        return orderCheckState.sourceTrigger;
    }

    public void sourceTrigger(com.surprising.aeron.model.CoreTriggerOrderState value) {
        CoreGuards.rejectStateIf(
                value == null || orderCheckState.sourceTrigger != null,
                "trigger receipt already bound");
        orderCheckState.sourceTrigger = value;
    }

    public Order triggerOrderCheckOrder() {
        return orderCheckState.triggerOrderCheckOrder;
    }

    void triggerOrderCheck(Order order) {
        if (operation != Operation.TRIGGER
                || order == null
                || orderCheckState.triggerOrderCheckOrder != null)
            throw new IllegalStateException("invalid trigger admissionState.admission");
        orderCheckState.triggerOrderCheckOrder = order;
    }

    public boolean isMatchingSubmitted() {
        return matchingTasks.matchingLifecycle >= MatchingTasks.MATCHING_SUBMITTED;
    }

    public String matchingLifecycleName() {
        return switch (matchingTasks.matchingLifecycle) {
            case MatchingTasks.MATCHING_ADMITTED -> "ADMITTED";
            case MatchingTasks.MATCHING_DEFERRED -> "DEFERRED";
            case MatchingTasks.MATCHING_SUBMITTED -> "SUBMITTED";
            case MatchingTasks.MATCHER_DONE -> "MatchingTasks.MATCHER_DONE";
            case MatchingTasks.LANES_DONE -> "MatchingTasks.LANES_DONE";
            case MatchingTasks.COMMITTED -> "MatchingTasks.COMMITTED";
            default -> "UNKNOWN";
        };
    }

    public void matchingSubmitted() {
        // 跨分片控制结果可能先于提交游标释放而可见。
        if (matchingTasks.matchingLifecycle >= MatchingTasks.MATCHER_DONE) return;
        CoreGuards.rejectStateIf(isMatchingSubmitted(), "matching command was submitted twice");
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_SUBMITTED;
    }

    public void settlement(
            com.surprising.aeron.service.settlement.TradeSettlement event,
            com.surprising.aeron.service.settlement.TradeSettlementPlan plan) {
        CoreGuards.rejectStateIf(
                event == null || plan == null || hasLaneContinuation(),
                "invalid matcher settlement continuation");
        settlementState.settlementContinuation = event;
        settlementState.settlementPlan = plan;
    }

    void clearReferences() {
        coreSequence = 0;
        orderBatch = null;
        operation = null;
        command = null;
        fingerprint = null;
        orderCheckState.preMatchingCancellationOrderIds = List.of();
        decodedCommand = null;
        orderCheckState.orderCheck = null;
        settlementState.settlementContinuation = null;
        clearPlaceReferences();
        orderCheckState.replacementOrderCheck = null;
        settlementState.settlementPlan = null;
        orderCheckState.triggerOrderCheckOrder = null;
        orderCheckState.sourceTrigger = null;
        clearLiquidationReferences();
        realtimeTakerOrder = null;
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_ADMITTED;
        clearDeferredMatching();
        matchingTasks.cachedMatcherShard = -1;
    }

    void deferMatching(
            long clusterTimestamp, long clusterPosition, TradingCore.SourceKey sourceKey) {
        CoreGuards.rejectStateIf(
                matchingTasks.matchingLifecycle != MatchingTasks.MATCHING_ADMITTED
                        || sourceKey == null,
                "invalid deferred matching transition");
        orderCheckState.deferredClusterTimestamp = clusterTimestamp;
        orderCheckState.deferredClusterPosition = clusterPosition;
        orderCheckState.deferredSourceKey = sourceKey;
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_DEFERRED;
    }

    void activateDeferredMatching() {
        CoreGuards.rejectStateIf(
                matchingTasks.matchingLifecycle != MatchingTasks.MATCHING_DEFERRED,
                "matching command is not deferred");
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_ADMITTED;
        clearDeferredMatching();
    }

    boolean deferredMatching() {
        return matchingTasks.matchingLifecycle == MatchingTasks.MATCHING_DEFERRED;
    }

    void committed() {
        matchingTasks.matchingLifecycle = MatchingTasks.COMMITTED;
    }

    long deferredClusterTimestamp() {
        CoreGuards.rejectStateIf(!deferredMatching(), "matching command is not deferred");
        return orderCheckState.deferredClusterTimestamp;
    }

    long deferredClusterPosition() {
        CoreGuards.rejectStateIf(!deferredMatching(), "matching command is not deferred");
        return orderCheckState.deferredClusterPosition;
    }

    TradingCore.SourceKey deferredSourceKey() {
        CoreGuards.rejectStateIf(!deferredMatching(), "matching command is not deferred");
        return orderCheckState.deferredSourceKey;
    }

    void cachedMatcherShard(int shard) {
        CoreGuards.rejectIf(shard < 0, "matcher shard cannot be negative");
        matchingTasks.cachedMatcherShard = shard;
    }

    void countPipelinedSettlement() {
        settlementState.pipelinedSettlementCounted = true;
    }

    public boolean takePipelinedSettlementCounted() {
        boolean value = settlementState.pipelinedSettlementCounted;
        settlementState.pipelinedSettlementCounted = false;
        return value;
    }

    public long commitFenceTimestamp() {
        CoreGuards.rejectStateIf(
                !commitControl.commitFenceEstablished, "matching commit fence is not established");
        return commitControl.commitFenceTimestamp;
    }

    public long commitFenceClusterPosition() {
        CoreGuards.rejectStateIf(
                !commitControl.commitFenceEstablished, "matching commit fence is not established");
        return commitControl.commitFenceClusterPosition;
    }

    /** 命令槽支持的业务动作类别，不混用为产品线或 Matcher 结果类型。 */
    public enum Operation {
        PLACE,
        CANCEL,
        REPLACE,
        AMEND,
        TRIGGER,
        LIQUIDATION,
        LIQUIDATION_BATCH,
        SETTLEMENT
    }

    public void claimMatcherSubmission(int shardId) {
        CoreGuards.rejectStateIf(
                !claimed
                        || shardId < 0
                        || matchingTasks.submittedMatcherShard != -1
                        || matchingTasks.completedMatchingResult != null,
                "matcher command token is already routed or inactive");
        matchingTasks.submittedMatcherShard = shardId;
    }

    @Override
    public void releaseMatcherSubmission(int shardId) {
        CoreGuards.rejectStateIf(
                matchingTasks.submittedMatcherShard != shardId,
                "matcher completion belongs to another shard");
        matchingTasks.submittedMatcherShard = -1;
    }

    long coreSequence() {
        return claimed ? coreSequence : 0;
    }

    public void publishMatcherResult(int shardId, OrderMatchingResult.Control result) {
        CoreGuards.rejectStateIf(
                result == null
                        || result.nativeCoreSequence() != coreSequence
                        || matchingTasks.completedMatchingResult != null,
                "invalid matcher result publication");
        releaseMatcherSubmission(shardId);
        matchingTasks.completedMatchingResult = result;
    }

    void publishMatchingCompletion(OrderMatchingResult.Control result) {
        CoreGuards.rejectStateIf(
                result == null || result.nativeCoreSequence() != coreSequence,
                "invalid matching completion");
        if (matchingTasks.completedMatchingResult == null)
            matchingTasks.completedMatchingResult = result;
    }

    public OrderMatchingResult.Control takeMatchingCompletion() {
        OrderMatchingResult.Control result = matchingTasks.completedMatchingResult;
        // 空探查不写回 null，避免擦掉随后到来的 Matcher 发布。
        if (result != null) matchingTasks.completedMatchingResult = null;
        return result;
    }

    public OrderMatchingResult.Control matchingCompletion() {
        return matchingTasks.completedMatchingResult;
    }

    public boolean hasMatchingCompletion() {
        return matchingTasks.completedMatchingResult != null;
    }

    public void suspendCommitContext(CommandResultBuilder resultBuilder, boolean snapshotDirty) {
        CoreGuards.rejectStateIf(
                resultBuilder == null || commitControl.commitContextActive,
                "invalid suspended sequence commit context");
        PrimitiveLongChangeSet reusableUserIds = commitControl.commitChangedUserIds;
        PrimitiveLongChangeSet reusableOrderIds = commitControl.commitChangedOrderIds;
        commitControl.commitChangedUserIds = resultBuilder.changedUserIds();
        commitControl.commitChangedOrderIds = resultBuilder.changedOrderIds();
        resultBuilder.changedUserIds(reusableUserIds);
        resultBuilder.changedOrderIds(reusableOrderIds);
        commitControl.commitSnapshotDirty = snapshotDirty;
        commitControl.commitContextActive = true;
    }

    public void restoreCommitContext(CommandResultBuilder resultBuilder) {
        requireCommit();
        CoreGuards.rejectStateIf(resultBuilder == null, "result builder is required");
        PrimitiveLongChangeSet committedUserIds = commitControl.commitChangedUserIds;
        PrimitiveLongChangeSet committedOrderIds = commitControl.commitChangedOrderIds;
        commitControl.commitChangedUserIds = resultBuilder.changedUserIds();
        commitControl.commitChangedOrderIds = resultBuilder.changedOrderIds();
        resultBuilder.changedUserIds(committedUserIds);
        resultBuilder.changedOrderIds(committedOrderIds);
    }

    PrimitiveLongChangeSet commitChangedUserIds() {
        return requiredCommit(commitControl.commitChangedUserIds);
    }

    PrimitiveLongChangeSet commitChangedOrderIds() {
        return requiredCommit(commitControl.commitChangedOrderIds);
    }

    public boolean commitSnapshotDirty() {
        requireCommit();
        return commitControl.commitSnapshotDirty;
    }

    public void clearCommitContext() {
        requireCommit();
        commitControl.commitChangedUserIds.clear();
        commitControl.commitChangedOrderIds.clear();
        commitControl.commitSnapshotDirty = false;
        commitControl.commitContextActive = false;
    }

    private void requireCommit() {
        CoreGuards.rejectStateIf(
                !commitControl.commitContextActive, "sequence commit context is missing");
    }

    private <T> T requiredCommit(T value) {
        requireCommit();
        return value;
    }

    public boolean hasCommitContext() {
        return commitControl.commitContextActive;
    }

    void rejectMatching(CoreResultCode resultCode) {
        CoreGuards.rejectStateIf(
                resultCode == null || matchingTasks.matchingRejection != null,
                "invalid matching rejection");
        matchingTasks.matchingRejection = resultCode;
    }

    public boolean hasMatchingRejection() {
        return matchingTasks.matchingRejection != null;
    }

    public CoreResultCode matchingRejection() {
        CoreGuards.rejectStateIf(
                matchingTasks.matchingRejection == null, "matching rejection is missing");
        return matchingTasks.matchingRejection;
    }

    public void result(OrderMatchingResult result, long expectedMask, long validLaneMask) {
        CoreGuards.rejectStateIf(
                result == null
                        || result.nativeCoreSequence() != coreSequence
                        || (expectedMask & ~validLaneMask) != 0
                        || matchingTasks.matchingResult != null,
                "invalid immutable matching result fanout");
        matchingTasks.matchingResult = result;
        settlementState.expectedLaneMask = expectedMask;
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHER_DONE;
    }

    void resetMatchingContinuation() {
        matchingTasks.completedMatchingResult = null;
    }

    public void includeControlLanes(long laneMask, long validLaneMask) {
        CoreGuards.rejectStateIf(
                matchingTasks.matchingResult == null
                        || settlementState.completedLaneMask != 0
                        || (laneMask & ~validLaneMask) != 0,
                "invalid synchronous control lane participants");
        settlementState.expectedLaneMask |= laneMask;
    }

    public void completeLanes(long laneMask) {
        if (matchingTasks.matchingResult == null
                || (laneMask & ~settlementState.expectedLaneMask) != 0
                || (settlementState.completedLaneMask & laneMask) != 0) {
            throw new IllegalStateException(
                    "duplicate or unexpected account lane completion"
                            + " laneMask="
                            + laneMask
                            + " expected="
                            + settlementState.expectedLaneMask
                            + " completed="
                            + settlementState.completedLaneMask);
        }
        settlementState.completedLaneMask |= laneMask;
        if (matchingTasks.matchingResult != null
                && settlementState.completedLaneMask == settlementState.expectedLaneMask) {
            matchingTasks.matchingLifecycle = MatchingTasks.LANES_DONE;
        }
    }

    public boolean complete() {
        return matchingTasks.matchingResult != null
                && settlementState.completedLaneMask == settlementState.expectedLaneMask;
    }

    void clear() {
        clearMatchingControlContinuations();
        if (commitControl.reusableSettlementWork != null)
            commitControl.reusableSettlementWork.clearReferences();
        clearLiquidationReferences();
        commitControl.controlWork = null;
        commitControl.controlPending = false;
        commitControl.controlAccountsCommitted = false;
        commitControl.commitEvent = null;
        commitControl.resultData = null;
        claimed = false;
        settlementState.expectedLaneMask = 0;
        settlementState.completedLaneMask = 0;
        matchingTasks.completedMatchingResult = null;
        matchingTasks.matchingResult = null;
        matchingTasks.submittedMatcherShard = -1;
        commitControl.commitChangedUserIds.clear();
        commitControl.commitChangedOrderIds.clear();
        commitControl.commitSnapshotDirty = false;
        commitControl.commitContextActive = false;
        matchingTasks.matchingRejection = null;
        clearPlaceReferences();
        orderCheckState.replacementOrderCheck = null;
        matchingTasks.matchingLifecycle = MatchingTasks.MATCHING_ADMITTED;
        clearDeferredMatching();
        matchingTasks.cachedMatcherShard = -1;
        settlementState.laneResultTarget.clear();
    }

    private void clearMatchingControlContinuations() {
        matchingTasks.orderCheckMatching.clear();
        commitControl.settlementControl.clear();
        commitControl.liquidationExecutionControl.clear();
        matchingTasks.orderMatching.clear();
        matchingTasks.controlMatching.clear();
        matchingTasks.matcherPreCancellations = List.of();
    }

    /** 普通单笔/替换命令的 Lane 结果目标，最多保留两个身份、可复用订单副本和一个响应租约。 */
    static final class LaneResultTarget
            implements com.surprising.aeron.service.order.OrderResultTarget {
        private final long[] ids = new long[2];
        private final Order[] orders = new Order[2];
        private final Order[] orderCopies = new Order[2];
        private final String[] symbols = new String[2];
        private int count;
        private int capturedMask;

        @Getter(value = AccessLevel.PACKAGE)
        private boolean prepared;

        private byte[] response;
        private int responseLength;
        private ResponseSlotPool responseSlotPool;
        private ResponseSlotPool.Slot responseSlot;

        void bind(long first, long second, ResponseSlotPool responseSlotPool) {
            clear();
            this.responseSlotPool = responseSlotPool;
            if (first <= 0) return;
            ids[0] = first;
            count = 1;
            if (second > 0 && second != first) {
                ids[1] = second;
                count = 2;
            }
        }

        boolean active() {
            return count != 0;
        }

        Order order(long id) {
            for (int index = 0; index < count; index++) if (ids[index] == id) return orders[index];
            return null;
        }

        String instrumentId(long id) {
            for (int index = 0; index < count; index++) if (ids[index] == id) return symbols[index];
            return null;
        }

        @Override
        public int resultCount() {
            return count;
        }

        @Override
        public boolean captureUnchangedResults() {
            return true;
        }

        @Override
        public boolean resultPrepared(int index) {
            return (capturedMask & (1 << index)) != 0;
        }

        @Override
        public long resultOrderId(int index) {
            return ids[index];
        }

        @Override
        public long resultOriginalOrderId(int index) {
            return 0;
        }

        @Override
        public void resultOrder(int index, Order order, String instrumentId) {
            orders[index] =
                    order == null
                            ? null
                            : (orderCopies[index] = order.copyIntoCommandSlot(orderCopies[index]));
            symbols[index] = instrumentId;
            capturedMask |= 1 << index;
        }

        @Override
        public boolean includeTerminalAfterImage() {
            return true;
        }

        @Override
        public void prepareResponse() {
            if (responseSlot != null) responseSlotPool.release(responseSlot);
            responseSlot = null;
            prepared = false;
            response = null;
            responseLength = 0;
            int validCount = 0;
            for (int i = 0; i < count; i++) {
                if (orders[i] != null) {
                    sources[validCount].set(orders[i], symbols[i]);
                    validCount++;
                }
            }
            if (validCount == 0) {
                response = TradingCore.EMPTY_RESPONSE_DATA;
                prepared = true;
                return;
            }
            try {
                boolean single = validCount == 1;
                var first = sources[0];
                var orderList =
                        single ? java.util.List.of(first) : java.util.List.of(first, sources[1]);
                int length =
                        single
                                ? com.surprising.aeron.protocol.CoreCommandResultCodec
                                        .encodedSingleOrderLength(first)
                                : com.surprising.aeron.protocol.CoreCommandResultCodec
                                        .encodedLength(orderList, java.util.List.of());
                responseSlot = responseSlotPool.acquireSlot(length);
                int encodedLength =
                        single
                                ? com.surprising.aeron.protocol.CoreCommandResultCodec
                                        .encodeSingleOrderInto(first, responseSlot.writer())
                                : com.surprising.aeron.protocol.CoreCommandResultCodec.encodeInto(
                                        orderList, java.util.List.of(), responseSlot.storage(), 0);
                responseLength = encodedLength;
                response = responseSlot.storage();
                prepared = true;
            } catch (RuntimeException | Error failure) {
                if (responseSlot != null) responseSlotPool.release(responseSlot);
                responseSlot = null;
                throw failure;
            }
        }

        private final com.surprising.aeron.service.result.OrderSource[] sources = {
            new com.surprising.aeron.service.result.OrderSource(),
            new com.surprising.aeron.service.result.OrderSource()
        };

        @Override
        public byte[] preparedResponse() {
            return response;
        }

        @Override
        public int preparedResponseLength() {
            return responseLength;
        }

        void transferResponseOwnership() {
            responseSlot = null;
            response = null;
            responseLength = 0;
        }

        void clear() {
            if (responseSlot != null && responseSlotPool != null) {
                responseSlotPool.release(responseSlot);
                responseSlot = null;
            }
            for (int i = 0; i < count; i++) {
                orders[i] = null;
                Order copy = orderCopies[i];
                if (copy != null) copy.clearCommandSlot();
                sources[i].clear();
                symbols[i] = null;
                ids[i] = 0;
            }
            count = 0;
            capturedMask = 0;
            prepared = false;
            response = null;
            responseLength = 0;
        }
    }

    private void clearPlaceReferences() {
        orderCheckState.placeOrderCheck = null;
        orderCheckState.placeOrderCheckOwnerCollected = false;
        orderCheckState.realtimeResolvedTakerOrder = null;
    }

    private void clearLiquidationReferences() {
        if (commitControl.reusableLiquidationWork != null)
            commitControl.reusableLiquidationWork.clearReferences();
        if (commitControl.liquidationCheck != null)
            commitControl.liquidationCheck.clearReferences();
    }

    private void clearDeferredMatching() {
        orderCheckState.deferredClusterTimestamp = 0;
        orderCheckState.deferredClusterPosition = 0;
        orderCheckState.deferredSourceKey = null;
    }
}
