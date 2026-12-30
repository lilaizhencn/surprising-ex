package com.surprising.trading.trigger.service;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreTriggerOrderStateView;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.*;
import com.surprising.trading.order.model.StableOrderIdentity;
import com.surprising.trading.trigger.config.TriggerProperties;
import com.surprising.trading.trigger.model.OpenTriggerPageQuery;
import com.surprising.trading.trigger.repository.TriggerOrderProjectionRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class TriggerOrderService {
    private final com.surprising.realtime.api.ValkeyUserQueries realtimeQueries;
    private final TriggerOrderProjectionRepository triggerProjection;
    private static final long MIN_TRAILING_CALLBACK_RATE_PPM = 1_000L;
    private static final long MAX_TRAILING_CALLBACK_RATE_PPM = 100_000L;
    private final TriggerProperties properties;
    private final TriggerOrderAeronGateway aeronGateway;

    public TriggerOrderService(
            TriggerProperties properties,
            TriggerOrderAeronGateway aeronGateway,
            com.surprising.realtime.api.ValkeyUserQueries realtimeQueries,
            TriggerOrderProjectionRepository triggerProjection) {
        this.realtimeQueries = realtimeQueries;
        this.triggerProjection = triggerProjection;
        this.properties = properties;
        this.aeronGateway = aeronGateway;
    }

    /** 到期清理属于交易控制：按 Core 当前活动状态撤单，不依赖可能滞后的用户查询投影。 */
    public int cancelLifecycleOrders(String instrumentId, int limit) {
        Guards.rejectIf(limit < 1 || limit > 1000, "lifecycle trigger limit must be in [1, 1000]");
        String id = normalizeSymbol(instrumentId);
        var orders = aeronGateway.openOrders(0, id, 0, limit);
        for (var order : orders) {
            Guards.rejectStateIf(
                    order.productLine() != currentProductLine() || !id.equals(order.instrumentId()),
                    "lifecycle trigger identity mismatch");
            aeronGateway.cancel(order.userId(), order.triggerOrderId());
        }
        return orders.size();
    }

    public boolean hasLifecycleActiveOrders(String instrumentId) {
        return !aeronGateway.openOrders(0, normalizeSymbol(instrumentId), 0, 1).isEmpty();
    }

    public TriggerOrderResponse place(PlaceTriggerOrderRequest request) {
        PreparedTriggerOrder prepared = prepareTriggerOrder(request);
        CoreTriggerOrderStateView persisted =
                aeronGateway.place(prepared.commandId(), prepared.userId(), prepared.view());
        return TriggerOrderAeronGateway.response(persisted);
    }

    public CompletionStage<TriggerOrderResponse> placeAsync(PlaceTriggerOrderRequest request) {
        PreparedTriggerOrder prepared = prepareTriggerOrder(request);
        return aeronGateway
                .placeAsync(prepared.commandId(), prepared.userId(), prepared.view())
                .thenApply(TriggerOrderAeronGateway::response);
    }

    private PreparedTriggerOrder prepareTriggerOrder(PlaceTriggerOrderRequest request) {
        PlaceTriggerOrderRequest normalized = normalize(request);
        ProductLine productLine = currentProductLine();
        long triggerOrderId =
                StableOrderIdentity.triggerOrderId(
                        productLine, normalized.userId(), normalized.clientTriggerOrderId());
        UUID commandId =
                submissionCommandId(normalized.userId(), normalized.clientTriggerOrderId());
        PlaceTriggerOrderCommand view =
                new PlaceTriggerOrderCommand(
                        triggerOrderId,
                        normalized.clientTriggerOrderId(),
                        emptyToNull(normalized.ocoGroupId()),
                        normalized.instrumentId(),
                        CoreOrderSide.valueOf(normalized.side().name()),
                        CoreTriggerOrderType.valueOf(normalized.triggerType().name()),
                        CoreTriggerCondition.valueOf(
                                triggerCondition(normalized.side(), normalized.triggerType())
                                        .name()),
                        normalized.triggerPriceTicks(),
                        normalized.activationPriceTicks() == null
                                ? 0
                                : normalized.activationPriceTicks(),
                        normalized.callbackRatePpm() == null ? 0 : normalized.callbackRatePpm(),
                        CoreOrderType.valueOf(normalized.orderType().name()),
                        CoreTimeInForce.valueOf(normalized.timeInForce().name()),
                        normalized.priceTicks(),
                        normalized.quantitySteps(),
                        com.surprising.aeron.protocol.CoreProtocolModels.CoreMarginMode.valueOf(
                                normalized.marginMode().name()),
                        com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide.valueOf(
                                normalized.positionSide().name()),
                        normalized.expiresAt() == null ? 0 : normalized.expiresAt().toEpochMilli(),
                        com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerPriceSource
                                .valueOf(normalized.priceSource().name()));
        return new PreparedTriggerOrder(commandId, normalized.userId(), view);
    }

    public TriggerOrderBatchResponse placeBatch(BatchPlaceTriggerOrderRequest request) {
        List<PlaceTriggerOrderRequest> orders = request == null ? List.of() : request.orders();
        requireBatchSize(orders.size(), 20, "orders");
        if (request != null && Boolean.TRUE.equals(request.atomic())) {
            return placeAtomicBatch(orders);
        }
        List<TriggerOrderBatchItemResponse> results = new ArrayList<>();
        for (int i = 0; i < orders.size(); i++) {
            try {
                results.add(
                        new TriggerOrderBatchItemResponse(
                                i, true, "completed", place(orders.get(i))));
            } catch (IllegalArgumentException | IllegalStateException ex) {
                results.add(new TriggerOrderBatchItemResponse(i, false, ex.getMessage(), null));
            }
        }
        return triggerBatchResponse(results);
    }

    public CompletionStage<TriggerOrderBatchResponse> placeBatchAsync(
            BatchPlaceTriggerOrderRequest request) {
        List<PlaceTriggerOrderRequest> orders = request == null ? List.of() : request.orders();
        requireBatchSize(orders.size(), 20, "orders");
        if (request != null && Boolean.TRUE.equals(request.atomic())) {
            return placeAtomicBatchAsync(orders);
        }
        List<CompletableFuture<TriggerOrderBatchItemResponse>> futures =
                new ArrayList<>(orders.size());
        for (int index = 0; index < orders.size(); index++) {
            int itemIndex = index;
            futures.add(
                    placeAsync(orders.get(index))
                            .handle((response, failure) ->
                                    failure == null
                                            ? new TriggerOrderBatchItemResponse(
                                                    itemIndex, true, "completed", response)
                                            : new TriggerOrderBatchItemResponse(
                                                    itemIndex,
                                                    false,
                                                    failureMessage(failure),
                                                    null))
                            .toCompletableFuture());
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                .thenApply(ignored ->
                        triggerBatchResponse(
                                futures.stream().map(CompletableFuture::join).toList()));
    }

    private TriggerOrderBatchResponse placeAtomicBatch(List<PlaceTriggerOrderRequest> orders) {
        PreparedOcoPair pair = prepareAtomicOcoPair(orders);
        var placed =
                aeronGateway.placeOcoPair(
                        pair.commandId(), pair.userId(), List.of(pair.takeProfit(), pair.stopLoss()));
        return buildAtomicBatchResponse(orders, placed);
    }

    private CompletionStage<TriggerOrderBatchResponse> placeAtomicBatchAsync(
            List<PlaceTriggerOrderRequest> orders) {
        PreparedOcoPair pair = prepareAtomicOcoPair(orders);
        return aeronGateway
                .placeOcoPairAsync(
                        pair.commandId(), pair.userId(), List.of(pair.takeProfit(), pair.stopLoss()))
                .thenApply(placed -> buildAtomicBatchResponse(orders, placed));
    }

    private record PreparedOcoPair(
            UUID commandId,
            long userId,
            PlaceTriggerOrderCommand takeProfit,
            PlaceTriggerOrderCommand stopLoss) {}

    private PreparedOcoPair prepareAtomicOcoPair(List<PlaceTriggerOrderRequest> orders) {
        Guards.rejectIf(orders.size() != 2, "atomic TP/SL requires exactly two orders");
        var first = prepareTriggerOrder(orders.get(0));
        var second = prepareTriggerOrder(orders.get(1));
        var takeProfit =
                first.view().triggerType() == CoreTriggerOrderType.TAKE_PROFIT ? first : second;
        var stopLoss = takeProfit == first ? second : first;
        var a = takeProfit.view();
        var b = stopLoss.view();
        if (a.triggerType() != CoreTriggerOrderType.TAKE_PROFIT
                || b.triggerType() != CoreTriggerOrderType.STOP_LOSS
                || a.ocoGroupId().isBlank()
                || !a.ocoGroupId().equals(b.ocoGroupId())
                || takeProfit.userId() != stopLoss.userId()
                || !a.instrumentId().equals(b.instrumentId())
                || a.side() != b.side()
                || a.marginMode() != b.marginMode()
                || a.positionSide() != b.positionSide()
                || a.quantitySteps() != b.quantitySteps()
                || a.triggerOrderId() == b.triggerOrderId()
                || (a.side() == CoreOrderSide.SELL
                        ? a.triggerPriceTicks() <= b.triggerPriceTicks()
                        : a.triggerPriceTicks() >= b.triggerPriceTicks())) {
            throw new IllegalArgumentException("invalid take-profit / stop-loss OCO pair");
        }
        UUID id =
                ocoCommandId(
                        takeProfit.userId(), a.clientTriggerOrderId(), b.clientTriggerOrderId());
        return new PreparedOcoPair(id, takeProfit.userId(), a, b);
    }

    private TriggerOrderBatchResponse buildAtomicBatchResponse(
            List<PlaceTriggerOrderRequest> orders, List<CoreTriggerOrderStateView> placed) {
        var results = new ArrayList<TriggerOrderBatchItemResponse>();
        for (int i = 0; i < orders.size(); i++) {
            String clientId = orders.get(i).clientTriggerOrderId().trim();
            var view =
                    placed.stream()
                            .filter(v -> v.clientTriggerOrderId().equals(clientId))
                            .findFirst()
                            .orElseThrow(() ->
                                    new IllegalStateException(
                                            "OCO placement returned incomplete state"));
            results.add(
                    new TriggerOrderBatchItemResponse(
                            i, true, "completed", TriggerOrderAeronGateway.response(view)));
        }
        return triggerBatchResponse(results);
    }

    /** 与单笔下单共用原始身份；只计算查询键，不向 Core 发送命令或查询。 */
    public UUID submissionCommandId(long userId, String clientTriggerOrderId) {
        String key = emptyToNull(clientTriggerOrderId);
        Guards.rejectIf(
                key == null || key.length() > 64,
                "clientTriggerOrderId must contain 1 to 64 characters");
        return StableOrderIdentity.triggerCommandId(currentProductLine(), userId, key);
    }

    /** 与原子下单共用原始身份；只计算查询键，不向 Core 发送命令或查询。 */
    public UUID ocoCommandId(long userId, String takeProfitClientId, String stopLossClientId) {
        Guards.rejectIf(userId <= 0, "userId must be positive");
        if (takeProfitClientId == null
                || stopLossClientId == null
                || takeProfitClientId.isBlank()
                || takeProfitClientId.length() > 64
                || stopLossClientId.isBlank()
                || stopLossClientId.length() > 64
                || takeProfitClientId.indexOf(':') >= 0
                || stopLossClientId.indexOf(':') >= 0
                || takeProfitClientId.equals(stopLossClientId))
            throw new IllegalArgumentException(
                    "two distinct client trigger identities are required");
        return UUID.nameUUIDFromBytes(
                (currentProductLine().name()
                                + ":OCO:"
                                + userId
                                + ":"
                                + takeProfitClientId
                                + ":"
                                + stopLossClientId)
                        .getBytes(StandardCharsets.UTF_8));
    }

    public TriggerOrderResponse get(long triggerOrderId) {
        return get(triggerOrderId, currentProductLine());
    }

    public TriggerOrderResponse get(long userId, long triggerOrderId) {
        Guards.rejectIf(
                userId <= 0 || triggerOrderId <= 0, "userId and triggerOrderId must be positive");
        CoreTriggerOrderStateView value =
                requireTriggerProjection()
                        .get(currentProductLine(), userId, triggerOrderId)
                        .orElse(null);
        Guards.rejectStateIf(
                value == null
                        || value.userId() != userId
                        || value.productLine() != currentProductLine(),
                () -> "trigger order not found: " + triggerOrderId);
        return TriggerOrderAeronGateway.response(value);
    }

    public TriggerOrderResponse get(long triggerOrderId, ProductLine productLine) {
        Guards.rejectIf(triggerOrderId <= 0, "triggerOrderId must be positive");
        ProductLine effective = productLine == null ? currentProductLine() : productLine;
        Guards.rejectIf(effective != currentProductLine(), "product line does not match provider");
        CoreTriggerOrderStateView value =
                requireTriggerProjection().get(effective, null, triggerOrderId).orElse(null);
        Guards.rejectStateIf(
                value == null || value.productLine() != effective,
                () -> "trigger order not found: " + triggerOrderId);
        return TriggerOrderAeronGateway.response(value);
    }

    public TriggerOrderResponse cancel(CancelTriggerOrderRequest request) {
        Guards.rejectIf(
                request == null || request.userId() <= 0 || request.triggerOrderId() <= 0,
                "userId and triggerOrderId must be positive");
        CoreTriggerOrderStateView current =
                aeronGateway.get(request.userId(), request.triggerOrderId());
        Guards.rejectStateIf(
                current == null || current.productLine() != currentProductLine(),
                () -> "trigger order not found: " + request.triggerOrderId());
        if (current.status() == CoreTriggerOrderStatus.PENDING) {
            aeronGateway.cancel(request.userId(), request.triggerOrderId());
            current = aeronGateway.get(request.userId(), request.triggerOrderId());
        }
        return TriggerOrderAeronGateway.response(current);
    }

    public CompletionStage<TriggerOrderResponse> cancelAsync(CancelTriggerOrderRequest request) {
        Guards.rejectIf(
                request == null || request.userId() <= 0 || request.triggerOrderId() <= 0,
                "userId and triggerOrderId must be positive");
        return aeronGateway
                .getAsync(request.userId(), request.triggerOrderId())
                .thenCompose(current -> {
                    if (current == null || current.productLine() != currentProductLine()) {
                        return CompletableFuture.failedFuture(
                                new IllegalStateException(
                                        "trigger order not found: " + request.triggerOrderId()));
                    }
                    if (current.status() != CoreTriggerOrderStatus.PENDING) {
                        return CompletableFuture.completedFuture(
                                TriggerOrderAeronGateway.response(current));
                    }
                    return aeronGateway
                            .cancelAsync(request.userId(), request.triggerOrderId())
                            .thenCompose(ignored ->
                                    aeronGateway.getAsync(
                                            request.userId(), request.triggerOrderId()))
                            .thenApply(TriggerOrderAeronGateway::response);
                });
    }

    private static String failureMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }

    private record PreparedTriggerOrder(
            UUID commandId, long userId, PlaceTriggerOrderCommand view) {}

    public TriggerOrderBatchResponse cancelBatch(BatchCancelTriggerOrdersRequest request) {
        List<CancelTriggerOrderRequest> orders = request == null ? List.of() : request.orders();
        requireBatchSize(orders.size(), 50, "orders");
        List<TriggerOrderBatchItemResponse> results = new ArrayList<>();
        for (int i = 0; i < orders.size(); i++) {
            try {
                results.add(
                        new TriggerOrderBatchItemResponse(
                                i, true, "completed", cancel(orders.get(i))));
            } catch (IllegalArgumentException | IllegalStateException ex) {
                results.add(new TriggerOrderBatchItemResponse(i, false, ex.getMessage(), null));
            }
        }
        return triggerBatchResponse(results);
    }

    public TriggerOrderBatchResponse cancelOpenOrders(CancelOpenTriggerOrdersRequest request) {
        Guards.rejectIf(request == null || request.userId() <= 0, "userId is required");
        int limit = request.limit() == null ? 1000 : request.limit();
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1, 1000]");
        String instrumentId =
                Guards.isBlank(request.instrumentId())
                        ? null
                        : normalizeSymbol(request.instrumentId());
        List<CoreTriggerOrderStateView> orders =
                aeronGateway.openOrders(request.userId(), instrumentId, 0, limit);
        List<TriggerOrderBatchItemResponse> results = new ArrayList<>();
        for (int i = 0; i < orders.size(); i++) {
            try {
                results.add(
                        new TriggerOrderBatchItemResponse(
                                i,
                                true,
                                "completed",
                                cancel(
                                        new CancelTriggerOrderRequest(
                                                request.userId(),
                                                orders.get(i).triggerOrderId()))));
            } catch (IllegalArgumentException | IllegalStateException ex) {
                results.add(new TriggerOrderBatchItemResponse(i, false, ex.getMessage(), null));
            }
        }
        return triggerBatchResponse(results);
    }

    public TriggerOrderQueryResponse openOrders(
            long userId, String instrumentId, OpenTriggerPageQuery query) {
        int limit = query.limit();
        String normalizedSymbol = instrumentId;
        long before = query.beforeId();
        List<CoreTriggerOrderStateView> states =
                requireRealtimeQueries()
                        .require(currentProductLine(), userId, null)
                        .triggerOrders()
                        .stream()
                        .filter(v ->
                                normalizedSymbol == null
                                        || normalizedSymbol.equals(v.instrumentId()))
                        .filter(v -> before == 0 || v.triggerOrderId() < before)
                        .sorted(
                                java.util.Comparator.comparingLong(
                                                CoreTriggerOrderStateView::triggerOrderId)
                                        .reversed())
                        .limit(limit + 1)
                        .toList();
        List<TriggerOrderResponse> values =
                states.stream().map(TriggerOrderAeronGateway::response).toList();
        boolean hasMore = values.size() > limit;
        List<TriggerOrderResponse> orders = hasMore ? values.subList(0, limit) : values;
        String next =
                hasMore && !orders.isEmpty()
                        ? AdminCursorPage.encodeIdCursor(
                                "trigger:", orders.getLast().triggerOrderId())
                        : null;
        return new TriggerOrderQueryResponse(
                orders.size(), List.copyOf(orders), next, hasMore, "createdAt.desc", limit);
    }

    private com.surprising.realtime.api.ValkeyUserQueries requireRealtimeQueries() {
        if (realtimeQueries == null)
            throw new ReadViewUnavailableException("READ_VIEW_UNAVAILABLE");
        return realtimeQueries;
    }

    public TriggerOrderQueryResponse adminOrders(
            Long userId,
            String instrumentId,
            CoreTriggerOrderStatus status,
            Long triggerOrderId,
            int limit,
            com.surprising.trading.api.utils.AdminCursorPage.Cursor cursor,
            boolean ascending,
            ProductLine productLine) {
        ProductLine effective = productLine == null ? currentProductLine() : productLine;
        Guards.rejectIf(effective != currentProductLine(), "product line does not match provider");
        var page =
                requireTriggerProjection()
                        .search(
                                effective,
                                userId,
                                instrumentId,
                                status,
                                triggerOrderId,
                                limit,
                                cursor,
                                ascending);
        var values = page.orders().stream().map(TriggerOrderAeronGateway::response).toList();
        return new TriggerOrderQueryResponse(
                values.size(), values, page.nextCursor(), page.hasMore(), page.sort(), limit);
    }

    private TriggerOrderProjectionRepository requireTriggerProjection() {
        if (triggerProjection == null)
            throw new ReadViewUnavailableException("TRIGGER_READ_VIEW_UNAVAILABLE");
        return triggerProjection;
    }

    public AdminTriggerOrderTimelineResponse adminTimeline(long triggerOrderId) {
        return adminTimeline(triggerOrderId, null);
    }

    public AdminTriggerOrderTimelineResponse adminTimeline(
            long triggerOrderId, ProductLine productLine) {
        TriggerOrderResponse order = get(triggerOrderId, productLine);
        return new AdminTriggerOrderTimelineResponse(order, timelineEvents(order));
    }

    public void maintenance() {
        Instant now = Instant.now();
        long nowMillis = now.toEpochMilli();
        int limit = Math.min(1000, Math.max(1, properties.getExecution().getTriggerBatchSize()));
        for (CoreTriggerOrderStateView order : aeronGateway.expiredOrders(nowMillis, limit)) {
            if (order.status() == CoreTriggerOrderStatus.PENDING
                    && order.expiresAtEpochMillis() > 0
                    && order.expiresAtEpochMillis() <= nowMillis) {
                aeronGateway.expire(order.triggerOrderId(), nowMillis);
            }
        }
        long staleBefore =
                now.minus(properties.getExecution().getStaleTriggeringAfter()).toEpochMilli();
        scanAeronOpenOrders(
                0,
                null,
                "maintenance",
                CoreTriggerOrderStatus.TRIGGERING,
                open -> {
                    for (CoreTriggerOrderStateView order : open) {
                        if (order.updatedAtEpochMillis() <= staleBefore) {
                            aeronGateway.retry(order.triggerOrderId(), staleBefore, nowMillis);
                        }
                    }
                });
    }

    private void scanAeronOpenOrders(
            long userId,
            String instrumentId,
            String operation,
            CoreTriggerOrderStatus status,
            Consumer<List<CoreTriggerOrderStateView>> pageConsumer) {
        int pageSize = Math.min(1000, Math.max(1, properties.getExecution().getTriggerBatchSize()));
        int maxPages =
                Math.min(256, Math.max(1, properties.getExecution().getMaxTriggerScanPages()));
        long before = 0;
        for (int pageNumber = 1; pageNumber <= maxPages; pageNumber++) {
            List<CoreTriggerOrderStateView> page =
                    aeronGateway.openOrders(userId, instrumentId, before, pageSize, status);
            if (page.isEmpty()) return;
            pageConsumer.accept(page);
            long nextBefore = page.getLast().triggerOrderId();
            if (page.size() < pageSize) return;
            if (nextBefore <= 0 || (before != 0 && nextBefore >= before)) {
                log.error(
                        "Non-monotonic Aeron trigger cursor operation={} instrumentId={} before={}"
                                + " nextBefore={}",
                        operation,
                        instrumentId,
                        before,
                        nextBefore);
                return;
            }
            before = nextBefore;
        }
        log.warn(
                "Aeron trigger scan reached page bound operation={} userId={} instrumentId={}"
                        + " pageSize={} maxPages={}",
                operation,
                userId,
                instrumentId,
                pageSize,
                maxPages);
    }

    private PlaceTriggerOrderRequest normalize(PlaceTriggerOrderRequest request) {
        Guards.requireNonNull(request, "trigger order request is required");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        if (request.side() == null
                || request.triggerType() == null
                || request.orderType() == null
                || request.timeInForce() == null) {
            throw new IllegalArgumentException(
                    "side, triggerType, orderType and timeInForce are required");
        }
        Guards.rejectIf(request.quantitySteps() <= 0, "quantitySteps must be positive");
        validateTriggerPriceFields(request);
        validateExecutionOrder(request.orderType(), request.timeInForce(), request.priceTicks());
        String clientId = emptyToNull(request.clientTriggerOrderId());
        Guards.requireNonNull(clientId, "clientTriggerOrderId is required");
        Guards.rejectIf(clientId.length() > 64, "clientTriggerOrderId length must be <= 64");
        String ocoId = emptyToNull(request.ocoGroupId());
        Guards.rejectIf(ocoId != null && ocoId.length() > 64, "ocoGroupId length must be <= 64");
        Guards.rejectIf(
                request.expiresAt() != null && !request.expiresAt().isAfter(Instant.now()),
                "expiresAt must be in the future");
        return new PlaceTriggerOrderRequest(
                request.userId(),
                clientId,
                ocoId,
                normalizeSymbol(request.instrumentId()),
                request.side(),
                request.triggerType(),
                request.triggerPriceTicks(),
                request.activationPriceTicks(),
                request.callbackRatePpm(),
                request.orderType(),
                request.timeInForce(),
                request.priceTicks(),
                request.quantitySteps(),
                MarginMode.defaultIfNull(request.marginMode()),
                PositionSide.defaultIfNull(request.positionSide()),
                request.expiresAt(),
                request.priceSource());
    }

    private void validateExecutionOrder(
            OrderType orderType, TimeInForce timeInForce, long priceTicks) {
        if (orderType == OrderType.MARKET) {
            Guards.rejectIf(priceTicks != 0, "market trigger execution priceTicks must be zero");
            Guards.rejectIf(
                    timeInForce != TimeInForce.IOC && timeInForce != TimeInForce.FOK,
                    "market trigger execution requires IOC or FOK");
            return;
        }
        Guards.rejectIf(priceTicks <= 0, "limit trigger execution priceTicks must be positive");
        Guards.rejectIf(timeInForce == TimeInForce.GTX, "trigger execution does not support GTX");
    }

    private void validateTriggerPriceFields(PlaceTriggerOrderRequest request) {
        if (request.triggerType() == TriggerOrderType.TRAILING_STOP) {
            Guards.rejectIf(
                    request.orderType() != OrderType.MARKET,
                    "trailing stop execution requires MARKET");
            Guards.rejectIf(
                    request.triggerPriceTicks() < 0, "triggerPriceTicks must be zero or positive");
            Guards.rejectIf(
                    request.activationPriceTicks() != null && request.activationPriceTicks() < 0,
                    "activationPriceTicks must be zero or positive");
            Guards.rejectIf(
                    request.callbackRatePpm() == null
                            || request.callbackRatePpm() < MIN_TRAILING_CALLBACK_RATE_PPM
                            || request.callbackRatePpm() > MAX_TRAILING_CALLBACK_RATE_PPM,
                    "callbackRatePpm must be in [1000, 100000]");
            return;
        }
        Guards.rejectIf(request.triggerPriceTicks() <= 0, "triggerPriceTicks must be positive");
        Guards.rejectIf(
                request.activationPriceTicks() != null || request.callbackRatePpm() != null,
                "activationPriceTicks and callbackRatePpm require TRAILING_STOP");
    }

    private TriggerCondition triggerCondition(OrderSide side, TriggerOrderType triggerType) {
        if (triggerType == TriggerOrderType.TAKE_PROFIT) {
            return side == OrderSide.SELL
                    ? TriggerCondition.GREATER_OR_EQUAL
                    : TriggerCondition.LESS_OR_EQUAL;
        }
        return side == OrderSide.SELL
                ? TriggerCondition.LESS_OR_EQUAL
                : TriggerCondition.GREATER_OR_EQUAL;
    }

    private List<AdminTriggerOrderTimelineEvent> timelineEvents(TriggerOrderResponse order) {
        List<AdminTriggerOrderTimelineEvent> events = new ArrayList<>();
        events.add(
                new AdminTriggerOrderTimelineEvent(
                        "CREATED",
                        TriggerOrderStatus.PENDING,
                        null,
                        null,
                        null,
                        null,
                        order.createdAt()));
        if (order.status() == TriggerOrderStatus.EXPIRED) {
            events.add(
                    new AdminTriggerOrderTimelineEvent(
                            "EXPIRED",
                            order.status(),
                            null,
                            null,
                            null,
                            "expiresAt reached",
                            order.updatedAt()));
        }
        if (order.status() == TriggerOrderStatus.CANCELED) {
            events.add(
                    new AdminTriggerOrderTimelineEvent(
                            "CANCELED",
                            order.status(),
                            null,
                            null,
                            null,
                            "trigger order canceled",
                            order.updatedAt()));
        }
        if (order.triggeredAt() != null) {
            events.add(
                    new AdminTriggerOrderTimelineEvent(
                            "TRIGGERED_" + order.priceSource().name(),
                            order.status(),
                            order.triggerSequence(),
                            order.triggeredPriceTicks(),
                            null,
                            null,
                            order.triggeredAt()));
        }
        if (order.placedOrderId() != null) {
            events.add(
                    new AdminTriggerOrderTimelineEvent(
                            order.status() == TriggerOrderStatus.TRIGGER_FAILED
                                    ? "EXECUTION_REJECTED"
                                    : "EXECUTION_PLACED",
                            order.status(),
                            order.triggerSequence(),
                            order.triggeredPriceTicks(),
                            order.placedOrderId(),
                            order.rejectReason(),
                            order.updatedAt()));
        }
        return events.stream()
                .sorted(Comparator.comparing(AdminTriggerOrderTimelineEvent::eventTime))
                .toList();
    }

    private TriggerOrderBatchResponse triggerBatchResponse(
            List<TriggerOrderBatchItemResponse> results) {
        int completed =
                (int) results.stream().filter(TriggerOrderBatchItemResponse::success).count();
        return new TriggerOrderBatchResponse(
                results.size(), completed, results.size() - completed, results);
    }

    private void requireBatchSize(int size, int max, String field) {
        Guards.rejectIf(size < 1 || size > max, field + " size must be in [1, " + max + "]");
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase();
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    public ProductLine currentProductLine() {
        Guards.rejectStateIf(
                properties.getProductLine() == null, "trigger product line is required");
        return properties.getProductLine();
    }

    private String emptyToNull(String value) {
        return Guards.isBlank(value) ? null : value.trim();
    }
}
