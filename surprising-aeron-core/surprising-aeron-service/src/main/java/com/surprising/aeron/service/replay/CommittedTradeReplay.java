package com.surprising.aeron.service.replay;

import com.surprising.aeron.client.RealtimeOutbox;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.export.CoreExportModels.*;
import com.surprising.aeron.protocol.export.CoreExportModels.CommittedCommandResult.CancelBatchItem;
import com.surprising.aeron.protocol.export.CoreExportModels.CommittedDeliveryPage.DeliveryCashFlow;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.util.*;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 独立导出工作进程使用的确定性交易回放副本。 */
@Accessors(fluent = true, chain = false)
public final class CommittedTradeReplay implements AutoCloseable {
    private final TradingCore state;
    private final RealtimeOutbox outbox = new RealtimeOutbox(65536, 32 * 1024 * 1024);
    private final com.surprising.aeron.service.realtime.TradingRealtimeBoundary.StateCapture
            capture;
    private com.surprising.aeron.service.funding.FundingSettlementService.FundingResult
            fundingResult;
    @Getter private CommittedFundingPage fundingPage;
    @Getter private CommittedDeliveryPage deliveryPage;
    @Getter private CommittedCommandResult commandResult;
    @Getter private CommittedBalanceFlow balanceFlow;
    private final Map<Long, Long> algoByChild = new HashMap<>();
    @Getter private List<CoreAlgoOrderView> algoChanges = List.of();
    private final ArrayList<LiquidationChange> liquidationChanges = new ArrayList<>();

    public List<LiquidationChange> liquidationChanges() {
        return List.copyOf(liquidationChanges);
    }

    public CommittedTradeReplay(ProductLine product, byte[] snapshot) {
        this(
                product,
                snapshot,
                com.surprising.aeron.config.CoreRuntimeConfiguration.standalone()
                        .selfTradeAllowedUsers());
    }

    public CommittedTradeReplay(
            ProductLine product, byte[] snapshot, Set<Long> selfTradeAllowedUsers) {
        var config =
                com.surprising.aeron.config.CoreRuntimeConfiguration.standalone()
                        .withSelfTradeAllowedUsers(selfTradeAllowedUsers);
        state =
                snapshot == null
                        ? new TradingCore(product, config)
                        : TradingCore.fromSnapshot(product, snapshot, config);
        state.parkOnIdle(true);
        state.assertClusterCallbackComplete();
        capture = state.attachRealtime(outbox);
        capture.orderProjectionOnly(true);
        capture.liquidationObserver(liquidationChanges::add);
        state.observeReplayFundingPayments(result -> fundingResult = result);
        forEachRetainedAlgo(ignored -> {});
    }

    public List<RealtimeFrame> apply(byte[] bytes, long timestamp, long logPosition) {
        algoChanges = List.of();
        liquidationChanges.clear();
        fundingPage = null;
        deliveryPage = null;
        commandResult = null;
        balanceFlow = null;
        fundingResult = null;
        CoreMessage command = CoreMessageCodec.decode(bytes);
        CoreGuards.rejectIf(
                command.header().productLine() != state.productLine(),
                "cross-product replay message");
        if (command.header().kind() == WireMessageKind.QUERY) return List.of();
        var balanceTarget = balanceFlowTarget(command);
        var beforeBalance =
                balanceTarget == null
                        ? null
                        : balanceUnits(balanceTarget.userId(), balanceTarget.asset());
        var delivery = deliveryCommand(command);
        var deliveryBalances =
                delivery == null
                        ? List.<BeforeDeliveryBalance>of()
                        : deliveryBalances(delivery, timestamp, logPosition);
        long dropped = outbox.droppedBatches(), failures = capture.failures();
        capture.begin(logPosition, timestamp, 0, state.realtimeExportSequence());
        try {
            CoreResponse response = state.apply(command, timestamp, logPosition);
            long directDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (response == null
                    && state.directCommand.active()
                    && System.nanoTime() < directDeadline) {
                response = state.directCommand.poll();
                if (response == null) Thread.onSpinWait();
            }
            if (response == null && state.directCommand.active()) {
                throw new AssertionError(
                        "Direct command timed out in CommittedTradeReplay: "
                                + command.header().messageType());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            long idleNanos = 1_000L;
            while (state.pendingMatching().firstSequence() != 0) {
                if (Thread.currentThread().isInterrupted())
                    throw new IllegalStateException(
                            "committed replay interrupted; checkpoint must not advance");
                if (state.commits.commitReadyMatching(
                                64,
                                timestamp,
                                logPosition,
                                false,
                                (sequence, matchingResponse) -> {})
                        == 0) {
                    java.util.concurrent.locks.LockSupport.parkNanos(idleNanos);
                    idleNanos = Math.min(idleNanos * 2, 100_000L);
                } else idleNanos = 1_000L;
                CoreGuards.rejectStateIf(
                        System.nanoTime() > deadline, "committed replay matching timed out");
            }
            state.assertClusterCallbackComplete();
            if (command.header().userId() > 0 && !isRepeatOfFinishedCommand(response)) {
                var retained =
                        response != null
                                        && response.resultCode()
                                                == CoreResultCode.IDEMPOTENCY_CONFLICT
                                ? null
                                : state.commandResultLog().get(command.header().commandId());
                CoreGuards.rejectStateIf(
                        retained == null && response == null,
                        "committed replay has no command result");
                var status = retained == null ? response.commandStatus() : retained.status();
                var code = retained == null ? response.resultCode() : retained.resultCode();
                long applied =
                        retained == null
                                ? response.appliedCommandCount()
                                : retained.appliedCommandCount();
                CoreGuards.rejectStateIf(
                        code == CoreResultCode.MATCHING_PENDING,
                        "committed replay did not finish the trading command");
                String clientOrderId = null, instrumentId = null;
                if (command.header().messageType() == CoreMessageType.PLACE_ORDER
                        && code != CoreResultCode.IDEMPOTENCY_CONFLICT) {
                    try {
                        var order = TradingCommandCodec.decodePlaceOrder(command.payloadUnsafe());
                        clientOrderId = order.clientOrderId();
                        instrumentId = order.instrumentId();
                    } catch (IllegalArgumentException invalidCommand) {
                        // 畸形帧仍有明确的已提交拒绝结果，但不能提供可信的订单客户号或币对查询身份。
                        if (code != CoreResultCode.INVALID_COMMAND) throw invalidCommand;
                    }
                }
                List<CancelBatchItem> cancelResults = List.of();
                if (command.header().messageType() == CoreMessageType.CANCEL_ORDER_BATCH
                        && code != CoreResultCode.IDEMPOTENCY_CONFLICT) {
                    List<CancelOrderCommand> requested;
                    try {
                        requested =
                                TradingOrderBatchCodec.decodeCancelOrderBatch(
                                                command.payloadUnsafe())
                                        .orders();
                    } catch (IllegalArgumentException invalid) {
                        if (code != CoreResultCode.INVALID_COMMAND) throw invalid;
                        requested = List.of();
                    }
                    var items = new ArrayList<CancelBatchItem>(requested.size());
                    if (status == ResponseStatus.APPLIED && !requested.isEmpty()) {
                        var result =
                                TradingOrderBatchCodec.decodeResult(
                                        retained == null
                                                ? response.data()
                                                : retained.responseData());
                        CoreGuards.rejectStateIf(
                                result.items().size() != requested.size(),
                                "incomplete committed cancel batch");
                        for (var item : result.items()) {
                            long orderId = requested.get(item.index()).orderId();
                            CoreGuards.rejectStateIf(
                                    item.orderId() != orderId,
                                    "committed cancel batch identity mismatch");
                            items.add(
                                    new CancelBatchItem(
                                            item.index(),
                                            orderId,
                                            item.status() == ResponseStatus.APPLIED,
                                            item.resultCode().name()));
                        }
                    } else {
                        for (int i = 0; i < requested.size(); i++)
                            items.add(
                                    new CancelBatchItem(
                                            i, requested.get(i).orderId(), false, code.name()));
                    }
                    cancelResults = List.copyOf(items);
                }
                commandResult =
                        new CommittedCommandResult(
                                state.productLine(),
                                command.header().userId(),
                                command.header().commandId(),
                                command.header().messageType(),
                                clientOrderId,
                                instrumentId,
                                status,
                                code,
                                applied,
                                logPosition,
                                timestamp,
                                cancelResults);
            }
            if (balanceTarget != null
                    && commandResult != null
                    && commandResult.status() == ResponseStatus.APPLIED) {
                var afterBalance = balanceUnits(balanceTarget.userId(), balanceTarget.asset());
                var delta = afterBalance.subtract(beforeBalance);
                if (delta.signum() != 0
                        || command.header().messageType() == CoreMessageType.ADJUST_BALANCE
                                && response != null
                                && response.status() == ResponseStatus.APPLIED)
                    balanceFlow =
                            new CommittedBalanceFlow(
                                    state.productLine(),
                                    balanceTarget.userId(),
                                    command.header().commandId(),
                                    balanceTarget.asset(),
                                    delta.toString(),
                                    afterBalance.toString(),
                                    logPosition,
                                    timestamp,
                                    balanceTarget.transfer());
            }
            if (fundingResult != null) {
                CoreGuards.rejectStateIf(
                        response.commandStatus() != ResponseStatus.APPLIED,
                        "funding payments without an applied committed command");
                fundingPage =
                        new CommittedFundingPage(
                                state.productLine(),
                                logPosition,
                                timestamp,
                                TradingCommandCodec.decodeApplyFunding(command.payloadUnsafe()),
                                fundingResult.progress(),
                                response.resultCode().name(),
                                fundingResult.payments());
                fundingResult = null;
            }
            var retainedDelivery =
                    delivery == null
                            ? null
                            : state.commandResultLog().get(command.header().commandId());
            var deliveryStatus =
                    retainedDelivery == null ? response.commandStatus() : retainedDelivery.status();
            if (delivery != null && deliveryStatus == ResponseStatus.APPLIED) {
                var flows = new ArrayList<DeliveryCashFlow>();
                for (var before : deliveryBalances) {
                    long total = deliveryBalance(before.userId(), before.asset());
                    long amount = Math.subtractExact(total, before.totalUnits());
                    if (amount != 0)
                        flows.add(
                                new DeliveryCashFlow(
                                        before.userId(), before.asset(), amount, total));
                }
                if (!flows.isEmpty())
                    deliveryPage =
                            new CommittedDeliveryPage(
                                    state.productLine(), timestamp, delivery, flows);
            }
            capture.commit(state.realtimeExportSequence());
            if (outbox.droppedBatches() != dropped || capture.failures() != failures)
                throw new IllegalStateException(
                        "reliable replay event capture incomplete; checkpoint must not advance");
            var changes = new ArrayList<RealtimeFrame>();
            byte[] encoded;
            while ((encoded = outbox.poll()) != null) {
                var frame = RealtimeFrameCodec.decode(encoded);
                if (frame.kind() == RealtimeFrame.Kind.TRADE
                        || frame.kind() == RealtimeFrame.Kind.ORDER
                        || frame.kind() == RealtimeFrame.Kind.EXECUTION
                        || frame.kind() == RealtimeFrame.Kind.TRIGGER) changes.add(frame);
            }
            collectAlgoChanges(command, changes);
            return List.copyOf(changes);
        } finally {
            capture.abort();
        }
    }

    public long clusterTimestamp() {
        return state.currentClusterTimestamp();
    }

    public List<CoreTradeFeeObservation> retainedTradeFeeBaselines() {
        var accountBook = state.accountBook();
        var result = new ArrayList<CoreTradeFeeObservation>();
        for (var order : accountBook.ordersForSnapshot().values()) {
            result.add(
                    new CoreTradeFeeObservation(
                            order.orderId(),
                            order.userId(),
                            order.instrument().instrumentId(),
                            state.productLine() == ProductLine.SPOT
                                    ? order.instrument().quoteAsset()
                                    : order.instrument().settleAsset(),
                            order.cumulativeFeeUnits(),
                            order.clusterPosition(),
                            order.updatedAtEpochMillis()));
        }
        return List.copyOf(result);
    }

    public List<CoreTradeFeeObservation> tradeFeeObservations(List<RealtimeFrame> changes) {
        var latest = new LinkedHashMap<Long, CoreOrderStateView>();
        for (var frame : changes) {
            if (frame.kind() != RealtimeFrame.Kind.ORDER) continue;
            var order = CoreStateQueryCodec.decodeOrderState(frame.payload());
            if (order.executedQuantitySteps() == 0) continue;
            var prior = latest.get(order.orderId());
            if (prior == null || prior.revision() < order.revision())
                latest.put(order.orderId(), order);
        }
        var result = new ArrayList<CoreTradeFeeObservation>();
        for (var order : latest.values()) {
            var instrument = state.accountBook().instrument(order.instrumentId());
            CoreGuards.rejectStateIf(instrument == null, "committed fee instrument missing");
            result.add(
                    new CoreTradeFeeObservation(
                            order.orderId(),
                            order.userId(),
                            order.instrumentId(),
                            (state.productLine() == ProductLine.SPOT
                                    ? instrument.quoteAsset()
                                    : instrument.settleAsset()),
                            order.cumulativeFeeUnits(),
                            order.clusterPosition(),
                            order.updatedAtEpochMillis()));
        }
        return List.copyOf(result);
    }

    /**
     * 同一命令号再次提交且内容一致时，Core 回 DUPLICATE：命令不会再执行，原回执已是它唯一的终态记录。
     * 资金类命令（调账、划转）重复时回的应用计数是“此刻”的计数，和原回执不同，重复提交不能再生成一份新回执去覆盖或冲突原回执。
     * 来源序号过期（STALE_SOURCE_SEQUENCE）是对本次新命令号的拒绝，仍要产生自己的回执。
     */
    private static boolean isRepeatOfFinishedCommand(CoreResponse response) {
        return response != null
                && response.status() == ResponseStatus.DUPLICATE
                && response.resultCode() != CoreResultCode.STALE_SOURCE_SEQUENCE
                && response.resultCode() != CoreResultCode.MATCHING_PENDING;
    }

    private BalanceFlowTarget balanceFlowTarget(CoreMessage command) {
        long user = command.header().userId();
        if (user <= 0) return null;
        try {
            return switch (command.header().messageType()) {
                case ADJUST_BALANCE ->
                        new BalanceFlowTarget(
                                user,
                                com.surprising.aeron.model.CoreStateModels.AssetBalance
                                        .normalizeAsset(
                                                TradingCommandCodec.decodeBalanceAdjustment(
                                                                command.payloadUnsafe())
                                                        .asset()),
                                null);
                case TRANSFER_OUT, TRANSFER_IN -> {
                    var transfer = TradingCommandCodec.decodeTransferFunds(command.payloadUnsafe());
                    long owner =
                            command.header().messageType() == CoreMessageType.TRANSFER_OUT
                                    ? transfer.sourceUserId()
                                    : transfer.targetUserId();
                    yield owner == user
                            ? new BalanceFlowTarget(user, transfer.asset(), transfer)
                            : null;
                }
                default -> null;
            };
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private java.math.BigInteger balanceUnits(long user, String asset) {
        Integer id = state.identities().findAssetId(asset);
        if (id == null) return java.math.BigInteger.ZERO;
        var balance = state.accountBook().balance(user, id);
        return balance == null
                ? java.math.BigInteger.ZERO
                : java.math.BigInteger.valueOf(balance.availableUnits())
                        .add(java.math.BigInteger.valueOf(balance.lockedUnits()));
    }

    /** 本次余额或转账命令要比较的用户、资产与可空转账元数据，由辅助解析构造，不另存账户状态。 */
    private record BalanceFlowTarget(long userId, String asset, TransferFundsCommand transfer) {}

    public com.surprising.aeron.protocol.export.CoreExportModels.CommittedPortfolioSnapshot
            portfolioSnapshot(long asOf, long maximumMarkAgeMillis) {
        var pendingUsers = new HashSet<Long>();
        state.pendingTransfers()
                .values()
                .forEach(transfer -> {
                    pendingUsers.add(transfer.sourceUserId());
                    pendingUsers.add(transfer.targetUserId());
                });
        return CommittedPortfolioSnapshotCapture.capture(
                state.tradingState(),
                state.currentClusterTimestamp(),
                asOf,
                maximumMarkAgeMillis,
                pendingUsers);
    }

    public void forEachRetainedAlgo(java.util.function.Consumer<CoreAlgoOrderView> consumer) {
        state.algoOrderIndex()
                .forEachRoute(route -> {
                    var value = readAlgo(route.userId(), route.algoOrderId());
                    CoreGuards.rejectStateIf(value == null, "retained algo route has no state");
                    routeAlgoChildren(value);
                    consumer.accept(value);
                });
    }

    private CoreAlgoOrderView readAlgo(long userId, long algoId) {
        var response =
                replayQuery(
                        CoreMessageType.ALGO_ORDER_QUERY,
                        userId,
                        CoreAlgoOrderCodec.encodeQuery(userId, algoId, "", 0, 1),
                        state.currentClusterTimestamp(),
                        1);
        CoreGuards.rejectStateIf(
                response.status() != ResponseStatus.OK, "committed algo query failed");
        return CoreAlgoOrderCodec.decodeList(response.data()).stream().findFirst().orElse(null);
    }

    private void routeAlgoChildren(CoreAlgoOrderView value) {
        for (long child : value.childOrderIds()) {
            if (value.statusCode() <= 2) algoByChild.put(child, value.algoOrderId());
            else algoByChild.remove(child);
        }
    }

    private void collectAlgoChanges(CoreMessage command, List<RealtimeFrame> changes) {
        var dirty = new LinkedHashMap<Long, Long>();
        if (command.header().messageType() == CoreMessageType.UPSERT_ALGO_ORDER
                && commandResult != null
                && commandResult.status() == ResponseStatus.APPLIED) {
            var submitted = CoreAlgoOrderCodec.decodeCommand(command.payloadUnsafe());
            dirty.put(submitted.algoOrderId(), command.header().userId());
        }
        String client = commandResult == null ? null : commandResult.clientOrderId();
        if (client != null
                && client.startsWith("algo-")
                && commandResult.status() == ResponseStatus.APPLIED
                && changes.stream()
                        .anyMatch(frame -> {
                            if (frame.kind() != RealtimeFrame.Kind.ORDER
                                    || frame.userId() != commandResult.userId()) return false;
                            var child = CoreStateQueryCodec.decodeOrderState(frame.payload());
                            return client.equals(child.clientOrderId())
                                    && !"OPEN".equals(child.status());
                        })) {
            int separator = client.lastIndexOf('-');
            if (separator > 5)
                try {
                    long id = Long.parseLong(client.substring(5, separator));
                    var route = state.algoOrderIndex().value(id);
                    if (route != null && route.userId() == commandResult.userId())
                        dirty.put(id, route.userId());
                } catch (NumberFormatException malformed) {
                }
        }
        for (var frame : changes) {
            if (frame.kind() != RealtimeFrame.Kind.ORDER) continue;
            long orderId = Long.parseLong(frame.entityId());
            Long parent = algoByChild.get(orderId);
            if (parent != null) dirty.put(parent, frame.userId());
        }
        if (dirty.isEmpty()) return;
        var values = new ArrayList<CoreAlgoOrderView>(dirty.size());
        dirty.forEach((id, user) -> {
            var value = readAlgo(user, id);
            if (value != null) {
                routeAlgoChildren(value);
                values.add(value);
            }
        });
        algoChanges = List.copyOf(values);
    }

    public List<CoreTriggerOrderStateView> retainedTriggersBefore(long before, int limit) {
        CoreGuards.rejectIf(
                before < 0 || limit < 1 || limit > 512, "invalid retained trigger page");
        long now = System.currentTimeMillis();
        return CoreTriggerOrderCodec.decodeList(
                replayQuery(
                                CoreMessageType.TRIGGER_ORDER_QUERY,
                                0,
                                CoreTriggerOrderCodec.encodeQuery(
                                        new CoreTriggerOrderQuery(0, "", before, limit)),
                                now,
                                1)
                        .data());
    }

    private SettleInstrumentCommand deliveryCommand(CoreMessage message) {
        if (!state.productLine().isDeliveryProduct()
                || message.header().messageType() != CoreMessageType.SETTLE_INSTRUMENT) return null;
        try {
            return TradingCommandCodec.decodeSettleInstrument(message.payloadUnsafe());
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private List<BeforeDeliveryBalance> deliveryBalances(
            SettleInstrumentCommand command, long timestamp, long position) {
        var accountBook = state.accountBook();
        var instrument = accountBook.instrument(command.instrumentId());
        if (instrument == null) return List.of();
        var balances = new ArrayList<BeforeDeliveryBalance>();
        long cursor = command.cursorUserId();
        while (balances.size() < command.maxUsers()) {
            var page =
                    CoreMaintenanceCodec.decodePage(
                            replayQuery(
                                            CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY,
                                            0,
                                            CoreMaintenanceCodec.encodeQuery(
                                                    new CoreMaintenanceCodec.Query(
                                                            command.instrumentId(),
                                                            cursor,
                                                            Math.min(
                                                                    32,
                                                                    command.maxUsers()
                                                                            - balances.size()))),
                                            timestamp,
                                            position)
                                    .data());
            for (long user : page.userIds()) {
                CoreGuards.rejectStateIf(
                        user <= cursor, "nonadvancing committed delivery user page");
                balances.add(
                        new BeforeDeliveryBalance(
                                user,
                                instrument.settleAsset(),
                                deliveryBalance(user, instrument.settleAsset())));
                cursor = user;
            }
            if (!page.hasMore()) break;
            CoreGuards.rejectStateIf(
                    page.userIds().isEmpty(), "empty committed delivery user cursor");
        }
        return List.copyOf(balances);
    }

    private long deliveryBalance(long user, String asset) {
        var accountBook = state.accountBook();
        Integer assetId = state.identities().findAssetId(asset);
        CoreGuards.rejectStateIf(
                accountBook.productLine() != state.productLine() || accountBook.user(user) == null,
                "committed delivery account identity mismatch");
        var balance = assetId == null ? null : accountBook.balance(user, assetId);
        CoreGuards.rejectStateIf(balance == null, "delivery position has no settlement balance");
        return Math.addExact(balance.availableUnits(), balance.lockedUnits());
    }

    private CoreResponse replayQuery(
            CoreMessageType type, long user, byte[] payload, long timestamp, long position) {
        var request =
                new CoreMessage(
                        CoreMessageHeader.query(
                                type,
                                UUID.randomUUID(),
                                state.productLine(),
                                CommandSource.OPERATIONS,
                                0,
                                timestamp,
                                user,
                                timestamp,
                                timestamp),
                        payload);
        var response = state.apply(request, timestamp, position);
        if (response.resultCode() == CoreResultCode.MATCHING_PENDING) {
            var id = request.header().commandId();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((response = state.bookQueries.takeQueryResult(id)) == null) {
                state.assertHealthy();
                if (System.nanoTime() >= deadline)
                    throw new IllegalStateException(
                            "committed delivery read timeout; checkpoint must not advance");
                java.util.concurrent.locks.LockSupport.parkNanos(1_000L);
            }
        }
        if (response.status() != ResponseStatus.OK)
            throw new IllegalStateException(
                    "committed delivery read failed: " + response.resultCode());
        state.assertClusterCallbackComplete();
        return response;
    }

    /** 本页交割执行前保存的用户、结算资产与总额三个标量，供同页完成后计算差额。 */
    private record BeforeDeliveryBalance(long userId, String asset, long totalUnits) {}

    public long exportSequence() {
        return state.realtimeExportSequence();
    }

    public CommittedTradingActivity currentTradingActivity(long now) {
        state.assertClusterCallbackComplete();
        return com.surprising.aeron.service.query.CommittedTradingActivityCapture.capture(
                state.accountBook(), state.identities(), now);
    }

    public byte[] snapshot() {
        state.assertClusterCallbackComplete();
        return state.snapshot();
    }

    public long businessHash() {
        return state.stateHash();
    }

    @Override
    public void close() {
        state.close();
    }
}
