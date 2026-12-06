package com.surprising.aeron.service.query;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.matcher.OrderBookDepthSnapshot;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.result.CommandResultLog;
import com.surprising.aeron.service.treasury.SystemFunds;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;

/**
 * 核心内部查询的异步编排入口。Owner 解析条件并登记编号，账户 Lane、Matcher 或系统账本在各自所有权内读取。结果回到这里供 Owner 消费，不能为查询复制一份在线权威账户。参数
 * owner：所属交易运行时，提供查询投递、路由、身份和提交水位入口。
 */
@RequiredArgsConstructor
public final class CoreQueryService {
    final TradingCore owner;
    private final Map<UUID, CompletableFuture<QueryResult>> pendingQueries =
            new java.util.HashMap<>();
    final LinkedHashMap<String, BookBootstrapSession> bookBootstrapSessions = new LinkedHashMap<>();

    public static boolean accountQuery(CoreMessageType type) {
        return type == CoreMessageType.USER_STATE_QUERY
                || type == CoreMessageType.USER_STATE_HASH_QUERY
                || type == CoreMessageType.ORDER_STATE_QUERY
                || type == CoreMessageType.ORDER_STATE_HASH_QUERY
                || type == CoreMessageType.CLIENT_ORDER_STATE_QUERY
                || type == CoreMessageType.USER_OPEN_ORDERS_QUERY
                || type == CoreMessageType.ALGO_ORDER_QUERY;
    }

    public static boolean riskAccountQuery(CoreMessageType type) {
        return type == CoreMessageType.RISK_STATE_QUERY
                || type == CoreMessageType.ADL_CANDIDATE_QUERY;
    }

    public CoreResponse routeQuery(CoreMessage message, long clusterTimestamp) {
        CoreMessageType type = message.header().messageType();
        if (type == CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY) {
            try {
                var query = CoreMaintenanceCodec.decodeQuery(message.payloadUnsafe());
                var instrument = owner.accountBook().instrument(query.instrumentId());
                if (instrument == null) return owner.rejected(CoreResultCode.ENTITY_NOT_FOUND);
                return queryLedger(type, query, instrument.maintenance());
            } catch (IllegalArgumentException | java.nio.BufferUnderflowException exception) {
                return owner.rejected(CoreResultCode.INVALID_COMMAND);
            }
        }
        if (message.header().kind() != WireMessageKind.QUERY) return null;
        try {
            return switch (type) {
                case USER_STATE_QUERY,
                        USER_STATE_HASH_QUERY,
                        ORDER_STATE_QUERY,
                        ORDER_STATE_HASH_QUERY,
                        CLIENT_ORDER_STATE_QUERY,
                        USER_OPEN_ORDERS_QUERY,
                        ALGO_ORDER_QUERY ->
                        beginAccountQuery(message);
                case STATE_HASH_QUERY, BUSINESS_STATE_HASH_QUERY ->
                        new CoreResponse(
                                ResponseStatus.OK,
                                owner.appliedCommandCount(),
                                CoreStateQueryCodec.encodeStateHash(owner.stateHash()));
                case LANE_METRICS_QUERY ->
                        message.payloadLength() != 0
                                ? owner.rejected(CoreResultCode.INVALID_COMMAND)
                                : new CoreResponse(
                                        ResponseStatus.OK,
                                        owner.appliedCommandCount(),
                                        owner.encodeLaneMetrics());
                case COMMAND_RESULT_QUERY -> {
                    UUID commandId =
                            CoreStateQueryCodec.decodeCommandResultQuery(message.payloadUnsafe());
                    CommandResultLog.StoredResult result = owner.commandResultLog().get(commandId);
                    if (result == null) {
                        yield new CoreResponse(
                                ResponseStatus.REJECTED,
                                ResponseStatus.REJECTED,
                                CoreResultCode.RESULT_UNKNOWN_OUTSIDE_RETENTION,
                                owner.appliedCommandCount(),
                                TradingCore.EMPTY_RESPONSE_DATA);
                    }
                    owner.responseSlotPool().retain(result.responseDataUnsafe());
                    yield CoreResponse.owned(
                            ResponseStatus.OK,
                            result.status(),
                            result.resultCode(),
                            result.appliedCommandCount(),
                            result.responseDataUnsafe(),
                            result.responseDataOffsetUnsafe(),
                            result.responseDataLength());
                }
                case TRIGGER_ORDER_QUERY, USER_OPEN_TRIGGER_ORDERS_QUERY ->
                        beginTriggerQuery(message);
                case BOOK_STATE_QUERY -> beginBookQuery(message);
                case ORDER_BOOK_BOOTSTRAP_QUERY -> beginBookBootstrapQuery(message);
                case TREASURY_STATE_QUERY ->
                        queryLedger(CoreMessageType.TREASURY_STATE_QUERY, null, null);
                case FUNDING_PROGRESS_QUERY -> {
                    String instrumentId =
                            CoreStateQueryCodec.decodeFundingProgressQuery(message.payloadUnsafe());
                    var view =
                            OperationalQueries.fundingProgress(
                                    owner.accountBook(), owner.identities(), instrumentId);
                    yield new CoreResponse(
                            ResponseStatus.OK,
                            owner.appliedCommandCount(),
                            CoreFundingProgressCodec.encode(view));
                }
                case SETTLEMENT_PROGRESS_QUERY -> {
                    String instrumentId =
                            CoreStateQueryCodec.decodeSettlementProgressQuery(
                                    message.payloadUnsafe());
                    var view =
                            OperationalQueries.settlementProgress(
                                    owner.accountBook(), owner.identities(), instrumentId);
                    yield new CoreResponse(
                            ResponseStatus.OK,
                            owner.appliedCommandCount(),
                            CoreSettlementProgressCodec.encode(view));
                }
                case RISK_STATE_QUERY, ADL_CANDIDATE_QUERY -> beginRiskAccountQuery(message);
                case RISK_SCAN_CONTROL_QUERY ->
                        message.payloadLength() != 0
                                ? owner.rejected(CoreResultCode.INVALID_COMMAND)
                                : new CoreResponse(
                                        ResponseStatus.OK,
                                        owner.appliedCommandCount(),
                                        CoreRiskScanControlCodec.encodeView(
                                                owner.accountBook().riskScanControl()));
                case OPEN_INTEREST_QUERY -> queryLedger(type, null, null);
                case CANCEL_ALL_AFTER_QUERY -> {
                    var query = CoreCancelAllAfterCodec.decodeQuery(message.payloadUnsafe());
                    var keys =
                            owner.bizIndex()
                                    .timers()
                                    .query(
                                            query.userId(),
                                            query.symbolScope(),
                                            query.dueAtEpochMillis(),
                                            query.limit(),
                                            owner.accountBook()::cancelAllAfterTimer);
                    var values = OperationalQueries.cancelAllAfter(owner.accountBook(), keys);
                    yield new CoreResponse(
                            ResponseStatus.OK,
                            owner.appliedCommandCount(),
                            CoreCancelAllAfterCodec.encodeList(values));
                }
                case LIQUIDATION_WORK_QUERY -> {
                    var query = CoreLiquidationWorkCodec.decodeQuery(message.payloadUnsafe());
                    if (query.productLine() != owner.productLine())
                        yield owner.rejected(CoreResultCode.PRODUCT_LINE_MISMATCH);
                    yield beginLiquidationWorkQuery(message, query);
                }
                case ORDER_PREFLIGHT_QUERY -> beginPreflightQuery(message, clusterTimestamp);
                case PENDING_TRANSFER_QUERY ->
                        beginPendingTransferQuery(
                                message,
                                CorePendingTransferCodec.decodeQuery(message.payloadUnsafe()));
                default -> null;
            };
        } catch (com.surprising.aeron.exception.CoreStateRejectedException exception) {
            return owner.rejected(CoreResultCode.fromRejectionCode(exception.code()));
        } catch (ArithmeticException exception) {
            return owner.rejected(CoreResultCode.ARITHMETIC_OVERFLOW);
        } catch (QueryTooLargeException exception) {
            return owner.rejected(CoreResultCode.QUERY_RESPONSE_TOO_LARGE);
        } catch (IllegalArgumentException exception) {
            return owner.rejected(CoreResultCode.INVALID_COMMAND);
        }
    }

    public CoreResponse beginPendingTransferQuery(CoreMessage message, int limit) {
        var page = owner.accountBook().pendingTransferRoutes(limit);
        if (page.ids().length == 0) {
            owner.accountBook().completePendingTransferPage(page);
            return new CoreResponse(
                    ResponseStatus.OK,
                    owner.appliedCommandCount(),
                    com.surprising.aeron.protocol.CorePendingTransferCodec.encode(List.of()));
        }
        var query =
                new AccountQuery(
                        owner,
                        owner.appliedCommandCount(),
                        CoreMessageType.PENDING_TRANSFER_QUERY,
                        0,
                        0,
                        null,
                        page.laneMask(),
                        null,
                        null);
        query.transferPage =
                new PendingTransferQueryPage(
                        page.ids(),
                        page.users(),
                        new com.surprising.aeron.protocol.CoreProtocolModels.TransferFundsCommand
                                [page.ids().length]);
        registerQuery(message, query);
        try {
            if (!owner.accountBook().dispatchAccountQuery(page.laneMask(), query)) {
                pendingQueries.remove(message.header().commandId());
                return owner.rejected(CoreResultCode.MATCHING_REJECTED);
            }
        } catch (RuntimeException failure) {
            pendingQueries.remove(message.header().commandId());
            throw failure;
        }
        owner.accountBook().completePendingTransferPage(page);
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    public CoreResponse beginPreflightQuery(CoreMessage message, long timestamp) {
        var command =
                TradingCommandCodec.decodePlaceOrderInto(
                        message.payloadUnsafe(), 0, message.payloadLength(), null);
        long userId = message.header().userId();
        CoreGuards.rejectIf(userId <= 0, "preflight user is required");
        owner.requireOrderIdentityAvailable(userId, command);
        if (owner.orderIdInUse(command.orderId()))
            throw new com.surprising.aeron.exception.CoreStateRejectedException(
                    "DUPLICATE_ORDER_ID", "orderId already exists");
        var context =
                com.surprising.aeron.service.order.OrderCheckService.queryContext(
                        owner.accountBook(), owner.identities(), command.instrumentId(), timestamp);
        var query =
                new PreflightQuery(owner, owner.appliedCommandCount(), userId, command, context);
        registerQuery(message, query);
        try {
            if (!owner.accountBook()
                    .dispatchAccountQuery(
                            owner.accountBook().topology().accountLaneMask(userId), query)) {
                pendingQueries.remove(message.header().commandId());
                return owner.rejected(CoreResultCode.MATCHING_REJECTED);
            }
        } catch (RuntimeException failure) {
            pendingQueries.remove(message.header().commandId());
            throw failure;
        }
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    public CoreResponse beginRiskAccountQuery(CoreMessage message) {
        var query = RiskAccountQuery.prepare(owner, message);
        registerQuery(message, query);
        query.dispatchAccounts();
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    public CoreResponse beginAccountQuery(CoreMessage message) {
        var type = message.header().messageType();
        if (type == CoreMessageType.ALGO_ORDER_QUERY) return beginAlgoAccountQuery(message);
        long userId = message.header().userId();
        long orderId =
                type == CoreMessageType.ORDER_STATE_QUERY
                                || type == CoreMessageType.ORDER_STATE_HASH_QUERY
                        ? TradingCommandCodec.decodeOrderStateQuery(message.payloadUnsafe())
                        : 0;
        String clientName =
                type == CoreMessageType.CLIENT_ORDER_STATE_QUERY
                        ? CoreStateQueryCodec.decodeClientOrderStateQuery(message.payloadUnsafe())
                        : null;
        CoreGuards.rejectIf(
                type == CoreMessageType.CLIENT_ORDER_STATE_QUERY && userId <= 0,
                "userId must be positive");
        com.surprising.aeron.support.collection.ImmutableLongArrayList openOrderIds = null;
        if (type == CoreMessageType.USER_OPEN_ORDERS_QUERY) {
            var pageQuery = CoreStateQueryCodec.decodeOpenOrdersQuery(message.payloadUnsafe());
            long before =
                    pageQuery.beforeOrderId() == 0 ? Long.MAX_VALUE : pageQuery.beforeOrderId();
            var page =
                    owner.activeOrderIndex()
                            .page(userId, pageQuery.instrumentId(), before, pageQuery.limit());
            if (page.orderIds().isEmpty())
                return new CoreResponse(
                        ResponseStatus.OK,
                        owner.appliedCommandCount(),
                        CoreStateQueryCodec.encodeOpenOrders(
                                new com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreOpenOrdersView(List.of())));
            openOrderIds = page.orderIds();
        }
        boolean orderQuery =
                type == CoreMessageType.ORDER_STATE_QUERY
                        || type == CoreMessageType.ORDER_STATE_HASH_QUERY;
        if (!orderQuery && openOrderIds == null && userId <= 0)
            return missingAccountResponse(type, owner.appliedCommandCount());
        long laneMask;
        if (openOrderIds != null) {
            laneMask = 0;
            for (int index = 0; index < openOrderIds.size(); index++) {
                long selected = openOrderIds.valueAt(index);
                var route = owner.activeOrderIndex().activeOrderRoute(selected);
                CoreGuards.rejectStateIf(route == null, "active order query route is missing");
                laneMask |= owner.accountBook().topology().accountLaneMask(route.userId());
            }
        } else if (orderQuery) {
            var route = owner.activeOrderIndex().activeOrderRoute(orderId);
            int count = owner.accountBook().topology().accountLaneCount();
            laneMask =
                    route != null
                            ? owner.accountBook().topology().accountLaneMask(route.userId())
                            : count == Long.SIZE ? -1L : (1L << count) - 1;
        } else laneMask = owner.accountBook().topology().accountLaneMask(userId);
        var query =
                new AccountQuery(
                        owner,
                        owner.appliedCommandCount(),
                        type,
                        userId,
                        orderId,
                        clientName,
                        laneMask,
                        openOrderIds,
                        null);
        return dispatchAccountQuery(message, laneMask, query);
    }

    public CoreResponse beginTriggerQuery(CoreMessage message) {
        var requested =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeQuery(
                        message.payloadUnsafe());
        int requestedInstrument =
                requested.instrumentId().isEmpty()
                        ? 0
                        : com.surprising.product.api.utils.InstrumentIds.parse(
                                requested.instrumentId());
        long before =
                requested.beforeTriggerOrderId() == 0
                        ? Long.MAX_VALUE
                        : requested.beforeTriggerOrderId();
        Iterable<Long> source =
                requested.expiresBeforeEpochMillis() > 0
                        ? owner.triggerOrderIndex()
                                .expired(requested.expiresBeforeEpochMillis(), requested.limit())
                        : requested.instrumentId().isEmpty()
                                ? requested.status() != null
                                        ? owner.triggerOrderIndex().ids(requested.status())
                                        : message.header().userId() == 0
                                                ? requested.beforeTriggerOrderId() == 0
                                                        ? owner.triggerOrderIndex().ids()
                                                        : owner.triggerOrderIndex()
                                                                .idsBefore(before)
                                                : owner.triggerOrderIndex()
                                                        .ids(message.header().userId())
                                : requested.status() == null
                                        ? owner.triggerOrderIndex().ids(requested.instrumentId())
                                        : owner.triggerOrderIndex()
                                                .ids(requested.instrumentId(), requested.status());
        var selected = new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList();
        var users = new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList();
        long laneMask = 0;
        int scanned = 0;
        for (long id : source) {
            if (++scanned > OperationalQueries.MAX_INDEX_SCAN) throw new QueryTooLargeException();
            var route = owner.triggerOrderIndex().route(id);
            if (route == null
                    || requested.beforeTriggerOrderId() != 0 && id >= before
                    || requested.triggerOrderId() != 0 && requested.triggerOrderId() != id
                    || message.header().userId() != 0 && message.header().userId() != route.userId()
                    || requestedInstrument != 0 && requestedInstrument != route.instrumentId()
                    || requested.status() != null && requested.status() != route.status()
                    || message.header().messageType()
                                    == CoreMessageType.USER_OPEN_TRIGGER_ORDERS_QUERY
                            && !route.status().open()) continue;
            selected.add(id);
            users.add(route.userId());
            laneMask |= owner.accountBook().topology().accountLaneMask(route.userId());
            if (selected.size()
                    == Math.min(requested.limit(), OperationalQueries.MAX_QUERY_ENTITIES)) break;
        }
        if (selected.isEmpty())
            return new CoreResponse(
                    ResponseStatus.OK,
                    owner.appliedCommandCount(),
                    com.surprising.aeron.protocol.CoreTriggerOrderCodec.encodeList(List.of()));
        var query =
                new AccountQuery(
                        owner,
                        owner.appliedCommandCount(),
                        message.header().messageType(),
                        0,
                        0,
                        null,
                        laneMask,
                        null,
                        null);
        query.triggerPage =
                new TriggerQueryPage(
                        selected.toArray(),
                        users.toArray(),
                        new com.surprising.aeron.protocol.CoreTriggerOrderStateView
                                [selected.size()]);
        return dispatchAccountQuery(message, laneMask, query);
    }

    private CoreResponse beginAlgoAccountQuery(CoreMessage message) {
        var requested =
                com.surprising.aeron.protocol.CoreAlgoOrderCodec.decodeQuery(
                        message.payloadUnsafe());
        var ids =
                requested.algoOrderId() == 0
                        ? owner.algoOrderIndex()
                                .query(
                                        requested.userId(),
                                        requested.instrumentId(),
                                        requested.dueAtEpochMillis(),
                                        requested.limit())
                        : owner.algoOrderIndex().value(requested.algoOrderId()) == null
                                ? List.<Long>of()
                                : List.of(requested.algoOrderId());
        if (ids.isEmpty())
            return new CoreResponse(
                    ResponseStatus.OK,
                    owner.appliedCommandCount(),
                    com.surprising.aeron.protocol.CoreAlgoOrderCodec.encodeList(List.of()));
        long[] selectedIds = new long[ids.size()], users = new long[ids.size()];
        long laneMask = 0;
        for (int index = 0; index < ids.size(); index++) {
            long selected =
                    ids
                                    instanceof
                                    com.surprising.aeron.support.collection.ImmutableLongArrayList
                                            primitive
                            ? primitive.valueAt(index)
                            : ids.get(index);
            var route = owner.algoOrderIndex().value(selected);
            CoreGuards.rejectStateIf(route == null, "algo query route is missing");
            selectedIds[index] = selected;
            users[index] = route.userId();
            laneMask |= owner.accountBook().topology().accountLaneMask(route.userId());
        }
        var page =
                new AlgoQueryPage(
                        selectedIds,
                        users,
                        new com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView
                                [selectedIds.length]);
        var query =
                new AccountQuery(
                        owner,
                        owner.appliedCommandCount(),
                        CoreMessageType.ALGO_ORDER_QUERY,
                        0,
                        0,
                        null,
                        laneMask,
                        null,
                        page);
        return dispatchAccountQuery(message, laneMask, query);
    }

    private CoreResponse dispatchAccountQuery(
            CoreMessage message, long laneMask, AccountQuery query) {
        registerQuery(message, query);
        try {
            if (!owner.accountBook().dispatchAccountQuery(laneMask, query)) {
                pendingQueries.remove(message.header().commandId());
                return owner.rejected(CoreResultCode.MATCHING_REJECTED);
            }
        } catch (RuntimeException failure) {
            pendingQueries.remove(message.header().commandId());
            throw failure;
        }
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    static CoreResponse missingAccountResponse(CoreMessageType type, long commandCount) {
        if (type == CoreMessageType.USER_STATE_HASH_QUERY
                || type == CoreMessageType.ORDER_STATE_HASH_QUERY)
            return new CoreResponse(
                    ResponseStatus.OK, commandCount, CoreStateQueryCodec.encodeStateHash(0));
        return new CoreResponse(
                ResponseStatus.REJECTED,
                ResponseStatus.REJECTED,
                CoreResultCode.ENTITY_NOT_FOUND,
                commandCount);
    }

    private LiquidationWorkQuery deferredLiquidationWorkQuery;

    public CoreResponse beginLiquidationWorkQuery(
            CoreMessage message, CoreLiquidationWorkView.Query requested) {
        if (deferredLiquidationWorkQuery != null)
            return owner.rejected(CoreResultCode.MATCHING_REJECTED);
        var candidates =
                requested.purpose() == CoreLiquidationWorkView.Purpose.INSURANCE
                        ? owner.liquidationIndex().activeIds()
                        : owner.liquidationIndex()
                                .activeIds()
                                .tailSet(requested.afterLiquidationId(), false);
        if (requested.purpose() == CoreLiquidationWorkView.Purpose.INSURANCE
                && candidates.size() > OperationalQueries.MAX_INDEX_SCAN)
            throw new QueryTooLargeException();
        var query =
                new LiquidationWorkQuery(owner, owner.appliedCommandCount(), requested, candidates);
        registerQuery(message, query);
        if (query.laneMask != 0
                && !owner.accountBook().dispatchAccountQuery(query.laneMask, query)) {
            pendingQueries.remove(message.header().commandId());
            return owner.rejected(CoreResultCode.MATCHING_REJECTED);
        }
        if (query.ready()) query.apply(owner.accountBook().systemFunds());
        else deferredLiquidationWorkQuery = query;
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    public CoreResponse queryLedger(
            CoreMessageType type,
            com.surprising.aeron.protocol.CoreMaintenanceCodec.Query page,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance
                    maintenance) {
        long commandCount = owner.appliedCommandCount();
        SystemFunds ledger = owner.accountBook().systemFunds();
        CoreResponse response;
        try {
            byte[] encoded;
            if (type == CoreMessageType.OPEN_INTEREST_QUERY) {
                var totals = owner.openInterestIndex().totals();
                if (totals.size() > OperationalQueries.MAX_QUERY_ENTITIES)
                    throw new QueryTooLargeException();
                var views =
                        new ArrayList<
                                com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreOpenInterestView>(totals.size());
                for (var entry : totals.entrySet()) {
                    views.add(
                            new com.surprising.aeron.protocol.CoreProtocolModels
                                    .CoreOpenInterestView(
                                    entry.getKey(),
                                    entry.getValue().longQuantity(),
                                    entry.getValue().shortQuantity()));
                }
                encoded = com.surprising.aeron.protocol.CoreOpenInterestCodec.encode(views);
            } else if (type == CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY) {
                var users = new ArrayList<Long>(page.limit());
                boolean more = false;
                long next =
                        owner.positionUserIndex()
                                .higherUserId(page.instrumentId(), page.afterUserId());
                while (next != 0) {
                    if (users.size() == page.limit()) {
                        more = true;
                        break;
                    }
                    users.add(next);
                    next = owner.positionUserIndex().higherUserId(page.instrumentId(), next);
                }
                encoded =
                        com.surprising.aeron.protocol.CoreMaintenanceCodec.encodePage(
                                new com.surprising.aeron.protocol.CoreMaintenanceCodec.Page(
                                        maintenance, users, more));
            } else
                encoded =
                        CoreStateQueryCodec.encodeTreasuryState(
                                OperationalQueries.systemFundsAssets(ledger, owner.identities()));
            response = new CoreResponse(ResponseStatus.OK, commandCount, encoded);
        } catch (QueryTooLargeException failure) {
            response =
                    new CoreResponse(
                            ResponseStatus.REJECTED,
                            ResponseStatus.REJECTED,
                            CoreResultCode.QUERY_RESPONSE_TOO_LARGE,
                            commandCount);
        } catch (IllegalArgumentException failure) {
            response =
                    new CoreResponse(
                            ResponseStatus.REJECTED,
                            ResponseStatus.REJECTED,
                            CoreResultCode.INVALID_COMMAND,
                            commandCount);
        }
        return response;
    }

    public CoreResponse beginBookQuery(CoreMessage message) {
        CoreGuards.rejectIf(
                message.payloadLength() == 0, "single-instrumentId book query payload is required");
        var query = CoreStateQueryCodec.decodeOrderBookQuery(message.payloadUnsafe());
        var result = new CompletableFuture<QueryResult>();
        registerQuery(message, result);
        try {
            result.complete(
                    QueryResult.single(
                            owner.matchingAdapter()
                                    .orderBookLevels(query.instrumentId(), query.depth())));
        } catch (RuntimeException | Error failure) {
            result.completeExceptionally(failure);
        }
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    public CoreResponse beginBookBootstrapQuery(CoreMessage message) {
        CoreOrderBookBootstrapQuery query =
                CoreStateQueryCodec.decodeOrderBookBootstrapQuery(message.payloadUnsafe());
        if (!query.snapshotId().isEmpty()) {
            BookBootstrapSession session = bookBootstrapSessions.get(query.snapshotId());
            if (session == null || session.depth() != query.depth()) {
                return owner.rejected(CoreResultCode.BOOK_BOOTSTRAP_CURSOR_INVALID);
            }
            return bootstrapPageResponse(session, query);
        }
        var result = new CompletableFuture<QueryResult>();
        String snapshotId = message.header().commandId().toString();
        registerQuery(message, result);
        try {
            int shards = owner.matchingAdapter().topology().matchingEngineCount();
            var value =
                    shards == 1
                            ? owner.matchingAdapter().orderBookBootstrapShard(0, query.depth())
                            : owner.matchingAdapter()
                                    .mergeBookBootstrapShards(
                                            java.util.stream.IntStream.range(0, shards)
                                                    .mapToObj(s ->
                                                            owner.matchingAdapter()
                                                                    .orderBookBootstrapShard(
                                                                            s, query.depth()))
                                                    .toList());
            result.complete(QueryResult.bootstrap(snapshotId, query, value));
        } catch (RuntimeException | Error failure) {
            result.completeExceptionally(failure);
        }
        return new CoreResponse(
                ResponseStatus.OK,
                ResponseStatus.OK,
                com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING,
                owner.appliedCommandCount());
    }

    private void registerQuery(CoreMessage message, CompletableFuture<QueryResult> query) {
        CoreGuards.rejectIf(
                pendingQueries.putIfAbsent(message.header().commandId(), query) != null,
                "query is already pending");
    }

    public boolean hasPendingQueries() {
        return !pendingQueries.isEmpty();
    }

    public boolean hasPendingQuery(UUID commandId) {
        return pendingQueries.containsKey(commandId);
    }

    public void clearPendingQueries() {
        pendingQueries.clear();
        deferredLiquidationWorkQuery = null;
    }

    public CoreResponse takeQueryResult(UUID commandId) {
        var query = pendingQueries.get(commandId);
        if (query == null) return null;
        if (query instanceof RiskAccountQuery riskQuery) riskQuery.dispatchAccounts();
        if (query == deferredLiquidationWorkQuery && deferredLiquidationWorkQuery.ready()) {
            deferredLiquidationWorkQuery.apply(owner.accountBook().systemFunds());
            deferredLiquidationWorkQuery = null;
        }
        if (!query.isDone()) return null;
        pendingQueries.remove(commandId);
        QueryResult completed;
        try {
            completed = query.join();
        } catch (java.util.concurrent.CompletionException failure) {
            if (failure.getCause() instanceof Error fatal) throw fatal;
            return owner.rejected(CoreResultCode.MATCHING_REJECTED);
        }
        if (completed.encodedResponse() != null) return completed.encodedResponse();
        long exportSequence = owner.commits.publication.publishedSequence();
        if (completed.bootstrapSnapshot() == null) {
            var view =
                    new com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderBookView(
                            exportSequence, completed.levels());
            byte[] encoded = CoreStateQueryCodec.encodeOrderBookView(view);
            return boundedBookResponse(completed.levels().size(), encoded);
        }
        BookBootstrapSession session =
                BookBootstrapSession.create(
                        completed.snapshotId(),
                        exportSequence,
                        completed.bootstrapQuery().depth(),
                        completed.bootstrapSnapshot());
        while (bookBootstrapSessions.size() >= TradingCore.Limits.MAX_BOOK_BOOTSTRAP_SNAPSHOTS) {
            bookBootstrapSessions.remove(bookBootstrapSessions.keySet().iterator().next());
        }
        bookBootstrapSessions.put(session.snapshotId(), session);
        return bootstrapPageResponse(session, completed.bootstrapQuery());
    }

    CoreResponse bootstrapPageResponse(
            BookBootstrapSession session, CoreOrderBookBootstrapQuery query) {
        if (!query.symbolCursor().isEmpty()
                && !session.symbols().containsKey(query.symbolCursor())) {
            return owner.rejected(CoreResultCode.BOOK_BOOTSTRAP_CURSOR_INVALID);
        }
        var tailSymbols = session.symbols().tailMap(query.symbolCursor(), false).keySet();
        List<String> symbols = new ArrayList<>(Math.min(query.limit(), tailSymbols.size()));
        for (String symbol : tailSymbols) {
            symbols.add(symbol);
            if (symbols.size() >= query.limit()) break;
        }
        int expectedLevels = 0;
        for (String instrumentId : symbols) {
            expectedLevels =
                    Math.addExact(expectedLevels, session.symbols().get(instrumentId).size());
        }
        List<com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView> levels =
                new ArrayList<>(expectedLevels);
        for (String instrumentId : symbols) levels.addAll(session.symbols().get(instrumentId));
        boolean complete =
                symbols.isEmpty() || session.symbols().higherKey(symbols.getLast()) == null;
        String nextCursor = complete ? "" : symbols.getLast();
        CoreOrderBookBootstrapPage page =
                new CoreOrderBookBootstrapPage(
                        session.snapshotId(),
                        session.exportSequence(),
                        nextCursor,
                        complete,
                        levels);
        byte[] encoded = CoreStateQueryCodec.encodeOrderBookBootstrapPage(page);
        return boundedBookResponse(levels.size(), encoded);
    }

    CoreResponse boundedBookResponse(int levelCount, byte[] encoded) {
        if (levelCount > TradingCore.Limits.MAX_BOOK_RESPONSE_LEVELS
                || encoded.length > TradingCore.Limits.MAX_BOOK_RESPONSE_BYTES) {
            return owner.rejected(CoreResultCode.BOOK_QUERY_RESPONSE_TOO_LARGE);
        }
        return new CoreResponse(ResponseStatus.OK, owner.appliedCommandCount(), encoded);
    }

    /** 已完成查询的交接结果：可直接携带已编码响应，也可携带单币对盘口层级或多币对初始化快照，Owner 消费时选择对应协议。 */
    record QueryResult(
            List<com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView> levels,
            String snapshotId,
            CoreOrderBookBootstrapQuery bootstrapQuery,
            OrderBookDepthSnapshot bootstrapSnapshot,
            CoreResponse encodedResponse) {
        QueryResult(
                List<com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView> levels,
                String snapshotId,
                CoreOrderBookBootstrapQuery bootstrapQuery,
                OrderBookDepthSnapshot bootstrapSnapshot) {
            this(levels, snapshotId, bootstrapQuery, bootstrapSnapshot, null);
        }

        static QueryResult encoded(CoreResponse response) {
            return new QueryResult(List.of(), "", null, null, response);
        }

        static QueryResult single(
                List<com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView> levels) {
            return new QueryResult(List.copyOf(levels), "", null, null);
        }

        static QueryResult bootstrap(
                String snapshotId,
                CoreOrderBookBootstrapQuery query,
                OrderBookDepthSnapshot snapshot) {
            return new QueryResult(List.of(), snapshotId, query, snapshot);
        }
    }

    /** 多币对盘口初始化的分页会话，固定快照编号、导出水位、深度和按币对文本排序的只读层级映射，后续页不能混入另一份快照。 */
    record BookBootstrapSession(
            String snapshotId,
            long exportSequence,
            int depth,
            NavigableMap<
                            String,
                            List<
                                    com.surprising.aeron.protocol.CoreProtocolModels
                                            .CoreBookLevelView>>
                    symbols) {
        static BookBootstrapSession create(
                String snapshotId,
                long exportSequence,
                int depth,
                OrderBookDepthSnapshot snapshot) {
            NavigableMap<
                            String,
                            List<
                                    com.surprising.aeron.protocol.CoreProtocolModels
                                            .CoreBookLevelView>>
                    grouped = new TreeMap<>();
            for (String instrumentId : snapshot.symbols())
                grouped.put(instrumentId, new ArrayList<>());
            for (com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView level :
                    snapshot.levels()) {
                List<com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView> levels =
                        grouped.get(level.instrumentId());
                CoreGuards.rejectStateIf(
                        levels == null, "bootstrap level references unknown instrumentId");
                levels.add(level);
            }
            grouped.replaceAll((instrumentId, levels) -> List.copyOf(levels));
            return new BookBootstrapSession(
                    snapshotId,
                    exportSequence,
                    depth,
                    Collections.unmodifiableNavigableMap(grouped));
        }
    }
}
