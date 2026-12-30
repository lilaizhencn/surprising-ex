package com.surprising.aeron.service.core;

import com.surprising.aeron.config.*;
import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.change.*;
import com.surprising.aeron.service.core.command.DirectCommandDispatcher;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.BizIndex;
import com.surprising.aeron.service.fee.FeePolicyBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.liquidation.LiquidationIndexOps;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.*;
import com.surprising.aeron.service.realtime.TradingRealtimeBoundary;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.settlement.*;
import com.surprising.aeron.service.snapshot.state.*;
import com.surprising.aeron.service.treasury.*;
import com.surprising.aeron.service.trigger.TriggerOrderOperations;
import com.surprising.product.api.ProductLine;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.agrona.collections.Long2LongHashMap;
import org.eclipse.collections.impl.map.mutable.primitive.*;
import org.eclipse.collections.impl.set.mutable.primitive.*;

/** 交易账户与账本的运行时：按产品线和 Lane 保存可变业务状态，Owner 负责命令交接、变化收集和完成水位。 */
@Accessors(fluent = true, chain = false)
public final class AccountBook implements AutoCloseable {
    @Getter
    final OrderFundsReservation.PendingTracker pendingReservations =
            new OrderFundsReservation.PendingTracker(this);

    @Getter ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
    long revision;
    @Getter final CoreCapacities topology;
    final AccountState accounts;
    private Throwable fatalFailure;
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

    @Getter final AccountTransactionRollback accountRollback;
    volatile Thread owner;
    private static final java.lang.invoke.VarHandle OWNER_THREAD;
    static final org.eclipse.collections.impl.list.mutable.primitive.LongArrayList
            EMPTY_POSITION_KEYS =
                    new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList(0);
    final IntObjectHashMap<RiskScanner.State> riskScans = new IntObjectHashMap<>();
    SystemLedgerCommand ledgerControl;
    final Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimers =
            new HashMap<>();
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
            captureMetadataUser =
                    (id, order) -> {
                        if (order != null && metadataOrderUsers.containsKey(id))
                            metadataOrderUsers.put(id, order.userId());
                    };
    final org.eclipse.collections.api.block.procedure.primitive.LongLongProcedure
            captureActiveMetadataUser =
                    (id, userId) -> {
                        if (userId != 0) return;
                        var route = bizIndex.activeOrders().activeOrderRoute(id);
                        if (route != null) metadataOrderUsers.put(id, route.userId());
                    };
    final StateChangeBuffer.OwnerIndexed<Position, Position.IndexValue> changedPositions =
            new StateChangeBuffer.OwnerIndexed<>(new StateChangeBuffer.Positions());
    final StateChangeBuffer<RiskScanner.LiquidationOrder> changedLiquidations =
            new StateChangeBuffer<>();
    final IntHashSet changedMarkPrices = new IntHashSet();
    final IntHashSet changedRiskScans = new IntHashSet();
    final HashSet<CoreLeverageKey> changedLeverages = new HashSet<>();
    final StateChangeBuffer<CoreAlgoOrderState> changedAlgoOrders = new StateChangeBuffer<>();
    final HashSet<CoreCancelAllAfterKey> changedCancelAllAfterTimers = new HashSet<>();
    final StateChangeBuffer<CoreTriggerOrderState> changedTriggerOrders = new StateChangeBuffer<>();
    final LongHashSet changedFeePolicies = new LongHashSet();
    TradingRealtimeBoundary.StateCapture realtimeCapture;
    static final int CHANGE_KEY_COMPACTION_THRESHOLD = 512;
    static final int EVENT_POOL_INITIAL_CAPACITY = 16;
    static final int EVENT_POOL_PREALLOCATE_COUNT = 4;
    final CoreRuntimeConfiguration configuration;
    final org.eclipse.collections.impl.list.mutable.primitive.LongArrayList userScratch =
            new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList(4);
    long publishedAccountCommitted;
    long dispatchedAccountCommitSequence;
    final java.util.ArrayDeque<AccountCommit> accountCommitEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<PlaceOrderCheckEvent> placeOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<ReplaceOrderCheckEvent> replacementOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<PlaceBatchCheckEvent> placeBatchOrderCheckEventPool =
            new java.util.ArrayDeque<>(EVENT_POOL_INITIAL_CAPACITY);
    final java.util.ArrayDeque<TradeSettlement> matcherSettlementEventPool =
            new java.util.ArrayDeque<>();
    final AccountCommit.Delta controlDelta = new AccountCommit.Delta();
    boolean orderBatchMutationScope;
    AccountState ownerAccountScope;
    TradeSettlementChanges ownerMatcherSettlementChangesScope;
    final TradeSettlementChanges[] matcherSettlementChangesRing;
    final int[] freeMatcherSettlementChangeSlots;
    int freeMatcherSettlementChangeCount;
    long retiredOwnerSequence;
    final AccountCommandService.Dispatcher control;
    final FundsTotal controlValidationFunds = new FundsTotal();
    final BizIndex.PositionUndo controlPositionUndo = new BizIndex.PositionUndo();
    boolean controlFundsValidated;
    private final TriggerOrderOperations triggerOps = new TriggerOrderOperations(this);
    private final AlgoOrderOperations algoOps = new AlgoOrderOperations(this);
    private final AccountMarketCatalog marketCatalog = new AccountMarketCatalog(this);
    private final AccountSnapshotViews snapshotViews = new AccountSnapshotViews(this);
    private final AccountOrderOperations orderOps = new AccountOrderOperations(this);
    private final AccountStateChangeTracker stateChanges = new AccountStateChangeTracker(this);
    private final AccountCoordinator accountCoordinator = new AccountCoordinator(this);
    private final AccountEntityQueries entityQueries = new AccountEntityQueries(this);
    private final AccountEntityMutations entityMutations = new AccountEntityMutations(this);

    static {
        try {
            OWNER_THREAD =
                    java.lang.invoke.MethodHandles.lookup()
                            .findVarHandle(AccountBook.class, "owner", Thread.class);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    public long marketRevision() {
        return marketRevision;
    }

    public StateChangeBuffer<RiskScanner.LiquidationOrder> changedLiquidations() {
        return changedLiquidations;
    }

    public StateChangeBuffer<CoreAlgoOrderState> changedAlgoOrders() {
        return changedAlgoOrders;
    }

    public StateChangeBuffer<CoreTriggerOrderState> changedTriggerOrders() {
        return changedTriggerOrders;
    }

    public boolean orderBatchMutationScope() {
        return orderBatchMutationScope;
    }

    public TradingRealtimeBoundary.StateCapture realtimeCapture() {
        return realtimeCapture;
    }

    public void bindFactIndexes(BizIndex indexes, IdIndex identities) {
        assertOwner();
        bizIndex = java.util.Objects.requireNonNull(indexes);
        indexIdentities = java.util.Objects.requireNonNull(identities);
    }

    BizIndex bizIndex() {
        assertOwner();
        CoreGuards.rejectStateIf(bizIndex == null, "position indexes are not bound");
        return bizIndex;
    }

    public com.surprising.aeron.service.core.index.LiquidationIndex.LiquidationRoute
            liquidationRoute(long id) {
        assertOwner();
        return bizIndex == null ? null : bizIndex.liquidations().route(id);
    }

    public AccountBook() {
        this(CoreConfiguration.standaloneCapacities(), CoreRuntimeConfiguration.standalone());
    }

    public AccountBook(CoreCapacities topology) {
        this(topology, CoreRuntimeConfiguration.standalone());
    }

    public AccountBook(CoreCapacities topology, CoreRuntimeConfiguration config) {
        java.util.Objects.requireNonNull(config);
        CoreGuards.rejectIf(topology == null, "lane topology is required");
        this.topology = topology;
        this.accounts =
                new AccountState(
                        0, topology.accountLaneQueueCapacity(), config.laneInitialEntities());
        this.accountRollback = new AccountTransactionRollback(this);
        this.configuration = config;
        int deltaRingCapacity = Math.min(64, Math.max(16, config.maxPendingMatching()));
        this.matcherSettlementChangesRing = new TradeSettlementChanges[deltaRingCapacity];
        this.freeMatcherSettlementChangeSlots = new int[deltaRingCapacity];
        this.freeMatcherSettlementChangeCount = deltaRingCapacity;
        for (int index = 0; index < deltaRingCapacity; index++) {
            matcherSettlementChangesRing[index] = new TradeSettlementChanges(index);
            freeMatcherSettlementChangeSlots[index] = index;
        }
        this.control = new AccountCommandService.Dispatcher(this);
        publishAccountCommittedSequence(accounts);
        for (int i = 0; i < EVENT_POOL_PREALLOCATE_COUNT; i++) {
            accountCommitEventPool.addFirst(new AccountCommit());
            placeOrderCheckEventPool.addFirst(new PlaceOrderCheckEvent());
            replacementOrderCheckEventPool.addFirst(new ReplaceOrderCheckEvent());
            placeBatchOrderCheckEventPool.addFirst(new PlaceBatchCheckEvent());
        }
    }

    public static void requireUserId(long userId) {
        CoreGuards.rejectIf(userId <= 0, "userId must be positive");
    }

    public AccountState accountsForUser(long userId) {
        requireAccountAccessForState(accounts, userId);
        return accounts;
    }

    public AccountState readableAccountsForUser(long userId) {
        requireUserId(userId);
        return accounts;
    }

    public void requireAccountAccessForState(AccountState lane, long userId) {
        requireUserId(userId);
        requireAccountAccessForState(lane);
    }

    void requireAccountAccessForState(AccountState lane) {
        CoreGuards.rejectStateIf(lane != accounts, "account access crossed its owning Lane");
        lane.assertOwner();
    }

    public int laneWorkerDepth(int laneId) {
        assertOwner();
        CoreGuards.rejectIf(laneId != 0, "invalid Lane id");
        return 0;
    }

    public void writeAccountLaneMetrics(
            int laneId, com.surprising.aeron.protocol.CoreLaneMetricsCodec.Encoder encoder) {
        assertOwner();
        CoreGuards.rejectIf(laneId != 0 || encoder == null, "invalid Lane metrics request");
        accountLane(laneId)
                .writeMetrics(
                        encoder,
                        0,
                        laneWorkerCapacity(laneId),
                        observeLaneQueueHighWaterMark(laneId, 0));
    }

    public int laneWorkerCapacity(int laneId) {
        assertOwner();
        return accountLane(laneId).queueCapacity();
    }

    public int observeLaneQueueHighWaterMark(int laneId, int depth) {
        assertOwner();
        return accountLane(laneId).updateQueueHighWaterMark(depth);
    }

    public void releaseRetiredOrderFence(long sequence) {
        assertOwner();
        CoreGuards.rejectStateIf(
                sequence < retiredOwnerSequence, "order retirement fence moved backwards");
        retiredOwnerSequence = sequence;
    }

    public void assertAccountLanesHealthy() {
        Throwable problem = fatalFailure;
        if (problem instanceof RuntimeException runtime) throw runtime;
        if (problem instanceof Error error) throw error;
        if (problem != null) throw new IllegalStateException("account lane failed", problem);
    }

    public void recordFailure(Throwable problem) {
        if (fatalFailure == null) fatalFailure = problem;
    }

    public void bindLedgerPositionOwner() {
        assertOwner();
        if (bizIndex != null) bizIndex.bindBusinessOwner(Thread.currentThread());
    }

    public long ledgerOrderCheckOpenInterest(String instrumentId) {
        CoreGuards.rejectStateIf(bizIndex == null, "position indexes are not bound");
        return bizIndex.openInterest().openInterestSteps(instrumentId);
    }

    public void applyLedgerSettlementPositions(TradeSettlementChanges changes, IdIndex identities) {
        if (this.bizIndex != null) this.bizIndex.applySettlementPositions(changes, identities);
    }

    public void applyLedgerControlPositions(BizIndex.PositionUndo undo) {
        if (bizIndex != null)
            bizIndex.applyControlPositions(changedPositions, indexIdentities, undo);
    }

    public void rollbackLedgerPositions(BizIndex.PositionUndo undo) {
        if (bizIndex != null) undo.rollback(bizIndex);
    }

    public void dispatchLedgerCommand(SystemLedgerCommand command) {
        assertOwner();
        CoreGuards.rejectIf(command == null, "Ledger command is required");
        CoreGuards.rejectStateIf(
                ledgerControl != null && ledgerControl != command,
                "another control command owns the Ledger financial scope");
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

    public void dispatchControl(java.util.function.Supplier<Object> operation) {
        control.dispatch(DirectCommandDispatcher.OperationType.SETTLEMENT, operation);
    }

    public void dispatchRisk(java.util.function.Supplier<Object> operation) {
        control.dispatch(DirectCommandDispatcher.OperationType.RISK, operation);
    }

    public RiskScanner.LiquidationBatch riskLiquidationBatch(int capacity) {
        CoreGuards.rejectIf(
                capacity <= 0 || capacity > 4_096, "invalid risk liquidation batch capacity");
        AccountState lane = accounts;
        RiskScanner.LiquidationBatch batch = lane.riskLiquidationBatch();
        if (batch == null || batch.capacity() < capacity) {
            batch = new RiskScanner.LiquidationBatch(capacity);
            lane.riskLiquidationBatch(batch);
        }
        batch.reset();
        return batch;
    }

    public boolean pollControl() {
        return control.poll();
    }

    public String controlDiagnostics() {
        return control.diagnostics();
    }

    public Object controlResult() {
        return control.result();
    }

    public void readFence(long userId, long committedCoreSequence) {
        accountCoordinator.readFence(userId, committedCoreSequence);
    }

    public void readFenceAll(long committedCoreSequence) {
        accountCoordinator.readFenceAll(committedCoreSequence);
    }

    public <T> T withUserAccount(
            long userId, java.util.function.Function<AccountState, T> operation) {
        requireUserId(userId);
        return withAccounts(operation);
    }

    public <T> T withAccounts(java.util.function.Function<AccountState, T> operation) {
        AccountState scoped = currentAccountCommandScope();
        return scoped == null
                ? inAccountCommandScope(accounts, operation)
                : operation.apply(scoped);
    }

    public <T> T inAccountCommandScope(
            AccountState lane, java.util.function.Function<AccountState, T> operation) {
        enterAccountCommandScope(lane);
        try {
            return operation.apply(lane);
        } finally {
            exitAccountCommandScope(lane);
        }
    }

    public AccountState currentAccountCommandScope() {
        return Thread.currentThread() == owner ? ownerAccountScope : null;
    }

    public <T> T readAccountLane(
            AccountState lane, java.util.function.Function<AccountState, T> query) {
        return accountCoordinator.readAccountLane(lane, query);
    }

    public void executeAccountQuery(AccountTask query) {
        assertOwner();
        query.execute(accounts);
    }

    public TradeSettlementChanges currentMatcherSettlementChangesScope() {
        return Thread.currentThread() == owner ? ownerMatcherSettlementChangesScope : null;
    }

    public void enterAccountCommandScope(AccountState lane) {
        accountCoordinator.enterAccountCommandScope(lane);
    }

    public void enterMatcherSettlementScope(AccountState lane, TradeSettlementChanges changes) {
        accountCoordinator.enterMatcherSettlementScope(lane, changes);
    }

    public void exitAccountCommandScope(AccountState lane) {
        accountCoordinator.exitAccountCommandScope(lane);
    }

    public void exitMatcherSettlementScope(AccountState lane, TradeSettlementChanges changes) {
        accountCoordinator.exitMatcherSettlementScope(lane, changes);
    }

    public void requireAccountAccess(long userId) {
        AccountState scoped = currentAccountCommandScope();
        CoreGuards.rejectStateIf(scoped == null, "account lane command scope is required");
        requireAccountAccessForState(scoped, userId);
    }

    public void applyAccountUsers(
            AccountState lane,
            org.eclipse.collections.impl.list.mutable.primitive.LongArrayList users,
            long coreSequence) {
        accountCoordinator.applyAccountUsers(lane, users, coreSequence);
    }

    public void publishAccountCommittedSequence(AccountState lane) {
        accountCoordinator.publishAccountCommittedSequence(lane);
    }

    static AccountBalance copyBalance(IntObjectHashMap<AccountBalance> balances, int assetId) {
        AccountBalance balance = balances == null ? null : balances.get(assetId);
        return balance == null
                ? null
                : new AccountBalance(
                        balance.userId(),
                        balance.assetId(),
                        balance.availableUnits(),
                        balance.lockedUnits());
    }

    static IntObjectHashMap<AccountBalance> copyBalances(
            IntObjectHashMap<AccountBalance> balances) {
        if (balances == null) return null;
        IntObjectHashMap<AccountBalance> copy = new IntObjectHashMap<>(balances.size());
        balances.forEachKeyValue((assetId, balance) ->
                copy.put(
                        assetId,
                        new AccountBalance(
                                balance.userId(),
                                balance.assetId(),
                                balance.availableUnits(),
                                balance.lockedUnits())));
        return copy;
    }

    public static LongObjectHashMap<IntObjectHashMap<AccountBalance>> copyAllBalances(
            LongObjectHashMap<IntObjectHashMap<AccountBalance>> balances) {
        LongObjectHashMap<IntObjectHashMap<AccountBalance>> copy =
                new LongObjectHashMap<>(balances.size());
        balances.forEachKeyValue(
                (userId, userBalances) -> copy.put(userId, copyBalances(userBalances)));
        return copy;
    }

    public static LongObjectHashMap<LongLongHashMap> copyClientOrderIndex(
            LongObjectHashMap<Long2LongHashMap> index) {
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
        AccountState scoped = currentAccountCommandScope();
        if (scoped != null) laneDelta(scoped).putUser(userId, value);
    }

    public void publishOrder(long orderId, Order value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped != null) laneDelta(scoped).putOrder(orderId, value);
    }

    public void publishReservation(long orderId, OrderFundsReservation value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped != null) laneDelta(scoped).putReservation(orderId, value);
    }

    public void publishPosition(long positionKey, Position value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped != null) laneDelta(scoped).putPosition(positionKey, value);
    }

    void publishLiquidation(long liquidationId, RiskScanner.LiquidationOrder value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped == null) changedLiquidations.put(liquidationId, value);
        else laneDelta(scoped).putLiquidation(liquidationId, value);
    }

    public void publishRiskSnapshot(long positionKey, RiskMarginCalculator.Snapshot value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped == null) changedRiskSnapshots.put(positionKey, value);
        else laneDelta(scoped).putRiskSnapshot(positionKey, value);
    }

    public void publishTriggerOrder(long id, CoreTriggerOrderState value) {
        AccountState scoped = currentAccountCommandScope();
        if (scoped == null) {
            changedTriggerOrders.put(id, value);
        } else laneDelta(scoped).putTrigger(id, value);
    }

    public void freezeControlValues() {
        controlDelta.freezeControlValues();
    }

    public AccountCommit.Delta laneDelta(AccountState lane) {
        TradeSettlementChanges changes = lane.matcherSettlementChanges();
        CoreGuards.rejectStateIf(lane != accounts, "invalid account lane");
        return changes == null ? controlDelta : changes.laneDelta();
    }

    public void publishUser(AccountState lane, long userId, UserAccount value) {
        laneDelta(lane).putUser(userId, value);
    }

    public void publishOrder(AccountState lane, long orderId, Order value) {
        laneDelta(lane).putOrder(orderId, value);
    }

    public void publishReservation(AccountState lane, long orderId, OrderFundsReservation value) {
        laneDelta(lane).putReservation(orderId, value);
    }

    public void publishPosition(AccountState lane, long positionKey, Position value) {
        laneDelta(lane).putPosition(positionKey, value);
    }

    public void flushPublishedChanges() {
        stateChanges.flushPublishedChanges();
    }

    public TradeSettlementChanges acquireMatcherSettlementChanges() {
        return accountCoordinator.acquireMatcherSettlementChanges();
    }

    public void releaseMatcherSettlementChanges(TradeSettlementChanges changes) {
        accountCoordinator.releaseMatcherSettlementChanges(changes);
    }

    @Override
    public void close() {}

    public org.eclipse.collections.api.map.primitive.LongLongMap metadataOrderUsers(
            Iterable<Long> orderIds) {
        return stateChanges.metadataOrderUsers(orderIds);
    }

    public AccountCommit dispatchAccountMutation(
            long coreSequence,
            Iterable<Long> userIds,
            org.eclipse.collections.api.map.primitive.LongLongMap orderUsers,
            Iterable<Long> triggerIds,
            long timestamp,
            long position) {
        return accountCoordinator.dispatchAccountMutation(
                coreSequence, userIds, orderUsers, triggerIds, timestamp, position);
    }

    public AccountCommit dispatchBatchCommit(
            long coreSequence,
            Iterable<Long> userIds,
            org.eclipse.collections.api.map.primitive.LongLongMap orderUsers,
            long timestamp,
            long position,
            long responseUserId,
            OrderResultTarget target,
            IdIndex identities) {
        return accountCoordinator.dispatchBatchCommit(
                coreSequence,
                userIds,
                orderUsers,
                timestamp,
                position,
                responseUserId,
                target,
                identities);
    }

    public boolean accountCommitComplete(AccountCommit event) {
        return accountCoordinator.accountCommitComplete(event);
    }

    public void releaseAccountCommit(AccountCommit event) {
        accountCoordinator.releaseAccountCommit(event);
    }

    public PlaceOrderCheckEvent acquirePlaceOrderCheck() {
        return accountCoordinator.acquirePlaceOrderCheck();
    }

    public void discardPlaceOrderCheck(PlaceOrderCheckEvent event) {
        accountCoordinator.discardPlaceOrderCheck(event);
    }

    public PlaceOrderCheckEvent dispatchPlaceOrderCheck(
            long coreSequence,
            long userId,
            PlaceOrderCheckEvent event,
            java.util.UUID commandId,
            SystemFunds.SettlementStatus settlementStatus,
            int assetId,
            IdIndex identities,
            long timestamp,
            long position) {
        return accountCoordinator.dispatchPlaceOrderCheck(
                coreSequence,
                userId,
                event,
                commandId,
                settlementStatus,
                assetId,
                identities,
                timestamp,
                position);
    }

    public void releasePlaceOrderCheck(PlaceOrderCheckEvent event) {
        accountCoordinator.releasePlaceOrderCheck(event);
    }

    public ReplaceOrderCheckEvent dispatchReplaceOrderCheck(
            long sequence,
            long userId,
            long originalOrderId,
            com.surprising.aeron.protocol.AmendOrderCommand amend,
            com.surprising.aeron.protocol.ReplaceOrderCommand replace,
            com.surprising.aeron.service.order.OrderCheckService.Context decision,
            int matcherShard,
            IdIndex identities) {
        return accountCoordinator.dispatchReplaceOrderCheck(
                sequence,
                userId,
                originalOrderId,
                amend,
                replace,
                decision,
                matcherShard,
                identities);
    }

    public void releaseReplaceOrderCheck(ReplaceOrderCheckEvent event) {
        accountCoordinator.releaseReplaceOrderCheck(event);
    }

    public PlaceBatchCheckEvent dispatchPlaceBatchOrderCheck(
            long coreSequence,
            long userId,
            java.util.UUID commandId,
            ResolvedPlaceOrder[] orders,
            long[] clientKeys,
            Order[] admittedOrders,
            int itemCount,
            int matcherShard,
            IdIndex identities,
            PendingOrderBatch source,
            long timestamp,
            long position) {
        return accountCoordinator.dispatchPlaceBatchOrderCheck(
                coreSequence,
                userId,
                commandId,
                orders,
                clientKeys,
                admittedOrders,
                itemCount,
                matcherShard,
                identities,
                source,
                timestamp,
                position);
    }

    public void registerPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        accountCoordinator.registerPlaceBatchOrderCheck(event);
    }

    public void collectPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        accountCoordinator.collectPlaceBatchOrderCheck(event);
    }

    public void discardPlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        accountCoordinator.discardPlaceBatchOrderCheck(event);
    }

    public void releasePlaceBatchOrderCheck(PlaceBatchCheckEvent event) {
        accountCoordinator.releasePlaceBatchOrderCheck(event);
    }

    public void rollbackPlaceBatchOrderCheckInLane(
            AccountState lane,
            long userId,
            long coreSequence,
            ResolvedPlaceOrder[] orders,
            long[] clientKeys,
            int admittedCount,
            UserAccount userBefore) {
        accountCoordinator.rollbackPlaceBatchOrderCheckInLane(
                lane, userId, coreSequence, orders, clientKeys, admittedCount, userBefore);
    }

    public ResolvedPlaceOrder collectPlaceOrderCheck(PlaceOrderCheckEvent event) {
        return accountCoordinator.collectPlaceOrderCheck(event);
    }

    public void dispatchMatcherFinancialSettlement(TradeSettlement event) {
        accountCoordinator.dispatchMatcherFinancialSettlement(event);
    }

    public boolean pollMatcherFinancialSettlement(TradeSettlement event) {
        return accountCoordinator.pollMatcherFinancialSettlement(event);
    }

    public boolean collectMatcherSettlement(
            TradeSettlement event,
            TerminalOrderSink terminalOrderSink,
            com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
            com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
        return accountCoordinator.collectMatcherSettlement(
                event, terminalOrderSink, changedUsers, changedOrders);
    }

    public boolean hasChangedOrder(long orderId) {
        assertOwner();
        return changedOrders.containsKey(orderId);
    }

    public Order changedOrderValue(long orderId) {
        assertOwner();
        return changedOrders.get(orderId);
    }

    public Position changedPositionValue(long positionKey) {
        assertOwner();
        return changedPositions.get(positionKey);
    }

    @FunctionalInterface
    public interface TerminalOrderSink {
        void accept(long orderId, long userId, String clientOrderId);

        default void acceptBatch(AccountCommit.Delta delta) {
            for (int index = 0; index < delta.terminalOrderCount(); index++) {
                accept(
                        delta.terminalOrderId(index),
                        delta.terminalOrderUser(index),
                        delta.terminalOrderClient(index));
            }
        }

        default void completeSequence() {}
    }

    public void completeMatcherPendingReservations(
            AccountState lane, TradeSettlementPlan plan, Order orderCheckVersion) {
        accountCoordinator.completeMatcherPendingReservations(lane, plan, orderCheckVersion);
    }

    public void stampMatcherOrders(
            AccountState lane, TradeSettlementPlan plan, long timestamp, long clusterPosition) {
        accountCoordinator.stampMatcherOrders(lane, plan, timestamp, clusterPosition);
    }

    public void recordUserSettlementChanges(long userId, int assetId, long positionKey) {
        assertOwner();
        CoreGuards.rejectIf(
                userId <= 0 || assetId < 0 || positionKey <= 0, "invalid user settlement changes");
        markUserChanged(userId);
        markBalancesChanged();
        changedPosition(positionKey);
    }

    public void rebuildAccountLaneHashes() {
        assertOwner();
        accounts.rebuildLocalHashes();
        publishAccountCommittedSequence(accounts);
    }

    public java.util.List<AccountLaneSnapshot> accountLaneSnapshots(
            long fenceSequence, TradingCoreState globalState) {
        return snapshotViews.accountLaneSnapshots(fenceSequence, globalState);
    }

    public boolean selfTradeAllowed(long userId) {
        if (configuration == null) return false;
        if (configuration.selfTradeAllowedUsers().contains(userId)) {
            return true;
        }
        return configuration.selfTradePreventionMode()
                == com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode.OFF;
    }

    /**
     * 返回指定用户适用的自成交防范模式。配置在 {@code selfTradeAllowedUsers} 中的做市白名单用户无条件返回 {@code OFF}。
     */
    public com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode
            selfTradePreventionMode(long userId) {
        if (configuration != null && configuration.selfTradeAllowedUsers().contains(userId)) {
            return com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode.OFF;
        }
        return configuration == null
                ? com.surprising.aeron.config.CoreRuntimeConfiguration.SelfTradePreventionMode
                        .CANCEL_RESTING
                : configuration.selfTradePreventionMode();
    }

    public boolean hasUnfinishedSettlementRing() {
        return snapshotViews.hasUnfinishedSettlementRing();
    }

    public void requireSnapshotFenceReady() {
        snapshotViews.requireSnapshotFenceReady();
    }

    public boolean hasUncommittedCommandChanges() {
        assertOwner();
        return snapshotProjectionStateDirty()
                || systemFunds.hasChangedValues()
                || ledgerControl != null;
    }

    boolean snapshotProjectionStateDirty() {
        return !changedUsers.isEmpty()
                || balancesChanged
                || !changedOrders.isEmpty()
                || !changedReservations.isEmpty()
                || !changedPositions.isEmpty()
                || !changedLiquidations.isEmpty()
                || !changedMarkPrices.isEmpty()
                || !changedRiskSnapshots.isEmpty()
                || !changedRiskScans.isEmpty()
                || !changedLeverages.isEmpty()
                || !changedAlgoOrders.isEmpty()
                || !changedCancelAllAfterTimers.isEmpty()
                || !changedTriggerOrders.isEmpty()
                || !changedFeePolicies.isEmpty()
                || accountRollback.hasCaptured();
    }

    public void restoreAccountLaneSnapshots(
            java.util.List<AccountLaneSnapshot> snapshots,
            long fenceSequence,
            TradingCoreState globalState) {
        snapshotViews.restoreAccountLaneSnapshots(snapshots, fenceSequence, globalState);
    }

    public static void validateAccountLaneSnapshotManifest(
            java.util.List<AccountLaneSnapshot> snapshots,
            long fenceSequence,
            TradingCoreState globalState,
            CoreCapacities topology) {
        AccountSnapshotViews.validateAccountLaneSnapshotManifest(
                snapshots, fenceSequence, globalState, topology);
    }

    public void bindOwner() {
        Thread current = Thread.currentThread();
        if (owner == null && OWNER_THREAD.compareAndSet(this, null, current)) return;
        CoreGuards.rejectStateIf(
                owner != current, "trading runtime state is bound to another thread");
    }

    public void assertOwner() {
        if (Thread.currentThread() != owner) bindOwner();
    }

    public void releaseOwnerForHandoff() {
        accounts.releaseOwnerForHandoff();
        systemFunds.releaseOwnerForHandoff();
        owner = null;
    }

    public long revision() {
        assertOwner();
        return revision;
    }

    public void beginOrderBatchMutationScope() {
        assertOwner();
        CoreGuards.rejectStateIf(
                orderBatchMutationScope, "order batch mutation scope is already active");
        CoreGuards.rejectStateIf(
                snapshotProjectionStateDirty()
                        || systemFunds.hasChangedValues()
                        || ledgerControl != null,
                "order batch requires a clean command mutation set");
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
        CoreGuards.rejectStateIf(orderBatchMutationScope, "order batch cannot mutate " + domain);
    }

    public java.util.function.BooleanSupplier beginCommandRollback(
            long revisionCheckpoint, long coreSequence) {
        return snapshotViews.beginCommandRollback(revisionCheckpoint, coreSequence);
    }

    public void rollbackActiveCommand(long revisionCheckpoint, long coreSequence) {
        snapshotViews.rollbackActiveCommand(revisionCheckpoint, coreSequence);
    }

    public void requireRevisionCapacity() {
        assertOwner();
        if (revision == Long.MAX_VALUE)
            throw new ArithmeticException("runtime command revision overflow");
    }

    public void incrementCommandRevision() {
        assertOwner();
        if (control.active()) {
            control.recordRevisionDelta();
            return;
        }
        setMetadata(productLine, Math.incrementExact(revision));
    }

    public void setMetadata(ProductLine productLine, long revision) {
        assertOwner();
        CoreGuards.rejectIf(productLine == null || revision < 0, "invalid runtime metadata");
        this.productLine = productLine;
        this.revision = revision;
    }

    public CoreRiskScanControlView riskScanControl() {
        assertOwner();
        return riskScanControl;
    }

    public void setRiskScanControl(CoreRiskScanControlView value) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("risk-scan control");
        CoreGuards.rejectIf(value == null, "risk scan control is required");
        riskScanControl = value;
    }

    public UserAccount user(long userId) {
        return entityQueries.user(userId);
    }

    public UserAccount requireUser(long userId) {
        UserAccount user = user(userId);
        if (user == null)
            throw new IllegalArgumentException("runtime user is not registered: " + userId);
        return user;
    }

    public UserAccount user(AccountState lane, long userId) {
        requireAccountAccessForState(lane, userId);
        return lane.user(userId);
    }

    public AccountBalance balance(long userId, int assetId) {
        return entityQueries.balance(userId, assetId);
    }

    public AccountBalance balance(AccountState lane, long userId, int assetId) {
        requireAccountAccessForState(lane, userId);
        IntObjectHashMap<AccountBalance> balances = lane.userBalances(userId);
        return balances == null ? null : balances.get(assetId);
    }

    public IntObjectHashMap<AccountBalance> balancesForUser(AccountState lane, long userId) {
        requireAccountAccessForState(lane, userId);
        return copyBalances(lane.userBalances(userId));
    }

    public long nextRiskReservationId(long userId, long cursor) {
        return entityQueries.nextRiskReservationId(userId, cursor);
    }

    public long nextRiskPositionKey(long userId, String cursor, IdIndex identities) {
        return entityQueries.nextRiskPositionKey(userId, cursor, identities);
    }

    public boolean hasOpenAccountExposure(long userId) {
        return entityQueries.hasOpenAccountExposure(userId);
    }

    public boolean hasOpenLeverageExposure(CoreLeverageKey key, int symbolId) {
        return entityQueries.hasOpenLeverageExposure(key, symbolId);
    }

    public void markUserChanged(long userId) {
        assertOwner();
        AccountState lane = currentAccountCommandScope();
        if (lane == null) changedUsers.add(userId);
        else laneDelta(lane).putUser(userId, lane.user(userId));
    }

    public long[] reservationIdsForUser(long userId) {
        assertOwner();
        return withUserAccount(userId, lane -> reservationIdsForUser(lane, userId));
    }

    public int reservationCountForUser(long userId) {
        assertOwner();
        return withUserAccount(userId, lane -> reservationCountForUser(lane, userId));
    }

    public long[] reservationIdsForUser(AccountState lane, long userId) {
        return entityQueries.reservationIdsForUser(lane, userId);
    }

    public int reservationCountForUser(AccountState lane, long userId) {
        requireAccountAccessForState(lane, userId);
        var ids = lane.reservationIds(userId);
        return ids == null ? 0 : ids.size();
    }

    public long[] positionKeysForUser(long userId) {
        assertOwner();
        return withUserAccount(userId, lane -> positionKeysForUser(lane, userId));
    }

    public int positionCountForUser(long userId) {
        assertOwner();
        return withUserAccount(userId, lane -> positionCountForUser(lane, userId));
    }

    public long[] positionKeysForUser(AccountState lane, long userId) {
        requireAccountAccessForState(lane, userId);
        LongHashSet keys = lane.positionKeys(userId);
        return keys == null ? new long[0] : keys.toArray();
    }

    public int positionCountForUser(AccountState lane, long userId) {
        requireAccountAccessForState(lane, userId);
        LongHashSet keys = lane.positionKeys(userId);
        return keys == null ? 0 : keys.size();
    }

    public NavigableSet<CoreLeverageKey> leverageKeysForUser(AccountState lane, long userId) {
        return entityQueries.leverageKeysForUser(lane, userId);
    }

    public Long leverage(AccountState lane, CoreLeverageKey key) {
        requireAccountAccessForState(lane, key.userId());
        return lane.leverage(key);
    }

    public Order order(AccountState lane, long orderId) {
        requireAccountAccessForState(lane);
        return lane.order(orderId);
    }

    public OrderFundsReservation reservation(AccountState lane, long orderId) {
        requireAccountAccessForState(lane);
        return lane.reservation(orderId);
    }

    public Position position(AccountState lane, long positionKey) {
        requireAccountAccessForState(lane);
        return lane.position(positionKey);
    }

    public Order order(long orderId) {
        return entityQueries.order(orderId);
    }

    public OrderFundsReservation reservation(long orderId) {
        return entityQueries.reservation(orderId);
    }

    public Position position(long positionKey) {
        return entityQueries.position(positionKey);
    }

    public org.eclipse.collections.impl.list.mutable.primitive.LongArrayList
            positionKeysForUserAndSymbolPrimitive(long userId, int symbolId) {
        return entityQueries.positionKeysForUserAndSymbolPrimitive(userId, symbolId);
    }

    public RiskScanner.LiquidationOrder liquidation(long liquidationId) {
        return entityQueries.liquidation(liquidationId);
    }

    public RiskScanner.LiquidationOrder activeLiquidation(
            long userId, int symbolId, CorePositionSide positionSide) {
        return entityQueries.activeLiquidation(userId, symbolId, positionSide);
    }

    public boolean hasUnresolvedLiquidation(String instrumentId, int symbolId) {
        return entityQueries.hasUnresolvedLiquidation(instrumentId, symbolId);
    }

    public MarkPrice markPrice(int symbolId) {
        assertOwner();
        return markPrices.get(symbolId);
    }

    public MarkPrice markPrice(AccountState lane, int symbolId) {
        lane.assertOwner();
        return markPrices.get(symbolId);
    }

    public RiskMarginCalculator.Snapshot riskSnapshot(long positionKey) {
        assertOwner();
        accounts.assertOwner();
        return accounts.riskSnapshot(positionKey);
    }

    public RiskScanner.State riskScan(int symbolId) {
        assertOwner();
        return riskScans.get(symbolId);
    }

    public RiskScanner.State firstIncompleteRiskScan() {
        return marketCatalog.firstIncompleteRiskScan();
    }

    public RiskScanner.State firstRiskIncompleteScan() {
        return marketCatalog.firstRiskIncompleteScan();
    }

    static int compareRiskProgress(RiskScanner.State left, RiskScanner.State right) {
        return AccountMarketCatalog.compareRiskProgress(left, right);
    }

    public int incompleteRiskScanCount() {
        return marketCatalog.incompleteRiskScanCount();
    }

    public long nextLiquidationId() {
        assertOwner();
        return nextLiquidationId;
    }

    public CoreTreasuryState systemFundsForQuery(IdIndex identities) {
        return queryLedgerAtRest(ledger -> SnapshotWriter.writeSystemFunds(ledger, identities));
    }

    public <T> T queryLedgerAtRest(java.util.function.Function<SystemFunds, T> read) {
        assertOwner();
        java.util.Objects.requireNonNull(read, "Ledger read is required");
        CoreGuards.rejectStateIf(
                ledgerControl != null, "Treasury query requires committed control work");
        return read.apply(systemFunds);
    }

    public void publishRiskPositionInputs() {
        assertOwner();
        CoreGuards.rejectStateIf(
                ledgerControl != null && !ledgerControl.allowsRiskInput(),
                "risk input requires a completed financial phase before scope close");
        if (ledgerControl != null) ledgerControl.publishRiskPositionInputs();
    }

    public SystemFunds systemFunds() {
        assertOwner();
        CoreGuards.rejectStateIf(
                currentAccountCommandScope() != null,
                "Account Lane cannot access SystemLedger-owned Treasury");
        return systemFunds;
    }

    public Iterable<String> instrumentIdsForQuery() {
        assertOwner();
        return () ->
                new java.util.Iterator<>() {
                    private final java.util.Iterator<CoreInstrument> values =
                            instruments.values().iterator();

                    public boolean hasNext() {
                        return values.hasNext();
                    }

                    public String next() {
                        return values.next().instrumentId();
                    }
                };
    }

    public CoreInstrument instrument(String instrumentId) {
        return instrument(com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
    }

    public CoreInstrument requireInstrument(String instrumentId) {
        CoreInstrument instrument = instrument(instrumentId);
        if (instrument == null)
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_FOUND", "instrument state is missing");
        return instrument;
    }

    public CoreInstrument instrument(int instrumentId) {
        assertOwner();
        return instruments.get(instrumentId);
    }

    public CoreInstrument instrument(AccountState lane, String instrumentId) {
        lane.assertOwner();
        return instruments.get(com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
    }

    public void registerInstrument(CoreInstrument instrument) {
        marketCatalog.registerInstrument(instrument);
    }

    public void updateInstrumentConfiguration(CoreInstrument instrument, CoreInstrument updated) {
        marketCatalog.updateInstrumentConfiguration(instrument, updated);
    }

    public void updateInstrumentMaintenance(
            CoreInstrument instrument,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance
                    maintenance) {
        marketCatalog.updateInstrumentMaintenance(instrument, maintenance);
    }

    public Long leverage(CoreLeverageKey key) {
        assertOwner();
        return withUserAccount(key.userId(), lane -> lane.leverage(key));
    }

    public Long leverage(
            AccountState lane, long userId, String canonicalSymbol, CoreMarginMode marginMode) {
        requireAccountAccessForState(lane, userId);
        LeverageLookup lookup = lane.leverageLookup();
        lookup.set(userId, canonicalSymbol, marginMode);
        try {
            return lane.leverage(lookup);
        } finally {
            lookup.clear();
        }
    }

    public void putLeverage(CoreLeverageKey key, long leveragePpm) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("leverage state");
        CoreGuards.rejectIf(key == null || leveragePpm < 1_000_000L, "invalid runtime leverage");
        withUserAccount(
                key.userId(),
                lane -> {
                    lane.storeLeverage(key, leveragePpm);
                    HashSet<CoreLeverageKey> userKeys = lane.leverageKeys(key.userId());
                    if (userKeys == null) {
                        userKeys = new HashSet<>();
                        lane.storeLeverageKeys(key.userId(), userKeys);
                    }
                    userKeys.add(key);
                    return null;
                });
        if (currentAccountCommandScope() == null) recordLeverageChange(key, leveragePpm);
    }

    public void recordLeverageChange(CoreLeverageKey key, long leveragePpm) {
        assertOwner();
        changedLeverages.add(key);
        if (realtimeCapture != null) realtimeCapture.leverage(key, leveragePpm);
    }

    public com.surprising.aeron.service.core.index.AlgoOrderIndex.AlgoRoute algoRoute(long id) {
        assertOwner();
        return bizIndex == null ? null : bizIndex.algos().value(id);
    }

    public com.surprising.aeron.service.core.index.TriggerOrderIndex.TriggerRoute triggerRoute(
            long id) {
        assertOwner();
        if (bizIndex != null) return bizIndex.triggers().route(id);
        var value = triggerOrder(id);
        return value == null
                ? null
                : com.surprising.aeron.service.core.index.TriggerOrderIndex.TriggerRoute.from(
                        value);
    }

    public CoreAlgoOrderState algoOrder(long algoOrderId) {
        assertOwner();
        accounts.assertOwner();
        return accounts.algoOrder(algoOrderId);
    }

    public boolean hasAlgoClient(long userId, String clientId) {
        assertOwner();
        return withUserAccount(
                userId,
                lane ->
                        lane.anyAlgoOrder(value ->
                                value.userId() == userId
                                        && value.clientAlgoOrderId().equals(clientId)));
    }

    public void publishAlgoOrder(CoreAlgoOrderState order) {
        assertOwner();
        AccountState scoped = currentAccountCommandScope();
        if (scoped == null) changedAlgoOrders.put(order.algoOrderId(), order);
        else laneDelta(scoped).putAlgo(order.algoOrderId(), order);
    }

    public void putAlgoOrder(CoreAlgoOrderState algoOrder) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("algo-order state");
        CoreGuards.rejectIf(algoOrder == null, "invalid runtime algo order");
        withUserAccount(
                algoOrder.userId(),
                lane -> {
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
        CoreGuards.rejectIf(key == null || timer == null, "invalid runtime cancel-all-after timer");
        cancelAllAfterTimers.put(key, timer);
        changedCancelAllAfterTimers.add(key);
    }

    public void updateCancelAllAfter(long userId, CoreCancelAllAfterCommand command) {
        algoOps.updateCancelAllAfter(userId, command);
    }

    public CoreTriggerOrderState changedTriggerOrder(long id) {
        assertOwner();
        return changedTriggerOrders.get(id);
    }

    public CoreTriggerOrderState triggerOrder(long triggerOrderId) {
        assertOwner();
        accounts.assertOwner();
        return accounts.triggerOrder(triggerOrderId);
    }

    public void putTriggerOrder(CoreTriggerOrderState triggerOrder) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("trigger-order state");
        CoreGuards.rejectIf(triggerOrder == null, "invalid runtime trigger order");
        accountRollback.captureTriggerOrderBefore(
                triggerOrder.triggerOrderId(), triggerOrder.userId());
        withUserAccount(
                triggerOrder.userId(),
                lane -> {
                    lane.putTrigger(triggerOrder);
                    publishTriggerOrder(triggerOrder.triggerOrderId(), triggerOrder);
                    return null;
                });
    }

    /** 仓位被强平归零时原子撤销该仓位全部 PENDING 止盈止损触发单，杜绝孤儿触发单残留。 */
    public int cancelPositionPendingTriggers(
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide) {
        assertOwner();
        if (instrumentId == null || marginMode == null || positionSide == null) {
            return 0;
        }
        List<CoreTriggerOrderState> toCancel =
                withUserAccount(
                        userId,
                        lane -> {
                            LongHashSet ids = lane.triggerIds(userId);
                            if (ids == null || ids.isEmpty()) {
                                return List.of();
                            }
                            List<CoreTriggerOrderState> matches = new ArrayList<>();
                            var iterator = ids.longIterator();
                            while (iterator.hasNext()) {
                                CoreTriggerOrderState trigger = lane.triggerOrder(iterator.next());
                                if (trigger == null
                                        || trigger.status() != CoreTriggerOrderStatus.PENDING
                                        || trigger.marginMode() != marginMode
                                        || trigger.positionSide() != positionSide
                                        || !instrumentId.equals(trigger.instrumentId())) {
                                    continue;
                                }
                                matches.add(trigger);
                            }
                            return matches;
                        });
        for (CoreTriggerOrderState trigger : toCancel) {
            putTriggerOrder(trigger.toPendingCancellation());
        }
        return toCancel.size();
    }

    public void putTriggerOrder(AccountState lane, CoreTriggerOrderState triggerOrder) {
        requireAccountAccessForState(lane, triggerOrder.userId());
        rejectUnsupportedOrderBatchMutation("trigger-order state");
        CoreGuards.rejectStateIf(
                lane.matcherSettlementChanges() == null,
                "trigger completion requires its settlement Lane");
        lane.putTrigger(triggerOrder);
        laneDelta(lane).putTrigger(triggerOrder.triggerOrderId(), triggerOrder);
    }

    public Map<String, CoreInstrument> instrumentsForRuntime() {
        return marketCatalog.instrumentsForRuntime();
    }

    public Map<CoreLeverageKey, Long> leveragesForRuntime() {
        return snapshotViews.leveragesForRuntime();
    }

    public Map<Long, CoreAlgoOrderState> algoOrdersForRuntime() {
        return snapshotViews.algoOrdersForRuntime();
    }

    public Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimersForRuntime() {
        assertOwner();
        return cancelAllAfterTimers;
    }

    public boolean hasTriggerClient(long userId, String clientId) {
        return withUserAccount(
                userId,
                lane -> {
                    LongHashSet ids = lane.triggerIds(userId);
                    if (ids == null) return false;
                    var iterator = ids.longIterator();
                    while (iterator.hasNext()) {
                        if (lane.triggerOrder(iterator.next())
                                .clientTriggerOrderId()
                                .equals(clientId)) return true;
                    }
                    return false;
                });
    }

    public static final int MAX_POSITION_TP_SL_TIERS_PER_TYPE = 5;

    public int openTriggerCountByType(
            long userId, com.surprising.aeron.protocol.CoreTriggerOrderStateView view) {
        return withUserAccount(
                userId,
                lane -> {
                    int count = 0;
                    LongHashSet ids = lane.triggerIds(userId);
                    if (ids != null) {
                        var iterator = ids.longIterator();
                        while (iterator.hasNext()) {
                            CoreTriggerOrderState trigger = lane.triggerOrder(iterator.next());
                            if (!trigger.status().open()
                                    || trigger.triggerOrderId() == view.triggerOrderId()
                                    || !trigger.instrumentId().equals(view.instrumentId())
                                    || trigger.marginMode() != view.marginMode()
                                    || trigger.positionSide() != view.positionSide()
                                    || trigger.side() != view.side()
                                    || trigger.triggerType() != view.triggerType()) continue;
                            count++;
                        }
                    }
                    return count;
                });
    }

    public long projectedTriggerCapacity(
            long userId, com.surprising.aeron.protocol.CoreTriggerOrderStateView view) {
        return withUserAccount(
                userId,
                lane -> {
                    long tpCapacity = 0;
                    long slCapacity = 0;
                    long otherCapacity = 0;
                    LongHashSet ids = lane.triggerIds(userId);
                    if (ids != null) {
                        var iterator = ids.longIterator();
                        while (iterator.hasNext()) {
                            CoreTriggerOrderState trigger = lane.triggerOrder(iterator.next());
                            if (!trigger.status().open()
                                    || trigger.triggerOrderId() == view.triggerOrderId()
                                    || !trigger.instrumentId().equals(view.instrumentId())
                                    || trigger.marginMode() != view.marginMode()
                                    || trigger.positionSide() != view.positionSide()
                                    || trigger.side() != view.side()) continue;
                            switch (trigger.triggerType()) {
                                case TAKE_PROFIT ->
                                        tpCapacity =
                                                Math.addExact(tpCapacity, trigger.quantitySteps());
                                case STOP_LOSS ->
                                        slCapacity =
                                                Math.addExact(slCapacity, trigger.quantitySteps());
                                default ->
                                        otherCapacity =
                                                Math.addExact(
                                                        otherCapacity, trigger.quantitySteps());
                            }
                        }
                    }
                    switch (view.triggerType()) {
                        case TAKE_PROFIT ->
                                tpCapacity = Math.addExact(tpCapacity, view.quantitySteps());
                        case STOP_LOSS ->
                                slCapacity = Math.addExact(slCapacity, view.quantitySteps());
                        default ->
                                otherCapacity = Math.addExact(otherCapacity, view.quantitySteps());
                    }
                    return Math.addExact(Math.max(tpCapacity, slCapacity), otherCapacity);
                });
    }

    public Map<Long, CoreTriggerOrderState> triggerOrdersForRuntime() {
        return snapshotViews.triggerOrdersForRuntime();
    }

    public long pendingTransferUser(long transferId) {
        return marketCatalog.pendingTransferUser(transferId);
    }

    public TransferFundsCommand pendingTransfer(long transferId) {
        return marketCatalog.pendingTransfer(transferId);
    }

    public Map<Long, TransferFundsCommand> pendingTransfersSnapshot() {
        return marketCatalog.pendingTransfersSnapshot();
    }

    public SystemFunds.PendingTransferRoutes pendingTransferRoutes(int limit) {
        return marketCatalog.pendingTransferRoutes(limit);
    }

    public void completePendingTransferPage(SystemFunds.PendingTransferRoutes page) {
        marketCatalog.completePendingTransferPage(page);
    }

    public void restorePendingTransfers(Map<Long, TransferFundsCommand> restored) {
        marketCatalog.restorePendingTransfers(restored);
    }

    public boolean hasPendingTransferCapacity() {
        return marketCatalog.hasPendingTransferCapacity();
    }

    public void registerPendingTransferRoute(long id, long userId) {
        marketCatalog.registerPendingTransferRoute(id, userId);
    }

    public void completePendingTransferRoute(long id, long userId) {
        marketCatalog.completePendingTransferRoute(id, userId);
    }

    public void putPendingTransfer(TransferFundsCommand transfer) {
        marketCatalog.putPendingTransfer(transfer);
    }

    public boolean removePendingTransfer(long transferId, long userId) {
        return marketCatalog.removePendingTransfer(transferId, userId);
    }

    public FeePolicyBook feePolicyBook() {
        return marketCatalog.feePolicyBook();
    }

    public Map<Long, CoreFeePolicyState> feePoliciesSnapshot() {
        return marketCatalog.feePoliciesSnapshot();
    }

    public void restoreFeePolicies(Map<Long, CoreFeePolicyState> restored) {
        marketCatalog.restoreFeePolicies(restored);
    }

    public void upsertFeePolicy(
            com.surprising.aeron.protocol.CoreProtocolModels.UpsertFeePolicyCommand command) {
        marketCatalog.upsertFeePolicy(command);
    }

    public void replaceAuxiliaryState(TradingCoreState source) {
        marketCatalog.replaceAuxiliaryState(source);
    }

    public Long orderIdByClient(long userId, long clientKey) {
        assertOwner();
        long orderId = orderIdByClientValue(userId, clientKey);
        return orderId == 0 ? null : orderId;
    }

    public long orderIdByClientValue(long userId, long clientKey) {
        assertOwner();
        AccountState scoped = currentAccountCommandScope();
        if (scoped != null) {
            CoreGuards.rejectStateIf(
                    scoped != readableAccountsForUser(userId),
                    "client-order lookup crossed its owner Lane");
            return orderIdByClientValue(scoped, userId, clientKey);
        }
        return withUserAccount(
                userId,
                lane -> {
                    return orderIdByClientValue(lane, userId, clientKey);
                });
    }

    public long orderIdByClientValue(AccountState lane, long userId, long clientKey) {
        requireAccountAccessForState(lane, userId);
        Long2LongHashMap userClientOrders = lane.userClientOrders(userId);
        return userClientOrders == null ? 0L : userClientOrders.get(clientKey);
    }

    public void putUser(UserAccount user) {
        entityMutations.putUser(user);
    }

    public void advanceUserRevision(long userId) {
        advanceUserRevision(userId, 1);
    }

    public void advanceUserRevision(long userId, long count) {
        entityMutations.advanceUserRevision(userId, count);
    }

    public void advanceUserRevision(AccountState lane, long userId) {
        advanceUserRevision(lane, userId, 1);
    }

    public void advanceUserRevision(AccountState lane, long userId, long count) {
        entityMutations.advanceUserRevision(lane, userId, count);
    }

    public void setUserState(
            long userId,
            long revision,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode mode) {
        entityMutations.setUserState(userId, revision, mode);
    }

    public void putBalance(AccountBalance balance) {
        entityMutations.putBalance(balance);
    }

    public void putBalance(AccountState lane, AccountBalance balance) {
        entityMutations.putBalance(lane, balance);
    }

    public void putOrder(Order order) {
        entityMutations.putOrder(order);
    }

    public void putReservation(OrderFundsReservation reservation) {
        entityMutations.putReservation(reservation);
    }

    public void replaceOrder(Order order) {
        entityMutations.replaceOrder(order);
    }

    public void replaceBalance(AccountBalance balance) {
        assertOwner();
        replaceBalance(
                balance.userId(),
                balance.assetId(),
                balance.availableUnits(),
                balance.lockedUnits());
    }

    public void replaceBalance(long userId, int assetId, long availableUnits, long lockedUnits) {
        entityMutations.replaceBalance(userId, assetId, availableUnits, lockedUnits);
    }

    public void replaceBalance(
            AccountState lane, long userId, int assetId, long available, long locked) {
        entityMutations.replaceBalance(lane, userId, assetId, available, locked);
    }

    public Position updatePositionInLane(
            AccountState lane,
            long positionKey,
            long userId,
            int symbolId,
            int assetId,
            CoreInstrument instrument,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits,
            CoreMarginMode marginMode,
            CorePositionSide positionSide) {
        return entityMutations.updatePositionInLane(
                lane,
                positionKey,
                userId,
                symbolId,
                assetId,
                instrument,
                signedQuantitySteps,
                entryPriceTicks,
                entryValueTicks,
                realizedPnlUnits,
                positionMarginUnits,
                marginMode,
                positionSide);
    }

    public Order updateOrderInLane(
            AccountState lane,
            long orderId,
            long executed,
            long remaining,
            long feeUnits,
            long executedValueHigh,
            long executedValueLow,
            CoreOrderStatus status,
            long revision,
            long commitTimestamp,
            long commitPosition) {
        return entityMutations.updateOrderInLane(
                lane,
                orderId,
                executed,
                remaining,
                feeUnits,
                executedValueHigh,
                executedValueLow,
                status,
                revision,
                commitTimestamp,
                commitPosition);
    }

    public Order updateOrderStatusInLane(
            AccountState lane,
            long orderId,
            CoreOrderStatus status,
            long revision,
            long commitTimestamp,
            long commitPosition) {
        return entityMutations.updateOrderStatusInLane(
                lane, orderId, status, revision, commitTimestamp, commitPosition);
    }

    public OrderFundsReservation updateReservationInLane(
            AccountState lane,
            long orderId,
            long nextConsumed,
            long nextReleased,
            boolean publish) {
        return entityMutations.updateReservationInLane(
                lane, orderId, nextConsumed, nextReleased, publish);
    }

    public void replacePosition(long positionKey, Position position) {
        entityMutations.replacePosition(positionKey, position);
    }

    public void putLiquidation(RiskScanner.LiquidationOrder liquidation) {
        entityMutations.putLiquidation(liquidation);
    }

    public void putMarkPrice(MarkPrice markPrice) {
        marketCatalog.putMarkPrice(markPrice);
    }

    public void putRiskSnapshot(long positionKey, RiskMarginCalculator.Snapshot snapshot) {
        entityMutations.putRiskSnapshot(positionKey, snapshot);
    }

    public void putRiskScan(RiskScanner.State scan) {
        marketCatalog.putRiskScan(scan);
    }

    public void updateRiskScanControl(
            UpdateRiskScanControlCommand command, long updatedAtEpochMillis) {
        marketCatalog.updateRiskScanControl(command, updatedAtEpochMillis);
    }

    public void replaceRiskScan(RiskScanner.State scan) {
        marketCatalog.replaceRiskScan(scan);
    }

    public void setMarketRevision(long value) {
        assertOwner();
        CoreGuards.rejectIf(value < 0, "invalid market revision");
        marketRevision = value;
    }

    public void setNextLiquidationId(long value) {
        assertOwner();
        rejectUnsupportedOrderBatchMutation("liquidation sequence");
        CoreGuards.rejectIf(value <= 0, "invalid next liquidation id");
        nextLiquidationId = value;
    }

    public void replaceLiquidation(RiskScanner.LiquidationOrder liquidation) {
        assertOwner();
        accountRollback.captureUserBefore(liquidation.userId());
        RiskScanner.LiquidationOrder previous = liquidation(liquidation.liquidationId());
        if (previous == null)
            throw new IllegalArgumentException(
                    "runtime liquidation is not registered: " + liquidation.liquidationId());
        if (previous.userId() != liquidation.userId()) {
            withUserAccount(
                    previous.userId(),
                    lane -> {
                        removeActiveLiquidation(lane, previous);
                        lane.removeLiquidationValue(previous.liquidationId());
                        publishLiquidation(previous.liquidationId(), null);
                        return null;
                    });
        }
        withUserAccount(
                liquidation.userId(),
                lane -> {
                    if (previous.userId() == liquidation.userId())
                        removeActiveLiquidation(lane, previous);
                    lane.storeLiquidation(liquidation.liquidationId(), liquidation);
                    indexActiveLiquidation(lane, liquidation);
                    publishLiquidation(liquidation.liquidationId(), liquidation);
                    return null;
                });
        if (currentAccountCommandScope() == null)
            changedLiquidations.put(liquidation.liquidationId(), liquidation);
        markUserChanged(liquidation.userId());
        markUserChanged(previous.userId());
    }

    public void cancelOrder(long orderId, long userId, long releaseUnits) {
        orderOps.cancelOrder(orderId, userId, releaseUnits);
    }

    public void cancelOrderInLane(AccountState lane, long userId, long orderId) {
        orderOps.cancelOrderInLane(lane, userId, orderId);
    }

    public void cancelOrderInLane(
            AccountState lane, long userId, Order order, long timestamp, long position) {
        orderOps.cancelOrderInLane(lane, userId, order, timestamp, position);
    }

    public void cancelOrderInLane(
            AccountState lane, long userId, long orderId, long timestamp, long position) {
        orderOps.cancelOrderInLane(lane, userId, orderId, timestamp, position);
    }

    public void rejectOrderInLane(
            AccountState lane, long userId, long orderId, long timestamp, long position) {
        orderOps.rejectOrderInLane(lane, userId, orderId, timestamp, position);
    }

    public long releaseTerminalReservationInLane(AccountState lane, long orderId) {
        return orderOps.releaseTerminalReservationInLane(lane, orderId);
    }

    public long releaseTerminalReservationInLane(
            AccountState lane, Order preparedOrder, OrderFundsReservation preparedReservation) {
        return orderOps.releaseTerminalReservationInLane(lane, preparedOrder, preparedReservation);
    }

    public long releaseTerminalReservationInLane(
            AccountState lane,
            long orderId,
            Order preparedOrder,
            OrderFundsReservation preparedReservation) {
        return orderOps.releaseTerminalReservationInLane(
                lane, orderId, preparedOrder, preparedReservation);
    }

    public void putClientOrder(long userId, long clientKey, long orderId) {
        assertOwner();
        accountRollback.captureUserBefore(userId);
        accountRollback.captureClientOrderBefore(userId, clientKey);
        withUserAccount(
                userId,
                lane -> {
                    putClientOrderIndex(lane, userId, clientKey, orderId);
                    return null;
                });
        markUserChanged(userId);
    }

    public java.util.concurrent.CompletableFuture<TradingRealtimeBoundary.UserSnapshot>
            realtimeSnapshot(long userId) {
        return stateChanges.realtimeSnapshot(userId);
    }

    public void realtimeCapture(TradingRealtimeBoundary.StateCapture capture) {
        assertOwner();
        realtimeCapture = capture;
    }

    public void captureUserMetadata(com.surprising.aeron.service.account.UserAccount value) {
        stateChanges.captureUserMetadata(value);
    }

    public void captureReservation(OrderFundsReservation value) {
        stateChanges.captureReservation(value);
    }

    public void captureRealtimeChanges(TradingRealtimeBoundary.StateCapture capture) {
        stateChanges.captureRealtimeChanges(capture);
    }

    public void acceptChangedUserIds(java.util.function.LongConsumer consumer) {
        stateChanges.acceptChangedUserIds(consumer);
    }

    public void markBalanceChanged(long userId) {
        stateChanges.markBalanceChanged(userId);
    }

    void markReservationChanged(long orderId) {
        stateChanges.markReservationChanged(orderId);
    }

    public void changedOrder(long orderId) {
        stateChanges.changedOrder(orderId);
    }

    public void changedOrder(long orderId, Order order) {
        stateChanges.changedOrder(orderId, order);
    }

    void changedPosition(long positionKey) {
        stateChanges.changedPosition(positionKey);
    }

    void changedPosition(long positionKey, Position position) {
        stateChanges.changedPosition(positionKey, position);
    }

    public org.eclipse.collections.api.iterator.LongIterator changedPositionIterator() {
        assertOwner();
        return changedPositions.longIterator();
    }

    public boolean hasChangedPositions() {
        assertOwner();
        return !changedPositions.isEmpty();
    }

    public void applyChangedIndexes() {
        stateChanges.applyChangedIndexes();
    }

    public void clearCommittedChanges(IdIndex identities) {
        stateChanges.clearCommittedChanges(identities);
    }

    public void retainDirectPositionIdentity(
            AccountState lane, IdIndex identities, CoreInstrument instrument, Order order) {
        stateChanges.retainDirectPositionIdentity(lane, identities, instrument, order);
    }

    public long committedRevision() {
        assertOwner();
        return Math.subtractExact(revision, pendingReservations.totalPendingReservations());
    }

    public void validateControlFunds(boolean externalAdjustment) {
        stateChanges.validateControlFunds(externalAdjustment);
    }

    public void appendControlAccountFunds(FundsTotal target) {
        stateChanges.appendControlAccountFunds(target);
    }

    public static void prepareBalanceFundsDelta(
            AccountTransactionRollback.BalancePatches patches, FundsTotal accumulator) {
        AccountStateChangeTracker.prepareBalanceFundsDelta(patches, accumulator);
    }

    static void appendBalanceFundsDelta(
            AccountTransactionRollback.BalancePatches balances, FundsTotal accumulator) {
        AccountStateChangeTracker.appendBalanceFundsDelta(balances, accumulator);
    }

    public Position currentPatchPositionBefore(long positionKey) {
        return accountRollback.currentPositionBefore(positionKey);
    }

    public void clearChangedKeys() {
        stateChanges.clearChangedKeys();
    }

    static void clearChanged(LongHashSet values) {
        AccountStateChangeTracker.clearChanged(values);
    }

    static void clearChanged(IntHashSet values) {
        AccountStateChangeTracker.clearChanged(values);
    }

    public LongObjectHashMap<UserAccount> usersForSnapshot() {
        return snapshotViews.usersForSnapshot();
    }

    public LongObjectHashMap<IntObjectHashMap<AccountBalance>> balancesForSnapshot() {
        return snapshotViews.balancesForSnapshot();
    }

    public LongObjectHashMap<Order> ordersForSnapshot() {
        return snapshotViews.ordersForSnapshot();
    }

    public long openReduceOnlyQuantity(
            long userId,
            int symbolId,
            CorePositionSide positionSide,
            CoreOrderSide side,
            CoreMarginMode marginMode) {
        assertOwner();
        return withUserAccount(
                userId,
                lane ->
                        lane.openReduceOnlyQuantity(
                                userId, symbolId, positionSide, side, marginMode));
    }

    public LongObjectHashMap<OrderFundsReservation> reservationsForSnapshot() {
        return snapshotViews.reservationsForSnapshot();
    }

    public LongObjectHashMap<LongLongHashMap> clientOrderIndexForSnapshot() {
        return snapshotViews.clientOrderIndexForSnapshot();
    }

    public LongObjectHashMap<Position> positionsForSnapshot() {
        return snapshotViews.positionsForSnapshot();
    }

    public LongObjectHashMap<RiskScanner.LiquidationOrder> liquidationsForSnapshot() {
        return snapshotViews.liquidationsForSnapshot();
    }

    public IntObjectHashMap<MarkPrice> markPricesForSnapshot() {
        return snapshotViews.markPricesForSnapshot();
    }

    public LongObjectHashMap<RiskMarginCalculator.Snapshot> riskSnapshotsForSnapshot() {
        return snapshotViews.riskSnapshotsForSnapshot();
    }

    public IntObjectHashMap<RiskScanner.State> riskScansForSnapshot() {
        return snapshotViews.riskScansForSnapshot();
    }

    public int riskScanCount() {
        assertOwner();
        return riskScans.size();
    }

    public void reserveOrder(Order order, OrderFundsReservation reservation, long clientKey) {
        orderOps.reserveOrder(order, reservation, clientKey);
    }

    public void reserveOrder(
            Order order, OrderFundsReservation reservation, long clientKey, long reservedUnits) {
        orderOps.reserveOrder(order, reservation, clientKey, reservedUnits);
    }

    static Order preparedOrder(
            com.surprising.product.api.ProductLine productLine,
            long userId,
            ResolvedPlaceOrder command,
            java.util.UUID commandId,
            int symbolId,
            long timestamp,
            long position) {
        return AccountOrderOperations.preparedOrder(
                productLine, userId, command, commandId, symbolId, timestamp, position);
    }

    public void placeOrderInLane(
            AccountState lane,
            long userId,
            ResolvedPlaceOrder command,
            java.util.UUID commandId,
            long requiredReservation,
            long clientKey,
            int symbolId,
            int assetId,
            long coreSequence,
            Order prepared,
            long timestamp,
            long position) {
        orderOps.placeOrderInLane(
                lane,
                userId,
                command,
                commandId,
                requiredReservation,
                clientKey,
                symbolId,
                assetId,
                coreSequence,
                prepared,
                timestamp,
                position);
    }

    public void putPosition(long positionKey, Position position) {
        assertOwner();
        Position previous =
                withUserAccount(
                        position.userId(),
                        lane -> {
                            accountRollback.capturePositionBefore(positionKey, position.userId());
                            Position prev = lane.position(positionKey);
                            CoreGuards.rejectIf(
                                    prev != null && prev.userId() != position.userId(),
                                    "runtime position owner cannot change");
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

    private static void replacePositionIndexes(
            AccountState lane, long positionKey, Position previous, Position replacement) {
        PositionIndexOps.replacePositionIndexes(lane, positionKey, previous, replacement);
    }

    public static void indexPosition(AccountState lane, long positionKey, Position position) {
        PositionIndexOps.indexPosition(lane, positionKey, position);
    }

    public static void unindexPosition(AccountState lane, long positionKey, Position position) {
        PositionIndexOps.unindexPosition(lane, positionKey, position);
    }

    public void markBalancesChanged() {
        if (currentAccountCommandScope() == null) balancesChanged = true;
    }

    public static void putClientOrderIndex(
            AccountState lane, long userId, long clientKey, long orderId) {
        ClientOrderIndexOps.putClientOrderIndex(lane, userId, clientKey, orderId);
    }

    public static Long removeClientOrderIndex(AccountState lane, long userId, long clientKey) {
        return ClientOrderIndexOps.removeClientOrderIndex(lane, userId, clientKey);
    }

    static void indexActiveLiquidation(
            AccountState lane, RiskScanner.LiquidationOrder liquidation) {
        LiquidationIndexOps.indexActiveLiquidation(lane, liquidation);
    }

    static void removeActiveLiquidation(
            AccountState lane, RiskScanner.LiquidationOrder liquidation) {
        LiquidationIndexOps.removeActiveLiquidation(lane, liquidation);
    }

    static boolean active(RiskScanner.LiquidationOrder liquidation) {
        return LiquidationIndexOps.active(liquidation);
    }

    public TradeSettlement prepareDirectMatcherSettlement(
            long sequence,
            Order single,
            Order[] orders,
            int count,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        return accountCoordinator.prepareDirectMatcherSettlement(
                sequence,
                single,
                orders,
                count,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                target);
    }

    public TradeSettlement prepareDirectMatcherSettlement(
            long sequence,
            PlaceOrderCheckEvent orderCheck,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        return accountCoordinator.prepareDirectMatcherSettlement(
                sequence,
                orderCheck,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                target);
    }

    public TradeSettlement prepareDirectMatcherSettlement(
            long coreSequence,
            long commitSequence,
            Order single,
            Order[] orders,
            int count,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget target) {
        return accountCoordinator.prepareDirectMatcherSettlement(
                coreSequence,
                commitSequence,
                single,
                orders,
                count,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                target);
    }

    public TradeSettlement prepareDirectReplacement(
            long sequence,
            long commitSequence,
            com.surprising.aeron.service.order.ReplaceOrderCheck orderCheck,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            List<Long> cancellations,
            OrderResultTarget resultTarget) {
        return accountCoordinator.prepareDirectReplacement(
                sequence,
                commitSequence,
                orderCheck,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                cancellations,
                resultTarget);
    }

    public TradeSettlement prepareDirectCancellation(
            long sequence,
            long userId,
            long orderId,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position) {
        return accountCoordinator.prepareDirectCancellation(
                sequence, userId, orderId, commandId, shard, identities, timestamp, position);
    }

    public TradeSettlement prepareDirectCancellation(
            long sequence,
            long userId,
            long orderId,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            OrderResultTarget resultTarget) {
        return accountCoordinator.prepareDirectCancellation(
                sequence,
                userId,
                orderId,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                resultTarget);
    }

    public TradeSettlement prepareDirectCancelBatch(
            long sequence,
            boolean finalChunk,
            long userId,
            long[] orders,
            int count,
            java.util.UUID commandId,
            int shard,
            IdIndex identities,
            long timestamp,
            long position,
            OrderResultTarget resultTarget) {
        return accountCoordinator.prepareDirectCancelBatch(
                sequence,
                finalChunk,
                userId,
                orders,
                count,
                commandId,
                shard,
                identities,
                timestamp,
                position,
                resultTarget);
    }

    public void releaseMatcherSettlement(TradeSettlement event) {
        accountCoordinator.releaseMatcherSettlement(event);
    }

    public void discardMatcherSettlement(TradeSettlement event) {
        accountCoordinator.discardMatcherSettlement(event);
    }

    public void collectOrderBatchMatcherSettlement(
            TradeSettlement event, TerminalOrderSink terminalOrderSink) {
        accountCoordinator.collectOrderBatchMatcherSettlement(event, terminalOrderSink);
    }

    public StateChangeBuffer.OwnerIndexed<Order, Void> orderChanges() {
        return changedOrders;
    }

    public StateChangeBuffer.OwnerIndexed<Position, Position.IndexValue> positionChanges() {
        return changedPositions;
    }

    public AccountState accountLane(int index) {
        CoreGuards.rejectIf(index != 0, "invalid Lane id");
        return accounts;
    }

    public AccountState accounts() {
        return accounts;
    }

    public void changedUser(long userId) {
        changedUsers.add(userId);
    }

    public void changedReservation(long orderId) {
        changedReservations.add(orderId);
    }

    public void addRiskPositionIdentity(long key) {
        riskPositionIdentities.add(key);
    }

    public void removeRiskPositionIdentity(long key) {
        riskPositionIdentities.remove(key);
    }

    public void restoreRevision(long value) {
        revision = value;
    }

    public void placePreparedOrder(
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            java.util.UUID commandId,
            long requiredReservation,
            long clientKey,
            int symbolId,
            int assetId) {
        orderOps.placePreparedOrder(
                userId, command, commandId, requiredReservation, clientKey, symbolId, assetId);
    }

    public com.surprising.aeron.service.order.Order placeTriggerChildInLane(
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            java.util.UUID commandId,
            long coreSequence,
            long openInterestSteps,
            com.surprising.aeron.service.core.identity.IdIndex identities,
            long clientKey,
            int assetId,
            boolean lifecycleSettled,
            boolean fundingInProgress) {
        return orderOps.placeTriggerChildInLane(
                userId,
                command,
                commandId,
                coreSequence,
                openInterestSteps,
                identities,
                clientKey,
                assetId,
                lifecycleSettled,
                fundingInProgress);
    }

    public void upsertAlgoOrder(
            com.surprising.aeron.service.core.identity.IdIndex identities,
            long userId,
            com.surprising.aeron.protocol.CoreAlgoOrderCommand command,
            long clusterTimestamp) {
        algoOps.upsertAlgoOrder(identities, userId, command, clusterTimestamp);
    }

    public void upsertAlgoOrder(
            long userId,
            com.surprising.aeron.protocol.CoreAlgoOrderCommand command,
            int symbolId,
            long clusterTimestamp) {
        algoOps.upsertAlgoOrder(userId, command, symbolId, clusterTimestamp);
    }

    public TriggerOrderOperations triggerOrders() {
        return triggerOps;
    }
}
