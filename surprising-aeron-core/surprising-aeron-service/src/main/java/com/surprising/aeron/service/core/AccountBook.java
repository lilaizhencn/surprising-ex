package com.surprising.aeron.service.core;

import com.surprising.aeron.service.settlement.TradeSettlementChanges;
import com.surprising.aeron.service.settlement.TradeSettlementPlan;
import com.surprising.aeron.service.order.ReplaceOrderCheck;
import com.surprising.aeron.service.position.PositionIndexOps;
import com.surprising.aeron.service.order.ClientOrderIndexOps;
import com.surprising.aeron.service.liquidation.LiquidationIndexOps;
import com.surprising.aeron.service.trigger.TriggerOrderOperations;
import com.surprising.aeron.service.order.*;

import com.surprising.aeron.bootstrap.account.LaneThread;
import com.surprising.aeron.bootstrap.account.AccountLaneLifecycle;
import com.surprising.aeron.config.CoreRuntimeConfiguration;
import com.surprising.aeron.bootstrap.account.SettlementLaneWorker;
import com.surprising.aeron.config.CoreConfiguration;
import com.surprising.aeron.config.LaneTopology;
import com.surprising.aeron.config.TradingCpuAffinity;
import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreAlgoOrderState;
import com.surprising.aeron.model.CoreCancelAllAfterKey;
import com.surprising.aeron.model.CoreCancelAllAfterState;
import com.surprising.aeron.model.CoreFeePolicyState;
import com.surprising.aeron.model.CoreLeverageKey;
import com.surprising.aeron.model.CoreOrderStatus;
import com.surprising.aeron.model.CoreRiskState;
import com.surprising.aeron.model.CoreTriggerOrderState;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.aeron.protocol.CoreCancelAllAfterCommand;
import com.surprising.aeron.protocol.CoreMarginMode;
import com.surprising.aeron.protocol.CoreOrderSide;
import com.surprising.aeron.protocol.CorePositionMode;
import com.surprising.aeron.protocol.CorePositionSide;
import com.surprising.aeron.protocol.CoreRiskScanControlView;
import com.surprising.aeron.protocol.CoreTriggerOrderStateView;
import com.surprising.aeron.protocol.UpdateRiskScanControlCommand;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.account.AccountLaneCommand;
import com.surprising.aeron.service.account.AccountBalance;
import com.surprising.aeron.service.account.AccountCommandService;
import com.surprising.aeron.service.account.AccountTransactionRollback;
import com.surprising.aeron.protocol.TransferFundsCommand;
import com.surprising.aeron.service.account.UserAccount;
import com.surprising.aeron.service.core.change.AccountPartitionCommit;
import com.surprising.aeron.service.core.change.StateChangeBuffer;
import com.surprising.aeron.service.core.command.DirectCommandDispatcher;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.BizIndex;
import com.surprising.aeron.service.fee.FeePolicyBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.OrderFundsReservation.PendingTracker;
import com.surprising.aeron.service.order.PlaceOrderCheckEvent;
import com.surprising.aeron.service.order.PlaceBatchCheckEvent;
import com.surprising.aeron.service.order.PendingOrderBatch;
import com.surprising.aeron.service.order.ReplaceOrderCheckEvent;
import com.surprising.aeron.service.order.ResolvedPlaceOrder;
import com.surprising.aeron.service.order.OrderResultTarget;
import com.surprising.aeron.service.order.Order;
import com.surprising.aeron.service.order.OrderFundsReservation;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.realtime.TradingRealtimeBoundary;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.risk.RiskScanner;
import com.surprising.aeron.service.risk.RiskMarginCalculator;
import com.surprising.aeron.service.settlement.TradeSettlement;
import com.surprising.aeron.service.snapshot.state.AccountLaneSnapshot;
import com.surprising.aeron.service.snapshot.state.SnapshotWriter;
import com.surprising.aeron.service.treasury.CoreTreasuryState;
import com.surprising.aeron.service.treasury.FundsTotal;
import com.surprising.aeron.service.treasury.SystemLedgerCommand;
import com.surprising.aeron.service.treasury.SystemFunds;
import com.surprising.aeron.support.concurrent.LaneSequenceQueue;
import com.surprising.product.api.ProductLine;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.agrona.collections.Long2LongHashMap;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;
import org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap;
import org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap;
import org.eclipse.collections.impl.set.mutable.primitive.IntHashSet;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** 交易账户与账本的运行时：按产品线和 Lane 保存可变业务状态，Owner 负责命令交接、变化收集和完成水位。 */
@Accessors(fluent = true, chain = false)
public final class AccountBook implements AutoCloseable {
    @Getter
    final OrderFundsReservation.PendingTracker pendingReservations = new OrderFundsReservation.PendingTracker(this);
    @Getter
    ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
    long revision;
    @Getter
    final LaneTopology topology;
    final AccountPartition[] accountLanes;
    final AccountLaneLifecycle laneLifecycle;
    final IntObjectHashMap<MarkPrice> markPrices = new IntObjectHashMap<>();
    final SystemFunds systemFunds = new SystemFunds();
    final IntObjectHashMap<CoreInstrument> instruments = new IntObjectHashMap<>();
    final LongHashSet changedUsers = new LongHashSet();
    final StateChangeBuffer.OwnerIndexed<Order, Void> changedOrders =
            new StateChangeBuffer.OwnerIndexed<>(new StateChangeBuffer.Orders());
    final LongHashSet changedReservations = new LongHashSet();
    @Getter
    final StateChangeBuffer.Indexed<RiskMarginCalculator.Snapshot, Boolean> changedRiskSnapshots =
            new StateChangeBuffer.Indexed<>();
    @Getter
    final AccountTransactionRollback accountRollback;
    volatile Thread owner;
    private static final java.lang.invoke.VarHandle OWNER_THREAD;
    static final org.eclipse.collections.impl.list.mutable.primitive.LongArrayList EMPTY_POSITION_KEYS =
            new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList(0);
    final IntObjectHashMap<RiskScanner.State> riskScans = new IntObjectHashMap<>();
    SystemLedgerCommand ledgerControl;
    final Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimers = new HashMap<>();
    volatile FeePolicyBook feePolicies = FeePolicyBook.EMPTY;
    BizIndex bizIndex;
    IdIndex indexIdentities;
    final LongHashSet riskPositionIdentities = new LongHashSet();
    long nextLiquidationId = 1;
    long marketRevision;
    CoreRiskScanControlView riskScanControl = CoreRiskState.defaultScanControl();
    boolean balancesChanged;
    final org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap metadataOrderUsers =
            new org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap();
    final org.eclipse.collections.api.block.procedure.primitive.LongObjectProcedure<Order>
            captureMetadataUser = (id, order) -> {
                if (order != null && metadataOrderUsers.containsKey(id)) metadataOrderUsers.put(id, order.userId());
            };
    final org.eclipse.collections.api.block.procedure.primitive.LongLongProcedure
            captureActiveMetadataUser = (id, userId) -> {
                if (userId != 0) return;
                var route = bizIndex.activeOrders().activeOrderRoute(id);
                if (route != null) metadataOrderUsers.put(id, route.userId());
            };
    final StateChangeBuffer.OwnerIndexed<Position, Position.IndexValue> changedPositions =
            new StateChangeBuffer.OwnerIndexed<>(new StateChangeBuffer.Positions());
    final StateChangeBuffer<RiskScanner.LiquidationOrder> changedLiquidations = new StateChangeBuffer<>();
    final IntHashSet changedMarkPrices = new IntHashSet();
    final IntHashSet changedRiskScans = new IntHashSet();
    final HashSet<CoreLeverageKey> changedLeverages = new HashSet<>();
    final StateChangeBuffer<CoreAlgoOrderState> changedAlgoOrders = new StateChangeBuffer<>();
    final HashSet<CoreCancelAllAfterKey> changedCancelAllAfterTimers = new HashSet<>();
    final StateChangeBuffer<CoreTriggerOrderState> changedTriggerOrders = new StateChangeBuffer<>();
    final LongHashSet changedFeePolicies = new LongHashSet();
    TradingRealtimeBoundary.StateCapture realtimeCapture;

    static final int CHANGE_KEY_COMPACTION_THRESHOLD = 512;
    static final int COMMITTED_SEQUENCE_STRIDE = 16;
    static final VarHandle COMMITTED_SEQUENCES = MethodHandles.arrayElementVarHandle(long[].class);
    static final int EVENT_POOL_INITIAL_CAPACITY = 1024;
    static final int EVENT_POOL_PREALLOCATE_COUNT = 512;

    final CoreRuntimeConfiguration configuration;
    final org.eclipse.collections.impl.list.mutable.primitive.LongArrayList[] laneUserScratch;
    final PaddedReadyMask accountOrderCheckReadyShards;
    final LaneSequenceQueue[] placeOrderCheckReadyQueues;
    final int[] accountLaneQueueHighWaterMarks;
    final long[] publishedLaneCommittedSlots;
    final long[] dispatchedLaneCommitSequences;
    final java.util.ArrayDeque<AccountPartitionCommit> laneCommitEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<PlaceOrderCheckEvent> placeOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<ReplaceOrderCheckEvent> replacementOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<PlaceBatchCheckEvent> placeBatchOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<TradeSettlement> matcherSettlementEventPool = new java.util.ArrayDeque<>();
    final AccountPartitionCommit.Delta[] laneDeltas;
    boolean orderBatchMutationScope;
    AccountPartition ownerLaneScope;
    TradeSettlementChanges ownerMatcherSettlementChangesScope;
    final TradeSettlementChanges[] matcherSettlementChangesRing;
    final int[] freeMatcherSettlementChangeSlots;
    int freeMatcherSettlementChangeCount;
    volatile long retiredOwnerSequence;
    final AccountCommandService.Dispatcher controlLanes;
    final PaddedReadyMask directSettlementReadyLanes;
    final PaddedReadyMask placeOrderCheckReadyLanes;
    final FundsTotal controlValidationFunds = new FundsTotal();
    final BizIndex.PositionUndo controlPositionUndo = new BizIndex.PositionUndo();
    boolean controlFundsValidated;
    private final TriggerOrderOperations triggerOps = new TriggerOrderOperations(this);
    private final AlgoOrderOperations algoOps = new AlgoOrderOperations(this);
    private final AccountMarketCatalog marketCatalog = new AccountMarketCatalog(this);
    private final AccountSnapshotViews snapshotViews = new AccountSnapshotViews(this);
    private final AccountOrderOperations orderOps = new AccountOrderOperations(this);
    private final AccountStateChangeTracker stateChanges = new AccountStateChangeTracker(this);
    private final AccountLaneCoordinator laneCoordinator = new AccountLaneCoordinator(this);
    private final AccountEntityQueries entityQueries = new AccountEntityQueries(this);
    private final AccountEntityMutations entityMutations = new AccountEntityMutations(this);

    static {
        try { OWNER_THREAD = java.lang.invoke.MethodHandles.lookup().findVarHandle(AccountBook.class, "owner", Thread.class); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }

    public boolean accountLanesStarted() { return laneLifecycle.started(); }
    public long marketRevision() { return marketRevision; }
    public StateChangeBuffer<RiskScanner.LiquidationOrder> changedLiquidations() { return changedLiquidations; }
    public StateChangeBuffer<CoreAlgoOrderState> changedAlgoOrders() { return changedAlgoOrders; }
    public StateChangeBuffer<CoreTriggerOrderState> changedTriggerOrders() { return changedTriggerOrders; }
    public boolean orderBatchMutationScope() { return orderBatchMutationScope; }
    public TradingRealtimeBoundary.StateCapture realtimeCapture() { return realtimeCapture; }

    public void bindFactIndexes(BizIndex indexes, IdIndex identities) {
        assertOwner();
        bizIndex = java.util.Objects.requireNonNull(indexes);
        indexIdentities = java.util.Objects.requireNonNull(identities);
    }

    BizIndex bizIndex() {
        assertOwner();
        if (bizIndex == null) throw new IllegalStateException("position indexes are not bound");
        return bizIndex;
    }

    public com.surprising.aeron.service.core.index.LiquidationIndex.LiquidationRoute liquidationRoute(long id) {
        assertOwner(); return bizIndex == null ? null : bizIndex.liquidations().route(id);
    }

    public AccountBook() { this(CoreConfiguration.standaloneLaneTopology(), CoreRuntimeConfiguration.standalone()); }

    public AccountBook(LaneTopology topology) { this(topology, CoreRuntimeConfiguration.standalone()); }

    public AccountBook(LaneTopology topology, CoreRuntimeConfiguration config) {
        java.util.Objects.requireNonNull(config);
        if (topology == null) throw new IllegalArgumentException("lane topology is required");
        this.topology = topology;
        this.accountLanes = new AccountPartition[topology.accountLaneCount()];
        this.accountRollback = new AccountTransactionRollback(this, topology.accountLaneCount());
        this.laneLifecycle = new AccountLaneLifecycle(accountLanes, topology, this::assertOwner);
        this.configuration = config;
        this.accountOrderCheckReadyShards = new PaddedReadyMask(topology.matchingEngineCount());
        this.directSettlementReadyLanes = new PaddedReadyMask(topology.accountLaneCount());
        this.placeOrderCheckReadyLanes = new PaddedReadyMask(topology.accountLaneCount());
        int deltaRingCapacity = Math.max(64, config.maxPendingMatching());
        this.matcherSettlementChangesRing = new TradeSettlementChanges[deltaRingCapacity];
        this.freeMatcherSettlementChangeSlots = new int[deltaRingCapacity];
        this.freeMatcherSettlementChangeCount = deltaRingCapacity;
        for (int index = 0; index < deltaRingCapacity; index++) {
            matcherSettlementChangesRing[index] = new TradeSettlementChanges(topology.accountLaneCount(), index);
            freeMatcherSettlementChangeSlots[index] = index;
        }
        this.laneDeltas = new AccountPartitionCommit.Delta[topology.accountLaneCount()];
        this.laneUserScratch = new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList[topology.accountLaneCount()];
        this.placeOrderCheckReadyQueues = new LaneSequenceQueue[topology.accountLaneCount()];
        this.accountLaneQueueHighWaterMarks = new int[topology.accountLaneCount()];
        this.publishedLaneCommittedSlots = new long[Math.multiplyExact(topology.accountLaneCount(), COMMITTED_SEQUENCE_STRIDE)];
        this.dispatchedLaneCommitSequences = new long[topology.accountLaneCount()];
        this.controlLanes = new AccountCommandService.Dispatcher(this);
        for (int laneId = 0; laneId < accountLanes.length; laneId++) {
            accountLanes[laneId] = new AccountPartition(laneId, topology.accountLaneQueueCapacity(), config.laneInitialEntities());
            placeOrderCheckReadyQueues[laneId] = new LaneSequenceQueue(topology.accountLaneQueueCapacity());
            publishLaneCommittedSequence(accountLanes[laneId]);
            laneUserScratch[laneId] = new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList(4);
            laneDeltas[laneId] = new AccountPartitionCommit.Delta();
        }
        for (int i = 0; i < EVENT_POOL_PREALLOCATE_COUNT; i++) {
            laneCommitEventPool.addFirst(new AccountPartitionCommit(accountLanes.length));
            placeOrderCheckEventPool.addFirst(new PlaceOrderCheckEvent());
            replacementOrderCheckEventPool.addFirst(new ReplaceOrderCheckEvent());
            placeBatchOrderCheckEventPool.addFirst(new PlaceBatchCheckEvent());
        }
    }

    public int accountLaneId(long userId) { return topology.accountLaneId(userId); }

    public AccountPartition accountLaneForUser(long userId) {
        AccountPartition lane = accountLanes[topology.accountLaneId(userId)];
        requireLaneAccess(lane, userId);
        return lane;
    }

    public AccountPartition accountLaneForUserReadOnly(long userId) {
        return accountLanes[topology.accountLaneId(userId)];
    }

    public void requireLaneAccess(AccountPartition lane, long userId) {
        if (lane == null || lane.laneId() != topology.accountLaneId(userId) || accountLanes[lane.laneId()] != lane)
            throw new IllegalStateException("account access crossed its owning Lane");
        lane.assertOwner();
    }

    void requireLaneAccess(AccountPartition lane) {
        if (lane == null || lane.laneId() < 0 || lane.laneId() >= accountLanes.length
                || accountLanes[lane.laneId()] != lane)
            throw new IllegalStateException("account access crossed its owning Lane");
        lane.assertOwner();
    }

    public void publishMatcherSettlement(int laneId, int shard,
            com.surprising.aeron.service.settlement.TradeSettlement event) {
        laneLifecycle.worker(laneId).publishMatcherSettlement(shard, event);
    }

    public void submitAccountCommand(int laneId, AccountLaneCommand command) {
        assertOwner();
        laneLifecycle.worker(laneId).submit(command);
    }

    public int laneWorkerDepth(int laneId) {
        assertOwner();
        if (laneId < 0 || laneId >= accountLanes.length) throw new IllegalArgumentException("invalid Lane id");
        SettlementLaneWorker worker = laneLifecycle.worker(laneId);
        return worker == null ? 0 : Math.max(0, worker.depth());
    }

    public void writeAccountLaneMetrics(int laneId, com.surprising.aeron.protocol.CoreLaneMetricsCodec.Encoder encoder) {
        assertOwner();
        if (laneId < 0 || laneId >= accountLanes.length || encoder == null) {
            throw new IllegalArgumentException("invalid Lane metrics request");
        }
        int depth = laneWorkerDepth(laneId);
        accountLanes[laneId].writeMetrics(encoder, depth, laneWorkerCapacity(laneId),
                observeLaneQueueHighWaterMark(laneId, depth));
    }

    public int laneWorkerCapacity(int laneId) {
        assertOwner();
        SettlementLaneWorker worker = laneLifecycle.worker(laneId);
        return worker == null ? accountLanes[laneId].queueCapacity() : worker.metricsQueueCapacity();
    }

    public int observeLaneQueueHighWaterMark(int laneId, int depth) {
        assertOwner();
        int highWater = accountLanes[laneId].updateQueueHighWaterMark(
                Math.max(accountLaneQueueHighWaterMarks[laneId], depth));
        accountLaneQueueHighWaterMarks[laneId] = highWater;
        return highWater;
    }

    public void releaseRetiredOrderFence(long sequence) {
        assertOwner();
        if (sequence < retiredOwnerSequence) throw new IllegalStateException("order retirement fence moved backwards");
        retiredOwnerSequence = sequence;
    }

    public void startAccountLanes() { startAccountLanes(TradingCpuAffinity.disabled()); }

    public void startAccountLanes(TradingCpuAffinity affinity) { laneLifecycle.start(affinity); }

    public void setParkOnIdle(boolean parkOnIdle) { laneLifecycle.setParkOnIdle(parkOnIdle); }

    public boolean ownerLaneAccess() { return laneLifecycle.ownerHasAccess(); }
    public void releaseCompletedSequentialLaneStage() {
        if (ownerLaneAccess() && !orderBatchMutationScope) releaseOwnerLaneAccess();
    }

    public boolean tryAcquireOwnerLaneAccess() { return laneLifecycle.tryAcquireOwnerAccess(); }

    public void acquireOwnerLaneAccess() { while (!tryAcquireOwnerLaneAccess()) Thread.onSpinWait(); }

    public void releaseOwnerLaneAccess() { laneLifecycle.releaseOwnerAccess(); }

    public void assertAccountLanesHealthy() { laneLifecycle.assertHealthy(); }

    public void recordFailure(Throwable problem) { laneLifecycle.recordFailure(problem); }

    public void bindLedgerPositionOwner() {
        assertOwner();
        if (bizIndex != null) bizIndex.bindBusinessOwner(Thread.currentThread());
    }

    public long ledgerOrderCheckOpenInterest(String instrumentId) {
        if (bizIndex == null) throw new IllegalStateException("position indexes are not bound");
        return bizIndex.openInterest().openInterestSteps(instrumentId);
    }

    public void applyLedgerSettlementPositions(TradeSettlementChanges changes, long mask, IdIndex identities) {
        if (this.bizIndex != null) this.bizIndex.applySettlementPositions(changes, mask, identities);
    }

    public void applyLedgerControlPositions(BizIndex.PositionUndo undo) {
        if (bizIndex != null) bizIndex.applyControlPositions(changedPositions, indexIdentities, undo);
    }

    public void rollbackLedgerPositions(BizIndex.PositionUndo undo) { if (bizIndex != null) undo.rollback(bizIndex); }

    public void dispatchLedgerCommand(SystemLedgerCommand command) {
        assertOwner();
        if (command == null) throw new IllegalArgumentException("Ledger command is required");
        if (ledgerControl != null && ledgerControl != command)
            throw new IllegalStateException("another control command owns the Ledger financial scope");
        ledgerControl = command;
        command.apply(systemFunds);
    }

    void rollbackLedgerControl() {
        if (ledgerControl == null) {
            if (controlFundsValidated) {
                rollbackLedgerPositions(controlPositionUndo);
                controlFundsValidated = false;
            }
            return;
        }
        ledgerControl.rollbackScope();
    }

    public void dispatchControlLanes(long laneMask, java.util.function.IntFunction<Object> operation) {
        controlLanes.dispatch(laneMask, DirectCommandDispatcher.OperationType.SETTLEMENT, operation);
    }

    public void dispatchRiskLanes(long laneMask, java.util.function.IntFunction<Object> operation) {
        controlLanes.dispatch(laneMask, DirectCommandDispatcher.OperationType.RISK, operation);
    }

    public RiskScanner.LiquidationBatch riskLiquidationBatch(int capacity) {
        if (capacity <= 0 || capacity > 4_096) {
            throw new IllegalArgumentException("invalid risk liquidation batch capacity");
        }
        AccountPartition lane = currentLaneCommandScope();
        if (lane == null && accountLanes != null && accountLanes.length > 0) lane = accountLanes[0];
        if (lane == null) throw new IllegalStateException("risk liquidation batch requires an owning Lane scope");
        RiskScanner.LiquidationBatch batch = lane.riskLiquidationBatch();
        if (batch == null || batch.capacity() < capacity) {
            batch = new RiskScanner.LiquidationBatch(capacity);
            lane.riskLiquidationBatch(batch);
        }
        batch.reset();
        return batch;
    }

    public boolean pollControlLanes() { return controlLanes.poll(); }

    public String controlLaneDiagnostics() { return controlLanes.diagnostics(); }

    public Object controlLaneResult(int laneId) { return controlLanes.result(laneId); }

    public void readFence(long userId, long committedCoreSequence) { laneCoordinator.readFence(userId, committedCoreSequence); }

    public void readFenceAll(long committedCoreSequence) { laneCoordinator.readFenceAll(committedCoreSequence); }

    public <T> T onLane(long userId, java.util.function.Function<AccountPartition, T> operation) {
        return onLane(topology.accountLaneId(userId), operation);
    }

    public <T> T onLane(int laneId, java.util.function.Function<AccountPartition, T> operation) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) {
            if (scoped.laneId() != laneId) {
                throw new IllegalStateException("account lane command crossed its owner boundary");
            }
            return operation.apply(scoped);
        }
        return inLaneCommandScope(accountLanes[laneId], operation);
    }

    public <T> T onLaneReadOnly(int laneId, java.util.function.Function<AccountPartition, T> operation) {
        return operation.apply(accountLanes[laneId]);
    }

    public <T> T inLaneCommandScope(AccountPartition lane, java.util.function.Function<AccountPartition, T> operation) {
        enterLaneCommandScope(lane);
        try {
            return operation.apply(lane);
        } finally {
            exitLaneCommandScope(lane);
        }
    }

    public AccountPartition currentLaneCommandScope() {
        Thread current = Thread.currentThread();
        if (current == owner) return ownerLaneScope;
        if (current instanceof LaneThread laneThread) {
            AccountPartition lane = laneThread.lane();
            return lane.commandScopeActive() ? lane : null;
        }
        return null;
    }

    public <T> T readAccountLane(AccountPartition lane, java.util.function.Function<AccountPartition, T> query) {
        return laneCoordinator.readAccountLane(lane, query);
    }

    public boolean dispatchAccountQuery(long laneMask, AccountLaneCommand query) {
        return laneCoordinator.dispatchAccountQuery(laneMask, query);
    }

    public TradeSettlementChanges currentMatcherSettlementChangesScope() {
        if (Thread.currentThread() == owner) return ownerMatcherSettlementChangesScope;
        AccountPartition lane = currentLaneCommandScope();
        return lane != null ? lane.matcherSettlementChanges() : null;
    }

    public void enterLaneCommandScope(AccountPartition lane) { laneCoordinator.enterLaneCommandScope(lane); }

    public void enterMatcherSettlementScope(AccountPartition lane, TradeSettlementChanges changes) {
        laneCoordinator.enterMatcherSettlementScope(lane, changes);
    }

    public void exitLaneCommandScope(AccountPartition lane) { laneCoordinator.exitLaneCommandScope(lane); }

    public void exitMatcherSettlementScope(AccountPartition lane, TradeSettlementChanges changes) {
        laneCoordinator.exitMatcherSettlementScope(lane, changes);
    }

    public void ensureLaneWorkerCapacity(long laneMask) { laneCoordinator.ensureLaneWorkerCapacity(laneMask); }

    public boolean currentLaneOwns(long userId) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped == null) throw new IllegalStateException("account lane command scope is required");
        return topology.accountLaneId(userId) == scoped.laneId();
    }

    public void applyLaneUsers(AccountPartition lane,
                        org.eclipse.collections.impl.list.mutable.primitive.LongArrayList users,
                        long coreSequence) {
        laneCoordinator.applyLaneUsers(lane, users, coreSequence);
    }

    public void publishLaneCommittedSequence(AccountPartition lane) { laneCoordinator.publishLaneCommittedSequence(lane); }

    static AccountBalance copyBalance(IntObjectHashMap<AccountBalance> balances, int assetId) {
        AccountBalance balance = balances == null ? null : balances.get(assetId);
        return balance == null ? null : new AccountBalance(balance.userId(), balance.assetId(),
                balance.availableUnits(), balance.lockedUnits());
    }

    static IntObjectHashMap<AccountBalance> copyBalances(IntObjectHashMap<AccountBalance> balances) {
        if (balances == null) return null;
        IntObjectHashMap<AccountBalance> copy = new IntObjectHashMap<>(balances.size());
        balances.forEachKeyValue((assetId, balance) -> copy.put(assetId,
                new AccountBalance(balance.userId(), balance.assetId(),
                        balance.availableUnits(), balance.lockedUnits())));
        return copy;
    }

    public static LongObjectHashMap<IntObjectHashMap<AccountBalance>> copyAllBalances(
            LongObjectHashMap<IntObjectHashMap<AccountBalance>> balances) {
        LongObjectHashMap<IntObjectHashMap<AccountBalance>> copy = new LongObjectHashMap<>(balances.size());
        balances.forEachKeyValue((userId, userBalances) -> copy.put(userId, copyBalances(userBalances)));
        return copy;
    }

    public static LongObjectHashMap<LongLongHashMap> copyClientOrderIndex(LongObjectHashMap<Long2LongHashMap> index) {
        LongObjectHashMap<LongLongHashMap> copy = new LongObjectHashMap<>(index.size());
        index.forEachKeyValue((userId, values) -> {
            if (!values.isEmpty()) {
                LongLongHashMap entries = new LongLongHashMap(values.size());
                values.forEachLong(entries::put);
                copy.put(userId, entries);
            }
        });
        return copy;
    }

    public void publishUser(long userId, UserAccount value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) laneDelta(scoped.laneId()).putUser(userId, value);
    }

    public void publishOrder(long orderId, Order value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) laneDelta(scoped.laneId()).putOrder(orderId, value);
    }

    public void publishReservation(long orderId, OrderFundsReservation value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) laneDelta(scoped.laneId()).putReservation(orderId, value);
    }

    public void publishPosition(long positionKey, Position value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) laneDelta(scoped.laneId()).putPosition(positionKey, value);
    }

    void publishLiquidation(long liquidationId, RiskScanner.LiquidationOrder value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped == null) changedLiquidations.put(liquidationId, value);
        else laneDelta(scoped.laneId()).putLiquidation(liquidationId, value);
    }

    public void publishRiskSnapshot(long positionKey, RiskMarginCalculator.Snapshot value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped == null) changedRiskSnapshots.put(positionKey, value);
        else laneDelta(scoped.laneId()).putRiskSnapshot(positionKey, value);
    }

    public void publishTriggerOrder(long id, CoreTriggerOrderState value) {
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped == null) {
            changedTriggerOrders.put(id, value);
        } else laneDelta(scoped.laneId()).putTrigger(id, value);
    }

    public AccountPartitionCommit.Delta laneDelta(int laneId) {
        TradeSettlementChanges changes = currentMatcherSettlementChangesScope();
        return changes == null ? laneDeltas[laneId] : changes.laneDelta(laneId);
    }

    public AccountPartitionCommit.Delta laneDelta(AccountPartition lane) {
        TradeSettlementChanges changes = lane.matcherSettlementChanges();
        return changes == null ? laneDeltas[lane.laneId()] : changes.laneDelta(lane.laneId());
    }

    public void publishUser(AccountPartition lane, long userId, UserAccount value) {
        laneDelta(lane).putUser(userId, value);
    }

    public void publishOrder(AccountPartition lane, long orderId, Order value) {
        laneDelta(lane).putOrder(orderId, value);
    }

    public void publishReservation(AccountPartition lane, long orderId, OrderFundsReservation value) {
        laneDelta(lane).putReservation(orderId, value);
    }

    public void publishPosition(AccountPartition lane, long positionKey, Position value) {
        laneDelta(lane).putPosition(positionKey, value);
    }

    public void flushPublishedChanges(int laneId) { stateChanges.flushPublishedChanges(laneId, null, null); }

    public void flushPublishedChanges(int laneId,
                               com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
                               com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
        stateChanges.flushPublishedChanges(laneId, changedUsers, changedOrders);
    }

    public TradeSettlementChanges acquireMatcherSettlementChanges(long laneMask) {
        return laneCoordinator.acquireMatcherSettlementChanges(laneMask);
    }

    public void releaseMatcherSettlementChanges(TradeSettlementChanges changes) {
        laneCoordinator.releaseMatcherSettlementChanges(changes);
    }

    @Override
    public void close() { laneLifecycle.close(); }

    public boolean workersStopped() { return laneLifecycle.workersStopped(); }

    public org.eclipse.collections.api.map.primitive.LongLongMap metadataOrderUsers(Iterable<Long> orderIds) {
        return stateChanges.metadataOrderUsers(orderIds);
    }

    public AccountPartitionCommit dispatchLaneMutation(long coreSequence, Iterable<Long> userIds,
            org.eclipse.collections.api.map.primitive.LongLongMap orderUsers, Iterable<Long> triggerIds, long timestamp, long position) {
        return laneCoordinator.dispatchLaneMutation(coreSequence, userIds, orderUsers, triggerIds, timestamp, position);
    }

    public AccountPartitionCommit dispatchBatchCommit(long coreSequence, Iterable<Long> userIds,
            org.eclipse.collections.api.map.primitive.LongLongMap orderUsers, long timestamp, long position, long responseUserId,
            OrderResultTarget target, IdIndex identities) {
        return laneCoordinator.dispatchBatchCommit(coreSequence, userIds, orderUsers, timestamp, position,
                responseUserId, target, identities);
    }

    void clearLaneUserScratch() { laneCoordinator.clearLaneUserScratch(); }

    void addLaneUser(long userId) { laneCoordinator.addLaneUser(userId); }

    public boolean laneCommitComplete(AccountPartitionCommit event) { return laneCoordinator.laneCommitComplete(event); }

    public void releaseLaneCommit(AccountPartitionCommit event) { laneCoordinator.releaseLaneCommit(event); }

    public PlaceOrderCheckEvent acquirePlaceOrderCheck() { return laneCoordinator.acquirePlaceOrderCheck(); }

    public void discardPlaceOrderCheck(PlaceOrderCheckEvent event) { laneCoordinator.discardPlaceOrderCheck(event); }

    public PlaceOrderCheckEvent dispatchPlaceOrderCheck(
            long coreSequence, long userId, PlaceOrderCheckEvent event, java.util.UUID commandId,
            SystemFunds.SettlementStatus settlementStatus,
            int assetId, IdIndex identities,
            long timestamp, long position) {
        return laneCoordinator.dispatchPlaceOrderCheck(coreSequence, userId, event, commandId, settlementStatus,
                assetId, identities, timestamp, position);
    }

    public void releasePlaceOrderCheck(PlaceOrderCheckEvent event) { laneCoordinator.releasePlaceOrderCheck(event); }

    public ReplaceOrderCheckEvent dispatchReplaceOrderCheck(long sequence, long userId,
            long originalOrderId, com.surprising.aeron.protocol.AmendOrderCommand amend,
            com.surprising.aeron.protocol.ReplaceOrderCommand replace,
            com.surprising.aeron.service.order.OrderCheckService.Context decision,
            int matcherShard, IdIndex identities) {
        return laneCoordinator.dispatchReplaceOrderCheck(sequence, userId, originalOrderId, amend, replace,
                decision, matcherShard, identities);
    }

    public void releaseReplaceOrderCheck(ReplaceOrderCheckEvent event) { laneCoordinator.releaseReplaceOrderCheck(event); }

    public PlaceBatchCheckEvent dispatchPlaceBatchOrderCheck(long coreSequence, long userId, java.util.UUID commandId,
            ResolvedPlaceOrder[] orders, long[] clientKeys,
            Order[] admittedOrders, int itemCount,
            int matcherShard, IdIndex identities, PendingOrderBatch source,
            long timestamp, long position) {
        return laneCoordinator.dispatchPlaceBatchOrderCheck(coreSequence, userId, commandId, orders, clientKeys,
                admittedOrders, itemCount, matcherShard, identities, source, timestamp, position);
    }

    public void registerPlaceBatchOrderCheck(PlaceBatchCheckEvent event) { laneCoordinator.registerPlaceBatchOrderCheck(event); }

    public void collectPlaceBatchOrderCheck(PlaceBatchCheckEvent event) { laneCoordinator.collectPlaceBatchOrderCheck(event); }

    public void discardPlaceBatchOrderCheck(PlaceBatchCheckEvent event) { laneCoordinator.discardPlaceBatchOrderCheck(event); }

    public void releasePlaceBatchOrderCheck(PlaceBatchCheckEvent event) { laneCoordinator.releasePlaceBatchOrderCheck(event); }

    public void rollbackPlaceBatchOrderCheckInLane(
            AccountPartition lane, long userId, long coreSequence, ResolvedPlaceOrder[] orders,
            long[] clientKeys, int admittedCount, UserAccount userBefore) {
        laneCoordinator.rollbackPlaceBatchOrderCheckInLane(lane, userId, coreSequence, orders, clientKeys,
                admittedCount, userBefore);
    }

    public void publishPlaceOrderCheckReady(int laneId, long coreSequence) {
        placeOrderCheckReadyQueues[laneId].publish(coreSequence);
        placeOrderCheckReadyLanes.setBit(laneId);
    }

    public long takePlaceOrderCheckReadyLaneMask() { assertOwner(); return placeOrderCheckReadyLanes.getAndClear(); }

    public long pollPlaceOrderCheckReady(int laneId) { assertOwner(); return placeOrderCheckReadyQueues[laneId].poll(); }

    public void publishAccountOrderCheckReadyShard(int matcherShard) {
        if (matcherShard < 0 || matcherShard >= topology.matchingEngineCount()) {
            throw new IllegalArgumentException("invalid matcher shard");
        }
        accountOrderCheckReadyShards.setBit(matcherShard);
    }

    public long takeAccountOrderCheckReadyShardMask() { assertOwner(); return accountOrderCheckReadyShards.getAndClear(); }

    public boolean hasMatchingNotifications() {
        assertOwner();
        assertAccountLanesHealthy();
        return placeOrderCheckReadyLanes.get() != 0
                || hasPlaceOrderCheckNotifications() || hasSettlementNotifications();
    }

    public boolean hasPlaceOrderCheckNotifications() { return accountOrderCheckReadyShards.get() != 0; }

    public boolean hasSettlementNotifications() { return directSettlementReadyLanes.get() != 0; }

    public void publishDirectMatcherSettlementReady(int laneId) { directSettlementReadyLanes.setBit(laneId); }

    public long takeDirectMatcherSettlementReadyLaneMask() { return directSettlementReadyLanes.getAndClear(); }

    public ResolvedPlaceOrder collectPlaceOrderCheck(PlaceOrderCheckEvent event) {
        return laneCoordinator.collectPlaceOrderCheck(event);
    }

    public void dispatchMatcherFinancialSettlement(TradeSettlement event) {
        laneCoordinator.dispatchMatcherFinancialSettlement(event);
    }

    public boolean pollMatcherFinancialSettlement(TradeSettlement event) {
        return laneCoordinator.pollMatcherFinancialSettlement(event);
    }

    public boolean collectMatcherSettlement(TradeSettlement event, TerminalOrderSink terminalOrderSink,
            com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
            com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
        return laneCoordinator.collectMatcherSettlement(event, terminalOrderSink, changedUsers, changedOrders);
    }

    public boolean hasChangedOrder(long orderId) { assertOwner(); return changedOrders.containsKey(orderId); }

    public Order changedOrderValue(long orderId) { assertOwner(); return changedOrders.get(orderId); }

    public Position changedPositionValue(long positionKey) { assertOwner(); return changedPositions.get(positionKey); }

    @FunctionalInterface
    public interface TerminalOrderSink {
        void accept(long orderId, long userId, String clientOrderId);

        default void acceptBatch(AccountPartitionCommit.Delta delta) {
            for (int index = 0; index < delta.terminalOrderCount(); index++) {
                accept(delta.terminalOrderId(index), delta.terminalOrderUser(index), delta.terminalOrderClient(index));
            }
        }

        default void completeSequence() {}
    }

    public void completeMatcherPendingReservations(AccountPartition lane, TradeSettlementPlan plan,
                                            Order orderCheckVersion) {
        laneCoordinator.completeMatcherPendingReservations(lane, plan, orderCheckVersion);
    }

    public void stampMatcherOrders(AccountPartition lane, TradeSettlementPlan plan,
                            long timestamp, long clusterPosition) {
        laneCoordinator.stampMatcherOrders(lane, plan, timestamp, clusterPosition);
    }

    public void recordUserSettlementChanges(long userId, int assetId, long positionKey) {
        assertOwner();
        if (userId <= 0 || assetId < 0 || positionKey <= 0) {
            throw new IllegalArgumentException("invalid user settlement changes");
        }
        markUserChanged(userId);
        markBalancesChanged();
        changedPosition(positionKey);
    }

    public void rebuildAccountLaneHashes() {
        assertOwner();
        for (AccountPartition lane : accountLanes) {
            lane.rebuildLocalHashes();
            publishLaneCommittedSequence(lane);
        }
    }

    public java.util.List<AccountLaneSnapshot> accountLaneSnapshots(long fenceSequence, TradingCoreState globalState) {
        return snapshotViews.accountLaneSnapshots(fenceSequence, globalState);
    }

    public boolean selfTradeAllowed(long userId) {
        return configuration != null && configuration.selfTradeAllowedUsers().contains(userId);
    }

    public boolean hasUnfinishedSettlementRing() { return snapshotViews.hasUnfinishedSettlementRing(); }

    public void requireSnapshotFenceReady() { snapshotViews.requireSnapshotFenceReady(); }

    public boolean hasUncommittedCommandChanges() {
        assertOwner();
        return snapshotProjectionStateDirty() || systemFunds.hasChangedValues() || ledgerControl != null;
    }

    boolean snapshotProjectionStateDirty() {
        return !changedUsers.isEmpty() || balancesChanged || !changedOrders.isEmpty()
                || !changedReservations.isEmpty() || !changedPositions.isEmpty()
                || !changedLiquidations.isEmpty() || !changedMarkPrices.isEmpty()
                || !changedRiskSnapshots.isEmpty() || !changedRiskScans.isEmpty()
                || !changedLeverages.isEmpty()
                || !changedAlgoOrders.isEmpty() || !changedCancelAllAfterTimers.isEmpty()
                || !changedTriggerOrders.isEmpty() || !changedFeePolicies.isEmpty()
                || accountRollback.hasCaptured();
    }

    public void restoreAccountLaneSnapshots(java.util.List<AccountLaneSnapshot> snapshots, long fenceSequence,
                                            TradingCoreState globalState) {
        snapshotViews.restoreAccountLaneSnapshots(snapshots, fenceSequence, globalState);
    }

    public static void validateAccountLaneSnapshotManifest(
            java.util.List<AccountLaneSnapshot> snapshots, long fenceSequence,
            TradingCoreState globalState, LaneTopology topology) {
        AccountSnapshotViews.validateAccountLaneSnapshotManifest(snapshots, fenceSequence, globalState, topology);
    }

    public void bindOwner() {
        Thread current = Thread.currentThread();
        if (owner == null && OWNER_THREAD.compareAndSet(this, null, current)) return;
        if (owner != current) throw new IllegalStateException("trading runtime state is bound to another thread");
    }

    public void assertOwner() {
        Thread current = Thread.currentThread();
        if (owner == current) return;
        if (owner == null) { bindOwner(); return; }
        if (currentLaneCommandScope() != null) return;
        bindOwner();
    }

    public void releaseOwnerForHandoff() {
        if (accountLanesStarted()) throw new IllegalStateException("all lanes must be closed before handoff");
        for (AccountPartition lane : accountLanes) lane.releaseOwnerForHandoff();
        systemFunds.releaseOwnerForHandoff();
        owner = null;
    }

    public long revision() { assertOwner(); return revision; }

    public void beginOrderBatchMutationScope() {
        assertOwner();
        if (orderBatchMutationScope) throw new IllegalStateException("order batch mutation scope is already active");
        if (snapshotProjectionStateDirty() || systemFunds.hasChangedValues() || ledgerControl != null) {
            throw new IllegalStateException("order batch requires a clean command mutation set");
        }
        orderBatchMutationScope = true;
        systemFunds.beginOrderBatchMutationScope();
    }

    public void endOrderBatchMutationScope() {
        assertOwner();
        if (!orderBatchMutationScope) return;
        systemFunds.endOrderBatchMutationScope();
        orderBatchMutationScope = false;
    }

    void rejectUnsupportedOrderBatchMutation(String domain) {
        if (orderBatchMutationScope) throw new IllegalStateException("order batch cannot mutate " + domain);
    }

    public java.util.function.BooleanSupplier beginCommandRollback(long revisionCheckpoint, long coreSequence) {
        return snapshotViews.beginCommandRollback(revisionCheckpoint, coreSequence);
    }

    public void rollbackActiveCommand(long revisionCheckpoint, long coreSequence) {
        snapshotViews.rollbackActiveCommand(revisionCheckpoint, coreSequence);
    }

    public void requireRevisionCapacity() {
        assertOwner();
        if (revision == Long.MAX_VALUE) throw new ArithmeticException("runtime command revision overflow");
    }

    public void incrementCommandRevision() {
        assertOwner();
        if (controlLanes.active()) {
            controlLanes.recordRevisionDelta();
            return;
        }
        setMetadata(productLine, Math.incrementExact(revision));
    }

    public void setMetadata(ProductLine productLine, long revision) {
        assertOwner();
        if (productLine == null || revision < 0) throw new IllegalArgumentException("invalid runtime metadata");
        this.productLine = productLine;
        this.revision = revision;
    }

    public CoreRiskScanControlView riskScanControl() { assertOwner(); return riskScanControl; }

    public void setRiskScanControl(CoreRiskScanControlView value) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("risk-scan control");
        if (value == null) throw new IllegalArgumentException("risk scan control is required");
        riskScanControl = value;
    }

    void requireAccountReadOwnership() {
        if (accountLanesStarted() && currentLaneCommandScope() == null && !ownerLaneAccess())
            throw new IllegalStateException("account read requires its owning Lane thread");
    }

    public UserAccount user(long userId) { return entityQueries.user(userId); }

    public UserAccount requireUser(long userId) {
        UserAccount user = user(userId);
        if (user == null) throw new IllegalArgumentException("runtime user is not registered: " + userId);
        return user;
    }

    public UserAccount user(AccountPartition lane, long userId) {
        requireLaneAccess(lane, userId);
        return lane.user(userId);
    }

    public AccountBalance balance(long userId, int assetId) { return entityQueries.balance(userId, assetId); }

    public AccountBalance balance(AccountPartition lane, long userId, int assetId) {
        requireLaneAccess(lane, userId);
        IntObjectHashMap<AccountBalance> balances = lane.userBalances(userId);
        return balances == null ? null : balances.get(assetId);
    }

    public IntObjectHashMap<AccountBalance> balancesForUser(AccountPartition lane, long userId) {
        requireLaneAccess(lane, userId);
        return copyBalances(lane.userBalances(userId));
    }

    public long nextRiskReservationId(long userId, long cursor) { return entityQueries.nextRiskReservationId(userId, cursor); }

    public long nextRiskPositionKey(long userId, String cursor, IdIndex identities) {
        return entityQueries.nextRiskPositionKey(userId, cursor, identities);
    }

    AccountPartition riskCursorLane(long userId) { return entityQueries.riskCursorLane(userId); }

    public boolean hasOpenAccountExposure(long userId) { return entityQueries.hasOpenAccountExposure(userId); }

    public boolean hasOpenLeverageExposure(CoreLeverageKey key, int symbolId) {
        return entityQueries.hasOpenLeverageExposure(key, symbolId);
    }

    public void markUserChanged(long userId) {
        assertOwner();
        AccountPartition lane = currentLaneCommandScope();
        if (lane == null) changedUsers.add(userId);
        else laneDelta(lane.laneId()).putUser(userId, lane.user(userId));
    }

    public long[] reservationIdsForUser(long userId) {
        assertOwner();
        return onLane(userId, lane -> reservationIdsForUser(lane, userId));
    }

    public int reservationCountForUser(long userId) {
        assertOwner();
        return onLane(userId, lane -> reservationCountForUser(lane, userId));
    }

    public long[] reservationIdsForUser(AccountPartition lane, long userId) {
        return entityQueries.reservationIdsForUser(lane, userId);
    }

    public int reservationCountForUser(AccountPartition lane, long userId) {
        requireLaneAccess(lane, userId);
        var ids = lane.reservationIds(userId);
        return ids == null ? 0 : ids.size();
    }

    public long[] positionKeysForUser(long userId) {
        assertOwner();
        return onLane(userId, lane -> positionKeysForUser(lane, userId));
    }

    public int positionCountForUser(long userId) {
        assertOwner();
        return onLane(userId, lane -> positionCountForUser(lane, userId));
    }

    public long[] positionKeysForUser(AccountPartition lane, long userId) {
        requireLaneAccess(lane, userId);
        LongHashSet keys = lane.positionKeys(userId);
        return keys == null ? new long[0] : keys.toArray();
    }

    public int positionCountForUser(AccountPartition lane, long userId) {
        requireLaneAccess(lane, userId);
        LongHashSet keys = lane.positionKeys(userId);
        return keys == null ? 0 : keys.size();
    }

    public NavigableSet<CoreLeverageKey> leverageKeysForUser(AccountPartition lane, long userId) {
        return entityQueries.leverageKeysForUser(lane, userId);
    }

    public Long leverage(AccountPartition lane, CoreLeverageKey key) {
        requireLaneAccess(lane, key.userId());
        return lane.leverage(key);
    }

    public Order order(AccountPartition lane, long orderId) { requireLaneAccess(lane); return lane.order(orderId); }

    public OrderFundsReservation reservation(AccountPartition lane, long orderId) {
        requireLaneAccess(lane);
        return lane.reservation(orderId);
    }

    public Position position(AccountPartition lane, long positionKey) {
        requireLaneAccess(lane);
        return lane.position(positionKey);
    }

    public Order order(long orderId) { return entityQueries.order(orderId); }

    public OrderFundsReservation reservation(long orderId) { return entityQueries.reservation(orderId); }

    public Position position(long positionKey) { return entityQueries.position(positionKey); }

    public org.eclipse.collections.impl.list.mutable.primitive.LongArrayList positionKeysForUserAndSymbolPrimitive(
            long userId, int symbolId) {
        return entityQueries.positionKeysForUserAndSymbolPrimitive(userId, symbolId);
    }

    public RiskScanner.LiquidationOrder liquidation(long liquidationId) { return entityQueries.liquidation(liquidationId); }

    public RiskScanner.LiquidationOrder activeLiquidation(long userId, int symbolId, CorePositionSide positionSide) {
        return entityQueries.activeLiquidation(userId, symbolId, positionSide);
    }

    public boolean hasUnresolvedLiquidation(String instrumentId, int symbolId) {
        return entityQueries.hasUnresolvedLiquidation(instrumentId, symbolId);
    }

    public MarkPrice markPrice(int symbolId) { assertOwner(); return markPrices.get(symbolId); }

    public MarkPrice markPrice(AccountPartition lane, int symbolId) { lane.assertOwner(); return markPrices.get(symbolId); }

    public RiskMarginCalculator.Snapshot riskSnapshot(long positionKey) {
        assertOwner();
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) return scoped.riskSnapshot(positionKey);
        requireAccountReadOwnership();
        for (AccountPartition lane : accountLanes) {
            lane.assertOwner();
            RiskMarginCalculator.Snapshot value = lane.riskSnapshot(positionKey);
            if (value != null) return value;
        }
        return null;
    }

    public RiskScanner.State riskScan(int symbolId) { assertOwner(); return riskScans.get(symbolId); }

    public RiskScanner.State firstIncompleteRiskScan() { return marketCatalog.firstIncompleteRiskScan(); }

    public RiskScanner.State firstRiskIncompleteScan() { return marketCatalog.firstRiskIncompleteScan(); }

    static int compareRiskProgress(RiskScanner.State left, RiskScanner.State right) {
        return AccountMarketCatalog.compareRiskProgress(left, right);
    }

    public int incompleteRiskScanCount() { return marketCatalog.incompleteRiskScanCount(); }

    public long nextLiquidationId() { assertOwner(); return nextLiquidationId; }

    public CoreTreasuryState systemFundsForQuery(IdIndex identities) {
        return queryLedgerAtRest(ledger -> SnapshotWriter.writeSystemFunds(ledger, identities));
    }

    public <T> T queryLedgerAtRest(java.util.function.Function<SystemFunds, T> read) {
        assertOwner();
        java.util.Objects.requireNonNull(read, "Ledger read is required");
        if (ledgerControl != null) throw new IllegalStateException("Treasury query requires committed control work");
        return read.apply(systemFunds);
    }

    public void publishRiskPositionInputs() {
        assertOwner();
        if (ledgerControl != null && !ledgerControl.allowsRiskInput())
            throw new IllegalStateException("risk input requires a completed financial phase before scope close");
        if (ledgerControl != null) ledgerControl.publishRiskPositionInputs();
    }

    public SystemFunds systemFunds() {
        assertOwner();
        if (currentLaneCommandScope() != null) {
            throw new IllegalStateException("Account Lane cannot access SystemLedger-owned Treasury");
        }
        return systemFunds;
    }

    public Iterable<String> instrumentIdsForQuery() {
        assertOwner();
        return () -> new java.util.Iterator<>() {
            private final java.util.Iterator<CoreInstrument> values = instruments.values().iterator();
            public boolean hasNext() { return values.hasNext(); }
            public String next() { return values.next().instrumentId(); }
        };
    }

    public CoreInstrument instrument(String instrumentId) {
        return instrument(com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
    }

    public CoreInstrument requireInstrument(String instrumentId) {
        CoreInstrument instrument = instrument(instrumentId);
        if (instrument == null) throw new CoreStateRejectedException("INSTRUMENT_NOT_FOUND", "instrument state is missing");
        return instrument;
    }

    public CoreInstrument instrument(int instrumentId) { assertOwner(); return instruments.get(instrumentId); }

    public CoreInstrument instrument(AccountPartition lane, String instrumentId) {
        lane.assertOwner();
        return instruments.get(com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
    }

    public void registerInstrument(CoreInstrument instrument) { marketCatalog.registerInstrument(instrument); }

    public void updateInstrumentConfiguration(CoreInstrument instrument, CoreInstrument updated) {
        marketCatalog.updateInstrumentConfiguration(instrument, updated);
    }

    public void updateInstrumentMaintenance(CoreInstrument instrument,
            com.surprising.aeron.protocol.CoreInstrumentMaintenance maintenance) {
        marketCatalog.updateInstrumentMaintenance(instrument, maintenance);
    }

    public Long leverage(CoreLeverageKey key) { assertOwner(); return onLane(key.userId(), lane -> lane.leverage(key)); }

    public Long leverage(AccountPartition lane, long userId, String canonicalSymbol, CoreMarginMode marginMode) {
        requireLaneAccess(lane, userId);
        LeverageLookup lookup = lane.leverageLookup();
        lookup.set(userId, canonicalSymbol, marginMode);
        try { return lane.leverage(lookup); }
        finally { lookup.clear(); }
    }

    public void putLeverage(CoreLeverageKey key, long leveragePpm) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("leverage state");
        if (key == null || leveragePpm < 1_000_000L) throw new IllegalArgumentException("invalid runtime leverage");
        onLane(key.userId(), lane -> {
            lane.storeLeverage(key, leveragePpm);
            HashSet<CoreLeverageKey> userKeys = lane.leverageKeys(key.userId());
            if (userKeys == null) {
                userKeys = new HashSet<>();
                lane.storeLeverageKeys(key.userId(), userKeys);
            }
            userKeys.add(key);
            return null;
        });
        if (currentLaneCommandScope() == null) recordLeverageChange(key, leveragePpm);
    }

    public void recordLeverageChange(CoreLeverageKey key, long leveragePpm) {
        assertOwner();
        changedLeverages.add(key);
        if (realtimeCapture != null) realtimeCapture.leverage(key, leveragePpm);
    }

    public com.surprising.aeron.service.core.index.AlgoOrderIndex.AlgoRoute algoRoute(long id) {
        assertOwner(); return bizIndex == null ? null : bizIndex.algos().value(id);
    }

    public com.surprising.aeron.service.core.index.TriggerOrderIndex.TriggerRoute triggerRoute(long id) {
        assertOwner();
        if (bizIndex != null) return bizIndex.triggers().route(id);
        requireAccountReadOwnership();
        var value = triggerOrder(id);
        return value == null ? null : com.surprising.aeron.service.core.index.TriggerOrderIndex.TriggerRoute.from(value);
    }

    public CoreAlgoOrderState algoOrder(long algoOrderId) {
        assertOwner();
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) return scoped.algoOrder(algoOrderId);
        requireAccountReadOwnership();
        for (AccountPartition lane : accountLanes) {
            lane.assertOwner();
            CoreAlgoOrderState value = lane.algoOrder(algoOrderId);
            if (value != null) return value;
        }
        return null;
    }

    public boolean hasAlgoClient(long userId, String clientId) {
        assertOwner();
        return onLane(userId, lane -> lane.anyAlgoOrder(
 value -> value.userId() == userId && value.clientAlgoOrderId().equals(clientId)));
    }

    public void publishAlgoOrder(CoreAlgoOrderState order) {
        assertOwner();
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped == null) changedAlgoOrders.put(order.algoOrderId(), order);
        else laneDelta(scoped.laneId()).putAlgo(order.algoOrderId(), order);
    }

    public void putAlgoOrder(CoreAlgoOrderState algoOrder) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("algo-order state");
        if (algoOrder == null) throw new IllegalArgumentException("invalid runtime algo order");
        onLane(algoOrder.userId(), lane -> {
            lane.storeAlgoOrder(algoOrder.algoOrderId(), algoOrder);
            publishAlgoOrder(algoOrder);
            return null;
        });
    }

    public CoreCancelAllAfterState cancelAllAfterTimer(CoreCancelAllAfterKey key) {
        assertOwner();
        return cancelAllAfterTimers.get(key);
    }

    public void putCancelAllAfterTimer(CoreCancelAllAfterKey key, CoreCancelAllAfterState timer) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("timer state");
        if (key == null || timer == null) throw new IllegalArgumentException("invalid runtime cancel-all-after timer");
        cancelAllAfterTimers.put(key, timer);
        changedCancelAllAfterTimers.add(key);
    }

    public void updateCancelAllAfter(long userId, CoreCancelAllAfterCommand command) {
        algoOps.updateCancelAllAfter(userId, command);
    }

    public CoreTriggerOrderState changedTriggerOrder(long id) { assertOwner(); return changedTriggerOrders.get(id); }

    public CoreTriggerOrderState triggerOrder(long triggerOrderId) {
        assertOwner();
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) return scoped.triggerOrder(triggerOrderId);
        requireAccountReadOwnership();
        for (AccountPartition lane : accountLanes) {
            lane.assertOwner();
            CoreTriggerOrderState value = lane.triggerOrder(triggerOrderId);
            if (value != null) return value;
        }
        return null;
    }

    public void putTriggerOrder(CoreTriggerOrderState triggerOrder) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("trigger-order state");
        if (triggerOrder == null) throw new IllegalArgumentException("invalid runtime trigger order");
        accountRollback.captureTriggerOrderBefore(triggerOrder.triggerOrderId(), triggerOrder.userId());
        onLane(triggerOrder.userId(), lane -> {
            lane.putTrigger(triggerOrder);
            publishTriggerOrder(triggerOrder.triggerOrderId(), triggerOrder);
            return null;
        });
    }

    public void putTriggerOrder(AccountPartition lane, CoreTriggerOrderState triggerOrder) {
        requireLaneAccess(lane, triggerOrder.userId());
        rejectUnsupportedOrderBatchMutation("trigger-order state");
        if (lane.matcherSettlementChanges() == null)
            throw new IllegalStateException("trigger completion requires its settlement Lane");
        lane.putTrigger(triggerOrder);
        laneDelta(lane).putTrigger(triggerOrder.triggerOrderId(), triggerOrder);
    }

    public Map<String, CoreInstrument> instrumentsForRuntime() { return marketCatalog.instrumentsForRuntime(); }

    public Map<CoreLeverageKey, Long> leveragesForRuntime() { return snapshotViews.leveragesForRuntime(); }

    public Map<Long, CoreAlgoOrderState> algoOrdersForRuntime() { return snapshotViews.algoOrdersForRuntime(); }

    public Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimersForRuntime() {
        assertOwner();
        return cancelAllAfterTimers;
    }

    public boolean hasTriggerClient(long userId, String clientId) {
        return onLane(userId, lane -> {
            LongHashSet ids = lane.triggerIds(userId);
            if (ids == null) return false;
            var iterator = ids.longIterator();
            while (iterator.hasNext()) {
                if (lane.triggerOrder(iterator.next()).clientTriggerOrderId().equals(clientId)) return true;
            }
            return false;
        });
    }

    public long projectedTriggerCapacity(long userId, com.surprising.aeron.protocol.CoreTriggerOrderStateView view) {
        return onLane(userId, lane -> {
            long capacity = 0;
            long sameOcoMax = 0;
            LongHashSet ids = lane.triggerIds(userId);
            if (ids != null) {
                var iterator = ids.longIterator();
                while (iterator.hasNext()) {
                    CoreTriggerOrderState trigger = lane.triggerOrder(iterator.next());
                    if (!trigger.status().open() || !trigger.instrumentId().equals(view.instrumentId())
                            || trigger.marginMode() != view.marginMode()
                            || trigger.positionSide() != view.positionSide() || trigger.side() != view.side()) continue;
                    capacity = Math.addExact(capacity, trigger.quantitySteps());
                    if (!view.ocoGroupId().isEmpty() && view.ocoGroupId().equals(trigger.ocoGroupId())) {
                        sameOcoMax = Math.max(sameOcoMax, trigger.quantitySteps());
                    }
                }
            }
            return Math.addExact(Math.subtractExact(capacity, sameOcoMax), Math.max(sameOcoMax, view.quantitySteps()));
        });
    }

    public Map<Long, CoreTriggerOrderState> triggerOrdersForRuntime() { return snapshotViews.triggerOrdersForRuntime(); }

    public long pendingTransferUser(long transferId) { return marketCatalog.pendingTransferUser(transferId); }

    public TransferFundsCommand pendingTransfer(long transferId) { return marketCatalog.pendingTransfer(transferId); }

    public Map<Long, TransferFundsCommand> pendingTransfersSnapshot() { return marketCatalog.pendingTransfersSnapshot(); }

    public SystemFunds.PendingTransferRoutes pendingTransferRoutes(int limit) { return marketCatalog.pendingTransferRoutes(limit); }

    public void completePendingTransferPage(SystemFunds.PendingTransferRoutes page) { marketCatalog.completePendingTransferPage(page); }

    public void restorePendingTransfers(Map<Long, TransferFundsCommand> restored) { marketCatalog.restorePendingTransfers(restored); }

    public boolean hasPendingTransferCapacity() { return marketCatalog.hasPendingTransferCapacity(); }

    public void registerPendingTransferRoute(long id, long userId) { marketCatalog.registerPendingTransferRoute(id, userId); }

    public void completePendingTransferRoute(long id, long userId) { marketCatalog.completePendingTransferRoute(id, userId); }

    public void putPendingTransfer(TransferFundsCommand transfer) { marketCatalog.putPendingTransfer(transfer); }

    public boolean removePendingTransfer(long transferId, long userId) { return marketCatalog.removePendingTransfer(transferId, userId); }

    public FeePolicyBook feePolicyBook() { return marketCatalog.feePolicyBook(); }

    public Map<Long, CoreFeePolicyState> feePoliciesSnapshot() { return marketCatalog.feePoliciesSnapshot(); }

    public void restoreFeePolicies(Map<Long, CoreFeePolicyState> restored) { marketCatalog.restoreFeePolicies(restored); }

    public void upsertFeePolicy(com.surprising.aeron.protocol.UpsertFeePolicyCommand command) { marketCatalog.upsertFeePolicy(command); }

    public void replaceAuxiliaryState(TradingCoreState source) { marketCatalog.replaceAuxiliaryState(source); }

    public Long orderIdByClient(long userId, long clientKey) {
        assertOwner();
        long orderId = orderIdByClientValue(userId, clientKey);
        return orderId == 0 ? null : orderId;
    }

    public long orderIdByClientValue(long userId, long clientKey) {
        assertOwner();
        AccountPartition scoped = currentLaneCommandScope();
        if (scoped != null) {
            if (scoped.laneId() != topology.accountLaneId(userId)) {
                throw new IllegalStateException("client-order lookup crossed its owner Lane");
            }
            return orderIdByClientValue(scoped, userId, clientKey);
        }
        return onLane(userId, lane -> {
            return orderIdByClientValue(lane, userId, clientKey);
        });
    }

    public long orderIdByClientValue(AccountPartition lane, long userId, long clientKey) {
        requireLaneAccess(lane, userId);
        Long2LongHashMap userClientOrders = lane.userClientOrders(userId);
        return userClientOrders == null ? 0L : userClientOrders.get(clientKey);
    }

    public void putUser(UserAccount user) { entityMutations.putUser(user); }

    public void advanceUserRevision(long userId) { advanceUserRevision(userId, 1); }

    public void advanceUserRevision(long userId, long count) { entityMutations.advanceUserRevision(userId, count); }

    public void advanceUserRevision(AccountPartition lane, long userId) { advanceUserRevision(lane, userId, 1); }

    public void advanceUserRevision(AccountPartition lane, long userId, long count) {
        entityMutations.advanceUserRevision(lane, userId, count);
    }

    public void setUserState(long userId, long revision, com.surprising.aeron.protocol.CorePositionMode mode) {
        entityMutations.setUserState(userId, revision, mode);
    }

    public void putBalance(AccountBalance balance) { entityMutations.putBalance(balance); }

    public void putBalance(AccountPartition lane, AccountBalance balance) { entityMutations.putBalance(lane, balance); }

    public void putOrder(Order order) { entityMutations.putOrder(order); }

    public void putReservation(OrderFundsReservation reservation) { entityMutations.putReservation(reservation); }

    public void replaceOrder(Order order) { entityMutations.replaceOrder(order); }

    public void replaceBalance(AccountBalance balance) {
        assertOwner();
        replaceBalance(balance.userId(), balance.assetId(), balance.availableUnits(), balance.lockedUnits());
    }

    public void replaceBalance(long userId, int assetId, long availableUnits, long lockedUnits) {
        entityMutations.replaceBalance(userId, assetId, availableUnits, lockedUnits);
    }

    public void replaceBalance(AccountPartition lane, long userId, int assetId, long available, long locked) {
        entityMutations.replaceBalance(lane, userId, assetId, available, locked);
    }

    public Position updatePositionInLane(AccountPartition lane, long positionKey, long userId, int symbolId, int assetId,
                                         CoreInstrument instrument, long signedQuantitySteps,
                                         long entryPriceTicks, long entryValueTicks,
                                         long realizedPnlUnits, long positionMarginUnits,
                                         CoreMarginMode marginMode, CorePositionSide positionSide) {
        return entityMutations.updatePositionInLane(lane, positionKey, userId, symbolId, assetId, instrument,
                signedQuantitySteps, entryPriceTicks, entryValueTicks, realizedPnlUnits, positionMarginUnits,
                marginMode, positionSide);
    }

    public Order updateOrderInLane(AccountPartition lane, long orderId, long executed, long remaining, long feeUnits,
                                   long executedValueHigh, long executedValueLow,
                                   CoreOrderStatus status, long revision,
                                   long commitTimestamp, long commitPosition) {
        return entityMutations.updateOrderInLane(lane, orderId, executed, remaining, feeUnits, executedValueHigh,
                executedValueLow, status, revision, commitTimestamp, commitPosition);
    }

    public Order updateOrderStatusInLane(AccountPartition lane, long orderId, CoreOrderStatus status, long revision,
                                         long commitTimestamp, long commitPosition) {
        return entityMutations.updateOrderStatusInLane(lane, orderId, status, revision, commitTimestamp, commitPosition);
    }

    public OrderFundsReservation updateReservationInLane(AccountPartition lane, long orderId, long nextConsumed, long nextReleased,
                                               boolean publish) {
        return entityMutations.updateReservationInLane(lane, orderId, nextConsumed, nextReleased, publish);
    }

    public void replacePosition(long positionKey, Position position) { entityMutations.replacePosition(positionKey, position); }

    public void putLiquidation(RiskScanner.LiquidationOrder liquidation) { entityMutations.putLiquidation(liquidation); }

    public void putMarkPrice(MarkPrice markPrice) { marketCatalog.putMarkPrice(markPrice); }

    public void putRiskSnapshot(long positionKey, RiskMarginCalculator.Snapshot snapshot) {
        entityMutations.putRiskSnapshot(positionKey, snapshot);
    }

    public void putRiskScan(RiskScanner.State scan) { marketCatalog.putRiskScan(scan); }

    public void updateRiskScanControl(UpdateRiskScanControlCommand command, long updatedAtEpochMillis) {
        marketCatalog.updateRiskScanControl(command, updatedAtEpochMillis);
    }

    public void replaceRiskScan(RiskScanner.State scan) { marketCatalog.replaceRiskScan(scan); }

    public void setMarketRevision(long value) {
        assertOwner();
        if (value < 0) throw new IllegalArgumentException("invalid market revision");
        marketRevision = value;
    }

    public void setNextLiquidationId(long value) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("liquidation sequence");
        if (value <= 0) throw new IllegalArgumentException("invalid next liquidation id");
        nextLiquidationId = value;
    }

    public void replaceLiquidation(RiskScanner.LiquidationOrder liquidation) {
        assertOwner();
        accountRollback.captureUserBefore(liquidation.userId());
        RiskScanner.LiquidationOrder previous = liquidation(liquidation.liquidationId());
        if (previous == null) {
            throw new IllegalArgumentException("runtime liquidation is not registered: " + liquidation.liquidationId());
        }
        if (previous.userId() != liquidation.userId()) {
            onLane(previous.userId(), lane -> {
                removeActiveLiquidation(lane, previous);
                lane.removeLiquidationValue(previous.liquidationId());
                publishLiquidation(previous.liquidationId(), null);
                return null;
            });
        }
        onLane(liquidation.userId(), lane -> {
            if (previous.userId() == liquidation.userId()) removeActiveLiquidation(lane, previous);
            lane.storeLiquidation(liquidation.liquidationId(), liquidation);
            indexActiveLiquidation(lane, liquidation);
            publishLiquidation(liquidation.liquidationId(), liquidation);
            return null;
        });
        if (currentLaneCommandScope() == null) changedLiquidations.put(liquidation.liquidationId(), liquidation);
        markUserChanged(liquidation.userId());
        markUserChanged(previous.userId());
    }

    public void cancelOrder(long orderId, long userId, long releaseUnits) { orderOps.cancelOrder(orderId, userId, releaseUnits); }

    public void cancelOrderInLane(AccountPartition lane, long userId, long orderId) { orderOps.cancelOrderInLane(lane, userId, orderId); }

    public void cancelOrderInLane(AccountPartition lane, long userId, Order order, long timestamp, long position) {
        orderOps.cancelOrderInLane(lane, userId, order, timestamp, position);
    }

    public void cancelOrderInLane(AccountPartition lane, long userId, long orderId, long timestamp, long position) {
        orderOps.cancelOrderInLane(lane, userId, orderId, timestamp, position);
    }

    public void rejectOrderInLane(AccountPartition lane, long userId, long orderId, long timestamp, long position) {
        orderOps.rejectOrderInLane(lane, userId, orderId, timestamp, position);
    }

    public long releaseTerminalReservationInLane(AccountPartition lane, long orderId) {
        return orderOps.releaseTerminalReservationInLane(lane, orderId);
    }

    public long releaseTerminalReservationInLane(AccountPartition lane, Order preparedOrder,
            OrderFundsReservation preparedReservation) {
        return orderOps.releaseTerminalReservationInLane(lane, preparedOrder, preparedReservation);
    }

    public long releaseTerminalReservationInLane(AccountPartition lane, long orderId,
            Order preparedOrder, OrderFundsReservation preparedReservation) {
        return orderOps.releaseTerminalReservationInLane(lane, orderId, preparedOrder, preparedReservation);
    }

    public void putClientOrder(long userId, long clientKey, long orderId) {
        assertOwner();
        accountRollback.captureUserBefore(userId);
        accountRollback.captureClientOrderBefore(userId, clientKey);
        onLane(userId, lane -> {
            putClientOrderIndex(lane, userId, clientKey, orderId);
            return null;
        });
        markUserChanged(userId);
    }

    public java.util.concurrent.CompletableFuture<TradingRealtimeBoundary.UserSnapshot> realtimeSnapshot(long userId) {
        return stateChanges.realtimeSnapshot(userId);
    }

    public void realtimeCapture(TradingRealtimeBoundary.StateCapture capture) { assertOwner(); realtimeCapture = capture; }

    public void captureUserMetadata(com.surprising.aeron.service.account.UserAccount value) { stateChanges.captureUserMetadata(value); }

    public void captureReservation(OrderFundsReservation value) { stateChanges.captureReservation(value); }

    public void captureRealtimeChanges(TradingRealtimeBoundary.StateCapture capture) { stateChanges.captureRealtimeChanges(capture); }

    public void acceptChangedUserIds(java.util.function.LongConsumer consumer) { stateChanges.acceptChangedUserIds(consumer); }

    public void markBalanceChanged(long userId) { stateChanges.markBalanceChanged(userId); }

    void markReservationChanged(long orderId) { stateChanges.markReservationChanged(orderId); }

    public void changedOrder(long orderId) { stateChanges.changedOrder(orderId); }

    public void changedOrder(long orderId, Order order) { stateChanges.changedOrder(orderId, order); }

    void changedPosition(long positionKey) { stateChanges.changedPosition(positionKey); }

    void changedPosition(long positionKey, Position position) { stateChanges.changedPosition(positionKey, position); }

    public org.eclipse.collections.api.iterator.LongIterator changedPositionIterator() {
        assertOwner();
        return changedPositions.longIterator();
    }

    public boolean hasChangedPositions() { assertOwner(); return !changedPositions.isEmpty(); }

    public void applyChangedIndexes() { stateChanges.applyChangedIndexes(); }

    public void clearCommittedChanges(IdIndex identities) { stateChanges.clearCommittedChanges(identities); }

    void releaseRetiredPositionIdentity(IdIndex identities, long positionKey) {
        stateChanges.releaseRetiredPositionIdentity(identities, positionKey);
    }

    public void retainDirectPositionIdentity(AccountPartition lane, IdIndex identities,
                                      CoreInstrument instrument, Order order) {
        stateChanges.retainDirectPositionIdentity(lane, identities, instrument, order);
    }

    public long committedRevision() {
        assertOwner();
        return Math.subtractExact(revision, pendingReservations.totalPendingReservations());
    }

    public void validateControlFunds(boolean externalAdjustment) { stateChanges.validateControlFunds(externalAdjustment); }

    public void appendControlAccountFunds(FundsTotal target) { stateChanges.appendControlAccountFunds(target); }

    public static void prepareBalanceFundsDelta(AccountTransactionRollback.BalancePatches patches, FundsTotal accumulator) {
        AccountStateChangeTracker.prepareBalanceFundsDelta(patches, accumulator);
    }

    static void appendBalanceFundsDelta(AccountTransactionRollback.BalancePatches balances, FundsTotal accumulator) {
        AccountStateChangeTracker.appendBalanceFundsDelta(balances, accumulator);
    }

    public Position currentPatchPositionBefore(long positionKey) {
        return accountRollback.currentPositionBefore(positionKey);
    }

    public void clearChangedKeys() { stateChanges.clearChangedKeys(); }

    static void clearChanged(LongHashSet values) { AccountStateChangeTracker.clearChanged(values); }

    static void clearChanged(IntHashSet values) { AccountStateChangeTracker.clearChanged(values); }

    public LongObjectHashMap<UserAccount> usersForSnapshot() { return snapshotViews.usersForSnapshot(); }

    public LongObjectHashMap<IntObjectHashMap<AccountBalance>> balancesForSnapshot() { return snapshotViews.balancesForSnapshot(); }

    public LongObjectHashMap<Order> ordersForSnapshot() { return snapshotViews.ordersForSnapshot(); }

    public long openReduceOnlyQuantity(long userId, int symbolId, CorePositionSide positionSide,
                                CoreOrderSide side, CoreMarginMode marginMode) {
        assertOwner();
        return onLane(userId, lane -> lane.openReduceOnlyQuantity(userId, symbolId, positionSide, side, marginMode));
    }

    public LongObjectHashMap<OrderFundsReservation> reservationsForSnapshot() { return snapshotViews.reservationsForSnapshot(); }

    public LongObjectHashMap<LongLongHashMap> clientOrderIndexForSnapshot() { return snapshotViews.clientOrderIndexForSnapshot(); }

    public LongObjectHashMap<Position> positionsForSnapshot() { return snapshotViews.positionsForSnapshot(); }

    public LongObjectHashMap<RiskScanner.LiquidationOrder> liquidationsForSnapshot() { return snapshotViews.liquidationsForSnapshot(); }

    public IntObjectHashMap<MarkPrice> markPricesForSnapshot() { return snapshotViews.markPricesForSnapshot(); }

    public LongObjectHashMap<RiskMarginCalculator.Snapshot> riskSnapshotsForSnapshot() { return snapshotViews.riskSnapshotsForSnapshot(); }

    public IntObjectHashMap<RiskScanner.State> riskScansForSnapshot() { return snapshotViews.riskScansForSnapshot(); }

    public int riskScanCount() { assertOwner(); return riskScans.size(); }

    public void reserveOrder(Order order, OrderFundsReservation reservation, long clientKey) {
        orderOps.reserveOrder(order, reservation, clientKey);
    }

    public void reserveOrder(Order order, OrderFundsReservation reservation, long clientKey, long reservedUnits) {
        orderOps.reserveOrder(order, reservation, clientKey, reservedUnits);
    }

    static Order preparedOrder(com.surprising.product.api.ProductLine productLine,
            long userId, ResolvedPlaceOrder command, java.util.UUID commandId, int symbolId,
            long timestamp, long position) {
        return AccountOrderOperations.preparedOrder(productLine, userId, command, commandId, symbolId, timestamp, position);
    }

    public Order prepareControlOrder(long userId, ResolvedPlaceOrder command, java.util.UUID commandId, int symbolId) {
        return orderOps.prepareControlOrder(userId, command, commandId, symbolId);
    }

    public void placeOrderInLane(AccountPartition lane, long userId, ResolvedPlaceOrder command,
            java.util.UUID commandId, long requiredReservation, long clientKey,
            int symbolId, int assetId, long coreSequence, Order prepared, long timestamp, long position) {
        orderOps.placeOrderInLane(lane, userId, command, commandId, requiredReservation, clientKey,
                symbolId, assetId, coreSequence, prepared, timestamp, position);
    }

    public void putPosition(long positionKey, Position position) {
        assertOwner();
        Position previous = onLane(position.userId(), lane -> {
            accountRollback.capturePositionBefore(positionKey, position.userId());
            Position prev = lane.position(positionKey);
            if (prev != null && prev.userId() != position.userId()) {
                throw new IllegalArgumentException("runtime position owner cannot change");
            }
            lane.storePosition(positionKey, position.laneValue());
            replacePositionIndexes(lane, positionKey, prev, position);
            return prev;
        });
        publishPosition(positionKey, position);
        if (currentMatcherSettlementChangesScope() == null) {
            changedPosition(positionKey, position);
            markUserChanged(position.userId());
            if (previous != null) markUserChanged(previous.userId());
        }
    }

    private static void replacePositionIndexes(AccountPartition lane, long positionKey,
                                               Position previous, Position replacement) {
        PositionIndexOps.replacePositionIndexes(lane, positionKey, previous, replacement);
    }

    public static void indexPosition(AccountPartition lane, long positionKey, Position position) {
        PositionIndexOps.indexPosition(lane, positionKey, position);
    }

    public static void unindexPosition(AccountPartition lane, long positionKey, Position position) {
        PositionIndexOps.unindexPosition(lane, positionKey, position);
    }

    public void markBalancesChanged() { if (currentLaneCommandScope() == null) balancesChanged = true; }

    public static void putClientOrderIndex(AccountPartition lane, long userId, long clientKey, long orderId) {
        ClientOrderIndexOps.putClientOrderIndex(lane, userId, clientKey, orderId);
    }

    public static Long removeClientOrderIndex(AccountPartition lane, long userId, long clientKey) {
        return ClientOrderIndexOps.removeClientOrderIndex(lane, userId, clientKey);
    }

    static void indexActiveLiquidation(AccountPartition lane, RiskScanner.LiquidationOrder liquidation) {
        LiquidationIndexOps.indexActiveLiquidation(lane, liquidation);
    }

    static void removeActiveLiquidation(AccountPartition lane, RiskScanner.LiquidationOrder liquidation) {
        LiquidationIndexOps.removeActiveLiquidation(lane, liquidation);
    }

    static boolean active(RiskScanner.LiquidationOrder liquidation) { return LiquidationIndexOps.active(liquidation); }

    public TradeSettlement prepareDirectMatcherSettlement(long sequence, long laneMask,
            Order single, Order[] orders, int count, java.util.UUID commandId, int shard,
            IdIndex identities, long timestamp, long position, List<Long> cancellations,
            OrderResultTarget target) {
        return laneCoordinator.prepareDirectMatcherSettlement(sequence, laneMask, single, orders, count,
                commandId, shard, identities, timestamp, position, cancellations, target);
    }

    public TradeSettlement prepareDirectMatcherSettlement(long sequence, long laneMask, PlaceOrderCheckEvent orderCheck,
            java.util.UUID commandId, int shard, IdIndex identities,
            long timestamp, long position, List<Long> cancellations, OrderResultTarget target) {
        return laneCoordinator.prepareDirectMatcherSettlement(sequence, laneMask, orderCheck, commandId, shard,
                identities, timestamp, position, cancellations, target);
    }

    public TradeSettlement prepareDirectMatcherSettlement(long coreSequence, long commitSequence,
            long laneMask, Order single, Order[] orders, int count, java.util.UUID commandId,
            int shard, IdIndex identities, long timestamp, long position,
            List<Long> cancellations, OrderResultTarget target) {
        return laneCoordinator.prepareDirectMatcherSettlement(coreSequence, commitSequence, laneMask, single, orders,
                count, commandId, shard, identities, timestamp, position, cancellations, target);
    }

    public TradeSettlement prepareDirectReplacement(long sequence, long commitSequence, long laneMask,
            com.surprising.aeron.service.order.ReplaceOrderCheck orderCheck,
            java.util.UUID commandId, int shard, IdIndex identities,
            long timestamp, long position, List<Long> cancellations, OrderResultTarget resultTarget) {
        return laneCoordinator.prepareDirectReplacement(sequence, commitSequence, laneMask, orderCheck, commandId,
                shard, identities, timestamp, position, cancellations, resultTarget);
    }

    public TradeSettlement prepareDirectCancellation(long sequence, long userId, long orderId,
            java.util.UUID commandId, int shard, IdIndex identities, long timestamp, long position) {
        return laneCoordinator.prepareDirectCancellation(sequence, userId, orderId, commandId, shard,
                identities, timestamp, position);
    }

    public TradeSettlement prepareDirectCancellation(long sequence, long userId, long orderId,
            java.util.UUID commandId, int shard, IdIndex identities,
            long timestamp, long position, OrderResultTarget resultTarget) {
        return laneCoordinator.prepareDirectCancellation(sequence, userId, orderId, commandId, shard,
                identities, timestamp, position, resultTarget);
    }

    public TradeSettlement prepareDirectCancelBatch(long sequence, boolean finalChunk, long userId, long[] orders,
            int count, java.util.UUID commandId, int shard, IdIndex identities,
            long timestamp, long position, OrderResultTarget resultTarget) {
        return laneCoordinator.prepareDirectCancelBatch(sequence, finalChunk, userId, orders, count,
                commandId, shard, identities, timestamp, position, resultTarget);
    }

    public void publishMatcherOwned(TradeSettlement event) { laneCoordinator.publishMatcherOwned(event); }

    public void releaseMatcherSettlement(TradeSettlement event) { laneCoordinator.releaseMatcherSettlement(event); }

    public void discardMatcherSettlement(TradeSettlement event) { laneCoordinator.discardMatcherSettlement(event); }

    public void collectOrderBatchMatcherSettlement(TradeSettlement event, TerminalOrderSink terminalOrderSink) {
        laneCoordinator.collectOrderBatchMatcherSettlement(event, terminalOrderSink);
    }

    public StateChangeBuffer.OwnerIndexed<Order, Void> orderChanges() { return changedOrders; }
    public StateChangeBuffer.OwnerIndexed<Position, Position.IndexValue> positionChanges() { return changedPositions; }

    public AccountPartition accountLane(int index) { return accountLanes[index]; }
    public int accountLaneCount() { return accountLanes.length; }

    public void changedUser(long userId) { changedUsers.add(userId); }
    public void changedReservation(long orderId) { changedReservations.add(orderId); }
    public void addRiskPositionIdentity(long key) { riskPositionIdentities.add(key); }
    public void removeRiskPositionIdentity(long key) { riskPositionIdentities.remove(key); }
    public void restoreRevision(long value) { revision = value; }

    public void placePreparedOrder(long userId, com.surprising.aeron.service.order.ResolvedPlaceOrder command, java.util.UUID commandId,
                                   long requiredReservation, long clientKey, int symbolId, int assetId) {
        orderOps.placePreparedOrder(userId, command, commandId, requiredReservation, clientKey, symbolId, assetId);
    }

    public com.surprising.aeron.service.order.Order placeTriggerChildInLane(long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command, java.util.UUID commandId,
            long coreSequence, long openInterestSteps,
            com.surprising.aeron.service.core.identity.IdIndex identities,
            long clientKey, int assetId, boolean lifecycleSettled, boolean fundingInProgress) {
        return orderOps.placeTriggerChildInLane(userId, command, commandId, coreSequence, openInterestSteps,
                identities, clientKey, assetId, lifecycleSettled, fundingInProgress);
    }

    public void upsertAlgoOrder(com.surprising.aeron.service.core.identity.IdIndex identities,
                               long userId, com.surprising.aeron.protocol.CoreAlgoOrderCommand command, long clusterTimestamp) {
        algoOps.upsertAlgoOrder(identities, userId, command, clusterTimestamp);
    }

    public void upsertAlgoOrder(long userId, com.surprising.aeron.protocol.CoreAlgoOrderCommand command,
                               int symbolId, long clusterTimestamp) {
        algoOps.upsertAlgoOrder(userId, command, symbolId, clusterTimestamp);
    }

    public TriggerOrderOperations triggerOrders() { return triggerOps; }
}
