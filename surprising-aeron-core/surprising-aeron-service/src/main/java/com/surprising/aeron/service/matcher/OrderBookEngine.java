package com.surprising.aeron.service.matcher;

import com.surprising.aeron.config.*;
import com.surprising.aeron.exception.FatalMatchingDivergenceException;
import com.surprising.aeron.model.CoreOrderState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.product.api.ProductLine;
import exchange.core2.core.SynchronousMatchingEngine;
import exchange.core2.core.common.*;
import exchange.core2.core.common.cmd.CommandResultCode;
import exchange.core2.core.common.config.*;
import exchange.core2.core.processors.journaling.InMemorySerializationProcessor;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/**
 * Matcher 与 exchange-core 同步订单簿之间的接入边界。分片调用由所属 Matcher 线程串行执行，冷态启动、对账、哈希和快照需要调用方先建立相应静止边界。名称中的
 * Async 多数只包装同步结果，不自动切换线程。
 */
public final class OrderBookEngine implements AutoCloseable {
    @jdk.jfr.Name("surprising.MatcherPrefixFailure")
    @jdk.jfr.Category("Surprising Core")
    @jdk.jfr.StackTrace(false)
    static final class MatcherPrefixFailure extends jdk.jfr.Event {
        private static final jdk.jfr.EventType TYPE =
                jdk.jfr.EventType.getEventType(MatcherPrefixFailure.class);
        public long coreSequence,
                commandIdHigh,
                commandIdLow,
                logicalOrderId,
                canceledOrderId,
                userId;
        public int matcherShard, symbolId;
        public String nativeResultCode;
    }

    private final CoreRuntimeConfiguration startupConfiguration;
    SynchronousMatchingEngine[] engines;
    final InMemorySerializationProcessor serializationProcessor =
            new InMemorySerializationProcessor();
    final Map<String, Integer> symbols = new ConcurrentHashMap<>();
    private final Map<Integer, String> symbolNames = new ConcurrentHashMap<>();

    @Accessors(fluent = true, chain = false)
    @Getter
    private final LaneTopology topology;

    private final AtomicReference<Throwable> matcherFailure = new AtomicReference<>();
    final MatcherEvidenceLedger matcherEvidence;
    private final OrderBookSnapshotSupport snapshotSupport = new OrderBookSnapshotSupport(this);
    private Runnable deferredActivation;
    private volatile boolean activationComplete;
    private final AtomicInteger activatedShardCount = new AtomicInteger();
    private OrderBookSnapshot restoredSnapshot;
    private List<CoreOrderState> restoredActiveOrders = List.of();
    private long restoredCoreSequence;
    private MatcherShardSnapshot[] restoredShardHashes;

    /** 当前 Matcher 写者独占的命令作用域：保存本次业务时间、嵌套标记、用户和品种注册集合，并复用临时前缀结果槽。不是跨线程共享的订单状态。 */
    private static final class MatcherCommandScope {
        long aeronTimestamp;
        boolean active;
        final LongHashSet users = new LongHashSet();
        final org.eclipse.collections.impl.set.mutable.primitive.IntHashSet registeredSymbols =
                new org.eclipse.collections.impl.set.mutable.primitive.IntHashSet();
        final exchange.core2.core.common.MatcherResult prefixResult =
                exchange.core2.core.common.MatcherResult.commandSlot();
    }

    private MatcherCommandScope[] shardCommandScopes;
    private Thread[] shardThreads;
    private final Thread standaloneThread = Thread.currentThread();
    private final MatcherCommandScope standaloneCommandScope = new MatcherCommandScope();

    private void initializeCommandScopes() {
        shardCommandScopes = new MatcherCommandScope[topology.matchingEngineCount()];
        shardThreads = new Thread[shardCommandScopes.length];
        for (int i = 0; i < shardCommandScopes.length; i++)
            shardCommandScopes[i] = new MatcherCommandScope();
    }

    private MatcherCommandScope currentCommandScope() {
        Thread current = Thread.currentThread();
        if (current == standaloneThread) return standaloneCommandScope;
        Thread[] threads = shardThreads;
        if (threads != null) {
            for (int i = 0; i < threads.length; i++) {
                if (threads[i] == current) return shardCommandScopes[i];
            }
        }
        throw new IllegalStateException("matcher command must run on its owning shard thread");
    }

    private void recordUser(long userId) {
        currentCommandScope().users.add(userId);
    }

    Set<Long> snapshotUsers() {
        Set<Long> snapshot = new java.util.TreeSet<>();
        standaloneCommandScope.users.forEach((long userId) -> snapshot.add(userId));
        for (MatcherCommandScope scope : shardCommandScopes)
            scope.users.forEach((long userId) -> snapshot.add(userId));
        return snapshot;
    }

    public OrderBookEngine() {
        this(true);
    }

    public OrderBookEngine(boolean startImmediately) {
        this(CoreConfiguration.standaloneLaneTopology(), startImmediately);
    }

    public OrderBookEngine(LaneTopology topology, boolean startImmediately) {
        this(topology, startImmediately, CoreRuntimeConfiguration.standalone());
    }

    public OrderBookEngine(
            LaneTopology topology,
            boolean startImmediately,
            CoreRuntimeConfiguration configuration) {
        this.startupConfiguration = java.util.Objects.requireNonNull(configuration);
        this.topology = java.util.Objects.requireNonNull(topology, "topology");
        initializeCommandScopes();
        this.matcherEvidence = new MatcherEvidenceLedger(topology);
        if (startImmediately) {
            start();
            activationComplete = true;
        }
    }

    public OrderBookEngine(
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders,
            long coreSequence,
            OrderBookSnapshot snapshot) {
        this(state, activeOrders, coreSequence, snapshot, true);
    }

    public OrderBookEngine(
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders,
            long coreSequence,
            OrderBookSnapshot snapshot,
            boolean startImmediately) {
        this(
                state,
                activeOrders,
                coreSequence,
                snapshot,
                startImmediately,
                state == null ? 0 : state.businessStateHash());
    }

    public OrderBookEngine(
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders,
            long coreSequence,
            OrderBookSnapshot snapshot,
            boolean startImmediately,
            long expectedCoreBusinessStateHash) {
        this(
                state,
                activeOrders,
                coreSequence,
                snapshot,
                startImmediately,
                expectedCoreBusinessStateHash,
                CoreRuntimeConfiguration.standalone());
    }

    public OrderBookEngine(
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders,
            long coreSequence,
            OrderBookSnapshot snapshot,
            boolean startImmediately,
            long expectedCoreBusinessStateHash,
            CoreRuntimeConfiguration configuration) {
        this.startupConfiguration = java.util.Objects.requireNonNull(configuration);
        CoreGuards.rejectIf(
                snapshot == null || activeOrders == null, "matcher snapshot is required");
        try {
            CoreGuards.rejectStateIf(state == null, "Core snapshot state is missing");
            snapshot.verifyCoreManifest(
                    state.productLine(), coreSequence, expectedCoreBusinessStateHash);
            this.topology = snapshot.topology();
            initializeCommandScopes();
            this.matcherEvidence =
                    new MatcherEvidenceLedger(topology, 0, snapshot.matcherShardProgress());
            serializationProcessor.importSnapshot(snapshot.modules());
            snapshot.symbols()
                    .forEach((instrumentId, symbolId) -> {
                        String previous = symbolNames.put(symbolId, instrumentId);
                        CoreGuards.rejectIf(
                                previous != null && !previous.equals(instrumentId),
                                "matcher instrumentId registry collision");
                        symbols.put(instrumentId, symbolId);
                    });
            // 路由表也含尚未创建订单簿的 instrumentId，不能作为 native 注册完成的证据。
            // 恢复后的首次使用仍经 ensureSymbol。
            // native 对已有订单簿的注册是幂等操作。
            snapshot.users().forEach(standaloneCommandScope.users::add);
            List<CoreOrderState> restoredOrders = new ArrayList<>();
            activeOrders.forEach(restoredOrders::add);
            restoredSnapshot = snapshot;
            restoredActiveOrders = List.copyOf(restoredOrders);
            restoredCoreSequence = coreSequence;
            deferredActivation =
                    () -> activateRestoredMatcher(restoredOrders, coreSequence, snapshot);
            if (startImmediately) activate();
        } catch (RuntimeException exception) {
            stop();
            Throwable cause = unwrap(exception);
            if (cause instanceof FatalMatchingDivergenceException divergence) throw divergence;
            throw new FatalMatchingDivergenceException(
                    "matcher restore",
                    coreSequence,
                    snapshot.snapshotId(),
                    "native snapshot validation failed",
                    cause);
        }
    }

    public synchronized void activate() {
        if (activationComplete) return;
        try {
            Runnable activation = deferredActivation;
            if (activation == null) start();
            else activation.run();
            deferredActivation = null;
            activationComplete = true;
        } catch (RuntimeException exception) {
            stop();
            Throwable cause = unwrap(exception);
            if (cause instanceof FatalMatchingDivergenceException divergence) throw divergence;
            throw exception;
        }
    }

    public boolean activated() {
        return activationComplete;
    }

    public void activateShard(int shardId) {
        CoreGuards.rejectIf(
                shardId < 0 || shardId >= topology.matchingEngineCount(),
                "matcher shard is outside configured topology");
        shardThreads[shardId] = Thread.currentThread();
        if (topology.matchingEngineCount() == 1) {
            synchronized (this) {
                if (activationComplete) return;
                Runnable activation = deferredActivation;
                if (activation == null) start();
                else activation.run();
                deferredActivation = null;
                activationComplete = true;
                return;
            }
        }
        synchronized (this) {
            if (activationComplete) return;
            if (engines == null)
                engines = new SynchronousMatchingEngine[topology.matchingEngineCount()];
            if (restoredShardHashes == null)
                restoredShardHashes = new MatcherShardSnapshot[engines.length];
            if (engines[shardId] != null) return;
        }
        startShard(shardId, restoredSnapshot);
        if (restoredSnapshot != null) {
            snapshotSupport.reconcileOpenOrdersShard(
                    restoredActiveOrders,
                    shardId,
                    restoredCoreSequence,
                    restoredSnapshot.snapshotId(),
                    "matcher restore");
            int engineHash = snapshotSupport.engineStateHash(shardId);
            restoredShardHashes[shardId] = new MatcherShardSnapshot(shardId, engineHash);
        }
        if (activatedShardCount.incrementAndGet() == topology.matchingEngineCount()) {
            if (restoredSnapshot != null) {
                int engineHash =
                        OrderBookSnapshotSupport.aggregateEngineStateHash(
                                List.of(restoredShardHashes));
                if (engineHash != restoredSnapshot.engineStateHash()) {
                    throw new FatalMatchingDivergenceException(
                            "matcher restore",
                            restoredCoreSequence,
                            restoredSnapshot.snapshotId(),
                            "restored exchange-core state hash mismatch");
                }
            }
            synchronized (this) {
                deferredActivation = null;
                activationComplete = true;
            }
        }
    }

    private void activateRestoredMatcher(
            Iterable<CoreOrderState> activeOrders, long coreSequence, OrderBookSnapshot snapshot) {
        start(snapshot);
        snapshotSupport.reconcileOpenOrders(
                activeOrders, coreSequence, snapshot.snapshotId(), "matcher restore");
        int restoredHash = snapshotSupport.currentEngineStateHash();
        if (restoredHash != snapshot.engineStateHash()) {
            throw new FatalMatchingDivergenceException(
                    "matcher restore",
                    coreSequence,
                    snapshot.snapshotId(),
                    "restored exchange-core state hash mismatch"
                            + " (expectedEngine="
                            + snapshot.engineStateHash()
                            + ", actualEngine="
                            + restoredHash
                            + ')');
        }
    }

    private exchange.core2.core.common.MatcherResult placeNative(
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            exchange.core2.core.common.MatcherResult target) {
        int symbolId = ensureSymbol(command.instrument().instrumentIdValue());
        recordUser(userId);
        long price =
                protectedMarketPrice(
                        symbolId,
                        command.side(),
                        command.orderType(),
                        command.matchingPriceTicks(),
                        slippagePpm(command.instrument().contractType().productLine()));
        return engine(symbolId)
                .placeInto(
                        target,
                        currentCommandScope().aeronTimestamp,
                        command.orderId(),
                        0,
                        price,
                        command.matchingPriceTicks(),
                        command.quantitySteps(),
                        command.side() == CoreOrderSide.BUY ? OrderAction.BID : OrderAction.ASK,
                        orderType(command.orderType(), command.timeInForce()),
                        symbolId,
                        userId);
    }

    private exchange.core2.core.common.MatcherResult placeNativeAdmitted(
            long userId,
            com.surprising.aeron.service.order.Order command,
            exchange.core2.core.common.MatcherResult target) {
        int symbolId = ensureSymbol(command.instrument().instrumentIdValue());
        recordUser(userId);
        long price =
                protectedMarketPrice(
                        symbolId,
                        command.side(),
                        command.orderType(),
                        command.matchingPriceTicks(),
                        slippagePpm(command.productLine()));
        return engine(symbolId)
                .placeInto(
                        target,
                        currentCommandScope().aeronTimestamp,
                        command.orderId(),
                        0,
                        price,
                        command.matchingPriceTicks(),
                        command.remainingQuantitySteps(),
                        command.side() == CoreOrderSide.BUY ? OrderAction.BID : OrderAction.ASK,
                        orderType(command.orderType(), command.timeInForce()),
                        symbolId,
                        userId);
    }

    public exchange.core2.core.common.MatcherResult placeAdmittedDirect(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long aeronTimestamp,
            long userId,
            com.surprising.aeron.service.order.Order command,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || command == null
                        || target == null,
                "invalid direct matcher command");
        command.requireFrozenMatcherInput(userId);
        validateCommandEvidence(
                coreSequence,
                commandIdMsb != 0 || commandIdLsb != 0,
                command.orderId(),
                aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            return publishNativeMatcherResult(
                    shardId,
                    coreSequence,
                    commandIdMsb,
                    commandIdLsb,
                    command.orderId(),
                    placeNativeAdmitted(userId, command, target.nativeResultSlot(0)),
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult placeDirect(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long aeronTimestamp,
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || command == null
                        || target == null,
                "invalid direct matcher command");
        validateCommandEvidence(
                coreSequence,
                commandIdMsb != 0 || commandIdLsb != 0,
                command.orderId(),
                aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            return publishNativeMatcherResult(
                    shardId,
                    coreSequence,
                    commandIdMsb,
                    commandIdLsb,
                    command.orderId(),
                    placeNative(userId, command, target.nativeResultSlot(0)),
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult cancelDirect(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long orderId,
            long aeronTimestamp,
            long userId,
            int symbolId,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || symbolId <= 0
                        || target == null,
                "invalid direct matcher cancellation");
        validateCommandEvidence(
                coreSequence, commandIdMsb != 0 || commandIdLsb != 0, orderId, aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            return publishNativeMatcherResult(
                    shardId,
                    coreSequence,
                    commandIdMsb,
                    commandIdLsb,
                    orderId,
                    cancelNative(userId, orderId, symbolId, target.nativeResultSlot(0)),
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult replaceDirect(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long orderId,
            long aeronTimestamp,
            long userId,
            long originalOrderId,
            int symbolId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder replacement,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || symbolId <= 0
                        || replacement == null
                        || target == null
                        || replacement.instrument().instrumentIdValue() != symbolId,
                "invalid direct matcher replacement");
        validateCommandEvidence(
                coreSequence, commandIdMsb != 0 || commandIdLsb != 0, orderId, aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            // 先撤旧单产生的原生结果，占用独立槽避免新单覆盖。
            exchange.core2.core.common.MatcherResult cancellation =
                    cancelNative(
                            userId,
                            originalOrderId,
                            symbolId,
                            target.replacementCancellationSlot());
            exchange.core2.core.common.MatcherResult result =
                    nativeAccepted(cancellation)
                            ? placeNative(userId, replacement, target.nativeResultSlot(0))
                            : cancellation;
            int nativeShard =
                    result.symbol() <= 0 ? shardId : topology.matcherShardId(result.symbol());
            CoreGuards.rejectStateIf(
                    nativeShard != shardId,
                    "native matcher replacement crossed its evidence partition");
            return matcherEvidence.publishReplacement(
                    coreSequence,
                    commandIdMsb,
                    commandIdLsb,
                    orderId,
                    matcherEvidence.nextSequence(shardId),
                    shardId,
                    nativeShard,
                    cancellation,
                    result,
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult placeDirectBatchItem(
            int shardId,
            int index,
            long coreSequence,
            java.util.UUID commandId,
            long aeronTimestamp,
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || index < 0
                        || command == null
                        || target == null,
                "invalid direct matcher batch item");
        validateCommandEvidence(coreSequence, commandId != null, command.orderId(), aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            exchange.core2.core.common.MatcherResult result =
                    placeNative(userId, command, target.nativeResultSlot(index));
            int nativeShard = result.symbol() <= 0 ? -1 : topology.matcherShardId(result.symbol());
            CoreGuards.rejectStateIf(
                    nativeShard >= 0 && nativeShard != shardId,
                    "native matcher batch crossed its evidence partition");
            return matcherEvidence.publishBatchItem(
                    coreSequence,
                    commandId.getMostSignificantBits(),
                    commandId.getLeastSignificantBits(),
                    command.orderId(),
                    matcherEvidence.nextSequence(shardId),
                    shardId,
                    nativeShard,
                    result,
                    index,
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult cancelDirectBatchItem(
            int shardId,
            int index,
            long coreSequence,
            java.util.UUID commandId,
            long orderId,
            long aeronTimestamp,
            long userId,
            String instrumentId,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || index < 0
                        || CoreGuards.isBlank(instrumentId)
                        || target == null,
                "invalid direct matcher cancellation item");
        validateCommandEvidence(coreSequence, commandId != null, orderId, aeronTimestamp);
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            exchange.core2.core.common.MatcherResult result =
                    cancelNative(userId, orderId, instrumentId, target.nativeResultSlot(index));
            int nativeShard =
                    result.symbol() <= 0 ? shardId : topology.matcherShardId(result.symbol());
            CoreGuards.rejectStateIf(
                    nativeShard != shardId,
                    "native matcher cancellation crossed its evidence partition");
            return matcherEvidence.publishBatchItem(
                    coreSequence,
                    commandId.getMostSignificantBits(),
                    commandId.getLeastSignificantBits(),
                    orderId,
                    matcherEvidence.nextSequence(shardId),
                    shardId,
                    nativeShard,
                    result,
                    index,
                    target);
        } catch (RuntimeException exception) {
            throw poison(exception);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    private static boolean nativeAccepted(exchange.core2.core.common.MatcherResult result) {
        return result.resultCode() == CommandResultCode.SUCCESS
                || result.resultCode() == CommandResultCode.ACCEPTED;
    }

    private exchange.core2.core.common.MatcherResult publishNativeMatcherResult(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long orderId,
            exchange.core2.core.common.MatcherResult result,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        Throwable poison = matcherFailure.get();
        if (poison != null)
            throw new IllegalStateException(
                    "matcher completion discarded after fatal divergence", poison);
        int nativeShard = result.symbol() <= 0 ? -1 : topology.matcherShardId(result.symbol());
        CoreGuards.rejectStateIf(
                nativeShard >= 0 && nativeShard != shardId,
                "native matcher result crossed its evidence partition");
        return matcherEvidence.publishNative(
                coreSequence,
                commandIdMsb,
                commandIdLsb,
                orderId,
                matcherEvidence.nextSequence(shardId),
                shardId,
                nativeShard,
                result,
                target);
    }

    public exchange.core2.core.common.MatcherResult cancelDirectPrefix(
            long aeronTimestamp, long userId, long orderId, int symbolId) {
        CoreGuards.rejectIf(symbolId <= 0, "invalid direct matcher cancellation prefix");
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            return cancelNative(userId, orderId, symbolId, scope.prefixResult);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public exchange.core2.core.common.MatcherResult publishDirectPrefixFailure(
            int shardId,
            long coreSequence,
            java.util.UUID commandId,
            long logicalOrderId,
            exchange.core2.core.common.MatcherResult result,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(commandId == null, "invalid direct matcher command");
        if (MatcherPrefixFailure.TYPE.isEnabled()) {
            var failure = new MatcherPrefixFailure();
            failure.coreSequence = coreSequence;
            failure.commandIdHigh = commandId.getMostSignificantBits();
            failure.commandIdLow = commandId.getLeastSignificantBits();
            failure.logicalOrderId = logicalOrderId;
            failure.canceledOrderId = result.orderId();
            failure.userId = result.uid();
            failure.matcherShard = shardId;
            failure.symbolId = result.symbol();
            failure.nativeResultCode = result.resultCode().name();
            failure.commit();
        }
        var retained = target.nativeResultSlot(0);
        retained.capture(result);
        return publishNativeMatcherResult(
                shardId,
                coreSequence,
                commandId.getMostSignificantBits(),
                commandId.getLeastSignificantBits(),
                logicalOrderId,
                retained,
                target);
    }

    public void rejectedPlaceDirect(
            int shardId,
            long coreSequence,
            java.util.UUID commandId,
            long orderId,
            long aeronTimestamp,
            String resultCode,
            com.surprising.aeron.service.settlement.TradeSettlement target) {
        CoreGuards.rejectIf(
                shardId < 0
                        || shardId >= topology.matchingEngineCount()
                        || CoreGuards.isBlank(resultCode)
                        || target == null,
                "invalid rejected direct matcher command");
        validateCommandEvidence(coreSequence, commandId != null, orderId, aeronTimestamp);
        Throwable poison = matcherFailure.get();
        if (poison != null)
            throw new IllegalStateException(
                    "matcher completion discarded after fatal divergence", poison);
        matcherEvidence.publishRejection(
                coreSequence,
                commandId.getMostSignificantBits(),
                commandId.getLeastSignificantBits(),
                orderId,
                matcherEvidence.nextSequence(shardId),
                shardId,
                resultCode,
                target);
    }

    public void prepareOrderRoutes(long userId, Iterable<String> symbols) {
        CoreGuards.rejectIf(userId <= 0 || symbols == null, "invalid matcher route preparation");
        for (String instrumentId : symbols) {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId),
                    "invalid matcher route preparation instrumentId");
            ensureSymbol(instrumentId);
        }
        recordUser(userId);
    }

    private static void validateCommandEvidence(
            long coreSequence, boolean commandIdPresent, long orderId, long aeronTimestamp) {
        CoreGuards.rejectIf(
                coreSequence <= 0 || !commandIdPresent || orderId < 0 || aeronTimestamp < 0,
                "invalid matcher command evidence");
    }

    private MatcherCommandScope beginSynchronousCommand(long aeronTimestamp) {
        Throwable failure = matcherFailure.get();
        if (failure != null)
            throw new IllegalStateException("matcher is poisoned by an earlier command", failure);
        MatcherCommandScope scope = currentCommandScope();
        CoreGuards.rejectStateIf(scope.active, "nested synchronous matcher command");
        scope.active = true;
        scope.aeronTimestamp = aeronTimestamp;
        return scope;
    }

    private static void endSynchronousCommand(MatcherCommandScope scope) {
        scope.aeronTimestamp = 0;
        scope.active = false;
    }

    private RuntimeException poison(RuntimeException failure) {
        matcherFailure.compareAndSet(null, failure);
        return failure;
    }

    private OrderMatchingResult.Control bindControlEvidence(
            long coreSequence,
            java.util.UUID commandId,
            long sequence,
            OrderMatchingResult.Control result) {
        CoreGuards.rejectStateIf(result == null, "matcher command returned no result");
        Throwable matcherPoison = matcherFailure.get();
        if (matcherPoison != null) {
            throw new IllegalStateException(
                    "matcher completion discarded after fatal divergence", matcherPoison);
        }
        OrderMatchingResult.Control bound =
                matcherEvidence.bindControl(coreSequence, commandId, sequence, result);
        poisonIfFatal(bound);
        return bound;
    }

    private void poisonIfFatal(OrderMatchingResult.Control result) {
        if (result.outcome() == OrderMatchingResult.Outcome.FATAL_DIVERGENCE) {
            matcherFailure.compareAndSet(
                    null,
                    new IllegalStateException("fatal matcher result: " + result.resultCode()));
        }
    }

    public void poisonFromOwner(String detail) {
        CoreGuards.rejectIf(CoreGuards.isBlank(detail), "matcher poison detail is required");
        matcherFailure.compareAndSet(null, new IllegalStateException(detail));
    }

    private long protectedMarketPrice(
            int symbolId,
            CoreOrderSide side,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType type,
            long originalBound,
            long slippagePpm) {
        if (type != com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType.MARKET
                || slippagePpm == 0) return originalBound;
        boolean buy = side == CoreOrderSide.BUY;
        L2MarketData top = engine(symbolId).orderBook(symbolId, 1);
        if (buy ? top.askSize == 0 : top.bidSize == 0) return originalBound;
        long best = buy ? top.askPrices[0] : top.bidPrices[0];
        long distance =
                Math.addExact(
                        Math.multiplyExact(best / 1_000_000L, slippagePpm),
                        (best % 1_000_000L) * slippagePpm / 1_000_000L);
        return buy
                ? Math.min(originalBound, Math.addExact(best, distance))
                : Math.max(originalBound, Math.subtractExact(best, distance));
    }

    private static long slippagePpm(ProductLine product) {
        return product == ProductLine.LINEAR_PERPETUAL || product == ProductLine.LINEAR_DELIVERY
                ? 100
                : 0;
    }

    private static OrderType orderType(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType orderType,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreTimeInForce timeInForce) {
        if (orderType == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType.MARKET) {
            return timeInForce
                            == com.surprising.aeron.protocol.CoreProtocolModels.CoreTimeInForce.FOK
                    ? OrderType.FOK
                    : OrderType.IOC;
        }
        return switch (timeInForce) {
            case IOC -> OrderType.IOC;
            case FOK -> OrderType.FOK;
            case GTC -> OrderType.GTC;
            case GTX -> OrderType.GTX;
        };
    }

    private OrderMatchingResult.Control cancelRoutedBatch(List<CancellationOrder> orders) {
        int size = orders.size();
        if (size > 1_024)
            return new OrderMatchingResult.Control(false, "LIFECYCLE_BATCH_TOO_LARGE");
        List<OrderCancelResult> cancellations = new ArrayList<>(size);
        List<exchange.core2.core.common.MatcherResult.MatcherEvent> events = new ArrayList<>(size);
        String failureCode = null;
        int successfulPrefix = 0;
        for (CancellationOrder order : orders) {
            if (failureCode != null) {
                cancellations.add(new OrderCancelResult(order.orderId(), false));
                continue;
            }
            try {
                var result = cancelNative(order.userId(), order.orderId(), order.symbolId());
                matcherEvidence.recordControlNative(
                        topology.matcherShardId(result.symbol()), result.sequence());
                boolean accepted = nativeAccepted(result);
                cancellations.add(new OrderCancelResult(order.orderId(), accepted));
                OrderMatchingResult.Control.appendEvents(events, result.events());
                if (accepted) successfulPrefix++;
                else failureCode = result.resultCode().name();
            } catch (RuntimeException failure) {
                throw poison(failure);
            }
        }
        return new OrderMatchingResult.Control(
                failureCode == null,
                Objects.requireNonNullElse(failureCode, "SUCCESS"),
                cancellations,
                failureCode != null && successfulPrefix != 0,
                java.util.Collections.unmodifiableList(events));
    }

    private OrderMatchingResult.Control aggregateRoutedCancellationResults(
            List<CancellationOrder> requested, List<OrderMatchingResult.Control> results) {
        CoreGuards.rejectIf(
                requested == null || results == null || requested.size() != results.size(),
                "cancellation aggregation size mismatch");
        List<OrderCancelResult> cancellations = new ArrayList<>(requested.size());
        int successfulPrefix = 0;
        OrderMatchingResult.Control failure = null;
        for (int index = 0; index < results.size(); index++) {
            OrderMatchingResult.Control result =
                    java.util.Objects.requireNonNull(results.get(index), "cancellation result");
            cancellations.add(
                    new OrderCancelResult(requested.get(index).orderId(), result.accepted()));
            if (failure == null && result.accepted()) successfulPrefix++;
            else if (failure == null) failure = result;
        }
        boolean accepted = failure == null;
        return new OrderMatchingResult.Control(
                accepted,
                accepted ? "SUCCESS" : failure.resultCode(),
                cancellations,
                !accepted && successfulPrefix != 0,
                OrderMatchingResult.Control.concatenateEvents(results));
    }

    private OrderMatchingResult.Control cancelControlNative(
            long userId, long orderId, int symbolId) {
        var result = cancelNative(userId, orderId, symbolId);
        matcherEvidence.recordControlNative(
                topology.matcherShardId(result.symbol()), result.sequence());
        return OrderMatchingResult.Control.fromNative(result);
    }

    private exchange.core2.core.common.MatcherResult cancelNative(
            long userId, long orderId, int symbolId) {
        symbolId = ensureSymbol(symbolId);
        recordUser(userId);
        return engine(symbolId)
                .cancel(currentCommandScope().aeronTimestamp, orderId, symbolId, userId);
    }

    private exchange.core2.core.common.MatcherResult cancelNative(
            long userId,
            long orderId,
            String instrumentId,
            exchange.core2.core.common.MatcherResult target) {
        return cancelNative(userId, orderId, permanentInstrumentId(instrumentId), target);
    }

    private exchange.core2.core.common.MatcherResult cancelNative(
            long userId,
            long orderId,
            int symbolId,
            exchange.core2.core.common.MatcherResult target) {
        symbolId = ensureSymbol(symbolId);
        recordUser(userId);
        return engine(symbolId)
                .cancelInto(
                        target, currentCommandScope().aeronTimestamp, orderId, symbolId, userId);
    }

    public OrderMatchingResult.Control cancelControlOrders(
            long coreSequence,
            java.util.UUID commandId,
            long timestamp,
            List<CancellationOrder> orders) {
        validateCommandEvidence(coreSequence, commandId != null, 0, timestamp);
        java.util.Objects.requireNonNull(orders, "control cancellations");
        MatcherCommandScope scope = beginSynchronousCommand(timestamp);
        try {
            return bindControlEvidence(
                    coreSequence,
                    commandId,
                    matcherEvidence.nextSequence(-1),
                    cancelRoutedBatch(orders));
        } catch (RuntimeException failure) {
            throw poison(failure);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public OrderMatchingResult.Control cancelControlOrder(
            long timestamp, long userId, long orderId, int symbolId) {
        CoreGuards.rejectIf(
                timestamp < 0 || userId <= 0 || orderId <= 0, "invalid control cancellation");
        MatcherCommandScope scope = beginSynchronousCommand(timestamp);
        try {
            return cancelControlNative(userId, orderId, symbolId);
        } catch (RuntimeException failure) {
            throw poison(failure);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public OrderMatchingResult.Control completeControlCancellations(
            long coreSequence,
            java.util.UUID commandId,
            long timestamp,
            List<CancellationOrder> orders,
            List<OrderMatchingResult.Control> results) {
        validateCommandEvidence(coreSequence, commandId != null, 0, timestamp);
        return bindControlEvidence(
                coreSequence,
                commandId,
                matcherEvidence.nextSequence(-1),
                aggregateRoutedCancellationResults(orders, results));
    }

    public MatcherShardSnapshot captureShardSnapshot(
            int shardId,
            long snapshotId,
            long coreSequence,
            Iterable<CoreOrderState> activeOrders) {
        return snapshotSupport.captureShardSnapshot(
                shardId, snapshotId, coreSequence, activeOrders);
    }

    public OrderBookSnapshot finishShardedSnapshot(
            long snapshotId,
            long coreSequence,
            long businessStateHash,
            TradingCoreState state,
            List<MatcherShardSnapshot> shardSnapshots) {
        return snapshotSupport.finishShardedSnapshot(
                snapshotId, coreSequence, businessStateHash, state, shardSnapshots);
    }

    public void discardSnapshot(long snapshotId) {
        serializationProcessor.removeSnapshot(snapshotId);
    }

    public List<CoreBookLevelView> orderBookLevels(String requestedSymbol, int depth) {
        return snapshotSupport.orderBookLevels(requestedSymbol, depth);
    }

    public OrderBookDepthSnapshot orderBookBootstrapShard(int shardId, int depth) {
        return snapshotSupport.orderBookBootstrapShard(shardId, depth);
    }

    public OrderBookDepthSnapshot mergeBookBootstrapShards(List<OrderBookDepthSnapshot> shards) {
        return snapshotSupport.mergeBookBootstrapShards(shards);
    }

    private void start() {
        start(null);
    }

    private void start(OrderBookSnapshot snapshot) {
        engines = new SynchronousMatchingEngine[topology.matchingEngineCount()];
        for (int shardId = 0; shardId < engines.length; shardId++) startShard(shardId, snapshot);
        activatedShardCount.set(engines.length);
    }

    private void startShard(int shardId, OrderBookSnapshot snapshot) {
        shardThreads[shardId] = Thread.currentThread();
        InitialStateConfiguration initialState =
                snapshot == null
                        ? InitialStateConfiguration.cleanStart("aeron-authoritative-book")
                        : InitialStateConfiguration.fromSnapshotOnly(
                                "aeron-authoritative-book", snapshot.snapshotId(), 0);
        ExchangeConfiguration configuration =
                ExchangeConfiguration.defaultBuilder()
                        .ordersProcessingCfg(
                                OrdersProcessingConfiguration.builder()
                                        .riskProcessingMode(
                                                OrdersProcessingConfiguration.RiskProcessingMode
                                                        .MATCHING_ONLY)
                                        .marginTradingMode(
                                                OrdersProcessingConfiguration.MarginTradingMode
                                                        .MARGIN_TRADING_DISABLED)
                                        .build())
                        .performanceCfg(
                                PerformanceConfiguration.latencyPerformanceBuilder()
                                        .matchingEnginesNum(1)
                                        .riskEnginesNum(0)
                                        .directMatchingOnlyPipeline(true)
                                        .msgsInGroupLimit(startupConfiguration.matcherGroupSize())
                                        .maxGroupDurationNs(
                                                startupConfiguration.matcherGroupNanos())
                                        .waitStrategy(CoreWaitStrategy.BLOCKING)
                                        .build())
                        .initStateCfg(initialState)
                        .serializationCfg(
                                SerializationConfiguration.builder()
                                        .enableJournaling(false)
                                        .serializationProcessorFactory(ignored ->
                                                new ShardSerializationProcessor(
                                                        serializationProcessor, shardId))
                                        .build())
                        .build();
        engines[shardId] = new SynchronousMatchingEngine(configuration);
    }

    public int matcherShardId(String instrumentId) {
        CoreGuards.rejectIf(CoreGuards.isBlank(instrumentId), "matcher instrumentId is required");
        return topology.matcherShardId(reserveSymbolId(instrumentId));
    }

    private int ensureSymbol(String instrumentId) {
        return ensureSymbol(permanentInstrumentId(instrumentId));
    }

    private int ensureSymbol(int symbolId) {
        CoreGuards.rejectIf(symbolId <= 0, "positive instrumentId is required");
        var registeredSymbols = currentCommandScope().registeredSymbols;
        if (registeredSymbols.contains(symbolId)) return symbolId;
        String instrumentId = Integer.toString(symbolId);
        registerSymbolId(instrumentId);
        CoreSymbolSpecification specification =
                CoreSymbolSpecification.builder()
                        .symbolId(symbolId)
                        .type(SymbolType.CURRENCY_EXCHANGE_PAIR)
                        .baseCurrency(stableId("BASE:" + instrumentId))
                        .quoteCurrency(stableId("QUOTE:" + instrumentId))
                        .baseScaleK(1)
                        .quoteScaleK(1)
                        .makerFee(0)
                        .takerFee(0)
                        .marginBuy(0)
                        .marginSell(0)
                        .build();
        CommandResultCode result = engine(symbolId).registerSymbol(specification);
        if (result != CommandResultCode.SUCCESS
                && result != CommandResultCode.SYMBOL_MGMT_SYMBOL_ALREADY_EXISTS)
            throw new IllegalStateException(
                    "failed to add exchange-core instrumentId " + instrumentId + ": " + result);
        registeredSymbols.add(symbolId);
        return symbolId;
    }

    private int permanentInstrumentId(String instrumentId) {
        return com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
    }

    private int reserveSymbolId(String instrumentId) {
        Integer existing = symbols.get(instrumentId);
        return existing != null ? existing : registerSymbolId(instrumentId);
    }

    private int registerSymbolId(String instrumentId) {
        Integer existing = symbols.get(instrumentId);
        if (existing != null) return existing;
        int symbolId = permanentInstrumentId(instrumentId);
        String collision = symbolNames.putIfAbsent(symbolId, instrumentId);
        if (collision != null && !collision.equals(instrumentId))
            throw new IllegalStateException(
                    "stable matcher instrumentId id collision: " + instrumentId + '/' + collision);
        symbols.putIfAbsent(instrumentId, symbolId);
        return symbolId;
    }

    SynchronousMatchingEngine engine(int symbolId) {
        CoreGuards.rejectStateIf(engines == null, "matcher engines are not active");
        return engines[topology.matcherShardId(symbolId)];
    }

    private static int stableId(String value) {
        int hash = 0x811c9dc5;
        for (int index = 0; index < value.length(); index++) {
            hash ^= value.charAt(index);
            hash *= 0x01000193;
        }
        return hash & 0x7fffffff;
    }

    /** 一个分片已完成冷态快照或读取后的哈希结果，不携带模块字节。 */
    public record MatcherShardSnapshot(int shardId, int engineHash) {
        public MatcherShardSnapshot {
            CoreGuards.rejectIf(shardId < 0, "matcher shard id must be non-negative");
        }
    }

    private void stop() {
        if (engines != null) {
            RuntimeException failure = null;
            for (SynchronousMatchingEngine matcher : engines) {
                try {
                    if (matcherFailure.get() == null) matcher.stateHashReport();
                    matcher.close();
                } catch (RuntimeException closeFailure) {
                    if (failure == null) failure = closeFailure;
                    else failure.addSuppressed(closeFailure);
                }
            }
            engines = null;
            if (failure != null) throw failure;
        }
    }

    public void closeShard(int shardId) {
        SynchronousMatchingEngine[] active = engines;
        if (active == null) return;
        CoreGuards.rejectIf(
                shardId < 0 || shardId >= active.length,
                "matcher shard is outside configured topology");
        SynchronousMatchingEngine matcher = active[shardId];
        if (matcher == null) return;
        if (matcherFailure.get() == null) matcher.stateHashReport();
        matcher.close();
        active[shardId] = null;
    }

    @Override
    public void close() {
        stop();
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof java.util.concurrent.CompletionException
                        && failure.getCause() != null
                ? failure.getCause()
                : failure;
    }

    /** 按确定性顺序执行控制撤单需要的最小身份，不携带账户余额或撤单执行状态。 */
    public record CancellationOrder(long orderId, long userId, int symbolId) {
        public CancellationOrder(long orderId, long userId, String instrumentId) {
            this(
                    orderId,
                    userId,
                    com.surprising.product.api.utils.InstrumentIds.parse(instrumentId));
        }

        public CancellationOrder {
            CoreGuards.rejectIf(
                    orderId <= 0 || userId <= 0 || symbolId <= 0, "invalid cancellation order");
        }
    }
}
