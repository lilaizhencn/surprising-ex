package com.surprising.aeron.service.core;

import com.surprising.aeron.config.*;
import com.surprising.aeron.exception.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.command.DirectCommandDispatcher;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.*;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.matcher.*;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.query.CoreQueryService;
import com.surprising.aeron.service.result.*;
import com.surprising.aeron.service.result.CommandResultLog.StoredResult;
import com.surprising.aeron.service.retention.CompletedOrderArchive;
import com.surprising.aeron.service.risk.RiskScanner;
import com.surprising.aeron.service.settlement.TradeSettlement;
import com.surprising.aeron.service.snapshot.*;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.aeron.service.trigger.command.TriggerOrderCommands;
import com.surprising.product.api.ProductLine;
import exchange.core2.core.common.MatcherEventType;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

/**
 * 交易步骤 1：Owner 上的业务执行入口。接收复制命令后，依次处理查询边界、幂等与来源检查、业务准入、撮合派发和有序完成。本类保存当前命令的变化范围、路由索引、收据及恢复水位，
 * 借出引用不会自动授予跨线程账户读写权限。
 */
@Slf4j
@Accessors(fluent = true, chain = false)
public final class TradingCore implements AutoCloseable {
    public static final byte[] EMPTY_RESPONSE_DATA = new byte[0];
    @Getter final ProductLine productLine;
    Thread owner;
    @Getter final IdIndex identities;
    @Getter final AccountBook accountBook;
    public final OrderCommitService commits = new OrderCommitService(this);
    public final OrderMatchingFlow matchingFlow = new OrderMatchingFlow(this);
    public final OrderMatchingFlow.Progress matchingProgress = new OrderMatchingFlow.Progress(this);
    public final CommandResultBuilder resultBuilder;
    @Getter final OrderBatchProcessor batches = new OrderBatchProcessor(this);
    public final CoreSnapshotLifecycle snapshots = new CoreSnapshotLifecycle(this);
    public final CoreQueryService bookQueries = new CoreQueryService(this);
    public final DirectOrderCommand directCommand = new DirectOrderCommand(this);
    private final TradingCoreRealtimeCoordinator realtimeCoordinator =
            new TradingCoreRealtimeCoordinator(this);
    private final TradingCoreIngressCoordinator ingressCoordinator =
            new TradingCoreIngressCoordinator(this);
    final CoreRuntimeConfiguration configuration;
    final CommandFingerprint.Calculator fingerprints = new CommandFingerprint.Calculator();
    final OrderCheckService orderChecks;
    final TriggerOrderCommands triggers;
    final DirectCommandDispatcher directCommands;
    final ResponseSlotPool responseSlotPool;
    final com.surprising.aeron.service.core.index.BizIndex bizIndex;
    final CommandResultLog commandResultLog;
    final SourceSequenceIndex sourceSequenceIndex;
    final OrderCommandQueue pendingMatching;
    final OrderBookEngine matchingAdapter;
    final CompletedOrderArchive completedOrderArchive;
    final ExecutionState state = new ExecutionState();

    public static final class Limits {
        public static final int MAX_IDEMPOTENCY_RESULTS = 128;
        public static final long MAX_RESULT_LEDGER_BYTES = 32L * 1024 * 1024;
        public static final int MAX_SOURCE_SEQUENCES = 65_536;
        public static final int MAX_BOOK_RESPONSE_LEVELS = 10_000;
        public static final int MAX_BOOK_RESPONSE_BYTES = 1024 * 1024;
        public static final long MATCHING_AWAIT_TIMEOUT_NANOS =
                java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        public static final int MAX_BOOK_BOOTSTRAP_SNAPSHOTS = 4;

        private Limits() {}
    }

    static final class ExecutionState {
        static final int DEFAULT_TRIGGER_SCAN_BATCH_SIZE = 2;
        static final long HASH_OFFSET_BASIS = 0xcbf29ce484222325L;
        static final long HASH_PRIME = 0x100000001b3L;
        java.util.function.Consumer<
                        com.surprising.aeron.service.funding.FundingSettlementService.FundingResult>
                replayFundingObserver;
        boolean clusterPipelineOrderCheck;
        CoreMessage decodedIngressMessage;
        DecodedOrderCommand decodedIngressCommand;
        CommandFingerprint preparedIngressFingerprint;
        long preparedRouteUserLaneBit;
        int preparedRouteMatcherShard = -1;
        TradingCoreState cachedTradingState;
        long cachedRevision = Long.MIN_VALUE;
        long cachedMarketRevision = Long.MIN_VALUE;
        long cachedSequence = Long.MIN_VALUE;
        com.surprising.aeron.service.realtime.TradingRealtimeBoundary.StateCapture realtimeCapture;
        long realtimeSnapshotUser,
                realtimeSnapshotId,
                realtimeSnapshotPosition,
                realtimeSnapshotTimestamp,
                realtimeSnapshotExportSequence;
        java.util.concurrent.CompletableFuture<
                        java.util.List<
                                com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView>>
                realtimeBook;
        String realtimeBookSymbol;
        long realtimeBookPosition, realtimeBookTimestamp;
        long terminalTradeCount;
        boolean factContextActive;
        long appliedCommandCount;
        long committedCoreSequence;
        RuntimeException commitPublicationFailure;
        FatalMatchingDivergenceException fatalFailure;
        long currentClusterPosition;
        long currentClusterTimestamp;
        long orderCheckPreviousClusterPosition;
        long orderCheckPreviousClusterTimestamp;
        boolean activated;
        boolean closed;
    }

    public CommandFingerprint.Calculator fingerprints() {
        return fingerprints;
    }

    public OrderCheckService orderChecks() {
        return orderChecks;
    }

    public TriggerOrderCommands triggers() {
        return triggers;
    }

    public ResponseSlotPool responseSlotPool() {
        return responseSlotPool;
    }

    public CoreRuntimeConfiguration configuration() {
        return configuration;
    }

    public com.surprising.aeron.service.core.index.BizIndex bizIndex() {
        return bizIndex;
    }

    public CommandResultLog commandResultLog() {
        return commandResultLog;
    }

    public OrderCommandQueue pendingMatching() {
        assertOwner();
        return pendingMatching;
    }

    public OrderBookEngine matchingAdapter() {
        return matchingAdapter;
    }

    public CompletedOrderArchive completedOrderArchive() {
        return completedOrderArchive;
    }

    public boolean clusterPipelineOrderCheck() {
        return state.clusterPipelineOrderCheck;
    }

    public long preparedRouteUserLaneBit() {
        return state.preparedRouteUserLaneBit;
    }

    public int preparedRouteMatcherShard() {
        return state.preparedRouteMatcherShard;
    }

    public com.surprising.aeron.service.realtime.TradingRealtimeBoundary.StateCapture
            realtimeCapture() {
        return state.realtimeCapture;
    }

    public void terminalTradeCount(long terminalTradeCount) {
        state.terminalTradeCount = terminalTradeCount;
    }

    public boolean factContextActive() {
        return state.factContextActive;
    }

    public long appliedCommandCount() {
        return state.appliedCommandCount;
    }

    public long committedCoreSequence() {
        return state.committedCoreSequence;
    }

    public void commitPublicationFailure(RuntimeException commitPublicationFailure) {
        state.commitPublicationFailure = commitPublicationFailure;
    }

    public FatalMatchingDivergenceException fatalFailure() {
        return state.fatalFailure;
    }

    public long currentClusterPosition() {
        return state.currentClusterPosition;
    }

    public void currentClusterPosition(long currentClusterPosition) {
        state.currentClusterPosition = currentClusterPosition;
    }

    public long currentClusterTimestamp() {
        return state.currentClusterTimestamp;
    }

    public void currentClusterTimestamp(long currentClusterTimestamp) {
        state.currentClusterTimestamp = currentClusterTimestamp;
    }

    public boolean activated() {
        return state.activated;
    }

    public boolean closed() {
        return state.closed;
    }

    public void observeReplayFundingPayments(
            java.util.function.Consumer<
                            com.surprising.aeron.service.funding.FundingSettlementService
                                    .FundingResult>
                    observer) {
        state.replayFundingObserver = java.util.Objects.requireNonNull(observer);
    }

    public void notifyReplayFundingObserver(
            com.surprising.aeron.service.funding.FundingSettlementService.FundingResult result) {
        if (state.replayFundingObserver != null) state.replayFundingObserver.accept(result);
    }

    public PositionUserIndex positionUserIndex() {
        return bizIndex.positionUsers();
    }

    public OpenInterestIndex openInterestIndex() {
        return bizIndex.openInterest();
    }

    public TriggerOrderIndex triggerOrderIndex() {
        return bizIndex.triggers();
    }

    public AlgoOrderIndex algoOrderIndex() {
        return bizIndex.algos();
    }

    public LiquidationIndex liquidationIndex() {
        return bizIndex.liquidations();
    }

    public ActiveOrderIndex activeOrderIndex() {
        return bizIndex.activeOrders();
    }

    public AdlPositionIndex adlPositionIndex() {
        return bizIndex.adlPositions();
    }

    public void requestCommitPublication() {
        commits.publication.request();
    }

    public Iterable<Long> activeLiquidationIds() {
        return bizIndex.liquidations().activeIds();
    }

    public void initializeTriggerScan(
            com.surprising.aeron.protocol.CoreProtocolModels.ApplyMarkPriceCommand command) {
        triggers.initializeTriggerScan(command);
    }

    public java.util.function.BooleanSupplier pendingTriggerScan(String instrumentId, int maxWork) {
        return triggers.pendingTriggerScan(instrumentId, maxWork);
    }

    public int queuedMatchingCount() {
        return orderChecks.queuedMatchingCount();
    }

    public int defaultTriggerScanBatchSize() {
        return ExecutionState.DEFAULT_TRIGGER_SCAN_BATCH_SIZE;
    }

    public TradingCore(ProductLine productLine) {
        this(productLine, CoreConfiguration.standaloneLaneTopology());
    }

    public TradingCore(ProductLine productLine, CoreRuntimeConfiguration configuration) {
        this(productLine, CoreConfiguration.standaloneLaneTopology(), configuration);
    }

    public TradingCore(ProductLine productLine, LaneTopology startupTopology) {
        this(productLine, startupTopology, CoreRuntimeConfiguration.standalone());
    }

    public TradingCore(
            ProductLine productLine,
            LaneTopology startupTopology,
            CoreRuntimeConfiguration configuration) {
        this(
                productLine,
                0,
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                TradingCoreState.empty(productLine),
                new CompletedOrderArchive(),
                null,
                0,
                Map.of(),
                Map.of(),
                java.util.Objects.requireNonNull(startupTopology, "startupTopology"),
                configuration);
    }

    public TradingCore(
            ProductLine productLine,
            long appliedCommandCount,
            LinkedHashMap<UUID, StoredResult> commandResults,
            LinkedHashMap<SourceKey, Long> lastSourceSequences,
            TradingCoreState snapshotState,
            CompletedOrderArchive completedOrderArchive,
            OrderBookSnapshot matcherSnapshot,
            long projectionSequence,
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState>
                    restoredFeePolicies,
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    restoredPendingTransfers) {
        this(
                productLine,
                appliedCommandCount,
                commandResults,
                lastSourceSequences,
                snapshotState,
                completedOrderArchive,
                matcherSnapshot,
                projectionSequence,
                restoredFeePolicies,
                restoredPendingTransfers,
                matcherSnapshot == null
                        ? CoreConfiguration.standaloneLaneTopology()
                        : matcherSnapshot.topology(),
                CoreRuntimeConfiguration.standalone());
    }

    private TradingCore(
            ProductLine productLine,
            long appliedCommandCount,
            LinkedHashMap<UUID, StoredResult> commandResults,
            LinkedHashMap<SourceKey, Long> lastSourceSequences,
            TradingCoreState snapshotState,
            CompletedOrderArchive completedOrderArchive,
            OrderBookSnapshot matcherSnapshot,
            long projectionSequence,
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState>
                    restoredFeePolicies,
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    restoredPendingTransfers,
            LaneTopology startupTopology,
            CoreRuntimeConfiguration configuration) {
        java.util.Objects.requireNonNull(configuration);
        this.productLine = productLine;
        this.state.appliedCommandCount = appliedCommandCount;
        this.state.committedCoreSequence = appliedCommandCount;
        snapshots.lastSnapshotId(matcherSnapshot == null ? 0 : matcherSnapshot.snapshotId());
        long restoredBusinessStateHash =
                canonicalBusinessStateHash(
                        snapshotState.businessStateHash(),
                        restoredFeePolicies,
                        restoredPendingTransfers);
        var topology = matcherSnapshot == null ? startupTopology : matcherSnapshot.topology();
        this.identities = new IdIndex(topology);
        this.accountBook =
                com.surprising.aeron.service.snapshot.state.SnapshotLoader.loadSnapshot(
                        snapshotState, identities, topology, configuration);
        var indexes = accountBook.bizIndex();
        var adapter =
                matcherSnapshot == null
                        ? new OrderBookEngine(topology, false, configuration)
                        : new OrderBookEngine(
                                snapshotState,
                                snapshotState.orders().values().stream()
                                        .filter(order ->
                                                order.status()
                                                        == com.surprising.aeron.model
                                                                .CoreStateModels.CoreOrderStatus
                                                                .OPEN)
                                        .toList(),
                                appliedCommandCount,
                                matcherSnapshot,
                                false,
                                restoredBusinessStateHash,
                                configuration);
        var queue =
                new OrderCommandQueue(
                        Math.min(
                                configuration.maxPendingMatching(),
                                adapter.topology().matcherWindowSize()),
                        adapter.topology().matchingEngineCount());
        this.configuration = configuration;
        this.orderChecks = new OrderCheckService(this);
        this.triggers = new TriggerOrderCommands(this);
        this.directCommands = new DirectCommandDispatcher(this, this.triggers);
        this.responseSlotPool = new ResponseSlotPool(configuration);
        this.commandResultLog = new CommandResultLog(commandResults, this.responseSlotPool);
        this.sourceSequenceIndex = new SourceSequenceIndex(lastSourceSequences);
        this.completedOrderArchive = completedOrderArchive;
        this.bizIndex = indexes;
        this.matchingAdapter = adapter;
        this.pendingMatching = queue;
        this.resultBuilder = new CommandResultBuilder(this);
        this.orderChecks.initializeLifecycleScopes();
        commits.initializeMatcherProgress(adapter.topology().matchingEngineCount() + 1);
        commits.initializeMatcherProgress(matcherSnapshot);
        this.accountBook.restoreFeePolicies(restoredFeePolicies);
        this.accountBook.restorePendingTransfers(restoredPendingTransfers);
        commits.publication.initialize(snapshotState.revision(), projectionSequence);
        accountBook.releaseOwnerForHandoff();
        identities.releaseOwnerForHandoff();
    }

    public static TradingCore prepareRestore(
            ProductLine productLine,
            long appliedCommandCount,
            Map<UUID, StoredResult> commandResults,
            Map<SourceKey, Long> lastSourceSequences,
            TradingCoreState snapshotState,
            CompletedOrderArchive completedOrderArchive,
            OrderBookSnapshot matcherSnapshot,
            long projectionSequence,
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState> feePolicies,
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    pendingTransfers) {
        return prepareRestore(
                productLine,
                appliedCommandCount,
                commandResults,
                lastSourceSequences,
                snapshotState,
                completedOrderArchive,
                matcherSnapshot,
                projectionSequence,
                feePolicies,
                pendingTransfers,
                CoreRuntimeConfiguration.standalone());
    }

    public static TradingCore prepareRestore(
            ProductLine productLine,
            long appliedCommandCount,
            Map<UUID, StoredResult> commandResults,
            Map<SourceKey, Long> lastSourceSequences,
            TradingCoreState snapshotState,
            CompletedOrderArchive completedOrderArchive,
            OrderBookSnapshot matcherSnapshot,
            long projectionSequence,
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState> feePolicies,
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    pendingTransfers,
            CoreRuntimeConfiguration configuration) {
        if (projectionSequence < 0
                || appliedCommandCount < 0
                || commandResults == null
                || commandResults.size() > Limits.MAX_IDEMPOTENCY_RESULTS
                || lastSourceSequences == null
                || lastSourceSequences.size() > Limits.MAX_SOURCE_SEQUENCES
                || matcherSnapshot == null
                || snapshotState == null
                || snapshotState.productLine() != productLine
                || completedOrderArchive == null
                || feePolicies == null
                || pendingTransfers == null) {
            throw new IllegalArgumentException("invalid passive restored trading state");
        }
        CommandResultLog.validateResultLedger(commandResults);
        return new TradingCore(
                productLine,
                appliedCommandCount,
                new LinkedHashMap<>(commandResults),
                new LinkedHashMap<>(lastSourceSequences),
                snapshotState,
                completedOrderArchive,
                matcherSnapshot,
                projectionSequence,
                feePolicies,
                pendingTransfers,
                matcherSnapshot.topology(),
                configuration);
    }

    public com.surprising.aeron.service.realtime.TradingRealtimeBoundary.StateCapture
            attachRealtime(com.surprising.aeron.client.RealtimeOutbox outbox) {
        return realtimeCoordinator.attachRealtime(outbox);
    }

    public long realtimeExportSequence() {
        return commits.publication.publishedSequence();
    }

    public boolean realtimeSnapshotPending() {
        return realtimeCoordinator.realtimeSnapshotPending();
    }

    public boolean realtimeBookPending() {
        return state.realtimeBook != null;
    }

    public int pollRealtimeSnapshot() {
        return realtimeCoordinator.pollRealtimeSnapshot();
    }

    public int pollRealtimeBook() {
        return realtimeCoordinator.pollRealtimeBook();
    }

    public void captureRealtimeSnapshot(
            long userId, long snapshotId, long position, long timestamp) {
        realtimeCoordinator.captureRealtimeSnapshot(userId, snapshotId, position, timestamp);
    }

    public void captureRealtimeBook(String instrumentId, long position, long timestamp) {
        realtimeCoordinator.captureRealtimeBook(instrumentId, position, timestamp);
    }

    public CoreResponse apply(CoreMessage message) {
        return apply(
                message,
                message.header().submittedAtEpochMillis(),
                Math.addExact(state.appliedCommandCount, 1));
    }

    public CoreResponse apply(CoreMessage message, long clusterTimestamp, long clusterPosition) {
        if (!activated()) activate();
        assertOwner();
        CoreGuards.rejectStateIf(
                directCommand.active(), "asynchronous control command is still active");
        state.orderCheckPreviousClusterTimestamp = state.currentClusterTimestamp;
        state.orderCheckPreviousClusterPosition = state.currentClusterPosition;
        state.currentClusterTimestamp = clusterTimestamp;
        state.currentClusterPosition = clusterPosition;
        assertHealthy();
        CoreGuards.rejectStateIf(
                snapshots.inFlightMatcherSnapshot().get() != null
                        || snapshots.snapshotFence() != null,
                "snapshot fence is active");
        if (!pendingMatching.isEmpty() && !isCommitCursorSafeWhileMatching(message)) {
            long userId = message.header().userId();
            CoreGuards.rejectStateIf(
                    userId <= 0 || pendingMatching.hasUser(userId),
                    "command or query crossed its account-lane matching cursor");
        }
        if (message.header().productLine() != productLine)
            return rejected(CoreResultCode.PRODUCT_LINE_MISMATCH);
        if (message.header().kind() == WireMessageKind.QUERY
                && requiresOwnerLaneAccessForPreparation(message)
                && accountLaneReadQuery(message.header().messageType())) {
            if (singleUserLaneQuery(message.header().messageType())
                    && message.header().userId() > 0) {
                accountBook.readFence(message.header().userId(), state.committedCoreSequence);
            } else accountBook.readFenceAll(state.committedCoreSequence);
        }
        CoreResponse queryResponse = bookQueries.routeQuery(message, clusterTimestamp);
        if (queryResponse != null) return queryResponse;
        if (message.header().kind() != WireMessageKind.COMMAND)
            return rejected(CoreResultCode.INVALID_MESSAGE);
        return ingressCoordinator.applyCommandIngress(message, clusterTimestamp, clusterPosition);
    }

    public boolean requiresOwnerLaneAccessForPreparation(CoreMessage message) {
        if (message.header().kind() != WireMessageKind.QUERY) return false;
        var type = message.header().messageType();
        if (CoreQueryService.accountQuery(type) || CoreQueryService.riskAccountQuery(type))
            return false;
        if (type == CoreMessageType.ORDER_PREFLIGHT_QUERY
                || type == CoreMessageType.LANE_METRICS_QUERY) return false;
        if (type == CoreMessageType.TRIGGER_ORDER_QUERY
                || type == CoreMessageType.USER_OPEN_TRIGGER_ORDERS_QUERY) return false;
        if (type == CoreMessageType.TREASURY_STATE_QUERY
                || type == CoreMessageType.FUNDING_PROGRESS_QUERY
                || type == CoreMessageType.SETTLEMENT_PROGRESS_QUERY) return false;
        if (type == CoreMessageType.LIQUIDATION_WORK_QUERY
                || type == CoreMessageType.PENDING_TRANSFER_QUERY) return false;
        if (type == CoreMessageType.OPEN_INTEREST_QUERY
                || type == CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY) return false;
        return true;
    }

    public CoreResponse applyClusterCommand(CoreMessage message, long timestamp, long position) {
        return applyClusterCommand(message, timestamp, position, null);
    }

    public CoreResponse applyClusterCommand(
            CoreMessage message, long timestamp, long position, DecodedOrderCommand decoded) {
        return applyDecodedCommand(message, timestamp, position, decoded, true);
    }

    public CoreResponse applyDecodedCommand(
            CoreMessage message,
            long timestamp,
            long position,
            DecodedOrderCommand decoded,
            boolean independent) {
        return applyDecodedCommand(message, timestamp, position, decoded, independent, null);
    }

    public CoreResponse applyDecodedCommand(
            CoreMessage message,
            long timestamp,
            long position,
            DecodedOrderCommand decoded,
            boolean independent,
            CommandFingerprint fingerprint) {
        CommandFingerprint previousFingerprint = state.preparedIngressFingerprint;
        state.preparedIngressFingerprint = fingerprint;
        boolean previousOrderCheck = state.clusterPipelineOrderCheck;
        CoreMessage previousMessage = state.decodedIngressMessage;
        DecodedOrderCommand previousCommand = state.decodedIngressCommand;
        state.clusterPipelineOrderCheck = independent;
        state.decodedIngressMessage = message;
        state.decodedIngressCommand = decoded;
        try {
            return apply(message, timestamp, position);
        } finally {
            state.preparedIngressFingerprint = previousFingerprint;
            state.clusterPipelineOrderCheck = previousOrderCheck;
            state.decodedIngressMessage = previousMessage;
            state.decodedIngressCommand = previousCommand;
        }
    }

    public DecodedOrderCommand decodeMatchingCommand(CoreMessage message) {
        if (message != state.decodedIngressMessage || state.decodedIngressCommand == null)
            return DecodedOrderCommand.decode(message);
        // 解码留在幂等和来源检查之后，并处于准入的业务拒绝处理范围内。
        if (!state.decodedIngressCommand.isDecoded())
            state.decodedIngressCommand.decodeInto(message);
        return state.decodedIngressCommand;
    }

    public boolean prepareClusterPipelineScope(
            CoreMessage message, OrderCommandQueue.IngressWindow window) {
        return ingressCoordinator.prepareClusterPipelineScope(message, window);
    }

    public CoreResponse finishDirectCommand(
            CoreMessage message,
            long clusterTimestamp,
            long clusterPosition,
            SourceKey sourceKey,
            CommandFingerprint fingerprint,
            long beforeRuntimeRevision,
            long runtimeCommandCheckpoint,
            long positionIdentityCheckpoint,
            ResponseStatus status,
            CoreResultCode resultCode) {
        return ingressCoordinator.finishDirectCommand(
                message,
                clusterTimestamp,
                clusterPosition,
                sourceKey,
                fingerprint,
                beforeRuntimeRevision,
                runtimeCommandCheckpoint,
                positionIdentityCheckpoint,
                status,
                resultCode);
    }

    void recordSourceSequence(SourceKey sourceKey, long sourceSequence) {
        sourceSequenceIndex.put(sourceKey, sourceSequence);
    }

    static boolean isMatchingCommand(CoreMessageType type) {
        return type == CoreMessageType.PLACE_ORDER
                || type == CoreMessageType.CANCEL_ORDER
                || type == CoreMessageType.REPLACE_ORDER
                || type == CoreMessageType.AMEND_ORDER
                || isOrderBatchCommand(type)
                || type == CoreMessageType.EXECUTE_LIQUIDATION
                || type == CoreMessageType.EXECUTE_LIQUIDATION_BATCH
                || type == CoreMessageType.SETTLE_INSTRUMENT;
    }

    public static boolean isOrderBatchCommand(CoreMessageType type) {
        return type == CoreMessageType.PLACE_ORDER_BATCH
                || type == CoreMessageType.CANCEL_ORDER_BATCH
                || type == CoreMessageType.AMEND_ORDER_BATCH;
    }

    public CoreResponse finishFactContext(CoreResponse response) {
        clearFactContext();
        return response;
    }

    void releaseResponse(CoreResponse response) {
        if (response != null) responseSlotPool.release(response.dataUnsafe());
    }

    public void activateFactContext(CoreMessage command, CommandFingerprint fingerprint) {
        CoreGuards.rejectIf(
                command == null || fingerprint == null,
                "complete commit context is required before mutation");
        commits.publication.assertHealthy();
        state.factContextActive = true;
    }

    public void clearFactContext() {
        state.factContextActive = false;
    }

    public CoreResponse orderCheckRejected(CoreResultCode resultCode) {
        state.currentClusterTimestamp = state.orderCheckPreviousClusterTimestamp;
        state.currentClusterPosition = state.orderCheckPreviousClusterPosition;
        return rejected(resultCode);
    }

    static boolean isCommitCursorSafeWhileMatching(CoreMessage message) {
        boolean nonFencingQuery =
                message.header().kind() == WireMessageKind.QUERY
                        && message.header().messageType() == CoreMessageType.LANE_METRICS_QUERY;
        return nonFencingQuery
                || (message.header().kind() == WireMessageKind.COMMAND
                        && isMatchingCommand(message.header().messageType()));
    }

    static boolean accountLaneReadQuery(CoreMessageType type) {
        return switch (type) {
            case STATE_HASH_QUERY,
                    BUSINESS_STATE_HASH_QUERY,
                    USER_STATE_HASH_QUERY,
                    ORDER_STATE_HASH_QUERY,
                    USER_STATE_QUERY,
                    ORDER_STATE_QUERY,
                    CLIENT_ORDER_STATE_QUERY,
                    USER_OPEN_ORDERS_QUERY,
                    TRIGGER_ORDER_QUERY,
                    USER_OPEN_TRIGGER_ORDERS_QUERY,
                    FUNDING_PROGRESS_QUERY,
                    SETTLEMENT_PROGRESS_QUERY,
                    ADL_CANDIDATE_QUERY,
                    RISK_STATE_QUERY,
                    ALGO_ORDER_QUERY,
                    LIQUIDATION_WORK_QUERY,
                    ORDER_PREFLIGHT_QUERY ->
                    true;
            default -> false;
        };
    }

    static boolean singleUserLaneQuery(CoreMessageType type) {
        return switch (type) {
            case USER_STATE_HASH_QUERY,
                    USER_STATE_QUERY,
                    CLIENT_ORDER_STATE_QUERY,
                    USER_OPEN_ORDERS_QUERY,
                    USER_OPEN_TRIGGER_ORDERS_QUERY,
                    RISK_STATE_QUERY,
                    ORDER_PREFLIGHT_QUERY ->
                    true;
            default -> false;
        };
    }

    public long matchingSequence(long msb, long lsb) {
        OrderCommand pending = pendingMatching.findByCommandId(msb, lsb);
        return pending == null ? 0 : pending.sequence();
    }

    public long matchingSequence(UUID commandId) {
        return commandId == null
                ? 0
                : matchingSequence(
                        commandId.getMostSignificantBits(), commandId.getLeastSignificantBits());
    }

    boolean hasCompletedLaneCommit() {
        var directCommit = directCommand.commitEvent();
        if (directCommit != null && directCommit.complete()) return true;
        OrderCommand pending = pendingMatching.head();
        if (pending == null) return false;
        var settlement = pending.settlementEvent();
        if (settlement != null && settlement.complete()) return true;
        if (pending.commitEvent() != null && pending.commitEvent().complete()) return true;
        PendingOrderBatch batch = pending.orderBatch();
        if (batch == null) return false;
        if (batch.itemSettlementEvent() != null && batch.itemSettlementEvent().complete())
            return true;
        if (batch.settlementEvent() != null && batch.settlementEvent().complete()) return true;
        return batch.laneCommitEvent() != null && batch.laneCommitEvent().complete();
    }

    @FunctionalInterface
    public interface MatchingCommitHandler {
        void onCommitted(long sequence, CoreResponse response);
    }

    public long terminalTradeCount() {
        assertOwner();
        return state.terminalTradeCount;
    }

    public byte[] encodeLaneMetrics() {
        assertOwner();
        int count = matchingAdapter.topology().accountLaneCount();
        int cap =
                Math.multiplyExact(
                        matchingAdapter.topology().matchingEngineCount(),
                        Math.min(
                                matchingAdapter.topology().matcherWindowSize(),
                                matchingAdapter.topology().matchingCompletionCapacity()));
        var encoder =
                new com.surprising.aeron.protocol.CoreLaneMetricsCodec.Encoder(
                        matchingAdapter.topology().matchingEngineCount(),
                        count,
                        0,
                        cap,
                        0,
                        0,
                        cap,
                        0,
                        pendingMatching.inFlight(),
                        pendingMatching.capacity(),
                        pendingMatching.highWaterMark(),
                        state.committedCoreSequence);
        for (int laneId = 0; laneId < count; laneId++)
            accountBook.writeAccountLaneMetrics(laneId, encoder);
        return encoder.finish();
    }

    LaneTopology laneTopology() {
        return matchingAdapter.topology();
    }

    public List<com.surprising.aeron.service.snapshot.state.AccountLaneSnapshot>
            accountLaneSnapshots(long fenceSequence, TradingCoreState globalState) {
        return accountBook.accountLaneSnapshots(fenceSequence, globalState);
    }

    public void restoreAccountLaneSnapshots(
            List<com.surprising.aeron.service.snapshot.state.AccountLaneSnapshot> snapshots,
            long fenceSequence) {
        CoreGuards.rejectStateIf(state.activated, "account lanes must restore before activation");
        accountBook.restoreAccountLaneSnapshots(snapshots, fenceSequence, snapshotTradingState());
    }

    public void parkOnIdle(boolean parkOnIdle) {}

    public void activate() {
        activate(TradingCpuAffinity.disabled());
    }

    public void activate(TradingCpuAffinity affinity) {
        if (state.activated) return;
        CoreGuards.rejectStateIf(state.closed, "cannot activate closed core state");
        affinity.validateConfiguration(laneTopology());
        try {
            for (int shardId = 0;
                    shardId < matchingAdapter.topology().matchingEngineCount();
                    shardId++) matchingAdapter.activateShard(shardId);
            bindOwner();
            completedOrderArchive.activate();
            accountBook.bindLedgerPositionOwner();
            matchingAdapter.activate();
            commits.publication.activate();
            state.activated = true;
        } catch (RuntimeException | Error failure) {
            try {
                close();
            } catch (RuntimeException | Error closeFailure) {
                if (failure != closeFailure) failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    int completedOrderArchiveCompletedCount() {
        return completedOrderArchive.completedCount();
    }

    int runtimeClientIdentityCount() {
        return identities.clientIdentityCount();
    }

    public long stateHash() {
        accountBook.requireSnapshotFenceReady();
        TradingCoreState current = tradingState();
        return canonicalBusinessStateHash(
                current.businessStateHash(),
                accountBook.feePoliciesSnapshot(),
                accountBook.pendingTransfersSnapshot());
    }

    /** 单次快照尝试尚未完成时的明确等待信号。 */
    public static final class SnapshotNotReadyException extends IllegalStateException {
        public SnapshotNotReadyException() {
            super("snapshot not ready");
        }
    }

    /** 快照读取栅栏超过等待预算时的故障。 */
    public static final class SnapshotFenceTimeoutException extends IllegalStateException {
        public SnapshotFenceTimeoutException() {
            super("snapshot fence timed out");
        }
    }

    public FatalMatchingDivergenceException failMatching(
            OrderCommand pending, String detail, Throwable cause) {
        try {
            matchingAdapter.poisonFromOwner(
                    "deterministic matcher settlement failed sequence="
                            + pending.sequence()
                            + " operation="
                            + pending.operation());
        } catch (RuntimeException poisonFailure) {
            if (cause != null) cause.addSuppressed(poisonFailure);
            else cause = poisonFailure;
        }
        state.fatalFailure =
                cause == null
                        ? new FatalMatchingDivergenceException(
                                pending.operation().name(), pending.sequence(), 0, detail)
                        : new FatalMatchingDivergenceException(
                                pending.operation().name(), pending.sequence(), 0, detail, cause);
        return state.fatalFailure;
    }

    public void assertClusterCallbackComplete() {
        if (!state.activated) activate();
        assertOwner();
        assertHealthy();
        if (directCommand.active()
                || !pendingMatching.isEmpty()
                || bookQueries.hasPendingQueries()) {
            throw new IllegalStateException(
                    "unfinished business work outside cluster log callback"
                            + " direct="
                            + directCommand.active()
                            + " matching="
                            + !pendingMatching.isEmpty()
                            + " book="
                            + bookQueries.hasPendingQueries());
        }
    }

    public void assertHealthy() {
        completedOrderArchive.assertHealthy();
        if (state.fatalFailure != null) throw state.fatalFailure;
        if (state.commitPublicationFailure != null) throw state.commitPublicationFailure;
        if (accountBook != null) accountBook.assertAccountLanesHealthy();
        commits.publication.assertHealthy();
    }

    public static TradingCore fromSnapshot(ProductLine productLine, byte[] snapshot) {
        return SectionedCoreSnapshotCodec.decode(snapshot, productLine);
    }

    public static TradingCore fromSnapshot(
            ProductLine productLine, byte[] snapshot, CoreRuntimeConfiguration configuration) {
        return SectionedCoreSnapshotCodec.decode(
                snapshot, productLine, configuration, CoreConfiguration.standaloneLaneTopology());
    }

    public static CoreSnapshotManifest inspectSnapshot(ProductLine productLine, byte[] snapshot) {
        return SectionedCoreSnapshotCodec.manifest(snapshot, productLine);
    }

    public long nextAppliedSequence() {
        assertOwner();
        return Math.incrementExact(state.appliedCommandCount);
    }

    public void recordAppliedSequence(long sequence, SourceKey sourceKey, long sourceSequence) {
        assertOwner();
        state.appliedCommandCount = sequence;
        refreshCommittedCoreSequence();
        if (sourceKey != null) recordSourceSequence(sourceKey, sourceSequence);
    }

    public void refreshCommittedCoreSequence() {
        assertOwner();
        long candidate =
                pendingMatching.isEmpty()
                        ? state.appliedCommandCount
                        : Math.subtractExact(pendingMatching.firstSequence(), 1);
        if (candidate > state.committedCoreSequence) state.committedCoreSequence = candidate;
        accountBook.releaseRetiredOrderFence(state.committedCoreSequence);
    }

    public TradingCoreState tradingState() {
        accountBook.requireSnapshotFenceReady();
        long currentRevision = accountBook.revision();
        long currentMarketRevision = accountBook.marketRevision();
        long currentSequence = commits.publication.publishedSequence();
        if (state.cachedTradingState == null
                || state.cachedRevision != currentRevision
                || state.cachedMarketRevision != currentMarketRevision
                || state.cachedSequence != currentSequence) {
            state.cachedTradingState =
                    com.surprising.aeron.service.snapshot.state.SnapshotWriter.writeSnapshot(
                            accountBook, identities);
            state.cachedRevision = currentRevision;
            state.cachedMarketRevision = currentMarketRevision;
            state.cachedSequence = currentSequence;
        }
        return state.cachedTradingState;
    }

    public TradingCoreState snapshotTradingState() {
        CoreSnapshotLifecycle.SnapshotFence fence = snapshots.snapshotFence();
        return fence != null && fence.snapshotState() != null
                ? fence.snapshotState()
                : tradingState();
    }

    boolean runtimeRiskScanComplete() {
        return accountBook.firstIncompleteRiskScan() == null;
    }

    boolean runtimeRiskScanComplete(String instrumentId) {
        RiskScanner.State scan = runtimeRiskScan(instrumentId);
        return scan == null || scan.complete();
    }

    RiskScanner.State runtimeRiskScan(String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        return symbolId == null ? null : accountBook.riskScan(symbolId);
    }

    MarkPrice runtimeMarkPrice(String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        return symbolId == null ? null : accountBook.markPrice(symbolId);
    }

    long runtimeFundingSettlement(String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        return symbolId == null ? 0 : accountBook.systemFunds().fundingSettlement(symbolId);
    }

    RiskScanner.LiquidationOrder runtimeLiquidation(long liquidationId) {
        return accountBook.liquidation(liquidationId);
    }

    public boolean snapshotHasPendingCommands() {
        return state.factContextActive || directCommand.active() || pendingMatching.inFlight() != 0;
    }

    public Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState> feePolicies() {
        return accountBook.feePoliciesSnapshot();
    }

    public Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
            pendingTransfers() {
        return accountBook.pendingTransfersSnapshot();
    }

    public Map<UUID, StoredResult> commandResults() {
        return commandResultLog.entries();
    }

    public Map<SourceKey, Long> lastSourceSequences() {
        return Collections.unmodifiableMap(sourceSequenceIndex.snapshot());
    }

    void bindOwner() {
        Thread current = Thread.currentThread();
        CoreGuards.rejectStateIf(
                owner != null && owner != current, "trading runtime is bound to another thread");
        owner = current;
        accountBook.bindOwner();
        identities.assertOwner();
    }

    public void assertOwner() {
        if (owner == null) bindOwner();
        else if (owner != Thread.currentThread()) {
            throw new IllegalStateException("trading runtime is bound to another thread");
        }
    }

    public com.surprising.aeron.service.order.PlaceOrderCheckEvent dispatchPlaceOrderCheck(
            long userId,
            PlaceOrderCommand command,
            UUID commandId,
            long coreSequence,
            long timestamp,
            long position) {
        var event = accountBook.acquirePlaceOrderCheck();
        com.surprising.aeron.service.treasury.SystemFunds.SettlementStatus settlementStatus;
        int assetId;
        try {
            OrderCheckService.prepare(
                    event, accountBook, identities, userId, command, state.currentClusterTimestamp);
            settlementStatus = accountBook.systemFunds().settlementStatus(event.symbolId());
            var instrument = event.instrument();
            assetId =
                    identities.assetId(
                            productLine.isDerivative()
                                    ? instrument.settleAsset()
                                    : command.side()
                                                    == com.surprising.aeron.protocol
                                                            .CoreProtocolModels.CoreOrderSide.BUY
                                            ? instrument.quoteAsset()
                                            : instrument.baseAsset());
        } catch (RuntimeException | Error failure) {
            accountBook.discardPlaceOrderCheck(event);
            throw failure;
        }
        return accountBook.dispatchPlaceOrderCheck(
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

    public ReplaceOrderCheck requireMatchingOrderCheck(OrderCommand pending) {
        ReplaceOrderCheck orderCheck = pending.matchingOrderCheck();
        CoreGuards.rejectStateIf(orderCheck == null, "replace admission is missing");
        return orderCheck;
    }

    public Order runtimeOrder(long orderId) {
        return accountBook.hasChangedOrder(orderId)
                ? accountBook.changedOrderValue(orderId)
                : accountBook.order(orderId);
    }

    public com.surprising.aeron.service.treasury.SystemFunds.LifecycleProgressRuntime
            lifecycleProgress(String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        return symbolId == null ? null : accountBook.systemFunds().lifecycleProgress(symbolId);
    }

    public void suspendMatchingCommitContext(OrderCommand pending) {
        CoreGuards.rejectStateIf(
                !commits.publication.deferred()
                        || pending == null
                        || pending.settlementEvent() == null
                                && pending.orderBatch() == null
                                && !commits.controlPending(pending.sequence()),
                "matching commit context cannot be suspended");
        // 续步恢复之前由序号槽持有原始变化缓冲。
        // 直接移交这些缓冲，避免挂起时装箱成列表、恢复时再复制回来。
        seedChangeAccumulators();
        accountBook.acceptChangedUserIds(resultBuilder.changedUserIds()::add);
        OrderCommand context = pending;
        context.suspendCommitContext(resultBuilder, commits.publication.dirty());
        commits.publication.clearBatchState();
        resultBuilder.commandChangedUserIds = List.of();
        resultBuilder.commandChangedOrderIds = List.of();
        resultBuilder.resetChangeAccumulators();
        clearFactContext();
    }

    public void restoreMatchingCommitContext(OrderCommand pending) {
        CoreGuards.rejectStateIf(
                commits.publication.deferred() || state.factContextActive,
                "another owner commit context is active");
        OrderCommand context = pending;
        activateFactContext(pending.command(), pending.fingerprint());
        commits.publication.restore(context.commitSnapshotDirty());
        context.restoreCommitContext(resultBuilder);
        resultBuilder.commandChangedUserIds = List.of();
        resultBuilder.commandChangedOrderIds = List.of();
        context.clearCommitContext();
        resultBuilder.commandTradeCount(0);
        resultBuilder.commandLiquidationProgress = null;
        resultBuilder.commandLiquidationBatchResult = null;
        resultBuilder.commandRiskScanControl = null;
    }

    public void requireOrderIdentityAvailable(long userId, PlaceOrderCommand command) {
        if (command == null
                || completedOrderArchive.containsOrder(
                        command.orderId(), userId, command.clientOrderId())) {
            throw new CoreStateRejectedException(
                    "DUPLICATE_ORDER_ID", "terminal order identity is retained");
        }
    }

    public boolean orderIdInUse(long orderId) {
        return bizIndex.activeOrders().activeOrderRoute(orderId) != null
                || accountBook.changedOrderValue(orderId) != null
                || completedOrderArchive.orderIdInUse(orderId);
    }

    public void rollbackCommandState(
            long runtimeCheckpoint, long positionIdentityCheckpoint, long commandSequence) {
        commits.publication.clearBatchState();
        accountBook.rollbackActiveCommand(runtimeCheckpoint, commandSequence);
        identities.rollbackPositionKeys(positionIdentityCheckpoint);
    }

    public void queueTriggerMatching(
            com.surprising.aeron.model.CoreTriggerOrderState trigger,
            long triggerSequence,
            long triggeredPriceTicks,
            long triggeredAtEpochMillis,
            UUID parentCommandId,
            Order childOrder) {
        CoreGuards.rejectStateIf(
                childOrder == null || childOrder.userId() != trigger.userId(),
                "trigger child admission receipt is missing");
        long parentMsb = parentCommandId == null ? 0L : parentCommandId.getMostSignificantBits();
        long parentLsb = parentCommandId == null ? 0L : parentCommandId.getLeastSignificantBits();
        long commandIdMsb = parentMsb ^ 0x545249474745524cL;
        long commandIdLsb = parentLsb ^ trigger.triggerOrderId();
        CoreMessageHeader header =
                CoreMessageHeader.command(
                        CoreMessageType.EXECUTE_TRIGGER_ORDER,
                        commandIdMsb,
                        commandIdLsb,
                        productLine,
                        com.surprising.aeron.protocol.CoreProtocolModels.CommandSource.OPERATIONS,
                        trigger.userId(),
                        0,
                        trigger.userId(),
                        triggeredAtEpochMillis,
                        0);
        orderChecks.borrowQueuedMatching(
                new CoreMessage(
                        header,
                        com.surprising.aeron.protocol.CoreTriggerOrderCodec.encodeExecute(
                                trigger.triggerOrderId(),
                                triggerSequence,
                                triggeredPriceTicks,
                                triggeredAtEpochMillis)),
                childOrder,
                trigger);
    }

    public void seedChangeAccumulators() {
        if (resultBuilder.commandChangedUserIds != null)
            resultBuilder.changedUserIds().addAll(resultBuilder.commandChangedUserIds);
        if (resultBuilder.commandChangedOrderIds != null)
            resultBuilder.changedOrderIds().addAll(resultBuilder.commandChangedOrderIds);
    }

    public int pendingRiskScanCount() {
        return accountBook.incompleteRiskScanCount();
    }

    public void logRiskScan(
            String operation,
            String instrumentId,
            int batchSize,
            int pendingBefore,
            long startedAt) {
        long elapsedMicros = (System.nanoTime() - startedAt) / 1_000L;
        int pendingAfter = pendingRiskScanCount();
        if (!log.isDebugEnabled()) return;
        log.debug(
                "risk scan operation={} instrumentId={} batchSize={} elapsedMicros={} "
                        + "pendingSymbolsBefore={} pendingSymbolsAfter={}",
                operation,
                instrumentId,
                batchSize,
                elapsedMicros,
                pendingBefore,
                pendingAfter);
    }

    @Override
    public void close() {
        if (state.closed) return;
        if (state.activated) assertOwner();
        state.closed = true;
        Throwable failure = null;
        try {
            snapshots.releaseSnapshotFence();
        } catch (RuntimeException | Error problem) {
            failure = problem;
        }
        snapshots.inFlightMatcherSnapshot().set(null);
        try {
            for (int shardId = 0;
                    shardId < matchingAdapter.topology().matchingEngineCount();
                    shardId++) matchingAdapter.closeShard(shardId);
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        try {
            accountBook.endOrderBatchMutationScope();
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        try {
            commits.publication.close();
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        try {
            accountBook.close();
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        try {
            completedOrderArchive.assertHealthy();
        } catch (RuntimeException | Error problem) {
            failure =
                    shutdownFailure(
                            failure,
                            new IllegalStateException(
                                    "Core workers stopped with a failure", problem));
        }
        try {
            bookQueries.clearPendingQueries();
            clearFactContext();
            directCommand.clear();
            batches.clearPendingBatches();
            pendingMatching.clear();
            orderChecks.clearLifecycleScopes();
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        try {
            completedOrderArchive.close();
        } catch (RuntimeException | Error problem) {
            failure = shutdownFailure(failure, problem);
        }
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
    }

    private static Throwable shutdownFailure(Throwable first, Throwable next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    public void captureRealtimeTrades(OrderCommand pending) {
        realtimeCoordinator.captureRealtimeTrades(pending);
    }

    public static long tradeCount(
            com.surprising.aeron.service.settlement.TradeSettlementPlan plan) {
        long trades = 0;
        for (int index = 0; index < plan.matcherEventCount(); index++)
            if (plan.matcherEvent(index).eventType() == MatcherEventType.TRADE) trades++;
        return trades;
    }

    public static long canonicalBusinessStateHash(
            long base,
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState> policies,
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    transfers) {
        return TradingCoreHashSupport.canonicalBusinessStateHash(base, policies, transfers);
    }

    static long computeTransferHash(
            Map<Long, com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand>
                    transfers) {
        return TradingCoreHashSupport.computeTransferHash(transfers);
    }

    static boolean isFundsIdempotencyCommand(CoreMessageType type) {
        return type == CoreMessageType.ADJUST_BALANCE
                || type == CoreMessageType.TRANSFER_OUT
                || type == CoreMessageType.TRANSFER_IN
                || type == CoreMessageType.COMPLETE_TRANSFER;
    }

    static long computeFeePolicyHash(
            Map<Long, com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState> policies) {
        return TradingCoreHashSupport.computeFeePolicyHash(policies);
    }

    public static long mix(long hash, long value) {
        return TradingCoreHashSupport.mix(hash, value);
    }

    public static long sourceSequenceDigest(Map<SourceKey, Long> sequences) {
        return TradingCoreHashSupport.sourceSequenceDigest(sequences);
    }

    public static long sourceSequenceDigest(SourceKey key, long sequence) {
        return TradingCoreHashSupport.sourceSequenceDigest(key, sequence);
    }

    public CoreResponse rejected(CoreResultCode resultCode) {
        return new CoreResponse(
                ResponseStatus.REJECTED,
                ResponseStatus.REJECTED,
                resultCode,
                state.appliedCommandCount);
    }

    /** 当前批量命令不适用独立窗口的内部信号，避免为正常分流创建栈轨迹。 */
    public static final class PipelinedBatchNotApplicable extends RuntimeException {
        public PipelinedBatchNotApplicable() {
            super(null, null, false, false);
        }
    }

    /** 来源类型与来源身份组成的序号跟踪键。 */
    public record SourceKey(CommandSource source, long sourceId) {}

    public byte[] snapshot() {
        return snapshots.snapshot();
    }

    public byte[] snapshot(long snapshotId) {
        return snapshots.snapshot(snapshotId);
    }

    public void executeMatching(
            int shardId,
            long coreSequence,
            java.util.function.Supplier<?> command,
            TradeSettlement settlement) {
        CoreGuards.rejectIf(coreSequence <= 0 || command == null, "invalid matcher submission");
        OrderCommand context = pendingMatching.contexts().required(coreSequence);
        context.claimMatcherSubmission(shardId);
        boolean direct = settlement != null && settlement.direct();
        if (direct) settlement.matcherCompletionRoute(context, shardId);
        Object result = null;
        Throwable failure = null;
        try {
            if (direct) settlement.beginMatcherPublication();
            Object raw = command.get();
            result =
                    raw instanceof OrderMatchingResult.Control matchingResult
                            ? matchingResult.withCoreSequenceInPlace(coreSequence)
                            : raw;
            CoreGuards.rejectStateIf(
                    settlement != null && !settlement.resultPrepared(),
                    "direct matcher did not publish its native result");
        } catch (Throwable problem) {
            if (settlement != null) settlement.failDirect(problem);
            failure = problem;
        } finally {
            if (direct) settlement.completeMatcherPublication();
        }
        if (failure != null) {
            if (context.submittedMatcherShard() == shardId)
                context.releaseMatcherSubmission(shardId);
            if (failure instanceof Error error) throw error;
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("matcher command failed", failure);
        }
        if (!direct) context.publishMatcherResult(shardId, (OrderMatchingResult.Control) result);
    }

    public void executeCrossShardCancellations(
            OrderCommand command, java.util.List<CancellationOrder> orders) {
        var results = new java.util.ArrayList<OrderMatchingResult.Control>(orders.size());
        boolean failed = false;
        long timestamp = command.command().header().submittedAtEpochMillis();
        for (var order : orders) {
            if (failed) {
                results.add(new OrderMatchingResult.Control(false, "NOT_SUBMITTED"));
            } else {
                var result =
                        matchingAdapter.cancelControlOrder(
                                timestamp, order.userId(), order.orderId(), order.symbolId());
                results.add(result);
                failed = !result.accepted();
            }
        }
        var evidenced =
                matchingAdapter.completeControlCancellations(
                        command.sequence(),
                        command.command().header().commandId(),
                        timestamp,
                        orders,
                        results);
        matchingFlow.publishMatchingCompletion(command.sequence(), evidenced);
        command.matchingSubmitted();
        matchingProgress.submissionCompleted(command);
    }

    public com.surprising.aeron.service.settlement.TradeSettlement prepareForMatching(
            OrderCommand pending) {
        return ingressCoordinator.prepareForMatching(pending);
    }

    public SourceSequenceIndex sourceSequenceIndex() {
        return sourceSequenceIndex;
    }
}
