package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.aeron.service.matcher.*;
import com.surprising.aeron.service.result.*;
import com.surprising.aeron.support.collection.PrimitiveLongChangeSet;
import exchange.core2.core.common.MatcherEventType;
import exchange.core2.core.common.MatcherResult.MatcherEvent;
import java.util.*;
import java.util.function.*;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
public final class PendingOrderBatch
        implements OrderResultTarget, TradingOrderBatchCodec.ResultSource {
    public record Decision(
            com.surprising.aeron.service.order.OrderCheckService.Context context,
            long openInterestSteps,
            int baseAssetId,
            int quoteAssetId,
            int settleAssetId) {}

    public com.surprising.aeron.protocol.PlaceOrderCommand intent(int index) {
        return (com.surprising.aeron.protocol.PlaceOrderCommand) items.get(index).command;
    }

    public Decision decision(int index) {
        return preparedDecisions[index];
    }

    final Decision[] preparedDecisions;

    public ResolvedPlaceOrder resolvedOrderSlot(int index) {
        var slot = preparedOrders[index];
        if (slot == null) preparedOrders[index] = slot = new ResolvedPlaceOrder();
        return slot;
    }

    public Order captureAdmittedOrder(int index, Order order) {
        OrderBatchItem item = items.get(index);
        item.captureAdmittedOrder(order);
        return item.admittedOrder;
    }

    public int resultCount() {
        return items.size();
    }

    public long resultOrderId(int index) {
        return items.get(index).orderId();
    }

    public long resultOriginalOrderId(int index) {
        return items.get(index).originalOrderId();
    }

    public void resultOrder(int index, Order order, String instrumentId) {
        var item = items.get(index);
        item.captureResultOrder(order);
        item.resultOrderSymbol = instrumentId;
        item.laneResultPrepared = true;
    }

    @Override
    public boolean captureUnchangedResults() {
        // 各项由所属账户提供结果，未变化或拒绝项也如此，避免 Owner 再查发布表。
        return true;
    }

    @Override
    public boolean resultPrepared(int index) {
        return items.get(index).laneResultPrepared;
    }

    @Override
    public void matcherResult(int index, boolean accepted) {
        int itemIndex = kind == OrderBatchKind.CANCEL ? cancellationChunkStart + index : index;
        OrderBatchItem item = items.get(itemIndex);
        item.status = accepted ? ResponseStatus.APPLIED : ResponseStatus.REJECTED;
        item.resultCode = accepted ? CoreResultCode.NONE : CoreResultCode.MATCHING_REJECTED;
    }

    @Getter(onMethod_ = {@Override})
    byte[] preparedResponse;

    @Getter(onMethod_ = {@Override})
    int preparedResponseLength;

    private final ResponseSlotPool responseSlotPool;
    private ResponseSlotPool.Slot preparedResponseSlot;
    PendingOrderBatch previousBatch, nextBatch;

    @Override
    public void prepareResponse() {
        for (OrderBatchItem item : items)
            if (!item.laneResultPrepared || item.status == null) return;
        if (preparedResponseSlot != null) {
            responseSlotPool.release(preparedResponseSlot);
            preparedResponseSlot = null;
        }
        preparedResponse = null;
        preparedResponseLength = 0;
        try {
            int length = TradingOrderBatchCodec.encodedResultSourceLength(this);
            preparedResponseSlot = responseSlotPool.acquireSlot(length);
            int encodedLength =
                    TradingOrderBatchCodec.encodeResultSourceInto(
                            this, preparedResponseSlot.storage(), 0);
            preparedResponse = preparedResponseSlot.storage();
            preparedResponseLength = encodedLength;
        } catch (RuntimeException | Error failure) {
            if (preparedResponseSlot != null) responseSlotPool.release(preparedResponseSlot);
            preparedResponseSlot = null;
            throw failure;
        } finally {
            responseOrder.clear();
        }
    }

    void transferPreparedResponseOwnership() {
        preparedResponseSlot = null;
    }

    boolean hasPreparedResponseSlot() {
        return preparedResponseSlot != null;
    }

    public int size() {
        return items.size();
    }

    public long orderId(int index) {
        return items.get(index).orderId;
    }

    public long originalOrderId(int index) {
        return items.get(index).originalOrderId;
    }

    public long replacementOrderId(int index) {
        return items.get(index).replacementOrderId;
    }

    public ResponseStatus status(int index) {
        return items.get(index).status;
    }

    public CoreResultCode resultCode(int index) {
        return items.get(index).resultCode;
    }

    private final OrderSource responseOrder = new OrderSource();

    public com.surprising.aeron.protocol.CoreOrderStateSource order(int index) {
        OrderBatchItem item = items.get(index);
        responseOrder.set(item.resultOrder, item.resultOrderSymbol);
        return item.resultOrder == null ? null : responseOrder;
    }

    public int executionCount(int index) {
        return items.get(index).executionCount;
    }

    public void writeExecutions(int index, java.nio.ByteBuffer output) {
        OrderBatchItem item = items.get(index);
        for (int eventIndex = 0; eventIndex < item.executionEvents.size(); eventIndex++) {
            MatcherEvent event = item.executionEvents.get(eventIndex);
            if (event.eventType() != MatcherEventType.TRADE) continue;
            output.putLong(item.orderId)
                    .putLong(event.matchedOrderId())
                    .putLong(item.executionTakerUserId)
                    .putLong(event.matchedOrderUid())
                    .putLong(event.price())
                    .putLong(event.size());
        }
    }

    @Getter OrderBatchKind kind;
    DecodedOrderCommand decodedCommand;
    @Getter final ArrayList<OrderBatchItem> items;
    private final OrderBatchItem[] itemSlots;
    long clusterTimestamp;
    long clusterPosition;

    OrderCommand.Operation operation() {
        return switch (kind) {
            case PLACE -> OrderCommand.Operation.PLACE;
            case CANCEL -> OrderCommand.Operation.CANCEL;
            case AMEND -> OrderCommand.Operation.AMEND;
        };
    }

    final PrimitiveLongChangeSet changedUserIds;
    final PrimitiveLongChangeSet runtimeChangedOrderIds;
    @Setter int nextIndex;
    long tradeCount;
    int cancellationChunkStart;
    int cancellationChunkEnd;
    long sequence;
    List<Long> currentPreMatchingCancellationOrderIds = List.of();
    private byte commitState;
    int lifecycleFlags;
    private static final int ADMISSION_COLLECTED = 1;
    private static final int MATCHING_APPLIED = 1 << 1;
    private static final int PIPELINE_REGISTERED = 1 << 2;
    private static final int LANE_COMMIT_COMPLETED = 1 << 3;
    private static final int SETTLEMENTS_COLLECTED = 1 << 4;
    private static final int FINISHING = 1 << 6;
    private static final int LANE_CONTEXT_INITIALIZED = 1 << 7;
    private static final int ACTIVATED = 1 << 8;
    @Getter boolean pipelined;
    boolean sequentialOrderCheck;
    @Getter Throwable pipelinedMatchingFailure;
    @Getter com.surprising.aeron.service.settlement.TradeSettlement settlementEvent;
    @Getter PlaceBatchCheckEvent placeBatchOrderCheckEvent;
    final ResolvedPlaceOrder[] preparedOrders;
    final long[] preparedClientKeyValues;
    final Order[] preparedAdmittedOrders;
    long[] preparedCancellationOrderIds;
    final ArrayList<String> preparedSymbols;
    final Decision[] preparedContextDecisions;
    long observedSettlementLaneMask;
    long actualLaneMask;
    // 顺序路径同一时刻只有一个子项等待账户发布，直接持有其事件，不复制执行状态。
    @Getter com.surprising.aeron.service.settlement.TradeSettlement itemSettlementEvent;
    @Getter com.surprising.aeron.service.order.ReplaceOrderCheck replacementOrderCheck;
    com.surprising.aeron.service.order.ReplaceOrderCheckEvent replacementOrderCheckEvent;
    @Getter java.util.function.BooleanSupplier itemOrderCheck;
    long itemOrderCheckRevision;
    @Getter com.surprising.aeron.service.core.change.AccountPartitionCommit laneCommitEvent;
    @Getter @Setter OrderMatchingResult lastMatchingResult;
    final com.surprising.aeron.service.matcher.OrderMatchingResult.Control noNativeCommandResult =
            new com.surprising.aeron.service.matcher.OrderMatchingResult.Control(
                    true, "NO_NATIVE_COMMAND");
    final BatchPlaceReservation placeReservation = new BatchPlaceReservation();
    final OrderBatchProcessor.PipelinedPlaceBatchSubmission pipelinedPlaceBatchSubmission =
            new OrderBatchProcessor.PipelinedPlaceBatchSubmission();
    final OrderBatchProcessor.CancelBatchChunkSubmission cancelBatchChunkSubmission =
            new OrderBatchProcessor.CancelBatchChunkSubmission();
    private static final byte COMMIT_WAITING = 0;
    private static final byte COMMIT_PREDISPATCHED = 1;
    private static final byte COMMITTING = 2;

    boolean canPredispatch() {
        return commitState == COMMIT_WAITING;
    }

    public boolean commitStarted() {
        return commitState == COMMITTING;
    }

    void markPredispatched() {
        CoreGuards.rejectStateIf(!canPredispatch(), "batch Lane work already owned");
        commitState = COMMIT_PREDISPATCHED;
    }

    void beginCommit() {
        CoreGuards.rejectStateIf(commitStarted(), "batch commit already started");
        commitState = COMMITTING;
    }

    private boolean has(int bit) {
        return (lifecycleFlags & bit) != 0;
    }

    private void set(int bit, boolean value) {
        if (value) lifecycleFlags |= bit;
        else lifecycleFlags &= ~bit;
    }

    boolean orderCheckCollected() {
        return has(ADMISSION_COLLECTED);
    }

    void orderCheckCollected(boolean value) {
        set(ADMISSION_COLLECTED, value);
    }

    public boolean matchingApplied() {
        return has(MATCHING_APPLIED);
    }

    public void matchingApplied(boolean value) {
        set(MATCHING_APPLIED, value);
    }

    boolean pipelineRegistered() {
        return has(PIPELINE_REGISTERED);
    }

    void pipelineRegistered(boolean value) {
        set(PIPELINE_REGISTERED, value);
    }

    boolean laneCommitCompleted() {
        return has(LANE_COMMIT_COMPLETED);
    }

    void laneCommitCompleted(boolean value) {
        set(LANE_COMMIT_COMPLETED, value);
    }

    boolean settlementsCollected() {
        return has(SETTLEMENTS_COLLECTED);
    }

    void settlementsCollected(boolean value) {
        set(SETTLEMENTS_COLLECTED, value);
    }

    boolean finishing() {
        return has(FINISHING);
    }

    void finishing(boolean value) {
        set(FINISHING, value);
    }

    boolean laneContextInitialized() {
        return has(LANE_CONTEXT_INITIALIZED);
    }

    void laneContextInitialized(boolean value) {
        set(LANE_CONTEXT_INITIALIZED, value);
    }

    public boolean activated() {
        return has(ACTIVATED);
    }

    public void activated(boolean value) {
        set(ACTIVATED, value);
    }

    public PendingOrderBatch(int requestedCapacity, ResponseSlotPool responseSlotPool) {
        int capacity = Math.max(1, requestedCapacity);
        this.responseSlotPool =
                java.util.Objects.requireNonNull(responseSlotPool, "response slot pool");
        items = new ArrayList<>(capacity);
        itemSlots = new OrderBatchItem[capacity];
        changedUserIds = new PrimitiveLongChangeSet(capacity * 2);
        runtimeChangedOrderIds = new PrimitiveLongChangeSet(capacity * 2);
        preparedOrders = new ResolvedPlaceOrder[capacity];
        preparedDecisions = new Decision[capacity];
        preparedClientKeyValues = new long[capacity];
        preparedAdmittedOrders = new Order[capacity];
        preparedCancellationOrderIds = new long[preparedAdmittedOrders.length];
        preparedSymbols = new ArrayList<>(capacity);
        preparedContextDecisions = new Decision[capacity];
    }

    PendingOrderBatch initialize(OrderBatchKind kind, long clusterTimestamp, long clusterPosition) {
        this.kind = java.util.Objects.requireNonNull(kind, "batch kind");
        this.clusterTimestamp = clusterTimestamp;
        this.clusterPosition = clusterPosition;
        return this;
    }

    int capacity() {
        return preparedOrders.length;
    }

    void clearPreparedDecisionCache() {
        java.util.Arrays.fill(preparedContextDecisions, 0, preparedSymbols.size(), null);
        preparedSymbols.clear();
    }

    public void addItem(
            long orderId, long originalOrderId, long replacementOrderId, Object command) {
        int index = items.size();
        OrderBatchItem item = itemSlots[index];
        if (item == null)
            itemSlots[index] =
                    item =
                            new OrderBatchItem(
                                    orderId, originalOrderId, replacementOrderId, command);
        else item.initialize(orderId, originalOrderId, replacementOrderId, command);
        items.add(item);
    }

    void clear() {
        int preparedCount = items.size();
        for (OrderBatchItem item : items) item.clear();
        items.clear();
        decodedCommand = null;
        changedUserIds.clear();
        runtimeChangedOrderIds.clear();
        nextIndex = 0;
        tradeCount = 0;
        responseOrder.clear();
        if (preparedResponseSlot != null) responseSlotPool.release(preparedResponseSlot);
        preparedResponseSlot = null;
        preparedResponse = null;
        preparedResponseLength = 0;
        cancellationChunkStart = cancellationChunkEnd = 0;
        sequence = 0;
        currentPreMatchingCancellationOrderIds = List.of();
        commitState = COMMIT_WAITING;
        pipelined = false;
        sequentialOrderCheck = false;
        pipelinedMatchingFailure = null;
        settlementEvent = null;
        placeBatchOrderCheckEvent = null;
        for (int index = 0; index < preparedCount; index++) {
            if (preparedOrders[index] != null) preparedOrders[index].clear();
        }
        java.util.Arrays.fill(preparedDecisions, 0, preparedCount, null);
        java.util.Arrays.fill(preparedClientKeyValues, 0, preparedCount, 0);
        java.util.Arrays.fill(preparedAdmittedOrders, 0, preparedCount, null);
        clearPreparedDecisionCache();
        lifecycleFlags = 0;
        observedSettlementLaneMask = 0;
        actualLaneMask = 0;
        lastMatchingResult = null;
        noNativeCommandResult.clearCoreSequence();
        itemSettlementEvent = null;
        replacementOrderCheck = null;
        replacementOrderCheckEvent = null;
        itemOrderCheck = null;
        itemOrderCheckRevision = 0;
        laneCommitEvent = null;
        placeReservation.clear();
        pipelinedPlaceBatchSubmission.clear();
        cancelBatchChunkSubmission.clear();
        kind = null;
        clusterTimestamp = 0;
        clusterPosition = 0;
    }

    public boolean hasPendingLaneWork() {
        return laneCommitEvent != null || settlementEvent != null && !settlementsCollected();
    }

    public boolean laneWorkComplete() {
        if (itemSettlementEvent != null && !itemSettlementEvent.complete()) return false;
        if (laneCommitEvent != null && !laneCommitEvent.complete()) return false;
        if (settlementEvent != null && !settlementsCollected() && !settlementEvent.complete())
            return false;
        return true;
    }

    void collectChangedOrderIds(
            OrderBatchItem item, long takerUserId, OrderMatchingResult matchingResult) {
        changedUserIds.add(takerUserId);
        boolean recordOrders = kind == OrderBatchKind.PLACE || matchingResult.accepted();
        if (recordOrders) {
            runtimeChangedOrderIds.add(item.orderId());
            if (item.originalOrderId() > 0) runtimeChangedOrderIds.add(item.originalOrderId());
            if (item.replacementOrderId() > 0)
                runtimeChangedOrderIds.add(item.replacementOrderId());
        }
        var matcherEvents = matchingResult.matcherEvents();
        for (int index = 0; index < matcherEvents.size(); index++) {
            MatcherEvent event = matcherEvents.get(index);
            if (event.eventType() == MatcherEventType.TRADE) {
                changedUserIds.add(event.matchedOrderUid());
                if (recordOrders) runtimeChangedOrderIds.add(event.matchedOrderId());
            }
        }
        var cancellations = matchingResult.cancellations();
        for (int index = 0; index < cancellations.size(); index++) {
            OrderCancelResult cancellation = cancellations.get(index);
            if (cancellation.accepted()) runtimeChangedOrderIds.add(cancellation.orderId());
        }
    }

    public int itemCount() {
        return items.size();
    }

    /**
     * 顺序批量下单中一个当前项的准入和冻结任务。Owner 只推进原账本及控制邮箱，Lane 计算并冻结，订单租约保留在原批次槽。任务可复用，但必须等 Lane 释放并由控制调度器发布结果。
     */
    public static final class BatchPlaceReservation extends ResolvedPlaceOrder
            implements IntFunction<Object>, BooleanSupplier {
        private com.surprising.aeron.service.core.AccountBook accountBook;
        private com.surprising.aeron.service.core.identity.IdIndex identities;
        private Decision decision;
        private long sequence, userId, openInterestSteps;
        private UUID commandId;
        private Order admittedOrder;
        private PendingOrderBatch source;
        private int sourceIndex;
        @Getter private List<Long> closeCapacityCancellations = List.of();
        private volatile boolean completed = true;
        private boolean accountDispatched;

        public void prepare(
                com.surprising.aeron.service.core.AccountBook accountBook,
                com.surprising.aeron.service.core.identity.IdIndex identities,
                long sequence,
                long userId,
                UUID commandId,
                com.surprising.aeron.protocol.PlaceOrderCommand command,
                Decision decision,
                PendingOrderBatch source,
                int sourceIndex) {
            CoreGuards.rejectIf(
                    accountBook == null
                            || identities == null
                            || sequence <= 0
                            || userId <= 0
                            || commandId == null
                            || command == null
                            || decision == null
                            || source == null
                            || sourceIndex < 0,
                    "invalid batch place reservation");
            accountBook.assertOwner();
            CoreGuards.rejectStateIf(!completed, "Account Lane still owns this batch reservation");
            clear();
            this.decision = decision;
            this.source = source;
            this.sourceIndex = sourceIndex;
            initializeOrderIntent(
                    command, decision.context().instrument(), decision.context().symbolId());
            this.accountBook = accountBook;
            this.identities = identities;
            this.sequence = sequence;
            this.userId = userId;
            this.commandId = commandId;
            if (decision.context().instrument().usesOpenInterestForUserLimit()
                    && !command.reduceOnly()) {
                this.openInterestSteps =
                        accountBook.ledgerOrderCheckOpenInterest(
                                decision.context().instrument().instrumentId());
            } else this.openInterestSteps = 0;
            accountDispatched = false;
            completed = false;
        }

        @Override
        public boolean getAsBoolean() {
            return pollOrderCheck();
        }

        public boolean pollOrderCheck() {
            accountBook.assertOwner();
            if (!accountDispatched) {
                accountBook.dispatchControlLanes(
                        accountBook.topology().accountLaneMask(userId), this);
                accountDispatched = true;
            }
            return accountBook.pollControlLanes();
        }

        @Override
        public Object apply(int laneId) {
            com.surprising.aeron.service.account.AccountPartition lane =
                    accountBook.currentLaneCommandScope();
            CoreGuards.rejectStateIf(
                    lane == null
                            || lane.laneId() != laneId
                            || laneId != accountBook.topology().accountLaneId(userId),
                    "batch place reservation requires its Account Lane");
            long identity = 0;
            try {
                com.surprising.aeron.service.order.OrderCheckService.resolveInto(
                        this, decision.context(), userId, intent());
                int assetId =
                        accountBook.productLine().isDerivative()
                                ? decision.settleAssetId()
                                : side()
                                                == com.surprising.aeron.protocol.CoreProtocolModels
                                                        .CoreOrderSide.BUY
                                        ? decision.quoteAssetId()
                                        : decision.baseAssetId();
                identity = identities.prepareClientKeyInLane(lane, userId, clientOrderId());
                long clientKey =
                        com.surprising.aeron.service.core.identity.IdIndex.clientKeyValue(identity);
                long positionKey =
                        identities.findPositionKeyValueInLane(
                                lane, userId, instrument(), positionSide());
                long required =
                        com.surprising.aeron.service.order.OrderCheckService
                                .requiredReservationPrepared(
                                        accountBook,
                                        lane,
                                        userId,
                                        this,
                                        openInterestSteps,
                                        clientKey,
                                        positionKey,
                                        decision.context().lifecycleSettled(),
                                        decision.context().fundingInProgress());
                com.surprising.aeron.service.position.Position position =
                        positionKey == 0 ? null : lane.position(positionKey);
                if (instrument().contractType().productLine().isDerivative()
                        && !reduceOnly()
                        && position != null
                        && position.signedQuantitySteps() != 0
                        && (position.signedQuantitySteps() > 0)
                                != (side()
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreOrderSide.BUY)) {
                    closeCapacityCancellations =
                            com.surprising.aeron.service.position.Position.CloseCapacity
                                    .conflictsFor(
                                            lane,
                                            userId,
                                            symbolId(),
                                            positionKey,
                                            positionSide(),
                                            side(),
                                            orderId(),
                                            quantitySteps());
                }
                accountBook.placePreparedOrder(
                        userId, this, commandId, required, clientKey, symbolId(), assetId);
                lane.markPendingReservation(orderId(), sequence);
                Order admitted = accountBook.laneDelta(laneId).orders().get(orderId());
                CoreGuards.rejectStateIf(admitted == null, "batch admission order is missing");
                admittedOrder = source.captureAdmittedOrder(sourceIndex, admitted);
                return null;
            } catch (RuntimeException | Error failure) {
                if (identity != 0)
                    identities.rollbackClientKeyInLane(lane, userId, clientOrderId(), identity);
                throw failure;
            } finally {
                completed = true;
            }
        }

        public Order admittedOrder() {
            CoreGuards.rejectStateIf(admittedOrder == null, "batch reservation has not completed");
            return admittedOrder;
        }

        public void clear() {
            if (!completed) return;
            clearResolvedOrder();
            accountBook = null;
            identities = null;
            decision = null;
            commandId = null;
            sequence = userId = openInterestSteps = 0;
            admittedOrder = null;
            source = null;
            sourceIndex = 0;
            closeCapacityCancellations = List.of();
            accountDispatched = false;
        }
    }
}
