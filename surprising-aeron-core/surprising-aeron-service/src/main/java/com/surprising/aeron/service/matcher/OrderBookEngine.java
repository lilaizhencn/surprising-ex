package com.surprising.aeron.service.matcher;

import com.surprising.aeron.config.*;
import com.surprising.aeron.exception.FatalMatchingDivergenceException;
import com.surprising.aeron.model.CoreOrderState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.product.api.ProductLine;
import exchange.core2.collections.objpool.ObjectsPool;
import exchange.core2.core.common.*;
import exchange.core2.core.common.cmd.CommandResultCode;
import exchange.core2.core.common.cmd.OrderCommand;
import exchange.core2.core.common.cmd.OrderCommandType;
import exchange.core2.core.common.config.*;
import exchange.core2.core.orderbook.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** Owner 同步执行撮合。每个合约独立维护价格和时间优先的订单簿。 */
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

    final IntObjectHashMap<IOrderBook> books = new IntObjectHashMap<>();
    ObjectsPool pool;
    long nativeSequence;
    private final OrderCommand command = new OrderCommand();
    private final L2MarketData top = new L2MarketData(1, 1);
    final Map<String, Integer> symbols = new ConcurrentHashMap<>();

    @Accessors(fluent = true, chain = false)
    @Getter
    private final CoreCapacities topology;

    private final AtomicReference<Throwable> matcherFailure = new AtomicReference<>();
    final MatcherEvidenceLedger matcherEvidence;
    private final OrderBookSnapshotSupport snapshotSupport = new OrderBookSnapshotSupport(this);
    private Runnable deferredActivation;
    private volatile boolean activationComplete;

    /** 当前 Matcher 写者独占的命令作用域：保存本次业务时间、嵌套标记、用户集合，并复用临时前缀结果槽。不是跨线程共享的订单状态。 */
    private static final class MatcherCommandScope {
        long aeronTimestamp;
        boolean active;
        final LongHashSet users = new LongHashSet();
        final MatcherResult prefixResult = MatcherResult.commandSlot();
    }

    private final MatcherCommandScope matcherScope = new MatcherCommandScope();
    private Thread matcherThread;

    void requireOwner() {
        CoreGuards.rejectStateIf(pool == null, "matcher is not active");
        CoreGuards.rejectStateIf(
                Thread.currentThread() != matcherThread,
                "matcher command must run on its owning thread");
    }

    Set<Long> snapshotUsers() {
        Set<Long> snapshot = new TreeSet<>();
        matcherScope.users.forEach((long userId) -> snapshot.add(userId));
        return snapshot;
    }

    public OrderBookEngine() {
        this(true);
    }

    public OrderBookEngine(boolean startImmediately) {
        this(CoreConfiguration.standaloneCapacities(), startImmediately);
    }

    public OrderBookEngine(CoreCapacities topology, boolean startImmediately) {
        this.topology = java.util.Objects.requireNonNull(topology, "topology");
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
        CoreGuards.rejectIf(
                snapshot == null || activeOrders == null, "matcher snapshot is required");
        try {
            CoreGuards.rejectStateIf(state == null, "Core snapshot state is missing");
            snapshot.verifyCoreManifest(
                    state.productLine(), coreSequence, expectedCoreBusinessStateHash);
            this.topology = snapshot.topology();
            this.matcherEvidence =
                    new MatcherEvidenceLedger(topology, 0, snapshot.matcherShardProgress());
            nativeSequence = snapshot.matcherSequence();
            symbols.putAll(snapshot.symbols());
            snapshot.users().forEach(matcherScope.users::add);
            List<CoreOrderState> restoredOrders = new ArrayList<>();
            activeOrders.forEach(restoredOrders::add);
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

    public void activateOnOwnerThread() {
        activate();
        requireOwner();
    }

    private void activateRestoredMatcher(
            Iterable<CoreOrderState> activeOrders, long coreSequence, OrderBookSnapshot snapshot) {
        start();
        snapshotSupport.restore(snapshot);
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

    private MatcherResult placeNative(
            long userId,
            com.surprising.aeron.service.order.ResolvedPlaceOrder command,
            MatcherResult target) {
        return submitOrder(
                userId,
                command.orderId(),
                command.instrument().instrumentIdValue(),
                command.side(),
                command.orderType(),
                command.timeInForce(),
                command.matchingPriceTicks(),
                command.quantitySteps(),
                command.instrument().contractType().productLine(),
                target);
    }

    private MatcherResult placeNativeAdmitted(
            long userId, com.surprising.aeron.service.order.Order command, MatcherResult target) {
        return submitOrder(
                userId,
                command.orderId(),
                command.instrument().instrumentIdValue(),
                command.side(),
                command.orderType(),
                command.timeInForce(),
                command.matchingPriceTicks(),
                command.remainingQuantitySteps(),
                command.productLine(),
                target);
    }

    private MatcherResult submitOrder(
            long userId,
            long orderId,
            int symbolId,
            CoreOrderSide side,
            CoreOrderType type,
            CoreTimeInForce tif,
            long bound,
            long quantity,
            ProductLine product,
            MatcherResult target) {
        IOrderBook book = prepareCommand(userId, orderId, symbolId, OrderCommandType.PLACE_ORDER);
        command.price = protectedMarketPrice(book, side, type, bound, slippagePpm(product));
        command.reserveBidPrice = bound;
        command.size = quantity;
        command.action = side == CoreOrderSide.BUY ? OrderAction.BID : OrderAction.ASK;
        command.orderType = orderType(type, tif);
        // 预撤单和改单撤旧已完成。检查最优对手价和挂单在同一 Owner 命令内完成。
        if (tif == CoreTimeInForce.GTX && type != CoreOrderType.MARKET) {
            if (side == CoreOrderSide.BUY) {
                book.fillAsks(1, top);
                if (top.askSize > 0 && command.price >= top.askPrices[0])
                    return target.rejectPostOnly(nativeSequence, command);
            } else {
                book.fillBids(1, top);
                if (top.bidSize > 0 && command.price <= top.bidPrices[0])
                    return target.rejectPostOnly(nativeSequence, command);
            }
        }
        return execute(book, target);
    }

    private IOrderBook prepareCommand(
            long userId, long orderId, int symbolId, OrderCommandType type) {
        var book = ensureSymbol(symbolId);
        matcherScope.users.add(userId);
        nativeSequence = Math.incrementExact(nativeSequence);
        command.command = type;
        command.timestamp = matcherScope.aeronTimestamp;
        command.orderIdLo = orderId;
        command.symbol = symbolId;
        command.uidLo = userId;
        command.price = command.reserveBidPrice = command.size = 0;
        command.action = null;
        command.orderType = null;
        command.resultCode = CommandResultCode.VALID_FOR_MATCHING_ENGINE;
        return book;
    }

    private MatcherResult execute(IOrderBook book, MatcherResult target) {
        Objects.requireNonNull(target);
        try {
            return target.capture(
                    nativeSequence, command, IOrderBook.processCommand(book, command));
        } finally {
            command.matcherEvent = null;
        }
    }

    public MatcherResult placeAdmittedDirect(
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

    public MatcherResult placeDirect(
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

    public MatcherResult cancelDirect(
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

    public MatcherResult replaceDirect(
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
            MatcherResult cancellation =
                    cancelNative(
                            userId,
                            originalOrderId,
                            symbolId,
                            target.replacementCancellationSlot());
            MatcherResult result =
                    cancellation.accepted()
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

    public MatcherResult placeDirectBatchItem(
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
            MatcherResult result = placeNative(userId, command, target.nativeResultSlot(index));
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

    public MatcherResult cancelDirectBatchItem(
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
            MatcherResult result =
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

    private MatcherResult publishNativeMatcherResult(
            int shardId,
            long coreSequence,
            long commandIdMsb,
            long commandIdLsb,
            long orderId,
            MatcherResult result,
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

    public MatcherResult cancelDirectPrefix(
            long aeronTimestamp, long userId, long orderId, int symbolId) {
        CoreGuards.rejectIf(symbolId <= 0, "invalid direct matcher cancellation prefix");
        MatcherCommandScope scope = beginSynchronousCommand(aeronTimestamp);
        try {
            return cancelNative(userId, orderId, symbolId, scope.prefixResult);
        } finally {
            endSynchronousCommand(scope);
        }
    }

    public MatcherResult publishDirectPrefixFailure(
            int shardId,
            long coreSequence,
            java.util.UUID commandId,
            long logicalOrderId,
            MatcherResult result,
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
            failure.nativeResultCode = result.codeName();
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
            ensureSymbol(permanentInstrumentId(instrumentId));
        }
        requireOwner();
        matcherScope.users.add(userId);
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
        requireOwner();
        MatcherCommandScope scope = matcherScope;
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
            IOrderBook book,
            CoreOrderSide side,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType type,
            long originalBound,
            long slippagePpm) {
        if (type != com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType.MARKET
                || slippagePpm == 0) return originalBound;
        boolean buy = side == CoreOrderSide.BUY;
        if (buy) book.fillAsks(1, top);
        else book.fillBids(1, top);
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
            case GTC, GTX -> OrderType.GTC;
        };
    }

    private OrderMatchingResult.Control cancelRoutedBatch(List<CancellationOrder> orders) {
        int size = orders.size();
        if (size > 1_024)
            return new OrderMatchingResult.Control(false, "LIFECYCLE_BATCH_TOO_LARGE");
        List<OrderCancelResult> cancellations = new ArrayList<>(size);
        List<MatcherResult.MatcherEvent> events = new ArrayList<>(size);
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
                boolean accepted = result.accepted();
                cancellations.add(new OrderCancelResult(order.orderId(), accepted));
                OrderMatchingResult.Control.appendEvents(events, result.events());
                if (accepted) successfulPrefix++;
                else failureCode = result.codeName();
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

    private MatcherResult cancelNative(long userId, long orderId, int symbolId) {
        return cancelNative(userId, orderId, symbolId, MatcherResult.commandSlot());
    }

    private MatcherResult cancelNative(
            long userId, long orderId, String instrumentId, MatcherResult target) {
        return cancelNative(userId, orderId, permanentInstrumentId(instrumentId), target);
    }

    private MatcherResult cancelNative(
            long userId, long orderId, int symbolId, MatcherResult target) {
        return execute(
                prepareCommand(userId, orderId, symbolId, OrderCommandType.CANCEL_ORDER), target);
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

    public OrderBookSnapshot captureSnapshot(
            long snapshotId,
            long coreSequence,
            long businessStateHash,
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders) {
        return snapshotSupport.captureSnapshot(
                snapshotId, coreSequence, businessStateHash, state, activeOrders);
    }

    public List<CoreBookLevelView> orderBookLevels(String requestedSymbol, int depth) {
        return snapshotSupport.orderBookLevels(requestedSymbol, depth);
    }

    public OrderBookDepthSnapshot orderBookBootstrap(int depth) {
        return snapshotSupport.orderBookBootstrap(depth);
    }

    private void start() {
        matcherThread = Thread.currentThread();
        pool =
                new ObjectsPool(
                        Map.of(
                                ObjectsPool.DIRECT_ORDER,
                                65536,
                                ObjectsPool.DIRECT_BUCKET,
                                16384,
                                ObjectsPool.ART_NODE_4,
                                8192,
                                ObjectsPool.ART_NODE_16,
                                4096,
                                ObjectsPool.ART_NODE_48,
                                2048,
                                ObjectsPool.ART_NODE_256,
                                1024));
    }

    public int matcherShardId(String instrumentId) {
        CoreGuards.rejectIf(CoreGuards.isBlank(instrumentId), "matcher instrumentId is required");
        return topology.matcherShardId(registerSymbolId(instrumentId));
    }

    private IOrderBook ensureSymbol(int symbolId) {
        requireOwner();
        var book = books.get(symbolId);
        if (book != null) return book;
        CoreGuards.rejectIf(symbolId <= 0, "positive instrumentId is required");
        registerSymbolId(Integer.toString(symbolId));
        book =
                new OrderBookDirectImpl(
                        specification(symbolId),
                        pool,
                        OrderBookEventsHelper.NON_POOLED_EVENTS_HELPER,
                        LoggingConfiguration.DEFAULT);
        books.put(symbolId, book);
        return book;
    }

    static CoreSymbolSpecification specification(int symbolId) {
        String instrumentId = Integer.toString(symbolId);
        return CoreSymbolSpecification.builder()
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
    }

    private int permanentInstrumentId(String instrumentId) {
        return com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
    }

    private int registerSymbolId(String instrumentId) {
        Integer existing = symbols.get(instrumentId);
        if (existing != null) return existing;
        int symbolId = permanentInstrumentId(instrumentId);
        symbols.putIfAbsent(instrumentId, symbolId);
        return symbolId;
    }

    private static int stableId(String value) {
        int hash = 0x811c9dc5;
        for (int index = 0; index < value.length(); index++) {
            hash ^= value.charAt(index);
            hash *= 0x01000193;
        }
        return hash & 0x7fffffff;
    }

    private void stop() {
        books.clear();
        pool = null;
        matcherThread = null;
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
